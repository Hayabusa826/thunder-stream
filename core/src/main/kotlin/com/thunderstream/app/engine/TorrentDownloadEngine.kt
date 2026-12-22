package com.thunderstream.app.engine

import com.thunderstream.app.data.DownloadStatus
import com.thunderstream.app.data.TorrentFileEntry
import com.thunderstream.app.data.VideoFileUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.libtorrent4j.AnnounceEntry
import org.libtorrent4j.AlertListener
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionHandle
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.Sha1Hash
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.TorrentStatus
import org.libtorrent4j.alerts.AddTorrentAlert
import org.libtorrent4j.alerts.Alert
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.alerts.MetadataReceivedAlert
import org.libtorrent4j.alerts.PieceFinishedAlert
import org.libtorrent4j.alerts.TorrentErrorAlert
import org.libtorrent4j.alerts.TorrentFinishedAlert
import org.libtorrent4j.swig.settings_pack
import java.io.File
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class TorrentLiveStats(
    val taskId: String,
    val title: String?,
    val infoHash: String?,
    val totalBytes: Long,
    val downloadedBytes: Long,
    val downloadSpeed: Long,
    val uploadSpeed: Long,
    val peers: Int,
    val status: DownloadStatus,
    val errorMessage: String? = null,
    val files: List<TorrentFileEntry> = emptyList(),
    val primaryFilePath: String? = null
)

data class TorrentStreamFileDescriptor(
    val taskId: String,
    val fileIndex: Int,
    val file: File,
    val fileName: String,
    val fileOffsetInTorrent: Long,
    val fileLength: Long,
    val pieceLength: Int,
    val totalPieces: Int
)

/**
 * High-performance BitTorrent & Magnet engine powered by libtorrent4j.
 *
 * Key optimizations for fast magnet startup & high throughput on mobile / CGNAT / China networks:
 * - Parallel announce to ALL trackers & ALL tiers (`announce_to_all_trackers` & `announce_to_all_tiers`).
 * - Dual-stack IPv4 + IPv6 listening (`0.0.0.0:0,[::]:0`) to leverage public mobile/broadband IPv6 swarms.
 * - Live auto-refreshed China-reachable HTTP/HTTPS/UDP tracker lists (XIU2 + ngosang) + rich fallback pool.
 * - Aggressive multi-router DHT bootstrap + PEX + LSD + UPnP/NAT-PMP + multiple connections per IP (CGNAT-friendly).
 * - Protocol Encryption (`pe_enabled`, `pe_both`) + `prefer_tcp` mixed-mode (prevents uTP cellular jitter stalls).
 * - Public `.torrent` metadata cache fast-path (`itorrents.org`) so magnets skip long metadata waits when cached.
 * - Rarest-first swarm mode during normal downloading for maximum speed, switching on-demand to sequential + sliding
 *   piece deadlines only when streaming-while-downloading (`prepareFileForStreaming`).
 */
class TorrentDownloadEngine {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessionManager = SessionManager()
    private val httpClient = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    // Store pure hex infoHashes rather than Alert-scoped TorrentHandle wrappers (whose native C++ memory
    // is freed when the alert callback returns) and resolve live handles via sessionManager.find(Sha1Hash).
    private val infoHashHexByTaskId = ConcurrentHashMap<String, String>()
    private val taskIdByInfoHash = ConcurrentHashMap<String, String>()
    private val saveDirByTaskId = ConcurrentHashMap<String, File>()
    private val metaDirByTaskId = ConcurrentHashMap<String, File>()
    private val pendingTaskByHash = ConcurrentHashMap<String, String>()
    private val lastErrorByTaskId = ConcurrentHashMap<String, String>()
    private val extraTrackersByTaskId = ConcurrentHashMap<String, List<String>>()
    private val streamingTasks = ConcurrentHashMap.newKeySet<String>()
    private val streamingFileIndexByTaskId = ConcurrentHashMap<String, Int>()
    private val awaitingSelectionTasks = ConcurrentHashMap.newKeySet<String>()
    private val activeSeekWindowByTaskId = ConcurrentHashMap<String, IntRange>()

    private val _pieceFinishedEvents = MutableSharedFlow<Pair<String, Int>>(extraBufferCapacity = 256)
    val pieceFinishedEvents: SharedFlow<Pair<String, Int>> = _pieceFinishedEvents.asSharedFlow()

    private val _fileSelectionRequiredEvents = MutableSharedFlow<String>(extraBufferCapacity = 32)
    val fileSelectionRequiredEvents: SharedFlow<String> = _fileSelectionRequiredEvents.asSharedFlow()

    @Volatile
    private var started = false

    @Volatile
    private var liveTrackers: List<String> = DEFAULT_PUBLIC_TRACKERS

    @Volatile
    private var lastTrackerRefreshMs: Long = 0L

    private var watchdogJob: Job? = null

    companion object {
        // Multi-mirror live tracker lists (China-accessible Cloudflare / jsDelivr / GitHub mirrors)
        private val TRACKER_LIST_URLS = listOf(
            "https://cf.trackerslist.com/best.txt",
            "https://trackerslist.com/best.txt",
            "https://fastly.jsdelivr.net/gh/XIU2/TrackersListCollection@master/best.txt",
            "https://raw.githubusercontent.com/ngosang/trackerslist/master/trackers_best.txt"
        )

        private const val DHT_BOOTSTRAP_NODES =
            "router.bittorrent.com:6881,router.utorrent.com:6881,dht.transmissionbt.com:6881,dht.aelitis.com:6881,dht.libtorrent.org:25401"

        // Verified mixed HTTP / HTTPS / UDP fallback trackers (HTTP/HTTPS bypass UDP QoS & CGNAT drops)
        private val DEFAULT_PUBLIC_TRACKERS = listOf(
            "https://1337.abcvg.info:443/announce",
            "https://1.tracker.eu.org:443/announce",
            "https://tracker.kuroy.me:443/announce",
            "https://tracker.foreverpirates.co:443/announce",
            "https://tr.burnabyhighstar.com:443/announce",
            "https://tr.abiir.top:443/announce",
            "http://tracker.dler.com:6969/announce",
            "http://tracker2.dler.org:80/announce",
            "http://tracker.renfei.net:8080/announce",
            "http://nyaa.tracker.wf:7777/announce",
            "http://bt1.archive.org:6969/announce",
            "http://bt2.archive.org:6969/announce",
            "http://1337.abcvg.info:80/announce",
            "http://tracker.mywaifu.best:6969/announce",
            "http://tracker.internetwarriors.net:1337/announce",
            "udp://tracker.opentrackr.org:1337/announce",
            "udp://open.stealth.si:80/announce",
            "udp://tracker.torrent.eu.org:451/announce",
            "udp://open.demonii.com:1337/announce",
            "udp://exodus.desync.com:6969/announce",
            "udp://tracker.dler.org:6969/announce",
            "udp://tracker.tiny-vps.com:6969/announce",
            "udp://tracker.moeking.me:6969/announce",
            "udp://explodie.org:6969/announce",
            "udp://retracker01-msk-virt.corbina.net:80/announce",
            "udp://opentracker.io:6969/announce",
            "udp://tracker.theoks.net:6969/announce",
            "udp://tracker-udp.gbitt.info:80/announce"
        )
    }

