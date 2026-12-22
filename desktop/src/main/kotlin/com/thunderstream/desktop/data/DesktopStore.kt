package com.thunderstream.desktop.data

import com.thunderstream.app.data.AppSettings
import com.thunderstream.app.data.DownloadStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class DesktopTaskRecord(
    val id: String,
    val title: String,
    val originalUri: String,
    val resolvedUri: String,
    val linkType: String,
    val saveDir: String,
    val primaryFilePath: String? = null,
    val infoHash: String? = null,
    val totalBytes: Long = 0L,
    val downloadedBytes: Long = 0L,
    val status: String = DownloadStatus.QUEUED.name,
    val errorMessage: String? = null,
    val createdAt: Long = System.currentTimeMillis()
)

@Serializable
data class DesktopAppConfig(
    val openSubtitlesApiKey: String = "",
    val subDlApiKey: String = "",
    val assrtToken: String = "",
    val preferredSubtitleLang: String = "zh",
    val maxBtConnections: Int = 400,
    val defaultSubtitleFontSizeSp: Int = 24,
    val downloadRootDir: String = defaultDownloadsDirectory().absolutePath,
    val lastVolumePercent: Int = 100
) {
    fun toSharedAppSettings(): AppSettings = AppSettings(
        openSubtitlesApiKey = openSubtitlesApiKey,
        subDlApiKey = subDlApiKey,
        assrtToken = assrtToken,
        preferredSubtitleLang = preferredSubtitleLang,
        maxBtConnections = maxBtConnections,
        defaultSubtitleFontSizeSp = defaultSubtitleFontSizeSp
    )
}

@Serializable
data class SavedSubtitlePref(
    val mediaKey: String,
    val subtitleName: String = "",
    val cachedSrtPath: String = "",
    val offsetMs: Long = 0L,
    val speed: Float = 1.0f,
    val anchorVideoMs: Long = 0L,
    val fontSizeSp: Int = 24,
    val visible: Boolean = true,
    val mode: String = "EXTERNAL", // "EXTERNAL", "EMBEDDED", "NONE"
    val embeddedTrackId: Int = -1,
    val updatedAt: Long = System.currentTimeMillis()
)

fun defaultAppDataDir(): File {
    val appData = System.getenv("APPDATA")?.takeIf { it.isNotBlank() }
    val base = if (appData != null) File(appData, "ThunderStream") else File(System.getProperty("user.home"), ".thunderstream")
    return base.apply { mkdirs() }
}

fun defaultDownloadsDirectory(): File {
    val home = System.getProperty("user.home") ?: "."
    return File(File(home, "Downloads"), "ThunderStream").apply { mkdirs() }
}

class DesktopStore(private val dataDir: File = defaultAppDataDir()) {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    private val tasksFile = File(dataDir, "tasks.json")
    private val settingsFile = File(dataDir, "settings.json")
    private val subtitlesIndexFile = File(dataDir, "subtitles.json")
    val subtitlesCacheDir: File = File(dataDir, "subtitles").apply { mkdirs() }
    private val taskLock = Any()
    private val settingsLock = Any()
    private val subtitleLock = Any()

    private val _config = MutableStateFlow(loadConfigFromDisk())
    val configFlow: StateFlow<DesktopAppConfig> = _config.asStateFlow()

    val currentConfig: DesktopAppConfig
        get() = _config.value

    private var cachedTasks: MutableList<DesktopTaskRecord> = loadTasksFromDisk().toMutableList()
    private var cachedSubtitles: MutableMap<String, SavedSubtitlePref> = loadSubtitlesFromDisk().toMutableMap()

    fun getSavedSubtitle(mediaKey: String): SavedSubtitlePref? = synchronized(subtitleLock) {
        cachedSubtitles[mediaKey]
    }

    fun saveSubtitlePref(pref: SavedSubtitlePref) {
        synchronized(subtitleLock) {
            cachedSubtitles[pref.mediaKey] = pref
            atomicWrite(subtitlesIndexFile, json.encodeToString(cachedSubtitles))
        }
    }

