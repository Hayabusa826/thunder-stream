package com.thunderstream.app.engine

import com.thunderstream.app.data.DownloadStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.BitSet
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

data class Ed2kLiveStats(
    val taskId: String,
    val title: String,
    val localFile: File,
    val totalBytes: Long,
    val downloadedBytes: Long,
    val downloadSpeed: Long,
    val peersCount: Int,
    val status: DownloadStatus,
    val errorMessage: String? = null
)

/**
 * Native pure-Kotlin eD2k / eMule download & streaming engine:
 * - Dynamically fetches live server.met lists with verified fallback servers.
 * - Connects concurrently to public eD2k servers to discover HighID peers (OP_GETSOURCES / OP_FOUNDSOURCES).
 * - Downloads 180 KiB blocks concurrently from eD2k peers (OP_HELLO / OP_FILESTATUS / OP_REQUESTPARTS / OP_SENDINGPART / OP_COMPRESSEDPART)
 *   AND from embedded HTTP web-sources (`|s=http://...|`) if present in the eD2k link.
 * - Supports 边下边播 via block-level streaming lookahead & LocalStreamServer integration.
 */
class Ed2kDownloadEngine {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val httpClient = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    private class ActiveTask(
        val taskId: String,
        val info: Ed2kLinkInfo,
        val saveDir: File,
        val localFile: File,
        val bitmapFile: File,
        val scheduler: Ed2kBlockScheduler,
        val fileHashBytes: ByteArray,
        val userHash: ByteArray = Ed2kProtocol.generateClientHash()
    ) {
        val fileLock = Any()
        val discoveredPeers: MutableSet<Ed2kPeerEndpoint> = Collections.synchronizedSet(LinkedHashSet())
        val activePeerConnections = ConcurrentHashMap<String, Boolean>()
        val bytesWindow = AtomicLong(0L)
        @Volatile var speedBytesPerSec: Long = 0L
        @Volatile var status: DownloadStatus = DownloadStatus.DOWNLOADING
        @Volatile var errorMessage: String? = null
        @Volatile var job: Job? = null
    }

    private val tasks = ConcurrentHashMap<String, ActiveTask>()

    @Volatile
    private var cachedServers: List<Ed2kServerEntry> = Ed2kProtocol.DEFAULT_SERVERS
    @Volatile
    private var lastServerRefreshMs: Long = 0L

    fun startDownload(
        taskId: String,
        ed2kUri: String,
        saveDir: File,
        existingFilePath: String? = null
    ) {
        val info = LinkParser.parseEd2kInfo(ed2kUri) ?: return
        saveDir.mkdirs()

        val safeName = sanitizeFileName(info.fileName)
        val localFile = existingFilePath?.let { File(it) }?.takeIf { it.parentFile != null }
            ?: File(saveDir, safeName)
        val bitmapFile = File(saveDir, "${localFile.name}.ed2k.bitmap")

        val existing = tasks[taskId]
        existing?.job?.cancel()

        val scheduler = Ed2kBlockScheduler(info.fileSize, bitmapFile)
        val task = ActiveTask(
            taskId = taskId,
            info = info,
            saveDir = saveDir,
            localFile = localFile,
            bitmapFile = bitmapFile,
            scheduler = scheduler,
            fileHashBytes = Ed2kProtocol.hexToBytes(info.md4HashHex)
        )
        task.discoveredPeers.addAll(info.peerSources)

        if (scheduler.isComplete() && localFile.exists() && localFile.length() >= info.fileSize) {
            task.status = DownloadStatus.COMPLETED
            tasks[taskId] = task
            return
        }

        tasks[taskId] = task
        task.job = scope.launch {
            runTaskLoop(task)
        }
    }

    fun pause(taskId: String) {
        val task = tasks[taskId] ?: return
        task.job?.cancel()
        task.job = null
        if (task.status != DownloadStatus.COMPLETED) {
            task.status = DownloadStatus.PAUSED
            task.speedBytesPerSec = 0L
        }
    }

