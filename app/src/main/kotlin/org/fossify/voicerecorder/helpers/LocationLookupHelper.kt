package org.fossify.voicerecorder.helpers

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.tan

object LocationLookupHelper {

    data class GpsResult(
        val latitude: Double,
        val longitude: Double,
        val address: String
    )

    private val tileClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .build()
    }

    @SuppressLint("MissingPermission")
    fun fetchCurrentLocationAsync(
        context: Context,
        onComplete: (Result<GpsResult>) -> Unit
    ) {
        val appCtx = context.applicationContext
        val lm = appCtx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        if (lm == null) {
            onComplete(Result.failure(IllegalStateException("LocationManager unavailable")))
            return
        }

        val mainHandler = Handler(Looper.getMainLooper())
        val providers = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
            add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
            add(LocationManager.PASSIVE_PROVIDER)
        }

        var bestLast: Location? = null
        for (p in providers) {
            try {
                if (!lm.isProviderEnabled(p) && p != LocationManager.PASSIVE_PROVIDER) continue
                val loc = lm.getLastKnownLocation(p) ?: continue
                if (bestLast == null || loc.time > bestLast.time) {
                    bestLast = loc
                }
            } catch (_: Exception) {
            }
        }

        val now = System.currentTimeMillis()
        if (bestLast != null && now - bestLast.time <= 3 * 60 * 1000L) {
            Thread {
                val address = reverseGeocode(appCtx, bestLast.latitude, bestLast.longitude)
                mainHandler.post {
                    onComplete(Result.success(GpsResult(bestLast.latitude, bestLast.longitude, address)))
                }
            }.start()
            return
        }

        val activeProvider = providers.firstOrNull { p ->
            p != LocationManager.PASSIVE_PROVIDER && try {
                lm.isProviderEnabled(p)
            } catch (_: Exception) {
                false
            }
        }

        if (activeProvider == null) {
            if (bestLast != null) {
                Thread {
                    val address = reverseGeocode(appCtx, bestLast.latitude, bestLast.longitude)
                    mainHandler.post {
                        onComplete(Result.success(GpsResult(bestLast.latitude, bestLast.longitude, address)))
                    }
                }.start()
            } else {
                mainHandler.post {
                    onComplete(Result.failure(IllegalStateException("Location provider disabled")))
                }
            }
            return
        }

        var finished = false
        val timeoutRunnable = Runnable {
            if (finished) return@Runnable
            finished = true
            if (bestLast != null) {
                Thread {
                    val address = reverseGeocode(appCtx, bestLast.latitude, bestLast.longitude)
                    mainHandler.post {
                        onComplete(Result.success(GpsResult(bestLast.latitude, bestLast.longitude, address)))
                    }
                }.start()
            } else {
                onComplete(Result.failure(IllegalStateException("GPS timeout")))
            }
        }
        mainHandler.postDelayed(timeoutRunnable, 8500L)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val cancelSignal = CancellationSignal()
            try {
                lm.getCurrentLocation(
                    activeProvider,
                    cancelSignal,
                    ContextCompat.getMainExecutor(appCtx)
                ) { location ->
                    if (finished) return@getCurrentLocation
                    finished = true
                    mainHandler.removeCallbacks(timeoutRunnable)
                    val chosen = location ?: bestLast
                    if (chosen == null) {
                        onComplete(Result.failure(IllegalStateException("No GPS fix")))
                    } else {
                        Thread {
                            val address = reverseGeocode(appCtx, chosen.latitude, chosen.longitude)
                            mainHandler.post {
                                onComplete(Result.success(GpsResult(chosen.latitude, chosen.longitude, address)))
                            }
                        }.start()
                    }
                }
            } catch (e: Exception) {
                if (!finished) {
                    finished = true
                    mainHandler.removeCallbacks(timeoutRunnable)
                    onComplete(Result.failure(e))
                }
            }
        } else {
            @Suppress("DEPRECATION")
            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    if (finished) return
                    finished = true
                    mainHandler.removeCallbacks(timeoutRunnable)
                    try {
                        lm.removeUpdates(this)
                    } catch (_: Exception) {
                    }
                    Thread {
                        val address = reverseGeocode(appCtx, location.latitude, location.longitude)
                        mainHandler.post {
                            onComplete(Result.success(GpsResult(location.latitude, location.longitude, address)))
                        }
                    }.start()
                }

                @Deprecated("Deprecated in Java")
                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                override fun onProviderEnabled(provider: String) {}
                override fun onProviderDisabled(provider: String) {}
            }
            try {
                @Suppress("DEPRECATION")
                lm.requestSingleUpdate(activeProvider, listener, Looper.getMainLooper())
            } catch (e: Exception) {
                if (!finished) {
                    finished = true
                    mainHandler.removeCallbacks(timeoutRunnable)
                    onComplete(Result.failure(e))
                }
            }
        }
    }

    fun reverseGeocode(context: Context, lat: Double, lon: Double): String {
        val fallback = String.format(Locale.US, "%.4f, %.4f", lat, lon)
        if (!Geocoder.isPresent()) return fallback
        return try {
            val geocoder = Geocoder(context, Locale.getDefault())
            val addresses: List<Address>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                var result: List<Address>? = null
                val latch = CountDownLatch(1)
                geocoder.getFromLocation(lat, lon, 1) { list ->
                    result = list
                    latch.countDown()
                }
                latch.await(3, TimeUnit.SECONDS)
                result
            } else {
                @Suppress("DEPRECATION")
                geocoder.getFromLocation(lat, lon, 1)
            }
            val addr = addresses?.firstOrNull() ?: return fallback
            val parts = listOfNotNull(
                addr.thoroughfare ?: addr.featureName?.takeIf { !it.matches(Regex("^\\d+$")) },
                addr.subLocality,
                addr.locality ?: addr.subAdminArea,
                addr.countryName
            ).map { it.trim() }.filter { it.isNotBlank() }.distinct()
            if (parts.isEmpty()) fallback else parts.take(3).joinToString(", ")
        } catch (_: Exception) {
            fallback
        }
    }

    data class MapTileInfo(
        val bitmap: Bitmap?,
        val fracX: Float,
        val fracY: Float
    )

    fun loadOsmCenterTileBitmap(context: Context, lat: Double, lon: Double, zoom: Int = 15): MapTileInfo {
        val latRad = lat * PI / 180.0
        val n = (1 shl zoom).toDouble()
        val xExact = (lon + 180.0) / 360.0 * n
        val yExact = (1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0 * n
        val tileX = floor(xExact).toInt()
        val tileY = floor(yExact).toInt()
        val fracX = (xExact - tileX).toFloat().coerceIn(0.05f, 0.95f)
        val fracY = (yExact - tileY).toFloat().coerceIn(0.05f, 0.95f)

        val cacheDir = File(context.cacheDir, "map_tiles").apply { mkdirs() }
        val cacheFile = File(cacheDir, "osm_${zoom}_${tileX}_${tileY}.png")
        if (cacheFile.exists() && cacheFile.length() > 0L) {
            BitmapFactory.decodeFile(cacheFile.absolutePath)?.let {
                return MapTileInfo(it, fracX, fracY)
            }
        }

        return try {
            val req = Request.Builder()
                .url("https://tile.openstreetmap.org/$zoom/$tileX/$tileY.png")
                .header("User-Agent", "wdRecorder/1.0 (Android voice recorder)")
                .build()
            tileClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return MapTileInfo(null, fracX, fracY)
                val bytes = resp.body?.bytes() ?: return MapTileInfo(null, fracX, fracY)
                FileOutputStream(cacheFile).use { it.write(bytes) }
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                MapTileInfo(bmp, fracX, fracY)
            }
        } catch (_: Exception) {
            MapTileInfo(null, fracX, fracY)
        }
    }
}
