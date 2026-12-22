package com.thunderstream.app.ui

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.FileDownloadDone
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlayCircleFilled
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.thunderstream.app.data.DownloadStatus
import com.thunderstream.app.data.DownloadTaskUi
import com.thunderstream.app.data.LinkType
import com.thunderstream.app.data.TorrentFileEntry
import com.thunderstream.app.engine.DownloadCoordinator
import com.thunderstream.app.engine.LinkParser
import com.thunderstream.app.ui.theme.ThunderCyan
import com.thunderstream.app.ui.theme.ThunderError
import com.thunderstream.app.ui.theme.ThunderSuccess
import com.thunderstream.app.ui.theme.ThunderWarning
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadsScreen(
    coordinator: DownloadCoordinator,
    pendingExternalUri: String?,
    onExternalUriConsumed: () -> Unit,
    pendingExternalTorrentUri: Uri? = null,
    onExternalTorrentConsumed: () -> Unit = {},
    onOpenPlayer: (taskId: String, fileIndex: Int) -> Unit,
    onOpenSettings: () -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    val tasks by coordinator.tasks.collectAsState()
    val pendingSelectionTaskId by coordinator.pendingFileSelectionTaskId.collectAsState()
    var selectedTab by remember { mutableIntStateOf(0) } // 0: 全部, 1: 下载中, 2: 已完成
    var showAddSheet by remember { mutableStateOf(false) }
    var isExternalLinkArrival by remember { mutableStateOf(false) }
    var linkInput by remember { mutableStateOf("") }
    var filePickerTaskId by remember { mutableStateOf<String?>(null) }
    var deleteTarget by remember { mutableStateOf<DownloadTaskUi?>(null) }
    var deleteLocalFiles by remember { mutableStateOf(true) }

    // Auto-open Xunlei-style folder file picker as soon as a multi-file magnet/torrent finishes metadata
    LaunchedEffect(pendingSelectionTaskId, tasks) {
        val targetId = pendingSelectionTaskId ?: return@LaunchedEffect
        val targetTask = tasks.firstOrNull { it.id == targetId }
        if (targetTask != null && targetTask.files.size > 1) {
            filePickerTaskId = targetId
            coordinator.consumePendingFileSelection()
        }
    }

    val clipboardCandidate = remember(showAddSheet, tasks.size) {
        val clip = clipboard.getText()?.text?.trim()
        if (LinkParser.isRecognizedLink(clip)) clip else null
    }

    // Auto-open add dialog when app receives a magnet/thunder/http link from external browser or Share sheet
    LaunchedEffect(pendingExternalUri) {
        if (!pendingExternalUri.isNullOrBlank()) {
            linkInput = pendingExternalUri
            isExternalLinkArrival = true
            showAddSheet = true
            onExternalUriConsumed()
        }
    }

    // Immediately import content:// or file:// .torrent opened from Chrome Downloads or File Manager
    LaunchedEffect(pendingExternalTorrentUri) {
        if (pendingExternalTorrentUri != null) {
            val uri = pendingExternalTorrentUri
            onExternalTorrentConsumed()
            val displayName = queryDisplayName(context.contentResolver, uri)
            val res = coordinator.addTorrentContentUri(uri, displayName)
            res.onSuccess {
                snackbarHostState.showSnackbar("已接管外部 BT 种子：${it.title}")
            }.onFailure {
                snackbarHostState.showSnackbar("打开种子失败：${it.message}")
            }
        }
    }

    val torrentFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                val displayName = queryDisplayName(context.contentResolver, uri)
                val res = coordinator.addTorrentContentUri(uri, displayName)
                res.onSuccess {
                    showAddSheet = false
                    snackbarHostState.showSnackbar("已添加 BT 种子任务：${it.title}")
                }.onFailure {
                    snackbarHostState.showSnackbar("添加种子失败：${it.message}")
                }
            }
        }
    }

    val filteredTasks = remember(tasks, selectedTab) {
        when (selectedTab) {
            1 -> tasks.filter {
                it.status == DownloadStatus.DOWNLOADING ||
                    it.status == DownloadStatus.FETCHING_METADATA ||
                    it.status == DownloadStatus.SELECTING_FILES ||
                    it.status == DownloadStatus.QUEUED ||
                    it.status == DownloadStatus.PAUSED
            }
            2 -> tasks.filter {
                it.status == DownloadStatus.COMPLETED || it.status == DownloadStatus.SEEDING
            }
            else -> tasks
        }
    }

    val totalDownSpeed = remember(tasks) { tasks.sumOf { it.downloadSpeedBytesPerSec } }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Bolt,
                            contentDescription = null,
                            tint = ThunderCyan,
                            modifier = Modifier.size(26.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Column {
                            Text(
                                text = "雷影下载",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = if (totalDownSpeed > 0) "总速率 ${FormatUtils.formatSpeed(totalDownSpeed)}"
                                else "支持 Magnet / BT / eD2k / HTTP / 迅雷链 · 边下边播",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                },
                actions = {
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Default.Settings, contentDescription = "设置")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = {
                    if (linkInput.isBlank() && clipboardCandidate != null) {
                        linkInput = clipboardCandidate
                    }
                    isExternalLinkArrival = false
                    showAddSheet = true
                },
                containerColor = ThunderCyan,
                contentColor = MaterialTheme.colorScheme.onPrimary
            ) {
                Icon(Icons.Default.Add, contentDescription = "新建下载")
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            // Filter tabs
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val tabs = listOf(
                    "全部 (${tasks.size})",
                    "下载中",
                    "已完成"
                )
                tabs.forEachIndexed { idx, label ->
                    FilterChip(
                        selected = selectedTab == idx,
                        onClick = { selectedTab = idx },
                        label = { Text(label) }
                    )
                }
            }

            if (filteredTasks.isEmpty()) {
                EmptyDownloadsPlaceholder(
                    onAddClick = { showAddSheet = true },
                    modifier = Modifier.weight(1f)
                )
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(filteredTasks, key = { it.id }) { task ->
                        DownloadTaskCard(
                            task = task,
                            onTogglePauseResume = {
                                if (task.status == DownloadStatus.PAUSED || task.status == DownloadStatus.ERROR) {
                                    coordinator.resumeTask(task.id)
                                } else {
                                    coordinator.pauseTask(task.id)
                                }
                            },
                            onStreamPlay = {
                                val selectedVideos = task.files.filter { it.isSelected && it.isVideo }
                                val videoFiles = selectedVideos.ifEmpty { task.files.filter { it.isVideo } }
                                if (videoFiles.size > 1) {
                                    filePickerTaskId = task.id
                                } else {
                                    val idx = videoFiles.firstOrNull()?.index ?: 0
                                    onOpenPlayer(task.id, idx)
                                }
                            },
                            onOpenFileList = {
                                if (task.files.isNotEmpty()) {
                                    filePickerTaskId = task.id
                                }
                            },
                            onExportToDownloads = {
                                scope.launch {
                                    val progressToast = launch {
                                        snackbarHostState.showSnackbar("正在导出到手机系统下载目录...")
                                    }
                                    val res = coordinator.exportTaskFile(task.id)
                                    progressToast.cancel()
                                    snackbarHostState.currentSnackbarData?.dismiss()
                                    res.onSuccess { dest ->
                                        snackbarHostState.showSnackbar("已保存到 $dest")
                                    }.onFailure { err ->
                                        snackbarHostState.showSnackbar("导出失败：${err.message}")
                                    }
                                }
                            },
                            onDelete = {
                                deleteLocalFiles = true
                                deleteTarget = task
                            }
                        )
                    }
                    item { Spacer(Modifier.height(72.dp)) }
                }
            }
        }
    }

    // Add Download Modal BottomSheet (always opens fully expanded so the Download button is visible immediately!)
    if (showAddSheet) {
        val addSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = {
                showAddSheet = false
                isExternalLinkArrival = false
            },
            sheetState = addSheetState
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = if (isExternalLinkArrival) "已接收到外部下载链接" else "新建下载任务",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                if (!isExternalLinkArrival) {
                    Text(
                        text = "支持 Magnet 磁力、eD2k 电驴、HTTP/HTTPS 直链、迅雷 thunder://、快车/旋风链接或本地 .torrent 种子。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                val preview = remember(linkInput) {
                    if (linkInput.isBlank()) null else LinkParser.parse(linkInput)
                }
                if (preview != null) {
                    val isOk = preview.type != LinkType.UNSUPPORTED
                    val sizeHint = if (preview.fileSizeBytes > 0L) " (${FormatUtils.formatBytes(preview.fileSizeBytes)})" else ""
                    Surface(
                        color = if (isOk) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                        else ThunderError.copy(alpha = 0.18f),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(10.dp)) {
                            Text(
                                text = if (isOk) "识别类型：${preview.type.name} · ${preview.suggestedTitle}$sizeHint"
                                else preview.warningMessage ?: "链接格式暂不支持",
                                style = MaterialTheme.typography.labelMedium,
                                color = if (isOk) ThunderCyan else ThunderError,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = linkInput,
                    onValueChange = { linkInput = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("下载链接") },
                    placeholder = { Text("magnet:?... 或 ed2k://|file|... 或 https://... 或 thunder://...") },
                    minLines = 2,
                    maxLines = 3,
                    trailingIcon = {
                        IconButton(onClick = {
                            clipboard.getText()?.text?.let { linkInput = it.trim() }
                        }) {
                            Icon(Icons.Default.ContentPaste, contentDescription = "粘贴")
                        }
                    }
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            torrentFileLauncher.launch(arrayOf("application/x-bittorrent", "*/*"))
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("选择 .torrent")
                    }

                    Button(
                        onClick = {
                            scope.launch {
                                val res = coordinator.addLink(linkInput)
                                res.onSuccess {
                                    linkInput = ""
                                    showAddSheet = false
                                    isExternalLinkArrival = false
                                    snackbarHostState.showSnackbar("已开始下载：${it.title}")
                                }.onFailure {
                                    snackbarHostState.showSnackbar(it.message ?: "添加任务失败")
                                }
                            }
                        },
                        enabled = linkInput.isNotBlank(),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Bolt, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("立即下载")
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }

    // Xunlei-style Multi-File Folder Selective Download & Streaming Sheet
    val activeFilePickerTask = remember(filePickerTaskId, tasks) {
        filePickerTaskId?.let { id -> tasks.firstOrNull { it.id == id } }
    }
    activeFilePickerTask?.let { task ->
        val isInitialSelection = task.status == DownloadStatus.SELECTING_FILES
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        var draftSelection by remember(task.id, isInitialSelection, task.files.size) {
            mutableStateOf(computeDefaultFileSelection(task.files, isInitialSelection))
        }
        val sortedFiles = remember(task.files) {
            task.files.sortedWith(
                compareByDescending<TorrentFileEntry> { it.isVideo }
                    .thenBy { it.relativePath.lowercase() }
            )
        }
        val selectedTotalBytes = remember(draftSelection, task.files) {
            task.files.filter { it.index in draftSelection }.sumOf { it.sizeBytes }
        }

        ModalBottomSheet(
            onDismissRequest = { filePickerTaskId = null },
            sheetState = sheetState
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 18.dp, vertical = 6.dp)
            ) {
                Text(
                    text = if (isInitialSelection) "选择要下载的文件" else "管理文件夹下载内容",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    text = task.title,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                Spacer(Modifier.height(10.dp))

                // Quick selection chips (like Xunlei: 仅选视频 / 全选 / 清空)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val videoIndices = remember(task.files) {
                        task.files.filter { it.isVideo }.map { it.index }.toSet()
                    }
                    if (videoIndices.isNotEmpty()) {
                        FilterChip(
                            selected = draftSelection == videoIndices,
                            onClick = { draftSelection = videoIndices },
                            label = { Text("仅选视频 (${videoIndices.size})", style = MaterialTheme.typography.labelSmall) }
                        )
                    }
                    FilterChip(
                        selected = draftSelection.size == task.files.size,
                        onClick = { draftSelection = task.files.map { it.index }.toSet() },
                        label = { Text("全选", style = MaterialTheme.typography.labelSmall) }
                    )
                    FilterChip(
                        selected = draftSelection.isEmpty(),
                        onClick = { draftSelection = emptySet() },
                        label = { Text("全不选", style = MaterialTheme.typography.labelSmall) }
                    )
                }

                Spacer(Modifier.height(8.dp))

                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp)
                ) {
                    items(sortedFiles, key = { it.index }) { file: TorrentFileEntry ->
                        val isChecked = file.index in draftSelection
                        val subFolder = file.relativePath.substringBeforeLast('/', "")
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (isChecked) {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.28f)
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    draftSelection = if (isChecked) {
                                        draftSelection - file.index
                                    } else {
                                        draftSelection + file.index
                                    }
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = isChecked,
                                    onCheckedChange = { checked ->
                                        draftSelection = if (checked) {
                                            draftSelection + file.index
                                        } else {
                                            draftSelection - file.index
                                        }
                                    }
                                )
                                Icon(
                                    imageVector = if (file.isVideo) Icons.Default.Movie else Icons.Default.FolderOpen,
                                    contentDescription = null,
                                    tint = if (file.isVideo) ThunderCyan else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(Modifier.width(8.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = file.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = if (isChecked) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val detailText = buildString {
                                        if (subFolder.isNotBlank() && subFolder != task.title) {
                                            append(subFolder)
                                            append(" · ")
                                        }
                                        if (file.downloadedBytes > 0L) {
                                            append("${FormatUtils.formatBytes(file.downloadedBytes)} / ")
                                        }
                                        append(FormatUtils.formatBytes(file.sizeBytes))
                                        if (file.downloadedBytes > 0L && file.sizeBytes > 0L) {
                                            append(" (${(file.progress * 100).toInt()}%)")
                                        }
                                    }
                                    Text(
                                        text = detailText,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                if (file.isVideo) {
                                    IconButton(
                                        onClick = {
                                            val updated = draftSelection + file.index
                                            coordinator.selectTorrentFiles(task.id, updated)
                                            filePickerTaskId = null
                                            onOpenPlayer(task.id, file.index)
                                        }
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.PlayCircleFilled,
                                            contentDescription = "边下边播",
                                            tint = ThunderCyan,
                                            modifier = Modifier.size(28.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))
                HorizontalDivider()
                Spacer(Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "已选 ${draftSelection.size} / ${task.files.size} 个文件",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "预计占用 ${FormatUtils.formatBytes(selectedTotalBytes)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = ThunderCyan
                        )
                    }
                    Button(
                        onClick = {
                            coordinator.selectTorrentFiles(task.id, draftSelection)
                            filePickerTaskId = null
                            scope.launch {
                                snackbarHostState.showSnackbar("已开始下载所选的 ${draftSelection.size} 个文件")
                            }
                        },
                        enabled = draftSelection.isNotEmpty(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = ThunderCyan,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        )
                    ) {
                        Icon(Icons.Default.Bolt, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = if (isInitialSelection) "开始下载所选" else "确认并下载",
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
            }
        }
    }

    // Delete Confirmation Dialog
    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("删除下载任务") },
            text = {
                Column {
                    Text("确定要删除「${target.title}」吗？")
                    Spacer(Modifier.height(8.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.clickable { deleteLocalFiles = !deleteLocalFiles }
                    ) {
                        Checkbox(checked = deleteLocalFiles, onCheckedChange = { deleteLocalFiles = it })
                        Text("同时删除本地已下载文件", style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    coordinator.deleteTask(target.id, deleteLocalFiles)
                    deleteTarget = null
                }) {
                    Text("删除", color = ThunderError)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun DownloadTaskCard(
    task: DownloadTaskUi,
    onTogglePauseResume: () -> Unit,
    onStreamPlay: () -> Unit,
    onOpenFileList: () -> Unit,
    onExportToDownloads: () -> Unit,
    onDelete: () -> Unit
) {
    val statusColor = when (task.status) {
        DownloadStatus.COMPLETED, DownloadStatus.SEEDING -> ThunderSuccess
        DownloadStatus.DOWNLOADING, DownloadStatus.FETCHING_METADATA -> ThunderCyan
        DownloadStatus.SELECTING_FILES, DownloadStatus.PAUSED, DownloadStatus.QUEUED -> ThunderWarning
        DownloadStatus.ERROR -> ThunderError
    }

    val statusText = when (task.status) {
        DownloadStatus.QUEUED -> "队列中"
        DownloadStatus.FETCHING_METADATA -> "正在解析磁力元数据..."
        DownloadStatus.SELECTING_FILES -> "等待选择下载文件（共 ${task.files.size} 个）"
        DownloadStatus.DOWNLOADING -> "下载中 · ${FormatUtils.formatSpeed(task.downloadSpeedBytesPerSec)}"
        DownloadStatus.PAUSED -> "已暂停"
        DownloadStatus.COMPLETED -> "已完成"
        DownloadStatus.SEEDING -> "做种中 · ↑${FormatUtils.formatSpeed(task.uploadSpeedBytesPerSec)}"
        DownloadStatus.ERROR -> task.errorMessage ?: "下载失败"
    }

    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(statusColor.copy(alpha = 0.18f))
                        .padding(horizontal = 7.dp, vertical = 3.dp)
                ) {
                    Text(
                        text = when (task.linkType) {
                            LinkType.MAGNET -> "MAGNET"
                            LinkType.TORRENT_FILE -> "BT"
                            LinkType.HTTP -> "HTTP"
                            LinkType.ED2K -> "ED2K"
                            LinkType.UNSUPPORTED -> "?"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = statusColor,
                        fontWeight = FontWeight.Bold
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = task.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) {
                    Icon(
                        Icons.Default.DeleteOutline,
                        contentDescription = "删除",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Spacer(Modifier.height(10.dp))

            if (task.status == DownloadStatus.FETCHING_METADATA) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp)),
                    color = ThunderCyan
                )
            } else {
                LinearProgressIndicator(
                    progress = { task.progress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp)),
                    color = statusColor,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                )
            }

            Spacer(Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelMedium,
                    color = statusColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = buildString {
                        append(FormatUtils.formatBytes(task.downloadedBytes))
                        if (task.totalBytes > 0L) {
                            append(" / ")
                            append(FormatUtils.formatBytes(task.totalBytes))
                            append(" (${(task.progress * 100).toInt()}%)")
                        }
                        if (task.peersCount > 0) {
                            append(" · ${task.peersCount}节点")
                        }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (task.status == DownloadStatus.SELECTING_FILES) {
                    Button(
                        onClick = onOpenFileList,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = ThunderCyan,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        ),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(5.dp))
                        Text("选择下载文件 (${task.files.size})", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.weight(1f))
                } else {
                    if (task.status != DownloadStatus.COMPLETED && task.status != DownloadStatus.SEEDING) {
                        OutlinedButton(
                            onClick = onTogglePauseResume,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            val isPausedOrErr = task.status == DownloadStatus.PAUSED || task.status == DownloadStatus.ERROR
                            Icon(
                                imageVector = if (isPausedOrErr) Icons.Default.PlayArrow else Icons.Default.Pause,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(if (isPausedOrErr) "继续" else "暂停", style = MaterialTheme.typography.labelMedium)
                        }
                    } else {
                        OutlinedButton(
                            onClick = onExportToDownloads,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.FileDownloadDone,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text("保存到相册/下载", style = MaterialTheme.typography.labelMedium)
                        }
                    }

                    if (task.files.size > 1) {
                        val selectedCount = task.files.count { it.isSelected }
                        OutlinedButton(
                            onClick = onOpenFileList,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text("文件 ($selectedCount/${task.files.size})", style = MaterialTheme.typography.labelMedium)
                        }
                    }

                    Spacer(Modifier.weight(1f))

                    // Prominent "边下边播" button for video tasks (or any task once metadata arrives)
                    val canStream = task.status != DownloadStatus.FETCHING_METADATA &&
                        (task.hasPlayableVideo || task.files.isNotEmpty() || task.downloadedBytes > 0L)
                    if (canStream) {
                        Button(
                            onClick = onStreamPlay,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = ThunderCyan,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            ),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.PlayCircleFilled,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(5.dp))
                            Text(
                                text = if (task.status == DownloadStatus.COMPLETED) "立即播放" else "边下边播",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyDownloadsPlaceholder(
    onAddClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = Icons.Default.Bolt,
            contentDescription = null,
            tint = ThunderCyan.copy(alpha = 0.65f),
            modifier = Modifier.size(64.dp)
        )
        Spacer(Modifier.height(14.dp))
        Text(
            text = "还没有下载任务",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "支持 Magnet 磁力、eD2k 电驴、.torrent 种子、HTTP/HTTPS 直链与迅雷链接，视频任务支持边下边播 + 全网字幕精准搜索 + 字幕时移倍速微调",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(18.dp))
        Button(onClick = onAddClick) {
            Icon(Icons.Default.Add, contentDescription = null)
            Spacer(Modifier.width(6.dp))
            Text("新建下载")
        }
    }
}

private fun computeDefaultFileSelection(
    files: List<TorrentFileEntry>,
    isInitialSelection: Boolean
): Set<Int> {
    if (files.isEmpty()) return emptySet()
    if (!isInitialSelection) {
        return files.filter { it.isSelected }.map { it.index }.toSet()
    }
    // For a brand-new folder: pre-select the largest video file (plus bundled subtitle files if only 1 video)
    // so the user never accidentally downloads an entire multi-episode folder, while still able to check more in 1 tap.
    val videos = files.filter { it.isVideo }
    if (videos.size == 1) {
        val subExts = setOf("srt", "ass", "ssa", "vtt")
        val subs = files.filter { it.name.substringAfterLast('.', "").lowercase() in subExts }
        return (videos + subs).map { it.index }.toSet()
    }
    val best = videos.maxByOrNull { it.sizeBytes } ?: files.maxByOrNull { it.sizeBytes }
    return best?.let { setOf(it.index) } ?: emptySet()
}

private fun queryDisplayName(resolver: android.content.ContentResolver, uri: Uri): String? {
    return runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()
}
