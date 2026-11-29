package org.fossify.voicerecorder.dialogs

import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.graphics.ColorUtils
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.extensions.getAlertDialogBuilder
import org.fossify.commons.extensions.getProperBackgroundColor
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.setupDialogStuff
import org.fossify.commons.extensions.toast
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.extensions.config
import org.fossify.voicerecorder.helpers.TIMELINE_WALLPAPER_CYCLE
import org.fossify.voicerecorder.helpers.TimelineWallpaperHelper
import java.io.File

class TimelineWallpaperDialog(
    private val activity: BaseSimpleActivity,
    private val onPickImagesRequested: (preferDocumentsPicker: Boolean, onImported: () -> Unit) -> Unit,
    private val onChanged: () -> Unit
) {
    private var alertDialog: AlertDialog? = null
    private lateinit var countText: TextView
    private lateinit var cycleSwitch: MaterialSwitch
    private lateinit var galleryContainer: LinearLayout
    private lateinit var emptyText: TextView

    init {
        val density = activity.resources.displayMetrics.density
        val pad = (18 * density).toInt()
        val textColor = activity.getProperTextColor()
        val primaryColor = activity.getProperPrimaryColor()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (10 * density).toInt(), pad, (8 * density).toInt())
        }

        countText = TextView(activity).apply {
            setTextColor(ColorUtils.setAlphaComponent(textColor, 195))
            textSize = 13f
        }
        root.addView(countText)

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (12 * density).toInt(), 0, (8 * density).toInt())
        }

        val galleryBtn = MaterialButton(activity).apply {
            text = activity.getString(R.string.timeline_wallpaper_import_gallery)
            setIconResource(R.drawable.ic_photo_vector)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (6 * density).toInt()
            }
            setOnClickListener {
                onPickImagesRequested(false) {
                    refresh()
                    onChanged()
                }
            }
        }
        val filesBtn = MaterialButton(
            activity,
            null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle
        ).apply {
            text = activity.getString(R.string.timeline_wallpaper_import_files)
            setIconResource(R.drawable.ic_folder_vector)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                onPickImagesRequested(true) {
                    refresh()
                    onChanged()
                }
            }
        }
        btnRow.addView(galleryBtn)
        btnRow.addView(filesBtn)
        root.addView(btnRow)

        val cycleRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = (48 * density).toInt()
            setPadding(0, (4 * density).toInt(), 0, (8 * density).toInt())
        }
        val cycleLabel = TextView(activity).apply {
            text = activity.getString(R.string.timeline_wallpaper_cycle_option)
            setTextColor(textColor)
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        cycleSwitch = MaterialSwitch(activity).apply {
            setOnCheckedChangeListener { _, isChecked ->
                val files = TimelineWallpaperHelper.listWallpapers(activity)
                if (isChecked) {
                    if (files.isEmpty()) {
                        this.isChecked = false
                        activity.toast(R.string.timeline_wallpaper_none)
                        return@setOnCheckedChangeListener
                    }
                    activity.config.timelineWallpaperSelection = TIMELINE_WALLPAPER_CYCLE
                } else {
                    if (activity.config.timelineWallpaperSelection == TIMELINE_WALLPAPER_CYCLE) {
                        activity.config.timelineWallpaperSelection = files.firstOrNull()?.name.orEmpty()
                    }
                }
                refreshThumbnails()
                onChanged()
            }
        }
        cycleRow.setOnClickListener { cycleSwitch.toggle() }
        cycleRow.addView(cycleLabel)
        cycleRow.addView(cycleSwitch)
        root.addView(cycleRow)

        emptyText = TextView(activity).apply {
            text = activity.getString(R.string.timeline_wallpaper_none)
            setTextColor(ColorUtils.setAlphaComponent(textColor, 160))
            textSize = 13f
            setPadding(0, (8 * density).toInt(), 0, (12 * density).toInt())
        }
        root.addView(emptyText)

        val scroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
        }
        galleryContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (4 * density).toInt(), 0, (8 * density).toInt())
        }
        scroll.addView(galleryContainer)
        root.addView(scroll)

        refresh()

        activity.getAlertDialogBuilder()
            .setPositiveButton(org.fossify.commons.R.string.ok, null)
            .setNeutralButton(R.string.timeline_wallpaper_clear_all) { _, _ ->
                TimelineWallpaperHelper.clearAllWallpapers(activity)
                onChanged()
            }
            .apply {
                activity.setupDialogStuff(
                    view = root,
                    dialog = this,
                    titleId = R.string.timeline_wallpaper_title
                ) { dialog ->
                    alertDialog = dialog
                }
            }
    }

    fun refresh() {
        val files = TimelineWallpaperHelper.listWallpapers(activity)
        countText.text = activity.getString(R.string.timeline_wallpaper_count, files.size)
        val sel = activity.config.timelineWallpaperSelection
        cycleSwitch.isEnabled = files.size > 1
        cycleSwitch.setOnCheckedChangeListener(null)
        cycleSwitch.isChecked = sel == TIMELINE_WALLPAPER_CYCLE && files.size > 1
        cycleSwitch.setOnCheckedChangeListener { _, isChecked ->
            val currentFiles = TimelineWallpaperHelper.listWallpapers(activity)
            if (isChecked) {
                activity.config.timelineWallpaperSelection = TIMELINE_WALLPAPER_CYCLE
            } else if (activity.config.timelineWallpaperSelection == TIMELINE_WALLPAPER_CYCLE) {
                activity.config.timelineWallpaperSelection = currentFiles.firstOrNull()?.name.orEmpty()
            }
            refreshThumbnails()
            onChanged()
        }
        emptyText.visibility = if (files.isEmpty()) View.VISIBLE else View.GONE
        refreshThumbnails(files)
    }

    private fun refreshThumbnails(preloaded: List<File>? = null) {
        val files = preloaded ?: TimelineWallpaperHelper.listWallpapers(activity)
        val sel = activity.config.timelineWallpaperSelection
        val density = activity.resources.displayMetrics.density
        val thumbW = (88 * density).toInt()
        val thumbH = (132 * density).toInt()
        val gap = (10 * density).toInt()
        val primaryColor = activity.getProperPrimaryColor()
        val bgColor = activity.getProperBackgroundColor()

        galleryContainer.removeAllViews()
        for (file in files) {
            val isSelected = sel == file.name || sel == TIMELINE_WALLPAPER_CYCLE
            val cardFrame = FrameLayout(activity).apply {
                layoutParams = LinearLayout.LayoutParams(thumbW, thumbH).apply {
                    marginEnd = gap
                }
                background = GradientDrawable().apply {
                    cornerRadius = 10f * density
                    setStroke(
                        ((if (isSelected) 3 else 1) * density).toInt(),
                        if (isSelected) primaryColor else ColorUtils.setAlphaComponent(activity.getProperTextColor(), 64)
                    )
                    setColor(ColorUtils.blendARGB(bgColor, activity.getProperTextColor(), 0.06f))
                }
                clipToOutline = true
                setPadding((3 * density).toInt(), (3 * density).toInt(), (3 * density).toInt(), (3 * density).toInt())
            }

            val img = ImageView(activity).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                scaleType = ImageView.ScaleType.CENTER_CROP
                contentDescription = file.name
                setOnClickListener {
                    activity.config.timelineWallpaperSelection = file.name
                    refresh()
                    onChanged()
                }
            }
            cardFrame.addView(img)

            ensureBackgroundThread {
                val bmp = TimelineWallpaperHelper.loadWallpaperBitmap(file, maxDim = 360)
                if (bmp != null) {
                    activity.runOnUiThread {
                        img.setImageBitmap(bmp)
                    }
                }
            }

            val deleteBtn = ImageButton(activity).apply {
                val size = (48 * density).toInt()
                layoutParams = FrameLayout.LayoutParams(size, size, Gravity.TOP or Gravity.END)
                setImageResource(org.fossify.commons.R.drawable.ic_cross_vector)
                setColorFilter(android.graphics.Color.WHITE)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(ColorUtils.setAlphaComponent(android.graphics.Color.BLACK, 150))
                }
                val innerPad = (14 * density).toInt()
                setPadding(innerPad, innerPad, innerPad, innerPad)
                contentDescription = activity.getString(org.fossify.commons.R.string.delete)
                setOnClickListener {
                    TimelineWallpaperHelper.deleteWallpaper(activity, file.name)
                    refresh()
                    onChanged()
                }
            }
            cardFrame.addView(deleteBtn)
            galleryContainer.addView(cardFrame)
        }
    }
}