    fun resume(taskId: String) {
        val task = tasks[taskId] ?: return
        if (task.status == DownloadStatus.COMPLETED) return
        task.job?.cancel()
        task.status = DownloadStatus.DOWNLOADING
        task.errorMessage = null
        task.job = scope.launch {
            runTaskLoop(task)
        }
    }

    fun remove(taskId: String, deleteFiles: Boolean) {
        val task = tasks.remove(taskId) ?: return
        task.job?.cancel()
        if (deleteFiles) {
            task.localFile.delete()
            task.bitmapFile.delete()
        }
    }

    fun getLiveStats(taskId: String): Ed2kLiveStats? {
        val task = tasks[taskId] ?: return null
        return Ed2kLiveStats(
            taskId = task.taskId,
            title = task.info.fileName,
            localFile = task.localFile,
            totalBytes = task.info.fileSize,
            downloadedBytes = task.scheduler.completedBytes,
            downloadSpeed = task.speedBytesPerSec,
            peersCount = task.activePeerConnections.size.coerceAtLeast(task.discoveredPeers.size),
            status = task.status,
            errorMessage = task.errorMessage
        )
    }

    fun prioritizeByteRange(taskId: String, byteOffset: Long) {
        tasks[taskId]?.scheduler?.setStreamingAnchorByte(byteOffset)
    }

    fun isByteRangeReady(taskId: String, startOffset: Long, endOffsetInclusive: Long): Boolean {
        val task = tasks[taskId] ?: return false
        if (task.status == DownloadStatus.COMPLETED) return true
        return task.scheduler.isByteRangeCompleted(startOffset, endOffsetInclusive)
    }

    suspend fun awaitByteRange(
        taskId: String,
        startOffset: Long,
        endOffsetInclusive: Long,
        timeoutMs: Long = 35_000L
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        prioritizeByteRange(taskId, startOffset)
        while (System.currentTimeMillis() < deadline) {
            val task = tasks[taskId] ?: return false
            if (task.status == DownloadStatus.COMPLETED ||
                task.scheduler.isByteRangeCompleted(startOffset, endOffsetInclusive)
            ) {
                return true
            }
            if (task.status == DownloadStatus.PAUSED || task.status == DownloadStatus.ERROR) {
                return false
            }
            delay(200L)
        }
        return false
    }

