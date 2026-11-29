package org.fossify.voicerecorder.dialogs

import android.media.MediaScannerConnection
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.dialogs.RadioGroupDialog
import org.fossify.commons.extensions.applyColorFilter
import org.fossify.commons.extensions.beGone
import org.fossify.commons.extensions.beVisible
import org.fossify.commons.extensions.beVisibleIf
import org.fossify.commons.extensions.formatSize
import org.fossify.commons.extensions.getAlertDialogBuilder
import org.fossify.commons.extensions.getDocumentSdk30
import org.fossify.commons.extensions.getFilenameFromPath
import org.fossify.commons.extensions.getFormattedDuration
import org.fossify.commons.extensions.getMimeType
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.internalStoragePath
import org.fossify.commons.extensions.isAudioFast
import org.fossify.commons.extensions.setupDialogStuff
import org.fossify.commons.extensions.toast
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.commons.helpers.isRPlus
import org.fossify.commons.models.RadioItem
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.databinding.DialogAudioFileBrowserBinding
import org.fossify.voicerecorder.databinding.DialogMixParamsSettingsBinding
import org.fossify.voicerecorder.databinding.DialogProgramMusicMixBinding
import org.fossify.voicerecorder.databinding.ItemAudioBrowserBinding
import org.fossify.voicerecorder.extensions.config
import org.fossify.voicerecorder.extensions.createDocumentFile
import org.fossify.voicerecorder.extensions.ensureStoragePermission
import org.fossify.voicerecorder.extensions.hasAllFilesAccess
import org.fossify.voicerecorder.extensions.isAudioRecording
import org.fossify.voicerecorder.extensions.readRecordingFromFile
import org.fossify.voicerecorder.extensions.shouldUseDirectFileAccess
import org.fossify.voicerecorder.helpers.AudioMixEngine
import org.fossify.voicerecorder.helpers.DiagnosticLogger
import org.fossify.voicerecorder.helpers.RecordingFolderHelper
import org.fossify.voicerecorder.models.Recording
import java.io.File
import java.util.Locale

object MusicPickerHelper {
    private val EXTRA_AUDIO_EXTENSIONS = setOf(
        "mp3", "m4a", "aac", "wav", "ogg", "opus", "flac", "3gp", "amr", "wma", "m4b"
    )

    private sealed class BrowserEntry {
        data class GoUp(val targetId: String) : BrowserEntry()
        data class Folder(val id: String, val name: String, val itemCount: Int?) : BrowserEntry()
        data class Audio(val pathOrUri: String, val name: String, val subtitle: String) : BrowserEntry()
    }

    fun pickAudioFile(
        activity: BaseSimpleActivity,
        hasCurrentSelection: Boolean,
        onPicked: (pathOrUri: String, displayName: String) -> Unit,
        onCleared: (() -> Unit)? = null,
        onBrowseDeviceViaSaf: (() -> Unit)? = null
    ) {
        val options = ArrayList<RadioItem>()
        options.add(RadioItem(1, activity.getString(R.string.pick_from_recordings)))
        options.add(RadioItem(2, activity.getString(R.string.pick_from_device_audio)))
        if (hasCurrentSelection && onCleared != null) {
            options.add(RadioItem(3, activity.getString(R.string.clear_selection)))
        }

        RadioGroupDialog(
            activity = activity,
            items = options,
            checkedItemId = 1,
            titleId = R.string.select_music_source
        ) { selected ->
            when (selected as Int) {
                1 -> showAppRecordingsBrowserDialog(activity, onPicked)
                2 -> {
                    if (activity.hasAllFilesAccess() || !isRPlus()) {
                        showDeviceAudioBrowserDialog(activity, onPicked, onBrowseDeviceViaSaf)
                    } else {
                        activity.ensureStoragePermission { granted ->
                            if (granted) {
                                showDeviceAudioBrowserDialog(activity, onPicked, onBrowseDeviceViaSaf)
                            } else if (onBrowseDeviceViaSaf != null) {
                                onBrowseDeviceViaSaf()
                            } else {
                                activity.toast(org.fossify.commons.R.string.no_storage_permissions)
                            }
                        }
                    }
                }
                3 -> onCleared?.invoke()
            }
        }
    }

