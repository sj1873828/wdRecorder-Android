package org.fossify.voicerecorder.dialogs

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.appcompat.app.AlertDialog
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.RecyclerView
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.dialogs.ConfirmationDialog
import org.fossify.commons.dialogs.FilePickerDialog
import org.fossify.commons.dialogs.RadioGroupDialog
import org.fossify.commons.extensions.beGone
import org.fossify.commons.extensions.beVisible
import org.fossify.commons.extensions.beVisibleIf
import org.fossify.commons.extensions.formatSize
import org.fossify.commons.extensions.getAlertDialogBuilder
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.internalStoragePath
import org.fossify.commons.extensions.setupDialogStuff
import org.fossify.commons.extensions.toast
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.commons.models.RadioItem
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.databinding.DialogModelManagerBinding
import org.fossify.voicerecorder.databinding.ItemSttModelBinding
import org.fossify.voicerecorder.extensions.config
import org.fossify.voicerecorder.extensions.ensureStoragePermission
import org.fossify.voicerecorder.helpers.RemoteModelItem
import org.fossify.voicerecorder.helpers.SttModelManager
import org.fossify.voicerecorder.helpers.SttModelType
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class ModelManagerDialog(
    private val activity: BaseSimpleActivity,
    private val modelType: SttModelType,
    private val onModelsChanged: (() -> Unit)? = null
) {
    private val binding = DialogModelManagerBinding.inflate(activity.layoutInflater)
    private var alertDialog: AlertDialog? = null
    private var items = ArrayList<RemoteModelItem>()
    private var downloadingModelId: String? = null
    private var downloadPercent: Int = 0
    private val downloadCancelFlag = AtomicBoolean(false)
    private lateinit var adapter: ModelsAdapter

    init {
        val primary = activity.getProperPrimaryColor()
        val textColor = activity.getProperTextColor()
        binding.modelManagerSubtitle.setTextColor(textColor)
        binding.modelManagerStatusTv.setTextColor(textColor)
        binding.modelManagerLoading.setIndicatorColor(primary)
        binding.modelImportLocalBtn.apply {
            setTextColor(primary)
            iconTint = ColorStateList.valueOf(primary)
            strokeColor = ColorStateList.valueOf(ColorUtils.setAlphaComponent(primary, 130))
            setOnClickListener { launchLocalModelImport() }
        }

        adapter = ModelsAdapter()
        binding.modelManagerRecycler.adapter = adapter

        val titleRes = if (modelType == SttModelType.ONNX_TRANSDUCER) {
            R.string.onnx_models_title
        } else {
            R.string.whisper_models_title
        }

        activity.getAlertDialogBuilder()
            .setPositiveButton(org.fossify.commons.R.string.close, null)
            .setNeutralButton(R.string.webdav_server, null)
            .apply {
                activity.setupDialogStuff(
                    view = binding.root,
                    dialog = this,
                    titleId = titleRes
                ) { dialog ->
                    alertDialog = dialog
                    dialog.setOnDismissListener {
                        downloadCancelFlag.set(true)
                    }
                    dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                        ModelWebDavConfigDialog(
                            activity = activity,
                            isOnnxServer = modelType == SttModelType.ONNX_TRANSDUCER
                        ) {
                            loadModels()
                        }
                    }
                    loadModels()
                }
            }
    }

    private fun launchLocalModelImport() {
        activity.ensureStoragePermission { granted ->
            if (!granted) {
                activity.toast(org.fossify.commons.R.string.no_storage_permissions)
                return@ensureStoragePermission
            }
            if (modelType == SttModelType.ONNX_TRANSDUCER) {
                val options = arrayListOf(
                    RadioItem(1, activity.getString(R.string.import_local_model_pick_folder)),
                    RadioItem(2, activity.getString(R.string.import_local_model_pick_file))
                )
                RadioGroupDialog(
                    activity = activity,
                    items = options,
                    checkedItemId = 1,
                    titleId = R.string.import_local_model
                ) { selected ->
                    pickLocalPath(pickFile = (selected as Int) == 2)
                }
            } else {
                pickLocalPath(pickFile = true)
            }
        }
    }

    private fun pickLocalPath(pickFile: Boolean) {
        FilePickerDialog(
            activity = activity,
            currPath = activity.internalStoragePath,
            pickFile = pickFile,
            showFAB = false,
            showRationale = false
        ) { selectedPath ->
            binding.modelManagerLoading.beVisible()
            ensureBackgroundThread {
                val res = SttModelManager.importLocalModelFromFile(
                    context = activity,
                    source = File(selectedPath),
                    expectedType = modelType
                )
                activity.runOnUiThread {
                    res.onSuccess { imported ->
                        activity.toast(activity.getString(R.string.model_import_success, imported.displayName))
                        onModelsChanged?.invoke()
                        loadModels()
                    }.onFailure { err ->
                        binding.modelManagerLoading.beGone()
                        val msg = err.localizedMessage ?: activity.getString(R.string.model_import_invalid_format)
                        activity.toast(activity.getString(R.string.model_import_failed, msg))
                    }
                }
            }
        }
    }

    private fun loadModels() {
        val isServerConfigured = if (modelType == SttModelType.ONNX_TRANSDUCER) {
            activity.config.isOnnxWebDavConfigured()
        } else {
            activity.config.isWhisperWebDavConfigured()
        }

        binding.modelManagerLoading.beVisible()
        binding.modelManagerRecycler.beGone()
        binding.modelManagerStatusTv.beGone()

        ensureBackgroundThread {
            val result = SttModelManager.fetchRemoteModelsWithStatus(activity, modelType)
            activity.runOnUiThread {
                binding.modelManagerLoading.beGone()
                result.onSuccess { list ->
                    items.clear()
                    items.addAll(list)
                    adapter.notifyDataSetChanged()
                    binding.modelManagerRecycler.beVisibleIf(items.isNotEmpty())

                    if (items.isEmpty()) {
                        binding.modelManagerStatusTv.beVisible()
                        binding.modelManagerStatusTv.text = if (!isServerConfigured) {
                            activity.getString(R.string.model_server_not_configured)
                        } else {
                            activity.getString(R.string.no_remote_models_found)
                        }
                    } else if (!isServerConfigured) {
                        binding.modelManagerStatusTv.beVisible()
                        binding.modelManagerStatusTv.text =
                            activity.getString(R.string.model_server_not_configured)
                    } else {
                        binding.modelManagerStatusTv.beGone()
                    }
                }.onFailure { err ->
                    // Show any already-downloaded models even if WebDAV fetch failed
                    val locals = SttModelManager.listDownloadedModels(activity)
                        .filter { it.type == modelType }
                        .map {
                            RemoteModelItem(
                                id = it.id,
                                displayName = it.displayName,
                                type = it.type,
                                remoteUrl = "",
                                sizeBytes = it.sizeBytes,
                                isDownloaded = true,
                                localSizeBytes = it.sizeBytes
                            )
                        }
                    items.clear()
                    items.addAll(locals)
                    adapter.notifyDataSetChanged()
                    binding.modelManagerRecycler.beVisibleIf(items.isNotEmpty())

                    val msg = err.localizedMessage ?: err.javaClass.simpleName
                    binding.modelManagerStatusTv.beVisible()
                    binding.modelManagerStatusTv.text =
                        activity.getString(R.string.webdav_connection_failed, msg)
                }
            }
        }
    }

    private fun startDownload(item: RemoteModelItem) {
        if (downloadingModelId != null) {
            activity.toast(R.string.downloading_model)
            return
        }
        downloadingModelId = item.id
        downloadPercent = 0
        downloadCancelFlag.set(false)
        adapter.notifyDataSetChanged()

        ensureBackgroundThread {
            val result = SttModelManager.downloadModel(
                context = activity,
                item = item,
                isCancelled = { downloadCancelFlag.get() },
                onProgress = { pct ->
                    activity.runOnUiThread {
                        downloadPercent = pct
                        val idx = items.indexOfFirst { it.id == item.id }
                        if (idx >= 0) {
                            adapter.notifyItemChanged(idx)
                        }
                    }
                }
            )
            activity.runOnUiThread {
                downloadingModelId = null
                result.onSuccess { model ->
                    activity.config.selectedSttModelId = model.id
                    activity.toast(activity.getString(R.string.model_download_success, item.displayName))
                    onModelsChanged?.invoke()
                    loadModels()
                }.onFailure { err ->
                    adapter.notifyDataSetChanged()
                    if (!downloadCancelFlag.get()) {
                        val msg = err.localizedMessage ?: err.javaClass.simpleName
                        activity.toast(activity.getString(R.string.model_download_failed, msg))
                    }
                }
            }
        }
    }

    private fun confirmDelete(item: RemoteModelItem) {
        ConfirmationDialog(
            activity = activity,
            message = activity.getString(R.string.model_delete_confirmation, item.displayName),
            positive = R.string.delete_action,
            negative = org.fossify.commons.R.string.cancel
        ) {
            ensureBackgroundThread {
                SttModelManager.deleteModel(activity, item.id)
                activity.runOnUiThread {
                    onModelsChanged?.invoke()
                    loadModels()
                }
            }
        }
    }

    private inner class ModelsAdapter : RecyclerView.Adapter<ModelsAdapter.Holder>() {

        inner class Holder(val rowBinding: ItemSttModelBinding) :
            RecyclerView.ViewHolder(rowBinding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val row = ItemSttModelBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
            return Holder(row)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            val primary = activity.getProperPrimaryColor()
            val textColor = activity.getProperTextColor()
            val isDownloadingThis = downloadingModelId == item.id
            val isBusy = downloadingModelId != null

            holder.rowBinding.apply {
                val effectiveSize = when {
                    item.isDownloaded && item.localSizeBytes > 0L -> item.localSizeBytes
                    item.sizeBytes > 0L -> item.sizeBytes
                    else -> 0L
                }
                modelNameTv.text = if (effectiveSize > 0L) {
                    "${item.displayName} (${effectiveSize.toInt().formatSize()})"
                } else {
                    item.displayName
                }
                modelNameTv.setTextColor(textColor)

                when {
                    isDownloadingThis -> {
                        modelStatusTv.text =
                            activity.getString(R.string.downloading_percent, downloadPercent)
                        modelStatusTv.setTextColor(primary)
                        modelDownloadProgress.beVisible()
                        modelDownloadProgress.setIndicatorColor(primary)
                        modelDownloadProgress.progress = downloadPercent
                        modelDeleteBtn.beGone()
                        modelDownloadBtn.beGone()
                    }

                    item.isDownloaded -> {
                        val isActive = activity.config.selectedSttModelId == item.id
                        modelStatusTv.text = if (isActive) {
                            "${activity.getString(R.string.model_downloaded)} • ★"
                        } else {
                            activity.getString(R.string.model_downloaded)
                        }
                        modelStatusTv.setTextColor(textColor)
                        modelDownloadProgress.beGone()
                        modelDownloadBtn.beGone()
                        modelDeleteBtn.beVisible()
                        modelDeleteBtn.setTextColor(primary)
                        modelDeleteBtn.isEnabled = !isBusy
                        modelDeleteBtn.setOnClickListener { confirmDelete(item) }
                    }

                    else -> {
                        modelStatusTv.text = activity.getString(R.string.model_not_downloaded)
                        modelStatusTv.setTextColor(textColor)
                        modelDownloadProgress.beGone()
                        modelDeleteBtn.beGone()
                        modelDownloadBtn.beVisible()
                        modelDownloadBtn.setTextColor(primary)
                        modelDownloadBtn.strokeColor = ColorStateList.valueOf(
                            ColorUtils.setAlphaComponent(textColor, 90)
                        )
                        modelDownloadBtn.isEnabled = !isBusy && item.remoteUrl.isNotBlank()
                        modelDownloadBtn.setOnClickListener { startDownload(item) }
                    }
                }

                root.setOnClickListener {
                    if (item.isDownloaded && !isDownloadingThis) {
                        activity.config.selectedSttModelId = item.id
                        notifyDataSetChanged()
                        onModelsChanged?.invoke()
                    }
                }
            }
        }
    }
}
