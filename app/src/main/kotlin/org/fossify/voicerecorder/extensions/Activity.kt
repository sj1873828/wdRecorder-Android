package org.fossify.voicerecorder.extensions

import android.app.Activity
import android.media.MediaScannerConnection
import android.provider.DocumentsContract
import android.view.WindowManager
import androidx.core.net.toUri
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.dialogs.FilePickerDialog
import org.fossify.commons.extensions.createDocumentUriUsingFirstParentTreeUri
import org.fossify.commons.extensions.createSAFDirectorySdk30
import org.fossify.commons.extensions.deleteFile
import org.fossify.commons.extensions.getDoesFilePathExistSdk30
import org.fossify.commons.extensions.getMimeType
import org.fossify.commons.extensions.hasProperStoredFirstParentUri
import org.fossify.commons.extensions.internalStoragePath
import org.fossify.commons.extensions.isPathOnSD
import org.fossify.commons.extensions.toFileDirItem
import org.fossify.commons.extensions.toast
import org.fossify.commons.helpers.DAY_SECONDS
import org.fossify.commons.helpers.MONTH_SECONDS
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.commons.helpers.isRPlus
import org.fossify.commons.models.FileDirItem
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.dialogs.StoragePermissionDialog
import org.fossify.voicerecorder.helpers.RecordingMemoryHelper
import org.fossify.voicerecorder.helpers.TranscriptFileHelper
import org.fossify.voicerecorder.models.Recording
import java.io.File

