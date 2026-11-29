package org.fossify.voicerecorder.services

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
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
import org.fossify.commons.helpers.isRPlus
import org.fossify.voicerecorder.BuildConfig
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.activities.SplashActivity
import org.fossify.voicerecorder.extensions.config
import org.fossify.voicerecorder.extensions.shouldUseDirectFileAccess
import org.fossify.voicerecorder.helpers.ACTION_SAVE_AND_SYNC_RECORDING
import org.fossify.voicerecorder.helpers.AudioEditEngine
import org.fossify.voicerecorder.helpers.AudioLoudnessEngine
import org.fossify.voicerecorder.helpers.DiagnosticLogger
import org.fossify.voicerecorder.helpers.EXTRA_SYNC_BOOKMARKS_MS
import org.fossify.voicerecorder.helpers.EXTRA_SYNC_CONTINUING
import org.fossify.voicerecorder.helpers.EXTRA_SYNC_EXTENSION
import org.fossify.voicerecorder.helpers.EXTRA_SYNC_EXT_STRING
import org.fossify.voicerecorder.helpers.EXTRA_SYNC_OMIT_SILENCES
import org.fossify.voicerecorder.helpers.EXTRA_SYNC_SEGMENT_PATHS
import org.fossify.voicerecorder.helpers.EXTRA_SYNC_TARGET_PATH
import org.fossify.voicerecorder.helpers.EXTRA_SYNC_TEMP_DIR
import org.fossify.voicerecorder.helpers.RecordingFolderHelper
import org.fossify.voicerecorder.helpers.RecordingMemoryHelper
import org.fossify.voicerecorder.helpers.RecordingSegmentMerger
import org.fossify.voicerecorder.helpers.SYNC_DONE_NOTIF_ID
import org.fossify.voicerecorder.helpers.SYNC_RUNNING_NOTIF_ID
import org.fossify.voicerecorder.helpers.WebDavClient
import org.fossify.voicerecorder.models.Events
import org.greenrobot.eventbus.EventBus
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class RecordingSyncService : Service() {

    companion object {
        private const val CHANNEL_ID = "recording_save_sync"
        private const val COPY_BUFFER_SIZE = 65536
        private val fallbackExecutor = Executors.newSingleThreadExecutor()

        fun buildStartIntent(
            context: Context,
            tempDirPath: String?,
            segmentPaths: ArrayList<String>,
            targetPath: String,
            targetExtension: Int,
            targetExtString: String,
            continuingExisting: Boolean,
            omitSilences: Boolean,
            bookmarksMs: LongArray
        ): Intent {
            return Intent(context, RecordingSyncService::class.java).apply {
                action = ACTION_SAVE_AND_SYNC_RECORDING
                putExtra(EXTRA_SYNC_TEMP_DIR, tempDirPath.orEmpty())
                putStringArrayListExtra(EXTRA_SYNC_SEGMENT_PATHS, segmentPaths)
                putExtra(EXTRA_SYNC_TARGET_PATH, targetPath)
                putExtra(EXTRA_SYNC_EXTENSION, targetExtension)
                putExtra(EXTRA_SYNC_EXT_STRING, targetExtString)
                putExtra(EXTRA_SYNC_CONTINUING, continuingExisting)
                putExtra(EXTRA_SYNC_OMIT_SILENCES, omitSilences)
                putExtra(EXTRA_SYNC_BOOKMARKS_MS, bookmarksMs)
            }
        }

        fun startSaveAndUpload(
            context: Context,
            tempDirPath: String?,
            segmentPaths: ArrayList<String>,
            targetPath: String,
            targetExtension: Int,
            targetExtString: String,
            continuingExisting: Boolean,
            omitSilences: Boolean,
            bookmarksMs: LongArray
        ) {
            val intent = buildStartIntent(
                context = context,
                tempDirPath = tempDirPath,
                segmentPaths = segmentPaths,
                targetPath = targetPath,
                targetExtension = targetExtension,
                targetExtString = targetExtString,
                continuingExisting = continuingExisting,
                omitSilences = omitSilences,
                bookmarksMs = bookmarksMs
            )
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                DiagnosticLogger.logWarning(
                    context,
                    "RecordingSyncService",
                    "Fallback background save after foreground start restriction",
                    e
                )
                val appCtx = context.applicationContext
                val job = parseJob(intent)
                if (job != null) {
                    fallbackExecutor.execute {
                        executeJobStatic(appCtx, job, onStageChanged = null, onDone = null)
                    }
                }
            }
        }

        private data class SaveUploadJob(
            val tempDir: File?,
            val segmentFiles: List<File>,
            val targetPath: String,
            val targetExtension: Int,
            val targetExtString: String,
            val continuingExisting: Boolean,
            val omitSilences: Boolean,
            val bookmarksMs: List<Long>
        )

        private fun parseJob(intent: Intent?): SaveUploadJob? {
            intent ?: return null
            val segPaths = intent.getStringArrayListExtra(EXTRA_SYNC_SEGMENT_PATHS).orEmpty()
            val segmentFiles = segPaths.mapNotNull { p ->
                File(p).takeIf { it.exists() && it.length() > 0L }
            }
            val targetPath = intent.getStringExtra(EXTRA_SYNC_TARGET_PATH).orEmpty()
            if (segmentFiles.isEmpty() || targetPath.isBlank()) return null

            val tempDirPath = intent.getStringExtra(EXTRA_SYNC_TEMP_DIR).orEmpty()
            val tempDir = tempDirPath.takeIf { it.isNotBlank() }?.let { File(it) }
            val ext = intent.getIntExtra(EXTRA_SYNC_EXTENSION, 0)
            val extStr = intent.getStringExtra(EXTRA_SYNC_EXT_STRING).orEmpty().ifBlank { "m4a" }
            val continuing = intent.getBooleanExtra(EXTRA_SYNC_CONTINUING, false)
            val omit = intent.getBooleanExtra(EXTRA_SYNC_OMIT_SILENCES, false)
            val bookmarks = intent.getLongArrayExtra(EXTRA_SYNC_BOOKMARKS_MS)?.toList().orEmpty()

            return SaveUploadJob(
                tempDir = tempDir,
                segmentFiles = segmentFiles,
                targetPath = targetPath,
                targetExtension = ext,
                targetExtString = extStr,
                continuingExisting = continuing,
                omitSilences = omit,
                bookmarksMs = bookmarks
            )
        }

        private fun executeJobStatic(
            appCtx: Context,
            job: SaveUploadJob,
            onStageChanged: ((isUploading: Boolean) -> Unit)?,
            onDone: ((completionText: String?) -> Unit)?
        ) {
            val mainHandler = Handler(Looper.getMainLooper())
            var localSavedUri: Uri? = null
            var localSaveOk = false
            var completionMessage: String? = null

            try {
                onStageChanged?.invoke(false)

                val mergedFile = if (job.segmentFiles.size == 1) {
                    job.segmentFiles[0]
                } else {
                    val out = File(job.tempDir ?: appCtx.cacheDir, "final_merged.${job.targetExtString}")
                    val ok = RecordingSegmentMerger.mergeSegments(job.segmentFiles, out, job.targetExtension)
                    if (ok && out.exists() && out.length() > 0L) out else job.segmentFiles.last()
                }

                var fileToSave = mergedFile
                var finalBookmarks = job.bookmarksMs
                if (job.omitSilences && mergedFile.exists() && mergedFile.length() > 0L) {
                    val analysis = AudioEditEngine.analyzeAudioFile(mergedFile)
                    val keepRanges = AudioEditEngine.detectAutoSilenceOmissionRanges(analysis)
                    if (keepRanges.isNotEmpty()) {
                        val omittedOut = File(job.tempDir ?: appCtx.cacheDir, "final_omitted.${job.targetExtString}")
                        val rendered = AudioEditEngine.renderKeepRangesToFile(
                            sourceFile = mergedFile,
                            keepRangesMs = keepRanges,
                            outputFile = omittedOut,
                            extension = job.targetExtension
                        )
                        if (rendered && omittedOut.exists() && omittedOut.length() > 0L) {
                            fileToSave = omittedOut
                            finalBookmarks = AudioEditEngine.remapBookmarksForKeptRanges(job.bookmarksMs, keepRanges)
                        }
                    }
                }

                if (appCtx.config.autoNormalizeAudio && fileToSave.exists() && fileToSave.length() > 0L) {
                    val normOut = File(job.tempDir ?: appCtx.cacheDir, "final_normalized.${job.targetExtString}")
                    val normResult = AudioLoudnessEngine.processRecordingFile(
                        context = appCtx,
                        sourceFile = fileToSave,
                        outputFile = normOut,
                        extension = job.targetExtension,
                        targetDb = appCtx.config.normalizeTargetDb,
                        mode = AudioLoudnessEngine.LoudnessMode.DYNAMIC_AGC
                    )
                    normResult.onSuccess { processed ->
                        if (processed.exists() && processed.length() > 0L) {
                            fileToSave = processed
                        }
                    }.onFailure { err ->
                        DiagnosticLogger.logWarning(
                            appCtx,
                            "RecordingSyncService",
                            "No se pudo normalizar tras grabar, guardando audio original",
                            err
                        )
                    }
                }

                if (job.continuingExisting) {
                    val ok = AudioEditEngine.saveWorkingFileBack(appCtx, job.targetPath, fileToSave)
                    if (ok) {
                        AudioEditEngine.invalidatePeakCache(job.targetPath)
                        appCtx.config.saveBookmarksForPath(job.targetPath, finalBookmarks)
                        localSavedUri = if (job.targetPath.startsWith("content://")) {
                            Uri.parse(job.targetPath)
                        } else {
                            scanRecordingSync(appCtx, job.targetPath)
                        }
                        localSaveOk = true
                    } else {
                        mainHandler.post { appCtx.toast(R.string.edit_failed) }
                    }
                } else {
                    val writtenUri = writeFinalRecordingFileFast(appCtx, fileToSave, job.targetPath)
                    AudioEditEngine.invalidatePeakCache(job.targetPath)
                    if (finalBookmarks.isNotEmpty()) {
                        appCtx.config.saveBookmarksForPath(job.targetPath, finalBookmarks)
                        writtenUri?.toString()?.let { uriStr ->
                            appCtx.config.saveBookmarksForPath(uriStr, finalBookmarks)
                        }
                    }
                    localSavedUri = if (job.targetPath.startsWith("content://")) {
                        writtenUri ?: Uri.parse(job.targetPath)
                    } else {
                        scanRecordingSync(appCtx, job.targetPath) ?: writtenUri
                    }
                    localSaveOk = true
                }
            } catch (e: Exception) {
                DiagnosticLogger.logError(appCtx, "RecordingSyncService", "Error guardando la grabación final en local", e)
                mainHandler.post { appCtx.showErrorToast(e) }
            } finally {
                try {
                    job.tempDir?.deleteRecursively()
                } catch (_: Exception) {
                }
                EventBus.getDefault().post(Events.RecordingPausedPreview(null, 0, 0L))
                if (localSaveOk) {
                    val savedTitle = job.targetPath.getFilenameFromPath()
                    if (savedTitle.isNotBlank()) {
                        RecordingMemoryHelper.commitPendingSessionToRecording(appCtx, job.targetPath, savedTitle)
                        EventBus.getDefault().post(Events.RecordingMemoryUpdated(job.targetPath))
                    }
                    val safeUri = localSavedUri ?: Uri.fromFile(File(job.targetPath))
                    mainHandler.post { appCtx.toast(R.string.recording_saved_successfully) }
                    EventBus.getDefault().post(Events.RecordingSaved(safeUri))
                }
                EventBus.getDefault().post(Events.RecordingCompleted())
            }

            if (localSaveOk) {
                val cfg = appCtx.config
                if (cfg.isWebDavConfigured() && cfg.webDavAutoUpload) {
                    onStageChanged?.invoke(true)
                    val filename = job.targetPath.getFilenameFromPath().ifBlank { "recording.${job.targetExtString}" }
                    val mimeType = job.targetPath.getMimeType()
                    val relativeDir = RecordingFolderHelper.getRelativeFolderForRecording(appCtx, job.targetPath)
                    val localFile = File(job.targetPath)
                    val safeUri = localSavedUri

                    val contentLength = when {
                        localFile.exists() && localFile.length() > 0L -> localFile.length()
                        safeUri != null -> {
                            try {
                                appCtx.contentResolver.openAssetFileDescriptor(safeUri, "r")?.use {
                                    it.length
                                } ?: -1L
                            } catch (_: Exception) {
                                -1L
                            }
                        }
                        else -> -1L
                    }

                    val uploadResult = if (localFile.exists() && localFile.length() == 0L) {
                        Result.failure(IllegalStateException("Archivo vacío"))
                    } else {
                        WebDavClient.uploadFileToRelativeFolder(
                            serverUrl = cfg.webDavUrl,
                            relativeDirPath = relativeDir,
                            username = cfg.webDavUsername,
                            password = cfg.webDavPassword,
                            filename = filename,
                            mimeType = mimeType,
                            contentLength = contentLength
                        ) {
                            when {
                                localFile.exists() && localFile.canRead() -> localFile.inputStream()
                                safeUri != null -> appCtx.contentResolver.openInputStream(safeUri)
                                else -> null
                            }
                        }
                    }

                    uploadResult.onSuccess {
                        mainHandler.post {
                            appCtx.toast(appCtx.getString(R.string.webdav_upload_success, filename))
                        }
                        EventBus.getDefault().post(Events.CloudRecordingsUpdated())
                        completionMessage = appCtx.getString(R.string.notif_sync_done_webdav_desc)
                    }.onFailure { error ->
                        DiagnosticLogger.logError(
                            appCtx,
                            "RecordingSyncService",
                            "Error subiendo '$filename' a WebDAV tras guardar en local",
                            error
                        )
                        val reason = error.localizedMessage ?: error.javaClass.simpleName
                        mainHandler.post {
                            appCtx.toast(appCtx.getString(R.string.webdav_upload_failed, reason))
                        }
                        completionMessage = appCtx.getString(R.string.notif_sync_done_webdav_failed_desc)
                    }
                } else {
                    completionMessage = appCtx.getString(R.string.notif_sync_done_local_desc)
                }
            }

            onDone?.invoke(completionMessage)
        }

        private fun writeFinalRecordingFileFast(
            appCtx: Context,
            sourceFile: File,
            targetPath: String
        ): Uri? {
            if (appCtx.shouldUseDirectFileAccess(targetPath)) {
                val destFile = File(targetPath)
                destFile.parentFile?.mkdirs()
                copyFileBuffered(sourceFile, destFile)
                return FileProvider.getUriForFile(
                    appCtx, "${BuildConfig.APPLICATION_ID}.provider", destFile
                )
            } else if (isRPlus()) {
                val fileUri = appCtx.createDocumentUriUsingFirstParentTreeUri(targetPath)
                appCtx.createSAFFileSdk30(targetPath)
                appCtx.contentResolver.openOutputStream(fileUri, "w")?.use { out ->
                    sourceFile.inputStream().buffered(COPY_BUFFER_SIZE).use { input ->
                        input.copyTo(out, COPY_BUFFER_SIZE)
                    }
                    out.flush()
                }
                return fileUri
            } else if (appCtx.isPathOnSD(targetPath)) {
                var document = appCtx.getDocumentFile(targetPath.getParentPath())
                document = document?.createFile("", targetPath.getFilenameFromPath())
                check(document != null) { "Failed to create document on SD Card" }
                appCtx.contentResolver.openOutputStream(document.uri, "w")?.use { out ->
                    sourceFile.inputStream().buffered(COPY_BUFFER_SIZE).use { input ->
                        input.copyTo(out, COPY_BUFFER_SIZE)
                    }
                    out.flush()
                }
                return document.uri
            } else {
                val destFile = File(targetPath)
                destFile.parentFile?.mkdirs()
                copyFileBuffered(sourceFile, destFile)
                return FileProvider.getUriForFile(
                    appCtx, "${BuildConfig.APPLICATION_ID}.provider", destFile
                )
            }
        }

        private fun copyFileBuffered(source: File, dest: File) {
            source.inputStream().buffered(COPY_BUFFER_SIZE).use { input ->
                dest.outputStream().buffered(COPY_BUFFER_SIZE).use { output ->
                    input.copyTo(output, COPY_BUFFER_SIZE)
                    output.flush()
                }
            }
        }

        private fun scanRecordingSync(appCtx: Context, path: String): Uri? {
            val file = File(path)
            if (!file.exists()) return null
            var scannedUri: Uri? = null
            val latch = CountDownLatch(1)
            try {
                MediaScannerConnection.scanFile(
                    appCtx,
                    arrayOf(path),
                    arrayOf(path.getMimeType())
                ) { _, uri ->
                    scannedUri = uri
                    latch.countDown()
                }
                latch.await(3, TimeUnit.SECONDS)
            } catch (_: Exception) {
            }
            return scannedUri ?: try {
                FileProvider.getUriForFile(appCtx, "${BuildConfig.APPLICATION_ID}.provider", file)
            } catch (_: Exception) {
                Uri.fromFile(file)
            }
        }
    }

    private val syncExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingJobs = AtomicInteger(0)
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel()
        cancelDoneNotification()
        startForegroundCompat(buildOngoingNotification(isUploading = false))

        val job = parseJob(intent)
        if (job == null) {
            if (pendingJobs.get() <= 0) {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return START_NOT_STICKY
        }

        pendingJobs.incrementAndGet()
        acquireWakeLock()

        syncExecutor.execute {
            try {
                executeJobStatic(
                    appCtx = applicationContext,
                    job = job,
                    onStageChanged = { isUploading ->
                        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                        manager.notify(SYNC_RUNNING_NOTIF_ID, buildOngoingNotification(isUploading))
                    },
                    onDone = { completionText ->
                        val remaining = pendingJobs.decrementAndGet()
                        if (remaining <= 0) {
                            releaseWakeLock()
                            mainHandler.post {
                                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                                if (!completionText.isNullOrBlank()) {
                                    showCompletionNotification(completionText)
                                }
                                stopSelf()
                            }
                        }
                    }
                )
            } catch (e: Exception) {
                DiagnosticLogger.logError(this, "RecordingSyncService", "Error inesperado en sincronización", e)
                val remaining = pendingJobs.decrementAndGet()
                if (remaining <= 0) {
                    releaseWakeLock()
                    mainHandler.post {
                        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
        }

        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep foreground service running so saving + WebDAV upload never abort when app UI is swiped away
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "${packageName}:RecordingSyncWakeLock")
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(10 * 60 * 1000L)
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, SYNC_RUNNING_NOTIF_ID, notification, type)
    }

    private fun ensureChannel() {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.sync_notification_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            setSound(null, null)
            enableVibration(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildOngoingNotification(isUploading: Boolean): Notification {
        val title = getString(
            if (isUploading) R.string.notif_uploading_webdav_title else R.string.notif_saving_local_title
        )
        val desc = getString(
            if (isUploading) R.string.notif_uploading_webdav_desc else R.string.notif_saving_local_desc
        )
        val icon = if (isUploading) {
            R.drawable.ic_cloud_upload_vector
        } else {
            R.drawable.ic_save_recording_vector
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(desc)
            .setStyle(NotificationCompat.BigTextStyle().bigText(desc))
            .setSmallIcon(icon)
            .setColor(getProperPrimaryColor())
            .setContentIntent(getOpenAppIntent())
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setProgress(0, 0, true)
            .setOngoing(true)
            .setAutoCancel(false)
            .setSound(null)
            .build()
    }

    private fun showCompletionNotification(message: String) {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notif_sync_done_title))
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setSmallIcon(R.drawable.ic_check_vector)
            .setColor(getProperPrimaryColor())
            .setContentIntent(getOpenAppIntent())
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(false)
            .setAutoCancel(true)
            .setSound(null)
            .build()
        manager.notify(SYNC_DONE_NOTIF_ID, notif)
    }

    private fun cancelDoneNotification() {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.cancel(SYNC_DONE_NOTIF_ID)
    }

    private fun getOpenAppIntent(): PendingIntent {
        val intent = getLaunchIntent() ?: Intent(this, SplashActivity::class.java)
        return PendingIntent.getActivity(
            this,
            SYNC_RUNNING_NOTIF_ID,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