    private suspend fun runTaskLoop(task: ActiveTask) {
        try {
            // Pre-size sparse local file so random-access writes & streaming seeks work cleanly
            synchronized(task.fileLock) {
                if (!task.localFile.exists() || task.localFile.length() < task.info.fileSize) {
                    RandomAccessFile(task.localFile, "rw").use { raf ->
                        raf.setLength(task.info.fileSize)
                    }
                }
            }

            // Speed meter job
            val speedJob = scope.launch {
                while (isActive && task.status == DownloadStatus.DOWNLOADING) {
                    delay(1000L)
                    task.speedBytesPerSec = task.bytesWindow.getAndSet(0L)
                    if (task.scheduler.isComplete()) {
                        task.status = DownloadStatus.COMPLETED
                        task.speedBytesPerSec = 0L
                        task.bitmapFile.delete()
                        break
                    }
                }
            }

            // 1) HTTP Web-Source workers (instant high-speed download when ed2k link includes |s=http://...|)
            val webJobs = task.info.webSources.map { url ->
                scope.launch {
                    runWebSourceWorker(task, url)
                }
            }

            // 2) eD2k Server Discovery worker (queries multiple public servers periodically)
            val serverJob = scope.launch {
                val servers = loadFreshServers()
                while (isActive && !task.scheduler.isComplete() && task.status == DownloadStatus.DOWNLOADING) {
                    val queried = servers.take(6).map { srv ->
                        async {
                            runCatching { queryServerForSources(task, srv) }
                                .getOrDefault(emptyList())
                        }
                    }.awaitAll().flatten()

                    queried.forEach { task.discoveredPeers.add(it) }
                    delay(45_000L)
                }
            }

            // 3) Peer Connection Pool Manager (connects to discovered HighID eD2k peers concurrently)
            val peerJobs = ConcurrentHashMap<String, Job>()
            try {
                while (scope.isActive && !task.scheduler.isComplete() && task.status == DownloadStatus.DOWNLOADING) {
                    // Clean finished peer jobs
                    peerJobs.entries.removeIf { !it.value.isActive }

                    val snapshot = synchronized(task.discoveredPeers) { task.discoveredPeers.toList() }
                    for (peer in snapshot) {
                        if (peerJobs.size >= MAX_CONCURRENT_PEERS) break
                        val key = "${peer.host}:${peer.port}"
                        if (!peerJobs.containsKey(key)) {
                            peerJobs[key] = scope.launch {
                                runPeerWorker(task, peer)
                            }
                        }
                    }

                    if (task.scheduler.isComplete()) {
                        task.status = DownloadStatus.COMPLETED
                        task.speedBytesPerSec = 0L
                        task.bitmapFile.delete()
                        break
                    }
                    delay(1200L)
                }
            } finally {
                speedJob.cancel()
                serverJob.cancel()
                webJobs.forEach { it.cancel() }
                peerJobs.values.forEach { it.cancel() }
                task.activePeerConnections.clear()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            task.status = DownloadStatus.ERROR
            task.errorMessage = "eD2k 下载异常：${e.message ?: "连接失败"}"
            task.speedBytesPerSec = 0L
        }
    }

    /**
     * Downloads 180 KiB blocks via HTTP Range from embedded `|s=http(s)://...|` web-sources.
     */
    private suspend fun runWebSourceWorker(task: ActiveTask, url: String) {
        while (scope.isActive && !task.scheduler.isComplete() && task.status == DownloadStatus.DOWNLOADING) {
            val blocks = task.scheduler.leaseNextBlocks(maxCount = 1, peerPartBitfield = null, leaseDurationMs = 30_000L)
            if (blocks.isEmpty()) {
                delay(500L)
                continue
            }
            val blockIdx = blocks.first()
            val (start, endExclusive) = task.scheduler.blockRange(blockIdx)
            val endInclusive = endExclusive - 1L
            var ok = false

            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "ThunderStream/1.0 (Android)")
                    .header("Range", "bytes=$start-$endInclusive")
                    .build()

                httpClient.newCall(req).execute().use { resp ->
                    if (resp.code == 206 || (resp.code == 200 && start == 0L)) {
                        val body = resp.body ?: return@use
                        val expectedLen = (endExclusive - start).toInt()
                        val input = body.byteStream()
                        val buf = ByteArray(32 * 1024)
                        var written = 0
                        while (written < expectedLen && scope.isActive) {
                            val toRead = minOf(buf.size, expectedLen - written)
                            val n = input.read(buf, 0, toRead)
                            if (n <= 0) break
                            writeBytesAt(task, start + written, buf, 0, n)
                            task.scheduler.recordReceivedRange(start + written, start + written + n)
                            task.bytesWindow.addAndGet(n.toLong())
                            written += n
                        }
                        ok = written >= expectedLen
                    }
                }
            } catch (_: Exception) {
                ok = false
            }

            if (!ok) {
                task.scheduler.releaseLease(blockIdx)
                delay(3_000L)
            }
        }
    }

    /**
     * Connects to a single eD2k server, logs in, sends OP_GETSOURCES, and collects discovered HighID peers.
     */
    private fun queryServerForSources(task: ActiveTask, server: Ed2kServerEntry): List<Ed2kPeerEndpoint> {
        val found = mutableListOf<Ed2kPeerEndpoint>()
        Socket().use { sock ->
            sock.connect(InetSocketAddress(server.host, server.port), 6_000)
            sock.soTimeout = 7_000
            val out = sock.getOutputStream()
            val input = sock.getInputStream()

            // 1) OP_LOGINREQUEST
            val loginPayload = Ed2kProtocol.buildServerLoginPayload(task.userHash)
            Ed2kProtocol.writePacket(out, Ed2kProtocol.PROTO_EDONKEY, Ed2kProtocol.OP_LOGINREQUEST, loginPayload)

            var loggedIn = false
            val loginDeadline = System.currentTimeMillis() + 6_000L
            while (System.currentTimeMillis() < loginDeadline && !loggedIn) {
                val pkt = Ed2kProtocol.readPacket(input) ?: break
                if (pkt.opcode == Ed2kProtocol.OP_IDCHANGE) {
                    loggedIn = true
                }
            }
            if (!loggedIn) return emptyList()

            // 2) OP_GETSOURCES
            val getSourcesPayload = Ed2kProtocol.buildGetSourcesPayload(task.fileHashBytes, task.info.fileSize)
            Ed2kProtocol.writePacket(out, Ed2kProtocol.PROTO_EDONKEY, Ed2kProtocol.OP_GETSOURCES, getSourcesPayload)

            val queryDeadline = System.currentTimeMillis() + 7_000L
            while (System.currentTimeMillis() < queryDeadline) {
                val pkt = try {
                    Ed2kProtocol.readPacket(input) ?: break
                } catch (_: Exception) {
                    break
                }
                if (pkt.opcode == Ed2kProtocol.OP_FOUNDSOURCES || pkt.opcode == Ed2kProtocol.OP_FOUNDSOURCES_OBFU) {
                    found.addAll(Ed2kProtocol.parseFoundSources(pkt.opcode, pkt.payload))
                    break
                }
            }
        }
        return found
    }

    /**
     * Full eMule TCP peer worker: handshake -> file status -> queue/upload slot -> 180 KiB block streaming.
     */
    private suspend fun runPeerWorker(task: ActiveTask, peer: Ed2kPeerEndpoint) {
        val peerKey = "${peer.host}:${peer.port}"
        val leasedBlocks = mutableListOf<Int>()
        val compressedStreams = HashMap<Long, CompressedAccumulator>()

        try {
            Socket().use { sock ->
                sock.connect(InetSocketAddress(peer.host, peer.port), 7_000)
                sock.soTimeout = 20_000
                task.activePeerConnections[peerKey] = true

                val out = sock.getOutputStream()
                val input = sock.getInputStream()
                val use64Bit = task.info.fileSize > 0xFFFFFFFFL

                // 1) OP_HELLO
                val helloPayload = Ed2kProtocol.buildPeerHelloPayload(task.userHash, clientId = 0)
                Ed2kProtocol.writePacket(out, Ed2kProtocol.PROTO_EDONKEY, Ed2kProtocol.OP_HELLO, helloPayload)

                var peerBitfield: BitSet? = null // null == complete source or not yet sent
                var hasUploadSlot = false
                var sentFileRequests = false

                fun requestMoreBlocks() {
                    if (!hasUploadSlot || task.scheduler.isComplete()) return
                    leasedBlocks.removeAll { task.scheduler.isBlockCompleted(it) }
                    val needed = 3 - leasedBlocks.size
                    if (needed > 0) {
                        val next = task.scheduler.leaseNextBlocks(needed, peerBitfield)
                        leasedBlocks.addAll(next)
                    }
                    if (leasedBlocks.isEmpty()) return
                    val ranges = leasedBlocks.take(3).map { task.scheduler.blockRange(it) }
                    val reqPayload = Ed2kProtocol.buildRequestPartsPayload(task.fileHashBytes, ranges, use64Bit)
                    if (use64Bit) {
                        Ed2kProtocol.writePacket(out, Ed2kProtocol.PROTO_EMULE, Ed2kProtocol.OP_REQUESTPARTS_I64, reqPayload)
                    } else {
                        Ed2kProtocol.writePacket(out, Ed2kProtocol.PROTO_EDONKEY, Ed2kProtocol.OP_REQUESTPARTS, reqPayload)
                    }
                }

                while (scope.isActive && !task.scheduler.isComplete() && task.status == DownloadStatus.DOWNLOADING) {
                    val pkt = try {
                        Ed2kProtocol.readPacket(input) ?: break
                    } catch (_: java.net.SocketTimeoutException) {
                        if (hasUploadSlot) {
                            requestMoreBlocks()
                            continue
                        } else {
                            // Keep queued peer mildly alive or exit cleanly after timeout
                            break
                        }
                    }

                    when {
                        pkt.protocol == Ed2kProtocol.PROTO_EDONKEY && pkt.opcode == Ed2kProtocol.OP_HELLOANSWER -> {
                            if (!sentFileRequests) {
                                sentFileRequests = true
                                Ed2kProtocol.writePacket(out, Ed2kProtocol.PROTO_EMULE, Ed2kProtocol.OP_EMULEINFO, Ed2kProtocol.buildEmuleInfoPayload())
                                Ed2kProtocol.writePacket(out, Ed2kProtocol.PROTO_EDONKEY, Ed2kProtocol.OP_REQUESTFILENAME, task.fileHashBytes)
                                Ed2kProtocol.writePacket(out, Ed2kProtocol.PROTO_EDONKEY, Ed2kProtocol.OP_SETREQFILEID, task.fileHashBytes)
                                Ed2kProtocol.writePacket(out, Ed2kProtocol.PROTO_EDONKEY, Ed2kProtocol.OP_STARTUPLOADREQ, task.fileHashBytes)
                            }
                        }

                        pkt.protocol == Ed2kProtocol.PROTO_EDONKEY && pkt.opcode == Ed2kProtocol.OP_FILESTATUS -> {
                            peerBitfield = Ed2kProtocol.parseFileStatusBitfield(pkt.payload)
                        }

                        pkt.protocol == Ed2kProtocol.PROTO_EDONKEY && pkt.opcode == Ed2kProtocol.OP_ACCEPTUPLOADREQ -> {
                            hasUploadSlot = true
                            requestMoreBlocks()
                        }

                        pkt.protocol == Ed2kProtocol.PROTO_EDONKEY && pkt.opcode == Ed2kProtocol.OP_SENDINGPART -> {
                            handleRawPartData(task, pkt.payload, is64Bit = false)
                            if (leasedBlocks.any { task.scheduler.isBlockCompleted(it) }) {
                                requestMoreBlocks()
                            }
                        }

                        pkt.protocol == Ed2kProtocol.PROTO_EMULE && pkt.opcode == Ed2kProtocol.OP_SENDINGPART_I64 -> {
                            handleRawPartData(task, pkt.payload, is64Bit = true)
                            if (leasedBlocks.any { task.scheduler.isBlockCompleted(it) }) {
                                requestMoreBlocks()
                            }
                        }

                        pkt.protocol == Ed2kProtocol.PROTO_EMULE &&
                            (pkt.opcode == Ed2kProtocol.OP_COMPRESSEDPART || pkt.opcode == Ed2kProtocol.OP_COMPRESSEDPART_I64) -> {
                            handleCompressedPartData(
                                task = task,
                                payload = pkt.payload,
                                is64Bit = pkt.opcode == Ed2kProtocol.OP_COMPRESSEDPART_I64,
                                accumulators = compressedStreams
                            )
                            if (leasedBlocks.any { task.scheduler.isBlockCompleted(it) }) {
                                requestMoreBlocks()
                            }
                        }

                        pkt.protocol == Ed2kProtocol.PROTO_EDONKEY &&
                            (pkt.opcode == Ed2kProtocol.OP_FILEREQANSNOFIL || pkt.opcode == Ed2kProtocol.OP_OUTOFPARTREQS) -> {
                            break
                        }

                        pkt.protocol == Ed2kProtocol.PROTO_EDONKEY && pkt.opcode == Ed2kProtocol.OP_QUEUERANKING ||
                            pkt.protocol == Ed2kProtocol.PROTO_EMULE && pkt.opcode == Ed2kProtocol.OP_QUEUERANK -> {
                            // Peer queued us; keep listening with a longer timeout
                            sock.soTimeout = 60_000
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Peer refused/timed out; normal in P2P networks
        } finally {
            task.activePeerConnections.remove(peerKey)
            leasedBlocks.forEach { task.scheduler.releaseLease(it) }
            delay(5_000L)
        }
    }

    private fun handleRawPartData(task: ActiveTask, payload: ByteArray, is64Bit: Boolean) {
        val headerSize = if (is64Bit) 16 + 16 else 16 + 8
        if (payload.size <= headerSize) return
        val bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        bb.position(16)
        val start = if (is64Bit) bb.long else (bb.int.toLong() and 0xFFFFFFFFL)
        val end = if (is64Bit) bb.long else (bb.int.toLong() and 0xFFFFFFFFL)
        val dataLen = minOf(payload.size - headerSize, (end - start).toInt().coerceAtLeast(0))
        if (dataLen <= 0 || start < 0L || start >= task.info.fileSize) return

        writeBytesAt(task, start, payload, headerSize, dataLen)
        task.scheduler.recordReceivedRange(start, start + dataLen)
        task.bytesWindow.addAndGet(dataLen.toLong())
    }

    private class CompressedAccumulator(
        val startOffset: Long,
        val expectedPackedLen: Int,
        val buffer: ByteArrayOutputStream = ByteArrayOutputStream(expectedPackedLen)
    )

    private fun handleCompressedPartData(
        task: ActiveTask,
        payload: ByteArray,
        is64Bit: Boolean,
        accumulators: MutableMap<Long, CompressedAccumulator>
    ) {
        val headerSize = if (is64Bit) 16 + 8 + 4 else 16 + 4 + 4
        if (payload.size <= headerSize) return
        val bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        bb.position(16)
        val start = if (is64Bit) bb.long else (bb.int.toLong() and 0xFFFFFFFFL)
        val packedLen = bb.int
        if (packedLen <= 0 || packedLen > 2 * 1024 * 1024) return

        val acc = accumulators.getOrPut(start) { CompressedAccumulator(start, packedLen) }
        val chunkLen = payload.size - headerSize
        acc.buffer.write(payload, headerSize, chunkLen)

        if (acc.buffer.size() >= acc.expectedPackedLen) {
            accumulators.remove(start)
            val inflated = runCatching { Ed2kProtocol.inflateZlib(acc.buffer.toByteArray()) }.getOrNull() ?: return
            if (inflated.isNotEmpty() && start >= 0L && start < task.info.fileSize) {
                val safeLen = minOf(inflated.size.toLong(), task.info.fileSize - start).toInt()
                writeBytesAt(task, start, inflated, 0, safeLen)
                task.scheduler.recordReceivedRange(start, start + safeLen)
                task.bytesWindow.addAndGet(safeLen.toLong())
            }
        }
    }

    private fun writeBytesAt(task: ActiveTask, offset: Long, data: ByteArray, dataOffset: Int, len: Int) {
        synchronized(task.fileLock) {
            RandomAccessFile(task.localFile, "rw").use { raf ->
                raf.seek(offset)
                raf.write(data, dataOffset, len)
            }
        }
    }

    private fun loadFreshServers(): List<Ed2kServerEntry> {
        val now = System.currentTimeMillis()
        if (now - lastServerRefreshMs < 15 * 60_000L && cachedServers.isNotEmpty()) {
            return cachedServers
        }
        val collected = LinkedHashMap<String, Ed2kServerEntry>()
        for (url in Ed2kProtocol.SERVER_MET_URLS) {
            runCatching {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "ThunderStream/1.0")
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val bytes = resp.body?.bytes() ?: return@use
                        Ed2kProtocol.parseServerMet(bytes).forEach { srv ->
                            collected["${srv.host}:${srv.port}"] = srv
                        }
                    }
                }
            }
        }
        Ed2kProtocol.DEFAULT_SERVERS.forEach { srv ->
            collected.putIfAbsent("${srv.host}:${srv.port}", srv)
        }
        cachedServers = collected.values.toList()
        lastServerRefreshMs = now
        return cachedServers
    }

    private fun sanitizeFileName(raw: String): String {
        val cleaned = raw.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
        return cleaned.ifBlank { "ed2k_${System.currentTimeMillis()}.bin" }
    }

    companion object {
        private const val MAX_CONCURRENT_PEERS = 16
    }
}
