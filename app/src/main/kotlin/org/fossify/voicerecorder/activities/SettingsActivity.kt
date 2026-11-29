package org.fossify.voicerecorder.activities

import android.Manifest
import android.content.Intent
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import org.fossify.commons.dialogs.ChangeDateTimeFormatDialog
import org.fossify.commons.dialogs.ConfirmationDialog
import org.fossify.commons.dialogs.FilePickerDialog
import org.fossify.commons.dialogs.RadioGroupDialog
import org.fossify.commons.extensions.beGone
import org.fossify.commons.extensions.beVisible
import org.fossify.commons.extensions.beVisibleIf
import org.fossify.commons.extensions.copyToClipboard
import org.fossify.commons.extensions.formatSize
import org.fossify.commons.extensions.getAlertDialogBuilder
import org.fossify.commons.extensions.getFilenameFromPath
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.humanizePath
import org.fossify.commons.extensions.internalStoragePath
import org.fossify.commons.extensions.setupDialogStuff
import org.fossify.commons.extensions.toast
import org.fossify.commons.extensions.updateTextColors
import org.fossify.commons.helpers.IS_CUSTOMIZING_COLORS
import org.fossify.commons.helpers.NavigationIcon
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.commons.helpers.isQPlus
import org.fossify.commons.helpers.isTiramisuPlus
import org.fossify.commons.helpers.sumByInt
import org.fossify.commons.models.RadioItem
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.databinding.ActivitySettingsBinding
import org.fossify.voicerecorder.dialogs.ExportJsonDialog
import org.fossify.voicerecorder.dialogs.FilenamePatternDialog
import org.fossify.voicerecorder.dialogs.ImportJsonDialog
import org.fossify.voicerecorder.dialogs.MixParamsSettingsDialog
import org.fossify.voicerecorder.dialogs.ModelManagerDialog
import org.fossify.voicerecorder.dialogs.ModelWebDavConfigDialog
import org.fossify.voicerecorder.dialogs.MoveRecordingsDialog
import org.fossify.voicerecorder.dialogs.MusicPickerHelper
import org.fossify.voicerecorder.dialogs.TimelineWallpaperDialog
import org.fossify.voicerecorder.extensions.config
import org.fossify.voicerecorder.extensions.deleteTrashedRecordings
import org.fossify.voicerecorder.extensions.ensureStoragePermission
import org.fossify.voicerecorder.extensions.getAllRecordings
import org.fossify.voicerecorder.extensions.hasRecordings
import org.fossify.voicerecorder.extensions.launchFolderPicker
import org.fossify.voicerecorder.helpers.AudioInputDeviceHelper
import org.fossify.voicerecorder.helpers.BITRATES
import org.fossify.voicerecorder.helpers.DEFAULT_BITRATE
import org.fossify.voicerecorder.helpers.DEFAULT_SAMPLING_RATE
import org.fossify.voicerecorder.helpers.DiagnosticLogger
import org.fossify.voicerecorder.helpers.EXTENSION_M4A
import org.fossify.voicerecorder.helpers.EXTENSION_MP3
import org.fossify.voicerecorder.helpers.EXTENSION_OGG
import org.fossify.voicerecorder.helpers.SAMPLING_RATES
import org.fossify.voicerecorder.helpers.SAMPLING_RATE_BITRATE_LIMITS
import org.fossify.voicerecorder.helpers.SettingsJsonManager
import org.fossify.voicerecorder.helpers.SttModelManager
import org.fossify.voicerecorder.helpers.SttModelType
import org.fossify.voicerecorder.helpers.TIMELINE_WALLPAPER_CYCLE
import org.fossify.voicerecorder.helpers.TimelineWallpaperHelper
import org.fossify.voicerecorder.helpers.TranscriptionEngine
import org.fossify.voicerecorder.helpers.VIEW_MODE_LIST
import org.fossify.voicerecorder.helpers.VIEW_MODE_TIMELINE
import org.fossify.voicerecorder.models.Events
import org.greenrobot.eventbus.EventBus
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.system.exitProcess

class SettingsActivity : SimpleActivity() {
    private var recycleBinContentSize = 0
    private var pendingExportJson: String? = null
    private var pendingMusicSlot: Int = 0 // 1 = intro, 2 = outro
    private var pendingWallpaperImportedCallback: (() -> Unit)? = null
    private var activeWallpaperDialog: TimelineWallpaperDialog? = null
    private var pendingBtMicAction: (() -> Unit)? = null
    private lateinit var binding: ActivitySettingsBinding

