package com.thunderstream.app.engine

import com.thunderstream.app.data.DownloadStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.RandomAccessFile
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class HttpLiveStats(
    val taskId: String,
    val title: String,
    val localFile: File,
    val totalBytes: Long,
    val downloadedBytes: Long,
    val downloadSpeed: Long,
    val status: DownloadStatus,
    val errorMessage: String? = null
)

/**
 * Resumable HTTP/HTTPS download engine built on OkHttp.
 * Writes sequentially to disk so LocalStreamServer can play partial video files immediately
 * (边下边播) as soon as initial bytes arrive.
 */
class HttpDownloadEngine {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val jobs = ConcurrentHashMap<String, Job>()
    private val states = ConcurrentHashMap<String, HttpLiveStats>()
    private val urls = ConcurrentHashMap<String, String>()
    private val dirs = ConcurrentHashMap<String, File>()

    private val _progressEvents = MutableSharedFlow<Pair<String, Long>>(extraBufferCapacity = 256)
    val progressEvents: SharedFlow<Pair<String, Long>> = _progressEvents.asSharedFlow()

    fun startDownload(
        taskId: String,
        url: String,
        saveDir: File,
        suggestedFileName: String,
        existingFilePath: String? = null
    ) {
        saveDir.mkdirs()
        urls[taskId] = url
        dirs[taskId] = saveDir

        val safeName = sanitizeFileName(suggestedFileName)
        val initialFile = existingFilePath?.let { File(it) }?.takeIf { it.parentFile != null }
            ?: File(saveDir, safeName)

        jobs[taskId]?.cancel()
        val job = scope.launch {
            runDownloadLoop(taskId, url, saveDir, initialFile)
        }
        jobs[taskId] = job
    }

    fun pause(taskId: String) {
        jobs.remove(taskId)?.cancel()
        states.computeIfPresent(taskId) { _, cur ->
            if (cur.status == DownloadStatus.COMPLETED) cur
            else cur.copy(status = DownloadStatus.PAUSED, downloadSpeed = 0L)
        }
    }

    fun resume(taskId: String) {
        val url = urls[taskId] ?: return
        val dir = dirs[taskId] ?: return
        val cur = states[taskId]
        startDownload(
            taskId = taskId,
            url = url,
            saveDir = dir,
            suggestedFileName = cur?.title ?: "download.bin",
            existingFilePath = cur?.localFile?.absolutePath
        )
    }

    fun remove(taskId: String, deleteFiles: Boolean) {
        jobs.remove(taskId)?.cancel()
        val st = states.remove(taskId)
        urls.remove(taskId)
        dirs.remove(taskId)
        if (deleteFiles) {
            st?.localFile?.delete()
        }
    }

    fun getLiveStats(taskId: String): HttpLiveStats? = states[taskId]

