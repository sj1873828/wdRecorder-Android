package org.fossify.voicerecorder.helpers

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.media.MediaRecorder
import androidx.core.content.edit
import org.fossify.commons.helpers.BaseConfig
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.extensions.getDefaultRecordingsFolder

class Config(context: Context) : BaseConfig(context) {
    companion object {
        private const val DEFAULT_THEME_COLOR = 0xFF0288D1.toInt()
        fun newInstance(context: Context) = Config(context)
    }

    init {
        if (!prefs.getBoolean(DEFAULT_THEME_INITIALIZED, false)) {
            isSystemThemeEnabled = false
            primaryColor = DEFAULT_THEME_COLOR
            accentColor = DEFAULT_THEME_COLOR
            appIconColor = DEFAULT_THEME_COLOR
            customPrimaryColor = DEFAULT_THEME_COLOR
            customAccentColor = DEFAULT_THEME_COLOR
            customAppIconColor = DEFAULT_THEME_COLOR
            prefs.edit { putBoolean(DEFAULT_THEME_INITIALIZED, true) }
        }
    }

    var saveRecordingsFolder: String
        get() = prefs.getString(SAVE_RECORDINGS, context.getDefaultRecordingsFolder())!!
        set(saveRecordingsFolder) = prefs.edit().putString(SAVE_RECORDINGS, saveRecordingsFolder)
            .apply()

    var extension: Int
        get() = prefs.getInt(EXTENSION, EXTENSION_M4A)
        set(extension) = prefs.edit().putInt(EXTENSION, extension).apply()

    var microphoneMode: Int
        get() = prefs.getInt(MICROPHONE_MODE, MediaRecorder.AudioSource.DEFAULT)
        set(audioSource) = prefs.edit { putInt(MICROPHONE_MODE, audioSource) }

    fun getMicrophoneModeText(mode: Int) = context.getString(
        when (mode) {
            MediaRecorder.AudioSource.CAMCORDER -> R.string.microphone_mode_camcorder
            MediaRecorder.AudioSource.VOICE_COMMUNICATION -> R.string.microphone_mode_voice_communication
            MediaRecorder.AudioSource.VOICE_PERFORMANCE -> R.string.microphone_mode_voice_performance
            MediaRecorder.AudioSource.VOICE_RECOGNITION -> R.string.microphone_mode_voice_recognition
            MediaRecorder.AudioSource.UNPROCESSED -> R.string.microphone_mode_unprocessed
            else -> org.fossify.commons.R.string.system_default
        }
    )

    var bitrate: Int
        get() = prefs.getInt(BITRATE, DEFAULT_BITRATE)
        set(bitrate) = prefs.edit().putInt(BITRATE, bitrate).apply()

    var samplingRate: Int
        get() = prefs.getInt(SAMPLING_RATE, DEFAULT_SAMPLING_RATE)
        set(samplingRate) = prefs.edit().putInt(SAMPLING_RATE, samplingRate).apply()

    var recordAfterLaunch: Boolean
        get() = prefs.getBoolean(RECORD_AFTER_LAUNCH, false)
        set(recordAfterLaunch) = prefs.edit().putBoolean(RECORD_AFTER_LAUNCH, recordAfterLaunch)
            .apply()

    fun getExtensionText() = context.getString(
        when (extension) {
            EXTENSION_M4A -> R.string.m4a
            EXTENSION_OGG -> R.string.ogg_opus
            else -> R.string.mp3_experimental
        }
    )

    fun getExtension() = context.getString(
        when (extension) {
            EXTENSION_M4A -> R.string.m4a
            EXTENSION_OGG -> R.string.ogg
            else -> R.string.mp3
        }
    )

    @SuppressLint("InlinedApi")
    fun getOutputFormat() = when (extension) {
        EXTENSION_OGG -> MediaRecorder.OutputFormat.OGG
        else -> MediaRecorder.OutputFormat.MPEG_4
    }

