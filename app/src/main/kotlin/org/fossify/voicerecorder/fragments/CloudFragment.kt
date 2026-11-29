package org.fossify.voicerecorder.fragments

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Context.RECEIVER_NOT_EXPORTED
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.widget.SeekBar
import androidx.annotation.OptIn
import androidx.core.graphics.ColorUtils
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.dialogs.ConfirmationDialog
import org.fossify.commons.dialogs.RadioGroupDialog
import org.fossify.commons.extensions.applyColorFilter
import org.fossify.commons.extensions.areSystemAnimationsEnabled
import org.fossify.commons.extensions.beVisibleIf
import org.fossify.commons.extensions.copyToClipboard
import org.fossify.commons.extensions.getColoredDrawableWithColor
import org.fossify.commons.extensions.getContrastColor
import org.fossify.commons.extensions.getFormattedDuration
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.showErrorToast
import org.fossify.commons.extensions.toast
import org.fossify.commons.extensions.updateTextColors
import org.fossify.commons.extensions.value
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.commons.helpers.isTiramisuPlus
import org.fossify.commons.models.RadioItem
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import org.fossify.commons.extensions.beGone
import org.fossify.commons.extensions.beVisible
import org.fossify.commons.extensions.getProperBackgroundColor
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.activities.AudioEditorActivity
import org.fossify.voicerecorder.activities.SimpleActivity
import org.fossify.voicerecorder.helpers.AudioEditEngine
import org.fossify.voicerecorder.helpers.TimelineWallpaperHelper
import org.fossify.voicerecorder.views.WaveformSeekBarView
import org.fossify.voicerecorder.views.OverviewWaveformBarView
import org.fossify.voicerecorder.adapters.CloudListItem
import org.fossify.voicerecorder.adapters.CloudRecordingsAdapter
import org.fossify.voicerecorder.databinding.FragmentCloudBinding
import org.fossify.voicerecorder.dialogs.WebDavConfigDialog
import org.fossify.voicerecorder.extensions.config
import org.fossify.voicerecorder.extensions.ensureStoragePermission
import org.fossify.voicerecorder.helpers.CloudDownloadHelper
import org.fossify.voicerecorder.helpers.DiagnosticLogger
import org.fossify.voicerecorder.helpers.RecordingFolderHelper
import org.fossify.voicerecorder.helpers.WebDavClient
import org.fossify.voicerecorder.models.Events
import org.fossify.voicerecorder.models.Recording
import org.fossify.voicerecorder.models.WebDavFile
import org.fossify.voicerecorder.receivers.BecomingNoisyReceiver
import org.fossify.voicerecorder.services.RecorderService
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.Stack
import kotlin.math.roundToInt