    private fun loadSubtitlesFromDisk(): Map<String, SavedSubtitlePref> {
        if (!subtitlesIndexFile.exists()) return emptyMap()
        return runCatching {
            json.decodeFromString<Map<String, SavedSubtitlePref>>(subtitlesIndexFile.readText(Charsets.UTF_8))
        }.getOrDefault(emptyMap())
    }

    fun getAllTasks(): List<DesktopTaskRecord> = synchronized(taskLock) {
        cachedTasks.sortedByDescending { it.createdAt }
    }

    fun getTaskById(id: String): DesktopTaskRecord? = synchronized(taskLock) {
        cachedTasks.firstOrNull { it.id == id }
    }

    fun upsertTask(record: DesktopTaskRecord) {
        synchronized(taskLock) {
            val idx = cachedTasks.indexOfFirst { it.id == record.id }
            if (idx >= 0) cachedTasks[idx] = record else cachedTasks.add(0, record)
            saveTasksLocked()
        }
    }

    fun updateTaskProgress(
        id: String,
        status: String,
        downloadedBytes: Long,
        totalBytes: Long,
        title: String,
        primaryFilePath: String?,
        infoHash: String?,
        errorMessage: String?
    ) {
        synchronized(taskLock) {
            val idx = cachedTasks.indexOfFirst { it.id == id }
            if (idx < 0) return
            val old = cachedTasks[idx]
            val updated = old.copy(
                status = status,
                downloadedBytes = downloadedBytes,
                totalBytes = totalBytes,
                title = title,
                primaryFilePath = primaryFilePath ?: old.primaryFilePath,
                infoHash = infoHash ?: old.infoHash,
                errorMessage = errorMessage
            )
            if (updated != old) {
                cachedTasks[idx] = updated
                saveTasksLocked()
            }
        }
    }

    fun deleteTaskById(id: String) {
        synchronized(taskLock) {
            val removed = cachedTasks.removeAll { it.id == id }
            if (removed) saveTasksLocked()
        }
    }

    fun updateConfig(transform: (DesktopAppConfig) -> DesktopAppConfig) {
        synchronized(settingsLock) {
            val updated = transform(_config.value).let { cfg ->
                val dir = cfg.downloadRootDir.trim().ifBlank { defaultDownloadsDirectory().absolutePath }
                File(dir).mkdirs()
                cfg.copy(
                    openSubtitlesApiKey = cfg.openSubtitlesApiKey.trim(),
                    subDlApiKey = cfg.subDlApiKey.trim(),
                    assrtToken = cfg.assrtToken.trim(),
                    maxBtConnections = cfg.maxBtConnections.coerceIn(100, 800),
                    defaultSubtitleFontSizeSp = cfg.defaultSubtitleFontSizeSp.coerceIn(14, 48),
                    downloadRootDir = dir,
                    lastVolumePercent = cfg.lastVolumePercent.coerceIn(0, 150)
                )
            }
            _config.value = updated
            atomicWrite(settingsFile, json.encodeToString(updated))
        }
    }

    private fun loadTasksFromDisk(): List<DesktopTaskRecord> {
        if (!tasksFile.exists()) return emptyList()
        return runCatching {
            json.decodeFromString<List<DesktopTaskRecord>>(tasksFile.readText(Charsets.UTF_8))
        }.getOrDefault(emptyList())
    }

    private fun saveTasksLocked() {
        atomicWrite(tasksFile, json.encodeToString(cachedTasks))
    }

    private fun loadConfigFromDisk(): DesktopAppConfig {
        if (!settingsFile.exists()) {
            return DesktopAppConfig().also { File(it.downloadRootDir).mkdirs() }
        }
        return runCatching {
            val loaded = json.decodeFromString<DesktopAppConfig>(settingsFile.readText(Charsets.UTF_8))
            val dir = loaded.downloadRootDir.ifBlank { defaultDownloadsDirectory().absolutePath }
            File(dir).mkdirs()
            loaded.copy(downloadRootDir = dir)
        }.getOrElse {
            DesktopAppConfig().also { File(it.downloadRootDir).mkdirs() }
        }
    }

    private fun atomicWrite(target: File, content: String) {
        runCatching {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp")
            tmp.writeText(content, Charsets.UTF_8)
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                target.writeText(content, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }
}
