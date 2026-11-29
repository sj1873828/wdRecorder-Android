package org.fossify.voicerecorder.dialogs

import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.extensions.beVisible
import org.fossify.commons.extensions.getAlertDialogBuilder
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.setupDialogStuff
import org.fossify.commons.extensions.showKeyboard
import org.fossify.commons.extensions.toast
import org.fossify.commons.extensions.value
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.databinding.DialogWebdavConfigBinding
import org.fossify.voicerecorder.extensions.config
import org.fossify.voicerecorder.helpers.WebDavClient
import org.fossify.voicerecorder.models.Events
import org.greenrobot.eventbus.EventBus

class WebDavConfigDialog(
    val activity: BaseSimpleActivity,
    val onSaved: (() -> Unit)? = null
) {
    init {
        val config = activity.config
        val binding = DialogWebdavConfigBinding.inflate(activity.layoutInflater).apply {
            webdavUrlInput.setText(config.webDavUrl)
            webdavUsernameInput.setText(config.webDavUsername)
            webdavPasswordInput.setText(config.webDavPassword)
            webdavAutoUploadSwitch.isChecked = config.webDavAutoUpload
        }

        activity.getAlertDialogBuilder()
            .setPositiveButton(org.fossify.commons.R.string.ok, null)
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .setNeutralButton(R.string.webdav_test_connection, null)
            .apply {
                activity.setupDialogStuff(
                    view = binding.root,
                    dialog = this,
                    titleId = R.string.webdav_server
                ) { alertDialog ->
                    alertDialog.showKeyboard(binding.webdavUrlInput)

                    alertDialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                        val rawUrl = binding.webdavUrlInput.value
                        if (!WebDavClient.isValidServerUrl(rawUrl)) {
                            binding.webdavUrlHint.error = activity.getString(R.string.webdav_invalid_url)
                            return@setOnClickListener
                        }
                        binding.webdavUrlHint.error = null
                        val username = binding.webdavUsernameInput.value
                        val password = binding.webdavPasswordInput.text?.toString().orEmpty()

                        binding.webdavTestStatus.beVisible()
                        binding.webdavTestStatus.setTextColor(activity.getProperPrimaryColor())
                        binding.webdavTestStatus.text = activity.getString(R.string.webdav_testing_connection)
                        alertDialog.getButton(AlertDialog.BUTTON_NEUTRAL).isEnabled = false

                        ensureBackgroundThread {
                            val result = WebDavClient.testConnection(rawUrl, username, password)
                            activity.runOnUiThread {
                                alertDialog.getButton(AlertDialog.BUTTON_NEUTRAL).isEnabled = true
                                result.onSuccess {
                                    binding.webdavTestStatus.setTextColor(activity.getProperPrimaryColor())
                                    binding.webdavTestStatus.text = activity.getString(R.string.webdav_connection_success)
                                }.onFailure { error ->
                                    val msg = error.localizedMessage ?: error.javaClass.simpleName
                                    binding.webdavTestStatus.setTextColor(
                                        ContextCompat.getColor(activity, R.color.color_error)
                                    )
                                    binding.webdavTestStatus.text = activity.getString(
                                        R.string.webdav_connection_failed,
                                        msg
                                    )
                                }
                            }
                        }
                    }

                    alertDialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        val rawUrl = binding.webdavUrlInput.value
                        if (rawUrl.isNotEmpty() && !WebDavClient.isValidServerUrl(rawUrl)) {
                            binding.webdavUrlHint.error = activity.getString(R.string.webdav_invalid_url)
                            return@setOnClickListener
                        }
                        binding.webdavUrlHint.error = null

                        config.webDavUrl = rawUrl
                        config.webDavUsername = binding.webdavUsernameInput.value
                        config.webDavPassword = binding.webdavPasswordInput.text?.toString().orEmpty()
                        config.webDavAutoUpload = binding.webdavAutoUploadSwitch.isChecked

                        activity.toast(R.string.webdav_settings_saved)
                        EventBus.getDefault().post(Events.WebDavConfigChanged())
                        onSaved?.invoke()
                        alertDialog.dismiss()
                    }
                }
            }
    }
}