    private fun showAppRecordingsBrowserDialog(
        activity: BaseSimpleActivity,
        onPicked: (pathOrUri: String, displayName: String) -> Unit
    ) {
        var currentRel = ""
        showBrowserDialog(
            activity = activity,
            titleId = R.string.pick_from_recordings,
            onBrowseDeviceViaSaf = null,
            initialKey = "",
            loader = { relFolder ->
                currentRel = RecordingFolderHelper.normalizeRelative(relFolder)
                val entries = ArrayList<BrowserEntry>()
                if (currentRel.isNotEmpty()) {
                    val parentRel = currentRel.substringBeforeLast('/', "")
                    entries.add(BrowserEntry.GoUp(parentRel))
                }
                val folders = RecordingFolderHelper.listFolders(activity, currentRel)
                folders.forEach { f ->
                    entries.add(BrowserEntry.Folder(f.relativePath, f.name, f.fileCount))
                }
                val recs = RecordingFolderHelper.getRecordingsInFolder(activity, currentRel)
                recs.forEach { rec ->
                    val dur = if (rec.duration > 0) rec.duration.getFormattedDuration() else ""
                    val size = if (rec.size > 0) rec.size.formatSize() else ""
                    val sub = listOf(dur, size).filter { it.isNotEmpty() }.joinToString(" • ")
                    entries.add(BrowserEntry.Audio(rec.path, rec.title, sub))
                }
                val breadcrumb = if (currentRel.isEmpty()) {
                    activity.getString(R.string.browser_root_recordings)
                } else {
                    "${activity.getString(R.string.browser_root_recordings)} / ${currentRel.replace("/", " / ")}"
                }
                Pair(breadcrumb, entries)
            },
            onAudioPicked = onPicked
        )
    }

    private fun showDeviceAudioBrowserDialog(
        activity: BaseSimpleActivity,
        onPicked: (pathOrUri: String, displayName: String) -> Unit,
        onBrowseDeviceViaSaf: (() -> Unit)?
    ) {
        val rootPath = activity.internalStoragePath.trimEnd('/').ifEmpty { "/storage/emulated/0" }
        showBrowserDialog(
            activity = activity,
            titleId = R.string.pick_from_device_audio,
            onBrowseDeviceViaSaf = onBrowseDeviceViaSaf,
            initialKey = rootPath,
            loader = { dirPath ->
                val cleanDir = dirPath.ifBlank { rootPath }
                val entries = ArrayList<BrowserEntry>()
                val dirFile = File(cleanDir)
                val parent = dirFile.parentFile?.absolutePath
                if (cleanDir != rootPath && parent != null && cleanDir.length > rootPath.length) {
                    entries.add(BrowserEntry.GoUp(parent))
                } else if (cleanDir != "/" && cleanDir != rootPath && parent != null) {
                    entries.add(BrowserEntry.GoUp(parent))
                }

                val subDirs = ArrayList<BrowserEntry.Folder>()
                val audioFiles = ArrayList<BrowserEntry.Audio>()

                if (activity.shouldUseDirectFileAccess(cleanDir) || !isRPlus()) {
                    val children = dirFile.listFiles().orEmpty()
                    children.filter { it.isDirectory && !it.name.startsWith(".") }
                        .sortedBy { it.name.lowercase(Locale.ROOT) }
                        .forEach { sub ->
                            val count = sub.listFiles()?.count {
                                !it.name.startsWith(".") && (it.isDirectory || isAudioFile(it))
                            }
                            subDirs.add(BrowserEntry.Folder(sub.absolutePath, sub.name, count))
                        }

                    children.filter { isAudioFile(it) }
                        .sortedBy { it.name.lowercase(Locale.ROOT) }
                        .forEach { file ->
                            audioFiles.add(
                                BrowserEntry.Audio(
                                    pathOrUri = file.absolutePath,
                                    name = file.name,
                                    subtitle = file.length().toInt().formatSize()
                                )
                            )
                        }
                } else {
                    val docDir = activity.getDocumentSdk30(cleanDir)
                    val docChildren = docDir?.listFiles().orEmpty()
                    docChildren.filter { it.isDirectory && !(it.name ?: "").startsWith(".") }
                        .sortedBy { (it.name ?: "").lowercase(Locale.ROOT) }
                        .forEach { sub ->
                            val name = sub.name ?: return@forEach
                            subDirs.add(BrowserEntry.Folder("$cleanDir/$name", name, null))
                        }

                    docChildren.filter { it.isAudioRecording() }
                        .sortedBy { (it.name ?: "").lowercase(Locale.ROOT) }
                        .forEach { doc ->
                            val rec = activity.readRecordingFromFile(doc)
                            val dur = if (rec.duration > 0) rec.duration.getFormattedDuration() else ""
                            val size = if (rec.size > 0) rec.size.formatSize() else ""
                            val sub = listOf(dur, size).filter { it.isNotEmpty() }.joinToString(" • ")
                            audioFiles.add(BrowserEntry.Audio(rec.path, rec.title, sub))
                        }
                }

                entries.addAll(subDirs)
                entries.addAll(audioFiles)

                val breadcrumb = if (cleanDir == rootPath) {
                    activity.getString(R.string.browser_root_storage)
                } else {
                    val rel = cleanDir.removePrefix(rootPath).trimStart('/')
                    "${activity.getString(R.string.browser_root_storage)} / ${rel.replace("/", " / ")}"
                }
                Pair(breadcrumb, entries)
            },
            onAudioPicked = onPicked
        )
    }

