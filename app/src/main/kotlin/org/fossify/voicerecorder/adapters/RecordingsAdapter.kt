package org.fossify.voicerecorder.adapters

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import android.widget.PopupMenu
import androidx.core.graphics.ColorUtils
import com.qtalk.recyclerviewfastscroller.RecyclerViewFastScroller
import org.fossify.commons.adapters.MyRecyclerViewAdapter
import org.fossify.commons.dialogs.ConfirmationDialog
import org.fossify.commons.extensions.applyColorFilter
import org.fossify.commons.extensions.beVisibleIf
import org.fossify.commons.extensions.formatDate
import org.fossify.commons.extensions.formatSize
import org.fossify.commons.extensions.getAlertDialogBuilder
import org.fossify.commons.extensions.getFormattedDuration
import org.fossify.commons.extensions.getMimeType
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.openPathIntent
import org.fossify.commons.extensions.setupDialogStuff
import org.fossify.commons.extensions.setupViewBackground
import org.fossify.commons.extensions.sharePathsIntent
import org.fossify.commons.extensions.toast
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.commons.views.MyRecyclerView
import org.fossify.voicerecorder.BuildConfig
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.activities.AudioEditorActivity
import org.fossify.voicerecorder.activities.SimpleActivity
import org.fossify.voicerecorder.activities.TranscriptionActivity
import org.fossify.voicerecorder.databinding.ItemRecordingBinding
import org.fossify.voicerecorder.databinding.ItemRecordingFolderBinding
import android.graphics.Color
import org.fossify.commons.extensions.getProperBackgroundColor
import org.fossify.voicerecorder.databinding.ItemTimelineMonthBinding
import org.fossify.voicerecorder.databinding.ItemTimelineRecordingBinding
import org.fossify.voicerecorder.dialogs.AddTagDialog
import org.fossify.voicerecorder.dialogs.CreateFolderDialog
import org.fossify.voicerecorder.dialogs.DeleteConfirmationDialog
import org.fossify.voicerecorder.dialogs.MoveToFolderDialog
import org.fossify.voicerecorder.dialogs.ProgramMusicMixDialog
import org.fossify.voicerecorder.dialogs.RecordingMemoryDetailDialog
import org.fossify.voicerecorder.dialogs.RenameRecordingDialog
import org.fossify.voicerecorder.dialogs.TranscriptionDialog
import org.fossify.voicerecorder.extensions.config
import org.fossify.voicerecorder.extensions.deleteRecordings
import org.fossify.voicerecorder.extensions.trashRecordings
import org.fossify.voicerecorder.helpers.AudioEditEngine
import org.fossify.voicerecorder.helpers.AudioLoudnessEngine
import org.fossify.voicerecorder.helpers.DiagnosticLogger
import org.fossify.voicerecorder.helpers.RecordingFolderHelper
import org.fossify.voicerecorder.helpers.RecordingMemory
import org.fossify.voicerecorder.helpers.RecordingMemoryHelper
import org.fossify.voicerecorder.helpers.TranscriptFileHelper
import org.fossify.voicerecorder.helpers.WebDavSyncHelper
import org.fossify.voicerecorder.interfaces.MemoryHostActivity
import org.fossify.voicerecorder.interfaces.RefreshRecordingsListener
import org.fossify.voicerecorder.models.Events
import org.fossify.voicerecorder.models.Recording
import org.fossify.voicerecorder.models.RecordingFolder
import org.fossify.voicerecorder.services.RecorderService
import org.greenrobot.eventbus.EventBus
import kotlin.math.min

sealed class PlayerListItem {
    abstract val sortTitle: String

    data class FolderItem(val folder: RecordingFolder) : PlayerListItem() {
        override val sortTitle: String get() = folder.name
    }

    data class RecordingItem(val recording: Recording) : PlayerListItem() {
        override val sortTitle: String get() = recording.title
    }

    data class TimelineMonthItem(
        val monthLabel: String,
        override val sortTitle: String
    ) : PlayerListItem()

    data class TimelineRecordingItem(
        val recording: Recording,
        val dateLabel: String,
        val folderTag: String?
    ) : PlayerListItem() {
        override val sortTitle: String get() = recording.title
    }
}

private fun PlayerListItem.asRecording(): Recording? = when (this) {
    is PlayerListItem.RecordingItem -> recording
    is PlayerListItem.TimelineRecordingItem -> recording
    else -> null
}

