package org.fossify.voicerecorder.helpers

import android.content.Context
import android.graphics.Typeface
import android.media.MediaScannerConnection
import android.net.Uri
import android.provider.DocumentsContract
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.QuoteSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import androidx.core.graphics.ColorUtils
import androidx.documentfile.provider.DocumentFile
import org.fossify.commons.extensions.createDocumentUriUsingFirstParentTreeUri
import org.fossify.commons.extensions.createFirstParentTreeUri
import org.fossify.commons.extensions.createSAFDirectorySdk30
import org.fossify.commons.extensions.getDocumentSdk30
import org.fossify.commons.extensions.getDoesFilePathExistSdk30
import org.fossify.commons.extensions.getParentPath
import org.fossify.commons.extensions.getSAFDocumentId
import org.fossify.commons.helpers.isRPlus
import org.fossify.voicerecorder.extensions.shouldUseDirectFileAccess
import org.fossify.voicerecorder.models.Recording
import java.io.File

object MarkdownNoteHelper {

    const val PENDING_NOTE_FILENAME = "pending_note.md"
    private const val PENDING_DIR_NAME = "pending_recording_memory"

    fun markdownFilenameForAudioTitle(audioTitle: String): String {
        val base = RecordingMemoryHelper.baseNameForTitle(audioTitle)
        return "$base.md"
    }

    fun getDirectMarkdownFile(audioPath: String, audioTitle: String): File? {
        val compDir = RecordingMemoryHelper.getDirectCompanionDir(audioPath, audioTitle) ?: return null
        return File(compDir, markdownFilenameForAudioTitle(audioTitle))
    }

    fun getPendingMarkdownFile(context: Context): File {
        val dir = File(context.cacheDir, PENDING_DIR_NAME)
        return File(dir, PENDING_NOTE_FILENAME)
    }

    fun hasPendingMarkdown(context: Context): Boolean {
        val file = getPendingMarkdownFile(context)
        return try {
            file.exists() && file.readText(Charsets.UTF_8).isNotBlank()
        } catch (_: Exception) {
            false
        }
    }

    fun readPendingMarkdown(context: Context): String {
        return try {
            val file = getPendingMarkdownFile(context)
            if (file.exists()) file.readText(Charsets.UTF_8) else ""
        } catch (_: Exception) {
            ""
        }
    }

    fun writePendingMarkdown(context: Context, markdown: String): Boolean {
        return try {
            val file = getPendingMarkdownFile(context)
            if (markdown.isBlank()) {
                if (file.exists()) file.delete()
                return true
            }
            file.parentFile?.mkdirs()
            file.writeText(markdown, Charsets.UTF_8)
            true
        } catch (e: Exception) {
            DiagnosticLogger.logError(context, "MarkdownNoteHelper", "Error guardando nota pendiente", e)
            false
        }
    }

    fun hasMarkdown(context: Context, recording: Recording): Boolean {
        return hasMarkdown(context, recording.path, recording.title)
    }

    fun hasMarkdown(context: Context, audioPath: String, audioTitle: String): Boolean {
        return !readMarkdown(context, audioPath, audioTitle).isNullOrBlank()
    }

    fun readMarkdown(context: Context, recording: Recording): String? {
        return readMarkdown(context, recording.path, recording.title)
    }

    fun readMarkdown(context: Context, audioPath: String, audioTitle: String): String? {
        return try {
            if (!audioPath.startsWith("content://")) {
                val compFile = getDirectMarkdownFile(audioPath, audioTitle)
                if (compFile != null && compFile.exists()) {
                    return compFile.readText(Charsets.UTF_8)
                }
                if (context.shouldUseDirectFileAccess(audioPath)) {
                    return null
                }
            }
            val doc = findSafMarkdownDoc(context, audioPath, audioTitle) ?: return null
            context.contentResolver.openInputStream(doc.uri)?.bufferedReader(Charsets.UTF_8)?.use {
                it.readText()
            }
        } catch (_: Exception) {
            null
        }
    }

