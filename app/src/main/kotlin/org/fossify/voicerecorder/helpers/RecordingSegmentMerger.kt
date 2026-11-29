package org.fossify.voicerecorder.helpers

import android.annotation.SuppressLint
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer

object RecordingSegmentMerger {

    fun mergeSegments(segments: List<File>, outputFile: File, extension: Int): Boolean {
        val validSegments = segments.filter { it.exists() && it.length() > 0L }
        if (validSegments.isEmpty()) return false

        outputFile.parentFile?.mkdirs()

        if (validSegments.size == 1) {
            val single = validSegments[0]
            if (single.absolutePath == outputFile.absolutePath) return true
            val tempOut = File(outputFile.parentFile, "${outputFile.name}.single.tmp")
            single.copyTo(tempOut, overwrite = true)
            if (outputFile.exists()) outputFile.delete()
            return tempOut.renameTo(outputFile)
        }

        if (extension == EXTENSION_MP3) {
            return mergeMp3Segments(validSegments, outputFile)
        }

        return mergeMuxedSegments(validSegments, outputFile, extension)
    }

    fun trimAudioToMs(
        sourceFile: File,
        outputFile: File,
        maxDurationMs: Long,
        extension: Int
    ): Boolean {
        if (!sourceFile.exists() || sourceFile.length() <= 0L || maxDurationMs <= 0L) {
            return false
        }
        outputFile.parentFile?.mkdirs()

        if (extension == EXTENSION_MP3) {
            return trimMp3ToMs(sourceFile, outputFile, maxDurationMs)
        }

        return trimMuxedToMs(sourceFile, outputFile, maxDurationMs, extension)
    }

