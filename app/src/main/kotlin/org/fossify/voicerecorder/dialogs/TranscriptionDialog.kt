package org.fossify.voicerecorder.dialogs

import android.content.res.ColorStateList
import androidx.appcompat.app.AlertDialog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.dialogs.RadioGroupDialog
import org.fossify.commons.extensions.applyColorFilter
import org.fossify.commons.extensions.beGone
import org.fossify.commons.extensions.beVisible
import org.fossify.commons.extensions.beVisibleIf
import org.fossify.commons.extensions.formatSize
import org.fossify.commons.extensions.getAlertDialogBuilder
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.setupDialogStuff
import org.fossify.commons.extensions.toast
import org.fossify.commons.models.RadioItem
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.activities.TranscriptionActivity
import org.fossify.voicerecorder.databinding.DialogTranscribeBinding
import org.fossify.voicerecorder.databinding.DialogTranscribeProgressBinding
import org.fossify.voicerecorder.extensions.config
import org.fossify.voicerecorder.helpers.DiagnosticLogger
import org.fossify.voicerecorder.helpers.LocalSttModel
import org.fossify.voicerecorder.helpers.SttModelManager
import org.fossify.voicerecorder.helpers.SttModelType
import org.fossify.voicerecorder.helpers.TranscriptionEngine
import org.fossify.voicerecorder.models.Events
import org.fossify.voicerecorder.models.Recording
import org.greenrobot.eventbus.EventBus
import java.util.concurrent.atomic.AtomicBoolean

