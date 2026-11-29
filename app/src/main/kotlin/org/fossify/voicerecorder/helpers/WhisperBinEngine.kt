package org.fossify.voicerecorder.helpers

import android.content.Context
import dev.ffmpegkit.whisper.Whisper
import dev.ffmpegkit.whisper.WhisperConfig
import dev.ffmpegkit.whisper.WhisperModel
import java.io.File
import java.io.IOException

object WhisperBinEngine {

    suspend fun transcribe(
        context: Context,
        modelFile: File,
        pcm16k: FloatArray,
        languageCode: String,
        fastMode: Boolean,
        segmentMinutes: Int,
        isCancelled: () -> Boolean,
        onProgress: (percent: Int) -> Unit
    ): String {
        if (!modelFile.exists() || modelFile.length() <= 0L) {
            throw IOException("Whisper model file missing: ${modelFile.name}")
        }
        if (pcm16k.isEmpty()) return ""

        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        val threads = if (fastMode) cores.coerceAtMost(8) else (cores / 2).coerceIn(2, 4)
        val lang = languageCode.ifBlank { "auto" }

        val chunkSamples = if (segmentMinutes > 0) {
            segmentMinutes * 60 * AudioPcmDecoder.TARGET_SAMPLE_RATE
        } else {
            // If user selected Disabled, process in one chunk unless very long (>20 min) to prevent OOM
            val maxSingleChunk = 20 * 60 * AudioPcmDecoder.TARGET_SAMPLE_RATE
            if (pcm16k.size <= maxSingleChunk) pcm16k.size else 10 * 60 * AudioPcmDecoder.TARGET_SAMPLE_RATE
        }

        val totalChunks = ((pcm16k.size + chunkSamples - 1) / chunkSamples).coerceAtLeast(1)
        val workDir = File(context.cacheDir, "whisper_chunks").apply { mkdirs() }

        var loadedModel: WhisperModel? = null
        val sb = StringBuilder()

        try {
            loadedModel = Whisper.loadModel(context, modelFile.absolutePath)
            val config = WhisperConfig(
                language = lang,
                translate = false,
                threads = threads,
                maxSegmentLength = 0,
                printTimestamps = false
            )

            for (chunkIdx in 0 until totalChunks) {
                if (isCancelled()) throw IOException("Cancelled")

                val start = chunkIdx * chunkSamples
                val end = (start + chunkSamples).coerceAtMost(pcm16k.size)
                val slice = if (start == 0 && end == pcm16k.size) {
                    pcm16k
                } else {
                    pcm16k.copyOfRange(start, end)
                }

                val wavFile = File(workDir, "chunk_${System.currentTimeMillis()}_$chunkIdx.wav")
                try {
                    AudioPcmDecoder.writePcm16kWav(slice, wavFile)
                    val res = Whisper.transcribe(loadedModel, wavFile.absolutePath, config)
                    val chunkText = res.text.trim()
                    if (chunkText.isNotEmpty()) {
                        if (sb.isNotEmpty()) sb.append("\n\n")
                        sb.append(chunkText)
                    }
                } finally {
                    wavFile.delete()
                }

                val pct = (15 + (((chunkIdx + 1) * 85) / totalChunks)).coerceIn(15, 100)
                onProgress(pct)
            }
        } catch (ule: UnsatisfiedLinkError) {
            throw IOException("Whisper native library not compatible with this CPU ABI", ule)
        } finally {
            if (loadedModel != null) {
                try {
                    Whisper.releaseModel(loadedModel)
                } catch (_: Exception) {
                }
            }
            workDir.deleteRecursively()
        }

        return sb.toString().trim()
    }
}
