package org.fossify.voicerecorder.models

data class RecordingFolder(
    val name: String,
    val relativePath: String,
    val fullPath: String,
    val fileCount: Int,
    val timestamp: Long
)