    private fun isAudioFile(file: File): Boolean {
        if (!file.isFile || file.name.startsWith(".")) return false
        return file.isAudioFast() || file.extension.lowercase(Locale.ROOT) in EXTRA_AUDIO_EXTENSIONS
    }

    private fun showBrowserDialog(
        activity: BaseSimpleActivity,
        titleId: Int,
        onBrowseDeviceViaSaf: (() -> Unit)?,
        initialKey: String,
        loader: (String) -> Pair<String, List<BrowserEntry>>,
        onAudioPicked: (pathOrUri: String, displayName: String) -> Unit
    ) {
        val textColor = activity.getProperTextColor()
        val primaryColor = activity.getProperPrimaryColor()
        val binding = DialogAudioFileBrowserBinding.inflate(activity.layoutInflater).apply {
            browserCurrentPath.setTextColor(primaryColor)
            browserEmptyText.setTextColor(textColor)
            browserRecycler.layoutManager = LinearLayoutManager(activity)
        }

        var alertDialogRef: AlertDialog? = null
        val adapter = AudioBrowserAdapter(
            activity = activity,
            textColor = textColor,
            primaryColor = primaryColor
        ) { entry, loadFolder ->
            when (entry) {
                is BrowserEntry.GoUp -> loadFolder(entry.targetId)
                is BrowserEntry.Folder -> loadFolder(entry.id)
                is BrowserEntry.Audio -> {
                    alertDialogRef?.dismiss()
                    onAudioPicked(entry.pathOrUri, entry.name)
                }
            }
        }
        binding.browserRecycler.adapter = adapter

        fun loadKey(key: String) {
            binding.browserLoading.beVisible()
            binding.browserEmptyText.beGone()
            ensureBackgroundThread {
                val (breadcrumb, entries) = try {
                    loader(key)
                } catch (_: Exception) {
                    Pair(key, emptyList())
                }
                activity.runOnUiThread {
                    binding.browserLoading.beGone()
                    binding.browserCurrentPath.text = breadcrumb
                    adapter.submitList(entries) { nextKey -> loadKey(nextKey) }
                    val hasOnlyUpOrEmpty = entries.none { it !is BrowserEntry.GoUp }
                    binding.browserEmptyText.beVisibleIf(hasOnlyUpOrEmpty)
                }
            }
        }

        val builder = activity.getAlertDialogBuilder()
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
        if (onBrowseDeviceViaSaf != null) {
            builder.setNeutralButton(R.string.browser_system_picker) { _, _ ->
                onBrowseDeviceViaSaf()
            }
        }

        builder.apply {
            activity.setupDialogStuff(
                view = binding.root,
                dialog = this,
                titleId = titleId
            ) { dialog ->
                alertDialogRef = dialog
                loadKey(initialKey)
            }
        }
    }

