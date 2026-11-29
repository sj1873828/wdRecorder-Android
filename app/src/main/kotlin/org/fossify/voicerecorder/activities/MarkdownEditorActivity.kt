package org.fossify.voicerecorder.activities

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import org.fossify.commons.extensions.applyColorFilter
import org.fossify.commons.extensions.beGone
import org.fossify.commons.extensions.beVisible
import org.fossify.commons.extensions.beVisibleIf
import org.fossify.commons.extensions.copyToClipboard
import org.fossify.commons.extensions.getProperBackgroundColor
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.hideKeyboard
import org.fossify.commons.extensions.toast
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.databinding.ActivityMarkdownEditorBinding
import org.fossify.voicerecorder.helpers.EXTRA_MD_IS_PENDING
import org.fossify.voicerecorder.helpers.EXTRA_MD_RECORDING_PATH
import org.fossify.voicerecorder.helpers.EXTRA_MD_RECORDING_TITLE
import org.fossify.voicerecorder.helpers.MarkdownNoteHelper
import org.fossify.voicerecorder.helpers.RecordingMemoryHelper
import org.fossify.voicerecorder.helpers.TranscriptFileHelper
import org.fossify.voicerecorder.models.Events
import org.fossify.voicerecorder.models.Recording
import org.greenrobot.eventbus.EventBus

class MarkdownEditorActivity : SimpleActivity() {

    private lateinit var binding: ActivityMarkdownEditorBinding
    private var isPendingSession = false
    private var recordingPath = ""
    private var recordingTitle = ""
    private var cachedTranscript = ""
    private var isPreviewMode = false
    private var lastLoadedContent = ""

    companion object {
        fun start(context: Context, recording: Recording) {
            val intent = Intent(context, MarkdownEditorActivity::class.java).apply {
                putExtra(EXTRA_MD_IS_PENDING, false)
                putExtra(EXTRA_MD_RECORDING_PATH, recording.path)
                putExtra(EXTRA_MD_RECORDING_TITLE, recording.title)
            }
            context.startActivity(intent)
        }

        fun startForPending(context: Context) {
            val intent = Intent(context, MarkdownEditorActivity::class.java).apply {
                putExtra(EXTRA_MD_IS_PENDING, true)
                putExtra(EXTRA_MD_RECORDING_PATH, "")
                putExtra(EXTRA_MD_RECORDING_TITLE, "")
            }
            context.startActivity(intent)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMarkdownEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupEdgeToEdge(
            padTopSystem = listOf(binding.markdownToolbar),
            padBottomImeAndSystem = listOf(binding.markdownScroll)
        )

        isPendingSession = intent.getBooleanExtra(EXTRA_MD_IS_PENDING, false)
        recordingPath = intent.getStringExtra(EXTRA_MD_RECORDING_PATH).orEmpty()
        recordingTitle = intent.getStringExtra(EXTRA_MD_RECORDING_TITLE).orEmpty()

        if (!isPendingSession && recordingPath.isBlank()) {
            finish()
            return
        }

        binding.markdownTitleTv.text = if (isPendingSession) {
            getString(R.string.markdown_note_title)
        } else {
            recordingTitle.substringBeforeLast('.').ifBlank { recordingTitle }
        }

        setupActions()
        applyColors()
        loadInitialNote()
    }

    override fun onPause() {
        super.onPause()
        val current = binding.markdownEditText.text?.toString().orEmpty()
        if (current != lastLoadedContent) {
            saveMarkdownInternal(showToast = false)
        }
    }

    private fun setupActions() {
        binding.markdownBackBtn.setOnClickListener {
            saveMarkdownInternal(showToast = false)
            finish()
        }

        binding.markdownPreviewToggleBtn.setOnClickListener {
            isPreviewMode = !isPreviewMode
            updatePreviewState()
        }

        binding.markdownCopyBtn.setOnClickListener {
            val text = binding.markdownEditText.text?.toString().orEmpty()
            if (text.isNotBlank()) {
                copyToClipboard(text)
                toast(R.string.markdown_copied)
            }
        }

        binding.markdownShareBtn.setOnClickListener {
            val text = binding.markdownEditText.text?.toString().orEmpty()
            if (text.isBlank()) return@setOnClickListener
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/markdown"
                putExtra(Intent.EXTRA_SUBJECT, binding.markdownTitleTv.text?.toString().orEmpty())
                putExtra(Intent.EXTRA_TEXT, text)
            }
            try {
                startActivity(Intent.createChooser(shareIntent, getString(R.string.markdown_share_action)))
            } catch (_: Exception) {
            }
        }

        binding.markdownSaveBtn.setOnClickListener {
            saveMarkdownInternal(showToast = true)
            hideKeyboard()
        }
    }

