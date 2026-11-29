package org.fossify.voicerecorder.dialogs

import androidx.appcompat.app.AlertDialog
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.databinding.DialogMessageBinding
import org.fossify.commons.extensions.getAlertDialogBuilder
import org.fossify.commons.extensions.setupDialogStuff
import org.fossify.voicerecorder.R

class StoragePermissionDialog(
    private val activity: BaseSimpleActivity,
    private val isAllFilesPrompt: Boolean = false,
    private val callback: (result: Boolean) -> Unit
) {
    private var dialog: AlertDialog? = null

    init {
        val view = DialogMessageBinding.inflate(activity.layoutInflater, null, false)
        view.message.text = activity.getString(
            if (isAllFilesPrompt) {
                R.string.all_files_storage_permission_desc
            } else {
                R.string.confirm_recording_folder
            }
        )

        val builder = activity.getAlertDialogBuilder()
        if (isAllFilesPrompt) {
            builder
                .setPositiveButton(R.string.grant_access) { _, _ ->
                    callback(true)
                }
                .setNegativeButton(org.fossify.commons.R.string.cancel) { _, _ ->
                    callback(false)
                }
        } else {
            builder.setPositiveButton(org.fossify.commons.R.string.ok) { _, _ ->
                callback(true)
            }
        }

        builder.apply {
            activity.setupDialogStuff(
                view = view.root,
                dialog = this,
                titleId = if (isAllFilesPrompt) R.string.all_files_storage_permission_title else 0,
                cancelOnTouchOutside = false,
            ) { alertDialog ->
                dialog = alertDialog
            }
        }
    }
}
