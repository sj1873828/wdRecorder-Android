package org.fossify.voicerecorder.services

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.DocumentsContract
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import org.fossify.commons.extensions.createDocumentUriUsingFirstParentTreeUri
import org.fossify.commons.extensions.createSAFFileSdk30
import org.fossify.commons.extensions.getDocumentFile
import org.fossify.commons.extensions.getFilenameFromPath
import org.fossify.commons.extensions.getLaunchIntent
import org.fossify.commons.extensions.getMimeType
import org.fossify.commons.extensions.getParentPath
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.isPathOnSD
import org.fossify.commons.extensions.showErrorToast
import org.fossify.commons.extensions.toast
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.commons.helpers.isRPlus
import org.fossify.voicerecorder.BuildConfig
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.activities.SplashActivity
import org.fossify.voicerecorder.extensions.config
import org.fossify.voicerecorder.extensions.getFormattedFilename
import org.fossify.voicerecorder.extensions.shouldUseDirectFileAccess
import org.fossify.voicerecorder.extensions.updateWidgets
import org.fossify.voicerecorder.helpers.ADD_BOOKMARK
import org.fossify.voicerecorder.helpers.AudioEditEngine
import org.fossify.voicerecorder.helpers.AudioInputDeviceHelper
import org.fossify.voicerecorder.helpers.CANCEL_RECORDING
import org.fossify.voicerecorder.helpers.CONTINUE_RECORDING
import org.fossify.voicerecorder.helpers.DiagnosticLogger
import org.fossify.voicerecorder.helpers.EXTENSION_M4A
import org.fossify.voicerecorder.helpers.EXTENSION_MP3
import org.fossify.voicerecorder.helpers.EXTRA_BOOKMARK_POSITION_MS
import org.fossify.voicerecorder.helpers.EXTRA_CONTINUE_PATH
import org.fossify.voicerecorder.helpers.EXTRA_CONTINUE_TITLE
import org.fossify.voicerecorder.helpers.EXTRA_RESUME_POSITION_MS
import org.fossify.voicerecorder.helpers.GET_RECORDER_INFO
import org.fossify.voicerecorder.helpers.RECORDER_RUNNING_NOTIF_ID
import org.fossify.voicerecorder.helpers.RECORDING_PAUSED
import org.fossify.voicerecorder.helpers.RECORDING_RUNNING
import org.fossify.voicerecorder.helpers.RECORDING_STOPPED
import org.fossify.voicerecorder.helpers.RESUME_FROM_POSITION
import org.fossify.voicerecorder.helpers.RecordingSegmentMerger
import org.fossify.voicerecorder.helpers.SAVE_RECORDING
import org.fossify.voicerecorder.helpers.STOP_AMPLITUDE_UPDATE
import org.fossify.voicerecorder.helpers.TOGGLE_PAUSE
import org.fossify.voicerecorder.models.Events
import org.fossify.voicerecorder.recorder.MediaRecorderWrapper
import org.fossify.voicerecorder.recorder.Mp3Recorder
import org.fossify.voicerecorder.recorder.Recorder
import org.greenrobot.eventbus.EventBus
import java.io.File
import java.util.Timer
import java.util.TimerTask
import kotlin.math.abs
import kotlin.math.sqrt

class RecorderService : Service() {
    companion object {
        var isRunning = false

        const val SAMPLE_INTERVAL_MS = 100L
        private const val DURATION_TICK_MS = 250L
    }

    private var recordingPath = ""
    private var resultUri: Uri? = null
    private var sessionExtension = EXTENSION_M4A
    private var sessionExtString = "m4a"
    private var isContinuingExisting = false
    private var overrideSamplingRate: Int? = null
    private var sessionDir: File? = null
    private val segments = mutableListOf<File>()
    private var currentSegmentFile: File? = null
    private var previewFilePath: String? = null
    private val segmentLock = Any()
    private var wasCanceled = false
    @Volatile
    private var hasHandledStop = false
    @Volatile
    private var isTransitioning = false

    private var accumulatedMs = 0L
    private var segmentStartElapsedMs = 0L
    private var lastBroadcastSecond = -1
    private var lastSmoothedAmp = 0.08f
    private var silentSamplesStreak = 0
    private var isSilencePaused = false
    private val amplitudeSamples = ArrayList<Float>()
    private val pauseMarksMs = ArrayList<Long>()
    private val bookmarksMs = ArrayList<Long>()

