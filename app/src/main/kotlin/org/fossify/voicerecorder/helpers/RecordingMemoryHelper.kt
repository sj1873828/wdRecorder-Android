package org.fossify.voicerecorder.helpers

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.util.LruCache
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import org.fossify.commons.extensions.createDocumentUriUsingFirstParentTreeUri
import org.fossify.commons.extensions.createSAFDirectorySdk30
import org.fossify.commons.extensions.getDocumentSdk30
import org.fossify.commons.extensions.getDoesFilePathExistSdk30
import org.fossify.commons.extensions.getParentPath
import org.fossify.commons.helpers.isRPlus
import org.fossify.voicerecorder.BuildConfig
import org.fossify.voicerecorder.extensions.config
import org.fossify.voicerecorder.extensions.shouldUseDirectFileAccess
import org.fossify.voicerecorder.models.Recording
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID

data class RecordingLocation(
    val latitude: Double,
    val longitude: Double,
    val address: String,
    val timestamp: Long
)

data class RecordingAttachment(
    val id: String,
    val filename: String,
    val displayName: String,
    val type: String, // "image" or "file"
    val mimeType: String,
    val size: Long,
    val addedAt: Long
) {
    val isImage: Boolean get() = type == TYPE_IMAGE

    companion object {
        const val TYPE_IMAGE = "image"
        const val TYPE_FILE = "file"
    }
}

data class RecordingMemory(
    val audioTitle: String,
    val location: RecordingLocation? = null,
    val tags: List<String> = emptyList(),
    val attachments: List<RecordingAttachment> = emptyList(),
    val transcriptFile: String? = null,
    val note: String = "",
    val hasCompanionDir: Boolean = false
) {
    val images: List<RecordingAttachment>
        get() = attachments.filter { it.isImage }

    val otherFiles: List<RecordingAttachment>
        get() = attachments.filter { !it.isImage }

    val hasAnyAttachmentOrGps: Boolean
        get() = location != null || attachments.isNotEmpty() || tags.isNotEmpty() || note.isNotBlank()
}

data class PendingSessionSummary(
    val hasGps: Boolean,
    val gpsAddress: String?,
    val photoCount: Int,
    val fileCount: Int,
    val hasNote: Boolean = false
)

object RecordingMemoryHelper {

    const val INDEX_JSON_FILENAME = "attachments.json"
    private const val PENDING_DIR_NAME = "pending_recording_memory"
    private const val MAX_PREVIEW_DIM = 1080

    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif")

    private val thumbnailCache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun baseNameForTitle(audioTitle: String): String {
        val clean = audioTitle.trim()
        return if (clean.contains('.')) clean.substringBeforeLast('.') else clean
    }

    fun getDirectCompanionDir(audioPath: String, audioTitle: String): File? {
        if (audioPath.startsWith("content://")) return null
        val parent = File(audioPath).parentFile ?: return null
        val base = baseNameForTitle(audioTitle)
        if (base.isBlank()) return null
        return File(parent, base)
    }

    fun getDirectCompanionDirInFolder(parentDirPath: String, audioTitle: String): File? {
        val base = baseNameForTitle(audioTitle)
        if (parentDirPath.isBlank() || base.isBlank()) return null
        return File(parentDirPath, base)
    }

    fun isCompanionDirectoryDirect(parentDir: File, subDir: File, siblingAudioBaseNames: Set<String>): Boolean {
        if (!subDir.isDirectory) return false
        if (siblingAudioBaseNames.contains(subDir.name)) return true
        return File(subDir, INDEX_JSON_FILENAME).exists()
    }

    fun isCompanionDirectorySaf(subDir: DocumentFile, siblingAudioBaseNames: Set<String>): Boolean {
        val name = subDir.name ?: return false
        if (!subDir.isDirectory) return false
        if (siblingAudioBaseNames.contains(name)) return true
        return subDir.findFile(INDEX_JSON_FILENAME) != null
    }

    fun loadMemoryMap(context: Context, recordings: List<Recording>): Map<String, RecordingMemory> {
        val map = HashMap<String, RecordingMemory>(recordings.size)
        for (rec in recordings) {
            val mem = loadMemory(context, rec.path, rec.title)
            if (mem.hasAnyAttachmentOrGps || mem.transcriptFile != null || mem.hasCompanionDir) {
                map[rec.path] = mem
            }
        }
        return map
    }

    fun loadMemory(context: Context, recording: Recording): RecordingMemory {
        return loadMemory(context, recording.path, recording.title)
    }

    fun loadMemory(context: Context, audioPath: String, audioTitle: String): RecordingMemory {
        return try {
            if (!audioPath.startsWith("content://") &&
                (context.shouldUseDirectFileAccess(audioPath) || !isRPlus())
            ) {
                loadMemoryDirect(audioPath, audioTitle)
            } else {
                loadMemorySaf(context, audioPath, audioTitle)
            }
        } catch (_: Exception) {
            RecordingMemory(audioTitle = audioTitle)
        }
    }

