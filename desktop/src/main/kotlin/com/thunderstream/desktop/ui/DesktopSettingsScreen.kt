package com.thunderstream.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.thunderstream.desktop.data.DesktopStore
import com.thunderstream.desktop.platform.WindowsProtocolRegistrar
import com.thunderstream.desktop.platform.WindowsSystemActions
import com.thunderstream.desktop.player.LibVlcLocator
import java.io.File
import kotlin.math.roundToInt

@Composable
fun DesktopSettingsScreen(
    store: DesktopStore,
    onShowMessage: (String) -> Unit
) {
    val config by store.configFlow.collectAsState()

    var downloadDir by remember(config.downloadRootDir) { mutableStateOf(config.downloadRootDir) }
    var assrtToken by remember(config.assrtToken) { mutableStateOf(config.assrtToken) }
    var subDlKey by remember(config.subDlApiKey) { mutableStateOf(config.subDlApiKey) }
    var openSubKey by remember(config.openSubtitlesApiKey) { mutableStateOf(config.openSubtitlesApiKey) }
    var preferredLang by remember(config.preferredSubtitleLang) { mutableStateOf(config.preferredSubtitleLang) }
    var fontSize by remember(config.defaultSubtitleFontSizeSp) { mutableStateOf(config.defaultSubtitleFontSizeSp.toFloat()) }
    var maxConnections by remember(config.maxBtConnections) { mutableStateOf(config.maxBtConnections.toFloat()) }
    var protocolRegistered by remember { mutableStateOf(WindowsProtocolRegistrar.isRegistered()) }
    val vlcPath = remember { LibVlcLocator.locateAndRegister()?.absolutePath }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Column(
            modifier = Modifier.widthIn(max = 860.dp).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            Column {
                Text("设置与引擎配置", style = MaterialTheme.typography.headlineSmall, color = Color.White)
                Spacer(Modifier.height(4.dp))
                Text(
                    "管理 Windows 下载目录、浏览器磁力/电驴接管、多源字幕引擎与 LibVLC 播放器参数",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // 1. Storage & Windows Integration
            SettingsCard("存储路径与 Windows 系统集成") {
                Text("默认下载保存目录", style = MaterialTheme.typography.labelLarge, color = Color.White)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = downloadDir,
                        onValueChange = { downloadDir = it },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(onClick = {
                        val picked = WindowsSystemActions.chooseDirectory("选择默认下载目录", File(downloadDir))
                        if (picked != null) downloadDir = picked.absolutePath
                    }) {
                        Icon(Icons.Default.FolderOpen, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("浏览")
                    }
                    OutlinedButton(onClick = {
                        WindowsSystemActions.openInExplorer(File(downloadDir).apply { mkdirs() })
                    }) {
                        Text("打开目录")
                    }
                }

                Spacer(Modifier.height(8.dp))

                // Protocol registration row
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(ThunderSurface, RoundedCornerShape(10.dp))
                        .border(1.dp, ThunderBorder, RoundedCornerShape(10.dp))
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Default.Link, contentDescription = null, tint = ThunderCyan)
                            Text("关联浏览器磁力 / 电驴 / 迅雷链接", style = MaterialTheme.typography.titleSmall, color = Color.White)
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            if (protocolRegistered) "已关联 magnet://、ed2k://、thunder://，在浏览器点击链接将自动唤起雷影下载"
                            else "关联后在 Chrome / Edge 中点击 magnet://、ed2k://、thunder:// 可一键拉起本程序（无需管理员权限）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    if (protocolRegistered) {
                        OutlinedButton(onClick = {
                            WindowsProtocolRegistrar.unregister().onSuccess {
                                protocolRegistered = false
                                onShowMessage(it)
                            }.onFailure { onShowMessage(it.message ?: "取消失败") }
                        }) {
                            Text("取消关联")
                        }
                    } else {
                        Button(
                            onClick = {
                                WindowsProtocolRegistrar.register().onSuccess {
                                    protocolRegistered = true
                                    onShowMessage(it)
                                }.onFailure { onShowMessage(it.message ?: "关联失败") }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = ThunderCyan, contentColor = Color(0xFF001F29))
                        ) {
                            Text("一键关联")
                        }
                    }
                }

                // LibVLC Status Badge
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(ThunderSurface, RoundedCornerShape(10.dp))
                        .border(1.dp, ThunderBorder, RoundedCornerShape(10.dp))
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = if (vlcPath != null) Icons.Default.CheckCircle else Icons.Default.Warning,
                        contentDescription = null,
                        tint = if (vlcPath != null) ThunderGreen else ThunderAmber
                    )
                    Column {
                        Text(
                            if (vlcPath != null) "内置 LibVLC 全格式硬件解码引擎已就绪" else "未检测到 LibVLC 运行时",
                            style = MaterialTheme.typography.titleSmall,
                            color = Color.White
                        )
                        Text(
                            vlcPath ?: "请先运行 Gradle 任务 :desktop:downloadLibVlcWindows 自动下载官方 Windows x64 运行时",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // 2. Subtitle Engines
            SettingsCard("在线字幕聚合源配置") {
                Text(
                    "默认内置免密钥并发源：迅雷字幕云库（含 CID 文件指纹精准匹配）、OpenSubtitles 开源直连（含 MovieHash）、射手影音指纹、SubtitleCat 与 Podnapisi。如需进一步扩展，还可填入以下可选免费 Key：",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                OutlinedTextField(
                    value = assrtToken,
                    onValueChange = { assrtToken = it },
                    label = { Text("伪射手 ASSRT Token（推荐中文字幕，可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = subDlKey,
                    onValueChange = { subDlKey = it },
                    label = { Text("SubDL API Key（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = openSubKey,
                    onValueChange = { openSubKey = it },
                    label = { Text("OpenSubtitles v1 API Key（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Text("默认字幕搜索语言", style = MaterialTheme.typography.labelLarge, color = Color.White)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    listOf("zh" to "中文优先", "en" to "英文", "all" to "全部语言").forEach { (code, label) ->
                        FilterChip(
                            selected = preferredLang == code,
                            onClick = { preferredLang = code },
                            label = { Text(label) }
                        )
                    }
                }
            }

            // 3. Engine Parameters
            SettingsCard("播放与下载引擎参数") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("默认字幕字号", style = MaterialTheme.typography.bodyMedium, color = Color.White)
                    Text("${fontSize.roundToInt()} sp", style = MaterialTheme.typography.labelLarge, color = ThunderCyan)
                }
                Slider(
                    value = fontSize,
                    onValueChange = { fontSize = it },
                    valueRange = 14f..44f
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("BT 最大全局连接数", style = MaterialTheme.typography.bodyMedium, color = Color.White)
                    Text("${maxConnections.roundToInt()}", style = MaterialTheme.typography.labelLarge, color = ThunderCyan)
                }
                Slider(
                    value = maxConnections,
                    onValueChange = { maxConnections = it },
                    valueRange = 100f..800f
                )
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                Button(
                    onClick = {
                        store.updateConfig {
                            it.copy(
                                downloadRootDir = downloadDir,
                                assrtToken = assrtToken,
                                subDlApiKey = subDlKey,
                                openSubtitlesApiKey = openSubKey,
                                preferredSubtitleLang = preferredLang,
                                defaultSubtitleFontSizeSp = fontSize.roundToInt(),
                                maxBtConnections = maxConnections.roundToInt()
                            )
                        }
                        onShowMessage("设置已保存并立即生效")
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = ThunderCyan, contentColor = Color(0xFF001F29)),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Icon(Icons.Default.Save, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("保存设置", fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun SettingsCard(
    title: String,
    content: @Composable () -> Unit
) {
    Surface(
        color = ThunderCard,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, ThunderBorder, RoundedCornerShape(14.dp))
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = Color.White)
            content()
        }
    }
}
