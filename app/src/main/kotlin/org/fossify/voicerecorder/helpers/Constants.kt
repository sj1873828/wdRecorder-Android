@file:Suppress("MagicNumber")

package org.fossify.voicerecorder.helpers

const val REPOSITORY_NAME = "Voice-Recorder"

const val RECORDER_RUNNING_NOTIF_ID = 10000
const val SYNC_RUNNING_NOTIF_ID = 10001
const val SYNC_DONE_NOTIF_ID = 10002

private const val PATH = "com.fossify.voicerecorder.action."
const val GET_RECORDER_INFO = PATH + "GET_RECORDER_INFO"
const val STOP_AMPLITUDE_UPDATE = PATH + "STOP_AMPLITUDE_UPDATE"
const val TOGGLE_PAUSE = PATH + "TOGGLE_PAUSE"
const val CANCEL_RECORDING = PATH + "CANCEL_RECORDING"
const val SAVE_RECORDING = PATH + "SAVE_RECORDING"
const val ADD_BOOKMARK = PATH + "ADD_BOOKMARK"
const val RESUME_FROM_POSITION = PATH + "RESUME_FROM_POSITION"
const val CONTINUE_RECORDING = PATH + "CONTINUE_RECORDING"
const val ACTION_SAVE_AND_SYNC_RECORDING = PATH + "SAVE_AND_SYNC_RECORDING"
const val EXTRA_RESUME_POSITION_MS = "extra_resume_position_ms"
const val EXTRA_BOOKMARK_POSITION_MS = "extra_bookmark_position_ms"
const val EXTRA_CONTINUE_PATH = "extra_continue_path"
const val EXTRA_CONTINUE_TITLE = "extra_continue_title"
const val EXTRA_SYNC_TEMP_DIR = "extra_sync_temp_dir"
const val EXTRA_SYNC_SEGMENT_PATHS = "extra_sync_segment_paths"
const val EXTRA_SYNC_TARGET_PATH = "extra_sync_target_path"
const val EXTRA_SYNC_EXTENSION = "extra_sync_extension"
const val EXTRA_SYNC_EXT_STRING = "extra_sync_ext_string"
const val EXTRA_SYNC_CONTINUING = "extra_sync_continuing"
const val EXTRA_SYNC_OMIT_SILENCES = "extra_sync_omit_silences"
const val EXTRA_SYNC_BOOKMARKS_MS = "extra_sync_bookmarks_ms"

const val EXTENSION_M4A = 0
const val EXTENSION_MP3 = 1
const val EXTENSION_OGG = 2

val BITRATES_MP3 = arrayListOf(
    8000, 16000, 24000, 32000, 64000, 96000, 128000, 160000, 192000, 256000, 320000
)
val BITRATES_M4A = arrayListOf(
    8000, 14000, 24000, 28000, 32000, 64000, 96000, 128000, 160000, 192000, 288000
)
val BITRATES_OPUS = arrayListOf(
    8000, 16000, 24000, 32000, 64000, 96000, 128000, 160000, 192000, 256000, 320000
)
val BITRATES = mapOf(
    EXTENSION_M4A to BITRATES_M4A,
    EXTENSION_MP3 to BITRATES_MP3,
    EXTENSION_OGG to BITRATES_OPUS
)
const val DEFAULT_BITRATE = 96000

val SAMPLING_RATES_MP3 = arrayListOf(8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000)
val SAMPLING_RATES_M4A = arrayListOf(11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000)
val SAMPLING_RATES_OPUS = arrayListOf(8000, 12000, 16000, 24000, 48000)
val SAMPLING_RATES = mapOf(
    EXTENSION_M4A to SAMPLING_RATES_M4A,
    EXTENSION_MP3 to SAMPLING_RATES_MP3,
    EXTENSION_OGG to SAMPLING_RATES_OPUS
)
const val DEFAULT_SAMPLING_RATE = 48000

// sampling rate -> [min bitrate, max bitrate]
// according to https://redmine.digispot.ru/projects/support-eng/wiki/Recommended_Sampling_Rate_and_Bitrate_Combinations_for_AAC_codec
val SAMPLING_RATE_BITRATE_LIMITS_M4A = mapOf(
    11025 to arrayListOf(8000, 15999),
    12000 to arrayListOf(8000, 15999),
    16000 to arrayListOf(8000, 31999),
    22050 to arrayListOf(24000, 31999),
    24000 to arrayListOf(24000, 31999),
    32000 to arrayListOf(32000, 160000),
    44100 to arrayListOf(56000, 160000),
    48000 to arrayListOf(56000, 288000)
)

