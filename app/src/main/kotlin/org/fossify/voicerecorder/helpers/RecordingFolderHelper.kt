package org.fossify.voicerecorder.helpers

import android.content.Context
import android.media.MediaScannerConnection
import android.provider.DocumentsContract
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.extensions.createDocumentUriUsingFirstParentTreeUri
import org.fossify.commons.extensions.createSAFDirectorySdk30
import org.fossify.commons.extensions.getDocumentSdk30
import org.fossify.commons.extensions.getDoesFilePathExistSdk30
import org.fossify.commons.extensions.getDuration
import org.fossify.commons.extensions.getMimeType
import org.fossify.commons.extensions.getSAFDocumentId
import org.fossify.commons.extensions.isAudioFast
import org.fossify.commons.extensions.renameDocumentSdk30
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.commons.helpers.isRPlus
import org.fossify.voicerecorder.extensions.config
import org.fossify.voicerecorder.extensions.createDocumentFile
import org.fossify.voicerecorder.extensions.isAudioRecording
import org.fossify.voicerecorder.extensions.readRecordingFromFile
import org.fossify.voicerecorder.extensions.shouldUseDirectFileAccess
import org.fossify.voicerecorder.models.Recording
import org.fossify.voicerecorder.models.RecordingFolder
import java.io.File
import java.util.Locale

object RecordingFolderHelper {

    fun normalizeRelative(relative: String): String {
        return relative.trim().trim('/').replace("\\", "/")
    }

    fun combineRelative(parentRelative: String, childName: String): String {
        val parent = normalizeRelative(parentRelative)
        val child = normalizeRelative(childName)
        return when {
            parent.isEmpty() -> child
            child.isEmpty() -> parent
            else -> "$parent/$child"
        }
    }

    fun getFolderFullPath(context: Context, relativePath: String): String {
        val root = context.config.saveRecordingsFolder.trimEnd('/')
        val clean = normalizeRelative(relativePath)
        return if (clean.isEmpty()) root else "$root/$clean"
    }

    fun getRelativeFolderForRecording(context: Context, recordingPath: String): String {
        val rootFolder = context.config.saveRecordingsFolder.trimEnd('/')
        if (recordingPath.isBlank()) return ""

        if (!recordingPath.startsWith("content://")) {
            val parent = File(recordingPath).parent?.trimEnd('/') ?: return ""
            if (parent == rootFolder) return ""
            if (parent.startsWith("$rootFolder/")) {
                return normalizeRelative(parent.removePrefix("$rootFolder/"))
            }
            return ""
        }

        return try {
            val docId = DocumentsContract.getDocumentId(recordingPath.toUri())
            val rootDocId = context.getSAFDocumentId(rootFolder)
            if (docId.startsWith("$rootDocId/")) {
                val relFile = docId.removePrefix("$rootDocId/")
                normalizeRelative(relFile.substringBeforeLast('/', ""))
            } else {
                ""
            }
        } catch (_: Exception) {
            ""
        }
    }

    fun getRelativeFilePath(context: Context, recordingPath: String, title: String): String {
        val relFolder = getRelativeFolderForRecording(context, recordingPath)
        return combineRelative(relFolder, title)
    }

