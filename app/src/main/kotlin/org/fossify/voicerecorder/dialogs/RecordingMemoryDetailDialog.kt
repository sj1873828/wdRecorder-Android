package org.fossify.voicerecorder.dialogs

import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.graphics.ColorUtils
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.dialogs.ConfirmationDialog
import org.fossify.commons.extensions.applyColorFilter
import org.fossify.commons.extensions.beVisibleIf
import org.fossify.commons.extensions.formatSize
import org.fossify.commons.extensions.getAlertDialogBuilder
import org.fossify.commons.extensions.getFormattedDuration
import org.fossify.commons.extensions.getProperBackgroundColor
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.setupDialogStuff
import org.fossify.commons.extensions.sharePathsIntent
import org.fossify.commons.extensions.toast
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.voicerecorder.BuildConfig
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.activities.MarkdownEditorActivity
import org.fossify.voicerecorder.activities.TranscriptionActivity
import org.fossify.voicerecorder.databinding.DialogRecordingMemoryBinding
import org.fossify.voicerecorder.helpers.LocationLookupHelper
import org.fossify.voicerecorder.helpers.RecordingAttachment
import org.fossify.voicerecorder.helpers.RecordingFolderHelper
import org.fossify.voicerecorder.helpers.RecordingMemory
import org.fossify.voicerecorder.helpers.RecordingMemoryHelper
import org.fossify.voicerecorder.helpers.TranscriptFileHelper
import org.fossify.voicerecorder.interfaces.MemoryHostActivity
import org.fossify.voicerecorder.models.Events
import org.fossify.voicerecorder.models.Recording
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import java.util.Locale