fun Activity.setKeepScreenAwake(keepScreenOn: Boolean) {
    if (keepScreenOn) {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    } else {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
}

fun BaseSimpleActivity.ensureStoragePermission(callback: (result: Boolean) -> Unit) {
    if (hasAllFilesAccess()) {
        File(config.saveRecordingsFolder).mkdirs()
        callback(true)
    } else if (isRPlus() && !hasProperStoredFirstParentUri(config.saveRecordingsFolder)) {
        StoragePermissionDialog(this) {
            launchFolderPicker(config.saveRecordingsFolder) { newPath ->
                if (!newPath.isNullOrEmpty()) {
                    config.saveRecordingsFolder = newPath
                    callback(true)
                } else {
                    callback(false)
                }
            }
        }
    } else {
        callback(true)
    }
}

fun BaseSimpleActivity.launchFolderPicker(
    currentPath: String,
    callback: (newPath: String?) -> Unit
) {
    val currentFile = File(currentPath)
    val initialPath = when {
        currentFile.exists() && currentFile.isDirectory -> currentPath
        currentFile.parentFile?.exists() == true -> currentFile.parentFile!!.absolutePath
        else -> internalStoragePath
    }

    FilePickerDialog(
        activity = this,
        currPath = initialPath,
        pickFile = false,
        showFAB = true,
        showRationale = false
    ) { path ->
        if (hasAllFilesAccess() && !isPathOnSD(path)) {
            val targetDir = File(path)
            if (!targetDir.exists()) {
                targetDir.mkdirs()
            }
            if (isDirectoryWritable(targetDir)) {
                callback(path)
            } else {
                toast(R.string.folder_not_writable)
                callback(null)
            }
            return@FilePickerDialog
        }

        handleSAFDialog(path) { grantedSAF ->
            if (!grantedSAF) {
                callback(null)
                return@handleSAFDialog
            }

            handleSAFDialogSdk30(path, showRationale = false) { grantedSAF30 ->
                if (!grantedSAF30) {
                    callback(null)
                    return@handleSAFDialogSdk30
                }

                callback(path)
            }
        }
    }
}

private fun isDirectoryWritable(directory: File): Boolean {
    if (!directory.exists() || !directory.isDirectory) return false
    return try {
        val probe = File(directory, ".wdrecorder_write_test_${System.nanoTime()}")
        if (probe.createNewFile()) {
            probe.delete()
            true
        } else {
            directory.canWrite()
        }
    } catch (_: Exception) {
        false
    }
}

fun BaseSimpleActivity.deleteRecordings(
    recordingsToRemove: Collection<Recording>,
    callback: (success: Boolean) -> Unit
) {
    ensureBackgroundThread {
        recordingsToRemove.forEach { recording ->
            RecordingMemoryHelper.onRecordingDeleted(this, recording.path, recording.title)
            TranscriptFileHelper.deleteTranscriptForRecording(this, recording.path, recording.title)
            if (recording.path.startsWith("content://")) {
                DocumentsContract.deleteDocument(contentResolver, recording.path.toUri())
            } else if (shouldUseDirectFileAccess(recording.path)) {
                val file = File(recording.path)
                file.delete()
                MediaScannerConnection.scanFile(this, arrayOf(recording.path), null, null)
            } else {
                val fileDirItem = File(recording.path).toFileDirItem(this)
                deleteFile(fileDirItem)
            }
        }

        callback(true)
    }
}

fun BaseSimpleActivity.trashRecordings(
    recordingsToMove: Collection<Recording>,
    callback: (success: Boolean) -> Unit
) {
    val trashPath = getOrCreateTrashFolder()
    val grouped = recordingsToMove.groupBy { recording ->
        val relFolder = org.fossify.voicerecorder.helpers.RecordingFolderHelper
            .getRelativeFolderForRecording(this, recording.path)
        org.fossify.voicerecorder.helpers.RecordingFolderHelper
            .getFolderFullPath(this, relFolder)
    }
    if (grouped.size <= 1) {
        val source = grouped.keys.firstOrNull() ?: config.saveRecordingsFolder
        moveRecordings(
            recordingsToMove = recordingsToMove,
            sourceParent = source,
            destinationParent = trashPath,
            callback = callback
        )
        return
    }

    ensureBackgroundThread {
        val groups = grouped.entries.toList()
        var index = 0
        fun nextGroup() {
            if (index >= groups.size) {
                runOnUiThread { callback(true) }
                return
            }
            val (source, items) = groups[index++]
            moveRecordings(
                recordingsToMove = items,
                sourceParent = source,
                destinationParent = trashPath
            ) {
                nextGroup()
            }
        }
        nextGroup()
    }
}

fun BaseSimpleActivity.restoreRecordings(
    recordingsToRestore: Collection<Recording>,
    callback: (success: Boolean) -> Unit
) = moveRecordings(
    recordingsToMove = recordingsToRestore,
    sourceParent = getOrCreateTrashFolder(),
    destinationParent = config.saveRecordingsFolder,
    callback = callback
)

fun BaseSimpleActivity.moveRecordings(
    recordingsToMove: Collection<Recording>,
    sourceParent: String,
    destinationParent: String,
    callback: (success: Boolean) -> Unit
) {
    if (shouldUseDirectFileAccess(sourceParent) && shouldUseDirectFileAccess(destinationParent)) {
        moveRecordingsDirect(
            recordings = recordingsToMove,
            destinationParent = destinationParent,
            callback = callback
        )
    } else if (isRPlus()) {
        moveRecordingsSAF(
            recordings = recordingsToMove,
            sourceParent = sourceParent,
            destinationParent = destinationParent,
            callback = callback
        )
    } else {
        moveRecordingsLegacy(
            recordings = recordingsToMove,
            sourceParent = sourceParent,
            destinationParent = destinationParent,
            callback = callback
        )
    }
}

private fun BaseSimpleActivity.moveRecordingsDirect(
    recordings: Collection<Recording>,
    destinationParent: String,
    callback: (success: Boolean) -> Unit
) {
    ensureBackgroundThread {
        val destDir = File(destinationParent)
        if (!destDir.exists()) {
            destDir.mkdirs()
        }

        val pathsToScan = ArrayList<String>()
        recordings.forEach { recording ->
            val srcFile = File(recording.path)
            if (!srcFile.exists()) return@forEach
            val destFile = File(destDir, srcFile.name)
            val moved = srcFile.renameTo(destFile) || try {
                srcFile.inputStream().use { input ->
                    destFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                srcFile.delete()
                true
            } catch (_: Exception) {
                false
            }
            if (moved) {
                pathsToScan.add(srcFile.absolutePath)
                pathsToScan.add(destFile.absolutePath)
                val srcParentPath = srcFile.parent ?: config.saveRecordingsFolder
                RecordingMemoryHelper.onRecordingMoved(
                    this,
                    recording.title,
                    recording.title,
                    srcParentPath,
                    destinationParent
                )
                TranscriptFileHelper.moveTranscriptForRecording(
                    this,
                    recording.title,
                    srcParentPath,
                    destinationParent
                )
            }
        }

        if (pathsToScan.isNotEmpty()) {
            val mimeTypes = pathsToScan.map { it.getMimeType() }.toTypedArray()
            MediaScannerConnection.scanFile(this, pathsToScan.toTypedArray(), mimeTypes, null)
        }
        callback(true)
    }
}

private fun BaseSimpleActivity.moveRecordingsSAF(
    recordings: Collection<Recording>,
    sourceParent: String,
    destinationParent: String,
    callback: (success: Boolean) -> Unit
) {
    ensureBackgroundThread {
        val contentResolver = contentResolver
        val sourceParentDocumentUri = createDocumentUriUsingFirstParentTreeUri(sourceParent)
        val destinationParentDocumentUri =
            createDocumentUriUsingFirstParentTreeUri(destinationParent)

        if (!getDoesFilePathExistSdk30(destinationParent)) {
            createSAFDirectorySdk30(destinationParent)
        }

        recordings.forEach { recording ->
            try {
                DocumentsContract.moveDocument(
                    contentResolver,
                    recording.path.toUri(),
                    sourceParentDocumentUri,
                    destinationParentDocumentUri
                )
            } catch (@Suppress("SwallowedException") e: IllegalStateException) {
                val sourceUri = recording.path.toUri()
                contentResolver.openInputStream(sourceUri)?.use { inputStream ->
                    val targetPath = File(destinationParent, recording.title).absolutePath
                    val targetUri = createDocumentFile(targetPath) ?: return@forEach
                    contentResolver.openOutputStream(targetUri)?.use { outputStream ->
                        inputStream.copyTo(outputStream)
                    }
                    DocumentsContract.deleteDocument(contentResolver, sourceUri)
                }
            }
            RecordingMemoryHelper.onRecordingMoved(
                this,
                recording.title,
                recording.title,
                sourceParent,
                destinationParent
            )
            TranscriptFileHelper.moveTranscriptForRecording(
                this,
                recording.title,
                sourceParent,
                destinationParent
            )
        }

        callback(true)
    }
}

private fun BaseSimpleActivity.moveRecordingsLegacy(
    recordings: Collection<Recording>,
    sourceParent: String,
    destinationParent: String,
    callback: (success: Boolean) -> Unit
) {
    copyMoveFilesTo(
        fileDirItems = recordings
            .map { File(it.path).toFileDirItem(this) }
            .toMutableList() as ArrayList<FileDirItem>,
        source = sourceParent,
        destination = destinationParent,
        isCopyOperation = false,
        copyPhotoVideoOnly = false,
        copyHidden = false
    ) {
        ensureBackgroundThread {
            recordings.forEach {
                RecordingMemoryHelper.onRecordingMoved(
                    this,
                    it.title,
                    it.title,
                    sourceParent,
                    destinationParent
                )
                TranscriptFileHelper.moveTranscriptForRecording(
                    this,
                    it.title,
                    sourceParent,
                    destinationParent
                )
            }
            callback(true)
        }
    }
}

fun BaseSimpleActivity.deleteTrashedRecordings() {
    deleteRecordings(getAllRecordings(trashed = true)) {}
}

fun BaseSimpleActivity.deleteExpiredTrashedRecordings() {
    if (
        config.useRecycleBin &&
        config.lastRecycleBinCheck < System.currentTimeMillis() - DAY_SECONDS * 1000
    ) {
        config.lastRecycleBinCheck = System.currentTimeMillis()
        ensureBackgroundThread {
            try {
                val recordingsToRemove = getAllRecordings(trashed = true)
                    .filter { it.timestamp < System.currentTimeMillis() - MONTH_SECONDS * 1000L }
                if (recordingsToRemove.isNotEmpty()) {
                    deleteRecordings(recordingsToRemove) {}
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }
}
