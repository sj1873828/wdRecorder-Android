package org.fossify.voicerecorder.fragments

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.util.AttributeSet
import android.widget.ImageButton
import androidx.core.graphics.ColorUtils
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.compose.extensions.getActivity
import org.fossify.commons.dialogs.ConfirmationDialog
import org.fossify.commons.dialogs.PermissionRequiredDialog
import org.fossify.commons.dialogs.RadioGroupDialog
import org.fossify.commons.extensions.applyColorFilter
import org.fossify.commons.extensions.beVisibleIf
import org.fossify.commons.extensions.getContrastColor
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.openNotificationSettings
import org.fossify.commons.extensions.setDebouncedClickListener
import org.fossify.commons.extensions.toast
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.commons.models.RadioItem
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.databinding.FragmentRecorderBinding
import org.fossify.voicerecorder.extensions.config
import org.fossify.voicerecorder.extensions.ensureStoragePermission
import org.fossify.voicerecorder.extensions.setKeepScreenAwake
import org.fossify.voicerecorder.helpers.ADD_BOOKMARK
import org.fossify.voicerecorder.helpers.AudioInputDeviceHelper
import org.fossify.voicerecorder.helpers.CANCEL_RECORDING
import org.fossify.voicerecorder.helpers.EXTRA_BOOKMARK_POSITION_MS
import org.fossify.voicerecorder.helpers.EXTRA_RESUME_POSITION_MS
import org.fossify.voicerecorder.helpers.GET_RECORDER_INFO
import org.fossify.voicerecorder.helpers.RECORDING_PAUSED
import org.fossify.voicerecorder.helpers.RECORDING_RUNNING
import org.fossify.voicerecorder.helpers.RECORDING_STOPPED
import org.fossify.voicerecorder.helpers.RecordingMemoryHelper
import org.fossify.voicerecorder.helpers.RESUME_FROM_POSITION
import org.fossify.voicerecorder.helpers.TOGGLE_PAUSE
import org.fossify.voicerecorder.interfaces.MemoryHostActivity
import org.fossify.voicerecorder.models.Events
import org.fossify.voicerecorder.services.RecorderService
import org.fossify.voicerecorder.views.RecordingWaveformView
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import java.io.File
import java.util.Locale