    @Synchronized
    fun start(maxConnections: Int = 400) {
        if (started) {
            applyConnectionLimit(maxConnections)
            return
        }

        val settings = buildHighSpeedSettings(maxConnections)

        sessionManager.addListener(object : AlertListener {
            override fun types(): IntArray = intArrayOf(
                AlertType.ADD_TORRENT.swig(),
                AlertType.METADATA_RECEIVED.swig(),
                AlertType.PIECE_FINISHED.swig(),
                AlertType.TORRENT_FINISHED.swig(),
                AlertType.TORRENT_ERROR.swig()
            )

            override fun alert(alert: Alert<*>) {
                when (alert.type()) {
                    AlertType.ADD_TORRENT -> {
                        val a = alert as? AddTorrentAlert ?: return
                        val handle = a.handle() ?: return
                        if (!handle.isValid) return
                        val hash = handle.infoHash().toHex().lowercase()
                        val taskId = pendingTaskByHash.remove(hash) ?: taskIdByInfoHash[hash]
                        if (taskId != null) {
                            infoHashHexByTaskId[taskId] = hash
                            taskIdByInfoHash[hash] = taskId
                            // Inject all live trackers + any original magnet trackers into both magnets & .torrent files and announce immediately
                            val combinedTrackers = (extraTrackersByTaskId[taskId].orEmpty() + liveTrackers).distinct()
                            injectTrackersIntoHandle(handle, combinedTrackers)
                            val info = handle.torrentFile()
                            if (info != null) {
                                configureFileSelectionOnMetadata(taskId, handle, info)
                            }
                            if (streamingTasks.contains(taskId)) {
                                handle.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                            } else {
                                // Rarest-first maximizes swarm unchokes & multi-peer speed
                                handle.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                            }
                            runCatching {
                                handle.forceReannounce(0, -1, TorrentHandle.IGNORE_MIN_INTERVAL)
                                handle.forceDHTAnnounce()
                                handle.forceLSDAnnounce()
                            }
                        }
                    }

                    AlertType.METADATA_RECEIVED -> {
                        val a = alert as? MetadataReceivedAlert ?: return
                        val handle = a.handle() ?: return
                        if (!handle.isValid) return
                        val hash = handle.infoHash().toHex().lowercase()
                        val taskId = taskIdByInfoHash[hash] ?: pendingTaskByHash.remove(hash)
                        if (taskId != null) {
                            infoHashHexByTaskId[taskId] = hash
                            taskIdByInfoHash[hash] = taskId
                            if (streamingTasks.contains(taskId)) {
                                handle.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                            } else {
                                handle.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                            }
                            val info = handle.torrentFile()
                            if (info != null) {
                                configureFileSelectionOnMetadata(taskId, handle, info)
                            }
                        }
                    }

                    AlertType.PIECE_FINISHED -> {
                        val a = alert as? PieceFinishedAlert ?: return
                        val handle = a.handle() ?: return
                        if (!handle.isValid) return
                        val hash = handle.infoHash().toHex().lowercase()
                        val taskId = taskIdByInfoHash[hash] ?: return
                        _pieceFinishedEvents.tryEmit(taskId to a.pieceIndex())
                    }

                    AlertType.TORRENT_ERROR -> {
                        val a = alert as? TorrentErrorAlert ?: return
                        val handle = a.handle() ?: return
                        val hash = if (handle.isValid) handle.infoHash().toHex().lowercase() else return
                        val taskId = taskIdByInfoHash[hash] ?: return
                        lastErrorByTaskId[taskId] = a.error()?.message ?: "BitTorrent 下载出错"
                    }

                    AlertType.TORRENT_FINISHED -> {
                        val a = alert as? TorrentFinishedAlert ?: return
                        val handle = a.handle() ?: return
                        if (handle.isValid) {
                            val hash = handle.infoHash().toHex().lowercase()
                            val taskId = taskIdByInfoHash[hash]
                            if (taskId != null) {
                                lastErrorByTaskId.remove(taskId)
                                streamingTasks.remove(taskId)
                            }
                        }
                    }

                    else -> Unit
                }
            }
        })

        sessionManager.start(SessionParams(settings))
        started = true

        // Immediately fetch fresh China-reachable trackers & start peer-discovery watchdog
        scope.launch { refreshLiveTrackers(force = true) }
        startPeerWatchdog()
    }

    fun applyConnectionLimit(maxConnections: Int) {
        if (!started) return
        val clamped = maxConnections.coerceIn(100, 800)
        runCatching {
            val pack = SettingsPack().apply {
                connectionsLimit(clamped)
            }
            sessionManager.applySettings(pack)
        }
    }

    /**
     * Dynamically tunes libtorrent's outgoing peer request pipeline:
     * - While streaming (边下边播): keeps per-peer in-flight queue short (1s / 150 blocks ≈ 2.4MB) so
     *   when the user drags the seekbar, 10 MB/s peers flush old blocks in <200ms and laser-focus onto the seek target!
     * - Background downloading: restores deeper pipeline (3s / 800 blocks) for peak bulk throughput.
     */
    private fun applyStreamingQueueTuning(isStreaming: Boolean) {
        if (!started) return
        runCatching {
            val pack = SettingsPack().apply {
                setInteger(
                    settings_pack.int_types.request_queue_time.swigValue(),
                    if (isStreaming) 1 else 3
                )
                setInteger(
                    settings_pack.int_types.max_out_request_queue.swigValue(),
                    if (isStreaming) 150 else 800
                )
            }
            sessionManager.applySettings(pack)
        }
    }

