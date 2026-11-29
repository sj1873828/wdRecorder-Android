package org.fossify.voicerecorder.activities

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.inputmethod.InputMethodManager
import android.widget.SeekBar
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
import org.fossify.commons.dialogs.RadioGroupDialog
import org.fossify.commons.extensions.applyColorFilter
import org.fossify.commons.extensions.beGone
import org.fossify.commons.extensions.beVisible
import org.fossify.commons.extensions.copyToClipboard
import org.fossify.commons.extensions.getColoredDrawableWithColor
import org.fossify.commons.extensions.getContrastColor
import org.fossify.commons.extensions.getFormattedDuration
import org.fossify.commons.extensions.getProperBackgroundColor
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.showErrorToast
import org.fossify.commons.extensions.toast
import org.fossify.commons.extensions.updateTextColors
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.commons.helpers.isTiramisuPlus
import org.fossify.commons.models.RadioItem
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.databinding.ActivityTranscriptionBinding
import org.fossify.voicerecorder.dialogs.TranscriptionDialog
import org.fossify.voicerecorder.extensions.config
import org.fossify.voicerecorder.helpers.EXTRA_TRANSCRIPT_RECORDING_PATH
import org.fossify.voicerecorder.helpers.EXTRA_TRANSCRIPT_RECORDING_TITLE
import org.fossify.voicerecorder.helpers.TranscriptFileHelper
import org.fossify.voicerecorder.views.WaveformSeekBarView
import org.fossify.voicerecorder.models.Events
import org.fossify.voicerecorder.models.Recording
import org.fossify.voicerecorder.receivers.BecomingNoisyReceiver
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import kotlin.math.roundToInt

class TranscriptionActivity : SimpleActivity() {

    companion object {
        private const val PROGRESS_TICK_MS = 120L
        private const val SKIP_DELTA_MS = 5000L

        fun start(context: Context, recording: Recording) {
            Intent(context, TranscriptionActivity::class.java).apply {
                putExtra(EXTRA_TRANSCRIPT_RECORDING_PATH, recording.path)
                putExtra(EXTRA_TRANSCRIPT_RECORDING_TITLE, recording.title)
                context.startActivity(this)
            }
        }
    }

    private lateinit var binding: ActivityTranscriptionBinding
    private var recordingPath: String = ""
    private var recordingTitle: String = ""
    private var isEditingText: Boolean = false
    private var player: ExoPlayer? = null
    private var isCompleted: Boolean = false
    private var becomingNoisyReceiver: BecomingNoisyReceiver? = null
    private var isReceiverRegistered: Boolean = false
    private val progressHandler = Handler(Looper.getMainLooper())

