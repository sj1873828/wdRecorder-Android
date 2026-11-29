package org.fossify.voicerecorder.helpers

import android.content.Context
import android.os.Build
import org.fossify.voicerecorder.BuildConfig
import org.fossify.voicerecorder.extensions.config
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object DiagnosticLogger {
    private const val LOG_FILE_NAME = "diagnostic_logs.txt"
    private const val MAX_LOG_SIZE_BYTES = 256 * 1024 // 256 KB
    private const val TRIM_TARGET_BYTES = 192 * 1024  // 192 KB

    private val lock = Any()
    private val timestampFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat {
            return SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US)
        }
    }

    private val urlCredentialsRegex = Regex("(https?://)([^:@/\\s]+):([^@/\\s]+)@")
    private val authHeaderRegex = Regex("(?i)(authorization|bearer|basic|token|password|passwd|secret|api[_-]?key)\\s*[:=]\\s*[^\\s,;]+")

    @Volatile
    private var uncaughtHandlerInstalled = false

    fun getLogFile(context: Context): File {
        return File(context.applicationContext.filesDir, LOG_FILE_NAME)
    }

    fun isEnabled(context: Context): Boolean {
        return try {
            context.applicationContext.config.diagnosticLogsEnabled
        } catch (_: Exception) {
            false
        }
    }

    fun hasLogs(context: Context): Boolean {
        synchronized(lock) {
            val f = getLogFile(context)
            return f.exists() && f.length() > 0L
        }
    }

    fun getLogSizeBytes(context: Context): Long {
        synchronized(lock) {
            val f = getLogFile(context)
            return if (f.exists()) f.length() else 0L
        }
    }

    fun readLogs(context: Context): String {
        synchronized(lock) {
            val f = getLogFile(context)
            if (!f.exists() || f.length() <= 0L) return ""
            return try {
                f.readText(Charsets.UTF_8)
            } catch (_: Exception) {
                ""
            }
        }
    }

    fun clearLogs(context: Context): Boolean {
        synchronized(lock) {
            val f = getLogFile(context)
            return try {
                if (f.exists()) {
                    f.delete()
                } else {
                    true
                }
            } catch (_: Exception) {
                try {
                    FileOutputStream(f, false).use { it.write(ByteArray(0)) }
                    true
                } catch (_: Exception) {
                    false
                }
            }
        }
    }

    fun installUncaughtHandler(context: Context) {
        if (uncaughtHandlerInstalled) return
        val appCtx = context.applicationContext
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                if (isEnabled(appCtx)) {
                    writeRecordSync(
                        context = appCtx,
                        level = "FATAL",
                        tag = "UncaughtException",
                        description = "Excepción no controlada en hilo '${thread.name}'",
                        throwable = throwable,
                        fsync = true
                    )
                }
            } catch (_: Exception) {
                // Never interfere with crash propagation
            } finally {
                previousHandler?.uncaughtException(thread, throwable)
            }
        }
        uncaughtHandlerInstalled = true
    }

    fun logEvent(context: Context, tag: String, description: String) {
        if (!isEnabled(context)) return
        writeRecordSync(
            context = context.applicationContext,
            level = "INFO",
            tag = tag,
            description = description,
            throwable = null,
            fsync = false
        )
    }

    fun logWarning(context: Context, tag: String, description: String, throwable: Throwable? = null) {
        if (!isEnabled(context)) return
        writeRecordSync(
            context = context.applicationContext,
            level = "WARN",
            tag = tag,
            description = description,
            throwable = throwable,
            fsync = false
        )
    }

    fun logError(context: Context, tag: String, description: String, throwable: Throwable? = null) {
        if (!isEnabled(context)) return
        writeRecordSync(
            context = context.applicationContext,
            level = "ERROR",
            tag = tag,
            description = description,
            throwable = throwable,
            fsync = false
        )
    }

    private fun writeRecordSync(
        context: Context,
        level: String,
        tag: String,
        description: String,
        throwable: Throwable?,
        fsync: Boolean
    ) {
        synchronized(lock) {
            if (!isEnabled(context)) return
            val logFile = getLogFile(context)
            logFile.parentFile?.mkdirs()

            val ts = timestampFormat.get()?.format(Date()) ?: Date().toString()
            val cleanDesc = sanitize(description)
            val sb = StringBuilder(512)
            sb.append("[").append(ts).append("] ")
                .append("[").append(level).append("] ")
                .append("[").append(sanitize(tag)).append("] ")
                .append("(v").append(BuildConfig.VERSION_NAME)
                .append(" / Android ").append(Build.VERSION.RELEASE)
                .append(" API ").append(Build.VERSION.SDK_INT).append(")\n")
                .append("Descripción: ").append(cleanDesc).append('\n')

            if (throwable != null) {
                val sw = StringWriter(512)
                val pw = PrintWriter(sw)
                throwable.printStackTrace(pw)
                pw.flush()
                sb.append("StackTrace:\n").append(sanitize(sw.toString().trimEnd())).append('\n')
            }
            sb.append("------------------------------------------------------------\n")

            try {
                FileOutputStream(logFile, true).use { fos ->
                    fos.write(sb.toString().toByteArray(Charsets.UTF_8))
                    fos.flush()
                    if (fsync) {
                        try {
                            fos.fd.sync()
                        } catch (_: Exception) {
                        }
                    }
                }
                trimIfNeeded(logFile)
            } catch (_: Exception) {
            }
        }
    }

    private fun trimIfNeeded(logFile: File) {
        val len = logFile.length()
        if (len <= MAX_LOG_SIZE_BYTES) return
        try {
            val allBytes = logFile.readBytes()
            if (allBytes.size <= TRIM_TARGET_BYTES) return
            var startOffset = allBytes.size - TRIM_TARGET_BYTES
            // Advance to next newline so we keep complete lines/records
            while (startOffset < allBytes.size && allBytes[startOffset] != '\n'.code.toByte()) {
                startOffset++
            }
            if (startOffset < allBytes.size) startOffset++
            val kept = allBytes.copyOfRange(startOffset, allBytes.size)
            FileOutputStream(logFile, false).use { fos ->
                fos.write(kept)
                fos.flush()
            }
        } catch (_: Exception) {
        }
    }

    fun sanitize(raw: String): String {
        var result = urlCredentialsRegex.replace(raw) { match ->
            "${match.groupValues[1]}***:***@"
        }
        result = authHeaderRegex.replace(result) { match ->
            "${match.groupValues[1]}=<redacted>"
        }
        return result
    }
}