    fun writeMarkdown(
        context: Context,
        audioPath: String,
        audioTitle: String,
        markdown: String,
        updateNoteIndex: Boolean = true
    ): Boolean {
        return try {
            val mdName = markdownFilenameForAudioTitle(audioTitle)
            val trimmed = markdown.trimEnd()
            if (!audioPath.startsWith("content://") &&
                (context.shouldUseDirectFileAccess(audioPath) || !isRPlus())
            ) {
                val file = getDirectMarkdownFile(audioPath, audioTitle) ?: return false
                if (trimmed.isBlank()) {
                    if (file.exists()) {
                        file.delete()
                        MediaScannerConnection.scanFile(
                            context,
                            arrayOf(file.absolutePath),
                            arrayOf("text/markdown"),
                            null
                        )
                    }
                    if (updateNoteIndex) {
                        RecordingMemoryHelper.saveNoteByPath(context, audioPath, audioTitle, "")
                    }
                    return true
                }
                file.parentFile?.mkdirs()
                file.writeText(markdown, Charsets.UTF_8)
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(file.absolutePath),
                    arrayOf("text/markdown"),
                    null
                )
                if (updateNoteIndex) {
                    RecordingMemoryHelper.saveNoteByPath(
                        context,
                        audioPath,
                        audioTitle,
                        extractPlainSummary(markdown)
                    )
                }
                return true
            }

            if (trimmed.isBlank()) {
                findSafMarkdownDoc(context, audioPath, audioTitle)?.let { existing ->
                    try {
                        DocumentsContract.deleteDocument(context.contentResolver, existing.uri)
                    } catch (_: Exception) {
                    }
                }
                if (updateNoteIndex) {
                    RecordingMemoryHelper.saveNoteByPath(context, audioPath, audioTitle, "")
                }
                return true
            }

            val compDirDoc = RecordingMemoryHelper.findSafCompanionDir(
                context, audioPath, audioTitle, createIfMissing = true
            )
            val existing = compDirDoc?.findFile(mdName)
            val targetUri: Uri = if (existing != null && existing.exists()) {
                existing.uri
            } else if (compDirDoc != null) {
                compDirDoc.createFile("text/markdown", mdName)?.uri
                    ?: compDirDoc.createFile("text/plain", mdName)?.uri
                    ?: return false
            } else {
                createSafMarkdownUri(context, audioPath, audioTitle, mdName) ?: return false
            }

            val out = context.contentResolver.openOutputStream(targetUri, "wt")
                ?: context.contentResolver.openOutputStream(targetUri, "w")
                ?: return false
            out.use { stream ->
                stream.write(markdown.toByteArray(Charsets.UTF_8))
                stream.flush()
            }
            if (updateNoteIndex) {
                RecordingMemoryHelper.saveNoteByPath(
                    context,
                    audioPath,
                    audioTitle,
                    extractPlainSummary(markdown)
                )
            }
            true
        } catch (e: Exception) {
            DiagnosticLogger.logError(context, "MarkdownNoteHelper", "Error escribiendo Markdown '$audioTitle'", e)
            false
        }
    }

    fun syncTranscriptionIntoMarkdown(
        context: Context,
        audioPath: String,
        audioTitle: String,
        transcriptText: String
    ): Boolean {
        val cleanTranscript = transcriptText.trim()
        if (cleanTranscript.isEmpty()) return false

        val existingMd = readMarkdown(context, audioPath, audioTitle)
        val seedNote = if (existingMd == null) {
            RecordingMemoryHelper.loadMemory(context, audioPath, audioTitle).note
        } else {
            ""
        }
        val base = existingMd ?: seedNote
        val merged = mergeTranscriptionSection(base, cleanTranscript)
        return writeMarkdown(context, audioPath, audioTitle, merged, updateNoteIndex = true)
    }

    fun mergeTranscriptionSection(
        existingMarkdown: String,
        transcriptText: String,
        heading: String = "## Transcripción"
    ): String {
        val cleanTranscript = transcriptText.trim()
        if (cleanTranscript.isEmpty()) return existingMarkdown

        val sectionBlock = "$heading\n\n$cleanTranscript"
        val normalized = existingMarkdown.replace("\r\n", "\n")
        if (normalized.isBlank()) {
            return "$sectionBlock\n"
        }

        val lines = normalized.lines()
        val headingRegex = Regex("""^#{1,3}\s+(Transcripci[oó]n|Transcription)\s*$""", RegexOption.IGNORE_CASE)
        val nextSectionRegex = Regex("""^#{1,2}\s+\S.*$""")

        val startIdx = lines.indexOfFirst { headingRegex.matches(it.trim()) }
        if (startIdx >= 0) {
            var endIdx = lines.size
            for (i in (startIdx + 1) until lines.size) {
                if (nextSectionRegex.matches(lines[i].trim())) {
                    endIdx = i
                    break
                }
            }
            val before = lines.subList(0, startIdx).joinToString("\n").trimEnd()
            val after = if (endIdx < lines.size) {
                lines.subList(endIdx, lines.size).joinToString("\n").trimStart()
            } else {
                ""
            }
            return buildString {
                if (before.isNotEmpty()) {
                    append(before).append("\n\n")
                }
                append(sectionBlock)
                if (after.isNotEmpty()) {
                    append("\n\n").append(after)
                }
                append("\n")
            }
        }

        return "${normalized.trimEnd()}\n\n$sectionBlock\n"
    }

    fun extractPlainSummary(markdown: String, maxChars: Int = 220): String {
        if (markdown.isBlank()) return ""
        val lines = markdown.replace("\r\n", "\n").lines()
        val cleanParts = ArrayList<String>()
        for (rawLine in lines) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed == "---" || trimmed == "***") continue
            if (trimmed.matches(Regex("""^#{1,3}\s+(Transcripci[oó]n|Transcription)\s*$""", RegexOption.IGNORE_CASE)) &&
                cleanParts.isNotEmpty()
            ) {
                // Prefer user's own notes for the card summary if already present
                break
            }
            var line = trimmed
                .replace(Regex("""^#{1,6}\s*"""), "")
                .replace(Regex("""^[-*+]\s+\[[xX ]]\s*"""), "")
                .replace(Regex("""^[-*+]\s+"""), "• ")
                .replace(Regex("""^>\s*"""), "")
                .replace(Regex("""\[([^]]+)]\([^)]+\)"""), "$1")
                .replace(Regex("""(\*\*|__|~~|`)"""), "")
                .replace("*", "")
                .trim()
            if (line.isNotEmpty()) {
                cleanParts.add(line)
            }
            if (cleanParts.sumOf { it.length } >= maxChars) break
        }
        val joined = cleanParts.joinToString(" · ").trim()
        return if (joined.length > maxChars) {
            joined.take(maxChars - 1).trimEnd() + "…"
        } else {
            joined
        }
    }

    fun renderMarkdownToSpannable(
        markdown: String,
        primaryColor: Int,
        textColor: Int
    ): CharSequence {
        val builder = SpannableStringBuilder()
        val lines = markdown.replace("\r\n", "\n").lines()
        val codeBg = ColorUtils.setAlphaComponent(textColor, 26)
        val mutedColor = ColorUtils.setAlphaComponent(textColor, 145)

        lines.forEachIndexed { idx, rawLine ->
            val trimmed = rawLine.trimEnd()
            val lineStart = builder.length

            when {
                trimmed.startsWith("### ") -> {
                    val content = trimmed.removePrefix("### ").trim()
                    appendInlineMarkdown(builder, content, primaryColor, codeBg)
                    builder.setSpan(RelativeSizeSpan(1.14f), lineStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    builder.setSpan(StyleSpan(Typeface.BOLD), lineStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    builder.setSpan(ForegroundColorSpan(primaryColor), lineStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }

                trimmed.startsWith("## ") -> {
                    val content = trimmed.removePrefix("## ").trim()
                    appendInlineMarkdown(builder, content, primaryColor, codeBg)
                    builder.setSpan(RelativeSizeSpan(1.26f), lineStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    builder.setSpan(StyleSpan(Typeface.BOLD), lineStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    builder.setSpan(ForegroundColorSpan(primaryColor), lineStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }

                trimmed.startsWith("# ") -> {
                    val content = trimmed.removePrefix("# ").trim()
                    appendInlineMarkdown(builder, content, primaryColor, codeBg)
                    builder.setSpan(RelativeSizeSpan(1.42f), lineStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    builder.setSpan(StyleSpan(Typeface.BOLD), lineStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    builder.setSpan(ForegroundColorSpan(primaryColor), lineStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }

                trimmed.matches(Regex("""^[-*+]\s+\[[xX]]\s+.*""")) -> {
                    val content = trimmed.replaceFirst(Regex("""^[-*+]\s+\[[xX]]\s+"""), "")
                    builder.append("☑ ")
                    val contentStart = builder.length
                    appendInlineMarkdown(builder, content, primaryColor, codeBg)
                    builder.setSpan(ForegroundColorSpan(primaryColor), lineStart, contentStart, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    builder.setSpan(StrikethroughSpan(), contentStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    builder.setSpan(ForegroundColorSpan(mutedColor), contentStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }

                trimmed.matches(Regex("""^[-*+]\s+\[ ]\s+.*""")) -> {
                    val content = trimmed.replaceFirst(Regex("""^[-*+]\s+\[ ]\s+"""), "")
                    builder.append("☐ ")
                    val contentStart = builder.length
                    appendInlineMarkdown(builder, content, primaryColor, codeBg)
                    builder.setSpan(ForegroundColorSpan(primaryColor), lineStart, contentStart, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }

                trimmed.startsWith("- ") || trimmed.startsWith("* ") -> {
                    val content = trimmed.drop(2)
                    builder.append("• ")
                    appendInlineMarkdown(builder, content, primaryColor, codeBg)
                }

                trimmed.startsWith("> ") -> {
                    val content = trimmed.removePrefix("> ").trim()
                    appendInlineMarkdown(builder, content, primaryColor, codeBg)
                    builder.setSpan(QuoteSpan(primaryColor), lineStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    builder.setSpan(StyleSpan(Typeface.ITALIC), lineStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    builder.setSpan(ForegroundColorSpan(mutedColor), lineStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }

                trimmed == "---" || trimmed == "***" -> {
                    builder.append("────────────────────")
                    builder.setSpan(ForegroundColorSpan(mutedColor), lineStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }

                else -> {
                    appendInlineMarkdown(builder, trimmed, primaryColor, codeBg)
                }
            }

            if (idx < lines.lastIndex) {
                builder.append("\n")
            }
        }
        return builder
    }

    private fun appendInlineMarkdown(
        builder: SpannableStringBuilder,
        text: String,
        primaryColor: Int,
        codeBg: Int
    ) {
        val pattern = Regex("""(\*\*[^*]+\*\*|__[^_]+__|\*[^*]+\*|_[^_]+_|`[^`]+`|~~[^~]+~~|\[[^]]+]\([^)]+\))""")
        var cursor = 0
        for (match in pattern.findAll(text)) {
            if (match.range.first > cursor) {
                builder.append(text.substring(cursor, match.range.first))
            }
            val token = match.value
            val start = builder.length
            when {
                token.startsWith("**") && token.endsWith("**") && token.length > 4 -> {
                    builder.append(token.substring(2, token.length - 2))
                    builder.setSpan(StyleSpan(Typeface.BOLD), start, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }

                token.startsWith("__") && token.endsWith("__") && token.length > 4 -> {
                    builder.append(token.substring(2, token.length - 2))
                    builder.setSpan(StyleSpan(Typeface.BOLD), start, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }

                token.startsWith("*") && token.endsWith("*") && token.length > 2 -> {
                    builder.append(token.substring(1, token.length - 1))
                    builder.setSpan(StyleSpan(Typeface.ITALIC), start, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }

                token.startsWith("_") && token.endsWith("_") && token.length > 2 -> {
                    builder.append(token.substring(1, token.length - 1))
                    builder.setSpan(StyleSpan(Typeface.ITALIC), start, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }

                token.startsWith("`") && token.endsWith("`") && token.length > 2 -> {
                    builder.append(token.substring(1, token.length - 1))
                    builder.setSpan(TypefaceSpan("monospace"), start, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    builder.setSpan(BackgroundColorSpan(codeBg), start, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }

                token.startsWith("~~") && token.endsWith("~~") && token.length > 4 -> {
                    builder.append(token.substring(2, token.length - 2))
                    builder.setSpan(StrikethroughSpan(), start, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }

                token.startsWith("[") && token.contains("](") -> {
                    val label = token.substringAfter("[").substringBefore("](")
                    builder.append(label)
                    builder.setSpan(ForegroundColorSpan(primaryColor), start, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }

                else -> builder.append(token)
            }
            cursor = match.range.last + 1
        }
        if (cursor < text.length) {
            builder.append(text.substring(cursor))
        }
    }

    private fun findSafMarkdownDoc(
        context: Context,
        audioPath: String,
        audioTitle: String
    ): DocumentFile? {
        val mdName = markdownFilenameForAudioTitle(audioTitle)
        return try {
            val compDirDoc = RecordingMemoryHelper.findSafCompanionDir(
                context, audioPath, audioTitle, createIfMissing = false
            )
            compDirDoc?.findFile(mdName)
        } catch (_: Exception) {
            null
        }
    }

    private fun createSafMarkdownUri(
        context: Context,
        audioPath: String,
        audioTitle: String,
        mdName: String
    ): Uri? {
        return try {
            val parentFolder = if (!audioPath.startsWith("content://")) {
                audioPath.getParentPath()
            } else {
                val rel = RecordingFolderHelper.getRelativeFolderForRecording(context, audioPath)
                RecordingFolderHelper.getFolderFullPath(context, rel)
            }
            val compFolder = "$parentFolder/${RecordingMemoryHelper.baseNameForTitle(audioTitle)}"
            val treeUri = context.createFirstParentTreeUri("$compFolder/$mdName")
            if (!context.getDoesFilePathExistSdk30(compFolder)) {
                context.createSAFDirectorySdk30(compFolder)
            }
            val docId = context.getSAFDocumentId(compFolder)
            val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            DocumentsContract.createDocument(
                context.contentResolver,
                parentUri,
                "text/markdown",
                mdName
            )
        } catch (_: Exception) {
            null
        }
    }
}