    suspend fun awaitBytes(taskId: String, requiredEndExclusive: Long, timeoutMs: Long = 20_000L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val st = states[taskId] ?: return false
            if (st.downloadedBytes >= requiredEndExclusive || st.status == DownloadStatus.COMPLETED) {
                return true
            }
            if (st.status == DownloadStatus.ERROR || st.status == DownloadStatus.PAUSED) {
                return st.downloadedBytes >= requiredEndExclusive
            }
            delay(80L)
        }
        val st = states[taskId]
        return st != null && (st.downloadedBytes >= requiredEndExclusive || st.status == DownloadStatus.COMPLETED)
    }

    private suspend fun runDownloadLoop(
        taskId: String,
        url: String,
        saveDir: File,
        initialTarget: File
    ) {
        var targetFile = initialTarget
        val existingBytes = if (targetFile.exists()) targetFile.length() else 0L

        states[taskId] = HttpLiveStats(
            taskId = taskId,
            title = targetFile.name,
            localFile = targetFile,
            totalBytes = 0L,
            downloadedBytes = existingBytes,
            downloadSpeed = 0L,
            status = DownloadStatus.DOWNLOADING
        )

        try {
            val userAgents = listOf(
                "ThunderStream/1.0 (Android)",
                "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
            )
            var response: okhttp3.Response? = null
            for ((idx, ua) in userAgents.withIndex()) {
                val requestBuilder = Request.Builder()
                    .url(url)
                    .header("User-Agent", ua)
                    .header("Accept", "*/*")
                if (existingBytes > 0L) {
                    requestBuilder.header("Range", "bytes=$existingBytes-")
                }
                val candidate = client.newCall(requestBuilder.build()).execute()
                if (candidate.code == 403 && idx < userAgents.lastIndex) {
                    candidate.close()
                    continue
                }
                response = candidate
                break
            }

            (response ?: throw IllegalStateException("HTTP 请求未返回响应")).use { resp ->
                if (!resp.isSuccessful && resp.code != 206) {
                    if (resp.code == 416 && existingBytes > 0L) {
                        // Already completely downloaded
                        states[taskId] = states[taskId]!!.copy(
                            totalBytes = existingBytes,
                            downloadedBytes = existingBytes,
                            downloadSpeed = 0L,
                            status = DownloadStatus.COMPLETED
                        )
                        return
                    }
                    throw IllegalStateException("HTTP ${resp.code} ${resp.message}")
                }

                // Refine filename from Content-Disposition if we haven't started writing yet
                if (existingBytes == 0L) {
                    extractFileName(resp.header("Content-Disposition"))?.let { serverName ->
                        val refined = File(saveDir, sanitizeFileName(serverName))
                        if (refined.absolutePath != targetFile.absolutePath) {
                            targetFile = refined
                        }
                    }
                }

                val isPartial = resp.code == 206
                val contentLength = resp.body?.contentLength() ?: -1L
                val totalSize = when {
                    isPartial && contentLength > 0L -> existingBytes + contentLength
                    contentLength > 0L -> contentLength
                    else -> 0L
                }
                val startOffset = if (isPartial) existingBytes else 0L

                val body = resp.body ?: throw IllegalStateException("空响应体")
                targetFile.parentFile?.mkdirs()

                RandomAccessFile(targetFile, "rw").use { raf ->
                    if (!isPartial) {
                        raf.setLength(0L)
                    }
                    raf.seek(startOffset)

                    val input = body.byteStream()
                    val buffer = ByteArray(64 * 1024)
                    var downloaded = startOffset
                    var windowBytes = 0L
                    var lastTick = System.currentTimeMillis()
                    var currentSpeed = 0L

                    states[taskId] = HttpLiveStats(
                        taskId = taskId,
                        title = targetFile.name,
                        localFile = targetFile,
                        totalBytes = totalSize,
                        downloadedBytes = downloaded,
                        downloadSpeed = 0L,
                        status = DownloadStatus.DOWNLOADING
                    )

                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        raf.write(buffer, 0, read)
                        downloaded += read
                        windowBytes += read

                        val now = System.currentTimeMillis()
                        val elapsed = now - lastTick
                        if (elapsed >= 400L) {
                            currentSpeed = (windowBytes * 1000L) / elapsed.coerceAtLeast(1L)
                            windowBytes = 0L
                            lastTick = now
                            states[taskId] = states[taskId]!!.copy(
                                downloadedBytes = downloaded,
                                totalBytes = if (totalSize > 0L) totalSize else downloaded,
                                downloadSpeed = currentSpeed
                            )
                            _progressEvents.tryEmit(taskId to downloaded)
                        }
                    }

                    val finalTotal = if (totalSize > 0L) totalSize else downloaded
                    states[taskId] = states[taskId]!!.copy(
                        downloadedBytes = downloaded,
                        totalBytes = finalTotal,
                        downloadSpeed = 0L,
                        status = DownloadStatus.COMPLETED
                    )
                    _progressEvents.tryEmit(taskId to downloaded)
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            states.computeIfPresent(taskId) { _, cur ->
                cur.copy(
                    status = DownloadStatus.ERROR,
                    downloadSpeed = 0L,
                    errorMessage = e.message ?: "HTTP 下载失败"
                )
            }
        }
    }

    private fun extractFileName(disposition: String?): String? {
        if (disposition.isNullOrBlank()) return null
        val utf8Match = Regex("filename\\*=UTF-8''([^;]+)", RegexOption.IGNORE_CASE).find(disposition)
        if (utf8Match != null) {
            return try {
                URLDecoder.decode(utf8Match.groupValues[1].trim('"'), StandardCharsets.UTF_8.name())
            } catch (_: Exception) {
                utf8Match.groupValues[1].trim('"')
            }
        }
        val plainMatch = Regex("filename=\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(disposition)
        return plainMatch?.groupValues?.getOrNull(1)?.trim()
    }

    private fun sanitizeFileName(name: String): String {
        val cleaned = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
        return cleaned.ifBlank { "download_${System.currentTimeMillis() % 100000}.bin" }
    }
}
