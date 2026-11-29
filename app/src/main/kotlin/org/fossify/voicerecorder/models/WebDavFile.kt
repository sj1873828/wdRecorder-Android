package org.fossify.voicerecorder.models

data class WebDavFile(
    val id: Int,
    val title: String,
    val url: String,
    val lastModified: Long,
    val size: Long,
    val contentType: String,
    val isDirectory: Boolean = false,
    val folderTag: String? = null
)
