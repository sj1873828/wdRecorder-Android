package org.fossify.voicerecorder.fragments

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Context.RECEIVER_NOT_EXPORTED
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.dialogs.RadioGroupDialog
import org.fossify.commons.extensions.applyColorFilter
import org.fossify.commons.extensions.areSystemAnimationsEnabled
import org.fossify.commons.extensions.beGone
import org.fossify.commons.extensions.beVisible
import org.fossify.commons.extensions.beVisibleIf
import org.fossify.commons.extensions.copyToClipboard
import org.fossify.commons.extensions.getColoredDrawableWithColor
import org.fossify.commons.extensions.getContrastColor
import org.fossify.commons.extensions.getFormattedDuration
import org.fossify.commons.extensions.getProperBackgroundColor
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.showErrorToast
import org.fossify.commons.extensions.updateTextColors
import org.fossify.commons.extensions.value
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.commons.helpers.isQPlus
import org.fossify.commons.helpers.isTiramisuPlus
import org.fossify.commons.models.RadioItem
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.activities.AudioEditorActivity
import org.fossify.voicerecorder.activities.MarkdownEditorActivity
import org.fossify.voicerecorder.activities.SimpleActivity
import org.fossify.voicerecorder.adapters.PlayerListItem
import org.fossify.voicerecorder.adapters.RecordingsAdapter
import org.fossify.voicerecorder.databinding.FragmentPlayerBinding
import org.fossify.voicerecorder.dialogs.AddTagDialog
import org.fossify.voicerecorder.extensions.config
import org.fossify.voicerecorder.helpers.AudioEditEngine
import org.fossify.voicerecorder.helpers.DiagnosticLogger
import org.fossify.voicerecorder.helpers.RecordingFolderHelper
import org.fossify.voicerecorder.helpers.RecordingMemory
import org.fossify.voicerecorder.helpers.RecordingMemoryHelper
import org.fossify.voicerecorder.helpers.TimelineWallpaperHelper
import org.fossify.voicerecorder.views.WaveformSeekBarView
import org.fossify.voicerecorder.helpers.TranscriptFileHelper
import org.fossify.voicerecorder.interfaces.RefreshRecordingsListener
import org.fossify.voicerecorder.models.Events
import org.fossify.voicerecorder.models.Recording
import org.fossify.voicerecorder.models.RecordingFolder
import org.fossify.voicerecorder.receivers.BecomingNoisyReceiver
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.Stack
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

