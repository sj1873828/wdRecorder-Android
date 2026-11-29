package org.fossify.voicerecorder.activities

import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.ViewGroup
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.fossify.commons.dialogs.RadioGroupDialog
import org.fossify.commons.extensions.applyColorFilter
import org.fossify.commons.extensions.beGone
import org.fossify.commons.extensions.beVisible
import org.fossify.commons.extensions.beVisibleIf
import org.fossify.commons.extensions.getContrastColor
import org.fossify.commons.extensions.getFormattedDuration
import org.fossify.commons.extensions.getMimeType
import org.fossify.commons.extensions.getProperBackgroundColor
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.toast
import org.fossify.commons.extensions.updateTextColors
import org.fossify.commons.helpers.NavigationIcon
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.commons.helpers.isRPlus
import org.fossify.commons.models.RadioItem
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.databinding.ActivityMergeAudiosBinding
import org.fossify.voicerecorder.databinding.ItemMergeAvailableBinding
import org.fossify.voicerecorder.databinding.ItemMergeSelectedBinding
import org.fossify.voicerecorder.extensions.config
import org.fossify.voicerecorder.extensions.createDocumentFile
import org.fossify.voicerecorder.extensions.shouldUseDirectFileAccess
import org.fossify.voicerecorder.helpers.AudioMixEngine
import org.fossify.voicerecorder.helpers.DiagnosticLogger
import org.fossify.voicerecorder.helpers.EXTENSION_M4A
import org.fossify.voicerecorder.helpers.EXTENSION_MP3
import org.fossify.voicerecorder.helpers.RecordingFolderHelper
import org.fossify.voicerecorder.models.Events
import org.greenrobot.eventbus.EventBus
import java.io.File
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

class MergeAudiosActivity : SimpleActivity() {

    private data class MergeAudioItem(
        val id: String,
        val title: String,
        val pathOrUri: String,
        val folderLabel: String,
        val durationSec: Int
    )

    private lateinit var binding: ActivityMergeAudiosBinding

    private val availableItems = ArrayList<MergeAudioItem>()
    private val selectedItems = ArrayList<MergeAudioItem>()

    private lateinit var selectedAdapter: SelectedSequenceAdapter
    private lateinit var availableAdapter: AvailableAudiosAdapter
    private lateinit var touchHelper: ItemTouchHelper

    private var selectedExtension = EXTENSION_MP3
    private var selectedTargetFolderRel = ""

    @Volatile
    private var isMerging = false

    @Volatile
    private var isCancelled = false