    private fun loadInitialNote() {
        ensureBackgroundThread {
            if (isPendingSession) {
                val pendingText = MarkdownNoteHelper.readPendingMarkdown(this)
                runOnUiThread {
                    lastLoadedContent = pendingText
                    binding.markdownEditText.setText(pendingText)
                    binding.markdownEditText.setSelection(pendingText.length)
                    buildFormatChips(hasTranscript = false)
                }
                return@ensureBackgroundThread
            }

            val existingMd = MarkdownNoteHelper.readMarkdown(this, recordingPath, recordingTitle)
            val transcript = TranscriptFileHelper.readTranscript(this, recordingPath, recordingTitle).orEmpty().trim()
            cachedTranscript = transcript

            val initialText = when {
                existingMd != null -> existingMd
                else -> {
                    val plainNote = RecordingMemoryHelper.loadMemory(this, recordingPath, recordingTitle).note
                    when {
                        plainNote.isNotBlank() && transcript.isNotBlank() ->
                            MarkdownNoteHelper.mergeTranscriptionSection(plainNote, transcript)
                        transcript.isNotBlank() ->
                            MarkdownNoteHelper.mergeTranscriptionSection("", transcript)
                        else -> plainNote
                    }
                }
            }

            runOnUiThread {
                lastLoadedContent = existingMd ?: ""
                binding.markdownEditText.setText(initialText)
                binding.markdownEditText.setSelection(initialText.length)
                buildFormatChips(hasTranscript = transcript.isNotBlank())
                updatePreviewState()
            }
        }
    }

    private fun buildFormatChips(hasTranscript: Boolean) {
        val container = binding.markdownFormatContainer
        container.removeAllViews()

        val density = resources.displayMetrics.density
        val primaryColor = getProperPrimaryColor()
        val textColor = getProperTextColor()
        val bgColor = getProperBackgroundColor()
        val chipBg = ColorUtils.blendARGB(bgColor, primaryColor, 0.14f)

        fun addChip(label: String, onClick: () -> Unit) {
            val tv = TextView(this).apply {
                text = label
                textSize = 12.5f
                isSingleLine = true
                gravity = Gravity.CENTER
                minHeight = (36 * density).toInt()
                setPadding((12 * density).toInt(), (6 * density).toInt(), (12 * density).toInt(), (6 * density).toInt())
                setTextColor(textColor)
                background = GradientDrawable().apply {
                    cornerRadius = 16f * density
                    setColor(chipBg)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = (8 * density).toInt()
                }
                setOnClickListener {
                    if (isPreviewMode) {
                        isPreviewMode = false
                        updatePreviewState()
                    }
                    onClick()
                }
            }
            container.addView(tv)
        }

        addChip("H1") { insertLinePrefix("# ") }
        addChip("H2") { insertLinePrefix("## ") }
        addChip("B") { wrapSelection("**", "**") }
        addChip("I") { wrapSelection("*", "*") }
        addChip("• Lista") { insertLinePrefix("- ") }
        addChip("☑ Tarea") { insertLinePrefix("- [ ] ") }
        addChip("> Cita") { insertLinePrefix("> ") }
        addChip("`Código`") { wrapSelection("`", "`") }

        if (hasTranscript && !isPendingSession) {
            addChip("+ ${getString(R.string.markdown_insert_transcript)}") {
                val cur = binding.markdownEditText.text?.toString().orEmpty()
                val merged = MarkdownNoteHelper.mergeTranscriptionSection(cur, cachedTranscript)
                binding.markdownEditText.setText(merged)
                binding.markdownEditText.setSelection(merged.length)
            }
        }
    }

