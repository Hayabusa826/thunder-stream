package com.thunderstream.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.thunderstream.app.data.AppSettings
import com.thunderstream.app.data.SettingsRepository
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    settingsRepository: SettingsRepository,
    downloadPath: String,
    onBack: () -> Unit
) {
    val saved by settingsRepository.settingsFlow.collectAsState(initial = AppSettings())
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    var assrtToken by remember(saved.assrtToken) { mutableStateOf(saved.assrtToken) }
    var subDlKey by remember(saved.subDlApiKey) { mutableStateOf(saved.subDlApiKey) }
    var openSubsKey by remember(saved.openSubtitlesApiKey) { mutableStateOf(saved.openSubtitlesApiKey) }
    var preferredLang by remember(saved.preferredSubtitleLang) { mutableStateOf(saved.preferredSubtitleLang) }
    var maxConnections by remember(saved.maxBtConnections) { mutableIntStateOf(saved.maxBtConnections) }
    var fontSize by remember(saved.defaultSubtitleFontSizeSp) { mutableIntStateOf(saved.defaultSubtitleFontSizeSp) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("设置与字幕源配置") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbar) }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "在线字幕网站配置",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "默认内置免密钥聚合源：迅雷字幕云库（含文件指纹精准匹配）、OpenSubtitles 开源直连（含 MovieHash）、射手影音指纹、SubtitleCat 与 Podnapisi。如需进一步扩展，还可填入以下可选免费 API Key：",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    OutlinedTextField(
                        value = assrtToken,
                        onValueChange = { assrtToken = it },
                        label = { Text("伪射手 ASSRT Token（推荐中文字幕）") },
                        placeholder = { Text("assrt.net 免费申请") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = subDlKey,
                        onValueChange = { subDlKey = it },
                        label = { Text("SubDL API Key（可选）") },
                        placeholder = { Text("subdl.com 控制台免费获取") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = openSubsKey,
                        onValueChange = { openSubsKey = it },
                        label = { Text("OpenSubtitles API Key（可选）") },
                        placeholder = { Text("opensubtitles.com 免费开发者密钥") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Text("默认搜索语言", style = MaterialTheme.typography.labelLarge)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("zh" to "中文优先", "en" to "英文", "all" to "全部语言").forEach { (code, label) ->
                            FilterChip(
                                selected = preferredLang == code,
                                onClick = { preferredLang = code },
                                label = { Text(label) }
                            )
                        }
                    }
                }
            }

            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "播放与下载引擎参数",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )

                    Text("默认字幕字号：${fontSize}sp", style = MaterialTheme.typography.bodyMedium)
                    Slider(
                        value = fontSize.toFloat(),
                        onValueChange = { fontSize = it.toInt() },
                        valueRange = 14f..34f
                    )

                    Text("BT 最大连接数：$maxConnections", style = MaterialTheme.typography.bodyMedium)
                    Slider(
                        value = maxConnections.toFloat(),
                        onValueChange = { maxConnections = it.toInt() },
                        valueRange = 100f..800f
                    )

                    Text(
                        text = "下载保存目录：$downloadPath",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Button(
                onClick = {
                    scope.launch {
                        settingsRepository.updateSettings {
                            it.copy(
                                assrtToken = assrtToken,
                                subDlApiKey = subDlKey,
                                openSubtitlesApiKey = openSubsKey,
                                preferredSubtitleLang = preferredLang,
                                maxBtConnections = maxConnections,
                                defaultSubtitleFontSizeSp = fontSize
                            )
                        }
                        snackbar.showSnackbar("设置已保存")
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("保存设置")
            }

            Spacer(Modifier.height(20.dp))
        }
    }
}