class RecordingsAdapter(
    activity: SimpleActivity,
    var items: ArrayList<PlayerListItem>,
    private val refreshListener: RefreshRecordingsListener,
    recyclerView: MyRecyclerView,
    private val onFolderClick: (RecordingFolder) -> Unit,
    private val onTagClick: ((Recording, List<String>) -> Unit)? = null,
    itemClick: (Any) -> Unit
) : MyRecyclerViewAdapter(activity, recyclerView, itemClick),
    RecyclerViewFastScroller.OnPopupTextUpdate {

    companion object {
        private const val VIEW_TYPE_FOLDER = 0
        private const val VIEW_TYPE_RECORDING = 1
        private const val VIEW_TYPE_TIMELINE_MONTH = 2
        private const val VIEW_TYPE_TIMELINE_RECORDING = 3
    }

    var currRecordingId = 0
    private var transcribedPaths: Set<String> = emptySet()
    private var memoryByPath: Map<String, RecordingMemory> = emptyMap()
    private var hasWallpaperBackdrop = false

    val recordings: List<Recording>
        get() = items.mapNotNull { it.asRecording() }

    init {
        setupDragListener(true)
    }

    override fun getActionMenuId() = R.menu.cab_recordings

    override fun prepareActionMode(menu: Menu) {
        menu.apply {
            findItem(R.id.cab_rename).isVisible = isOneItemSelected()
            findItem(R.id.cab_open_with).isVisible = isOneItemSelected()
            findItem(R.id.cab_upload_webdav).isVisible = activity.config.isWebDavConfigured()
            findItem(R.id.cab_move_to_folder).isVisible = true
        }
    }

    override fun actionItemPressed(id: Int) {
        if (selectedKeys.isEmpty()) {
            return
        }

        when (id) {
            R.id.cab_rename -> renameRecording()
            R.id.cab_share -> shareRecordings()
            R.id.cab_delete -> askConfirmDelete()
            R.id.cab_move_to_folder -> moveSelectedRecordingsToFolder()
            R.id.cab_select_all -> selectAll()
            R.id.cab_open_with -> openRecordingWith()
            R.id.cab_upload_webdav -> uploadSelectedToWebDav()
        }
    }

    override fun getSelectableItemCount() = items.count { it.asRecording() != null }

    override fun getIsItemSelectable(position: Int): Boolean {
        return items.getOrNull(position)?.asRecording() != null
    }

    override fun getItemSelectionKey(position: Int): Int? {
        return items.getOrNull(position)?.asRecording()?.id
    }

    override fun getItemKeyPosition(key: Int): Int {
        return items.indexOfFirst { it.asRecording()?.id == key }
    }

    override fun getItemViewType(position: Int): Int {
        return when (items.getOrNull(position)) {
            is PlayerListItem.FolderItem -> VIEW_TYPE_FOLDER
            is PlayerListItem.TimelineMonthItem -> VIEW_TYPE_TIMELINE_MONTH
            is PlayerListItem.TimelineRecordingItem -> VIEW_TYPE_TIMELINE_RECORDING
            else -> VIEW_TYPE_RECORDING
        }
    }

    override fun onActionModeCreated() {}

    override fun onActionModeDestroyed() {}

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = when (viewType) {
            VIEW_TYPE_FOLDER -> ItemRecordingFolderBinding.inflate(layoutInflater, parent, false).root
            VIEW_TYPE_TIMELINE_MONTH -> ItemTimelineMonthBinding.inflate(layoutInflater, parent, false).root
            VIEW_TYPE_TIMELINE_RECORDING -> ItemTimelineRecordingBinding.inflate(layoutInflater, parent, false).root
            else -> ItemRecordingBinding.inflate(layoutInflater, parent, false).root
        }
        return createViewHolder(view = view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        when (val item = items[position]) {
            is PlayerListItem.FolderItem -> {
                holder.bindView(
                    any = item.folder,
                    allowSingleClick = true,
                    allowLongClick = false
                ) { itemView, _ ->
                    setupFolderView(itemView, item.folder)
                }
            }

            is PlayerListItem.RecordingItem -> {
                holder.bindView(
                    any = item.recording,
                    allowSingleClick = true,
                    allowLongClick = true
                ) { itemView, _ ->
                    setupView(itemView, item.recording)
                }
            }

            is PlayerListItem.TimelineMonthItem -> {
                holder.bindView(
                    any = item,
                    allowSingleClick = false,
                    allowLongClick = false
                ) { itemView, _ ->
                    setupTimelineMonthView(itemView, item)
                }
            }

            is PlayerListItem.TimelineRecordingItem -> {
                holder.bindView(
                    any = item.recording,
                    allowSingleClick = true,
                    allowLongClick = true
                ) { itemView, _ ->
                    setupTimelineRecordingView(itemView, item)
                }
            }
        }

        bindViewHolder(holder)
    }

    override fun getItemCount() = items.size

    private fun getItemWithKey(key: Int): Recording? {
        return items.firstNotNullOfOrNull {
            it.asRecording()?.takeIf { rec -> rec.id == key }
        }
    }

    @SuppressLint("NotifyDataSetChanged")
    fun updateItems(newItems: ArrayList<PlayerListItem>) {
        if (newItems != items) {
            items = newItems
            notifyDataSetChanged()
            finishActMode()
        }
    }

    @SuppressLint("NotifyDataSetChanged")
    fun updateTranscribedPaths(paths: Set<String>) {
        if (transcribedPaths != paths) {
            transcribedPaths = paths
            notifyDataSetChanged()
        }
    }

    @SuppressLint("NotifyDataSetChanged")
    fun updateMemoryMap(map: Map<String, RecordingMemory>) {
        if (memoryByPath != map) {
            memoryByPath = map
            notifyDataSetChanged()
        }
    }

    @SuppressLint("NotifyDataSetChanged")
    fun updateHasWallpaperBackdrop(enabled: Boolean) {
        if (hasWallpaperBackdrop != enabled) {
            hasWallpaperBackdrop = enabled
            notifyDataSetChanged()
        }
    }

    private fun moveSelectedRecordingsToFolder() {
        val selected = getSelectedItems()
        if (selected.isEmpty()) return
        MoveToFolderDialog(activity, selected) {
            finishActMode()
            refreshListener.refreshRecordings()
        }
    }

    private fun renameRecording() {
        val recording = getItemWithKey(selectedKeys.first()) ?: return
        RenameRecordingDialog(activity, recording) {
            finishActMode()
            refreshListener.refreshRecordings()
        }
    }

    private fun openRecordingWith() {
        val recording = getItemWithKey(selectedKeys.first()) ?: return
        val path = recording.path
        activity.openPathIntent(
            path = path,
            forceChooser = true,
            applicationId = BuildConfig.APPLICATION_ID,
            forceMimeType = "audio/*"
        )
    }

    private fun shareRecordings() {
        val selectedItems = getSelectedItems()
        val paths = selectedItems.map { it.path }
        activity.sharePathsIntent(paths, BuildConfig.APPLICATION_ID)
    }

    private fun uploadSelectedToWebDav() {
        val selectedItems = getSelectedItems()
        if (selectedItems.isEmpty()) return
        activity.toast(R.string.webdav_uploading)
        finishActMode()
        WebDavSyncHelper.uploadExistingRecordingsAsync(activity, selectedItems) { uploaded, error ->
            if (uploaded > 0 && error == null) {
                val label = if (uploaded == 1) selectedItems.first().title else "$uploaded"
                activity.toast(activity.getString(R.string.webdav_upload_success, label))
            } else if (error != null) {
                activity.toast(activity.getString(R.string.webdav_upload_failed, error))
            }
        }
    }

    private fun askConfirmDelete() {
        val itemsCnt = selectedKeys.size
        val firstItem = getSelectedItems().firstOrNull() ?: return
        val itemsLabel = if (itemsCnt == 1) {
            "\"${firstItem.title}\""
        } else {
            resources.getQuantityString(R.plurals.delete_recordings, itemsCnt, itemsCnt)
        }

        val baseString = if (activity.config.useRecycleBin) {
            org.fossify.commons.R.string.move_to_recycle_bin_confirmation
        } else {
            R.string.delete_recordings_confirmation
        }
        val question = String.format(resources.getString(baseString), itemsLabel)

        DeleteConfirmationDialog(
            activity = activity,
            message = question,
            showSkipRecycleBinOption = activity.config.useRecycleBin
        ) { skipRecycleBin ->
            ensureBackgroundThread {
                val toRecycleBin = !skipRecycleBin && activity.config.useRecycleBin
                if (toRecycleBin) {
                    trashRecordings()
                } else {
                    deleteRecordings()
                }
            }
        }
    }

    private fun deleteRecordings() {
        if (selectedKeys.isEmpty()) {
            return
        }

        val currentRecordings = recordings
        val oldRecordingIndex = currentRecordings.indexOfFirst { it.id == currRecordingId }
        val recordingsToRemove = currentRecordings
            .filter { selectedKeys.contains(it.id) } as ArrayList<Recording>

        val positions = getSelectedItemPositions()

        activity.deleteRecordings(recordingsToRemove) { success ->
            if (success) {
                doDeleteAnimation(oldRecordingIndex, recordingsToRemove, positions)
            }
        }
    }

    private fun trashRecordings() {
        if (selectedKeys.isEmpty()) {
            return
        }

        val currentRecordings = recordings
        val oldRecordingIndex = currentRecordings.indexOfFirst { it.id == currRecordingId }
        val recordingsToRemove = currentRecordings
            .filter { selectedKeys.contains(it.id) } as ArrayList<Recording>

        val positions = getSelectedItemPositions()

        activity.trashRecordings(recordingsToRemove) { success ->
            if (success) {
                doDeleteAnimation(oldRecordingIndex, recordingsToRemove, positions)
                EventBus.getDefault().post(Events.RecordingTrashUpdated())
            }
        }
    }

    private fun doDeleteAnimation(
        oldRecordingIndex: Int,
        recordingsToRemove: ArrayList<Recording>,
        positions: ArrayList<Int>
    ) {
        val removeIds = recordingsToRemove.map { it.id }.toSet()
        items.removeAll { it.asRecording()?.id?.let(removeIds::contains) == true }
        activity.runOnUiThread {
            if (items.isEmpty()) {
                refreshListener.refreshRecordings()
                finishActMode()
            } else {
                positions.sortDescending()
                removeSelectedItems(positions)
                val remaining = recordings
                if (removeIds.contains(currRecordingId) && remaining.isNotEmpty()) {
                    val newRecordingIndex = min(oldRecordingIndex.coerceAtLeast(0), remaining.size - 1)
                    val newRecording = remaining[newRecordingIndex]
                    refreshListener.playRecording(newRecording, false)
                }
            }
        }
    }

    fun updateCurrentRecording(newId: Int) {
        val oldId = currRecordingId
        currRecordingId = newId
        val oldIdx = items.indexOfFirst { it.asRecording()?.id == oldId }
        val newIdx = items.indexOfFirst { it.asRecording()?.id == newId }
        if (oldIdx >= 0) notifyItemChanged(oldIdx)
        if (newIdx >= 0) notifyItemChanged(newIdx)
    }

    private fun getSelectedItems(): ArrayList<Recording> {
        return recordings.filter { selectedKeys.contains(it.id) } as ArrayList<Recording>
    }

    private fun setupFolderView(view: View, folder: RecordingFolder) {
        ItemRecordingFolderBinding.bind(view).apply {
            val primaryColor = root.context.getProperPrimaryColor()
            recordingFolderIcon.applyColorFilter(primaryColor)
            recordingFolderName.setTextColor(textColor)
            recordingFolderCount.setTextColor(textColor)
            recordingFolderMoreBtn.applyColorFilter(primaryColor)
            recordingFolderDivider.setBackgroundColor(ColorUtils.setAlphaComponent(textColor, 38))

            recordingFolderName.text = folder.name
            recordingFolderCount.beVisibleIf(true)
            recordingFolderCount.text = activity.resources.getQuantityString(
                R.plurals.folder_files_count,
                folder.fileCount,
                folder.fileCount
            )

            recordingFolderMoreBtn.setOnClickListener { anchor ->
                showFolderMenu(anchor, folder)
            }
        }
    }

    private fun showFolderMenu(anchor: View, folder: RecordingFolder) {
        PopupMenu(activity, anchor).apply {
            menu.add(0, 0, 0, R.string.open_folder)
            menu.add(0, 1, 1, R.string.rename_folder)
            if (activity.config.isWebDavConfigured()) {
                menu.add(0, 2, 2, R.string.upload_folder_to_webdav)
            }
            menu.add(0, 3, 3, R.string.delete_folder)

            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    0 -> onFolderClick(folder)
                    1 -> {
                        CreateFolderDialog(activity, existingFolder = folder) {
                            refreshListener.refreshRecordings()
                        }
                    }
                    2 -> {
                        activity.toast(R.string.webdav_uploading)
                        ensureBackgroundThread {
                            val folderRecordings = RecordingFolderHelper.getRecordingsInFolder(
                                activity,
                                folder.relativePath
                            )
                            WebDavSyncHelper.uploadFolderAsync(
                                activity,
                                folder,
                                folderRecordings
                            ) { uploaded, error ->
                                if (error == null) {
                                    activity.toast(
                                        activity.getString(
                                            R.string.webdav_upload_success,
                                            if (uploaded > 0) "${folder.name} ($uploaded)" else folder.name
                                        )
                                    )
                                } else {
                                    activity.toast(
                                        activity.getString(R.string.webdav_upload_failed, error)
                                    )
                                }
                            }
                        }
                    }
                    3 -> {
                        ConfirmationDialog(
                            activity = activity,
                            message = activity.getString(R.string.delete_folder_confirmation, folder.name),
                            positive = org.fossify.commons.R.string.yes,
                            negative = org.fossify.commons.R.string.no
                        ) {
                            ensureBackgroundThread {
                                val res = RecordingFolderHelper.deleteFolder(activity, folder)
                                activity.runOnUiThread {
                                    res.onSuccess {
                                        activity.toast(R.string.folder_deleted)
                                        refreshListener.refreshRecordings()
                                    }.onFailure { err ->
                                        val msg = err.localizedMessage ?: err.javaClass.simpleName
                                        activity.toast(
                                            activity.getString(R.string.folder_operation_failed, msg)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                true
            }
            show()
        }
    }

    private fun setupView(view: View, recording: Recording) {
        ItemRecordingBinding.bind(view).apply {
            root.setupViewBackground(activity)
            recordingFrame.isSelected = selectedKeys.contains(recording.id)

            arrayListOf(
                recordingTitle,
                recordingDate,
                recordingDuration,
                recordingSize
            ).forEach {
                it.setTextColor(textColor)
            }

            val primary = root.context.getProperPrimaryColor()
            if (recording.id == currRecordingId) {
                recordingTitle.setTextColor(primary)
            }

            recordingTitle.text = recording.title
            recordingDate.text = recording.timestamp.formatDate(root.context)
            recordingDuration.text = recording.duration.getFormattedDuration()
            recordingSize.text = recording.size.formatSize()

            val memory = memoryByPath[recording.path]
            val hasAttachmentsOrGps = memory?.hasAnyAttachmentOrGps == true
            recordingAttachmentBadgeHolder.beVisibleIf(hasAttachmentsOrGps)
            if (hasAttachmentsOrGps) {
                recordingAttachmentBadge.applyColorFilter(primary)
                recordingAttachmentBadge.backgroundTintList =
                    ColorStateList.valueOf(ColorUtils.setAlphaComponent(primary, 32))
                recordingAttachmentBadgeHolder.setOnClickListener {
                    openMemoryDetail(recording)
                }
            } else {
                recordingAttachmentBadgeHolder.setOnClickListener(null)
            }

            val hasTranscript = transcribedPaths.contains(recording.path) || !memory?.transcriptFile.isNullOrBlank()
            recordingTranscriptBadgeHolder.beVisibleIf(hasTranscript)
            if (hasTranscript) {
                recordingTranscriptBadge.setTextColor(primary)
                recordingTranscriptBadge.backgroundTintList =
                    ColorStateList.valueOf(ColorUtils.setAlphaComponent(primary, 32))
                recordingTranscriptBadgeHolder.setOnClickListener {
                    TranscriptionActivity.start(activity, recording)
                }
            } else {
                recordingTranscriptBadgeHolder.setOnClickListener(null)
            }

            recordingMenuBtn.applyColorFilter(textColor)
            recordingMenuBtn.setOnClickListener { anchor ->
                showRecordingMenu(anchor, recording)
            }
        }
    }

    private fun setupTimelineMonthView(view: View, item: PlayerListItem.TimelineMonthItem) {
        ItemTimelineMonthBinding.bind(view).apply {
            val railColor = if (hasWallpaperBackdrop) {
                ColorUtils.setAlphaComponent(Color.WHITE, 145)
            } else {
                ColorUtils.setAlphaComponent(textColor, 65)
            }
            timelineMonthRail.setBackgroundColor(railColor)

            val bgColor = activity.getProperBackgroundColor()
            val isLight = ColorUtils.calculateLuminance(bgColor) > 0.5
            val pillSurface = if (isLight) Color.WHITE else ColorUtils.blendARGB(bgColor, Color.WHITE, 0.14f)
            val pillTextColor = if (isLight) Color.parseColor("#212121") else Color.WHITE
            timelineMonthPill.backgroundTintList = ColorStateList.valueOf(pillSurface)
            timelineMonthPill.setTextColor(pillTextColor)
            timelineMonthPill.text = item.monthLabel
        }
    }

    private fun setupTimelineRecordingView(view: View, item: PlayerListItem.TimelineRecordingItem) {
        val recording = item.recording
        ItemTimelineRecordingBinding.bind(view).apply {
            val primaryColor = root.context.getProperPrimaryColor()
            val bgColor = activity.getProperBackgroundColor()
            val isLight = ColorUtils.calculateLuminance(bgColor) > 0.5
            val cardBg = if (isLight) Color.WHITE else ColorUtils.blendARGB(bgColor, Color.WHITE, 0.10f)
            val cardText = if (isLight) Color.parseColor("#1D1D1F") else Color.parseColor("#F1F3F4")
            val isSelected = selectedKeys.contains(recording.id)

            val dateTextColor = if (hasWallpaperBackdrop) Color.WHITE else textColor
            val railColor = if (hasWallpaperBackdrop) {
                ColorUtils.setAlphaComponent(Color.WHITE, 145)
            } else {
                ColorUtils.setAlphaComponent(textColor, 65)
            }
            timelineDate.text = item.dateLabel
            timelineDate.setTextColor(dateTextColor)
            if (hasWallpaperBackdrop) {
                timelineDate.setShadowLayer(3f, 0f, 1f, ColorUtils.setAlphaComponent(Color.BLACK, 180))
            } else {
                timelineDate.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            }
            timelineRail.setBackgroundColor(railColor)
            timelineDot.backgroundTintList = ColorStateList.valueOf(
                if (recording.id == currRecordingId) primaryColor else Color.WHITE
            )

            timelineCard.setCardBackgroundColor(
                if (isSelected) ColorUtils.blendARGB(cardBg, primaryColor, 0.18f) else cardBg
            )
            timelineCard.strokeColor = if (isSelected || recording.id == currRecordingId) {
                primaryColor
            } else {
                ColorUtils.setAlphaComponent(cardText, 24)
            }
            timelineCard.strokeWidth = if (isSelected || recording.id == currRecordingId) {
                (1.5f * root.resources.displayMetrics.density).toInt().coerceAtLeast(2)
            } else {
                (0.75f * root.resources.displayMetrics.density).toInt().coerceAtLeast(1)
            }
            timelineTriangle.applyColorFilter(
                if (isSelected) ColorUtils.blendARGB(cardBg, primaryColor, 0.18f) else cardBg
            )

            timelineTitle.text = recording.title.substringBeforeLast('.')
            timelineTitle.setTextColor(if (recording.id == currRecordingId) primaryColor else cardText)

            timelineDuration.text = recording.duration.getFormattedDuration()
            timelineDuration.setTextColor(cardText)

            val memory = memoryByPath[recording.path]
            val hasTranscript = transcribedPaths.contains(recording.path) || !memory?.transcriptFile.isNullOrBlank()
            timelineTxtBadge.beVisibleIf(hasTranscript)
            if (hasTranscript) {
                timelineTxtBadge.setTextColor(primaryColor)
                timelineTxtBadge.backgroundTintList =
                    ColorStateList.valueOf(ColorUtils.setAlphaComponent(primaryColor, 30))
                timelineTxtBadge.setOnClickListener {
                    TranscriptionActivity.start(activity, recording)
                }
            } else {
                timelineTxtBadge.setOnClickListener(null)
            }

            // Attached photo hero preview
            val images = memory?.images.orEmpty()
            timelinePhotoFrame.beVisibleIf(images.isNotEmpty())
            if (images.isNotEmpty()) {
                val firstImg = images.first()
                val reqTag = "${recording.path}#${firstImg.filename}"
                timelinePhoto.tag = reqTag
                timelinePhoto.setImageDrawable(null)
                timelinePhoto.setBackgroundColor(ColorUtils.setAlphaComponent(cardText, 18))
                ensureBackgroundThread {
                    val bmp = RecordingMemoryHelper.loadAttachmentThumbnail(activity, recording, firstImg, maxDim = 680)
                    if (bmp != null) {
                        activity.runOnUiThread {
                            if (timelinePhoto.tag == reqTag) {
                                timelinePhoto.setImageBitmap(bmp)
                            }
                        }
                    }
                }
                timelinePhotoCountPill.beVisibleIf(images.size > 1)
                if (images.size > 1) {
                    timelinePhotoCountPill.text = "+${images.size - 1}"
                    timelinePhotoCountPill.setTextColor(Color.WHITE)
                    timelinePhotoCountPill.backgroundTintList =
                        ColorStateList.valueOf(ColorUtils.setAlphaComponent(Color.BLACK, 165))
                }
                timelinePhotoFrame.setOnClickListener {
                    openMemoryDetail(recording)
                }
            } else {
                timelinePhoto.tag = null
                timelinePhoto.setImageDrawable(null)
                timelinePhotoFrame.setOnClickListener(null)
            }

            // Location
            val loc = memory?.location
            timelineLocationIcon.beVisibleIf(loc != null)
            timelineLocationText.beVisibleIf(loc != null)
            if (loc != null) {
                timelineLocationIcon.applyColorFilter(cardText)
                timelineLocationText.setTextColor(cardText)
                timelineLocationText.text = loc.address
                timelineLocationText.setOnClickListener { openMemoryDetail(recording) }
            } else {
                timelineLocationText.setOnClickListener(null)
            }

            // Attached non-image files pill
            val otherFilesCount = memory?.otherFiles?.size ?: 0
            timelineFilesPill.beVisibleIf(otherFilesCount > 0)
            if (otherFilesCount > 0) {
                timelineFilesPill.text = activity.getString(R.string.memory_files_count, otherFilesCount)
                timelineFilesPill.setTextColor(primaryColor)
                timelineFilesPill.backgroundTintList =
                    ColorStateList.valueOf(ColorUtils.setAlphaComponent(primaryColor, 26))
                timelineFilesPill.setOnClickListener { openMemoryDetail(recording) }
            } else {
                timelineFilesPill.setOnClickListener(null)
            }

            // Note preview
            val noteText = memory?.note.orEmpty()
            timelineNotePreview.beVisibleIf(noteText.isNotBlank())
            if (noteText.isNotBlank()) {
                timelineNotePreview.text = noteText
                timelineNotePreview.setTextColor(cardText)
            }

            // #Tags
            val combinedTags = buildList {
                if (!item.folderTag.isNullOrBlank()) add(item.folderTag)
                memory?.tags?.forEach { if (!contains(it)) add(it) }
            }
            timelineTags.beVisibleIf(combinedTags.isNotEmpty())
            if (combinedTags.isNotEmpty()) {
                timelineTags.text = combinedTags.joinToString(" ") { "#$it" }
                timelineTags.setTextColor(primaryColor)
                timelineTags.setOnClickListener {
                    if (onTagClick != null) {
                        onTagClick.invoke(recording, combinedTags)
                    } else {
                        AddTagDialog(activity, recording) { refreshListener.refreshRecordings() }
                    }
                }
            } else {
                timelineTags.setOnClickListener(null)
            }

            timelineActionsDivider.setBackgroundColor(cardText)
            timelineMenuBtn.applyColorFilter(cardText)
            timelineMenuBtn.setOnClickListener { anchor ->
                showRecordingMenu(anchor, recording)
            }

            val mutedIconColor = ColorUtils.setAlphaComponent(cardText, 165)
            timelineActionGps.applyColorFilter(if (loc != null) primaryColor else mutedIconColor)
            timelineActionCamera.applyColorFilter(mutedIconColor)
            timelineActionImage.applyColorFilter(if (images.isNotEmpty()) primaryColor else mutedIconColor)
            timelineActionFile.applyColorFilter(if (otherFilesCount > 0) primaryColor else mutedIconColor)
            timelineActionTag.applyColorFilter(if (combinedTags.isNotEmpty()) primaryColor else mutedIconColor)
            timelineActionMarkdown.applyColorFilter(if (noteText.isNotBlank()) primaryColor else mutedIconColor)

            timelineActionGps.setOnClickListener { captureGpsForRecording(recording) }
            timelineActionCamera.setOnClickListener { takePhotoForRecording(recording) }
            timelineActionImage.setOnClickListener { pickImagesForRecording(recording) }
            timelineActionFile.setOnClickListener { pickFilesForRecording(recording) }
            timelineActionTag.setOnClickListener {
                AddTagDialog(activity, recording) {
                    refreshListener.refreshRecordings()
                }
            }
            timelineActionMarkdown.setOnClickListener {
                org.fossify.voicerecorder.activities.MarkdownEditorActivity.start(activity, recording)
            }
        }
    }

    private fun openMemoryDetail(recording: Recording) {
        RecordingMemoryDetailDialog(
            activity = activity,
            recording = recording,
            onMemoryChanged = {
                refreshListener.refreshRecordings()
            },
            onRequestDelete = { target ->
                confirmDeleteSingleRecording(target)
            }
        )
    }

    private fun captureGpsForRecording(recording: Recording) {
        val host = activity as? MemoryHostActivity ?: return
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
                    EventBus.getDefault().post(Events.RecordingMemoryUpdated(recording.path))
                }
            }
        }
    }

    private fun takePhotoForRecording(recording: Recording) {
        val host = activity as? MemoryHostActivity ?: return
        host.requestTakePhoto { capturedFile ->
            if (capturedFile == null) return@requestTakePhoto
            ensureBackgroundThread {
                val res = RecordingMemoryHelper.attachLocalImageFile(activity, recording, capturedFile)
                activity.runOnUiThread {
                    res.onSuccess {
                        activity.toast(R.string.memory_photo_attached)
                        EventBus.getDefault().post(Events.RecordingMemoryUpdated(recording.path))
                    }.onFailure { err ->
                        activity.toast(
                            activity.getString(R.string.memory_attach_failed, err.localizedMessage ?: "Error")
                        )
                    }
                }
            }
        }
    }

    private fun pickImagesForRecording(recording: Recording) {
        val host = activity as? MemoryHostActivity ?: return
        host.requestPickImages(allowMultiple = true) { uris ->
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
                        EventBus.getDefault().post(Events.RecordingMemoryUpdated(recording.path))
                    }
                }
            }
        }
    }

    private fun pickFilesForRecording(recording: Recording) {
        val host = activity as? MemoryHostActivity ?: return
        host.requestPickFiles { uris ->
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
                        EventBus.getDefault().post(Events.RecordingMemoryUpdated(recording.path))
                    }
                }
            }
        }
    }

    private fun showRecordingMenu(anchor: View, recording: Recording) {
        val hasTranscript = transcribedPaths.contains(recording.path) ||
            TranscriptFileHelper.hasTranscript(activity, recording)

        PopupMenu(activity, anchor).apply {
            menu.add(0, 0, 0, R.string.continue_recording)
            menu.add(0, 1, 1, R.string.edit_audio)
            menu.add(0, 2, 2, R.string.waveform_player)
            menu.add(0, 13, 3, R.string.memory_details_action)
            menu.add(0, 7, 4, R.string.transcribe)
            if (hasTranscript) {
                menu.add(0, 8, 5, R.string.view_transcription)
            }
            menu.add(0, 14, 6, R.string.memory_save_gps)
            menu.add(0, 15, 7, R.string.memory_take_photo)
            menu.add(0, 16, 8, R.string.memory_attach_image)
            menu.add(0, 17, 9, R.string.memory_attach_file)
            menu.add(0, 18, 10, R.string.memory_add_tag)
            menu.add(0, 19, 11, R.string.markdown_note_action)
            menu.add(0, 9, 12, R.string.move_to_folder)
            menu.add(0, 3, 13, org.fossify.commons.R.string.rename)
            menu.add(0, 4, 14, org.fossify.commons.R.string.share)
            menu.add(0, 11, 15, R.string.normalize_audio_menu)
            menu.add(0, 12, 16, R.string.dynamic_compression_agc_menu)
            menu.add(0, 10, 17, R.string.add_program_music)
            if (activity.config.isWebDavConfigured()) {
                menu.add(0, 5, 18, R.string.webdav_upload_selected)
            }
            menu.add(0, 6, 19, org.fossify.commons.R.string.delete)

            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    0 -> requestContinueRecording(recording)
                    1 -> AudioEditorActivity.start(activity, recording, openInEditor = true)
                    2 -> AudioEditorActivity.start(activity, recording, openInEditor = false)
                    13 -> openMemoryDetail(recording)
                    7 -> TranscriptionDialog(activity, recording)
                    8 -> TranscriptionActivity.start(activity, recording)
                    14 -> captureGpsForRecording(recording)
                    15 -> takePhotoForRecording(recording)
                    16 -> pickImagesForRecording(recording)
                    17 -> pickFilesForRecording(recording)
                    18 -> AddTagDialog(activity, recording) { refreshListener.refreshRecordings() }
                    19 -> org.fossify.voicerecorder.activities.MarkdownEditorActivity.start(activity, recording)
                    9 -> {
                        MoveToFolderDialog(activity, listOf(recording)) {
                            refreshListener.refreshRecordings()
                        }
                    }
                    3 -> {
                        RenameRecordingDialog(activity, recording) {
                            refreshListener.refreshRecordings()
                        }
                    }
                    4 -> activity.sharePathsIntent(listOf(recording.path), BuildConfig.APPLICATION_ID)
                    11 -> processRecordingLoudness(recording, AudioLoudnessEngine.LoudnessMode.NORMALIZE_RMS)
                    12 -> processRecordingLoudness(recording, AudioLoudnessEngine.LoudnessMode.DYNAMIC_AGC)
                    10 -> {
                        ProgramMusicMixDialog(activity, recording) {
                            refreshListener.refreshRecordings()
                        }
                    }
                    5 -> {
                        activity.toast(R.string.webdav_uploading)
                        WebDavSyncHelper.uploadExistingRecordingsAsync(activity, listOf(recording)) { uploaded, error ->
                            if (uploaded > 0 && error == null) {
                                activity.toast(activity.getString(R.string.webdav_upload_success, recording.title))
                            } else if (error != null) {
                                activity.toast(activity.getString(R.string.webdav_upload_failed, error))
                            }
                        }
                    }
                    6 -> confirmDeleteSingleRecording(recording)
                }
                true
            }
            show()
        }
    }

    private fun processRecordingLoudness(
        recording: Recording,
        mode: AudioLoudnessEngine.LoudnessMode
    ) {
        val density = activity.resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val container = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        val statusText = android.widget.TextView(activity).apply {
            setTextColor(activity.getProperTextColor())
            textSize = 14f
            text = activity.getString(R.string.audio_processing_progress, 0)
        }
        val progressBar = com.google.android.material.progressindicator.LinearProgressIndicator(activity).apply {
            isIndeterminate = false
            max = 100
            progress = 0
            setIndicatorColor(activity.getProperPrimaryColor())
        }
        val barLp = android.widget.LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = (12 * density).toInt()
        }
        container.addView(statusText)
        container.addView(progressBar, barLp)

        var cancelled = false
        val titleRes = if (mode == AudioLoudnessEngine.LoudnessMode.DYNAMIC_AGC) {
            R.string.dynamic_compression_agc_menu
        } else {
            R.string.normalize_audio_menu
        }
        val targetDb = activity.config.normalizeTargetDb
        val dbLabel = activity.config.getNormalizeTargetDbLabel(targetDb)

        activity.getAlertDialogBuilder()
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .apply {
                activity.setupDialogStuff(
                    view = container,
                    dialog = this,
                    titleId = titleRes,
                    cancelOnTouchOutside = false
                ) { alertDialog ->
                    alertDialog.setOnDismissListener { cancelled = true }
                    alertDialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)
                        .setOnClickListener {
                            cancelled = true
                            alertDialog.dismiss()
                        }

                    ensureBackgroundThread {
                        val extType = AudioEditEngine.resolveExtensionType(recording.path.ifBlank { recording.title })
                        val extStr = AudioEditEngine.resolveFileExtension(recording.path.ifBlank { recording.title })
                        val stamp = System.currentTimeMillis()
                        val inTemp = java.io.File(activity.cacheDir, "norm_in_$stamp.$extStr")
                        val outTemp = java.io.File(activity.cacheDir, "norm_out_$stamp.$extStr")

                        val result: Result<Unit> = try {
                            if (!AudioEditEngine.copySourceToWorkingFile(activity, recording.path, inTemp)) {
                                Result.failure(IllegalStateException("No se pudo leer el audio"))
                            } else {
                                val proc = AudioLoudnessEngine.processRecordingFile(
                                    context = activity,
                                    sourceFile = inTemp,
                                    outputFile = outTemp,
                                    extension = extType,
                                    targetDb = targetDb,
                                    mode = mode,
                                    onProgress = { pct ->
                                        activity.runOnUiThread {
                                            progressBar.progress = pct
                                            statusText.text = activity.getString(R.string.audio_processing_progress, pct)
                                        }
                                    },
                                    isCancelled = { cancelled }
                                )
                                proc.mapCatching { processedFile ->
                                    if (cancelled) throw IllegalStateException("Operación cancelada")
                                    val saved = AudioEditEngine.saveWorkingFileBack(
                                        context = activity,
                                        destPathOrUri = recording.path,
                                        editedFile = processedFile
                                    )
                                    if (!saved) {
                                        throw IllegalStateException("No se pudo guardar el archivo")
                                    }
                                    AudioEditEngine.invalidatePeakCache(recording.path)
                                    if (!recording.path.startsWith("content://")) {
                                        android.media.MediaScannerConnection.scanFile(
                                            activity,
                                            arrayOf(recording.path),
                                            arrayOf(recording.path.getMimeType()),
                                            null
                                        )
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            Result.failure(e)
                        } finally {
                            inTemp.delete()
                            outTemp.delete()
                        }

                        activity.runOnUiThread {
                            if (alertDialog.isShowing) {
                                alertDialog.dismiss()
                            }
                            if (cancelled) return@runOnUiThread
                            result.onSuccess {
                                val successRes = if (mode == AudioLoudnessEngine.LoudnessMode.DYNAMIC_AGC) {
                                    R.string.agc_audio_success
                                } else {
                                    R.string.normalize_audio_success
                                }
                                activity.toast(activity.getString(successRes, dbLabel))
                                refreshListener.refreshRecordings()
                            }.onFailure { err ->
                                DiagnosticLogger.logError(
                                    activity,
                                    "RecordingsAdapter",
                                    "Error procesando audio '${recording.title}'",
                                    err
                                )
                                val msg = err.localizedMessage ?: err.javaClass.simpleName
                                activity.toast(activity.getString(R.string.audio_processing_failed, msg))
                            }
                        }
                    }
                }
            }
    }

    private fun requestContinueRecording(recording: Recording) {
        if (RecorderService.isRunning) {
            ConfirmationDialog(
                activity = activity,
                messageId = R.string.replace_active_recording_confirmation,
                positive = R.string.discard,
                negative = org.fossify.commons.R.string.cancel
            ) {
                EventBus.getDefault().post(Events.ContinueRecordingRequested(recording))
            }
        } else {
            EventBus.getDefault().post(Events.ContinueRecordingRequested(recording))
        }
    }

    private fun confirmDeleteSingleRecording(recording: Recording) {
        val baseString = if (activity.config.useRecycleBin) {
            org.fossify.commons.R.string.move_to_recycle_bin_confirmation
        } else {
            R.string.delete_recordings_confirmation
        }
        val question = String.format(resources.getString(baseString), "\"${recording.title}\"")
        DeleteConfirmationDialog(
            activity = activity,
            message = question,
            showSkipRecycleBinOption = activity.config.useRecycleBin
        ) { skipRecycleBin ->
            ensureBackgroundThread {
                val list = arrayListOf(recording)
                val toRecycleBin = !skipRecycleBin && activity.config.useRecycleBin
                if (toRecycleBin) {
                    activity.trashRecordings(list) { success ->
                        if (success) {
                            EventBus.getDefault().post(Events.RecordingTrashUpdated())
                            activity.runOnUiThread { refreshListener.refreshRecordings() }
                        }
                    }
                } else {
                    activity.deleteRecordings(list) { success ->
                        if (success) {
                            activity.runOnUiThread { refreshListener.refreshRecordings() }
                        }
                    }
                }
            }
        }
    }

    override fun onChange(position: Int) = items.getOrNull(position)?.sortTitle ?: ""
}