    @SuppressLint("InlinedApi")
    fun getAudioEncoder() = when (extension) {
        EXTENSION_OGG -> MediaRecorder.AudioEncoder.OPUS
        else -> MediaRecorder.AudioEncoder.AAC
    }

    var useRecycleBin: Boolean
        get() = prefs.getBoolean(USE_RECYCLE_BIN, true)
        set(useRecycleBin) = prefs.edit().putBoolean(USE_RECYCLE_BIN, useRecycleBin).apply()

    var lastRecycleBinCheck: Long
        get() = prefs.getLong(LAST_RECYCLE_BIN_CHECK, 0L)
        set(lastRecycleBinCheck) = prefs.edit().putLong(LAST_RECYCLE_BIN_CHECK, lastRecycleBinCheck)
            .apply()

    var keepScreenOn: Boolean
        get() = prefs.getBoolean(KEEP_SCREEN_ON, true)
        set(keepScreenOn) = prefs.edit().putBoolean(KEEP_SCREEN_ON, keepScreenOn).apply()

    var wasMicModeWarningShown: Boolean
        get() = prefs.getBoolean(WAS_MIC_MODE_WARNING_SHOWN, false)
        set(wasMicModeWarningShown) = prefs.edit {
            putBoolean(WAS_MIC_MODE_WARNING_SHOWN, wasMicModeWarningShown)
        }

    var filenamePattern: String
        get() = prefs.getString(FILENAME_PATTERN, DEFAULT_FILENAME_PATTERN)!!
        set(filenamePattern) = prefs.edit { putString(FILENAME_PATTERN, filenamePattern) }

    var webDavUrl: String
        get() = prefs.getString(WEBDAV_URL, "") ?: ""
        set(value) = prefs.edit { putString(WEBDAV_URL, value.trim()) }

    var webDavUsername: String
        get() = prefs.getString(WEBDAV_USERNAME, "") ?: ""
        set(value) = prefs.edit { putString(WEBDAV_USERNAME, value.trim()) }

    var webDavPassword: String
        get() {
            val encrypted = prefs.getString(WEBDAV_PASSWORD_ENC, "") ?: ""
            return WebDavCryptoHelper.decrypt(encrypted)
        }
        set(value) {
            val encrypted = WebDavCryptoHelper.encrypt(value)
            prefs.edit { putString(WEBDAV_PASSWORD_ENC, encrypted) }
        }

    var webDavAutoUpload: Boolean
        get() = prefs.getBoolean(WEBDAV_AUTO_UPLOAD, true)
        set(value) = prefs.edit { putBoolean(WEBDAV_AUTO_UPLOAD, value) }

    fun isWebDavConfigured(): Boolean = webDavUrl.isNotBlank()

    var playbackSpeedTenths: Int
        get() = prefs.getInt(PLAYBACK_SPEED_TENTHS, 10).coerceIn(10, 20)
        set(value) = prefs.edit { putInt(PLAYBACK_SPEED_TENTHS, value.coerceIn(10, 20)) }

    fun getPlaybackSpeed(): Float = playbackSpeedTenths / 10f

    fun getPlaybackSpeedLabel(tenths: Int = playbackSpeedTenths): String {
        val clamped = tenths.coerceIn(10, 20)
        return if (clamped % 10 == 0) {
            "x${clamped / 10}"
        } else {
            "x${clamped / 10}.${clamped % 10}"
        }
    }

    var skipSilenceEnabled: Boolean
        get() = prefs.getBoolean(SKIP_SILENCE_ENABLED, false)
        set(value) = prefs.edit { putBoolean(SKIP_SILENCE_ENABLED, value) }

    var interWordSilenceMs: Long
        get() = prefs.getLong(INTER_WORD_SILENCE_MS, DEFAULT_INTER_WORD_SILENCE_MS).coerceIn(100L, 3000L)
        set(value) = prefs.edit { putLong(INTER_WORD_SILENCE_MS, value.coerceIn(100L, 3000L)) }

