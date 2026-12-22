package com.thunderstream.app.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "download_tasks")
data class DownloadTaskEntity(
    @PrimaryKey val id: String,
    val title: String,
    val originalUri: String,
    val resolvedUri: String,
    val linkType: String, // LinkType.name
    val saveDir: String,
    val primaryFilePath: String? = null,
    val infoHash: String? = null,
    val totalBytes: Long = 0L,
    val downloadedBytes: Long = 0L,
    val status: String = DownloadStatus.QUEUED.name,
    val errorMessage: String? = null,
    val createdAt: Long = System.currentTimeMillis()
)