    private fun buildHighSpeedSettings(maxConnections: Int): SettingsPack {
        val connLimit = maxConnections.coerceIn(200, 800)
        return SettingsPack().apply {
            // Dual-stack IPv4 + IPv6 (critical on Chinese 4G/5G/fiber networks with public IPv6!)
            setString(settings_pack.string_types.listen_interfaces.swigValue(), "0.0.0.0:0,[::]:0")
            setString(settings_pack.string_types.dht_bootstrap_nodes.swigValue(), DHT_BOOTSTRAP_NODES)
            setString(settings_pack.string_types.user_agent.swigValue(), "qBittorrent/4.6.7")
            setString(settings_pack.string_types.peer_fingerprint.swigValue(), "-qB4670-")

            // Core discovery protocols
            setBoolean(settings_pack.bool_types.enable_dht.swigValue(), true)
            setBoolean(settings_pack.bool_types.enable_lsd.swigValue(), true)
            setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), true)
            setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), true)

            // CRITICAL: announce to ALL trackers across ALL tiers in parallel (libtorrent defaults to false!)
            setBoolean(settings_pack.bool_types.announce_to_all_trackers.swigValue(), true)
            setBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue(), true)
            setBoolean(settings_pack.bool_types.use_dht_as_fallback.swigValue(), false)
            setBoolean(settings_pack.bool_types.prefer_udp_trackers.swigValue(), false)

            // Aggressive DHT & CGNAT-friendly multi-peer connections
            setBoolean(settings_pack.bool_types.allow_multiple_connections_per_ip.swigValue(), true)
            setBoolean(settings_pack.bool_types.dht_aggressive_lookups.swigValue(), true)
            setBoolean(settings_pack.bool_types.dht_extended_routing_table.swigValue(), true)
            setBoolean(settings_pack.bool_types.dht_restrict_routing_ips.swigValue(), false)
            setBoolean(settings_pack.bool_types.dht_restrict_search_ips.swigValue(), false)
            setInteger(settings_pack.int_types.dht_search_branching.swigValue(), 8)
            setInteger(settings_pack.int_types.dht_max_peers_reply.swigValue(), 100)
            setInteger(settings_pack.int_types.dht_max_peers.swigValue(), 1000)
            setInteger(settings_pack.int_types.active_dht_limit.swigValue(), 88)
            setInteger(settings_pack.int_types.dht_announce_interval.swigValue(), 900)

            // Transport: TCP + uTP enabled, prefer TCP so mobile uTP latency jitter never chokes download speed
            setBoolean(settings_pack.bool_types.enable_outgoing_tcp.swigValue(), true)
            setBoolean(settings_pack.bool_types.enable_incoming_tcp.swigValue(), true)
            setBoolean(settings_pack.bool_types.enable_outgoing_utp.swigValue(), true)
            setBoolean(settings_pack.bool_types.enable_incoming_utp.swigValue(), true)
            setInteger(
                settings_pack.int_types.mixed_mode_algorithm.swigValue(),
                settings_pack.bandwidth_mixed_algo_t.prefer_tcp.swigValue()
            )
            setBoolean(settings_pack.bool_types.rate_limit_ip_overhead.swigValue(), false)

            // Protocol Encryption (MSE/PE) to bypass ISP plaintext BitTorrent DPI throttling
            setInteger(
                settings_pack.int_types.out_enc_policy.swigValue(),
                settings_pack.enc_policy.pe_enabled.swigValue()
            )
            setInteger(
                settings_pack.int_types.in_enc_policy.swigValue(),
                settings_pack.enc_policy.pe_enabled.swigValue()
            )
            setInteger(
                settings_pack.int_types.allowed_enc_level.swigValue(),
                settings_pack.enc_level.pe_both.swigValue()
            )

            // High-speed connection ramp-up, deep pipelining & aggressive endgame for instant seek-to-play
            connectionsLimit(connLimit)
            setInteger(settings_pack.int_types.connection_speed.swigValue(), 100)
            setInteger(settings_pack.int_types.torrent_connect_boost.swigValue(), 60)
            setInteger(settings_pack.int_types.peer_connect_timeout.swigValue(), 8)
            setInteger(settings_pack.int_types.handshake_timeout.swigValue(), 8)
            setInteger(settings_pack.int_types.piece_timeout.swigValue(), 5)
            setInteger(settings_pack.int_types.request_timeout.swigValue(), 8)
            setInteger(settings_pack.int_types.whole_pieces_threshold.swigValue(), 5)
            setBoolean(settings_pack.bool_types.strict_end_game_mode.swigValue(), false)
            setInteger(settings_pack.int_types.tracker_completion_timeout.swigValue(), 15)
            setInteger(settings_pack.int_types.tracker_receive_timeout.swigValue(), 10)
            setInteger(settings_pack.int_types.request_queue_time.swigValue(), 3)
            setInteger(settings_pack.int_types.max_out_request_queue.swigValue(), 800)
            setInteger(settings_pack.int_types.max_allowed_in_request_queue.swigValue(), 2000)
            setInteger(settings_pack.int_types.unchoke_slots_limit.swigValue(), 20)
            setInteger(settings_pack.int_types.num_optimistic_unchoke_slots.swigValue(), 4)
            setInteger(settings_pack.int_types.aio_threads.swigValue(), 8)
            setInteger(settings_pack.int_types.send_buffer_watermark.swigValue(), 2 * 1024 * 1024)
            setInteger(settings_pack.int_types.send_buffer_low_watermark.swigValue(), 256 * 1024)
            setInteger(settings_pack.int_types.send_buffer_watermark_factor.swigValue(), 150)
            setInteger(settings_pack.int_types.recv_socket_buffer_size.swigValue(), 2 * 1024 * 1024)
            setInteger(settings_pack.int_types.send_socket_buffer_size.swigValue(), 1024 * 1024)

            activeDownloads(8)
            activeSeeds(6)
            activeLimit(20)
            setInteger(settings_pack.int_types.active_tracker_limit.swigValue(), 200)
            setInteger(settings_pack.int_types.max_peerlist_size.swigValue(), 4000)
            setInteger(settings_pack.int_types.max_paused_peerlist_size.swigValue(), 1000)
            downloadRateLimit(0)
            uploadRateLimit(0)
        }
    }

    fun stop() {
        if (!started) return
        watchdogJob?.cancel()
        watchdogJob = null
        try {
            sessionManager.stop()
        } catch (_: Exception) {
        }
        infoHashHexByTaskId.clear()
        taskIdByInfoHash.clear()
        streamingTasks.clear()
        streamingFileIndexByTaskId.clear()
        started = false
    }

    private fun findHandle(taskId: String): TorrentHandle? {
        if (!started) return null
        val hex = infoHashHexByTaskId[taskId] ?: return null
        return try {
            val handle = sessionManager.find(Sha1Hash.parseHex(hex))
            if (handle != null && handle.isValid) handle else null
        } catch (_: Exception) {
            null
        }
    }

    fun addMagnet(
        taskId: String,
        magnetUri: String,
        saveDir: File,
        knownHash: String? = null,
        metadataDir: File? = null
    ) {
        ensureStarted()
        saveDir.mkdirs()
        saveDirByTaskId[taskId] = saveDir
        val effectiveMetaDir = (metadataDir ?: saveDir).apply { mkdirs() }
        metaDirByTaskId[taskId] = effectiveMetaDir
        lastErrorByTaskId.remove(taskId)

        val normalizedHash = knownHash?.trim()?.lowercase()?.takeIf { it.length == 40 }
        if (normalizedHash != null) {
            infoHashHexByTaskId[taskId] = normalizedHash
            pendingTaskByHash[normalizedHash] = taskId
            taskIdByInfoHash[normalizedHash] = taskId
        }

        scope.launch {
            try {
                // Ensure we have fresh live trackers (wait up to 2.5s on cold start)
                if (System.currentTimeMillis() - lastTrackerRefreshMs > 30 * 60_000L) {
                    withTimeoutOrNull(2_500L) { refreshLiveTrackers(force = false) }
                }

                // 1) Fast-path: check public .torrent metadata cache (itorrents.org) in up to 3.5s
                //    so magnets with cached metadata skip FETCHING_METADATA completely!
                val cachedTorrentFile = if (normalizedHash != null) {
                    withTimeoutOrNull(3_500L) {
                        fetchCachedTorrentMetadata(normalizedHash, effectiveMetaDir)
                    }
                } else {
                    null
                }

                if (cachedTorrentFile != null) {
                    val ti = runCatching { TorrentInfo(cachedTorrentFile) }.getOrNull()
                    if (ti != null && ti.infoHash().toHex().equals(normalizedHash, ignoreCase = true)) {
                        extraTrackersByTaskId[taskId] = extractTrackersFromMagnet(magnetUri)
                        downloadTorrentInfoWithSelectionGuard(taskId, ti, saveDir, effectiveMetaDir)
                        return@launch
                    }
                }

                // 2) Standard magnet download: DEFAULT_DONT_DOWNLOAD ensures multi-file folder magnets
                //    hold at Priority.IGNORE until the user selects which file(s) to download (zero wasted traffic!).
                val enrichedMagnet = enrichMagnetWithTrackers(magnetUri, liveTrackers)
                val magnetFlags = TorrentFlags.AUTO_MANAGED.or_(TorrentFlags.DEFAULT_DONT_DOWNLOAD)
                sessionManager.download(enrichedMagnet, saveDir, magnetFlags)
            } catch (e: Exception) {
                lastErrorByTaskId[taskId] = e.message ?: "磁力链接解析失败"
            }
        }
    }

    fun addTorrentFile(taskId: String, torrentFile: File, saveDir: File, metadataDir: File? = null) {
        ensureStarted()
        saveDir.mkdirs()
        saveDirByTaskId[taskId] = saveDir
        val effectiveMetaDir = (metadataDir ?: saveDir).apply { mkdirs() }
        metaDirByTaskId[taskId] = effectiveMetaDir
        lastErrorByTaskId.remove(taskId)

        scope.launch {
            try {
                if (System.currentTimeMillis() - lastTrackerRefreshMs > 30 * 60_000L) {
                    withTimeoutOrNull(2_000L) { refreshLiveTrackers(force = false) }
                }
                val ti = TorrentInfo(torrentFile)
                val hash = ti.infoHash().toHex().lowercase()
                infoHashHexByTaskId[taskId] = hash
                pendingTaskByHash[hash] = taskId
                taskIdByInfoHash[hash] = taskId
                downloadTorrentInfoWithSelectionGuard(taskId, ti, saveDir, effectiveMetaDir)
            } catch (e: Exception) {
                lastErrorByTaskId[taskId] = e.message ?: "种子文件解析失败"
            }
        }
    }

    fun pause(taskId: String) {
        val handle = findHandle(taskId) ?: return
        handle.unsetFlags(TorrentFlags.AUTO_MANAGED)
        handle.pause()
    }

    fun resume(taskId: String) {
        val handle = findHandle(taskId) ?: return
        lastErrorByTaskId.remove(taskId)
        handle.setFlags(TorrentFlags.AUTO_MANAGED)
        if (streamingTasks.contains(taskId)) {
            handle.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
        } else {
            handle.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
        }
        handle.resume()
        runCatching {
            injectTrackersIntoHandle(handle, liveTrackers)
            handle.forceReannounce(0, -1, TorrentHandle.IGNORE_MIN_INTERVAL)
            handle.forceDHTAnnounce()
        }
    }

    fun remove(taskId: String, deleteFiles: Boolean) {
        val handle = findHandle(taskId)
        val hash = infoHashHexByTaskId.remove(taskId)
        val saveDir = saveDirByTaskId.remove(taskId)
        val metaDir = metaDirByTaskId.remove(taskId)
        lastErrorByTaskId.remove(taskId)
        extraTrackersByTaskId.remove(taskId)
        streamingTasks.remove(taskId)
        streamingFileIndexByTaskId.remove(taskId)
        awaitingSelectionTasks.remove(taskId)
        activeSeekWindowByTaskId.remove(taskId)
        if (hash != null) {
            taskIdByInfoHash.remove(hash)
        }
        if (handle != null && handle.isValid) {
            try {
                if (deleteFiles) {
                    // Safely delete ONLY this torrent's own files without wiping a shared download directory!
                    sessionManager.remove(handle, SessionHandle.DELETE_FILES)
                } else {
                    sessionManager.remove(handle)
                }
            } catch (_: Exception) {
            }
        }
        if (metaDir != null && metaDir != saveDir && metaDir.exists()) {
            metaDir.deleteRecursively()
        }
        // Only remove saveDir itself if it is a dedicated per-task subfolder named after taskId
        if (deleteFiles && saveDir != null && saveDir.name == taskId && saveDir.exists()) {
            saveDir.deleteRecursively()
        }
    }

    /**
     * Applies user's selective file choices (like Xunlei's folder file picker):
     * selected files get Priority.DEFAULT, unselected files get Priority.IGNORE (never downloaded).
     */
    fun applySelectedFiles(taskId: String, selectedIndices: Set<Int>) {
        val handle = findHandle(taskId) ?: return
        val info = handle.torrentFile() ?: return
        val numFiles = info.numFiles()
        if (numFiles <= 0) return

        val validSelection = selectedIndices.filter { it in 0 until numFiles }.toSet()
        if (validSelection.isEmpty()) return

        (metaDirByTaskId[taskId] ?: saveDirByTaskId[taskId])?.let { saveSelectedFileIndices(it, validSelection) }
        awaitingSelectionTasks.remove(taskId)
        lastErrorByTaskId.remove(taskId)

        val priorities = Array(numFiles) { idx ->
            if (idx in validSelection) Priority.DEFAULT else Priority.IGNORE
        }
        handle.prioritizeFiles(priorities)
        handle.setFlags(TorrentFlags.AUTO_MANAGED)
        if (streamingTasks.contains(taskId)) {
            handle.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
        } else {
            handle.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
        }
        handle.resume()

        // Gently boost head & tail pieces of the largest selected video for fast 边下边播 startup
        val bestVideoIdx = findDefaultVideoFileIndex(info, validSelection)
        if (bestVideoIdx >= 0) {
            boostHeaderAndTailPieces(
                handle = handle,
                info = info,
                fileIndex = bestVideoIdx,
                strictStreaming = streamingTasks.contains(taskId)
            )
        }

        runCatching {
            injectTrackersIntoHandle(handle, liveTrackers)
            handle.forceReannounce(0, -1, TorrentHandle.IGNORE_MIN_INTERVAL)
            handle.forceDHTAnnounce()
        }
    }

    private fun downloadTorrentInfoWithSelectionGuard(
        taskId: String,
        ti: TorrentInfo,
        saveDir: File,
        metaDir: File
    ) {
        val numFiles = ti.numFiles()
        val savedSelection = loadSelectedFileIndices(metaDir) ?: loadSelectedFileIndices(saveDir)
        if (numFiles <= 1) {
            // Single-file torrent: start downloading immediately
            val priorities = Priority.array(Priority.DEFAULT, numFiles.coerceAtLeast(1))
            sessionManager.download(ti, saveDir, null, priorities, null, TorrentFlags.AUTO_MANAGED)
        } else if (!savedSelection.isNullOrEmpty()) {
            // Restored multi-file task with previously confirmed selection
            val priorities = Array(numFiles) { idx ->
                if (idx in savedSelection) Priority.DEFAULT else Priority.IGNORE
            }
            sessionManager.download(ti, saveDir, null, priorities, null, TorrentFlags.AUTO_MANAGED)
        } else {
            // Brand-new multi-file folder: hold all files at IGNORE until user picks which file(s) to download
            awaitingSelectionTasks.add(taskId)
            val priorities = Priority.array(Priority.IGNORE, numFiles)
            sessionManager.download(ti, saveDir, null, priorities, null, TorrentFlags.AUTO_MANAGED)
        }
    }

    private fun configureFileSelectionOnMetadata(taskId: String, handle: TorrentHandle, info: TorrentInfo) {
        val numFiles = info.numFiles()
        if (numFiles <= 0) return

        val metaDir = metaDirByTaskId[taskId]
        val saveDir = saveDirByTaskId[taskId]
        val savedSelection = metaDir?.let { loadSelectedFileIndices(it) } ?: saveDir?.let { loadSelectedFileIndices(it) }

        if (numFiles == 1) {
            awaitingSelectionTasks.remove(taskId)
            handle.filePriority(0, Priority.DEFAULT)
            val firstVideoIdx = findDefaultVideoFileIndex(info, setOf(0))
            if (firstVideoIdx >= 0) {
                boostHeaderAndTailPieces(handle, info, firstVideoIdx, strictStreaming = streamingTasks.contains(taskId))
            }
            return
        }

        if (!savedSelection.isNullOrEmpty()) {
            awaitingSelectionTasks.remove(taskId)
            val priorities = Array(numFiles) { idx ->
                if (idx in savedSelection) Priority.DEFAULT else Priority.IGNORE
            }
            handle.prioritizeFiles(priorities)
            val bestVideoIdx = findDefaultVideoFileIndex(info, savedSelection)
            if (bestVideoIdx >= 0) {
                boostHeaderAndTailPieces(handle, info, bestVideoIdx, strictStreaming = streamingTasks.contains(taskId))
            }
            return
        }

        // Brand-new multi-file folder: keep all files at IGNORE and notify UI to pop up the Xunlei-style picker
        val priorities = Priority.array(Priority.IGNORE, numFiles)
        handle.prioritizeFiles(priorities)
        awaitingSelectionTasks.add(taskId)
        _fileSelectionRequiredEvents.tryEmit(taskId)
    }

    private fun saveSelectedFileIndices(saveDir: File, indices: Set<Int>) {
        runCatching {
            saveDir.mkdirs()
            File(saveDir, ".selected_files").writeText(indices.sorted().joinToString(","))
        }
    }

    private fun loadSelectedFileIndices(saveDir: File): Set<Int>? {
        val f = File(saveDir, ".selected_files")
        if (!f.exists()) return null
        return runCatching {
            f.readText().split(',').mapNotNull { it.trim().toIntOrNull() }.toSet().takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    fun getLiveStats(taskId: String): TorrentLiveStats? {
        val handle = findHandle(taskId)
        if (handle == null) {
            val err = lastErrorByTaskId[taskId]
            return if (err != null) {
                TorrentLiveStats(
                    taskId = taskId,
                    title = null,
                    infoHash = null,
                    totalBytes = 0L,
                    downloadedBytes = 0L,
                    downloadSpeed = 0L,
                    uploadSpeed = 0L,
                    peers = 0,
                    status = DownloadStatus.ERROR,
                    errorMessage = err
                )
            } else {
                null
            }
        }

        val st = handle.status()
        val info = handle.torrentFile()
        val saveDir = saveDirByTaskId[taskId]
        val isAwaitingSelection = awaitingSelectionTasks.contains(taskId) && info != null && info.numFiles() > 1

        val mappedStatus = when {
            lastErrorByTaskId[taskId] != null -> DownloadStatus.ERROR
            isAwaitingSelection -> DownloadStatus.SELECTING_FILES
            st.flags().and_(TorrentFlags.PAUSED).non_zero() -> DownloadStatus.PAUSED
            st.isFinished && st.totalWanted() > 0L -> DownloadStatus.COMPLETED
            st.state() == TorrentStatus.State.DOWNLOADING_METADATA -> DownloadStatus.FETCHING_METADATA
            st.state() == TorrentStatus.State.SEEDING && st.totalWanted() > 0L -> DownloadStatus.SEEDING
            st.state() == TorrentStatus.State.CHECKING_FILES ||
                st.state() == TorrentStatus.State.CHECKING_RESUME_DATA -> DownloadStatus.QUEUED
            else -> DownloadStatus.DOWNLOADING
        }

        val fileEntries = mutableListOf<TorrentFileEntry>()
        var primaryVideoPath: String? = null
        if (info != null) {
            val fs = info.files()
            val progressArr = try {
                handle.fileProgress()
            } catch (_: Exception) {
                LongArray(info.numFiles())
            }
            val priorityArr = try {
                handle.filePriorities()
            } catch (_: Exception) {
                null
            }
            var largestVideoSize = -1L
            var firstSelectedPath: String? = null
            for (i in 0 until info.numFiles()) {
                val relPath = fs.filePath(i)
                val name = fs.fileName(i)
                val size = fs.fileSize(i)
                val done = progressArr.getOrNull(i) ?: 0L
                val isVideo = VideoFileUtils.isVideoFile(name)
                val isSelected = priorityArr?.getOrNull(i)?.let { it != Priority.IGNORE } ?: !isAwaitingSelection
                fileEntries.add(
                    TorrentFileEntry(
                        index = i,
                        name = name,
                        relativePath = relPath,
                        sizeBytes = size,
                        downloadedBytes = done,
                        isVideo = isVideo,
                        isSelected = isSelected
                    )
                )
                if (isSelected && firstSelectedPath == null && saveDir != null) {
                    firstSelectedPath = File(saveDir, relPath).absolutePath
                }
                if (isSelected && isVideo && size > largestVideoSize && saveDir != null) {
                    largestVideoSize = size
                    primaryVideoPath = File(saveDir, relPath).absolutePath
                }
            }
            if (primaryVideoPath == null) {
                primaryVideoPath = firstSelectedPath
                    ?: if (info.numFiles() > 0 && saveDir != null) File(saveDir, fs.filePath(0)).absolutePath else null
            }
        }

        val effectiveTotalBytes = if (isAwaitingSelection) {
            info?.totalSize() ?: 0L
        } else {
            st.totalWanted().takeIf { it > 0L } ?: (info?.totalSize() ?: 0L)
        }

        return TorrentLiveStats(
            taskId = taskId,
            title = info?.name()?.takeIf { it.isNotBlank() } ?: st.name()?.takeIf { it.isNotBlank() },
            infoHash = handle.infoHash().toHex().lowercase(),
            totalBytes = effectiveTotalBytes,
            downloadedBytes = st.totalWantedDone(),
            downloadSpeed = st.downloadPayloadRate().toLong().coerceAtLeast(0L),
            uploadSpeed = st.uploadPayloadRate().toLong().coerceAtLeast(0L),
            peers = st.numPeers(),
            status = mappedStatus,
            errorMessage = lastErrorByTaskId[taskId],
            files = fileEntries,
            primaryFilePath = primaryVideoPath
        )
    }

    /**
     * Lightweight, side-effect-free stream descriptor lookup used by LocalStreamServer on each
     * HTTP Range request (never re-boosts header/tail pieces or touches disk).
     */
    fun getStreamDescriptor(taskId: String, fileIndex: Int): TorrentStreamFileDescriptor? {
        val handle = findHandle(taskId) ?: return null
        val info = handle.torrentFile() ?: return null
        val saveDir = saveDirByTaskId[taskId] ?: return null

        val targetIndex = if (fileIndex in 0 until info.numFiles()) {
            fileIndex
        } else {
            findDefaultVideoFileIndex(info).takeIf { it >= 0 } ?: 0
        }

        val fs = info.files()
        return TorrentStreamFileDescriptor(
            taskId = taskId,
            fileIndex = targetIndex,
            file = File(saveDir, fs.filePath(targetIndex)),
            fileName = fs.fileName(targetIndex),
            fileOffsetInTorrent = fs.fileOffset(targetIndex),
            fileLength = fs.fileSize(targetIndex),
            pieceLength = info.pieceLength(),
            totalPieces = info.numPieces()
        )
    }

    /**
     * Prepares a specific file in a torrent for instant streaming-while-downloading:
     * ensures the target file is selected and prioritizes opening header + closing moov/cues pieces once.
     */
    fun prepareFileForStreaming(taskId: String, fileIndex: Int): TorrentStreamFileDescriptor? {
        val handle = findHandle(taskId) ?: return null
        val info = handle.torrentFile() ?: return null
        val saveDir = saveDirByTaskId[taskId] ?: return null

        val targetIndex = if (fileIndex in 0 until info.numFiles()) {
            fileIndex
        } else {
            findDefaultVideoFileIndex(info).takeIf { it >= 0 } ?: 0
        }

        val fs = info.files()
        val fileRelPath = fs.filePath(targetIndex)
        val fileName = fs.fileName(targetIndex)
        val fileOffset = fs.fileOffset(targetIndex)
        val fileSize = fs.fileSize(targetIndex)
        val pieceLength = info.pieceLength()
        val totalPieces = info.numPieces()

        // Mark streaming mode & ensure target file is selected for download
        streamingTasks.add(taskId)
        streamingFileIndexByTaskId[taskId] = targetIndex
        awaitingSelectionTasks.remove(taskId)
        val selectionDir = metaDirByTaskId[taskId] ?: saveDir
        val existingSelection = loadSelectedFileIndices(selectionDir)?.toMutableSet() ?: mutableSetOf()
        if (existingSelection.add(targetIndex)) {
            saveSelectedFileIndices(selectionDir, existingSelection)
        }
        // Keep base file priority at DEFAULT (NOT TOP_PRIORITY!) so our 4-tier piece window
        // (TOP_PRIORITY=7 > SIX=6 > DEFAULT=4 > LOW=1) strictly controls where 100% of bandwidth goes!
        if (handle.filePriority(targetIndex) == Priority.IGNORE) {
            handle.filePriority(targetIndex, Priority.DEFAULT)
        }
        handle.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
        if (handle.status().flags().and_(TorrentFlags.PAUSED).non_zero()) {
            handle.resume()
        }

        // Tighten per-peer request pipeline so seeks pivot at full speed within ~150ms
        applyStreamingQueueTuning(isStreaming = true)

        val descriptor = TorrentStreamFileDescriptor(
            taskId = taskId,
            fileIndex = targetIndex,
            file = File(saveDir, fileRelPath),
            fileName = fileName,
            fileOffsetInTorrent = fileOffset,
            fileLength = fileSize,
            pieceLength = pieceLength,
            totalPieces = totalPieces
        )

        // Focus initial streaming window on opening + tail moov/cues pieces while putting distant pieces at LOW
        applyStreamingPieceWindow(handle, descriptor, startPiece = (fileOffset / pieceLength.coerceAtLeast(1)).toInt(), clearOldDeadlines = false)
        return descriptor
    }

    /**
     * Exits streaming mode when the user closes the player, clearing piece deadlines, restoring normal
     * peer queue depth, and returning the playing file's pieces to Priority.DEFAULT for full-speed background download.
     */
    fun exitStreamingMode(taskId: String) {
        streamingTasks.remove(taskId)
        val streamedFileIdx = streamingFileIndexByTaskId.remove(taskId)
        activeSeekWindowByTaskId.remove(taskId)
        if (streamingTasks.isEmpty()) {
            applyStreamingQueueTuning(isStreaming = false)
        }
        val handle = findHandle(taskId) ?: return
        val info = handle.torrentFile() ?: return
        runCatching {
            handle.clearPieceDeadlines()
            if (streamedFileIdx != null && streamedFileIdx in 0 until info.numFiles()) {
                val fs = info.files()
                val pieceLength = info.pieceLength().coerceAtLeast(1)
                val firstPiece = (fs.fileOffset(streamedFileIdx) / pieceLength).toInt().coerceIn(0, info.numPieces() - 1)
                val lastPiece = ((fs.fileOffset(streamedFileIdx) + fs.fileSize(streamedFileIdx) - 1L).coerceAtLeast(0L) / pieceLength)
                    .toInt().coerceIn(firstPiece, info.numPieces() - 1)
                val priorities = handle.piecePriorities()
                for (p in firstPiece..lastPiece) {
                    if (priorities[p] != Priority.IGNORE) {
                        priorities[p] = Priority.DEFAULT
                    }
                }
                handle.prioritizePieces(priorities)
                boostHeaderAndTailPieces(handle, info, streamedFileIdx, strictStreaming = false)
            }
            handle.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
        }
    }

    /**
     * Seek-focused, 4-tier byte-adaptive piece scheduler for instant seek-to-play:
     * - Tier 1 (TOP_PRIORITY=7, deadline=0..60ms): ONLY the 1–2 immediate critical piece(s) (~2–4 MB)
     * - Tier 2 (SIX=6, deadline=250ms+): immediate playback buffer (~12 MB)
     * - Tier 3 (DEFAULT=4): forward sequential horizon (~32 MB)
     * - Tier 4 (LOW=1): all distant pieces in this file (so 100% of 10 MB/s swarm bandwidth strictly
     *   piles onto Tier 1 -> Tier 2 first, without dropping totalWanted or progress!)
     */
    fun prioritizeByteRange(
        descriptor: TorrentStreamFileDescriptor,
        fileByteOffset: Long,
        isExplicitSeek: Boolean = false
    ) {
        val handle = findHandle(descriptor.taskId) ?: return
        if (descriptor.pieceLength <= 0) return

        val absoluteByte = descriptor.fileOffsetInTorrent + fileByteOffset.coerceAtLeast(0L)
        val fileFirstPiece = (descriptor.fileOffsetInTorrent / descriptor.pieceLength).toInt()
            .coerceIn(0, descriptor.totalPieces - 1)
        val startPiece = (absoluteByte / descriptor.pieceLength).toInt()
            .coerceIn(fileFirstPiece, descriptor.totalPieces - 1)
        val fileLastAbsByte = (descriptor.fileOffsetInTorrent + descriptor.fileLength - 1L).coerceAtLeast(0L)
        val fileLastPiece = (fileLastAbsByte / descriptor.pieceLength).toInt()
            .coerceIn(startPiece, descriptor.totalPieces - 1)

        // Tail-only container probe (MP4 moov atom or MKV Cues at EOF): boost without clearing main playback window
        val isTailProbe = !isExplicitSeek && startPiece >= (fileLastPiece - 2).coerceAtLeast(fileFirstPiece)
        if (isTailProbe) {
            for (p in startPiece..fileLastPiece) {
                if (!handle.havePiece(p)) {
                    handle.piecePriority(p, Priority.TOP_PRIORITY)
                    handle.setPieceDeadline(p, (p - startPiece) * 40)
                }
            }
            return
        }

        val prevWindow = activeSeekWindowByTaskId[descriptor.taskId]
        val isRealJump = isExplicitSeek ||
            prevWindow == null ||
            startPiece < prevWindow.first ||
            startPiece > prevWindow.first + 2

        if (isRealJump) {
            applyStreamingPieceWindow(
                handle = handle,
                descriptor = descriptor,
                startPiece = startPiece,
                clearOldDeadlines = prevWindow != null && (isExplicitSeek || startPiece !in prevWindow)
            )
        }
    }

    private fun applyStreamingPieceWindow(
        handle: TorrentHandle,
        descriptor: TorrentStreamFileDescriptor,
        startPiece: Int,
        clearOldDeadlines: Boolean
    ) {
        val pieceLength = descriptor.pieceLength.coerceAtLeast(1)
        val fileFirstPiece = (descriptor.fileOffsetInTorrent / pieceLength).toInt()
            .coerceIn(0, descriptor.totalPieces - 1)
        val fileLastAbsByte = (descriptor.fileOffsetInTorrent + descriptor.fileLength - 1L).coerceAtLeast(0L)
        val fileLastPiece = (fileLastAbsByte / pieceLength).toInt()
            .coerceIn(fileFirstPiece, descriptor.totalPieces - 1)
        val clampedStart = startPiece.coerceIn(fileFirstPiece, fileLastPiece)

        val criticalCount = computeCriticalPieceCount(pieceLength)
        val bufferCount = computeLookaheadPieceCount(pieceLength)
        val horizonCount = ((32L * 1024L * 1024L) / pieceLength.toLong()).toInt().coerceIn(4, 24)

        val criticalEnd = (clampedStart + criticalCount - 1).coerceAtMost(fileLastPiece)
        val bufferEnd = (clampedStart + bufferCount).coerceAtMost(fileLastPiece)
        val horizonEnd = (bufferEnd + horizonCount).coerceAtMost(fileLastPiece)
        val tailProtectStart = (fileLastPiece - 1).coerceAtLeast(fileFirstPiece)

        if (clearOldDeadlines) {
            runCatching { handle.clearPieceDeadlines() }
        }

        // Atomically set strict 4-tier priority across the entire playing file in 1 JNI call (< 1ms)
        runCatching {
            val priorities = handle.piecePriorities()
            for (p in fileFirstPiece..fileLastPiece) {
                if (priorities[p] == Priority.IGNORE) continue
                priorities[p] = when {
                    p in clampedStart..criticalEnd -> Priority.TOP_PRIORITY
                    p in (criticalEnd + 1)..bufferEnd -> Priority.SIX
                    p in (bufferEnd + 1)..horizonEnd -> Priority.DEFAULT
                    // Keep still-missing header (first 2) and tail moov (last 2) pieces ready at SIX
                    (p <= fileFirstPiece + 1 || p >= tailProtectStart) && !handle.havePiece(p) -> Priority.SIX
                    else -> Priority.LOW
                }
            }
            handle.prioritizePieces(priorities)
        }

        activeSeekWindowByTaskId[descriptor.taskId] = clampedStart..bufferEnd

        // Set tight deadlines on missing Tier 1 & Tier 2 pieces so peers pile onto clampedStart immediately
        for (p in clampedStart..bufferEnd) {
            if (!handle.havePiece(p)) {
                val offset = p - clampedStart
                val deadlineMs = if (offset < criticalCount) {
                    offset * 50
                } else {
                    250 + (offset - criticalCount) * 250
                }
                handle.setPieceDeadline(p, deadlineMs)
            }
        }
        // Protect un-downloaded container tail moov pieces with a gentle deadline so startup never stalls
        for (p in tailProtectStart..fileLastPiece) {
            if (p !in clampedStart..bufferEnd && !handle.havePiece(p)) {
                handle.setPieceDeadline(p, 150)
            }
        }
    }

    /**
     * Returns the REAL contiguous buffered end fraction (0f..1f) starting from [currentFraction]
     * (scanning verified on-disk pieces forward), so the seekbar accurately reflects what can play instantly.
     */
    fun getContiguousBufferedFraction(
        taskId: String,
        fileIndex: Int,
        currentFraction: Float
    ): Float {
        val handle = findHandle(taskId) ?: return 0f
        val descriptor = getStreamDescriptor(taskId, fileIndex) ?: return 0f
        if (descriptor.pieceLength <= 0 || descriptor.fileLength <= 0L) return 0f

        val fileFirstPiece = (descriptor.fileOffsetInTorrent / descriptor.pieceLength).toInt()
            .coerceIn(0, descriptor.totalPieces - 1)
        val fileLastAbsByte = (descriptor.fileOffsetInTorrent + descriptor.fileLength - 1L).coerceAtLeast(0L)
        val fileLastPiece = (fileLastAbsByte / descriptor.pieceLength).toInt()
            .coerceIn(fileFirstPiece, descriptor.totalPieces - 1)
        val totalFilePieces = (fileLastPiece - fileFirstPiece + 1).coerceAtLeast(1)

        val currentOffsetInFile = (currentFraction.coerceIn(0f, 1f) * totalFilePieces).toInt()
            .coerceIn(0, totalFilePieces - 1)
        var p = fileFirstPiece + currentOffsetInFile
        if (!handle.havePiece(p)) {
            return currentFraction.coerceIn(0f, 1f)
        }
        while (p <= fileLastPiece && handle.havePiece(p)) {
            p++
        }
        val bufferedPiecesFromStart = (p - fileFirstPiece).coerceIn(0, totalFilePieces)
        return (bufferedPiecesFromStart.toFloat() / totalFilePieces.toFloat()).coerceIn(0f, 1f)
    }

    internal fun computeCriticalPieceCount(pieceLength: Int): Int {
        if (pieceLength <= 0) return 1
        return when {
            pieceLength >= 2 * 1024 * 1024 -> 1
            pieceLength >= 1 * 1024 * 1024 -> 2
            pieceLength >= 512 * 1024 -> 3
            else -> 4
        }
    }

    internal fun computeLookaheadPieceCount(pieceLength: Int): Int {
        if (pieceLength <= 0) return 5
        val targetBytes = 12L * 1024L * 1024L
        return (targetBytes / pieceLength.toLong()).toInt().coerceIn(2, 10)
    }

    fun havePiece(taskId: String, pieceIndex: Int): Boolean {
        val handle = findHandle(taskId) ?: return false
        return handle.havePiece(pieceIndex)
    }

    /**
     * Suspends cleanly until [pieceIndex] has been downloaded and verified on disk,
     * waking immediately on PieceFinishedAlert (with 50ms fallback poll instead of 400ms).
     */
    suspend fun awaitPiece(taskId: String, pieceIndex: Int, timeoutMs: Long = 30_000L): Boolean {
        var handle = findHandle(taskId) ?: return false
        if (handle.havePiece(pieceIndex)) return true

        handle.piecePriority(pieceIndex, Priority.TOP_PRIORITY)
        handle.setPieceDeadline(pieceIndex, 0)

        val deadlineAt = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadlineAt) {
            handle = findHandle(taskId) ?: return false
            if (handle.havePiece(pieceIndex)) return true
            withTimeoutOrNull(50L) {
                pieceFinishedEvents.first { (tId, pIdx) -> tId == taskId && pIdx == pieceIndex }
            }
            handle = findHandle(taskId) ?: return false
            if (handle.havePiece(pieceIndex)) return true
        }
        return findHandle(taskId)?.havePiece(pieceIndex) == true
    }

    /**
     * Periodically checks active tasks with low peer count or 0 speed:
     * injects refreshed trackers, forces tracker/DHT/LSD re-announce, and runs direct DHT peer lookup if stuck.
     */
    private fun startPeerWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            var ticks = 0
            while (isActive && started) {
                delay(15_000L)
                ticks++
                if (ticks % 120 == 0) {
                    refreshLiveTrackers(force = false)
                }

                for ((taskId, hashHex) in infoHashHexByTaskId) {
                    if (awaitingSelectionTasks.contains(taskId)) continue
                    val handle = findHandle(taskId) ?: continue
                    val st = runCatching { handle.status() }.getOrNull() ?: continue
                    val isPaused = st.flags().and_(TorrentFlags.PAUSED).non_zero()
                    if (isPaused || st.isFinished) continue

                    val needsBoost = st.state() == TorrentStatus.State.DOWNLOADING_METADATA ||
                        st.numPeers() < 5 ||
                        st.downloadPayloadRate() < 4096

                    if (needsBoost) {
                        runCatching {
                            injectTrackersIntoHandle(handle, liveTrackers)
                            handle.forceReannounce(0, -1, TorrentHandle.IGNORE_MIN_INTERVAL)
                            handle.forceDHTAnnounce()
                            handle.forceLSDAnnounce()
                        }
                        if (st.numPeers() == 0 && hashHex.length == 40) {
                            runCatching {
                                sessionManager.dhtAnnounce(Sha1Hash.parseHex(hashHex))
                            }
                        }
                    }
                }
            }
        }
    }

    private fun refreshLiveTrackers(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastTrackerRefreshMs < 25 * 60_000L) return

        val fetched = LinkedHashSet<String>()
        for (url in TRACKER_LIST_URLS) {
            val ok = runCatching {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "Mozilla/5.0")
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use false
                    val body = resp.body?.string().orEmpty()
                    val parsed = parseTrackerListText(body)
                    if (parsed.isNotEmpty()) {
                        fetched.addAll(parsed)
                        true
                    } else {
                        false
                    }
                }
            }.getOrDefault(false)
            if (ok && fetched.size >= 40) break
        }

        // Always merge with verified fallback pool (prioritizing HTTPS/HTTP + top UDP)
        fetched.addAll(DEFAULT_PUBLIC_TRACKERS)
        liveTrackers = fetched.toList().take(90)
        lastTrackerRefreshMs = now

        // Inject newly fetched trackers into any already-running handles immediately
        if (started) {
            for (taskId in infoHashHexByTaskId.keys) {
                val handle = findHandle(taskId) ?: continue
                runCatching { injectTrackersIntoHandle(handle, liveTrackers) }
            }
        }
    }

    private fun fetchCachedTorrentMetadata(infoHashHex: String, saveDir: File): File? {
        val upper = infoHashHex.uppercase()
        val url = "https://itorrents.org/torrent/$upper.torrent"
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/131.0.0.0")
                .header("Accept", "application/x-bittorrent,*/*")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val bytes = resp.body?.bytes() ?: return@use null
                // Basic bencode dictionary sanity check ('d' ... 'e')
                if (bytes.size < 64 || bytes[0] != 'd'.code.toByte()) return@use null
                val out = File(saveDir, "cached_$upper.torrent")
                out.writeBytes(bytes)
                out
            }
        }.getOrNull()
    }

    private fun injectTrackersIntoHandle(handle: TorrentHandle, trackers: List<String>) {
        val existing = runCatching {
            handle.trackers().map { it.url().lowercase() }.toHashSet()
        }.getOrDefault(HashSet())

        var added = 0
        for (url in trackers) {
            if (existing.add(url.lowercase())) {
                runCatching {
                    val entry = AnnounceEntry(url)
                    entry.tier((added / 8).toShort())
                    handle.addTracker(entry)
                }
                added++
                if (added >= 60) break
            }
        }
    }

    private fun boostHeaderAndTailPieces(
        handle: TorrentHandle,
        info: TorrentInfo,
        fileIndex: Int,
        strictStreaming: Boolean
    ) {
        val fs = info.files()
        val pieceLength = info.pieceLength()
        if (pieceLength <= 0) return

        val fileStart = fs.fileOffset(fileIndex)
        val fileSize = fs.fileSize(fileIndex)
        val firstPiece = (fileStart / pieceLength).toInt().coerceIn(0, info.numPieces() - 1)
        val lastPiece = ((fileStart + fileSize - 1L).coerceAtLeast(0L) / pieceLength)
            .toInt()
            .coerceIn(firstPiece, info.numPieces() - 1)
        val totalFilePieces = (lastPiece - firstPiece + 1).coerceAtLeast(1)

        // Front-load the opening ~10% (up to 48 MB) at Priority.FIVE/SIX so background downloads
        // build a genuinely contiguous playable runway from 00:00 while keeping rarest-first swarm speed!
        val openingBytesTarget = minOf((fileSize / 10L).coerceAtLeast(8L * 1024L * 1024L), 48L * 1024L * 1024L)
        val openingPieceCount = (openingBytesTarget / pieceLength.toLong()).toInt().coerceIn(4, totalFilePieces)
        val headPriorityCount = minOf(4, openingPieceCount)

        for (p in firstPiece..(firstPiece + openingPieceCount - 1).coerceAtMost(lastPiece)) {
            if (!handle.havePiece(p)) {
                val isImmediateHead = (p - firstPiece) < headPriorityCount
                handle.piecePriority(
                    p,
                    when {
                        strictStreaming && isImmediateHead -> Priority.TOP_PRIORITY
                        isImmediateHead -> Priority.SIX
                        else -> Priority.FIVE
                    }
                )
                if (strictStreaming && isImmediateHead) {
                    handle.setPieceDeadline(p, (p - firstPiece) * 100)
                }
            }
        }

        // Protect closing trailer pieces (MP4 moov atom / MKV Cues index)
        val tailStart = (lastPiece - 1).coerceAtLeast(firstPiece)
        for (p in tailStart..lastPiece) {
            if (!handle.havePiece(p)) {
                handle.piecePriority(p, if (strictStreaming) Priority.TOP_PRIORITY else Priority.SIX)
                if (strictStreaming) {
                    handle.setPieceDeadline(p, 50)
                }
            }
        }
    }

    private fun findDefaultVideoFileIndex(info: TorrentInfo, allowedIndices: Set<Int>? = null): Int {
        val fs = info.files()
        var bestIdx = -1
        var bestSize = -1L
        for (i in 0 until info.numFiles()) {
            if (allowedIndices != null && i !in allowedIndices) continue
            val name = fs.fileName(i)
            val size = fs.fileSize(i)
            if (VideoFileUtils.isVideoFile(name) && size > bestSize) {
                bestSize = size
                bestIdx = i
            }
        }
        return bestIdx
    }

    internal fun parseTrackerListText(raw: String): List<String> {
        return raw.lineSequence()
            .map { it.trim() }
            .filter { line ->
                line.isNotEmpty() &&
                    !line.startsWith("#") &&
                    (line.startsWith("http://", ignoreCase = true) ||
                        line.startsWith("https://", ignoreCase = true) ||
                        line.startsWith("udp://", ignoreCase = true))
            }
            .distinct()
            .toList()
    }

    internal fun extractTrackersFromMagnet(magnetUri: String): List<String> {
        return Regex("""[?&]tr=([^&]+)""", RegexOption.IGNORE_CASE)
            .findAll(magnetUri)
            .mapNotNull { m ->
                runCatching {
                    java.net.URLDecoder.decode(m.groupValues[1], StandardCharsets.UTF_8.name()).trim()
                }.getOrNull()
            }
            .filter { it.isNotBlank() }
            .distinct()
            .toList()
    }

    internal fun enrichMagnetWithTrackers(magnetUri: String, trackers: List<String> = liveTrackers): String {
        val existingLower = extractTrackersFromMagnet(magnetUri).map { it.lowercase() }.toHashSet()
        val sb = StringBuilder(magnetUri)
        var added = 0
        for (tracker in trackers) {
            if (existingLower.add(tracker.lowercase())) {
                val encoded = URLEncoder.encode(tracker, StandardCharsets.UTF_8.name())
                sb.append("&tr=").append(encoded)
                added++
                if (added >= 60) break
            }
        }
        return sb.toString()
    }

    private fun ensureStarted() {
        if (!started) start()
    }
}
