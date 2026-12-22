<p align="center">
  <img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher_round.png" width="96" alt="ThunderStream Icon" />
</p>

<h1 align="center">雷影下载 ThunderStream (Android)</h1>

<p align="center">
  一款类似安卓端迅雷的开源下载与边下边播视频 App（Kotlin + Jetpack Compose + Material 3）<br/>
  支持 Magnet / BT / eD2k / HTTP / 迅雷链 · 四级分片边下边播 · 迅雷/OpenSubtitles/射手多源字幕匹配
</p>

## 界面预览

<table>
  <tr>
    <td align="center">
      <img src="docs/screenshots/01-downloads.png" width="240" alt="下载任务列表" /><br/>
      <sub><b>下载任务列表</b><br/>支持 Magnet / BT / eD2k / HTTP 实时速率与节点监控</sub>
    </td>
    <td align="center">
      <img src="docs/screenshots/02-folder-picker.png" width="240" alt="文件夹选择性下载" /><br/>
      <sub><b>文件夹选择性下载</b><br/>对齐手机迅雷，一键仅选视频与按需勾选文件</sub>
    </td>
    <td align="center">
      <img src="docs/screenshots/03-player.png" width="240" alt="全格式边下边播" /><br/>
      <sub><b>全格式边下边播播放器</b><br/>LibVLC 硬解、真实缓冲进度条与右下角全屏切换</sub>
    </td>
  </tr>
  <tr>
    <td align="center">
      <img src="docs/screenshots/04-subtitle-search.png" width="240" alt="全网字幕精准搜索" /><br/>
      <sub><b>全网多源字幕搜索</b><br/>免密钥聚合迅雷云库 / OpenSubtitles / 种子内置字幕</sub>
    </td>
    <td align="center">
      <img src="docs/screenshots/05-subtitle-sync.png" width="240" alt="字幕时移与倍率调节" /><br/>
      <sub><b>字幕时移与倍率调节</b><br/>常用时移置顶微调、帧率倍率预设与锚点锁定</sub>
    </td>
    <td align="center">
      <img src="docs/screenshots/06-settings.png" width="240" alt="设置与字幕源配置" /><br/>
      <sub><b>设置与引擎参数</b><br/>多字幕源扩展 Key、语言偏好与 BT 最大连接数</sub>
    </td>
  </tr>
</table>

## 核心功能

1. **主流协议全链路下载引擎**
   - **BT / 磁力链接 (`TorrentDownloadEngine`)**：基于 `libtorrent4j` 原生 C++ libtorrent 引擎，支持 `magnet:?xt=urn:btih:...` 与本地/远程 `.torrent` 种子文件；开启 IPv4+IPv6 双栈监听、全 Tracker/全 Tier 并发宣告、协议加密（MSE/PE）、`prefer_tcp` 抗移动网络 uTP 抖动、动态拉取国内直连 HTTP/HTTPS/UDP Tracker 池、`itorrents.org` 元数据镜像秒取与 15 秒卡滞自动重连看门狗。
   - **文件夹选择性下载（对齐手机迅雷）**：多文件磁力/种子在元数据就绪后自动弹出文件勾选面板（默认预选主视频，未勾选文件置为 `Priority.IGNORE` 零流量零落盘），支持「仅选视频 / 全选 / 全不选」、预计占用体积统计及下载途中随时增删文件。
   - **eD2k 电驴协议 (`Ed2kDownloadEngine`)**：纯 Kotlin 原生 eD2k / eMule 协议实现，支持 `ed2k://|file|...` 浏览器接管与 `thunder://` 嵌套解析、动态拉取 `server.met` 多服务器找源、HighID 节点 180 KiB 并发分块、内嵌 `|s=http(s)://...|` 镜像源加速与 `.ed2k.bitmap` 断点续传。
   - **HTTP / HTTPS 直链 (`HttpDownloadEngine`)**：基于 `OkHttp`，支持 `Range` 断点续传、`Content-Disposition` 文件名识别与 403 User-Agent 自动降级。
   - **迅雷 / 快车 / 旋风协议解码 (`LinkParser`)**：内置 `thunder://`、`flashget://`、`qqdl://` 递归解码，支持系统浏览器直接拉起磁力/电驴/迅雷链接（弹窗直接全展开一键下载）与剪贴板/系统分享识别。
   - **后台保活服务**：通过 `DownloadForegroundService` 在前台通知栏实时展示下载速率与任务数量。

