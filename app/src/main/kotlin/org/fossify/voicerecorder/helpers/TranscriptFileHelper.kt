package org.fossify.voicerecorder.helpers

import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import org.fossify.commons.extensions.createDocumentUriUsingFirstParentTreeUri
import org.fossify.commons.extensions.createSAFDirectorySdk30
import org.fossify.commons.extensions.getDocumentSdk30
import org.fossify.commons.extensions.getDoesFilePathExistSdk30
import org.fossify.commons.extensions.getParentPath
import org.fossify.commons.extensions.getSAFDocumentId
import org.fossify.commons.extensions.createFirstParentTreeUri
import org.fossify.commons.helpers.isRPlus
import org.fossify.voicerecorder.extensions.config
import org.fossify.voicerecorder.extensions.shouldUseDirectFileAccess
import org.fossify.voicerecorder.models.Recording
import java.io.File

object TranscriptFileHelper {

    fun transcriptFilenameForAudioTitle(audioTitle: String): String {
        val base = if (audioTitle.contains('.')) {
            audioTitle.substringBeforeLast('.')
        } else {
            audioTitle
        }
        return "$base.txt"
    }

    fun getDirectTranscriptFile(audioPath: String, audioTitle: String): File? {
        val compDir = RecordingMemoryHelper.getDirectCompanionDir(audioPath, audioTitle) ?: return null
        return File(compDir, transcriptFilenameForAudioTitle(audioTitle))
    }

    private fun getLegacyDirectTranscriptFile(audioPath: String, audioTitle: String): File? {
        if (audioPath.startsWith("content://")) return null
        val parent = File(audioPath).parentFile ?: return null
        return File(parent, transcriptFilenameForAudioTitle(audioTitle))
    }

    fun hasTranscript(context: Context, recording: Recording): Boolean {
        return hasTranscript(context, recording.path, recording.title)
    }

    fun hasTranscript(context: Context, audioPath: String, audioTitle: String): Boolean {
        if (!audioPath.startsWith("content://")) {
            val compFile = getDirectTranscriptFile(audioPath, audioTitle)
            if (compFile != null && compFile.exists() && compFile.length() > 0L) {
                return true
            }
            val legacyFile = getLegacyDirectTranscriptFile(audioPath, audioTitle)
            if (legacyFile != null && legacyFile.exists() && legacyFile.length() > 0L) {
                return true
            }
            if (context.shouldUseDirectFileAccess(audioPath)) {
                return false
            }
        }
        val compDoc = findCompanionSafTranscriptDoc(context, audioPath, audioTitle)
        if (compDoc != null && compDoc.exists() && compDoc.length() > 0L) {
            return true
        }
        val legacyDoc = findLegacySafTranscriptDoc(context, audioPath, audioTitle)
        return legacyDoc != null && legacyDoc.exists() && legacyDoc.length() > 0L
    }

    fun readTranscript(context: Context, recording: Recording): String? {
        return readTranscript(context, recording.path, recording.title)
    }

    fun readTranscript(context: Context, audioPath: String, audioTitle: String): String? {
        return try {
            if (!audioPath.startsWith("content://")) {
                val compFile = getDirectTranscriptFile(audioPath, audioTitle)
                if (compFile != null && compFile.exists()) {
                    return compFile.readText(Charsets.UTF_8)
                }
                val legacyFile = getLegacyDirectTranscriptFile(audioPath, audioTitle)
                if (legacyFile != null && legacyFile.exists()) {
                    return legacyFile.readText(Charsets.UTF_8)
                }
            }
            val doc = findCompanionSafTranscriptDoc(context, audioPath, audioTitle)
                ?: findLegacySafTranscriptDoc(context, audioPath, audioTitle)
                ?: return null
            context.contentResolver.openInputStream(doc.uri)?.bufferedReader(Charsets.UTF_8)?.use {
                it.readText()
            }
        } catch (_: Exception) {
            null
        }
    }

