package org.fossify.voicerecorder.dialogs

import androidx.appcompat.app.AlertDialog
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.extensions.getAlertDialogBuilder
import org.fossify.commons.extensions.getFilenameExtension
import org.fossify.commons.extensions.isAValidFilename
import org.fossify.commons.extensions.setupDialogStuff
import org.fossify.commons.extensions.showKeyboard
import org.fossify.commons.extensions.toast
import org.fossify.commons.extensions.value
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.databinding.DialogRenameRecordingBinding
import org.fossify.voicerecorder.extensions.config
import org.fossify.voicerecorder.helpers.WebDavClient
import org.fossify.voicerecorder.models.WebDavFile

class RenameCloudRecordingDialog(
    val activity: BaseSimpleActivity,
    val file: WebDavFile,
    val callback: (newTitle: String, newUrl: String) -> Unit
) {
    init {
        val hasExtension = file.title.contains('.')
        val initialTitle = if (hasExtension) file.title.substringBeforeLast('.') else file.title
        val binding = DialogRenameRecordingBinding.inflate(activity.layoutInflater).apply {
            renameRecordingTitle.setText(initialTitle)
        }

        activity.getAlertDialogBuilder()
            .setPositiveButton(org.fossify.commons.R.string.ok, null)
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .apply {
                activity.setupDialogStuff(
                    view = binding.root,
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

                        val oldExtension = if (hasExtension) file.title.getFilenameExtension() else ""
                        val newFilename = if (oldExtension.isNotEmpty()) {
                            "${newTitle.removeSuffix(".$oldExtension")}.$oldExtension"
                        } else {
                            newTitle
                        }

                        if (newFilename == file.title) {
                            alertDialog.dismiss()
                            return@setOnClickListener
                        }

                        val positiveBtn = alertDialog.getButton(AlertDialog.BUTTON_POSITIVE)
                        positiveBtn.isEnabled = false

                        ensureBackgroundThread {
                            val config = activity.config
                            val result = WebDavClient.renameFile(
                                fileUrl = file.url,
                                newFilename = newFilename,
                                username = config.webDavUsername,
                                password = config.webDavPassword
                            )

                            activity.runOnUiThread {
                                positiveBtn.isEnabled = true
                                result.onSuccess { newUrl ->
                                    callback(newFilename, newUrl)
                                    alertDialog.dismiss()
                                }.onFailure { error ->
                                    val reason = error.localizedMessage ?: error.javaClass.simpleName
                                    activity.toast(
                                        activity.getString(R.string.webdav_rename_failed, reason)
                                    )
                                }
                            }
                        }
                    }
                }
            }
    }
}