2. **全格式视频边下边播（Streaming while Downloading）**
   - **本地 HTTP Range 流媒体代理 (`LocalStreamServer`)**：在手机本地启动 `127.0.0.1` 轻量 HTTP/1.1 Range 服务器，将 BitTorrent、eD2k 与 HTTP 下载实时桥接给播放器。
   - **四级原子分片调度与低延迟抢片**：普通下载自动连续预热片头前 10% + 片尾索引，进入边下边播后自动切换短队列低延迟模式（`request_queue_time = 1s` / `max_out_request_queue = 150`）与四级优先级窗口（`TOP_PRIORITY > SIX > DEFAULT > LOW`），拖动进度条瞬间触发字节预寻址并清空旧截止时间，集中带宽轰炸目标分片，进度条实时展示真实已连续落盘的缓冲边界。
   - **全格式硬解播放器 (`VlcPlayerController`)**：集成 **LibVLC (`libvlc-all:3.6.5`)**，原生支持 MKV、MP4、AVI、RMVB、FLV、WMV、MOV、TS、WebM 及 H.264/HEVC(H.265)/AV1/AC3/DTS 等主流封装与编码，本地回环 `400ms` 极速缓冲 + 关键帧快寻。

3. **全网字幕精准搜索、文件指纹匹配与防乱码显示**
   - **视频内容指纹精准匹配 (`VideoHashCalculator`)**：支持 **迅雷 CID（首/1/3/尾 20KB SHA-1）**、**OpenSubtitles 64 位 MovieHash（首尾 64KB，边下边播即可命中）**、**射手影音 4 点 MD5**，内置稀疏零字节保护。
   - **多字幕源免密钥并发聚合 (`SubtitleSearchRepository`)**：
     - 开箱即用免密钥：**迅雷指纹匹配 / 迅雷字幕云库（支持原文件名 + 关键词 + 片长校验）**、**OpenSubtitles 开源直连**、**射手影音指纹**、**SubtitleCat**、**Podnapisi**；
     - 可选免费 Key 扩展：设置页可填入 **伪射手 ASSRT** / **SubDL** / **OpenSubtitles v1 API**。
   - **智能片名清洗与防误配重排 (`VideoTitleParser`)**：自动提取片名、年份、季集号、番剧集数与冷门资源编号（完整保留如 `ABC-123` / `FC2-PPV-...`），按指纹 > 编号/分集 > 片长吻合 > 词元重合度 & 中文字幕优先排序并过滤无关噪音。
   - **种子内置字幕 & 防乱码解析 (`SubtitleParser`)**：自动扫描 BT 目录内随附字幕，自动解压 `.zip`/`.gz`，智能识别 `UTF-8` / `UTF-16` / `GB18030` / `GBK`，支持 **SRT / ASS / SSA / WebVTT** 及本地导入。

4. **字幕时移/倍率调节、全手势播放与一键导出**
   - **常用字幕时移置顶**：面板优先呈现**字幕时移（提前/延迟）**，提供滑块 + `±0.1s / ±0.5s / ±1s / ±5s` 步进与归零；下方提供**字幕倍率（0.50x – 2.00x）**、常见电影帧率预设（`0.959x` / `0.999x` / `1.001x` / `1.043x`）与基准锚点锁定：
     `subtitleTime = anchor + (videoTime - anchor) * speed + offsetMs`
   - **全手势播放器**：左滑亮度、右滑音量、横滑精准快进/快退、双击左/中/右（-10s / 暂停 / +10s）、自研上滑三档精细进度条、右下角全屏切换。
   - **MediaStore 一键导出**：已完成文件支持一键导出至手机公共 `Download/ThunderStream` 目录。

