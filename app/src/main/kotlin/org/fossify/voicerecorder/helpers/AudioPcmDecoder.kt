package org.fossify.voicerecorder.helpers

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

object AudioPcmDecoder {

    const val TARGET_SAMPLE_RATE = 16000
    private const val CODEC_TIMEOUT_US = 10_000L

    fun decodeTo16kMonoFloat(
        context: Context,
        sourcePathOrUri: String,
        trimSilences: Boolean = false
    ): FloatArray {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            if (sourcePathOrUri.startsWith("content://")) {
                extractor.setDataSource(context, Uri.parse(sourcePathOrUri), null)
            } else {
                extractor.setDataSource(sourcePathOrUri)
            }

            var audioTrack = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val tf = extractor.getTrackFormat(i)
                val mime = tf.getString(MediaFormat.KEY_MIME)
                if (mime?.startsWith("audio/") == true) {
                    audioTrack = i
                    format = tf
                    break
                }
            }
            if (audioTrack < 0 || format == null) return FloatArray(0)

            val mime = format.getString(MediaFormat.KEY_MIME) ?: return FloatArray(0)
            extractor.selectTrack(audioTrack)
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            var sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                format.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
            } else {
                44100
            }
            var channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
            } else {
                1
            }
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT

            val chunks = ArrayList<FloatArray>()
            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            inBuf.clear()
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(
                                    inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                val pts = extractor.sampleTime.coerceAtLeast(0L)
                                codec.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, CODEC_TIMEOUT_US)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                            outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)
                        ) {
                            pcmEncoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                    }

                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && bufferInfo.size > 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            outBuf.order(ByteOrder.LITTLE_ENDIAN)
                            val mono = extractMonoChunk(outBuf, channels, pcmEncoding)
                            if (mono.isNotEmpty()) {
                                val resampled = if (sampleRate == TARGET_SAMPLE_RATE) {
                                    mono
                                } else {
                                    resampleLinear(mono, sampleRate, TARGET_SAMPLE_RATE)
                                }
                                chunks.add(resampled)
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }

            var totalLen = 0
            for (c in chunks) totalLen += c.size
            val fullPcm = FloatArray(totalLen)
            var offset = 0
            for (c in chunks) {
                System.arraycopy(c, 0, fullPcm, offset, c.size)
                offset += c.size
            }

            return if (trimSilences && fullPcm.size > TARGET_SAMPLE_RATE) {
                trimSilentWindows(fullPcm, TARGET_SAMPLE_RATE)
            } else {
                fullPcm
            }
        } finally {
            try {
                codec?.stop()
            } catch (_: Exception) {
            }
            try {
                codec?.release()
            } catch (_: Exception) {
            }
            try {
                extractor.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun extractMonoChunk(
        buf: ByteBuffer,
        channels: Int,
        pcmEncoding: Int
    ): FloatArray {
        return if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
            val fb = buf.asFloatBuffer()
            val totalFloats = fb.remaining()
            val frames = totalFloats / channels
            if (frames <= 0) return FloatArray(0)
            val out = FloatArray(frames)
            for (i in 0 until frames) {
                var sum = 0f
                for (c in 0 until channels) {
                    sum += fb.get()
                }
                out[i] = (sum / channels).coerceIn(-1f, 1f)
            }
            out
        } else {
            val sb = buf.asShortBuffer()
            val totalShorts = sb.remaining()
            val frames = totalShorts / channels
            if (frames <= 0) return FloatArray(0)
            val out = FloatArray(frames)
            for (i in 0 until frames) {
                var sum = 0f
                for (c in 0 until channels) {
                    sum += sb.get() / 32768f
                }
                out[i] = (sum / channels).coerceIn(-1f, 1f)
            }
            out
        }
    }

    private fun resampleLinear(input: FloatArray, srcRate: Int, dstRate: Int): FloatArray {
        if (input.isEmpty() || srcRate <= 0 || srcRate == dstRate) return input
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        val outLen = ((input.size / ratio).toInt()).coerceAtLeast(1)
        val out = FloatArray(outLen)
        val maxIdx = input.size - 1
        for (i in 0 until outLen) {
            val srcPos = i * ratio
            val idx0 = srcPos.toInt().coerceIn(0, maxIdx)
            val idx1 = (idx0 + 1).coerceAtMost(maxIdx)
            val frac = (srcPos - idx0).toFloat()
            out[i] = input[idx0] + (input[idx1] - input[idx0]) * frac
        }
        return out
    }

    private fun trimSilentWindows(pcm: FloatArray, sampleRate: Int): FloatArray {
        val winSize = (sampleRate * 50) / 1000 // 50ms windows
        val numWin = pcm.size / winSize
        if (numWin < 8) return pcm

        val rms = FloatArray(numWin)
        for (w in 0 until numWin) {
            val start = w * winSize
            var sumSq = 0.0
            for (i in start until start + winSize) {
                val v = pcm[i]
                sumSq += (v * v).toDouble()
            }
            rms[w] = sqrt(sumSq / winSize).toFloat()
        }

        val sorted = rms.copyOf().apply { sort() }
        val p15 = sorted[((sorted.size - 1) * 0.15).toInt()]
        val p85 = sorted[((sorted.size - 1) * 0.85).toInt()]
        val threshold = maxOf(0.012f, minOf(0.065f, p15 * 2.0f + (p85 - p15).coerceAtLeast(0f) * 0.08f))

        val keepWin = BooleanArray(numWin)
        val padWindows = 4 // 200ms padding each side
        for (w in 0 until numWin) {
            if (rms[w] >= threshold) {
                val from = (w - padWindows).coerceAtLeast(0)
                val to = (w + padWindows).coerceAtMost(numWin - 1)
                for (k in from..to) keepWin[k] = true
            }
        }

        var keptWindows = 0
        for (b in keepWin) if (b) keptWindows++
        if (keptWindows < 4) return pcm
        if (keptWindows == numWin) return pcm

        val tailStart = numWin * winSize
        val tailCount = if (keepWin.last()) pcm.size - tailStart else 0
        val result = FloatArray(keptWindows * winSize + tailCount)
        var dst = 0
        for (w in 0 until numWin) {
            if (keepWin[w]) {
                System.arraycopy(pcm, w * winSize, result, dst, winSize)
                dst += winSize
            }
        }
        if (tailCount > 0) {
            System.arraycopy(pcm, tailStart, result, dst, tailCount)
        }
        return result
    }

    fun writePcm16kWav(samples: FloatArray, outFile: File, sampleRate: Int = TARGET_SAMPLE_RATE) {
        outFile.parentFile?.mkdirs()
        val dataByteLen = samples.size * 2
        val totalDataLen = 36 + dataByteLen

        BufferedOutputStream(FileOutputStream(outFile)).use { bos ->
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray(Charsets.US_ASCII))
            header.putInt(totalDataLen)
            header.put("WAVE".toByteArray(Charsets.US_ASCII))
            header.put("fmt ".toByteArray(Charsets.US_ASCII))
            header.putInt(16) // PCM fmt chunk size
            header.putShort(1) // PCM format
            header.putShort(1) // Mono
            header.putInt(sampleRate)
            header.putInt(sampleRate * 2) // Byte rate
            header.putShort(2) // Block align
            header.putShort(16) // Bits per sample
            header.put("data".toByteArray(Charsets.US_ASCII))
            header.putInt(dataByteLen)
            bos.write(header.array())

            val pcmBuf = ByteBuffer.allocate(16384).order(ByteOrder.LITTLE_ENDIAN)
            for (sample in samples) {
                val clamped = (sample * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                if (pcmBuf.remaining() < 2) {
                    bos.write(pcmBuf.array(), 0, pcmBuf.position())
                    pcmBuf.clear()
                }
                pcmBuf.putShort(clamped)
            }
            if (pcmBuf.position() > 0) {
                bos.write(pcmBuf.array(), 0, pcmBuf.position())
            }
            bos.flush()
        }
    }
}