    private class AudioBrowserAdapter(
        private val activity: BaseSimpleActivity,
        private val textColor: Int,
        private val primaryColor: Int,
        private val onClick: (entry: BrowserEntry, reload: (String) -> Unit) -> Unit
    ) : RecyclerView.Adapter<AudioBrowserAdapter.VH>() {

        private var items: List<BrowserEntry> = emptyList()
        private var reloadCallback: (String) -> Unit = {}

        fun submitList(newItems: List<BrowserEntry>, reload: (String) -> Unit) {
            items = newItems
            reloadCallback = reload
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val binding = ItemAudioBrowserBinding.inflate(
                LayoutInflater.from(parent.context), parent, false
            )
            return VH(binding)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            holder.bind(items[position])
        }

        inner class VH(private val b: ItemAudioBrowserBinding) : RecyclerView.ViewHolder(b.root) {
            fun bind(entry: BrowserEntry) {
                b.itemBrowserTitle.setTextColor(textColor)
                b.itemBrowserSubtitle.setTextColor(textColor)
                b.itemBrowserChevron.applyColorFilter(textColor)

                when (entry) {
                    is BrowserEntry.GoUp -> {
                        b.itemBrowserIcon.setImageResource(R.drawable.ic_back_chevron_vector)
                        b.itemBrowserIcon.applyColorFilter(primaryColor)
                        b.itemBrowserTitle.text = ".."
                        b.itemBrowserSubtitle.text = activity.getString(R.string.browser_up_folder)
                        b.itemBrowserSubtitle.beVisible()
                        b.itemBrowserChevron.beGone()
                    }
                    is BrowserEntry.Folder -> {
                        b.itemBrowserIcon.setImageResource(org.fossify.commons.R.drawable.ic_folder_vector)
                        b.itemBrowserIcon.applyColorFilter(primaryColor)
                        b.itemBrowserTitle.text = entry.name
                        if (entry.itemCount != null) {
                            b.itemBrowserSubtitle.text = activity.resources.getQuantityString(
                                R.plurals.browser_folder_items_count,
                                entry.itemCount,
                                entry.itemCount
                            )
                            b.itemBrowserSubtitle.beVisible()
                        } else {
                            b.itemBrowserSubtitle.beGone()
                        }
                        b.itemBrowserChevron.beVisible()
                    }
                    is BrowserEntry.Audio -> {
                        b.itemBrowserIcon.setImageResource(R.drawable.ic_music_note_vector)
                        b.itemBrowserIcon.applyColorFilter(textColor)
                        b.itemBrowserTitle.text = entry.name
                        if (entry.subtitle.isNotBlank()) {
                            b.itemBrowserSubtitle.text = entry.subtitle
                            b.itemBrowserSubtitle.beVisible()
                        } else {
                            b.itemBrowserSubtitle.beGone()
                        }
                        b.itemBrowserChevron.beGone()
                    }
                }

                b.root.setOnClickListener {
                    onClick(entry, reloadCallback)
                }
            }
        }
    }
}

class MixParamsSettingsDialog(
    activity: BaseSimpleActivity,
    private val onSaved: () -> Unit
) {
    init {
        val cfg = activity.config
        val textColor = activity.getProperTextColor()
        val binding = DialogMixParamsSettingsBinding.inflate(activity.layoutInflater).apply {
            mixParamDelayInput.setTextColor(textColor)
            mixParamFadeInput.setTextColor(textColor)
            mixParamDuckInput.setTextColor(textColor)
            mixParamOutroLeadInput.setTextColor(textColor)

            mixParamDelayInput.setText(String.format(Locale.US, "%.1f", cfg.mixDelaySec))
            mixParamFadeInput.setText(String.format(Locale.US, "%.1f", cfg.mixFadeSec))
            mixParamDuckInput.setText(String.format(Locale.US, "%.2f", cfg.mixDuckVol))
            mixParamOutroLeadInput.setText(String.format(Locale.US, "%.1f", cfg.mixOutroLeadSec))
        }

        activity.getAlertDialogBuilder()
            .setPositiveButton(org.fossify.commons.R.string.ok, null)
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .apply {
                activity.setupDialogStuff(
                    view = binding.root,
                    dialog = this,
                    titleId = R.string.mix_params_title
                ) { dialog ->
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        val delay = binding.mixParamDelayInput.text?.toString()?.replace(',', '.')?.toFloatOrNull()
                        val fade = binding.mixParamFadeInput.text?.toString()?.replace(',', '.')?.toFloatOrNull()
                        val duck = binding.mixParamDuckInput.text?.toString()?.replace(',', '.')?.toFloatOrNull()
                        val lead = binding.mixParamOutroLeadInput.text?.toString()?.replace(',', '.')?.toFloatOrNull()

                        if (delay == null || fade == null || duck == null || lead == null ||
                            delay < 0f || fade < 0f || duck < 0f || duck > 1f || lead < 0f
                        ) {
                            activity.toast(R.string.mix_invalid_params)
                            return@setOnClickListener
                        }

                        cfg.mixDelaySec = delay
                        cfg.mixFadeSec = fade
                        cfg.mixDuckVol = duck
                        cfg.mixOutroLeadSec = lead
                        onSaved()
                        dialog.dismiss()
                    }
                }
            }
    }
}

