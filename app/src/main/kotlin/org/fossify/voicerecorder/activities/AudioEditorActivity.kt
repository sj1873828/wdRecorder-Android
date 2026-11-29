package org.fossify.voicerecorder.activities

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.PopupMenu
import android.widget.SeekBar
import androidx.activity.OnBackPressedCallback
import androidx.core.graphics.ColorUtils
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import org.fossify.commons.dialogs.ConfirmationDialog
import org.fossify.commons.dialogs.RadioGroupDialog
import org.fossify.commons.extensions.applyColorFilter
import org.fossify.commons.extensions.beGone
import org.fossify.commons.extensions.beVisible
import org.fossify.commons.extensions.beVisibleIf
import org.fossify.commons.extensions.getAlertDialogBuilder
import org.fossify.commons.extensions.getColoredDrawableWithColor
import org.fossify.commons.extensions.getContrastColor
import org.fossify.commons.extensions.getFormattedDuration
import org.fossify.commons.extensions.getProperBackgroundColor
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.setupDialogStuff
import org.fossify.commons.extensions.sharePathIntent
import org.fossify.commons.extensions.showErrorToast
import org.fossify.commons.extensions.toast
import org.fossify.commons.extensions.updateTextColors
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.commons.models.RadioItem
import org.fossify.voicerecorder.BuildConfig
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.databinding.ActivityAudioEditorBinding
import org.fossify.voicerecorder.databinding.DialogInterWordSilenceBinding
import org.fossify.voicerecorder.extensions.config
import org.fossify.voicerecorder.helpers.AudioAnalysisResult
import org.fossify.voicerecorder.helpers.AudioEditEngine
import org.fossify.voicerecorder.helpers.DiagnosticLogger
import org.fossify.voicerecorder.helpers.EXTRA_CLOUD_UPLOAD_URL
import org.fossify.voicerecorder.helpers.EXTRA_EDIT_RECORDING_PATH
import org.fossify.voicerecorder.helpers.EXTRA_EDIT_RECORDING_TITLE
import org.fossify.voicerecorder.helpers.EXTRA_OPEN_IN_EDITOR
import org.fossify.voicerecorder.models.Events
import org.fossify.voicerecorder.models.Recording
import org.fossify.voicerecorder.views.EditableWaveformView
import org.fossify.voicerecorder.views.WaveformSeekBarView
import org.fossify.voicerecorder.views.OverviewWaveformBarView
import org.greenrobot.eventbus.EventBus
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

class AudioEditorActivity : SimpleActivity() {

    companion object {
        private const val PROGRESS_TICK_MS = 40L
        private const val FINE_STEP_MS = 100L
        private const val SKIP_DELTA_MS = 5000L

        fun start(context: Context, recording: Recording, openInEditor: Boolean) {
            Intent(context, AudioEditorActivity::class.java).apply {
                putExtra(EXTRA_EDIT_RECORDING_PATH, recording.path)
                putExtra(EXTRA_EDIT_RECORDING_TITLE, recording.title)
                putExtra(EXTRA_OPEN_IN_EDITOR, openInEditor)
                context.startActivity(this)
            }
        }

        fun startForCloud(context: Context, title: String, localFilePath: String, cloudUploadUrl: String, openInEditor: Boolean) {
            Intent(context, AudioEditorActivity::class.java).apply {
                putExtra(EXTRA_EDIT_RECORDING_PATH, localFilePath)
                putExtra(EXTRA_EDIT_RECORDING_TITLE, title)
                putExtra(EXTRA_CLOUD_UPLOAD_URL, cloudUploadUrl)
                putExtra(EXTRA_OPEN_IN_EDITOR, openInEditor)
                context.startActivity(this)
            }
        }
    }

    private data class EditSnapshot(
        val audioFile: File,
        val analysis: AudioAnalysisResult,
        val bookmarks: List<Long>
    )

    private lateinit var binding: ActivityAudioEditorBinding

    private var recordingPath: String = ""
    private var recordingTitle: String = ""
    private var isEditorMode: Boolean = false
    private var isCutMode: Boolean = false
    private var isLoopActive: Boolean = false
    private var isBusy: Boolean = false

    private var extensionType: Int = 0
    private var extensionStr: String = "m4a"
    private lateinit var workDir: File

    private var currentSnapshot: EditSnapshot? = null
    private val undoStack = ArrayDeque<EditSnapshot>()
    private val redoStack = ArrayDeque<EditSnapshot>()
    private var hasCommittedEditStep: Boolean = false
    private var activeBookmarkIndex: Int = 0
    private var currentBookmarks = ArrayList<Long>()

    private var player: ExoPlayer? = null
    private val uiHandler = Handler(Looper.getMainLooper())

