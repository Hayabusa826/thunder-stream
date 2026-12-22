package com.thunderstream.app.ui

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.media.AudioManager
import android.net.Uri
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ClosedCaption
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import kotlin.math.abs
import kotlin.math.roundToInt
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.thunderstream.app.data.AppSettings
import com.thunderstream.app.data.SettingsRepository
import com.thunderstream.app.engine.DownloadCoordinator
import com.thunderstream.app.player.SubtitleTrackOption
import com.thunderstream.app.player.VlcPlayerController
import com.thunderstream.app.subtitle.AndroidSavedSubtitlePref
import com.thunderstream.app.subtitle.AndroidSubtitlePrefsStore
import com.thunderstream.app.subtitle.ParsedSubtitleTrack
import com.thunderstream.app.subtitle.SubtitleParser
import com.thunderstream.app.subtitle.SubtitleSearchItem
import com.thunderstream.app.subtitle.SubtitleSearchRepository
import com.thunderstream.app.subtitle.SubtitleSyncConfig
import com.thunderstream.app.subtitle.SubtitleSyncEngine
import com.thunderstream.app.subtitle.VideoTitleParser
import com.thunderstream.app.ui.theme.ThunderCyan
import com.thunderstream.app.ui.theme.ThunderError
import com.thunderstream.app.ui.theme.ThunderSuccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.libvlc.util.VLCVideoLayout

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun PlayerScreen(
    taskId: String,
    fileIndex: Int,
    coordinator: DownloadCoordinator,
    subtitleRepository: SubtitleSearchRepository,
    settingsRepository: SettingsRepository,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val scope = rememberCoroutineScope()

    val settings by settingsRepository.settingsFlow.collectAsState(initial = AppSettings())
    val allTasks by coordinator.tasks.collectAsState()
    val currentTask = remember(allTasks, taskId) { allTasks.firstOrNull { it.id == taskId } }

    val streamTarget = remember(taskId, fileIndex) {
        coordinator.resolveStreamTarget(taskId, fileIndex)
    }

    val controller = remember { VlcPlayerController(context) }
    val playback by controller.state.collectAsState()
    val subtitlePrefsStore = remember(context) { AndroidSubtitlePrefsStore(context) }
    val mediaSubtitleKey = remember(taskId, fileIndex) { "task:$taskId:$fileIndex" }

    // Subtitle state
    var loadedSubtitle by remember { mutableStateOf<ParsedSubtitleTrack?>(null) }
    var syncConfig by remember {
        mutableStateOf(SubtitleSyncConfig(fontSizeSp = settings.defaultSubtitleFontSizeSp))
    }

    // Sheets & HUD visibility
    var showControls by remember { mutableStateOf(true) }
    var isLandscape by remember { mutableStateOf(false) }
    var showSubSearchSheet by remember { mutableStateOf(false) }
    var showSubSyncSheet by remember { mutableStateOf(false) }
    var showVideoSpeedSheet by remember { mutableStateOf(false) }
    var statusToast by remember { mutableStateOf<String?>(null) }

    // Subtitle search state
    val parsedQuery = remember(streamTarget?.title) {
        VideoTitleParser.parse(streamTarget?.title ?: "Video")
    }
    var searchKeyword by remember(parsedQuery) { mutableStateOf(parsedQuery.buildSearchKeyword()) }
    var searchLang by remember(settings.preferredSubtitleLang) { mutableStateOf(settings.preferredSubtitleLang) }
    var isSearchingSubs by remember { mutableStateOf(false) }
    var isDownloadingSubId by remember { mutableStateOf<String?>(null) }
    var searchResults by remember { mutableStateOf<List<SubtitleSearchItem>>(emptyList()) }
    var searchNotes by remember { mutableStateOf<List<String>>(emptyList()) }
    var hasAutoSearched by remember { mutableStateOf(false) }
    val sidecarSubtitles = remember(taskId, showSubSearchSheet) {
        coordinator.findSidecarSubtitles(taskId)
    }

    // Touch gesture HUD feedback (brightness / volume / seek) & custom seekbar scrub state
    var gestureIndicator by remember { mutableStateOf<String?>(null) }
    var scrubPreview by remember { mutableStateOf(ScrubPreviewState()) }
    var gestureSeekFraction by remember { mutableStateOf<Float?>(null) }
    val audioManager = remember { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }

    fun applyExternalSubtitleTrack(track: ParsedSubtitleTrack, toastPrefix: String) {
        val nextCfg = syncConfig.copy(visible = true, offsetMs = 0L, speed = 1.0f, anchorVideoMs = 0L)
        loadedSubtitle = track
        syncConfig = nextCfg
        controller.disableEmbeddedSubtitles()
        showSubSearchSheet = false
        statusToast = "$toastPrefix：${track.name} (${track.cues.size} 条)"
        scope.launch(Dispatchers.IO) {
            subtitlePrefsStore.saveExternalSubtitle(mediaSubtitleKey, track.name, track.cues, nextCfg)
        }
    }

    fun selectEmbeddedTrack(track: SubtitleTrackOption) {
        controller.selectEmbeddedSubtitleTrack(track.id)
        syncConfig = syncConfig.copy(visible = false)
        showSubSearchSheet = false
        statusToast = "已切换内嵌字幕：${track.name}"
        scope.launch(Dispatchers.IO) {
            subtitlePrefsStore.savePref(
                AndroidSavedSubtitlePref(
                    mediaKey = mediaSubtitleKey,
                    subtitleName = track.name,
                    mode = "EMBEDDED",
                    embeddedTrackId = track.id,
                    visible = true,
                    fontSizeSp = syncConfig.fontSizeSp
                )
            )
        }
    }

    fun disableAllSubtitles() {
        controller.disableEmbeddedSubtitles()
        syncConfig = syncConfig.copy(visible = false)
        statusToast = "已关闭字幕"
        scope.launch(Dispatchers.IO) {
            val existing = subtitlePrefsStore.get(mediaSubtitleKey)
            subtitlePrefsStore.savePref(
                (existing ?: AndroidSavedSubtitlePref(mediaKey = mediaSubtitleKey)).copy(
                    mode = "NONE",
                    embeddedTrackId = -1,
                    visible = false,
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
    }

    // Local subtitle picker
    val localSubPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                val parsed = withContext(Dispatchers.IO) {
                    runCatching {
                        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                            ?: throw IllegalStateException("无法读取字幕文件")
                        SubtitleParser.parseBytes(bytes, uri.lastPathSegment ?: "local.srt")
                    }
                }
                parsed.onSuccess { track ->
                    applyExternalSubtitleTrack(track, "已加载本地字幕")
                }.onFailure {
                    statusToast = "字幕解析失败：${it.message}"
                }
            }
        }
    }

    // Keep screen on & restore orientation on leave
    DisposableEffect(Unit) {
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            coordinator.torrentEngine.exitStreamingMode(taskId)
            controller.release()
        }
    }

    // Start playback once streamTarget is resolved & auto-restore last subtitle choice + sync settings
    LaunchedEffect(streamTarget?.mediaUri) {
        val uri = streamTarget?.mediaUri ?: return@LaunchedEffect
        controller.playUri(uri)

        val saved = withContext(Dispatchers.IO) { subtitlePrefsStore.get(mediaSubtitleKey) }
        if (saved != null) {
            when (saved.mode) {
                "NONE" -> {
                    controller.disableEmbeddedSubtitles()
                    loadedSubtitle = null
                    syncConfig = syncConfig.copy(visible = false)
                }
                "EMBEDDED" -> {
                    if (saved.embeddedTrackId >= 0) {
                        controller.selectEmbeddedSubtitleTrack(saved.embeddedTrackId)
                        syncConfig = syncConfig.copy(visible = false)
                        if (saved.subtitleName.isNotBlank()) {
                            statusToast = "已恢复内嵌字幕：${saved.subtitleName}"
                        }
                    }
                }
                else -> {
                    val file = java.io.File(saved.cachedSrtPath)
                    if (file.exists() && file.length() > 0L) {
                        val restored = withContext(Dispatchers.IO) {
                            runCatching { SubtitleParser.parseBytes(file.readBytes(), saved.subtitleName.ifBlank { file.name }) }.getOrNull()
                        }
                        if (restored != null && restored.cues.isNotEmpty()) {
                            controller.disableEmbeddedSubtitles()
                            loadedSubtitle = restored
                            syncConfig = SubtitleSyncConfig(
                                speed = saved.speed,
                                offsetMs = saved.offsetMs,
                                anchorVideoMs = saved.anchorVideoMs,
                                fontSizeSp = saved.fontSizeSp,
                                visible = saved.visible
                            )
                            statusToast = "已自动加载上次字幕：${saved.subtitleName}"
                        }
                    }
                }
            }
        }
    }

    // Persist external subtitle time-shift / speed / anchor / fontSize changes cleanly (400ms debounce)
    LaunchedEffect(loadedSubtitle?.name, syncConfig) {
        val activeName = loadedSubtitle?.name ?: return@LaunchedEffect
        val existing = withContext(Dispatchers.IO) { subtitlePrefsStore.get(mediaSubtitleKey) } ?: return@LaunchedEffect
        if (existing.mode != "EXTERNAL") return@LaunchedEffect
        delay(400L)
        withContext(Dispatchers.IO) {
            subtitlePrefsStore.savePref(
                existing.copy(
                    subtitleName = activeName,
                    offsetMs = syncConfig.offsetMs,
                    speed = syncConfig.speed,
                    anchorVideoMs = syncConfig.anchorVideoMs,
                    fontSizeSp = syncConfig.fontSizeSp,
                    visible = syncConfig.visible,
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
    }

    // Auto-hide controls after 4 seconds while playing (never hide while scrubbing!)
    LaunchedEffect(showControls, playback.isPlaying, showSubSearchSheet, showSubSyncSheet, scrubPreview.isScrubbing) {
        if (showControls && playback.isPlaying && !showSubSearchSheet && !showSubSyncSheet && !scrubPreview.isScrubbing) {
            delay(4000L)
            showControls = false
        }
    }

    // Auto-clear toast
    LaunchedEffect(statusToast) {
        if (statusToast != null) {
            delay(2800L)
            statusToast = null
        }
    }

    // Compute currently active subtitle text for this exact playback millisecond
    val activeSubtitleText = remember(loadedSubtitle, playback.positionMs, syncConfig) {
        val cues = loadedSubtitle?.cues ?: return@remember ""
        SubtitleSyncEngine.getActiveSubtitleText(cues, playback.positionMs, syncConfig)
    }

    fun triggerOnlineSubtitleSearch() {
        scope.launch {
            isSearchingSubs = true
            val resp = subtitleRepository.search(
                keyword = searchKeyword,
                languageFilter = searchLang,
                settings = settings,
                rawFileName = streamTarget?.title,
                videoFilePath = streamTarget?.localFilePath,
                videoDurationMs = playback.durationMs,
                isFileComplete = streamTarget?.isLiveStreamProxy == false
            )
            searchResults = resp.results
            searchNotes = resp.providerNotes
            isSearchingSubs = false
        }
    }

    // Auto-search when user opens subtitle search sheet for the first time
    LaunchedEffect(showSubSearchSheet) {
        if (showSubSearchSheet && !hasAutoSearched) {
            hasAutoSearched = true
            triggerOnlineSubtitleSearch()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        if (streamTarget == null) {
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("未找到可播放的任务文件", color = Color.White)
                Spacer(Modifier.height(12.dp))
                Button(onClick = onBack) { Text("返回") }
            }
            return@Box
        }

        // LibVLC Video Surface
        AndroidView(
            factory = { ctx ->
                VLCVideoLayout(ctx).also { layout ->
                    controller.attachView(layout)
                }
            },
            modifier = Modifier.fillMaxSize()
        )

        // Dedicated Video Canvas Gesture Layer (underneath HUD controls so SeekBar never competes with drag gestures!)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = { showControls = !showControls },
                        onDoubleTap = { offset ->
                            val width = size.width.toFloat().coerceAtLeast(1f)
                            when {
                                offset.x < width / 3f -> {
                                    val target = (controller.state.value.positionMs - 10_000L).coerceAtLeast(0L)
                                    if (streamTarget.isLiveStreamProxy) {
                                        coordinator.preSeekStream(taskId, fileIndex, target, controller.state.value.durationMs)
                                    }
                                    controller.seekTo(target, fast = streamTarget.isLiveStreamProxy)
                                    statusToast = "后退 10 秒"
                                }
                                offset.x > width * 2f / 3f -> {
                                    val dur = controller.state.value.durationMs
                                    val target = (controller.state.value.positionMs + 10_000L).let { if (dur > 0L) it.coerceAtMost(dur) else it }
                                    if (streamTarget.isLiveStreamProxy) {
                                        coordinator.preSeekStream(taskId, fileIndex, target, dur)
                                    }
                                    controller.seekTo(target, fast = streamTarget.isLiveStreamProxy)
                                    statusToast = "快进 10 秒"
                                }
                                else -> {
                                    controller.togglePlayPause()
                                    statusToast = if (controller.state.value.isPlaying) "已暂停" else "继续播放"
                                }
                            }
                        }
                    )
                }
                .pointerInput(Unit) {
                    var mode = 0 // 0=none, 1=seek, 2=brightness, 3=volume
                    var startX = 0f
                    var totalDx = 0f
                    var startPosMs = 0L
                    var startDurationMs = 0L
                    var targetSeekMs = 0L
                    var startBrightness = 0.5f
                    var startVolume = 0f
                    val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)

                    detectDragGestures(
                        onDragStart = { start ->
                            mode = 0
                            startX = start.x
                            totalDx = 0f
                            startPosMs = controller.state.value.positionMs
                            startDurationMs = controller.state.value.durationMs
                            targetSeekMs = startPosMs
                            val curBright = activity?.window?.attributes?.screenBrightness ?: -1f
                            startBrightness = if (curBright in 0f..1f) curBright else 0.5f
                            startVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat()
                        },
                        onDragEnd = {
                            if (mode == 1 && startDurationMs > 0L) {
                                if (streamTarget.isLiveStreamProxy) {
                                    coordinator.preSeekStream(taskId, fileIndex, targetSeekMs, startDurationMs)
                                }
                                controller.seekTo(targetSeekMs, fast = streamTarget.isLiveStreamProxy)
                            }
                            gestureIndicator = null
                            gestureSeekFraction = null
                            mode = 0
                        },
                        onDragCancel = {
                            gestureIndicator = null
                            gestureSeekFraction = null
                            mode = 0
                        },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            if (mode == 0) {
                                mode = if (abs(dragAmount.x) > abs(dragAmount.y)) {
                                    1
                                } else if (startX < size.width / 2f) {
                                    2
                                } else {
                                    3
                                }
                            }
                            when (mode) {
                                1 -> {
                                    if (startDurationMs > 0L) {
                                        totalDx += dragAmount.x
                                        // Adaptive sensitivity: full width = min(35% of video, 120s), min 20s
                                        val spanMs = (startDurationMs * 0.35).toLong().coerceIn(20_000L, 120_000L)
                                        val deltaMs = ((totalDx / size.width.coerceAtLeast(1)) * spanMs).toLong()
                                        targetSeekMs = (startPosMs + deltaMs).coerceIn(0L, startDurationMs)
                                        val actualDeltaSec = ((targetSeekMs - startPosMs) / 1000L).toInt()
                                        val sign = if (actualDeltaSec >= 0) "+" else ""
                                        gestureSeekFraction = (targetSeekMs.toFloat() / startDurationMs.toFloat()).coerceIn(0f, 1f)
                                        gestureIndicator = "${FormatUtils.formatDuration(targetSeekMs)} / ${FormatUtils.formatDuration(startDurationMs)} (${sign}${actualDeltaSec}s)"
                                    }
                                }
                                2 -> {
                                    startBrightness = (startBrightness - dragAmount.y / size.height.coerceAtLeast(1) * 1.4f)
                                        .coerceIn(0.05f, 1.0f)
                                    activity?.window?.let { win ->
                                        val lp = win.attributes
                                        lp.screenBrightness = startBrightness
                                        win.attributes = lp
                                    }
                                    gestureIndicator = "亮度 ${(startBrightness * 100).roundToInt()}%"
                                }
                                3 -> {
                                    startVolume = (startVolume - dragAmount.y / size.height.coerceAtLeast(1) * maxVol * 1.4f)
                                        .coerceIn(0f, maxVol.toFloat())
                                    audioManager.setStreamVolume(
                                        AudioManager.STREAM_MUSIC,
                                        startVolume.roundToInt(),
                                        0
                                    )
                                    gestureIndicator = "音量 ${((startVolume / maxVol) * 100).roundToInt()}%"
                                }
                            }
                        }
                    )
                }
        )

        // Floating Scrub Preview Bubble (shown with precision gear badge while dragging VideoSeekBar)
        if (scrubPreview.isScrubbing) {
            val deltaSec = (scrubPreview.deltaMs / 1000L).toInt()
            val sign = if (deltaSec >= 0) "+" else ""
            Surface(
                color = Color.Black.copy(alpha = 0.84f),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(bottom = 110.dp)
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            text = FormatUtils.formatDuration(scrubPreview.targetMs),
                            color = ThunderCyan,
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = " / ${FormatUtils.formatDuration(playback.durationMs)}",
                            color = Color.White.copy(alpha = 0.78f),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(bottom = 2.dp)
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "${sign}${deltaSec}s · ${ScrubPrecisionMath.precisionLabel(scrubPreview.precisionFactor)}",
                        color = if (scrubPreview.precisionFactor < 0.99f) ThunderSuccess else Color.White.copy(alpha = 0.75f),
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
        }

        // Gesture Feedback Overlay (Brightness / Volume / Horizontal Seek)
        gestureIndicator?.let { label ->
            Surface(
                color = Color.Black.copy(alpha = 0.78f),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.align(Alignment.Center)
            ) {
                Text(
                    text = label,
                    color = ThunderCyan,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp)
                )
            }
        }

        // Buffering Indicator
        if (playback.isBuffering) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color.Black.copy(alpha = 0.65f))
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                CircularProgressIndicator(color = ThunderCyan, modifier = Modifier.size(34.dp))
                Spacer(Modifier.height(8.dp))
                Text(
                    text = if (streamTarget.isLiveStreamProxy) {
                        "边下边播缓冲中 ${playback.bufferingPercent.toInt()}% · ${FormatUtils.formatSpeed(currentTask?.downloadSpeedBytesPerSec ?: 0L)}"
                    } else {
                        "加载中 ${playback.bufferingPercent.toInt()}%"
                    },
                    color = Color.White,
                    style = MaterialTheme.typography.labelMedium
                )
            }
        }

        // Error Overlay
        playback.errorMessage?.let { err ->
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color.Black.copy(alpha = 0.8f))
                    .padding(18.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(err, color = ThunderError, textAlign = TextAlign.Center)
                Spacer(Modifier.height(10.dp))
                Button(onClick = { controller.playUri(streamTarget.mediaUri) }) {
                    Text("重新连接缓冲")
                }
            }
        }

        // Custom High-Precision Subtitle Overlay (driven by SubtitleSyncEngine)
        if (activeSubtitleText.isNotEmpty() && syncConfig.visible) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(
                        start = 20.dp,
                        end = 20.dp,
                        bottom = if (showControls) 128.dp else 30.dp
                    )
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color.Black.copy(alpha = 0.58f))
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text(
                    text = activeSubtitleText,
                    color = Color.White,
                    fontSize = syncConfig.fontSizeSp.sp,
                    lineHeight = (syncConfig.fontSizeSp + 6).sp,
                    textAlign = TextAlign.Center,
                    style = TextStyle(
                        shadow = Shadow(
                            color = Color.Black,
                            offset = Offset(1.5f, 1.5f),
                            blurRadius = 4f
                        )
                    )
                )
            }
        }

        // Transient Toast Badge
        statusToast?.let { msg ->
            Surface(
                color = Color.Black.copy(alpha = 0.78f),
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 64.dp)
            ) {
                Text(
                    text = msg,
                    color = ThunderCyan,
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                )
            }
        }

        // Interactive Player HUD Controls
        AnimatedVisibility(
            visible = showControls,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize()
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                // Top Bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Black.copy(alpha = 0.82f), Color.Transparent)
                            )
                        )
                        .statusBarsPadding()
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "返回",
                            tint = Color.White
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = streamTarget.title,
                            color = Color.White,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (streamTarget.isLiveStreamProxy && currentTask != null) {
                            Text(
                                text = "边下边播 · ${FormatUtils.formatSpeed(currentTask.downloadSpeedBytesPerSec)} · 已下载 ${(currentTask.progress * 100).toInt()}%",
                                color = ThunderCyan,
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }

                    // Subtitle Speed / Sync Status Pill
                    if (loadedSubtitle != null) {
                        Surface(
                            color = ThunderCyan.copy(alpha = 0.22f),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .padding(end = 6.dp)
                                .clickable { showSubSyncSheet = true }
                        ) {
                            Text(
                                text = "字幕 ${FormatUtils.formatOffsetMs(syncConfig.offsetMs)} · ${FormatUtils.formatSubSpeed(syncConfig.speed)}",
                                color = ThunderCyan,
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                }

                // Center Play/Pause + ±10s buttons
                Row(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = {
                            val target = (playback.positionMs - 10_000L).coerceAtLeast(0L)
                            if (streamTarget.isLiveStreamProxy) {
                                coordinator.preSeekStream(taskId, fileIndex, target, playback.durationMs)
                            }
                            controller.seekTo(target, fast = streamTarget.isLiveStreamProxy)
                        },
                        modifier = Modifier
                            .size(52.dp)
                            .clip(RoundedCornerShape(26.dp))
                            .background(Color.Black.copy(alpha = 0.45f))
                    ) {
                        Icon(Icons.Default.Replay10, contentDescription = "后退10秒", tint = Color.White, modifier = Modifier.size(30.dp))
                    }

                    IconButton(
                        onClick = { controller.togglePlayPause() },
                        modifier = Modifier
                            .size(64.dp)
                            .clip(RoundedCornerShape(32.dp))
                            .background(ThunderCyan.copy(alpha = 0.85f))
                    ) {
                        Icon(
                            imageVector = if (playback.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = "播放/暂停",
                            tint = Color.Black,
                            modifier = Modifier.size(38.dp)
                        )
                    }

                    IconButton(
                        onClick = {
                            val target = (playback.positionMs + 10_000L).let {
                                if (playback.durationMs > 0L) it.coerceAtMost(playback.durationMs) else it
                            }
                            if (streamTarget.isLiveStreamProxy) {
                                coordinator.preSeekStream(taskId, fileIndex, target, playback.durationMs)
                            }
                            controller.seekTo(target, fast = streamTarget.isLiveStreamProxy)
                        },
                        modifier = Modifier
                            .size(52.dp)
                            .clip(RoundedCornerShape(26.dp))
                            .background(Color.Black.copy(alpha = 0.45f))
                    ) {
                        Icon(Icons.Default.Forward10, contentDescription = "快进10秒", tint = Color.White, modifier = Modifier.size(30.dp))
                    }
                }

                // Bottom Bar: Custom Precision VideoSeekBar + Subtitle Search + Subtitle Sync + Video Speed + Fullscreen
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Transparent, Color.Black.copy(alpha = 0.88f))
                            )
                        )
                        .navigationBarsPadding()
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    val displayedPosMs = when {
                        scrubPreview.isScrubbing -> scrubPreview.targetMs
                        gestureSeekFraction != null && playback.durationMs > 0L ->
                            (gestureSeekFraction!! * playback.durationMs).toLong()
                        else -> playback.positionMs
                    }
                    val currentPlayFrac = if (playback.durationMs > 0L) {
                        (displayedPosMs.toFloat() / playback.durationMs.toFloat()).coerceIn(0f, 1f)
                    } else {
                        0f
                    }
                    val bufferedFrac = if (streamTarget.isLiveStreamProxy) {
                        remember(currentTask?.downloadedBytes, currentPlayFrac, taskId, fileIndex) {
                            coordinator.getContiguousBufferedFraction(taskId, fileIndex, currentPlayFrac)
                        }
                    } else {
                        1f
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = FormatUtils.formatDuration(displayedPosMs),
                            color = if (scrubPreview.isScrubbing) ThunderCyan else Color.White,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = if (scrubPreview.isScrubbing) FontWeight.Bold else FontWeight.Normal
                        )
                        VideoSeekBar(
                            positionMs = playback.positionMs,
                            durationMs = playback.durationMs,
                            bufferedFraction = bufferedFrac,
                            externalPreviewFraction = gestureSeekFraction,
                            onScrubChange = { scrubPreview = it },
                            onLivePreviewSeek = if (!streamTarget.isLiveStreamProxy) {
                                { previewMs -> controller.seekTo(previewMs, fast = true) }
                            } else {
                                null
                            },
                            onScrubFinished = { targetMs ->
                                if (streamTarget.isLiveStreamProxy) {
                                    coordinator.preSeekStream(taskId, fileIndex, targetMs, playback.durationMs)
                                }
                                controller.seekTo(targetMs, fast = streamTarget.isLiveStreamProxy)
                            },
                            modifier = Modifier
                                .weight(1f)
                                .padding(horizontal = 6.dp)
                        )
                        Text(
                            text = FormatUtils.formatDuration(playback.durationMs),
                            color = Color.White,
                            style = MaterialTheme.typography.labelSmall
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TextButton(
                                onClick = { showSubSearchSheet = true },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Icon(Icons.Default.ClosedCaption, contentDescription = null, tint = ThunderCyan, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                val subLabel = if (playback.subtitleTracks.isNotEmpty()) {
                                    "字幕(${playback.subtitleTracks.size}内嵌)"
                                } else {
                                    "搜索字幕"
                                }
                                Text(subLabel, color = Color.White, style = MaterialTheme.typography.labelMedium, maxLines = 1)
                            }

                            TextButton(
                                onClick = { showSubSyncSheet = true },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Icon(Icons.Default.Tune, contentDescription = null, tint = ThunderCyan, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("字幕时移/倍率", color = Color.White, style = MaterialTheme.typography.labelMedium, maxLines = 1)
                            }

                            TextButton(
                                onClick = { showVideoSpeedSheet = true },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Icon(Icons.Default.Speed, contentDescription = null, tint = ThunderCyan, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("视频 ${playback.playbackRate}x", color = Color.White, style = MaterialTheme.typography.labelMedium, maxLines = 1)
                            }
                        }

                        IconButton(
                            onClick = {
                                isLandscape = !isLandscape
                                activity?.requestedOrientation = if (isLandscape) {
                                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                                } else {
                                    ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                                }
                            },
                            modifier = Modifier.size(40.dp)
                        ) {
                            Icon(
                                imageVector = if (isLandscape) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,
                                contentDescription = "全屏切换",
                                tint = Color.White,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                    }
                }
            }
        }
    }

    // 1) Online Open-Source Subtitle Search BottomSheet
    if (showSubSearchSheet) {
        val searchSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showSubSearchSheet = false },
            sheetState = searchSheetState
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("字幕轨道与全网搜索", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    TextButton(onClick = { localSubPicker.launch(arrayOf("*/*")) }) {
                        Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("本地字幕")
                    }
                }

                // Embedded MKV/MP4 muxed subtitle detector & one-tap "关闭字幕" control
                val isSubtitlesOff = !syncConfig.visible && playback.selectedSubtitleTrackId < 0
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = if (playback.subtitleTracks.isNotEmpty()) {
                                "视频内封装字幕（检测到 ${playback.subtitleTracks.size} 条）"
                            } else {
                                "视频内封装字幕（未检测到内嵌轨道）"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = if (playback.subtitleTracks.isNotEmpty()) ThunderSuccess else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            FilterChip(
                                selected = isSubtitlesOff,
                                onClick = {
                                    disableAllSubtitles()
                                    showSubSearchSheet = false
                                },
                                label = { Text("关闭字幕", style = MaterialTheme.typography.labelSmall) }
                            )
                            playback.subtitleTracks.forEach { track ->
                                FilterChip(
                                    selected = !isSubtitlesOff && (!syncConfig.visible || loadedSubtitle == null) && playback.selectedSubtitleTrackId == track.id,
                                    onClick = { selectEmbeddedTrack(track) },
                                    label = { Text(track.name, style = MaterialTheme.typography.labelSmall) }
                                )
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = searchKeyword,
                        onValueChange = { searchKeyword = it },
                        label = { Text("根据视频文件名自动提取，可修改") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = { triggerOnlineSubtitleSearch() },
                        enabled = !isSearchingSubs
                    ) {
                        Icon(Icons.Default.Search, contentDescription = "搜索")
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("zh" to "中文", "en" to "英文", "all" to "全部").forEach { (code, label) ->
                        FilterChip(
                            selected = searchLang == code,
                            onClick = {
                                searchLang = code
                                triggerOnlineSubtitleSearch()
                            },
                            label = { Text(label) }
                        )
                    }
                }

                // Quick offline chips for sidecar subtitles bundled inside BT torrent folders
                if (sidecarSubtitles.isNotEmpty()) {
                    Text(
                        text = "种子内置字幕（一键离线加载）",
                        style = MaterialTheme.typography.labelMedium,
                        color = ThunderCyan
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        sidecarSubtitles.forEach { file ->
                            FilterChip(
                                selected = loadedSubtitle?.name == file.name,
                                onClick = {
                                    scope.launch {
                                        val parsed = withContext(Dispatchers.IO) {
                                            runCatching { SubtitleParser.parseBytes(file.readBytes(), file.name) }
                                        }
                                        parsed.onSuccess { track ->
                                            applyExternalSubtitleTrack(track, "已加载内置字幕")
                                        }.onFailure { err ->
                                            statusToast = "加载内置字幕失败：${err.message}"
                                        }
                                    }
                                },
                                label = { Text(file.name, style = MaterialTheme.typography.labelSmall) }
                            )
                        }
                    }
                }

                searchNotes.forEach { note ->
                    Text(
                        text = note,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (isSearchingSubs) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(140.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(color = ThunderCyan)
                    }
                } else if (searchResults.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(120.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "未搜到匹配字幕，可尝试缩短影片英文/中文原名后重新搜索",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(300.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(searchResults, key = { it.id }) { item ->
                            val isLoadingThis = isDownloadingSubId == item.id
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = !isLoadingThis) {
                                        scope.launch {
                                            isDownloadingSubId = item.id
                                            val result = subtitleRepository.downloadAndParse(
                                                item = item,
                                                settings = settings,
                                                preferredLangOverride = searchLang
                                            )
                                            isDownloadingSubId = null
                                            result.onSuccess { track ->
                                                applyExternalSubtitleTrack(track, "字幕已加载")
                                            }.onFailure { err ->
                                                statusToast = "加载失败：${err.message}"
                                            }
                                        }
                                    }
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            item.matchTag?.let { badge ->
                                                Surface(
                                                    color = if (item.isExactHashMatch) ThunderSuccess.copy(alpha = 0.22f)
                                                    else ThunderCyan.copy(alpha = 0.2f),
                                                    shape = RoundedCornerShape(4.dp)
                                                ) {
                                                    Text(
                                                        text = badge,
                                                        color = if (item.isExactHashMatch) ThunderSuccess else ThunderCyan,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontWeight = FontWeight.Bold,
                                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                                    )
                                                }
                                            }
                                            Text(
                                                text = item.title,
                                                style = MaterialTheme.typography.bodyMedium,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f)
                                            )
                                        }
                                        val secLabel = item.secondaryLabel
                                        if (!secLabel.isNullOrBlank()) {
                                            Text(
                                                text = secLabel,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        Spacer(Modifier.height(4.dp))
                                        val durationHint = if (item.durationMs > 60_000L) {
                                            " · ${FormatUtils.formatDuration(item.durationMs)}"
                                        } else {
                                            ""
                                        }
                                        Text(
                                            text = "${item.provider.displayName} · ${item.language} · ${item.format}$durationHint",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = ThunderCyan
                                        )
                                    }
                                    if (isLoadingThis) {
                                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                                    } else {
                                        Text("应用", color = ThunderSuccess, style = MaterialTheme.typography.labelLarge)
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }

    // 2) Subtitle Time-Shift & Speed Synchronization BottomSheet (字幕时移与倍率调节，常用时移置顶)
    if (showSubSyncSheet) {
        val syncSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showSubSyncSheet = false },
            sheetState = syncSheetState
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val activeEmbeddedName = playback.subtitleTracks
                        .firstOrNull { it.id == playback.selectedSubtitleTrackId }?.name
                    val isAnySubOn = (syncConfig.visible && loadedSubtitle != null) || playback.selectedSubtitleTrackId >= 0
                    Column(Modifier.weight(1f)) {
                        Text("字幕时移与倍率调节", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            text = when {
                                syncConfig.visible && loadedSubtitle != null ->
                                    "外挂：${loadedSubtitle!!.name} (${loadedSubtitle!!.format} · ${loadedSubtitle!!.cues.size} 条)"
                                activeEmbeddedName != null ->
                                    "内嵌：$activeEmbeddedName（时移/倍率仅作用于外挂字幕）"
                                else -> "当前已关闭字幕（可在「搜索字幕」中开启）"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Switch(
                        checked = isAnySubOn,
                        onCheckedChange = { enabled ->
                            if (!enabled) {
                                disableAllSubtitles()
                            } else if (loadedSubtitle != null) {
                                controller.disableEmbeddedSubtitles()
                                syncConfig = syncConfig.copy(visible = true)
                            } else if (playback.subtitleTracks.isNotEmpty()) {
                                selectEmbeddedTrack(playback.subtitleTracks.first())
                            } else {
                                syncConfig = syncConfig.copy(visible = true)
                            }
                        }
                    )
                }

                HorizontalDivider()

                // 1) Primary Section: Constant Time Offset (字幕时移：置顶最常用)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("字幕时移（提前 / 延迟）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = FormatUtils.formatOffsetMs(syncConfig.offsetMs),
                        color = ThunderCyan,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                }
                Text(
                    text = "字幕比画面晚（落后）请往右调大（+提前）；字幕比画面早（超前）请往左调小（-延后）。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Slider(
                    value = syncConfig.offsetMs.toFloat().coerceIn(-30_000f, 30_000f),
                    onValueChange = { syncConfig = syncConfig.copy(offsetMs = it.toLong()) },
                    valueRange = -30_000f..30_000f
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        "-0.5s" to -500L,
                        "-0.1s" to -100L,
                        "归零" to 0L,
                        "+0.1s" to 100L,
                        "+0.5s" to 500L
                    ).forEach { (label, delta) ->
                        OutlinedButton(
                            onClick = {
                                val next = if (delta == 0L) 0L else (syncConfig.offsetMs + delta).coerceIn(-60_000L, 60_000L)
                                syncConfig = syncConfig.copy(offsetMs = next)
                            },
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        "-5s" to -5_000L,
                        "-1s" to -1_000L,
                        "+1s" to 1_000L,
                        "+5s" to 5_000L
                    ).forEach { (label, delta) ->
                        OutlinedButton(
                            onClick = {
                                val next = (syncConfig.offsetMs + delta).coerceIn(-60_000L, 60_000L)
                                syncConfig = syncConfig.copy(offsetMs = next)
                            },
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                        }
                    }
                }

                HorizontalDivider()

                // 2) Secondary Section: Subtitle Speed Multiplier (字幕倍率：置下)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("字幕倍率（时间轴速度）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = FormatUtils.formatSubSpeed(syncConfig.speed),
                        color = ThunderCyan,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                }
                Text(
                    text = "字幕越播越慢（落后画面）请调大倍率；字幕越播越快（超前画面）请调小倍率。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Slider(
                    value = syncConfig.speed,
                    onValueChange = { syncConfig = syncConfig.copy(speed = it) },
                    valueRange = SubtitleSyncEngine.MIN_SPEED..SubtitleSyncEngine.MAX_SPEED
                )

                // Precision micro/macro speed steppers
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        "-0.05x" to -0.05f,
                        "-0.005x" to -0.005f,
                        "重置" to 0f,
                        "+0.005x" to 0.005f,
                        "+0.05x" to 0.05f
                    ).forEach { (label, delta) ->
                        OutlinedButton(
                            onClick = {
                                val next = if (delta == 0f) 1.0f else (syncConfig.speed + delta)
                                    .coerceIn(SubtitleSyncEngine.MIN_SPEED, SubtitleSyncEngine.MAX_SPEED)
                                syncConfig = syncConfig.copy(speed = next)
                            },
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                        }
                    }
                }

                // Cinema FPS Presets (常见片源帧率差异导致字幕漂移)
                Text("片源帧率快速匹配", style = MaterialTheme.typography.labelLarge)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    SubtitleSyncEngine.SPEED_PRESETS.forEach { preset ->
                        FilterChip(
                            selected = kotlin.math.abs(syncConfig.speed - preset.speed) < 0.0005f,
                            onClick = { syncConfig = syncConfig.copy(speed = preset.speed) },
                            label = { Text("${preset.label} (${preset.description})", style = MaterialTheme.typography.labelSmall) }
                        )
                    }
                }

                // Anchor Lock (锁定当前同步点，调速不影响当前对白)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "调速基准锚点：${FormatUtils.formatDuration(syncConfig.anchorVideoMs)}",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = "锁定当前播放时刻为基准，调整字幕倍率时当前对白不会偏移",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(onClick = {
                        syncConfig = syncConfig.copy(anchorVideoMs = playback.positionMs)
                        statusToast = "已锁定同步基准点：${FormatUtils.formatDuration(playback.positionMs)}"
                    }) {
                        Text("锁定当前")
                    }
                }

                HorizontalDivider()

                // Font Size
                Text("字幕字号：${syncConfig.fontSizeSp}sp", style = MaterialTheme.typography.labelLarge)
                Slider(
                    value = syncConfig.fontSizeSp.toFloat(),
                    onValueChange = { syncConfig = syncConfig.copy(fontSizeSp = it.toInt()) },
                    valueRange = 14f..34f
                )

                Spacer(Modifier.height(16.dp))
            }
        }
    }

    // 3) Video Playback Speed & Audio Track Sheet
    if (showVideoSpeedSheet) {
        ModalBottomSheet(onDismissRequest = { showVideoSpeedSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("视频播放倍速", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f).forEach { rate ->
                        FilterChip(
                            selected = kotlin.math.abs(playback.playbackRate - rate) < 0.01f,
                            onClick = { controller.setPlaybackRate(rate) },
                            label = { Text("${rate}x") }
                        )
                    }
                }

                if (playback.audioTracks.isNotEmpty()) {
                    HorizontalDivider()
                    Text("音轨切换", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        playback.audioTracks.forEach { track ->
                            FilterChip(
                                selected = playback.selectedAudioTrackId == track.id,
                                onClick = { controller.selectAudioTrack(track.id) },
                                label = { Text(track.name) }
                            )
                        }
                    }
                }
                Spacer(Modifier.height(20.dp))
            }
        }
    }
}