// according to https://svn.code.sf.net/p/lame/svn/trunk/lame/doc/html/detailed.html#b
val SAMPLING_RATE_BITRATE_LIMITS_MP3 = mapOf(
    8000 to arrayListOf(8000, 64000),
    11025 to arrayListOf(8000, 64000),
    12000 to arrayListOf(8000, 64000),
    16000 to arrayListOf(8000, 160000),
    22050 to arrayListOf(8000, 160000),
    24000 to arrayListOf(8000, 160000),
    32000 to arrayListOf(32000, 320000),
    44100 to arrayListOf(32000, 320000),
    48000 to arrayListOf(32000, 320000)
)

// OPUS has only recommendations for bitrate, no limits: https://www.rfc-editor.org/rfc/rfc7587#section-3.1.1
// only minimum value is set according to them
val SAMPLING_RATE_BITRATE_LIMITS_OPUS = mapOf(
    8000 to arrayListOf(8000, 320000),
    12000 to arrayListOf(16000, 320000),
    16000 to arrayListOf(28000, 320000),
    24000 to arrayListOf(48000, 320000),
    48000 to arrayListOf(64000, 320000)
)

val SAMPLING_RATE_BITRATE_LIMITS = mapOf(
    EXTENSION_M4A to SAMPLING_RATE_BITRATE_LIMITS_M4A,
    EXTENSION_MP3 to SAMPLING_RATE_BITRATE_LIMITS_MP3,
    EXTENSION_OGG to SAMPLING_RATE_BITRATE_LIMITS_OPUS
)

const val RECORDING_RUNNING = 0
const val RECORDING_STOPPED = 1
const val RECORDING_PAUSED = 2

const val IS_RECORDING = "is_recording"
const val TOGGLE_WIDGET_UI = "toggle_widget_ui"

// shared preferences
const val SAVE_RECORDINGS = "save_recordings"
const val EXTENSION = "extension"
const val MICROPHONE_MODE = "microphone_mode"
const val BITRATE = "bitrate"
const val SAMPLING_RATE = "sampling_rate"
const val RECORD_AFTER_LAUNCH = "record_after_launch"
const val USE_RECYCLE_BIN = "use_recycle_bin"
const val LAST_RECYCLE_BIN_CHECK = "last_recycle_bin_check"
const val KEEP_SCREEN_ON = "keep_screen_on"
const val WAS_MIC_MODE_WARNING_SHOWN = "was_mic_mode_warning_shown"
const val FILENAME_PATTERN = "filename_pattern"
const val WEBDAV_URL = "webdav_url"
const val WEBDAV_USERNAME = "webdav_username"
const val WEBDAV_PASSWORD_ENC = "webdav_password_enc"
const val WEBDAV_AUTO_UPLOAD = "webdav_auto_upload"
const val DEFAULT_THEME_INITIALIZED = "default_theme_initialized_0288d1"
const val PLAYBACK_SPEED_TENTHS = "playback_speed_tenths"
const val SKIP_SILENCE_ENABLED = "skip_silence_enabled"
const val INTER_WORD_SILENCE_MS = "inter_word_silence_ms"
const val BOOKMARKS_BY_PATH_PREFIX = "bookmarks_path_"

// Auto-pause on silence during recording
const val AUTO_PAUSE_ON_SILENCE = "auto_pause_on_silence"

// Audio normalization, AGC & optimal target loudness (dBFS)
const val AUTO_NORMALIZE_AUDIO = "auto_normalize_audio"
const val NORMALIZE_TARGET_DB = "normalize_target_db"
const val DEFAULT_AUTO_NORMALIZE_AUDIO = false
const val DEFAULT_NORMALIZE_TARGET_DB = -16.0f
val NORMALIZE_TARGET_DB_PRESETS = listOf(-20.0f, -18.0f, -16.0f, -14.0f, -12.0f)

