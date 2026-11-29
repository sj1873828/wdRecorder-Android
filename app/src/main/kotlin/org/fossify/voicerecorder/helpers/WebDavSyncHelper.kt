package org.fossify.voicerecorder.helpers

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.core.net.toUri
import org.fossify.commons.extensions.getFilenameFromPath
import org.fossify.commons.extensions.getMimeType
import org.fossify.commons.extensions.toast
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.extensions.config
import org.fossify.voicerecorder.models.Events
import org.fossify.voicerecorder.models.Recording
import org.fossify.voicerecorder.models.RecordingFolder
import org.greenrobot.eventbus.EventBus
import java.io.File
import java.util.concurrent.Executors

object WebDavSyncHelper {
    private val uploadExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun uploadRecordingAsync(context: Context, savedUri: Uri?, recordingPath: String) {
        val appContext = context.applicationContext
        val config = appContext.config
        if (!config.isWebDavConfigured() || !config.webDavAutoUpload) {
            return
        }

        val serverUrl = config.webDavUrl
        val username = config.webDavUsername
        val password = config.webDavPassword
        val filename = recordingPath.getFilenameFromPath().ifBlank { "recording.m4a" }
        val mimeType = recordingPath.getMimeType()
        val relativeDir = RecordingFolderHelper.getRelativeFolderForRecording(appContext, recordingPath)

        uploadExecutor.execute {
            val file = File(recordingPath)
            val contentLength = when {
                file.exists() && file.length() > 0 -> file.length()
                savedUri != null -> {
                    try {
                        appContext.contentResolver.openAssetFileDescriptor(savedUri, "r")?.use {
                            it.length
                        } ?: -1L
                    } catch (_: Exception) {
                        -1L
                    }
                }
                else -> -1L
            }

            if (file.exists() && file.length() == 0L) {
                return@execute
            }

            val result = WebDavClient.uploadFileToRelativeFolder(
                serverUrl = serverUrl,
                relativeDirPath = relativeDir,
                username = username,
                password = password,
                filename = filename,
                mimeType = mimeType,
                contentLength = contentLength
            ) {
                when {
                    file.exists() && file.canRead() -> file.inputStream()
                    savedUri != null -> appContext.contentResolver.openInputStream(savedUri)
                    else -> null
                }
            }

            mainHandler.post {
                result.onSuccess {
                    appContext.toast(appContext.getString(R.string.webdav_upload_success, filename))
                    EventBus.getDefault().post(Events.CloudRecordingsUpdated())
                }.onFailure { error ->
                    DiagnosticLogger.logError(appContext, "WebDavSyncHelper", "Error subiendo '$filename' a WebDAV", error)
                    val reason = error.localizedMessage ?: error.javaClass.simpleName
                    appContext.toast(appContext.getString(R.string.webdav_upload_failed, reason))
                }
            }
        }
    }

    fun uploadExistingRecordingsAsync(
        context: Context,
        recordings: List<Recording>,
        onFinished: (uploadedCount: Int, errorMessage: String?) -> Unit
    ) {
        val appContext = context.applicationContext
        val config = appContext.config
        if (!config.isWebDavConfigured()) {
            mainHandler.post {
                onFinished(0, appContext.getString(R.string.webdav_not_configured))
            }
            return
        }

        val serverUrl = config.webDavUrl
        val username = config.webDavUsername
        val password = config.webDavPassword

        uploadExecutor.execute {
            var uploadedCount = 0
            var lastError: String? = null

            for (recording in recordings) {
                val file = File(recording.path)
                val uri = if (recording.path.startsWith("content://")) recording.path.toUri() else null
                val contentLength = if (recording.size > 0) recording.size.toLong() else -1L
                val mimeType = recording.title.getMimeType()
                val relativeDir = RecordingFolderHelper.getRelativeFolderForRecording(appContext, recording.path)

                val res = WebDavClient.uploadFileToRelativeFolder(
                    serverUrl = serverUrl,
                    relativeDirPath = relativeDir,
                    username = username,
                    password = password,
                    filename = recording.title,
                    mimeType = mimeType,
                    contentLength = contentLength
                ) {
                    when {
                        uri != null -> appContext.contentResolver.openInputStream(uri)
                        file.exists() -> file.inputStream()
                        else -> null
                    }
                }

                res.onSuccess {
                    uploadedCount++
                }.onFailure { err ->
                    DiagnosticLogger.logError(appContext, "WebDavSyncHelper", "Error en subida por lotes '${recording.title}'", err)
                    lastError = err.localizedMessage ?: err.javaClass.simpleName
                }
            }

            mainHandler.post {
                if (uploadedCount > 0) {
                    EventBus.getDefault().post(Events.CloudRecordingsUpdated())
                }
                onFinished(uploadedCount, lastError)
            }
        }
    }

