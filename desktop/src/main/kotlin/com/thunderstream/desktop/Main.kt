package com.thunderstream.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.thunderstream.app.data.VideoFileUtils
import com.thunderstream.app.engine.StreamTarget
import com.thunderstream.desktop.data.DesktopStore
import com.thunderstream.desktop.data.defaultAppDataDir
import com.thunderstream.desktop.engine.DesktopDownloadCoordinator
import com.thunderstream.desktop.platform.SingleInstanceBridge
import com.thunderstream.desktop.ui.DesktopMainScreen
import com.thunderstream.desktop.ui.DesktopPlayerScreen
import com.thunderstream.desktop.ui.ThunderCard
import com.thunderstream.desktop.ui.ThunderCyan
import com.thunderstream.desktop.ui.ThunderDesktopTheme
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import java.awt.Dimension
import java.awt.datatransfer.DataFlavor
import java.awt.dnd.DnDConstants
import java.awt.dnd.DropTarget
import java.awt.dnd.DropTargetAdapter
import java.awt.dnd.DropTargetDropEvent
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import javax.imageio.ImageIO
import javax.swing.SwingUtilities

fun main(args: Array<String>) {
    // Configure crisp, non-blocking Skiko OpenGL rendering on Windows before AWT/Skia loads
    if (System.getProperty("sun.java2d.d3d").isNullOrBlank()) {
        System.setProperty("sun.java2d.d3d", "false")
    }
    if (System.getProperty("skiko.renderApi").isNullOrBlank()) {
        System.setProperty("skiko.renderApi", "OPENGL")
    }
    if (System.getProperty("skiko.vsync.enabled").isNullOrBlank()) {
        System.setProperty("skiko.vsync.enabled", "false")
    }
    if (System.getProperty("skiko.rendering.windows.waitForFrameVsyncOnRedrawImmediately").isNullOrBlank()) {
        System.setProperty("skiko.rendering.windows.waitForFrameVsyncOnRedrawImmediately", "false")
    }

    installCrashLogger()
    ensureLibtorrentNativeDll()

    val incomingEvents = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val ipcBridge = SingleInstanceBridge { payload ->
        incomingEvents.tryEmit(payload)
    }

    // If another ThunderStream instance is already running, forward magnet/ed2k/.torrent arg and exit!
    if (ipcBridge.tryForwardToExistingInstance(args)) {
        return
    }
    ipcBridge.startServer()

    val store = DesktopStore()
    val coordinator = DesktopDownloadCoordinator(store)

    val initialArg = args.firstOrNull { it.isNotBlank() }

    application {
        val windowState = rememberWindowState(
            placement = WindowPlacement.Floating,
            position = WindowPosition.Aligned(Alignment.Center),
            size = DpSize(1280.dp, 800.dp)
        )
        val appIconBitmap: ImageBitmap? = remember { loadAppIconBitmap() }
        val iconPainter = remember(appIconBitmap) { appIconBitmap?.let { BitmapPainter(it) } }

        val scope = rememberCoroutineScope()
        val snackbarHostState = remember { SnackbarHostState() }

        var activeStreamTarget by remember { mutableStateOf<StreamTarget?>(null) }
        var pendingExternalLink by remember { mutableStateOf<String?>(null) }

        fun showToast(msg: String) {
            scope.launch {
                snackbarHostState.currentSnackbarData?.dismiss()
                snackbarHostState.showSnackbar(msg)
            }
        }

        fun handleIncomingInput(raw: String) {
            val clean = raw.trim().trim('"')
            if (clean.isBlank() || clean == "__ACTIVATE__") return
            val file = File(clean)
            if (file.exists() && file.isFile) {
                when {
                    file.extension.equals("torrent", ignoreCase = true) -> {
                        scope.launch {
                            coordinator.addLocalTorrentFile(file)
                                .onSuccess { showToast("已添加种子任务：${it.title}") }
                                .onFailure { showToast(it.message ?: "导入种子失败") }
                        }
                    }
                    VideoFileUtils.isVideoFile(file.name) -> {
                        activeStreamTarget = coordinator.createLocalVideoStreamTarget(file)
                    }
                    else -> showToast("暂不支持直接打开该文件：${file.name}")
                }
            } else {
                pendingExternalLink = clean
            }
        }

        LaunchedEffect(initialArg) {
            if (!initialArg.isNullOrBlank()) {
                handleIncomingInput(initialArg)
            }
        }

        Window(
            onCloseRequest = {
                ipcBridge.stop()
                coordinator.shutdown()
                exitApplication()
            },
            state = windowState,
            title = if (activeStreamTarget != null) {
                "${activeStreamTarget!!.title} - 雷影下载 ThunderStream"
            } else {
                "雷影下载 ThunderStream"
            },
            icon = iconPainter
        ) {
            // Set sensible minimum desktop window size & register native drag-and-drop
            DisposableEffect(window) {
                window.minimumSize = Dimension(960, 620)
                val dropTarget = DropTarget(window, object : DropTargetAdapter() {
                    override fun drop(dtde: DropTargetDropEvent) {
                        runCatching {
                            dtde.acceptDrop(DnDConstants.ACTION_COPY)
                            if (dtde.transferable.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                                @Suppress("UNCHECKED_CAST")
                                val files = dtde.transferable.getTransferData(DataFlavor.javaFileListFlavor) as? List<File>
                                files?.forEach { f -> handleIncomingInput(f.absolutePath) }
                            } else if (dtde.transferable.isDataFlavorSupported(DataFlavor.stringFlavor)) {
                                val text = dtde.transferable.getTransferData(DataFlavor.stringFlavor) as? String
                                if (!text.isNullOrBlank()) handleIncomingInput(text)
                            }
                            dtde.dropComplete(true)
                        }.onFailure {
                            dtde.dropComplete(false)
                        }
                    }
                })
                window.dropTarget = dropTarget
                onDispose {
                    window.dropTarget = null
                }
            }

            // Bring window to foreground when another instance forwards a magnet/ed2k link
            LaunchedEffect(Unit) {
                incomingEvents.collect { payload ->
                    SwingUtilities.invokeLater {
                        if (window.isVisible) {
                            window.toFront()
                            window.requestFocus()
                        }
                    }
                    handleIncomingInput(payload)
                }
            }

            ThunderDesktopTheme {
                Box(modifier = Modifier.fillMaxSize()) {
                    val target = activeStreamTarget
                    if (target != null) {
                        DesktopPlayerScreen(
                            target = target,
                            coordinator = coordinator,
                            isFullscreen = windowState.placement == WindowPlacement.Fullscreen,
                            onToggleFullscreen = {
                                windowState.placement = if (windowState.placement == WindowPlacement.Fullscreen) {
                                    WindowPlacement.Floating
                                } else {
                                    WindowPlacement.Fullscreen
                                }
                            },
                            onBack = {
                                if (windowState.placement == WindowPlacement.Fullscreen) {
                                    windowState.placement = WindowPlacement.Floating
                                }
                                activeStreamTarget = null
                            },
                            onShowMessage = ::showToast
                        )
                    } else {
                        DesktopMainScreen(
                            coordinator = coordinator,
                            appIcon = appIconBitmap,
                            incomingExternalLink = pendingExternalLink,
                            onConsumeExternalLink = { pendingExternalLink = null },
                            onPlayTarget = { activeStreamTarget = it },
                            onShowMessage = ::showToast
                        )
                    }

                    SnackbarHost(
                        hostState = snackbarHostState,
                        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 20.dp)
                    ) { data ->
                        Snackbar(
                            snackbarData = data,
                            containerColor = ThunderCard,
                            contentColor = Color.White,
                            actionColor = ThunderCyan
                        )
                    }
                }
            }
        }
    }
}