    private fun loadMemoryDirect(audioPath: String, audioTitle: String): RecordingMemory {
        val compDir = getDirectCompanionDir(audioPath, audioTitle)
            ?: return RecordingMemory(audioTitle = audioTitle)
        if (!compDir.exists() || !compDir.isDirectory) {
            return RecordingMemory(audioTitle = audioTitle, hasCompanionDir = false)
        }

        val jsonFile = File(compDir, INDEX_JSON_FILENAME)
        val parsed = if (jsonFile.exists()) {
            parseJsonString(jsonFile.readText(Charsets.UTF_8), audioTitle)
        } else {
            RecordingMemory(audioTitle = audioTitle, hasCompanionDir = true)
        }

        val expectedTxtName = TranscriptFileHelper.transcriptFilenameForAudioTitle(audioTitle)
        val expectedMdName = MarkdownNoteHelper.markdownFilenameForAudioTitle(audioTitle)
        val actualFiles = compDir.listFiles().orEmpty().filter { it.isFile }
        val knownNames = HashSet<String>()
        val reconciled = ArrayList<RecordingAttachment>()

        for (att in parsed.attachments) {
            val f = File(compDir, att.filename)
            if (f.exists() && f.isFile) {
                knownNames.add(att.filename)
                reconciled.add(att.copy(size = f.length()))
            }
        }

        var discoveredNew = false
        for (f in actualFiles) {
            val name = f.name
            if (name == INDEX_JSON_FILENAME || name == expectedTxtName || name == expectedMdName || name.startsWith(".")) continue
            if (!knownNames.contains(name)) {
                discoveredNew = true
                val isImg = isImageFilename(name)
                reconciled.add(
                    RecordingAttachment(
                        id = UUID.randomUUID().toString(),
                        filename = name,
                        displayName = name,
                        type = if (isImg) RecordingAttachment.TYPE_IMAGE else RecordingAttachment.TYPE_FILE,
                        mimeType = guessMimeType(name),
                        size = f.length(),
                        addedAt = f.lastModified()
                    )
                )
            }
        }

        val txtExists = File(compDir, expectedTxtName).exists()
        val finalTranscript = if (txtExists) expectedTxtName else parsed.transcriptFile
        val merged = parsed.copy(
            attachments = reconciled.sortedByDescending { it.addedAt },
            transcriptFile = finalTranscript,
            hasCompanionDir = true
        )

        if (discoveredNew) {
            try {
                jsonFile.writeText(toJsonString(merged), Charsets.UTF_8)
            } catch (_: Exception) {
            }
        }
        return merged
    }

    private fun loadMemorySaf(context: Context, audioPath: String, audioTitle: String): RecordingMemory {
        val compDirDoc = findSafCompanionDir(context, audioPath, audioTitle, createIfMissing = false)
            ?: return RecordingMemory(audioTitle = audioTitle)

        val jsonDoc = compDirDoc.findFile(INDEX_JSON_FILENAME)
        val parsed = if (jsonDoc != null && jsonDoc.exists()) {
            val raw = context.contentResolver.openInputStream(jsonDoc.uri)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            if (raw != null) parseJsonString(raw, audioTitle) else RecordingMemory(audioTitle = audioTitle, hasCompanionDir = true)
        } else {
            RecordingMemory(audioTitle = audioTitle, hasCompanionDir = true)
        }

        val expectedTxtName = TranscriptFileHelper.transcriptFilenameForAudioTitle(audioTitle)
        val expectedMdName = MarkdownNoteHelper.markdownFilenameForAudioTitle(audioTitle)
        val children = compDirDoc.listFiles().filter { it.isFile }
        val byName = children.associateBy { it.name.orEmpty() }
        val knownNames = HashSet<String>()
        val reconciled = ArrayList<RecordingAttachment>()

        for (att in parsed.attachments) {
            val f = byName[att.filename]
            if (f != null && f.exists()) {
                knownNames.add(att.filename)
                reconciled.add(att.copy(size = f.length()))
            }
        }

        for (f in children) {
            val name = f.name ?: continue
            if (name == INDEX_JSON_FILENAME || name == expectedTxtName || name == expectedMdName || name.startsWith(".")) continue
            if (!knownNames.contains(name)) {
                reconciled.add(
                    RecordingAttachment(
                        id = UUID.randomUUID().toString(),
                        filename = name,
                        displayName = name,
                        type = if (isImageFilename(name)) RecordingAttachment.TYPE_IMAGE else RecordingAttachment.TYPE_FILE,
                        mimeType = f.type ?: guessMimeType(name),
                        size = f.length(),
                        addedAt = f.lastModified()
                    )
                )
            }
        }

        val txtExists = byName.containsKey(expectedTxtName)
        return parsed.copy(
            attachments = reconciled.sortedByDescending { it.addedAt },
            transcriptFile = if (txtExists) expectedTxtName else parsed.transcriptFile,
            hasCompanionDir = true
        )
    }

    fun saveLocation(
        context: Context,
        recording: Recording,
        latitude: Double,
        longitude: Double,
        address: String
    ): Boolean {
        val current = loadMemory(context, recording)
        val loc = RecordingLocation(
            latitude = latitude,
            longitude = longitude,
            address = address.ifBlank { String.format(Locale.US, "%.4f, %.4f", latitude, longitude) },
            timestamp = System.currentTimeMillis()
        )
        return writeMemoryIndex(context, recording.path, recording.title, current.copy(location = loc))
    }

    fun clearLocation(context: Context, recording: Recording): Boolean {
        val current = loadMemory(context, recording)
        val updated = current.copy(location = null)
        return writeMemoryIndex(context, recording.path, recording.title, updated)
    }

    fun updateTags(context: Context, recording: Recording, tags: List<String>): Boolean {
        val clean = tags.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        val current = loadMemory(context, recording)
        return writeMemoryIndex(context, recording.path, recording.title, current.copy(tags = clean))
    }

    fun saveNote(context: Context, recording: Recording, note: String): Boolean {
        return saveNoteByPath(context, recording.path, recording.title, note)
    }

    fun saveNoteByPath(context: Context, audioPath: String, audioTitle: String, note: String): Boolean {
        val current = loadMemory(context, audioPath, audioTitle)
        return writeMemoryIndex(context, audioPath, audioTitle, current.copy(note = note.trim()))
    }

