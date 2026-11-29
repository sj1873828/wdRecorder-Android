package org.fossify.voicerecorder.dialogs

import androidx.appcompat.app.AlertDialog
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.extensions.applyColorFilter
import org.fossify.commons.extensions.beVisibleIf
import org.fossify.commons.extensions.getAlertDialogBuilder
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.setupDialogStuff
import org.fossify.commons.extensions.toast
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.databinding.DialogMoveToFolderBinding
import org.fossify.voicerecorder.databinding.ItemMoveFolderRowBinding
import org.fossify.voicerecorder.helpers.RecordingFolderHelper
import org.fossify.voicerecorder.models.Recording
import org.fossify.voicerecorder.models.RecordingFolder

class MoveToFolderDialog(
    private val activity: BaseSimpleActivity,
    private val recordings: List<Recording>,
    private val callback: () -> Unit
) {
    private val binding = DialogMoveToFolderBinding.inflate(activity.layoutInflater)
    private var dialog: AlertDialog? = null

    init {
        ensureBackgroundThread {
            val allFolders = RecordingFolderHelper.listAllFoldersFlat(activity)
            val sourceRelFolders = recordings.map {
                RecordingFolderHelper.getRelativeFolderForRecording(activity, it.path)
            }.toSet()
            val showRootOption = sourceRelFolders.any { it.isNotEmpty() }

            activity.runOnUiThread {
                populateRows(allFolders, sourceRelFolders, showRootOption)
                activity.getAlertDialogBuilder()
                    .setNeutralButton(R.string.create_folder, null)
                    .setNegativeButton(org.fossify.commons.R.string.cancel, null)
                    .apply {
                        activity.setupDialogStuff(
                            view = binding.root,
                            dialog = this,
                            titleId = R.string.move_to_folder
                        ) { alertDialog ->
                            dialog = alertDialog
                            alertDialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                                CreateFolderDialog(activity, parentRelativePath = "") { newFolderName ->
                                    performMove(newFolderName, newFolderName)
                                }
                            }
                        }
                    }
            }
        }
    }

    private fun populateRows(
        folders: List<RecordingFolder>,
        sourceRelFolders: Set<String>,
        showRootOption: Boolean
    ) {
        binding.moveToFolderList.removeAllViews()
        val textColor = activity.getProperTextColor()
        val primaryColor = activity.getProperPrimaryColor()

        if (showRootOption) {
            val rowBinding = ItemMoveFolderRowBinding.inflate(
                activity.layoutInflater,
                binding.moveToFolderList,
                false
            )
            rowBinding.moveFolderIcon.applyColorFilter(primaryColor)
            rowBinding.moveFolderName.setTextColor(textColor)
            rowBinding.moveFolderName.text = activity.getString(R.string.root_folder)
            rowBinding.moveFolderSubtitle.beVisibleIf(false)
            rowBinding.root.setOnClickListener {
                performMove("", activity.getString(R.string.root_folder))
            }
            binding.moveToFolderList.addView(rowBinding.root)
        }

        val singleSource = if (sourceRelFolders.size == 1) sourceRelFolders.first() else null
        for (folder in folders) {
            if (singleSource != null && folder.relativePath == singleSource) {
                continue
            }
            val rowBinding = ItemMoveFolderRowBinding.inflate(
                activity.layoutInflater,
                binding.moveToFolderList,
                false
            )
            rowBinding.moveFolderIcon.applyColorFilter(primaryColor)
            rowBinding.moveFolderName.setTextColor(textColor)
            rowBinding.moveFolderName.text = folder.relativePath.replace("/", " / ")
            rowBinding.moveFolderSubtitle.setTextColor(textColor)
            rowBinding.moveFolderSubtitle.text = activity.resources.getQuantityString(
                R.plurals.folder_files_count,
                folder.fileCount,
                folder.fileCount
            )
            rowBinding.root.setOnClickListener {
                performMove(folder.relativePath, folder.name)
            }
            binding.moveToFolderList.addView(rowBinding.root)
        }
    }

    private fun performMove(targetRelativeFolder: String, displayName: String) {
        activity.toast(R.string.moving_recordings)
        dialog?.dismiss()
        RecordingFolderHelper.moveRecordingsToFolder(
            activity = activity,
            recordings = recordings,
            targetFolderRelative = targetRelativeFolder
        ) { movedCount, error ->
            if (movedCount > 0 && error == null) {
                activity.toast(activity.getString(R.string.moved_recordings_success, displayName))
            } else if (error != null) {
                activity.toast(activity.getString(R.string.move_failed, error))
            }
            callback()
        }
    }
}
