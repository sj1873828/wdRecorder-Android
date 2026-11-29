package org.fossify.voicerecorder.dialogs

import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import androidx.appcompat.app.AlertDialog
import androidx.core.graphics.ColorUtils
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.extensions.beGone
import org.fossify.commons.extensions.beVisible
import org.fossify.commons.extensions.copyToClipboard
import org.fossify.commons.extensions.getAlertDialogBuilder
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.setupDialogStuff
import org.fossify.commons.extensions.toast
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.databinding.DialogExportJsonBinding
import org.fossify.voicerecorder.databinding.DialogImportJsonBinding
import org.fossify.voicerecorder.helpers.SettingsJsonManager

class ExportJsonDialog(
    activity: BaseSimpleActivity,
    private val jsonContent: String,
    private val onRequestSaveToFile: (String) -> Unit
) {
    init {
        activity.copyToClipboard(jsonContent)
        val primary = activity.getProperPrimaryColor()
        val textColor = activity.getProperTextColor()

        val binding = DialogExportJsonBinding.inflate(activity.layoutInflater).apply {
            exportJsonStatus.setTextColor(primary)
            exportJsonPreview.setTextColor(textColor)
            exportJsonPreview.text = jsonContent
            exportJsonSaveFileBtn.backgroundTintList =
                ColorStateList.valueOf(ColorUtils.setAlphaComponent(primary, 36))
            exportJsonSaveFileBtn.setTextColor(textColor)
        }

        activity.getAlertDialogBuilder()
            .setPositiveButton(org.fossify.commons.R.string.ok, null)
            .setNeutralButton(org.fossify.commons.R.string.copy, null)
            .apply {
                activity.setupDialogStuff(
                    view = binding.root,
                    dialog = this,
                    titleId = R.string.export_json
                ) { dialog ->
                    binding.exportJsonSaveFileBtn.setOnClickListener {
                        onRequestSaveToFile(jsonContent)
                    }
                    dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                        activity.copyToClipboard(jsonContent)
                    }
                }
            }
    }
}

class ImportJsonDialog(
    activity: BaseSimpleActivity,
    private val onImported: () -> Unit
) {
    init {
        val textColor = activity.getProperTextColor()
        val binding = DialogImportJsonBinding.inflate(activity.layoutInflater).apply {
            importJsonInput.setTextColor(textColor)
        }

        activity.getAlertDialogBuilder()
            .setPositiveButton(R.string.import_json_action, null)
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .setNeutralButton(R.string.import_json_paste, null)
            .apply {
                activity.setupDialogStuff(
                    view = binding.root,
                    dialog = this,
                    titleId = R.string.import_json_title
                ) { alertDialog ->
                    alertDialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        val clip = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(activity)
                        if (!clip.isNullOrBlank()) {
                            binding.importJsonInput.setText(clip.toString())
                            binding.importJsonError.beGone()
                        }
                    }

                    alertDialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        val raw = binding.importJsonInput.text?.toString().orEmpty()
                        if (raw.isBlank()) {
                            binding.importJsonError.beVisible()
                            binding.importJsonError.text = activity.getString(R.string.import_json_empty)
                            return@setOnClickListener
                        }

                        val result = SettingsJsonManager.validateAndImportJson(activity, raw)
                        result.onSuccess { count ->
                            binding.importJsonError.beGone()
                            activity.toast(activity.getString(R.string.import_json_success, count))
                            onImported()
                            alertDialog.dismiss()
                        }.onFailure { err ->
                            val msg = activity.getString(
                                R.string.import_json_invalid,
                                err.localizedMessage ?: err.javaClass.simpleName
                            )
                            binding.importJsonError.beVisible()
                            binding.importJsonError.text = msg
                            activity.toast(msg)
                        }
                    }
                }
            }
    }
}
