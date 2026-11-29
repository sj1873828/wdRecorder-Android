package org.fossify.voicerecorder.dialogs

import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.extensions.beGone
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

class ModelWebDavConfigDialog(
    val activity: BaseSimpleActivity,
    private val isOnnxServer: Boolean,
    val onSaved: (() -> Unit)? = null
) {
    init {
        val config = activity.config
        val binding = DialogWebdavConfigBinding.inflate(activity.layoutInflater).apply {
            webdavAutoUploadSwitch.beGone()
            if (isOnnxServer) {
                webdavUrlHint.placeholderText = activity.getString(R.string.onnx_webdav_url_hint)
                webdavUrlInput.setText(config.onnxWebDavUrl)
                webdavUsernameInput.setText(config.onnxWebDavUsername)
                webdavPasswordInput.setText(config.onnxWebDavPassword)
            } else {
                webdavUrlHint.placeholderText = activity.getString(R.string.whisper_webdav_url_hint)
                webdavUrlInput.setText(config.whisperWebDavUrl)
                webdavUsernameInput.setText(config.whisperWebDavUsername)
                webdavPasswordInput.setText(config.whisperWebDavPassword)
            }
        }

        val titleId = if (isOnnxServer) {
            R.string.onnx_webdav_server
        } else {
            R.string.whisper_webdav_server
        }

        activity.getAlertDialogBuilder()
            .setPositiveButton(org.fossify.commons.R.string.ok, null)
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .setNeutralButton(R.string.webdav_test_connection, null)
            .apply {
                activity.setupDialogStuff(
                    view = binding.root,
                    dialog = this,
                    titleId = titleId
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
                                    binding.webdavTestStatus.text =
                                        activity.getString(R.string.webdav_connection_success)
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

                        if (isOnnxServer) {
                            config.onnxWebDavUrl = rawUrl
                            config.onnxWebDavUsername = binding.webdavUsernameInput.value
                            config.onnxWebDavPassword = binding.webdavPasswordInput.text?.toString().orEmpty()
                        } else {
                            config.whisperWebDavUrl = rawUrl
                            config.whisperWebDavUsername = binding.webdavUsernameInput.value
                            config.whisperWebDavPassword = binding.webdavPasswordInput.text?.toString().orEmpty()
                        }

                        activity.toast(R.string.webdav_settings_saved)
                        onSaved?.invoke()
                        alertDialog.dismiss()
                    }
                }
            }
    }
}