    private val progressRunnable = object : Runnable {
        override fun run() {
            val exo = player ?: return
            if (exo.isPlaying) {
                val posMs = exo.currentPosition.coerceAtLeast(0L)
                val sec = (posMs / 1000.0).roundToInt()
                binding.transcriptionCurrentTimeTv.text = sec.getFormattedDuration()
                binding.transcriptionSeekbar.progress = sec.coerceAtMost(binding.transcriptionSeekbar.max)
                progressHandler.postDelayed(this, PROGRESS_TICK_MS)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTranscriptionBinding.inflate(layoutInflater)
        setContentView(binding.root)

        recordingPath = intent.getStringExtra(EXTRA_TRANSCRIPT_RECORDING_PATH).orEmpty()
        recordingTitle = intent.getStringExtra(EXTRA_TRANSCRIPT_RECORDING_TITLE).orEmpty()
        if (recordingPath.isBlank()) {
            finish()
            return
        }

        EventBus.getDefault().register(this)
        setupInsets()
        setupToolbar()
        setupPlayer()
        setupPlayerControls()
        applyColors()
        setEditMode(false)
        loadTranscriptText()
        prepareAudio()
    }

    override fun onResume() {
        super.onResume()
        applyColors()
        applySavedAudioOptions()
    }

    override fun onPause() {
        super.onPause()
        pauseAudio()
    }

    override fun onDestroy() {
        EventBus.getDefault().unregister(this)
        unregisterNoisyAudioReceiver()
        progressHandler.removeCallbacks(progressRunnable)
        try {
            player?.stop()
            player?.release()
        } catch (_: Exception) {
        }
        player = null
        super.onDestroy()
    }

    private fun setupInsets() {
        setupEdgeToEdge(padBottomSystem = listOf(binding.transcriptionPlayerWrapper))
        ViewCompat.setOnApplyWindowInsetsListener(binding.transcriptionToolbar) { view, insets ->
            val top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            view.updatePadding(top = top)
            insets
        }
    }

    private fun setupToolbar() {
        binding.transcriptionTitleTv.text = recordingTitle.ifBlank {
            recordingPath.substringAfterLast('/')
        }

        binding.transcriptionBackBtn.setOnClickListener {
            finish()
        }

        binding.transcriptionCopyBtn.setOnClickListener {
            val text = binding.transcriptionTextEdit.text?.toString().orEmpty()
            if (text.isNotBlank()) {
                copyToClipboard(text)
                toast(R.string.transcription_copied)
            }
        }

        binding.transcriptionShareBtn.setOnClickListener {
            val text = binding.transcriptionTextEdit.text?.toString().orEmpty()
            if (text.isNotBlank()) {
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, binding.transcriptionTitleTv.text.toString())
                    putExtra(Intent.EXTRA_TEXT, text)
                    startActivity(Intent.createChooser(this, getString(R.string.share_transcription)))
                }
            }
        }

        binding.transcriptionEditSaveBtn.setOnClickListener {
            if (!isEditingText) {
                setEditMode(true)
            } else {
                saveEditedTranscript()
            }
        }

        binding.transcriptionRetranscribeBtn.setOnClickListener {
            pauseAudio()
            val rec = Recording(
                id = recordingPath.hashCode(),
                title = binding.transcriptionTitleTv.text.toString(),
                path = recordingPath,
                timestamp = 0L,
                duration = binding.transcriptionSeekbar.max,
                size = 0
            )
            TranscriptionDialog(
                activity = this,
                recording = rec,
                openViewerOnComplete = false
            ) { newText ->
                setEditMode(false)
                displayTranscript(newText)
            }
        }
    }

    private fun setEditMode(editing: Boolean) {
        isEditingText = editing
        binding.transcriptionTextEdit.apply {
            isFocusable = editing
            isFocusableInTouchMode = editing
            isCursorVisible = editing
            if (editing) {
                setTextIsSelectable(true)
                requestFocus()
                setSelection(text?.length ?: 0)
                val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
            } else {
                clearFocus()
                setTextIsSelectable(true)
                val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(windowToken, 0)
            }
        }
        binding.transcriptionEditSaveBtn.setImageResource(
            if (editing) R.drawable.ic_check_vector else R.drawable.ic_edit_pencil_vector
        )
        binding.transcriptionEditSaveBtn.contentDescription = getString(
            if (editing) R.string.save_transcription else R.string.edit_audio
        )
        binding.transcriptionEditSaveBtn.applyColorFilter(
            if (editing) getProperPrimaryColor() else getProperTextColor()
        )
    }

    private fun saveEditedTranscript() {
        val text = binding.transcriptionTextEdit.text?.toString().orEmpty()
        ensureBackgroundThread {
            val saved = TranscriptFileHelper.writeTranscript(
                context = this,
                audioPath = recordingPath,
                audioTitle = binding.transcriptionTitleTv.text.toString(),
                text = text
            )
            runOnUiThread {
                if (saved) {
                    toast(R.string.transcription_text_saved)
                    setEditMode(false)
                    displayTranscript(text)
                    EventBus.getDefault().post(Events.TranscriptionUpdated(recordingPath))
                } else {
                    toast(org.fossify.commons.R.string.unknown_error_occurred)
                }
            }
        }
    }

    private fun loadTranscriptText() {
        ensureBackgroundThread {
            val loaded = TranscriptFileHelper.readTranscript(
                context = this,
                audioPath = recordingPath,
                audioTitle = recordingTitle
            ).orEmpty()
            runOnUiThread {
                displayTranscript(loaded)
            }
        }
    }

    private fun displayTranscript(text: String) {
        if (text.isBlank()) {
            binding.transcriptionTextEdit.setText("")
            binding.transcriptionEmptyHint.beVisible()
        } else {
            binding.transcriptionEmptyHint.beGone()
            binding.transcriptionTextEdit.setText(text)
        }
    }