    private val progressTicker = object : Runnable {
        override fun run() {
            val exo = player ?: return
            if (exo.isPlaying) {
                val posMs = exo.currentPosition.coerceAtLeast(0L)
                val totalMs = currentSnapshot?.analysis?.durationMs ?: 0L

                if (isLoopActive && !isEditorMode) {
                    val loopStart = binding.editableWaveformView.getSelectionStartMs()
                    val loopEnd = binding.editableWaveformView.getSelectionEndMs()
                    if (loopEnd - loopStart >= 200L && posMs >= loopEnd) {
                        exo.seekTo(loopStart)
                        binding.editableWaveformView.setPlaybackSync(
                            isPlaying = true,
                            positionMs = loopStart,
                            speed = config.getPlaybackSpeed(),
                            forceSnap = true
                        )
                        updatePlaybackTimeUi(loopStart)
                        uiHandler.postDelayed(this, PROGRESS_TICK_MS)
                        return
                    }
                } else if (isEditorMode && !isCutMode) {
                    val selEnd = binding.editableWaveformView.getSelectionEndMs()
                    val selStart = binding.editableWaveformView.getSelectionStartMs()
                    if (selEnd < totalMs - 150L && posMs >= selEnd && posMs <= selEnd + 400L) {
                        exo.pause()
                        exo.seekTo(selStart)
                        binding.editableWaveformView.setPlaybackSync(
                            isPlaying = false,
                            positionMs = selStart,
                            speed = config.getPlaybackSpeed(),
                            forceSnap = true
                        )
                        updatePlaybackTimeUi(selStart)
                        return
                    }
                }

                binding.editableWaveformView.setPlaybackSync(
                    isPlaying = true,
                    positionMs = posMs,
                    speed = config.getPlaybackSpeed(),
                    forceSnap = false
                )
                updatePlaybackTimeUi(posMs)
                uiHandler.postDelayed(this, PROGRESS_TICK_MS)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAudioEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)

        recordingPath = intent.getStringExtra(EXTRA_EDIT_RECORDING_PATH).orEmpty()
        recordingTitle = intent.getStringExtra(EXTRA_EDIT_RECORDING_TITLE).orEmpty()
        isEditorMode = intent.getBooleanExtra(EXTRA_OPEN_IN_EDITOR, false)

        if (recordingPath.isBlank()) {
            finish()
            return
        }

        val hintName = if (recordingTitle.isNotBlank()) recordingTitle else recordingPath
        extensionType = AudioEditEngine.resolveExtensionType(hintName)
        extensionStr = AudioEditEngine.resolveFileExtension(hintName)
        workDir = File(cacheDir, "audio_editor_${System.currentTimeMillis()}").apply { mkdirs() }
        currentBookmarks.addAll(config.getBookmarksForPath(recordingPath))

        setupInsets()
        setupBackNavigation()
        initPlayer()
        setupClickListeners()
        applyThemeColors()
        updateModeUi()
        loadInitialAudio()
    }

    override fun onResume() {
        super.onResume()
        applyThemeColors()
        applySavedAudioSettings()
    }

    override fun onPause() {
        super.onPause()
        pauseAudio()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(progressTicker)
        try {
            player?.stop()
            player?.release()
        } catch (_: Exception) {
        }
        player = null
        workDir.deleteRecursively()
        super.onDestroy()
    }

    private fun setupInsets() {
        setupEdgeToEdge(padBottomSystem = listOf(binding.bottomControlsContainer))
        ViewCompat.setOnApplyWindowInsetsListener(binding.editorToolbar) { view, insets ->
            val top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            view.updatePadding(top = top)
            insets
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleBackAction()
            }
        })
    }

    private fun handleBackAction() {
        val openedDirectlyInEditor = intent.getBooleanExtra(EXTRA_OPEN_IN_EDITOR, false)
        if (isEditorMode && !openedDirectlyInEditor && !hasCommittedEditStep) {
            // Returning from Editor back to Waveform Player view seamlessly
            isEditorMode = false
            updateModeUi()
            return
        }

        if (hasUnsavedEdits()) {
            ConfirmationDialog(
                activity = this,
                messageId = R.string.discard_changes_confirmation,
                positive = R.string.discard,
                negative = org.fossify.commons.R.string.cancel
            ) {
                finish()
            }
        } else {
            finish()
        }
    }

    private fun hasUnsavedEdits(): Boolean {
        return hasCommittedEditStep || undoStack.isNotEmpty()
    }

    private fun initPlayer() {
        player = ExoPlayer.Builder(this)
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
                setPlaybackSpeed(config.getPlaybackSpeed())
                skipSilenceEnabled = config.skipSilenceEnabled
                addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_ENDED) {
                            uiHandler.removeCallbacks(progressTicker)
                            if (isLoopActive && !isEditorMode) {
                                val loopStart = binding.editableWaveformView.getSelectionStartMs()
                                seekTo(loopStart)
                                binding.editableWaveformView.setPlaybackSync(
                                    isPlaying = true,
                                    positionMs = loopStart,
                                    speed = config.getPlaybackSpeed(),
                                    forceSnap = true
                                )
                                play()
                                return
                            }
                            binding.editableWaveformView.setPlaybackSync(
                                isPlaying = false,
                                positionMs = currentPosition.coerceAtLeast(0L),
                                speed = config.getPlaybackSpeed(),
                                forceSnap = true
                            )
                            updatePlayButtonIcons(false)
                        }
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        updatePlayButtonIcons(isPlaying)
                        uiHandler.removeCallbacks(progressTicker)
                        binding.editableWaveformView.setPlaybackSync(
                            isPlaying = isPlaying,
                            positionMs = currentPosition.coerceAtLeast(0L),
                            speed = config.getPlaybackSpeed(),
                            forceSnap = !isPlaying
                        )
                        if (isPlaying) {
                            uiHandler.post(progressTicker)
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        DiagnosticLogger.logError(this@AudioEditorActivity, "AudioEditor", "Error reproduciendo en editor '$recordingTitle'", error)
                        showErrorToast(error)
                        updatePlayButtonIcons(false)
                    }
                })
            }
    }

    private fun setupClickListeners() {
        binding.editorTitleTv.text = recordingTitle.ifBlank { getString(R.string.player) }
        binding.editorBackBtn.setOnClickListener { handleBackAction() }

        binding.topSwitchEditorBtn.setOnClickListener { switchToEditorMode() }
        binding.studioEditBtn.setOnClickListener { switchToEditorMode() }

        binding.topPlayerMoreBtn.setOnClickListener { anchor ->
            showPlayerOverflowMenu(anchor)
        }

        binding.topSilenceToolsBtn.setOnClickListener { anchor ->
            showSilenceToolsMenu(anchor)
        }

        binding.topSaveBtn.setOnClickListener {
            saveAndExit()
        }

        // Editor Mode Tabs: Recortar / Cortar
        binding.tabTrim.setOnClickListener {
            isCutMode = false
            updateEditorTabVisuals()
            binding.editableWaveformView.isCutMode = false
            updateEditorTimeLabels()
        }
        binding.tabCut.setOnClickListener {
            isCutMode = true
            updateEditorTabVisuals()
            binding.editableWaveformView.isCutMode = true
            updateEditorTimeLabels()
        }

        // Fine +/- nudges
        binding.startMinusBtn.setOnClickListener { nudgeSelectionStart(-FINE_STEP_MS) }
        binding.startPlusBtn.setOnClickListener { nudgeSelectionStart(FINE_STEP_MS) }
        binding.endMinusBtn.setOnClickListener { nudgeSelectionEnd(-FINE_STEP_MS) }
        binding.endPlusBtn.setOnClickListener { nudgeSelectionEnd(FINE_STEP_MS) }

        // Undo / Redo / Apply / Zoom
        binding.undoBtn.setOnClickListener { performUndo() }
        binding.redoBtn.setOnClickListener { performRedo() }
        binding.applySelectionBtn.setOnClickListener { applyPendingSelectionEdit() }
        binding.zoomInBtn.setOnClickListener { binding.editableWaveformView.zoomIn() }
        binding.zoomOutBtn.setOnClickListener { binding.editableWaveformView.zoomOut() }

        binding.startTimePill.setOnClickListener {
            binding.editableWaveformView.pendingPlacement = EditableWaveformView.PendingPlacementTarget.START
            binding.editorOverviewBar.pendingPlacement = EditableWaveformView.PendingPlacementTarget.START
            toast(R.string.tap_wave_for_start)
            updatePlacementHighlightUi()
        }
        binding.startTimeTv.setOnClickListener { binding.startTimePill.performClick() }

        binding.endTimePill.setOnClickListener {
            binding.editableWaveformView.pendingPlacement = EditableWaveformView.PendingPlacementTarget.END
            binding.editorOverviewBar.pendingPlacement = EditableWaveformView.PendingPlacementTarget.END
            toast(R.string.tap_wave_for_end)
            updatePlacementHighlightUi()
        }
        binding.endTimeTv.setOnClickListener { binding.endTimePill.performClick() }

        binding.editableWaveformView.onPlacementCompleted = {
            updatePlacementHighlightUi()
        }
        binding.editorOverviewBar.listener = object : OverviewWaveformBarView.Listener {
            override fun onOverviewSelectionChanged(startMs: Long, endMs: Long) {
                binding.editableWaveformView.setSelectionRangeMs(startMs, endMs, notify = true)
            }

            override fun onOverviewScrubOrPan(positionMs: Long) {
                seekAudioTo(positionMs)
            }
        }

        // Player mode bookmark & A-B loop tools
        binding.studioBookmarkBtn.setOnClickListener { addBookmarkAtCurrentPosition() }
        binding.bookmarkAddInlineBtn.setOnClickListener { addBookmarkAtCurrentPosition() }
        binding.bookmarkDeleteBtn.setOnClickListener { removeActiveBookmark() }
        binding.bookmarkJumpPill.setOnClickListener { jumpToNextBookmark() }

        binding.studioLoopBtn.setOnClickListener { toggleLoopAbMode() }
        binding.loopSetABtn.setOnClickListener { setLoopPointAFromCursor() }
        binding.loopSetBBtn.setOnClickListener { setLoopPointBFromCursor() }

        // Speed & Skip Silence (shared across both modes)
        binding.studioSkipSilenceBtn.setOnClickListener { toggleSkipSilence() }
        binding.editorSkipSilenceBtn.setOnClickListener { toggleSkipSilence() }
        binding.studioSpeedBtn.setOnClickListener { showSpeedDialog() }
        binding.editorSpeedBtn.setOnClickListener { showSpeedDialog() }

        // Transport controls
        binding.studioPlayPauseBtn.setOnClickListener { togglePlayPause() }
        binding.editorPlayPauseBtn.setOnClickListener { togglePlayPause() }

        binding.studioReplay5Btn.setOnClickListener { seekByDelta(-SKIP_DELTA_MS) }
        binding.studioForward5Btn.setOnClickListener { seekByDelta(SKIP_DELTA_MS) }

        binding.editorJumpStartBtn.setOnClickListener {
            val target = if (binding.editableWaveformView.getSelectionStartMs() > 0L && !isCutMode) {
                binding.editableWaveformView.getSelectionStartMs()
            } else {
                0L
            }
            seekAudioTo(target)
        }
        binding.editorJumpEndBtn.setOnClickListener {
            val total = currentSnapshot?.analysis?.durationMs ?: 0L
            val selEnd = binding.editableWaveformView.getSelectionEndMs()
            val target = if (selEnd < total && !isCutMode) selEnd else total
            seekAudioTo(target)
        }

        // Player mode WaveformSeekBar
        binding.studioSeekbar.setOnWaveformSeekListener(object : WaveformSeekBarView.OnWaveformSeekListener {
            override fun onProgressChanged(progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    seekAudioTo(progress.toLong())
                }
            }

            override fun onStartTrackingTouch() {}
            override fun onStopTrackingTouch() {}
        })

        // Waveform listener
        binding.editableWaveformView.listener = object : EditableWaveformView.Listener {
            override fun onSeekRequested(positionMs: Long, fromUser: Boolean) {
                if (fromUser) {
                    seekAudioTo(positionMs)
                }
            }

            override fun onSelectionChanged(startMs: Long, endMs: Long, fromUser: Boolean) {
                updateEditorTimeLabels()
                updateLoopRangeText()
                updateUndoRedoApplyButtons()
            }

            override fun onZoomChanged(zoomFactor: Float) {}

            override fun onBookmarkClicked(bookmarkMs: Long, index: Int) {
                activeBookmarkIndex = index
                seekAudioTo(bookmarkMs)
                updateBookmarkStripUi()
            }
        }
    }

    private fun switchToEditorMode() {
        isEditorMode = true
        isLoopActive = false
        val total = currentSnapshot?.analysis?.durationMs ?: 0L
        binding.editableWaveformView.setSelectionRangeMs(0L, total, notify = false)
        updateModeUi()
    }

    private fun loadInitialAudio() {
        setBusyState(true)
        ensureBackgroundThread {
            val initialFile = File(workDir, "step_0.$extensionStr")
            val copied = AudioEditEngine.copySourceToWorkingFile(this, recordingPath, initialFile)
            if (!copied) {
                runOnUiThread {
                    setBusyState(false)
                    toast(R.string.edit_failed)
                    finish()
                }
                return@ensureBackgroundThread
            }

            val analysis = AudioEditEngine.analyzeAudioFile(initialFile)
            val snapshot = EditSnapshot(
                audioFile = initialFile,
                analysis = analysis,
                bookmarks = currentBookmarks.toList()
            )
            runOnUiThread {
                setBusyState(false)
                applySnapshotToUi(snapshot, resetSelection = true)
            }
        }
    }

    private fun applySnapshotToUi(snapshot: EditSnapshot, resetSelection: Boolean) {
        currentSnapshot = snapshot
        currentBookmarks.clear()
        currentBookmarks.addAll(snapshot.bookmarks)

        val durationMs = snapshot.analysis.durationMs
        binding.editableWaveformView.setWaveformData(
            peaks = snapshot.analysis.peaks,
            bucketMs = snapshot.analysis.bucketMs,
            durationMs = durationMs,
            bookmarks = currentBookmarks,
            resetSelection = resetSelection
        )

        binding.studioSeekbar.max = durationMs.toInt().coerceAtLeast(1)
        binding.studioSeekbar.progress = 0
        binding.studioTotalTimeTv.text = formatMmSs(durationMs)
        updatePlaybackTimeUi(0L)
        updateEditorTimeLabels()
        updateBookmarkStripUi()
        updateLoopRangeText()
        updateUndoRedoApplyButtons()

        player?.let { exo ->
            exo.stop()
            exo.setPlaybackSpeed(config.getPlaybackSpeed())
            exo.skipSilenceEnabled = config.skipSilenceEnabled
            exo.setMediaItem(MediaItem.fromUri(snapshot.audioFile.toUri()))
            exo.prepare()
        }
    }

    private fun updateModeUi() {
        binding.playerTopActions.beVisibleIf(!isEditorMode)
        binding.editorTopActions.beVisibleIf(isEditorMode)
        binding.editorHeaderSection.beVisibleIf(isEditorMode)
        binding.playerMiddleStrip.beVisibleIf(!isEditorMode)
        binding.editorActionPillsRow.beVisibleIf(isEditorMode)
        binding.playerBottomCard.beVisibleIf(!isEditorMode)
        binding.editorBottomBar.beVisibleIf(isEditorMode)

        binding.editableWaveformView.displayMode = if (isEditorMode) {
            EditableWaveformView.DisplayMode.EDITOR_RANGE
        } else {
            EditableWaveformView.DisplayMode.PLAYER_SCROLL
        }
        binding.editableWaveformView.isCutMode = isEditorMode && isCutMode
        binding.editableWaveformView.isLoopRangeVisible = !isEditorMode && isLoopActive

        binding.playerLoopBar.beVisibleIf(!isEditorMode && isLoopActive)
        binding.studioLoopUnderline.beVisibleIf(isLoopActive)

        updateEditorTabVisuals()
        updateEditorTimeLabels()
        updateUndoRedoApplyButtons()
    }

    private fun updateEditorTabVisuals() {
        val primary = getProperPrimaryColor()
        val text = getProperTextColor()
        val dimText = ColorUtils.setAlphaComponent(text, 145)

        binding.tabTrimLabel.setTextColor(if (!isCutMode) text else dimText)
        binding.tabCutLabel.setTextColor(if (isCutMode) text else dimText)
        binding.tabTrimIndicator.setBackgroundColor(primary)
        binding.tabCutIndicator.setBackgroundColor(primary)
        binding.tabTrimIndicator.beVisibleIf(!isCutMode)
        binding.tabCutIndicator.beVisibleIf(isCutMode)
    }

    private fun updateEditorTimeLabels() {
        val totalMs = currentSnapshot?.analysis?.durationMs ?: 0L
        val startMs = binding.editableWaveformView.getSelectionStartMs()
        val endMs = binding.editableWaveformView.getSelectionEndMs()

        binding.startTimeTv.text = formatMmSsTenths(startMs)
        binding.endTimeTv.text = formatMmSsTenths(endMs)

        val resultingMs = if (isCutMode) {
            (totalMs - (endMs - startMs)).coerceAtLeast(0L)
        } else {
            (endMs - startMs).coerceAtLeast(0L)
        }
        binding.totalResultTimeTv.text = formatMmSsTenths(resultingMs)
    }

    private fun nudgeSelectionStart(deltaMs: Long) {
        val startMs = binding.editableWaveformView.getSelectionStartMs()
        val endMs = binding.editableWaveformView.getSelectionEndMs()
        val nextStart = (startMs + deltaMs).coerceIn(0L, (endMs - 200L).coerceAtLeast(0L))
        binding.editableWaveformView.setSelectionRangeMs(nextStart, endMs, notify = true)
    }

    private fun nudgeSelectionEnd(deltaMs: Long) {
        val totalMs = currentSnapshot?.analysis?.durationMs ?: 0L
        val startMs = binding.editableWaveformView.getSelectionStartMs()
        val endMs = binding.editableWaveformView.getSelectionEndMs()
        val nextEnd = (endMs + deltaMs).coerceIn((startMs + 200L).coerceAtMost(totalMs), totalMs)
        binding.editableWaveformView.setSelectionRangeMs(startMs, nextEnd, notify = true)
    }

    private fun hasMeaningfulSelection(): Boolean {
        val totalMs = currentSnapshot?.analysis?.durationMs ?: return false
        val startMs = binding.editableWaveformView.getSelectionStartMs()
        val endMs = binding.editableWaveformView.getSelectionEndMs()
        return startMs > 120L || endMs < totalMs - 120L
    }

    private fun buildKeepRangesFromSelection(): List<LongRange> {
        val totalMs = currentSnapshot?.analysis?.durationMs ?: return emptyList()
        val startMs = binding.editableWaveformView.getSelectionStartMs()
        val endMs = binding.editableWaveformView.getSelectionEndMs()
        if (endMs - startMs < 150L) return emptyList()

        return if (!isCutMode) {
            listOf(startMs..endMs)
        } else {
            AudioEditEngine.invertCutRangesToKeepRanges(listOf(startMs..endMs), totalMs)
        }
    }

    private fun applyPendingSelectionEdit(onFinished: (() -> Unit)? = null) {
        if (isBusy) return
        val snap = currentSnapshot ?: return
        if (!hasMeaningfulSelection()) {
            if (onFinished != null) {
                onFinished()
            } else {
                toast(R.string.invalid_edit_range)
            }
            return
        }

        val keepRanges = buildKeepRangesFromSelection()
        if (keepRanges.isEmpty()) {
            toast(R.string.invalid_edit_range)
            return
        }

        executeEditRanges(snap, keepRanges, onFinished)
    }

    private fun executeEditRanges(
        snap: EditSnapshot,
        keepRanges: List<LongRange>,
        onFinished: (() -> Unit)? = null
    ) {
        pauseAudio()
        setBusyState(true)
        ensureBackgroundThread {
            val stepId = System.currentTimeMillis()
            val outFile = File(workDir, "edit_$stepId.$extensionStr")
            val ok = AudioEditEngine.renderKeepRangesToFile(
                sourceFile = snap.audioFile,
                keepRangesMs = keepRanges,
                outputFile = outFile,
                extension = extensionType
            )
            if (!ok || !outFile.exists() || outFile.length() <= 0L) {
                outFile.delete()
                runOnUiThread {
                    setBusyState(false)
                    toast(R.string.edit_failed)
                }
                return@ensureBackgroundThread
            }

            val newAnalysis = AudioEditEngine.analyzeAudioFile(outFile)
            val newBookmarks = AudioEditEngine.remapBookmarksForKeptRanges(snap.bookmarks, keepRanges)
            val nextSnapshot = EditSnapshot(outFile, newAnalysis, newBookmarks)

            runOnUiThread {
                undoStack.addLast(snap)
                redoStack.clear()
                hasCommittedEditStep = true
                setBusyState(false)
                applySnapshotToUi(nextSnapshot, resetSelection = true)
                onFinished?.invoke()
            }
        }
    }

    private fun performUndo() {
        if (isBusy || undoStack.isEmpty()) return
        val prev = undoStack.removeLast()
        currentSnapshot?.let { redoStack.addLast(it) }
        pauseAudio()
        hasCommittedEditStep = undoStack.isNotEmpty()
        applySnapshotToUi(prev, resetSelection = true)
    }

    private fun performRedo() {
        if (isBusy || redoStack.isEmpty()) return
        val next = redoStack.removeLast()
        currentSnapshot?.let { undoStack.addLast(it) }
        pauseAudio()
        hasCommittedEditStep = true
        applySnapshotToUi(next, resetSelection = true)
    }

    private fun showPlayerOverflowMenu(anchor: android.view.View) {
        PopupMenu(this, anchor).apply {
            menu.add(0, 1, 0, R.string.edit_audio)
            menu.add(0, 2, 1, R.string.trim_edges_silence)
            menu.add(0, 3, 2, R.string.trim_inter_word_silence)
            menu.add(0, 4, 3, org.fossify.commons.R.string.share)
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> switchToEditorMode()
                    2 -> {
                        switchToEditorMode()
                        trimLeadingAndTrailingSilence()
                    }
                    3 -> {
                        switchToEditorMode()
                        showInterWordSilenceDialog()
                    }
                    4 -> sharePathIntent(recordingPath, BuildConfig.APPLICATION_ID)
                }
                true
            }
            show()
        }
    }

    private fun showSilenceToolsMenu(anchor: android.view.View) {
        PopupMenu(this, anchor).apply {
            menu.add(0, 1, 0, R.string.trim_edges_silence)
            menu.add(0, 2, 1, R.string.trim_inter_word_silence)
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> trimLeadingAndTrailingSilence()
                    2 -> showInterWordSilenceDialog()
                }
                true
            }
            show()
        }
    }

    private fun trimLeadingAndTrailingSilence() {
        if (isBusy) return
        val snap = currentSnapshot ?: return
        val keepRanges = AudioEditEngine.detectEdgeTrimRanges(snap.analysis)
        if (keepRanges.isEmpty()) {
            toast(R.string.no_silence_to_trim)
            return
        }
        executeEditRanges(snap, keepRanges) {
            toast(R.string.edge_silence_removed)
        }
    }

    private fun showInterWordSilenceDialog() {
        val dialogBinding = DialogInterWordSilenceBinding.inflate(layoutInflater)
        val initialMs = config.interWordSilenceMs.coerceIn(150L, 2000L)
        val primaryColor = getProperPrimaryColor()

        fun updateLabel(ms: Long) {
            dialogBinding.silenceValueLabel.text = getString(R.string.inter_word_silence_value_ms, ms.toInt())
        }

        dialogBinding.silenceValueLabel.setTextColor(primaryColor)
        dialogBinding.silenceSlider.apply {
            value = ((initialMs / 50L) * 50L).toFloat().coerceIn(valueFrom, valueTo)
            thumbTintList = ColorStateList.valueOf(primaryColor)
            trackActiveTintList = ColorStateList.valueOf(primaryColor)
            addOnChangeListener { _, value, _ ->
                updateLabel(value.toLong())
            }
        }
        updateLabel(initialMs)

        dialogBinding.preset250.setOnClickListener { dialogBinding.silenceSlider.value = 250f }
        dialogBinding.preset400.setOnClickListener { dialogBinding.silenceSlider.value = 400f }
        dialogBinding.preset800.setOnClickListener { dialogBinding.silenceSlider.value = 800f }

        getAlertDialogBuilder()
            .setPositiveButton(R.string.apply_edit) { _, _ ->
                val chosenMs = dialogBinding.silenceSlider.value.toLong().coerceIn(150L, 2000L)
                // Persist user's chosen duration as the new default for all future trims!
                config.interWordSilenceMs = chosenMs
                trimInterWordSilences(chosenMs)
            }
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .apply {
                setupDialogStuff(dialogBinding.root, this, R.string.inter_word_silence_title)
            }
    }

    private fun trimInterWordSilences(maxSilenceMs: Long) {
        if (isBusy) return
        val snap = currentSnapshot ?: return
        val keepRanges = AudioEditEngine.detectInterWordTrimRanges(snap.analysis, maxSilenceMs)
        if (keepRanges.isEmpty()) {
            toast(R.string.no_silence_to_trim)
            return
        }
        executeEditRanges(snap, keepRanges) {
            toast(getString(R.string.inter_word_silence_removed, maxSilenceMs.toInt()))
        }
    }

    private fun saveAndExit() {
        if (isBusy) return
        val snap = currentSnapshot ?: return

        if (isEditorMode && hasMeaningfulSelection()) {
            // Apply pending handle selection before committing back to recording file
            applyPendingSelectionEdit {
                commitWorkingFileAndFinish()
            }
            return
        }

        if (!hasUnsavedEdits()) {
            // Save any updated bookmarks and exit cleanly
            config.saveBookmarksForPath(recordingPath, currentBookmarks)
            finish()
            return
        }

        commitWorkingFileAndFinish()
    }

    private fun commitWorkingFileAndFinish() {
        val snap = currentSnapshot ?: return
        pauseAudio()
        setBusyState(true)
        ensureBackgroundThread {
            val saved = AudioEditEngine.saveWorkingFileBack(this, recordingPath, snap.audioFile)
            runOnUiThread {
                setBusyState(false)
                if (saved) {
                    config.saveBookmarksForPath(recordingPath, currentBookmarks)
                    EventBus.getDefault().post(Events.RecordingCompleted())
                    toast(R.string.audio_edited_saved)
                    finish()
                } else {
                    DiagnosticLogger.logError(this, "AudioEditor", "Error guardando cambios de edición en '$recordingTitle'")
                    toast(R.string.edit_failed)
                }
            }
        }
    }

    // Bookmarks
    private fun addBookmarkAtCurrentPosition() {
        val posMs = binding.editableWaveformView.getCursorMs()
        if (currentBookmarks.none { kotlin.math.abs(it - posMs) < 300L }) {
            currentBookmarks.add(posMs)
            currentBookmarks.sort()
            activeBookmarkIndex = currentBookmarks.indexOf(posMs).coerceAtLeast(0)
            currentSnapshot = currentSnapshot?.copy(bookmarks = currentBookmarks.toList())
            config.saveBookmarksForPath(recordingPath, currentBookmarks)
            binding.editableWaveformView.setBookmarks(currentBookmarks)
            toast(getString(R.string.bookmark_added, formatMmSs(posMs)))
        } else {
            val existingIdx = currentBookmarks.indexOfFirst { kotlin.math.abs(it - posMs) < 300L }
            if (existingIdx >= 0) activeBookmarkIndex = existingIdx
        }
        updateBookmarkStripUi()
    }

    private fun removeActiveBookmark() {
        if (currentBookmarks.isEmpty()) return
        val idx = activeBookmarkIndex.coerceIn(0, currentBookmarks.lastIndex)
        currentBookmarks.removeAt(idx)
        activeBookmarkIndex = (idx - 1).coerceAtLeast(0)
        currentSnapshot = currentSnapshot?.copy(bookmarks = currentBookmarks.toList())
        config.saveBookmarksForPath(recordingPath, currentBookmarks)
        binding.editableWaveformView.setBookmarks(currentBookmarks)
        updateBookmarkStripUi()
        toast(R.string.bookmark_removed)
    }

    private fun jumpToNextBookmark() {
        if (currentBookmarks.isEmpty()) {
            addBookmarkAtCurrentPosition()
            return
        }
        if (activeBookmarkIndex >= currentBookmarks.size) {
            activeBookmarkIndex = 0
        }
        val targetMs = currentBookmarks[activeBookmarkIndex]
        seekAudioTo(targetMs)
        activeBookmarkIndex = (activeBookmarkIndex + 1) % currentBookmarks.size
        updateBookmarkStripUi()
    }

    private fun updateBookmarkStripUi() {
        val hasMarks = currentBookmarks.isNotEmpty()
        binding.bookmarkDeleteBtn.beVisibleIf(hasMarks)
        binding.bookmarkJumpPill.beVisibleIf(hasMarks)
        binding.bookmarksHintTv.beVisibleIf(!hasMarks)
        if (hasMarks) {
            val idx = activeBookmarkIndex.coerceIn(0, currentBookmarks.lastIndex)
            binding.bookmarkJumpPill.text = "▶ ${formatMmSs(currentBookmarks[idx])}"
        }
    }

    // A-B Loop
    private fun toggleLoopAbMode() {
        val total = currentSnapshot?.analysis?.durationMs ?: 0L
        if (total < 400L) return
        isLoopActive = !isLoopActive
        if (isLoopActive) {
            val cur = binding.editableWaveformView.getCursorMs()
            val curStart = binding.editableWaveformView.getSelectionStartMs()
            val curEnd = binding.editableWaveformView.getSelectionEndMs()
            val needsInit = (curStart == 0L && curEnd == total) || curEnd - curStart < 300L
            if (needsInit) {
                val initA = cur.coerceIn(0L, (total - 1000L).coerceAtLeast(0L))
                val initB = (initA + minOf(10_000L, total - initA)).coerceAtLeast(initA + 300L).coerceAtMost(total)
                binding.editableWaveformView.setSelectionRangeMs(initA, initB, notify = false)
            }
            seekAudioTo(binding.editableWaveformView.getSelectionStartMs())
        }
        binding.editableWaveformView.isLoopRangeVisible = isLoopActive && !isEditorMode
        binding.playerLoopBar.beVisibleIf(isLoopActive && !isEditorMode)
        binding.studioLoopUnderline.beVisibleIf(isLoopActive)
        updateLoopRangeText()
        applyThemeColors()
    }

    private fun setLoopPointAFromCursor() {
        val cur = binding.editableWaveformView.getCursorMs()
        val end = binding.editableWaveformView.getSelectionEndMs()
        val newStart = cur.coerceIn(0L, (end - 300L).coerceAtLeast(0L))
        binding.editableWaveformView.setSelectionRangeMs(newStart, end, notify = false)
        updateLoopRangeText()
    }

    private fun setLoopPointBFromCursor() {
        val total = currentSnapshot?.analysis?.durationMs ?: 0L
        val start = binding.editableWaveformView.getSelectionStartMs()
        val cur = binding.editableWaveformView.getCursorMs()
        val newEnd = cur.coerceIn((start + 300L).coerceAtMost(total), total)
        binding.editableWaveformView.setSelectionRangeMs(start, newEnd, notify = false)
        updateLoopRangeText()
    }

    private fun updateLoopRangeText() {
        val start = binding.editableWaveformView.getSelectionStartMs()
        val end = binding.editableWaveformView.getSelectionEndMs()
        binding.loopRangeTv.text = getString(
            R.string.loop_active_range,
            formatMmSs(start),
            formatMmSs(end)
        )
    }

    // Playback transport
    private fun togglePlayPause() {
        val exo = player ?: return
        if (exo.isPlaying) {
            pauseAudio()
        } else {
            val total = currentSnapshot?.analysis?.durationMs ?: 0L
            if (isEditorMode && !isCutMode) {
                val selStart = binding.editableWaveformView.getSelectionStartMs()
                val selEnd = binding.editableWaveformView.getSelectionEndMs()
                if (exo.currentPosition < selStart || exo.currentPosition >= selEnd - 80L) {
                    exo.seekTo(selStart)
                }
            } else if (isLoopActive && !isEditorMode) {
                val loopStart = binding.editableWaveformView.getSelectionStartMs()
                val loopEnd = binding.editableWaveformView.getSelectionEndMs()
                if (exo.currentPosition < loopStart || exo.currentPosition >= loopEnd - 80L) {
                    exo.seekTo(loopStart)
                }
            } else if (exo.playbackState == Player.STATE_ENDED || (total > 0L && exo.currentPosition >= total - 50L)) {
                exo.seekTo(0L)
            }
            exo.setPlaybackSpeed(config.getPlaybackSpeed())
            exo.skipSilenceEnabled = config.skipSilenceEnabled
            exo.play()
        }
    }

    private fun pauseAudio() {
        uiHandler.removeCallbacks(progressTicker)
        player?.pause()
        binding.editableWaveformView.setPlaybackSync(
            isPlaying = false,
            positionMs = player?.currentPosition?.coerceAtLeast(0L) ?: binding.editableWaveformView.getCursorMs(),
            speed = config.getPlaybackSpeed(),
            forceSnap = true
        )
        updatePlayButtonIcons(false)
    }

    private fun seekByDelta(deltaMs: Long) {
        val total = currentSnapshot?.analysis?.durationMs ?: 0L
        val current = player?.currentPosition?.coerceAtLeast(0L) ?: binding.editableWaveformView.getCursorMs()
        val next = (current + deltaMs).coerceIn(0L, total)
        seekAudioTo(next)
    }

    private fun seekAudioTo(posMs: Long) {
        val total = currentSnapshot?.analysis?.durationMs ?: 0L
        val clamped = posMs.coerceIn(0L, total)
        player?.seekTo(clamped)
        binding.editableWaveformView.setPlaybackSync(
            isPlaying = player?.isPlaying == true,
            positionMs = clamped,
            speed = config.getPlaybackSpeed(),
            forceSnap = true
        )
        updatePlaybackTimeUi(clamped)
    }

    private fun updatePlaybackTimeUi(posMs: Long) {
        val total = currentSnapshot?.analysis?.durationMs ?: 0L
        val clamped = posMs.coerceIn(0L, total)
        binding.studioCurrentTimeTv.text = formatMmSs(clamped)
        binding.studioSeekbar.progress = clamped.toInt().coerceAtMost(binding.studioSeekbar.max)
    }

    private fun toggleSkipSilence() {
        val next = !config.skipSilenceEnabled
        config.skipSilenceEnabled = next
        player?.skipSilenceEnabled = next
        applyThemeColors()
    }

    private fun showSpeedDialog() {
        val items = (10..20).map { tenths ->
            RadioItem(tenths, config.getPlaybackSpeedLabel(tenths))
        } as ArrayList

        RadioGroupDialog(
            activity = this,
            items = items,
            checkedItemId = config.playbackSpeedTenths,
            titleId = R.string.playback_speed
        ) { selected ->
            val tenths = selected as Int
            config.playbackSpeedTenths = tenths
            player?.setPlaybackSpeed(config.getPlaybackSpeed())
            applySavedAudioSettings()
        }
    }

    private fun applySavedAudioSettings() {
        val tenths = config.playbackSpeedTenths
        val label = String.format(Locale.ROOT, "%.1fX", tenths / 10f)
        binding.studioSpeedBtn.text = label
        binding.editorSpeedBtn.text = label
        val speed = config.getPlaybackSpeed()
        player?.setPlaybackSpeed(speed)
        player?.skipSilenceEnabled = config.skipSilenceEnabled
        binding.editableWaveformView.setPlaybackSync(
            isPlaying = player?.isPlaying == true,
            positionMs = player?.currentPosition?.coerceAtLeast(0L) ?: binding.editableWaveformView.getCursorMs(),
            speed = speed,
            forceSnap = false
        )
    }

    private fun setBusyState(busy: Boolean) {
        isBusy = busy
        binding.editorLoadingIndicator.beVisibleIf(busy)
        binding.topSaveBtn.isEnabled = !busy
        binding.topSilenceToolsBtn.isEnabled = !busy
        binding.applySelectionBtn.isEnabled = !busy
    }

    private fun updateUndoRedoApplyButtons() {
        val canUndo = undoStack.isNotEmpty()
        val canRedo = redoStack.isNotEmpty()
        binding.undoBtn.isEnabled = canUndo
        binding.redoBtn.isEnabled = canRedo
        binding.undoBtn.alpha = if (canUndo) 1f else 0.35f
        binding.redoBtn.alpha = if (canRedo) 1f else 0.35f

        val pending = hasMeaningfulSelection()
        binding.applySelectionBtn.beVisibleIf(isEditorMode && pending)
    }

    private fun updatePlayButtonIcons(isPlaying: Boolean) {
        val primary = getProperPrimaryColor()
        val iconRes = if (isPlaying) {
            org.fossify.commons.R.drawable.ic_pause_vector
        } else {
            org.fossify.commons.R.drawable.ic_play_vector
        }
        val drawable = resources.getColoredDrawableWithColor(iconRes, primary.getContrastColor())
        binding.studioPlayPauseBtn.setImageDrawable(drawable)
        binding.editorPlayPauseBtn.setImageDrawable(drawable)
    }

    private fun applyThemeColors() {
        val bg = getProperBackgroundColor()
        val primary = getProperPrimaryColor()
        val text = getProperTextColor()
        val contrast = primary.getContrastColor()
        val pillTint = ColorUtils.setAlphaComponent(text, 22)
        val sheetBgTint = ColorUtils.setAlphaComponent(text, 14)

        binding.audioEditorRoot.setBackgroundColor(bg)
        updateTextColors(binding.audioEditorRoot)

        binding.editableWaveformView.accentColor = primary
        binding.editableWaveformView.waveBarColor = text

        // Top Icons
        binding.editorBackBtn.applyColorFilter(text)
        binding.topSwitchEditorBtn.applyColorFilter(text)
        binding.topPlayerMoreBtn.applyColorFilter(text)
        binding.topSilenceToolsBtn.applyColorFilter(text)
        binding.topSaveBtn.applyColorFilter(primary)

        // Editor tabs & pills
        updateEditorTabVisuals()
        binding.startTimePill.backgroundTintList = ColorStateList.valueOf(pillTint)
        binding.endTimePill.backgroundTintList = ColorStateList.valueOf(pillTint)
        binding.undoRedoPill.backgroundTintList = ColorStateList.valueOf(pillTint)
        binding.zoomPill.backgroundTintList = ColorStateList.valueOf(pillTint)

        binding.undoBtn.applyColorFilter(text)
        binding.redoBtn.applyColorFilter(text)
        binding.zoomInBtn.applyColorFilter(text)
        binding.zoomOutBtn.applyColorFilter(text)

        binding.applySelectionBtn.backgroundTintList = ColorStateList.valueOf(primary)
        binding.applySelectionBtn.setTextColor(contrast)

        // Bookmark & loop bars
        binding.bookmarkDeleteBtn.applyColorFilter(ColorUtils.setAlphaComponent(text, 190))
        binding.bookmarkAddInlineBtn.applyColorFilter(ColorUtils.setAlphaComponent(text, 190))
        binding.bookmarkJumpPill.backgroundTintList = ColorStateList.valueOf(pillTint)
        binding.bookmarkJumpPill.setTextColor(text)

        binding.loopRangeTv.setTextColor(primary)
        binding.loopSetABtn.setTextColor(primary)
        binding.loopSetBBtn.setTextColor(primary)
        binding.loopSetABtn.backgroundTintList = ColorStateList.valueOf(ColorUtils.setAlphaComponent(primary, 32))
        binding.loopSetBBtn.backgroundTintList = ColorStateList.valueOf(ColorUtils.setAlphaComponent(primary, 32))

        // Player bottom sheet card & tools
        binding.playerBottomCard.backgroundTintList = ColorStateList.valueOf(sheetBgTint)
        val skipActive = config.skipSilenceEnabled
        binding.studioSkipSilenceBtn.background.applyColorFilter(if (skipActive) primary else pillTint)
        binding.studioSkipSilenceBtn.applyColorFilter(if (skipActive) contrast else text)

        binding.studioBookmarkBtn.background.applyColorFilter(pillTint)
        binding.studioBookmarkBtn.applyColorFilter(text)

        binding.studioEditBtn.background.applyColorFilter(pillTint)
        binding.studioEditBtn.applyColorFilter(primary)

        binding.studioLoopBtn.background.applyColorFilter(if (isLoopActive) ColorUtils.setAlphaComponent(primary, 38) else pillTint)
        binding.studioLoopBtn.applyColorFilter(if (isLoopActive) primary else text)
        binding.studioLoopUnderline.setBackgroundColor(primary)

        binding.studioSpeedBtn.backgroundTintList = ColorStateList.valueOf(pillTint)
        binding.studioSpeedBtn.setTextColor(text)

        binding.studioReplay5Btn.applyColorFilter(text)
        binding.studioForward5Btn.applyColorFilter(text)

        binding.studioPlayPauseBtn.background.applyColorFilter(primary)
        binding.editorPlayPauseBtn.background.applyColorFilter(primary)

        // Editor bottom bar
        binding.editorSkipSilenceBtn.applyColorFilter(if (skipActive) primary else ColorUtils.setAlphaComponent(text, 195))
        binding.editorJumpStartBtn.applyColorFilter(text)
        binding.editorJumpEndBtn.applyColorFilter(text)
        binding.editorSpeedBtn.setTextColor(text)

        // SeekBar & Loading Indicator
        binding.studioSeekbar.progressTintList = ColorStateList.valueOf(primary)
        binding.studioSeekbar.thumbTintList = ColorStateList.valueOf(primary)
        binding.editorLoadingIndicator.setIndicatorColor(primary)

        updatePlayButtonIcons(player?.isPlaying == true)
        applySavedAudioSettings()
    }

    private fun formatMmSs(ms: Long): String {
        val totalSeconds = (ms.coerceAtLeast(0L) / 1000.0).roundToInt()
        return totalSeconds.getFormattedDuration()
    }

    private fun formatMmSsTenths(ms: Long): String {
        val clamped = ms.coerceAtLeast(0L)
        val totalSec = clamped / 1000L
        val tenths = (clamped % 1000L) / 100L
        val m = totalSec / 60L
        val s = totalSec % 60L
        return String.format(Locale.ROOT, "%02d:%02d.%d", m, s, tenths)
    }

    private fun updatePlacementHighlightUi() {
        val pending = binding.editableWaveformView.pendingPlacement
        binding.startTimePill.alpha = if (pending == EditableWaveformView.PendingPlacementTarget.START) 1.0f else 0.7f
        binding.endTimePill.alpha = if (pending == EditableWaveformView.PendingPlacementTarget.END) 1.0f else 0.7f
    }
}