class RecorderFragment(
    context: Context,
    attributeSet: AttributeSet
) : MyViewPagerFragment(context, attributeSet) {

    private var status = RECORDING_STOPPED
    private var bus: EventBus? = null
    private lateinit var binding: FragmentRecorderBinding

    private var previewAudioPath: String? = null
    private var previewPlayer: ExoPlayer? = null
    private var loadedPreviewPath: String? = null
    private val previewHandler = Handler(Looper.getMainLooper())
    private val currentBookmarksMs = ArrayList<Long>()
    private var isScrubbingWaveform = false

    private val previewProgressRunnable = object : Runnable {
        override fun run() {
            val player = previewPlayer ?: return
            if (!isScrubbingWaveform && status == RECORDING_PAUSED) {
                val posMs = player.currentPosition.coerceAtLeast(0L)
                binding.recorderVisualizer.setPreviewPlaybackSync(
                    isPlaying = player.isPlaying,
                    positionMs = posMs,
                    forceSnap = false
                )
                updateHeaderTimerMs(posMs)
            }
            if (player.isPlaying) {
                previewHandler.postDelayed(this, 40L)
            }
        }
    }

    override fun onFinishInflate() {
        super.onFinishInflate()
        binding = FragmentRecorderBinding.bind(this)
    }

    override fun onResume() {
        setupColors()
        updateSubtitleAndRemainingTime()
        if (!RecorderService.isRunning) {
            status = RECORDING_STOPPED
            previewAudioPath = null
            currentBookmarksMs.clear()
            stopAndReleasePreviewPlayer()
        } else {
            Intent(context, RecorderService::class.java).apply {
                action = GET_RECORDER_INFO
                try {
                    context.startService(this)
                } catch (ignored: Exception) {
                }
            }
        }

        refreshView()
    }

    override fun onDestroy() {
        bus?.unregister(this)
        stopAndReleasePreviewPlayer()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        setupColors()
        updateSubtitleAndRemainingTime()
        binding.recorderVisualizer.recreate()
        bus = EventBus.getDefault()
        bus!!.register(this)

        updateHeaderTimerMs(0L)
        setupTimelineInteractions()

        binding.toggleRecordingButton.setDebouncedClickListener {
            val activity = context as? BaseSimpleActivity
            activity?.ensureStoragePermission {
                if (it) {
                    activity.handleNotificationPermission { granted ->
                        if (granted) {
                            cycleRecordingState()
                        } else {
                            PermissionRequiredDialog(
                                activity = context as BaseSimpleActivity,
                                textId = org.fossify.commons.R.string.allow_notifications_voice_recorder,
                                positiveActionCallback = {
                                    (context as BaseSimpleActivity).openNotificationSettings()
                                }
                            )
                        }
                    }
                } else {
                    activity.toast(org.fossify.commons.R.string.no_storage_permissions)
                }
            }
        }

        binding.cancelRecordingButton.setDebouncedClickListener { showCancelRecordingDialog() }
        binding.saveRecordingButton.setDebouncedClickListener { saveRecording() }
        binding.addBookmarkBtn.setOnClickListener { addBookmarkAtCurrentPosition() }
        binding.bookmarkJumpPill.setOnClickListener { handleBookmarkPillClick() }
        binding.micSourcePill.setOnClickListener {
            val activity = context as? BaseSimpleActivity ?: return@setOnClickListener
            val openDialog = {
                AudioInputDeviceHelper.showSelectMicDialog(activity) {
                    updateSubtitleAndRemainingTime()
                }
            }
            val host = activity as? MemoryHostActivity
            if (host != null && !AudioInputDeviceHelper.hasBluetoothConnectPermission(activity)) {
                host.requestBluetoothConnectPermission { openDialog() }
            } else {
                openDialog()
            }
        }
        setupMemoryQuickActions()
        setupPreviewControls()

        Intent(context, RecorderService::class.java).apply {
            action = GET_RECORDER_INFO
            try {
                context.startService(this)
            } catch (ignored: Exception) {
            }
        }
    }

    private fun setupTimelineInteractions() {
        binding.recorderVisualizer.interactionListener =
            object : RecordingWaveformView.OnTimelineInteractionListener {
                override fun onScrubStart() {
                    isScrubbingWaveform = true
                    if (previewPlayer?.isPlaying == true) {
                        previewPlayer?.pause()
                    }
                }

                override fun onScrub(positionMs: Long) {
                    updateHeaderTimerMs(positionMs)
                }

                override fun onScrubEnd(positionMs: Long) {
                    isScrubbingWaveform = false
                    updateHeaderTimerMs(positionMs)
                    val player = previewPlayer
                    if (player != null && loadedPreviewPath == previewAudioPath) {
                        player.seekTo(positionMs)
                    }
                }

                override fun onBookmarkTapped(bookmarkMs: Long, index: Int) {
                    jumpToTimestamp(bookmarkMs, playPreview = false)
                }
            }
    }

    private fun setupMemoryQuickActions() {
        binding.recorderActionGps.setDebouncedClickListener {
            val host = context as? MemoryHostActivity ?: return@setDebouncedClickListener
            host.requestCaptureGps { res ->
                if (res != null) {
                    ensureBackgroundThread {
                        RecordingMemoryHelper.stagePendingLocation(
                            context = context,
                            latitude = res.latitude,
                            longitude = res.longitude,
                            address = res.address
                        )
                        (context as? BaseSimpleActivity)?.runOnUiThread {
                            context.toast(context.getString(R.string.memory_pending_gps_saved, res.address))
                            refreshPendingMemoryUi()
                        }
                    }
                }
            }
        }

        binding.recorderActionCamera.setDebouncedClickListener {
            val host = context as? MemoryHostActivity ?: return@setDebouncedClickListener
            host.requestTakePhoto { photoFile ->
                if (photoFile != null) {
                    ensureBackgroundThread {
                        val res = RecordingMemoryHelper.stagePendingCameraFile(context, photoFile)
                        (context as? BaseSimpleActivity)?.runOnUiThread {
                            res.onSuccess {
                                context.toast(R.string.memory_photo_attached)
                                refreshPendingMemoryUi()
                            }.onFailure { err ->
                                context.toast(
                                    context.getString(
                                        R.string.memory_attach_failed,
                                        err.localizedMessage ?: "Error"
                                    )
                                )
                            }
                        }
                    }
                }
            }
        }

        binding.recorderActionImage.setDebouncedClickListener {
            val host = context as? MemoryHostActivity ?: return@setDebouncedClickListener
            host.requestPickImages(allowMultiple = true) { uris ->
                if (uris.isNotEmpty()) {
                    ensureBackgroundThread {
                        var attached = 0
                        uris.forEach { uri ->
                            if (RecordingMemoryHelper.stagePendingUri(context, uri, forceImage = true).isSuccess) {
                                attached++
                            }
                        }
                        (context as? BaseSimpleActivity)?.runOnUiThread {
                            if (attached > 0) {
                                context.toast(context.getString(R.string.memory_files_attached, attached))
                                refreshPendingMemoryUi()
                            }
                        }
                    }
                }
            }
        }

        binding.recorderActionFile.setDebouncedClickListener {
            val host = context as? MemoryHostActivity ?: return@setDebouncedClickListener
            host.requestPickFiles { uris ->
                if (uris.isNotEmpty()) {
                    ensureBackgroundThread {
                        var attached = 0
                        uris.forEach { uri ->
                            if (RecordingMemoryHelper.stagePendingUri(context, uri, forceImage = false).isSuccess) {
                                attached++
                            }
                        }
                        (context as? BaseSimpleActivity)?.runOnUiThread {
                            if (attached > 0) {
                                context.toast(context.getString(R.string.memory_files_attached, attached))
                                refreshPendingMemoryUi()
                            }
                        }
                    }
                }
            }
        }

        binding.recorderActionMarkdown.setDebouncedClickListener {
            org.fossify.voicerecorder.activities.MarkdownEditorActivity.startForPending(context)
        }
    }

    private fun setupPreviewControls() {
        binding.previewPlayPauseBtn.setOnClickListener {
            togglePreviewPlayback()
        }

        binding.previewSkipStartBtn.setOnClickListener {
            jumpToTimestamp(0L, playPreview = false)
        }

        binding.previewSkipEndBtn.setOnClickListener {
            val endMs = binding.recorderVisualizer.getTotalRecordedMs()
            jumpToTimestamp(endMs, playPreview = false)
        }
    }

    private fun jumpToTimestamp(targetMs: Long, playPreview: Boolean) {
        val clamped = targetMs.coerceIn(0L, binding.recorderVisualizer.getTotalRecordedMs())
        binding.recorderVisualizer.setCursorPositionMs(clamped, animate = true)
        updateHeaderTimerMs(clamped)

        if (status == RECORDING_PAUSED) {
            val player = ensurePreviewPlayerPrepared()
            if (player != null) {
                player.seekTo(clamped)
                if (playPreview && !player.isPlaying) {
                    player.play()
                }
            }
        }
    }

    private fun addBookmarkAtCurrentPosition() {
        if (status != RECORDING_RUNNING && status != RECORDING_PAUSED) return
        val markMs = if (status == RECORDING_PAUSED) {
            binding.recorderVisualizer.getCurrentCursorMs()
        } else {
            -1L
        }

        Intent(context, RecorderService::class.java).apply {
            action = ADD_BOOKMARK
            if (markMs >= 0L) {
                putExtra(EXTRA_BOOKMARK_POSITION_MS, markMs)
            }
            context.startService(this)
        }

        val displayMs = if (markMs >= 0L) markMs else binding.recorderVisualizer.getTotalRecordedMs()
        context.toast(context.getString(R.string.bookmark_added, formatHeaderTime(displayMs)))
    }

    private fun handleBookmarkPillClick() {
        if (currentBookmarksMs.isEmpty()) return
        if (status != RECORDING_PAUSED) {
            // While live recording, still let user inspect/add bookmarks via toast hint
            val latest = currentBookmarksMs.last()
            context.toast(context.getString(R.string.bookmark_added, formatHeaderTime(latest)))
            return
        }

        if (currentBookmarksMs.size == 1) {
            jumpToTimestamp(currentBookmarksMs[0], playPreview = false)
            return
        }

        val activity = context as? BaseSimpleActivity ?: return
        val items = currentBookmarksMs.mapIndexed { idx, bmMs ->
            RadioItem(idx, context.getString(R.string.bookmark_item_format, idx + 1, formatHeaderTime(bmMs)))
        } as ArrayList

        val cursorMs = binding.recorderVisualizer.getCurrentCursorMs()
        val nearestIdx = currentBookmarksMs.indices.minByOrNull {
            kotlin.math.abs(currentBookmarksMs[it] - cursorMs)
        } ?: 0

        RadioGroupDialog(
            activity = activity,
            items = items,
            checkedItemId = nearestIdx,
            titleId = R.string.jump_to_bookmark
        ) { selected ->
            val idx = selected as Int
            currentBookmarksMs.getOrNull(idx)?.let { bmMs ->
                jumpToTimestamp(bmMs, playPreview = false)
            }
        }
    }

    private fun ensurePreviewPlayerPrepared(): ExoPlayer? {
        val path = previewAudioPath ?: return null
        val file = File(path)
        if (!file.exists() || file.length() == 0L) {
            context.toast(R.string.preview_recording_unavailable)
            return null
        }

        val existing = previewPlayer
        if (existing != null && loadedPreviewPath == path) {
            return existing
        }

        stopAndReleasePreviewPlayer()

        val startSeekMs = binding.recorderVisualizer.getCurrentCursorMs()
        val exoPlayer = ExoPlayer.Builder(context).build().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                    .build(),
                true
            )
            addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    updatePreviewPlayButtonIcon(isPlaying)
                    previewHandler.removeCallbacks(previewProgressRunnable)
                    binding.recorderVisualizer.setPreviewPlaybackSync(
                        isPlaying = isPlaying,
                        positionMs = currentPosition.coerceAtLeast(0L),
                        forceSnap = !isPlaying
                    )
                    if (isPlaying) {
                        previewHandler.post(previewProgressRunnable)
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED) {
                        pause()
                        val endMs = duration.takeIf { it > 0L && it != C.TIME_UNSET }
                            ?: binding.recorderVisualizer.getTotalRecordedMs()
                        binding.recorderVisualizer.setPreviewPlaybackSync(
                            isPlaying = false,
                            positionMs = endMs,
                            forceSnap = true
                        )
                        updateHeaderTimerMs(endMs)
                        updatePreviewPlayButtonIcon(false)
                    }
                }
            })
            setMediaItem(MediaItem.fromUri(file.toUri()))
            prepare()
            if (startSeekMs > 0L) {
                seekTo(startSeekMs)
            }
        }

        previewPlayer = exoPlayer
        loadedPreviewPath = path
        return exoPlayer
    }

    private fun togglePreviewPlayback() {
        val player = ensurePreviewPlayerPrepared() ?: return
        if (player.isPlaying) {
            player.pause()
        } else {
            val total = binding.recorderVisualizer.getTotalRecordedMs()
            val cursor = binding.recorderVisualizer.getCurrentCursorMs()
            if (player.playbackState == Player.STATE_ENDED || (total > 300L && cursor >= total - 200L)) {
                player.seekTo(0L)
                binding.recorderVisualizer.setCursorPositionMs(0L)
                updateHeaderTimerMs(0L)
            } else {
                player.seekTo(cursor)
            }
            player.play()
        }
    }

    private fun stopAndReleasePreviewPlayer() {
        previewHandler.removeCallbacks(previewProgressRunnable)
        try {
            previewPlayer?.stop()
            previewPlayer?.release()
        } catch (_: Exception) {
        }
        previewPlayer = null
        loadedPreviewPath = null
        isScrubbingWaveform = false
        updatePreviewPlayButtonIcon(false)
    }

    private fun updatePreviewPlayButtonIcon(isPlaying: Boolean) {
        val iconRes = if (isPlaying) {
            org.fossify.commons.R.drawable.ic_pause_vector
        } else {
            org.fossify.commons.R.drawable.ic_play_vector
        }
        binding.previewPlayPauseBtn.setImageResource(iconRes)
        binding.previewPlayPauseBtn.applyColorFilter(context.getProperTextColor())
    }

    private fun setupColors() {
        val properTextColor = context.getProperTextColor()
        val properPrimaryColor = context.getProperPrimaryColor()
        val circleFill = ColorUtils.setAlphaComponent(properTextColor, 26)
        val pillTintFill = ColorUtils.setAlphaComponent(properPrimaryColor, 34)

        binding.recorderVisualizer.chunkColor = properPrimaryColor
        binding.recorderVisualizer.waveBarColor = properTextColor
        binding.recordingDuration.setTextColor(properTextColor)
        binding.recordingModeLabel.setTextColor(properTextColor)
        binding.remainingRecordingTime.setTextColor(properTextColor)

        styleCircleButton(binding.cancelRecordingButton, circleFill, properTextColor)
        styleCircleButton(binding.saveRecordingButton, circleFill, properTextColor)
        styleCircleButton(binding.previewPlayPauseBtn, circleFill, properTextColor)

        binding.cancelRecordingLabel.setTextColor(properTextColor)
        binding.saveRecordingLabel.setTextColor(properTextColor)

        listOf(binding.previewSkipStartBtn, binding.previewSkipEndBtn).forEach { btn ->
            btn.backgroundTintList = ColorStateList.valueOf(circleFill)
            btn.iconTint = ColorStateList.valueOf(properTextColor)
        }

        binding.addBookmarkBtn.apply {
            backgroundTintList = ColorStateList.valueOf(pillTintFill)
            setTextColor(properTextColor)
            iconTint = ColorStateList.valueOf(properPrimaryColor)
        }

        binding.bookmarkJumpPill.apply {
            val contrast = properPrimaryColor.getContrastColor()
            backgroundTintList = ColorStateList.valueOf(properPrimaryColor)
            setTextColor(contrast)
            iconTint = ColorStateList.valueOf(contrast)
        }

        binding.micSourcePill.apply {
            backgroundTintList = ColorStateList.valueOf(ColorUtils.setAlphaComponent(properPrimaryColor, 26))
            setTextColor(properTextColor)
            iconTint = ColorStateList.valueOf(properPrimaryColor)
        }

        binding.silenceWaitingPill.apply {
            setTextColor(properPrimaryColor)
            backgroundTintList = ColorStateList.valueOf(ColorUtils.setAlphaComponent(properPrimaryColor, 36))
        }

        refreshPendingMemoryUi()
        updatePreviewPlayButtonIcon(previewPlayer?.isPlaying == true)
        updateToggleButtonAppearance()
    }

    private fun refreshPendingMemoryUi() {
        val properTextColor = context.getProperTextColor()
        val properPrimaryColor = context.getProperPrimaryColor()
        val baseFill = ColorUtils.setAlphaComponent(properTextColor, 22)
        val activeFill = ColorUtils.setAlphaComponent(properPrimaryColor, 38)

        ensureBackgroundThread {
            val summary = RecordingMemoryHelper.getPendingSessionSummary(context)
            (context as? BaseSimpleActivity)?.runOnUiThread {
                val hasPhotos = summary.photoCount > 0
                val hasFiles = summary.fileCount > 0
                val hasNote = summary.hasNote
                binding.recorderActionGps.apply {
                    backgroundTintList = ColorStateList.valueOf(if (summary.hasGps) activeFill else baseFill)
                    iconTint = ColorStateList.valueOf(if (summary.hasGps) properPrimaryColor else properTextColor)
                }
                binding.recorderActionCamera.apply {
                    backgroundTintList = ColorStateList.valueOf(if (hasPhotos) activeFill else baseFill)
                    iconTint = ColorStateList.valueOf(if (hasPhotos) properPrimaryColor else properTextColor)
                }
                binding.recorderActionImage.apply {
                    backgroundTintList = ColorStateList.valueOf(if (hasPhotos) activeFill else baseFill)
                    iconTint = ColorStateList.valueOf(if (hasPhotos) properPrimaryColor else properTextColor)
                }
                binding.recorderActionFile.apply {
                    backgroundTintList = ColorStateList.valueOf(if (hasFiles) activeFill else baseFill)
                    iconTint = ColorStateList.valueOf(if (hasFiles) properPrimaryColor else properTextColor)
                }
                binding.recorderActionMarkdown.apply {
                    backgroundTintList = ColorStateList.valueOf(if (hasNote) activeFill else baseFill)
                    iconTint = ColorStateList.valueOf(if (hasNote) properPrimaryColor else properTextColor)
                }

                val parts = ArrayList<String>()
                if (summary.hasGps) {
                    val addr = summary.gpsAddress?.takeIf { it.isNotBlank() }
                    parts.add(if (addr != null) "📍 $addr" else "📍 GPS")
                }
                if (summary.photoCount > 0) {
                    parts.add(context.getString(R.string.memory_pending_photos_count, summary.photoCount))
                }
                if (summary.fileCount > 0) {
                    parts.add(context.getString(R.string.memory_pending_files_count, summary.fileCount))
                }
                if (hasNote) {
                    parts.add("📝 ${context.getString(R.string.markdown_pending_note_badge)}")
                }
                val hasAny = parts.isNotEmpty()
                binding.recorderMemoryStatusText.beVisibleIf(hasAny && status != RECORDING_STOPPED)
                binding.recorderMemoryStatusText.setTextColor(properPrimaryColor)
                if (hasAny) {
                    binding.recorderMemoryStatusText.text = parts.joinToString(" · ")
                }
            }
        }
    }

    fun onAutoPauseSettingChanged() {
        if (!context.config.autoPauseOnSilence) {
            binding.silenceWaitingPill.beVisibleIf(false)
        }
    }

    private fun styleCircleButton(button: ImageButton, bgColor: Int, iconColor: Int) {
        button.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(bgColor)
        }
        button.applyColorFilter(iconColor)
    }

    private fun updateToggleButtonAppearance() {
        val properPrimaryColor = context.getProperPrimaryColor()
        val contrastColor = properPrimaryColor.getContrastColor()

        binding.toggleRecordingButton.apply {
            backgroundTintList = ColorStateList.valueOf(properPrimaryColor)
            setTextColor(contrastColor)
            iconTint = ColorStateList.valueOf(contrastColor)

            when (status) {
                RECORDING_RUNNING -> {
                    text = context.getString(R.string.recorder_pause)
                    setIconResource(R.drawable.ic_pause_recording_vector)
                }

                RECORDING_PAUSED -> {
                    text = context.getString(R.string.recorder_resume)
                    icon = null
                }

                else -> {
                    text = context.getString(R.string.recorder_record)
                    setIconResource(R.drawable.ic_start_recording_vector)
                }
            }
        }
    }

    private fun updateSubtitleAndRemainingTime() {
        val cfg = context.config
        val formatLabel = when (cfg.extension) {
            org.fossify.voicerecorder.helpers.EXTENSION_OGG -> "OGG (Opus)"
            org.fossify.voicerecorder.helpers.EXTENSION_MP3 -> "MP3"
            else -> "M4A"
        }
        binding.recordingModeLabel.text = formatLabel
        val micLabel = AudioInputDeviceHelper.getShortMicLabel(context)
        binding.micSourcePill.text = context.getString(R.string.mic_source_pill_prefix, micLabel)

        binding.remainingRecordingTime.text = computeRemainingRecordingTimeText()
    }

    private fun computeRemainingRecordingTimeText(): String {
        return try {
            val folder = File(context.config.saveRecordingsFolder)
            var probe: File? = folder
            while (probe != null && !probe.exists()) {
                probe = probe.parentFile
            }
            val pathToStat = probe?.absolutePath ?: context.filesDir.absolutePath
            val stat = StatFs(pathToStat)
            val availableBytes = stat.availableBytes
            val bytesPerSecond = (context.config.bitrate / 8L).coerceAtLeast(1000L)
            val totalMinutes = ((availableBytes / bytesPerSecond) / 60L).coerceAtLeast(0L)
            val hours = totalMinutes / 60L
            val mins = totalMinutes % 60L
            if (hours > 0L) {
                context.getString(R.string.remaining_recording_time_hm, hours, mins)
            } else {
                context.getString(R.string.remaining_recording_time_m, mins)
            }
        } catch (_: Exception) {
            ""
        }
    }

    private fun updateHeaderTimerMs(ms: Long) {
        binding.recordingDuration.text = formatHeaderTime(ms)
    }

    private fun formatHeaderTime(ms: Long): String {
        val totalSeconds = (ms.coerceAtLeast(0L) / 1000L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return String.format(Locale.US, "%02d : %02d : %02d", hours, minutes, seconds)
    }

    private fun updateBookmarkPill() {
        val count = currentBookmarksMs.size
        binding.bookmarkJumpPill.beVisibleIf(count > 0 && status != RECORDING_STOPPED)
        if (count > 0) {
            binding.bookmarkJumpPill.text = "◀ $count"
        }
    }

    private fun cycleRecordingState() {
        when (status) {
            RECORDING_RUNNING -> {
                Intent(context, RecorderService::class.java).apply {
                    action = TOGGLE_PAUSE
                    context.startService(this)
                }
                status = RECORDING_PAUSED
            }

            RECORDING_PAUSED -> {
                stopAndReleasePreviewPlayer()
                val cursorMs = binding.recorderVisualizer.getCurrentCursorMs()
                val totalMs = binding.recorderVisualizer.getTotalRecordedMs()
                val resumeFromMs = if (cursorMs < totalMs - 250L) cursorMs else -1L

                Intent(context, RecorderService::class.java).apply {
                    action = RESUME_FROM_POSITION
                    putExtra(EXTRA_RESUME_POSITION_MS, resumeFromMs)
                    context.startService(this)
                }
                status = RECORDING_RUNNING
            }

            else -> {
                val micKey = context.config.preferredMicKey
                val host = context as? MemoryHostActivity
                if (AudioInputDeviceHelper.isKeyBluetooth(micKey) &&
                    !AudioInputDeviceHelper.hasBluetoothConnectPermission(context) &&
                    host != null
                ) {
                    host.requestBluetoothConnectPermission { granted ->
                        if (!granted) {
                            context.toast(R.string.bluetooth_permission_needed)
                        }
                        startRecording()
                        status = RECORDING_RUNNING
                        refreshView()
                    }
                    return
                }
                startRecording()
                status = RECORDING_RUNNING
            }
        }

        refreshView()
    }

    private fun startRecording() {
        ensureBackgroundThread {
            RecordingMemoryHelper.clearPendingSession(context)
        }
        Intent(context, RecorderService::class.java).apply {
            context.startService(this)
        }
    }

    private fun showCancelRecordingDialog() {
        val activity = context as? BaseSimpleActivity ?: return
        ConfirmationDialog(
            activity = activity,
            message = activity.getString(R.string.discard_recording_confirmation),
            dialogTitle = activity.getString(R.string.discard_recording)
        ) {
            cancelRecording()
        }
    }

    private fun cancelRecording() {
        stopAndReleasePreviewPlayer()
        previewAudioPath = null
        currentBookmarksMs.clear()
        status = RECORDING_STOPPED
        ensureBackgroundThread {
            RecordingMemoryHelper.clearPendingSession(context)
        }
        Intent(context, RecorderService::class.java).apply {
            action = CANCEL_RECORDING
            context.startService(this)
        }
        refreshView()
    }

    private fun saveRecording() {
        stopAndReleasePreviewPlayer()
        previewAudioPath = null
        currentBookmarksMs.clear()
        status = RECORDING_STOPPED
        Intent(context, RecorderService::class.java).apply {
            action = org.fossify.voicerecorder.helpers.SAVE_RECORDING
            context.startService(this)
        }
        refreshView()
    }

    @SuppressLint("DiscouragedApi")
    private fun refreshView() {
        val isActive = status != RECORDING_STOPPED
        val isPaused = status == RECORDING_PAUSED
        val isRunning = status == RECORDING_RUNNING

        binding.recorderMemoryActionsHolder.beVisibleIf(isActive)
        binding.cancelRecordingHolder.beVisibleIf(isActive)
        binding.saveRecordingHolder.beVisibleIf(isActive)
        refreshPendingMemoryUi()

        binding.previewSkipStartBtn.beVisibleIf(isPaused)
        binding.previewPlayPauseBtn.beVisibleIf(isPaused)
        binding.previewSkipEndBtn.beVisibleIf(isPaused)
        binding.addBookmarkBtn.beVisibleIf(isRunning || isPaused)
        binding.addBookmarkBtn.apply {
            if (isPaused) {
                text = ""
                iconPadding = 0
                setPadding(0, 0, 0, 0)
                layoutParams.width = (48 * resources.displayMetrics.density).toInt()
            } else {
                text = context.getString(R.string.add_bookmark)
                iconPadding = (6 * resources.displayMetrics.density).toInt()
                val hPad = (16 * resources.displayMetrics.density).toInt()
                setPadding(hPad, 0, hPad, 0)
                layoutParams.width = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            }
            requestLayout()
        }

        binding.recorderVisualizer.isLiveRecording = isRunning
        binding.recorderVisualizer.isPausedState = isPaused
        binding.recorderVisualizer.isScrubbingEnabled = isPaused

        updateBookmarkPill()
        updateToggleButtonAppearance()

        when (status) {
            RECORDING_PAUSED -> {
                binding.recordingDuration.alpha = 0.72f
                binding.silenceWaitingPill.beVisibleIf(false)
            }

            RECORDING_RUNNING -> {
                stopAndReleasePreviewPlayer()
                binding.recordingDuration.alpha = 1f
                if (context.config.keepScreenOn) {
                    context.getActivity().setKeepScreenAwake(true)
                }
            }

            else -> {
                stopAndReleasePreviewPlayer()
                previewAudioPath = null
                currentBookmarksMs.clear()
                binding.recorderVisualizer.recreate()
                binding.recordingDuration.alpha = 0.45f
                binding.silenceWaitingPill.beVisibleIf(false)
                updateHeaderTimerMs(0L)
                updateBookmarkPill()
            }
        }
    }

    @Suppress("unused")
    @Subscribe(threadMode = ThreadMode.MAIN)
    fun gotDurationEvent(event: Events.RecordingDuration) {
        if (status == RECORDING_RUNNING || !isScrubbingWaveform) {
            updateHeaderTimerMs(event.elapsedMs)
        }
    }

    @Suppress("unused")
    @Subscribe(threadMode = ThreadMode.MAIN)
    fun gotStatusEvent(event: Events.RecordingStatus) {
        status = event.status
        refreshView()
    }

    @Suppress("unused")
    @Subscribe(threadMode = ThreadMode.MAIN)
    fun gotAmplitudeEvent(event: Events.RecordingAmplitude) {
        if (status == RECORDING_RUNNING) {
            binding.recorderVisualizer.update(event.amplitude, event.elapsedMs, event.smoothedSample)
        }
    }

    @Suppress("unused")
    @Subscribe(threadMode = ThreadMode.MAIN)
    fun gotPausedPreviewEvent(event: Events.RecordingPausedPreview) {
        previewAudioPath = event.previewPath
        if (previewAudioPath == null) {
            stopAndReleasePreviewPlayer()
        } else if (status == RECORDING_PAUSED) {
            ensurePreviewPlayerPrepared()
        }
    }

    @Suppress("unused")
    @Subscribe(threadMode = ThreadMode.MAIN)
    fun gotTimelineStateEvent(event: Events.RecordingTimelineState) {
        val prevStatus = status
        status = event.status
        previewAudioPath = event.previewPath
        currentBookmarksMs.clear()
        currentBookmarksMs.addAll(event.bookmarksMs)

        val wasEmpty = binding.recorderVisualizer.getTotalRecordedMs() == 0L
        val snapToEnd = status == RECORDING_RUNNING ||
            prevStatus == RECORDING_RUNNING ||
            wasEmpty

        binding.recorderVisualizer.syncState(
            amplitudes = event.amplitudes,
            pauseMarksMs = event.pauseMarksMs,
            bookmarksMs = event.bookmarksMs,
            recordedMs = event.totalDurationMs,
            snapCursorToEnd = snapToEnd
        )

        if (prevStatus != status) {
            refreshView()
        } else {
            updateBookmarkPill()
        }

        if (snapToEnd) {
            updateHeaderTimerMs(binding.recorderVisualizer.getCurrentCursorMs())
        }

        if (status == RECORDING_PAUSED && previewAudioPath != null) {
            ensurePreviewPlayerPrepared()
        }
    }

    @Suppress("unused")
    @Subscribe(threadMode = ThreadMode.MAIN)
    fun gotContinueRecordingRequested(@Suppress("UNUSED_PARAMETER") event: Events.ContinueRecordingRequested) {
        stopAndReleasePreviewPlayer()
        previewAudioPath = null
        currentBookmarksMs.clear()
        status = RECORDING_STOPPED
        ensureBackgroundThread {
            RecordingMemoryHelper.clearPendingSession(context)
        }
        binding.recorderVisualizer.recreate()
        binding.silenceWaitingPill.beVisibleIf(false)
        updateHeaderTimerMs(0L)
        refreshView()
    }

    @Suppress("unused")
    @Subscribe(threadMode = ThreadMode.MAIN)
    fun gotSilencePausedState(event: Events.RecordingSilencePausedState) {
        binding.silenceWaitingPill.beVisibleIf(
            event.isSilentPaused && status == RECORDING_RUNNING && context.config.autoPauseOnSilence
        )
    }

    @Suppress("unused")
    @Subscribe(threadMode = ThreadMode.MAIN)
    fun gotMemoryUpdated(@Suppress("UNUSED_PARAMETER") event: Events.RecordingMemoryUpdated) {
        if (status != RECORDING_STOPPED) {
            refreshPendingMemoryUi()
        }
    }
}
