package org.fossify.voicerecorder.helpers

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import com.naman14.androidlame.AndroidLame
import com.naman14.androidlame.LameBuilder
import org.fossify.voicerecorder.extensions.config
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

object AudioMixEngine {

    const val TARGET_SAMPLE_RATE = 44100
    const val CHANNELS = 2
    private const val CHUNK_FRAMES = 4096
    private const val CODEC_TIMEOUT_US = 10_000L

    data class TimelineBreakdown(
        val voiceDurationSec: Double,
        val introDurationSec: Double,
        val outroDurationSec: Double,
        val voiceStartSec: Double,
        val voiceEndSec: Double,
        val outroStartSec: Double,
        val estimatedTotalSec: Double
    )

    fun probeDurationSec(context: Context, sourcePathOrUri: String): Double {
        if (sourcePathOrUri.isBlank()) return 0.0
        val retriever = MediaMetadataRetriever()
        val fromRetriever = try {
            if (sourcePathOrUri.startsWith("content://")) {
                retriever.setDataSource(context, Uri.parse(sourcePathOrUri))
            } else {
                retriever.setDataSource(sourcePathOrUri)
            }
            val ms = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            ms / 1000.0
        } catch (_: Exception) {
            0.0
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
        if (fromRetriever > 0.0) return fromRetriever

        val extractor = MediaExtractor()
        return try {
            if (sourcePathOrUri.startsWith("content://")) {
                extractor.setDataSource(context, Uri.parse(sourcePathOrUri), null)
            } else {
                extractor.setDataSource(sourcePathOrUri)
            }
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME)
                if (mime?.startsWith("audio/") == true && fmt.containsKey(MediaFormat.KEY_DURATION)) {
                    return fmt.getLong(MediaFormat.KEY_DURATION) / 1_000_000.0
                }
            }
            0.0
        } catch (_: Exception) {
            0.0
        } finally {
            try {
                extractor.release()
            } catch (_: Exception) {
            }
        }
    }

    fun computeTimelineBreakdown(
        voiceDurSec: Double,
        introDurSec: Double,
        outroDurSec: Double,
        delaySec: Double,
        fadeSec: Double,
        outroLeadSec: Double
    ): TimelineBreakdown {
        val safeDelay = delaySec.coerceAtLeast(0.0)
        val safeFade = fadeSec.coerceAtLeast(0.0)
        val safeLead = outroLeadSec.coerceAtLeast(0.0)
        val finVoz = safeDelay + voiceDurSec
        val finFadeSubida = safeDelay + voiceDurSec + safeFade
        val inicioOutro = if (outroDurSec > 0.0) max(0.0, finVoz - safeLead) else 0.0
        val outroEnd = if (outroDurSec > 0.0) inicioOutro + outroDurSec else 0.0
        val introEffective = if (introDurSec > 0.0) introDurSec else 0.0
        val bgFadeEnd = if (introDurSec > finVoz) finFadeSubida else finVoz
        val total = maxOf(voiceDurSec, finVoz, introEffective, bgFadeEnd, outroEnd)
        return TimelineBreakdown(
            voiceDurationSec = voiceDurSec,
            introDurationSec = introDurSec,
            outroDurationSec = outroDurSec,
            voiceStartSec = safeDelay,
            voiceEndSec = finVoz,
            outroStartSec = inicioOutro,
            estimatedTotalSec = total
        )
    }

    /**
     * Streaming stereo 44.1 kHz float PCM source backed by MediaExtractor + MediaCodec.
     */
    private class StreamingStereoPcmSource(
        context: Context,
        sourcePathOrUri: String
    ) : AutoCloseable {
        private val extractor = MediaExtractor()
        private var codec: MediaCodec? = null
        private var sampleRate = TARGET_SAMPLE_RATE
        private var channelCount = 1
        private var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT

        private var inputDone = false
        private var outputDone = false

        // Decoded buffer at source sample rate (interleaved L, R float)
        private var srcBuf = FloatArray(0)
        private var srcBufFrames = 0
        private var srcFramePos = 0.0
        private var prevL = 0f
        private var prevR = 0f
        private var hasPrev = false

        private val bufferInfo = MediaCodec.BufferInfo()

        init {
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
            if (audioTrack < 0 || format == null) {
                throw IllegalStateException("No audio track found in $sourcePathOrUri")
            }
            val mime = format.getString(MediaFormat.KEY_MIME)
                ?: throw IllegalStateException("Missing audio MIME type")

            if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
            }
            if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                channelCount = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
            }
            extractor.selectTrack(audioTrack)
            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(format, null, null, 0)
                start()
            }
        }

        val isEnded: Boolean
            get() = outputDone && srcFramePos >= srcBufFrames

        /**
         * Fills up to [requestedFrames] stereo frames (interleaved L, R) into [dstInterleaved].
         * Returns the number of stereo frames written. Remaining frames in [dstInterleaved] up to
         * requestedFrames * 2 are NOT cleared automatically beyond returned frame count.
         */
        fun readFrames(dstInterleaved: FloatArray, requestedFrames: Int): Int {
            var writtenFrames = 0
            while (writtenFrames < requestedFrames) {
                if (srcFramePos >= srcBufFrames) {
                    if (outputDone) break
                    if (!decodeNextSourceChunk()) {
                        if (outputDone) break
                        continue
                    }
                }

                if (sampleRate == TARGET_SAMPLE_RATE) {
                    var idx = srcFramePos.roundToInt().coerceAtLeast(0)
                    while (writtenFrames < requestedFrames && idx < srcBufFrames) {
                        val sOff = idx * 2
                        val dOff = writtenFrames * 2
                        dstInterleaved[dOff] = srcBuf[sOff]
                        dstInterleaved[dOff + 1] = srcBuf[sOff + 1]
                        idx++
                        writtenFrames++
                    }
                    srcFramePos = idx.toDouble()
                } else {
                    val step = sampleRate.toDouble() / TARGET_SAMPLE_RATE.toDouble()
                    while (writtenFrames < requestedFrames && srcFramePos < srcBufFrames) {
                        val idx0 = srcFramePos.toInt()
                        val frac = (srcFramePos - idx0).toFloat()
                        val l0 = srcBuf[idx0 * 2]
                        val r0 = srcBuf[idx0 * 2 + 1]
                        val l1: Float
                        val r1: Float
                        if (idx0 + 1 < srcBufFrames) {
                            l1 = srcBuf[(idx0 + 1) * 2]
                            r1 = srcBuf[(idx0 + 1) * 2 + 1]
                        } else {
                            l1 = l0
                            r1 = r0
                        }
                        val dOff = writtenFrames * 2
                        dstInterleaved[dOff] = l0 + (l1 - l0) * frac
                        dstInterleaved[dOff + 1] = r0 + (r1 - r0) * frac
                        srcFramePos += step
                        writtenFrames++
                    }
                }

                if (srcFramePos >= srcBufFrames && srcBufFrames > 0) {
                    prevL = srcBuf[(srcBufFrames - 1) * 2]
                    prevR = srcBuf[(srcBufFrames - 1) * 2 + 1]
                    hasPrev = true
                }
            }
            return writtenFrames
        }

        private fun decodeNextSourceChunk(): Boolean {
            val activeCodec = codec ?: run {
                outputDone = true
                return false
            }

            if (!inputDone) {
                val inIdx = activeCodec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                if (inIdx >= 0) {
                    val inBuf = activeCodec.getInputBuffer(inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            activeCodec.queueInputBuffer(
                                inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        } else {
                            val pts = extractor.sampleTime.coerceAtLeast(0L)
                            activeCodec.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                            extractor.advance()
                        }
                    }
                }
            }

            val outIdx = activeCodec.dequeueOutputBuffer(bufferInfo, CODEC_TIMEOUT_US)
            return when {
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val outFmt = activeCodec.outputFormat
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channelCount = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                        outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)
                    ) {
                        pcmEncoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                    }
                    false
                }

                outIdx >= 0 -> {
                    var gotFrames = false
                    val outBuf = activeCodec.getOutputBuffer(outIdx)
                    if (outBuf != null && bufferInfo.size > 0) {
                        outBuf.position(bufferInfo.offset)
                        outBuf.limit(bufferInfo.offset + bufferInfo.size)
                        outBuf.order(ByteOrder.LITTLE_ENDIAN)
                        extractStereoChunk(outBuf)
                        gotFrames = srcBufFrames > 0
                    }
                    activeCodec.releaseOutputBuffer(outIdx, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true
                    }
                    gotFrames
                }

                else -> false
            }
        }

        private fun extractStereoChunk(buf: ByteBuffer) {
            val overshoot = if (srcBufFrames > 0) (srcFramePos - srcBufFrames).coerceAtLeast(0.0) else 0.0
            if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                val fb = buf.asFloatBuffer()
                val frames = fb.remaining() / channelCount
                if (frames <= 0) {
                    srcBufFrames = 0
                    srcFramePos = 0.0
                    return
                }
                if (srcBuf.size < frames * 2) {
                    srcBuf = FloatArray(frames * 2)
                }
                for (f in 0 until frames) {
                    var l = 0f
                    var r = 0f
                    for (c in 0 until channelCount) {
                        val sample = fb.get().coerceIn(-1f, 1f)
                        when {
                            channelCount == 1 -> {
                                l = sample
                                r = sample
                            }
                            c == 0 -> l = sample
                            c == 1 -> r = sample
                        }
                    }
                    srcBuf[f * 2] = l
                    srcBuf[f * 2 + 1] = r
                }
                srcBufFrames = frames
                srcFramePos = overshoot.coerceIn(0.0, frames.toDouble())
            } else {
                val sb = buf.asShortBuffer()
                val frames = sb.remaining() / channelCount
                if (frames <= 0) {
                    srcBufFrames = 0
                    srcFramePos = 0.0
                    return
                }
                if (srcBuf.size < frames * 2) {
                    srcBuf = FloatArray(frames * 2)
                }
                for (f in 0 until frames) {
                    var l = 0f
                    var r = 0f
                    for (c in 0 until channelCount) {
                        val sample = (sb.get() / 32768f).coerceIn(-1f, 1f)
                        when {
                            channelCount == 1 -> {
                                l = sample
                                r = sample
                            }
                            c == 0 -> l = sample
                            c == 1 -> r = sample
                        }
                    }
                    srcBuf[f * 2] = l
                    srcBuf[f * 2 + 1] = r
                }
                srcBufFrames = frames
                srcFramePos = overshoot.coerceIn(0.0, frames.toDouble())
            }
        }

        override fun close() {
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

    /**
     * Mixes intro/background music (`introPathOrUri`), voice (`voicePathOrUri`), and outro music (`outroPathOrUri`)
     * matching the exact timeline and gain ducking envelope, producing stereo 44.1 kHz MP3 or M4A at [bitrateKbps].
     */
    fun mixProgramAudio(
        context: Context,
        voicePathOrUri: String,
        introPathOrUri: String?,
        outroPathOrUri: String?,
        delaySec: Float,
        fadeSec: Float,
        duckVol: Float,
        outroLeadSec: Float,
        outputFile: File,
        extension: Int = DEFAULT_MIX_EXPORT_EXTENSION,
        bitrateKbps: Int = DEFAULT_MIX_EXPORT_BITRATE_KBPS,
        onProgress: (Int) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ): Result<File> {
        val hasIntro = !introPathOrUri.isNullOrBlank()
        val hasOutro = !outroPathOrUri.isNullOrBlank()
        if (!hasIntro && !hasOutro) {
            return Result.failure(IllegalArgumentException("Selecciona música de entrada o de final"))
        }

        val voiceDur = probeDurationSec(context, voicePathOrUri).coerceAtLeast(0.1)
        val introDur = if (hasIntro) probeDurationSec(context, introPathOrUri!!) else 0.0
        val outroDur = if (hasOutro) probeDurationSec(context, outroPathOrUri!!) else 0.0

        val delay = delaySec.toDouble().coerceAtLeast(0.0)
        val fade = fadeSec.toDouble().coerceAtLeast(0.0)
        val volDuck = duckVol.toDouble().coerceIn(0.0, 1.0)
        val leadOutro = outroLeadSec.toDouble().coerceAtLeast(0.0)
        val safeBitrateKbps = bitrateKbps.coerceIn(32, 320)
        val targetDb = context.config.normalizeTargetDb

        val finVoz = delay + voiceDur
        val finFadeBajada = delay + fade
        val finFadeSubida = delay + voiceDur + fade
        val inicioMFinal = if (hasOutro) max(0.0, delay + voiceDur - leadOutro) else Double.MAX_VALUE
        val tramoDuck = max(0.0, leadOutro - fade)
        val tramoTotal = max(tramoDuck, leadOutro)

        val breakdown = computeTimelineBreakdown(voiceDur, introDur, outroDur, delay, fade, leadOutro)
        val estimatedTotalFrames = (breakdown.estimatedTotalSec * TARGET_SAMPLE_RATE).roundToLong().coerceAtLeast(1L)

        val delayFrames = (delay * TARGET_SAMPLE_RATE).roundToLong()
        val outroStartFrames = if (hasOutro) (inicioMFinal * TARGET_SAMPLE_RATE).roundToLong() else Long.MAX_VALUE

        outputFile.parentFile?.mkdirs()
        val tempFile = File(outputFile.parentFile, "${outputFile.name}.mix.tmp")
        if (tempFile.exists()) tempFile.delete()

        var introSrc: StreamingStereoPcmSource? = null
        var voiceSrc: StreamingStereoPcmSource? = null
        var outroSrc: StreamingStereoPcmSource? = null
        var sink: ProgramMixEncoderSink? = null

        return try {
            onProgress(1)
            val introGain = if (hasIntro) {
                AudioLoudnessEngine.measureTrackLoudness(context, introPathOrUri!!, targetDb, isCancelled)
                    .recommendedGain.toDouble()
            } else {
                1.0
            }
            if (isCancelled()) return Result.failure(IllegalStateException("Operación cancelada"))
            onProgress(4)

            val voiceGain = AudioLoudnessEngine.measureTrackLoudness(
                context, voicePathOrUri, targetDb, isCancelled
            ).recommendedGain.toDouble()
            if (isCancelled()) return Result.failure(IllegalStateException("Operación cancelada"))
            onProgress(7)

            val outroGain = if (hasOutro) {
                AudioLoudnessEngine.measureTrackLoudness(context, outroPathOrUri!!, targetDb, isCancelled)
                    .recommendedGain.toDouble()
            } else {
                1.0
            }
            if (isCancelled()) return Result.failure(IllegalStateException("Operación cancelada"))
            onProgress(9)

            if (hasIntro) introSrc = StreamingStereoPcmSource(context, introPathOrUri!!)
            voiceSrc = StreamingStereoPcmSource(context, voicePathOrUri)
            if (hasOutro) outroSrc = StreamingStereoPcmSource(context, outroPathOrUri!!)

            sink = if (extension == EXTENSION_M4A) {
                MixM4aEncoderSink(tempFile, safeBitrateKbps)
            } else {
                MixMp3EncoderSink(tempFile, safeBitrateKbps)
            }

            val bgChunk = FloatArray(CHUNK_FRAMES * 2)
            val voiceChunk = FloatArray(CHUNK_FRAMES * 2)
            val outroChunk = FloatArray(CHUNK_FRAMES * 2)
            val tmpSlice = FloatArray(CHUNK_FRAMES * 2)
            val outLeft = ShortArray(CHUNK_FRAMES)
            val outRight = ShortArray(CHUNK_FRAMES)

            var globalFrame = 0L
            var lastReportedPct = -1

            while (!isCancelled()) {
                val bgFrames = if (introSrc != null && !introSrc.isEnded) {
                    introSrc.readFrames(bgChunk, CHUNK_FRAMES)
                } else {
                    0
                }

                val voiceFrames = fillDelayedChunk(
                    source = voiceSrc,
                    outChunk = voiceChunk,
                    tmpSlice = tmpSlice,
                    chunkStartFrame = globalFrame,
                    trackDelayFrames = delayFrames,
                    chunkFrames = CHUNK_FRAMES
                )

                val outroFrames = if (outroSrc != null) {
                    fillDelayedChunk(
                        source = outroSrc,
                        outChunk = outroChunk,
                        tmpSlice = tmpSlice,
                        chunkStartFrame = globalFrame,
                        trackDelayFrames = outroStartFrames,
                        chunkFrames = CHUNK_FRAMES
                    )
                } else {
                    0
                }

                val bgDone = introSrc == null || (bgFrames == 0 && introSrc.isEnded)
                val voiceDone = (globalFrame + CHUNK_FRAMES > delayFrames) && voiceFrames == 0 && voiceSrc.isEnded
                val outroDone = outroSrc == null ||
                    ((globalFrame + CHUNK_FRAMES > outroStartFrames) && outroFrames == 0 && outroSrc.isEnded)

                val framesToWrite = if (bgDone && voiceDone && outroDone) {
                    0
                } else if ((voiceDone || globalFrame + CHUNK_FRAMES <= delayFrames) && bgDone && outroDone) {
                    if (!voiceSrc.isEnded || (outroSrc != null && !outroSrc.isEnded)) CHUNK_FRAMES else 0
                } else {
                    val activeMax = maxOf(bgFrames, voiceFrames, outroFrames)
                    if (activeMax > 0) activeMax else if (!voiceSrc.isEnded || (outroSrc != null && !outroSrc.isEnded)) CHUNK_FRAMES else 0
                }

                if (framesToWrite <= 0) break

                for (i in 0 until framesToWrite) {
                    val absFrame = globalFrame + i
                    val t = absFrame.toDouble() / TARGET_SAMPLE_RATE.toDouble()
                    val idx = i * 2

                    var sumL = 0.0
                    var sumR = 0.0

                    if (i < bgFrames) {
                        val gBg = when {
                            t < delay -> 1.0
                            t < finFadeBajada -> {
                                if (fade > 0.0) 1.0 - (1.0 - volDuck) * ((t - delay) / fade) else volDuck
                            }
                            t < finVoz -> volDuck
                            t < finFadeSubida -> {
                                if (fade > 0.0) volDuck + (1.0 - volDuck) * ((t - finVoz) / fade) else 1.0
                            }
                            else -> 1.0
                        } * introGain
                        sumL += bgChunk[idx] * gBg
                        sumR += bgChunk[idx + 1] * gBg
                    }

                    if (i < voiceFrames) {
                        sumL += voiceChunk[idx] * voiceGain
                        sumR += voiceChunk[idx + 1] * voiceGain
                    }

                    if (i < outroFrames && absFrame >= outroStartFrames) {
                        val tLocal = t - inicioMFinal
                        val gOutro = when {
                            tLocal < 0.0 -> 0.0
                            tLocal < tramoDuck -> volDuck
                            tLocal < tramoTotal -> {
                                if (fade > 0.0) volDuck + (1.0 - volDuck) * ((tLocal - tramoDuck) / fade) else 1.0
                            }
                            else -> 1.0
                        } * outroGain
                        sumL += outroChunk[idx] * gOutro
                        sumR += outroChunk[idx + 1] * gOutro
                    }

                    val limitedL = AudioLoudnessEngine.softLimitSample(sumL.toFloat()).coerceIn(-1f, 1f)
                    val limitedR = AudioLoudnessEngine.softLimitSample(sumR.toFloat()).coerceIn(-1f, 1f)
                    outLeft[i] = (limitedL * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
                    outRight[i] = (limitedR * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
                }

                sink.writeFrames(outLeft, outRight, framesToWrite)

                globalFrame += framesToWrite
                val pct = 9 + ((globalFrame * 90L) / estimatedTotalFrames).toInt().coerceIn(0, 90)
                if (pct != lastReportedPct) {
                    lastReportedPct = pct
                    onProgress(pct)
                }
            }

            if (isCancelled()) {
                tempFile.delete()
                return Result.failure(IllegalStateException("Operación cancelada"))
            }

            sink.finish()

            if (!tempFile.exists() || tempFile.length() <= 0L) {
                tempFile.delete()
                return Result.failure(IllegalStateException("El archivo mezclado está vacío"))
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
            DiagnosticLogger.logError(context, "AudioMixEngine", "Error en mezcla de música de programa", e)
            Result.failure(e)
        } finally {
            try { introSrc?.close() } catch (_: Exception) {}
            try { voiceSrc?.close() } catch (_: Exception) {}
            try { outroSrc?.close() } catch (_: Exception) {}
            try { sink?.close() } catch (_: Exception) {}
        }
    }

    private interface ProgramMixEncoderSink : AutoCloseable {
        fun writeFrames(left: ShortArray, right: ShortArray, frames: Int)
        fun finish()
    }

    private class MixMp3EncoderSink(
        tempFile: File,
        bitrateKbps: Int
    ) : ProgramMixEncoderSink {
        private val lame = LameBuilder()
            .setInSampleRate(TARGET_SAMPLE_RATE)
            .setOutSampleRate(TARGET_SAMPLE_RATE)
            .setOutChannels(CHANNELS)
            .setOutBitrate(bitrateKbps)
            .build()
        private val mp3Buf = ByteArray((7200 + CHUNK_FRAMES * 2 * 1.25).toInt())
        private val bos = BufferedOutputStream(FileOutputStream(tempFile))

        override fun writeFrames(left: ShortArray, right: ShortArray, frames: Int) {
            val encoded = lame.encode(left, right, frames, mp3Buf)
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

    private class MixM4aEncoderSink(
        tempFile: File,
        bitrateKbps: Int
    ) : ProgramMixEncoderSink {
        private val outFormat = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            TARGET_SAMPLE_RATE,
            CHANNELS
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateKbps * 1000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK_FRAMES * CHANNELS * 2 * 2)
        }
        private val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
            configure(outFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
        private val muxer = MediaMuxer(tempFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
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
                    val maxFramesForBuf = (inBuf.capacity() / (CHANNELS * 2)).coerceAtLeast(1)
                    val count = minOf(frames - framePos, maxFramesForBuf)
                    for (i in 0 until count) {
                        inBuf.putShort(left[framePos + i])
                        inBuf.putShort(right[framePos + i])
                    }
                    val ptsUs = ((totalFramesFed + framePos) * 1_000_000L) / TARGET_SAMPLE_RATE
                    encoder.queueInputBuffer(inIdx, 0, count * CHANNELS * 2, ptsUs, 0)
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
                    val ptsUs = (totalFramesFed * 1_000_000L) / TARGET_SAMPLE_RATE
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

    /**
     * Reads [chunkFrames] aligned to global timeline where [source] only starts at [trackDelayFrames].
     * Returns number of frames in [outChunk] populated up to track content or zero padding before track start.
     */
    private fun fillDelayedChunk(
        source: StreamingStereoPcmSource?,
        outChunk: FloatArray,
        tmpSlice: FloatArray,
        chunkStartFrame: Long,
        trackDelayFrames: Long,
        chunkFrames: Int
    ): Int {
        if (source == null || source.isEnded) return 0
        val chunkEnd = chunkStartFrame + chunkFrames
        if (chunkEnd <= trackDelayFrames) return 0

        val offsetInChunk = (trackDelayFrames - chunkStartFrame).coerceAtLeast(0L).toInt()
        if (offsetInChunk > 0) {
            for (i in 0 until offsetInChunk * 2) {
                outChunk[i] = 0f
            }
        }
        val toRead = chunkFrames - offsetInChunk
        val read = source.readFrames(tmpSlice, toRead)
        if (read <= 0) return 0
        System.arraycopy(tmpSlice, 0, outChunk, offsetInChunk * 2, read * 2)
        return offsetInChunk + read
    }

    /**
     * Merges an ordered list of audio paths/URIs sequentially (1 -> 2 -> 3...)
     * into a unified .mp3 or .m4a file in streaming bounded memory.
     */
    fun mergeAudiosSequential(
        context: Context,
        inputPathsOrUris: List<String>,
        outputFile: File,
        extension: Int,
        onProgress: (trackIndex: Int, totalTracks: Int, percent: Int) -> Unit = { _, _, _ -> },
        isCancelled: () -> Boolean = { false }
    ): Result<File> {
        if (inputPathsOrUris.size < 2) {
            return Result.failure(IllegalArgumentException("Se necesitan al menos 2 audios para unir"))
        }

        outputFile.parentFile?.mkdirs()
        val tempFile = File(outputFile.parentFile, "${outputFile.name}.merge.tmp")
        if (tempFile.exists()) tempFile.delete()

        return try {
            val totalDurationsSec = inputPathsOrUris.map { probeDurationSec(context, it).coerceAtLeast(0.5) }
            val totalSumSec = totalDurationsSec.sum().coerceAtLeast(1.0)
            val totalEstimatedFrames = (totalSumSec * TARGET_SAMPLE_RATE).roundToLong().coerceAtLeast(1L)
            val targetDb = context.config.normalizeTargetDb

            val trackGains = FloatArray(inputPathsOrUris.size) { idx ->
                if (isCancelled()) return Result.failure(IllegalStateException("Operación cancelada"))
                val pct = ((idx + 1) * 10) / inputPathsOrUris.size
                onProgress(idx + 1, inputPathsOrUris.size, pct)
                AudioLoudnessEngine.measureTrackLoudness(
                    context = context,
                    pathOrUri = inputPathsOrUris[idx],
                    targetDb = targetDb,
                    isCancelled = isCancelled
                ).recommendedGain
            }
            if (isCancelled()) {
                tempFile.delete()
                return Result.failure(IllegalStateException("Operación cancelada"))
            }

            val ok = if (extension == EXTENSION_MP3) {
                mergeToMp3Streaming(
                    context = context,
                    sources = inputPathsOrUris,
                    trackGains = trackGains,
                    tempFile = tempFile,
                    totalEstimatedFrames = totalEstimatedFrames,
                    onProgress = onProgress,
                    isCancelled = isCancelled
                )
            } else {
                mergeToM4aStreaming(
                    context = context,
                    sources = inputPathsOrUris,
                    trackGains = trackGains,
                    tempFile = tempFile,
                    totalEstimatedFrames = totalEstimatedFrames,
                    onProgress = onProgress,
                    isCancelled = isCancelled
                )
            }

            if (isCancelled()) {
                tempFile.delete()
                return Result.failure(IllegalStateException("Operación cancelada"))
            }
            if (!ok || !tempFile.exists() || tempFile.length() <= 0L) {
                tempFile.delete()
                return Result.failure(IllegalStateException("No se pudo generar el audio unido"))
            }

            if (outputFile.exists()) outputFile.delete()
            if (!tempFile.renameTo(outputFile)) {
                tempFile.copyTo(outputFile, overwrite = true)
                tempFile.delete()
            }
            onProgress(inputPathsOrUris.size, inputPathsOrUris.size, 100)
            Result.success(outputFile)
        } catch (e: Exception) {
            tempFile.delete()
            DiagnosticLogger.logError(context, "AudioMixEngine", "Error al unir audios secuencialmente", e)
            Result.failure(e)
        }
    }

    private fun mergeToMp3Streaming(
        context: Context,
        sources: List<String>,
        trackGains: FloatArray,
        tempFile: File,
        totalEstimatedFrames: Long,
        onProgress: (Int, Int, Int) -> Unit,
        isCancelled: () -> Boolean
    ): Boolean {
        val lame = LameBuilder()
            .setInSampleRate(TARGET_SAMPLE_RATE)
            .setOutSampleRate(TARGET_SAMPLE_RATE)
            .setOutChannels(CHANNELS)
            .setOutBitrate(192)
            .build()

        val mp3Buf = ByteArray((7200 + CHUNK_FRAMES * 2 * 1.25).toInt())
        val chunk = FloatArray(CHUNK_FRAMES * 2)
        val leftShorts = ShortArray(CHUNK_FRAMES)
        val rightShorts = ShortArray(CHUNK_FRAMES)
        var framesWrittenTotal = 0L

        try {
            BufferedOutputStream(FileOutputStream(tempFile)).use { bos ->
                sources.forEachIndexed { idx, src ->
                    if (isCancelled()) return false
                    val gain = trackGains.getOrElse(idx) { 1f }
                    StreamingStereoPcmSource(context, src).use { reader ->
                        while (!reader.isEnded && !isCancelled()) {
                            val read = reader.readFrames(chunk, CHUNK_FRAMES)
                            if (read <= 0) break
                            for (i in 0 until read) {
                                val l = AudioLoudnessEngine.softLimitSample(chunk[i * 2] * gain).coerceIn(-1f, 1f)
                                val r = AudioLoudnessEngine.softLimitSample(chunk[i * 2 + 1] * gain).coerceIn(-1f, 1f)
                                leftShorts[i] = (l * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
                                rightShorts[i] = (r * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
                            }
                            val encoded = lame.encode(leftShorts, rightShorts, read, mp3Buf)
                            if (encoded > 0) {
                                bos.write(mp3Buf, 0, encoded)
                            }
                            framesWrittenTotal += read
                            val pct = 10 + ((framesWrittenTotal * 89L) / totalEstimatedFrames).toInt().coerceIn(0, 89)
                            onProgress(idx + 1, sources.size, pct)
                        }
                    }
                }
                if (isCancelled()) return false
                val flushed = lame.flush(mp3Buf)
                if (flushed > 0) {
                    bos.write(mp3Buf, 0, flushed)
                }
                bos.flush()
            }
            return framesWrittenTotal > 0L
        } finally {
            try { lame.close() } catch (_: Exception) {}
        }
    }

    private fun mergeToM4aStreaming(
        context: Context,
        sources: List<String>,
        trackGains: FloatArray,
        tempFile: File,
        totalEstimatedFrames: Long,
        onProgress: (Int, Int, Int) -> Unit,
        isCancelled: () -> Boolean
    ): Boolean {
        val outFormat = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            TARGET_SAMPLE_RATE,
            CHANNELS
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK_FRAMES * CHANNELS * 2 * 2)
        }

        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        encoder.configure(outFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()

        val muxer = MediaMuxer(tempFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxerTrackIndex = -1
        var muxerStarted = false

        val chunk = FloatArray(CHUNK_FRAMES * 2)
        val outBufInfo = MediaCodec.BufferInfo()
        var totalFramesFed = 0L
        var eosSent = false
        var lastPtsUs = -1L

        fun drainEncoder(endOfStream: Boolean) {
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

        try {
            sources.forEachIndexed { idx, src ->
                if (isCancelled()) return false
                val gain = trackGains.getOrElse(idx) { 1f }
                StreamingStereoPcmSource(context, src).use { reader ->
                    while (!reader.isEnded && !isCancelled()) {
                        val read = reader.readFrames(chunk, CHUNK_FRAMES)
                        if (read <= 0) break

                        var framePos = 0
                        while (framePos < read && !isCancelled()) {
                            val inIdx = encoder.dequeueInputBuffer(CODEC_TIMEOUT_US)
                            if (inIdx >= 0) {
                                val inBuf = encoder.getInputBuffer(inIdx) ?: continue
                                inBuf.clear()
                                inBuf.order(ByteOrder.LITTLE_ENDIAN)
                                val maxFramesForBuf = (inBuf.capacity() / (CHANNELS * 2)).coerceAtLeast(1)
                                val count = minOf(read - framePos, maxFramesForBuf)
                                for (i in 0 until count) {
                                    val sIdx = (framePos + i) * 2
                                    val l = AudioLoudnessEngine.softLimitSample(chunk[sIdx] * gain).coerceIn(-1f, 1f)
                                    val r = AudioLoudnessEngine.softLimitSample(chunk[sIdx + 1] * gain).coerceIn(-1f, 1f)
                                    inBuf.putShort((l * 32767f).roundToInt().coerceIn(-32768, 32767).toShort())
                                    inBuf.putShort((r * 32767f).roundToInt().coerceIn(-32768, 32767).toShort())
                                }
                                val ptsUs = ((totalFramesFed + framePos) * 1_000_000L) / TARGET_SAMPLE_RATE
                                encoder.queueInputBuffer(inIdx, 0, count * CHANNELS * 2, ptsUs, 0)
                                framePos += count
                                drainEncoder(endOfStream = false)
                            } else {
                                drainEncoder(endOfStream = false)
                            }
                        }

                        totalFramesFed += read
                        val pct = 10 + ((totalFramesFed * 89L) / totalEstimatedFrames).toInt().coerceIn(0, 89)
                        onProgress(idx + 1, sources.size, pct)
                    }
                }
            }

            if (isCancelled()) return false

            while (!eosSent) {
                val inIdx = encoder.dequeueInputBuffer(CODEC_TIMEOUT_US)
                if (inIdx >= 0) {
                    val ptsUs = (totalFramesFed * 1_000_000L) / TARGET_SAMPLE_RATE
                    encoder.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    eosSent = true
                } else {
                    drainEncoder(endOfStream = false)
                }
            }
            drainEncoder(endOfStream = true)
            return totalFramesFed > 0L && muxerStarted
        } finally {
            try { encoder.stop() } catch (_: Exception) {}
            try { encoder.release() } catch (_: Exception) {}
            try { if (muxerStarted) muxer.stop() } catch (_: Exception) {}
            try { muxer.release() } catch (_: Exception) {}
        }
    }
}
