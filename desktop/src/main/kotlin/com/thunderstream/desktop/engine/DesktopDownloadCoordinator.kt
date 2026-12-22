package com.thunderstream.desktop.engine

import com.thunderstream.app.data.DownloadStatus
import com.thunderstream.app.data.DownloadTaskUi
import com.thunderstream.app.data.LinkType
import com.thunderstream.app.data.TorrentFileEntry
import com.thunderstream.app.data.VideoFileUtils
import com.thunderstream.app.engine.Ed2kDownloadEngine
import com.thunderstream.app.engine.HttpDownloadEngine
import com.thunderstream.app.engine.LinkParser
import com.thunderstream.app.engine.StreamTarget
import com.thunderstream.app.engine.TorrentDownloadEngine
import com.thunderstream.app.streaming.LocalStreamServer
import com.thunderstream.desktop.data.DesktopStore
import com.thunderstream.desktop.data.DesktopTaskRecord
import com.thunderstream.desktop.data.defaultAppDataDir
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.libtorrent4j.TorrentInfo
import java.io.File
import java.net.URI
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Windows desktop download & streaming coordinator sharing the exact same BT/eD2k/HTTP
 * engines and 4-tier streaming buffer scheduler as Android ThunderStream.
 */
class DesktopDownloadCoordinator(val store: DesktopStore) {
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

    val rootDownloadDir: File
        get() = File(store.currentConfig.downloadRootDir).apply { mkdirs() }

    private fun taskMetaDir(taskId: String): File =
        File(File(defaultAppDataDir(), "meta"), taskId).apply { mkdirs() }