    private val pickExternalAudioLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
            addExternalAudioUri(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMergeAudiosBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupEdgeToEdge(padBottomImeAndSystem = listOf(binding.mergeBottomCard))
        setupMaterialScrollListener(binding.mergeScrollView, binding.mergeAppbar)

        selectedExtension = if (config.extension == EXTENSION_M4A) EXTENSION_M4A else EXTENSION_MP3

        val defaultStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        binding.mergeOutputNameInput.setText("Unido_$defaultStamp")

        setupLists()
        setupControls()
        loadAvailableRecordings()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isMerging) {
                    isCancelled = true
                }
                finish()
            }
        })
    }

    override fun onResume() {
        super.onResume()
        setupTopAppBar(binding.mergeAppbar, NavigationIcon.Arrow)
        applyColors()
    }

    override fun onDestroy() {
        isCancelled = true
        super.onDestroy()
    }

    private fun applyColors() {
        val primary = getProperPrimaryColor()
        val textColor = getProperTextColor()
        val bgColor = getProperBackgroundColor()
        val cardBg = if (ColorUtils.calculateLuminance(bgColor) > 0.5) {
            ColorUtils.blendARGB(bgColor, Color.BLACK, 0.05f)
        } else {
            ColorUtils.blendARGB(bgColor, Color.WHITE, 0.06f)
        }

        updateTextColors(binding.mergeRootContent)
        binding.mergeBottomCard.setBackgroundColor(cardBg)
        binding.mergeSequenceHeader.setTextColor(primary)
        binding.mergeAvailableHeader.setTextColor(primary)
        binding.mergeAddDeviceAudioBtn.setTextColor(primary)
        binding.mergeAddDeviceAudioBtn.iconTint = ColorStateList.valueOf(primary)
        binding.mergeFormatBtn.setTextColor(textColor)
        binding.mergeFolderBtn.setTextColor(textColor)
        binding.mergeActionBtn.backgroundTintList = ColorStateList.valueOf(primary)
        binding.mergeActionBtn.setTextColor(primary.getContrastColor())
        binding.mergeActionBtn.iconTint = ColorStateList.valueOf(primary.getContrastColor())
        binding.mergeProgress.setIndicatorColor(primary)
        binding.mergeStatus.setTextColor(primary)
        selectedAdapter.notifyDataSetChanged()
        availableAdapter.notifyDataSetChanged()
    }

    private fun setupLists() {
        selectedAdapter = SelectedSequenceAdapter()
        binding.mergeSelectedRecycler.layoutManager = LinearLayoutManager(this)
        binding.mergeSelectedRecycler.adapter = selectedAdapter

        val callback = object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN,
            0
        ) {
            override fun isLongPressDragEnabled(): Boolean = false

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                if (isMerging) return false
                val fromPos = viewHolder.bindingAdapterPosition
                val toPos = target.bindingAdapterPosition
                if (fromPos == RecyclerView.NO_POSITION || toPos == RecyclerView.NO_POSITION) {
                    return false
                }
                Collections.swap(selectedItems, fromPos, toPos)
                selectedAdapter.notifyItemMoved(fromPos, toPos)
                return true
            }

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                // Refresh #1, #2, #3 badges after drag completes
                selectedAdapter.notifyDataSetChanged()
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}
        }
        touchHelper = ItemTouchHelper(callback).apply {
            attachToRecyclerView(binding.mergeSelectedRecycler)
        }

        availableAdapter = AvailableAudiosAdapter()
        binding.mergeAvailableRecycler.layoutManager = LinearLayoutManager(this)
        binding.mergeAvailableRecycler.adapter = availableAdapter

        refreshSequenceHeader()
    }

    private fun setupControls() {
        updateFormatAndFolderButtons()

        binding.mergeAddDeviceAudioBtn.setOnClickListener {
            if (isMerging) return@setOnClickListener
            try {
                pickExternalAudioLauncher.launch(arrayOf("audio/*"))
            } catch (e: Exception) {
                DiagnosticLogger.logError(this, "MergeAudios", "Error abriendo selector de audio", e)
                toast(e.localizedMessage ?: "Error")
            }
        }

        binding.mergeFormatBtn.setOnClickListener {
            if (isMerging) return@setOnClickListener
            val items = arrayListOf(
                RadioItem(EXTENSION_MP3, "MP3"),
                RadioItem(EXTENSION_M4A, "M4A")
            )
            RadioGroupDialog(
                activity = this,
                items = items,
                checkedItemId = selectedExtension,
                titleId = R.string.merge_output_format
            ) { chosen ->
                selectedExtension = chosen as Int
                updateFormatAndFolderButtons()
            }
        }

        binding.mergeFolderBtn.setOnClickListener {
            if (isMerging) return@setOnClickListener
            ensureBackgroundThread {
                val folders = RecordingFolderHelper.listAllFoldersFlat(this)
                runOnUiThread {
                    val items = ArrayList<RadioItem>()
                    items.add(RadioItem(0, getString(R.string.root_folder)))
                    folders.forEachIndexed { idx, folder ->
                        items.add(RadioItem(idx + 1, folder.relativePath))
                    }
                    val currentIdx = if (selectedTargetFolderRel.isEmpty()) {
                        0
                    } else {
                        val found = folders.indexOfFirst { it.relativePath == selectedTargetFolderRel }
                        if (found >= 0) found + 1 else 0
                    }
                    RadioGroupDialog(
                        activity = this,
                        items = items,
                        checkedItemId = currentIdx,
                        titleId = R.string.merge_output_folder
                    ) { chosen ->
                        val pickedIdx = chosen as Int
                        selectedTargetFolderRel = if (pickedIdx == 0) {
                            ""
                        } else {
                            folders.getOrNull(pickedIdx - 1)?.relativePath.orEmpty()
                        }
                        updateFormatAndFolderButtons()
                    }
                }
            }
        }

        binding.mergeActionBtn.setOnClickListener {
            if (!isMerging) {
                startSequentialMerge()
            }
        }
    }

    private fun updateFormatAndFolderButtons() {
        val fmtLabel = if (selectedExtension == EXTENSION_MP3) "MP3" else "M4A"
        binding.mergeFormatBtn.text = "${getString(R.string.merge_output_format)}: $fmtLabel"
        val folderName = selectedTargetFolderRel.ifBlank { getString(R.string.root_folder) }
        binding.mergeFolderBtn.text = "${getString(R.string.merge_output_folder)}: $folderName"
    }

    private fun refreshSequenceHeader() {
        binding.mergeSequenceHeader.text = getString(R.string.merge_sequence_title, selectedItems.size)
        binding.mergeSequenceEmptyHint.beVisibleIf(selectedItems.isEmpty())
        binding.mergeSelectedRecycler.beVisibleIf(selectedItems.isNotEmpty())
    }

    private fun loadAvailableRecordings() {
        ensureBackgroundThread {
            val allRecs = RecordingFolderHelper.getAllRecordingsRecursively(this)
            val mapped = allRecs.map { rec ->
                val rel = RecordingFolderHelper.getRelativeFolderForRecording(this, rec.path)
                val folderDisp = rel.ifBlank { getString(R.string.root_folder) }
                MergeAudioItem(
                    id = rec.path,
                    title = rec.title,
                    pathOrUri = rec.path,
                    folderLabel = folderDisp,
                    durationSec = rec.duration
                )
            }
            runOnUiThread {
                availableItems.clear()
                availableItems.addAll(mapped)
                availableAdapter.notifyDataSetChanged()
            }
        }
    }

    private fun addExternalAudioUri(uri: Uri) {
        val uriStr = uri.toString()
        val already = availableItems.firstOrNull { it.pathOrUri == uriStr }
        if (already != null) {
            if (selectedItems.none { it.id == already.id }) {
                selectedItems.add(already)
                refreshSequenceHeader()
                selectedAdapter.notifyDataSetChanged()
                availableAdapter.notifyDataSetChanged()
            }
            return
        }

        ensureBackgroundThread {
            val displayName = resolveUriDisplayName(uri)
            val durationSec = AudioMixEngine.probeDurationSec(this, uriStr).roundToInt()
            val item = MergeAudioItem(
                id = uriStr,
                title = displayName,
                pathOrUri = uriStr,
                folderLabel = getString(R.string.pick_from_device_audio),
                durationSec = durationSec
            )
            runOnUiThread {
                availableItems.add(0, item)
                selectedItems.add(item)
                refreshSequenceHeader()
                selectedAdapter.notifyDataSetChanged()
                availableAdapter.notifyDataSetChanged()
            }
        }
    }

    private fun resolveUriDisplayName(uri: Uri): String {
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

    private fun toggleAvailableSelection(item: MergeAudioItem) {
        if (isMerging) return
        val existingIdx = selectedItems.indexOfFirst { it.id == item.id }
        if (existingIdx >= 0) {
            selectedItems.removeAt(existingIdx)
        } else {
            selectedItems.add(item)
        }
        refreshSequenceHeader()
        selectedAdapter.notifyDataSetChanged()
        availableAdapter.notifyDataSetChanged()
    }

    private fun moveSelectedItem(fromIndex: Int, toIndex: Int) {
        if (isMerging) return
        if (fromIndex !in selectedItems.indices || toIndex !in selectedItems.indices || fromIndex == toIndex) return
        Collections.swap(selectedItems, fromIndex, toIndex)
        selectedAdapter.notifyDataSetChanged()
    }

    private fun startSequentialMerge() {
        if (selectedItems.size < 2) {
            toast(R.string.merge_need_two)
            return
        }

        val extStr = if (selectedExtension == EXTENSION_MP3) "mp3" else "m4a"
        val rawName = binding.mergeOutputNameInput.text?.toString()?.trim().orEmpty()
            .replace('/', '_')
            .replace('\\', '_')
            .ifBlank { "Unido_${System.currentTimeMillis()}" }
        val baseTitle = rawName.substringBeforeLast('.').ifBlank { rawName }
        val finalFilename = "$baseTitle.$extStr"

        val orderedPaths = selectedItems.map { it.pathOrUri }

        isMerging = true
        isCancelled = false
        binding.mergeActionBtn.isEnabled = false
        binding.mergeAddDeviceAudioBtn.isEnabled = false
        binding.mergeFormatBtn.isEnabled = false
        binding.mergeFolderBtn.isEnabled = false
        binding.mergeProgress.beVisible()
        binding.mergeProgress.progress = 0
        binding.mergeStatus.beVisible()
        binding.mergeStatus.text = getString(R.string.merge_progress, 1, orderedPaths.size, 0)

        ensureBackgroundThread {
            val cacheOut = File(cacheDir, "merge_${System.currentTimeMillis()}.$extStr")
            val mergeResult = AudioMixEngine.mergeAudiosSequential(
                context = this,
                inputPathsOrUris = orderedPaths,
                outputFile = cacheOut,
                extension = selectedExtension,
                onProgress = { trackIdx, totalTracks, pct ->
                    runOnUiThread {
                        binding.mergeProgress.progress = pct
                        binding.mergeStatus.text = getString(
                            R.string.merge_progress,
                            trackIdx,
                            totalTracks,
                            pct
                        )
                    }
                },
                isCancelled = { isCancelled }
            )

            val savedResult = mergeResult.mapCatching { tempMerged ->
                saveMergedToTargetFolder(tempMerged, finalFilename)
            }
            cacheOut.delete()

            runOnUiThread {
                isMerging = false
                binding.mergeActionBtn.isEnabled = true
                binding.mergeAddDeviceAudioBtn.isEnabled = true
                binding.mergeFormatBtn.isEnabled = true
                binding.mergeFolderBtn.isEnabled = true

                savedResult.onSuccess { savedFilename ->
                    DiagnosticLogger.logEvent(
                        this,
                        "MergeAudios",
                        "Audios unidos (${orderedPaths.size} pistas) -> $savedFilename"
                    )
                    EventBus.getDefault().post(Events.RecordingCompleted())
                    toast(getString(R.string.merge_success, savedFilename))
                    finish()
                }.onFailure { err ->
                    binding.mergeProgress.beGone()
                    val msg = err.localizedMessage ?: err.javaClass.simpleName
                    if (!isCancelled) {
                        DiagnosticLogger.logError(
                            this,
                            "MergeAudios",
                            "Error uniendo ${orderedPaths.size} pistas",
                            err
                        )
                        binding.mergeStatus.text = getString(R.string.merge_failed, msg)
                        toast(getString(R.string.merge_failed, msg))
                    }
                }
            }
        }
    }

    private fun saveMergedToTargetFolder(tempFile: File, desiredFilename: String): String {
        val destDirPath = RecordingFolderHelper.getFolderFullPath(this, selectedTargetFolderRel)
        if (shouldUseDirectFileAccess(destDirPath) || !isRPlus()) {
            val destDir = File(destDirPath).apply { mkdirs() }
            val uniqueName = resolveUniqueName(destDir, desiredFilename)
            val destFile = File(destDir, uniqueName)
            tempFile.copyTo(destFile, overwrite = true)
            MediaScannerConnection.scanFile(
                this,
                arrayOf(destFile.absolutePath),
                arrayOf(destFile.absolutePath.getMimeType()),
                null
            )
            return uniqueName
        } else {
            val targetPath = File(destDirPath, desiredFilename).absolutePath
            val docUri = createDocumentFile(targetPath)
                ?: throw IllegalStateException("No se pudo crear el archivo en la carpeta seleccionada")
            val out = contentResolver.openOutputStream(docUri, "wt")
                ?: contentResolver.openOutputStream(docUri, "w")
                ?: throw IllegalStateException("No se pudo abrir el flujo de salida")
            out.use { stream ->
                tempFile.inputStream().use { input -> input.copyTo(stream) }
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
        val ext = if (dotIdx > 0) originalName.substring(dotIdx) else ""
        for (i in 1..999) {
            val candidate = "${base}_$i$ext"
            if (!existing.contains(candidate)) return candidate
        }
        return "${base}_${System.currentTimeMillis()}$ext"
    }

    private inner class SelectedSequenceAdapter :
        RecyclerView.Adapter<SelectedSequenceAdapter.Holder>() {

        inner class Holder(val itemBinding: ItemMergeSelectedBinding) :
            RecyclerView.ViewHolder(itemBinding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val b = ItemMergeSelectedBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return Holder(b)
        }

        override fun getItemCount(): Int = selectedItems.size

        @SuppressLint("ClickableViewAccessibility")
        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = selectedItems[position]
            val b = holder.itemBinding
            val primary = getProperPrimaryColor()
            val textColor = getProperTextColor()

            b.mergeOrderBadge.text = "${position + 1}"
            b.mergeOrderBadge.setTextColor(primary)
            b.mergeSelectedTitle.text = item.title
            b.mergeSelectedTitle.setTextColor(textColor)
            val durStr = item.durationSec.getFormattedDuration()
            b.mergeSelectedSubtitle.text = "${item.folderLabel} • $durStr"
            b.mergeSelectedSubtitle.setTextColor(textColor)

            b.mergeDragHandle.applyColorFilter(textColor)
            b.mergeMoveUpBtn.applyColorFilter(textColor)
            b.mergeMoveDownBtn.applyColorFilter(textColor)
            b.mergeRemoveBtn.applyColorFilter(textColor)

            b.mergeMoveUpBtn.isEnabled = position > 0
            b.mergeMoveUpBtn.alpha = if (position > 0) 1f else 0.35f
            b.mergeMoveDownBtn.isEnabled = position < selectedItems.lastIndex
            b.mergeMoveDownBtn.alpha = if (position < selectedItems.lastIndex) 1f else 0.35f

            b.mergeDragHandle.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN && !isMerging) {
                    touchHelper.startDrag(holder)
                }
                false
            }

            b.mergeMoveUpBtn.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos > 0) moveSelectedItem(pos, pos - 1)
            }
            b.mergeMoveDownBtn.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos >= 0 && pos < selectedItems.lastIndex) moveSelectedItem(pos, pos + 1)
            }
            b.mergeRemoveBtn.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos in selectedItems.indices && !isMerging) {
                    selectedItems.removeAt(pos)
                    refreshSequenceHeader()
                    notifyDataSetChanged()
                    availableAdapter.notifyDataSetChanged()
                }
            }
        }
    }

    private inner class AvailableAudiosAdapter :
        RecyclerView.Adapter<AvailableAudiosAdapter.Holder>() {

        inner class Holder(val itemBinding: ItemMergeAvailableBinding) :
            RecyclerView.ViewHolder(itemBinding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val b = ItemMergeAvailableBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return Holder(b)
        }

        override fun getItemCount(): Int = availableItems.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = availableItems[position]
            val b = holder.itemBinding
            val textColor = getProperTextColor()
            val isChecked = selectedItems.any { it.id == item.id }

            b.mergeAvailableCheckbox.isChecked = isChecked
            b.mergeAvailableTitle.text = item.title
            b.mergeAvailableTitle.setTextColor(textColor)
            b.mergeAvailableSubtitle.text = item.folderLabel
            b.mergeAvailableSubtitle.setTextColor(textColor)
            b.mergeAvailableDuration.text = item.durationSec.getFormattedDuration()
            b.mergeAvailableDuration.setTextColor(textColor)

            b.mergeAvailableRow.setOnClickListener {
                toggleAvailableSelection(item)
            }
        }
    }
}
