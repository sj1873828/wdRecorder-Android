package org.fossify.voicerecorder.adapters

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.graphics.Color
import android.text.format.Formatter
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.widget.PopupMenu
import androidx.core.graphics.ColorUtils
import com.qtalk.recyclerviewfastscroller.RecyclerViewFastScroller
import org.fossify.commons.adapters.MyRecyclerViewAdapter
import org.fossify.commons.dialogs.ConfirmationDialog
import org.fossify.commons.extensions.applyColorFilter
import org.fossify.commons.extensions.beGone
import org.fossify.commons.extensions.beVisibleIf
import org.fossify.commons.extensions.formatDate
import org.fossify.commons.extensions.getProperBackgroundColor
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.setupViewBackground
import org.fossify.commons.extensions.toast
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.commons.views.MyRecyclerView
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.activities.SimpleActivity
import org.fossify.voicerecorder.databinding.ItemCloudRecordingBinding
import org.fossify.voicerecorder.databinding.ItemRecordingFolderBinding
import org.fossify.voicerecorder.databinding.ItemTimelineMonthBinding
import org.fossify.voicerecorder.databinding.ItemTimelineRecordingBinding
import org.fossify.voicerecorder.dialogs.RenameCloudRecordingDialog
import org.fossify.voicerecorder.extensions.config
import org.fossify.voicerecorder.helpers.WebDavClient
import org.fossify.voicerecorder.models.WebDavFile

sealed class CloudListItem {
    abstract val sortTitle: String

    data class FolderItem(val folder: WebDavFile) : CloudListItem() {
        override val sortTitle: String get() = folder.title
    }

    data class FileItem(val file: WebDavFile) : CloudListItem() {
        override val sortTitle: String get() = file.title
    }

    data class TimelineMonthItem(
        val monthLabel: String,
        override val sortTitle: String
    ) : CloudListItem()

    data class TimelineFileItem(
        val file: WebDavFile,
        val dateLabel: String
    ) : CloudListItem() {
        override val sortTitle: String get() = file.title
    }
}

private fun CloudListItem.asPlayableFile(): WebDavFile? = when (this) {
    is CloudListItem.FileItem -> file
    is CloudListItem.TimelineFileItem -> file
    else -> null
}