    fun uploadFolderAsync(
        context: Context,
        folder: RecordingFolder,
        recordingsInFolder: List<Recording>,
        onFinished: (uploadedCount: Int, errorMessage: String?) -> Unit
    ) {
        val appContext = context.applicationContext
        val config = appContext.config
        if (!config.isWebDavConfigured()) {
            mainHandler.post {
                onFinished(0, appContext.getString(R.string.webdav_not_configured))
            }
            return
        }

        val serverUrl = config.webDavUrl
        val username = config.webDavUsername
        val password = config.webDavPassword

        uploadExecutor.execute {
            val mkResult = WebDavClient.createDirectoryPath(
                serverUrl = serverUrl,
                relativeDirPath = folder.relativePath,
                username = username,
                password = password
            )
            if (mkResult.isFailure) {
                val err = mkResult.exceptionOrNull()?.localizedMessage ?: "Failed to create remote folder"
                mainHandler.post { onFinished(0, err) }
                return@execute
            }

            var uploadedCount = 0
            var lastError: String? = null
            for (recording in recordingsInFolder) {
                val file = File(recording.path)
                val uri = if (recording.path.startsWith("content://")) recording.path.toUri() else null
                val contentLength = if (recording.size > 0) recording.size.toLong() else -1L
                val mimeType = recording.title.getMimeType()

                val res = WebDavClient.uploadFileToRelativeFolder(
                    serverUrl = serverUrl,
                    relativeDirPath = folder.relativePath,
                    username = username,
                    password = password,
                    filename = recording.title,
                    mimeType = mimeType,
                    contentLength = contentLength
                ) {
                    when {
                        uri != null -> appContext.contentResolver.openInputStream(uri)
                        file.exists() -> file.inputStream()
                        else -> null
                    }
                }
                res.onSuccess { uploadedCount++ }.onFailure { err ->
                    lastError = err.localizedMessage ?: err.javaClass.simpleName
                }
            }

            mainHandler.post {
                EventBus.getDefault().post(Events.CloudRecordingsUpdated())
                onFinished(uploadedCount, lastError)
            }
        }
    }

    fun createFolderAsync(
        context: Context,
        relativeDirPath: String,
        onFinished: ((Result<Unit>) -> Unit)? = null
    ) {
        val appContext = context.applicationContext
        val config = appContext.config
        if (!config.isWebDavConfigured() || relativeDirPath.isBlank()) {
            onFinished?.let { mainHandler.post { it(Result.success(Unit)) } }
            return
        }

        val serverUrl = config.webDavUrl
        val username = config.webDavUsername
        val password = config.webDavPassword

        uploadExecutor.execute {
            val res = WebDavClient.createDirectoryPath(serverUrl, relativeDirPath, username, password)
            mainHandler.post {
                if (res.isSuccess) {
                    EventBus.getDefault().post(Events.CloudRecordingsUpdated())
                }
                onFinished?.invoke(res)
            }
        }
    }

    fun renameFolderAsync(
        context: Context,
        oldRelativePath: String,
        newRelativePath: String,
        onFinished: ((Result<Unit>) -> Unit)? = null
    ) {
        val appContext = context.applicationContext
        val config = appContext.config
        if (!config.isWebDavConfigured() || oldRelativePath.isBlank() || newRelativePath.isBlank()) {
            onFinished?.let { mainHandler.post { it(Result.success(Unit)) } }
            return
        }

        val serverUrl = config.webDavUrl
        val username = config.webDavUsername
        val password = config.webDavPassword

        uploadExecutor.execute {
            val res = WebDavClient.moveRemotePath(
                serverUrl = serverUrl,
                sourceRelativePath = oldRelativePath,
                destRelativePath = newRelativePath,
                isDirectory = true,
                username = username,
                password = password
            )
            mainHandler.post {
                if (res.isSuccess) {
                    EventBus.getDefault().post(Events.CloudRecordingsUpdated())
                }
                onFinished?.invoke(res)
            }
        }
    }

    fun deleteFolderAsync(
        context: Context,
        relativePath: String,
        onFinished: ((Result<Unit>) -> Unit)? = null
    ) {
        val appContext = context.applicationContext
        val config = appContext.config
        if (!config.isWebDavConfigured() || relativePath.isBlank()) {
            onFinished?.let { mainHandler.post { it(Result.success(Unit)) } }
            return
        }

        val serverUrl = config.webDavUrl
        val username = config.webDavUsername
        val password = config.webDavPassword

        uploadExecutor.execute {
            val res = WebDavClient.deleteRemotePath(
                serverUrl = serverUrl,
                relativePath = relativePath,
                isDirectory = true,
                username = username,
                password = password
            )
            mainHandler.post {
                if (res.isSuccess) {
                    EventBus.getDefault().post(Events.CloudRecordingsUpdated())
                }
                onFinished?.invoke(res)
            }
        }
    }

    fun moveRecordingOnWebDavAsync(
        context: Context,
        oldRelativeFilePath: String,
        newRelativeFilePath: String,
        onFinished: ((Result<Unit>) -> Unit)? = null
    ) {
        val appContext = context.applicationContext
        val config = appContext.config
        if (!config.isWebDavConfigured() || oldRelativeFilePath.isBlank() || newRelativeFilePath.isBlank()) {
            onFinished?.let { mainHandler.post { it(Result.success(Unit)) } }
            return
        }

        val serverUrl = config.webDavUrl
        val username = config.webDavUsername
        val password = config.webDavPassword

        uploadExecutor.execute {
            val res = WebDavClient.moveRemotePath(
                serverUrl = serverUrl,
                sourceRelativePath = oldRelativeFilePath,
                destRelativePath = newRelativeFilePath,
                isDirectory = false,
                username = username,
                password = password
            )
            mainHandler.post {
                if (res.isSuccess) {
                    EventBus.getDefault().post(Events.CloudRecordingsUpdated())
                }
                onFinished?.invoke(res)
            }
        }
    }
}
