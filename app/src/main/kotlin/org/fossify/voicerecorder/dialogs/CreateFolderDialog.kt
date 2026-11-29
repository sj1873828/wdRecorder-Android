package org.fossify.voicerecorder.dialogs

import androidx.appcompat.app.AlertDialog
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.extensions.getAlertDialogBuilder
import org.fossify.commons.extensions.isAValidFilename
import org.fossify.commons.extensions.setupDialogStuff
import org.fossify.commons.extensions.showKeyboard
import org.fossify.commons.extensions.toast
import org.fossify.commons.extensions.value
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.databinding.DialogRenameRecordingBinding
import org.fossify.voicerecorder.helpers.RecordingFolderHelper
import org.fossify.voicerecorder.models.RecordingFolder

class CreateFolderDialog(
    private val activity: BaseSimpleActivity,
    private val parentRelativePath: String = "",
    private val existingFolder: RecordingFolder? = null,
    private val customActionHandler: ((folderName: String, onDone: (Result<Unit>) -> Unit) -> Unit)? = null,
    private val callback: (folderName: String) -> Unit
) {
    init {
        val binding = DialogRenameRecordingBinding.inflate(activity.layoutInflater).apply {
            renameRecordingHint.hint = activity.getString(R.string.folder_name_hint)
            renameRecordingTitle.setText(existingFolder?.name ?: "")
        }

        val titleId = if (existingFolder != null) R.string.rename_folder else R.string.create_folder

        activity.getAlertDialogBuilder()
            .setPositiveButton(org.fossify.commons.R.string.ok, null)
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .apply {
                activity.setupDialogStuff(
                    view = binding.root,
                    dialog = this,
                    titleId = titleId
                ) { alertDialog ->
                    alertDialog.showKeyboard(binding.renameRecordingTitle)
                    alertDialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        val name = binding.renameRecordingTitle.value.trim()
                        if (name.isEmpty()) {
                            activity.toast(org.fossify.commons.R.string.empty_name)
                            return@setOnClickListener
                        }
                        if (!name.isAValidFilename() || name.startsWith(".")) {
                            activity.toast(org.fossify.commons.R.string.invalid_name)
                            return@setOnClickListener
                        }

                        if (existingFolder != null && name == existingFolder.name) {
                            alertDialog.dismiss()
                            return@setOnClickListener
                        }

                        val positiveBtn = alertDialog.getButton(AlertDialog.BUTTON_POSITIVE)
                        positiveBtn.isEnabled = false

                        if (customActionHandler != null) {
                            customActionHandler.invoke(name) { res ->
                                activity.runOnUiThread {
                                    positiveBtn.isEnabled = true
                                    res.onSuccess {
                                        callback(name)
                                        alertDialog.dismiss()
                                    }.onFailure { err ->
                                        val msg = err.localizedMessage ?: err.javaClass.simpleName
                                        activity.toast(activity.getString(R.string.folder_operation_failed, msg))
                                    }
                                }
                            }
                            return@setOnClickListener
                        }

                        ensureBackgroundThread {
                            val result = if (existingFolder != null) {
                                RecordingFolderHelper.renameFolder(activity, existingFolder, name)
                            } else {
                                RecordingFolderHelper.createFolder(activity, parentRelativePath, name)
                            }

                            activity.runOnUiThread {
                                positiveBtn.isEnabled = true
                                result.onSuccess {
                                    val msgId = if (existingFolder != null) {
                                        R.string.folder_renamed
                                    } else {
                                        R.string.folder_created
                                    }
                                    activity.toast(msgId)
                                    callback(name)
                                    alertDialog.dismiss()
                                }.onFailure { err ->
                                    if (err.message == "EXISTS") {
                                        activity.toast(R.string.folder_already_exists)
                                    } else {
                                        val msg = err.localizedMessage ?: err.javaClass.simpleName
                                        activity.toast(activity.getString(R.string.folder_operation_failed, msg))
                                    }
                                }
                            }
                        }
                    }
                }
            }
    }
}
