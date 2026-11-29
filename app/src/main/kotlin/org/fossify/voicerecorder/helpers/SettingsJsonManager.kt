package org.fossify.voicerecorder.helpers

import android.content.Context
import org.fossify.voicerecorder.extensions.config
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import kotlin.math.floor

object SettingsJsonManager {

    private const val SCHEMA_VERSION = 1
    private const val APP_NAME = "wdRecorder"

    private val EXCLUDED_EXACT_KEYS = setOf(
        WEBDAV_PASSWORD_ENC,
        WHISPER_WEBDAV_PASSWORD_ENC,
        ONNX_WEBDAV_PASSWORD_ENC,
        DEFAULT_THEME_INITIALIZED,
        WAS_MIC_MODE_WARNING_SHOWN,
        LAST_RECYCLE_BIN_CHECK,
        "app_run_count",
        "app_sideloading_status",
        "app_id",
        "internal_storage_path",
        "sd_card_path",
        "password_hash",
        "last_used_view_pager_page",
        "last_conflict_resolution",
        "was_shared_theme_forced",
        "was_shared_theme_after_o_shown",
        "was_custom_theme_switch_description_shown",
        "was_app_on_sd_shown",
        "was_upgraded_from_free_shown",
        "was_orange_icon_checked",
        "had_thank_you_installed"
    )

    private val EXCLUDED_PREFIXES = listOf(
        BOOKMARKS_BY_PATH_PREFIX,
        "tree_uri",
        "otg_",
        "sd_card_"
    )

    private sealed class TypedParam {
        data class BoolParam(val value: Boolean) : TypedParam()
        data class IntParam(val value: Int) : TypedParam()
        data class LongParam(val value: Long) : TypedParam()
        data class FloatParam(val value: Float) : TypedParam()
        data class StringParam(val value: String) : TypedParam()
        data class StringSetParam(val value: Set<String>) : TypedParam()
    }

    private fun isExcludedKey(key: String): Boolean {
        if (key in EXCLUDED_EXACT_KEYS) return true
        if (key.endsWith("_password_enc")) return true
        return EXCLUDED_PREFIXES.any { key.startsWith(it) }
    }

    fun exportToJson(context: Context): String {
        val cfg = context.config
        val combined = linkedMapOf<String, Any?>()

        // Seed all explicit configurable wdRecorder parameters so current values & types are always present
        combined[EXTENSION] = cfg.extension
        combined[BITRATE] = cfg.bitrate
        combined[SAMPLING_RATE] = cfg.samplingRate
        combined[MICROPHONE_MODE] = cfg.microphoneMode
        combined[PREFERRED_MIC_KEY] = cfg.preferredMicKey
        combined[FILENAME_PATTERN] = cfg.filenamePattern
        combined[RECORD_AFTER_LAUNCH] = cfg.recordAfterLaunch
        combined[KEEP_SCREEN_ON] = cfg.keepScreenOn
        combined[AUTO_PAUSE_ON_SILENCE] = cfg.autoPauseOnSilence
        combined[AUTO_NORMALIZE_AUDIO] = cfg.autoNormalizeAudio
        combined[NORMALIZE_TARGET_DB] = cfg.normalizeTargetDb
        combined[USE_RECYCLE_BIN] = cfg.useRecycleBin
        combined[PLAYBACK_SPEED_TENTHS] = cfg.playbackSpeedTenths
        combined[SKIP_SILENCE_ENABLED] = cfg.skipSilenceEnabled
        combined[INTER_WORD_SILENCE_MS] = cfg.interWordSilenceMs
        combined[WEBDAV_URL] = cfg.webDavUrl
        combined[WEBDAV_USERNAME] = cfg.webDavUsername
        combined[WEBDAV_AUTO_UPLOAD] = cfg.webDavAutoUpload
        combined[WHISPER_WEBDAV_URL] = cfg.whisperWebDavUrl
        combined[WHISPER_WEBDAV_USERNAME] = cfg.whisperWebDavUsername
        combined[ONNX_WEBDAV_URL] = cfg.onnxWebDavUrl
        combined[ONNX_WEBDAV_USERNAME] = cfg.onnxWebDavUsername
        combined[SELECTED_STT_MODEL_ID] = cfg.selectedSttModelId
        combined[TRANSCRIPTION_LANGUAGE] = cfg.transcriptionLanguage
        combined[TRANSCRIPTION_TRIM_SILENCE] = cfg.transcriptionTrimSilence
        combined[TRANSCRIPTION_FAST_MODE] = cfg.transcriptionFastMode
        combined[TRANSCRIPTION_SEGMENT_MINUTES] = cfg.transcriptionSegmentMinutes
        combined[DIAGNOSTIC_LOGS_ENABLED] = cfg.diagnosticLogsEnabled
        combined[INTRO_MUSIC_PATH] = cfg.introMusicPath
        combined[INTRO_MUSIC_NAME] = cfg.introMusicName
        combined[OUTRO_MUSIC_PATH] = cfg.outroMusicPath
        combined[OUTRO_MUSIC_NAME] = cfg.outroMusicName
        combined[MIX_DELAY_SEC] = cfg.mixDelaySec
        combined[MIX_FADE_SEC] = cfg.mixFadeSec
        combined[MIX_DUCK_VOL] = cfg.mixDuckVol
        combined[MIX_OUTRO_LEAD_SEC] = cfg.mixOutroLeadSec
        combined[MIX_EXPORT_EXTENSION] = cfg.mixExportExtension
        combined[MIX_EXPORT_BITRATE_KBPS] = cfg.mixExportBitrateKbps
        combined[LIST_VIEW_MODE] = cfg.listViewMode

        // Merge all remaining non-sensitive user preferences (theme, language, date format, etc.)
        for ((k, v) in cfg.sharedPrefs().all) {
            if (!isExcludedKey(k) && v != null) {
                combined[k] = v
            }
        }

        val paramsObj = JSONObject()
        for (key in combined.keys.sorted()) {
            val value = combined[key] ?: continue
            val entryObj = when (value) {
                is Boolean -> JSONObject().put("type", "boolean").put("value", value)
                is Int -> JSONObject().put("type", "int").put("value", value)
                is Long -> JSONObject().put("type", "long").put("value", value)
                is Float -> JSONObject().put("type", "float").put("value", value.toDouble())
                is Double -> JSONObject().put("type", "float").put("value", value)
                is String -> JSONObject().put("type", "string").put("value", value)
                is Set<*> -> {
                    val arr = JSONArray()
                    value.filterIsInstance<String>().sorted().forEach { arr.put(it) }
                    JSONObject().put("type", "string_set").put("value", arr)
                }
                else -> null
            }
            if (entryObj != null) {
                paramsObj.put(key, entryObj)
            }
        }

        val root = JSONObject()
        root.put("schemaVersion", SCHEMA_VERSION)
        root.put("app", APP_NAME)
        root.put("parameters", paramsObj)
        return root.toString(2)
    }