    private fun insertLinePrefix(prefix: String) {
        val editable = binding.markdownEditText.text ?: return
        val start = binding.markdownEditText.selectionStart.coerceAtLeast(0)
        val textBefore = editable.substring(0, start)
        val lineStart = (textBefore.lastIndexOf('\n') + 1).coerceAtLeast(0)
        editable.insert(lineStart, prefix)
        binding.markdownEditText.setSelection((start + prefix.length).coerceAtMost(editable.length))
    }

    private fun wrapSelection(left: String, right: String) {
        val editable = binding.markdownEditText.text ?: return
        val start = binding.markdownEditText.selectionStart.coerceAtLeast(0)
        val end = binding.markdownEditText.selectionEnd.coerceAtLeast(start)
        if (start == end) {
            editable.insert(start, "$left$right")
            binding.markdownEditText.setSelection((start + left.length).coerceAtMost(editable.length))
        } else {
            val selected = editable.substring(start, end)
            editable.replace(start, end, "$left$selected$right")
            binding.markdownEditText.setSelection((end + left.length + right.length).coerceAtMost(editable.length))
        }
    }

    private fun updatePreviewState() {
        binding.markdownFormatBar.beVisibleIf(!isPreviewMode)
        binding.markdownFormatDivider.beVisibleIf(!isPreviewMode)
        if (isPreviewMode) {
            hideKeyboard()
            val raw = binding.markdownEditText.text?.toString().orEmpty()
            binding.markdownPreviewTv.text = MarkdownNoteHelper.renderMarkdownToSpannable(
                markdown = raw,
                primaryColor = getProperPrimaryColor(),
                textColor = getProperTextColor()
            )
            binding.markdownEditText.beGone()
            binding.markdownPreviewTv.beVisible()
            binding.markdownPreviewToggleBtn.text = "Editar"
        } else {
            binding.markdownPreviewTv.beGone()
            binding.markdownEditText.beVisible()
            binding.markdownPreviewToggleBtn.text = "Vista"
        }
    }

    private fun saveMarkdownInternal(showToast: Boolean) {
        val content = binding.markdownEditText.text?.toString().orEmpty()
        lastLoadedContent = content
        ensureBackgroundThread {
            val ok = if (isPendingSession) {
                MarkdownNoteHelper.writePendingMarkdown(this, content)
            } else {
                MarkdownNoteHelper.writeMarkdown(
                    context = this,
                    audioPath = recordingPath,
                    audioTitle = recordingTitle,
                    markdown = content,
                    updateNoteIndex = true
                )
            }
            if (ok) {
                val eventPath = if (isPendingSession) "" else recordingPath
                EventBus.getDefault().post(Events.RecordingMemoryUpdated(eventPath))
            }
            if (showToast) {
                runOnUiThread {
                    if (ok) {
                        toast(R.string.markdown_saved)
                    } else {
                        toast(org.fossify.commons.R.string.unknown_error_occurred)
                    }
                }
            }
        }
    }

    private fun applyColors() {
        val bg = getProperBackgroundColor()
        val textColor = getProperTextColor()
        val primary = getProperPrimaryColor()

        binding.markdownEditorRoot.setBackgroundColor(bg)
        binding.markdownToolbar.setBackgroundColor(bg)
        binding.markdownTitleTv.setTextColor(textColor)
        binding.markdownSubtitleTv.setTextColor(textColor)
        binding.markdownEditText.setTextColor(textColor)
        binding.markdownEditText.setHintTextColor(ColorUtils.setAlphaComponent(textColor, 125))
        binding.markdownPreviewTv.setTextColor(textColor)

        binding.markdownBackBtn.applyColorFilter(textColor)
        binding.markdownCopyBtn.applyColorFilter(textColor)
        binding.markdownShareBtn.applyColorFilter(textColor)
        binding.markdownSaveBtn.applyColorFilter(primary)

        binding.markdownPreviewToggleBtn.setTextColor(primary)
        binding.markdownPreviewToggleBtn.backgroundTintList =
            ColorStateList.valueOf(ColorUtils.setAlphaComponent(primary, 28))

        val divColor = ColorUtils.setAlphaComponent(textColor, 34)
        binding.markdownTopDivider.setBackgroundColor(divColor)
        binding.markdownFormatDivider.setBackgroundColor(divColor)
    }
}
