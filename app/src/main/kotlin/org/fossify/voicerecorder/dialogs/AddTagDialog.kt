package org.fossify.voicerecorder.dialogs

import android.content.res.ColorStateList
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.extensions.getAlertDialogBuilder
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.setupDialogStuff
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.helpers.RecordingFolderHelper
import org.fossify.voicerecorder.helpers.RecordingMemoryHelper
import org.fossify.voicerecorder.models.Recording
import org.fossify.voicerecorder.models.RecordingFolder

class AddTagDialog(
    private val activity: BaseSimpleActivity,
    private val recording: Recording,
    private val onTagsApplied: () -> Unit
) {
    private val checkBoxes = LinkedHashMap<String, Pair<MaterialCheckBox, RecordingFolder?>>()
    private lateinit var listContainer: LinearLayout

    init {
        val density = activity.resources.displayMetrics.density
        val pad = (16 * density).toInt()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (8 * density).toInt(), pad, (4 * density).toInt())
        }

        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                height = (260 * density).toInt()
            }
        }
        listContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(listContainer)
        root.addView(scroll)

        val addFolderBtn = MaterialButton(
            activity,
            null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle
        ).apply {
            text = activity.getString(R.string.memory_new_tag_folder)
            setIconResource(R.drawable.ic_add_vector)
            setOnClickListener {
                CreateFolderDialog(activity) { createdName ->
                    loadFoldersAndMemory(preSelectFolderName = createdName)
                }
            }
        }
        root.addView(
            addFolderBtn,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (8 * density).toInt()
            }
        )

        loadFoldersAndMemory(preSelectFolderName = null)

        activity.getAlertDialogBuilder()
            .setPositiveButton(org.fossify.commons.R.string.ok, null)
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .apply {
                activity.setupDialogStuff(
                    view = root,
                    dialog = this,
                    titleId = R.string.memory_add_tag
                ) { dialog ->
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        applySelectedTags(dialog)
                    }
                }
            }
    }

    private fun loadFoldersAndMemory(preSelectFolderName: String?) {
        ensureBackgroundThread {
            val allFolders = RecordingFolderHelper.listAllFoldersFlat(activity)
            val currentFolderRel = RecordingFolderHelper.getRelativeFolderForRecording(activity, recording.path)
            val currentFolderName = currentFolderRel.substringAfterLast('/').takeIf { currentFolderRel.isNotBlank() }
            val existingMemory = RecordingMemoryHelper.loadMemory(activity, recording)

            val selectedNames = LinkedHashSet<String>()
            existingMemory.tags.forEach { selectedNames.add(it) }
            if (!currentFolderName.isNullOrBlank()) selectedNames.add(currentFolderName)
            if (!preSelectFolderName.isNullOrBlank()) selectedNames.add(preSelectFolderName)

            val folderByName = LinkedHashMap<String, RecordingFolder>()
            allFolders.forEach { folder ->
                folderByName.putIfAbsent(folder.name, folder)
            }

            val allTagNames = LinkedHashSet<String>()
            allFolders.forEach { allTagNames.add(it.name) }
            existingMemory.tags.forEach { allTagNames.add(it) }

            activity.runOnUiThread {
                populateCheckboxes(allTagNames.toList(), folderByName, selectedNames)
            }
        }
    }

    private fun populateCheckboxes(
        tagNames: List<String>,
        folderByName: Map<String, RecordingFolder>,
        selectedNames: Set<String>
    ) {
        val density = activity.resources.displayMetrics.density
        val textColor = activity.getProperTextColor()
        val primaryColor = activity.getProperPrimaryColor()

        listContainer.removeAllViews()
        checkBoxes.clear()

        if (tagNames.isEmpty()) {
            listContainer.addView(
                TextView(activity).apply {
                    text = activity.getString(R.string.browser_folder_empty)
                    setTextColor(textColor)
                    alpha = 0.7f
                    setPadding(0, (12 * density).toInt(), 0, (12 * density).toInt())
                }
            )
            return
        }

        for (tagName in tagNames) {
            val cb = MaterialCheckBox(activity).apply {
                text = tagName
                isChecked = selectedNames.contains(tagName)
                setTextColor(textColor)
                textSize = 15f
                minimumHeight = (48 * density).toInt()
                gravity = Gravity.CENTER_VERTICAL
                buttonTintList = ColorStateList.valueOf(primaryColor)
            }
            checkBoxes[tagName] = Pair(cb, folderByName[tagName])
            listContainer.addView(cb)
        }
    }

    private fun applySelectedTags(dialog: AlertDialog) {
        val checkedTags = ArrayList<String>()
        var targetFolder: RecordingFolder? = null

        val currentFolderRel = RecordingFolderHelper.getRelativeFolderForRecording(activity, recording.path)
        for ((tagName, pair) in checkBoxes) {
            val (cb, folder) = pair
            if (cb.isChecked) {
                checkedTags.add(tagName)
                if (folder != null) {
                    if (folder.relativePath != currentFolderRel && targetFolder == null) {
                        targetFolder = folder
                    }
                }
            }
        }

        ensureBackgroundThread {
            RecordingMemoryHelper.updateTags(activity, recording, checkedTags)
            if (targetFolder != null && targetFolder.relativePath != currentFolderRel) {
                RecordingFolderHelper.moveRecordingsToFolder(
                    activity = activity,
                    recordings = listOf(recording),
                    targetFolderRelative = targetFolder.relativePath
                ) { _, _ ->
                    dialog.dismiss()
                    onTagsApplied()
                }
            } else {
                activity.runOnUiThread {
                    dialog.dismiss()
                    onTagsApplied()
                }
            }
        }
    }
}
