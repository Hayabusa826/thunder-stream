package com.thunderstream.desktop.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Audiotrack
import androidx.compose.material.icons.filled.Close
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
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.thunderstream.app.engine.StreamTarget
import com.thunderstream.app.subtitle.SubtitleCue
import com.thunderstream.app.subtitle.SubtitleParser
import com.thunderstream.app.subtitle.SubtitleSearchItem
import com.thunderstream.app.subtitle.SubtitleSearchRepository
import com.thunderstream.app.subtitle.SubtitleSyncConfig
import com.thunderstream.app.subtitle.SubtitleSyncEngine
import com.thunderstream.app.subtitle.VideoTitleParser
import com.thunderstream.app.ui.FormatUtils
import com.thunderstream.desktop.data.SavedSubtitlePref
import com.thunderstream.desktop.engine.DesktopDownloadCoordinator
import com.thunderstream.desktop.platform.WindowsSystemActions
import com.thunderstream.desktop.player.DesktopTrackInfo
import com.thunderstream.desktop.player.DesktopVlcPlayerController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

private enum class ActiveSideDrawer {
    NONE, SUBTITLE_SEARCH, SUBTITLE_SYNC
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun DesktopPlayerScreen(
    target: StreamTarget,
    coordinator: DesktopDownloadCoordinator,
    isFullscreen: Boolean,
    onToggleFullscreen: () -> Unit,
    onBack: () -> Unit,
    onShowMessage: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    val config by coordinator.store.configFlow.collectAsState()
    val allTasks by coordinator.tasks.collectAsState()
    val activeTask = remember(allTasks, target.taskId) { allTasks.firstOrNull { it.id == target.taskId } }

    val playerController = remember { DesktopVlcPlayerController(initialVolumePercent = coordinator.store.currentConfig.lastVolumePercent) }
    val playerState by playerController.state.collectAsState()
    val videoFrame by playerController.videoFrame.collectAsState()
    val subtitleRepo = remember { SubtitleSearchRepository() }
    val mediaSubtitleKey = remember(target.taskId, target.fileIndex, target.localFilePath) {
        if (target.taskId.startsWith("local_") && !target.localFilePath.isNullOrBlank()) {
            "local:${File(target.localFilePath).absolutePath.lowercase()}"
        } else {
            "task:${target.taskId}:${target.fileIndex}"
        }
    }

    val focusRequester = remember { FocusRequester() }

    // HUD & Drawer state
    var showHud by remember { mutableStateOf(true) }
    var lastInteractionAt by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var activeDrawer by remember { mutableStateOf(ActiveSideDrawer.NONE) }
    var hudToastText by remember { mutableStateOf<String?>(null) }
    var hudToastToken by remember { mutableLongStateOf(0L) }
    var showSpeedMenu by remember { mutableStateOf(false) }
    var showAudioMenu by remember { mutableStateOf(false) }

    // Subtitle runtime state
    var subtitleCues by remember { mutableStateOf<List<SubtitleCue>>(emptyList()) }
    var subtitleName by remember { mutableStateOf<String?>(null) }
    var syncConfig by remember(config.defaultSubtitleFontSizeSp) {
        mutableStateOf(SubtitleSyncConfig(fontSizeSp = config.defaultSubtitleFontSizeSp))
    }

    // Subtitle search state
    var searchQuery by remember(target.title) {
        mutableStateOf(VideoTitleParser.parse(target.title).buildSearchKeyword())
    }
    var searchLang by remember(config.preferredSubtitleLang) { mutableStateOf(config.preferredSubtitleLang) }
    var isSearchingSub by remember { mutableStateOf(false) }
    var searchResults by remember { mutableStateOf<List<SubtitleSearchItem>>(emptyList()) }
    var searchStatusMsg by remember { mutableStateOf<String?>(null) }
    var sidecarSubtitles by remember { mutableStateOf<List<File>>(emptyList()) }
    var isApplyingSub by remember { mutableStateOf(false) }

    // Buffered fraction polling (real contiguous range on disk for 边下边播)
    var bufferedFraction by remember { mutableFloatStateOf(if (target.isLiveStreamProxy) 0f else 1f) }

    fun flashToast(msg: String) {
        hudToastText = msg
        hudToastToken = System.currentTimeMillis()
    }

    fun triggerInteraction() {
        val now = System.currentTimeMillis()
        if (!showHud) {
            showHud = true
            lastInteractionAt = now
        } else if (now - lastInteractionAt >= 300L) {
            lastInteractionAt = now
        }
    }

    // Start playback, scan sidecar subtitles, and auto-restore last subtitle choice (embedded / external / off)!
    LaunchedEffect(target.mediaUri) {
        playerController.openMedia(target.mediaUri, target.isLiveStreamProxy)
        sidecarSubtitles = withContext(Dispatchers.IO) {
            coordinator.findSidecarSubtitles(target.taskId, target.localFilePath)
        }
        val savedPref = withContext(Dispatchers.IO) {
            coordinator.store.getSavedSubtitle(mediaSubtitleKey)
        }
        if (savedPref != null) {
            when (savedPref.mode) {
                "NONE" -> {
                    playerController.selectEmbeddedSubtitleTrack(-1)
                    subtitleCues = emptyList()
                    subtitleName = null
                    syncConfig = syncConfig.copy(visible = false)
                }
                "EMBEDDED" -> {
                    if (savedPref.embeddedTrackId >= 0) {
                        playerController.selectEmbeddedSubtitleTrack(savedPref.embeddedTrackId)
                        syncConfig = syncConfig.copy(visible = false)
                        if (savedPref.subtitleName.isNotBlank()) {
                            flashToast("已恢复内嵌字幕：${savedPref.subtitleName}")
                        }
                    }
                }
                else -> {
                    val cachedFile = File(savedPref.cachedSrtPath)
                    if (cachedFile.exists() && cachedFile.length() > 0L) {
                        val restored = withContext(Dispatchers.IO) {
                            runCatching { SubtitleParser.parseBytes(cachedFile.readBytes(), cachedFile.name) }.getOrNull()
                        }
                        val cues = restored?.cues.orEmpty()
                        if (cues.isNotEmpty()) {
                            playerController.selectEmbeddedSubtitleTrack(-1)
                            subtitleCues = cues
                            subtitleName = savedPref.subtitleName
                            syncConfig = SubtitleSyncConfig(
                                speed = savedPref.speed,
                                offsetMs = savedPref.offsetMs,
                                anchorVideoMs = savedPref.anchorVideoMs,
                                fontSizeSp = savedPref.fontSizeSp,
                                visible = savedPref.visible
                            )
                            flashToast("已自动加载上次字幕：${savedPref.subtitleName}")
                        }
                    }
                }
            }
        }
        runCatching { focusRequester.requestFocus() }
    }

    // Persist external subtitle sync tweaks (offset / speed / anchor / font size / visibility) with 400ms debounce
    LaunchedEffect(subtitleName, syncConfig) {
        val currentName = subtitleName ?: return@LaunchedEffect
        val existing = coordinator.store.getSavedSubtitle(mediaSubtitleKey) ?: return@LaunchedEffect
        if (existing.mode != "EXTERNAL") return@LaunchedEffect
        delay(400L)
        withContext(Dispatchers.IO) {
            coordinator.store.saveSubtitlePref(
                existing.copy(
                    subtitleName = currentName,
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

    // Persist volume changes cleanly (debounced 500ms) so next playback remembers preferred volume
    LaunchedEffect(playerState.volume) {
        delay(500L)
        val vol = playerState.volume
        if (vol != coordinator.store.currentConfig.lastVolumePercent) {
            withContext(Dispatchers.IO) {
                coordinator.store.updateConfig { it.copy(lastVolumePercent = vol) }
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            playerController.release()
        }
    }

    // Auto-hide HUD after 3.5s when playing & no drawer open
    LaunchedEffect(lastInteractionAt, playerState.isPlaying, activeDrawer) {
        if (playerState.isPlaying && activeDrawer == ActiveSideDrawer.NONE) {
            delay(3500L)
            showHud = false
        } else {
            showHud = true
        }
    }

    // Auto-clear brief HUD toast
    LaunchedEffect(hudToastToken) {
        if (hudToastToken > 0L) {
            delay(1800L)
            hudToastText = null
        }
    }

    // Poll real contiguous buffered fraction for streaming bar
    LaunchedEffect(target.taskId, target.isLiveStreamProxy, playerState.positionMs, playerState.durationMs) {
        while (true) {
            bufferedFraction = if (!target.isLiveStreamProxy) {
                1f
            } else {
                val curFrac = if (playerState.durationMs > 0L) {
                    (playerState.positionMs.toFloat() / playerState.durationMs.toFloat()).coerceIn(0f, 1f)
                } else 0f
                withContext(Dispatchers.IO) {
                    coordinator.getContiguousBufferedFraction(target.taskId, target.fileIndex, curFrac)
                }
            }
            delay(900L)
        }
    }

    fun performSubtitleSearch(queryOverride: String? = null) {
        val q = (queryOverride ?: searchQuery).trim()
        if (q.isBlank()) return
        scope.launch {
            isSearchingSub = true
            searchStatusMsg = "正在并发检索 迅雷云库 / OpenSubtitles / 射手 / SubtitleCat..."
            val outcome = withContext(Dispatchers.IO) {
                subtitleRepo.search(
                    keyword = q,
                    languageFilter = searchLang,
                    settings = config.toSharedAppSettings(),
                    rawFileName = target.title,
                    videoFilePath = target.localFilePath,
                    videoDurationMs = playerState.durationMs,
                    isFileComplete = !target.isLiveStreamProxy
                )
            }
            searchResults = outcome.results
            searchStatusMsg = outcome.providerNotes.joinToString(" · ")
            isSearchingSub = false
        }
    }

    fun persistSubtitleCues(name: String, cues: List<SubtitleCue>, cfg: SubtitleSyncConfig) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                val hashKey = Integer.toHexString(mediaSubtitleKey.hashCode())
                val cacheFile = File(coordinator.store.subtitlesCacheDir, "sub_${hashKey}.srt")
                cacheFile.parentFile?.mkdirs()
                cacheFile.writeText(serializeCuesToSrt(cues), Charsets.UTF_8)
                coordinator.store.saveSubtitlePref(
                    SavedSubtitlePref(
                        mediaKey = mediaSubtitleKey,
                        subtitleName = name,
                        cachedSrtPath = cacheFile.absolutePath,
                        offsetMs = cfg.offsetMs,
                        speed = cfg.speed,
                        anchorVideoMs = cfg.anchorVideoMs,
                        fontSizeSp = cfg.fontSizeSp,
                        visible = cfg.visible,
                        mode = "EXTERNAL",
                        embeddedTrackId = -1
                    )
                )
            }
        }
    }

    fun selectEmbeddedTrack(track: DesktopTrackInfo) {
        playerController.selectEmbeddedSubtitleTrack(track.id)
        syncConfig = syncConfig.copy(visible = false)
        scope.launch(Dispatchers.IO) {
            coordinator.store.saveSubtitlePref(
                SavedSubtitlePref(
                    mediaKey = mediaSubtitleKey,
                    subtitleName = track.name,
                    mode = "EMBEDDED",
                    embeddedTrackId = track.id,
                    visible = true,
                    fontSizeSp = syncConfig.fontSizeSp
                )
            )
        }
        flashToast("已切换内嵌字幕：${track.name}")
    }

    fun disableAllSubtitles() {
        playerController.selectEmbeddedSubtitleTrack(-1)
        syncConfig = syncConfig.copy(visible = false)
        scope.launch(Dispatchers.IO) {
            val existing = coordinator.store.getSavedSubtitle(mediaSubtitleKey)
            coordinator.store.saveSubtitlePref(
                (existing ?: SavedSubtitlePref(mediaKey = mediaSubtitleKey)).copy(
                    mode = "NONE",
                    embeddedTrackId = -1,
                    visible = false,
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
        flashToast("已关闭字幕")
    }

    fun applySidecarFile(file: File) {
        scope.launch {
            isApplyingSub = true
            val parsed = withContext(Dispatchers.IO) {
                runCatching { SubtitleParser.parseBytes(file.readBytes(), file.name) }.getOrNull()
            }
            isApplyingSub = false
            val cues = parsed?.cues.orEmpty()
            if (cues.isNotEmpty()) {
                playerController.selectEmbeddedSubtitleTrack(-1)
                val nextCfg = syncConfig.copy(visible = true, offsetMs = 0L, speed = 1.0f, anchorVideoMs = 0L)
                subtitleCues = cues
                subtitleName = file.name
                syncConfig = nextCfg
                persistSubtitleCues(file.name, cues, nextCfg)
                activeDrawer = ActiveSideDrawer.NONE
                flashToast("已加载字幕：${file.name}（${cues.size} 条）")
            } else {
                onShowMessage("字幕文件解析失败或内容为空：${file.name}")
            }
        }
    }

    val activeSubtitleText = remember(playerState.positionMs, subtitleCues, syncConfig) {
        SubtitleSyncEngine.getActiveSubtitleText(subtitleCues, playerState.positionMs, syncConfig)
    }

    fun commitSeek(targetMs: Long) {
        if (target.isLiveStreamProxy && playerState.durationMs > 0L) {
            scope.launch(Dispatchers.IO) {
                coordinator.preSeekStream(target.taskId, target.fileIndex, targetMs, playerState.durationMs)
            }
        }
        playerController.seekTo(targetMs)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(focusRequester)
            .focusable()
            .onPreviewKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown || activeDrawer != ActiveSideDrawer.NONE) {
                    if (ev.type == KeyEventType.KeyDown && ev.key == Key.Escape && activeDrawer != ActiveSideDrawer.NONE) {
                        activeDrawer = ActiveSideDrawer.NONE
                        return@onPreviewKeyEvent true
                    }
                    return@onPreviewKeyEvent false
                }
                when (ev.key) {
                    Key.Spacebar -> {
                        playerController.togglePlayPause()
                        triggerInteraction()
                        true
                    }
                    Key.DirectionLeft -> {
                        val delta = if (ev.isShiftPressed) -30_000L else -5_000L
                        commitSeek((playerState.positionMs + delta).coerceAtLeast(0L))
                        flashToast("快退 ${-delta / 1000}s")
                        triggerInteraction()
                        true
                    }
                    Key.DirectionRight -> {
                        val delta = if (ev.isShiftPressed) 30_000L else 5_000L
                        commitSeek(playerState.positionMs + delta)
                        flashToast("快进 ${delta / 1000}s")
                        triggerInteraction()
                        true
                    }
                    Key.DirectionUp -> {
                        val next = (playerState.volume + 5).coerceAtMost(150)
                        playerController.setVolume(next)
                        flashToast("音量 $next%")
                        triggerInteraction()
                        true
                    }
                    Key.DirectionDown -> {
                        val next = (playerState.volume - 5).coerceAtLeast(0)
                        playerController.setVolume(next)
                        flashToast("音量 $next%")
                        triggerInteraction()
                        true
                    }
                    Key.F -> {
                        onToggleFullscreen()
                        true
                    }
                    Key.M -> {
                        playerController.toggleMute()
                        flashToast(if (!playerState.isMuted) "已静音" else "恢复音量")
                        true
                    }
                    Key.LeftBracket -> {
                        val nextOffset = (syncConfig.offsetMs - 100L).coerceIn(-60_000L, 60_000L)
                        syncConfig = syncConfig.copy(offsetMs = nextOffset)
                        flashToast("字幕时移 ${String.format(Locale.US, "%+.1fs", nextOffset / 1000f)}")
                        true
                    }
                    Key.RightBracket -> {
                        val nextOffset = (syncConfig.offsetMs + 100L).coerceIn(-60_000L, 60_000L)
                        syncConfig = syncConfig.copy(offsetMs = nextOffset)
                        flashToast("字幕时移 ${String.format(Locale.US, "%+.1fs", nextOffset / 1000f)}")
                        true
                    }
                    Key.Escape -> {
                        if (isFullscreen) onToggleFullscreen() else onBack()
                        true
                    }
                    else -> false
                }
            }
            .onPointerEvent(PointerEventType.Move) {
                triggerInteraction()
            }
            .onPointerEvent(PointerEventType.Scroll) { ev ->
                if (activeDrawer == ActiveSideDrawer.NONE) {
                    val scrollY = ev.changes.firstOrNull()?.scrollDelta?.y ?: 0f
                    if (scrollY != 0f) {
                        val step = if (scrollY < 0f) 5 else -5
                        val next = (playerState.volume + step).coerceIn(0, 150)
                        playerController.setVolume(next)
                        flashToast("音量 $next%")
                    }
                }
            }
    ) {
        // 1. Live Video Surface (CallbackVideoSurface -> Compose ImageBitmap)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = {
                            if (activeDrawer != ActiveSideDrawer.NONE) {
                                activeDrawer = ActiveSideDrawer.NONE
                            } else {
                                showHud = !showHud
                                if (showHud) lastInteractionAt = System.currentTimeMillis()
                            }
                            runCatching { focusRequester.requestFocus() }
                        },
                        onDoubleTap = {
                            onToggleFullscreen()
                        }
                    )
                },
            contentAlignment = Alignment.Center
        ) {
            val frame = videoFrame
            if (frame != null) {
                Image(
                    bitmap = frame,
                    contentDescription = target.title,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize()
                )
            } else if (playerState.errorMessage == null) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CircularProgressIndicator(color = ThunderCyan)
                    Text(
                        text = if (target.isLiveStreamProxy) "正在边下边播抢片缓冲..." else "正在打开视频...",
                        color = Color.White,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        }

        // Error overlay if LibVLC failed
        playerState.errorMessage?.let { err ->
            Surface(
                color = Color(0xE6131E33),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.align(Alignment.Center).padding(32.dp)
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text("播放提示", style = MaterialTheme.typography.titleMedium, color = ThunderAmber)
                    Text(err, style = MaterialTheme.typography.bodyMedium, color = Color.White)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = { playerController.openMedia(target.mediaUri, target.isLiveStreamProxy) },
                            colors = ButtonDefaults.buttonColors(containerColor = ThunderCyan, contentColor = Color(0xFF001F29))
                        ) { Text("重试播放") }
                        OutlinedButton(onClick = onBack) { Text("返回列表") }
                    }
                }
            }
        }

        // Buffering spinner badge while seeking/streaming
        if (playerState.isBuffering && videoFrame != null && playerState.errorMessage == null) {
            Row(
                modifier = Modifier
                    .align(Alignment.Center)
                    .background(Color(0xB8060A12), RoundedCornerShape(24.dp))
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                CircularProgressIndicator(color = ThunderCyan, strokeWidth = 2.5.dp, modifier = Modifier.size(18.dp))
                val speedInfo = activeTask?.takeIf { it.downloadSpeedBytesPerSec > 0 }?.let {
                    " · ${FormatUtils.formatSpeed(it.downloadSpeedBytesPerSec)}"
                } ?: ""
                Text("缓冲中 ${playerState.bufferingPercent.roundToInt()}%$speedInfo", color = Color.White, fontSize = 13.sp)
            }
        }

        // Brief HUD Toast (volume / seek / subtitle shift feedback)
        AnimatedVisibility(
            visible = !hudToastText.isNullOrBlank(),
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 72.dp)
        ) {
            Box(
                modifier = Modifier
                    .background(Color(0xCC060A12), RoundedCornerShape(20.dp))
                    .border(1.dp, ThunderCyan.copy(alpha = 0.45f), RoundedCornerShape(20.dp))
                    .padding(horizontal = 16.dp, vertical = 7.dp)
            ) {
                Text(hudToastText.orEmpty(), color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        // 2. Crisp Outlined Subtitle Overlay (layered smoothly above video & below HUD)
        if (!activeSubtitleText.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(
                        start = 48.dp,
                        end = if (activeDrawer != ActiveSideDrawer.NONE) 420.dp else 48.dp,
                        bottom = if (showHud) 120.dp else 36.dp
                    )
                    .background(Color.Black.copy(alpha = 0.42f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 14.dp, vertical = 6.dp)
            ) {
                Text(
                    text = activeSubtitleText,
                    style = TextStyle(
                        color = Color.White,
                        fontSize = syncConfig.fontSizeSp.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center,
                        lineHeight = (syncConfig.fontSizeSp * 1.32f).sp,
                        shadow = Shadow(color = Color.Black, offset = Offset(2f, 2f), blurRadius = 5f)
                    )
                )
            }
        }

        // 3. Top & Bottom Auto-Hiding HUD
        AnimatedVisibility(
            visible = showHud,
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
                        .background(Brush.verticalGradient(listOf(Color(0xD9060A12), Color.Transparent)))
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        IconButton(onClick = {
                            if (isFullscreen) onToggleFullscreen()
                            onBack()
                        }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", tint = Color.White)
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = target.title,
                                style = MaterialTheme.typography.titleMedium,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            val activeEmbeddedName = remember(playerState.subtitleTracks, playerState.currentSubtitleTrackId) {
                                playerState.subtitleTracks.firstOrNull { it.id == playerState.currentSubtitleTrackId }?.name
                            }
                            val streamLabel = when {
                                target.isLiveStreamProxy && activeTask != null -> {
                                    val pct = (activeTask.progress * 100f).toInt()
                                    val subTag = when {
                                        syncConfig.visible && !subtitleName.isNullOrBlank() -> " · 外挂字幕"
                                        activeEmbeddedName != null -> " · 内嵌字幕：$activeEmbeddedName"
                                        else -> ""
                                    }
                                    "边下边播 · ${FormatUtils.formatSpeed(activeTask.downloadSpeedBytesPerSec)} · 已下载 $pct% · ${activeTask.peersCount} 节点$subTag"
                                }
                                syncConfig.visible && !subtitleName.isNullOrBlank() -> "本地播放 · 外挂字幕：$subtitleName"
                                activeEmbeddedName != null -> "本地播放 · 内嵌字幕：$activeEmbeddedName"
                                else -> "本地高清播放 · 快捷键：空格暂停 / ←→快进退 / ↑↓音量 / F全屏 / []调字幕"
                            }
                            Text(streamLabel, style = MaterialTheme.typography.labelSmall, color = ThunderCyan)
                        }
                    }
                }

                // Bottom Control HUD
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xE8060A12))))
                        .padding(horizontal = 22.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    DesktopSeekBar(
                        positionMs = playerState.positionMs,
                        durationMs = playerState.durationMs,
                        bufferedFraction = bufferedFraction,
                        onSeekPreview = { triggerInteraction() },
                        onSeekCommit = { targetMs ->
                            commitSeek(targetMs)
                            triggerInteraction()
                        }
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        // Left playback & volume controls
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            IconButton(
                                onClick = { playerController.togglePlayPause(); triggerInteraction() },
                                modifier = Modifier.size(38.dp).background(ThunderCyan, CircleShape)
                            ) {
                                Icon(
                                    imageVector = if (playerState.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                    contentDescription = "播放/暂停",
                                    tint = Color(0xFF001F29)
                                )
                            }
                            IconButton(onClick = { commitSeek((playerState.positionMs - 10_000L).coerceAtLeast(0L)) }) {
                                Icon(Icons.Default.Replay10, contentDescription = "后退10秒", tint = Color.White)
                            }
                            IconButton(onClick = { commitSeek(playerState.positionMs + 10_000L) }) {
                                Icon(Icons.Default.Forward10, contentDescription = "前进10秒", tint = Color.White)
                            }

                            Text(
                                text = "${FormatUtils.formatDuration(playerState.positionMs)} / ${FormatUtils.formatDuration(playerState.durationMs)}",
                                style = MaterialTheme.typography.labelLarge,
                                color = Color.White,
                                modifier = Modifier.padding(horizontal = 6.dp)
                            )

                            IconButton(
                                onClick = { playerController.toggleMute(); triggerInteraction() },
                                modifier = Modifier.size(34.dp)
                            ) {
                                Icon(
                                    imageVector = if (playerState.isMuted || playerState.volume == 0) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                                    contentDescription = "音量",
                                    tint = Color.White,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            CompactVolumeSlider(
                                volumePercent = if (playerState.isMuted) 0 else playerState.volume,
                                maxVolumePercent = 150,
                                onVolumeChange = {
                                    playerController.setVolume(it)
                                    triggerInteraction()
                                },
                                modifier = Modifier.width(76.dp)
                            )
                        }

                        // Right subtitle, speed, audio track, and bottom-right Fullscreen controls
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            TextButton(
                                onClick = {
                                    activeDrawer = if (activeDrawer == ActiveSideDrawer.SUBTITLE_SEARCH) {
                                        ActiveSideDrawer.NONE
                                    } else {
                                        if (searchResults.isEmpty()) performSubtitleSearch()
                                        ActiveSideDrawer.SUBTITLE_SEARCH
                                    }
                                }
                            ) {
                                Icon(Icons.Default.ClosedCaption, contentDescription = null, tint = ThunderCyan, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(5.dp))
                                val subBtnLabel = if (playerState.subtitleTracks.isNotEmpty()) {
                                    "字幕 (${playerState.subtitleTracks.size}内嵌)"
                                } else {
                                    "搜索字幕"
                                }
                                Text(subBtnLabel, color = Color.White)
                            }

                            TextButton(
                                onClick = {
                                    activeDrawer = if (activeDrawer == ActiveSideDrawer.SUBTITLE_SYNC) {
                                        ActiveSideDrawer.NONE
                                    } else {
                                        ActiveSideDrawer.SUBTITLE_SYNC
                                    }
                                }
                            ) {
                                Icon(Icons.Default.Tune, contentDescription = null, tint = ThunderCyan, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(5.dp))
                                Text("字幕时移/倍率", color = Color.White)
                            }

                            // Audio track picker if multi-audio
                            if (playerState.audioTracks.size > 1) {
                                Box {
                                    TextButton(onClick = { showAudioMenu = true }) {
                                        Icon(Icons.Default.Audiotrack, contentDescription = null, tint = ThunderCyan, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("音轨", color = Color.White)
                                    }
                                    DropdownMenu(expanded = showAudioMenu, onDismissRequest = { showAudioMenu = false }) {
                                        playerState.audioTracks.forEach { track ->
                                            DropdownMenuItem(
                                                text = {
                                                    Text(
                                                        track.name,
                                                        color = if (track.id == playerState.currentAudioTrackId) ThunderCyan else Color.White
                                                    )
                                                },
                                                onClick = {
                                                    playerController.selectAudioTrack(track.id)
                                                    showAudioMenu = false
                                                    flashToast("已切换音轨：${track.name}")
                                                }
                                            )
                                        }
                                    }
                                }
                            }

                            // Playback speed menu
                            Box {
                                TextButton(onClick = { showSpeedMenu = true }) {
                                    Icon(Icons.Default.Speed, contentDescription = null, tint = ThunderCyan, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("${String.format(Locale.US, "%.2gx", playerState.playbackRate)}", color = Color.White)
                                }
                                DropdownMenu(expanded = showSpeedMenu, onDismissRequest = { showSpeedMenu = false }) {
                                    listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f).forEach { spd ->
                                        DropdownMenuItem(
                                            text = { Text("${spd}x", color = if (playerState.playbackRate == spd) ThunderCyan else Color.White) },
                                            onClick = {
                                                playerController.setPlaybackRate(spd)
                                                showSpeedMenu = false
                                                flashToast("播放倍速 ${spd}x")
                                            }
                                        )
                                    }
                                }
                            }

                            // Bottom-right Fullscreen Toggle Button
                            IconButton(onClick = onToggleFullscreen) {
                                Icon(
                                    imageVector = if (isFullscreen) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,
                                    contentDescription = if (isFullscreen) "退出全屏" else "全屏播放",
                                    tint = Color.White
                                )
                            }
                        }
                    }
                }
            }
        }

        // 4. Right-Side Slide-Over Drawer: Subtitle Search & Subtitle Sync
        AnimatedVisibility(
            visible = activeDrawer != ActiveSideDrawer.NONE,
            enter = slideInHorizontally(initialOffsetX = { it }),
            exit = slideOutHorizontally(targetOffsetX = { it }),
            modifier = Modifier.align(Alignment.CenterEnd).width(400.dp).fillMaxHeight()
        ) {
            Surface(
                color = Color(0xF50B1220),
                modifier = Modifier.fillMaxSize().border(1.dp, ThunderBorder)
            ) {
                when (activeDrawer) {
                    ActiveSideDrawer.SUBTITLE_SEARCH -> {
                        val isSubtitlesDisabled = !syncConfig.visible && playerState.currentSubtitleTrackId < 0
                        SubtitleSearchDrawer(
                            query = searchQuery,
                            onQueryChange = { searchQuery = it },
                            language = searchLang,
                            onLanguageChange = {
                                searchLang = it
                                performSubtitleSearch()
                            },
                            isSearching = isSearchingSub,
                            isApplying = isApplyingSub,
                            statusMessage = searchStatusMsg,
                            embeddedTracks = playerState.subtitleTracks,
                            activeEmbeddedTrackId = playerState.currentSubtitleTrackId,
                            activeExternalSubtitleName = if (syncConfig.visible) subtitleName else null,
                            isSubtitlesOff = isSubtitlesDisabled,
                            onSelectEmbeddedTrack = { selectEmbeddedTrack(it) },
                            onDisableSubtitles = { disableAllSubtitles() },
                            sidecarFiles = sidecarSubtitles,
                            results = searchResults,
                            onSearch = { performSubtitleSearch() },
                            onLoadLocalFile = {
                                val picked = WindowsSystemActions.chooseFile("选择本地字幕文件", setOf("srt", "ass", "ssa", "vtt"))
                                if (picked != null) applySidecarFile(picked)
                            },
                            onApplySidecar = { applySidecarFile(it) },
                            onApplyResult = { result ->
                                scope.launch {
                                    isApplyingSub = true
                                    val trackRes = withContext(Dispatchers.IO) {
                                        subtitleRepo.downloadAndParse(result, config.toSharedAppSettings(), searchLang)
                                    }
                                    isApplyingSub = false
                                    trackRes.onSuccess { track ->
                                        playerController.selectEmbeddedSubtitleTrack(-1)
                                        val nextCfg = syncConfig.copy(visible = true, offsetMs = 0L, speed = 1.0f, anchorVideoMs = 0L)
                                        subtitleCues = track.cues
                                        subtitleName = result.title
                                        syncConfig = nextCfg
                                        persistSubtitleCues(result.title, track.cues, nextCfg)
                                        activeDrawer = ActiveSideDrawer.NONE
                                        flashToast("已应用字幕：${result.title}（${track.cues.size} 条）")
                                    }.onFailure { err ->
                                        onShowMessage("字幕下载失败：${err.message}")
                                    }
                                }
                            },
                            onClose = { activeDrawer = ActiveSideDrawer.NONE }
                        )
                    }

                    ActiveSideDrawer.SUBTITLE_SYNC -> {
                        val activeEmbeddedName = playerState.subtitleTracks
                            .firstOrNull { it.id == playerState.currentSubtitleTrackId }?.name
                        val isAnySubtitleVisible = syncConfig.visible || playerState.currentSubtitleTrackId >= 0
                        SubtitleSyncDrawer(
                            subtitleName = when {
                                syncConfig.visible && !subtitleName.isNullOrBlank() -> "外挂：$subtitleName"
                                activeEmbeddedName != null -> "内嵌：$activeEmbeddedName（时移/倍率仅作用于外挂字幕）"
                                else -> null
                            },
                            isAnySubtitleEnabled = isAnySubtitleVisible,
                            onToggleAnySubtitle = { enabled ->
                                if (!enabled) {
                                    disableAllSubtitles()
                                } else if (subtitleCues.isNotEmpty()) {
                                    playerController.selectEmbeddedSubtitleTrack(-1)
                                    syncConfig = syncConfig.copy(visible = true)
                                } else if (playerState.subtitleTracks.isNotEmpty()) {
                                    selectEmbeddedTrack(playerState.subtitleTracks.first())
                                } else {
                                    syncConfig = syncConfig.copy(visible = true)
                                }
                            },
                            syncConfig = syncConfig,
                            currentVideoMs = playerState.positionMs,
                            onUpdateConfig = { syncConfig = it },
                            onClose = { activeDrawer = ActiveSideDrawer.NONE }
                        )
                    }

                    ActiveSideDrawer.NONE -> Unit
                }
            }
        }
    }
}

