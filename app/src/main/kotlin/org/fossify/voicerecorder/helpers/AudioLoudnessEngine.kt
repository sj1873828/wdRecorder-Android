package org.fossify.voicerecorder.helpers

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import com.naman14.androidlame.LameBuilder
import org.fossify.voicerecorder.extensions.config
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tanh

object AudioLoudnessEngine {

    private const val CODEC_TIMEOUT_US = 10_000L
    private const val LIMITER_KNEE = 0.72f
    private const val LIMITER_CEILING = 0.89125f // -1.0 dBFS headroom prevents clipping/distortion
    private const val MIN_ACTIVE_RMS = 0.0025f
    private const val MAX_BOOST_LINEAR = 12.5f     // ~ +22 dB max boost
    private const val MIN_GAIN_LINEAR = 0.12f      // ~ -18.4 dB max attenuation
    private val OPUS_VALID_RATES = intArrayOf(8000, 12000, 16000, 24000, 48000)

    enum class LoudnessMode {
        NORMALIZE_RMS,
        DYNAMIC_AGC
    }

    data class TrackLoudnessResult(
        val activeRms: Float,
        val peak: Float,
        val noiseFloorRms: Float,
        val recommendedGain: Float,
        val sampleRate: Int,
        val channelCount: Int,
        val bitrateBps: Int,
        val durationUs: Long
    )

    fun dbToLinear(db: Float): Float {
        return 10.0.pow(db.toDouble() / 20.0).toFloat()
    }

    /**
     * Smooth soft-knee brickwall limiter below -1.0 dBFS so peaks never clip or distort.
     */
    fun softLimitSample(sample: Float): Float {
        val absVal = abs(sample)
        if (absVal <= LIMITER_KNEE) return sample
        val headroom = LIMITER_CEILING - LIMITER_KNEE
        val excess = (absVal - LIMITER_KNEE) / headroom
        val limited = LIMITER_KNEE + headroom * tanh(excess.toDouble()).toFloat()
        return if (sample >= 0f) limited else -limited
    }

    /**
     * Pass 1: Measures active speech/music RMS (ignoring silent gaps), true sample peak,
     * noise floor, and computes the linear gain needed to reach [targetDb].
     */
    fun measureTrackLoudness(
        context: Context,
        pathOrUri: String,
        targetDb: Float,
        isCancelled: () -> Boolean = { false }
    ): TrackLoudnessResult {
        val clampedDb = targetDb.coerceIn(-24.0f, -6.0f)
        val targetRms = dbToLinear(clampedDb)

        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var sampleRate = DEFAULT_SAMPLING_RATE
        var channelCount = 1
        var bitrateBps = 128_000
        var durationUs = 0L
        var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT

        return try {
            if (pathOrUri.startsWith("content://")) {
                extractor.setDataSource(context, Uri.parse(pathOrUri), null)
            } else {
                extractor.setDataSource(pathOrUri)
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
            if (audioTrack < 0 || format == null) {
                return fallbackResult(sampleRate, channelCount, bitrateBps)
            }
            val mime = format.getString(MediaFormat.KEY_MIME)
                ?: return fallbackResult(sampleRate, channelCount, bitrateBps)

            if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
            }
            if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                channelCount = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
            }
            if (format.containsKey(MediaFormat.KEY_BIT_RATE)) {
                bitrateBps = format.getInteger(MediaFormat.KEY_BIT_RATE).coerceIn(32_000, 320_000)
            }
            if (format.containsKey(MediaFormat.KEY_DURATION)) {
                durationUs = format.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(0L)
            }

            extractor.selectTrack(audioTrack)
            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(format, null, null, 0)
                start()
            }

            val windowMeanSquares = ArrayList<Float>(1024)
            val windowRmsList = ArrayList<Float>(1024)
            var windowFramesTarget = ((sampleRate * 50L) / 1000L).toInt().coerceAtLeast(1)
            var framesInWindow = 0
            var windowSumSq = 0.0
            var overallPeak = 0f

            var chAccum = 0
            var frameSumSq = 0.0