class ProgramMusicMixDialog(
    private val activity: BaseSimpleActivity,
    private val voiceRecording: Recording,
    private val onMixCompleted: () -> Unit
) {
    @Volatile
    private var isMixing = false
    @Volatile
    private var isCancelled = false

    private var introPath = activity.config.introMusicPath
    private var introName = activity.config.introMusicName
    private var outroPath = activity.config.outroMusicPath
    private var outroName = activity.config.outroMusicName
    private var selectedExtension = activity.config.mixExportExtension
    private var selectedBitrateKbps = activity.config.mixExportBitrateKbps

    private var voiceDurSec = voiceRecording.duration.toDouble().coerceAtLeast(1.0)
    private var introDurSec = 0.0
    private var outroDurSec = 0.0

    init {
        val cfg = activity.config
        val primary = activity.getProperPrimaryColor()
        val textColor = activity.getProperTextColor()

        fun extStrFor(ext: Int) = if (ext == org.fossify.voicerecorder.helpers.EXTENSION_M4A) "m4a" else "mp3"
        fun formatLabelFor(ext: Int) = if (ext == org.fossify.voicerecorder.helpers.EXTENSION_M4A) "M4A (AAC)" else "MP3"
        fun allowedBitratesFor(ext: Int) = if (ext == org.fossify.voicerecorder.helpers.EXTENSION_M4A) {
            org.fossify.voicerecorder.helpers.MIX_BITRATES_M4A_KBPS
        } else {
            org.fossify.voicerecorder.helpers.MIX_BITRATES_MP3_KBPS
        }

        if (selectedBitrateKbps !in allowedBitratesFor(selectedExtension)) {
            selectedBitrateKbps = org.fossify.voicerecorder.helpers.DEFAULT_MIX_EXPORT_BITRATE_KBPS
        }

        val baseTitle = voiceRecording.title.substringBeforeLast('.').ifBlank { voiceRecording.title }
        val defaultOutName = "${baseTitle}_programa.${extStrFor(selectedExtension)}"

        val binding = DialogProgramMusicMixBinding.inflate(activity.layoutInflater).apply {
            programMixVoiceName.setTextColor(primary)
            programMixVoiceName.text = activity.getString(R.string.program_mix_voice_label, voiceRecording.title)

            programMixIntroLabel.setTextColor(textColor)
            programMixIntroValue.setTextColor(textColor)
            programMixIntroBtn.setTextColor(primary)

            programMixOutroLabel.setTextColor(textColor)
            programMixOutroValue.setTextColor(textColor)
            programMixOutroBtn.setTextColor(primary)

            programMixDelayInput.setTextColor(textColor)
            programMixFadeInput.setTextColor(textColor)
            programMixDuckInput.setTextColor(textColor)
            programMixLeadInput.setTextColor(textColor)
            programMixFormatBtn.setTextColor(textColor)
            programMixBitrateBtn.setTextColor(textColor)
            programMixOutputNameInput.setTextColor(textColor)
            programMixTimelineInfo.setTextColor(textColor)
            programMixStatus.setTextColor(primary)
            programMixProgress.setIndicatorColor(primary)

            programMixDelayInput.setText(String.format(Locale.US, "%.1f", cfg.mixDelaySec))
            programMixFadeInput.setText(String.format(Locale.US, "%.1f", cfg.mixFadeSec))
            programMixDuckInput.setText(String.format(Locale.US, "%.2f", cfg.mixDuckVol))
            programMixLeadInput.setText(String.format(Locale.US, "%.1f", cfg.mixOutroLeadSec))
            programMixOutputNameInput.setText(defaultOutName)
        }

        fun refreshFormatAndBitrateButtons() {
            binding.programMixFormatBtn.text = activity.getString(
                R.string.program_mix_format_btn_text,
                formatLabelFor(selectedExtension)
            )
            binding.programMixBitrateBtn.text = activity.getString(
                R.string.program_mix_bitrate_btn_text,
                selectedBitrateKbps
            )
        }

        fun syncOutputFilenameExtension() {
            val current = binding.programMixOutputNameInput.text?.toString()?.trim().orEmpty()
            val ext = extStrFor(selectedExtension)
            if (current.isBlank()) {
                binding.programMixOutputNameInput.setText("${baseTitle}_programa.$ext")
            } else {
                val stem = current.substringBeforeLast('.')
                binding.programMixOutputNameInput.setText("$stem.$ext")
            }
        }

        fun refreshLabels() {
            binding.programMixIntroValue.text = introName.ifBlank {
                introPath.takeIf { it.isNotBlank() }?.getFilenameFromPath()
                    ?: activity.getString(R.string.music_not_selected)
            }
            binding.programMixOutroValue.text = outroName.ifBlank {
                outroPath.takeIf { it.isNotBlank() }?.getFilenameFromPath()
                    ?: activity.getString(R.string.music_not_selected)
            }
        }

        fun refreshTimelineSummary() {
            val delay = binding.programMixDelayInput.text?.toString()?.replace(',', '.')?.toDoubleOrNull() ?: cfg.mixDelaySec.toDouble()
            val fade = binding.programMixFadeInput.text?.toString()?.replace(',', '.')?.toDoubleOrNull() ?: cfg.mixFadeSec.toDouble()
            val lead = binding.programMixLeadInput.text?.toString()?.replace(',', '.')?.toDoubleOrNull() ?: cfg.mixOutroLeadSec.toDouble()
            val b = AudioMixEngine.computeTimelineBreakdown(
                voiceDurSec = voiceDurSec,
                introDurSec = introDurSec,
                outroDurSec = outroDurSec,
                delaySec = delay,
                fadeSec = fade,
                outroLeadSec = lead
            )
            binding.programMixTimelineInfo.text = activity.getString(
                R.string.program_mix_timeline_summary,
                b.voiceStartSec,
                b.voiceEndSec,
                b.outroStartSec,
                b.estimatedTotalSec
            )
        }

        fun probeAllDurationsAsync() {
            ensureBackgroundThread {
                val vd = AudioMixEngine.probeDurationSec(activity, voiceRecording.path)
                val id = if (introPath.isNotBlank()) AudioMixEngine.probeDurationSec(activity, introPath) else 0.0
                val od = if (outroPath.isNotBlank()) AudioMixEngine.probeDurationSec(activity, outroPath) else 0.0
                activity.runOnUiThread {
                    if (vd > 0.0) voiceDurSec = vd
                    introDurSec = id
                    outroDurSec = od
                    refreshTimelineSummary()
                }
            }
        }

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { refreshTimelineSummary() }
        }
        binding.programMixDelayInput.addTextChangedListener(watcher)
        binding.programMixFadeInput.addTextChangedListener(watcher)
        binding.programMixLeadInput.addTextChangedListener(watcher)

        refreshFormatAndBitrateButtons()
        refreshLabels()
        refreshTimelineSummary()
        probeAllDurationsAsync()

        binding.programMixFormatBtn.setOnClickListener {
            if (isMixing) return@setOnClickListener
            val items = arrayListOf(
                RadioItem(org.fossify.voicerecorder.helpers.EXTENSION_MP3, "MP3"),
                RadioItem(org.fossify.voicerecorder.helpers.EXTENSION_M4A, "M4A (AAC)")
            )
            RadioGroupDialog(
                activity = activity,
                items = items,
                checkedItemId = selectedExtension,
                titleId = R.string.program_mix_export_format
            ) { chosen ->
                selectedExtension = chosen as Int
                val allowed = allowedBitratesFor(selectedExtension)
                if (selectedBitrateKbps !in allowed) {
                    selectedBitrateKbps = org.fossify.voicerecorder.helpers.DEFAULT_MIX_EXPORT_BITRATE_KBPS
                }
                cfg.mixExportExtension = selectedExtension
                cfg.mixExportBitrateKbps = selectedBitrateKbps
                refreshFormatAndBitrateButtons()
                syncOutputFilenameExtension()
            }
        }

        binding.programMixBitrateBtn.setOnClickListener {
            if (isMixing) return@setOnClickListener
            val allowed = allowedBitratesFor(selectedExtension)
            val items = allowed.map { kbps ->
                RadioItem(kbps, activity.getString(R.string.program_mix_bitrate_btn_text, kbps))
            } as ArrayList
            RadioGroupDialog(
                activity = activity,
                items = items,
                checkedItemId = selectedBitrateKbps,
                titleId = R.string.program_mix_export_bitrate
            ) { chosen ->
                selectedBitrateKbps = chosen as Int
                cfg.mixExportBitrateKbps = selectedBitrateKbps
                refreshFormatAndBitrateButtons()
            }
        }

        binding.programMixIntroBtn.setOnClickListener {
            if (isMixing) return@setOnClickListener
            MusicPickerHelper.pickAudioFile(
                activity = activity,
                hasCurrentSelection = introPath.isNotBlank(),
                onPicked = { path, name ->
                    introPath = path
                    introName = name
                    cfg.introMusicPath = path
                    cfg.introMusicName = name
                    refreshLabels()
                    probeAllDurationsAsync()
                },
                onCleared = {
                    introPath = ""
                    introName = ""
                    cfg.introMusicPath = ""
                    cfg.introMusicName = ""
                    introDurSec = 0.0
                    refreshLabels()
                    refreshTimelineSummary()
                }
            )
        }

        binding.programMixOutroBtn.setOnClickListener {
            if (isMixing) return@setOnClickListener
            MusicPickerHelper.pickAudioFile(
                activity = activity,
                hasCurrentSelection = outroPath.isNotBlank(),
                onPicked = { path, name ->
                    outroPath = path
                    outroName = name
                    cfg.outroMusicPath = path
                    cfg.outroMusicName = name
                    refreshLabels()
                    probeAllDurationsAsync()
                },
                onCleared = {
                    outroPath = ""
                    outroName = ""
                    cfg.outroMusicPath = ""
                    cfg.outroMusicName = ""
                    outroDurSec = 0.0
                    refreshLabels()
                    refreshTimelineSummary()
                }
            )
        }

        activity.getAlertDialogBuilder()
            .setPositiveButton(R.string.program_mix_button, null)
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .apply {
                activity.setupDialogStuff(
                    view = binding.root,
                    dialog = this,
                    titleId = R.string.program_mix_dialog_title
                ) { alertDialog ->
                    alertDialog.setOnDismissListener {
                        isCancelled = true
                    }

                    val mixBtn = alertDialog.getButton(AlertDialog.BUTTON_POSITIVE)
                    val cancelBtn = alertDialog.getButton(AlertDialog.BUTTON_NEGATIVE)

                    cancelBtn.setOnClickListener {
                        isCancelled = true
                        alertDialog.dismiss()
                    }

                    mixBtn.setOnClickListener {
                        if (isMixing) return@setOnClickListener
                        if (introPath.isBlank() && outroPath.isBlank()) {
                            activity.toast(R.string.program_mix_need_music)
                            return@setOnClickListener
                        }

                        val delay = binding.programMixDelayInput.text?.toString()?.replace(',', '.')?.toFloatOrNull()
                        val fade = binding.programMixFadeInput.text?.toString()?.replace(',', '.')?.toFloatOrNull()
                        val duck = binding.programMixDuckInput.text?.toString()?.replace(',', '.')?.toFloatOrNull()
                        val lead = binding.programMixLeadInput.text?.toString()?.replace(',', '.')?.toFloatOrNull()
                        if (delay == null || fade == null || duck == null || lead == null ||
                            delay < 0f || fade < 0f || duck < 0f || duck > 1f || lead < 0f
                        ) {
                            activity.toast(R.string.mix_invalid_params)
                            return@setOnClickListener
                        }

                        cfg.mixDelaySec = delay
                        cfg.mixFadeSec = fade
                        cfg.mixDuckVol = duck
                        cfg.mixOutroLeadSec = lead
                        cfg.mixExportExtension = selectedExtension
                        cfg.mixExportBitrateKbps = selectedBitrateKbps

                        val extStr = extStrFor(selectedExtension)
                        var outName = binding.programMixOutputNameInput.text?.toString()?.trim().orEmpty()
                            .replace('/', '_')
                            .replace('\\', '_')
                        if (outName.isBlank()) outName = "${baseTitle}_programa.$extStr"
                        if (!outName.lowercase(Locale.ROOT).endsWith(".$extStr")) {
                            outName = "${outName.substringBeforeLast('.')}.$extStr"
                        }

                        isMixing = true
                        isCancelled = false
                        mixBtn.isEnabled = false
                        binding.programMixIntroBtn.isEnabled = false
                        binding.programMixOutroBtn.isEnabled = false
                        binding.programMixFormatBtn.isEnabled = false
                        binding.programMixBitrateBtn.isEnabled = false
                        binding.programMixProgress.beVisible()
                        binding.programMixProgress.progress = 0
                        binding.programMixStatus.beVisible()
                        binding.programMixStatus.text = activity.getString(R.string.program_mix_in_progress, 0)

                        ensureBackgroundThread {
                            val cacheOut = File(activity.cacheDir, "mix_out_${System.currentTimeMillis()}.$extStr")
                            val mixResult = AudioMixEngine.mixProgramAudio(
                                context = activity,
                                voicePathOrUri = voiceRecording.path,
                                introPathOrUri = introPath.ifBlank { null },
                                outroPathOrUri = outroPath.ifBlank { null },
                                delaySec = delay,
                                fadeSec = fade,
                                duckVol = duck,
                                outroLeadSec = lead,
                                outputFile = cacheOut,
                                extension = selectedExtension,
                                bitrateKbps = selectedBitrateKbps,
                                onProgress = { pct ->
                                    activity.runOnUiThread {
                                        binding.programMixProgress.progress = pct
                                        binding.programMixStatus.text =
                                            activity.getString(R.string.program_mix_in_progress, pct)
                                    }
                                },
                                isCancelled = { isCancelled }
                            )

                            val finalSaveResult = mixResult.mapCatching { tempMixed ->
                                saveMixedFileToRecordingFolder(tempMixed, outName)
                            }
                            cacheOut.delete()

                            activity.runOnUiThread {
                                isMixing = false
                                finalSaveResult.onSuccess { savedName ->
                                    activity.toast(activity.getString(R.string.program_mix_success, savedName))
                                    onMixCompleted()
                                    alertDialog.dismiss()
                                }.onFailure { err ->
                                    mixBtn.isEnabled = true
                                    binding.programMixIntroBtn.isEnabled = true
                                    binding.programMixOutroBtn.isEnabled = true
                                    binding.programMixFormatBtn.isEnabled = true
                                    binding.programMixBitrateBtn.isEnabled = true
                                    binding.programMixProgress.beGone()
                                    val msg = err.localizedMessage ?: err.javaClass.simpleName
                                    if (!isCancelled) {
                                        DiagnosticLogger.logError(
                                            activity,
                                            "ProgramMusicMixDialog",
                                            "Error guardando mezcla de programa '$outName'",
                                            err
                                        )
                                        binding.programMixStatus.text =
                                            activity.getString(R.string.program_mix_failed, msg)
                                        activity.toast(activity.getString(R.string.program_mix_failed, msg))
                                    }
                                }
                            }
                        }
                    }
                }
            }
    }

    private fun saveMixedFileToRecordingFolder(mixedCacheFile: File, desiredFilename: String): String {
        val relFolder = RecordingFolderHelper.getRelativeFolderForRecording(activity, voiceRecording.path)
        val destDirPath = RecordingFolderHelper.getFolderFullPath(activity, relFolder)

        if (activity.shouldUseDirectFileAccess(destDirPath) || !isRPlus()) {
            val destDir = File(destDirPath).apply { mkdirs() }
            val uniqueName = resolveUniqueName(destDir, desiredFilename)
            val destFile = File(destDir, uniqueName)
            mixedCacheFile.copyTo(destFile, overwrite = true)
            MediaScannerConnection.scanFile(
                activity,
                arrayOf(destFile.absolutePath),
                arrayOf(destFile.absolutePath.getMimeType()),
                null
            )
            return uniqueName
        } else {
            val targetPath = File(destDirPath, desiredFilename).absolutePath
            val docUri = activity.createDocumentFile(targetPath)
                ?: throw IllegalStateException("No se pudo crear el archivo de destino")
            val out = activity.contentResolver.openOutputStream(docUri, "wt")
                ?: activity.contentResolver.openOutputStream(docUri, "w")
                ?: throw IllegalStateException("No se pudo abrir el flujo de salida")
            out.use { stream ->
                mixedCacheFile.inputStream().use { input -> input.copyTo(stream) }
                stream.flush()
            }
            return desiredFilename
        }
    }

    private fun resolveUniqueName(destDir: File, originalName: String): String {
        val existing = destDir.listFiles()?.map { it.name }?.toSet() ?: emptySet()
        if (!existing.contains(originalName)) return originalName
        val dotIdx = originalName.lastIndexOf('.')
        val base = if (dotIdx > 0) originalName.substring(0, dotIdx) else originalName
        val ext = if (dotIdx > 0) originalName.substring(dotIdx) else ".mp3"
        for (i in 1..999) {
            val candidate = "${base}_$i$ext"
            if (!existing.contains(candidate)) return candidate
        }
        return "${base}_${System.currentTimeMillis()}$ext"
    }
}
