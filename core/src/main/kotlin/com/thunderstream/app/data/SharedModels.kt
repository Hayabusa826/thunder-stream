package com.thunderstream.app.data

import kotlinx.serialization.Serializable

@Serializable
enum class LinkType {
    MAGNET,
    TORRENT_FILE,
    HTTP,
    ED2K,
    UNSUPPORTED
}

@Serializable
enum class DownloadStatus {
    QUEUED,
    FETCHING_METADATA,
    SELECTING_FILES,
    DOWNLOADING,
    PAUSED,
    COMPLETED,
    SEEDING,
    ERROR
}

@Serializable
data class TorrentFileEntry(
    val index: Int,
    val name: String,
    val relativePath: String,
    val sizeBytes: Long,
    val downloadedBytes: Long,
    val isVideo: Boolean,
    val isSelected: Boolean = true
) {
    val progress: Float
        get() = if (sizeBytes > 0L) (downloadedBytes.toFloat() / sizeBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

data class DownloadTaskUi(
    val id: String,
    val title: String,
    val originalUri: String,
    val resolvedUri: String,
    val linkType: LinkType,
    val saveDir: String,
    val primaryFilePath: String?,
    val infoHash: String?,
    val totalBytes: Long,
    val downloadedBytes: Long,
    val downloadSpeedBytesPerSec: Long = 0L,
    val uploadSpeedBytesPerSec: Long = 0L,
    val peersCount: Int = 0,
    val status: DownloadStatus,
    val errorMessage: String? = null,
    val files: List<TorrentFileEntry> = emptyList(),
    val createdAt: Long
) {
    val progress: Float
        get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f

    val hasPlayableVideo: Boolean
        get() = files.any { it.isVideo } || VideoFileUtils.isVideoFile(primaryFilePath ?: title)
}

@Serializable
data class AppSettings(
    val openSubtitlesApiKey: String = "",
    val subDlApiKey: String = "",
    val assrtToken: String = "",
    val preferredSubtitleLang: String = "zh", // zh, en, all
    val maxBtConnections: Int = 400,
    val defaultSubtitleFontSizeSp: Int = 20
)

object VideoFileUtils {
    private val VIDEO_EXTENSIONS = setOf(
        "mp4", "mkv", "avi", "rmvb", "rm", "flv", "wmv", "mov",
        "webm", "ts", "m2ts", "mts", "m4v", "3gp", "mpg", "mpeg",
        "vob", "ogv", "divx", "f4v", "asf"
    )

    fun isVideoFile(nameOrPath: String?): Boolean {
        if (nameOrPath.isNullOrBlank()) return false
        val clean = nameOrPath.substringBefore('?').substringBefore('#')
        val ext = clean.substringAfterLast('.', "").lowercase()
        return ext in VIDEO_EXTENSIONS
    }

    fun guessMimeType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "flv", "f4v" -> "video/x-flv"
            "wmv", "asf" -> "video/x-ms-wmv"
            "rmvb", "rm" -> "application/vnd.rn-realmedia-vbr"
            "ts", "m2ts", "mts" -> "video/mp2t"
            "mpg", "mpeg" -> "video/mpeg"
            "3gp" -> "video/3gpp"
            else -> "application/octet-stream"
        }
    }
}