// List vs Skyro Timeline View Mode & Wallpapers
const val LIST_VIEW_MODE = "list_view_mode"
const val VIEW_MODE_LIST = "list"
const val VIEW_MODE_TIMELINE = "timeline"
const val TIMELINE_WALLPAPER_SELECTION = "timeline_wallpaper_selection"
const val TIMELINE_WALLPAPER_CYCLE = "__cycle__"
const val TIMELINE_WALLPAPER_CYCLE_INDEX = "timeline_wallpaper_cycle_index"

// Transcription & Offline STT Model WebDAV configs
const val WHISPER_WEBDAV_URL = "whisper_webdav_url"
const val WHISPER_WEBDAV_USERNAME = "whisper_webdav_username"
const val WHISPER_WEBDAV_PASSWORD_ENC = "whisper_webdav_password_enc"

const val ONNX_WEBDAV_URL = "onnx_webdav_url"
const val ONNX_WEBDAV_USERNAME = "onnx_webdav_username"
const val ONNX_WEBDAV_PASSWORD_ENC = "onnx_webdav_password_enc"

const val SELECTED_STT_MODEL_ID = "selected_stt_model_id"
const val TRANSCRIPTION_LANGUAGE = "transcription_language"
const val TRANSCRIPTION_TRIM_SILENCE = "transcription_trim_silence"
const val TRANSCRIPTION_FAST_MODE = "transcription_fast_mode"
const val TRANSCRIPTION_SEGMENT_MINUTES = "transcription_segment_minutes"

// Manual microphone input source selection
const val PREFERRED_MIC_KEY = "preferred_mic_key"
const val PREFERRED_MIC_AUTO = "auto"
const val PREFERRED_MIC_BUILTIN = "builtin"
const val PREFERRED_MIC_REAR = "builtin_rear"

// Diagnostic logging
const val DIAGNOSTIC_LOGS_ENABLED = "diagnostic_logs_enabled"

// Program intro/outro music & mixing settings
const val INTRO_MUSIC_PATH = "intro_music_path"
const val INTRO_MUSIC_NAME = "intro_music_name"
const val OUTRO_MUSIC_PATH = "outro_music_path"
const val OUTRO_MUSIC_NAME = "outro_music_name"
const val MIX_DELAY_SEC = "mix_delay_sec"
const val MIX_FADE_SEC = "mix_fade_sec"
const val MIX_DUCK_VOL = "mix_duck_vol"
const val MIX_OUTRO_LEAD_SEC = "mix_outro_lead_sec"
const val MIX_EXPORT_EXTENSION = "mix_export_extension"
const val MIX_EXPORT_BITRATE_KBPS = "mix_export_bitrate_kbps"

const val DEFAULT_MIX_DELAY_SEC = 45.0f
const val DEFAULT_MIX_FADE_SEC = 2.0f
const val DEFAULT_MIX_DUCK_VOL = 0.25f
const val DEFAULT_MIX_OUTRO_LEAD_SEC = 10.0f
const val DEFAULT_MIX_EXPORT_EXTENSION = EXTENSION_MP3
const val DEFAULT_MIX_EXPORT_BITRATE_KBPS = 128
val MIX_BITRATES_MP3_KBPS = listOf(64, 96, 128, 160, 192, 256, 320)
val MIX_BITRATES_M4A_KBPS = listOf(64, 96, 128, 160, 192, 256, 288)

const val DEFAULT_INTER_WORD_SILENCE_MS = 400L

const val EXTRA_EDIT_RECORDING_PATH = "extra_edit_recording_path"
const val EXTRA_EDIT_RECORDING_TITLE = "extra_edit_recording_title"
const val EXTRA_OPEN_IN_EDITOR = "extra_open_in_editor"
const val EXTRA_CLOUD_UPLOAD_URL = "extra_cloud_upload_url"
const val EXTRA_TRANSCRIPT_RECORDING_PATH = "extra_transcript_recording_path"
const val EXTRA_TRANSCRIPT_RECORDING_TITLE = "extra_transcript_recording_title"
const val EXTRA_MD_RECORDING_PATH = "extra_md_recording_path"
const val EXTRA_MD_RECORDING_TITLE = "extra_md_recording_title"
const val EXTRA_MD_IS_PENDING = "extra_md_is_pending"

const val DEFAULT_RECORDINGS_FOLDER = "Recordings"
const val DEFAULT_FILENAME_PATTERN = "%Y%M%D_%h%m%s"
