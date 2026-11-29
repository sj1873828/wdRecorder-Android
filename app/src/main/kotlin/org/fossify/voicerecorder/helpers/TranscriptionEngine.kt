package org.fossify.voicerecorder.helpers

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.models.Recording
import java.io.IOException

object TranscriptionEngine {

    data class LanguageOption(
        val code: String,
        val labelResId: Int? = null,
        val fixedLabel: String? = null
    ) {
        fun getDisplayName(context: Context): String {
            return labelResId?.let { context.getString(it) } ?: fixedLabel.orEmpty()
        }
    }

    val SUPPORTED_LANGUAGES = listOf(
        LanguageOption("es", fixedLabel = "Español"),
        LanguageOption("en", fixedLabel = "English"),
        LanguageOption("auto", labelResId = R.string.language_auto),
        LanguageOption("fr", fixedLabel = "Français"),
        LanguageOption("de", fixedLabel = "Deutsch"),
        LanguageOption("it", fixedLabel = "Italiano"),
        LanguageOption("pt", fixedLabel = "Português"),
        LanguageOption("ca", fixedLabel = "Català")
    )

    fun getLanguageDisplayName(context: Context, code: String): String {
        return SUPPORTED_LANGUAGES.firstOrNull { it.code == code }?.getDisplayName(context)
            ?: code.uppercase()
    }

    suspend fun transcribeRecording(
        context: Context,
        recording: Recording,
        model: LocalSttModel,
        languageCode: String,
        trimSilences: Boolean,
        fastMode: Boolean,
        segmentMinutes: Int,
        isCancelled: () -> Boolean,
        onProgress: (percent: Int) -> Unit
    ): Result<String> = withContext(Dispatchers.Default) {
        try {
            onProgress(5)
            if (isCancelled()) return@withContext Result.failure(IOException("Cancelled"))

            val pcm = AudioPcmDecoder.decodeTo16kMonoFloat(
                context = context,
                sourcePathOrUri = recording.path,
                trimSilences = trimSilences
            )
            if (pcm.isEmpty()) {
                return@withContext Result.failure(IOException("Could not decode audio"))
            }
            if (isCancelled()) return@withContext Result.failure(IOException("Cancelled"))

            onProgress(15)
            val text = when (model.type) {
                SttModelType.WHISPER_BIN -> WhisperBinEngine.transcribe(
                    context = context,
                    modelFile = model.primaryPath,
                    pcm16k = pcm,
                    languageCode = languageCode,
                    fastMode = fastMode,
                    segmentMinutes = segmentMinutes,
                    isCancelled = isCancelled,
                    onProgress = onProgress
                )

                SttModelType.ONNX_TRANSDUCER -> OnnxTransducerEngine.transcribe(
                    modelDir = model.primaryPath,
                    pcm16k = pcm,
                    fastMode = fastMode,
                    segmentMinutes = segmentMinutes,
                    isCancelled = isCancelled,
                    onProgress = onProgress
                )
            }

            if (text.isBlank()) {
                return@withContext Result.failure(IOException(context.getString(R.string.transcription_empty)))
            }

            val saved = TranscriptFileHelper.writeTranscript(
                context = context,
                audioPath = recording.path,
                audioTitle = recording.title,
                text = text
            )
            if (!saved) {
                return@withContext Result.failure(IOException("Failed saving .txt transcript file"))
            }

            onProgress(100)
            Result.success(text)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