    fun getBookmarksForPath(path: String): MutableList<Long> {
        if (path.isBlank()) return mutableListOf()
        val raw = prefs.getString("$BOOKMARKS_BY_PATH_PREFIX$path", "") ?: ""
        if (raw.isBlank()) return mutableListOf()
        return raw.split(',')
            .mapNotNull { it.trim().toLongOrNull() }
            .filter { it >= 0L }
            .distinct()
            .sorted()
            .toMutableList()
    }

    fun saveBookmarksForPath(path: String, bookmarksMs: List<Long>) {
        if (path.isBlank()) return
        val normalized = bookmarksMs.filter { it >= 0L }.distinct().sorted()
        prefs.edit {
            if (normalized.isEmpty()) {
                remove("$BOOKMARKS_BY_PATH_PREFIX$path")
            } else {
                putString("$BOOKMARKS_BY_PATH_PREFIX$path", normalized.joinToString(","))
            }
        }
    }

    fun migrateBookmarkPath(oldPath: String, newPath: String) {
        if (oldPath.isBlank() || newPath.isBlank() || oldPath == newPath) return
        val oldKey = "$BOOKMARKS_BY_PATH_PREFIX$oldPath"
        val existing = prefs.getString(oldKey, null) ?: return
        prefs.edit {
            remove(oldKey)
            putString("$BOOKMARKS_BY_PATH_PREFIX$newPath", existing)
        }
    }

    fun migrateBookmarkPrefix(oldFolderPath: String, newFolderPath: String) {
        if (oldFolderPath.isBlank() || newFolderPath.isBlank() || oldFolderPath == newFolderPath) return
        val oldKeyPrefix = "$BOOKMARKS_BY_PATH_PREFIX$oldFolderPath/"
        val newKeyPrefix = "$BOOKMARKS_BY_PATH_PREFIX$newFolderPath/"
        val matches = prefs.all.entries.filter { (key, value) ->
            key.startsWith(oldKeyPrefix) && value is String
        }
        if (matches.isEmpty()) return
        prefs.edit {
            matches.forEach { (key, value) ->
                remove(key)
                putString(newKeyPrefix + key.removePrefix(oldKeyPrefix), value as String)
            }
        }
    }

    var autoPauseOnSilence: Boolean
        get() = prefs.getBoolean(AUTO_PAUSE_ON_SILENCE, false)
        set(value) = prefs.edit { putBoolean(AUTO_PAUSE_ON_SILENCE, value) }

    var autoNormalizeAudio: Boolean
        get() = prefs.getBoolean(AUTO_NORMALIZE_AUDIO, DEFAULT_AUTO_NORMALIZE_AUDIO)
        set(value) = prefs.edit { putBoolean(AUTO_NORMALIZE_AUDIO, value) }

    var normalizeTargetDb: Float
        get() = prefs.getFloat(NORMALIZE_TARGET_DB, DEFAULT_NORMALIZE_TARGET_DB).coerceIn(-24.0f, -6.0f)
        set(value) = prefs.edit { putFloat(NORMALIZE_TARGET_DB, value.coerceIn(-24.0f, -6.0f)) }

    fun getNormalizeTargetDbLabel(db: Float = normalizeTargetDb): String {
        val rounded = kotlin.math.round(db * 10f) / 10f
        val formatted = if (rounded % 1.0f == 0f) {
            "${rounded.toInt()} dB"
        } else {
            String.format(java.util.Locale.US, "%.1f dB", rounded)
        }
        return if (kotlin.math.abs(rounded - DEFAULT_NORMALIZE_TARGET_DB) < 0.05f) {
            context.getString(R.string.normalize_db_recommended_fmt, formatted)
        } else {
            formatted
        }
    }

    var whisperWebDavUrl: String
        get() = prefs.getString(WHISPER_WEBDAV_URL, "") ?: ""
        set(value) = prefs.edit { putString(WHISPER_WEBDAV_URL, value.trim()) }