            fun flushWindow() {
                if (framesInWindow <= 0) return
                val meanSq = (windowSumSq / framesInWindow).toFloat()
                windowMeanSquares.add(meanSq)
                windowRmsList.add(sqrt(meanSq.toDouble()).toFloat())
                framesInWindow = 0
                windowSumSq = 0.0
            }

            fun pushChannelSample(norm: Float) {
                val a = abs(norm).coerceIn(0f, 1.5f)
                if (a > overallPeak) overallPeak = a
                frameSumSq += (norm * norm).toDouble()
                chAccum++
                if (chAccum >= channelCount) {
                    windowSumSq += frameSumSq / channelCount
                    frameSumSq = 0.0
                    chAccum = 0
                    framesInWindow++
                    if (framesInWindow >= windowFramesTarget) {
                        flushWindow()
                    }
                }
            }

            val bufInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false

            while (!outputDone && !isCancelled()) {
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

                val outIdx = codec.dequeueOutputBuffer(bufInfo, CODEC_TIMEOUT_US)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channelCount = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                            outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)
                        ) {
                            pcmEncoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                        windowFramesTarget = ((sampleRate * 50L) / 1000L).toInt().coerceAtLeast(1)
                    }

                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && bufInfo.size > 0) {
                            outBuf.position(bufInfo.offset)
                            outBuf.limit(bufInfo.offset + bufInfo.size)
                            outBuf.order(ByteOrder.LITTLE_ENDIAN)
                            if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                                val fb = outBuf.asFloatBuffer()
                                while (fb.hasRemaining()) {
                                    pushChannelSample(fb.get())
                                }
                            } else {
                                val sb = outBuf.asShortBuffer()
                                while (sb.hasRemaining()) {
                                    pushChannelSample(sb.get() / 32768f)
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }

            if (framesInWindow > 0) flushWindow()

            if (windowRmsList.isEmpty()) {
                return fallbackResult(sampleRate, channelCount, bitrateBps, durationUs)
            }

            val sortedRms = windowRmsList.toFloatArray().apply { sort() }
            val noiseFloorRms = sortedRms[((sortedRms.size - 1) * 0.15f).toInt()]
                .coerceIn(0.0008f, 0.025f)
            val peakWindowRms = sortedRms.last()
            val gate = max(MIN_ACTIVE_RMS, peakWindowRms * 0.08f)

            var activeSumSq = 0.0
            var activeCount = 0
            for (i in windowRmsList.indices) {
                if (windowRmsList[i] >= gate) {
                    activeSumSq += windowMeanSquares[i].toDouble()
                    activeCount++
                }
            }

            val activeRms = if (activeCount > 0) {
                sqrt(activeSumSq / activeCount).toFloat()
            } else {
                var allSum = 0.0
                for (m in windowMeanSquares) allSum += m.toDouble()
                sqrt(allSum / windowMeanSquares.size).toFloat()
            }

            val recommendedGain = if (activeRms <= 1e-5f) {
                1.0f
            } else {
                (targetRms / activeRms).coerceIn(MIN_GAIN_LINEAR, MAX_BOOST_LINEAR)
            }

            TrackLoudnessResult(
                activeRms = activeRms,
                peak = overallPeak,
                noiseFloorRms = noiseFloorRms,
                recommendedGain = recommendedGain,
                sampleRate = sampleRate,
                channelCount = channelCount,
                bitrateBps = bitrateBps,
                durationUs = durationUs
            )
        } catch (e: Exception) {
            DiagnosticLogger.logWarning(
                context,
                "AudioLoudnessEngine",
                "Fallback loudness gain for $pathOrUri",
                e
            )
            fallbackResult(sampleRate, channelCount, bitrateBps, durationUs)
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    private fun fallbackResult(
        sampleRate: Int,
        channelCount: Int,
        bitrateBps: Int,
        durationUs: Long = 0L
    ): TrackLoudnessResult {
        return TrackLoudnessResult(
            activeRms = 0.15f,
            peak = 0.5f,
            noiseFloorRms = 0.003f,
            recommendedGain = 1.0f,
            sampleRate = sampleRate,
            channelCount = channelCount,
            bitrateBps = bitrateBps,
            durationUs = durationUs
        )
    }

    /**
     * Real-time streaming Dynamic Compressor + Automatic Gain Control (AGC).
     * Keeps perceived voice volume uniform even when speaker volume rises or drops,
     * with noise-floor gating so silences stay clean and a -1.0 dBFS soft limiter.
     */
    class StreamingAgcProcessor(
        targetDb: Float,
        sampleRate: Int,
        baseGain: Float,
        noiseFloorRms: Float
    ) {
        private val targetRms = dbToLinear(targetDb.coerceIn(-24.0f, -6.0f))
        private val safeBaseGain = baseGain.coerceIn(0.20f, 6.0f)
        private val gateThreshold = max(noiseFloorRms * 2.4f, 0.0045f)

        private val alphaAttack = (1.0 - exp(-1.0 / (0.025 * sampleRate.coerceAtLeast(8000)))).toFloat()
        private val alphaRelease = (1.0 - exp(-1.0 / (0.420 * sampleRate.coerceAtLeast(8000)))).toFloat()
        private val alphaGainSlew = (1.0 - exp(-1.0 / (0.055 * sampleRate.coerceAtLeast(8000)))).toFloat()

        private var envSq = (max(noiseFloorRms, 0.003f) * max(noiseFloorRms, 0.003f)).toFloat()
        private var currentGain = safeBaseGain.coerceIn(0.25f, 4.0f)

        fun processStereoFrame(left: Float, right: Float): Pair<Float, Float> {
            val instSq = (left * left + right * right) * 0.5f
            val alpha = if (instSq > envSq) alphaAttack else alphaRelease
            envSq += alpha * (instSq - envSq)

            val envRms = sqrt(max(envSq, 1e-10f).toDouble()).toFloat()
            val voiceWeight = ((envRms - gateThreshold * 0.45f) / (gateThreshold * 0.85f))
                .coerceIn(0f, 1f)

            val desiredSpeechGain = (targetRms / max(envRms, gateThreshold)).coerceIn(0.20f, 10.0f)
            val quietGain = minOf(safeBaseGain, 3.0f)
            val desiredGain = quietGain * (1f - voiceWeight) + desiredSpeechGain * voiceWeight

            currentGain += alphaGainSlew * (desiredGain - currentGain)

            val outL = softLimitSample(left * currentGain)
            val outR = softLimitSample(right * currentGain)
            return Pair(outL, outR)
        }
    }

    /**
     * Applies [mode] (Peak/RMS Normalization OR Dynamic Compression + AGC) to [sourceFile]
     * and writes a re-encoded audio file to [outputFile] preserving [extension].
     */
    @SuppressLint("InlinedApi")
    fun processRecordingFile(
        context: Context,
        sourceFile: File,
        outputFile: File,
        extension: Int,
        targetDb: Float = context.config.normalizeTargetDb,
        mode: LoudnessMode = LoudnessMode.DYNAMIC_AGC,
        onProgress: (Int) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ): Result<File> {
        if (!sourceFile.exists() || sourceFile.length() <= 0L) {
            return Result.failure(IllegalArgumentException("Archivo fuente vacío o inexistente"))
        }

        val clampedDb = targetDb.coerceIn(-24.0f, -6.0f)
        val pathStr = sourceFile.absolutePath
        onProgress(2)

        val stats = measureTrackLoudness(context, pathStr, clampedDb, isCancelled)
        if (isCancelled()) return Result.failure(IllegalStateException("Operación cancelada"))
        onProgress(22)

        val targetSampleRate = resolveTargetEncodeSampleRate(stats.sampleRate, extension)
        val outChannels = stats.channelCount.coerceIn(1, 2)
        val outBitrateBps = stats.bitrateBps.coerceIn(64_000, 320_000)

        outputFile.parentFile?.mkdirs()
        val tempFile = File(outputFile.parentFile, "${outputFile.name}.norm.tmp")
        if (tempFile.exists()) tempFile.delete()

        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var sink: FormatEncoderSink? = null

        return try {
            extractor.setDataSource(pathStr)
            var audioTrack = -1
            var inFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val tf = extractor.getTrackFormat(i)
                val mime = tf.getString(MediaFormat.KEY_MIME)
                if (mime?.startsWith("audio/") == true) {
                    audioTrack = i
                    inFormat = tf
                    break
                }
            }
            if (audioTrack < 0 || inFormat == null) {
                return Result.failure(IllegalStateException("No se encontró pista de audio"))
            }
            val inMime = inFormat.getString(MediaFormat.KEY_MIME)
                ?: return Result.failure(IllegalStateException("Formato MIME de audio desconocido"))

            extractor.selectTrack(audioTrack)
            decoder = MediaCodec.createDecoderByType(inMime).apply {
                configure(inFormat, null, null, 0)
                start()
            }

            var decSampleRate = stats.sampleRate
            var decChannels = outChannels
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
            val estTotalFrames = max(
                1L,
                ((stats.durationUs.coerceAtLeast(500_000L) * targetSampleRate) / 1_000_000L)
            )

            sink = createSinkForExtension(
                tempFile = tempFile,
                extension = extension,
                sampleRate = targetSampleRate,
                channels = outChannels,
                bitrateBps = outBitrateBps
            )

            val agc = if (mode == LoudnessMode.DYNAMIC_AGC) {
                StreamingAgcProcessor(
                    targetDb = clampedDb,
                    sampleRate = targetSampleRate,
                    baseGain = stats.recommendedGain,
                    noiseFloorRms = stats.noiseFloorRms
                )
            } else {
                null
            }
            val staticGain = stats.recommendedGain

            var framesProcessed = 0L
            var lastReportedPct = 22
            val bufInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false

            var srcFloatBuf = FloatArray(8192)
            val resampLeft = ShortArray(4096)
            val resampRight = ShortArray(4096)
            var resamplePhase = 0.0

            fun emitStereoFrames(interleaved: FloatArray, frameCount: Int) {
                if (frameCount <= 0) return
                if (decSampleRate == targetSampleRate) {
                    var offset = 0
                    while (offset < frameCount && !isCancelled()) {
                        val n = minOf(4096, frameCount - offset)
                        for (i in 0 until n) {
                            val sIdx = (offset + i) * 2
                            val rawL = interleaved[sIdx]
                            val rawR = interleaved[sIdx + 1]
                            val (procL, procR) = if (agc != null) {
                                agc.processStereoFrame(rawL, rawR)
                            } else {
                                Pair(
                                    softLimitSample(rawL * staticGain),
                                    softLimitSample(rawR * staticGain)
                                )
                            }
                            resampLeft[i] = (procL.coerceIn(-1f, 1f) * 32767f)
                                .roundToInt().coerceIn(-32768, 32767).toShort()
                            resampRight[i] = (procR.coerceIn(-1f, 1f) * 32767f)
                                .roundToInt().coerceIn(-32768, 32767).toShort()
                        }
                        sink.writeFrames(resampLeft, resampRight, n)
                        offset += n
                        framesProcessed += n
                    }
                } else {
                    val step = decSampleRate.toDouble() / targetSampleRate.toDouble()
                    var outCount = 0
                    while (resamplePhase < frameCount && !isCancelled()) {
                        val idx0 = resamplePhase.toInt()
                        val frac = (resamplePhase - idx0).toFloat()
                        val l0 = interleaved[idx0 * 2]
                        val r0 = interleaved[idx0 * 2 + 1]
                        val l1 = if (idx0 + 1 < frameCount) interleaved[(idx0 + 1) * 2] else l0
                        val r1 = if (idx0 + 1 < frameCount) interleaved[(idx0 + 1) * 2 + 1] else r0
                        val rawL = l0 + (l1 - l0) * frac
                        val rawR = r0 + (r1 - r0) * frac
                        val (procL, procR) = if (agc != null) {
                            agc.processStereoFrame(rawL, rawR)
                        } else {
                            Pair(
                                softLimitSample(rawL * staticGain),
                                softLimitSample(rawR * staticGain)
                            )
                        }
                        resampLeft[outCount] = (procL.coerceIn(-1f, 1f) * 32767f)
                            .roundToInt().coerceIn(-32768, 32767).toShort()
                        resampRight[outCount] = (procR.coerceIn(-1f, 1f) * 32767f)
                            .roundToInt().coerceIn(-32768, 32767).toShort()
                        outCount++
                        if (outCount == resampLeft.size) {
                            sink.writeFrames(resampLeft, resampRight, outCount)
                            framesProcessed += outCount
                            outCount = 0
                        }
                        resamplePhase += step
                    }
                    if (outCount > 0) {
                        sink.writeFrames(resampLeft, resampRight, outCount)
                        framesProcessed += outCount
                    }
                    resamplePhase = (resamplePhase - frameCount).coerceAtLeast(0.0)
                }

                val pct = 22 + ((framesProcessed * 76L) / estTotalFrames).toInt().coerceIn(0, 76)
                if (pct != lastReportedPct) {
                    lastReportedPct = pct
                    onProgress(pct)
                }
            }

            while (!outputDone && !isCancelled()) {
                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(CODEC_TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            inBuf.clear()
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                decoder.queueInputBuffer(
                                    inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                val pts = extractor.sampleTime.coerceAtLeast(0L)
                                decoder.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = decoder.dequeueOutputBuffer(bufInfo, CODEC_TIMEOUT_US)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = decoder.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            decSampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            decChannels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                            outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)
                        ) {
                            pcmEncoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                    }

                    outIdx >= 0 -> {
                        val outBuf = decoder.getOutputBuffer(outIdx)
                        if (outBuf != null && bufInfo.size > 0) {
                            outBuf.position(bufInfo.offset)
                            outBuf.limit(bufInfo.offset + bufInfo.size)
                            outBuf.order(ByteOrder.LITTLE_ENDIAN)

                            val frames = if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                                val fb = outBuf.asFloatBuffer()
                                val count = fb.remaining() / decChannels
                                if (count > 0) {
                                    if (srcFloatBuf.size < count * 2) srcFloatBuf = FloatArray(count * 2)
                                    for (f in 0 until count) {
                                        var l = 0f
                                        var r = 0f
                                        for (c in 0 until decChannels) {
                                            val s = fb.get()
                                            when {
                                                decChannels == 1 -> {
                                                    l = s
                                                    r = s
                                                }
                                                c == 0 -> l = s
                                                c == 1 -> r = s
                                            }
                                        }
                                        srcFloatBuf[f * 2] = l
                                        srcFloatBuf[f * 2 + 1] = r
                                    }
                                }
                                count
                            } else {
                                val sb = outBuf.asShortBuffer()
                                val count = sb.remaining() / decChannels
                                if (count > 0) {
                                    if (srcFloatBuf.size < count * 2) srcFloatBuf = FloatArray(count * 2)
                                    for (f in 0 until count) {
                                        var l = 0f
                                        var r = 0f
                                        for (c in 0 until decChannels) {
                                            val s = sb.get() / 32768f
                                            when {
                                                decChannels == 1 -> {
                                                    l = s
                                                    r = s
                                                }
                                                c == 0 -> l = s
                                                c == 1 -> r = s
                                            }
                                        }
                                        srcFloatBuf[f * 2] = l
                                        srcFloatBuf[f * 2 + 1] = r
                                    }
                                }
                                count
                            }
                            if (frames > 0) {
                                emitStereoFrames(srcFloatBuf, frames)
                            }
                        }
                        decoder.releaseOutputBuffer(outIdx, false)
                        if ((bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }

            if (isCancelled()) {
                tempFile.delete()
                return Result.failure(IllegalStateException("Operación cancelada"))
            }

            sink.finish()

            if (!tempFile.exists() || tempFile.length() <= 0L) {
                tempFile.delete()
                return Result.failure(IllegalStateException("El archivo procesado está vacío"))
            }

            if (outputFile.exists()) outputFile.delete()
            if (!tempFile.renameTo(outputFile)) {
                tempFile.copyTo(outputFile, overwrite = true)
                tempFile.delete()
            }
            onProgress(100)
            Result.success(outputFile)
        } catch (e: Exception) {
            tempFile.delete()
            DiagnosticLogger.logError(context, "AudioLoudnessEngine", "Error procesando normalización/AGC", e)
            Result.failure(e)
        } finally {
            try { decoder?.stop() } catch (_: Exception) {}
            try { decoder?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
            try { sink?.close() } catch (_: Exception) {}
        }
    }

    private fun resolveTargetEncodeSampleRate(srcRate: Int, extension: Int): Int {
        return when (extension) {
            EXTENSION_OGG -> {
                if (srcRate in OPUS_VALID_RATES) srcRate else 48000
            }
            EXTENSION_MP3 -> {
                val allowed = SAMPLING_RATES_MP3
                if (srcRate in allowed) srcRate else 44100
            }
            else -> {
                val allowed = SAMPLING_RATES_M4A
                if (srcRate in allowed) srcRate else 44100
            }
        }
    }

    @SuppressLint("InlinedApi")
    private fun createSinkForExtension(
        tempFile: File,
        extension: Int,
        sampleRate: Int,
        channels: Int,
        bitrateBps: Int
    ): FormatEncoderSink {
        return when (extension) {
            EXTENSION_MP3 -> Mp3FormatSink(tempFile, sampleRate, channels, (bitrateBps / 1000).coerceIn(64, 320))
            EXTENSION_OGG -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    MuxedCodecSink(
                        tempFile = tempFile,
                        mimeType = MediaFormat.MIMETYPE_AUDIO_OPUS,
                        muxerFormat = MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG,
                        sampleRate = sampleRate,
                        channels = channels,
                        bitrateBps = bitrateBps.coerceIn(32_000, 320_000),
                        isAac = false
                    )
                } else {
                    MuxedCodecSink(
                        tempFile = tempFile,
                        mimeType = MediaFormat.MIMETYPE_AUDIO_AAC,
                        muxerFormat = MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
                        sampleRate = sampleRate,
                        channels = channels,
                        bitrateBps = bitrateBps.coerceIn(64_000, 288_000),
                        isAac = true
                    )
                }
            }
            else -> MuxedCodecSink(
                tempFile = tempFile,
                mimeType = MediaFormat.MIMETYPE_AUDIO_AAC,
                muxerFormat = MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
                sampleRate = sampleRate,
                channels = channels,
                bitrateBps = bitrateBps.coerceIn(64_000, 288_000),
                isAac = true
            )
        }
    }

    private interface FormatEncoderSink : AutoCloseable {
        fun writeFrames(left: ShortArray, right: ShortArray, frames: Int)
        fun finish()
    }

    private class Mp3FormatSink(
        tempFile: File,
        sampleRate: Int,
        private val channels: Int,
        bitrateKbps: Int
    ) : FormatEncoderSink {
        private val lame = LameBuilder()
            .setInSampleRate(sampleRate)
            .setOutSampleRate(sampleRate)
            .setOutChannels(channels)
            .setOutBitrate(bitrateKbps)
            .build()
        private val mp3Buf = ByteArray((7200 + 4096 * 2 * 1.25).toInt())
        private val bos = BufferedOutputStream(FileOutputStream(tempFile))

        override fun writeFrames(left: ShortArray, right: ShortArray, frames: Int) {
            val encoded = if (channels == 1) {
                lame.encode(left, left, frames, mp3Buf)
            } else {
                lame.encode(left, right, frames, mp3Buf)
            }
            if (encoded > 0) {
                bos.write(mp3Buf, 0, encoded)
            }
        }

        override fun finish() {
            val flushed = lame.flush(mp3Buf)
            if (flushed > 0) {
                bos.write(mp3Buf, 0, flushed)
            }
            bos.flush()
        }

        override fun close() {
            try { bos.close() } catch (_: Exception) {}
            try { lame.close() } catch (_: Exception) {}
        }
    }

    private class MuxedCodecSink(
        tempFile: File,
        mimeType: String,
        muxerFormat: Int,
        private val sampleRate: Int,
        private val channels: Int,
        bitrateBps: Int,
        isAac: Boolean
    ) : FormatEncoderSink {
        private val outFormat = MediaFormat.createAudioFormat(mimeType, sampleRate, channels).apply {
            if (isAac) {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            }
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4096 * channels * 2 * 2)
        }
        private val encoder = MediaCodec.createEncoderByType(mimeType).apply {
            configure(outFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
        private val muxer = MediaMuxer(tempFile.absolutePath, muxerFormat)
        private val outBufInfo = MediaCodec.BufferInfo()
        private var muxerTrackIndex = -1
        private var muxerStarted = false
        private var totalFramesFed = 0L
        private var lastPtsUs = -1L

        override fun writeFrames(left: ShortArray, right: ShortArray, frames: Int) {
            var framePos = 0
            while (framePos < frames) {
                val inIdx = encoder.dequeueInputBuffer(CODEC_TIMEOUT_US)
                if (inIdx >= 0) {
                    val inBuf = encoder.getInputBuffer(inIdx) ?: continue
                    inBuf.clear()
                    inBuf.order(ByteOrder.LITTLE_ENDIAN)
                    val maxFramesForBuf = (inBuf.capacity() / (channels * 2)).coerceAtLeast(1)
                    val count = minOf(frames - framePos, maxFramesForBuf)
                    for (i in 0 until count) {
                        inBuf.putShort(left[framePos + i])
                        if (channels >= 2) {
                            inBuf.putShort(right[framePos + i])
                        }
                    }
                    val ptsUs = ((totalFramesFed + framePos) * 1_000_000L) / sampleRate
                    encoder.queueInputBuffer(inIdx, 0, count * channels * 2, ptsUs, 0)
                    framePos += count
                    drainEncoder(endOfStream = false)
                } else {
                    drainEncoder(endOfStream = false)
                }
            }
            totalFramesFed += frames
        }

        override fun finish() {
            var eosSent = false
            while (!eosSent) {
                val inIdx = encoder.dequeueInputBuffer(CODEC_TIMEOUT_US)
                if (inIdx >= 0) {
                    val ptsUs = (totalFramesFed * 1_000_000L) / sampleRate
                    encoder.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    eosSent = true
                } else {
                    drainEncoder(endOfStream = false)
                }
            }
            drainEncoder(endOfStream = true)
        }

        private fun drainEncoder(endOfStream: Boolean) {
            while (true) {
                val outIdx = encoder.dequeueOutputBuffer(outBufInfo, CODEC_TIMEOUT_US)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (!muxerStarted) {
                            muxerTrackIndex = muxer.addTrack(encoder.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                    }

                    outIdx >= 0 -> {
                        val encodedData = encoder.getOutputBuffer(outIdx)
                        if (encodedData != null && outBufInfo.size > 0 &&
                            (outBufInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        ) {
                            if (muxerStarted) {
                                encodedData.position(outBufInfo.offset)
                                encodedData.limit(outBufInfo.offset + outBufInfo.size)
                                if (outBufInfo.presentationTimeUs <= lastPtsUs) {
                                    outBufInfo.presentationTimeUs = lastPtsUs + 1L
                                }
                                lastPtsUs = outBufInfo.presentationTimeUs
                                muxer.writeSampleData(muxerTrackIndex, encodedData, outBufInfo)
                            }
                        }
                        encoder.releaseOutputBuffer(outIdx, false)
                        if ((outBufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            return
                        }
                    }

                    else -> {
                        if (!endOfStream) return
                    }
                }
            }
        }

        override fun close() {
            try { encoder.stop() } catch (_: Exception) {}
            try { encoder.release() } catch (_: Exception) {}
            try { if (muxerStarted) muxer.stop() } catch (_: Exception) {}
            try { muxer.release() } catch (_: Exception) {}
        }
    }
}