    fun validateAndImportJson(context: Context, rawJson: String): Result<Int> {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("El contenido JSON está vacío"))
        }

        val parsedAny = try {
            val tokener = JSONTokener(trimmed)
            val first = tokener.nextValue()
            while (tokener.more()) {
                val ch = tokener.next()
                if (!ch.isWhitespace()) {
                    return Result.failure(IllegalArgumentException("Texto adicional inesperado después del objeto JSON"))
                }
            }
            first
        } catch (e: JSONException) {
            return Result.failure(IllegalArgumentException("Sintaxis JSON incorrecta: ${e.message ?: "error de formato"}"))
        }

        val root = parsedAny as? JSONObject
            ?: return Result.failure(IllegalArgumentException("El JSON debe tener un objeto raíz { ... }"))

        if (root.has("app")) {
            val appName = root.opt("app") as? String
                ?: return Result.failure(IllegalArgumentException("El campo 'app' debe ser texto"))
            if (!appName.equals(APP_NAME, ignoreCase = true)) {
                return Result.failure(IllegalArgumentException("Archivo incompatible (app='$appName', esperado '$APP_NAME')"))
            }
        }

        if (root.has("schemaVersion")) {
            val verAny = root.opt("schemaVersion")
            val ver = (verAny as? Number)?.toDouble()
            if (ver == null || ver != SCHEMA_VERSION.toDouble() || verAny is Boolean) {
                return Result.failure(IllegalArgumentException("Versión de esquema incompatible ($verAny)"))
            }
        }

        val paramsObj = root.opt("parameters") as? JSONObject
            ?: return Result.failure(IllegalArgumentException("Falta el objeto 'parameters' con la estructura esperada"))

        val keys = paramsObj.keys()
        if (!keys.hasNext()) {
            return Result.failure(IllegalArgumentException("El objeto 'parameters' no contiene parámetros"))
        }

        val validated = linkedMapOf<String, TypedParam>()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key.isBlank()) {
                return Result.failure(IllegalArgumentException("Existe un parámetro con nombre vacío"))
            }
            if (isExcludedKey(key)) {
                continue
            }

            val entry = paramsObj.opt(key) as? JSONObject
                ?: return Result.failure(
                    IllegalArgumentException("El parámetro '$key' debe ser un objeto {\"type\": ..., \"value\": ...}")
                )

            if (!entry.has("type") || !entry.has("value") || entry.isNull("value")) {
                return Result.failure(
                    IllegalArgumentException("El parámetro '$key' debe incluir 'type' y 'value'")
                )
            }

            val typeStr = entry.opt("type") as? String
                ?: return Result.failure(IllegalArgumentException("El campo 'type' de '$key' debe ser texto"))
            val rawVal = entry.get("value")

            val typedParam = parseTypedParam(key, typeStr, rawVal)
                .getOrElse { return Result.failure(it) }
            validated[key] = typedParam
        }

        if (validated.isEmpty()) {
            return Result.failure(IllegalArgumentException("No se encontraron parámetros importables válidos"))
        }

        val editor = context.config.sharedPrefs().edit()
        for ((key, typed) in validated) {
            when (typed) {
                is TypedParam.BoolParam -> editor.putBoolean(key, typed.value)
                is TypedParam.IntParam -> editor.putInt(key, typed.value)
                is TypedParam.LongParam -> editor.putLong(key, typed.value)
                is TypedParam.FloatParam -> editor.putFloat(key, typed.value)
                is TypedParam.StringParam -> editor.putString(key, typed.value)
                is TypedParam.StringSetParam -> editor.putStringSet(key, typed.value)
            }
        }
        editor.apply()

        DiagnosticLogger.logEvent(
            context,
            "SettingsJsonImport",
            "Parámetros importados desde JSON (${validated.size} claves)"
        )
        return Result.success(validated.size)
    }

    private fun parseTypedParam(key: String, type: String, rawVal: Any): Result<TypedParam> {
        return when (type) {
            "boolean" -> {
                if (rawVal !is Boolean) {
                    Result.failure(IllegalArgumentException("'$key' espera un booleano (true/false)"))
                } else {
                    Result.success(TypedParam.BoolParam(rawVal))
                }
            }

            "int" -> {
                if (rawVal !is Number || rawVal is Boolean) {
                    Result.failure(IllegalArgumentException("'$key' espera un número entero (int)"))
                } else {
                    val d = rawVal.toDouble()
                    if (!d.isFinite() || floor(d) != d || d < Int.MIN_VALUE || d > Int.MAX_VALUE) {
                        Result.failure(IllegalArgumentException("'$key' fuera de rango para entero (int)"))
                    } else {
                        Result.success(TypedParam.IntParam(rawVal.toInt()))
                    }
                }
            }

            "long" -> {
                if (rawVal !is Number || rawVal is Boolean) {
                    Result.failure(IllegalArgumentException("'$key' espera un entero largo (long)"))
                } else {
                    val longVal = when (rawVal) {
                        is Long -> rawVal
                        is Int -> rawVal.toLong()
                        else -> {
                            val d = rawVal.toDouble()
                            if (!d.isFinite() || floor(d) != d) {
                                return Result.failure(IllegalArgumentException("'$key' no es un entero válido (long)"))
                            }
                            rawVal.toLong()
                        }
                    }
                    Result.success(TypedParam.LongParam(longVal))
                }
            }

            "float" -> {
                if (rawVal !is Number || rawVal is Boolean) {
                    Result.failure(IllegalArgumentException("'$key' espera un número decimal (float)"))
                } else {
                    val f = rawVal.toFloat()
                    if (!f.isFinite()) {
                        Result.failure(IllegalArgumentException("'$key' tiene un valor numérico no finito"))
                    } else {
                        Result.success(TypedParam.FloatParam(f))
                    }
                }
            }

            "string" -> {
                if (rawVal !is String) {
                    Result.failure(IllegalArgumentException("'$key' espera una cadena de texto (string)"))
                } else {
                    Result.success(TypedParam.StringParam(rawVal))
                }
            }

            "string_set" -> {
                if (rawVal !is JSONArray) {
                    Result.failure(IllegalArgumentException("'$key' espera un array de textos (string_set)"))
                } else {
                    val set = linkedSetOf<String>()
                    for (i in 0 until rawVal.length()) {
                        val elem = rawVal.opt(i)
                        if (elem !is String) {
                            return Result.failure(IllegalArgumentException("Todos los elementos de '$key' deben ser texto"))
                        }
                        set.add(elem)
                    }
                    Result.success(TypedParam.StringSetParam(set))
                }
            }

            else -> Result.failure(IllegalArgumentException("Tipo desconocido '$type' en parámetro '$key'"))
        }
    }
}