    init {
        scope.launch {
            torrentEngine.start(maxConnections = store.currentConfig.maxBtConnections)
            streamServer.start()
            restoreSavedTasks()
            startPollingLoop()
            launch {
                store.configFlow.collect { updated ->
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

    suspend fun addLink(rawInput: String, targetDir: File = rootDownloadDir): Result<DesktopTaskRecord> {
        val trimmed = rawInput.trim().trim('"')
        val effectiveDir = targetDir.apply { mkdirs() }

        // Direct local .torrent file path passed via drag-and-drop or CLI
        val directFile = File(trimmed)
        if (directFile.exists() && directFile.isFile && directFile.extension.equals("torrent", ignoreCase = true)) {
            return addLocalTorrentFile(directFile, effectiveDir)
        }

        val parsed = LinkParser.parse(trimmed)
        if (parsed.type == LinkType.UNSUPPORTED) {
            return Result.failure(IllegalArgumentException(parsed.warningMessage ?: "不支持的链接格式"))
        }

        if (parsed.type == LinkType.TORRENT_FILE && parsed.resolvedUri.startsWith("file://", ignoreCase = true)) {
            val file = runCatching { File(URI(parsed.resolvedUri)) }.getOrNull()
            if (file != null && file.exists()) {
                return addLocalTorrentFile(file, effectiveDir)
            }
        }

        if (parsed.type == LinkType.TORRENT_FILE &&
            (parsed.resolvedUri.startsWith("http://", ignoreCase = true) ||
                parsed.resolvedUri.startsWith("https://", ignoreCase = true))
        ) {
            return addRemoteTorrentUrl(parsed.originalUri, parsed.resolvedUri, parsed.suggestedTitle, effectiveDir)
        }

        val taskId = UUID.randomUUID().toString().replace("-", "").take(16)

        val record = DesktopTaskRecord(
            id = taskId,
            title = parsed.suggestedTitle,
            originalUri = parsed.originalUri,
            resolvedUri = parsed.resolvedUri,
            linkType = parsed.type.name,
            saveDir = effectiveDir.absolutePath,
            infoHash = parsed.infoHash,
            totalBytes = parsed.fileSizeBytes,
            status = if (parsed.type == LinkType.MAGNET) {
                DownloadStatus.FETCHING_METADATA.name
            } else {
                DownloadStatus.DOWNLOADING.name
            }
        )
        store.upsertTask(record)
        startEngineForTask(record)
        return Result.success(record)
    }

    suspend fun addLocalTorrentFile(
        sourceFile: File,
        targetDir: File = rootDownloadDir
    ): Result<DesktopTaskRecord> = withContext(Dispatchers.IO) {
        runCatching {
            if (!sourceFile.exists() || !sourceFile.isFile) {
                throw IllegalStateException("找不到种子文件：${sourceFile.name}")
            }
            val effectiveDir = targetDir.apply { mkdirs() }
            val taskId = UUID.randomUUID().toString().replace("-", "").take(16)
            val metaDir = taskMetaDir(taskId)
            val copiedTorrent = File(metaDir, "source.torrent")
            sourceFile.copyTo(copiedTorrent, overwrite = true)

            val torrentInfo = runCatching { TorrentInfo(copiedTorrent) }.getOrNull()
                ?: throw IllegalStateException("所选文件不是有效的 .torrent 种子格式")

            val realTitle = torrentInfo.name()?.takeIf { it.isNotBlank() }
                ?: sourceFile.nameWithoutExtension.ifBlank { "BT 种子任务" }
            val infoHash = torrentInfo.infoHash().toHex().lowercase()

            val record = DesktopTaskRecord(
                id = taskId,
                title = realTitle,
                originalUri = sourceFile.absolutePath,
                resolvedUri = copiedTorrent.absolutePath,
                linkType = LinkType.TORRENT_FILE.name,
                saveDir = effectiveDir.absolutePath,
                infoHash = infoHash,
                totalBytes = torrentInfo.totalSize(),
                status = DownloadStatus.DOWNLOADING.name
            )
            store.upsertTask(record)
            torrentEngine.addTorrentFile(taskId, copiedTorrent, effectiveDir, metadataDir = metaDir)
            record
        }
    }

    private suspend fun addRemoteTorrentUrl(
        originalUri: String,
        torrentUrl: String,
        fallbackTitle: String,
        targetDir: File
    ): Result<DesktopTaskRecord> = withContext(Dispatchers.IO) {
        runCatching {
            val effectiveDir = targetDir.apply { mkdirs() }
            val taskId = UUID.randomUUID().toString().replace("-", "").take(16)
            val metaDir = taskMetaDir(taskId)
            val savedTorrent = File(metaDir, "source.torrent")

            val userAgents = listOf(
                "ThunderStream/1.0 (Windows)",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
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

            val record = DesktopTaskRecord(
                id = taskId,
                title = realTitle,
                originalUri = originalUri,
                resolvedUri = savedTorrent.absolutePath,
                linkType = LinkType.TORRENT_FILE.name,
                saveDir = effectiveDir.absolutePath,
                infoHash = infoHash,
                totalBytes = torrentInfo.totalSize(),
                status = DownloadStatus.DOWNLOADING.name
            )
            store.upsertTask(record)
            torrentEngine.addTorrentFile(taskId, savedTorrent, effectiveDir, metadataDir = metaDir)
            record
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
    }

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
        val task = _tasks.value.firstOrNull { it.id == taskId } ?: return 1f
        return when (task.linkType) {
            LinkType.MAGNET, LinkType.TORRENT_FILE ->
                torrentEngine.getContiguousBufferedFraction(taskId, fileIndex, currentPositionFraction)
            else -> task.progress
        }
    }

    fun pauseTask(taskId: String) {
        scope.launch {
            val record = store.getTaskById(taskId) ?: return@launch
            when (LinkType.valueOf(record.linkType)) {
                LinkType.MAGNET, LinkType.TORRENT_FILE -> torrentEngine.pause(taskId)
                LinkType.HTTP -> httpEngine.pause(taskId)
                LinkType.ED2K -> ed2kEngine.pause(taskId)
                LinkType.UNSUPPORTED -> Unit
            }
            store.updateTaskProgress(
                id = taskId,
                status = DownloadStatus.PAUSED.name,
                downloadedBytes = record.downloadedBytes,
                totalBytes = record.totalBytes,
                title = record.title,
                primaryFilePath = record.primaryFilePath,
                infoHash = record.infoHash,
                errorMessage = null
            )
        }
    }

    fun resumeTask(taskId: String) {
        scope.launch {
            val record = store.getTaskById(taskId) ?: return@launch
            when (LinkType.valueOf(record.linkType)) {
                LinkType.MAGNET, LinkType.TORRENT_FILE -> {
                    if (torrentEngine.getLiveStats(taskId) != null) torrentEngine.resume(taskId)
                    else startEngineForTask(record)
                }
                LinkType.HTTP -> {
                    if (httpEngine.getLiveStats(taskId) != null) httpEngine.resume(taskId)
                    else startEngineForTask(record)
                }
                LinkType.ED2K -> {
                    if (ed2kEngine.getLiveStats(taskId) != null) ed2kEngine.resume(taskId)
                    else startEngineForTask(record)
                }
                LinkType.UNSUPPORTED -> Unit
            }
        }
    }

    fun deleteTask(taskId: String, deleteLocalFiles: Boolean) {
        scope.launch {
            val record = store.getTaskById(taskId)
            val uiTask = _tasks.value.firstOrNull { it.id == taskId }
            if (record != null) {
                val type = LinkType.valueOf(record.linkType)
                val hadLiveBtHandle = (type == LinkType.MAGNET || type == LinkType.TORRENT_FILE) &&
                    torrentEngine.getLiveStats(taskId) != null
                when (type) {
                    LinkType.MAGNET, LinkType.TORRENT_FILE -> torrentEngine.remove(taskId, deleteLocalFiles)
                    LinkType.HTTP -> httpEngine.remove(taskId, deleteLocalFiles)
                    LinkType.ED2K -> ed2kEngine.remove(taskId, deleteLocalFiles)
                    LinkType.UNSUPPORTED -> Unit
                }
                if (deleteLocalFiles) {
                    val saveDirFile = File(record.saveDir)
                    if (saveDirFile.name == taskId && saveDirFile.exists()) {
                        // Legacy per-task random subfolder: safe to delete completely
                        saveDirFile.deleteRecursively()
                    } else {
                        // Shared user folder: ONLY delete this specific task's downloaded files, NEVER the shared folder!
                        if (!hadLiveBtHandle && uiTask != null && uiTask.files.isNotEmpty()) {
                            uiTask.files.forEach { entry ->
                                val f = File(record.saveDir, entry.relativePath)
                                if (f.exists() && f.isFile) f.delete()
                            }
                            // Remove empty torrent root subfolder if all its files were removed
                            val torrentRoot = File(record.saveDir, record.title)
                            if (torrentRoot.exists() && torrentRoot.isDirectory && torrentRoot.list().isNullOrEmpty()) {
                                torrentRoot.delete()
                            }
                        }
                        record.primaryFilePath?.let { p ->
                            val pf = File(p)
                            if (pf.exists() && pf.isFile) pf.delete()
                        }
                    }
                }
                taskMetaDir(taskId).deleteRecursively()
            }
            store.deleteTaskById(taskId)
        }
    }

    fun findSidecarSubtitles(taskId: String, localVideoPath: String? = null): List<File> {
        val exts = setOf("srt", "ass", "ssa", "vtt")
        val task = _tasks.value.firstOrNull { it.id == taskId }

        // 1. For BT tasks with known file entries, collect sidecar subtitles belonging strictly to this torrent
        val fromTaskFiles = task?.files
            ?.filter { it.name.substringAfterLast('.', "").lowercase() in exts }
            ?.map { File(task.saveDir, it.relativePath) }
            ?.filter { it.isFile && it.length() > 0L }
            .orEmpty()

        // 2. Scan the video file's immediate parent folder (matching stem if inside a shared root download folder)
        val fromVideoDir = localVideoPath?.let { path ->
            val videoFile = File(path)
            val parent = videoFile.parentFile ?: return@let emptyList()
            val isSharedRoot = parent.absolutePath.equals(rootDownloadDir.absolutePath, ignoreCase = true)
            val stem = videoFile.nameWithoutExtension.lowercase()
            if (!parent.exists()) emptyList()
            else parent.walkTopDown()
                .maxDepth(if (isSharedRoot) 1 else 2)
                .filter { f ->
                    f.isFile && f.length() > 0L && f.extension.lowercase() in exts &&
                        (!isSharedRoot || f.nameWithoutExtension.lowercase().startsWith(stem))
                }
                .toList()
        }.orEmpty()

        return (fromTaskFiles + fromVideoDir)
            .distinctBy { it.absolutePath.lowercase() }
            .sortedBy { it.name.lowercase() }
    }

    fun createLocalVideoStreamTarget(videoFile: File): StreamTarget {
        return StreamTarget(
            taskId = "local_${videoFile.absolutePath.hashCode()}",
            title = videoFile.name,
            mediaUri = videoFile.absolutePath,
            isLiveStreamProxy = false,
            fileIndex = 0,
            localFilePath = videoFile.absolutePath,
            fileSizeBytes = videoFile.length()
        )
    }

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

                if (chosenEntry != null &&
                    chosenEntry.sizeBytes > 0 &&
                    chosenEntry.downloadedBytes >= chosenEntry.sizeBytes &&
                    descriptor?.file?.exists() == true
                ) {
                    StreamTarget(
                        taskId = taskId,
                        title = chosenEntry.name,
                        mediaUri = descriptor.file.absolutePath,
                        isLiveStreamProxy = false,
                        fileIndex = idx,
                        localFilePath = descriptor.file.absolutePath,
                        fileSizeBytes = chosenEntry.sizeBytes
                    )
                } else if (descriptor == null && task.primaryFilePath != null && File(task.primaryFilePath).exists()) {
                    val localFile = File(task.primaryFilePath)
                    StreamTarget(
                        taskId = taskId,
                        title = localFile.name,
                        mediaUri = localFile.absolutePath,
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
                        mediaUri = localPath.absolutePath,
                        isLiveStreamProxy = false,
                        localFilePath = localPath.absolutePath,
                        fileSizeBytes = localPath.length()
                    )
                } else {
                    if (task.status == DownloadStatus.PAUSED) resumeTask(taskId)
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
                        mediaUri = localPath.absolutePath,
                        isLiveStreamProxy = false,
                        localFilePath = localPath.absolutePath,
                        fileSizeBytes = localPath.length()
                    )
                } else {
                    if (task.status == DownloadStatus.PAUSED) resumeTask(taskId)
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

    fun resolveTaskTargetFile(task: DownloadTaskUi): File? {
        if (!task.primaryFilePath.isNullOrBlank()) {
            val f = File(task.primaryFilePath)
            if (f.exists()) return f
        }
        val largest = task.files.filter { it.isSelected && it.downloadedBytes > 0L }.maxByOrNull { it.sizeBytes }
            ?: task.files.filter { it.isSelected }.maxByOrNull { it.sizeBytes }
            ?: task.files.maxByOrNull { it.sizeBytes }
        if (largest != null) {
            val f = File(task.saveDir, largest.relativePath)
            if (f.exists()) return f
        }
        // Check if multi-file torrent created a named subfolder directly inside saveDir
        val namedFolder = File(task.saveDir, task.title)
        if (namedFolder.exists()) return namedFolder
        val dir = File(task.saveDir)
        return if (dir.exists()) dir else null
    }

    fun shutdown() {
        runCatching { streamServer.stop() }
        runCatching { torrentEngine.stop() }
        scope.cancel()
    }

    private fun restoreSavedTasks() {
        val saved = store.getAllTasks()
        for (record in saved) {
            val status = runCatching { DownloadStatus.valueOf(record.status) }
                .getOrDefault(DownloadStatus.PAUSED)
            if (status == DownloadStatus.DOWNLOADING ||
                status == DownloadStatus.FETCHING_METADATA ||
                status == DownloadStatus.SELECTING_FILES ||
                status == DownloadStatus.QUEUED
            ) {
                startEngineForTask(record)
            }
        }
    }

    private fun startEngineForTask(record: DesktopTaskRecord) {
        val saveDir = File(record.saveDir).apply { mkdirs() }
        val metaDir = if (saveDir.name == record.id) saveDir else taskMetaDir(record.id)
        when (LinkType.valueOf(record.linkType)) {
            LinkType.MAGNET -> torrentEngine.addMagnet(
                taskId = record.id,
                magnetUri = record.resolvedUri,
                saveDir = saveDir,
                knownHash = record.infoHash,
                metadataDir = metaDir
            )
            LinkType.TORRENT_FILE -> {
                val torrentFile = File(record.resolvedUri)
                if (torrentFile.exists()) {
                    torrentEngine.addTorrentFile(record.id, torrentFile, saveDir, metadataDir = metaDir)
                }
            }
            LinkType.HTTP -> httpEngine.startDownload(
                taskId = record.id,
                url = record.resolvedUri,
                saveDir = saveDir,
                suggestedFileName = record.title,
                existingFilePath = record.primaryFilePath
            )
            LinkType.ED2K -> ed2kEngine.startDownload(
                taskId = record.id,
                ed2kUri = record.resolvedUri,
                saveDir = saveDir,
                existingFilePath = record.primaryFilePath,
                bitmapDir = metaDir
            )
            LinkType.UNSUPPORTED -> Unit
        }
    }

    private fun startPollingLoop() {
        scope.launch {
            var tickCounter = 0
            while (isActive) {
                val records = store.getAllTasks()
                val uiList = records.map { record ->
                    val type = runCatching { LinkType.valueOf(record.linkType) }.getOrDefault(LinkType.HTTP)
                    val baseStatus = runCatching { DownloadStatus.valueOf(record.status) }
                        .getOrDefault(DownloadStatus.PAUSED)

                    when (type) {
                        LinkType.MAGNET, LinkType.TORRENT_FILE -> {
                            val live = torrentEngine.getLiveStats(record.id)
                            if (live != null) {
                                val resolvedTitle = live.title ?: record.title
                                if (tickCounter % 3 == 0) {
                                    store.updateTaskProgress(
                                        id = record.id,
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
                                    id = record.id,
                                    title = resolvedTitle,
                                    originalUri = record.originalUri,
                                    resolvedUri = record.resolvedUri,
                                    linkType = type,
                                    saveDir = record.saveDir,
                                    primaryFilePath = live.primaryFilePath ?: record.primaryFilePath,
                                    infoHash = live.infoHash ?: record.infoHash,
                                    totalBytes = live.totalBytes,
                                    downloadedBytes = live.downloadedBytes,
                                    downloadSpeedBytesPerSec = live.downloadSpeed,
                                    uploadSpeedBytesPerSec = live.uploadSpeed,
                                    peersCount = live.peers,
                                    status = live.status,
                                    errorMessage = live.errorMessage,
                                    files = live.files,
                                    createdAt = record.createdAt
                                )
                            } else {
                                record.toIdleUi(type, baseStatus)
                            }
                        }

                        LinkType.HTTP -> {
                            val live = httpEngine.getLiveStats(record.id)
                            if (live != null) {
                                if (tickCounter % 3 == 0) {
                                    store.updateTaskProgress(
                                        id = record.id,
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
                                    id = record.id,
                                    title = live.title,
                                    originalUri = record.originalUri,
                                    resolvedUri = record.resolvedUri,
                                    linkType = type,
                                    saveDir = record.saveDir,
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
                                    createdAt = record.createdAt
                                )
                            } else {
                                record.toIdleUi(type, baseStatus)
                            }
                        }

                        LinkType.ED2K -> {
                            val live = ed2kEngine.getLiveStats(record.id)
                            if (live != null) {
                                if (tickCounter % 3 == 0) {
                                    store.updateTaskProgress(
                                        id = record.id,
                                        status = live.status.name,
                                        downloadedBytes = live.downloadedBytes,
                                        totalBytes = live.totalBytes,
                                        title = live.title,
                                        primaryFilePath = live.localFile.absolutePath,
                                        infoHash = record.infoHash,
                                        errorMessage = live.errorMessage
                                    )
                                }
                                DownloadTaskUi(
                                    id = record.id,
                                    title = live.title,
                                    originalUri = record.originalUri,
                                    resolvedUri = record.resolvedUri,
                                    linkType = type,
                                    saveDir = record.saveDir,
                                    primaryFilePath = live.localFile.absolutePath,
                                    infoHash = record.infoHash,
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
                                    createdAt = record.createdAt
                                )
                            } else {
                                record.toIdleUi(type, baseStatus)
                            }
                        }

                        LinkType.UNSUPPORTED -> record.toIdleUi(type, DownloadStatus.ERROR)
                    }
                }
                _tasks.value = uiList
                tickCounter++
                delay(700L)
            }
        }
    }

    private fun DesktopTaskRecord.toIdleUi(type: LinkType, status: DownloadStatus): DownloadTaskUi {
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
