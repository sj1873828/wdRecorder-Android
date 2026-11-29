package org.fossify.voicerecorder.helpers

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.sqrt

data class AudioAnalysisResult(
    val peaks: FloatArray,
    val rmsLevels: FloatArray,
    val durationMs: Long,
    val bucketMs: Long
)

object AudioEditEngine {

    const val BUCKET_MS = 50L
    private const val CODEC_TIMEOUT_US = 10_000L

    private val peakCache = java.util.concurrent.ConcurrentHashMap<String, FloatArray>()

    fun invalidatePeakCache(pathOrUri: String) {
        if (pathOrUri.isNotBlank()) {
            peakCache.remove(pathOrUri)
        }
    }

    fun extractQuickWaveformPeaks(context: Context, pathOrUri: String, targetBars: Int = 88): FloatArray {
        if (pathOrUri.isBlank()) return FloatArray(targetBars) { 0.35f }
        peakCache[pathOrUri]?.let { return it }

        val file = if (pathOrUri.startsWith("content://")) {
            try {
                val temp = File(context.cacheDir, "peak_extract_${pathOrUri.hashCode()}.tmp")
                context.contentResolver.openInputStream(Uri.parse(pathOrUri))?.use { input ->
                    FileOutputStream(temp).use { out -> input.copyTo(out) }
                }
                if (temp.exists() && temp.length() > 0L) temp else null
            } catch (_: Exception) {
                null
            }
        } else {
            File(pathOrUri).takeIf { it.exists() && it.length() > 0L }
        } ?: return FloatArray(targetBars) { 0.35f }

        val analysis = try {
            analyzeAudioFile(file)
        } catch (_: Exception) {
            null
        }

        val sourcePeaks = analysis?.peaks ?: FloatArray(targetBars) { 0.35f }
        val resampled = if (sourcePeaks.size == targetBars) {
            sourcePeaks
        } else {
            FloatArray(targetBars) { idx ->
                val srcIdx = ((idx.toFloat() / targetBars) * sourcePeaks.lastIndex).toInt().coerceIn(0, sourcePeaks.lastIndex)
                sourcePeaks[srcIdx]
            }
        }
        peakCache[pathOrUri] = resampled
        return resampled
    }

    fun resolveExtensionType(pathOrTitle: String): Int {
        val lower = pathOrTitle.lowercase()
        return when {
            lower.endsWith(".mp3") -> EXTENSION_MP3
            lower.endsWith(".ogg") || lower.endsWith(".opus") -> EXTENSION_OGG
            else -> EXTENSION_M4A
        }
    }

    fun resolveFileExtension(pathOrTitle: String): String {
        return when (resolveExtensionType(pathOrTitle)) {
            EXTENSION_MP3 -> "mp3"
            EXTENSION_OGG -> "ogg"
            else -> "m4a"
        }
    }