    fun attachUri(
        context: Context,
        recording: Recording,
        sourceUri: Uri,
        forceImage: Boolean
    ): Result<RecordingAttachment> {
        return try {
            val rawName = resolveDisplayName(context, sourceUri)
            val mime = context.contentResolver.getType(sourceUri) ?: guessMimeType(rawName)
            val isImg = forceImage || mime.startsWith("image/") || isImageFilename(rawName)
            val normalizedName = ensureExtension(rawName, isImg, mime)

            val savedName = copyUriIntoCompanionDir(context, recording.path, recording.title, sourceUri, normalizedName)
                ?: return Result.failure(IllegalStateException("No se pudo copiar el archivo al directorio del audio"))

            val current = loadMemory(context, recording)
            val existingNonDup = current.attachments.filterNot { it.filename == savedName }
            val sizeBytes = resolveAttachmentSize(context, recording.path, recording.title, savedName)
            val entry = RecordingAttachment(
                id = UUID.randomUUID().toString(),
                filename = savedName,
                displayName = normalizedName,
                type = if (isImg) RecordingAttachment.TYPE_IMAGE else RecordingAttachment.TYPE_FILE,
                mimeType = mime,
                size = sizeBytes,
                addedAt = System.currentTimeMillis()
            )
            val updated = current.copy(attachments = listOf(entry) + existingNonDup)
            writeMemoryIndex(context, recording.path, recording.title, updated)
            thumbnailCache.evictAll()
            Result.success(entry)
        } catch (e: Exception) {
            DiagnosticLogger.logError(context, "RecordingMemoryHelper", "Error adjuntando URI '$sourceUri'", e)
            Result.failure(e)
        }
    }

    fun attachLocalImageFile(
        context: Context,
        recording: Recording,
        capturedFile: File,
        displayName: String = capturedFile.name
    ): Result<RecordingAttachment> {
        return try {
            if (!capturedFile.exists() || capturedFile.length() == 0L) {
                return Result.failure(IllegalStateException("Archivo de foto vacío"))
            }
            val savedName = copyFileIntoCompanionDir(context, recording.path, recording.title, capturedFile, displayName)
                ?: return Result.failure(IllegalStateException("No se pudo guardar la foto en el directorio"))
            val current = loadMemory(context, recording)
            val entry = RecordingAttachment(
                id = UUID.randomUUID().toString(),
                filename = savedName,
                displayName = displayName,
                type = RecordingAttachment.TYPE_IMAGE,
                mimeType = "image/jpeg",
                size = capturedFile.length(),
                addedAt = System.currentTimeMillis()
            )
            val updated = current.copy(
                attachments = listOf(entry) + current.attachments.filterNot { it.filename == savedName }
            )
            writeMemoryIndex(context, recording.path, recording.title, updated)
            thumbnailCache.evictAll()
            Result.success(entry)
        } catch (e: Exception) {
            DiagnosticLogger.logError(context, "RecordingMemoryHelper", "Error adjuntando foto de cámara", e)
            Result.failure(e)
        }
    }

    fun removeAttachment(context: Context, recording: Recording, attachment: RecordingAttachment): Boolean {
        try {
            if (!recording.path.startsWith("content://") &&
                (context.shouldUseDirectFileAccess(recording.path) || !isRPlus())
            ) {
                val compDir = getDirectCompanionDir(recording.path, recording.title)
                if (compDir != null && compDir.exists()) {
                    File(compDir, attachment.filename).delete()
                }
            } else {
                val dirDoc = findSafCompanionDir(context, recording.path, recording.title, createIfMissing = false)
                val targetDoc = dirDoc?.findFile(attachment.filename)
                if (targetDoc != null && targetDoc.exists()) {
                    DocumentsContract.deleteDocument(context.contentResolver, targetDoc.uri)
                }
            }
            val current = loadMemory(context, recording)
            val remaining = current.attachments.filterNot { it.id == attachment.id || it.filename == attachment.filename }
            writeMemoryIndex(context, recording.path, recording.title, current.copy(attachments = remaining))
            thumbnailCache.evictAll()
            return true
        } catch (_: Exception) {
            return false
        }
    }

    fun syncTranscriptReference(context: Context, audioPath: String, audioTitle: String, transcriptFilename: String?) {
        val current = loadMemory(context, audioPath, audioTitle)
        if (transcriptFilename != null || current.hasCompanionDir) {
            writeMemoryIndex(context, audioPath, audioTitle, current.copy(transcriptFile = transcriptFilename))
        }
    }

    fun getAttachmentOpenUri(context: Context, recording: Recording, attachment: RecordingAttachment): Uri? {
        return try {
            if (!recording.path.startsWith("content://") &&
                (context.shouldUseDirectFileAccess(recording.path) || !isRPlus())
            ) {
                val compDir = getDirectCompanionDir(recording.path, recording.title) ?: return null
                val file = File(compDir, attachment.filename)
                if (!file.exists()) return null
                FileProvider.getUriForFile(context, "${BuildConfig.APPLICATION_ID}.provider", file)
            } else {
                val dirDoc = findSafCompanionDir(context, recording.path, recording.title, createIfMissing = false) ?: return null
                dirDoc.findFile(attachment.filename)?.uri
            }
        } catch (_: Exception) {
            null
        }
    }

    fun loadAttachmentThumbnail(
        context: Context,
        recording: Recording,
        attachment: RecordingAttachment,
        maxDim: Int = 720
    ): Bitmap? {
        val cacheKey = "${recording.path}#${attachment.filename}#${maxDim}"
        thumbnailCache.get(cacheKey)?.let { if (!it.isRecycled) return it }

        val bmp = try {
            if (!recording.path.startsWith("content://") &&
                (context.shouldUseDirectFileAccess(recording.path) || !isRPlus())
            ) {
                val compDir = getDirectCompanionDir(recording.path, recording.title) ?: return null
                val file = File(compDir, attachment.filename)
                if (!file.exists()) return null
                decodeSampledBitmapFromFile(file, maxDim)
            } else {
                val uri = getAttachmentOpenUri(context, recording, attachment) ?: return null
                decodeSampledBitmapFromUri(context, uri, maxDim)
            }
        } catch (_: Exception) {
            null
        }

        if (bmp != null) {
            thumbnailCache.put(cacheKey, bmp)
        }
        return bmp
    }

