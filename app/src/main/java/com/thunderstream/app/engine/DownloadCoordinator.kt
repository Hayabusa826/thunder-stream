package com.thunderstream.app.engine

import android.content.Context
import android.net.Uri
import android.os.Environment
import com.thunderstream.app.data.DownloadStatus
import com.thunderstream.app.data.DownloadTaskDao
import com.thunderstream.app.data.DownloadTaskEntity
import com.thunderstream.app.data.DownloadTaskUi
import com.thunderstream.app.data.LinkType
import com.thunderstream.app.data.SettingsRepository
import com.thunderstream.app.data.TorrentFileEntry
import com.thunderstream.app.data.VideoFileUtils
import com.thunderstream.app.service.DownloadForegroundService
import com.thunderstream.app.streaming.LocalStreamServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.libtorrent4j.TorrentInfo
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

data class StreamTarget(
    val taskId: String,
    val title: String,
    val mediaUri: String,
    val isLiveStreamProxy: Boolean,
    val fileIndex: Int = 0,
    val localFilePath: String? = null,
    val fileSizeBytes: Long = 0L
)

/**
 * Central coordinator that bridges Room persistence, libtorrent4j, OkHttp HTTP downloader,
 * LocalStreamServer (边下边播), and the Foreground Service.
 */
