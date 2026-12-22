package com.thunderstream.app.engine

data class StreamTarget(
    val taskId: String,
    val title: String,
    val mediaUri: String,
    val isLiveStreamProxy: Boolean,
    val fileIndex: Int = 0,
    val localFilePath: String? = null,
    val fileSizeBytes: Long = 0L
)
