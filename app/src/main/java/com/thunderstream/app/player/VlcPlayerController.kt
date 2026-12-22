package com.thunderstream.app.player

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout

data class AudioTrackOption(
    val id: Int,
    val name: String
)

data class SubtitleTrackOption(
    val id: Int,
    val name: String
)

data class PlayerPlaybackState(
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = true,
    val bufferingPercent: Float = 0f,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playbackRate: Float = 1.0f,
    val audioTracks: List<AudioTrackOption> = emptyList(),
    val selectedAudioTrackId: Int = -1,
    val subtitleTracks: List<SubtitleTrackOption> = emptyList(),
    val selectedSubtitleTrackId: Int = -1,
    val errorMessage: String? = null
)

/**
 * Multi-format video player controller backed by LibVLC.
 * Supports MKV, MP4, AVI, RMVB, WMV, FLV, MOV, TS, WebM, HEVC, AV1, AC3, DTS, etc.,
 * streaming seamlessly from our LocalStreamServer (127.0.0.1) or local files.
 */
class VlcPlayerController(context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val libVlc: LibVLC = LibVLC(
        context.applicationContext,
        arrayListOf(
            "--network-caching=400",
            "--file-caching=300",
            "--live-caching=400",
            "--http-reconnect",
            "--avcodec-hw=any",
            "--drop-late-frames",
            "--skip-frames"
        )
    )

    val mediaPlayer: MediaPlayer = MediaPlayer(libVlc)

    private val _state = MutableStateFlow(PlayerPlaybackState())
    val state: StateFlow<PlayerPlaybackState> = _state.asStateFlow()

    private var tickerJob: Job? = null
    private var attached = false

    // Prevent the 50ms position ticker from snapping the seekbar back to the stale pre-seek
    // timestamp while LibVLC finishes seeking to the target frame.
    @Volatile
    private var pendingSeekTargetMs: Long? = null
    @Volatile
    private var pendingSeekDeadlineMs: Long = 0L
    @Volatile
    private var desiredEmbeddedSubTrackId: Int? = null
    @Volatile
    private var trackRefreshCounter: Int = 0

    init {
        mediaPlayer.setEventListener { event ->
            when (event.type) {
                MediaPlayer.Event.Opening -> {
                    _state.update { it.copy(isBuffering = true, errorMessage = null) }
                }

                MediaPlayer.Event.Buffering -> {
                    val pct = event.buffering
                    _state.update {
                        it.copy(
                            isBuffering = pct < 99.5f,
                            bufferingPercent = pct
                        )
                    }
                }

                MediaPlayer.Event.Playing -> {
                    // Ensure LibVLC internal gain is at full 100% (Android uses system AudioManager for volume)
                    runCatching {
                        if (mediaPlayer.volume < 100) mediaPlayer.volume = 100
                    }
                    trackRefreshCounter = 12
                    refreshTracks()
                    _state.update {
                        it.copy(
                            isPlaying = true,
                            isBuffering = false,
                            durationMs = mediaPlayer.length.coerceAtLeast(0L),
                            errorMessage = null
                        )
                    }
                }

                MediaPlayer.Event.ESAdded -> {
                    refreshTracks()
                }

                MediaPlayer.Event.Paused -> {
                    _state.update { it.copy(isPlaying = false, isBuffering = false) }
                }

                MediaPlayer.Event.Stopped, MediaPlayer.Event.EndReached -> {
                    _state.update { it.copy(isPlaying = false, isBuffering = false) }
                }

                MediaPlayer.Event.LengthChanged -> {
                    _state.update { it.copy(durationMs = event.lengthChanged.coerceAtLeast(0L)) }
                }

                MediaPlayer.Event.EncounteredError -> {
                    _state.update {
                        it.copy(
                            isPlaying = false,
                            isBuffering = false,
                            errorMessage = "播放器解码或缓冲失败，请确认任务正在下载中后重试"
                        )
                    }
                }
            }
        }
        startPositionTicker()
    }

    fun attachView(videoLayout: VLCVideoLayout) {
        if (attached) {
            mediaPlayer.detachViews()
        }
        mediaPlayer.attachViews(videoLayout, null, true, false)
        attached = true
    }

    fun detachView() {
        if (attached) {
            mediaPlayer.detachViews()
            attached = false
        }
    }

    fun playUri(mediaUri: String) {
        pendingSeekTargetMs = null
        pendingSeekDeadlineMs = 0L
        desiredEmbeddedSubTrackId = null
        trackRefreshCounter = 15
        _state.update {
            it.copy(
                isBuffering = true,
                positionMs = 0L,
                durationMs = 0L,
                audioTracks = emptyList(),
                selectedAudioTrackId = -1,
                subtitleTracks = emptyList(),
                selectedSubtitleTrackId = -1,
                errorMessage = null
            )
        }
        val isLocalLoopback = mediaUri.startsWith("http://127.0.0.1:", ignoreCase = true)
        val media = Media(libVlc, Uri.parse(mediaUri)).apply {
            setHWDecoderEnabled(true, false)
            addOption(if (isLocalLoopback) ":network-caching=400" else ":network-caching=1500")
            addOption(":file-caching=300")
            addOption(":clock-jitter=0")
            addOption(":clock-synchro=0")
        }
        mediaPlayer.media = media
        media.release()
        mediaPlayer.play()
    }

    fun togglePlayPause() {
        if (mediaPlayer.isPlaying) {
            mediaPlayer.pause()
        } else {
            mediaPlayer.play()
        }
    }

    fun pause() {
        if (mediaPlayer.isPlaying) {
            mediaPlayer.pause()
        }
    }

    fun seekTo(targetMs: Long, fast: Boolean = false) {
        val duration = mediaPlayer.length.takeIf { it > 0L } ?: _state.value.durationMs
        val clamped = if (duration > 0L) targetMs.coerceIn(0L, duration) else targetMs.coerceAtLeast(0L)
        pendingSeekTargetMs = clamped
        pendingSeekDeadlineMs = System.currentTimeMillis() + 3_000L
        runCatching { mediaPlayer.setTime(clamped, fast) }
        _state.update { it.copy(positionMs = clamped) }
    }

    fun seekBy(deltaMs: Long) {
        val base = pendingSeekTargetMs ?: _state.value.positionMs.takeIf { it > 0L } ?: mediaPlayer.time.coerceAtLeast(0L)
        seekTo(base + deltaMs, fast = false)
    }

    fun setPlaybackRate(rate: Float) {
        val clamped = rate.coerceIn(0.5f, 3.0f)
        mediaPlayer.rate = clamped
        _state.update { it.copy(playbackRate = clamped) }
    }

    fun selectAudioTrack(trackId: Int) {
        mediaPlayer.audioTrack = trackId
        _state.update { it.copy(selectedAudioTrackId = trackId) }
    }

    /**
     * Selects an embedded container subtitle track by [trackId], or -1 to disable embedded subtitles.
     */
    fun selectEmbeddedSubtitleTrack(trackId: Int) {
        desiredEmbeddedSubTrackId = trackId
        runCatching { mediaPlayer.spuTrack = trackId }
        _state.update { it.copy(selectedSubtitleTrackId = trackId) }
    }

    /**
     * Disable LibVLC's embedded subtitle rendering when our custom external subtitle overlay is active,
     * preventing overlapping duplicate subtitles.
     */
    fun disableEmbeddedSubtitles() {
        selectEmbeddedSubtitleTrack(-1)
    }

    private fun refreshTracks() {
        val audioList = runCatching {
            mediaPlayer.audioTracks?.filter { it.id >= 0 }?.map {
                AudioTrackOption(id = it.id, name = it.name?.takeIf { n -> n.isNotBlank() } ?: "音轨 ${it.id}")
            }.orEmpty()
        }.getOrDefault(emptyList())

        val subList = runCatching {
            mediaPlayer.spuTracks?.filter { it.id >= 0 }?.mapIndexed { idx, td ->
                SubtitleTrackOption(
                    id = td.id,
                    name = td.name?.trim()?.takeIf { it.isNotBlank() } ?: "内嵌字幕 #${idx + 1}"
                )
            }.orEmpty()
        }.getOrDefault(emptyList())

        val desiredSub = desiredEmbeddedSubTrackId
        if (desiredSub != null) {
            runCatching {
                if (desiredSub < 0) {
                    if (mediaPlayer.spuTrack != -1) mediaPlayer.spuTrack = -1
                } else if (subList.any { it.id == desiredSub }) {
                    if (mediaPlayer.spuTrack != desiredSub) mediaPlayer.spuTrack = desiredSub
                }
            }
        }

        val currentAudio = runCatching { mediaPlayer.audioTrack }.getOrDefault(-1)
        val currentSub = runCatching { mediaPlayer.spuTrack }.getOrDefault(-1)

        _state.update {
            it.copy(
                audioTracks = audioList,
                selectedAudioTrackId = currentAudio,
                subtitleTracks = subList,
                selectedSubtitleTrackId = currentSub
            )
        }
    }

    private fun startPositionTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            var tickCount = 0
            while (isActive) {
                if (trackRefreshCounter > 0 && tickCount % 6 == 0) {
                    trackRefreshCounter--
                    refreshTracks()
                }
                tickCount++
                val rawPos = mediaPlayer.time.coerceAtLeast(0L)
                val len = mediaPlayer.length.coerceAtLeast(0L)
                val target = pendingSeekTargetMs
                val now = System.currentTimeMillis()

                val effectivePos = if (target != null) {
                    val converged = kotlin.math.abs(rawPos - target) <= 1_500L
                    if (converged || now >= pendingSeekDeadlineMs) {
                        pendingSeekTargetMs = null
                        rawPos
                    } else {
                        target
                    }
                } else {
                    rawPos
                }

                _state.update { cur ->
                    if (cur.positionMs != effectivePos || (len > 0L && cur.durationMs != len)) {
                        cur.copy(
                            positionMs = effectivePos,
                            durationMs = if (len > 0L) len else cur.durationMs
                        )
                    } else cur
                }
                delay(50L)
            }
        }
    }

    fun release() {
        tickerJob?.cancel()
        scope.cancel()
        runCatching {
            mediaPlayer.stop()
            detachView()
            mediaPlayer.release()
            libVlc.release()
        }
    }
}