    fun listFolders(context: Context, parentRelative: String = ""): ArrayList<RecordingFolder> {
        val folders = ArrayList<RecordingFolder>()
        val parentFull = getFolderFullPath(context, parentRelative)

        if (context.shouldUseDirectFileAccess(parentFull) || !isRPlus()) {
            val dir = File(parentFull)
            val children = dir.listFiles() ?: return folders
            val siblingAudioBaseNames = children
                .filter { it.isFile && it.isAudioFast() }
                .map { RecordingMemoryHelper.baseNameForTitle(it.name) }
                .toSet()
            for (child in children) {
                if (child.isDirectory && !child.name.startsWith(".") &&
                    !RecordingMemoryHelper.isCompanionDirectoryDirect(dir, child, siblingAudioBaseNames)
                ) {
                    val count = countAudioFilesDirect(child)
                    val rel = combineRelative(parentRelative, child.name)
                    folders.add(
                        RecordingFolder(
                            name = child.name,
                            relativePath = rel,
                            fullPath = child.absolutePath,
                            fileCount = count,
                            timestamp = child.lastModified()
                        )
                    )
                }
            }
        } else {
            val docDir = context.getDocumentSdk30(parentFull) ?: return folders
            val children = docDir.listFiles()
            val siblingAudioBaseNames = children
                .filter { it.isAudioRecording() }
                .mapNotNull { it.name?.let(RecordingMemoryHelper::baseNameForTitle) }
                .toSet()
            for (child in children) {
                val name = child.name ?: continue
                if (child.isDirectory && !name.startsWith(".") &&
                    !RecordingMemoryHelper.isCompanionDirectorySaf(child, siblingAudioBaseNames)
                ) {
                    val count = child.listFiles().count { it.isAudioRecording() }
                    val rel = combineRelative(parentRelative, name)
                    folders.add(
                        RecordingFolder(
                            name = name,
                            relativePath = rel,
                            fullPath = "$parentFull/$name",
                            fileCount = count,
                            timestamp = child.lastModified()
                        )
                    )
                }
            }
        }

        folders.sortBy { it.name.lowercase(Locale.ROOT) }
        return folders
    }

    fun listAllFoldersFlat(context: Context): ArrayList<RecordingFolder> {
        val result = ArrayList<RecordingFolder>()
        fun walk(parentRel: String) {
            val children = listFolders(context, parentRel)
            for (child in children) {
                result.add(child)
                walk(child.relativePath)
            }
        }
        walk("")
        return result
    }

    private fun countAudioFilesDirect(dir: File): Int {
        return dir.listFiles()?.count { it.isFile && it.isAudioFast() } ?: 0
    }

    fun getRecordingsInFolder(context: Context, relativePath: String): ArrayList<Recording> {
        val folderPath = getFolderFullPath(context, relativePath)
        val recordings = ArrayList<Recording>()

        if (context.shouldUseDirectFileAccess(folderPath) || !isRPlus()) {
            val files = File(folderPath).listFiles() ?: return recordings
            files.filter { it.isFile && it.isAudioFast() }.forEach {
                recordings.add(
                    Recording(
                        id = it.hashCode(),
                        title = it.name,
                        path = it.absolutePath,
                        timestamp = it.lastModified(),
                        duration = context.getDuration(it.absolutePath) ?: 0,
                        size = it.length().toInt()
                    )
                )
            }
        } else {
            val files = context.getDocumentSdk30(folderPath)?.listFiles() ?: return recordings
            files.forEach { file ->
                if (file.isAudioRecording()) {
                    recordings.add(context.readRecordingFromFile(file))
                }
            }
        }

        recordings.sortByDescending { it.timestamp }
        return recordings
    }

    fun getAllRecordingsRecursively(context: Context): ArrayList<Recording> {
        val result = ArrayList<Recording>()
        result.addAll(getRecordingsInFolder(context, ""))
        listAllFoldersFlat(context).forEach { folder ->
            result.addAll(getRecordingsInFolder(context, folder.relativePath))
        }
        result.sortByDescending { it.timestamp }
        return result
    }