    private fun decodeSampledBitmapFromFile(file: File, reqDim: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        opts.inSampleSize = computeInSampleSize(opts.outWidth, opts.outHeight, reqDim)
        opts.inJustDecodeBounds = false
        return BitmapFactory.decodeFile(file.absolutePath, opts)
    }

    private fun decodeSampledBitmapFromUri(context: Context, uri: Uri, reqDim: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        opts.inSampleSize = computeInSampleSize(opts.outWidth, opts.outHeight, reqDim)
        opts.inJustDecodeBounds = false
        return context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }

    private fun computeInSampleSize(width: Int, height: Int, reqDim: Int): Int {
        var inSampleSize = 1
        if (width > reqDim || height > reqDim) {
            val halfW = width / 2
            val halfH = height / 2
            while ((halfW / inSampleSize) >= reqDim && (halfH / inSampleSize) >= reqDim) {
                inSampleSize *= 2
            }
        }
        return inSampleSize.coerceAtLeast(1)
    }

    fun onRecordingRenamed(
        context: Context,
        oldRecordingPath: String,
        oldAudioTitle: String,
        newAudioTitle: String
    ) {
        val oldBase = baseNameForTitle(oldAudioTitle)
        val newBase = baseNameForTitle(newAudioTitle)
        if (oldBase.isBlank() || newBase.isBlank() || oldBase == newBase) return

        try {
            if (!oldRecordingPath.startsWith("content://") &&
                (context.shouldUseDirectFileAccess(oldRecordingPath) || !isRPlus())
            ) {
                val oldDir = getDirectCompanionDir(oldRecordingPath, oldAudioTitle) ?: return
                if (!oldDir.exists() || !oldDir.isDirectory) return
                val newDir = File(oldDir.parentFile, newBase)
                if (oldDir.renameTo(newDir)) {
                    val oldTxt = File(newDir, "$oldBase.txt")
                    val newTxt = File(newDir, "$newBase.txt")
                    if (oldTxt.exists()) {
                        oldTxt.renameTo(newTxt)
                    }
                    val oldMd = File(newDir, "$oldBase.md")
                    val newMd = File(newDir, "$newBase.md")
                    if (oldMd.exists()) {
                        oldMd.renameTo(newMd)
                    }
                    val jsonFile = File(newDir, INDEX_JSON_FILENAME)
                    if (jsonFile.exists()) {
                        val parsed = parseJsonString(jsonFile.readText(Charsets.UTF_8), newAudioTitle)
                        val updated = parsed.copy(
                            audioTitle = newAudioTitle,
                            transcriptFile = if (newTxt.exists()) newTxt.name else parsed.transcriptFile
                        )
                        jsonFile.writeText(toJsonString(updated), Charsets.UTF_8)
                    }
                }
            } else {
                val oldDirDoc = findSafCompanionDir(context, oldRecordingPath, oldAudioTitle, createIfMissing = false)
                    ?: return
                if (oldDirDoc.renameTo(newBase)) {
                    val oldTxt = oldDirDoc.findFile("$oldBase.txt")
                    val newTxtName = "$newBase.txt"
                    if (oldTxt != null && oldTxt.exists()) {
                        oldTxt.renameTo(newTxtName)
                    }
                    val oldMd = oldDirDoc.findFile("$oldBase.md")
                    if (oldMd != null && oldMd.exists()) {
                        oldMd.renameTo("$newBase.md")
                    }
                    val jsonDoc = oldDirDoc.findFile(INDEX_JSON_FILENAME)
                    if (jsonDoc != null && jsonDoc.exists()) {
                        val raw = context.contentResolver.openInputStream(jsonDoc.uri)
                            ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                        if (raw != null) {
                            val parsed = parseJsonString(raw, newAudioTitle)
                            val updated = parsed.copy(
                                audioTitle = newAudioTitle,
                                transcriptFile = if (oldDirDoc.findFile(newTxtName) != null) newTxtName else parsed.transcriptFile
                            )
                            context.contentResolver.openOutputStream(jsonDoc.uri, "wt")?.use { out ->
                                out.write(toJsonString(updated).toByteArray(Charsets.UTF_8))
                                out.flush()
                            }
                        }
                    }
                }
            }
            thumbnailCache.evictAll()
        } catch (e: Exception) {
            DiagnosticLogger.logError(context, "RecordingMemoryHelper", "Error renombrando directorio adjunto", e)
        }
    }

