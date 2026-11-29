package org.fossify.voicerecorder.models

import android.net.Uri

class Events {
    class RecordingDuration internal constructor(val duration: Int, val elapsedMs: Long = duration * 1000L)
    class RecordingStatus internal constructor(val status: Int)
    class RecordingAmplitude internal constructor(
        val amplitude: Int,
        val elapsedMs: Long = -1L,
        val smoothedSample: Float = -1f
    )
    class RecordingCompleted internal constructor()
    class RecordingTrashUpdated internal constructor()
    class RecordingSaved internal constructor(val uri: Uri?)
    class WebDavConfigChanged internal constructor()
    class CloudRecordingsUpdated internal constructor()
    class ContinueRecordingRequested internal constructor(val recording: Recording)
    class RecordingPausedPreview internal constructor(
        val previewPath: String?,
        val durationSeconds: Int,
        val totalDurationMs: Long = durationSeconds * 1000L
    )
    class RecordingTimelineState internal constructor(
        val status: Int,
        val totalDurationMs: Long,
        val amplitudes: List<Float>,
        val pauseMarksMs: List<Long>,
        val bookmarksMs: List<Long>,
        val previewPath: String?
    )
    class RecordingSilencePausedState internal constructor(val isSilentPaused: Boolean)
    class TranscriptionUpdated internal constructor(val recordingPath: String)
    class RecordingMemoryUpdated internal constructor(val recordingPath: String)
    class PlayerViewModeChanged internal constructor()
}
