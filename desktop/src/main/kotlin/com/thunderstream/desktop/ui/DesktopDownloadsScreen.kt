package com.thunderstream.desktop.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.thunderstream.app.data.DownloadStatus
import com.thunderstream.app.data.DownloadTaskUi
import com.thunderstream.app.data.LinkType
import com.thunderstream.app.data.VideoFileUtils
import com.thunderstream.app.engine.LinkParser
import com.thunderstream.app.engine.StreamTarget
import com.thunderstream.app.ui.FormatUtils
import com.thunderstream.desktop.engine.DesktopDownloadCoordinator
import com.thunderstream.desktop.platform.WindowsSystemActions
import kotlinx.coroutines.launch
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.io.File

enum class DesktopNavTab {
    ALL, DOWNLOADING, COMPLETED, SETTINGS
}

@Composable
fun DesktopMainScreen(
    coordinator: DesktopDownloadCoordinator,
    appIcon: ImageBitmap?,
    incomingExternalLink: String?,
    onConsumeExternalLink: () -> Unit,
    onPlayTarget: (StreamTarget) -> Unit,
    onShowMessage: (String) -> Unit
) {
    val tasks by coordinator.tasks.collectAsState()
    val config by coordinator.store.configFlow.collectAsState()
    val pendingSelectionTaskId by coordinator.pendingFileSelectionTaskId.collectAsState()
    val scope = rememberCoroutineScope()

    var currentTab by remember { mutableStateOf(DesktopNavTab.ALL) }
    var searchQuery by remember { mutableStateOf("") }
    var showAddDialog by remember { mutableStateOf(false) }
    var addDialogInitialText by remember { mutableStateOf("") }
    var pendingTorrentFile by remember { mutableStateOf<File?>(null) }
    var filePickerTaskId by remember { mutableStateOf<String?>(null) }
    var deleteConfirmTask by remember { mutableStateOf<DownloadTaskUi?>(null) }

    LaunchedEffect(pendingSelectionTaskId) {
        if (!pendingSelectionTaskId.isNullOrBlank()) {
            filePickerTaskId = pendingSelectionTaskId
            coordinator.consumePendingFileSelection()
        }
    }

    val totalSpeed = remember(tasks) { tasks.sumOf { it.downloadSpeedBytesPerSec } }
    val activeCount = remember(tasks) {
        tasks.count {
            it.status == DownloadStatus.DOWNLOADING ||
                it.status == DownloadStatus.FETCHING_METADATA ||
                it.status == DownloadStatus.SELECTING_FILES ||
                it.status == DownloadStatus.QUEUED
        }
    }
    val completedCount = remember(tasks) {
        tasks.count { it.status == DownloadStatus.COMPLETED || it.status == DownloadStatus.SEEDING }
    }

    val filteredTasks = remember(tasks, currentTab, searchQuery) {
        tasks.filter { task ->
            val matchTab = when (currentTab) {
                DesktopNavTab.ALL -> true
                DesktopNavTab.DOWNLOADING -> task.status != DownloadStatus.COMPLETED && task.status != DownloadStatus.SEEDING
                DesktopNavTab.COMPLETED -> task.status == DownloadStatus.COMPLETED || task.status == DownloadStatus.SEEDING
                DesktopNavTab.SETTINGS -> false
            }
            val matchSearch = searchQuery.isBlank() ||
                task.title.contains(searchQuery, ignoreCase = true) ||
                task.originalUri.contains(searchQuery, ignoreCase = true)
            matchTab && matchSearch
        }
    }

    Row(modifier = Modifier.fillMaxSize().background(ThunderBg)) {
        // Left Sidebar Rail
        Column(
            modifier = Modifier
                .width(236.dp)
                .fillMaxHeight()
                .background(ThunderSidebar)
                .border(width = 1.dp, color = ThunderBorder)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Brand header
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(vertical = 4.dp)
            ) {
                if (appIcon != null) {
                    Image(
                        bitmap = appIcon,
                        contentDescription = "ThunderStream",
                        modifier = Modifier.size(38.dp).clip(RoundedCornerShape(10.dp))
                    )
                } else {
                    Icon(Icons.Default.Bolt, contentDescription = null, tint = ThunderCyan, modifier = Modifier.size(32.dp))
                }
                Column {
                    Text("雷影下载", style = MaterialTheme.typography.titleMedium, color = Color.White)
                    Text("ThunderStream PC", style = MaterialTheme.typography.labelSmall, color = ThunderCyan)
                }
            }

            Spacer(Modifier.height(6.dp))

            Button(
                onClick = {
                    val clip = readClipboardText()
                    addDialogInitialText = if (clip != null && LinkParser.parse(clip).type != LinkType.UNSUPPORTED) clip else ""
                    showAddDialog = true
                },
                colors = ButtonDefaults.buttonColors(containerColor = ThunderCyan, contentColor = Color(0xFF001F29)),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth().height(42.dp)
            ) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("新建下载任务", fontWeight = FontWeight.Bold)
            }

            Spacer(Modifier.height(6.dp))

            SidebarNavItem(
                icon = Icons.Default.Download,
                label = "全部任务",
                badge = tasks.size.takeIf { it > 0 }?.toString(),
                selected = currentTab == DesktopNavTab.ALL,
                onClick = { currentTab = DesktopNavTab.ALL }
            )
            SidebarNavItem(
                icon = Icons.Default.CloudDownload,
                label = "下载中",
                badge = activeCount.takeIf { it > 0 }?.toString(),
                selected = currentTab == DesktopNavTab.DOWNLOADING,
                onClick = { currentTab = DesktopNavTab.DOWNLOADING }
            )
            SidebarNavItem(
                icon = Icons.Default.CheckCircle,
                label = "已完成",
                badge = completedCount.takeIf { it > 0 }?.toString(),
                selected = currentTab == DesktopNavTab.COMPLETED,
                onClick = { currentTab = DesktopNavTab.COMPLETED }
            )

            HorizontalDivider(color = ThunderBorder, modifier = Modifier.padding(vertical = 8.dp))

            SidebarNavItem(
                icon = Icons.Default.VideoFile,
                label = "播放本地视频",
                badge = null,
                selected = false,
                onClick = {
                    val picked = WindowsSystemActions.chooseFile(
                        "选择本地视频文件（支持边看边搜多源字幕）",
                        setOf("mp4", "mkv", "avi", "rmvb", "flv", "wmv", "mov", "webm", "ts", "m2ts", "m4v", "mpg", "mpeg")
                    )
                    if (picked != null) {
                        onPlayTarget(coordinator.createLocalVideoStreamTarget(picked))
                    }
                }
            )
            SidebarNavItem(
                icon = Icons.Default.Settings,
                label = "设置与字幕源",
                badge = null,
                selected = currentTab == DesktopNavTab.SETTINGS,
                onClick = { currentTab = DesktopNavTab.SETTINGS }
            )

            Spacer(Modifier.weight(1f))

            // Live speed status footer
            Surface(
                color = ThunderCard,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth().border(1.dp, ThunderBorder, RoundedCornerShape(10.dp))
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("全局下载速率", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        text = if (totalSpeed > 0L) FormatUtils.formatSpeed(totalSpeed) else "空闲 · 0 B/s",
                        style = MaterialTheme.typography.titleMedium,
                        color = if (totalSpeed > 0L) ThunderCyan else Color.White
                    )
                    Text(
                        "支持拖入 .torrent 种子或视频",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // Main Content Pane
        Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
            if (currentTab == DesktopNavTab.SETTINGS) {
                DesktopSettingsScreen(store = coordinator.store, onShowMessage = onShowMessage)
            } else {
                Column(modifier = Modifier.fillMaxSize().padding(24.dp)) {
                    // Top Header & Search Bar
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column {
                            Text(
                                text = when (currentTab) {
                                    DesktopNavTab.ALL -> "全部下载任务"
                                    DesktopNavTab.DOWNLOADING -> "正在下载"
                                    DesktopNavTab.COMPLETED -> "已完成任务"
                                    DesktopNavTab.SETTINGS -> ""
                                },
                                style = MaterialTheme.typography.headlineSmall,
                                color = Color.White
                            )
                            Text(
                                "支持 Magnet / BT 种子 / eD2k 电驴 / HTTP / 迅雷链 · 四级分片边下边播",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                placeholder = { Text("搜索任务名称...") },
                                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                                singleLine = true,
                                modifier = Modifier.width(240.dp)
                            )
                            OutlinedButton(
                                onClick = {
                                    val torrent = WindowsSystemActions.chooseFile("导入本地 .torrent 种子", setOf("torrent"))
                                    if (torrent != null) {
                                        pendingTorrentFile = torrent
                                    }
                                }
                            ) {
                                Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("导入种子")
                            }
                        }
                    }

                    Spacer(Modifier.height(18.dp))

                    if (filteredTasks.isEmpty()) {
                        EmptyTasksPlaceholder(
                            onNewDownload = {
                                addDialogInitialText = ""
                                showAddDialog = true
                            },
                            onImportTorrent = {
                                val torrent = WindowsSystemActions.chooseFile("导入本地 .torrent 种子", setOf("torrent"))
                                if (torrent != null) {
                                    pendingTorrentFile = torrent
                                }
                            }
                        )
                    } else {
                        LazyColumn(
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            contentPadding = PaddingValues(bottom = 24.dp)
                        ) {
                            items(filteredTasks, key = { it.id }) { task ->
                                DesktopTaskCard(
                                    task = task,
                                    onPause = { coordinator.pauseTask(task.id) },
                                    onResume = { coordinator.resumeTask(task.id) },
                                    onSelectFiles = { filePickerTaskId = task.id },
                                    onPlay = {
                                        val target = coordinator.resolveStreamTarget(task.id)
                                        if (target != null) {
                                            onPlayTarget(target)
                                        } else {
                                            onShowMessage("正在解析视频元数据，请稍候片刻")
                                        }
                                    },
                                    onOpenFolder = {
                                        val target = coordinator.resolveTaskTargetFile(task)
                                        if (target != null) WindowsSystemActions.openInExplorer(target)
                                        else onShowMessage("文件目录尚未创建")
                                    },
                                    onDelete = { deleteConfirmTask = task }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // Add Download Dialog (with per-task save folder selector defaulting to default download dir)
    if (showAddDialog) {
        AddDownloadDialog(
            initialText = addDialogInitialText,
            defaultSaveDir = config.downloadRootDir,
            onDismiss = { showAddDialog = false },
            onPickTorrent = { chosenSaveDir ->
                val torrent = WindowsSystemActions.chooseFile("选择 .torrent 种子文件", setOf("torrent"))
                if (torrent != null) {
                    showAddDialog = false
                    scope.launch {
                        coordinator.addLocalTorrentFile(torrent, File(chosenSaveDir))
                            .onSuccess { onShowMessage("已添加种子：${it.title}") }
                            .onFailure { onShowMessage(it.message ?: "添加失败") }
                    }
                }
            },
            onConfirm = { link, chosenSaveDir ->
                showAddDialog = false
                scope.launch {
                    coordinator.addLink(link, File(chosenSaveDir))
                        .onSuccess { onShowMessage("已开始下载：${it.title}") }
                        .onFailure { onShowMessage(it.message ?: "链接格式不支持") }
                }
            }
        )
    }

    // Local .torrent import confirm dialog (lets user choose save folder, defaulting to default folder)
    pendingTorrentFile?.let { torrentFile ->
        var saveDir by remember(torrentFile.absolutePath, config.downloadRootDir) {
            mutableStateOf(config.downloadRootDir)
        }
        AlertDialog(
            onDismissRequest = { pendingTorrentFile = null },
            containerColor = ThunderCard,
            title = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Default.Bolt, contentDescription = null, tint = ThunderCyan)
                    Text("导入本地 BT 种子", color = Color.White)
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.width(520.dp)) {
                    Text(torrentFile.name, style = MaterialTheme.typography.titleMedium, color = Color.White)
                    SaveFolderPickerRow(
                        saveDir = saveDir,
                        onSaveDirChange = { saveDir = it }
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val targetDir = File(saveDir.trim().ifBlank { config.downloadRootDir })
                        val f = torrentFile
                        pendingTorrentFile = null
                        scope.launch {
                            coordinator.addLocalTorrentFile(f, targetDir)
                                .onSuccess { onShowMessage("已添加种子任务：${it.title}") }
                                .onFailure { onShowMessage(it.message ?: "导入种子失败") }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = ThunderCyan, contentColor = Color(0xFF001F29))
                ) {
                    Text("立即下载", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingTorrentFile = null }) { Text("取消") }
            }
        )
    }

    // External link or dragged .torrent arrival confirm dialog (with save folder selector)
    if (!incomingExternalLink.isNullOrBlank()) {
        val localFile = remember(incomingExternalLink) {
            File(incomingExternalLink.trim().trim('"')).takeIf { it.exists() && it.isFile }
        }
        val parsed = remember(incomingExternalLink) { LinkParser.parse(incomingExternalLink) }
        var saveDir by remember(incomingExternalLink, config.downloadRootDir) {
            mutableStateOf(config.downloadRootDir)
        }
        AlertDialog(
            onDismissRequest = onConsumeExternalLink,
            containerColor = ThunderCard,
            title = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Default.Bolt, contentDescription = null, tint = ThunderCyan)
                    Text(
                        if (localFile != null) "已拖入 BT 种子文件" else "已接收到外部下载链接",
                        color = Color.White
                    )
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.width(520.dp)) {
                    Text(
                        localFile?.name ?: parsed.suggestedTitle,
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White
                    )
                    Text(
                        if (localFile != null) "TORRENT · ${localFile.absolutePath}"
                        else "${parsed.type.name} · ${incomingExternalLink.take(120)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    SaveFolderPickerRow(
                        saveDir = saveDir,
                        onSaveDirChange = { saveDir = it }
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val link = incomingExternalLink
                        val targetDir = File(saveDir.trim().ifBlank { config.downloadRootDir })
                        onConsumeExternalLink()
                        scope.launch {
                            coordinator.addLink(link, targetDir)
                                .onSuccess { onShowMessage("已开始下载：${it.title}") }
                                .onFailure { onShowMessage(it.message ?: "无法解析链接") }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = ThunderCyan, contentColor = Color(0xFF001F29))
                ) {
                    Text("立即下载", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = onConsumeExternalLink) { Text("取消") }
            }
        )
    }

    // Xunlei-style Selective Folder File Picker Dialog
    val pickerTask = filePickerTaskId?.let { id -> tasks.firstOrNull { it.id == id } }
    if (pickerTask != null && pickerTask.files.isNotEmpty()) {
        DesktopTorrentFilePickerDialog(
            task = pickerTask,
            onDismiss = { filePickerTaskId = null },
            onConfirmSelection = { selectedIndices ->
                coordinator.selectTorrentFiles(pickerTask.id, selectedIndices)
                filePickerTaskId = null
                onShowMessage("已开始下载所选 ${selectedIndices.size} 个文件")
            },
            onPlayFile = { fileIndex ->
                val selected = pickerTask.files.filter { it.isSelected }.map { it.index }.toMutableSet()
                selected.add(fileIndex)
                coordinator.selectTorrentFiles(pickerTask.id, selected)
                filePickerTaskId = null
                val target = coordinator.resolveStreamTarget(pickerTask.id, fileIndex)
                if (target != null) onPlayTarget(target)
            }
        )
    }

    // Delete Confirmation Dialog
    deleteConfirmTask?.let { task ->
        var deleteFiles by remember(task.id) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { deleteConfirmTask = null },
            containerColor = ThunderCard,
            title = { Text("删除下载任务", color = Color.White) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("确定要移除「${task.title}」吗？", color = MaterialTheme.colorScheme.onSurface)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.clickable { deleteFiles = !deleteFiles }
                    ) {
                        Checkbox(checked = deleteFiles, onCheckedChange = { deleteFiles = it })
                        Text("同时删除本地已下载的文件", style = MaterialTheme.typography.bodyMedium, color = ThunderRed)
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        coordinator.deleteTask(task.id, deleteFiles)
                        deleteConfirmTask = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = ThunderRed, contentColor = Color.White)
                ) {
                    Text("确认删除")
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteConfirmTask = null }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun SidebarNavItem(
    icon: ImageVector,
    label: String,
    badge: String?,
    selected: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) ThunderCyan.copy(alpha = 0.14f) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (selected) ThunderCyan else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(19.dp)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = if (selected) ThunderCyan else Color.White,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
            )
        }
        if (badge != null) {
            Box(
                modifier = Modifier
                    .background(if (selected) ThunderCyan else ThunderCard, RoundedCornerShape(12.dp))
                    .padding(horizontal = 7.dp, vertical = 2.dp)
            ) {
                Text(
                    text = badge,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (selected) Color(0xFF001F29) else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun DesktopTaskCard(
    task: DownloadTaskUi,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onSelectFiles: () -> Unit,
    onPlay: () -> Unit,
    onOpenFolder: () -> Unit,
    onDelete: () -> Unit
) {
    val isDownloading = task.status == DownloadStatus.DOWNLOADING ||
        task.status == DownloadStatus.FETCHING_METADATA ||
        task.status == DownloadStatus.QUEUED
    val isSelecting = task.status == DownloadStatus.SELECTING_FILES
    val isCompleted = task.status == DownloadStatus.COMPLETED || task.status == DownloadStatus.SEEDING

    val badgeColor = when (task.linkType) {
        LinkType.MAGNET -> ThunderCyan
        LinkType.TORRENT_FILE -> ThunderViolet
        LinkType.ED2K -> ThunderAmber
        LinkType.HTTP -> ThunderGreen
        LinkType.UNSUPPORTED -> ThunderRed
    }

    val statusText = when (task.status) {
        DownloadStatus.FETCHING_METADATA -> "正在获取磁力元数据 (${task.peersCount}节点)..."
        DownloadStatus.SELECTING_FILES -> "等待选择下载文件（共 ${task.files.size} 个）"
        DownloadStatus.DOWNLOADING -> "下载中 · ${FormatUtils.formatSpeed(task.downloadSpeedBytesPerSec)}"
        DownloadStatus.PAUSED -> "已暂停"
        DownloadStatus.COMPLETED, DownloadStatus.SEEDING -> "已完成"
        DownloadStatus.QUEUED -> "准备中..."
        DownloadStatus.ERROR -> task.errorMessage ?: "下载出错"
    }

    Surface(
        color = ThunderCard,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, if (isSelecting) ThunderAmber.copy(alpha = 0.55f) else ThunderBorder, RoundedCornerShape(14.dp))
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Box(
                        modifier = Modifier
                            .background(badgeColor.copy(alpha = 0.16f), RoundedCornerShape(6.dp))
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    ) {
                        Text(task.linkType.name, color = badgeColor, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                    Text(
                        text = task.title,
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Default.DeleteOutline, contentDescription = "删除", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            LinearProgressIndicator(
                progress = { task.progress },
                modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                color = when {
                    isCompleted -> ThunderGreen
                    isSelecting -> ThunderAmber
                    task.status == DownloadStatus.ERROR -> ThunderRed
                    else -> ThunderCyan
                },
                trackColor = Color.White.copy(alpha = 0.10f)
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                val statusColor = when (task.status) {
                    DownloadStatus.DOWNLOADING -> ThunderCyan
                    DownloadStatus.SELECTING_FILES -> ThunderAmber
                    DownloadStatus.COMPLETED, DownloadStatus.SEEDING -> ThunderGreen
                    DownloadStatus.ERROR -> ThunderRed
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                Text(statusText, style = MaterialTheme.typography.bodySmall, color = statusColor, fontWeight = FontWeight.Medium)

                val pct = (task.progress * 100f).toInt()
                val peerPart = if (task.linkType == LinkType.MAGNET || task.linkType == LinkType.TORRENT_FILE || task.linkType == LinkType.ED2K) {
                    " · ${task.peersCount} 节点"
                } else ""
                Text(
                    "${FormatUtils.formatBytes(task.downloadedBytes)} / ${FormatUtils.formatBytes(task.totalBytes)} ($pct%)$peerPart",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (isSelecting) {
                        Button(
                            onClick = onSelectFiles,
                            colors = ButtonDefaults.buttonColors(containerColor = ThunderCyan, contentColor = Color(0xFF001F29)),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                        ) {
                            Icon(Icons.Default.Folder, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("选择下载文件 (${task.files.size})", fontWeight = FontWeight.Bold)
                        }
                    } else if (!isCompleted) {
                        OutlinedButton(
                            onClick = if (isDownloading) onPause else onResume,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                        ) {
                            Icon(
                                if (isDownloading) Icons.Default.Pause else Icons.Default.PlayArrow,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(if (isDownloading) "暂停" else "继续")
                        }
                    }

                    if (task.files.size > 1 && !isSelecting) {
                        val selectedCnt = task.files.count { it.isSelected }
                        OutlinedButton(
                            onClick = onSelectFiles,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text("文件 ($selectedCnt/${task.files.size})")
                        }
                    }

                    OutlinedButton(
                        onClick = onOpenFolder,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("打开位置")
                    }
                }

                if (task.hasPlayableVideo && !isSelecting) {
                    Button(
                        onClick = onPlay,
                        colors = ButtonDefaults.buttonColors(containerColor = ThunderCyan, contentColor = Color(0xFF001F29)),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)
                    ) {
                        Icon(Icons.Default.PlayCircle, contentDescription = null, modifier = Modifier.size(17.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (isCompleted) "立即播放" else "边下边播", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyTasksPlaceholder(
    onNewDownload: () -> Unit,
    onImportTorrent: () -> Unit
) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(Icons.Default.Bolt, contentDescription = null, tint = ThunderCyan.copy(alpha = 0.7f), modifier = Modifier.size(56.dp))
            Text("暂无下载任务", style = MaterialTheme.typography.titleLarge, color = Color.White)
            Text(
                "粘贴磁力链接 / eD2k / HTTP / 迅雷链，或直接将 .torrent 种子拖入窗口即可开始高速下载与边下边播",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                modifier = Modifier.padding(horizontal = 36.dp)
            )
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    onClick = onNewDownload,
                    colors = ButtonDefaults.buttonColors(containerColor = ThunderCyan, contentColor = Color(0xFF001F29))
                ) {
                    Icon(Icons.Default.Add, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("新建下载", fontWeight = FontWeight.Bold)
                }
                OutlinedButton(onClick = onImportTorrent) {
                    Icon(Icons.Default.FolderOpen, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("选择 .torrent 种子")
                }
            }
        }
    }
}

@Composable
private fun SaveFolderPickerRow(
    saveDir: String,
    onSaveDirChange: (String) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
        Text("保存到（默认选中默认下载目录）", style = MaterialTheme.typography.labelMedium, color = Color.White)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = saveDir,
                onValueChange = onSaveDirChange,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f)
            )
            OutlinedButton(
                onClick = {
                    val picked = WindowsSystemActions.chooseDirectory("选择本次下载保存目录", File(saveDir))
                    if (picked != null) onSaveDirChange(picked.absolutePath)
                }
            ) {
                Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("更改")
            }
        }
    }
}

@Composable
private fun AddDownloadDialog(
    initialText: String,
    defaultSaveDir: String,
    onDismiss: () -> Unit,
    onPickTorrent: (saveDir: String) -> Unit,
    onConfirm: (link: String, saveDir: String) -> Unit
) {
    var input by remember { mutableStateOf(initialText) }
    var saveDir by remember(defaultSaveDir) { mutableStateOf(defaultSaveDir) }
    val preview = remember(input) { if (input.isBlank()) null else LinkParser.parse(input) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ThunderCard,
        title = { Text("新建下载任务", color = Color.White) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.width(540.dp)) {
                Text(
                    "支持 magnet:?、ed2k://、thunder://、flashget://、qqdl://、http(s):// 及 .torrent 链接",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    placeholder = { Text("粘贴下载链接...") },
                    minLines = 3,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = {
                        readClipboardText()?.let { input = it }
                    }) {
                        Icon(Icons.Default.ContentPaste, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("粘贴剪贴板")
                    }
                    OutlinedButton(onClick = {
                        onPickTorrent(saveDir.trim().ifBlank { defaultSaveDir })
                    }) {
                        Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("选择本地 .torrent")
                    }
                }
                if (preview != null) {
                    val ok = preview.type != LinkType.UNSUPPORTED
                    Text(
                        text = if (ok) "已识别：${preview.type.name} · ${preview.suggestedTitle}"
                        else (preview.warningMessage ?: "无法识别的链接格式"),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (ok) ThunderGreen else ThunderRed
                    )
                }
                SaveFolderPickerRow(
                    saveDir = saveDir,
                    onSaveDirChange = { saveDir = it }
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(input, saveDir.trim().ifBlank { defaultSaveDir }) },
                enabled = input.isNotBlank() && preview?.type != LinkType.UNSUPPORTED,
                colors = ButtonDefaults.buttonColors(containerColor = ThunderCyan, contentColor = Color(0xFF001F29))
            ) {
                Text("立即下载", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

@Composable
private fun DesktopTorrentFilePickerDialog(
    task: DownloadTaskUi,
    onDismiss: () -> Unit,
    onConfirmSelection: (Set<Int>) -> Unit,
    onPlayFile: (Int) -> Unit
) {
    val initialSelected = remember(task.id) {
        if (task.status == DownloadStatus.SELECTING_FILES) {
            val videos = task.files.filter { it.isVideo }.map { it.index }.toSet()
            val subs = task.files.filter {
                val ext = it.name.substringAfterLast('.', "").lowercase()
                ext in setOf("srt", "ass", "ssa", "vtt")
            }.map { it.index }.toSet()
            (videos + subs).ifEmpty { task.files.map { it.index }.toSet() }
        } else {
            task.files.filter { it.isSelected }.map { it.index }.toSet()
        }
    }
    var selected by remember(task.id) { mutableStateOf(initialSelected) }
    val selectedBytes = remember(selected, task.files) {
        task.files.filter { it.index in selected }.sumOf { it.sizeBytes }
    }
    val videoCount = remember(task.files) { task.files.count { it.isVideo } }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            color = ThunderCard,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .width(640.dp)
                .heightIn(max = 620.dp)
                .border(1.dp, ThunderBorder, RoundedCornerShape(16.dp))
        ) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("选择要下载的文件", style = MaterialTheme.typography.titleLarge, color = Color.White)
                Text(task.title, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        selected = task.files.filter { it.isVideo }.map { it.index }.toSet()
                    }) {
                        Text("仅选视频 ($videoCount)")
                    }
                    OutlinedButton(onClick = {
                        selected = task.files.map { it.index }.toSet()
                    }) {
                        Text("全选")
                    }
                    OutlinedButton(onClick = { selected = emptySet() }) {
                        Text("全不选")
                    }
                }

                LazyColumn(
                    modifier = Modifier.weight(1f, fill = false).heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(task.files, key = { it.index }) { entry ->
                        val checked = entry.index in selected
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (checked) ThunderCyan.copy(alpha = 0.08f) else ThunderSurface)
                                .clickable {
                                    selected = if (checked) selected - entry.index else selected + entry.index
                                }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = {
                                    selected = if (it) selected + entry.index else selected - entry.index
                                },
                                colors = CheckboxDefaults.colors(checkedColor = ThunderCyan, checkmarkColor = Color(0xFF001F29))
                            )
                            Icon(
                                imageVector = if (entry.isVideo) Icons.Default.Movie else Icons.Default.Folder,
                                contentDescription = null,
                                tint = if (entry.isVideo) ThunderCyan else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = entry.relativePath,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (checked) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = FormatUtils.formatBytes(entry.sizeBytes),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (entry.isVideo) {
                                IconButton(onClick = { onPlayFile(entry.index) }) {
                                    Icon(Icons.Default.PlayCircle, contentDescription = "播放此视频", tint = ThunderCyan)
                                }
                            }
                        }
                    }
                }

                HorizontalDivider(color = ThunderBorder)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column {
                        Text("已选 ${selected.size} / ${task.files.size} 个文件", style = MaterialTheme.typography.labelLarge, color = Color.White)
                        Text("预计占用 ${FormatUtils.formatBytes(selectedBytes)}", style = MaterialTheme.typography.bodySmall, color = ThunderCyan)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TextButton(onClick = onDismiss) { Text("取消") }
                        Button(
                            onClick = { onConfirmSelection(selected) },
                            enabled = selected.isNotEmpty(),
                            colors = ButtonDefaults.buttonColors(containerColor = ThunderCyan, contentColor = Color(0xFF001F29))
                        ) {
                            Icon(Icons.Default.Bolt, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("开始下载所选", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
}

private fun readClipboardText(): String? {
    return runCatching {
        val clipboard = Toolkit.getDefaultToolkit().systemClipboard
        if (clipboard.isDataFlavorAvailable(DataFlavor.stringFlavor)) {
            (clipboard.getData(DataFlavor.stringFlavor) as? String)?.trim()
        } else null
    }.getOrNull()
}
