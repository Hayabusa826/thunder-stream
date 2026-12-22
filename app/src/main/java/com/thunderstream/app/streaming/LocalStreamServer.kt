package com.thunderstream.app.streaming

import com.thunderstream.app.data.VideoFileUtils
import com.thunderstream.app.engine.Ed2kDownloadEngine
import com.thunderstream.app.engine.HttpDownloadEngine
import com.thunderstream.app.engine.TorrentDownloadEngine
import com.thunderstream.app.engine.TorrentStreamFileDescriptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets

/**
 * Built-in local HTTP/1.1 Range Streaming Proxy (127.0.0.1:<port>).
 *
 * Bridges BitTorrent piece-level downloading and HTTP partial downloads to LibVLC
 * so virtually any video format (MKV, MP4, AVI, RMVB, FLV, WMV, MOV, TS...) can
 * stream and seek smoothly while downloading (边下边播).
 */
class LocalStreamServer(
    private val torrentEngine: TorrentDownloadEngine,
    private val httpEngine: HttpDownloadEngine,
    private val ed2kEngine: Ed2kDownloadEngine
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    @Volatile
    var port: Int = -1
        private set

    @Synchronized
    fun start(): Int {
        if (port > 0 && serverSocket?.isClosed == false) return port
        val socket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        serverSocket = socket
        port = socket.localPort

        acceptJob = scope.launch {
            while (isActive && !socket.isClosed) {
                try {
                    val client = socket.accept()
                    launch { handleClient(client) }
                } catch (_: SocketException) {
                    break
                } catch (_: Exception) {
                }
            }
        }
        return port
    }

    @Synchronized
    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        port = -1
    }

    fun buildTorrentStreamUrl(taskId: String, fileIndex: Int): String {
        val activePort = start()
        return "http://127.0.0.1:$activePort/stream/bt/$taskId/$fileIndex"
    }

    fun buildHttpStreamUrl(taskId: String): String {
        val activePort = start()
        return "http://127.0.0.1:$activePort/stream/http/$taskId"
    }

    fun buildEd2kStreamUrl(taskId: String): String {
        val activePort = start()
        return "http://127.0.0.1:$activePort/stream/ed2k/$taskId"
    }

    private suspend fun handleClient(socket: Socket) {
        socket.use { client ->
            client.soTimeout = 30_000
            runCatching {
                client.tcpNoDelay = true
                client.sendBufferSize = 512 * 1024
            }
            val reader = BufferedReader(InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII))
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore('?')

            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isBlank()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] =
                        line.substring(colon + 1).trim()
                }
            }

            val output = client.getOutputStream()
            val rangeHeader = headers["range"]
            val segments = path.trim('/').split('/')

            when {
                segments.size == 4 && segments[0] == "stream" && segments[1] == "bt" -> {
                    val taskId = segments[2]
                    val fileIndex = segments[3].toIntOrNull() ?: 0
                    streamTorrentFile(taskId, fileIndex, method == "HEAD", rangeHeader, output)
                }

                segments.size == 3 && segments[0] == "stream" && segments[1] == "http" -> {
                    val taskId = segments[2]
                    streamHttpFile(taskId, method == "HEAD", rangeHeader, output)
                }

                segments.size == 3 && segments[0] == "stream" && segments[1] == "ed2k" -> {
                    val taskId = segments[2]
                    streamEd2kFile(taskId, method == "HEAD", rangeHeader, output)
                }

                else -> sendSimpleError(output, 404, "Not Found")
            }
        }
    }

    private suspend fun streamTorrentFile(
        taskId: String,
        fileIndex: Int,
        headOnly: Boolean,
        rangeHeader: String?,
        output: OutputStream
    ) {
        // Fast side-effect-free lookup (falls back to prepareFileForStreaming only if not yet prepared)
        val descriptor = torrentEngine.getStreamDescriptor(taskId, fileIndex)
            ?: torrentEngine.prepareFileForStreaming(taskId, fileIndex)
        if (descriptor == null || descriptor.fileLength <= 0L) {
            sendSimpleError(output, 404, "Torrent stream not ready")
            return
        }

        val totalLength = descriptor.fileLength
        val range = parseRangeHeader(rangeHeader, totalLength)
        if (range == null) {
            sendSimpleError(output, 416, "Requested Range Not Satisfiable")
            return
        }

        val (start, end) = range
        val contentLength = (end - start) + 1L
        val mime = VideoFileUtils.guessMimeType(descriptor.fileName)

        writeResponseHeaders(
            output = output,
            isPartial = rangeHeader != null,
            mimeType = mime,
            start = start,
            end = end,
            totalLength = totalLength,
            contentLength = contentLength
        )
        if (headOnly) return

        // Stream requested byte range piece by piece (never cancel concurrent LibVLC header/moov probes!)
        streamTorrentBytes(descriptor, start, end, output = output)
    }

    private suspend fun streamTorrentBytes(
        descriptor: TorrentStreamFileDescriptor,
        startOffset: Long,
        endOffset: Long,
        output: OutputStream
    ) {
        var cursor = startOffset
        val buffer = ByteArray(128 * 1024)

        // Prioritize initial range immediately
        torrentEngine.prioritizeByteRange(descriptor, cursor, isExplicitSeek = false)

        // Wait for the first target piece so the underlying file exists on disk
        val firstPiece = byteToPiece(descriptor, cursor)
        if (!torrentEngine.awaitPiece(descriptor.taskId, firstPiece, timeoutMs = 45_000L)) {
            return
        }

        val file: File = descriptor.file
        if (!file.exists()) return

        var lastPrioritizedPiece = firstPiece
        RandomAccessFile(file, "r").use { raf ->
            while (cursor <= endOffset && currentCoroutineContext().isActive) {
                val pieceIndex = byteToPiece(descriptor, cursor)
                if (pieceIndex != lastPrioritizedPiece) {
                    torrentEngine.prioritizeByteRange(descriptor, cursor, isExplicitSeek = false)
                    lastPrioritizedPiece = pieceIndex
                }

                if (!torrentEngine.havePiece(descriptor.taskId, pieceIndex)) {
                    val ready = torrentEngine.awaitPiece(descriptor.taskId, pieceIndex, timeoutMs = 30_000L)
                    if (!ready || !currentCoroutineContext().isActive) return
                }

                // Calculate maximum contiguous bytes safe to read inside this verified piece
                val absPos = descriptor.fileOffsetInTorrent + cursor
                val pieceEndAbs = ((pieceIndex + 1L) * descriptor.pieceLength.toLong()) - 1L
                val fileEndAbs = descriptor.fileOffsetInTorrent + endOffset
                val readableUntilAbs = minOf(pieceEndAbs, fileEndAbs)
                val bytesAvailableInPiece = (readableUntilAbs - absPos + 1L).coerceAtLeast(1L)
                val toRead = minOf(buffer.size.toLong(), bytesAvailableInPiece).toInt()

                raf.seek(cursor)
                val read = raf.read(buffer, 0, toRead)
                if (read <= 0) break

                try {
                    output.write(buffer, 0, read)
                    output.flush()
                } catch (_: Exception) {
                    // Client closed socket (e.g. seek or player closed)
                    return
                }
                cursor += read
            }
        }
    }

    private suspend fun streamHttpFile(
        taskId: String,
        headOnly: Boolean,
        rangeHeader: String?,
        output: OutputStream
    ) {
        val stats = httpEngine.getLiveStats(taskId)
        if (stats == null) {
            sendSimpleError(output, 404, "HTTP task not found")
            return
        }

        val totalLength = stats.totalBytes.takeIf { it > 0L }
            ?: stats.localFile.length().takeIf { it > 0L }
            ?: run {
                // Wait briefly for initial headers/bytes to arrive
                httpEngine.awaitBytes(taskId, 64 * 1024L, timeoutMs = 15_000L)
                val refreshed = httpEngine.getLiveStats(taskId)
                refreshed?.totalBytes?.takeIf { it > 0L } ?: refreshed?.localFile?.length() ?: 0L
            }

        if (totalLength <= 0L) {
            sendSimpleError(output, 503, "Stream buffering")
            return
        }

        val range = parseRangeHeader(rangeHeader, totalLength)
        if (range == null) {
            sendSimpleError(output, 416, "Requested Range Not Satisfiable")
            return
        }

        val (start, end) = range
        val contentLength = (end - start) + 1L
        val mime = VideoFileUtils.guessMimeType(stats.title)

        writeResponseHeaders(
            output = output,
            isPartial = rangeHeader != null,
            mimeType = mime,
            start = start,
            end = end,
            totalLength = totalLength,
            contentLength = contentLength
        )
        if (headOnly) return

        var cursor = start
        val buffer = ByteArray(64 * 1024)
        if (!httpEngine.awaitBytes(taskId, minOf(cursor + 32 * 1024L, end + 1L), timeoutMs = 25_000L)) {
            return
        }

        val file = stats.localFile
        if (!file.exists()) return

        RandomAccessFile(file, "r").use { raf ->
            while (cursor <= end) {
                val targetChunkEnd = minOf(cursor + buffer.size.toLong(), end + 1L)
                val live = httpEngine.getLiveStats(taskId)
                if (live != null && live.downloadedBytes < targetChunkEnd) {
                    val ok = httpEngine.awaitBytes(taskId, targetChunkEnd, timeoutMs = 20_000L)
                    if (!ok && (httpEngine.getLiveStats(taskId)?.downloadedBytes ?: 0L) <= cursor) {
                        return
                    }
                }

                val availableNow = (httpEngine.getLiveStats(taskId)?.downloadedBytes ?: file.length())
                    .coerceAtMost(end + 1L)
                val toRead = minOf(buffer.size.toLong(), (availableNow - cursor).coerceAtLeast(0L)).toInt()
                if (toRead <= 0) break

                raf.seek(cursor)
                val read = raf.read(buffer, 0, toRead)
                if (read <= 0) break

                try {
                    output.write(buffer, 0, read)
                    output.flush()
                } catch (_: Exception) {
                    return
                }
                cursor += read
            }
        }
    }

    private suspend fun streamEd2kFile(
        taskId: String,
        headOnly: Boolean,
        rangeHeader: String?,
        output: OutputStream
    ) {
        val stats = ed2kEngine.getLiveStats(taskId)
        if (stats == null || stats.totalBytes <= 0L) {
            sendSimpleError(output, 404, "eD2k task not found")
            return
        }

        val totalLength = stats.totalBytes
        val range = parseRangeHeader(rangeHeader, totalLength)
        if (range == null) {
            sendSimpleError(output, 416, "Requested Range Not Satisfiable")
            return
        }

        val (start, end) = range
        val contentLength = (end - start) + 1L
        val mime = VideoFileUtils.guessMimeType(stats.title)

        writeResponseHeaders(
            output = output,
            isPartial = rangeHeader != null,
            mimeType = mime,
            start = start,
            end = end,
            totalLength = totalLength,
            contentLength = contentLength
        )
        if (headOnly) return

        var cursor = start
        val buffer = ByteArray(64 * 1024)
        ed2kEngine.prioritizeByteRange(taskId, cursor)

        if (!ed2kEngine.awaitByteRange(taskId, cursor, minOf(cursor + 64 * 1024L - 1L, end), timeoutMs = 45_000L)) {
            return
        }

        val file = stats.localFile
        if (!file.exists()) return

        RandomAccessFile(file, "r").use { raf ->
            while (cursor <= end) {
                val segEnd = minOf(cursor + buffer.size.toLong() - 1L, end)
                if (!ed2kEngine.isByteRangeReady(taskId, cursor, segEnd)) {
                    ed2kEngine.prioritizeByteRange(taskId, cursor)
                    val ready = ed2kEngine.awaitByteRange(taskId, cursor, segEnd, timeoutMs = 35_000L)
                    if (!ready) return
                }

                val toRead = (segEnd - cursor + 1L).toInt()
                raf.seek(cursor)
                val read = raf.read(buffer, 0, toRead)
                if (read <= 0) break

                try {
                    output.write(buffer, 0, read)
                    output.flush()
                } catch (_: Exception) {
                    return
                }
                cursor += read
            }
        }
    }

    private fun byteToPiece(descriptor: TorrentStreamFileDescriptor, fileByteOffset: Long): Int {
        val absByte = descriptor.fileOffsetInTorrent + fileByteOffset
        return (absByte / descriptor.pieceLength).toInt()
            .coerceIn(0, descriptor.totalPieces - 1)
    }

    private fun parseRangeHeader(rangeHeader: String?, totalLength: Long): Pair<Long, Long>? {
        if (rangeHeader.isNullOrBlank()) return 0L to (totalLength - 1L)
        val trimmed = rangeHeader.trim()
        if (!trimmed.startsWith("bytes=", ignoreCase = true)) return 0L to (totalLength - 1L)
        val spec = trimmed.substringAfter('=').substringBefore(',').trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return null

        val startStr = spec.substring(0, dash).trim()
        val endStr = spec.substring(dash + 1).trim()

        return if (startStr.isEmpty()) {
            val suffix = endStr.toLongOrNull() ?: return null
            val start = (totalLength - suffix).coerceAtLeast(0L)
            start to (totalLength - 1L)
        } else {
            val start = startStr.toLongOrNull() ?: return null
            val end = if (endStr.isEmpty()) totalLength - 1L else (endStr.toLongOrNull() ?: return null)
            if (start < 0 || start >= totalLength || end < start) null
            else start to end.coerceAtMost(totalLength - 1L)
        }
    }

    private fun writeResponseHeaders(
        output: OutputStream,
        isPartial: Boolean,
        mimeType: String,
        start: Long,
        end: Long,
        totalLength: Long,
        contentLength: Long
    ) {
        val statusLine = if (isPartial) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
        val sb = StringBuilder()
        sb.append(statusLine).append("\r\n")
        sb.append("Content-Type: ").append(mimeType).append("\r\n")
        sb.append("Accept-Ranges: bytes\r\n")
        sb.append("Content-Length: ").append(contentLength).append("\r\n")
        if (isPartial) {
            sb.append("Content-Range: bytes ").append(start).append("-").append(end)
                .append("/").append(totalLength).append("\r\n")
        }
        sb.append("Connection: close\r\n\r\n")
        output.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
        output.flush()
    }

    private fun sendSimpleError(output: OutputStream, code: Int, message: String) {
        val response = "HTTP/1.1 $code $message\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        try {
            output.write(response.toByteArray(StandardCharsets.US_ASCII))
            output.flush()
        } catch (_: Exception) {
        }
    }
}