    var whisperWebDavUsername: String
        get() = prefs.getString(WHISPER_WEBDAV_USERNAME, "") ?: ""
        set(value) = prefs.edit { putString(WHISPER_WEBDAV_USERNAME, value.trim()) }

    var whisperWebDavPassword: String
        get() {
            val encrypted = prefs.getString(WHISPER_WEBDAV_PASSWORD_ENC, "") ?: ""
            return WebDavCryptoHelper.decrypt(encrypted)
        }
        set(value) {
            val encrypted = WebDavCryptoHelper.encrypt(value)
            prefs.edit { putString(WHISPER_WEBDAV_PASSWORD_ENC, encrypted) }
        }

    fun isWhisperWebDavConfigured(): Boolean = whisperWebDavUrl.isNotBlank()

    var onnxWebDavUrl: String
        get() = prefs.getString(ONNX_WEBDAV_URL, "") ?: ""
        set(value) = prefs.edit { putString(ONNX_WEBDAV_URL, value.trim()) }

    var onnxWebDavUsername: String
        get() = prefs.getString(ONNX_WEBDAV_USERNAME, "") ?: ""
        set(value) = prefs.edit { putString(ONNX_WEBDAV_USERNAME, value.trim()) }

    var onnxWebDavPassword: String
        get() {
            val encrypted = prefs.getString(ONNX_WEBDAV_PASSWORD_ENC, "") ?: ""
            return WebDavCryptoHelper.decrypt(encrypted)
        }
        set(value) {
            val encrypted = WebDavCryptoHelper.encrypt(value)
            prefs.edit { putString(ONNX_WEBDAV_PASSWORD_ENC, encrypted) }
        }

    fun isOnnxWebDavConfigured(): Boolean = onnxWebDavUrl.isNotBlank()

    var selectedSttModelId: String
        get() = prefs.getString(SELECTED_STT_MODEL_ID, "") ?: ""
        set(value) = prefs.edit { putString(SELECTED_STT_MODEL_ID, value) }

    var transcriptionLanguage: String
        get() = prefs.getString(TRANSCRIPTION_LANGUAGE, "es") ?: "es"
        set(value) = prefs.edit { putString(TRANSCRIPTION_LANGUAGE, value) }

    var transcriptionTrimSilence: Boolean
        get() = prefs.getBoolean(TRANSCRIPTION_TRIM_SILENCE, true)
        set(value) = prefs.edit { putBoolean(TRANSCRIPTION_TRIM_SILENCE, value) }

    var transcriptionFastMode: Boolean
        get() = prefs.getBoolean(TRANSCRIPTION_FAST_MODE, false)
        set(value) = prefs.edit { putBoolean(TRANSCRIPTION_FAST_MODE, value) }

    var transcriptionSegmentMinutes: Int
        get() = prefs.getInt(TRANSCRIPTION_SEGMENT_MINUTES, 0)
        set(value) = prefs.edit { putInt(TRANSCRIPTION_SEGMENT_MINUTES, value) }

    var preferredMicKey: String
        get() = prefs.getString(PREFERRED_MIC_KEY, PREFERRED_MIC_AUTO) ?: PREFERRED_MIC_AUTO
        set(value) = prefs.edit { putString(PREFERRED_MIC_KEY, value) }

    var diagnosticLogsEnabled: Boolean
        get() = prefs.getBoolean(DIAGNOSTIC_LOGS_ENABLED, false)
        set(value) = prefs.edit { putBoolean(DIAGNOSTIC_LOGS_ENABLED, value) }

    var introMusicPath: String
        get() = prefs.getString(INTRO_MUSIC_PATH, "") ?: ""
        set(value) = prefs.edit { putString(INTRO_MUSIC_PATH, value) }

    var introMusicName: String
        get() = prefs.getString(INTRO_MUSIC_NAME, "") ?: ""
        set(value) = prefs.edit { putString(INTRO_MUSIC_NAME, value) }