    fun onRecordingMoved(
        context: Context,
        oldAudioTitle: String,
        newAudioTitle: String,
        sourceParent: String,
        destinationParent: String
    ) {
        val oldBase = baseNameForTitle(oldAudioTitle)
        val newBase = baseNameForTitle(newAudioTitle)
        if (oldBase.isBlank() || newBase.isBlank()) return

        try {
            if (context.shouldUseDirectFileAccess(sourceParent) &&
                context.shouldUseDirectFileAccess(destinationParent)
            ) {
                val srcDir = File(sourceParent, oldBase)
                if (!srcDir.exists() || !srcDir.isDirectory) return
                val destParentDir = File(destinationParent).apply { mkdirs() }
                val destDir = File(destParentDir, newBase)
                val moved = srcDir.renameTo(destDir) || try {
                    srcDir.copyRecursively(destDir, overwrite = true)
                    srcDir.deleteRecursively()
                    true
                } catch (_: Exception) {
                    false
                }
                if (moved && oldBase != newBase) {
                    val oldTxt = File(destDir, "$oldBase.txt")
                    val newTxt = File(destDir, "$newBase.txt")
                    if (oldTxt.exists()) oldTxt.renameTo(newTxt)
                    val oldMd = File(destDir, "$oldBase.md")
                    val newMd = File(destDir, "$newBase.md")
                    if (oldMd.exists()) oldMd.renameTo(newMd)
                    val jsonFile = File(destDir, INDEX_JSON_FILENAME)
                    if (jsonFile.exists()) {
                        val parsed = parseJsonString(jsonFile.readText(Charsets.UTF_8), newAudioTitle)
                        val updated = parsed.copy(
                            audioTitle = newAudioTitle,
                            transcriptFile = if (newTxt.exists()) newTxt.name else parsed.transcriptFile
                        )
                        jsonFile.writeText(toJsonString(updated), Charsets.UTF_8)
                    }
                }
                thumbnailCache.evictAll()
                return
            }

            if (isRPlus()) {
                val srcParentDoc = context.getDocumentSdk30(sourceParent) ?: return
                val srcCompDoc = srcParentDoc.findFile(oldBase)?.takeIf { it.isDirectory } ?: return
                val destFull = File(destinationParent, newBase).absolutePath
                if (!context.getDoesFilePathExistSdk30(destFull)) {
                    context.createSAFDirectorySdk30(destFull)
                }
                val destCompDoc = context.getDocumentSdk30(destFull) ?: return
                for (child in srcCompDoc.listFiles()) {
                    val childName = child.name ?: continue
                    val targetName = when {
                        oldBase != newBase && childName == "$oldBase.txt" -> "$newBase.txt"
                        oldBase != newBase && childName == "$oldBase.md" -> "$newBase.md"
                        else -> childName
                    }
                    val created = destCompDoc.findFile(targetName)
                        ?: destCompDoc.createFile(child.type ?: guessMimeType(targetName), targetName)
                        ?: continue
                    context.contentResolver.openInputStream(child.uri)?.use { input ->
                        context.contentResolver.openOutputStream(created.uri, "wt")?.use { output ->
                            input.copyTo(output)
                            output.flush()
                        }
                    }
                    DocumentsContract.deleteDocument(context.contentResolver, child.uri)
                }
                DocumentsContract.deleteDocument(context.contentResolver, srcCompDoc.uri)
                thumbnailCache.evictAll()
            }
        } catch (e: Exception) {
            DiagnosticLogger.logError(context, "RecordingMemoryHelper", "Error moviendo directorio adjunto", e)
        }
    }

    fun onRecordingDeleted(context: Context, audioPath: String, audioTitle: String) {
        try {
            if (!audioPath.startsWith("content://") &&
                (context.shouldUseDirectFileAccess(audioPath) || !isRPlus())
            ) {
                val compDir = getDirectCompanionDir(audioPath, audioTitle)
                if (compDir != null && compDir.exists() && compDir.isDirectory) {
                    compDir.deleteRecursively()
                }
            } else {
                val compDirDoc = findSafCompanionDir(context, audioPath, audioTitle, createIfMissing = false)
                if (compDirDoc != null && compDirDoc.exists()) {
                    deleteDocTree(compDirDoc)
                }
            }
            thumbnailCache.evictAll()
        } catch (_: Exception) {
        }
    }

    // --- Active Recording Session Staging (commit into <baseName>/ upon save) ---

    private fun getPendingDir(context: Context): File = File(context.cacheDir, PENDING_DIR_NAME)

    fun clearPendingSession(context: Context) {
        try {
            getPendingDir(context).deleteRecursively()
        } catch (_: Exception) {
        }
    }

    fun getPendingSessionSummary(context: Context): PendingSessionSummary {
        val dir = getPendingDir(context)
        val hasNote = MarkdownNoteHelper.hasPendingMarkdown(context)
        if (!dir.exists()) return PendingSessionSummary(false, null, 0, 0, hasNote)
        val jsonFile = File(dir, INDEX_JSON_FILENAME)
        val parsed = if (jsonFile.exists()) {
            parseJsonString(jsonFile.readText(Charsets.UTF_8), "pending")
        } else {
            RecordingMemory("pending")
        }
        return PendingSessionSummary(
            hasGps = parsed.location != null,
            gpsAddress = parsed.location?.address,
            photoCount = parsed.images.size,
            fileCount = parsed.otherFiles.size,
            hasNote = hasNote || parsed.note.isNotBlank()
        )
    }

    fun stagePendingLocation(context: Context, latitude: Double, longitude: Double, address: String) {
        val dir = getPendingDir(context).apply { mkdirs() }
        val jsonFile = File(dir, INDEX_JSON_FILENAME)
        val cur = if (jsonFile.exists()) parseJsonString(jsonFile.readText(Charsets.UTF_8), "pending") else RecordingMemory("pending")
        val loc = RecordingLocation(latitude, longitude, address, System.currentTimeMillis())
        jsonFile.writeText(toJsonString(cur.copy(location = loc)), Charsets.UTF_8)
    }