    private fun trimMp3ToMs(sourceFile: File, outputFile: File, maxDurationMs: Long): Boolean {
        val tempOut = File(outputFile.parentFile, "${outputFile.name}.mp3trim.tmp")
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(sourceFile.absolutePath)
            var durationUs = 0L
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    durationUs = format.getLong(MediaFormat.KEY_DURATION)
                    break
                }
            }
            if (durationUs <= 0L) return false

            val ratio = ((maxDurationMs * 1000.0) / durationUs).coerceIn(0.0, 1.0)
            var cutBytes = (sourceFile.length() * ratio).toLong().coerceIn(0L, sourceFile.length())

            // Align cut point to nearest MP3 frame sync (0xFF 0xE0 mask) scanning backwards
            if (cutBytes > 4L && cutBytes < sourceFile.length()) {
                RandomAccessFile(sourceFile, "r").use { raf ->
                    val searchStart = (cutBytes - 4096L).coerceAtLeast(0L)
                    val len = (cutBytes - searchStart).toInt()
                    val buf = ByteArray(len)
                    raf.seek(searchStart)
                    raf.readFully(buf)
                    for (idx in len - 2 downTo 0) {
                        if ((buf[idx].toInt() and 0xFF) == 0xFF &&
                            (buf[idx + 1].toInt() and 0xE0) == 0xE0
                        ) {
                            cutBytes = searchStart + idx
                            break
                        }
                    }
                }
            }

            if (cutBytes <= 0L) return false
            sourceFile.inputStream().use { input ->
                FileOutputStream(tempOut).use { out ->
                    val buf = ByteArray(16 * 1024)
                    var remaining = cutBytes
                    while (remaining > 0L) {
                        val toRead = minOf(buf.size.toLong(), remaining).toInt()
                        val read = input.read(buf, 0, toRead)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                        remaining -= read
                    }
                    out.flush()
                }
            }
            if (outputFile.exists()) outputFile.delete()
            tempOut.renameTo(outputFile)
        } catch (e: Exception) {
            e.printStackTrace()
            tempOut.delete()
            false
        } finally {
            try {
                extractor.release()
            } catch (_: Exception) {
            }
        }
    }

    @SuppressLint("InlinedApi")
    private fun trimMuxedToMs(
        sourceFile: File,
        outputFile: File,
        maxDurationMs: Long,
        extension: Int
    ): Boolean {
        val tempOut = File(outputFile.parentFile, "${outputFile.name}.trim.tmp")
        if (tempOut.exists()) tempOut.delete()

        val muxerFormat = if (extension == EXTENSION_OGG && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG
        } else {
            MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
        }

        val maxTimeUs = maxDurationMs * 1000L
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        val extractor = MediaExtractor()

        return try {
            extractor.setDataSource(sourceFile.absolutePath)
            var audioTrack = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME)
                if (mime?.startsWith("audio/") == true) {
                    audioTrack = i
                    audioFormat = format
                    break
                }
            }

            if (audioTrack < 0 || audioFormat == null) return false
            extractor.selectTrack(audioTrack)

            muxer = MediaMuxer(tempOut.absolutePath, muxerFormat)
            val muxerTrackIndex = muxer.addTrack(audioFormat)
            muxer.start()
            muxerStarted = true

            var buffer = ByteBuffer.allocate(256 * 1024)
            val bufferInfo = MediaCodec.BufferInfo()
            var wroteAny = false

            while (true) {
                val expectedSize = extractor.sampleSize.toInt()
                if (expectedSize < 0) break
                if (expectedSize > buffer.capacity()) {
                    buffer = ByteBuffer.allocate(expectedSize + 64 * 1024)
                }
                buffer.clear()

                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break

                val sampleTimeUs = extractor.sampleTime
                if (sampleTimeUs > maxTimeUs) break

                if (sampleTimeUs >= 0L) {
                    val sampleFlags = extractor.sampleFlags
                    val codecFlags = if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else {
                        0
                    }
                    bufferInfo.set(0, sampleSize, sampleTimeUs, codecFlags)
                    muxer.writeSampleData(muxerTrackIndex, buffer, bufferInfo)
                    wroteAny = true
                }

                if (!extractor.advance()) break
            }

            if (!wroteAny) {
                tempOut.delete()
                return false
            }

            muxer.stop()
            muxer.release()
            muxer = null

            if (outputFile.exists()) outputFile.delete()
            tempOut.renameTo(outputFile)
        } catch (e: Exception) {
            e.printStackTrace()
            try {
                if (muxerStarted) muxer?.stop()
            } catch (_: Exception) {
            }
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
            tempOut.delete()
            false
        } finally {
            try {
                extractor.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun mergeMp3Segments(segments: List<File>, outputFile: File): Boolean {
        val tempOut = File(outputFile.parentFile, "${outputFile.name}.mp3.tmp")
        return try {
            FileOutputStream(tempOut).use { out ->
                val buffer = ByteArray(16 * 1024)
                for (segment in segments) {
                    segment.inputStream().use { input ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            out.write(buffer, 0, read)
                        }
                    }
                }
                out.flush()
            }
            if (outputFile.exists()) outputFile.delete()
            tempOut.renameTo(outputFile)
        } catch (e: Exception) {
            e.printStackTrace()
            tempOut.delete()
            false
        }
    }

    @SuppressLint("InlinedApi")
    private fun mergeMuxedSegments(
        segments: List<File>,
        outputFile: File,
        extension: Int
    ): Boolean {
        val tempOut = File(outputFile.parentFile, "${outputFile.name}.mux.tmp")
        if (tempOut.exists()) tempOut.delete()

        val muxerFormat = if (extension == EXTENSION_OGG && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG
        } else {
            MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
        }

        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var muxerTrackIndex = -1
        var ptsOffsetUs = 0L
        var lastWrittenPtsUs = -1L
        var buffer = ByteBuffer.allocate(256 * 1024)
        val bufferInfo = MediaCodec.BufferInfo()

        try {
            muxer = MediaMuxer(tempOut.absolutePath, muxerFormat)

            for (segment in segments) {
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(segment.absolutePath)
                    var audioTrack = -1
                    var audioFormat: MediaFormat? = null
                    for (i in 0 until extractor.trackCount) {
                        val format = extractor.getTrackFormat(i)
                        val mime = format.getString(MediaFormat.KEY_MIME)
                        if (mime?.startsWith("audio/") == true) {
                            audioTrack = i
                            audioFormat = format
                            break
                        }
                    }

                    if (audioTrack < 0 || audioFormat == null) continue
                    extractor.selectTrack(audioTrack)
                    if (extractor.sampleSize <= 0) continue

                    if (!muxerStarted) {
                        muxerTrackIndex = muxer.addTrack(audioFormat)
                        muxer.start()
                        muxerStarted = true
                    }

                    var segmentPrevPtsUs = 0L
                    var segmentLastPtsUs = 0L
                    var wroteSegmentSample = false

                    while (true) {
                        val expectedSize = extractor.sampleSize.toInt()
                        if (expectedSize < 0) break
                        if (expectedSize > buffer.capacity()) {
                            buffer = ByteBuffer.allocate(expectedSize + 64 * 1024)
                        }
                        buffer.clear()

                        val sampleSize = extractor.readSampleData(buffer, 0)
                        if (sampleSize < 0) break

                        val sampleTimeUs = extractor.sampleTime
                        if (sampleTimeUs >= 0L) {
                            segmentPrevPtsUs = segmentLastPtsUs
                            segmentLastPtsUs = sampleTimeUs

                            var adjustedPtsUs = ptsOffsetUs + sampleTimeUs
                            if (adjustedPtsUs <= lastWrittenPtsUs) {
                                adjustedPtsUs = lastWrittenPtsUs + 1L
                            }
                            lastWrittenPtsUs = adjustedPtsUs

                            val sampleFlags = extractor.sampleFlags
                            val codecFlags = if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                                MediaCodec.BUFFER_FLAG_KEY_FRAME
                            } else {
                                0
                            }

                            bufferInfo.set(0, sampleSize, adjustedPtsUs, codecFlags)
                            muxer.writeSampleData(muxerTrackIndex, buffer, bufferInfo)
                            wroteSegmentSample = true
                        }

                        if (!extractor.advance()) break
                    }

                    if (wroteSegmentSample) {
                        val stepUs = (segmentLastPtsUs - segmentPrevPtsUs)
                            .takeIf { it in 5_000L..100_000L } ?: 23_220L
                        ptsOffsetUs = lastWrittenPtsUs + stepUs
                    }
                } finally {
                    try {
                        extractor.release()
                    } catch (_: Exception) {
                    }
                }
            }

            if (!muxerStarted || lastWrittenPtsUs < 0L) {
                tempOut.delete()
                return false
            }

            muxer.stop()
            muxer.release()
            muxer = null

            if (outputFile.exists()) outputFile.delete()
            return tempOut.renameTo(outputFile)
        } catch (e: Exception) {
            e.printStackTrace()
            try {
                if (muxerStarted) muxer?.stop()
            } catch (_: Exception) {
            }
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
            tempOut.delete()
            return false
        }
    }
}
