package com.thunderstream.desktop.player

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import com.sun.jna.NativeLibrary
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import uk.co.caprica.vlcj.binding.support.runtime.RuntimeUtil
import uk.co.caprica.vlcj.factory.MediaPlayerFactory
import uk.co.caprica.vlcj.media.MediaRef
import uk.co.caprica.vlcj.media.TrackType
import uk.co.caprica.vlcj.player.base.MediaPlayer
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter
import uk.co.caprica.vlcj.player.embedded.EmbeddedMediaPlayer
import uk.co.caprica.vlcj.player.embedded.videosurface.CallbackVideoSurface
import uk.co.caprica.vlcj.player.embedded.videosurface.VideoSurfaceAdapters
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.BufferFormat
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.BufferFormatCallbackAdapter
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.RenderCallback
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.format.RV32BufferFormat
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

data class DesktopTrackInfo(
    val id: Int,
    val name: String
)

data class DesktopPlayerState(
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val bufferingPercent: Float = 0f,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playbackRate: Float = 1.0f,
    val volume: Int = 100,
    val isMuted: Boolean = false,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val audioTracks: List<DesktopTrackInfo> = emptyList(),
    val currentAudioTrackId: Int = -1,
    val subtitleTracks: List<DesktopTrackInfo> = emptyList(),
    val currentSubtitleTrackId: Int = -1,
    val errorMessage: String? = null,
    val vlcReady: Boolean = false,
    val vlcRuntimePath: String? = null
)

object LibVlcLocator {
    @Volatile
    private var configuredDir: File? = null

    fun locateAndRegister(): File? {
        configuredDir?.let { return it }

        val candidates = buildList {
            // 1. Compose Desktop packaged resources dir (jpackage / :desktop:run)
            System.getProperty("compose.application.resources.dir")?.takeIf { it.isNotBlank() }?.let {
                add(File(it))
                add(File(it, "windows-x64"))
            }
            // 2. Executable / jar directory siblings
            runCatching {
                val codeLocation = File(LibVlcLocator::class.java.protectionDomain.codeSource.location.toURI())
                val baseDir = if (codeLocation.isFile) codeLocation.parentFile else codeLocation
                add(File(baseDir, "resources"))
                add(File(baseDir, "vlc"))
                baseDir.parentFile?.let { parent ->
                    add(File(parent, "resources"))
                    add(File(parent, "app/resources"))
                }
            }
            // 3. Gradle dev workspace directories
            val cwd = File(System.getProperty("user.dir") ?: ".")
            add(File(cwd, "vlc-runtime/windows-x64"))
            add(File(cwd, "desktop/vlc-runtime/windows-x64"))
            cwd.parentFile?.let { add(File(it, "desktop/vlc-runtime/windows-x64")) }
            // 4. System-installed VLC fallback
            add(File("C:\\Program Files\\VideoLAN\\VLC"))
            add(File("C:\\Program Files (x86)\\VideoLAN\\VLC"))
        }

        val found = candidates.firstOrNull { dir ->
            dir.exists() && File(dir, "libvlc.dll").exists() && File(dir, "libvlccore.dll").exists()
        } ?: return null

        NativeLibrary.addSearchPath(RuntimeUtil.getLibVlcLibraryName(), found.absolutePath)
        NativeLibrary.addSearchPath("libvlccore", found.absolutePath)
        configuredDir = found
        return found
    }
}

/**
 * Full-format Windows LibVLC controller rendering decoded BGRA frames directly into a
 * Compose Skia ImageBitmap so HUD controls and styled subtitles layer transparently at 60fps.
 */
class DesktopVlcPlayerController(initialVolumePercent: Int = 100) {
    private val _state = MutableStateFlow(DesktopPlayerState(volume = initialVolumePercent.coerceIn(0, 150)))
    val state: StateFlow<DesktopPlayerState> = _state.asStateFlow()

    private val _videoFrame = MutableStateFlow<ImageBitmap?>(null)
    val videoFrame: StateFlow<ImageBitmap?> = _videoFrame.asStateFlow()

    private var factory: MediaPlayerFactory? = null
    private var mediaPlayer: EmbeddedMediaPlayer? = null
    private val released = AtomicBoolean(false)

    // Track desired audio & embedded subtitle state & re-apply once LibVLC streams are active
    @Volatile private var desiredVolume: Int = initialVolumePercent.coerceIn(0, 150)
    @Volatile private var desiredMuted: Boolean = false
    @Volatile private var volumeSyncRemainingTicks: Int = 0
    @Volatile private var desiredEmbeddedSubTrackId: Int? = null
    @Volatile private var trackRefreshTicks: Int = 0