class CloudFragment(
    context: Context,
    attributeSet: AttributeSet
) : MyViewPagerFragment(context, attributeSet), CloudRecordingsAdapter.CloudRecordingsListener {

    companion object {
        private const val FAST_FORWARD_SKIP_MS = 10000L
        private const val PROGRESS_UPDATE_MS = 250L
    }

    private var player: ExoPlayer? = null
    private val progressHandler = Handler(Looper.getMainLooper())
    private var playedRecordingIDs = Stack<Int>()
    private var itemsIgnoringSearch = ArrayList<WebDavFile>()
    private var cloudTimelineTags = listOf<String>()
    private var currentCloudRelativePath = ""
    private var activeTagFilter: String? = null
    private var lastSearchQuery = ""
    private var prevViewMode = context.config.listViewMode
    private var hasWallpaperBackdrop = false
    private var bus: EventBus? = null
    private var playOnPreparation = true
    private var isCompleted = false
    private var isPlayerExpanded = false
    private var activeCloudFile: WebDavFile? = null
    private var usedFallbackDownload = false
    private lateinit var binding: FragmentCloudBinding

    private var becomingNoisyReceiver: BecomingNoisyReceiver? = null
    private var isReceiverRegistered = false

    private var isLoopAbActive = false
    private var loopStartMs = 0L
    private var loopEndMs = 0L

    private val progressRunnable = object : Runnable {
        override fun run() {
            val exo = player ?: return
            if (exo.isPlaying) {
                val posMs = exo.currentPosition.coerceAtLeast(0L)
                if (isLoopAbActive && loopEndMs - loopStartMs >= 300L && posMs >= loopEndMs) {
                    exo.seekTo(loopStartMs)
                    val sec = (loopStartMs / 1000.0).roundToInt()
                    updateCurrentProgress(sec)
                    binding.cloudPlayerProgressbar.progress = sec.coerceAtMost(binding.cloudPlayerProgressbar.max)
                    progressHandler.postDelayed(this, PROGRESS_UPDATE_MS)
                    return
                }
                val progress = (posMs / 1000.0).roundToInt()
                updateCurrentProgress(progress)
                binding.cloudPlayerProgressbar.progress =
                    progress.coerceAtMost(binding.cloudPlayerProgressbar.max)
                progressHandler.postDelayed(this, PROGRESS_UPDATE_MS)
            }
        }
    }

    override fun onFinishInflate() {
        super.onFinishInflate()
        binding = FragmentCloudBinding.bind(this)
    }

    override fun onResume() {
        setupColors()
        applySavedAudioOptions()
        refreshTimelineWallpaper(advanceCycle = false)
        if (prevViewMode != context.config.listViewMode) {
            prevViewMode = context.config.listViewMode
            if (context.config.isTimelineViewMode() && currentCloudRelativePath.isNotEmpty()) {
                activeTagFilter = currentCloudRelativePath.substringAfterLast('/')
                currentCloudRelativePath = ""
            }
            loadCloudFiles()
        } else {
            getCloudAdapter()?.updateTextColor(context.getProperTextColor())
        }
        updatePlayerDisplayMode()
        updateServerHeader()
    }

    override fun onDestroy() {
        unregisterNoisyAudioReceiver()
        progressHandler.removeCallbacks(progressRunnable)
        try {
            player?.stop()
            player?.release()
        } catch (_: Exception) {
        }
        player = null

        bus?.unregister(this)
        clearTempCache()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        bus = EventBus.getDefault()
        bus!!.register(this)
        setupColors()
        refreshTimelineWallpaper(advanceCycle = context.config.isTimelineViewMode())
        initExoPlayer()
        setupViews()
        applySavedAudioOptions()
        updateServerHeader()
        loadCloudFiles()
    }

    fun getCurrentCloudRelativePath(): String = currentCloudRelativePath

    fun navigateUpFolder(): Boolean {
        if (currentCloudRelativePath.isEmpty()) return false
        finishActMode()
        currentCloudRelativePath = currentCloudRelativePath.substringBeforeLast('/', "")
        loadCloudFiles()
        return true
    }

    override fun onCloudFilesChanged() {
        loadCloudFiles()
    }

    override fun onCloudFolderOpened(folder: WebDavFile) {
        finishActMode()
        currentCloudRelativePath = RecordingFolderHelper.combineRelative(
            currentCloudRelativePath,
            folder.title
        )
        loadCloudFiles()
    }

    override fun onCloudFilePlayed(file: WebDavFile) {
        playCloudFile(file, true)
        if (playedRecordingIDs.isEmpty() || playedRecordingIDs.peek() != file.id) {
            playedRecordingIDs.push(file.id)
        }
    }

    override fun onCloudFileDeleted(deletedUrls: Set<String>) {
        if (activeCloudFile != null && deletedUrls.contains(activeCloudFile?.url)) {
            stopAndResetPlayer()
        }
    }

    override fun onCloudFileDownload(file: WebDavFile) {
        val activity = context as? SimpleActivity ?: return
        activity.ensureStoragePermission { granted ->
            if (!granted) {
                activity.toast(org.fossify.commons.R.string.no_storage_permissions)
                return@ensureStoragePermission
            }
            activity.toast(R.string.webdav_downloading)
            CloudDownloadHelper.downloadCloudFileToLocal(activity, file) { result ->
                activity.runOnUiThread {
                    result.onSuccess { localRec ->
                        activity.toast(activity.getString(R.string.webdav_download_success, localRec.title))
                    }.onFailure { err ->
                        DiagnosticLogger.logError(activity, "CloudFragment", "Error descargando '${file.title}'", err)
                        val msg = err.localizedMessage ?: err.javaClass.simpleName
                        activity.toast(activity.getString(R.string.webdav_download_failed, msg))
                    }
                }
            }
        }
    }

    override fun onCloudFileDownloadBatch(files: List<WebDavFile>) {
        if (files.isEmpty()) return
        val activity = context as? SimpleActivity ?: return
        activity.ensureStoragePermission { granted ->
            if (!granted) {
                activity.toast(org.fossify.commons.R.string.no_storage_permissions)
                return@ensureStoragePermission
            }
            activity.toast(R.string.webdav_downloading)
            CloudDownloadHelper.downloadCloudFilesBatch(activity, files) { count, lastErr ->
                activity.runOnUiThread {
                    if (count > 0 && lastErr == null) {
                        val label = if (count == 1) files.first().title else "$count"
                        activity.toast(activity.getString(R.string.webdav_download_success, label))
                    } else if (lastErr != null) {
                        activity.toast(activity.getString(R.string.webdav_download_failed, lastErr))
                    }
                }
            }
        }
    }

    override fun onCloudFileContinueRecording(file: WebDavFile) {
        val activity = context as? SimpleActivity ?: return
        activity.ensureStoragePermission { granted ->
            if (!granted) {
                activity.toast(org.fossify.commons.R.string.no_storage_permissions)
                return@ensureStoragePermission
            }
            if (RecorderService.isRunning) {
                ConfirmationDialog(
                    activity = activity,
                    messageId = R.string.replace_active_recording_confirmation,
                    positive = R.string.discard,
                    negative = org.fossify.commons.R.string.cancel
                ) {
                    performDownloadAndContinue(activity, file)
                }
            } else {
                performDownloadAndContinue(activity, file)
            }
        }
    }

    private fun performDownloadAndContinue(activity: SimpleActivity, file: WebDavFile) {
        activity.toast(R.string.webdav_downloading)
        CloudDownloadHelper.downloadCloudFileToLocal(activity, file) { result ->
            activity.runOnUiThread {
                result.onSuccess { localRec: Recording ->
                    pausePlayback()
                    EventBus.getDefault().post(Events.ContinueRecordingRequested(localRec))
                }.onFailure { err ->
                    val msg = err.localizedMessage ?: err.javaClass.simpleName
                    activity.toast(activity.getString(R.string.webdav_download_failed, msg))
                }
            }
        }
    }

    private fun setupViews() {
        binding.cloudBackBtn.setOnClickListener {
            navigateUpFolder()
        }

        binding.cloudConfigureBtn.setOnClickListener {
            val activity = context as? BaseSimpleActivity ?: return@setOnClickListener
            WebDavConfigDialog(activity)
        }

        binding.cloudSettingsBtn.setOnClickListener {
            val activity = context as? BaseSimpleActivity ?: return@setOnClickListener
            WebDavConfigDialog(activity)
        }

        binding.cloudRefreshBtn.setOnClickListener {
            loadCloudFiles()
        }

        binding.cloudSwipeRefresh.setOnRefreshListener {
            loadCloudFiles()
        }

        binding.cloudMiniBar.setOnClickListener {
            isPlayerExpanded = true
            updatePlayerDisplayMode()
        }

        binding.cloudMiniPlayPauseBtn.setOnClickListener {
            if (activeCloudFile == null && (playedRecordingIDs.empty() || binding.cloudPlayerProgressbar.max == 0)) {
                binding.cloudNextBtn.callOnClick()
            } else {
                togglePlayPause()
            }
        }

        binding.cloudCollapseBtn.setOnClickListener {
            isPlayerExpanded = false
            updatePlayerDisplayMode()
        }

        binding.cloudHideBtn.setOnClickListener {
            hidePlayerBar()
        }

        binding.cloudPlayPauseBtn.setOnClickListener {
            if (playedRecordingIDs.empty() || binding.cloudPlayerProgressbar.max == 0) {
                binding.cloudNextBtn.callOnClick()
            } else {
                togglePlayPause()
            }
        }

        binding.cloudPlayerProgressCurrent.setOnClickListener {
            skip(false)
        }

        binding.cloudPlayerProgressMax.setOnClickListener {
            skip(true)
        }

        binding.cloudPreviousBtn.setOnClickListener {
            if (playedRecordingIDs.isEmpty()) {
                return@setOnClickListener
            }

            val adapter = getCloudAdapter() ?: return@setOnClickListener
            val playable = adapter.getPlayableFiles()
            var wantedId = playedRecordingIDs.pop()
            if (wantedId == adapter.currRecordingId && !playedRecordingIDs.isEmpty()) {
                wantedId = playedRecordingIDs.pop()
            }

            val prevIndex = playable.indexOfFirst { it.id == wantedId }
            val prevFile = playable.getOrNull(prevIndex) ?: return@setOnClickListener
            playCloudFile(prevFile, true)
        }

        binding.cloudPlayerTitle.setOnLongClickListener {
            if (binding.cloudPlayerTitle.value.isNotEmpty()) {
                context.copyToClipboard(binding.cloudPlayerTitle.value)
            }
            true
        }

        binding.cloudNextBtn.setOnClickListener {
            val adapter = getCloudAdapter() ?: return@setOnClickListener
            val playable = adapter.getPlayableFiles()
            if (playable.isEmpty()) {
                return@setOnClickListener
            }

            val oldIndex = playable.indexOfFirst { it.id == adapter.currRecordingId }
            val newIndex = (oldIndex + 1) % playable.size
            val newFile = playable.getOrNull(newIndex) ?: return@setOnClickListener
            playCloudFile(newFile, true)
            playedRecordingIDs.push(newFile.id)
        }

        binding.cloudPlaybackSpeedBtn.setOnClickListener {
            showPlaybackSpeedDialog()
        }

        binding.cloudSkipSilenceBtn.setOnClickListener {
            val newValue = !context.config.skipSilenceEnabled
            context.config.skipSilenceEnabled = newValue
            player?.skipSilenceEnabled = newValue
            updateExtraControlStyles()
        }

        binding.cloudLoopAbBtn.setOnClickListener {
            toggleBottomLoopAb()
        }

        binding.cloudSetABtn.setOnClickListener {
            val posMs = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
            val totalMs = (binding.cloudPlayerProgressbar.max * 1000L).coerceAtLeast(loopStartMs + 500L)
            loopStartMs = posMs.coerceIn(0L, (loopEndMs - 300L).coerceAtLeast(0L))
            if (loopEndMs <= loopStartMs) {
                loopEndMs = totalMs.coerceAtLeast(loopStartMs + 500L)
            }
            updateLoopAbUi()
        }

        binding.cloudSetBBtn.setOnClickListener {
            val posMs = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
            val totalMs = (binding.cloudPlayerProgressbar.max * 1000L).coerceAtLeast(loopStartMs + 300L)
            loopEndMs = posMs.coerceIn((loopStartMs + 300L).coerceAtMost(totalMs), totalMs)
            updateLoopAbUi()
        }

        binding.cloudClearAbBtn.setOnClickListener {
            isLoopAbActive = false
            updateLoopAbUi()
            updateExtraControlStyles()
        }

        binding.cloudEditCurrentBtn.setOnClickListener {
            val file = activeCloudFile ?: return@setOnClickListener
            pausePlayback()
            val activity = context as? SimpleActivity ?: return@setOnClickListener
            activity.toast(R.string.preparing_cloud_editor)
            CloudDownloadHelper.downloadCloudFileToLocal(activity, file) { res ->
                activity.runOnUiThread {
                    res.onSuccess { localRec ->
                        AudioEditorActivity.startForCloud(
                            context = activity,
                            title = file.title,
                            localFilePath = localRec.path,
                            cloudUploadUrl = file.url,
                            openInEditor = true
                        )
                    }.onFailure { err ->
                        activity.toast(activity.getString(R.string.webdav_download_failed, err.localizedMessage ?: ""))
                    }
                }
            }
        }
    }

    private fun toggleBottomLoopAb() {
        val file = activeCloudFile ?: return
        val totalMs = (binding.cloudPlayerProgressbar.max * 1000L).coerceAtLeast(1000L)
        isLoopAbActive = !isLoopAbActive
        if (isLoopAbActive) {
            val curMs = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
            loopStartMs = curMs.coerceIn(0L, (totalMs - 600L).coerceAtLeast(0L))
            loopEndMs = (loopStartMs + minOf(10_000L, totalMs - loopStartMs))
                .coerceAtLeast(loopStartMs + 400L)
                .coerceAtMost(totalMs)
        }
        updateLoopAbUi()
        updateExtraControlStyles()
    }

    private fun updateLoopAbUi() {
        binding.cloudAbLoopBar.beVisibleIf(isLoopAbActive && activeCloudFile != null)
        if (isLoopAbActive) {
            val aStr = (loopStartMs / 1000.0).roundToInt().getFormattedDuration()
            val bStr = (loopEndMs / 1000.0).roundToInt().getFormattedDuration()
            binding.cloudAbLoopLabel.text = context.getString(R.string.loop_active_range, aStr, bStr)
            binding.cloudPlayerProgressbar.setLoopRange(true, loopStartMs.toFloat() / (binding.cloudPlayerProgressbar.max * 1000L).coerceAtLeast(1L), loopEndMs.toFloat() / (binding.cloudPlayerProgressbar.max * 1000L).coerceAtLeast(1L))
        } else {
            binding.cloudPlayerProgressbar.setLoopRange(false, 0f, 1f)
        }
    }

    private fun showPlaybackSpeedDialog() {
        val activity = context as? BaseSimpleActivity ?: return
        val cfg = context.config
        val items = (10..20).map { tenths ->
            RadioItem(tenths, cfg.getPlaybackSpeedLabel(tenths))
        } as ArrayList

        RadioGroupDialog(
            activity = activity,
            items = items,
            checkedItemId = cfg.playbackSpeedTenths,
            titleId = R.string.playback_speed
        ) { selected ->
            val tenths = selected as Int
            cfg.playbackSpeedTenths = tenths
            player?.setPlaybackSpeed(cfg.getPlaybackSpeed())
            updateExtraControlStyles()
        }
    }

    private fun applySavedAudioOptions() {
        val cfg = context.config
        player?.setPlaybackSpeed(cfg.getPlaybackSpeed())
        player?.skipSilenceEnabled = cfg.skipSilenceEnabled
        updateExtraControlStyles()
    }

    private fun updateExtraControlStyles() {
        val cfg = context.config
        val properPrimaryColor = context.getProperPrimaryColor()
        val properTextColor = context.getProperTextColor()

        binding.cloudPlaybackSpeedBtn.apply {
            text = cfg.getPlaybackSpeedLabel()
            contentDescription = "${context.getString(R.string.playback_speed)}: ${cfg.getPlaybackSpeedLabel()}"
            val bg = ColorUtils.setAlphaComponent(properPrimaryColor, 38)
            backgroundTintList = ColorStateList.valueOf(bg)
            setTextColor(properTextColor)
            iconTint = ColorStateList.valueOf(properTextColor)
        }

        val skipActive = cfg.skipSilenceEnabled
        binding.cloudSkipSilenceBtn.apply {
            if (skipActive) {
                val contrast = properPrimaryColor.getContrastColor()
                backgroundTintList = ColorStateList.valueOf(properPrimaryColor)
                setTextColor(contrast)
                iconTint = ColorStateList.valueOf(contrast)
            } else {
                val bg = ColorUtils.setAlphaComponent(properPrimaryColor, 38)
                backgroundTintList = ColorStateList.valueOf(bg)
                setTextColor(properTextColor)
                iconTint = ColorStateList.valueOf(properTextColor)
            }
        }

        binding.cloudLoopAbBtn.apply {
            if (isLoopAbActive) {
                val contrast = properPrimaryColor.getContrastColor()
                backgroundTintList = ColorStateList.valueOf(properPrimaryColor)
                setTextColor(contrast)
                iconTint = ColorStateList.valueOf(contrast)
            } else {
                val bg = ColorUtils.setAlphaComponent(properPrimaryColor, 38)
                backgroundTintList = ColorStateList.valueOf(bg)
                setTextColor(properTextColor)
                iconTint = ColorStateList.valueOf(properTextColor)
            }
        }

        binding.cloudEditCurrentBtn.apply {
            val bg = ColorUtils.setAlphaComponent(properPrimaryColor, 38)
            backgroundTintList = ColorStateList.valueOf(bg)
            setTextColor(properTextColor)
            iconTint = ColorStateList.valueOf(properPrimaryColor)
        }

        binding.cloudAbLoopLabel.setTextColor(properPrimaryColor)
        val abPillBg = ColorStateList.valueOf(ColorUtils.setAlphaComponent(properPrimaryColor, 30))
        binding.cloudSetABtn.setTextColor(properPrimaryColor)
        binding.cloudSetBBtn.setTextColor(properPrimaryColor)
        binding.cloudClearAbBtn.setTextColor(properTextColor)
        binding.cloudSetABtn.backgroundTintList = abPillBg
        binding.cloudSetBBtn.backgroundTintList = abPillBg
        binding.cloudClearAbBtn.backgroundTintList = ColorStateList.valueOf(ColorUtils.setAlphaComponent(properTextColor, 22))
    }

    private fun updateServerHeader() {
        val config = context.config
        val inSubfolder = !config.isTimelineViewMode() &&
            config.isWebDavConfigured() &&
            currentCloudRelativePath.isNotEmpty()
        binding.cloudBackBtn.beVisibleIf(inSubfolder)
        binding.cloudServerStatus.text = when {
            !config.isWebDavConfigured() -> context.getString(R.string.webdav_not_configured)
            inSubfolder -> currentCloudRelativePath.replace("/", " / ")
            else -> config.webDavUrl
        }
    }

    private fun loadCloudFiles() {
        updateServerHeader()
        val config = context.config
        if (!config.isWebDavConfigured()) {
            currentCloudRelativePath = ""
            activeTagFilter = null
            cloudTimelineTags = emptyList()
            binding.cloudTagFilterScroll.beGone()
            binding.cloudLoadingIndicator.hide()
            binding.cloudSwipeRefresh.isRefreshing = false
            itemsIgnoringSearch = arrayListOf()
            binding.cloudSwipeRefresh.beVisibleIf(false)
            binding.cloudPlaceholderWrapper.beVisibleIf(true)
            binding.cloudPlaceholder.text = context.getString(R.string.webdav_not_configured)
            binding.cloudConfigureBtn.beVisibleIf(true)
            getCloudAdapter()?.updateItems(arrayListOf())
            stopAndResetPlayer()
            return
        }

        binding.cloudPlaceholderWrapper.beVisibleIf(false)
        if (itemsIgnoringSearch.isEmpty() && !binding.cloudSwipeRefresh.isRefreshing) {
            binding.cloudLoadingIndicator.show()
        }

        val isTimeline = config.isTimelineViewMode()
        val dirUrl = if (isTimeline) {
            config.webDavUrl
        } else {
            WebDavClient.buildDirectoryUrl(config.webDavUrl, currentCloudRelativePath)
                ?: config.webDavUrl
        }
        val user = config.webDavUsername
        val pass = config.webDavPassword

        ensureBackgroundThread {
            if (isTimeline) {
                val res = WebDavClient.listCloudTimelineRecursive(dirUrl, user, pass)
                (context as? Activity)?.runOnUiThread {
                    binding.cloudLoadingIndicator.hide()
                    binding.cloudSwipeRefresh.isRefreshing = false
                    res.onSuccess { listing ->
                        itemsIgnoringSearch = listing.files
                        cloudTimelineTags = listing.folderTags
                        rebuildDisplayedCloudItems()
                    }.onFailure { error ->
                        handleCloudLoadFailure(error)
                    }
                }
            } else {
                val result = WebDavClient.listCloudDirectory(dirUrl, user, pass)
                (context as? Activity)?.runOnUiThread {
                    binding.cloudLoadingIndicator.hide()
                    binding.cloudSwipeRefresh.isRefreshing = false
                    result.onSuccess { files ->
                        itemsIgnoringSearch = files
                        cloudTimelineTags = emptyList()
                        rebuildDisplayedCloudItems()
                    }.onFailure { error ->
                        handleCloudLoadFailure(error)
                    }
                }
            }
        }
    }

    private fun handleCloudLoadFailure(error: Throwable) {
        DiagnosticLogger.logError(context, "CloudFragment", "Error listando directorio WebDAV", error)
        val reason = error.localizedMessage ?: error.javaClass.simpleName
        if (itemsIgnoringSearch.isEmpty()) {
            binding.cloudSwipeRefresh.beVisibleIf(false)
            binding.cloudPlaceholderWrapper.beVisibleIf(true)
            binding.cloudPlaceholder.text =
                context.getString(R.string.webdav_load_failed, reason)
            binding.cloudConfigureBtn.beVisibleIf(true)
        } else {
            context.toast(context.getString(R.string.webdav_load_failed, reason))
        }
    }

    private fun rebuildDisplayedCloudItems() {
        updateServerHeader()
        updateCloudTagFilterBar()
        val isTimeline = context.config.isTimelineViewMode()
        val filtered = itemsIgnoringSearch.filter { file ->
            if (isTimeline && file.isDirectory) return@filter false
            val matchesSearch = lastSearchQuery.isBlank() ||
                file.title.contains(lastSearchQuery, true) ||
                (file.folderTag?.contains(lastSearchQuery, true) == true)
            val tag = activeTagFilter
            val matchesTag = !isTimeline || tag.isNullOrBlank() ||
                file.folderTag.equals(tag, ignoreCase = true)
            matchesSearch && matchesTag
        }

        val listItems = buildCloudListItems(filtered, isTimeline)
        setupAdapter(listItems)
    }

    private fun buildCloudListItems(
        source: List<WebDavFile>,
        isTimeline: Boolean
    ): ArrayList<CloudListItem> {
        val list = ArrayList<CloudListItem>(source.size + 4)
        if (!isTimeline) {
            source.forEach { file ->
                if (file.isDirectory) {
                    list.add(CloudListItem.FolderItem(file))
                } else {
                    list.add(CloudListItem.FileItem(file))
                }
            }
            return list
        }

        val locale = Locale.getDefault()
        val nowCal = Calendar.getInstance()
        val currentYear = nowCal.get(Calendar.YEAR)
        val monthSameYearFmt = SimpleDateFormat("MMMM", locale)
        val monthOtherYearFmt = SimpleDateFormat("MMMM yyyy", locale)
        val dayMonthFmt = SimpleDateFormat("d MMM", locale)
        val cal = Calendar.getInstance()

        var lastMonthKey: String? = null
        val sorted = source.filter { !it.isDirectory }
            .sortedWith(compareByDescending<WebDavFile> { it.lastModified }.thenByDescending { it.title })

        for (file in sorted) {
            val ts = file.lastModified
            val monthKey: String
            val prettyMonth: String
            val dateLabel: String

            if (ts > 0L) {
                cal.timeInMillis = ts
                val year = cal.get(Calendar.YEAR)
                val monthIdx = cal.get(Calendar.MONTH)
                monthKey = "$year-$monthIdx"
                val rawMonth = if (year == currentYear) {
                    monthSameYearFmt.format(Date(ts))
                } else {
                    monthOtherYearFmt.format(Date(ts))
                }
                prettyMonth = rawMonth.replaceFirstChar {
                    if (it.isLowerCase()) it.titlecase(locale) else it.toString()
                }
                dateLabel = formatTimelineDateLabel(ts, dayMonthFmt)
            } else {
                monthKey = "cloud"
                prettyMonth = context.getString(R.string.timeline_cloud_recordings)
                dateLabel = "—"
            }

            if (monthKey != lastMonthKey) {
                lastMonthKey = monthKey
                list.add(CloudListItem.TimelineMonthItem(prettyMonth, prettyMonth))
            }
            list.add(CloudListItem.TimelineFileItem(file, dateLabel))
        }
        return list
    }

    private fun formatTimelineDateLabel(timestampMs: Long, dayMonthFmt: SimpleDateFormat): String {
        if (DateUtils.isToday(timestampMs)) {
            return context.getString(R.string.timeline_today)
        }
        val yesterdayMs = timestampMs + DateUtils.DAY_IN_MILLIS
        if (DateUtils.isToday(yesterdayMs)) {
            return context.getString(R.string.timeline_yesterday)
        }
        return dayMonthFmt.format(Date(timestampMs)).trimEnd('.')
    }

    private fun updateCloudTagFilterBar() {
        val isTimeline = context.config.isTimelineViewMode()
        if (!isTimeline || !context.config.isWebDavConfigured() || lastSearchQuery.isNotBlank()) {
            binding.cloudTagFilterScroll.beGone()
            return
        }

        val allTags = linkedSetOf<String>()
        cloudTimelineTags.forEach { if (it.isNotBlank()) allTags.add(it) }
        itemsIgnoringSearch.forEach { file ->
            file.folderTag?.takeIf { it.isNotBlank() }?.let { allTags.add(it) }
        }
        activeTagFilter?.takeIf { it.isNotBlank() }?.let { allTags.add(it) }

        if (allTags.isEmpty()) {
            binding.cloudTagFilterScroll.beGone()
            return
        }

        val sortedTags = allTags.sortedBy { it.lowercase(Locale.getDefault()) }
        binding.cloudTagFilterScroll.beVisible()
        val container = binding.cloudTagFilterContainer
        container.removeAllViews()

        val density = resources.displayMetrics.density
        val primaryColor = context.getProperPrimaryColor()
        val textColor = context.getProperTextColor()
        val bgColor = context.getProperBackgroundColor()

        fun addChip(label: String, tagValue: String?) {
            val selected = (tagValue == null && activeTagFilter == null) ||
                (tagValue != null && tagValue.equals(activeTagFilter, ignoreCase = true))
            val chip = TextView(context).apply {
                text = label
                textSize = 12.5f
                isSingleLine = true
                gravity = Gravity.CENTER
                minHeight = (36 * density).toInt()
                setPadding((12 * density).toInt(), (6 * density).toInt(), (12 * density).toInt(), (6 * density).toInt())
                val fill = if (selected) {
                    primaryColor
                } else if (hasWallpaperBackdrop) {
                    ColorUtils.setAlphaComponent(Color.BLACK, 150)
                } else {
                    ColorUtils.blendARGB(bgColor, textColor, 0.10f)
                }
                val fg = if (selected) {
                    primaryColor.getContrastColor()
                } else if (hasWallpaperBackdrop) {
                    Color.WHITE
                } else {
                    textColor
                }
                setTextColor(fg)
                background = GradientDrawable().apply {
                    cornerRadius = 18f * density
                    setColor(fill)
                    if (!selected && hasWallpaperBackdrop) {
                        setStroke((1 * density).toInt(), ColorUtils.setAlphaComponent(Color.WHITE, 90))
                    }
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = (8 * density).toInt()
                }
                setOnClickListener {
                    activeTagFilter = if (tagValue == null || tagValue.equals(activeTagFilter, ignoreCase = true)) {
                        null
                    } else {
                        tagValue
                    }
                    rebuildDisplayedCloudItems()
                }
            }
            container.addView(chip)
        }

        addChip(context.getString(R.string.timeline_tags_all), null)
        sortedTags.forEach { tag -> addChip("#$tag", tag) }
    }

    private fun setupAdapter(listItems: ArrayList<CloudListItem>) {
        binding.cloudSwipeRefresh.beVisibleIf(listItems.isNotEmpty())
        binding.cloudPlaceholderWrapper.beVisibleIf(listItems.isEmpty())
        binding.cloudConfigureBtn.beVisibleIf(false)

        if (listItems.isEmpty()) {
            val stringId = if (lastSearchQuery.isEmpty() && activeTagFilter == null) {
                R.string.webdav_no_cloud_recordings
            } else {
                org.fossify.commons.R.string.no_items_found
            }
            binding.cloudPlaceholder.text = context.getString(stringId)
        }

        val adapter = getCloudAdapter()
        if (adapter == null) {
            CloudRecordingsAdapter(
                activity = context as SimpleActivity,
                items = listItems,
                listener = this,
                recyclerView = binding.cloudRecordingsList,
                onTagClick = { tag ->
                    activeTagFilter = if (tag.equals(activeTagFilter, ignoreCase = true)) null else tag
                    rebuildDisplayedCloudItems()
                }
            ) {
                val clicked = it as WebDavFile
                if (clicked.isDirectory) {
                    onCloudFolderOpened(clicked)
                } else {
                    playCloudFile(clicked, true)
                    if (playedRecordingIDs.isEmpty() || playedRecordingIDs.peek() != clicked.id) {
                        playedRecordingIDs.push(clicked.id)
                    }
                }
            }.apply {
                updateHasWallpaperBackdrop(hasWallpaperBackdrop)
                binding.cloudRecordingsList.adapter = this
            }

            if (context.areSystemAnimationsEnabled) {
                binding.cloudRecordingsList.scheduleLayoutAnimation()
            }
        } else {
            adapter.updateHasWallpaperBackdrop(hasWallpaperBackdrop)
            adapter.updateItems(listItems)
        }
    }

    private fun initExoPlayer() {
        player = ExoPlayer.Builder(context)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
            .apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                        .build(),
                    true
                )
                setPlaybackSpeed(context.config.getPlaybackSpeed())
                skipSilenceEnabled = context.config.skipSilenceEnabled

                addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        when (playbackState) {
                            Player.STATE_READY -> {
                                isCompleted = false
                                val durMs = duration
                                if (durMs > 0L && durMs != C.TIME_UNSET) {
                                    val durationSec = (durMs / 1000.0).roundToInt().coerceAtLeast(0)
                                    binding.cloudPlayerProgressbar.max = durationSec
                                    binding.cloudPlayerProgressMax.text = durationSec.getFormattedDuration()
                                    val curSec = (currentPosition.coerceAtLeast(0L) / 1000.0).roundToInt()
                                    updateCurrentProgress(curSec)
                                }
                                if (playOnPreparation) {
                                    playOnPreparation = false
                                    resumePlayback()
                                }
                            }

                            Player.STATE_ENDED -> {
                                isCompleted = true
                                progressHandler.removeCallbacks(progressRunnable)
                                unregisterNoisyAudioReceiver()
                                binding.cloudPlayerProgressbar.progress = binding.cloudPlayerProgressbar.max
                                updateCurrentProgress(binding.cloudPlayerProgressbar.max)
                                updatePlayPauseIcons(false)
                            }
                        }
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        updatePlayPauseIcons(isPlaying)
                        progressHandler.removeCallbacks(progressRunnable)
                        if (isPlaying) {
                            progressHandler.post(progressRunnable)
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        val file = activeCloudFile
                        if (file != null && !usedFallbackDownload) {
                            usedFallbackDownload = true
                            fallbackStreamFromCache(file)
                        } else {
                            context.showErrorToast(error)
                            updatePlayPauseIcons(false)
                        }
                    }
                })
            }
    }

    @OptIn(UnstableApi::class)
    private fun playCloudFile(file: WebDavFile, playOnPrepared: Boolean) {
        if (binding.cloudPlayerControlsWrapper.visibility != View.VISIBLE) {
            isPlayerExpanded = false
        }
        activeCloudFile = file
        usedFallbackDownload = false
        isCompleted = false
        isLoopAbActive = false
        loopStartMs = 0L
        loopEndMs = 0L
        binding.cloudMiniTitle.text = file.title
        val dayMonthFmt = SimpleDateFormat("d MMM", Locale.getDefault())
        binding.cloudMiniDate.text = if (file.lastModified > 0L) {
            formatTimelineDateLabel(file.lastModified, dayMonthFmt)
        } else {
            "—"
        }
        binding.cloudPlayerControlsWrapper.beVisible()
        updatePlayerDisplayMode()
        updateLoopAbUi()
        updateExtraControlStyles()
        resetProgress(file.title)
        getCloudAdapter()?.updateCurrentRecording(file.id)
        playOnPreparation = playOnPrepared

        val config = context.config
        val headers = WebDavClient.authHeaders(config.webDavUsername, config.webDavPassword)

        val exo = player ?: return
        try {
            exo.stop()
            exo.setPlaybackSpeed(config.getPlaybackSpeed())
            exo.skipSilenceEnabled = config.skipSilenceEnabled

            val httpFactory = DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setDefaultRequestProperties(headers)
            val dataSourceFactory = DefaultDataSource.Factory(context, httpFactory)
            val mediaSource = ProgressiveMediaSource.Factory(dataSourceFactory)
                .createMediaSource(MediaItem.fromUri(file.url.toUri()))

            exo.setMediaSource(mediaSource)
            exo.prepare()
        } catch (_: Exception) {
            usedFallbackDownload = true
            fallbackStreamFromCache(file)
            return
        }

        updatePlayPauseIcons(playOnPreparation)
        setupSeekBarListener()

        ensureBackgroundThread {
            val peaks = AudioEditEngine.extractQuickWaveformPeaks(context, file.url)
            (context as? Activity)?.runOnUiThread {
                if (activeCloudFile?.id == file.id) {
                    binding.cloudPlayerProgressbar.setWavePeaks(peaks)
                }
            }
        }
    }

    private fun fallbackStreamFromCache(file: WebDavFile) {
        val config = context.config
        val username = config.webDavUsername
        val password = config.webDavPassword
        val cacheDir = File(context.cacheDir, "webdav_stream")
        val safeName = "${file.id}_${file.title.replace(Regex("[^A-Za-z0-9._-]"), "_")}"
        val tempFile = File(cacheDir, safeName)

        ensureBackgroundThread {
            val result = if (tempFile.exists() && tempFile.length() > 0L) {
                Result.success(tempFile)
            } else {
                WebDavClient.downloadToFile(file.url, username, password, tempFile)
            }

            (context as? Activity)?.runOnUiThread {
                if (activeCloudFile?.id != file.id) return@runOnUiThread
                result.onSuccess { localCache ->
                    try {
                        player?.apply {
                            stop()
                            setPlaybackSpeed(config.getPlaybackSpeed())
                            skipSilenceEnabled = config.skipSilenceEnabled
                            setMediaItem(MediaItem.fromUri(localCache.toUri()))
                            prepare()
                        }
                        setupSeekBarListener()
                    } catch (e: Exception) {
                        DiagnosticLogger.logError(context, "CloudFragment", "Error reproduciendo audio en la nube desde caché", e)
                        context.showErrorToast(e)
                        updatePlayPauseIcons(false)
                    }
                }.onFailure { error ->
                    DiagnosticLogger.logError(context, "CloudFragment", "Error descargando audio para reproducción", error)
                    context.showErrorToast(error as? Exception ?: Exception(error))
                    updatePlayPauseIcons(false)
                }
            }
        }
    }

    private fun setupSeekBarListener() {
        binding.cloudPlayerProgressbar.setOnWaveformSeekListener(object : WaveformSeekBarView.OnWaveformSeekListener {
            override fun onProgressChanged(progress: Int, fromUser: Boolean) {
                if (fromUser && !playedRecordingIDs.isEmpty()) {
                    isCompleted = false
                    player?.seekTo(progress * 1000L)
                    updateCurrentProgress(progress)
                    resumePlayback()
                }
            }

            override fun onStartTrackingTouch() {}
            override fun onStopTrackingTouch() {}
        })
    }

    @SuppressLint("DiscouragedApi")
    private fun setupProgressTimer() {
        progressHandler.removeCallbacks(progressRunnable)
        progressHandler.post(progressRunnable)
    }

    private fun updateCurrentProgress(seconds: Int) {
        val currentStr = seconds.getFormattedDuration()
        binding.cloudPlayerProgressCurrent.text = currentStr
        val maxSec = binding.cloudPlayerProgressbar.max.coerceAtLeast(seconds)
        binding.cloudMiniTime.text = "$currentStr / ${maxSec.getFormattedDuration()}"
    }

    private fun resetProgress(title: String?) {
        binding.cloudPlayerProgressbar.progress = 0
        binding.cloudPlayerProgressbar.max = 0
        binding.cloudPlayerTitle.text = title ?: ""
        binding.cloudMiniTitle.text = title ?: ""
        binding.cloudPlayerProgressMax.text = 0.getFormattedDuration()
        updateCurrentProgress(0)
    }

    private fun hidePlayerBar() {
        stopAndResetPlayer()
    }

    private fun stopAndResetPlayer() {
        progressHandler.removeCallbacks(progressRunnable)
        unregisterNoisyAudioReceiver()
        try {
            player?.stop()
            player?.clearMediaItems()
        } catch (_: Exception) {
        }
        isCompleted = false
        activeCloudFile = null
        isLoopAbActive = false
        isPlayerExpanded = false
        getCloudAdapter()?.updateCurrentRecording(0)
        resetProgress(null)
        updatePlayPauseIcons(false)
        binding.cloudPlayerControlsWrapper.beGone()
    }

    private fun updatePlayerDisplayMode() {
        val hasTrack = activeCloudFile != null
        binding.cloudMiniBar.beVisibleIf(hasTrack && !isPlayerExpanded)
        binding.cloudExpandedContainer.beVisibleIf(hasTrack && isPlayerExpanded)

        val isTimeline = context.config.isTimelineViewMode()
        binding.cloudMiniTimelineSlot.beVisibleIf(isTimeline)
        binding.cloudMiniListIcon.beVisibleIf(!isTimeline)
        updateMiniTimelineDot(getIsPlaying())
    }

    private fun updateMiniTimelineDot(isPlaying: Boolean) {
        val density = resources.displayMetrics.density
        val primaryColor = context.getProperPrimaryColor()
        val textColor = context.getProperTextColor()
        binding.cloudMiniDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (isPlaying) primaryColor else Color.WHITE)
            setStroke((2.5f * density).roundToInt().coerceAtLeast(2), ColorUtils.setAlphaComponent(textColor, 95))
        }
    }

    fun onSearchTextChanged(text: String) {
        lastSearchQuery = text
        if (context.config.isWebDavConfigured()) {
            rebuildDisplayedCloudItems()
        }
    }

    private fun togglePlayPause() {
        if (getIsPlaying()) {
            pausePlayback()
        } else {
            resumePlayback()
        }
    }

    private fun pausePlayback() {
        unregisterNoisyAudioReceiver()
        try {
            player?.pause()
        } catch (_: Exception) {
        }
        updatePlayPauseIcons(false)
        progressHandler.removeCallbacks(progressRunnable)
    }

    private fun resumePlayback() {
        val exo = player ?: return
        if (isCompleted || exo.playbackState == Player.STATE_ENDED) {
            isCompleted = false
            exo.seekTo(0L)
        }
        registerNoisyAudioReceiver()
        try {
            exo.setPlaybackSpeed(context.config.getPlaybackSpeed())
            exo.skipSilenceEnabled = context.config.skipSilenceEnabled
            exo.play()
        } catch (_: Exception) {
            return
        }
        updatePlayPauseIcons(true)
        setupProgressTimer()
    }

    private fun updatePlayPauseIcons(isPlaying: Boolean) {
        binding.cloudPlayPauseBtn.setImageDrawable(getToggleButtonIcon(isPlaying))
        val miniDrawable = if (isPlaying) {
            org.fossify.commons.R.drawable.ic_pause_vector
        } else {
            org.fossify.commons.R.drawable.ic_play_vector
        }
        val miniColor = if (isPlaying) context.getProperPrimaryColor() else context.getProperTextColor()
        binding.cloudMiniPlayPauseBtn.setImageDrawable(
            resources.getColoredDrawableWithColor(miniDrawable, miniColor)
        )
        updateMiniTimelineDot(isPlaying)
    }

    private fun getToggleButtonIcon(isPlaying: Boolean): Drawable {
        val drawable = if (isPlaying) {
            org.fossify.commons.R.drawable.ic_pause_vector
        } else {
            org.fossify.commons.R.drawable.ic_play_vector
        }

        return resources.getColoredDrawableWithColor(
            drawableId = drawable,
            color = context.getProperPrimaryColor().getContrastColor()
        )
    }

    private fun skip(forward: Boolean) {
        if (playedRecordingIDs.empty()) {
            return
        }

        val exo = player ?: return
        val curr = exo.currentPosition.coerceAtLeast(0L)
        val total = exo.duration.takeIf { it > 0L && it != C.TIME_UNSET } ?: Long.MAX_VALUE
        var newProgress = if (forward) curr + FAST_FORWARD_SKIP_MS else curr - FAST_FORWARD_SKIP_MS
        newProgress = newProgress.coerceIn(0L, total)

        isCompleted = false
        exo.seekTo(newProgress)
        resumePlayback()
    }

    private fun getIsPlaying(): Boolean {
        return try {
            player?.isPlaying == true
        } catch (_: Exception) {
            false
        }
    }

    private fun getCloudAdapter() = binding.cloudRecordingsList.adapter as? CloudRecordingsAdapter

    private fun refreshTimelineWallpaper(advanceCycle: Boolean) {
        if (!context.config.isTimelineViewMode()) {
            hasWallpaperBackdrop = false
            binding.cloudTimelineWallpaper.setImageDrawable(null)
            binding.cloudTimelineWallpaper.beGone()
            binding.cloudTimelineScrim.beGone()
            binding.cloudPlaceholder.setTextColor(context.getProperTextColor())
            getCloudAdapter()?.updateHasWallpaperBackdrop(false)
            return
        }

        ensureBackgroundThread {
            val file = TimelineWallpaperHelper.resolveWallpaperForDisplay(context, advanceCycle)
            val bmp = if (file != null) TimelineWallpaperHelper.loadWallpaperBitmap(file) else null
            progressHandler.post {
                if (!isAttachedToWindow) return@post
                if (bmp != null && context.config.isTimelineViewMode()) {
                    hasWallpaperBackdrop = true
                    binding.cloudTimelineWallpaper.setImageBitmap(bmp)
                    binding.cloudTimelineWallpaper.beVisible()
                    binding.cloudTimelineScrim.beVisible()
                    binding.cloudPlaceholder.setTextColor(Color.WHITE)
                    getCloudAdapter()?.updateHasWallpaperBackdrop(true)
                } else {
                    hasWallpaperBackdrop = false
                    binding.cloudTimelineWallpaper.setImageDrawable(null)
                    binding.cloudTimelineWallpaper.beGone()
                    binding.cloudTimelineScrim.beGone()
                    binding.cloudPlaceholder.setTextColor(context.getProperTextColor())
                    getCloudAdapter()?.updateHasWallpaperBackdrop(false)
                }
                updateCloudTagFilterBar()
            }
        }
    }

    private fun setupColors() {
        val properPrimaryColor = context.getProperPrimaryColor()
        val textColor = context.getProperTextColor()
        val bgColor = context.getProperBackgroundColor()

        binding.cloudFastscroller.updateColors(properPrimaryColor)
        context.updateTextColors(binding.cloudHolder)
        binding.cloudHeaderBar.setBackgroundColor(bgColor)
        binding.cloudPlayerControlsWrapper.setBackgroundColor(bgColor)
        binding.cloudMiniBar.setBackgroundColor(ColorUtils.blendARGB(bgColor, textColor, 0.06f))
        binding.cloudMiniTitle.setTextColor(textColor)
        binding.cloudMiniTime.setTextColor(textColor)
        binding.cloudMiniDate.setTextColor(textColor)
        binding.cloudMiniRail.setBackgroundColor(ColorUtils.setAlphaComponent(textColor, 65))
        binding.cloudMiniListIcon.applyColorFilter(properPrimaryColor)
        binding.cloudPlayerDivider.setBackgroundColor(ColorUtils.setAlphaComponent(textColor, 40))

        arrayListOf(
            binding.cloudBackBtn,
            binding.cloudPreviousBtn,
            binding.cloudNextBtn,
            binding.cloudRefreshBtn,
            binding.cloudSettingsBtn,
            binding.cloudCollapseBtn,
            binding.cloudHideBtn
        ).forEach {
            it.applyColorFilter(textColor)
        }

        binding.cloudHeaderDivider.setBackgroundColor(ColorUtils.setAlphaComponent(textColor, 38))
        binding.cloudPlayPauseBtn.background.applyColorFilter(properPrimaryColor)
        updatePlayPauseIcons(getIsPlaying())
        binding.cloudLoadingIndicator.setIndicatorColor(properPrimaryColor)
        binding.cloudSwipeRefresh.setColorSchemeColors(properPrimaryColor)
        binding.cloudConfigureBtn.setBackgroundColor(properPrimaryColor)
        binding.cloudConfigureBtn.setTextColor(properPrimaryColor.getContrastColor())
        binding.cloudPlayerProgressbar.setColors(textColor, properPrimaryColor, Color.TRANSPARENT)
        if (hasWallpaperBackdrop) {
            binding.cloudPlaceholder.setTextColor(Color.WHITE)
        }
        updateExtraControlStyles()
        updatePlayerDisplayMode()
        updateCloudTagFilterBar()
    }

    fun finishActMode() = getCloudAdapter()?.finishActMode()

    private fun clearTempCache() {
        try {
            File(context.cacheDir, "webdav_stream").deleteRecursively()
        } catch (_: Exception) {
        }
    }

    @Suppress("unused")
    @Subscribe(threadMode = ThreadMode.MAIN)
    fun onWebDavConfigChanged(@Suppress("UNUSED_PARAMETER") event: Events.WebDavConfigChanged) {
        currentCloudRelativePath = ""
        activeTagFilter = null
        loadCloudFiles()
    }

    @Suppress("unused")
    @Subscribe(threadMode = ThreadMode.MAIN)
    fun onCloudRecordingsUpdated(@Suppress("UNUSED_PARAMETER") event: Events.CloudRecordingsUpdated) {
        loadCloudFiles()
    }

    @Suppress("unused")
    @Subscribe(threadMode = ThreadMode.MAIN)
    fun onPlayerViewModeChanged(@Suppress("UNUSED_PARAMETER") event: Events.PlayerViewModeChanged) {
        prevViewMode = context.config.listViewMode
        refreshTimelineWallpaper(advanceCycle = false)
        updatePlayerDisplayMode()
        if (context.config.isTimelineViewMode() && currentCloudRelativePath.isNotEmpty()) {
            activeTagFilter = currentCloudRelativePath.substringAfterLast('/')
            currentCloudRelativePath = ""
        }
        loadCloudFiles()
    }

    private fun registerNoisyAudioReceiver() {
        if (isReceiverRegistered) return
        if (becomingNoisyReceiver == null) {
            becomingNoisyReceiver = BecomingNoisyReceiver(onBecomingNoisy = ::pausePlayback)
        }

        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        if (isTiramisuPlus()) {
            context.registerReceiver(becomingNoisyReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(becomingNoisyReceiver, filter)
        }

        isReceiverRegistered = true
    }

    private fun unregisterNoisyAudioReceiver() {
        if (!isReceiverRegistered || becomingNoisyReceiver == null) return
        try {
            isReceiverRegistered = false
            context.unregisterReceiver(becomingNoisyReceiver)
        } catch (_: IllegalArgumentException) {
        }
    }
}