class TranscriptionDialog(
    private val activity: BaseSimpleActivity,
    private val recording: Recording,
    private val openViewerOnComplete: Boolean = true,
    private val onTranscribed: ((String) -> Unit)? = null
) {
    private val binding = DialogTranscribeBinding.inflate(activity.layoutInflater)
    private var downloadedModels: List<LocalSttModel> = emptyList()
    private var selectedModel: LocalSttModel? = null
    private var selectedLanguageCode: String = activity.config.transcriptionLanguage
    private var selectedSegmentMinutes: Int = activity.config.transcriptionSegmentMinutes
    private var advancedExpanded = true

    private val segmentOptions = listOf(
        0 to R.string.segment_disabled,
        2 to R.string.segment_every_2_min,
        5 to R.string.segment_every_5_min,
        10 to R.string.segment_every_10_min,
        20 to R.string.segment_every_20_min
    )

    init {
        val primary = activity.getProperPrimaryColor()
        val textColor = activity.getProperTextColor()

        applyThemeColors(primary, textColor)
        loadDownloadedModels()
        setupSelectors()

        binding.transcribeTrimSilencesCheck.isChecked = activity.config.transcriptionTrimSilence
        binding.transcribeFastModeCheck.isChecked = activity.config.transcriptionFastMode
        binding.transcribeAdvancedContainer.beVisibleIf(advancedExpanded)
        updateAdvancedChevron()

        activity.getAlertDialogBuilder()
            .setPositiveButton(R.string.transcribe, null)
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .apply {
                activity.setupDialogStuff(
                    view = binding.root,
                    dialog = this,
                    titleId = R.string.transcribe
                ) { alertDialog ->
                    alertDialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        val model = selectedModel
                        if (model == null) {
                            activity.toast(R.string.download_model_first_hint)
                            return@setOnClickListener
                        }

                        val cfg = activity.config
                        cfg.selectedSttModelId = model.id
                        cfg.transcriptionLanguage = selectedLanguageCode
                        cfg.transcriptionTrimSilence = binding.transcribeTrimSilencesCheck.isChecked
                        cfg.transcriptionFastMode = binding.transcribeFastModeCheck.isChecked
                        cfg.transcriptionSegmentMinutes = selectedSegmentMinutes

                        alertDialog.dismiss()
                        runTranscription(
                            model = model,
                            languageCode = selectedLanguageCode,
                            trimSilences = cfg.transcriptionTrimSilence,
                            fastMode = cfg.transcriptionFastMode,
                            segmentMinutes = selectedSegmentMinutes
                        )
                    }
                }
            }
    }

    private fun applyThemeColors(primary: Int, textColor: Int) {
        binding.apply {
            listOf(
                transcribeModelCaption,
                transcribeModelValue,
                transcribeModelHelper,
                transcribeLanguageCaption,
                transcribeLanguageValue,
                transcribeLanguageHelper,
                transcribeAdvancedTitle,
                transcribeTrimSilencesLabel,
                transcribeFastModeLabel,
                transcribeSegmentCaption,
                transcribeSegmentValue
            ).forEach { it.setTextColor(textColor) }

            transcribeModelArrow.applyColorFilter(textColor)
            transcribeLanguageArrow.applyColorFilter(textColor)
            transcribeSegmentArrow.applyColorFilter(textColor)
            transcribeAdvancedChevron.applyColorFilter(primary)

            val checkTint = ColorStateList(
                arrayOf(
                    intArrayOf(android.R.attr.state_checked),
                    intArrayOf(-android.R.attr.state_checked)
                ),
                intArrayOf(primary, textColor)
            )
            transcribeTrimSilencesCheck.buttonTintList = checkTint
            transcribeFastModeCheck.buttonTintList = checkTint

            transcribeManageModelsBtn.setTextColor(primary)
            transcribeManageModelsBtn.strokeColor = ColorStateList.valueOf(primary)
        }
    }

    private fun loadDownloadedModels() {
        downloadedModels = SttModelManager.listDownloadedModels(activity)
        val savedId = activity.config.selectedSttModelId
        selectedModel = downloadedModels.firstOrNull { it.id == savedId }
            ?: downloadedModels.firstOrNull()

        if (selectedModel != null) {
            binding.transcribeModelValue.text = selectedModel!!.displayName
            binding.transcribeManageModelsBtn.beGone()
        } else {
            binding.transcribeModelValue.text = activity.getString(R.string.no_downloaded_models)
            binding.transcribeManageModelsBtn.beVisible()
        }

        binding.transcribeLanguageValue.text =
            TranscriptionEngine.getLanguageDisplayName(activity, selectedLanguageCode)
        binding.transcribeSegmentValue.text = getSegmentLabel(selectedSegmentMinutes)
    }

    private fun getSegmentLabel(minutes: Int): String {
        val resId = segmentOptions.firstOrNull { it.first == minutes }?.second ?: R.string.segment_disabled
        return activity.getString(resId)
    }

    private fun setupSelectors() {
        binding.transcribeModelSelectorRow.setOnClickListener {
            if (downloadedModels.isEmpty()) {
                openQuickModelTypeChooser()
                return@setOnClickListener
            }
            val items = downloadedModels.mapIndexed { idx, model ->
                RadioItem(idx, "${model.displayName} (${model.sizeBytes.toInt().formatSize()})")
            } as ArrayList
            val checkedIdx = downloadedModels.indexOfFirst { it.id == selectedModel?.id }.coerceAtLeast(0)
            RadioGroupDialog(
                activity = activity,
                items = items,
                checkedItemId = checkedIdx,
                titleId = R.string.model_label
            ) { selected ->
                val idx = selected as Int
                selectedModel = downloadedModels.getOrNull(idx)
                binding.transcribeModelValue.text =
                    selectedModel?.displayName ?: activity.getString(R.string.no_downloaded_models)
            }
        }

        binding.transcribeManageModelsBtn.setOnClickListener {
            openQuickModelTypeChooser()
        }

        binding.transcribeLanguageSelectorRow.setOnClickListener {
            val languages = TranscriptionEngine.SUPPORTED_LANGUAGES
            val items = languages.mapIndexed { idx, lang ->
                RadioItem(idx, lang.getDisplayName(activity))
            } as ArrayList
            val checkedIdx = languages.indexOfFirst { it.code == selectedLanguageCode }.coerceAtLeast(0)
            RadioGroupDialog(
                activity = activity,
                items = items,
                checkedItemId = checkedIdx,
                titleId = R.string.language_label
            ) { selected ->
                val idx = selected as Int
                val lang = languages.getOrNull(idx) ?: return@RadioGroupDialog
                selectedLanguageCode = lang.code
                binding.transcribeLanguageValue.text = lang.getDisplayName(activity)
            }
        }

        binding.transcribeAdvancedToggleRow.setOnClickListener {
            advancedExpanded = !advancedExpanded
            binding.transcribeAdvancedContainer.beVisibleIf(advancedExpanded)
            updateAdvancedChevron()
        }

        binding.transcribeTrimSilencesRow.setOnClickListener {
            binding.transcribeTrimSilencesCheck.toggle()
        }

        binding.transcribeFastModeRow.setOnClickListener {
            binding.transcribeFastModeCheck.toggle()
        }

        binding.transcribeSegmentSelectorRow.setOnClickListener {
            val items = segmentOptions.map { (mins, resId) ->
                RadioItem(mins, activity.getString(resId))
            } as ArrayList
            RadioGroupDialog(
                activity = activity,
                items = items,
                checkedItemId = selectedSegmentMinutes,
                titleId = R.string.segment_interval_label
            ) { selected ->
                selectedSegmentMinutes = selected as Int
                binding.transcribeSegmentValue.text = getSegmentLabel(selectedSegmentMinutes)
            }
        }
    }

    private fun openQuickModelTypeChooser() {
        val options = arrayListOf(
            RadioItem(0, activity.getString(R.string.whisper_models_title)),
            RadioItem(1, activity.getString(R.string.onnx_models_title))
        )
        RadioGroupDialog(
            activity = activity,
            items = options,
            checkedItemId = 0,
            titleId = R.string.models_section_title
        ) { chosen ->
            val type = if ((chosen as Int) == 1) {
                SttModelType.ONNX_TRANSDUCER
            } else {
                SttModelType.WHISPER_BIN
            }
            ModelManagerDialog(activity, type) {
                loadDownloadedModels()
            }
        }
    }

    private fun updateAdvancedChevron() {
        val icon = if (advancedExpanded) {
            R.drawable.ic_expand_less_vector
        } else {
            R.drawable.ic_expand_more_vector
        }
        binding.transcribeAdvancedChevron.setImageResource(icon)
        binding.transcribeAdvancedChevron.applyColorFilter(activity.getProperPrimaryColor())
    }

    private fun runTranscription(
        model: LocalSttModel,
        languageCode: String,
        trimSilences: Boolean,
        fastMode: Boolean,
        segmentMinutes: Int
    ) {
        val progressBinding = DialogTranscribeProgressBinding.inflate(activity.layoutInflater)
        val primary = activity.getProperPrimaryColor()
        val textColor = activity.getProperTextColor()
        progressBinding.transcribeProgressStatus.setTextColor(textColor)
        progressBinding.transcribeProgressModelHint.setTextColor(textColor)
        progressBinding.transcribeProgressModelHint.text =
            "${model.displayName} • ${TranscriptionEngine.getLanguageDisplayName(activity, languageCode)}"
        progressBinding.transcribeProgressBar.setIndicatorColor(primary)

        val cancelled = AtomicBoolean(false)
        var job: Job? = null
        var progressDialog: AlertDialog? = null

        activity.getAlertDialogBuilder()
            .setCancelable(false)
            .setNegativeButton(org.fossify.commons.R.string.cancel) { _, _ ->
                cancelled.set(true)
                job?.cancel()
            }
            .apply {
                activity.setupDialogStuff(
                    view = progressBinding.root,
                    dialog = this,
                    titleId = R.string.transcribe,
                    cancelOnTouchOutside = false
                ) { dialog ->
                    progressDialog = dialog
                    job = CoroutineScope(Dispatchers.Main).launch {
                        val result = TranscriptionEngine.transcribeRecording(
                            context = activity,
                            recording = recording,
                            model = model,
                            languageCode = languageCode,
                            trimSilences = trimSilences,
                            fastMode = fastMode,
                            segmentMinutes = segmentMinutes,
                            isCancelled = { cancelled.get() },
                            onProgress = { pct ->
                                activity.runOnUiThread {
                                    progressBinding.transcribeProgressBar.progress = pct.coerceIn(0, 100)
                                    progressBinding.transcribeProgressStatus.text = if (pct <= 10) {
                                        activity.getString(R.string.transcribing_preparing)
                                    } else {
                                        activity.getString(R.string.transcribing_progress, pct.coerceIn(0, 100))
                                    }
                                }
                            }
                        )

                        if (progressDialog?.isShowing == true && !activity.isDestroyed) {
                            progressDialog?.dismiss()
                        }

                        if (cancelled.get()) {
                            return@launch
                        }

                        result.onSuccess { text ->
                            activity.toast(R.string.transcription_complete)
                            EventBus.getDefault().post(Events.TranscriptionUpdated(recording.path))
                            onTranscribed?.invoke(text)
                            if (openViewerOnComplete) {
                                TranscriptionActivity.start(activity, recording)
                            }
                        }.onFailure { err ->
                            DiagnosticLogger.logError(
                                activity,
                                "TranscriptionDialog",
                                "Error al transcribir '${recording.title}'",
                                err
                            )
                            val msg = err.localizedMessage ?: err.javaClass.simpleName
                            activity.toast(activity.getString(R.string.transcription_failed, msg))
                        }
                    }
                }
            }
    }
}
