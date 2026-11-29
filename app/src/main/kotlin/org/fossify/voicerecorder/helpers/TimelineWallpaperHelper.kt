package org.fossify.voicerecorder.helpers

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import org.fossify.voicerecorder.extensions.config
import java.io.File
import java.io.FileOutputStream

object TimelineWallpaperHelper {

    private const val WALLPAPERS_DIR = "timeline_wallpapers"
    private const val MAX_WALLPAPER_DIM = 1920

    fun getWallpapersDir(context: Context): File =
        File(context.filesDir, WALLPAPERS_DIR).apply { mkdirs() }

    fun listWallpapers(context: Context): List<File> {
        val dir = getWallpapersDir(context)
        return dir.listFiles()
            ?.filter { it.isFile && it.length() > 0L }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
    }

    fun importWallpapersFromUris(context: Context, uris: List<Uri>): Int {
        if (uris.isEmpty()) return 0
        val dir = getWallpapersDir(context)
        var imported = 0
        var lastSavedName: String? = null

        for ((idx, uri) in uris.withIndex()) {
            try {
                val bmp = decodeScaledBitmap(context, uri, MAX_WALLPAPER_DIM)
                if (bmp == null) {
                    DiagnosticLogger.logEvent(
                        context,
                        "TimelineWallpaper",
                        "No se pudo decodificar imagen desde URI: $uri"
                    )
                    continue
                }
                val filename = "wp_${System.currentTimeMillis()}_$idx.jpg"
                val dest = File(dir, filename)
                FileOutputStream(dest).use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 88, out)
                    out.flush()
                }
                bmp.recycle()
                lastSavedName = filename
                imported++
            } catch (e: Exception) {
                DiagnosticLogger.logError(context, "TimelineWallpaper", "Error importando fondo de pantalla", e)
            }
        }

        if (imported > 0) {
            val all = listWallpapers(context)
            val cfg = context.config
            if (imported > 1 && all.size > 1) {
                cfg.timelineWallpaperSelection = TIMELINE_WALLPAPER_CYCLE
            } else if (lastSavedName != null && cfg.timelineWallpaperSelection != TIMELINE_WALLPAPER_CYCLE) {
                cfg.timelineWallpaperSelection = lastSavedName
            }
        }
        return imported
    }

    fun deleteWallpaper(context: Context, filename: String) {
        File(getWallpapersDir(context), filename).delete()
        val cfg = context.config
        val remaining = listWallpapers(context)
        if (remaining.isEmpty()) {
            cfg.timelineWallpaperSelection = ""
        } else if (cfg.timelineWallpaperSelection == filename) {
            cfg.timelineWallpaperSelection = remaining.first().name
        }
    }

    fun clearAllWallpapers(context: Context) {
        getWallpapersDir(context).listFiles()?.forEach { it.delete() }
        context.config.timelineWallpaperSelection = ""
        context.config.timelineWallpaperCycleIndex = 0
    }

    fun resolveWallpaperForDisplay(context: Context, advanceCycle: Boolean): File? {
        val all = listWallpapers(context)
        if (all.isEmpty()) return null
        val sel = context.config.timelineWallpaperSelection
        if (sel.isBlank()) return null
        if (sel == TIMELINE_WALLPAPER_CYCLE) {
            var idx = context.config.timelineWallpaperCycleIndex
            if (idx !in all.indices) idx = 0
            val chosen = all[idx]
            if (advanceCycle && all.size > 1) {
                context.config.timelineWallpaperCycleIndex = (idx + 1) % all.size
            }
            return chosen
        }
        return all.firstOrNull { it.name == sel } ?: all.firstOrNull()
    }

    fun loadWallpaperBitmap(file: File, maxDim: Int = 1440): Bitmap? {
        if (!file.exists() || file.length() == 0L) return null
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, opts)
            var sample = 1
            while ((opts.outWidth / sample) > maxDim || (opts.outHeight / sample) > maxDim) {
                sample *= 2
            }
            opts.inSampleSize = sample.coerceAtLeast(1)
            opts.inJustDecodeBounds = false
            BitmapFactory.decodeFile(file.absolutePath, opts)
        } catch (_: Exception) {
            null
        }
    }

    private fun decodeScaledBitmap(context: Context, uri: Uri, maxDim: Int): Bitmap? {
        val tempFile = File(context.cacheDir, "wp_import_${System.nanoTime()}.tmp")
        try {
            val copied = context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tempFile).use { out ->
                    val bytes = input.copyTo(out)
                    out.flush()
                    bytes > 0L
                }
            } ?: false
            if (!copied || !tempFile.exists() || tempFile.length() == 0L) return null

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    val source = ImageDecoder.createSource(tempFile)
                    return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        val w = info.size.width
                        val h = info.size.height
                        if (w > maxDim || h > maxDim) {
                            val ratio = minOf(maxDim.toFloat() / w, maxDim.toFloat() / h)
                            decoder.setTargetSize(
                                (w * ratio).toInt().coerceAtLeast(1),
                                (h * ratio).toInt().coerceAtLeast(1)
                            )
                        }
                    }
                } catch (_: Exception) {
                }
            }

            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(tempFile.absolutePath, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return null

            var sample = 1
            while ((opts.outWidth / sample) > maxDim || (opts.outHeight / sample) > maxDim) {
                sample *= 2
            }
            opts.inSampleSize = sample.coerceAtLeast(1)
            opts.inJustDecodeBounds = false
            return BitmapFactory.decodeFile(tempFile.absolutePath, opts)
        } finally {
            tempFile.delete()
        }
    }
}