    private val btConnectPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        val action = pendingBtMicAction
        pendingBtMicAction = null
        action?.invoke()
    }

    private val createExportJsonLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        val payload = pendingExportJson ?: return@registerForActivityResult
        pendingExportJson = null
        if (uri == null) return@registerForActivityResult
        try {
            contentResolver.openOutputStream(uri)?.use { out ->
                out.write(payload.toByteArray(Charsets.UTF_8))
                out.flush()
            }
            toast(R.string.export_json_saved_file)
        } catch (e: Exception) {
            DiagnosticLogger.logError(this, "SettingsExport", "Error guardando archivo JSON de ajustes", e)
            toast(e.localizedMessage ?: "Error")
        }
    }

    private val pickProgramMusicLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        val slot = pendingMusicSlot
        pendingMusicSlot = 0
        if (uri == null || (slot != 1 && slot != 2)) return@registerForActivityResult
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: Exception) {
        }
        val displayName = resolveDocumentDisplayName(uri)
        if (slot == 1) {
            config.introMusicPath = uri.toString()
            config.introMusicName = displayName
        } else {
            config.outroMusicPath = uri.toString()
            config.outroMusicName = displayName
        }
        refreshProgramMusicValues()
    }

    private val pickTimelineWallpapersLauncher = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia()
    ) { uris: List<Uri> ->
        handleImportedWallpapers(uris)
    }

    private val pickTimelineWallpapersSafLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        uris.forEach { uri ->
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
        }
        handleImportedWallpapers(uris)
    }

    private fun handleImportedWallpapers(uris: List<Uri>) {
        val cb = pendingWallpaperImportedCallback
        pendingWallpaperImportedCallback = null
        if (uris.isEmpty()) return
        ensureBackgroundThread {
            val count = TimelineWallpaperHelper.importWallpapersFromUris(this, uris)
            runOnUiThread {
                if (count > 0) {
                    toast(getString(R.string.timeline_wallpaper_imported, count))
                } else {
                    toast(R.string.timeline_wallpaper_import_failed)
                }
                refreshTimelineWallpaperSummary()
                cb?.invoke()
                activeWallpaperDialog?.refresh()
                EventBus.getDefault().post(Events.PlayerViewModeChanged())
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupEdgeToEdge(padBottomSystem = listOf(binding.settingsNestedScrollview))
        setupMaterialScrollListener(binding.settingsNestedScrollview, binding.settingsAppbar)
    }

    override fun onResume() {
        super.onResume()
        setupTopAppBar(binding.settingsAppbar, NavigationIcon.Arrow)
        bindAllSettings()
    }

    private fun bindAllSettings() {
        setupCustomizeColors()
        setupCustomizeWidgetColors()
        setupUseEnglish()
        setupLanguage()
        setupChangeDateTimeFormat()
        setupListViewMode()
        setupTimelineWallpaper()
        setupSaveRecordingsFolder()
        setupFilenamePattern()
        setupExtension()
        setupBitrate()
        setupSamplingRate()
        setupMicrophoneMode()
        setupPreferredMic()
        setupNormalizeTargetDb()
        setupRecordAfterLaunch()
        setupKeepScreenOn()
        setupAutoPauseOnSilence()
        setupAutoNormalizeAudio()
        setupMergeAudios()
        setupTranscriptionLanguage()
        setupWhisperWebDav()
        setupWhisperModels()
        setupOnnxWebDav()
        setupOnnxModels()
        setupImportLocalModel()
        setupUseRecycleBin()
        setupEmptyRecycleBin()
        setupProgramMusic()
        setupSettingsJsonBackup()
        setupDiagnosticLogs()
        updateTextColors(binding.settingsNestedScrollview)

        arrayOf(
            binding.settingsColorCustomizationSectionLabel,
            binding.settingsGeneralSettingsLabel,
            binding.settingsRecordingSectionLabel,
            binding.settingsAudioSectionLabel,
            binding.settingsTranscriptionSectionLabel,
            binding.settingsRecycleBinLabel,
            binding.settingsProgramMusicSectionLabel,
            binding.settingsBackupSectionLabel,
            binding.settingsDiagnosticLogsSectionLabel
        ).forEach {
            it.setTextColor(getProperPrimaryColor())
        }
    }

    private fun setupCustomizeColors() {
        binding.settingsColorCustomizationHolder.setOnClickListener {
            startCustomizationActivity()
        }
    }

    private fun setupCustomizeWidgetColors() {
        binding.settingsWidgetColorCustomizationHolder.setOnClickListener {
            Intent(this, WidgetRecordDisplayConfigureActivity::class.java).apply {
                putExtra(IS_CUSTOMIZING_COLORS, true)
                startActivity(this)
            }
        }
    }

    private fun setupUseEnglish() {
        binding.settingsUseEnglishHolder.beVisibleIf(
            (config.wasUseEnglishToggled || Locale.getDefault().language != "en")
                    && !isTiramisuPlus()
        )
        binding.settingsUseEnglish.isChecked = config.useEnglish
        binding.settingsUseEnglishHolder.setOnClickListener {
            binding.settingsUseEnglish.toggle()
            config.useEnglish = binding.settingsUseEnglish.isChecked
            exitProcess(0)
        }
    }

    private fun setupLanguage() {
        binding.settingsLanguage.text = Locale.getDefault().displayLanguage
        if (isTiramisuPlus()) {
            binding.settingsLanguageHolder.beVisible()
            binding.settingsLanguageHolder.setOnClickListener {
                launchChangeAppLanguageIntent()
            }
        } else {
            binding.settingsLanguageHolder.beGone()
        }
    }

    private fun setupChangeDateTimeFormat() {
        binding.settingsChangeDateTimeFormatHolder.setOnClickListener {
            ChangeDateTimeFormatDialog(this) {}
        }
    }

    private fun setupListViewMode() {
        refreshListViewModeSummary()
        binding.settingsListViewModeHolder.setOnClickListener {
            val items = arrayListOf(
                RadioItem(0, getString(R.string.view_mode_list)),
                RadioItem(1, getString(R.string.view_mode_timeline))
            )
            val checked = if (config.isTimelineViewMode()) 1 else 0
            RadioGroupDialog(
                activity = this,
                items = items,
                checkedItemId = checked,
                titleId = R.string.list_view_mode_title
            ) { selected ->
                config.listViewMode = if ((selected as Int) == 1) VIEW_MODE_TIMELINE else VIEW_MODE_LIST
                refreshListViewModeSummary()
                EventBus.getDefault().post(Events.PlayerViewModeChanged())
            }
        }
    }

    private fun refreshListViewModeSummary() {
        binding.settingsListViewModeValue.text = getString(
            if (config.isTimelineViewMode()) R.string.view_mode_timeline else R.string.view_mode_list
        )
    }

    private fun setupTimelineWallpaper() {
        refreshTimelineWallpaperSummary()
        binding.settingsTimelineWallpaperHolder.setOnClickListener {
            activeWallpaperDialog = TimelineWallpaperDialog(
                activity = this,
                onPickImagesRequested = { preferDocumentsPicker, onImported ->
                    pendingWallpaperImportedCallback = onImported
                    val canUsePhotoPicker = !preferDocumentsPicker &&
                        ActivityResultContracts.PickVisualMedia.isPhotoPickerAvailable(this)
                    if (canUsePhotoPicker) {
                        try {
                            pickTimelineWallpapersLauncher.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                            )
                            return@TimelineWallpaperDialog
                        } catch (_: Exception) {
                        }
                    }
                    try {
                        pickTimelineWallpapersSafLauncher.launch(arrayOf("image/*"))
                    } catch (e: Exception) {
                        pendingWallpaperImportedCallback = null
                        DiagnosticLogger.logError(this, "TimelineWallpaper", "Error abriendo selector de imágenes", e)
                        toast(e.localizedMessage ?: "Error")
                    }
                },
                onChanged = {
                    refreshTimelineWallpaperSummary()
                    EventBus.getDefault().post(Events.PlayerViewModeChanged())
                }
            )
        }
    }

    private fun refreshTimelineWallpaperSummary() {
        val files = TimelineWallpaperHelper.listWallpapers(this)
        val sel = config.timelineWallpaperSelection
        binding.settingsTimelineWallpaperValue.text = when {
            files.isEmpty() || sel.isBlank() -> getString(R.string.timeline_wallpaper_none)
            sel == TIMELINE_WALLPAPER_CYCLE && files.size > 1 ->
                getString(R.string.timeline_wallpaper_cycle_label, files.size)
            else -> getString(R.string.timeline_wallpaper_count, files.size)
        }
    }

    private fun setupMergeAudios() {
        binding.settingsMergeAudiosHolder.setOnClickListener {
            startActivity(Intent(this, MergeAudiosActivity::class.java))
        }
    }

    private fun setupSaveRecordingsFolder() {
        binding.settingsSaveRecordingsLabel.text =
            getString(R.string.save_recordings_in)
        binding.settingsSaveRecordings.text = humanizePath(config.saveRecordingsFolder)
        binding.settingsSaveRecordingsHolder.setOnClickListener {
            val currentFolder = config.saveRecordingsFolder
            launchFolderPicker(currentFolder) { newFolder ->
                if (!newFolder.isNullOrEmpty()) {
                    ensureBackgroundThread {
                        val hasRecordings = hasRecordings()
                        runOnUiThread {
                            if (newFolder != currentFolder && hasRecordings) {
                                MoveRecordingsDialog(
                                    activity = this,
                                    previousFolder = currentFolder,
                                    newFolder = newFolder
                                ) {
                                    config.saveRecordingsFolder = newFolder
                                    binding.settingsSaveRecordings.text =
                                        humanizePath(config.saveRecordingsFolder)
                                }
                            } else {
                                config.saveRecordingsFolder = newFolder
                                binding.settingsSaveRecordings.text =
                                    humanizePath(config.saveRecordingsFolder)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun setupFilenamePattern() {
        binding.settingsFilenamePattern.text = config.filenamePattern
        binding.settingsFilenamePatternHolder.setOnClickListener {
            FilenamePatternDialog(this) { newPattern ->
                binding.settingsFilenamePattern.text = newPattern
            }
        }
    }

    private fun setupExtension() {
        binding.settingsExtension.text = config.getExtensionText()
        binding.settingsExtensionHolder.setOnClickListener {
            val items = arrayListOf(
                RadioItem(EXTENSION_M4A, getString(R.string.m4a)),
                RadioItem(EXTENSION_MP3, getString(R.string.mp3_experimental))
            )

            if (isQPlus()) {
                items.add(RadioItem(EXTENSION_OGG, getString(R.string.ogg_opus)))
            }

            RadioGroupDialog(this@SettingsActivity, items, config.extension) {
                config.extension = it as Int
                binding.settingsExtension.text = config.getExtensionText()
                adjustBitrate()
                adjustSamplingRate()
            }
        }
    }

    private fun setupBitrate() {
        binding.settingsBitrate.text = getBitrateText(config.bitrate)
        binding.settingsBitrateHolder.setOnClickListener {
            val items = BITRATES[config.extension]!!
                .map { RadioItem(it, getBitrateText(it)) } as ArrayList

            RadioGroupDialog(this@SettingsActivity, items, config.bitrate) {
                config.bitrate = it as Int
                binding.settingsBitrate.text = getBitrateText(config.bitrate)
                adjustSamplingRate()
            }
        }
    }

    private fun getBitrateText(value: Int): String {
        return getString(R.string.bitrate_value).format(value / 1000)
    }

    private fun adjustBitrate() {
        val availableBitrates = BITRATES[config.extension]!!
        if (!availableBitrates.contains(config.bitrate)) {
            val currentBitrate = config.bitrate
            val closestBitrate = availableBitrates.minByOrNull { abs(it - currentBitrate) }
                ?: DEFAULT_BITRATE

            config.bitrate = closestBitrate
            binding.settingsBitrate.text = getBitrateText(config.bitrate)
        }
    }

    private fun setupSamplingRate() {
        binding.settingsSamplingRate.text = getSamplingRateText(config.samplingRate)
        binding.settingsSamplingRateHolder.setOnClickListener {
            val items = getSamplingRatesArray()
                .map { RadioItem(it, getSamplingRateText(it)) } as ArrayList

            RadioGroupDialog(this@SettingsActivity, items, config.samplingRate) {
                config.samplingRate = it as Int
                binding.settingsSamplingRate.text = getSamplingRateText(config.samplingRate)
            }
        }
    }

    private fun getSamplingRateText(value: Int): String {
        return getString(R.string.sampling_rate_value).format(value)
    }

    private fun getSamplingRatesArray(): ArrayList<Int> {
        val baseRates = SAMPLING_RATES[config.extension]!!
        val limits = SAMPLING_RATE_BITRATE_LIMITS[config.extension]!!
        val filteredRates = baseRates.filter {
            config.bitrate in limits[it]!![0]..limits[it]!![1]
        } as ArrayList
        return filteredRates
    }

    private fun adjustSamplingRate() {
        val availableSamplingRates = getSamplingRatesArray()
        if (!availableSamplingRates.contains(config.samplingRate)) {
            if (availableSamplingRates.contains(DEFAULT_SAMPLING_RATE)) {
                config.samplingRate = DEFAULT_SAMPLING_RATE
            } else {
                config.samplingRate = availableSamplingRates.last()
            }
            binding.settingsSamplingRate.text = getSamplingRateText(config.samplingRate)
        }
    }

    private fun setupRecordAfterLaunch() {
        binding.settingsRecordAfterLaunch.isChecked = config.recordAfterLaunch
        binding.settingsRecordAfterLaunchHolder.setOnClickListener {
            binding.settingsRecordAfterLaunch.toggle()
            config.recordAfterLaunch = binding.settingsRecordAfterLaunch.isChecked
        }
    }

    private fun setupKeepScreenOn() {
        binding.settingsKeepScreenOn.isChecked = config.keepScreenOn
        binding.settingsKeepScreenOnHolder.setOnClickListener {
            binding.settingsKeepScreenOn.toggle()
            config.keepScreenOn = binding.settingsKeepScreenOn.isChecked
        }
    }

    private fun setupAutoPauseOnSilence() {
        binding.settingsAutoPauseSilence.isChecked = config.autoPauseOnSilence
        binding.settingsAutoPauseSilenceHolder.setOnClickListener {
            binding.settingsAutoPauseSilence.toggle()
            config.autoPauseOnSilence = binding.settingsAutoPauseSilence.isChecked
        }
    }

    private fun setupAutoNormalizeAudio() {
        binding.settingsAutoNormalize.isChecked = config.autoNormalizeAudio
        binding.settingsAutoNormalizeHolder.setOnClickListener {
            binding.settingsAutoNormalize.toggle()
            config.autoNormalizeAudio = binding.settingsAutoNormalize.isChecked
        }
    }

    private fun setupNormalizeTargetDb() {
        binding.settingsNormalizeTargetDbValue.text = config.getNormalizeTargetDbLabel()
        binding.settingsNormalizeTargetDbHolder.setOnClickListener {
            val presets = org.fossify.voicerecorder.helpers.NORMALIZE_TARGET_DB_PRESETS
            val items = arrayListOf(
                RadioItem(0, getString(R.string.normalize_db_preset_soft)),
                RadioItem(1, getString(R.string.normalize_db_preset_balanced)),
                RadioItem(2, getString(R.string.normalize_db_preset_optimal)),
                RadioItem(3, getString(R.string.normalize_db_preset_loud)),
                RadioItem(4, getString(R.string.normalize_db_preset_max)),
                RadioItem(5, getString(R.string.normalize_db_custom_option))
            )
            val currentDb = config.normalizeTargetDb
            val matchedIdx = presets.indexOfFirst { abs(it - currentDb) < 0.05f }
            val checkedId = if (matchedIdx >= 0) matchedIdx else 5

            RadioGroupDialog(
                activity = this,
                items = items,
                checkedItemId = checkedId,
                titleId = R.string.normalize_target_db_title
            ) { selected ->
                val idx = selected as Int
                if (idx in presets.indices) {
                    config.normalizeTargetDb = presets[idx]
                    binding.settingsNormalizeTargetDbValue.text = config.getNormalizeTargetDbLabel()
                } else {
                    showCustomNormalizeDbDialog()
                }
            }
        }
    }

    private fun showCustomNormalizeDbDialog() {
        val container = FrameLayout(this)
        val pad = (20 * resources.displayMetrics.density).toInt()
        container.setPadding(pad, pad / 2, pad, 0)
        val editText = EditText(this).apply {
            hint = getString(R.string.normalize_db_custom_hint)
            inputType = InputType.TYPE_CLASS_NUMBER or
                InputType.TYPE_NUMBER_FLAG_DECIMAL or
                InputType.TYPE_NUMBER_FLAG_SIGNED
            val cur = config.normalizeTargetDb
            setText(
                if (cur % 1.0f == 0f) cur.toInt().toString()
                else String.format(Locale.US, "%.1f", cur)
            )
            setSelection(text?.length ?: 0)
        }
        container.addView(editText)

        getAlertDialogBuilder()
            .setPositiveButton(org.fossify.commons.R.string.ok, null)
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .apply {
                setupDialogStuff(
                    view = container,
                    dialog = this,
                    titleId = R.string.normalize_target_db_title
                ) { alertDialog ->
                    alertDialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
                        .setOnClickListener {
                            val parsed = editText.text?.toString()?.trim()?.replace(',', '.')?.toFloatOrNull()
                            if (parsed == null || parsed < -24.0f || parsed > -6.0f) {
                                toast(R.string.normalize_db_invalid)
                                return@setOnClickListener
                            }
                            config.normalizeTargetDb = parsed
                            binding.settingsNormalizeTargetDbValue.text = config.getNormalizeTargetDbLabel()
                            alertDialog.dismiss()
                        }
                }
            }
    }

    private fun setupTranscriptionLanguage() {
        binding.settingsTranscriptionLanguage.text =
            TranscriptionEngine.getLanguageDisplayName(this, config.transcriptionLanguage)
        binding.settingsTranscriptionLanguageHolder.setOnClickListener {
            val languages = TranscriptionEngine.SUPPORTED_LANGUAGES
            val items = languages.mapIndexed { idx, lang ->
                RadioItem(idx, lang.getDisplayName(this))
            } as ArrayList
            val checkedIdx = languages.indexOfFirst { it.code == config.transcriptionLanguage }
                .coerceAtLeast(0)
            RadioGroupDialog(
                activity = this,
                items = items,
                checkedItemId = checkedIdx,
                titleId = R.string.transcription_language
            ) { selected ->
                val lang = languages.getOrNull(selected as Int) ?: return@RadioGroupDialog
                config.transcriptionLanguage = lang.code
                binding.settingsTranscriptionLanguage.text = lang.getDisplayName(this)
            }
        }
    }

    private fun setupWhisperWebDav() {
        refreshWhisperWebDavLabel()
        binding.settingsWhisperWebdavHolder.setOnClickListener {
            ModelWebDavConfigDialog(this, isOnnxServer = false) {
                refreshWhisperWebDavLabel()
            }
        }
    }

    private fun refreshWhisperWebDavLabel() {
        binding.settingsWhisperWebdavValue.text = config.whisperWebDavUrl.ifBlank {
            getString(R.string.webdav_not_configured)
        }
    }

    private fun setupWhisperModels() {
        refreshModelCounts()
        binding.settingsWhisperModelsHolder.setOnClickListener {
            ModelManagerDialog(this, SttModelType.WHISPER_BIN) {
                refreshModelCounts()
            }
        }
    }

    private fun setupOnnxWebDav() {
        refreshOnnxWebDavLabel()
        binding.settingsOnnxWebdavHolder.setOnClickListener {
            ModelWebDavConfigDialog(this, isOnnxServer = true) {
                refreshOnnxWebDavLabel()
            }
        }
    }

    private fun refreshOnnxWebDavLabel() {
        binding.settingsOnnxWebdavValue.text = config.onnxWebDavUrl.ifBlank {
            getString(R.string.webdav_not_configured)
        }
    }

    private fun setupOnnxModels() {
        refreshModelCounts()
        binding.settingsOnnxModelsHolder.setOnClickListener {
            ModelManagerDialog(this, SttModelType.ONNX_TRANSDUCER) {
                refreshModelCounts()
            }
        }
    }

    private fun refreshModelCounts() {
        val binCount = SttModelManager.listDownloadedBinModels(this).size
        val onnxCount = SttModelManager.listDownloadedOnnxModels(this).size
        binding.settingsWhisperModelsValue.text =
            getString(R.string.models_count_downloaded, binCount)
        binding.settingsOnnxModelsValue.text =
            getString(R.string.models_count_downloaded, onnxCount)
    }

    private fun setupImportLocalModel() {
        binding.settingsImportLocalModelHolder.setOnClickListener {
            ensureStoragePermission { granted ->
                if (!granted) {
                    toast(org.fossify.commons.R.string.no_storage_permissions)
                    return@ensureStoragePermission
                }
                val options = arrayListOf(
                    RadioItem(1, getString(R.string.import_local_model_pick_file)),
                    RadioItem(2, getString(R.string.import_local_model_pick_folder))
                )
                RadioGroupDialog(
                    activity = this,
                    items = options,
                    checkedItemId = 1,
                    titleId = R.string.import_local_model
                ) { selected ->
                    val pickFile = (selected as Int) == 1
                    FilePickerDialog(
                        activity = this,
                        currPath = internalStoragePath,
                        pickFile = pickFile,
                        showFAB = false,
                        showRationale = false
                    ) { chosenPath ->
                        ensureBackgroundThread {
                            val res = SttModelManager.importLocalModelFromFile(
                                context = this,
                                source = File(chosenPath),
                                expectedType = null
                            )
                            runOnUiThread {
                                res.onSuccess { imported ->
                                    refreshModelCounts()
                                    toast(getString(R.string.model_import_success, imported.displayName))
                                }.onFailure { err ->
                                    val msg = err.localizedMessage ?: getString(R.string.model_import_invalid_format)
                                    toast(getString(R.string.model_import_failed, msg))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun setupUseRecycleBin() {
        updateRecycleBinButtons()
        binding.settingsUseRecycleBin.isChecked = config.useRecycleBin
        binding.settingsUseRecycleBinHolder.setOnClickListener {
            binding.settingsUseRecycleBin.toggle()
            config.useRecycleBin = binding.settingsUseRecycleBin.isChecked
            updateRecycleBinButtons()
        }
    }

    private fun updateRecycleBinButtons() {
        binding.settingsEmptyRecycleBinHolder.beVisibleIf(config.useRecycleBin)
    }

    private fun setupEmptyRecycleBin() {
        ensureBackgroundThread {
            try {
                recycleBinContentSize = getAllRecordings(trashed = true).sumByInt { it.size }
            } catch (_: Exception) {
            }

            runOnUiThread {
                binding.settingsEmptyRecycleBinSize.text = recycleBinContentSize.formatSize()
            }
        }

        binding.settingsEmptyRecycleBinHolder.setOnClickListener {
            if (recycleBinContentSize == 0) {
                toast(org.fossify.commons.R.string.recycle_bin_empty)
            } else {
                ConfirmationDialog(
                    activity = this,
                    message = "",
                    messageId = org.fossify.commons.R.string.empty_recycle_bin_confirmation,
                    positive = org.fossify.commons.R.string.yes,
                    negative = org.fossify.commons.R.string.no
                ) {
                    ensureBackgroundThread {
                        deleteTrashedRecordings()
                        runOnUiThread {
                            recycleBinContentSize = 0
                            binding.settingsEmptyRecycleBinSize.text = 0.formatSize()
                            EventBus.getDefault().post(Events.RecordingTrashUpdated())
                        }
                    }
                }
            }
        }
    }

    private fun setupMicrophoneMode() {
        binding.settingsMicrophoneMode.text = config.getMicrophoneModeText(config.microphoneMode)
        binding.settingsMicrophoneModeHolder.setOnClickListener {
            if (config.wasMicModeWarningShown) {
                showMicrophoneModeDialog()
            } else {
                ConfirmationDialog(
                    activity = this,
                    dialogTitle = getString(R.string.microphone_mode),
                    message = getString(R.string.change_microphone_mode_confirmation),
                    negative = 0,
                    positive = org.fossify.commons.R.string.ok
                ) {
                    config.wasMicModeWarningShown = true
                    showMicrophoneModeDialog()
                }
            }
        }
    }

    private fun showMicrophoneModeDialog() {
        val items = getMediaRecorderAudioSources()
            .map { microphoneMode ->
                RadioItem(
                    id = microphoneMode,
                    title = config.getMicrophoneModeText(microphoneMode)
                )
            } as ArrayList

        RadioGroupDialog(
            activity = this@SettingsActivity,
            items = items,
            checkedItemId = config.microphoneMode
        ) {
            config.microphoneMode = it as Int
            binding.settingsMicrophoneMode.text = config.getMicrophoneModeText(config.microphoneMode)
        }
    }

    private fun setupPreferredMic() {
        binding.settingsPreferredMicValue.text = AudioInputDeviceHelper.getCurrentMicDisplayLabel(this)
        binding.settingsPreferredMicHolder.setOnClickListener {
            val openDialog = {
                AudioInputDeviceHelper.showSelectMicDialog(this) {
                    binding.settingsPreferredMicValue.text =
                        AudioInputDeviceHelper.getCurrentMicDisplayLabel(this)
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                !AudioInputDeviceHelper.hasBluetoothConnectPermission(this)
            ) {
                pendingBtMicAction = openDialog
                btConnectPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                openDialog()
            }
        }
    }

    private fun setupProgramMusic() {
        refreshProgramMusicValues()

        binding.settingsIntroMusicHolder.setOnClickListener {
            MusicPickerHelper.pickAudioFile(
                activity = this,
                hasCurrentSelection = config.introMusicPath.isNotBlank(),
                onPicked = { path, name ->
                    config.introMusicPath = path
                    config.introMusicName = name
                    refreshProgramMusicValues()
                },
                onCleared = {
                    config.introMusicPath = ""
                    config.introMusicName = ""
                    refreshProgramMusicValues()
                },
                onBrowseDeviceViaSaf = {
                    pendingMusicSlot = 1
                    try {
                        pickProgramMusicLauncher.launch(arrayOf("audio/*"))
                    } catch (e: Exception) {
                        pendingMusicSlot = 0
                        DiagnosticLogger.logError(this, "ProgramMusicPicker", "Error abriendo selector de audio", e)
                        toast(e.localizedMessage ?: "Error")
                    }
                }
            )
        }

        binding.settingsOutroMusicHolder.setOnClickListener {
            MusicPickerHelper.pickAudioFile(
                activity = this,
                hasCurrentSelection = config.outroMusicPath.isNotBlank(),
                onPicked = { path, name ->
                    config.outroMusicPath = path
                    config.outroMusicName = name
                    refreshProgramMusicValues()
                },
                onCleared = {
                    config.outroMusicPath = ""
                    config.outroMusicName = ""
                    refreshProgramMusicValues()
                },
                onBrowseDeviceViaSaf = {
                    pendingMusicSlot = 2
                    try {
                        pickProgramMusicLauncher.launch(arrayOf("audio/*"))
                    } catch (e: Exception) {
                        pendingMusicSlot = 0
                        DiagnosticLogger.logError(this, "ProgramMusicPicker", "Error abriendo selector de audio", e)
                        toast(e.localizedMessage ?: "Error")
                    }
                }
            )
        }

        binding.settingsMixParamsHolder.setOnClickListener {
            MixParamsSettingsDialog(this) {
                refreshProgramMusicValues()
            }
        }

        binding.settingsMixExportFormatHolder.setOnClickListener {
            val items = arrayListOf(
                RadioItem(org.fossify.voicerecorder.helpers.EXTENSION_MP3, "MP3"),
                RadioItem(org.fossify.voicerecorder.helpers.EXTENSION_M4A, "M4A (AAC)")
            )
            RadioGroupDialog(
                activity = this,
                items = items,
                checkedItemId = config.mixExportExtension,
                titleId = R.string.program_mix_export_format
            ) { chosen ->
                config.mixExportExtension = chosen as Int
                val allowed = if (config.mixExportExtension == org.fossify.voicerecorder.helpers.EXTENSION_M4A) {
                    org.fossify.voicerecorder.helpers.MIX_BITRATES_M4A_KBPS
                } else {
                    org.fossify.voicerecorder.helpers.MIX_BITRATES_MP3_KBPS
                }
                if (config.mixExportBitrateKbps !in allowed) {
                    config.mixExportBitrateKbps = org.fossify.voicerecorder.helpers.DEFAULT_MIX_EXPORT_BITRATE_KBPS
                }
                refreshProgramMusicValues()
            }
        }

        binding.settingsMixExportBitrateHolder.setOnClickListener {
            val allowed = if (config.mixExportExtension == org.fossify.voicerecorder.helpers.EXTENSION_M4A) {
                org.fossify.voicerecorder.helpers.MIX_BITRATES_M4A_KBPS
            } else {
                org.fossify.voicerecorder.helpers.MIX_BITRATES_MP3_KBPS
            }
            val items = allowed.map { kbps ->
                RadioItem(kbps, getString(R.string.program_mix_bitrate_btn_text, kbps))
            } as ArrayList
            RadioGroupDialog(
                activity = this,
                items = items,
                checkedItemId = config.mixExportBitrateKbps,
                titleId = R.string.program_mix_export_bitrate
            ) { chosen ->
                config.mixExportBitrateKbps = chosen as Int
                refreshProgramMusicValues()
            }
        }
    }

    private fun refreshProgramMusicValues() {
        binding.settingsIntroMusicValue.text = config.introMusicName.ifBlank {
            config.introMusicPath.takeIf { it.isNotBlank() }?.getFilenameFromPath()
                ?: getString(R.string.music_not_selected)
        }
        binding.settingsOutroMusicValue.text = config.outroMusicName.ifBlank {
            config.outroMusicPath.takeIf { it.isNotBlank() }?.getFilenameFromPath()
                ?: getString(R.string.music_not_selected)
        }
        binding.settingsMixParamsValue.text = getString(
            R.string.mix_params_summary,
            config.mixDelaySec,
            config.mixFadeSec,
            config.mixDuckVol * 100f,
            config.mixOutroLeadSec
        )
        binding.settingsMixExportFormatValue.text = config.getMixExportFormatLabel()
        binding.settingsMixExportBitrateValue.text = getString(
            R.string.program_mix_bitrate_btn_text,
            config.mixExportBitrateKbps
        )
    }

    private fun resolveDocumentDisplayName(uri: Uri): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = cursor.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        } catch (_: Exception) {
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { "audio" } ?: "audio"
    }

    private fun setupSettingsJsonBackup() {
        binding.settingsExportJsonHolder.setOnClickListener {
            val json = SettingsJsonManager.exportToJson(this)
            ExportJsonDialog(this, json) { content ->
                pendingExportJson = content
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                try {
                    createExportJsonLauncher.launch("wdRecorder_settings_$stamp.json")
                } catch (e: Exception) {
                    pendingExportJson = null
                    DiagnosticLogger.logError(this, "SettingsExport", "Error lanzando selector de guardado JSON", e)
                    toast(e.localizedMessage ?: "Error")
                }
            }
        }

        binding.settingsImportJsonHolder.setOnClickListener {
            ImportJsonDialog(this) {
                bindAllSettings()
            }
        }
    }

    private fun setupDiagnosticLogs() {
        binding.settingsDiagnosticLogsSwitch.isChecked = config.diagnosticLogsEnabled
        refreshLogsStatusText()

        binding.settingsDiagnosticLogsSwitchHolder.setOnClickListener {
            binding.settingsDiagnosticLogsSwitch.toggle()
            val enabled = binding.settingsDiagnosticLogsSwitch.isChecked
            config.diagnosticLogsEnabled = enabled
            if (enabled) {
                DiagnosticLogger.logEvent(
                    this,
                    "DiagnosticLogger",
                    "Registro de diagnóstico habilitado desde Ajustes"
                )
            }
            refreshLogsStatusText()
        }

        binding.settingsCopyLogsHolder.setOnClickListener {
            val content = DiagnosticLogger.readLogs(this)
            if (content.isBlank()) {
                toast(R.string.diagnostic_logs_empty)
            } else {
                copyToClipboard(content)
                toast(R.string.diagnostic_logs_copied)
            }
        }

        binding.settingsClearLogsHolder.setOnClickListener {
            if (!DiagnosticLogger.hasLogs(this)) {
                toast(R.string.diagnostic_logs_empty)
                return@setOnClickListener
            }
            ConfirmationDialog(
                activity = this,
                message = "",
                messageId = R.string.diagnostic_logs_clear_confirm,
                positive = org.fossify.commons.R.string.yes,
                negative = org.fossify.commons.R.string.no
            ) {
                DiagnosticLogger.clearLogs(this)
                refreshLogsStatusText()
                toast(R.string.diagnostic_logs_cleared)
            }
        }
    }

    private fun refreshLogsStatusText() {
        val bytes = DiagnosticLogger.getLogSizeBytes(this)
        binding.settingsCopyLogsValue.text = if (bytes > 0L) {
            getString(R.string.diagnostic_logs_size_info, bytes.toInt().formatSize())
        } else {
            getString(R.string.diagnostic_logs_copy_desc)
        }
    }

    private fun getMediaRecorderAudioSources(): List<Int> {
        return buildList {
            add(MediaRecorder.AudioSource.DEFAULT)
            add(MediaRecorder.AudioSource.CAMCORDER)
            add(MediaRecorder.AudioSource.VOICE_COMMUNICATION)

            if (isQPlus()) {
                add(MediaRecorder.AudioSource.VOICE_PERFORMANCE)
            }

            add(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            add(MediaRecorder.AudioSource.UNPROCESSED)
        }
    }
}