    private var status = RECORDING_STOPPED
    private var durationTimer = Timer()
    private var amplitudeTimer = Timer()
    private var recorder: Recorder? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        when (intent.action) {
            GET_RECORDER_INFO -> broadcastRecorderInfo()
            STOP_AMPLITUDE_UPDATE -> amplitudeTimer.cancel()
            TOGGLE_PAUSE -> togglePause(-1L)
            RESUME_FROM_POSITION -> {
                val resumePos = intent.getLongExtra(EXTRA_RESUME_POSITION_MS, -1L)
                if (status == RECORDING_PAUSED) {
                    togglePause(resumePos)
                }
            }
            CONTINUE_RECORDING -> {
                val path = intent.getStringExtra(EXTRA_CONTINUE_PATH).orEmpty()
                val title = intent.getStringExtra(EXTRA_CONTINUE_TITLE).orEmpty()
                if (path.isNotBlank()) {
                    continueExistingRecording(path, title)
                }
            }
            ADD_BOOKMARK -> addBookmark(intent)
            CANCEL_RECORDING -> cancelRecording()
            SAVE_RECORDING -> {
                stopRecording()
                stopSelf()
            }
            else -> startRecording()
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!wasCanceled && !hasHandledStop) {
            stopRecording()
        }
        isRunning = false
        updateWidgets(false)
    }

    private fun currentTotalMs(): Long {
        return if (status == RECORDING_RUNNING) {
            accumulatedMs + (SystemClock.elapsedRealtime() - segmentStartElapsedMs).coerceAtLeast(0L)
        } else {
            accumulatedMs
        }
    }

    // mp4 output format with aac encoding should produce good enough m4a files according to https://stackoverflow.com/a/33054794/1967672
    @SuppressLint("DiscouragedApi")
    private fun startRecording() {
        isRunning = true
        updateWidgets(true)
        if (status == RECORDING_RUNNING || isTransitioning) {
            return
        }
        if (status == RECORDING_PAUSED) {
            togglePause(-1L)
            return
        }

        wasCanceled = false
        hasHandledStop = false
        isContinuingExisting = false
        overrideSamplingRate = null
        val defaultFolder = File(config.saveRecordingsFolder)
        if (!defaultFolder.exists()) {
            defaultFolder.mkdirs()
        }

        sessionExtension = config.extension
        sessionExtString = config.getExtension()
        val recordingFolder = defaultFolder.absolutePath
        recordingPath = "$recordingFolder/${getFormattedFilename()}.$sessionExtString"
        resultUri = null

        val dir = File(cacheDir, "active_recording_session")
        dir.deleteRecursively()
        dir.mkdirs()
        sessionDir = dir

        synchronized(segmentLock) {
            segments.clear()
            currentSegmentFile = null
            previewFilePath = null
            amplitudeSamples.clear()
            pauseMarksMs.clear()
            bookmarksMs.clear()
        }

        accumulatedMs = 0L
        lastBroadcastSecond = -1
        lastSmoothedAmp = 0.08f
        silentSamplesStreak = 0
        updateSilencePausedState(false)

        try {
            startNewSegment()
            segmentStartElapsedMs = SystemClock.elapsedRealtime()
            status = RECORDING_RUNNING
            broadcastRecorderInfo()
            startForeground(RECORDER_RUNNING_NOTIF_ID, showNotification())

            durationTimer.cancel()
            durationTimer = Timer()
            durationTimer.scheduleAtFixedRate(getDurationUpdateTask(), 0, DURATION_TICK_MS)

            startAmplitudeUpdates()
        } catch (e: Exception) {
            DiagnosticLogger.logError(this, "RecorderService", "Error al iniciar la grabación", e)
            showErrorToast(e)
            stopRecording()
        }
    }

    private fun continueExistingRecording(sourcePath: String, titleHint: String) {
        if (isTransitioning) return
        durationTimer.cancel()
        amplitudeTimer.cancel()
        recorder?.apply {
            try {
                stop()
            } catch (_: Exception) {
            }
            try {
                release()
            } catch (_: Exception) {
            }
        }
        recorder = null
        currentSegmentFile = null

        isTransitioning = true
        isRunning = true
        wasCanceled = false
        hasHandledStop = false
        isContinuingExisting = true
        overrideSamplingRate = null
        recordingPath = sourcePath
        resultUri = if (sourcePath.startsWith("content://")) Uri.parse(sourcePath) else null

        val hintName = if (titleHint.isNotBlank()) titleHint else sourcePath
        val resolvedExtension = AudioEditEngine.resolveExtensionType(hintName)
        val resolvedExtStr = AudioEditEngine.resolveFileExtension(hintName)
        sessionExtension = resolvedExtension
        sessionExtString = resolvedExtStr

        synchronized(segmentLock) {
            segments.clear()
            currentSegmentFile = null
            previewFilePath = null
            amplitudeSamples.clear()
            pauseMarksMs.clear()
            bookmarksMs.clear()
        }
        accumulatedMs = 0L
        lastBroadcastSecond = -1
        lastSmoothedAmp = 0.08f
        status = RECORDING_PAUSED

        ensureBackgroundThread {
            try {
                val dir = File(cacheDir, "active_recording_session")
                dir.deleteRecursively()
                dir.mkdirs()
                sessionDir = dir

                val baseFile = File(dir, "seg_0_base.$resolvedExtStr")
                val copied = AudioEditEngine.copySourceToWorkingFile(this, sourcePath, baseFile)
                if (!copied || !baseFile.exists() || baseFile.length() <= 0L) {
                    mainHandler.post {
                        isTransitioning = false
                        isRunning = false
                        isContinuingExisting = false
                        status = RECORDING_STOPPED
                        toast(R.string.continue_recording_failed)
                        updateWidgets(false)
                        stopSelf()
                    }
                    return@ensureBackgroundThread
                }

                overrideSamplingRate = probeAudioSampleRate(baseFile)
                val analysis = AudioEditEngine.analyzeAudioFile(baseFile)
                val sampleList = downsamplePeaksTo100Ms(analysis.peaks, analysis.bucketMs)
                val existingMarks = config.getBookmarksForPath(sourcePath)
                val totalMs = analysis.durationMs.coerceAtLeast(1000L)

                synchronized(segmentLock) {
                    segments.clear()
                    segments.add(baseFile)
                    previewFilePath = baseFile.absolutePath
                    amplitudeSamples.clear()
                    amplitudeSamples.addAll(sampleList)
                    pauseMarksMs.clear()
                    bookmarksMs.clear()
                    bookmarksMs.addAll(existingMarks)
                }
                accumulatedMs = totalMs
                lastSmoothedAmp = sampleList.lastOrNull() ?: 0.08f

                mainHandler.post {
                    try {
                        updateWidgets(true)
                        startForeground(RECORDER_RUNNING_NOTIF_ID, showNotification())
                        broadcastDuration(force = true)
                        broadcastStatus()
                        broadcastTimelineState()
                        EventBus.getDefault().post(
                            Events.RecordingPausedPreview(
                                previewPath = baseFile.absolutePath,
                                durationSeconds = (totalMs / 1000L).toInt(),
                                totalDurationMs = totalMs
                            )
                        )
                    } finally {
                        isTransitioning = false
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
                DiagnosticLogger.logError(this, "RecorderService", "Error al preparar continuación de grabación", e)
                mainHandler.post {
                    isTransitioning = false
                    isRunning = false
                    isContinuingExisting = false
                    status = RECORDING_STOPPED
                    toast(R.string.continue_recording_failed)
                    stopSelf()
                }
            }
        }
    }

    private fun probeAudioSampleRate(file: File): Int? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME)
                if (mime?.startsWith("audio/") == true && fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                    return fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                }
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            try {
                extractor.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun downsamplePeaksTo100Ms(peaks: FloatArray, bucketMs: Long): List<Float> {
        if (peaks.isEmpty()) return emptyList()
        val step = (SAMPLE_INTERVAL_MS / bucketMs.coerceAtLeast(10L)).toInt().coerceAtLeast(1)
        val out = ArrayList<Float>((peaks.size / step) + 1)
        var prev = 0.08f
        var idx = 0
        while (idx < peaks.size) {
            val end = (idx + step).coerceAtMost(peaks.size)
            var maxVal = 0f
            for (k in idx until end) {
                if (peaks[k] > maxVal) maxVal = peaks[k]
            }
            val smoothed = (maxVal.coerceIn(0.06f, 1f) * 0.80f + prev * 0.20f).coerceIn(0.06f, 1f)
            out.add(smoothed)
            prev = smoothed
            idx += step
        }
        return out
    }

    private fun startNewSegment() {
        val dir = sessionDir ?: File(cacheDir, "active_recording_session").apply {
            mkdirs()
            sessionDir = this
        }
        val segmentIndex = synchronized(segmentLock) { segments.size }
        val segFile = File(dir, "seg_${segmentIndex}_${System.currentTimeMillis()}.$sessionExtString")
        if (segFile.exists()) segFile.delete()

        val routing = AudioInputDeviceHelper.prepareInputRouting(this)
        val newRecorder = if (sessionExtension == EXTENSION_MP3) {
            Mp3Recorder(this, routing.preferredDevice, routing.audioSourceOverride)
        } else {
            MediaRecorderWrapper(
                context = this,
                samplingRateOverride = overrideSamplingRate,
                preferredDevice = routing.preferredDevice,
                audioSourceOverride = routing.audioSourceOverride
            )
        }

        newRecorder.setOutputFile(segFile.absolutePath)
        newRecorder.prepare()
        newRecorder.start()
        recorder = newRecorder
        currentSegmentFile = segFile
    }

    private fun finalizeCurrentSegment(): Boolean {
        val activeRecorder = recorder ?: return false
        var stoppedCleanly = false
        try {
            activeRecorder.stop()
            stoppedCleanly = true
        } catch (
            @Suppress(
                "TooGenericExceptionCaught",
                "SwallowedException"
            ) e: RuntimeException
        ) {
            DiagnosticLogger.logWarning(this, "RecorderService", "RuntimeException al detener segmento de grabación", e)
            stoppedCleanly = false
        } catch (e: Exception) {
            DiagnosticLogger.logError(this, "RecorderService", "Error al detener segmento de grabación", e)
            showErrorToast(e)
            e.printStackTrace()
        } finally {
            try {
                activeRecorder.release()
            } catch (_: Exception) {
            }
            recorder = null
            AudioInputDeviceHelper.releaseInputRouting(this)
        }

        val segFile = currentSegmentFile
        currentSegmentFile = null
        if (segFile != null) {
            if (stoppedCleanly && segFile.exists() && segFile.length() > 0L) {
                synchronized(segmentLock) {
                    segments.add(segFile)
                }
            } else {
                segFile.delete()
            }
        }
        return stoppedCleanly
    }

    private fun stopRecording() {
        if (hasHandledStop) return
        hasHandledStop = true

        durationTimer.cancel()
        amplitudeTimer.cancel()
        if (status == RECORDING_RUNNING) {
            accumulatedMs += (SystemClock.elapsedRealtime() - segmentStartElapsedMs).coerceAtLeast(0L)
        }
        status = RECORDING_STOPPED
        isRunning = false
        updateWidgets(false)

        if (recorder != null) {
            finalizeCurrentSegment()
        }

        val (finalSegments, savedBookmarks) = synchronized(segmentLock) {
            val copy = segments.toList()
            val bmCopy = bookmarksMs.toList()
            segments.clear()
            previewFilePath = null
            amplitudeSamples.clear()
            pauseMarksMs.clear()
            bookmarksMs.clear()
            Pair(copy, bmCopy)
        }
        val tempDir = sessionDir
        sessionDir = null
        val targetPath = recordingPath
        val targetExtension = sessionExtension
        val targetExtStr = sessionExtString
        val continuingExisting = isContinuingExisting
        val omitSilences = config.autoPauseOnSilence
        isContinuingExisting = false
        overrideSamplingRate = null
        silentSamplesStreak = 0
        updateSilencePausedState(false)

        if (finalSegments.isEmpty()) {
            toast(R.string.recording_too_short)
            ensureBackgroundThread {
                tempDir?.deleteRecursively()
                EventBus.getDefault().post(Events.RecordingPausedPreview(null, 0, 0L))
                EventBus.getDefault().post(Events.RecordingCompleted())
            }
            return
        }

        RecordingSyncService.startSaveAndUpload(
            context = applicationContext,
            tempDirPath = tempDir?.absolutePath,
            segmentPaths = ArrayList(finalSegments.map { it.absolutePath }),
            targetPath = targetPath,
            targetExtension = targetExtension,
            targetExtString = targetExtStr,
            continuingExisting = continuingExisting,
            omitSilences = omitSilences,
            bookmarksMs = savedBookmarks.toLongArray()
        )
    }

    private fun cancelRecording() {
        wasCanceled = true
        hasHandledStop = true
        durationTimer.cancel()
        amplitudeTimer.cancel()
        status = RECORDING_STOPPED

        recorder?.apply {
            try {
                stop()
            } catch (_: Exception) {
            }
            try {
                release()
            } catch (_: Exception) {
            }
        }
        recorder = null
        AudioInputDeviceHelper.releaseInputRouting(this)
        currentSegmentFile = null

        synchronized(segmentLock) {
            segments.clear()
            previewFilePath = null
            amplitudeSamples.clear()
            pauseMarksMs.clear()
            bookmarksMs.clear()
        }
        val wasContinuing = isContinuingExisting
        isContinuingExisting = false
        overrideSamplingRate = null
        accumulatedMs = 0L
        sessionDir?.deleteRecursively()
        sessionDir = null

        if (!wasContinuing) {
            try {
                if (shouldUseDirectFileAccess(recordingPath)) {
                    File(recordingPath).delete()
                } else if (isRPlus()) {
                    val recordingUri = createDocumentUriUsingFirstParentTreeUri(recordingPath)
                    DocumentsContract.deleteDocument(contentResolver, recordingUri)
                } else {
                    File(recordingPath).delete()
                }
            } catch (_: Exception) {
            }
        }

        EventBus.getDefault().post(Events.RecordingPausedPreview(null, 0, 0L))
        EventBus.getDefault().post(Events.RecordingCompleted())
        stopSelf()
    }

    private fun addBookmark(intent: Intent) {
        if (status != RECORDING_RUNNING && status != RECORDING_PAUSED) return
        val totalMs = currentTotalMs()
        val requested = intent.getLongExtra(EXTRA_BOOKMARK_POSITION_MS, -1L)
        val markMs = if (requested >= 0L) requested.coerceIn(0L, totalMs) else totalMs

        synchronized(segmentLock) {
            if (bookmarksMs.none { abs(it - markMs) < 300L }) {
                bookmarksMs.add(markMs)
                bookmarksMs.sort()
            }
        }

        broadcastTimelineState()
    }

    private fun broadcastRecorderInfo() {
        broadcastDuration(force = true)
        broadcastStatus()
        broadcastTimelineState()
        val preview = synchronized(segmentLock) {
            if (status == RECORDING_PAUSED) previewFilePath else null
        }
        val totalMs = currentTotalMs()
        EventBus.getDefault().post(
            Events.RecordingPausedPreview(preview, (totalMs / 1000L).toInt(), totalMs)
        )
        if (status == RECORDING_RUNNING) {
            startAmplitudeUpdates()
        }
    }

    private fun broadcastTimelineState() {
        val totalMs = currentTotalMs()
        val (ampsCopy, pausesCopy, marksCopy, previewCopy) = synchronized(segmentLock) {
            Quadruple(
                amplitudeSamples.toList(),
                pauseMarksMs.toList(),
                bookmarksMs.toList(),
                if (status == RECORDING_PAUSED) previewFilePath else null
            )
        }
        EventBus.getDefault().post(
            Events.RecordingTimelineState(
                status = status,
                totalDurationMs = totalMs,
                amplitudes = ampsCopy,
                pauseMarksMs = pausesCopy,
                bookmarksMs = marksCopy,
                previewPath = previewCopy
            )
        )
    }

    private data class Quadruple<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    @SuppressLint("DiscouragedApi")
    private fun startAmplitudeUpdates() {
        amplitudeTimer.cancel()
        amplitudeTimer = Timer()
        amplitudeTimer.scheduleAtFixedRate(getAmplitudeUpdateTask(), 0, SAMPLE_INTERVAL_MS)
    }

    @SuppressLint("NewApi")
    private fun togglePause(resumeFromMs: Long) {
        if (isTransitioning) return
        try {
            if (status == RECORDING_RUNNING) {
                amplitudeTimer.cancel()
                silentSamplesStreak = 0
                updateSilencePausedState(false)
                accumulatedMs += (SystemClock.elapsedRealtime() - segmentStartElapsedMs).coerceAtLeast(0L)
                finalizeCurrentSegment()
                status = RECORDING_PAUSED

                synchronized(segmentLock) {
                    if (accumulatedMs > 0L && pauseMarksMs.none { abs(it - accumulatedMs) < 250L }) {
                        pauseMarksMs.add(accumulatedMs)
                    }
                }

                broadcastDuration(force = true)
                broadcastStatus()
                broadcastTimelineState()
                startForeground(RECORDER_RUNNING_NOTIF_ID, showNotification())

                val targetExt = sessionExtension
                val targetExtStr = sessionExtString
                val dir = sessionDir
                val recordedMs = accumulatedMs
                val recordedSeconds = (recordedMs / 1000L).toInt()

                ensureBackgroundThread {
                    val snapshot = synchronized(segmentLock) { segments.toList() }
                    val generatedPreview = when {
                        snapshot.isEmpty() -> null
                        snapshot.size == 1 -> snapshot[0].absolutePath
                        else -> {
                            val previewOut = File(dir ?: cacheDir, "preview.$targetExtStr")
                            val merged = RecordingSegmentMerger.mergeSegments(snapshot, previewOut, targetExt)
                            if (merged && previewOut.exists() && previewOut.length() > 0L) {
                                previewOut.absolutePath
                            } else {
                                snapshot.last().absolutePath
                            }
                        }
                    }

                    synchronized(segmentLock) {
                        if (status == RECORDING_PAUSED) {
                            previewFilePath = generatedPreview
                        }
                    }

                    if (status == RECORDING_PAUSED) {
                        EventBus.getDefault().post(
                            Events.RecordingPausedPreview(generatedPreview, recordedSeconds, recordedMs)
                        )
                        broadcastTimelineState()
                    }
                }
            } else if (status == RECORDING_PAUSED) {
                val shouldTrim = resumeFromMs >= 0L && resumeFromMs < accumulatedMs - 250L
                if (shouldTrim) {
                    isTransitioning = true
                    val targetExt = sessionExtension
                    val targetExtStr = sessionExtString
                    val dir = sessionDir ?: cacheDir

                    ensureBackgroundThread {
                        try {
                            val snapshot = synchronized(segmentLock) { segments.toList() }
                            val currentPreview = synchronized(segmentLock) { previewFilePath }
                            var newAccumulatedMs = 0L
                            val nextSegments = mutableListOf<File>()

                            if (resumeFromMs >= 300L && snapshot.isNotEmpty()) {
                                val sourceFile = currentPreview?.let { File(it) }?.takeIf { it.exists() && it.length() > 0L }
                                    ?: if (snapshot.size == 1) {
                                        snapshot[0]
                                    } else {
                                        val merged = File(dir, "pretrim_merge.$targetExtStr")
                                        RecordingSegmentMerger.mergeSegments(snapshot, merged, targetExt)
                                        merged
                                    }

                                val trimmedFile = File(dir, "seg_trimmed_${System.currentTimeMillis()}.$targetExtStr")
                                val trimmedOk = RecordingSegmentMerger.trimAudioToMs(
                                    sourceFile = sourceFile,
                                    outputFile = trimmedFile,
                                    maxDurationMs = resumeFromMs,
                                    extension = targetExt
                                )
                                if (trimmedOk && trimmedFile.exists() && trimmedFile.length() > 0L) {
                                    nextSegments.add(trimmedFile)
                                    newAccumulatedMs = resumeFromMs
                                }
                            }

                            synchronized(segmentLock) {
                                segments.forEach { old ->
                                    if (nextSegments.none { it.absolutePath == old.absolutePath }) {
                                        old.delete()
                                    }
                                }
                                segments.clear()
                                segments.addAll(nextSegments)
                                previewFilePath = null

                                val targetSamples = (newAccumulatedMs / SAMPLE_INTERVAL_MS).toInt()
                                    .coerceIn(0, amplitudeSamples.size)
                                while (amplitudeSamples.size > targetSamples) {
                                    amplitudeSamples.removeAt(amplitudeSamples.size - 1)
                                }
                                pauseMarksMs.removeAll { it > newAccumulatedMs }
                                bookmarksMs.removeAll { it > newAccumulatedMs }
                            }
                            accumulatedMs = newAccumulatedMs
                            lastBroadcastSecond = -1

                            mainHandler.post {
                                try {
                                    startNewSegment()
                                    segmentStartElapsedMs = SystemClock.elapsedRealtime()
                                    status = RECORDING_RUNNING
                                    startAmplitudeUpdates()
                                    broadcastDuration(force = true)
                                    broadcastStatus()
                                    broadcastTimelineState()
                                    startForeground(RECORDER_RUNNING_NOTIF_ID, showNotification())
                                } catch (e: Exception) {
                                    showErrorToast(e)
                                } finally {
                                    isTransitioning = false
                                }
                            }
                        } catch (e: Exception) {
                            isTransitioning = false
                            showErrorToast(e)
                        }
                    }
                } else {
                    synchronized(segmentLock) {
                        previewFilePath = null
                    }
                    EventBus.getDefault().post(Events.RecordingPausedPreview(null, (accumulatedMs / 1000L).toInt(), accumulatedMs))
                    startNewSegment()
                    segmentStartElapsedMs = SystemClock.elapsedRealtime()
                    status = RECORDING_RUNNING
                    startAmplitudeUpdates()
                    broadcastStatus()
                    broadcastTimelineState()
                    startForeground(RECORDER_RUNNING_NOTIF_ID, showNotification())
                }
            }
        } catch (e: Exception) {
            isTransitioning = false
            DiagnosticLogger.logError(this, "RecorderService", "Error al pausar o reanudar grabación", e)
            showErrorToast(e)
        }
    }

    private fun getDurationUpdateTask() = object : TimerTask() {
        override fun run() {
            if (status == RECORDING_RUNNING) {
                broadcastDuration(force = false)
            }
        }
    }

    private fun getAmplitudeUpdateTask() = object : TimerTask() {
        override fun run() {
            if (status == RECORDING_RUNNING && recorder != null) {
                try {
                    val rawAmp = recorder!!.getMaxAmplitude()
                    val clamped = rawAmp.coerceIn(0, 32767) / 32767f
                    if (clamped < 0.028f) {
                        silentSamplesStreak++
                    } else {
                        silentSamplesStreak = 0
                    }
                    val shouldShowSilenceWait = config.autoPauseOnSilence && silentSamplesStreak >= 9
                    updateSilencePausedState(shouldShowSilenceWait)

                    val normalized = if (clamped < 0.015f) {
                        0.06f
                    } else {
                        sqrt(clamped.toDouble()).toFloat().coerceIn(0.08f, 1f)
                    }
                    val totalMs = currentTotalMs()
                    val smoothed: Float
                    synchronized(segmentLock) {
                        val prev = amplitudeSamples.lastOrNull() ?: lastSmoothedAmp
                        smoothed = (normalized * 0.80f + prev * 0.20f).coerceIn(0.06f, 1f)
                        lastSmoothedAmp = smoothed
                        amplitudeSamples.add(smoothed)
                    }
                    EventBus.getDefault().post(Events.RecordingAmplitude(rawAmp, totalMs, smoothed))
                } catch (ignored: Exception) {
                }
            }
        }
    }

    private fun updateSilencePausedState(silentPaused: Boolean) {
        if (isSilencePaused != silentPaused) {
            isSilencePaused = silentPaused
            EventBus.getDefault().post(Events.RecordingSilencePausedState(silentPaused))
        }
    }

    private fun showNotification(): Notification {
        val channelId = "simple_recorder"
        val label = getString(R.string.app_name)
        val notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager

        NotificationChannel(channelId, label, NotificationManager.IMPORTANCE_DEFAULT).apply {
            setSound(null, null)
            notificationManager.createNotificationChannel(this)
        }

        val icon = R.drawable.ic_graphic_eq_vector
        val title = label
        val visibility = NotificationCompat.VISIBILITY_PUBLIC
        var text = getString(R.string.recording)
        if (status == RECORDING_PAUSED) {
            text += " (${getString(R.string.paused)})"
        }

        val builder = NotificationCompat.Builder(this, channelId)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(icon)
            .setColor(getProperPrimaryColor())
            .setContentIntent(getOpenAppIntent())
            .setPriority(NotificationManager.IMPORTANCE_DEFAULT)
            .setVisibility(visibility)
            .setSound(null)
            .setOngoing(true)
            .setAutoCancel(true)

        return builder.build()
    }

    private fun getOpenAppIntent(): PendingIntent {
        val intent = getLaunchIntent() ?: Intent(this, SplashActivity::class.java)
        return PendingIntent.getActivity(
            this,
            RECORDER_RUNNING_NOTIF_ID,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun broadcastDuration(force: Boolean) {
        val totalMs = currentTotalMs()
        val sec = (totalMs / 1000L).toInt()
        if (force || sec != lastBroadcastSecond) {
            lastBroadcastSecond = sec
            EventBus.getDefault().post(Events.RecordingDuration(sec, totalMs))
        }
    }

    private fun broadcastStatus() {
        EventBus.getDefault().post(Events.RecordingStatus(status))
    }
}