    fun createFolder(
        context: Context,
        parentRelative: String,
        folderName: String
    ): Result<RecordingFolder> {
        val cleanName = folderName.trim()
        if (cleanName.isEmpty() || cleanName.contains("/") || cleanName.contains("\\") || cleanName.startsWith(".")) {
            return Result.failure(IllegalArgumentException("Invalid folder name"))
        }

        val targetRel = combineRelative(parentRelative, cleanName)
        val targetFull = getFolderFullPath(context, targetRel)

        return try {
            if (context.shouldUseDirectFileAccess(targetFull) || !isRPlus()) {
                val dir = File(targetFull)
                if (dir.exists()) {
                    return Result.failure(IllegalStateException("EXISTS"))
                }
                if (!dir.mkdirs()) {
                    return Result.failure(IllegalStateException("Could not create folder"))
                }
                WebDavSyncHelper.createFolderAsync(context, targetRel)
                Result.success(
                    RecordingFolder(
                        name = cleanName,
                        relativePath = targetRel,
                        fullPath = targetFull,
                        fileCount = 0,
                        timestamp = dir.lastModified()
                    )
                )
            } else {
                if (context.getDoesFilePathExistSdk30(targetFull)) {
                    return Result.failure(IllegalStateException("EXISTS"))
                }
                val created = context.createSAFDirectorySdk30(targetFull)
                if (!created && !context.getDoesFilePathExistSdk30(targetFull)) {
                    return Result.failure(IllegalStateException("Could not create SAF folder"))
                }
                WebDavSyncHelper.createFolderAsync(context, targetRel)
                Result.success(
                    RecordingFolder(
                        name = cleanName,
                        relativePath = targetRel,
                        fullPath = targetFull,
                        fileCount = 0,
                        timestamp = System.currentTimeMillis()
                    )
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun renameFolder(
        activity: BaseSimpleActivity,
        folder: RecordingFolder,
        newName: String
    ): Result<RecordingFolder> {
        val cleanName = newName.trim()
        if (cleanName.isEmpty() || cleanName.contains("/") || cleanName.contains("\\") || cleanName.startsWith(".")) {
            return Result.failure(IllegalArgumentException("Invalid folder name"))
        }
        if (cleanName == folder.name) return Result.success(folder)

        val parentRel = folder.relativePath.substringBeforeLast('/', "")
        val newRel = combineRelative(parentRel, cleanName)
        val newFull = getFolderFullPath(activity, newRel)

        return try {
            if (activity.shouldUseDirectFileAccess(folder.fullPath) || !isRPlus()) {
                val oldDir = File(folder.fullPath)
                val newDir = File(newFull)
                if (newDir.exists()) {
                    return Result.failure(IllegalStateException("EXISTS"))
                }
                if (!oldDir.renameTo(newDir)) {
                    return Result.failure(IllegalStateException("Could not rename folder"))
                }
                activity.config.migrateBookmarkPrefix(folder.fullPath, newDir.absolutePath)
                WebDavSyncHelper.renameFolderAsync(activity, folder.relativePath, newRel)
                Result.success(
                    folder.copy(
                        name = cleanName,
                        relativePath = newRel,
                        fullPath = newDir.absolutePath
                    )
                )
            } else {
                if (activity.getDoesFilePathExistSdk30(newFull)) {
                    return Result.failure(IllegalStateException("EXISTS"))
                }
                val ok = activity.renameDocumentSdk30(folder.fullPath, newFull)
                if (!ok) {
                    return Result.failure(IllegalStateException("Could not rename SAF folder"))
                }
                WebDavSyncHelper.renameFolderAsync(activity, folder.relativePath, newRel)
                Result.success(
                    folder.copy(
                        name = cleanName,
                        relativePath = newRel,
                        fullPath = newFull
                    )
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun deleteFolder(
        activity: BaseSimpleActivity,
        folder: RecordingFolder
    ): Result<Unit> {
        return try {
            if (activity.shouldUseDirectFileAccess(folder.fullPath) || !isRPlus()) {
                val dir = File(folder.fullPath)
                val ok = !dir.exists() || dir.deleteRecursively()
                if (!ok) {
                    return Result.failure(IllegalStateException("Could not delete folder"))
                }
                WebDavSyncHelper.deleteFolderAsync(activity, folder.relativePath)
                Result.success(Unit)
            } else {
                val doc = activity.getDocumentSdk30(folder.fullPath)
                if (doc != null && doc.exists()) {
                    val deleted = deleteDocumentTree(doc)
                    if (!deleted) {
                        return Result.failure(IllegalStateException("Could not delete SAF folder"))
                    }
                }
                WebDavSyncHelper.deleteFolderAsync(activity, folder.relativePath)
                Result.success(Unit)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun moveRecordingsToFolder(
        activity: BaseSimpleActivity,
        recordings: List<Recording>,
        targetFolderRelative: String,
        onComplete: (movedCount: Int, errorMessage: String?) -> Unit
    ) {
        val cleanTargetRel = normalizeRelative(targetFolderRelative)
        val destFolderPath = getFolderFullPath(activity, cleanTargetRel)

        ensureBackgroundThread {
            var movedCount = 0
            var lastError: String? = null

            for (recording in recordings) {
                val oldRelFolder = getRelativeFolderForRecording(activity, recording.path)
                if (oldRelFolder == cleanTargetRel) {
                    continue
                }
                val sourceFolderPath = getFolderFullPath(activity, oldRelFolder)
                val oldRelFile = combineRelative(oldRelFolder, recording.title)

                try {
                    val movedInfo = moveSingleRecordingLocal(
                        activity = activity,
                        recording = recording,
                        sourceParent = sourceFolderPath,
                        destParent = destFolderPath
                    )
                    val newPath = movedInfo.first
                    val finalFilename = movedInfo.second
                    activity.config.migrateBookmarkPath(recording.path, newPath)

                    val newRelFile = combineRelative(cleanTargetRel, finalFilename)
                    WebDavSyncHelper.moveRecordingOnWebDavAsync(activity, oldRelFile, newRelFile)
                    movedCount++
                } catch (e: Exception) {
                    lastError = e.localizedMessage ?: e.javaClass.simpleName
                }
            }

            activity.runOnUiThread {
                onComplete(movedCount, lastError)
            }
        }
    }

    private fun moveSingleRecordingLocal(
        activity: BaseSimpleActivity,
        recording: Recording,
        sourceParent: String,
        destParent: String
    ): Pair<String, String> {
        val useDirect = activity.shouldUseDirectFileAccess(sourceParent) &&
            activity.shouldUseDirectFileAccess(destParent) &&
            !recording.path.startsWith("content://")

        if (useDirect || !isRPlus()) {
            val srcFile = File(recording.path)
            if (!srcFile.exists()) {
                throw IllegalStateException("Source file not found")
            }
            val destDir = File(destParent).apply { mkdirs() }
            val destName = resolveUniqueNameDirect(destDir, srcFile.name)
            val destFile = File(destDir, destName)
            val moved = srcFile.renameTo(destFile) || run {
                srcFile.inputStream().use { input ->
                    destFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                srcFile.delete()
                true
            }
            if (!moved) {
                throw IllegalStateException("Could not move file")
            }

            // Move companion folder (<audioBaseName>/, attachments.json, photos, files, transcript)
            RecordingMemoryHelper.onRecordingMoved(
                context = activity,
                oldAudioTitle = recording.title,
                newAudioTitle = destName,
                sourceParent = srcFile.parent ?: sourceParent,
                destinationParent = destParent
            )

            // Move legacy sibling transcript .txt if present (handling potential collision rename if needed)
            moveTranscriptSameOrRenamed(
                activity = activity,
                oldTitle = recording.title,
                newTitle = destName,
                sourceParent = srcFile.parent ?: sourceParent,
                destParent = destParent
            )

            MediaScannerConnection.scanFile(
                activity,
                arrayOf(srcFile.absolutePath, destFile.absolutePath),
                arrayOf(srcFile.absolutePath.getMimeType(), destFile.absolutePath.getMimeType()),
                null
            )
            return Pair(destFile.absolutePath, destName)
        } else {
            if (!activity.getDoesFilePathExistSdk30(destParent)) {
                activity.createSAFDirectorySdk30(destParent)
            }
            val srcUri = recording.path.toUri()
            val srcParentDocUri = activity.createDocumentUriUsingFirstParentTreeUri(sourceParent)
            val dstParentDocUri = activity.createDocumentUriUsingFirstParentTreeUri(destParent)
            val destDirDoc = activity.getDocumentSdk30(destParent)
            val finalName = if (destDirDoc != null) {
                resolveUniqueNameFromSet(destDirDoc.listFiles().mapNotNull { it.name }.toSet(), recording.title)
            } else {
                recording.title
            }

            var resultUriString: String? = null
            if (finalName == recording.title) {
                try {
                    val movedUri = DocumentsContract.moveDocument(
                        activity.contentResolver,
                        srcUri,
                        srcParentDocUri,
                        dstParentDocUri
                    )
                    if (movedUri != null) {
                        resultUriString = movedUri.toString()
                    }
                } catch (_: Exception) {
                }
            }

            if (resultUriString == null) {
                val targetPath = File(destParent, finalName).absolutePath
                val createdUri = activity.createDocumentFile(targetPath)
                    ?: throw IllegalStateException("Cannot create target document")
                activity.contentResolver.openInputStream(srcUri)?.use { input ->
                    val out = activity.contentResolver.openOutputStream(createdUri, "wt")
                        ?: activity.contentResolver.openOutputStream(createdUri, "w")
                        ?: throw IllegalStateException("Cannot open destination stream")
                    out.use { output ->
                        input.copyTo(output)
                        output.flush()
                    }
                } ?: throw IllegalStateException("Cannot read source document")
                DocumentsContract.deleteDocument(activity.contentResolver, srcUri)
                resultUriString = createdUri.toString()
            }

            RecordingMemoryHelper.onRecordingMoved(
                context = activity,
                oldAudioTitle = recording.title,
                newAudioTitle = finalName,
                sourceParent = sourceParent,
                destinationParent = destParent
            )

            moveTranscriptSameOrRenamed(
                activity = activity,
                oldTitle = recording.title,
                newTitle = finalName,
                sourceParent = sourceParent,
                destParent = destParent
            )
            return Pair(resultUriString, finalName)
        }
    }

    private fun moveTranscriptSameOrRenamed(
        activity: BaseSimpleActivity,
        oldTitle: String,
        newTitle: String,
        sourceParent: String,
        destParent: String
    ) {
        TranscriptFileHelper.moveTranscriptForRecording(
            context = activity,
            audioTitle = oldTitle,
            sourceParent = sourceParent,
            destinationParent = destParent
        )
        if (oldTitle != newTitle) {
            val movedDummyPath = File(destParent, oldTitle).absolutePath
            TranscriptFileHelper.renameTranscriptForRecording(
                context = activity,
                oldRecordingPath = movedDummyPath,
                oldAudioTitle = oldTitle,
                newAudioTitle = newTitle
            )
        }
    }

    private fun resolveUniqueNameDirect(destDir: File, originalName: String): String {
        val existing = destDir.listFiles()?.map { it.name }?.toSet() ?: emptySet()
        return resolveUniqueNameFromSet(existing, originalName)
    }

    private fun resolveUniqueNameFromSet(existing: Set<String>, originalName: String): String {
        if (!existing.contains(originalName)) return originalName
        val dotIdx = originalName.lastIndexOf('.')
        val base = if (dotIdx > 0) originalName.substring(0, dotIdx) else originalName
        val ext = if (dotIdx > 0) originalName.substring(dotIdx) else ""
        var counter = 1
        while (counter < 1000) {
            val candidate = "${base}_$counter$ext"
            if (!existing.contains(candidate)) return candidate
            counter++
        }
        return "${base}_${System.currentTimeMillis()}$ext"
    }

    private fun deleteDocumentTree(doc: DocumentFile): Boolean {
        if (doc.isDirectory) {
            doc.listFiles().forEach { child ->
                if (!deleteDocumentTree(child)) return false
            }
        }
        return doc.delete()
    }
}