class DownloadCoordinator(
    private val context: Context,
    private val dao: DownloadTaskDao,
    private val settingsRepository: SettingsRepository
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val torrentEngine = TorrentDownloadEngine()
    val httpEngine = HttpDownloadEngine()
    val ed2kEngine = Ed2kDownloadEngine()
    val streamServer = LocalStreamServer(torrentEngine, httpEngine, ed2kEngine)

    private val torrentFetchClient = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val _tasks = MutableStateFlow<List<DownloadTaskUi>>(emptyList())
    val tasks: StateFlow<List<DownloadTaskUi>> = _tasks.asStateFlow()

    private val _pendingFileSelectionTaskId = MutableStateFlow<String?>(null)
    val pendingFileSelectionTaskId: StateFlow<String?> = _pendingFileSelectionTaskId.asStateFlow()

    val rootDownloadDir: File by lazy {
        // Use app-private native filesystem (ext4/f2fs) rather than FUSE-mounted external storage
        // so libtorrent4j native multi-file I/O and mmap streaming remain fast and crash-free on Android 11-16.
        File(context.filesDir, "ThunderStream").apply { mkdirs() }
    }

    init {
        scope.launch {
            val settings = settingsRepository.settingsFlow.first()
            torrentEngine.start(maxConnections = settings.maxBtConnections)
            streamServer.start()
            restoreSavedTasks()
            startPollingLoop()
            launch {
                settingsRepository.settingsFlow.collect { updated ->
                    torrentEngine.applyConnectionLimit(updated.maxBtConnections)
                }
            }
            launch {
                torrentEngine.fileSelectionRequiredEvents.collect { taskId ->
                    _pendingFileSelectionTaskId.value = taskId
                }
            }
        }
    }

    suspend fun addLink(rawInput: String): Result<DownloadTaskEntity> {
        val parsed = LinkParser.parse(rawInput)
        if (parsed.type == LinkType.UNSUPPORTED) {
            return Result.failure(IllegalArgumentException(parsed.warningMessage ?: "不支持的链接"))
        }

        // If a content:// or file:// .torrent URI was pasted/passed as text, route to ContentResolver loader
        if (parsed.type == LinkType.TORRENT_FILE &&
            (parsed.resolvedUri.startsWith("content://", ignoreCase = true) ||
                parsed.resolvedUri.startsWith("file://", ignoreCase = true))
        ) {
            return addTorrentContentUri(Uri.parse(parsed.resolvedUri), parsed.suggestedTitle)
        }

        // If a remote HTTP(S) .torrent URL was provided (directly or unwrapped from thunder://),
        // fetch the .torrent bytes first and launch it as a native BT task!
        if (parsed.type == LinkType.TORRENT_FILE &&
            (parsed.resolvedUri.startsWith("http://", ignoreCase = true) ||
                parsed.resolvedUri.startsWith("https://", ignoreCase = true))
        ) {
            return addRemoteTorrentUrl(parsed.originalUri, parsed.resolvedUri, parsed.suggestedTitle)
        }

        val taskId = UUID.randomUUID().toString().replace("-", "").take(16)
        val taskDir = File(rootDownloadDir, taskId).apply { mkdirs() }

        val entity = DownloadTaskEntity(
            id = taskId,
            title = parsed.suggestedTitle,
            originalUri = parsed.originalUri,
            resolvedUri = parsed.resolvedUri,
            linkType = parsed.type.name,
            saveDir = taskDir.absolutePath,
            infoHash = parsed.infoHash,
            totalBytes = parsed.fileSizeBytes,
            status = if (parsed.type == LinkType.MAGNET) {
                DownloadStatus.FETCHING_METADATA.name
            } else {
                DownloadStatus.DOWNLOADING.name
            }
        )
        dao.upsert(entity)
        startEngineForTask(entity)
        DownloadForegroundService.startOrUpdate(context)
        return Result.success(entity)
    }

    private suspend fun addRemoteTorrentUrl(
        originalUri: String,
        torrentUrl: String,
        fallbackTitle: String
    ): Result<DownloadTaskEntity> = withContext(Dispatchers.IO) {
        runCatching {
            val taskId = UUID.randomUUID().toString().replace("-", "").take(16)
            val taskDir = File(rootDownloadDir, taskId).apply { mkdirs() }
            val savedTorrent = File(taskDir, "source.torrent")

            val userAgents = listOf(
                "ThunderStream/1.0 (Android)",
                "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
            )
            var downloadedBytes: ByteArray? = null
            var lastCode = 0
            for ((idx, ua) in userAgents.withIndex()) {
                val req = Request.Builder()
                    .url(torrentUrl)
                    .header("User-Agent", ua)
                    .header("Accept", "application/x-bittorrent,*/*")
                    .build()
                torrentFetchClient.newCall(req).execute().use { resp ->
                    lastCode = resp.code
                    if (resp.isSuccessful) {
                        downloadedBytes = resp.body?.bytes()
                    } else if (resp.code != 403 || idx == userAgents.lastIndex) {
                        throw IllegalStateException("下载远程 .torrent 种子失败 (HTTP ${resp.code})")
                    }
                }
                if (downloadedBytes != null) break
            }

            val bytes = downloadedBytes ?: throw IllegalStateException("远程种子内容为空 (HTTP $lastCode)")
            savedTorrent.writeBytes(bytes)

            val torrentInfo = runCatching { TorrentInfo(savedTorrent) }.getOrNull()
                ?: throw IllegalStateException("下载的文件不是有效的 BitTorrent 种子")

            val realTitle = torrentInfo.name()?.takeIf { it.isNotBlank() }
                ?: fallbackTitle.removeSuffix(".torrent").ifBlank { "BT 种子任务" }
            val infoHash = torrentInfo.infoHash().toHex().lowercase()

            val entity = DownloadTaskEntity(
                id = taskId,
                title = realTitle,
                originalUri = originalUri,
                resolvedUri = savedTorrent.absolutePath,
                linkType = LinkType.TORRENT_FILE.name,
                saveDir = taskDir.absolutePath,
                infoHash = infoHash,
                totalBytes = torrentInfo.totalSize(),
                status = DownloadStatus.DOWNLOADING.name
            )
            dao.upsert(entity)
            torrentEngine.addTorrentFile(taskId, savedTorrent, taskDir)
            DownloadForegroundService.startOrUpdate(context)
            entity
        }
    }

    suspend fun addTorrentContentUri(contentUri: Uri, displayName: String? = null): Result<DownloadTaskEntity> =
        withContext(Dispatchers.IO) {
            runCatching {
                val taskId = UUID.randomUUID().toString().replace("-", "").take(16)
                val taskDir = File(rootDownloadDir, taskId).apply { mkdirs() }
                val copiedTorrent = File(taskDir, "source.torrent")

                if (contentUri.scheme.equals("file", ignoreCase = true) && !contentUri.path.isNullOrBlank()) {
                    val src = File(contentUri.path!!)
                    if (!src.exists()) throw IllegalStateException("找不到本地种子文件：${src.name}")
                    src.copyTo(copiedTorrent, overwrite = true)
                } else {
                    context.contentResolver.openInputStream(contentUri)?.use { input ->
                        copiedTorrent.outputStream().use { out -> input.copyTo(out) }
                    } ?: throw IllegalStateException("无法读取所选 .torrent 文件")
                }

                val torrentInfo = runCatching { TorrentInfo(copiedTorrent) }.getOrNull()
                    ?: throw IllegalStateException("所选文件不是有效的 .torrent 种子格式")

                val realTitle = torrentInfo.name()?.takeIf { it.isNotBlank() }
                    ?: displayName?.removeSuffix(".torrent")?.ifBlank { "BT 种子任务" }
                    ?: "BT 种子任务"
                val infoHash = torrentInfo.infoHash().toHex().lowercase()

                val entity = DownloadTaskEntity(
                    id = taskId,
                    title = realTitle,
                    originalUri = contentUri.toString(),
                    resolvedUri = copiedTorrent.absolutePath,
                    linkType = LinkType.TORRENT_FILE.name,
                    saveDir = taskDir.absolutePath,
                    infoHash = infoHash,
                    totalBytes = torrentInfo.totalSize(),
                    status = DownloadStatus.DOWNLOADING.name
                )
                dao.upsert(entity)
                torrentEngine.addTorrentFile(taskId, copiedTorrent, taskDir)
                DownloadForegroundService.startOrUpdate(context)
                entity
            }
        }

    fun consumePendingFileSelection() {
        _pendingFileSelectionTaskId.value = null
    }

    fun selectTorrentFiles(taskId: String, selectedIndices: Set<Int>) {
        if (selectedIndices.isEmpty()) return
        torrentEngine.applySelectedFiles(taskId, selectedIndices)
        if (_pendingFileSelectionTaskId.value == taskId) {
            _pendingFileSelectionTaskId.value = null
        }
        DownloadForegroundService.startOrUpdate(context)
    }

    /**
     * Pre-focuses BT/eD2k piece/block priority to the estimated byte offset for [targetMs]
     * the instant the user releases the seekbar (giving a 300–600ms head start before LibVLC's
     * new HTTP Range socket even arrives!).
     */
    fun preSeekStream(taskId: String, fileIndex: Int, targetMs: Long, durationMs: Long) {
        if (durationMs <= 0L || targetMs < 0L) return
        val task = _tasks.value.firstOrNull { it.id == taskId } ?: return
        val fraction = (targetMs.toDouble() / durationMs.toDouble()).coerceIn(0.0, 0.998)
        when (task.linkType) {
            LinkType.MAGNET, LinkType.TORRENT_FILE -> {
                val descriptor = torrentEngine.getStreamDescriptor(taskId, fileIndex) ?: return
                if (descriptor.fileLength <= 0L) return
                val estimatedByte = (fraction * descriptor.fileLength.toDouble()).toLong()
                torrentEngine.prioritizeByteRange(descriptor, estimatedByte, isExplicitSeek = true)
            }
            LinkType.ED2K -> {
                val stats = ed2kEngine.getLiveStats(taskId) ?: return
                if (stats.totalBytes <= 0L) return
                val estimatedByte = (fraction * stats.totalBytes.toDouble()).toLong()
                ed2kEngine.prioritizeByteRange(taskId, estimatedByte)
            }
            else -> Unit
        }
    }

    fun getContiguousBufferedFraction(
        taskId: String,
        fileIndex: Int,
        currentPositionFraction: Float
    ): Float {
        val task = _tasks.value.firstOrNull { it.id == taskId } ?: return 0f
        return when (task.linkType) {
            LinkType.MAGNET, LinkType.TORRENT_FILE ->
                torrentEngine.getContiguousBufferedFraction(taskId, fileIndex, currentPositionFraction)
            else -> task.progress
        }
    }

    fun pauseTask(taskId: String) {
        scope.launch {
            val entity = dao.getById(taskId) ?: return@launch
            when (LinkType.valueOf(entity.linkType)) {
                LinkType.MAGNET, LinkType.TORRENT_FILE -> torrentEngine.pause(taskId)
                LinkType.HTTP -> httpEngine.pause(taskId)
                LinkType.ED2K -> ed2kEngine.pause(taskId)
                LinkType.UNSUPPORTED -> Unit
            }
            dao.updateProgress(
                id = taskId,
                status = DownloadStatus.PAUSED.name,
                downloadedBytes = entity.downloadedBytes,
                totalBytes = entity.totalBytes,
                title = entity.title,
                primaryFilePath = entity.primaryFilePath,
                infoHash = entity.infoHash,
                errorMessage = null
            )
        }
    }

    fun resumeTask(taskId: String) {
        scope.launch {
            val entity = dao.getById(taskId) ?: return@launch
            when (LinkType.valueOf(entity.linkType)) {
                LinkType.MAGNET, LinkType.TORRENT_FILE -> {
                    val live = torrentEngine.getLiveStats(taskId)
                    if (live != null) {
                        torrentEngine.resume(taskId)
                    } else {
                        startEngineForTask(entity)
                    }
                }
                LinkType.HTTP -> {
                    if (httpEngine.getLiveStats(taskId) != null) {
                        httpEngine.resume(taskId)
                    } else {
                        startEngineForTask(entity)
                    }
                }
                LinkType.ED2K -> {
                    if (ed2kEngine.getLiveStats(taskId) != null) {
                        ed2kEngine.resume(taskId)
                    } else {
                        startEngineForTask(entity)
                    }
                }
                LinkType.UNSUPPORTED -> Unit
            }
            DownloadForegroundService.startOrUpdate(context)
        }
    }

    fun deleteTask(taskId: String, deleteLocalFiles: Boolean) {
        scope.launch {
            val entity = dao.getById(taskId)
            if (entity != null) {
                when (LinkType.valueOf(entity.linkType)) {
                    LinkType.MAGNET, LinkType.TORRENT_FILE -> torrentEngine.remove(taskId, deleteLocalFiles)
                    LinkType.HTTP -> httpEngine.remove(taskId, deleteLocalFiles)
                    LinkType.ED2K -> ed2kEngine.remove(taskId, deleteLocalFiles)
                    LinkType.UNSUPPORTED -> Unit
                }
                if (deleteLocalFiles) {
                    File(entity.saveDir).deleteRecursively()
                }
            }
            dao.deleteById(taskId)
        }
    }

    /**
     * Exports a completed task's primary file (or a specific file inside a BT task) to the phone's
     * public Downloads/ThunderStream directory so it shows up in the system File Manager & Gallery.
     */
    suspend fun exportTaskFile(taskId: String, fileIndex: Int = -1): Result<String> {
        val task = _tasks.value.firstOrNull { it.id == taskId }
            ?: return Result.failure(IllegalStateException("未找到该下载任务"))

        val targetFile: File? = when {
            fileIndex >= 0 -> {
                val entry = task.files.firstOrNull { it.index == fileIndex }
                entry?.let { File(task.saveDir, it.relativePath) }
            }
            !task.primaryFilePath.isNullOrBlank() -> File(task.primaryFilePath)
            else -> {
                val largest = task.files.filter { it.isSelected && it.downloadedBytes > 0L }.maxByOrNull { it.sizeBytes }
                    ?: task.files.filter { it.isSelected }.maxByOrNull { it.sizeBytes }
                    ?: task.files.maxByOrNull { it.sizeBytes }
                largest?.let { File(task.saveDir, it.relativePath) }
            }
        }

        if (targetFile == null || !targetFile.exists()) {
            return Result.failure(IllegalStateException("本地文件尚未落盘，请等待下载完成"))
        }
        return MediaExportHelper.exportToPublicDownloads(context, targetFile, targetFile.name)
    }

    /**
     * Scans the task's download directory for sidecar subtitle files (.srt/.ass/.ssa/.vtt)
     * bundled inside multi-file BT torrents (e.g. Sintel.en.srt, Sintel.zh.srt).
     */
    fun findSidecarSubtitles(taskId: String): List<File> {
        val task = _tasks.value.firstOrNull { it.id == taskId } ?: return emptyList()
        val dir = File(task.saveDir)
        if (!dir.exists()) return emptyList()
        val exts = setOf("srt", "ass", "ssa", "vtt")
        return dir.walkTopDown()
            .maxDepth(4)
            .filter { it.isFile && it.length() > 0L && it.extension.lowercase() in exts }
            .sortedBy { it.name.lowercase() }
            .toList()
    }

    /**
     * Resolves the best playback URI for a download task:
     * - If the target file is already 100% downloaded on disk -> returns direct file:// URI.
     * - If still downloading (BT/Magnet or HTTP) -> configures streaming priority and returns
     *   local HTTP Range proxy URI (http://127.0.0.1:<port>/stream/...) for instant 边下边播!
     */
    fun resolveStreamTarget(taskId: String, fileIndex: Int = -1): StreamTarget? {
        val task = _tasks.value.firstOrNull { it.id == taskId } ?: return null
        return when (task.linkType) {
            LinkType.MAGNET, LinkType.TORRENT_FILE -> {
                val chosenEntry: TorrentFileEntry? = when {
                    fileIndex >= 0 -> task.files.firstOrNull { it.index == fileIndex }
                    else -> task.files.filter { it.isSelected && it.isVideo }.maxByOrNull { it.sizeBytes }
                        ?: task.files.filter { it.isVideo }.maxByOrNull { it.sizeBytes }
                        ?: task.files.firstOrNull()
                }
                val idx = chosenEntry?.index ?: 0
                val descriptor = torrentEngine.prepareFileForStreaming(taskId, idx)

                // 1) If active torrent descriptor points to a completed file on disk
                if (chosenEntry != null &&
                    chosenEntry.sizeBytes > 0 &&
                    chosenEntry.downloadedBytes >= chosenEntry.sizeBytes &&
                    descriptor?.file?.exists() == true
                ) {
                    StreamTarget(
                        taskId = taskId,
                        title = chosenEntry.name,
                        mediaUri = Uri.fromFile(descriptor.file).toString(),
                        isLiveStreamProxy = false,
                        fileIndex = idx,
                        localFilePath = descriptor.file.absolutePath,
                        fileSizeBytes = chosenEntry.sizeBytes
                    )
                } else if (descriptor == null && task.primaryFilePath != null && File(task.primaryFilePath).exists()) {
                    // 2) Cold-restarted completed BT task: play directly from saved primaryFilePath on disk
                    val localFile = File(task.primaryFilePath)
                    StreamTarget(
                        taskId = taskId,
                        title = localFile.name,
                        mediaUri = Uri.fromFile(localFile).toString(),
                        isLiveStreamProxy = false,
                        fileIndex = idx,
                        localFilePath = localFile.absolutePath,
                        fileSizeBytes = localFile.length()
                    )
                } else {
                    val proxyUrl = streamServer.buildTorrentStreamUrl(taskId, idx)
                    StreamTarget(
                        taskId = taskId,
                        title = chosenEntry?.name ?: descriptor?.fileName ?: task.title,
                        mediaUri = proxyUrl,
                        isLiveStreamProxy = true,
                        fileIndex = idx,
                        localFilePath = descriptor?.file?.absolutePath ?: chosenEntry?.let { File(task.saveDir, it.relativePath).absolutePath },
                        fileSizeBytes = chosenEntry?.sizeBytes ?: descriptor?.fileLength ?: 0L
                    )
                }
            }

            LinkType.HTTP -> {
                val localPath = task.primaryFilePath?.let { File(it) }
                if (task.status == DownloadStatus.COMPLETED && localPath?.exists() == true) {
                    StreamTarget(
                        taskId = taskId,
                        title = localPath.name,
                        mediaUri = Uri.fromFile(localPath).toString(),
                        isLiveStreamProxy = false,
                        localFilePath = localPath.absolutePath,
                        fileSizeBytes = localPath.length()
                    )
                } else {
                    // Ensure downloading is active
                    if (task.status == DownloadStatus.PAUSED) {
                        resumeTask(taskId)
                    }
                    StreamTarget(
                        taskId = taskId,
                        title = task.title,
                        mediaUri = streamServer.buildHttpStreamUrl(taskId),
                        isLiveStreamProxy = true,
                        localFilePath = localPath?.absolutePath,
                        fileSizeBytes = task.totalBytes
                    )
                }
            }

            LinkType.ED2K -> {
                val live = ed2kEngine.getLiveStats(taskId)
                val localPath = live?.localFile ?: task.primaryFilePath?.let { File(it) }
                if (task.status == DownloadStatus.COMPLETED && localPath?.exists() == true) {
                    StreamTarget(
                        taskId = taskId,
                        title = localPath.name,
                        mediaUri = Uri.fromFile(localPath).toString(),
                        isLiveStreamProxy = false,
                        localFilePath = localPath.absolutePath,
                        fileSizeBytes = localPath.length()
                    )
                } else {
                    if (task.status == DownloadStatus.PAUSED) {
                        resumeTask(taskId)
                    }
                    StreamTarget(
                        taskId = taskId,
                        title = live?.title ?: task.title,
                        mediaUri = streamServer.buildEd2kStreamUrl(taskId),
                        isLiveStreamProxy = true,
                        localFilePath = localPath?.absolutePath,
                        fileSizeBytes = live?.totalBytes ?: task.totalBytes
                    )
                }
            }

            LinkType.UNSUPPORTED -> null
        }
    }

    private suspend fun restoreSavedTasks() {
        val saved = dao.getAll()
        for (entity in saved) {
            val status = runCatching { DownloadStatus.valueOf(entity.status) }
                .getOrDefault(DownloadStatus.PAUSED)
            if (status == DownloadStatus.DOWNLOADING ||
                status == DownloadStatus.FETCHING_METADATA ||
                status == DownloadStatus.SELECTING_FILES ||
                status == DownloadStatus.QUEUED
            ) {
                startEngineForTask(entity)
            }
        }
    }

    private fun startEngineForTask(entity: DownloadTaskEntity) {
        val saveDir = File(entity.saveDir).apply { mkdirs() }
        when (LinkType.valueOf(entity.linkType)) {
            LinkType.MAGNET -> torrentEngine.addMagnet(
                taskId = entity.id,
                magnetUri = entity.resolvedUri,
                saveDir = saveDir,
                knownHash = entity.infoHash
            )

            LinkType.TORRENT_FILE -> {
                val torrentFile = File(entity.resolvedUri)
                if (torrentFile.exists()) {
                    torrentEngine.addTorrentFile(entity.id, torrentFile, saveDir)
                }
            }

            LinkType.HTTP -> httpEngine.startDownload(
                taskId = entity.id,
                url = entity.resolvedUri,
                saveDir = saveDir,
                suggestedFileName = entity.title,
                existingFilePath = entity.primaryFilePath
            )

            LinkType.ED2K -> ed2kEngine.startDownload(
                taskId = entity.id,
                ed2kUri = entity.resolvedUri,
                saveDir = saveDir,
                existingFilePath = entity.primaryFilePath
            )

            LinkType.UNSUPPORTED -> Unit
        }
    }

    private fun startPollingLoop() {
        scope.launch {
            var tickCounter = 0
            while (isActive) {
                val entities = dao.getAll()
                val uiList = entities.map { entity ->
                    val type = runCatching { LinkType.valueOf(entity.linkType) }.getOrDefault(LinkType.HTTP)
                    val baseStatus = runCatching { DownloadStatus.valueOf(entity.status) }
                        .getOrDefault(DownloadStatus.PAUSED)

                    when (type) {
                        LinkType.MAGNET, LinkType.TORRENT_FILE -> {
                            val live = torrentEngine.getLiveStats(entity.id)
                            if (live != null) {
                                val resolvedTitle = live.title ?: entity.title
                                if (tickCounter % 3 == 0) {
                                    dao.updateProgress(
                                        id = entity.id,
                                        status = live.status.name,
                                        downloadedBytes = live.downloadedBytes,
                                        totalBytes = live.totalBytes,
                                        title = resolvedTitle,
                                        primaryFilePath = live.primaryFilePath,
                                        infoHash = live.infoHash,
                                        errorMessage = live.errorMessage
                                    )
                                }
                                DownloadTaskUi(
                                    id = entity.id,
                                    title = resolvedTitle,
                                    originalUri = entity.originalUri,
                                    resolvedUri = entity.resolvedUri,
                                    linkType = type,
                                    saveDir = entity.saveDir,
                                    primaryFilePath = live.primaryFilePath ?: entity.primaryFilePath,
                                    infoHash = live.infoHash ?: entity.infoHash,
                                    totalBytes = live.totalBytes,
                                    downloadedBytes = live.downloadedBytes,
                                    downloadSpeedBytesPerSec = live.downloadSpeed,
                                    uploadSpeedBytesPerSec = live.uploadSpeed,
                                    peersCount = live.peers,
                                    status = live.status,
                                    errorMessage = live.errorMessage,
                                    files = live.files,
                                    createdAt = entity.createdAt
                                )
                            } else {
                                entity.toIdleUi(type, baseStatus)
                            }
                        }

                        LinkType.HTTP -> {
                            val live = httpEngine.getLiveStats(entity.id)
                            if (live != null) {
                                if (tickCounter % 3 == 0) {
                                    dao.updateProgress(
                                        id = entity.id,
                                        status = live.status.name,
                                        downloadedBytes = live.downloadedBytes,
                                        totalBytes = live.totalBytes,
                                        title = live.title,
                                        primaryFilePath = live.localFile.absolutePath,
                                        infoHash = null,
                                        errorMessage = live.errorMessage
                                    )
                                }
                                DownloadTaskUi(
                                    id = entity.id,
                                    title = live.title,
                                    originalUri = entity.originalUri,
                                    resolvedUri = entity.resolvedUri,
                                    linkType = type,
                                    saveDir = entity.saveDir,
                                    primaryFilePath = live.localFile.absolutePath,
                                    infoHash = null,
                                    totalBytes = live.totalBytes,
                                    downloadedBytes = live.downloadedBytes,
                                    downloadSpeedBytesPerSec = live.downloadSpeed,
                                    status = live.status,
                                    errorMessage = live.errorMessage,
                                    files = listOf(
                                        TorrentFileEntry(
                                            index = 0,
                                            name = live.title,
                                            relativePath = live.title,
                                            sizeBytes = live.totalBytes,
                                            downloadedBytes = live.downloadedBytes,
                                            isVideo = VideoFileUtils.isVideoFile(live.title)
                                        )
                                    ),
                                    createdAt = entity.createdAt
                                )
                            } else {
                                entity.toIdleUi(type, baseStatus)
                            }
                        }

                        LinkType.ED2K -> {
                            val live = ed2kEngine.getLiveStats(entity.id)
                            if (live != null) {
                                if (tickCounter % 3 == 0) {
                                    dao.updateProgress(
                                        id = entity.id,
                                        status = live.status.name,
                                        downloadedBytes = live.downloadedBytes,
                                        totalBytes = live.totalBytes,
                                        title = live.title,
                                        primaryFilePath = live.localFile.absolutePath,
                                        infoHash = entity.infoHash,
                                        errorMessage = live.errorMessage
                                    )
                                }
                                DownloadTaskUi(
                                    id = entity.id,
                                    title = live.title,
                                    originalUri = entity.originalUri,
                                    resolvedUri = entity.resolvedUri,
                                    linkType = type,
                                    saveDir = entity.saveDir,
                                    primaryFilePath = live.localFile.absolutePath,
                                    infoHash = entity.infoHash,
                                    totalBytes = live.totalBytes,
                                    downloadedBytes = live.downloadedBytes,
                                    downloadSpeedBytesPerSec = live.downloadSpeed,
                                    peersCount = live.peersCount,
                                    status = live.status,
                                    errorMessage = live.errorMessage,
                                    files = listOf(
                                        TorrentFileEntry(
                                            index = 0,
                                            name = live.title,
                                            relativePath = live.title,
                                            sizeBytes = live.totalBytes,
                                            downloadedBytes = live.downloadedBytes,
                                            isVideo = VideoFileUtils.isVideoFile(live.title)
                                        )
                                    ),
                                    createdAt = entity.createdAt
                                )
                            } else {
                                entity.toIdleUi(type, baseStatus)
                            }
                        }

                        LinkType.UNSUPPORTED -> entity.toIdleUi(type, DownloadStatus.ERROR)
                    }
                }
                _tasks.value = uiList
                tickCounter++
                delay(800L)
            }
        }
    }

    private fun DownloadTaskEntity.toIdleUi(type: LinkType, status: DownloadStatus): DownloadTaskUi {
        val localFiles = primaryFilePath?.let { path ->
            val f = File(path)
            if (f.exists()) {
                listOf(
                    TorrentFileEntry(
                        index = 0,
                        name = f.name,
                        relativePath = f.name,
                        sizeBytes = totalBytes.coerceAtLeast(f.length()),
                        downloadedBytes = downloadedBytes.coerceAtLeast(f.length()),
                        isVideo = VideoFileUtils.isVideoFile(f.name)
                    )
                )
            } else emptyList()
        }.orEmpty()

        return DownloadTaskUi(
            id = id,
            title = title,
            originalUri = originalUri,
            resolvedUri = resolvedUri,
            linkType = type,
            saveDir = saveDir,
            primaryFilePath = primaryFilePath,
            infoHash = infoHash,
            totalBytes = totalBytes,
            downloadedBytes = downloadedBytes,
            status = status,
            errorMessage = errorMessage,
            files = localFiles,
            createdAt = createdAt
        )
    }
}