class PlayerFragment(
    context: Context,
    attributeSet: AttributeSet
) : MyViewPagerFragment(context, attributeSet), RefreshRecordingsListener {

    companion object {
        private const val FAST_FORWARD_SKIP_MS = 10000L
        private const val PROGRESS_UPDATE_MS = 150L
    }

    private var player: ExoPlayer? = null
    private val progressHandler = Handler(Looper.getMainLooper())
    private var playedRecordingIDs = Stack<Int>()
    private var currentFolders = ArrayList<RecordingFolder>()
    private var itemsIgnoringSearch = ArrayList<Recording>()
    private var allLocalFolders = ArrayList<RecordingFolder>()
    private var allLocalRecordings = ArrayList<Recording>()
    private var currentFolderRelative = ""
    private var activeTagFilter: String? = null
    private var lastSearchQuery = ""
    private var bus: EventBus? = null
    private var prevSavePath = ""
    private var prevRecycleBinState = context.config.useRecycleBin
    private var prevViewMode = context.config.listViewMode
    private var hasWallpaperBackdrop = false
    private var lastWallpaperPath: String? = null
    private var playOnPreparation = true
    private var isCompleted = false
    private var isPlayerExpanded = false
    private var currentPlayingRecording: Recording? = null
    private var isLoopAbActive = false
    private var loopStartMs = 0L
    private var loopEndMs = 0L
    private val transcriptCache = ConcurrentHashMap<String, String>()
    private val memoryCache = ConcurrentHashMap<String, RecordingMemory>()
    private lateinit var binding: FragmentPlayerBinding

    private var becomingNoisyReceiver: BecomingNoisyReceiver? = null
    private var isReceiverRegistered = false

    private val progressRunnable = object : Runnable {
        override fun run() {
            val exo = player ?: return
            if (exo.isPlaying) {
                val posMs = exo.currentPosition.coerceAtLeast(0L)
                if (isLoopAbActive && loopEndMs - loopStartMs >= 300L && posMs >= loopEndMs) {
                    exo.seekTo(loopStartMs)
                    val sec = (loopStartMs / 1000.0).roundToInt()
                    updateCurrentProgress(sec)
                    binding.playerProgressbar.progress = sec.coerceAtMost(binding.playerProgressbar.max)
                    progressHandler.postDelayed(this, PROGRESS_UPDATE_MS)
                    return
                }
                val progress = (posMs / 1000.0).roundToInt()
                updateCurrentProgress(progress)
                binding.playerProgressbar.progress = progress.coerceAtMost(binding.playerProgressbar.max)
                progressHandler.postDelayed(this, PROGRESS_UPDATE_MS)
            }
        }
    }

    override fun onFinishInflate() {
        super.onFinishInflate()
        binding = FragmentPlayerBinding.bind(this)
    }

    override fun onResume() {
        setupColors()
        applySavedAudioOptions()
        refreshTimelineWallpaper(advanceCycle = false)
        if (prevSavePath.isNotEmpty() && context!!.config.saveRecordingsFolder != prevSavePath || context.config.useRecycleBin != prevRecycleBinState) {
            currentFolderRelative = ""
            activeTagFilter = null
            loadRecordings()
        } else if (prevViewMode != context.config.listViewMode) {
            if (context.config.isTimelineViewMode() && currentFolderRelative.isNotEmpty()) {
                activeTagFilter = currentFolderRelative.substringAfterLast('/')
                currentFolderRelative = ""
                loadRecordings()
            } else {
                rebuildDisplayedItems()
            }
        } else {
            getRecordingsAdapter()?.updateTextColor(context.getProperTextColor())
        }
        updatePlayerDisplayMode()

        storePrevState()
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
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()

        bus = EventBus.getDefault()
        bus!!.register(this)
        setupColors()
        refreshTimelineWallpaper(advanceCycle = context.config.isTimelineViewMode())
        loadRecordings()
        initExoPlayer()
        setupViews()
        applySavedAudioOptions()
        storePrevState()
    }

    fun getCurrentFolderRelative(): String = currentFolderRelative

    fun navigateUpFolder(): Boolean {
        if (currentFolderRelative.isEmpty()) return false
        finishActMode()
        currentFolderRelative = currentFolderRelative.substringBeforeLast('/', "")
        loadRecordings()
        return true
    }

    override fun loadRecordings(trashed: Boolean) {
        if (trashed) {
            super.loadRecordings(true)
            return
        }
        onLoadingStart()
        val targetRelative = currentFolderRelative
        ensureBackgroundThread {
            val folders = RecordingFolderHelper.listFolders(context, targetRelative)
            val recordings = RecordingFolderHelper.getRecordingsInFolder(context, targetRelative)
            val allFolders = RecordingFolderHelper.listAllFoldersFlat(context)
            val allRecs = RecordingFolderHelper.getAllRecordingsRecursively(context)
            (context as? Activity)?.runOnUiThread {
                currentFolders = folders
                itemsIgnoringSearch = recordings
                allLocalFolders = allFolders
                allLocalRecordings = allRecs
                onFolderContentLoaded(folders, recordings, allRecs)
            }
        }
    }

    override fun onLoadingStart() {
        if (itemsIgnoringSearch.isEmpty() && currentFolders.isEmpty()) {
            binding.loadingIndicator.show()
        } else {
            binding.loadingIndicator.hide()
        }
    }

    private fun onFolderContentLoaded(
        folders: ArrayList<RecordingFolder>,
        recordings: ArrayList<Recording>,
        allRecs: ArrayList<Recording>
    ) {
        binding.loadingIndicator.hide()
        rebuildDisplayedItems()
        refreshTranscriptCache(allRecs)
        refreshMemoryMap(allRecs)
    }

    private fun rebuildDisplayedItems() {
        val isTimeline = context.config.isTimelineViewMode()
        updateFolderHeaderBar(itemsIgnoringSearch.size)
        updateTimelineTagFilterBar()
        if (lastSearchQuery.isBlank()) {
            val sourceRecordings = if (isTimeline && currentFolderRelative.isEmpty()) {
                filterRecordingsByActiveTag(allLocalRecordings)
            } else if (isTimeline && activeTagFilter != null) {
                filterRecordingsByActiveTag(allLocalRecordings)
            } else {
                itemsIgnoringSearch
            }
            setupAdapter(buildPlayerListItems(currentFolders, sourceRecordings))
        } else {
            onSearchTextChanged(lastSearchQuery)
        }
    }

    private fun filterRecordingsByActiveTag(source: List<Recording>): List<Recording> {
        val tag = activeTagFilter?.trim()?.takeIf { it.isNotBlank() } ?: return source
        return source.filter { rec ->
            val relFolder = RecordingFolderHelper.getRelativeFolderForRecording(context, rec.path)
            val folderSegments = relFolder.split('/').filter { it.isNotBlank() }
            val folderMatches = folderSegments.any { it.equals(tag, ignoreCase = true) }
            val memTags = memoryCache[rec.path]?.tags.orEmpty()
            val tagMatches = memTags.any { it.equals(tag, ignoreCase = true) }
            folderMatches || tagMatches
        }
    }

    private fun buildPlayerListItems(
        folders: List<RecordingFolder>,
        recordings: List<Recording>
    ): ArrayList<PlayerListItem> {
        val list = ArrayList<PlayerListItem>(folders.size + recordings.size + 4)

        if (!context.config.isTimelineViewMode()) {
            folders.forEach { list.add(PlayerListItem.FolderItem(it)) }
            recordings.forEach { list.add(PlayerListItem.RecordingItem(it)) }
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
        val sorted = recordings.sortedByDescending { it.timestamp }
        for (rec in sorted) {
            cal.timeInMillis = rec.timestamp
            val year = cal.get(Calendar.YEAR)
            val monthIdx = cal.get(Calendar.MONTH)
            val monthKey = "$year-$monthIdx"

            if (monthKey != lastMonthKey) {
                lastMonthKey = monthKey
                val rawMonth = if (year == currentYear) {
                    monthSameYearFmt.format(Date(rec.timestamp))
                } else {
                    monthOtherYearFmt.format(Date(rec.timestamp))
                }
                val prettyMonth = rawMonth.replaceFirstChar {
                    if (it.isLowerCase()) it.titlecase(locale) else it.toString()
                }
                list.add(PlayerListItem.TimelineMonthItem(prettyMonth, prettyMonth))
            }

            val dateLabel = formatTimelineDateLabel(rec.timestamp, dayMonthFmt)
            val relFolder = RecordingFolderHelper.getRelativeFolderForRecording(context, rec.path)
            val folderTag = relFolder.substringAfterLast('/').takeIf { relFolder.isNotBlank() }
            list.add(PlayerListItem.TimelineRecordingItem(rec, dateLabel, folderTag))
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

    private fun refreshMemoryMap(recordings: List<Recording>) {
        val snapshot = recordings.toList()
        ensureBackgroundThread {
            val loaded = RecordingMemoryHelper.loadMemoryMap(context, snapshot)
            memoryCache.clear()
            memoryCache.putAll(loaded)
            progressHandler.post {
                getRecordingsAdapter()?.updateMemoryMap(loaded)
                updateTimelineTagFilterBar()
                if (activeTagFilter != null && context.config.isTimelineViewMode() && lastSearchQuery.isBlank()) {
                    setupAdapter(buildPlayerListItems(currentFolders, filterRecordingsByActiveTag(allLocalRecordings)))
                } else if (lastSearchQuery.isNotBlank()) {
                    onSearchTextChanged(lastSearchQuery)
                }
            }
        }
    }

    private fun updateTimelineTagFilterBar() {
        val isTimeline = context.config.isTimelineViewMode()
        if (!isTimeline || lastSearchQuery.isNotBlank()) {
            binding.playerTagFilterScroll.beGone()
            return
        }

        val allTags = linkedSetOf<String>()
        allLocalFolders.forEach { if (it.name.isNotBlank()) allTags.add(it.name) }
        memoryCache.values.forEach { mem ->
            mem.tags.forEach { if (it.isNotBlank()) allTags.add(it) }
        }
        activeTagFilter?.takeIf { it.isNotBlank() }?.let { allTags.add(it) }

        if (allTags.isEmpty()) {
            binding.playerTagFilterScroll.beGone()
            return
        }

        val sortedTags = allTags.sortedBy { it.lowercase(Locale.getDefault()) }
        binding.playerTagFilterScroll.beVisible()
        val container = binding.playerTagFilterContainer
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
                    ColorUtils.setAlphaComponent(android.graphics.Color.BLACK, 150)
                } else {
                    ColorUtils.blendARGB(bgColor, textColor, 0.10f)
                }
                val fg = if (selected) {
                    primaryColor.getContrastColor()
                } else if (hasWallpaperBackdrop) {
                    android.graphics.Color.WHITE
                } else {
                    textColor
                }
                setTextColor(fg)
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = 18f * density
                    setColor(fill)
                    if (!selected && hasWallpaperBackdrop) {
                        setStroke((1 * density).toInt(), ColorUtils.setAlphaComponent(android.graphics.Color.WHITE, 90))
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
                    rebuildDisplayedItems()
                }
            }
            container.addView(chip)
        }

        addChip(context.getString(R.string.timeline_tags_all), null)
        sortedTags.forEach { tag -> addChip("#$tag", tag) }
    }

    private fun updateFolderHeaderBar(fileCount: Int) {
        val showHeader = !context.config.isTimelineViewMode() &&
            currentFolderRelative.isNotEmpty() &&
            lastSearchQuery.isBlank()
        binding.folderHeaderBar.beVisibleIf(showHeader)
        binding.folderHeaderDivider.beVisibleIf(showHeader)
        if (showHeader) {
            binding.folderHeaderTitle.text = currentFolderRelative.substringAfterLast('/')
            binding.folderHeaderCount.text = resources.getQuantityString(
                R.plurals.folder_files_count,
                fileCount,
                fileCount
            )
        }
    }

    private fun refreshTranscriptCache(recordings: List<Recording>) {
        val snapshot = recordings.toList()
        ensureBackgroundThread {
            val updated = HashMap<String, String>()
            for (rec in snapshot) {
                val txt = TranscriptFileHelper.readTranscript(context, rec)
                if (!txt.isNullOrBlank()) {
                    updated[rec.path] = txt
                }
            }
            transcriptCache.clear()
            transcriptCache.putAll(updated)
            val paths = updated.keys.toSet()
            progressHandler.post {
                getRecordingsAdapter()?.updateTranscribedPaths(paths)
                if (lastSearchQuery.isNotBlank()) {
                    onSearchTextChanged(lastSearchQuery)
                }
            }
        }
    }

    private fun setupViews() {
        binding.folderHeaderBackBtn.setOnClickListener {
            navigateUpFolder()
        }

        binding.playPauseBtn.setOnClickListener {
            if (playedRecordingIDs.empty() || binding.playerProgressbar.max == 0) {
                binding.nextBtn.callOnClick()
            } else {
                togglePlayPause()
            }
        }

        binding.playerProgressCurrent.setOnClickListener {
            skip(false)
        }

        binding.playerProgressMax.setOnClickListener {
            skip(true)
        }

        binding.previousBtn.setOnClickListener {
            if (playedRecordingIDs.isEmpty()) {
                return@setOnClickListener
            }

            val adapter = getRecordingsAdapter() ?: return@setOnClickListener
            var wantedRecordingID = playedRecordingIDs.pop()
            if (wantedRecordingID == adapter.currRecordingId && !playedRecordingIDs.isEmpty()) {
                wantedRecordingID = playedRecordingIDs.pop()
            }

            val playable = adapter.recordings
            val prevRecordingIndex = playable.indexOfFirst { it.id == wantedRecordingID }
            val prevRecording = playable.getOrNull(prevRecordingIndex) ?: return@setOnClickListener
            playRecording(prevRecording, true)
        }

        binding.playerTitle.setOnLongClickListener {
            if (binding.playerTitle.value.isNotEmpty()) {
                context.copyToClipboard(binding.playerTitle.value)
            }
            true
        }

        binding.nextBtn.setOnClickListener {
            val adapter = getRecordingsAdapter() ?: return@setOnClickListener
            val playable = adapter.recordings
            if (playable.isEmpty()) {
                return@setOnClickListener
            }

            val oldRecordingIndex = playable.indexOfFirst { it.id == adapter.currRecordingId }
            val newRecordingIndex = (oldRecordingIndex + 1) % playable.size
            val newRecording = playable.getOrNull(newRecordingIndex) ?: return@setOnClickListener
            playRecording(newRecording, true)
            playedRecordingIDs.push(newRecording.id)
        }

        binding.playbackSpeedBtn.setOnClickListener {
            showPlaybackSpeedDialog()
        }

        binding.skipSilenceBtn.setOnClickListener {
            val newValue = !context.config.skipSilenceEnabled
            context.config.skipSilenceEnabled = newValue
            player?.skipSilenceEnabled = newValue
            updateExtraControlStyles()
        }

        binding.loopAbBtn.setOnClickListener {
            toggleBottomLoopAb()
        }

        binding.playerSetABtn.setOnClickListener {
            val posMs = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
            val totalMs = player?.duration?.takeIf { it > 0L && it != C.TIME_UNSET }
                ?: ((currentPlayingRecording?.duration ?: 0) * 1000L)
            loopStartMs = posMs.coerceIn(0L, (loopEndMs - 300L).coerceAtLeast(0L))
            if (loopEndMs <= loopStartMs) {
                loopEndMs = totalMs.coerceAtLeast(loopStartMs + 500L)
            }
            updateLoopAbUi()
        }

        binding.playerSetBBtn.setOnClickListener {
            val posMs = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
            val totalMs = player?.duration?.takeIf { it > 0L && it != C.TIME_UNSET }
                ?: ((currentPlayingRecording?.duration ?: 0) * 1000L)
            loopEndMs = posMs.coerceIn((loopStartMs + 300L).coerceAtMost(totalMs), totalMs)
            updateLoopAbUi()
        }

        binding.playerClearAbBtn.setOnClickListener {
            isLoopAbActive = false
            updateLoopAbUi()
            updateExtraControlStyles()
        }

        binding.editCurrentBtn.setOnClickListener {
            openStudioForCurrentRecording(openInEditor = true)
        }

        binding.playerOpenStudioBtn.setOnClickListener {
            openStudioForCurrentRecording(openInEditor = false)
        }

        binding.playerMiniBar.setOnClickListener {
            isPlayerExpanded = true
            updatePlayerDisplayMode()
        }

        binding.playerMiniPlayPauseBtn.setOnClickListener {
            if (currentPlayingRecording == null && (playedRecordingIDs.empty() || binding.playerProgressbar.max == 0)) {
                binding.nextBtn.callOnClick()
            } else {
                togglePlayPause()
            }
        }

        binding.playerCollapseBtn.setOnClickListener {
            isPlayerExpanded = false
            updatePlayerDisplayMode()
        }

        binding.playerTakeNoteBtn.setOnClickListener {
            currentPlayingRecording?.let { target ->
                MarkdownEditorActivity.start(context, target)
            }
        }

        binding.playerHideBtn.setOnClickListener {
            hidePlayerBar()
        }

        binding.playerTitle.setOnClickListener {
            if (currentPlayingRecording != null) {
                openStudioForCurrentRecording(openInEditor = false)
            }
        }
    }

    private fun hidePlayerBar() {
        pausePlayback()
        currentPlayingRecording = null
        isLoopAbActive = false
        isPlayerExpanded = false
        updateLoopAbUi()
        getRecordingsAdapter()?.updateCurrentRecording(0)
        updatePlayPauseIcons(false)
        binding.playerControlsWrapper.beGone()
    }

    private fun updatePlayerDisplayMode() {
        val hasTrack = currentPlayingRecording != null
        binding.playerMiniBar.beVisibleIf(hasTrack && !isPlayerExpanded)
        binding.playerExpandedContainer.beVisibleIf(hasTrack && isPlayerExpanded)

        val isTimeline = context.config.isTimelineViewMode()
        binding.playerMiniTimelineSlot.beVisibleIf(isTimeline)
        binding.playerMiniListIcon.beVisibleIf(!isTimeline)
        updateMiniTimelineDot(getIsPlaying())
    }

    private fun updateMiniTimelineDot(isPlaying: Boolean) {
        val density = resources.displayMetrics.density
        val primaryColor = context.getProperPrimaryColor()
        val textColor = context.getProperTextColor()
        binding.playerMiniDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (isPlaying) primaryColor else Color.WHITE)
            setStroke((2.5f * density).roundToInt().coerceAtLeast(2), ColorUtils.setAlphaComponent(textColor, 95))
        }
    }

    private fun openStudioForCurrentRecording(openInEditor: Boolean) {
        val target = currentPlayingRecording
            ?: itemsIgnoringSearch.firstOrNull()
            ?: allLocalRecordings.firstOrNull()
            ?: return
        pausePlayback()
        AudioEditorActivity.start(context, target, openInEditor = openInEditor)
    }

    private fun toggleBottomLoopAb() {
        val target = currentPlayingRecording
            ?: itemsIgnoringSearch.firstOrNull()
            ?: allLocalRecordings.firstOrNull()
            ?: return
        val totalMs = player?.duration?.takeIf { it > 0L && it != C.TIME_UNSET }
            ?: (target.duration * 1000L)
        if (totalMs < 400L) return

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
        binding.playerAbLoopBar.beVisibleIf(isLoopAbActive && currentPlayingRecording != null)
        if (isLoopAbActive) {
            val aStr = (loopStartMs / 1000.0).roundToInt().getFormattedDuration()
            val bStr = (loopEndMs / 1000.0).roundToInt().getFormattedDuration()
            binding.playerAbLoopLabel.text = context.getString(R.string.loop_active_range, aStr, bStr)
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
        val inactiveBg = ColorUtils.setAlphaComponent(properPrimaryColor, 38)

        binding.playbackSpeedBtn.apply {
            text = cfg.getPlaybackSpeedLabel()
            contentDescription = "${context.getString(R.string.playback_speed)}: ${cfg.getPlaybackSpeedLabel()}"
            backgroundTintList = ColorStateList.valueOf(inactiveBg)
            setTextColor(properTextColor)
            iconTint = ColorStateList.valueOf(properTextColor)
        }

        val skipActive = cfg.skipSilenceEnabled
        binding.skipSilenceBtn.apply {
            if (skipActive) {
                val contrast = properPrimaryColor.getContrastColor()
                backgroundTintList = ColorStateList.valueOf(properPrimaryColor)
                setTextColor(contrast)
                iconTint = ColorStateList.valueOf(contrast)
            } else {
                backgroundTintList = ColorStateList.valueOf(inactiveBg)
                setTextColor(properTextColor)
                iconTint = ColorStateList.valueOf(properTextColor)
            }
        }

        binding.loopAbBtn.apply {
            if (isLoopAbActive) {
                val contrast = properPrimaryColor.getContrastColor()
                backgroundTintList = ColorStateList.valueOf(properPrimaryColor)
                setTextColor(contrast)
                iconTint = ColorStateList.valueOf(contrast)
            } else {
                backgroundTintList = ColorStateList.valueOf(inactiveBg)
                setTextColor(properTextColor)
                iconTint = ColorStateList.valueOf(properTextColor)
            }
        }

        binding.editCurrentBtn.apply {
            backgroundTintList = ColorStateList.valueOf(inactiveBg)
            setTextColor(properTextColor)
            iconTint = ColorStateList.valueOf(properPrimaryColor)
        }

        binding.playerTakeNoteBtn.applyColorFilter(properPrimaryColor)
        binding.playerCollapseBtn.applyColorFilter(properTextColor)
        binding.playerHideBtn.applyColorFilter(properTextColor)
        binding.playerOpenStudioBtn.applyColorFilter(properPrimaryColor)
        binding.playerAbLoopLabel.setTextColor(properPrimaryColor)
        val abPillBg = ColorStateList.valueOf(ColorUtils.setAlphaComponent(properPrimaryColor, 30))
        binding.playerSetABtn.setTextColor(properPrimaryColor)
        binding.playerSetBBtn.setTextColor(properPrimaryColor)
        binding.playerClearAbBtn.setTextColor(properTextColor)
        binding.playerSetABtn.backgroundTintList = abPillBg
        binding.playerSetBBtn.backgroundTintList = abPillBg
        binding.playerClearAbBtn.backgroundTintList = ColorStateList.valueOf(ColorUtils.setAlphaComponent(properTextColor, 22))
    }

    override fun refreshRecordings() = loadRecordings()

    private fun setupAdapter(listItems: ArrayList<PlayerListItem>) {
        binding.recordingsFastscroller.beVisibleIf(listItems.isNotEmpty())
        binding.recordingsPlaceholder.beVisibleIf(listItems.isEmpty())
        if (listItems.isEmpty()) {
            val stringId = if (lastSearchQuery.isEmpty()) {
                if (currentFolderRelative.isNotEmpty() || activeTagFilter != null) {
                    R.string.no_recordings_in_folder_found
                } else if (isQPlus()) {
                    R.string.no_recordings_found
                } else {
                    R.string.no_recordings_in_folder_found
                }
            } else {
                org.fossify.commons.R.string.no_items_found
            }

            binding.recordingsPlaceholder.text = context.getString(stringId)
            if (currentPlayingRecording == null) {
                resetProgress(null)
            }
        }

        val adapter = getRecordingsAdapter()
        if (adapter == null) {
            RecordingsAdapter(
                activity = context as SimpleActivity,
                items = listItems,
                refreshListener = this,
                recyclerView = binding.recordingsList,
                onFolderClick = { folder ->
                    finishActMode()
                    currentFolderRelative = folder.relativePath
                    loadRecordings()
                },
                onTagClick = { recording, tags ->
                    handleTimelineCardTagClick(recording, tags)
                }
            ) { clicked ->
                val rec = clicked as Recording
                playRecording(rec, true)
                if (playedRecordingIDs.isEmpty() || playedRecordingIDs.peek() != rec.id) {
                    playedRecordingIDs.push(rec.id)
                }
            }.apply {
                updateTranscribedPaths(transcriptCache.keys.toSet())
                updateMemoryMap(memoryCache.toMap())
                updateHasWallpaperBackdrop(hasWallpaperBackdrop)
                binding.recordingsList.adapter = this
            }

            if (context.areSystemAnimationsEnabled) {
                binding.recordingsList.scheduleLayoutAnimation()
            }
        } else {
            adapter.updateHasWallpaperBackdrop(hasWallpaperBackdrop)
            adapter.updateMemoryMap(memoryCache.toMap())
            adapter.updateItems(listItems)
        }
    }

    private fun handleTimelineCardTagClick(recording: Recording, tags: List<String>) {
        val activity = context as? BaseSimpleActivity ?: return
        if (tags.size <= 1) {
            val single = tags.firstOrNull() ?: return
            activeTagFilter = if (single.equals(activeTagFilter, ignoreCase = true)) null else single
            rebuildDisplayedItems()
            return
        }
        val anchor = binding.playerTagFilterScroll.takeIf { it.visibility == View.VISIBLE } ?: binding.recordingsList
        PopupMenu(activity, anchor).apply {
            tags.forEachIndexed { idx, tag ->
                menu.add(0, idx, idx, activity.getString(R.string.memory_filter_by_tag, tag))
            }
            menu.add(0, 999, tags.size, activity.getString(R.string.memory_edit_tags_action))
            setOnMenuItemClickListener { item ->
                if (item.itemId == 999) {
                    AddTagDialog(activity, recording) { refreshRecordings() }
                } else {
                    val chosen = tags.getOrNull(item.itemId)
                    if (chosen != null) {
                        activeTagFilter = if (chosen.equals(activeTagFilter, ignoreCase = true)) null else chosen
                        rebuildDisplayedItems()
                    }
                }
                true
            }
            show()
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
                                    val durSec = (durMs / 1000.0).roundToInt().coerceAtLeast(0)
                                    binding.playerProgressbar.max = durSec
                                    binding.playerProgressMax.text = durSec.getFormattedDuration()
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
                                if (isLoopAbActive && loopEndMs - loopStartMs >= 300L) {
                                    seekTo(loopStartMs)
                                    play()
                                    return
                                }
                                unregisterNoisyAudioReceiver()
                                binding.playerProgressbar.progress = binding.playerProgressbar.max
                                updateCurrentProgress(binding.playerProgressbar.max)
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
                        DiagnosticLogger.logError(context, "PlayerFragment", "Error de reproducción ExoPlayer", error)
                        context.showErrorToast(error)
                        updatePlayPauseIcons(false)
                    }
                })
            }
    }

    override fun playRecording(recording: Recording, playOnPrepared: Boolean) {
        if (binding.playerControlsWrapper.visibility != View.VISIBLE) {
            isPlayerExpanded = false
        }
        currentPlayingRecording = recording
        binding.playerMiniTitle.text = recording.title
        val dayMonthFmt = SimpleDateFormat("d MMM", Locale.getDefault())
        binding.playerMiniDate.text = formatTimelineDateLabel(recording.timestamp, dayMonthFmt)
        binding.playerControlsWrapper.beVisible()
        updatePlayerDisplayMode()
        isLoopAbActive = false
        loopStartMs = 0L
        loopEndMs = 0L
        updateLoopAbUi()
        updateExtraControlStyles()
        binding.playerOpenStudioBtn.beVisibleIf(true)

        resetProgress(recording)
        getRecordingsAdapter()?.updateCurrentRecording(recording.id)
        playOnPreparation = playOnPrepared
        isCompleted = false

        val exo = player ?: return
        try {
            exo.stop()
            exo.setPlaybackSpeed(context.config.getPlaybackSpeed())
            exo.skipSilenceEnabled = context.config.skipSilenceEnabled
            exo.setMediaItem(MediaItem.fromUri(recording.path.toUri()))
            exo.prepare()
        } catch (e: Exception) {
            DiagnosticLogger.logError(context, "PlayerFragment", "Error preparando audio '${recording.title}'", e)
            context.showErrorToast(e)
            return
        }

        updatePlayPauseIcons(playOnPreparation)
        binding.playerProgressbar.setOnWaveformSeekListener(object : WaveformSeekBarView.OnWaveformSeekListener {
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

        ensureBackgroundThread {
            val peaks = AudioEditEngine.extractQuickWaveformPeaks(context, recording.path)
            (context as? Activity)?.runOnUiThread {
                if (currentPlayingRecording?.id == recording.id) {
                    binding.playerProgressbar.setWavePeaks(peaks)
                }
            }
        }
    }

    @SuppressLint("DiscouragedApi")
    private fun setupProgressTimer() {
        progressHandler.removeCallbacks(progressRunnable)
        progressHandler.post(progressRunnable)
    }

    private fun updateCurrentProgress(seconds: Int) {
        val currentStr = seconds.getFormattedDuration()
        binding.playerProgressCurrent.text = currentStr
        val maxSec = binding.playerProgressbar.max.coerceAtLeast(seconds)
        binding.playerMiniTime.text = "$currentStr / ${maxSec.getFormattedDuration()}"
    }

    private fun resetProgress(recording: Recording?) {
        if (recording == null) {
            currentPlayingRecording = null
            isLoopAbActive = false
            isPlayerExpanded = false
            updateLoopAbUi()
            binding.playerOpenStudioBtn.beVisibleIf(false)
            binding.playerControlsWrapper.beGone()
        }
        binding.playerProgressbar.progress = 0
        binding.playerProgressbar.max = recording?.duration ?: 0
        binding.playerTitle.text = recording?.title ?: ""
        binding.playerMiniTitle.text = recording?.title ?: ""
        binding.playerProgressMax.text = (recording?.duration ?: 0).getFormattedDuration()
        updateCurrentProgress(0)
    }

    fun onSearchTextChanged(text: String) {
        lastSearchQuery = text
        updateFolderHeaderBar(itemsIgnoringSearch.size)
        updateTimelineTagFilterBar()
        val combined = if (text.isBlank()) {
            val source = if (context.config.isTimelineViewMode() && currentFolderRelative.isEmpty()) {
                filterRecordingsByActiveTag(allLocalRecordings)
            } else {
                itemsIgnoringSearch
            }
            buildPlayerListItems(currentFolders, source)
        } else {
            val matchingFolders = allLocalFolders.filter { it.name.contains(text, true) }
            val matchingRecordings = allLocalRecordings.filter { rec ->
                val mem = memoryCache[rec.path]
                rec.title.contains(text, true) ||
                    (transcriptCache[rec.path]?.contains(text, true) == true) ||
                    (mem?.note?.contains(text, true) == true) ||
                    (mem?.location?.address?.contains(text, true) == true) ||
                    (mem?.tags?.any { it.contains(text, true) } == true) ||
                    (mem?.attachments?.any { it.displayName.contains(text, true) } == true)
            }
            buildPlayerListItems(matchingFolders, matchingRecordings)
        }
        setupAdapter(combined)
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
        player?.pause()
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
        exo.setPlaybackSpeed(context.config.getPlaybackSpeed())
        exo.skipSilenceEnabled = context.config.skipSilenceEnabled
        exo.play()
        updatePlayPauseIcons(true)
        setupProgressTimer()
    }

    private fun updatePlayPauseIcons(isPlaying: Boolean) {
        binding.playPauseBtn.setImageDrawable(getToggleButtonIcon(isPlaying))
        val miniDrawable = if (isPlaying) {
            org.fossify.commons.R.drawable.ic_pause_vector
        } else {
            org.fossify.commons.R.drawable.ic_play_vector
        }
        val miniColor = if (isPlaying) context.getProperPrimaryColor() else context.getProperTextColor()
        binding.playerMiniPlayPauseBtn.setImageDrawable(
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

    private fun getIsPlaying() = player?.isPlaying == true

    private fun getRecordingsAdapter() = binding.recordingsList.adapter as? RecordingsAdapter

    private fun storePrevState() {
        prevSavePath = context!!.config.saveRecordingsFolder
        prevRecycleBinState = context.config.useRecycleBin
        prevViewMode = context.config.listViewMode
    }

    private fun refreshTimelineWallpaper(advanceCycle: Boolean) {
        if (!context.config.isTimelineViewMode()) {
            hasWallpaperBackdrop = false
            lastWallpaperPath = null
            binding.playerTimelineWallpaper.setImageDrawable(null)
            binding.playerTimelineWallpaper.beGone()
            binding.playerTimelineScrim.beGone()
            getRecordingsAdapter()?.updateHasWallpaperBackdrop(false)
            return
        }

        ensureBackgroundThread {
            val file = TimelineWallpaperHelper.resolveWallpaperForDisplay(context, advanceCycle)
            val bmp = if (file != null) TimelineWallpaperHelper.loadWallpaperBitmap(file) else null
            progressHandler.post {
                if (!isAttachedToWindow) return@post
                if (bmp != null && context.config.isTimelineViewMode()) {
                    hasWallpaperBackdrop = true
                    lastWallpaperPath = file?.absolutePath
                    binding.playerTimelineWallpaper.setImageBitmap(bmp)
                    binding.playerTimelineWallpaper.beVisible()
                    binding.playerTimelineScrim.beVisible()
                    binding.recordingsPlaceholder.setTextColor(android.graphics.Color.WHITE)
                    getRecordingsAdapter()?.updateHasWallpaperBackdrop(true)
                } else {
                    hasWallpaperBackdrop = false
                    lastWallpaperPath = null
                    binding.playerTimelineWallpaper.setImageDrawable(null)
                    binding.playerTimelineWallpaper.beGone()
                    binding.playerTimelineScrim.beGone()
                    binding.recordingsPlaceholder.setTextColor(context.getProperTextColor())
                    getRecordingsAdapter()?.updateHasWallpaperBackdrop(false)
                }
                updateTimelineTagFilterBar()
            }
        }
    }

    private fun setupColors() {
        val properPrimaryColor = context.getProperPrimaryColor()
        val bgColor = context.getProperBackgroundColor()
        binding.recordingsFastscroller.updateColors(properPrimaryColor)
        context.updateTextColors(binding.playerHolder)

        val textColor = context.getProperTextColor()
        binding.playerControlsWrapper.setBackgroundColor(bgColor)
        binding.playerMiniBar.setBackgroundColor(ColorUtils.blendARGB(bgColor, textColor, 0.06f))
        binding.playerMiniTitle.setTextColor(textColor)
        binding.playerMiniTime.setTextColor(textColor)
        binding.playerMiniDate.setTextColor(textColor)
        binding.playerMiniRail.setBackgroundColor(ColorUtils.setAlphaComponent(textColor, 65))
        binding.playerMiniListIcon.applyColorFilter(properPrimaryColor)
        binding.folderHeaderBar.setBackgroundColor(bgColor)

        arrayListOf(binding.previousBtn, binding.nextBtn).forEach {
            it.applyColorFilter(textColor)
        }

        binding.playerDivider.setBackgroundColor(ColorUtils.setAlphaComponent(textColor, 40))
        binding.folderHeaderBackBtn.applyColorFilter(textColor)
        binding.folderHeaderDivider.setBackgroundColor(ColorUtils.setAlphaComponent(textColor, 38))
        binding.playPauseBtn.background.applyColorFilter(properPrimaryColor)
        updatePlayPauseIcons(getIsPlaying())

        binding.loadingIndicator.setIndicatorColor(properPrimaryColor)
        binding.playerProgressbar.setColors(context.getProperTextColor(), properPrimaryColor, android.graphics.Color.TRANSPARENT)
        if (hasWallpaperBackdrop) {
            binding.recordingsPlaceholder.setTextColor(android.graphics.Color.WHITE)
        }
        updateExtraControlStyles()
        updatePlayerDisplayMode()
        updateTimelineTagFilterBar()
    }

    fun finishActMode() = getRecordingsAdapter()?.finishActMode()

    @Suppress("unused")
    @Subscribe(threadMode = ThreadMode.MAIN)
    fun recordingCompleted(@Suppress("UNUSED_PARAMETER") event: Events.RecordingCompleted) {
        refreshRecordings()
    }

    @Suppress("unused")
    @Subscribe(threadMode = ThreadMode.MAIN)
    fun recordingMovedToRecycleBin(@Suppress("UNUSED_PARAMETER") event: Events.RecordingTrashUpdated) {
        refreshRecordings()
    }

    @Suppress("unused")
    @Subscribe(threadMode = ThreadMode.MAIN)
    fun continueRecordingRequested(@Suppress("UNUSED_PARAMETER") event: Events.ContinueRecordingRequested) {
        pausePlayback()
    }

    @Suppress("unused")
    @Subscribe(threadMode = ThreadMode.MAIN)
    fun playerViewModeChanged(@Suppress("UNUSED_PARAMETER") event: Events.PlayerViewModeChanged) {
        prevViewMode = context.config.listViewMode
        refreshTimelineWallpaper(advanceCycle = false)
        updatePlayerDisplayMode()
        if (context.config.isTimelineViewMode() && currentFolderRelative.isNotEmpty()) {
            activeTagFilter = currentFolderRelative.substringAfterLast('/')
            currentFolderRelative = ""
            loadRecordings()
        } else {
            rebuildDisplayedItems()
        }
    }

    @Suppress("unused")
    @Subscribe(threadMode = ThreadMode.MAIN)
    fun recordingMemoryUpdated(@Suppress("UNUSED_PARAMETER") event: Events.RecordingMemoryUpdated) {
        refreshMemoryMap(allLocalRecordings)
    }

    @Suppress("unused")
    @Subscribe(threadMode = ThreadMode.MAIN)
    fun transcriptionUpdated(event: Events.TranscriptionUpdated) {
        val target = allLocalRecordings.firstOrNull { it.path == event.recordingPath }
            ?: itemsIgnoringSearch.firstOrNull { it.path == event.recordingPath }
        if (target == null) {
            refreshTranscriptCache(allLocalRecordings)
            return
        }
        ensureBackgroundThread {
            val txt = TranscriptFileHelper.readTranscript(context, target)
            if (!txt.isNullOrBlank()) {
                transcriptCache[target.path] = txt
            } else {
                transcriptCache.remove(target.path)
            }
            val paths = transcriptCache.keys.toSet()
            progressHandler.post {
                getRecordingsAdapter()?.updateTranscribedPaths(paths)
                if (lastSearchQuery.isNotBlank()) {
                    onSearchTextChanged(lastSearchQuery)
                }
            }
        }
        refreshMemoryMap(allLocalRecordings)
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
        } catch (ignored: IllegalArgumentException) {
        }
    }
}