## 项目目录结构

```text
app/src/main/java/com/thunderstream/app/
├── ThunderStreamApp.kt                 # Application 与依赖初始化
├── MainActivity.kt                     # Compose Navigation 与外部磁力/电驴/迅雷/种子 Intent 接管
├── data/
│   ├── DownloadModels.kt               # Room 实体、UI 模型与视频 MIME 判断
│   ├── AppDatabase.kt                  # Room 本地任务持久化
│   └── SettingsRepository.kt           # DataStore 设置与字幕 API Key 存储
├── engine/
│   ├── LinkParser.kt                   # Magnet / eD2k / HTTP / thunder / flashget / qqdl 解析器
│   ├── TorrentDownloadEngine.kt        # libtorrent4j 高速引擎、选择性文件下载与四级流式调度器
│   ├── Ed2kProtocol.kt                 # eD2k 二进制协议编解码、server.met 解析与 180KiB 分块调度
│   ├── Ed2kDownloadEngine.kt           # 原生 eD2k 多服务器找源、节点直连与 HTTP 镜像引擎
│   ├── HttpDownloadEngine.kt           # OkHttp 断点续传与实时流式读取引擎
│   ├── MediaExportHelper.kt            # MediaStore 一键导出至公共下载目录
│   └── DownloadCoordinator.kt          # 统一任务调度、预寻址抢片与播放流地址生成
├── streaming/
│   └── LocalStreamServer.kt            # 本地 127.0.0.1 HTTP Range 边下边播代理服务 (BT/eD2k/HTTP)
├── subtitle/
│   ├── VideoHashCalculator.kt          # 迅雷 CID / OpenSubtitles MovieHash / 射手 MD5 指纹计算
│   ├── VideoTitleParser.kt             # 视频文件名清洗（片名/年份/季集/编号）
│   ├── SubtitleParser.kt               # SRT / ASS / SSA / VTT 解析 + ZIP/GZIP 解压 + GBK 防乱码
│   ├── SubtitleSyncEngine.kt           # 字幕时移、倍率、锚点锁定与二分查找渲染引擎
│   └── SubtitleSearchRepository.kt     # 迅雷云库 / OpenSubtitles / 射手 / SubtitleCat / ASSRT 聚合搜索
├── player/
│   └── VlcPlayerController.kt          # LibVLC 极速回环缓冲与关键帧快寻控制封装
├── service/
│   └── DownloadForegroundService.kt    # 后台下载保活前台服务
└── ui/
    ├── DownloadsScreen.kt              # 任务列表、全展开磁力/电驴确认弹窗、迅雷风格文件夹选文件面板
    ├── PlayerScreen.kt                 # 全屏播放器、字幕覆盖层、全网搜字幕与时移/倍率调节面板
    ├── VideoSeekBar.kt                 # 零延迟三档精度进度条（含真实连续缓冲指示）
    ├── SettingsScreen.kt               # 字幕 API Key、语言偏好与 BT 连接上限配置
    ├── FormatUtils.kt                  # 体积/速率/时长格式化工具
    └── theme/Theme.kt                  # 深色赛博青蓝 Material 3 主题
```

## 构建与运行指南

1. 准备 **JDK 17**（如 Eclipse Temurin 17）与 **Android SDK 35**（可通过 Android Studio 或官方 Android CLI 安装）。
2. 在项目根目录执行构建：
   ```bash
   # 编译全 ABI 分包 Debug APK（arm64-v8a / armeabi-v7a / x86_64 / universal）
   ./gradlew assembleDebug

   # 运行全部单元测试
   ./gradlew testDebugUnitTest
   ```
3. 将 `app/build/outputs/apk/debug/app-arm64-v8a-debug.apk` 安装到 Android 8.0+ 真机即可使用。