private fun ensureLibtorrentNativeDll() {
    if (!System.getProperty("libtorrent4j.jni.path").isNullOrBlank()) return
    runCatching {
        val resourcePath = "lib/x86_64/libtorrent4j.dll"
        val stream = Thread.currentThread().contextClassLoader.getResourceAsStream(resourcePath) ?: return
        val nativeDir = File(defaultAppDataDir(), "native").apply { mkdirs() }
        val dllFile = File(nativeDir, "libtorrent4j-2.1.0-39.dll")
        if (!dllFile.exists() || dllFile.length() < 1_000_000L) {
            val tmp = File(nativeDir, "libtorrent4j-2.1.0-39.dll.tmp")
            stream.use { input ->
                tmp.outputStream().use { out -> input.copyTo(out) }
            }
            if (dllFile.exists()) dllFile.delete()
            if (!tmp.renameTo(dllFile)) {
                tmp.copyTo(dllFile, overwrite = true)
                tmp.delete()
            }
        } else {
            stream.close()
        }
        System.setProperty("libtorrent4j.jni.path", dllFile.absolutePath)
    }
}

private fun installCrashLogger() {
    val logFile = File(defaultAppDataDir(), "crash.log")
    Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
        runCatching {
            val sw = StringWriter()
            throwable.printStackTrace(PrintWriter(sw))
            logFile.appendText("[${java.time.Instant.now()}] Uncaught on ${thread.name}:\n$sw\n")
        }
    }
}

private fun loadAppIconBitmap(): ImageBitmap? {
    return runCatching {
        val stream = Thread.currentThread().contextClassLoader.getResourceAsStream("icon.png") ?: return null
        stream.use { input ->
            ImageIO.read(input)?.toComposeImageBitmap()
        }
    }.getOrNull()
}
