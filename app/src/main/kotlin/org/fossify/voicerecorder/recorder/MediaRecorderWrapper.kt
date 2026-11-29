package org.fossify.voicerecorder.recorder

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.MediaRecorder
import android.os.Build
import android.os.ParcelFileDescriptor
import org.fossify.voicerecorder.extensions.config
import org.fossify.voicerecorder.helpers.DiagnosticLogger

class MediaRecorderWrapper(
    val context: Context,
    samplingRateOverride: Int? = null,
    preferredDevice: AudioDeviceInfo? = null,
    audioSourceOverride: Int? = null
) : Recorder {

    @Suppress("DEPRECATION")
    private var recorder = MediaRecorder().apply {
        setAudioSource(audioSourceOverride ?: context.config.microphoneMode)
        setOutputFormat(context.config.getOutputFormat())
        setAudioEncoder(context.config.getAudioEncoder())
        setAudioEncodingBitRate(context.config.bitrate)
        setAudioSamplingRate(samplingRateOverride ?: context.config.samplingRate)
    }

    init {
        if (preferredDevice != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                recorder.preferredDevice = preferredDevice
            } catch (e: Exception) {
                DiagnosticLogger.logError(
                    context,
                    "MediaRecorderWrapper",
                    "No se pudo fijar el micrófono preferido en MediaRecorder",
                    e
                )
            }
        }
    }

    override fun setOutputFile(path: String) {
        recorder.setOutputFile(path)
    }

    override fun setOutputFile(parcelFileDescriptor: ParcelFileDescriptor) {
        val pFD = ParcelFileDescriptor.dup(parcelFileDescriptor.fileDescriptor)
        recorder.setOutputFile(pFD.fileDescriptor)
    }

    override fun prepare() {
        recorder.prepare()
    }

    override fun start() {
        recorder.start()
    }

    override fun stop() {
        recorder.stop()
    }

    @SuppressLint("NewApi")
    override fun pause() {
        recorder.pause()
    }

    @SuppressLint("NewApi")
    override fun resume() {
        recorder.resume()
    }

    override fun release() {
        recorder.release()
    }

    override fun getMaxAmplitude(): Int {
        return recorder.maxAmplitude
    }
}