    fun writeTranscript(
        context: Context,
        audioPath: String,
        audioTitle: String,
        text: String
    ): Boolean {
        return try {
            val txtName = transcriptFilenameForAudioTitle(audioTitle)
            if (!audioPath.startsWith("content://") &&
                (context.shouldUseDirectFileAccess(audioPath) || !isRPlus())
            ) {
                val file = getDirectTranscriptFile(audioPath, audioTitle) ?: return false
                file.parentFile?.mkdirs()
                file.writeText(text, Charsets.UTF_8)
                // Clean up any legacy sibling .txt so there is no duplicate outside <audioBaseName>/
                getLegacyDirectTranscriptFile(audioPath, audioTitle)?.let { legacy ->
                    if (legacy.exists() && legacy.absolutePath != file.absolutePath) {
                        legacy.delete()
                    }
                }
                RecordingMemoryHelper.syncTranscriptReference(context, audioPath, audioTitle, txtName)
                if (text.isNotBlank()) {
                    MarkdownNoteHelper.syncTranscriptionIntoMarkdown(context, audioPath, audioTitle, text)
                }
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(file.absolutePath),
                    arrayOf("text/plain"),
                    null
                )
                return true
            }

            // SAF / DocumentFile write inside companion dir <audioBaseName>/
            val compDirDoc = RecordingMemoryHelper.findSafCompanionDir(
                context, audioPath, audioTitle, createIfMissing = true
            )
            val existing = compDirDoc?.findFile(txtName)
            val targetUri: Uri = if (existing != null && existing.exists()) {
                existing.uri
            } else if (compDirDoc != null) {
                compDirDoc.createFile("text/plain", txtName)?.uri ?: return false
            } else {
                createSafTranscriptUri(context, audioPath, txtName) ?: return false
            }

            val out = context.contentResolver.openOutputStream(targetUri, "wt")
                ?: context.contentResolver.openOutputStream(targetUri, "w")
                ?: return false
            out.use { stream ->
                stream.write(text.toByteArray(Charsets.UTF_8))
                stream.flush()
            }
            findLegacySafTranscriptDoc(context, audioPath, audioTitle)?.let { legacyDoc ->
                try {
                    DocumentsContract.deleteDocument(context.contentResolver, legacyDoc.uri)
                } catch (_: Exception) {
                }
            }
            RecordingMemoryHelper.syncTranscriptReference(context, audioPath, audioTitle, txtName)
            if (text.isNotBlank()) {
                MarkdownNoteHelper.syncTranscriptionIntoMarkdown(context, audioPath, audioTitle, text)
            }
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun renameTranscriptForRecording(
        context: Context,
        oldRecordingPath: String,
        oldAudioTitle: String,
        newAudioTitle: String
    ) {
        val oldTxtName = transcriptFilenameForAudioTitle(oldAudioTitle)
        val newTxtName = transcriptFilenameForAudioTitle(newAudioTitle)
        if (oldTxtName == newTxtName) return

        try {
            if (!oldRecordingPath.startsWith("content://") &&
                (context.shouldUseDirectFileAccess(oldRecordingPath) || !isRPlus())
            ) {
                // Rename companion .txt if RecordingMemoryHelper wasn't already called
                val compFile = getDirectTranscriptFile(oldRecordingPath, oldAudioTitle)
                if (compFile != null && compFile.exists()) {
                    val newCompFile = File(compFile.parentFile, newTxtName)
                    if (compFile.renameTo(newCompFile)) {
                        MediaScannerConnection.scanFile(
                            context,
                            arrayOf(compFile.absolutePath, newCompFile.absolutePath),
                            arrayOf("text/plain", "text/plain"),
                            null
                        )
                    }
                }
                // Also migrate/rename any legacy sibling .txt
                val legacyFile = getLegacyDirectTranscriptFile(oldRecordingPath, oldAudioTitle)
                if (legacyFile != null && legacyFile.exists()) {
                    val newLegacyFile = File(legacyFile.parentFile, newTxtName)
                    if (legacyFile.renameTo(newLegacyFile)) {
                        MediaScannerConnection.scanFile(
                            context,
                            arrayOf(legacyFile.absolutePath, newLegacyFile.absolutePath),
                            arrayOf("text/plain", "text/plain"),
                            null
                        )
                    }
                }
                return
            }

            // SAF rename
            findCompanionSafTranscriptDoc(context, oldRecordingPath, oldAudioTitle)?.let { doc ->
                if (doc.exists()) doc.renameTo(newTxtName)
            }
            findLegacySafTranscriptDoc(context, oldRecordingPath, oldAudioTitle)?.let { doc ->
                if (doc.exists()) doc.renameTo(newTxtName)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun deleteTranscriptForRecording(
        context: Context,
        audioPath: String,
        audioTitle: String
    ) {
        try {
            if (!audioPath.startsWith("content://")) {
                getDirectTranscriptFile(audioPath, audioTitle)?.let { file ->
                    if (file.exists()) {
                        file.delete()
                        MediaScannerConnection.scanFile(
                            context,
                            arrayOf(file.absolutePath),
                            arrayOf("text/plain"),
                            null
                        )
                    }
                }
                getLegacyDirectTranscriptFile(audioPath, audioTitle)?.let { legacy ->
                    if (legacy.exists()) {
                        legacy.delete()
                        MediaScannerConnection.scanFile(
                            context,
                            arrayOf(legacy.absolutePath),
                            arrayOf("text/plain"),
                            null
                        )
                    }
                }
            } else {
                findCompanionSafTranscriptDoc(context, audioPath, audioTitle)?.let { doc ->
                    if (doc.exists()) DocumentsContract.deleteDocument(context.contentResolver, doc.uri)
                }
                findLegacySafTranscriptDoc(context, audioPath, audioTitle)?.let { doc ->
                    if (doc.exists()) DocumentsContract.deleteDocument(context.contentResolver, doc.uri)
                }
            }
            RecordingMemoryHelper.syncTranscriptReference(context, audioPath, audioTitle, null)
        } catch (_: Exception) {
        }
    }

    fun moveTranscriptForRecording(
        context: Context,
        audioTitle: String,
        sourceParent: String,
        destinationParent: String
    ) {
        val txtName = transcriptFilenameForAudioTitle(audioTitle)
        try {
            if (context.shouldUseDirectFileAccess(sourceParent) &&
                context.shouldUseDirectFileAccess(destinationParent)
            ) {
                val srcFile = File(sourceParent, txtName)
                if (!srcFile.exists()) return
                val destDir = File(destinationParent).apply { mkdirs() }
                val destFile = File(destDir, txtName)
                val moved = srcFile.renameTo(destFile) || try {
                    srcFile.copyTo(destFile, overwrite = true)
                    srcFile.delete()
                    true
                } catch (_: Exception) {
                    false
                }
                if (moved) {
                    MediaScannerConnection.scanFile(
                        context,
                        arrayOf(srcFile.absolutePath, destFile.absolutePath),
                        arrayOf("text/plain", "text/plain"),
                        null
                    )
                }
                return
            }

            if (isRPlus()) {
                val srcDocDir = context.getDocumentSdk30(sourceParent) ?: return
                val srcTxtDoc = srcDocDir.findFile(txtName) ?: return
                val sourceParentDocUri = context.createDocumentUriUsingFirstParentTreeUri(sourceParent)
                val destParentDocUri = context.createDocumentUriUsingFirstParentTreeUri(destinationParent)
                if (!context.getDoesFilePathExistSdk30(destinationParent)) {
                    context.createSAFDirectorySdk30(destinationParent)
                }
                try {
                    DocumentsContract.moveDocument(
                        context.contentResolver,
                        srcTxtDoc.uri,
                        sourceParentDocUri,
                        destParentDocUri
                    )
                } catch (_: Exception) {
                    val txtContent = context.contentResolver.openInputStream(srcTxtDoc.uri)
                        ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: return
                    val destDirDoc = context.getDocumentSdk30(destinationParent) ?: return
                    val destTxtDoc = destDirDoc.findFile(txtName)
                        ?: destDirDoc.createFile("text/plain", txtName) ?: return
                    context.contentResolver.openOutputStream(destTxtDoc.uri, "wt")?.use {
                        it.write(txtContent.toByteArray(Charsets.UTF_8))
                        it.flush()
                    }
                    DocumentsContract.deleteDocument(context.contentResolver, srcTxtDoc.uri)
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun findCompanionSafTranscriptDoc(
        context: Context,
        audioPath: String,
        audioTitle: String
    ): DocumentFile? {
        val txtName = transcriptFilenameForAudioTitle(audioTitle)
        return try {
            val compDirDoc = RecordingMemoryHelper.findSafCompanionDir(
                context, audioPath, audioTitle, createIfMissing = false
            )
            compDirDoc?.findFile(txtName)
        } catch (_: Exception) {
            null
        }
    }

    private fun findLegacySafTranscriptDoc(
        context: Context,
        audioPath: String,
        audioTitle: String
    ): DocumentFile? {
        val txtName = transcriptFilenameForAudioTitle(audioTitle)
        return try {
            if (!audioPath.startsWith("content://")) {
                val parentPath = audioPath.getParentPath()
                val dirDoc = context.getDocumentSdk30(parentPath)
                return dirDoc?.findFile(txtName)
            }

            val rel = RecordingFolderHelper.getRelativeFolderForRecording(context, audioPath)
            val folder = RecordingFolderHelper.getFolderFullPath(context, rel)
            val dirDoc = context.getDocumentSdk30(folder)
            val inMain = dirDoc?.findFile(txtName)
            if (inMain != null) return inMain

            // Check trash folder just in case
            val rootFolder = context.config.saveRecordingsFolder
            val trashDirDoc = context.getDocumentSdk30("$rootFolder/.trash")
            trashDirDoc?.findFile(txtName)
        } catch (_: Exception) {
            null
        }
    }

    private fun createSafTranscriptUri(
        context: Context,
        audioPath: String,
        txtName: String
    ): Uri? {
        return try {
            val parentFolder = if (!audioPath.startsWith("content://")) {
                audioPath.getParentPath()
            } else {
                val rel = RecordingFolderHelper.getRelativeFolderForRecording(context, audioPath)
                RecordingFolderHelper.getFolderFullPath(context, rel)
            }
            val treeUri = context.createFirstParentTreeUri("$parentFolder/$txtName")
            if (!context.getDoesFilePathExistSdk30(parentFolder)) {
                context.createSAFDirectorySdk30(parentFolder)
            }
            val docId = context.getSAFDocumentId(parentFolder)
            val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            DocumentsContract.createDocument(
                context.contentResolver,
                parentUri,
                "text/plain",
                txtName
            )
        } catch (_: Exception) {
            null
        }
    }
}