    fun stagePendingUri(context: Context, sourceUri: Uri, forceImage: Boolean): Result<RecordingAttachment> {
        return try {
            val dir = getPendingDir(context).apply { mkdirs() }
            val jsonFile = File(dir, INDEX_JSON_FILENAME)
            val cur = if (jsonFile.exists()) parseJsonString(jsonFile.readText(Charsets.UTF_8), "pending") else RecordingMemory("pending")
            val rawName = resolveDisplayName(context, sourceUri)
            val mime = context.contentResolver.getType(sourceUri) ?: guessMimeType(rawName)
            val isImg = forceImage || mime.startsWith("image/") || isImageFilename(rawName)
            val normalized = ensureExtension(rawName, isImg, mime)
            val unique = resolveUniqueFileDirect(dir, normalized)
            val destFile = File(dir, unique)
            context.contentResolver.openInputStream(sourceUri)?.use { input ->
                FileOutputStream(destFile).use { out ->
                    input.copyTo(out)
                    out.flush()
                }
            } ?: return Result.failure(IllegalStateException("No se pudo leer el archivo"))

            val entry = RecordingAttachment(
                id = UUID.randomUUID().toString(),
                filename = unique,
                displayName = normalized,
                type = if (isImg) RecordingAttachment.TYPE_IMAGE else RecordingAttachment.TYPE_FILE,
                mimeType = mime,
                size = destFile.length(),
                addedAt = System.currentTimeMillis()
            )
            jsonFile.writeText(toJsonString(cur.copy(attachments = listOf(entry) + cur.attachments)), Charsets.UTF_8)
            Result.success(entry)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun stagePendingCameraFile(context: Context, capturedFile: File): Result<RecordingAttachment> {
        return try {
            if (!capturedFile.exists() || capturedFile.length() == 0L) {
                return Result.failure(IllegalStateException("Foto vacía"))
            }
            val dir = getPendingDir(context).apply { mkdirs() }
            val jsonFile = File(dir, INDEX_JSON_FILENAME)
            val cur = if (jsonFile.exists()) parseJsonString(jsonFile.readText(Charsets.UTF_8), "pending") else RecordingMemory("pending")
            val unique = resolveUniqueFileDirect(dir, capturedFile.name)
            val destFile = File(dir, unique)
            capturedFile.copyTo(destFile, overwrite = true)
            capturedFile.delete()
            val entry = RecordingAttachment(
                id = UUID.randomUUID().toString(),
                filename = unique,
                displayName = unique,
                type = RecordingAttachment.TYPE_IMAGE,
                mimeType = "image/jpeg",
                size = destFile.length(),
                addedAt = System.currentTimeMillis()
            )
            jsonFile.writeText(toJsonString(cur.copy(attachments = listOf(entry) + cur.attachments)), Charsets.UTF_8)
            Result.success(entry)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun commitPendingSessionToRecording(context: Context, audioPath: String, audioTitle: String) {
        val pendingDir = getPendingDir(context)
        if (!pendingDir.exists()) return
        val jsonFile = File(pendingDir, INDEX_JSON_FILENAME)
        val pendingNoteFile = File(pendingDir, MarkdownNoteHelper.PENDING_NOTE_FILENAME)
        val pendingMarkdown = if (pendingNoteFile.exists()) {
            try {
                pendingNoteFile.readText(Charsets.UTF_8)
            } catch (_: Exception) {
                ""
            }
        } else {
            ""
        }

        if (!jsonFile.exists() && pendingMarkdown.isBlank()) {
            pendingDir.deleteRecursively()
            return
        }

        try {
            val pending = if (jsonFile.exists()) {
                parseJsonString(jsonFile.readText(Charsets.UTF_8), audioTitle)
            } else {
                RecordingMemory(audioTitle)
            }
            if (!pending.hasAnyAttachmentOrGps && pendingMarkdown.isBlank()) {
                pendingDir.deleteRecursively()
                return
            }

            val existing = loadMemory(context, audioPath, audioTitle)
            val mergedLocation = pending.location ?: existing.location
            val mergedAttachments = ArrayList(existing.attachments)

            for (att in pending.attachments) {
                val srcFile = File(pendingDir, att.filename)
                if (srcFile.exists() && srcFile.isFile) {
                    val savedName = copyFileIntoCompanionDir(context, audioPath, audioTitle, srcFile, att.filename)
                    if (savedName != null) {
                        mergedAttachments.add(0, att.copy(filename = savedName, size = srcFile.length()))
                    }
                }
            }

            val mergedTags = (existing.tags + pending.tags).distinct()
            val mergedNote = if (pendingMarkdown.isNotBlank()) {
                MarkdownNoteHelper.extractPlainSummary(pendingMarkdown)
            } else {
                existing.note.ifBlank { pending.note }
            }
            writeMemoryIndex(
                context = context,
                audioPath = audioPath,
                audioTitle = audioTitle,
                memory = existing.copy(
                    audioTitle = audioTitle,
                    location = mergedLocation,
                    tags = mergedTags,
                    note = mergedNote,
                    attachments = mergedAttachments
                )
            )
            if (pendingMarkdown.isNotBlank()) {
                MarkdownNoteHelper.writeMarkdown(
                    context = context,
                    audioPath = audioPath,
                    audioTitle = audioTitle,
                    markdown = pendingMarkdown,
                    updateNoteIndex = true
                )
            }
        } catch (e: Exception) {
            DiagnosticLogger.logError(context, "RecordingMemoryHelper", "Error moviendo adjuntos pendientes a grabación", e)
        } finally {
            pendingDir.deleteRecursively()
            thumbnailCache.evictAll()
        }
    }

    // --- Internal Storage & JSON Serialization ---

    private fun writeMemoryIndex(
        context: Context,
        audioPath: String,
        audioTitle: String,
        memory: RecordingMemory
    ): Boolean {
        return try {
            val payload = toJsonString(memory.copy(audioTitle = audioTitle))
            if (!audioPath.startsWith("content://") &&
                (context.shouldUseDirectFileAccess(audioPath) || !isRPlus())
            ) {
                val compDir = getDirectCompanionDir(audioPath, audioTitle) ?: return false
                if (!memory.hasAnyAttachmentOrGps && memory.transcriptFile == null) {
                    val remainingOther = compDir.listFiles().orEmpty().any {
                        it.name != INDEX_JSON_FILENAME && !it.name.startsWith(".")
                    }
                    if (!remainingOther) {
                        File(compDir, INDEX_JSON_FILENAME).delete()
                        if (compDir.listFiles().isNullOrEmpty()) {
                            compDir.delete()
                        }
                        return true
                    }
                }
                compDir.mkdirs()
                val jsonFile = File(compDir, INDEX_JSON_FILENAME)
                jsonFile.writeText(payload, Charsets.UTF_8)
                true
            } else {
                val compDirDoc = findSafCompanionDir(context, audioPath, audioTitle, createIfMissing = true)
                    ?: return false
                val existingDoc = compDirDoc.findFile(INDEX_JSON_FILENAME)
                val targetUri = existingDoc?.uri
                    ?: compDirDoc.createFile("application/json", INDEX_JSON_FILENAME)?.uri
                    ?: return false
                val out = context.contentResolver.openOutputStream(targetUri, "wt")
                    ?: context.contentResolver.openOutputStream(targetUri, "w")
                    ?: return false
                out.use { stream ->
                    stream.write(payload.toByteArray(Charsets.UTF_8))
                    stream.flush()
                }
                true
            }
        } catch (e: Exception) {
            DiagnosticLogger.logError(context, "RecordingMemoryHelper", "Error escribiendo attachments.json", e)
            false
        }
    }

    private fun copyUriIntoCompanionDir(
        context: Context,
        audioPath: String,
        audioTitle: String,
        sourceUri: Uri,
        desiredName: String
    ): String? {
        if (!audioPath.startsWith("content://") &&
            (context.shouldUseDirectFileAccess(audioPath) || !isRPlus())
        ) {
            val compDir = getDirectCompanionDir(audioPath, audioTitle) ?: return null
            compDir.mkdirs()
            val finalName = resolveUniqueFileDirect(compDir, desiredName)
            val destFile = File(compDir, finalName)
            context.contentResolver.openInputStream(sourceUri)?.use { input ->
                FileOutputStream(destFile).use { out ->
                    input.copyTo(out)
                    out.flush()
                }
            } ?: return null
            MediaScannerConnection.scanFile(
                context,
                arrayOf(destFile.absolutePath),
                arrayOf(guessMimeType(finalName)),
                null
            )
            return finalName
        } else {
            val compDirDoc = findSafCompanionDir(context, audioPath, audioTitle, createIfMissing = true) ?: return null
            val existingNames = compDirDoc.listFiles().mapNotNull { it.name }.toSet()
            val finalName = resolveUniqueNameFromSet(existingNames, desiredName)
            val created = compDirDoc.createFile(guessMimeType(finalName), finalName) ?: return null
            context.contentResolver.openInputStream(sourceUri)?.use { input ->
                val out = context.contentResolver.openOutputStream(created.uri, "wt")
                    ?: context.contentResolver.openOutputStream(created.uri, "w")
                    ?: return null
                out.use { stream ->
                    input.copyTo(stream)
                    stream.flush()
                }
            } ?: return null
            return finalName
        }
    }

    private fun copyFileIntoCompanionDir(
        context: Context,
        audioPath: String,
        audioTitle: String,
        sourceFile: File,
        desiredName: String
    ): String? {
        if (!audioPath.startsWith("content://") &&
            (context.shouldUseDirectFileAccess(audioPath) || !isRPlus())
        ) {
            val compDir = getDirectCompanionDir(audioPath, audioTitle) ?: return null
            compDir.mkdirs()
            val finalName = resolveUniqueFileDirect(compDir, desiredName)
            val destFile = File(compDir, finalName)
            sourceFile.copyTo(destFile, overwrite = true)
            MediaScannerConnection.scanFile(
                context,
                arrayOf(destFile.absolutePath),
                arrayOf(guessMimeType(finalName)),
                null
            )
            return finalName
        } else {
            val compDirDoc = findSafCompanionDir(context, audioPath, audioTitle, createIfMissing = true) ?: return null
            val existingNames = compDirDoc.listFiles().mapNotNull { it.name }.toSet()
            val finalName = resolveUniqueNameFromSet(existingNames, desiredName)
            val created = compDirDoc.createFile(guessMimeType(finalName), finalName) ?: return null
            sourceFile.inputStream().use { input ->
                val out = context.contentResolver.openOutputStream(created.uri, "wt")
                    ?: context.contentResolver.openOutputStream(created.uri, "w")
                    ?: return null
                out.use { stream ->
                    input.copyTo(stream)
                    stream.flush()
                }
            }
            return finalName
        }
    }

    private fun resolveAttachmentSize(
        context: Context,
        audioPath: String,
        audioTitle: String,
        filename: String
    ): Long {
        return try {
            if (!audioPath.startsWith("content://") &&
                (context.shouldUseDirectFileAccess(audioPath) || !isRPlus())
            ) {
                val compDir = getDirectCompanionDir(audioPath, audioTitle) ?: return 0L
                File(compDir, filename).length()
            } else {
                findSafCompanionDir(context, audioPath, audioTitle, createIfMissing = false)
                    ?.findFile(filename)?.length() ?: 0L
            }
        } catch (_: Exception) {
            0L
        }
    }

    fun findSafCompanionDir(
        context: Context,
        audioPath: String,
        audioTitle: String,
        createIfMissing: Boolean
    ): DocumentFile? {
        val base = baseNameForTitle(audioTitle)
        if (base.isBlank()) return null
        return try {
            val parentFolder = resolveParentFolderPath(context, audioPath)
            val compPath = File(parentFolder, base).absolutePath
            val existing = context.getDocumentSdk30(compPath)
            if (existing != null && existing.exists() && existing.isDirectory) {
                return existing
            }
            if (!createIfMissing) return null
            if (!context.getDoesFilePathExistSdk30(compPath)) {
                context.createSAFDirectorySdk30(compPath)
            }
            context.getDocumentSdk30(compPath)
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveParentFolderPath(context: Context, audioPath: String): String {
        if (!audioPath.startsWith("content://")) {
            return audioPath.getParentPath()
        }
        val rel = RecordingFolderHelper.getRelativeFolderForRecording(context, audioPath)
        return RecordingFolderHelper.getFolderFullPath(context, rel)
    }

    private fun parseJsonString(raw: String, fallbackAudioTitle: String): RecordingMemory {
        return try {
            val root = JSONObject(raw)
            val audioTitle = root.optString("audioTitle", fallbackAudioTitle).ifBlank { fallbackAudioTitle }
            val loc = root.optJSONObject("location")?.let { locObj ->
                val lat = locObj.optDouble("latitude", Double.NaN)
                val lon = locObj.optDouble("longitude", Double.NaN)
                if (!lat.isNaN() && !lon.isNaN()) {
                    RecordingLocation(
                        latitude = lat,
                        longitude = lon,
                        address = locObj.optString("address", ""),
                        timestamp = locObj.optLong("timestamp", 0L)
                    )
                } else null
            }

            val tagsList = ArrayList<String>()
            root.optJSONArray("tags")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val t = arr.optString(i, "").trim()
                    if (t.isNotBlank()) tagsList.add(t)
                }
            }

            val attList = ArrayList<RecordingAttachment>()
            root.optJSONArray("attachments")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val fn = o.optString("filename", "")
                    if (fn.isBlank()) continue
                    attList.add(
                        RecordingAttachment(
                            id = o.optString("id", fn),
                            filename = fn,
                            displayName = o.optString("displayName", fn),
                            type = o.optString("type", if (isImageFilename(fn)) RecordingAttachment.TYPE_IMAGE else RecordingAttachment.TYPE_FILE),
                            mimeType = o.optString("mimeType", guessMimeType(fn)),
                            size = o.optLong("size", 0L),
                            addedAt = o.optLong("addedAt", 0L)
                        )
                    )
                }
            }

            val transcriptFile = root.optString("transcriptFile", "").takeIf { it.isNotBlank() }
            val note = root.optString("note", "").trim()
            RecordingMemory(
                audioTitle = audioTitle,
                location = loc,
                tags = tagsList,
                attachments = attList,
                transcriptFile = transcriptFile,
                note = note,
                hasCompanionDir = true
            )
        } catch (_: Exception) {
            RecordingMemory(audioTitle = fallbackAudioTitle)
        }
    }

    private fun toJsonString(memory: RecordingMemory): String {
        val root = JSONObject()
        root.put("version", 1)
        root.put("audioTitle", memory.audioTitle)

        if (memory.location != null) {
            root.put("location", JSONObject().apply {
                put("latitude", memory.location.latitude)
                put("longitude", memory.location.longitude)
                put("address", memory.location.address)
                put("timestamp", memory.location.timestamp)
            })
        }

        if (memory.tags.isNotEmpty()) {
            val arr = JSONArray()
            memory.tags.forEach { arr.put(it) }
            root.put("tags", arr)
        }

        if (!memory.transcriptFile.isNullOrBlank()) {
            root.put("transcriptFile", memory.transcriptFile)
        }

        if (memory.note.isNotBlank()) {
            root.put("note", memory.note)
        }

        val attArr = JSONArray()
        for (att in memory.attachments) {
            attArr.put(JSONObject().apply {
                put("id", att.id)
                put("filename", att.filename)
                put("displayName", att.displayName)
                put("type", att.type)
                put("mimeType", att.mimeType)
                put("size", att.size)
                put("addedAt", att.addedAt)
            })
        }
        root.put("attachments", attArr)
        return root.toString(2)
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String {
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = c.getString(idx)
                        if (!name.isNullOrBlank()) return sanitizeFilename(name)
                    }
                }
            }
        } catch (_: Exception) {
        }
        val fallback = uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { null } ?: "adjunto_${System.currentTimeMillis()}"
        return sanitizeFilename(fallback)
    }

    private fun sanitizeFilename(name: String): String {
        return name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifBlank { "adjunto_${System.currentTimeMillis()}" }
    }

    private fun ensureExtension(name: String, isImage: Boolean, mime: String): String {
        if (name.contains('.') && name.substringAfterLast('.').length in 1..6) return name
        val ext = when {
            mime == "image/png" -> "png"
            mime == "image/webp" -> "webp"
            isImage -> "jpg"
            mime == "application/pdf" -> "pdf"
            mime == "text/plain" -> "txt"
            else -> ""
        }
        return if (ext.isNotEmpty()) "$name.$ext" else name
    }

    fun isImageFilename(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext in IMAGE_EXTENSIONS
    }

    fun guessMimeType(name: String): String {
        return when (name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "pdf" -> "application/pdf"
            "txt" -> "text/plain"
            "md", "markdown" -> "text/markdown"
            "json" -> "application/json"
            "doc", "docx" -> "application/msword"
            else -> "application/octet-stream"
        }
    }

    private fun resolveUniqueFileDirect(dir: File, desired: String): String {
        val existing = dir.listFiles()?.map { it.name }?.toSet() ?: emptySet()
        return resolveUniqueNameFromSet(existing, desired)
    }

    private fun resolveUniqueNameFromSet(existing: Set<String>, desired: String): String {
        if (!existing.contains(desired)) return desired
        val dot = desired.lastIndexOf('.')
        val base = if (dot > 0) desired.substring(0, dot) else desired
        val ext = if (dot > 0) desired.substring(dot) else ""
        var i = 1
        while (i < 1000) {
            val cand = "${base}_$i$ext"
            if (!existing.contains(cand)) return cand
            i++
        }
        return "${base}_${System.currentTimeMillis()}$ext"
    }

    private fun deleteDocTree(doc: DocumentFile): Boolean {
        if (doc.isDirectory) {
            doc.listFiles().forEach { child ->
                if (!deleteDocTree(child)) return false
            }
        }
        return doc.delete()
    }
}