@Composable
private fun SubtitleSearchDrawer(
    query: String,
    onQueryChange: (String) -> Unit,
    language: String,
    onLanguageChange: (String) -> Unit,
    isSearching: Boolean,
    isApplying: Boolean,
    statusMessage: String?,
    embeddedTracks: List<DesktopTrackInfo>,
    activeEmbeddedTrackId: Int,
    activeExternalSubtitleName: String?,
    isSubtitlesOff: Boolean,
    onSelectEmbeddedTrack: (DesktopTrackInfo) -> Unit,
    onDisableSubtitles: () -> Unit,
    sidecarFiles: List<File>,
    results: List<SubtitleSearchItem>,
    onSearch: () -> Unit,
    onLoadLocalFile: () -> Unit,
    onApplySidecar: (File) -> Unit,
    onApplyResult: (SubtitleSearchItem) -> Unit,
    onClose: () -> Unit
) {
    Column(modifier = Modifier.fillMaxSize().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("字幕轨道与全网搜索", style = MaterialTheme.typography.titleLarge, color = Color.White)
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onLoadLocalFile) {
                    Icon(Icons.Default.FolderOpen, contentDescription = null, tint = ThunderCyan, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("本地字幕", color = ThunderCyan)
                }
                IconButton(onClick = onClose, modifier = Modifier.size(30.dp)) {
                    Icon(Icons.Default.Close, contentDescription = "关闭", tint = Color.White)
                }
            }
        }

        // Embedded muxed subtitle track detector & quick "关闭字幕" control
        Surface(
            color = ThunderCard,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth().border(1.dp, ThunderBorder, RoundedCornerShape(10.dp))
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = if (embeddedTracks.isNotEmpty()) {
                            "视频内封装字幕（检测到 ${embeddedTracks.size} 条）"
                        } else {
                            "视频内封装字幕（未检测到内嵌轨道）"
                        },
                        style = MaterialTheme.typography.labelLarge,
                        color = if (embeddedTracks.isNotEmpty()) ThunderGreen else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (!activeExternalSubtitleName.isNullOrBlank()) {
                    Text(
                        text = "当前外挂：$activeExternalSubtitleName",
                        style = MaterialTheme.typography.labelSmall,
                        color = ThunderCyan,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = isSubtitlesOff,
                        onClick = onDisableSubtitles,
                        label = { Text("关闭字幕") }
                    )
                    embeddedTracks.forEach { track ->
                        FilterChip(
                            selected = !isSubtitlesOff && activeExternalSubtitleName.isNullOrBlank() && track.id == activeEmbeddedTrackId,
                            onClick = { onSelectEmbeddedTrack(track) },
                            label = { Text(track.name, maxLines = 1) }
                        )
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                label = { Text("影片关键词（自动提取，可修改）") },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            Button(
                onClick = onSearch,
                enabled = !isSearching && query.isNotBlank(),
                colors = ButtonDefaults.buttonColors(containerColor = ThunderCyan, contentColor = Color(0xFF001F29)),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 14.dp)
            ) {
                Icon(Icons.Default.Search, contentDescription = "搜索", modifier = Modifier.size(20.dp))
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("zh" to "中文", "en" to "英文", "all" to "全部").forEach { (code, label) ->
                FilterChip(
                    selected = language == code,
                    onClick = { onLanguageChange(code) },
                    label = { Text(label) }
                )
            }
        }

        if (sidecarFiles.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("种子内置 / 同目录字幕（一键加载）", style = MaterialTheme.typography.labelMedium, color = ThunderCyan)
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    sidecarFiles.forEach { file ->
                        OutlinedButton(
                            onClick = { onApplySidecar(file) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Text(file.name, fontSize = 12.sp, maxLines = 1)
                        }
                    }
                }
            }
        }

        if (!statusMessage.isNullOrBlank()) {
            Text(statusMessage, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        if (isSearching || isApplying) {
            Box(modifier = Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = ThunderCyan)
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(results, key = { it.id }) { item ->
                    Surface(
                        color = ThunderCard,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, ThunderBorder, RoundedCornerShape(10.dp))
                            .clickable { onApplyResult(item) }
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    val tag = item.matchTag
                                    if (!tag.isNullOrBlank()) {
                                        Box(
                                            modifier = Modifier
                                                .background(ThunderGreen.copy(alpha = 0.2f), RoundedCornerShape(4.dp))
                                                .padding(horizontal = 5.dp, vertical = 1.dp)
                                        ) {
                                            Text(tag, color = ThunderGreen, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                        }
                                    }
                                    Text(
                                        text = item.title,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = Color.White,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                val sec = item.secondaryLabel
                                if (!sec.isNullOrBlank()) {
                                    Text(sec, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                val dur = if (item.durationMs > 60_000L) " · ${FormatUtils.formatDuration(item.durationMs)}" else ""
                                Text(
                                    "${item.provider.displayName} · ${item.language} · ${item.format}$dur",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = ThunderCyan
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            Text("应用", color = ThunderGreen, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SubtitleSyncDrawer(
    subtitleName: String?,
    isAnySubtitleEnabled: Boolean,
    onToggleAnySubtitle: (Boolean) -> Unit,
    syncConfig: SubtitleSyncConfig,
    currentVideoMs: Long,
    onUpdateConfig: (SubtitleSyncConfig) -> Unit,
    onClose: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("字幕时移与倍率调节", style = MaterialTheme.typography.titleLarge, color = Color.White)
                Text(
                    subtitleName ?: "当前已关闭字幕（可在「搜索字幕」中开启）",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(
                    checked = isAnySubtitleEnabled,
                    onCheckedChange = onToggleAnySubtitle
                )
                IconButton(onClick = onClose, modifier = Modifier.size(30.dp)) {
                    Icon(Icons.Default.Close, contentDescription = "关闭", tint = Color.White)
                }
            }
        }

        HorizontalDivider(color = ThunderBorder)

        // 1. 常用字幕时移（置顶！）
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("字幕时移（提前 / 延迟）", style = MaterialTheme.typography.titleSmall, color = Color.White)
            Text(
                String.format(Locale.US, "%+.1fs", syncConfig.offsetMs / 1000f),
                style = MaterialTheme.typography.titleSmall,
                color = ThunderCyan
            )
        }
        Text(
            "字幕比画面晚（落后）请往右调大（+提前）；字幕比画面早（超前）请往左调小（-延后）。快捷键 [ / ]",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Slider(
            value = (syncConfig.offsetMs / 1000f).coerceIn(-30f, 30f),
            onValueChange = { secs ->
                val snapped = (secs * 10f).roundToInt() * 100L
                onUpdateConfig(syncConfig.copy(offsetMs = snapped))
            },
            valueRange = -30f..30f
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(-500L to "-0.5s", -100L to "-0.1s", 0L to "归零", 100L to "+0.1s", 500L to "+0.5s").forEach { (delta, label) ->
                OutlinedButton(
                    onClick = {
                        val next = if (delta == 0L) 0L else (syncConfig.offsetMs + delta).coerceIn(-60_000L, 60_000L)
                        onUpdateConfig(syncConfig.copy(offsetMs = next))
                    },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(label, fontSize = 11.sp, color = ThunderCyan)
                }
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(-5000L to "-5s", -1000L to "-1s", 1000L to "+1s", 5000L to "+5s").forEach { (delta, label) ->
                OutlinedButton(
                    onClick = {
                        val next = (syncConfig.offsetMs + delta).coerceIn(-60_000L, 60_000L)
                        onUpdateConfig(syncConfig.copy(offsetMs = next))
                    },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(label, fontSize = 11.sp, color = ThunderCyan)
                }
            }
        }

        HorizontalDivider(color = ThunderBorder)

        // 2. 字幕倍率（时间轴速度）
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("字幕倍率（时间轴速度）", style = MaterialTheme.typography.titleSmall, color = Color.White)
            Text(
                String.format(Locale.US, "%.3fx", syncConfig.speed),
                style = MaterialTheme.typography.titleSmall,
                color = ThunderCyan
            )
        }
        Text(
            "字幕越播越慢（落后画面）请调大倍率；越播越快（超前画面）请调小倍率。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Slider(
            value = syncConfig.speed.coerceIn(0.8f, 1.2f),
            onValueChange = { onUpdateConfig(syncConfig.copy(speed = (it * 1000f).roundToInt() / 1000f)) },
            valueRange = 0.8f..1.2f
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(-0.05f to "-0.05x", -0.005f to "-0.005x", 0f to "重置", 0.005f to "+0.005x", 0.05f to "+0.05x").forEach { (delta, label) ->
                OutlinedButton(
                    onClick = {
                        val next = if (delta == 0f) 1.0f else (syncConfig.speed + delta).coerceIn(0.5f, 2.0f)
                        onUpdateConfig(syncConfig.copy(speed = next))
                    },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(label, fontSize = 10.sp, color = ThunderCyan)
                }
            }
        }

        Text("片源帧率快速匹配", style = MaterialTheme.typography.labelLarge, color = Color.White)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val presets = listOf(
                0.959f to "0.959x (25→23.976fps)",
                0.999f to "0.999x (24→23.976fps)",
                1.000f to "1.000x (原速)",
                1.001f to "1.001x (23.976→24fps)",
                1.043f to "1.043x (23.976→25fps)"
            )
            presets.chunked(2).forEach { row ->
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    row.forEach { (rate, label) ->
                        FilterChip(
                            selected = kotlin.math.abs(syncConfig.speed - rate) < 0.0006f,
                            onClick = { onUpdateConfig(syncConfig.copy(speed = rate)) },
                            label = { Text(label, fontSize = 11.sp) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }

        // Anchor Lock
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(ThunderSurface, RoundedCornerShape(10.dp))
                .padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("调速基准锚点：${FormatUtils.formatDuration(syncConfig.anchorVideoMs)}", style = MaterialTheme.typography.labelLarge, color = Color.White)
                Text("锁定当前时刻后调倍率，当前对白不偏移", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = { onUpdateConfig(syncConfig.copy(anchorVideoMs = currentVideoMs)) }) {
                Text("锁定当前", color = ThunderCyan)
            }
        }

        // Font size slider
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("字幕字号", style = MaterialTheme.typography.labelLarge, color = Color.White)
            Text("${syncConfig.fontSizeSp} sp", color = ThunderCyan, style = MaterialTheme.typography.labelLarge)
        }
        Slider(
            value = syncConfig.fontSizeSp.toFloat().coerceIn(14f, 48f),
            onValueChange = { onUpdateConfig(syncConfig.copy(fontSizeSp = it.roundToInt())) },
            valueRange = 14f..48f
        )
    }
}

private fun serializeCuesToSrt(cues: List<SubtitleCue>): String {
    val sb = StringBuilder(cues.size * 64)
    for ((idx, cue) in cues.withIndex()) {
        sb.append(idx + 1).append('\n')
        sb.append(formatSrtTime(cue.startMs)).append(" --> ").append(formatSrtTime(cue.endMs)).append('\n')
        sb.append(cue.text).append("\n\n")
    }
    return sb.toString()
}

private fun formatSrtTime(ms: Long): String {
    val safe = ms.coerceAtLeast(0L)
    val hours = safe / 3_600_000L
    val mins = (safe % 3_600_000L) / 60_000L
    val secs = (safe % 60_000L) / 1_000L
    val millis = safe % 1_000L
    return String.format(Locale.US, "%02d:%02d:%02d,%03d", hours, mins, secs, millis)
}