class CloudRecordingsAdapter(
    activity: SimpleActivity,
    var items: ArrayList<CloudListItem>,
    private val listener: CloudRecordingsListener,
    recyclerView: MyRecyclerView,
    private val onTagClick: ((String) -> Unit)? = null,
    itemClick: (Any) -> Unit
) : MyRecyclerViewAdapter(activity, recyclerView, itemClick),
    RecyclerViewFastScroller.OnPopupTextUpdate {

    companion object {
        private const val VIEW_TYPE_FOLDER = 0
        private const val VIEW_TYPE_FILE = 1
        private const val VIEW_TYPE_TIMELINE_MONTH = 2
        private const val VIEW_TYPE_TIMELINE_FILE = 3
    }

    interface CloudRecordingsListener {
        fun onCloudFilesChanged()
        fun onCloudFolderOpened(folder: WebDavFile)
        fun onCloudFilePlayed(file: WebDavFile)
        fun onCloudFileDeleted(deletedUrls: Set<String>)
        fun onCloudFileDownload(file: WebDavFile)
        fun onCloudFileDownloadBatch(files: List<WebDavFile>)
        fun onCloudFileContinueRecording(file: WebDavFile)
    }

    var currRecordingId = 0
    private var hasWallpaperBackdrop = false

    init {
        setupDragListener(true)
    }

    fun getPlayableFiles(): List<WebDavFile> = items.mapNotNull { it.asPlayableFile() }

    override fun getActionMenuId() = R.menu.cab_cloud_recordings

    override fun prepareActionMode(menu: Menu) {
        menu.apply {
            findItem(R.id.cab_rename).isVisible = isOneItemSelected()
        }
    }

    override fun actionItemPressed(id: Int) {
        if (selectedKeys.isEmpty()) {
            return
        }

        when (id) {
            R.id.cab_download -> {
                val selected = getSelectedItems().filter { !it.isDirectory }
                finishActMode()
                listener.onCloudFileDownloadBatch(selected)
            }

            R.id.cab_rename -> {
                val file = getItemWithKey(selectedKeys.first()) ?: return
                renameCloudFile(file)
            }

            R.id.cab_delete -> askConfirmDelete(getSelectedItems())
            R.id.cab_select_all -> selectAll()
        }
    }

    override fun getSelectableItemCount() = items.count { it.asPlayableFile() != null }

    override fun getIsItemSelectable(position: Int): Boolean {
        return items.getOrNull(position)?.asPlayableFile() != null
    }

    override fun getItemSelectionKey(position: Int): Int? {
        return items.getOrNull(position)?.asPlayableFile()?.id
    }

    override fun getItemKeyPosition(key: Int): Int {
        return items.indexOfFirst { it.asPlayableFile()?.id == key }
    }

    override fun getItemViewType(position: Int): Int {
        return when (items.getOrNull(position)) {
            is CloudListItem.FolderItem -> VIEW_TYPE_FOLDER
            is CloudListItem.TimelineMonthItem -> VIEW_TYPE_TIMELINE_MONTH
            is CloudListItem.TimelineFileItem -> VIEW_TYPE_TIMELINE_FILE
            else -> VIEW_TYPE_FILE
        }
    }

    override fun onActionModeCreated() {}

    override fun onActionModeDestroyed() {}

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = when (viewType) {
            VIEW_TYPE_FOLDER -> ItemRecordingFolderBinding.inflate(layoutInflater, parent, false).root
            VIEW_TYPE_TIMELINE_MONTH -> ItemTimelineMonthBinding.inflate(layoutInflater, parent, false).root
            VIEW_TYPE_TIMELINE_FILE -> ItemTimelineRecordingBinding.inflate(layoutInflater, parent, false).root
            else -> ItemCloudRecordingBinding.inflate(layoutInflater, parent, false).root
        }
        return createViewHolder(view = view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        when (val item = items[position]) {
            is CloudListItem.FolderItem -> {
                holder.bindView(
                    any = item.folder,
                    allowSingleClick = true,
                    allowLongClick = false
                ) { itemView, _ ->
                    setupFolderView(itemView, item.folder)
                }
            }

            is CloudListItem.FileItem -> {
                holder.bindView(
                    any = item.file,
                    allowSingleClick = true,
                    allowLongClick = true
                ) { itemView, _ ->
                    setupFileView(itemView, item.file)
                }
            }

            is CloudListItem.TimelineMonthItem -> {
                holder.bindView(
                    any = item,
                    allowSingleClick = false,
                    allowLongClick = false
                ) { itemView, _ ->
                    setupTimelineMonthView(itemView, item)
                }
            }

            is CloudListItem.TimelineFileItem -> {
                holder.bindView(
                    any = item.file,
                    allowSingleClick = true,
                    allowLongClick = true
                ) { itemView, _ ->
                    setupTimelineFileView(itemView, item)
                }
            }
        }

        bindViewHolder(holder)
    }

    override fun getItemCount() = items.size

    private fun getItemWithKey(key: Int): WebDavFile? =
        items.firstNotNullOfOrNull { it.asPlayableFile()?.takeIf { f -> f.id == key } }

    private fun getSelectedItems(): ArrayList<WebDavFile> {
        return items.mapNotNull { it.asPlayableFile() }
            .filter { selectedKeys.contains(it.id) } as ArrayList<WebDavFile>
    }

    @SuppressLint("NotifyDataSetChanged")
    fun updateItems(newItems: ArrayList<CloudListItem>) {
        if (newItems != items) {
            items = newItems
            notifyDataSetChanged()
            finishActMode()
        }
    }

    @SuppressLint("NotifyDataSetChanged")
    fun updateHasWallpaperBackdrop(hasBackdrop: Boolean) {
        if (hasWallpaperBackdrop != hasBackdrop) {
            hasWallpaperBackdrop = hasBackdrop
            notifyDataSetChanged()
        }
    }

    fun updateCurrentRecording(newId: Int) {
        val oldId = currRecordingId
        currRecordingId = newId
        val oldIdx = items.indexOfFirst { it.asPlayableFile()?.id == oldId }
        val newIdx = items.indexOfFirst { it.asPlayableFile()?.id == newId }
        if (oldIdx >= 0) notifyItemChanged(oldIdx)
        if (newIdx >= 0) notifyItemChanged(newIdx)
    }

    private fun renameCloudFile(file: WebDavFile) {
        RenameCloudRecordingDialog(activity, file) { _, _ ->
            finishActMode()
            listener.onCloudFilesChanged()
        }
    }

    private fun askConfirmDelete(itemsToDelete: List<WebDavFile>) {
        if (itemsToDelete.isEmpty()) return

        val question = if (itemsToDelete.size == 1 && itemsToDelete.first().isDirectory) {
            activity.getString(R.string.delete_folder_confirmation, itemsToDelete.first().title)
        } else {
            val itemsLabel = if (itemsToDelete.size == 1) {
                "\"${itemsToDelete.first().title}\""
            } else {
                resources.getQuantityString(
                    R.plurals.delete_recordings,
                    itemsToDelete.size,
                    itemsToDelete.size
                )
            }
            String.format(
                resources.getString(R.string.delete_recordings_confirmation),
                itemsLabel
            )
        }

        ConfirmationDialog(
            activity = activity,
            message = question,
            positive = org.fossify.commons.R.string.yes,
            negative = org.fossify.commons.R.string.no
        ) {
            deleteCloudFiles(itemsToDelete)
        }
    }

    private fun deleteCloudFiles(itemsToDelete: List<WebDavFile>) {
        ensureBackgroundThread {
            val config = activity.config
            val username = config.webDavUsername
            val password = config.webDavPassword
            val deletedUrls = HashSet<String>()
            var lastError: String? = null

            for (item in itemsToDelete) {
                val res = WebDavClient.deleteFile(item.url, username, password)
                res.onSuccess {
                    deletedUrls.add(item.url)
                }.onFailure { err ->
                    lastError = err.localizedMessage ?: err.javaClass.simpleName
                }
            }

            activity.runOnUiThread {
                finishActMode()
                if (deletedUrls.isNotEmpty()) {
                    listener.onCloudFileDeleted(deletedUrls)
                    listener.onCloudFilesChanged()
                }
                if (lastError != null) {
                    activity.toast(
                        activity.getString(R.string.webdav_delete_failed, lastError)
                    )
                }
            }
        }
    }

    private fun setupFolderView(view: View, folder: WebDavFile) {
        ItemRecordingFolderBinding.bind(view).apply {
            val primaryColor = root.context.getProperPrimaryColor()
            recordingFolderIcon.applyColorFilter(primaryColor)
            recordingFolderName.setTextColor(textColor)
            recordingFolderCount.beVisibleIf(false)
            recordingFolderMoreBtn.applyColorFilter(primaryColor)
            recordingFolderDivider.setBackgroundColor(ColorUtils.setAlphaComponent(textColor, 38))

            recordingFolderName.text = folder.title

            recordingFolderMoreBtn.setOnClickListener { anchor ->
                val popup = PopupMenu(activity, anchor)
                popup.menu.add(0, 1, 0, R.string.open_folder)
                popup.menu.add(0, 2, 1, R.string.rename_folder)
                popup.menu.add(0, 3, 2, R.string.delete_folder)
                popup.setOnMenuItemClickListener { menuItem ->
                    when (menuItem.itemId) {
                        1 -> listener.onCloudFolderOpened(folder)
                        2 -> renameCloudFile(folder)
                        3 -> askConfirmDelete(listOf(folder))
                    }
                    true
                }
                popup.show()
            }
        }
    }

    private fun setupFileView(view: View, file: WebDavFile) {
        ItemCloudRecordingBinding.bind(view).apply {
            root.setupViewBackground(activity)
            cloudRecordingFrame.isSelected = selectedKeys.contains(file.id)

            cloudRecordingTitle.setTextColor(textColor)
            cloudRecordingDate.setTextColor(textColor)
            cloudRecordingSize.setTextColor(textColor)
            cloudRecordingMore.applyColorFilter(textColor)

            if (file.id == currRecordingId) {
                cloudRecordingTitle.setTextColor(root.context.getProperPrimaryColor())
            }

            cloudRecordingTitle.text = file.title
            cloudRecordingDate.text = if (file.lastModified > 0L) {
                file.lastModified.formatDate(root.context)
            } else {
                ""
            }
            cloudRecordingSize.text = if (file.size > 0L) {
                Formatter.formatShortFileSize(root.context, file.size)
            } else {
                ""
            }

            cloudRecordingMore.setOnClickListener { anchor ->
                showCloudFilePopupMenu(anchor, file)
            }
        }
    }

    private fun setupTimelineMonthView(view: View, item: CloudListItem.TimelineMonthItem) {
        ItemTimelineMonthBinding.bind(view).apply {
            val primaryColor = root.context.getProperPrimaryColor()
            val bgColor = root.context.getProperBackgroundColor()
            val isLightBg = ColorUtils.calculateLuminance(bgColor) > 0.5
            val pillBg = if (hasWallpaperBackdrop) {
                Color.WHITE
            } else if (isLightBg) {
                Color.WHITE
            } else {
                ColorUtils.blendARGB(bgColor, Color.WHITE, 0.14f)
            }
            val pillText = if (hasWallpaperBackdrop || isLightBg) Color.parseColor("#1D242B") else textColor
            val railColor = if (hasWallpaperBackdrop) {
                ColorUtils.setAlphaComponent(Color.WHITE, 145)
            } else {
                ColorUtils.setAlphaComponent(textColor, 65)
            }

            timelineMonthPill.text = item.monthLabel
            timelineMonthPill.setTextColor(pillText)
            timelineMonthPill.backgroundTintList = ColorStateList.valueOf(pillBg)
            timelineMonthPill.elevation = 2f * root.resources.displayMetrics.density
            timelineMonthRail.setBackgroundColor(railColor)
            timelineMonthRail.tag = primaryColor
        }
    }

    private fun setupTimelineFileView(view: View, item: CloudListItem.TimelineFileItem) {
        val file = item.file
        ItemTimelineRecordingBinding.bind(view).apply {
            val primaryColor = root.context.getProperPrimaryColor()
            val bgColor = root.context.getProperBackgroundColor()
            val isLightTheme = ColorUtils.calculateLuminance(bgColor) > 0.5
            val isSelected = selectedKeys.contains(file.id)

            val cardBg = if (hasWallpaperBackdrop || isLightTheme) {
                Color.WHITE
            } else {
                ColorUtils.blendARGB(bgColor, Color.WHITE, 0.09f)
            }
            val cardText = if (hasWallpaperBackdrop || isLightTheme) {
                Color.parseColor("#1D242B")
            } else {
                textColor
            }
            val railColor = if (hasWallpaperBackdrop) {
                ColorUtils.setAlphaComponent(Color.WHITE, 150)
            } else {
                ColorUtils.setAlphaComponent(textColor, 70)
            }
            val dateColor = if (hasWallpaperBackdrop) Color.WHITE else textColor

            timelineDate.text = item.dateLabel
            timelineDate.setTextColor(dateColor)
            if (hasWallpaperBackdrop) {
                timelineDate.setShadowLayer(4f, 0f, 1f, Color.BLACK)
            } else {
                timelineDate.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            }
            timelineRail.setBackgroundColor(railColor)
            timelineDot.backgroundTintList = ColorStateList.valueOf(
                if (file.id == currRecordingId) primaryColor else Color.WHITE
            )

            timelineCard.setCardBackgroundColor(
                if (isSelected) ColorUtils.blendARGB(cardBg, primaryColor, 0.18f) else cardBg
            )
            timelineCard.strokeColor = if (isSelected || file.id == currRecordingId) {
                primaryColor
            } else {
                ColorUtils.setAlphaComponent(cardText, 24)
            }
            timelineCard.strokeWidth = if (isSelected || file.id == currRecordingId) {
                (1.5f * root.resources.displayMetrics.density).toInt().coerceAtLeast(2)
            } else {
                (0.75f * root.resources.displayMetrics.density).toInt().coerceAtLeast(1)
            }
            timelineTriangle.applyColorFilter(
                if (isSelected) ColorUtils.blendARGB(cardBg, primaryColor, 0.18f) else cardBg
            )

            timelineTitle.text = file.title.substringBeforeLast('.')
            timelineTitle.setTextColor(if (file.id == currRecordingId) primaryColor else cardText)

            val sizeText = if (file.size > 0L) Formatter.formatShortFileSize(root.context, file.size) else ""
            val dateTimeText = if (file.lastModified > 0L) file.lastModified.formatDate(root.context) else ""
            val meta = listOf(sizeText, dateTimeText).filter { it.isNotBlank() }.joinToString(" · ")
            timelineDuration.text = meta
            timelineDuration.setTextColor(cardText)

            timelinePhotoFrame.beGone()
            timelineTxtBadge.beGone()
            timelineLocationIcon.beGone()
            timelineLocationText.beGone()
            timelineFilesPill.beGone()
            timelineNotePreview.beGone()
            timelineActionsDivider.beGone()
            timelineQuickActions.beGone()

            val tag = file.folderTag?.takeIf { it.isNotBlank() }
            timelineTags.beVisibleIf(tag != null)
            if (tag != null) {
                timelineTags.text = "#$tag"
                timelineTags.setTextColor(primaryColor)
                timelineTags.setOnClickListener {
                    onTagClick?.invoke(tag)
                }
            } else {
                timelineTags.setOnClickListener(null)
            }

            timelineMenuBtn.applyColorFilter(cardText)
            timelineMenuBtn.setOnClickListener { anchor ->
                showCloudFilePopupMenu(anchor, file)
            }
        }
    }

    private fun showCloudFilePopupMenu(anchor: View, file: WebDavFile) {
        val popup = PopupMenu(activity, anchor)
        popup.menu.add(0, 1, 0, R.string.webdav_play)
        popup.menu.add(0, 2, 1, R.string.webdav_download_to_local)
        popup.menu.add(0, 3, 2, R.string.download_and_continue_recording)
        popup.menu.add(0, 4, 3, org.fossify.commons.R.string.rename)
        popup.menu.add(0, 5, 4, org.fossify.commons.R.string.delete)
        popup.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                1 -> listener.onCloudFilePlayed(file)
                2 -> listener.onCloudFileDownload(file)
                3 -> listener.onCloudFileContinueRecording(file)
                4 -> renameCloudFile(file)
                5 -> askConfirmDelete(listOf(file))
            }
            true
        }
        popup.show()
    }

    override fun onChange(position: Int) = items.getOrNull(position)?.sortTitle ?: ""
}