    // Frame buffer synchronization (VLC native decode thread -> Compose Skia Bitmap)
    private val frameLock = Any()
    private var pixelBytes: ByteArray = ByteArray(0)
    private var skiaBitmapA: Bitmap? = null
    private var skiaBitmapB: Bitmap? = null
    private var useBitmapA = true
    private var frameWidth = 0
    private var frameHeight = 0

    init {
        initializeVlc()
    }

    private fun initializeVlc() {
        val vlcDir = LibVlcLocator.locateAndRegister()
        if (vlcDir == null) {
            _state.update {
                it.copy(
                    vlcReady = false,
                    errorMessage = "未检测到内置 LibVLC 运行时，请运行 :desktop:downloadLibVlcWindows 或安装 64 位 VLC 播放器。"
                )
            }
            return
        }

        runCatching {
            val args = listOf(
                "--avcodec-hw=any",
                "--no-video-title-show",
                "--no-sub-autodetect-file",
                "--no-osd",
                "--network-caching=400",
                "--file-caching=300",
                "--quiet"
            )
            val mpFactory = MediaPlayerFactory(args)
            val player = mpFactory.mediaPlayers().newEmbeddedMediaPlayer()

            val bufferFormatCallback = object : BufferFormatCallbackAdapter() {
                override fun getBufferFormat(sourceWidth: Int, sourceHeight: Int): BufferFormat {
                    val w = sourceWidth.coerceAtLeast(2)
                    val h = sourceHeight.coerceAtLeast(2)
                    synchronized(frameLock) {
                        frameWidth = w
                        frameHeight = h
                        pixelBytes = ByteArray(w * h * 4)
                        val info = ImageInfo(w, h, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
                        skiaBitmapA?.close()
                        skiaBitmapB?.close()
                        skiaBitmapA = Bitmap().apply { allocPixels(info) }
                        skiaBitmapB = Bitmap().apply { allocPixels(info) }
                    }
                    _state.update { it.copy(videoWidth = w, videoHeight = h) }
                    return RV32BufferFormat(w, h)
                }
            }

            val renderCallback = RenderCallback { _, nativeBuffers, bufferFormat ->
                if (released.get() || nativeBuffers.isEmpty()) return@RenderCallback
                val buf: ByteBuffer = nativeBuffers[0]
                val w = bufferFormat.width
                val h = bufferFormat.height
                val expectedBytes = w * h * 4
                val nextImage: ImageBitmap? = synchronized(frameLock) {
                    if (w != frameWidth || h != frameHeight || pixelBytes.size < expectedBytes) {
                        return@synchronized null
                    }
                    buf.rewind()
                    if (buf.remaining() < expectedBytes) return@synchronized null
                    buf.get(pixelBytes, 0, expectedBytes)
                    val target = if (useBitmapA) skiaBitmapA else skiaBitmapB
                    useBitmapA = !useBitmapA
                    if (target != null && !target.isClosed) {
                        target.installPixels(
                            ImageInfo(w, h, ColorType.BGRA_8888, ColorAlphaType.OPAQUE),
                            pixelBytes,
                            w * 4
                        )
                        target.asComposeImageBitmap()
                    } else {
                        null
                    }
                }
                if (nextImage != null) {
                    _videoFrame.value = nextImage
                }
            }

            val surface = CallbackVideoSurface(
                bufferFormatCallback,
                renderCallback,
                true,
                VideoSurfaceAdapters.getVideoSurfaceAdapter()
            )
            player.videoSurface().set(surface)

            player.events().addMediaPlayerEventListener(object : MediaPlayerEventAdapter() {
                override fun playing(mp: MediaPlayer) {
                    volumeSyncRemainingTicks = 4
                    trackRefreshTicks = 5
                    syncAudioStateAsync(mp)
                    refreshTracksAsync(mp)
                    _state.update {
                        it.copy(
                            isPlaying = true,
                            isBuffering = false,
                            errorMessage = null,
                            durationMs = mp.status().length().coerceAtLeast(it.durationMs)
                        )
                    }
                }

                override fun elementaryStreamAdded(mp: MediaPlayer, type: TrackType, id: Int) {
                    if (type == TrackType.TEXT || type == TrackType.AUDIO) {
                        refreshTracksAsync(mp)
                    }
                }

                override fun paused(mp: MediaPlayer) {
                    _state.update { it.copy(isPlaying = false, isBuffering = false) }
                }

                override fun stopped(mp: MediaPlayer) {
                    _state.update { it.copy(isPlaying = false, isBuffering = false) }
                }

                override fun finished(mp: MediaPlayer) {
                    _state.update { it.copy(isPlaying = false, isBuffering = false) }
                }

                override fun buffering(mp: MediaPlayer, newCache: Float) {
                    _state.update {
                        it.copy(
                            isBuffering = newCache < 99.5f,
                            bufferingPercent = newCache
                        )
                    }
                }

                override fun timeChanged(mp: MediaPlayer, newTime: Long) {
                    if (volumeSyncRemainingTicks > 0) {
                        syncAudioStateAsync(mp, decrementOnActiveAudio = true)
                    }
                    if (trackRefreshTicks > 0) {
                        trackRefreshTicks--
                        refreshTracksAsync(mp)
                    }
                    _state.update { it.copy(positionMs = newTime.coerceAtLeast(0L)) }
                }

                override fun lengthChanged(mp: MediaPlayer, newLength: Long) {
                    if (newLength > 0L) {
                        _state.update { it.copy(durationMs = newLength) }
                    }
                }

                override fun mediaChanged(mp: MediaPlayer, media: MediaRef) {
                    _state.update {
                        it.copy(
                            audioTracks = emptyList(),
                            currentAudioTrackId = -1,
                            subtitleTracks = emptyList(),
                            currentSubtitleTrackId = -1
                        )
                    }
                }

                override fun error(mp: MediaPlayer) {
                    _state.update {
                        it.copy(
                            isPlaying = false,
                            isBuffering = false,
                            errorMessage = "视频解码或缓冲失败，请确认任务正在下载或尝试稍后重试。"
                        )
                    }
                }
            })

            factory = mpFactory
            mediaPlayer = player
            _state.update {
                it.copy(
                    vlcReady = true,
                    vlcRuntimePath = vlcDir.absolutePath,
                    errorMessage = null
                )
            }
        }.onFailure { err ->
            _state.update {
                it.copy(
                    vlcReady = false,
                    errorMessage = "LibVLC 初始化失败：${err.message}"
                )
            }
        }
    }

    private fun readAudioTracks(mp: MediaPlayer): List<DesktopTrackInfo> {
        return runCatching {
            mp.audio().trackDescriptions()
                .filter { it.id() >= 0 }
                .map { DesktopTrackInfo(it.id(), it.description() ?: "音轨 ${it.id()}") }
        }.getOrDefault(emptyList())
    }

    private fun readSubtitleTracks(mp: MediaPlayer): List<DesktopTrackInfo> {
        return runCatching {
            mp.subpictures().trackDescriptions()
                .filter { it.id() >= 0 }
                .mapIndexed { index, td ->
                    val rawDesc = td.description()?.trim().orEmpty()
                    val cleanName = rawDesc.ifBlank { "内嵌字幕 #${index + 1}" }
                    DesktopTrackInfo(td.id(), cleanName)
                }
        }.getOrDefault(emptyList())
    }

    private fun refreshTracksAsync(mp: MediaPlayer) {
        mp.submit {
            if (released.get()) return@submit
            runCatching {
                val audioList = readAudioTracks(mp)
                val curAudio = mp.audio().track()
                val subList = readSubtitleTracks(mp)
                val desiredSub = desiredEmbeddedSubTrackId
                if (desiredSub != null) {
                    if (desiredSub < 0) {
                        if (mp.subpictures().track() != -1) {
                            mp.subpictures().setTrack(-1)
                        }
                    } else if (subList.any { it.id == desiredSub }) {
                        if (mp.subpictures().track() != desiredSub) {
                            mp.subpictures().setTrack(desiredSub)
                        }
                    }
                }
                val curSub = mp.subpictures().track()
                _state.update {
                    it.copy(
                        audioTracks = audioList,
                        currentAudioTrackId = curAudio,
                        subtitleTracks = subList,
                        currentSubtitleTrackId = curSub
                    )
                }
            }
        }
    }

    private fun syncAudioStateAsync(mp: MediaPlayer, decrementOnActiveAudio: Boolean = false) {
        val targetVol = desiredVolume
        val targetMute = desiredMuted
        val targetRate = _state.value.playbackRate
        mp.submit {
            if (released.get()) return@submit
            runCatching {
                val currentVol = mp.audio().volume()
                mp.audio().setMute(targetMute)
                if (!targetMute) {
                    mp.audio().setVolume(targetVol)
                }
                if (kotlin.math.abs(mp.status().rate() - targetRate) > 0.01f) {
                    mp.controls().setRate(targetRate)
                }
                // Only count down retries after WASAPI audio sink is actually created (volume >= 0)
                if (decrementOnActiveAudio && currentVol >= 0 && volumeSyncRemainingTicks > 0) {
                    volumeSyncRemainingTicks--
                }
            }
        }
    }

    fun openMedia(uriOrPath: String, isLiveStreamProxy: Boolean) {
        val player = mediaPlayer ?: return
        _videoFrame.value = null
        volumeSyncRemainingTicks = 6
        trackRefreshTicks = 6
        desiredEmbeddedSubTrackId = null
        _state.update {
            it.copy(
                isBuffering = true,
                isPlaying = false,
                positionMs = 0L,
                durationMs = 0L,
                audioTracks = emptyList(),
                currentAudioTrackId = -1,
                subtitleTracks = emptyList(),
                currentSubtitleTrackId = -1,
                errorMessage = null
            )
        }

        val options = mutableListOf<String>()
        if (isLiveStreamProxy) {
            // Keep loopback proxy cache ultra-snappy (400ms) while preserving HTTP Range seeking
            options += ":network-caching=400"
            options += ":http-reconnect"
        } else {
            options += ":file-caching=300"
        }
        options += ":no-sub-autodetect-file"

        player.media().play(uriOrPath, *options.toTypedArray())
        syncAudioStateAsync(player)
    }

    fun play() {
        mediaPlayer?.controls()?.play()
    }

    fun pause() {
        mediaPlayer?.controls()?.pause()
    }

    fun togglePlayPause() {
        val player = mediaPlayer ?: return
        if (player.status().isPlaying) player.controls().pause()
        else player.controls().play()
    }

    fun seekTo(targetMs: Long) {
        val player = mediaPlayer ?: return
        val duration = _state.value.durationMs
        val clamped = if (duration > 0L) targetMs.coerceIn(0L, duration) else targetMs.coerceAtLeast(0L)
        _state.update { it.copy(positionMs = clamped) }
        if (duration > 0L) {
            player.controls().setPosition((clamped.toFloat() / duration.toFloat()).coerceIn(0f, 1f))
        } else {
            player.controls().setTime(clamped)
        }
    }

    fun seekBy(deltaMs: Long) {
        seekTo(_state.value.positionMs + deltaMs)
    }

    fun setPlaybackRate(rate: Float) {
        val clamped = rate.coerceIn(0.5f, 2.0f)
        mediaPlayer?.controls()?.setRate(clamped)
        _state.update { it.copy(playbackRate = clamped) }
    }

    fun setVolume(volumePercent: Int) {
        val clamped = volumePercent.coerceIn(0, 150)
        desiredVolume = clamped
        volumeSyncRemainingTicks = 0
        if (clamped > 0 && desiredMuted) {
            desiredMuted = false
            mediaPlayer?.audio()?.setMute(false)
            mediaPlayer?.audio()?.setVolume(clamped)
            _state.update { it.copy(volume = clamped, isMuted = false) }
        } else {
            mediaPlayer?.audio()?.setVolume(clamped)
            _state.update { it.copy(volume = clamped) }
        }
    }

    fun toggleMute() {
        val next = !desiredMuted
        desiredMuted = next
        volumeSyncRemainingTicks = 0
        mediaPlayer?.audio()?.setMute(next)
        if (!next) {
            mediaPlayer?.audio()?.setVolume(desiredVolume)
        }
        _state.update { it.copy(isMuted = next) }
    }

    fun selectAudioTrack(trackId: Int) {
        mediaPlayer?.submit {
            if (!released.get()) {
                runCatching { mediaPlayer?.audio()?.setTrack(trackId) }
            }
        }
        _state.update { it.copy(currentAudioTrackId = trackId) }
    }

    /**
     * Selects an embedded container subtitle track by [trackId], or passes -1 to disable embedded subtitles.
     */
    fun selectEmbeddedSubtitleTrack(trackId: Int) {
        desiredEmbeddedSubTrackId = trackId
        mediaPlayer?.submit {
            if (!released.get()) {
                runCatching { mediaPlayer?.subpictures()?.setTrack(trackId) }
            }
        }
        _state.update { it.copy(currentSubtitleTrackId = trackId) }
    }

    fun stop() {
        runCatching { mediaPlayer?.controls()?.stop() }
        _videoFrame.value = null
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        runCatching { mediaPlayer?.controls()?.stop() }
        runCatching { mediaPlayer?.release() }
        runCatching { factory?.release() }
        synchronized(frameLock) {
            runCatching { skiaBitmapA?.close() }
            runCatching { skiaBitmapB?.close() }
            skiaBitmapA = null
            skiaBitmapB = null
        }
        mediaPlayer = null
        factory = null
    }
}