    private fun setupPlayer() {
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
                        when (playbackState) {
                            Player.STATE_READY -> {
                                isCompleted = false
                                val durMs = duration
                                if (durMs > 0L && durMs != C.TIME_UNSET) {
                                    val durSec = (durMs / 1000.0).roundToInt().coerceAtLeast(0)
                                    binding.transcriptionSeekbar.max = durSec
                                    binding.transcriptionTotalTimeTv.text = durSec.getFormattedDuration()
                                }
                            }

                            Player.STATE_ENDED -> {
                                isCompleted = true
                                progressHandler.removeCallbacks(progressRunnable)
                                unregisterNoisyAudioReceiver()
                                binding.transcriptionSeekbar.progress = binding.transcriptionSeekbar.max
                                binding.transcriptionCurrentTimeTv.text = binding.transcriptionTotalTimeTv.text
                                binding.transcriptionPlayPauseBtn.setImageDrawable(getToggleIcon(false))
                            }
                        }
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        binding.transcriptionPlayPauseBtn.setImageDrawable(getToggleIcon(isPlaying))
                        progressHandler.removeCallbacks(progressRunnable)
                        if (isPlaying) {
                            progressHandler.post(progressRunnable)
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        showErrorToast(error)
                        binding.transcriptionPlayPauseBtn.setImageDrawable(getToggleIcon(false))
                    }
                })
            }
    }

    private fun prepareAudio() {
        val exo = player ?: return
        try {
            exo.setMediaItem(MediaItem.fromUri(recordingPath.toUri()))
            exo.prepare()
        } catch (e: Exception) {
            showErrorToast(e)
        }
        ensureBackgroundThread {
            val peaks = org.fossify.voicerecorder.helpers.AudioEditEngine.extractQuickWaveformPeaks(this, recordingPath)
            runOnUiThread {
                binding.transcriptionSeekbar.setWavePeaks(peaks)
            }
        }
    }

    private fun setupPlayerControls() {
        binding.transcriptionPlayPauseBtn.setOnClickListener {
            if (player?.isPlaying == true) {
                pauseAudio()
            } else {
                resumeAudio()
            }
        }

        binding.transcriptionReplay5Btn.setOnClickListener {
            skipBy(-SKIP_DELTA_MS)
        }

        binding.transcriptionForward5Btn.setOnClickListener {
            skipBy(SKIP_DELTA_MS)
        }

        binding.transcriptionSpeedBtn.setOnClickListener {
            showPlaybackSpeedDialog()
        }

        binding.transcriptionSkipSilenceBtn.setOnClickListener {
            val next = !config.skipSilenceEnabled
            config.skipSilenceEnabled = next
            player?.skipSilenceEnabled = next
            applyExtraControlStyles()
        }

        binding.transcriptionSeekbar.setOnWaveformSeekListener(object : WaveformSeekBarView.OnWaveformSeekListener {
            override fun onProgressChanged(progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    isCompleted = false
                    player?.seekTo(progress * 1000L)
                    binding.transcriptionCurrentTimeTv.text = progress.getFormattedDuration()
                }
            }

            override fun onStartTrackingTouch() {}
            override fun onStopTrackingTouch() {}
        })
    }

    private fun skipBy(deltaMs: Long) {
        val exo = player ?: return
        val curr = exo.currentPosition.coerceAtLeast(0L)
        val total = exo.duration.takeIf { it > 0L && it != C.TIME_UNSET } ?: Long.MAX_VALUE
        val target = (curr + deltaMs).coerceIn(0L, total)
        isCompleted = false
        exo.seekTo(target)
        val sec = (target / 1000.0).roundToInt()
        binding.transcriptionCurrentTimeTv.text = sec.getFormattedDuration()
        binding.transcriptionSeekbar.progress = sec.coerceAtMost(binding.transcriptionSeekbar.max)
    }

    private fun pauseAudio() {
        unregisterNoisyAudioReceiver()
        player?.pause()
        binding.transcriptionPlayPauseBtn.setImageDrawable(getToggleIcon(false))
        progressHandler.removeCallbacks(progressRunnable)
    }

    private fun resumeAudio() {
        val exo = player ?: return
        if (isCompleted || exo.playbackState == Player.STATE_ENDED) {
            isCompleted = false
            exo.seekTo(0L)
        }
        registerNoisyAudioReceiver()
        exo.setPlaybackSpeed(config.getPlaybackSpeed())
        exo.skipSilenceEnabled = config.skipSilenceEnabled
        exo.play()
        binding.transcriptionPlayPauseBtn.setImageDrawable(getToggleIcon(true))
        progressHandler.removeCallbacks(progressRunnable)
        progressHandler.post(progressRunnable)
    }

    private fun showPlaybackSpeedDialog() {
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
            applyExtraControlStyles()
        }
    }

    private fun applySavedAudioOptions() {
        player?.setPlaybackSpeed(config.getPlaybackSpeed())
        player?.skipSilenceEnabled = config.skipSilenceEnabled
        applyExtraControlStyles()
    }

    private fun applyColors() {
        val primary = getProperPrimaryColor()
        val textColor = getProperTextColor()
        val bg = getProperBackgroundColor()

        binding.transcriptionRoot.setBackgroundColor(bg)
        updateTextColors(binding.transcriptionRoot)
        binding.transcriptionTitleTv.setTextColor(textColor)
        binding.transcriptionTextEdit.setTextColor(textColor)
        binding.transcriptionTextEdit.setHintTextColor(ColorUtils.setAlphaComponent(textColor, 140))
        binding.transcriptionEmptyHint.setTextColor(textColor)
        binding.transcriptionCurrentTimeTv.setTextColor(textColor)
        binding.transcriptionTotalTimeTv.setTextColor(textColor)

        listOf(
            binding.transcriptionBackBtn,
            binding.transcriptionCopyBtn,
            binding.transcriptionShareBtn,
            binding.transcriptionRetranscribeBtn,
            binding.transcriptionReplay5Btn,
            binding.transcriptionForward5Btn
        ).forEach { it.applyColorFilter(textColor) }

        binding.transcriptionEditSaveBtn.applyColorFilter(
            if (isEditingText) primary else textColor
        )

        binding.transcriptionPlayPauseBtn.background.applyColorFilter(primary)
        binding.transcriptionPlayPauseBtn.setImageDrawable(getToggleIcon(player?.isPlaying == true))
        binding.transcriptionSeekbar.setColors(textColor, primary, bg)

        applyExtraControlStyles()
    }

    private fun applyExtraControlStyles() {
        val primary = getProperPrimaryColor()
        val textColor = getProperTextColor()
        val inactiveBg = ColorUtils.setAlphaComponent(primary, 38)

        binding.transcriptionSpeedBtn.apply {
            text = config.getPlaybackSpeedLabel()
            backgroundTintList = ColorStateList.valueOf(inactiveBg)
            setTextColor(textColor)
        }

        val skipActive = config.skipSilenceEnabled
        binding.transcriptionSkipSilenceBtn.apply {
            if (skipActive) {
                val contrast = primary.getContrastColor()
                backgroundTintList = ColorStateList.valueOf(primary)
                iconTint = ColorStateList.valueOf(contrast)
            } else {
                backgroundTintList = ColorStateList.valueOf(inactiveBg)
                iconTint = ColorStateList.valueOf(textColor)
            }
        }
    }

    private fun getToggleIcon(isPlaying: Boolean): Drawable {
        val drawable = if (isPlaying) {
            org.fossify.commons.R.drawable.ic_pause_vector
        } else {
            org.fossify.commons.R.drawable.ic_play_vector
        }
        return resources.getColoredDrawableWithColor(
            drawableId = drawable,
            color = getProperPrimaryColor().getContrastColor()
        )
    }

    private fun registerNoisyAudioReceiver() {
        if (isReceiverRegistered) return
        if (becomingNoisyReceiver == null) {
            becomingNoisyReceiver = BecomingNoisyReceiver(onBecomingNoisy = ::pauseAudio)
        }
        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        if (isTiramisuPlus()) {
            registerReceiver(becomingNoisyReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(becomingNoisyReceiver, filter)
        }
        isReceiverRegistered = true
    }

    private fun unregisterNoisyAudioReceiver() {
        if (!isReceiverRegistered || becomingNoisyReceiver == null) return
        try {
            isReceiverRegistered = false
            unregisterReceiver(becomingNoisyReceiver)
        } catch (_: IllegalArgumentException) {
        }
    }

    @Suppress("unused")
    @Subscribe(threadMode = ThreadMode.MAIN)
    fun onTranscriptionUpdated(event: Events.TranscriptionUpdated) {
        if (event.recordingPath == recordingPath && !isEditingText) {
            loadTranscriptText()
        }
    }
}
