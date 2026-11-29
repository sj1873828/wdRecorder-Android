package org.fossify.voicerecorder.helpers

import android.content.Context
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import org.fossify.commons.extensions.getDocumentFile
import org.fossify.commons.extensions.getDocumentSdk30
import org.fossify.commons.extensions.getMimeType
import org.fossify.commons.extensions.isPathOnSD
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.commons.helpers.isRPlus
import org.fossify.voicerecorder.extensions.config
import org.fossify.voicerecorder.extensions.createDocumentFile
import org.fossify.voicerecorder.extensions.shouldUseDirectFileAccess
import org.fossify.voicerecorder.models.Events
import org.fossify.voicerecorder.models.Recording
import org.fossify.voicerecorder.models.WebDavFile
import org.greenrobot.eventbus.EventBus
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt

object CloudDownloadHelper {

    fun downloadCloudFileToLocal(
        context: Context,
        cloudFile: WebDavFile,
        onResult: (Result<Recording>) -> Unit
    ) {
        val appContext = context.applicationContext
        ensureBackgroundThread {
            val result = downloadCloudFileBlocking(appContext, cloudFile)
            result.onSuccess {
                EventBus.getDefault().post(Events.RecordingCompleted())
            }
            onResult(result)
        }
    }

    fun downloadCloudFilesBatch(
        context: Context,
        cloudFiles: List<WebDavFile>,
        onComplete: (downloadedCount: Int, lastError: String?) -> Unit
    ) {
        val appContext = context.applicationContext
        ensureBackgroundThread {
            var count = 0
            var lastErr: String? = null
            for (file in cloudFiles) {
                val res = downloadCloudFileBlocking(appContext, file)
                res.onSuccess {
                    count++
                }.onFailure { err ->
                    lastErr = err.localizedMessage ?: err.javaClass.simpleName
                }
            }
            if (count > 0) {
                EventBus.getDefault().post(Events.RecordingCompleted())
            }
            onComplete(count, lastErr)
        }
    }

    private fun downloadCloudFileBlocking(context: Context, cloudFile: WebDavFile): Result<Recording> {
        val cfg = context.config
        val cacheDir = File(context.cacheDir, "cloud_downloads").apply { mkdirs() }
        val sanitized = cloudFile.title.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val tempFile = File(cacheDir, "tmp_${System.currentTimeMillis()}_$sanitized")

        return try {
            val dlResult = WebDavClient.downloadToFile(
                fileUrl = cloudFile.url,
                username = cfg.webDavUsername,
                password = cfg.webDavPassword,
                targetFile = tempFile
            )
            if (dlResult.isFailure) {
                tempFile.delete()
                return Result.failure(dlResult.exceptionOrNull() ?: IOException("Download failed"))
            }

            if (!tempFile.exists() || tempFile.length() <= 0L) {
                tempFile.delete()
                return Result.failure(IOException("Downloaded file is empty"))
            }

            val relativeFolder = WebDavClient.getRelativeFolderFromFileUrl(cfg.webDavUrl, cloudFile.url)
            val folder = RecordingFolderHelper.getFolderFullPath(context, relativeFolder)
            val durationSec = probeDurationSeconds(tempFile)
            val fileSize = tempFile.length().toInt()
            val timestamp = System.currentTimeMillis()
            val targetFilename = resolveUniqueFilename(context, folder, cloudFile.title)
            val targetFullPath = "$folder/$targetFilename"

            val finalRecordingPath: String = if (context.shouldUseDirectFileAccess(folder)) {
                val destDir = File(folder).apply { mkdirs() }
                val destFile = File(destDir, targetFilename)
                tempFile.copyTo(destFile, overwrite = true)
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(destFile.absolutePath),
                    arrayOf(destFile.absolutePath.getMimeType()),
                    null
                )
                destFile.absolutePath
            } else if (isRPlus()) {
                val docUri = context.createDocumentFile(targetFullPath)
                    ?: throw IOException("Cannot create document in selected folder")
                writeFileToUri(context, tempFile, docUri)
                docUri.toString()
            } else if (context.isPathOnSD(folder)) {
                val docDir = context.getDocumentFile(folder)
                    ?: throw IOException("Cannot access SD folder")
                val created = docDir.createFile(targetFullPath.getMimeType(), targetFilename)
                    ?: throw IOException("Cannot create file on SD card")
                writeFileToUri(context, tempFile, created.uri)
                created.uri.toString()
            } else {
                val destDir = File(folder).apply { mkdirs() }
                val destFile = File(destDir, targetFilename)
                tempFile.copyTo(destFile, overwrite = true)
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(destFile.absolutePath),
                    arrayOf(destFile.absolutePath.getMimeType()),
                    null
                )
                destFile.absolutePath
            }

            tempFile.delete()
            val recording = Recording(
                id = finalRecordingPath.hashCode(),
                title = targetFilename,
                path = finalRecordingPath,
                timestamp = timestamp,
                duration = durationSec,
                size = fileSize
            )
            Result.success(recording)
        } catch (e: Exception) {
            tempFile.delete()
            Result.failure(e)
        }
    }

    private fun writeFileToUri(context: Context, source: File, destUri: Uri) {
        val out = context.contentResolver.openOutputStream(destUri, "wt")
            ?: context.contentResolver.openOutputStream(destUri, "w")
            ?: throw IOException("Failed to open output stream")
        out.use { output ->
            source.inputStream().use { input ->
                input.copyTo(output)
            }
            output.flush()
        }
    }

    private fun resolveUniqueFilename(context: Context, folder: String, originalName: String): String {
        val cleanName = originalName.ifBlank { "recording_${System.currentTimeMillis()}.m4a" }
        val dotIndex = cleanName.lastIndexOf('.')
        val base = if (dotIndex > 0) cleanName.substring(0, dotIndex) else cleanName
        val ext = if (dotIndex > 0) cleanName.substring(dotIndex) else ""

        val existingNames: Set<String> = try {
            if (context.shouldUseDirectFileAccess(folder)) {
                File(folder).listFiles()?.map { it.name }?.toSet() ?: emptySet()
            } else if (isRPlus()) {
                context.getDocumentSdk30(folder)?.listFiles()?.mapNotNull { it.name }?.toSet() ?: emptySet()
            } else {
                File(folder).listFiles()?.map { it.name }?.toSet() ?: emptySet()
            }
        } catch (_: Exception) {
            emptySet()
        }

        if (!existingNames.contains(cleanName)) return cleanName
        var counter = 1
        while (counter < 1000) {
            val candidate = "${base}_$counter$ext"
            if (!existingNames.contains(candidate)) {
                return candidate
            }
            counter++
        }
        return "${base}_${System.currentTimeMillis()}$ext"
    }

    private fun probeDurationSeconds(file: File): Int {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val durMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            (durMs / 1000.0).roundToInt().coerceAtLeast(0)
        } catch (_: Exception) {
            0
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
    }
}
