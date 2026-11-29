package org.fossify.voicerecorder.dialogs

import android.media.MediaScannerConnection
import androidx.appcompat.app.AlertDialog
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.extensions.getAlertDialogBuilder
import org.fossify.commons.extensions.getFilenameExtension
import org.fossify.commons.extensions.getMimeType
import org.fossify.commons.extensions.getParentPath
import org.fossify.commons.extensions.isAValidFilename
import org.fossify.commons.extensions.renameDocumentSdk30
import org.fossify.commons.extensions.renameFile
import org.fossify.commons.extensions.setupDialogStuff
import org.fossify.commons.extensions.showErrorToast
import org.fossify.commons.extensions.showKeyboard
import org.fossify.commons.extensions.toast
import org.fossify.commons.extensions.value
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.commons.helpers.isRPlus
import org.fossify.voicerecorder.databinding.DialogRenameRecordingBinding
import org.fossify.voicerecorder.extensions.config
import org.fossify.voicerecorder.extensions.shouldUseDirectFileAccess
import org.fossify.voicerecorder.helpers.RecordingMemoryHelper
import org.fossify.voicerecorder.helpers.TranscriptFileHelper
import org.fossify.voicerecorder.models.Events
import org.fossify.voicerecorder.models.Recording
import org.greenrobot.eventbus.EventBus
import java.io.File

class RenameRecordingDialog(
    val activity: BaseSimpleActivity,
    val recording: Recording,
    val callback: () -> Unit
) {
    init {
        val binding = DialogRenameRecordingBinding.inflate(activity.layoutInflater).apply {
            renameRecordingTitle.setText(recording.title.substringBeforeLast('.'))
        }
        val view = binding.root

        activity.getAlertDialogBuilder()
            .setPositiveButton(org.fossify.commons.R.string.ok, null)
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .apply {
                activity.setupDialogStuff(
                    view = view,
                    dialog = this,
                    titleId = org.fossify.commons.R.string.rename
                ) { alertDialog ->
                    alertDialog.showKeyboard(binding.renameRecordingTitle)
                    alertDialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        val newTitle = binding.renameRecordingTitle.value
                        if (newTitle.isEmpty()) {
                            activity.toast(org.fossify.commons.R.string.empty_name)
                            return@setOnClickListener
                        }

                        if (!newTitle.isAValidFilename()) {
                            activity.toast(org.fossify.commons.R.string.invalid_name)
                            return@setOnClickListener
                        }

                        ensureBackgroundThread {
                            if (activity.shouldUseDirectFileAccess(recording.path) &&
                                !recording.path.startsWith("content://")
                            ) {
                                renameRecordingDirect(recording, newTitle)
                            } else if (isRPlus()) {
                                renameRecording(recording, newTitle)
                            } else {
                                renameRecordingLegacy(recording, newTitle)
                            }

                            activity.runOnUiThread {
                                callback()
                                alertDialog.dismiss()
                            }
                        }
                    }
                }
            }
    }

    private fun renameRecordingDirect(recording: Recording, newTitle: String) {
        val oldExtension = recording.title.getFilenameExtension()
        val oldFile = File(recording.path)
        val newFilename = "${newTitle.removeSuffix(".$oldExtension")}.$oldExtension"
        val newFile = File(oldFile.parentFile, newFilename)
        try {
            if (oldFile.renameTo(newFile)) {
                activity.config.migrateBookmarkPath(recording.path, newFile.absolutePath)
                RecordingMemoryHelper.onRecordingRenamed(
                    activity,
                    recording.path,
                    recording.title,
                    newFilename
                )
                TranscriptFileHelper.renameTranscriptForRecording(
                    activity,
                    recording.path,
                    recording.title,
                    newFilename
                )
                MediaScannerConnection.scanFile(
                    activity,
                    arrayOf(oldFile.absolutePath, newFile.absolutePath),
                    arrayOf(oldFile.absolutePath.getMimeType(), newFile.absolutePath.getMimeType()),
                    null
                )
                EventBus.getDefault().post(Events.RecordingCompleted())
            } else {
                activity.toast(org.fossify.commons.R.string.unknown_error_occurred)
            }
        } catch (e: Exception) {
            activity.showErrorToast(e)
        }
    }

    private fun renameRecording(recording: Recording, newTitle: String) {
        val oldExtension = recording.title.getFilenameExtension()
        val newDisplayName = "${newTitle.removeSuffix(".$oldExtension")}.$oldExtension"

        try {
            val relFolder = org.fossify.voicerecorder.helpers.RecordingFolderHelper
                .getRelativeFolderForRecording(activity, recording.path)
            val parentFolder = org.fossify.voicerecorder.helpers.RecordingFolderHelper
                .getFolderFullPath(activity, relFolder)
            val path = "$parentFolder/${recording.title}"
            val newPath = "${path.getParentPath()}/$newDisplayName"
            activity.handleSAFDialogSdk30(path) {
                val success = activity.renameDocumentSdk30(path, newPath)
                if (success) {
                    RecordingMemoryHelper.onRecordingRenamed(
                        activity,
                        recording.path,
                        recording.title,
                        newDisplayName
                    )
                    TranscriptFileHelper.renameTranscriptForRecording(
                        activity,
                        recording.path,
                        recording.title,
                        newDisplayName
                    )
                    EventBus.getDefault().post(Events.RecordingCompleted())
                }
            }
        } catch (e: Exception) {
            activity.showErrorToast(e)
        }
    }

    private fun renameRecordingLegacy(recording: Recording, newTitle: String) {
        val oldExtension = recording.title.getFilenameExtension()
        val oldPath = recording.path
        val newFilename = "${newTitle.removeSuffix(".$oldExtension")}.$oldExtension"
        val newPath = File(oldPath.getParentPath(), newFilename).absolutePath
        activity.renameFile(oldPath, newPath, false) { success, _ ->
            if (success) {
                activity.config.migrateBookmarkPath(oldPath, newPath)
                RecordingMemoryHelper.onRecordingRenamed(
                    activity,
                    oldPath,
                    recording.title,
                    newFilename
                )
                TranscriptFileHelper.renameTranscriptForRecording(
                    activity,
                    oldPath,
                    recording.title,
                    newFilename
                )
                EventBus.getDefault().post(Events.RecordingCompleted())
            }
        }
    }
}