    fun copySourceToWorkingFile(context: Context, sourcePathOrUri: String, destFile: File): Boolean {
        return try {
            destFile.parentFile?.mkdirs()
            if (sourcePathOrUri.startsWith("content://")) {
                val uri = Uri.parse(sourcePathOrUri)
                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(destFile).use { out ->
                        input.copyTo(out)
                        out.flush()
                    }
                } ?: return false
            } else {
                val src = File(sourcePathOrUri)
                if (!src.exists()) return false
                src.copyTo(destFile, overwrite = true)
            }
            destFile.exists() && destFile.length() > 0L
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun saveWorkingFileBack(context: Context, destPathOrUri: String, editedFile: File): Boolean {
        if (!editedFile.exists() || editedFile.length() <= 0L) return false
        return try {
            if (destPathOrUri.startsWith("content://")) {
                val uri = Uri.parse(destPathOrUri)
                val outStream = context.contentResolver.openOutputStream(uri, "wt")
                    ?: context.contentResolver.openOutputStream(uri, "w")
                    ?: return false
                outStream.use { out ->
                    editedFile.inputStream().use { input ->
                        input.copyTo(out)
                        out.flush()
                    }
                }
                true
            } else {
                val targetFile = File(destPathOrUri)
                targetFile.parentFile?.mkdirs()
                val tempDest = File(targetFile.parentFile, "${targetFile.name}.save.tmp")
                editedFile.copyTo(tempDest, overwrite = true)
                if (targetFile.exists() && !targetFile.delete()) {
                    // Fallback overwrite directly if delete fails
                    editedFile.copyTo(targetFile, overwrite = true)
                    tempDest.delete()
                } else if (!tempDest.renameTo(targetFile)) {
                    editedFile.copyTo(targetFile, overwrite = true)
                    tempDest.delete()
                }
                MediaScannerConnection.scanFile(context, arrayOf(targetFile.absolutePath), null, null)
                true
            }
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun getAudioDurationMs(file: File): Long {
        if (!file.exists() || file.length() <= 0L) return 0L
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
            0L
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
    }

    fun analyzeAudioFile(file: File): AudioAnalysisResult {
        val fallbackDurationMs = getAudioDurationMs(file).coerceAtLeast(1000L)
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null

        return try {
            extractor.setDataSource(file.absolutePath)
            var audioTrack = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val trackFormat = extractor.getTrackFormat(i)
                val mime = trackFormat.getString(MediaFormat.KEY_MIME)
                if (mime?.startsWith("audio/") == true) {
                    audioTrack = i
                    format = trackFormat
                    break
                }
            }

            if (audioTrack < 0 || format == null) {
                return createFallbackAnalysis(fallbackDurationMs)
            }

            val mime = format.getString(MediaFormat.KEY_MIME) ?: return createFallbackAnalysis(fallbackDurationMs)
            val durationFromFormatMs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                (format.getLong(MediaFormat.KEY_DURATION) / 1000L).coerceAtLeast(fallbackDurationMs)
            } else {
                fallbackDurationMs
            }

            extractor.selectTrack(audioTrack)
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            var sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                format.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
            } else {
                48000
            }
            var channelCount = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
            } else {
                1
            }
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT

            val peaksList = ArrayList<Float>((durationFromFormatMs / BUCKET_MS).toInt() + 16)
            val rmsList = ArrayList<Float>((durationFromFormatMs / BUCKET_MS).toInt() + 16)

            var bucketTargetFrames = ((sampleRate * BUCKET_MS) / 1000L).toInt().coerceAtLeast(1)
            var framesInBucket = 0
            var channelAccum = 0
            var bucketPeak = 0f
            var bucketSumSq = 0.0

            fun flushBucket() {
                if (framesInBucket <= 0) return
                val rms = sqrt(bucketSumSq / framesInBucket).toFloat().coerceIn(0f, 1f)
                val peak = bucketPeak.coerceIn(0f, 1f)
                peaksList.add(peak)
                rmsList.add(rms)
                framesInBucket = 0
                bucketPeak = 0f
                bucketSumSq = 0.0
            }

            fun pushMonoNormalizedSample(norm: Float) {
                val absVal = abs(norm).coerceIn(0f, 1f)
                if (absVal > bucketPeak) bucketPeak = absVal
                bucketSumSq += (absVal * absVal).toDouble()
                framesInBucket++
                if (framesInBucket >= bucketTargetFrames) {
                    flushBucket()
                }
            }

            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var currentFrameAbs = 0f

            while (!outputDone) {
                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                    if (inIndex >= 0) {
                        val inBuf = codec.getInputBuffer(inIndex)
                        if (inBuf != null) {
                            inBuf.clear()
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(
                                    inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                val pts = extractor.sampleTime.coerceAtLeast(0L)
                                codec.queueInputBuffer(inIndex, 0, sampleSize, pts, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIndex = codec.dequeueOutputBuffer(bufferInfo, CODEC_TIMEOUT_US)
                when {
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFormat = codec.outputFormat
                        if (outFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
                        }
                        if (outFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channelCount = outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                            outFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)
                        ) {
                            pcmEncoding = outFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                        bucketTargetFrames = ((sampleRate * BUCKET_MS) / 1000L).toInt().coerceAtLeast(1)
                    }

                    outIndex >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIndex)
                        if (outBuf != null && bufferInfo.size > 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            outBuf.order(ByteOrder.LITTLE_ENDIAN)

                            if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                                val floatBuf = outBuf.asFloatBuffer()
                                while (floatBuf.hasRemaining()) {
                                    val v = abs(floatBuf.get())
                                    if (v > currentFrameAbs) currentFrameAbs = v
                                    channelAccum++
                                    if (channelAccum >= channelCount) {
                                        pushMonoNormalizedSample(currentFrameAbs)
                                        currentFrameAbs = 0f
                                        channelAccum = 0
                                    }
                                }
                            } else {
                                val shortBuf = outBuf.asShortBuffer()
                                while (shortBuf.hasRemaining()) {
                                    val s = abs(shortBuf.get().toInt()) / 32768f
                                    if (s > currentFrameAbs) currentFrameAbs = s
                                    channelAccum++
                                    if (channelAccum >= channelCount) {
                                        pushMonoNormalizedSample(currentFrameAbs)
                                        currentFrameAbs = 0f
                                        channelAccum = 0
                                    }
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }

            if (framesInBucket > 0) {
                flushBucket()
            }

            if (peaksList.isEmpty()) {
                return createFallbackAnalysis(durationFromFormatMs)
            }

            val totalDecodedMs = maxOf(durationFromFormatMs, peaksList.size * BUCKET_MS)
            // Visually boost peaks slightly with sqrt compression so quiet voice detail reads clearly
            val visualPeaks = FloatArray(peaksList.size) { idx ->
                val raw = peaksList[idx]
                if (raw < 0.008f) 0.05f else sqrt(raw.toDouble()).toFloat().coerceIn(0.06f, 1f)
            }

            AudioAnalysisResult(
                peaks = visualPeaks,
                rmsLevels = rmsList.toFloatArray(),
                durationMs = totalDecodedMs,
                bucketMs = BUCKET_MS
            )
        } catch (e: Exception) {
            e.printStackTrace()
            createFallbackAnalysis(fallbackDurationMs)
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

    private fun createFallbackAnalysis(durationMs: Long): AudioAnalysisResult {
        val count = ceil(durationMs / BUCKET_MS.toDouble()).toInt().coerceAtLeast(20)
        val peaks = FloatArray(count) { 0.35f }
        val rms = FloatArray(count) { 0.1f }
        return AudioAnalysisResult(peaks, rms, durationMs, BUCKET_MS)
    }

    private fun computeAdaptiveSilenceThreshold(rmsLevels: FloatArray): Float {
        if (rmsLevels.isEmpty()) return 0.022f
        val sorted = rmsLevels.copyOf()
        sorted.sort()
        val p15 = sorted[((sorted.size - 1) * 0.15).toInt()]
        val p85 = sorted[((sorted.size - 1) * 0.85).toInt()]
        val spread = (p85 - p15).coerceAtLeast(0f)
        return maxOf(0.015f, minOf(0.085f, p15 * 2.1f + spread * 0.085f))
    }

    fun detectEdgeTrimRanges(analysis: AudioAnalysisResult): List<LongRange> {
        val rms = analysis.rmsLevels
        if (rms.size < 6 || analysis.durationMs < 800L) return emptyList()

        val threshold = computeAdaptiveSilenceThreshold(rms)
        val isActive = BooleanArray(rms.size) { idx -> rms[idx] >= threshold }

        // Find first speech bucket (require >= 2 active buckets within 5-bucket lookahead)
        var firstSpeechIdx = -1
        for (i in isActive.indices) {
            if (!isActive[i]) continue
            var hits = 0
            val lookEnd = (i + 4).coerceAtMost(isActive.lastIndex)
            for (j in i..lookEnd) {
                if (isActive[j]) hits++
            }
            if (hits >= 2) {
                firstSpeechIdx = i
                break
            }
        }

        // Find last speech bucket
        var lastSpeechIdx = -1
        for (i in isActive.lastIndex downTo 0) {
            if (!isActive[i]) continue
            var hits = 0
            val lookStart = (i - 4).coerceAtLeast(0)
            for (j in lookStart..i) {
                if (isActive[j]) hits++
            }
            if (hits >= 2) {
                lastSpeechIdx = i
                break
            }
        }

        if (firstSpeechIdx < 0 || lastSpeechIdx <= firstSpeechIdx) return emptyList()

        val startMs = ((firstSpeechIdx * analysis.bucketMs) - 140L).coerceAtLeast(0L)
        val endMs = (((lastSpeechIdx + 1) * analysis.bucketMs) + 180L).coerceAtMost(analysis.durationMs)

        if (endMs - startMs < 400L) return emptyList()
        val trimmedAtStart = startMs >= 200L
        val trimmedAtEnd = (analysis.durationMs - endMs) >= 200L
        if (!trimmedAtStart && !trimmedAtEnd) return emptyList()

        return listOf(startMs..endMs)
    }

    fun detectInterWordTrimRanges(
        analysis: AudioAnalysisResult,
        maxSilenceMs: Long
    ): List<LongRange> {
        val rms = analysis.rmsLevels
        val totalMs = analysis.durationMs
        if (rms.size < 8 || totalMs < 1000L) return emptyList()

        val bucketMs = analysis.bucketMs
        val threshold = computeAdaptiveSilenceThreshold(rms)
        val isSilent = BooleanArray(rms.size) { idx -> rms[idx] < threshold }

        // Smooth out single-bucket micro-glitches (< 50ms spikes inside silence)
        val smoothedSilent = isSilent.copyOf()
        for (i in 1 until isSilent.lastIndex) {
            if (isSilent[i - 1] && !isSilent[i] && isSilent[i + 1]) {
                smoothedSilent[i] = true
            }
        }

        val minGapBucketsToTrim = ((maxSilenceMs + 100L) / bucketMs).toInt().coerceAtLeast(3)
        val keepEachSideMs = (maxSilenceMs / 2L).coerceAtLeast(40L)

        val cuts = ArrayList<LongRange>()
        var idx = 0
        while (idx < smoothedSilent.size) {
            if (!smoothedSilent[idx]) {
                idx++
                continue
            }
            val runStart = idx
            while (idx < smoothedSilent.size && smoothedSilent[idx]) {
                idx++
            }
            val runEnd = idx // exclusive
            val isBetweenSpeech = runStart > 0 && runEnd < smoothedSilent.size
            if (isBetweenSpeech && (runEnd - runStart) >= minGapBucketsToTrim) {
                val gapStartMs = runStart * bucketMs
                val gapEndMs = (runEnd * bucketMs).coerceAtMost(totalMs)
                val cutStartMs = gapStartMs + keepEachSideMs
                val cutEndMs = gapEndMs - keepEachSideMs
                if (cutEndMs - cutStartMs >= 80L) {
                    cuts.add(cutStartMs..cutEndMs)
                }
            }
        }

        if (cuts.isEmpty()) return emptyList()
        return invertCutRangesToKeepRanges(cuts, totalMs)
    }

    fun detectAutoSilenceOmissionRanges(
        analysis: AudioAnalysisResult,
        minSilenceMsToOmit: Long = 900L,
        keepPadMs: Long = 160L
    ): List<LongRange> {
        val rms = analysis.rmsLevels
        val totalMs = analysis.durationMs
        if (rms.size < 8 || totalMs < 1000L) return emptyList()

        val bucketMs = analysis.bucketMs
        val threshold = computeAdaptiveSilenceThreshold(rms).coerceAtLeast(0.016f)
        val isSilent = BooleanArray(rms.size) { idx -> rms[idx] < threshold }

        // Smooth single-bucket micro-glitches inside silence
        val smoothedSilent = isSilent.copyOf()
        for (i in 1 until isSilent.lastIndex) {
            if (isSilent[i - 1] && !isSilent[i] && isSilent[i + 1]) {
                smoothedSilent[i] = true
            }
        }

        val minRunBuckets = ((minSilenceMsToOmit) / bucketMs).toInt().coerceAtLeast(4)
        val cuts = ArrayList<LongRange>()
        var idx = 0
        while (idx < smoothedSilent.size) {
            if (!smoothedSilent[idx]) {
                idx++
                continue
            }
            val runStart = idx
            while (idx < smoothedSilent.size && smoothedSilent[idx]) {
                idx++
            }
            val runEnd = idx
            if (runEnd - runStart >= minRunBuckets) {
                val gapStartMs = runStart * bucketMs
                val gapEndMs = (runEnd * bucketMs).coerceAtMost(totalMs)
                val cutStartMs = if (runStart == 0) 0L else gapStartMs + keepPadMs
                val cutEndMs = if (runEnd == smoothedSilent.size) totalMs else gapEndMs - keepPadMs
                if (cutEndMs - cutStartMs >= 250L) {
                    cuts.add(cutStartMs..cutEndMs)
                }
            }
        }

        if (cuts.isEmpty()) return emptyList()
        val keeps = invertCutRangesToKeepRanges(cuts, totalMs)
        // If entire audio was silence, return empty so caller avoids producing an empty invalid file
        if (keeps.isEmpty()) return emptyList()
        return keeps
    }

    fun invertCutRangesToKeepRanges(cutRanges: List<LongRange>, totalDurationMs: Long): List<LongRange> {
        if (totalDurationMs <= 0L) return emptyList()
        val sortedCuts = cutRanges
            .map { (it.first.coerceIn(0L, totalDurationMs))..(it.last.coerceIn(0L, totalDurationMs)) }
            .filter { it.last > it.first }
            .sortedBy { it.first }

        if (sortedCuts.isEmpty()) return listOf(0L..totalDurationMs)

        val mergedCuts = ArrayList<LongRange>()
        for (cut in sortedCuts) {
            val last = mergedCuts.lastOrNull()
            if (last != null && cut.first <= last.last + 20L) {
                mergedCuts[mergedCuts.lastIndex] = last.first..maxOf(last.last, cut.last)
            } else {
                mergedCuts.add(cut)
            }
        }

        val keeps = ArrayList<LongRange>()
        var cursor = 0L
        for (cut in mergedCuts) {
            if (cut.first - cursor >= 120L) {
                keeps.add(cursor..cut.first)
            }
            cursor = cut.last
        }
        if (totalDurationMs - cursor >= 120L) {
            keeps.add(cursor..totalDurationMs)
        }
        return keeps
    }

    fun remapBookmarksForKeptRanges(
        bookmarksMs: List<Long>,
        keepRanges: List<LongRange>
    ): List<Long> {
        if (bookmarksMs.isEmpty() || keepRanges.isEmpty()) return emptyList()
        val remapped = ArrayList<Long>()
        var outOffset = 0L
        for (range in keepRanges) {
            val len = (range.last - range.first).coerceAtLeast(0L)
            for (bm in bookmarksMs) {
                if (bm in range.first..range.last) {
                    remapped.add(outOffset + (bm - range.first))
                }
            }
            outOffset += len
        }
        return remapped.distinct().sorted()
    }

    fun renderKeepRangesToFile(
        sourceFile: File,
        keepRangesMs: List<LongRange>,
        outputFile: File,
        extension: Int
    ): Boolean {
        if (!sourceFile.exists() || sourceFile.length() <= 0L) return false
        val validRanges = keepRangesMs
            .map { it.first.coerceAtLeast(0L)..it.last.coerceAtLeast(0L) }
            .filter { it.last - it.first >= 120L }
            .sortedBy { it.first }

        if (validRanges.isEmpty()) return false
        outputFile.parentFile?.mkdirs()

        return if (extension == EXTENSION_MP3) {
            renderMp3Ranges(sourceFile, validRanges, outputFile)
        } else {
            renderMuxedRanges(sourceFile, validRanges, outputFile, extension)
        }
    }

    private fun renderMp3Ranges(
        sourceFile: File,
        keepRangesMs: List<LongRange>,
        outputFile: File
    ): Boolean {
        val tempOut = File(outputFile.parentFile, "${outputFile.name}.mp3edit.tmp")
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(sourceFile.absolutePath)
            var durationUs = 0L
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                    durationUs = fmt.getLong(MediaFormat.KEY_DURATION)
                    break
                }
            }
            if (durationUs <= 0L) {
                val durMs = getAudioDurationMs(sourceFile)
                if (durMs <= 0L) return false
                durationUs = durMs * 1000L
            }

            val totalBytes = sourceFile.length()
            RandomAccessFile(sourceFile, "r").use { raf ->
                FileOutputStream(tempOut).use { out ->
                    val copyBuf = ByteArray(16 * 1024)
                    for (range in keepRangesMs) {
                        val startRatio = ((range.first * 1000.0) / durationUs).coerceIn(0.0, 1.0)
                        val endRatio = ((range.last * 1000.0) / durationUs).coerceIn(0.0, 1.0)
                        var startByte = alignMp3FrameOffset(raf, (totalBytes * startRatio).toLong(), totalBytes)
                        if (range.first == 0L) startByte = 0L
                        val endByte = alignMp3FrameOffset(raf, (totalBytes * endRatio).toLong(), totalBytes)
                            .coerceIn(startByte, totalBytes)

                        var remaining = endByte - startByte
                        if (remaining <= 0L) continue
                        raf.seek(startByte)
                        while (remaining > 0L) {
                            val toRead = minOf(copyBuf.size.toLong(), remaining).toInt()
                            val read = raf.read(copyBuf, 0, toRead)
                            if (read <= 0) break
                            out.write(copyBuf, 0, read)
                            remaining -= read
                        }
                    }
                    out.flush()
                }
            }

            if (!tempOut.exists() || tempOut.length() <= 0L) {
                tempOut.delete()
                return false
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

    private fun alignMp3FrameOffset(raf: RandomAccessFile, targetByte: Long, totalBytes: Long): Long {
        val clamped = targetByte.coerceIn(0L, totalBytes)
        if (clamped <= 4L || clamped >= totalBytes - 2L) return clamped
        val searchStart = (clamped - 4096L).coerceAtLeast(0L)
        val len = (clamped - searchStart).toInt()
        if (len < 2) return clamped
        val buf = ByteArray(len)
        raf.seek(searchStart)
        raf.readFully(buf)
        for (idx in len - 2 downTo 0) {
            if ((buf[idx].toInt() and 0xFF) == 0xFF &&
                (buf[idx + 1].toInt() and 0xE0) == 0xE0
            ) {
                return searchStart + idx
            }
        }
        return clamped
    }

    @SuppressLint("InlinedApi")
    private fun renderMuxedRanges(
        sourceFile: File,
        keepRangesMs: List<LongRange>,
        outputFile: File,
        extension: Int
    ): Boolean {
        val tempOut = File(outputFile.parentFile, "${outputFile.name}.muxedit.tmp")
        if (tempOut.exists()) tempOut.delete()

        val muxerFormat = if (extension == EXTENSION_OGG && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG
        } else {
            MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
        }

        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        return try {
            extractor.setDataSource(sourceFile.absolutePath)
            var audioTrack = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME)
                if (mime?.startsWith("audio/") == true) {
                    audioTrack = i
                    audioFormat = fmt
                    break
                }
            }
            if (audioTrack < 0 || audioFormat == null) return false
            extractor.selectTrack(audioTrack)

            muxer = MediaMuxer(tempOut.absolutePath, muxerFormat)
            val muxerTrack = muxer.addTrack(audioFormat)
            muxer.start()
            muxerStarted = true

            var buffer = ByteBuffer.allocate(256 * 1024)
            val bufferInfo = MediaCodec.BufferInfo()
            var ptsOffsetUs = 0L
            var lastWrittenPtsUs = -1L

            for (range in keepRangesMs) {
                val startUs = range.first * 1000L
                val endUs = range.last * 1000L

                extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                var rangeBaseUs = -1L
                var prevSampleUs = -1L
                var lastStepUs = 21_333L
                var wroteRange = false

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
                    if (sampleTimeUs < 0L) {
                        if (!extractor.advance()) break
                        continue
                    }

                    if (sampleTimeUs > endUs) break

                    if (sampleTimeUs + 30_000L >= startUs) {
                        if (rangeBaseUs < 0L) {
                            rangeBaseUs = sampleTimeUs
                        }
                        if (prevSampleUs >= 0L) {
                            val diff = sampleTimeUs - prevSampleUs
                            if (diff in 4_000L..100_000L) {
                                lastStepUs = diff
                            }
                        }
                        prevSampleUs = sampleTimeUs

                        var outPtsUs = ptsOffsetUs + (sampleTimeUs - rangeBaseUs).coerceAtLeast(0L)
                        if (outPtsUs <= lastWrittenPtsUs) {
                            outPtsUs = lastWrittenPtsUs + 1L
                        }
                        lastWrittenPtsUs = outPtsUs

                        val sampleFlags = extractor.sampleFlags
                        val codecFlags = if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                            MediaCodec.BUFFER_FLAG_KEY_FRAME
                        } else {
                            0
                        }
                        bufferInfo.set(0, sampleSize, outPtsUs, codecFlags)
                        muxer.writeSampleData(muxerTrack, buffer, bufferInfo)
                        wroteRange = true
                    }

                    if (!extractor.advance()) break
                }

                if (wroteRange) {
                    ptsOffsetUs = lastWrittenPtsUs + lastStepUs
                }
            }

            if (lastWrittenPtsUs < 0L) {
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
}