class RecordingMemoryDetailDialog(
    private val activity: BaseSimpleActivity,
    private var recording: Recording,
    private val onMemoryChanged: () -> Unit,
    private val onRequestDelete: (Recording) -> Unit
) {
    private val binding = DialogRecordingMemoryBinding.inflate(activity.layoutInflater)
    private var dialog: AlertDialog? = null
    private var currentMemory: RecordingMemory? = null

    init {
        styleStaticChrome()
        setupClickListeners()
        reloadMemory()

        EventBus.getDefault().register(this)
        activity.getAlertDialogBuilder()
            .setCancelable(true)
            .apply {
                activity.setupDialogStuff(
                    view = binding.root,
                    dialog = this,
                    cancelOnTouchOutside = true
                ) { alertDialog ->
                    dialog = alertDialog
                    alertDialog.setOnDismissListener {
                        if (EventBus.getDefault().isRegistered(this@RecordingMemoryDetailDialog)) {
                            EventBus.getDefault().unregister(this@RecordingMemoryDetailDialog)
                        }
                    }
                }
            }
    }

    @Suppress("unused")
    @Subscribe(threadMode = ThreadMode.MAIN)
    fun onMemoryUpdated(event: Events.RecordingMemoryUpdated) {
        if (event.recordingPath == recording.path) {
            reloadMemory()
            onMemoryChanged()
        }
    }

    private fun styleStaticChrome() {
        val textColor = activity.getProperTextColor()
        val primaryColor = activity.getProperPrimaryColor()

        binding.memoryMicIcon.applyColorFilter(primaryColor)
        binding.memoryTitle.setTextColor(textColor)
        binding.memoryDuration.setTextColor(textColor)
        binding.memoryLocationIcon.applyColorFilter(textColor)
        binding.memoryLocationText.setTextColor(textColor)
        binding.memoryTagsText.setTextColor(primaryColor)
        binding.memoryNoteHeader.setTextColor(textColor)
        binding.memoryNoteText.setTextColor(textColor)
        binding.memoryTranscriptIcon.applyColorFilter(primaryColor)
        binding.memoryTranscriptLabel.setTextColor(primaryColor)
        binding.memoryPhotosHeader.setTextColor(textColor)
        binding.memoryFilesHeader.setTextColor(textColor)

        binding.memoryMapCard.strokeColor = ColorUtils.setAlphaComponent(textColor, 48)
        binding.memoryMapRefreshBtn.applyColorFilter(textColor)
        binding.memoryMapClearBtn.applyColorFilter(textColor)
        binding.memoryMapCoordsPill.setTextColor(textColor)

        binding.memoryBottomDivider.setBackgroundColor(textColor)
        binding.memoryBottomSep1.setBackgroundColor(textColor)
        binding.memoryBottomSep2.setBackgroundColor(textColor)

        binding.memoryActionRenameLabel.setText(org.fossify.commons.R.string.rename)
        binding.memoryActionShareLabel.setText(org.fossify.commons.R.string.share)
        binding.memoryActionDeleteLabel.setText(org.fossify.commons.R.string.delete)

        listOf(
            binding.memoryActionRenameIcon to binding.memoryActionRenameLabel,
            binding.memoryActionShareIcon to binding.memoryActionShareLabel,
            binding.memoryActionDeleteIcon to binding.memoryActionDeleteLabel
        ).forEach { (icon, label) ->
            icon.applyColorFilter(primaryColor)
            label.setTextColor(primaryColor)
        }
    }

    private fun setupClickListeners() {
        val host = activity as? MemoryHostActivity

        binding.memoryBtnGps.setOnClickListener {
            captureGps(host)
        }
        binding.memoryMapRefreshBtn.setOnClickListener {
            captureGps(host)
        }
        binding.memoryMapClearBtn.setOnClickListener {
            ensureBackgroundThread {
                RecordingMemoryHelper.clearLocation(activity, recording)
                activity.runOnUiThread {
                    reloadMemory()
                    onMemoryChanged()
                }
            }
        }
        binding.memoryLocationRow.setOnClickListener {
            val loc = currentMemory?.location
            if (loc != null) {
                openLocationInMaps(loc.latitude, loc.longitude, loc.address)
            } else {
                captureGps(host)
            }
        }
        binding.memoryMapCard.setOnClickListener {
            val loc = currentMemory?.location ?: return@setOnClickListener
            openLocationInMaps(loc.latitude, loc.longitude, loc.address)
        }

        binding.memoryBtnCamera.setOnClickListener {
            host?.requestTakePhoto { capturedFile ->
                if (capturedFile == null) return@requestTakePhoto
                ensureBackgroundThread {
                    val res = RecordingMemoryHelper.attachLocalImageFile(activity, recording, capturedFile)
                    activity.runOnUiThread {
                        res.onSuccess {
                            activity.toast(R.string.memory_photo_attached)
                            reloadMemory()
                            onMemoryChanged()
                        }.onFailure { err ->
                            activity.toast(activity.getString(R.string.memory_attach_failed, err.localizedMessage ?: "Error"))
                        }
                    }
                }
            }
        }

        binding.memoryBtnImage.setOnClickListener {
            host?.requestPickImages(allowMultiple = true) { uris ->
                if (uris.isEmpty()) return@requestPickImages
                ensureBackgroundThread {
                    var okCount = 0
                    for (uri in uris) {
                        if (RecordingMemoryHelper.attachUri(activity, recording, uri, forceImage = true).isSuccess) {
                            okCount++
                        }
                    }
                    activity.runOnUiThread {
                        if (okCount > 0) {
                            activity.toast(activity.getString(R.string.memory_files_attached, okCount))
                        }
                        reloadMemory()
                        onMemoryChanged()
                    }
                }
            }
        }

        binding.memoryBtnFile.setOnClickListener {
            host?.requestPickFiles { uris ->
                if (uris.isEmpty()) return@requestPickFiles
                ensureBackgroundThread {
                    var okCount = 0
                    for (uri in uris) {
                        if (RecordingMemoryHelper.attachUri(activity, recording, uri, forceImage = false).isSuccess) {
                            okCount++
                        }
                    }
                    activity.runOnUiThread {
                        if (okCount > 0) {
                            activity.toast(activity.getString(R.string.memory_files_attached, okCount))
                        }
                        reloadMemory()
                        onMemoryChanged()
                    }
                }
            }
        }

        binding.memoryBtnTag.setOnClickListener {
            AddTagDialog(activity, recording) {
                reloadMemory()
                onMemoryChanged()
            }
        }
        binding.memoryTagsText.setOnClickListener {
            AddTagDialog(activity, recording) {
                reloadMemory()
                onMemoryChanged()
            }
        }
        binding.memoryBtnNote.setOnClickListener {
            MarkdownEditorActivity.start(activity, recording)
        }
        binding.memoryNoteRow.setOnClickListener {
            MarkdownEditorActivity.start(activity, recording)
        }

        binding.memoryTranscriptRow.setOnClickListener {
            dialog?.dismiss()
            TranscriptionActivity.start(activity, recording)
        }

        binding.memoryActionRename.setOnClickListener {
            RenameRecordingDialog(activity, recording) {
                dialog?.dismiss()
                onMemoryChanged()
            }
        }

        binding.memoryActionShare.setOnClickListener {
            activity.sharePathsIntent(listOf(recording.path), BuildConfig.APPLICATION_ID)
        }

        binding.memoryActionDelete.setOnClickListener {
            dialog?.dismiss()
            onRequestDelete(recording)
        }
    }

    private fun captureGps(host: MemoryHostActivity?) {
        if (host == null) return
        activity.toast(R.string.memory_capturing_gps)
        host.requestCaptureGps { gps ->
            if (gps == null) {
                activity.toast(R.string.memory_gps_failed)
                return@requestCaptureGps
            }
            ensureBackgroundThread {
                RecordingMemoryHelper.saveLocation(
                    activity,
                    recording,
                    gps.latitude,
                    gps.longitude,
                    gps.address
                )
                activity.runOnUiThread {
                    activity.toast(activity.getString(R.string.memory_gps_saved, gps.address))
                    reloadMemory()
                    onMemoryChanged()
                }
            }
        }
    }

    private fun reloadMemory() {
        ensureBackgroundThread {
            val memory = RecordingMemoryHelper.loadMemory(activity, recording)
            val hasTranscript = !memory.transcriptFile.isNullOrBlank() ||
                TranscriptFileHelper.hasTranscript(activity, recording)
            val relFolder = RecordingFolderHelper.getRelativeFolderForRecording(activity, recording.path)
            val folderTag = relFolder.substringAfterLast('/').takeIf { relFolder.isNotBlank() }

            activity.runOnUiThread {
                currentMemory = memory
                bindMemory(memory, hasTranscript, folderTag)
            }
        }
    }

    private fun bindMemory(
        memory: RecordingMemory,
        hasTranscript: Boolean,
        folderTag: String?
    ) {
        binding.memoryTitle.text = recording.title.substringBeforeLast('.')
        binding.memoryDuration.text = recording.duration.getFormattedDuration(forceShowHours = true)

        val loc = memory.location
        if (loc != null) {
            binding.memoryLocationText.text = loc.address
            binding.memoryMapCard.visibility = View.VISIBLE
            binding.memoryMapCoordsPill.text = String.format(Locale.US, "%.4f, %.4f", loc.latitude, loc.longitude)
            binding.memoryBtnGps.text = activity.getString(R.string.memory_update_gps)
            loadMapTile(loc.latitude, loc.longitude)
        } else {
            binding.memoryLocationText.text = activity.getString(R.string.memory_no_gps)
            binding.memoryMapCard.visibility = View.GONE
            binding.memoryBtnGps.text = activity.getString(R.string.memory_save_gps)
        }

        val combinedTags = buildList {
            if (!folderTag.isNullOrBlank()) add(folderTag)
            memory.tags.forEach { if (!contains(it)) add(it) }
        }
        binding.memoryTagsText.beVisibleIf(combinedTags.isNotEmpty())
        binding.memoryTagsText.text = combinedTags.joinToString(" ") { "#$it" }

        binding.memoryNoteRow.beVisibleIf(memory.note.isNotBlank())
        binding.memoryNoteText.text = memory.note

        binding.memoryTranscriptRow.beVisibleIf(hasTranscript)

        val images = memory.images
        binding.memoryPhotosHeader.beVisibleIf(images.isNotEmpty())
        binding.memoryPhotosScroll.beVisibleIf(images.isNotEmpty())
        renderPhotos(images)

        val files = memory.otherFiles
        binding.memoryFilesHeader.beVisibleIf(files.isNotEmpty())
        binding.memoryFilesContainer.beVisibleIf(files.isNotEmpty())
        renderFiles(files)
    }

    private fun loadMapTile(lat: Double, lon: Double) {
        binding.memoryMapTile.setImageDrawable(null)
        ensureBackgroundThread {
            val tileInfo = LocationLookupHelper.loadOsmCenterTileBitmap(activity, lat, lon, zoom = 15)
            activity.runOnUiThread {
                if (tileInfo.bitmap != null) {
                    binding.memoryMapTile.setImageBitmap(tileInfo.bitmap)
                } else {
                    binding.memoryMapTile.setBackgroundColor(
                        ColorUtils.blendARGB(activity.getProperBackgroundColor(), activity.getProperPrimaryColor(), 0.14f)
                    )
                }
                binding.memoryMapFrame.post {
                    val w = binding.memoryMapFrame.width
                    val h = binding.memoryMapFrame.height
                    if (w > 0 && h > 0) {
                        val pin = binding.memoryMapPin
                        val tx = (w * tileInfo.fracX - pin.width / 2f).coerceIn(0f, (w - pin.width).toFloat())
                        val ty = (h * tileInfo.fracY - pin.height).coerceIn(0f, (h - pin.height).toFloat())
                        pin.translationX = tx
                        pin.translationY = ty
                    }
                }
            }
        }
    }

    private fun renderPhotos(images: List<RecordingAttachment>) {
        val density = activity.resources.displayMetrics.density
        val sizePx = (96 * density).toInt()
        val gap = (8 * density).toInt()
        val textColor = activity.getProperTextColor()

        binding.memoryPhotosContainer.removeAllViews()
        for (att in images) {
            val frame = FrameLayout(activity).apply {
                layoutParams = LinearLayout.LayoutParams(sizePx, sizePx).apply {
                    marginEnd = gap
                }
                background = GradientDrawable().apply {
                    cornerRadius = 8f * density
                    setColor(ColorUtils.setAlphaComponent(textColor, 24))
                }
                clipToOutline = true
            }

            val iv = ImageView(activity).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                scaleType = ImageView.ScaleType.CENTER_CROP
                contentDescription = att.displayName
                setOnClickListener {
                    openFullScreenImage(att)
                }
            }
            frame.addView(iv)

            ensureBackgroundThread {
                val bmp = RecordingMemoryHelper.loadAttachmentThumbnail(activity, recording, att, maxDim = 420)
                if (bmp != null) {
                    activity.runOnUiThread {
                        iv.setImageBitmap(bmp)
                    }
                }
            }

            val removeBtn = ImageButton(activity).apply {
                val btnSize = (40 * density).toInt()
                layoutParams = FrameLayout.LayoutParams(btnSize, btnSize, Gravity.TOP or Gravity.END)
                setImageResource(org.fossify.commons.R.drawable.ic_cross_vector)
                setColorFilter(Color.WHITE)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(ColorUtils.setAlphaComponent(Color.BLACK, 150))
                }
                val p = (11 * density).toInt()
                setPadding(p, p, p, p)
                contentDescription = activity.getString(org.fossify.commons.R.string.delete)
                setOnClickListener { confirmRemoveAttachment(att) }
            }
            frame.addView(removeBtn)
            binding.memoryPhotosContainer.addView(frame)
        }
    }

    private fun renderFiles(files: List<RecordingAttachment>) {
        val density = activity.resources.displayMetrics.density
        val textColor = activity.getProperTextColor()
        val primaryColor = activity.getProperPrimaryColor()

        binding.memoryFilesContainer.removeAllViews()
        for (att in files) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = (48 * density).toInt()
                setPadding((18 * density).toInt(), (4 * density).toInt(), (8 * density).toInt(), (4 * density).toInt())
                setOnClickListener { openAttachment(att) }
            }

            val icon = ImageView(activity).apply {
                val sz = (22 * density).toInt()
                layoutParams = LinearLayout.LayoutParams(sz, sz).apply {
                    marginEnd = (12 * density).toInt()
                }
                setImageResource(R.drawable.ic_attach_file_vector)
                applyColorFilter(primaryColor)
                contentDescription = null
            }
            row.addView(icon)

            val infoCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            infoCol.addView(TextView(activity).apply {
                text = att.displayName
                setTextColor(textColor)
                textSize = 14f
                maxLines = 1
            })
            if (att.size > 0L) {
                infoCol.addView(TextView(activity).apply {
                    text = att.size.toInt().formatSize()
                    setTextColor(ColorUtils.setAlphaComponent(textColor, 175))
                    textSize = 12f
                })
            }
            row.addView(infoCol)

            val removeBtn = ImageButton(activity).apply {
                val sz = (48 * density).toInt()
                layoutParams = LinearLayout.LayoutParams(sz, sz)
                setImageResource(R.drawable.ic_remove_circle_vector)
                applyColorFilter(ColorUtils.setAlphaComponent(textColor, 180))
                setBackgroundResource(android.R.color.transparent)
                contentDescription = activity.getString(org.fossify.commons.R.string.delete)
                setOnClickListener { confirmRemoveAttachment(att) }
            }
            row.addView(removeBtn)
            binding.memoryFilesContainer.addView(row)
        }
    }

    private fun openFullScreenImage(att: RecordingAttachment) {
        val viewer = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val root = FrameLayout(activity).apply {
            setBackgroundColor(Color.BLACK)
        }
        val fullImage = ImageView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = att.displayName
            setOnClickListener { viewer.dismiss() }
        }
        root.addView(fullImage)
        viewer.setContentView(root)
        viewer.show()

        ensureBackgroundThread {
            val bmp = RecordingMemoryHelper.loadAttachmentThumbnail(activity, recording, att, maxDim = 2048)
            if (bmp != null) {
                activity.runOnUiThread { fullImage.setImageBitmap(bmp) }
            }
        }
    }

    private fun openAttachment(att: RecordingAttachment) {
        ensureBackgroundThread {
            val uri = RecordingMemoryHelper.getAttachmentOpenUri(activity, recording, att)
            activity.runOnUiThread {
                if (uri == null) {
                    activity.toast(org.fossify.commons.R.string.unknown_error_occurred)
                    return@runOnUiThread
                }
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, att.mimeType.ifBlank { "*/*" })
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                try {
                    activity.startActivity(Intent.createChooser(intent, att.displayName))
                } catch (_: Exception) {
                    activity.toast(org.fossify.commons.R.string.no_app_found)
                }
            }
        }
    }

    private fun confirmRemoveAttachment(att: RecordingAttachment) {
        ConfirmationDialog(
            activity = activity,
            message = activity.getString(R.string.memory_remove_attachment_confirm, att.displayName),
            positive = org.fossify.commons.R.string.yes,
            negative = org.fossify.commons.R.string.no
        ) {
            ensureBackgroundThread {
                RecordingMemoryHelper.removeAttachment(activity, recording, att)
                activity.runOnUiThread {
                    reloadMemory()
                    onMemoryChanged()
                }
            }
        }
    }

    private fun openLocationInMaps(lat: Double, lon: Double, label: String) {
        val encodedLabel = Uri.encode(label)
        val geoUri = Uri.parse("geo:$lat,$lon?q=$lat,$lon($encodedLabel)")
        val intent = Intent(Intent.ACTION_VIEW, geoUri)
        try {
            activity.startActivity(intent)
        } catch (_: Exception) {
            val webUri = Uri.parse("https://www.openstreetmap.org/?mlat=$lat&mlon=$lon#map=16/$lat/$lon")
            try {
                activity.startActivity(Intent(Intent.ACTION_VIEW, webUri))
            } catch (_: Exception) {
                activity.toast(org.fossify.commons.R.string.no_app_found)
            }
        }
    }
}