    var outroMusicPath: String
        get() = prefs.getString(OUTRO_MUSIC_PATH, "") ?: ""
        set(value) = prefs.edit { putString(OUTRO_MUSIC_PATH, value) }

    var outroMusicName: String
        get() = prefs.getString(OUTRO_MUSIC_NAME, "") ?: ""
        set(value) = prefs.edit { putString(OUTRO_MUSIC_NAME, value) }

    var mixDelaySec: Float
        get() = prefs.getFloat(MIX_DELAY_SEC, DEFAULT_MIX_DELAY_SEC).coerceIn(0f, 3600f)
        set(value) = prefs.edit { putFloat(MIX_DELAY_SEC, value.coerceIn(0f, 3600f)) }

    var mixFadeSec: Float
        get() = prefs.getFloat(MIX_FADE_SEC, DEFAULT_MIX_FADE_SEC).coerceIn(0f, 60f)
        set(value) = prefs.edit { putFloat(MIX_FADE_SEC, value.coerceIn(0f, 60f)) }

    var mixDuckVol: Float
        get() = prefs.getFloat(MIX_DUCK_VOL, DEFAULT_MIX_DUCK_VOL).coerceIn(0f, 1f)
        set(value) = prefs.edit { putFloat(MIX_DUCK_VOL, value.coerceIn(0f, 1f)) }

    var mixOutroLeadSec: Float
        get() = prefs.getFloat(MIX_OUTRO_LEAD_SEC, DEFAULT_MIX_OUTRO_LEAD_SEC).coerceIn(0f, 600f)
        set(value) = prefs.edit { putFloat(MIX_OUTRO_LEAD_SEC, value.coerceIn(0f, 600f)) }

    var mixExportExtension: Int
        get() {
            val v = prefs.getInt(MIX_EXPORT_EXTENSION, DEFAULT_MIX_EXPORT_EXTENSION)
            return if (v == EXTENSION_M4A) EXTENSION_M4A else EXTENSION_MP3
        }
        set(value) {
            val normalized = if (value == EXTENSION_M4A) EXTENSION_M4A else EXTENSION_MP3
            prefs.edit { putInt(MIX_EXPORT_EXTENSION, normalized) }
        }

    var mixExportBitrateKbps: Int
        get() = prefs.getInt(MIX_EXPORT_BITRATE_KBPS, DEFAULT_MIX_EXPORT_BITRATE_KBPS).coerceIn(32, 320)
        set(value) = prefs.edit { putInt(MIX_EXPORT_BITRATE_KBPS, value.coerceIn(32, 320)) }

    fun getMixExportExtensionString(): String =
        if (mixExportExtension == EXTENSION_M4A) "m4a" else "mp3"

    fun getMixExportFormatLabel(): String =
        if (mixExportExtension == EXTENSION_M4A) "M4A (AAC)" else "MP3"

    var listViewMode: String
        get() = prefs.getString(LIST_VIEW_MODE, VIEW_MODE_LIST) ?: VIEW_MODE_LIST
        set(value) {
            val normalized = if (value == VIEW_MODE_TIMELINE) VIEW_MODE_TIMELINE else VIEW_MODE_LIST
            prefs.edit { putString(LIST_VIEW_MODE, normalized) }
        }

    fun isTimelineViewMode(): Boolean = listViewMode == VIEW_MODE_TIMELINE

    var timelineWallpaperSelection: String
        get() = prefs.getString(TIMELINE_WALLPAPER_SELECTION, "") ?: ""
        set(value) = prefs.edit { putString(TIMELINE_WALLPAPER_SELECTION, value) }

    var timelineWallpaperCycleIndex: Int
        get() = prefs.getInt(TIMELINE_WALLPAPER_CYCLE_INDEX, 0)
        set(value) = prefs.edit { putInt(TIMELINE_WALLPAPER_CYCLE_INDEX, value) }

    fun sharedPrefs(): android.content.SharedPreferences = prefs
}
