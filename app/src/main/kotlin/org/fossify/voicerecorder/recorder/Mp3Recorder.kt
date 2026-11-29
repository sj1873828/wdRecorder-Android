package org.fossify.voicerecorder.recorder

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.os.ParcelFileDescriptor
import com.naman14.androidlame.AndroidLame
import com.naman14.androidlame.LameBuilder
import org.fossify.commons.extensions.showErrorToast
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.voicerecorder.extensions.config
import org.fossify.voicerecorder.helpers.DiagnosticLogger
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

class Mp3Recorder(
    val context: Context,
    preferredDevice: AudioDeviceInfo? = null,
    audioSourceOverride: Int? = null
) : Recorder {
    private var mp3buffer: ByteArray = ByteArray(0)
    private var isPaused = AtomicBoolean(false)
    private var isStopped = AtomicBoolean(false)
    private var amplitude = AtomicInteger(0)
    private var outputPath: String? = null
    private var androidLame: AndroidLame? = null
    private var fileDescriptor: ParcelFileDescriptor? = null
    private var outputStream: FileOutputStream? = null
    private var encodingDoneLatch: CountDownLatch? = null
    private val minBufferSize = AudioRecord.getMinBufferSize(
        context.config.samplingRate,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT
    )

    @SuppressLint("MissingPermission")
    private val audioRecord = AudioRecord(
        audioSourceOverride ?: context.config.microphoneMode,
        context.config.samplingRate,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
        minBufferSize * 2
    ).apply {
        if (preferredDevice != null) {
            try {
                this.preferredDevice = preferredDevice
            } catch (e: Exception) {
                DiagnosticLogger.logError(
                    context,
                    "Mp3Recorder",
                    "No se pudo fijar el micrófono preferido en AudioRecord",
                    e
                )
            }
        }
    }

    override fun setOutputFile(path: String) {
        outputPath = path
    }

    override fun prepare() {}

    override fun start() {
        val rawData = ShortArray(minBufferSize)
        mp3buffer = ByteArray((7200 + rawData.size * 2 * 1.25).toInt())

        outputStream = try {
            if (fileDescriptor != null) {
                FileOutputStream(fileDescriptor!!.fileDescriptor)
            } else {
                FileOutputStream(File(outputPath!!))
            }
        } catch (e: FileNotFoundException) {
            e.printStackTrace()
            return
        }

        androidLame = LameBuilder()
            .setInSampleRate(context.config.samplingRate)
            .setOutBitrate(context.config.bitrate / 1000)
            .setOutSampleRate(context.config.samplingRate)
            .setOutChannels(1)
            .build()

        val latch = CountDownLatch(1)
        encodingDoneLatch = latch

        ensureBackgroundThread {
            try {
                try {
                    audioRecord.startRecording()
                } catch (e: Exception) {
                    context.showErrorToast(e)
                    return@ensureBackgroundThread
                }

                while (!isStopped.get()) {
                    if (!isPaused.get()) {
                        val count = audioRecord.read(rawData, 0, minBufferSize)
                        if (count > 0) {
                            val encoded = androidLame!!.encode(rawData, rawData, count, mp3buffer)
                            if (encoded > 0) {
                                try {
                                    updateAmplitude(rawData)
                                    outputStream!!.write(mp3buffer, 0, encoded)
                                } catch (e: IOException) {
                                    e.printStackTrace()
                                }
                            }
                        }
                    }
                }
            } finally {
                latch.countDown()
            }
        }
    }

    override fun stop() {
        isPaused.set(true)
        isStopped.set(true)
        try {
            audioRecord.stop()
        } catch (_: Exception) {
        }
        try {
            encodingDoneLatch?.await(500, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
        }
    }

    override fun pause() {
        isPaused.set(true)
    }

    override fun resume() {
        isPaused.set(false)
    }

    override fun release() {
        try {
            val flushed = androidLame?.flush(mp3buffer) ?: 0
            if (flushed > 0) {
                outputStream?.write(mp3buffer, 0, flushed)
            }
            outputStream?.flush()
            outputStream?.close()
        } catch (_: Exception) {
        }
        try {
            fileDescriptor?.close()
        } catch (_: Exception) {
        }
        audioRecord.release()
    }

    override fun getMaxAmplitude(): Int {
        return amplitude.get()
    }

    override fun setOutputFile(parcelFileDescriptor: ParcelFileDescriptor) {
        this.fileDescriptor = ParcelFileDescriptor.dup(parcelFileDescriptor.fileDescriptor)
    }

    private fun updateAmplitude(data: ShortArray) {
        var sum = 0L
        for (i in 0 until minBufferSize step 2) {
            sum += abs(data[i].toInt())
        }
        amplitude.set((sum / (minBufferSize / 8)).toInt())
    }
}
