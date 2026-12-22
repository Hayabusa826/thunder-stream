package com.thunderstream.app.subtitle

import com.thunderstream.app.data.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import kotlin.math.abs

enum class SubtitleProviderId(val displayName: String, val requiresKey: Boolean) {
    XUNLEI_CID("迅雷指纹匹配", false),
    XUNLEI_ORACLE("迅雷字幕云库", false),
    SHOOTER_HASH("射手影音指纹", false),
    OPENSUBTITLES_FREE("OpenSubtitles 直连", false),
    SUBTITLECAT("SubtitleCat", false),
    PODNAPISI("Podnapisi", false),
    ASSRT("伪射手 ASSRT", true),
    SUBDL("SubDL", true),
    OPENSUBTITLES("OpenSubtitles API", true)
}

data class SubtitleSearchItem(
    val id: String,
    val provider: SubtitleProviderId,
    val title: String,
    val language: String,
    val format: String,
    val downloadUrl: String?,
    val extraTokenId: String? = null, // file_id for OpenSubtitles, sub_id for ASSRT, detailUrl for SubtitleCat
    val downloadCount: Int = 0,
    val isExactHashMatch: Boolean = false,
    val durationMs: Long = 0L,
    val secondaryLabel: String? = null,
    val matchTag: String? = null
)

data class SubtitleSearchResponse(
    val results: List<SubtitleSearchItem>,
    val providerNotes: List<String>
)

data class SubtitleSearchContext(
    val keyword: String,
    val rawFileName: String? = null,
    val videoFilePath: String? = null,
    val videoDurationMs: Long = 0L,
    val isFileComplete: Boolean = false
)

/**
 * High-accuracy multi-provider subtitle search & downloader.
 *
 * Out-of-the-box keyless engines:
 * - Xunlei CID Hash (`api-shoulei-ssl.xunlei.com` & `sub.xmp.sandai.net`): exact file fingerprint match.
 * - Xunlei Oracle (`api-shoulei-ssl.xunlei.com/oracle/subtitle`): huge Chinese/bilingual/niche catalog with duration metadata.
 * - Shooter / SPlayer Hash (`shooter.cn/api/subapi.php`): 4-block MD5 exact file match.
 * - OpenSubtitles Legacy REST (`rest.opensubtitles.org`): keyless MovieHash + keyword search with direct .gz download.
 * - SubtitleCat & Podnapisi: preserved global keyless fallback engines.
 *
 * Optional API-key engines (configured in Settings):
 * - ASSRT (伪射手), SubDL, OpenSubtitles REST v1.
 */
class SubtitleSearchRepository {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(18, TimeUnit.SECONDS)
        .build()

    suspend fun search(
        keyword: String,
        languageFilter: String, // "zh", "en", "all"
        settings: AppSettings,
        rawFileName: String? = null,
        videoFilePath: String? = null,
        videoDurationMs: Long = 0L,
        isFileComplete: Boolean = false
    ): SubtitleSearchResponse = search(
        context = SubtitleSearchContext(
            keyword = keyword,
            rawFileName = rawFileName,
            videoFilePath = videoFilePath,
            videoDurationMs = videoDurationMs,
            isFileComplete = isFileComplete
        ),
        languageFilter = languageFilter,
        settings = settings
    )

    suspend fun search(
        context: SubtitleSearchContext,
        languageFilter: String,
        settings: AppSettings
    ): SubtitleSearchResponse = withContext(Dispatchers.IO) {
        val trimmed = context.keyword.trim()
        if (trimmed.isBlank() && context.rawFileName.isNullOrBlank()) {
            return@withContext SubtitleSearchResponse(emptyList(), listOf("请输入影片名称、编号或关键词"))
        }

        val parsedKeyword = VideoTitleParser.parse(trimmed.ifBlank { context.rawFileName.orEmpty() })
        val parsedRaw = context.rawFileName?.takeIf { it.isNotBlank() }?.let { VideoTitleParser.parse(it) }

        // Only attach local file hashes / raw filename search when the user's keyword still refers to the playing video
        val matchesPlayingVideo = shouldUseVideoContext(trimmed, parsedKeyword, context.rawFileName, parsedRaw)
        val hashes = if (matchesPlayingVideo && !context.videoFilePath.isNullOrBlank()) {
            VideoHashCalculator.computeHashes(
                file = File(context.videoFilePath),
                isComplete = context.isFileComplete
            )
        } else {
            null
        }

        val notes = mutableListOf<String>()
        val rawItems = coroutineScope {
            val jobs = mutableListOf<kotlinx.coroutines.Deferred<List<SubtitleSearchItem>>>()

            // 1) Exact File Fingerprint Matches (Xunlei CID + SubXL + Shooter + OpenSubtitles MovieHash)
            if (hashes?.xunleiCid != null) {
                jobs.add(async {
                    runCatching { searchXunleiOracleByCid(hashes.xunleiCid) }
                        .getOrDefault(emptyList())
                })
                jobs.add(async {
                    runCatching { searchXunleiSubxlByCid(hashes.xunleiCid) }
                        .getOrDefault(emptyList())
                })
            }
            if (hashes?.shooterHash != null) {
                jobs.add(async {
                    runCatching {
                        searchShooterByHash(
                            fileHash = hashes.shooterHash,
                            fileName = context.rawFileName ?: trimmed,
                            langFilter = languageFilter
                        )
                    }.getOrDefault(emptyList())
                })
            }
            if (hashes?.openSubtitlesHash != null) {
                jobs.add(async {
                    runCatching {
                        searchOpenSubtitlesFreeByHash(
                            movieHash = hashes.openSubtitlesHash,
                            fileSize = hashes.fileSize,
                            langFilter = languageFilter
                        )
                    }.getOrDefault(emptyList())
                })
            }

            // 2) Xunlei Oracle Cloud Search (keyword + raw filename for exact release / niche code hits)
            if (trimmed.isNotBlank()) {
                jobs.add(async {
                    runCatching { searchXunleiOracleByName(trimmed) }
                        .onFailure { notes.add("迅雷字幕云库: ${it.message ?: "请求失败"}") }
                        .getOrDefault(emptyList())
                })
            }
            val rawName = context.rawFileName?.trim()
            if (matchesPlayingVideo &&
                !rawName.isNullOrBlank() &&
                !rawName.equals(trimmed, ignoreCase = true)
            ) {
                jobs.add(async {
                    runCatching { searchXunleiOracleByName(rawName) }
                        .getOrDefault(emptyList())
                })
            }

            // 3) OpenSubtitles Keyless REST Search
            if (trimmed.isNotBlank()) {
                jobs.add(async {
                    runCatching { searchOpenSubtitlesFreeByQuery(trimmed, parsedKeyword, languageFilter) }
                        .onFailure { notes.add("OpenSubtitles 直连: ${it.message ?: "网络不可达"}") }
                        .getOrDefault(emptyList())
                })
            }

            // 4) SubtitleCat (preserved keyless global source)
            if (trimmed.isNotBlank()) {
                jobs.add(async {
                    runCatching { searchSubtitleCat(trimmed, languageFilter) }
                        .onFailure { notes.add("SubtitleCat: ${it.message ?: "请求失败"}") }
                        .getOrDefault(emptyList())
                })
            }

            // 5) Podnapisi (preserved keyless fallback)
            if (trimmed.isNotBlank()) {
                jobs.add(async {
                    runCatching { searchPodnapisi(trimmed, languageFilter) }
                        .onFailure { notes.add("Podnapisi: ${it.message ?: "网络不可达"}") }
                        .getOrDefault(emptyList())
                })
            }

            // 6) Optional API-key providers configured in Settings
            if (settings.assrtToken.isNotBlank() && trimmed.isNotBlank()) {
                jobs.add(async {
                    runCatching { searchAssrt(trimmed, settings.assrtToken) }
                        .onFailure { notes.add("伪射手 ASSRT: ${it.message ?: "请求失败"}") }
                        .getOrDefault(emptyList())
                })
            }
            if (settings.subDlApiKey.isNotBlank() && trimmed.isNotBlank()) {
                jobs.add(async {
                    runCatching { searchSubDl(trimmed, languageFilter, settings.subDlApiKey) }
                        .onFailure { notes.add("SubDL: ${it.message ?: "请求失败"}") }
                        .getOrDefault(emptyList())
                })
            }
            if (settings.openSubtitlesApiKey.isNotBlank() && trimmed.isNotBlank()) {
                jobs.add(async {
                    runCatching { searchOpenSubtitles(trimmed, languageFilter, settings.openSubtitlesApiKey) }
                        .onFailure { notes.add("OpenSubtitles API: ${it.message ?: "请求失败"}") }
                        .getOrDefault(emptyList())
                })
            }

            jobs.awaitAll().flatten()
        }

        val effectiveContext = context.copy(
            rawFileName = if (matchesPlayingVideo) context.rawFileName else null,
            videoDurationMs = if (matchesPlayingVideo) context.videoDurationMs else 0L
        )
        val ranked = rankAndFilterResults(
            items = rawItems,
            context = effectiveContext,
            parsedQuery = parsedKeyword,
            languageFilter = languageFilter
        )

        val visibleNotes = mutableListOf<String>()
        val exactCount = ranked.count { it.isExactHashMatch }
        if (exactCount > 0) {
            visibleNotes.add("已通过视频文件指纹精准命中 $exactCount 条匹配字幕（已置顶）。")
        } else if (ranked.isNotEmpty()) {
            val activeSources = ranked.map { it.provider.displayName }.distinct().take(4).joinToString(" / ")
            visibleNotes.add("已聚合检索 $activeSources，共匹配 ${ranked.size} 条候选字幕。")
        } else {
            visibleNotes.addAll(notes.filterNot { it.startsWith("Podnapisi:") })
        }

        SubtitleSearchResponse(
            results = ranked,
            providerNotes = visibleNotes
        )
    }

    suspend fun downloadAndParse(
        item: SubtitleSearchItem,
        settings: AppSettings,
        preferredLangOverride: String? = null
    ): Result<ParsedSubtitleTrack> = withContext(Dispatchers.IO) {
        runCatching {
            val effectiveLang = preferredLangOverride ?: settings.preferredSubtitleLang
            val (directUrl, resolvedName, userAgent) = when (item.provider) {
                SubtitleProviderId.SUBTITLECAT -> {
                    val (url, name) = resolveSubtitleCatDownloadUrl(
                        detailUrl = item.extraTokenId ?: throw IllegalStateException("缺少字幕详情地址"),
                        preferredLang = effectiveLang
                    )
                    Triple(url, name, MOBILE_UA)
                }

                SubtitleProviderId.XUNLEI_CID,
                SubtitleProviderId.XUNLEI_ORACLE,
                SubtitleProviderId.SHOOTER_HASH,
                SubtitleProviderId.PODNAPISI,
                SubtitleProviderId.SUBDL -> {
                    val url = item.downloadUrl ?: throw IllegalStateException("该字幕缺少下载链接")
                    val ext = item.format.lowercase().ifBlank { "srt" }
                    val cleanName = if (item.title.endsWith(".$ext", ignoreCase = true)) {
                        item.title
                    } else {
                        "${item.title}.$ext"
                    }
                    Triple(url, cleanName, MOBILE_UA)
                }

                SubtitleProviderId.OPENSUBTITLES_FREE -> {
                    val url = item.downloadUrl ?: throw IllegalStateException("该字幕缺少下载链接")
                    val ext = item.format.lowercase().ifBlank { "srt" }
                    val cleanName = if (item.title.endsWith(".$ext", ignoreCase = true)) {
                        item.title
                    } else {
                        "${item.title}.$ext"
                    }
                    Triple(url, cleanName, OPENSUBTITLES_LEGACY_UA)
                }

                SubtitleProviderId.ASSRT -> {
                    val url = item.downloadUrl ?: resolveAssrtDownloadUrl(
                        subId = item.extraTokenId ?: throw IllegalStateException("缺少 ASSRT 字幕 ID"),
                        token = settings.assrtToken
                    )
                    Triple(url, "${item.title}.${item.format.lowercase()}", "ThunderStream/1.0")
                }

                SubtitleProviderId.OPENSUBTITLES -> {
                    val fileId = item.extraTokenId?.toIntOrNull()
                        ?: throw IllegalStateException("缺少 OpenSubtitles 文件 ID")
                    val url = resolveOpenSubtitlesDownloadUrl(fileId, settings.openSubtitlesApiKey)
                    Triple(url, "${item.title}.${item.format.lowercase()}", "ThunderStream v1.0")
                }
            }

            val req = Request.Builder()
                .url(directUrl)
                .header("User-Agent", userAgent)
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("下载字幕失败 (HTTP ${resp.code})")
                }
                val bytes = resp.body?.bytes() ?: throw IllegalStateException("字幕内容为空")
                val track = SubtitleParser.parseBytes(bytes, resolvedName)
                if (track.cues.isEmpty()) {
                    throw IllegalStateException("未能从字幕文件中解析出有效时间轴")
                }
                track
            }
        }
    }

    /**
     * Xunlei Oracle exact CID hash match (HTTPS).
     */
    private fun searchXunleiOracleByCid(cid: String): List<SubtitleSearchItem> {
        val url = "https://api-shoulei-ssl.xunlei.com/oracle/subtitle?cid=${URLEncoder.encode(cid, "UTF-8")}"
        return fetchXunleiOracle(url, provider = SubtitleProviderId.XUNLEI_CID, exactHash = true)
    }

    /**
     * Xunlei Oracle name/filename search (HTTPS).
     */
    private fun searchXunleiOracleByName(query: String): List<SubtitleSearchItem> {
        val encoded = URLEncoder.encode(query, StandardCharsets.UTF_8.name())
        val url = "https://api-shoulei-ssl.xunlei.com/oracle/subtitle?name=$encoded"
        return fetchXunleiOracle(url, provider = SubtitleProviderId.XUNLEI_ORACLE, exactHash = false)
    }

    private fun fetchXunleiOracle(
        url: String,
        provider: SubtitleProviderId,
        exactHash: Boolean
    ): List<SubtitleSearchItem> {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", MOBILE_UA)
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            val bodyStr = resp.body?.string().orEmpty()
            if (!bodyStr.trimStart().startsWith("{")) return emptyList()

            val root = json.parseToJsonElement(bodyStr).jsonObject
            val dataArray = root["data"]?.asJsonArrayOrNull() ?: return emptyList()

            return dataArray.mapIndexedNotNull { idx, elem ->
                val obj = elem.asJsonObjectOrNull() ?: return@mapIndexedNotNull null
                val subUrl = obj["url"]?.asStringOrNull()?.takeIf { it.startsWith("http") }
                    ?: return@mapIndexedNotNull null
                val ext = obj["ext"]?.asStringOrNull()?.uppercase()?.ifBlank { "SRT" } ?: "SRT"
                if (ext !in setOf("SRT", "ASS", "SSA", "VTT")) return@mapIndexedNotNull null

                val rawName = cleanPossiblyEncodedTitle(obj["name"]?.asStringOrNull().orEmpty())
                val simpleName = cleanPossiblyEncodedTitle(obj["simple_name"]?.asStringOrNull().orEmpty())
                val displayTitle = chooseBestDisplayTitle(rawName, simpleName)
                    .ifBlank { "迅雷字幕 #$idx" }
                val secondary = if (simpleName.isNotBlank() && simpleName != displayTitle) simpleName else {
                    if (rawName.isNotBlank() && rawName != displayTitle) rawName else null
                }

                val langs = obj["languages"]?.asJsonArrayOrNull()
                    ?.mapNotNull { it.asStringOrNull()?.trim() }
                    ?.filter { it.isNotBlank() }
                    .orEmpty()
                val langLabel = when {
                    langs.isNotEmpty() -> langs.joinToString("/")
                    else -> inferLanguageFromTitle(displayTitle + " " + (secondary ?: ""))
                }
                val durationMs = obj["duration"]?.asLongOrNull()?.coerceAtLeast(0L) ?: 0L
                val cidKey = obj["cid"]?.asStringOrNull() ?: obj["gcid"]?.asStringOrNull() ?: "$idx"
                val xunleiScore = ((obj["score"]?.asDoubleOrNull() ?: 0.0) * 100.0).toInt() +
                    ((obj["fingerprintf_score"]?.asDoubleOrNull() ?: 0.0) * 100.0).toInt()

                SubtitleSearchItem(
                    id = "${provider.name.lowercase()}_${cidKey}_${idx}",
                    provider = provider,
                    title = displayTitle,
                    language = langLabel,
                    format = ext,
                    downloadUrl = subUrl,
                    downloadCount = xunleiScore.coerceIn(0, 500),
                    isExactHashMatch = exactHash,
                    durationMs = durationMs,
                    secondaryLabel = secondary
                )
            }.take(40)
        }
    }

    /**
     * Classic Xunlei XMP SubXL exact CID endpoint (`sub.xmp.sandai.net:8000`).
     */
    private fun searchXunleiSubxlByCid(cid: String): List<SubtitleSearchItem> {
        val url = "http://sub.xmp.sandai.net:8000/subxl/${cid.uppercase()}.json"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", MOBILE_UA)
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val bodyStr = resp.body?.string().orEmpty()
            if (!bodyStr.trimStart().startsWith("{")) return emptyList()

            val root = json.parseToJsonElement(bodyStr).jsonObject
            val subList = root["sublist"]?.asJsonArrayOrNull() ?: return emptyList()

            return subList.mapIndexedNotNull { idx, elem ->
                val obj = elem.asJsonObjectOrNull() ?: return@mapIndexedNotNull null
                val rawUrl = obj["surl"]?.asStringOrNull()?.replace("\\/", "/")
                    ?.takeIf { it.startsWith("http") } ?: return@mapIndexedNotNull null
                val httpsUrl = rawUrl.replaceFirst("http://subtitle.v.geilijiasu.com/", "https://subtitle.v.geilijiasu.com/")
                val sname = cleanPossiblyEncodedTitle(obj["sname"]?.asStringOrNull().orEmpty())
                    .substringAfterLast('\\')
                    .substringAfterLast('/')
                    .ifBlank { "迅雷指纹字幕 #$idx" }
                val ext = httpsUrl.substringAfterLast('.', "srt").substringBefore('?').uppercase()
                if (ext !in setOf("SRT", "ASS", "SSA", "VTT")) return@mapIndexedNotNull null
                val rawLang = obj["language"]?.asStringOrNull().orEmpty()
                val langLabel = when {
                    rawLang.contains("简") -> "简体"
                    rawLang.contains("繁") -> "繁体"
                    rawLang.contains("英") -> "英文"
                    rawLang.contains("双") -> "双语"
                    else -> inferLanguageFromTitle(sname)
                }
                val votes = obj["svote"]?.asIntOrNull() ?: 0
                val scid = obj["scid"]?.asStringOrNull() ?: "$idx"

                SubtitleSearchItem(
                    id = "subxl_${scid}_$idx",
                    provider = SubtitleProviderId.XUNLEI_CID,
                    title = sname,
                    language = langLabel,
                    format = ext,
                    downloadUrl = httpsUrl,
                    downloadCount = votes.coerceIn(0, 500),
                    isExactHashMatch = true
                )
            }.take(20)
        }
    }

    /**
     * Shooter / SPlayer 4-block MD5 exact hash search (`shooter.cn/api/subapi.php`).
     */
    private fun searchShooterByHash(
        fileHash: String,
        fileName: String,
        langFilter: String
    ): List<SubtitleSearchItem> {
        val lang = if (langFilter == "en") "Eng" else "Chn"
        val form = FormBody.Builder()
            .add("filehash", fileHash)
            .add("pathinfo", fileName)
            .add("format", "json")
            .add("lang", lang)
            .build()

        val req = Request.Builder()
            .url("https://www.shooter.cn/api/subapi.php")
            .post(form)
            .header("User-Agent", "SPlayer Build 1543")
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val bodyStr = resp.body?.string()?.trim().orEmpty()
            if (!bodyStr.startsWith("[")) return emptyList()

            val arr = json.parseToJsonElement(bodyStr).jsonArray
            val results = mutableListOf<SubtitleSearchItem>()
            arr.forEachIndexed { groupIdx, elem ->
                val obj = elem.asJsonObjectOrNull() ?: return@forEachIndexed
                val desc = obj["Desc"]?.asStringOrNull()?.trim().orEmpty()
                val files = obj["Files"]?.asJsonArrayOrNull() ?: return@forEachIndexed
                files.forEachIndexed { fileIdx, fElem ->
                    val fObj = fElem.asJsonObjectOrNull() ?: return@forEachIndexed
                    val link = fObj["Link"]?.asStringOrNull()?.takeIf { it.startsWith("http") }
                        ?: return@forEachIndexed
                    val ext = fObj["Ext"]?.asStringOrNull()?.uppercase()?.ifBlank { "SRT" } ?: "SRT"
                    if (ext !in setOf("SRT", "ASS", "SSA", "VTT")) return@forEachIndexed
                    val baseTitle = fileName.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.')
                    val title = if (desc.isNotBlank()) "$baseTitle ($desc)" else "$baseTitle.$ext"

                    results.add(
                        SubtitleSearchItem(
                            id = "shooter_${groupIdx}_${fileIdx}_${link.hashCode()}",
                            provider = SubtitleProviderId.SHOOTER_HASH,
                            title = title,
                            language = if (lang == "Eng") "英文" else "中文",
                            format = ext,
                            downloadUrl = link,
                            downloadCount = 250,
                            isExactHashMatch = true
                        )
                    )
                }
            }
            return results.take(15)
        }
    }

    /**
     * OpenSubtitles legacy REST API — keyless exact 64-bit MovieHash search!
     * Works even during streaming once the head & tail 64KB pieces have downloaded.
     */
    private fun searchOpenSubtitlesFreeByHash(
        movieHash: String,
        fileSize: Long,
        langFilter: String
    ): List<SubtitleSearchItem> {
        val langCodes = when (langFilter) {
            "zh" -> listOf("chi", "zht")
            "en" -> listOf("eng")
            else -> listOf("chi", "eng")
        }
        val collected = mutableListOf<SubtitleSearchItem>()
        for (langCode in langCodes) {
            // Segments MUST be in alphabetical order for rest.opensubtitles.org
            val url = "https://rest.opensubtitles.org/search/moviebytesize-$fileSize/moviehash-$movieHash/sublanguageid-$langCode"
            collected.addAll(fetchOpenSubtitlesLegacy(url, exactHash = true))
        }
        return collected
    }

    /**
     * OpenSubtitles legacy REST API — keyless keyword (+ season/episode) search.
     */
    private fun searchOpenSubtitlesFreeByQuery(
        keyword: String,
        parsed: ParsedVideoQuery,
        langFilter: String
    ): List<SubtitleSearchItem> {
        val cleanQuery = if (parsed.season != null && parsed.episode != null) {
            parsed.cleanTitle
        } else {
            keyword
        }.trim()
        if (cleanQuery.isBlank()) return emptyList()

        val encodedQuery = URLEncoder.encode(cleanQuery, StandardCharsets.UTF_8.name())
            .replace("+", "%20")

        val langCodes = when (langFilter) {
            "zh" -> listOf("chi", "zht")
            "en" -> listOf("eng")
            else -> listOf("chi", "eng")
        }

        val collected = mutableListOf<SubtitleSearchItem>()
        for (langCode in langCodes) {
            // Path parameters MUST be sorted alphabetically: episode -> query -> season -> sublanguageid
            val segments = mutableListOf<String>()
            if (parsed.episode != null) segments.add("episode-${parsed.episode}")
            segments.add("query-$encodedQuery")
            if (parsed.season != null) segments.add("season-${parsed.season}")
            segments.add("sublanguageid-$langCode")
            val url = "https://rest.opensubtitles.org/search/${segments.joinToString("/")}"
            collected.addAll(fetchOpenSubtitlesLegacy(url, exactHash = false))
        }
        return collected.take(25)
    }

    private fun fetchOpenSubtitlesLegacy(url: String, exactHash: Boolean): List<SubtitleSearchItem> {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", OPENSUBTITLES_LEGACY_UA)
            .header("Accept", "application/json")
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val bodyStr = resp.body?.string()?.trim().orEmpty()
            if (!bodyStr.startsWith("[")) return emptyList()

            val arr = json.parseToJsonElement(bodyStr).jsonArray
            return arr.mapNotNull { elem ->
                val obj = elem.asJsonObjectOrNull() ?: return@mapNotNull null
                val subId = obj["IDSubtitleFile"]?.asStringOrNull() ?: return@mapNotNull null
                val dlLink = obj["SubDownloadLink"]?.asStringOrNull()?.takeIf { it.startsWith("http") }
                    ?: return@mapNotNull null
                val fileName = obj["SubFileName"]?.asStringOrNull()?.takeIf { it.isNotBlank() }
                    ?: obj["MovieReleaseName"]?.asStringOrNull()
                    ?: "OpenSubtitles #$subId"
                val format = obj["SubFormat"]?.asStringOrNull()?.uppercase()?.ifBlank { "SRT" } ?: "SRT"
                if (format !in setOf("SRT", "ASS", "SSA", "VTT")) return@mapNotNull null
                val rawLang = obj["LanguageName"]?.asStringOrNull().orEmpty()
                val langLabel = when {
                    rawLang.contains("simplified", ignoreCase = true) -> "简体中文"
                    rawLang.contains("traditional", ignoreCase = true) -> "繁体中文"
                    rawLang.contains("chinese", ignoreCase = true) -> "中文"
                    rawLang.contains("english", ignoreCase = true) -> "英文"
                    else -> rawLang.ifBlank { "未知" }
                }
                val downloads = obj["SubDownloadsCnt"]?.asStringOrNull()?.toIntOrNull()
                    ?: obj["SubDownloadsCnt"]?.asIntOrNull() ?: 0
                val matchedBy = obj["MatchedBy"]?.asStringOrNull().orEmpty()
                val movieName = obj["MovieName"]?.asStringOrNull()?.takeIf { it.isNotBlank() }

                SubtitleSearchItem(
                    id = "osfree_${subId}_${if (exactHash) "h" else "q"}",
                    provider = SubtitleProviderId.OPENSUBTITLES_FREE,
                    title = fileName,
                    language = langLabel,
                    format = format,
                    downloadUrl = dlLink,
                    downloadCount = downloads,
                    isExactHashMatch = exactHash || matchedBy.equals("moviehash", ignoreCase = true),
                    secondaryLabel = movieName
                )
            }.take(18)
        }
    }

    /**
     * SubtitleCat open subtitle search (keyless, fast, globally accessible with Chinese & English SRTs).
     */
    private fun searchSubtitleCat(keyword: String, langFilter: String): List<SubtitleSearchItem> {
        val encoded = URLEncoder.encode(keyword, StandardCharsets.UTF_8.name())
        val url = "https://www.subtitlecat.com/index.php?search=$encoded"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", MOBILE_UA)
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            val html = resp.body?.string().orEmpty()
            val regex = Regex("""href="(subs/[^"]+\.html)"[^>]*>([^<]+)<""")
            val seen = HashSet<String>()
            val results = mutableListOf<SubtitleSearchItem>()
            val langLabel = when (langFilter) {
                "zh" -> "中文/多语"
                "en" -> "英文/多语"
                else -> "多语言"
            }

            for (match in regex.findAll(html)) {
                val relPath = match.groupValues[1].trim()
                val title = match.groupValues[2]
                    .replace("&amp;", "&")
                    .replace("&quot;", "\"")
                    .replace("&#39;", "'")
                    .trim()
                if (relPath.isBlank() || title.isBlank() || !seen.add(relPath)) continue
                results.add(
                    SubtitleSearchItem(
                        id = "subcat_${relPath.hashCode()}",
                        provider = SubtitleProviderId.SUBTITLECAT,
                        title = title,
                        language = langLabel,
                        format = "SRT",
                        downloadUrl = null,
                        extraTokenId = "https://www.subtitlecat.com/$relPath",
                        downloadCount = (120 - results.size * 3).coerceAtLeast(10)
                    )
                )
                if (results.size >= 15) break
            }
            return results
        }
    }

    private fun resolveSubtitleCatDownloadUrl(detailUrl: String, preferredLang: String): Pair<String, String> {
        val req = Request.Builder()
            .url(detailUrl)
            .header("User-Agent", MOBILE_UA)
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("获取字幕详情失败 (HTTP ${resp.code})")
            val html = resp.body?.string().orEmpty()
            val srtLinks = Regex("""href="([^"]+\.srt)"""")
                .findAll(html)
                .map { it.groupValues[1].trim() }
                .distinct()
                .toList()

            if (srtLinks.isEmpty()) {
                throw IllegalStateException("该条目暂无可直接下载的 .srt 字幕")
            }

            val chosen = when (preferredLang) {
                "zh" -> srtLinks.firstOrNull { it.contains("-zh-CN.srt", ignoreCase = true) }
                    ?: srtLinks.firstOrNull { it.contains("-zh-TW.srt", ignoreCase = true) }
                    ?: srtLinks.firstOrNull { it.contains("-zh", ignoreCase = true) }
                    ?: srtLinks.firstOrNull { it.contains("-en.srt", ignoreCase = true) }
                    ?: srtLinks.firstOrNull { it.contains("-eng", ignoreCase = true) }
                    ?: srtLinks.first()

                "en" -> srtLinks.firstOrNull { it.contains("-en.srt", ignoreCase = true) }
                    ?: srtLinks.firstOrNull { it.contains("-eng", ignoreCase = true) }
                    ?: srtLinks.first()

                else -> srtLinks.firstOrNull { it.contains("-zh-CN.srt", ignoreCase = true) }
                    ?: srtLinks.firstOrNull { it.contains("-zh-TW.srt", ignoreCase = true) }
                    ?: srtLinks.firstOrNull { it.contains("-en.srt", ignoreCase = true) }
                    ?: srtLinks.first()
            }

            val fileName = chosen.substringAfterLast('/').ifBlank { "subtitle.srt" }
            val encodedPath = chosen
                .replace(" ", "%20")
                .replace("[", "%5B")
                .replace("]", "%5D")
            val fullUrl = if (encodedPath.startsWith("http")) encodedPath else "https://www.subtitlecat.com$encodedPath"
            return fullUrl to fileName
        }
    }

    /**
     * Podnapisi open subtitle search using its keyless JSON mode (`Accept: application/json`).
     */
    private fun searchPodnapisi(keyword: String, langFilter: String): List<SubtitleSearchItem> {
        val encoded = URLEncoder.encode(keyword, StandardCharsets.UTF_8.name())
        val langParam = when (langFilter) {
            "zh" -> "&language=zh"
            "en" -> "&language=en"
            else -> ""
        }
        val url = "https://www.podnapisi.net/subtitles/search/?keywords=$encoded$langParam"
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "ThunderStream/1.0 (Android)")
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            val bodyStr = resp.body?.string().orEmpty()
            if (!bodyStr.trimStart().startsWith("{")) {
                throw IllegalStateException("返回非 JSON 响应")
            }
            val root = json.parseToJsonElement(bodyStr).jsonObject
            val dataArray = root["data"]?.asJsonArrayOrNull() ?: return emptyList()

            return dataArray.mapNotNull { elem ->
                val obj = elem.asJsonObjectOrNull() ?: return@mapNotNull null
                val id = obj["id"]?.asStringOrNull() ?: return@mapNotNull null
                val downloadPath = obj["download"]?.asStringOrNull() ?: "/subtitles/$id/download"
                val fullDownloadUrl = if (downloadPath.startsWith("http")) {
                    downloadPath
                } else {
                    "https://www.podnapisi.net$downloadPath"
                }
                val releases = obj["releases"]?.asJsonArrayOrNull()
                    ?.mapNotNull { it.asStringOrNull() }
                    ?.firstOrNull()
                val movieTitle = obj["movie"]?.asJsonObjectOrNull()?.get("title")?.asStringOrNull()
                val title = releases?.takeIf { it.isNotBlank() } ?: movieTitle ?: "Podnapisi #$id"
                val lang = obj["language"]?.asStringOrNull() ?: "unknown"
                val downloads = obj["stats"]?.asJsonObjectOrNull()?.get("downloads")?.asIntOrNull() ?: 0

                SubtitleSearchItem(
                    id = "podnapisi_$id",
                    provider = SubtitleProviderId.PODNAPISI,
                    title = title,
                    language = lang,
                    format = "SRT",
                    downloadUrl = fullDownloadUrl,
                    downloadCount = downloads
                )
            }.take(20)
        }
    }

    /**
     * ASSRT (伪射手) Chinese subtitle API v1.
     */
    private fun searchAssrt(keyword: String, token: String): List<SubtitleSearchItem> {
        val encoded = URLEncoder.encode(keyword, StandardCharsets.UTF_8.name())
        val url = "https://api.assrt.net/v1/sub/search?token=${URLEncoder.encode(token, "UTF-8")}&q=$encoded&cnt=15"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "ThunderStream/1.0")
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            val root = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            val subs = root["sub"]?.asJsonObjectOrNull()?.get("subs")?.asJsonArrayOrNull()
                ?: return emptyList()

            return subs.mapNotNull { elem ->
                val obj = elem.asJsonObjectOrNull() ?: return@mapNotNull null
                val subId = obj["id"]?.asStringOrNull() ?: return@mapNotNull null
                val nativeName = obj["native_name"]?.asStringOrNull()
                val videoName = obj["videoname"]?.asStringOrNull()
                val title = listOfNotNull(nativeName, videoName)
                    .filter { it.isNotBlank() }
                    .joinToString(" · ")
                    .ifBlank { "ASSRT #$subId" }
                val langDesc = obj["lang"]?.asJsonObjectOrNull()?.get("desc")?.asStringOrNull() ?: "中文字幕"
                val subtype = obj["subtype"]?.asStringOrNull()?.uppercase() ?: "ASS/SRT"

                SubtitleSearchItem(
                    id = "assrt_$subId",
                    provider = SubtitleProviderId.ASSRT,
                    title = title,
                    language = langDesc,
                    format = subtype,
                    downloadUrl = null,
                    extraTokenId = subId
                )
            }
        }
    }

    private fun resolveAssrtDownloadUrl(subId: String, token: String): String {
        val url = "https://api.assrt.net/v1/sub/detail?token=${URLEncoder.encode(token, "UTF-8")}&id=$subId"
        val req = Request.Builder().url(url).build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("获取 ASSRT 详情失败 (HTTP ${resp.code})")
            val root = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            val firstSub = root["sub"]?.asJsonObjectOrNull()
                ?.get("subs")?.asJsonArrayOrNull()
                ?.firstOrNull()?.asJsonObjectOrNull()
                ?: throw IllegalStateException("ASSRT 返回空详情")

            val fileUrl = firstSub["filelist"]?.asJsonArrayOrNull()
                ?.firstOrNull()?.asJsonObjectOrNull()
                ?.get("url")?.asStringOrNull()
            return fileUrl ?: firstSub["url"]?.asStringOrNull()
                ?: throw IllegalStateException("未找到 ASSRT 字幕下载地址")
        }
    }

    /**
     * SubDL REST API v1.
     */
    private fun searchSubDl(keyword: String, langFilter: String, apiKey: String): List<SubtitleSearchItem> {
        val encoded = URLEncoder.encode(keyword, StandardCharsets.UTF_8.name())
        val langParam = when (langFilter) {
            "zh" -> "&languages=ZH,ZH_BG"
            "en" -> "&languages=EN"
            else -> ""
        }
        val url = "https://api.subdl.com/api/v1/subtitles?api_key=${URLEncoder.encode(apiKey, "UTF-8")}&film_name=$encoded$langParam&subs_per_page=20"
        val req = Request.Builder().url(url).build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            val root = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            val subs = root["subtitles"]?.asJsonArrayOrNull() ?: return emptyList()

            return subs.mapIndexedNotNull { idx, elem ->
                val obj = elem.asJsonObjectOrNull() ?: return@mapIndexedNotNull null
                val rawUrl = obj["url"]?.asStringOrNull() ?: return@mapIndexedNotNull null
                val dlUrl = if (rawUrl.startsWith("http")) rawUrl else "https://dl.subdl.com$rawUrl"
                val release = obj["release_name"]?.asStringOrNull()
                    ?: obj["name"]?.asStringOrNull()
                    ?: "SubDL #$idx"
                val lang = obj["lang"]?.asStringOrNull() ?: obj["language"]?.asStringOrNull() ?: "unknown"

                SubtitleSearchItem(
                    id = "subdl_${idx}_${release.hashCode()}",
                    provider = SubtitleProviderId.SUBDL,
                    title = release,
                    language = lang,
                    format = "SRT",
                    downloadUrl = dlUrl
                )
            }
        }
    }

    /**
     * OpenSubtitles REST API v1.
     */
    private fun searchOpenSubtitles(keyword: String, langFilter: String, apiKey: String): List<SubtitleSearchItem> {
        val encoded = URLEncoder.encode(keyword, StandardCharsets.UTF_8.name())
        val langParam = when (langFilter) {
            "zh" -> "&languages=zh-cn,zh-tw"
            "en" -> "&languages=en"
            else -> ""
        }
        val url = "https://api.opensubtitles.com/api/v1/subtitles?query=$encoded$langParam"
        val req = Request.Builder()
            .url(url)
            .header("Api-Key", apiKey)
            .header("User-Agent", "ThunderStream v1.0")
            .header("Accept", "application/json")
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            val root = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            val data = root["data"]?.asJsonArrayOrNull() ?: return emptyList()

            return data.mapNotNull { elem ->
                val obj = elem.asJsonObjectOrNull() ?: return@mapNotNull null
                val attrs = obj["attributes"]?.asJsonObjectOrNull() ?: return@mapNotNull null
                val firstFile = attrs["files"]?.asJsonArrayOrNull()?.firstOrNull()?.asJsonObjectOrNull()
                    ?: return@mapNotNull null
                val fileId = firstFile["file_id"]?.asStringOrNull() ?: return@mapNotNull null
                val release = attrs["release"]?.asStringOrNull()
                    ?: firstFile["file_name"]?.asStringOrNull()
                    ?: "OpenSubtitles #$fileId"
                val lang = attrs["language"]?.asStringOrNull() ?: "unknown"
                val downloads = attrs["download_count"]?.asIntOrNull() ?: 0

                SubtitleSearchItem(
                    id = "os_$fileId",
                    provider = SubtitleProviderId.OPENSUBTITLES,
                    title = release,
                    language = lang,
                    format = "SRT",
                    downloadUrl = null,
                    extraTokenId = fileId,
                    downloadCount = downloads
                )
            }.take(20)
        }
    }

    private fun resolveOpenSubtitlesDownloadUrl(fileId: Int, apiKey: String): String {
        val payload = """{"file_id":$fileId}""".toRequestBody("application/json".toMediaType())
        val req = Request.Builder()
            .url("https://api.opensubtitles.com/api/v1/download")
            .post(payload)
            .header("Api-Key", apiKey)
            .header("User-Agent", "ThunderStream v1.0")
            .header("Accept", "application/json")
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("OpenSubtitles 换取下载链接失败 (HTTP ${resp.code})")
            val root = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            return root["link"]?.asStringOrNull()
                ?: throw IllegalStateException("OpenSubtitles 未返回下载地址")
        }
    }

    /**
     * Deduplicates, scores by exact fingerprint + catalog code + title/episode/duration/language relevance,
     * and filters out completely irrelevant false positives.
     */
    internal fun rankAndFilterResults(
        items: List<SubtitleSearchItem>,
        context: SubtitleSearchContext,
        parsedQuery: ParsedVideoQuery,
        languageFilter: String
    ): List<SubtitleSearchItem> {
        if (items.isEmpty()) return emptyList()

        // 1) Deduplicate by downloadUrl or extraTokenId (preferring exact hash match)
        val dedupedMap = LinkedHashMap<String, SubtitleSearchItem>()
        for (item in items) {
            val key = (item.downloadUrl ?: item.extraTokenId ?: item.id).lowercase()
            val existing = dedupedMap[key]
            if (existing == null || (item.isExactHashMatch && !existing.isExactHashMatch)) {
                dedupedMap[key] = item
            }
        }

        val queryTokens = tokenizeForMatch(parsedQuery.cleanTitle)
        val rawTokens = context.rawFileName?.let { tokenizeForMatch(it.substringBeforeLast('.')) }.orEmpty()
        val targetCatalogCompact = parsedQuery.catalogCode?.replace(Regex("""[-_\s]"""), "")?.uppercase()
        val targetFc2Digits = if (targetCatalogCompact?.startsWith("FC2PPV") == true) {
            targetCatalogCompact.removePrefix("FC2PPV")
        } else {
            null
        }

        // 2) Score and annotate every candidate
        val scored = dedupedMap.values.map { item ->
            val combinedText = "${item.title} ${item.secondaryLabel.orEmpty()}"
            val combinedUpperCompact = combinedText.replace(Regex("""[-_.\s]"""), "").uppercase()
            val candidateTokens = tokenizeForMatch(combinedText)

            var score = item.downloadCount.coerceIn(0, 400)
            var tag: String? = null
            var isRelevant = item.isExactHashMatch

            // (a) Exact file fingerprint match -> unbeatable top priority
            if (item.isExactHashMatch) {
                score += 5000
                tag = "指纹精准匹配"
            }

            // (b) Catalog code matching (e.g. IPX-811 / SSIS-001 / FC2-PPV-1234567)
            if (targetCatalogCompact != null) {
                val codeMatched = combinedUpperCompact.contains(targetCatalogCompact) ||
                    (targetFc2Digits != null && combinedText.contains(targetFc2Digits))
                if (codeMatched) {
                    score += 2800
                    isRelevant = true
                    if (tag == null) tag = "编号精确匹配"
                } else if (!item.isExactHashMatch) {
                    score -= 2400
                }
            } else {
                // (c) Normal Movie / TV / Anime token overlap
                val overlap = computeOverlapRatio(queryTokens, candidateTokens)
                val rawOverlap = if (rawTokens.isNotEmpty()) computeOverlapRatio(rawTokens, candidateTokens) else 0.0
                val bestOverlap = maxOf(overlap, rawOverlap)

                if (bestOverlap >= 0.85) {
                    score += 1300
                    isRelevant = true
                    if (tag == null && rawOverlap >= 0.75) tag = "片源高匹配"
                } else if (bestOverlap >= 0.5) {
                    score += (bestOverlap * 1100).toInt()
                    isRelevant = true
                } else if (bestOverlap > 0.0) {
                    score += (bestOverlap * 650).toInt()
                    isRelevant = true
                } else if (item.provider == SubtitleProviderId.XUNLEI_ORACLE &&
                    isLikelyCrossLanguageMatch(parsedQuery.cleanTitle, combinedText)
                ) {
                    // Xunlei maps English movie titles to Chinese subtitle names internally
                    score += 420
                    isRelevant = true
                } else if (!item.isExactHashMatch) {
                    score -= 1200
                }

                // (d) Year matching
                val targetYear = parsedQuery.year
                if (targetYear != null) {
                    val yearsInTitle = YEAR_MATCH_REGEX.findAll(combinedText).mapNotNull { it.groupValues[1].toIntOrNull() }.toSet()
                    if (targetYear in yearsInTitle) {
                        score += 320
                    } else if (yearsInTitle.isNotEmpty() && yearsInTitle.none { abs(it - targetYear) <= 1 }) {
                        score -= 450
                    }
                }

                // (e) Season / Episode matching
                if (parsedQuery.season != null || parsedQuery.episode != null) {
                    val candParsed = VideoTitleParser.parse(combinedText)
                    val sameSeason = parsedQuery.season == null || candParsed.season == null || candParsed.season == parsedQuery.season
                    val sameEp = parsedQuery.episode == null || candParsed.episode == parsedQuery.episode
                    when {
                        parsedQuery.episode != null && candParsed.episode == parsedQuery.episode && sameSeason -> {
                            score += 1100
                            isRelevant = true
                            if (tag == null) tag = "分集精准匹配"
                        }
                        parsedQuery.episode != null && candParsed.episode != null && candParsed.episode != parsedQuery.episode -> {
                            score -= 1500
                        }
                        parsedQuery.season != null && candParsed.season != null && candParsed.season != parsedQuery.season -> {
                            score -= 1200
                        }
                    }
                }
            }

            // (f) Video duration matching (huge accuracy boost from Xunlei Oracle!)
            if (context.videoDurationMs > 60_000L && item.durationMs > 60_000L) {
                val diffMs = abs(item.durationMs - context.videoDurationMs)
                val ratio = diffMs.toDouble() / context.videoDurationMs.toDouble()
                when {
                    ratio <= 0.02 || diffMs <= 15_000L -> {
                        score += 700
                        isRelevant = true
                        if (tag == null) tag = "时长吻合"
                    }
                    ratio <= 0.05 -> score += 280
                    ratio > 0.30 && !item.isExactHashMatch -> score -= 650
                }
            }

            // (g) Language preference
            score += languageScore(item.language, item.title, languageFilter)

            // (h) Provider bonus for Chinese-rich sources
            if (languageFilter == "zh") {
                when (item.provider) {
                    SubtitleProviderId.XUNLEI_CID, SubtitleProviderId.SHOOTER_HASH -> score += 350
                    SubtitleProviderId.XUNLEI_ORACLE, SubtitleProviderId.ASSRT -> score += 260
                    SubtitleProviderId.OPENSUBTITLES_FREE -> score += 160
                    else -> Unit
                }
            }

            ScoredCandidate(
                item = item.copy(matchTag = tag),
                score = score,
                isRelevant = isRelevant
            )
        }

        val relevantOnly = scored.filter { it.isRelevant && it.score > -500 }
        val finalPool = when {
            relevantOnly.isNotEmpty() -> relevantOnly
            // If searching by a specific catalog code and nothing matched, don't show totally wrong subtitles
            targetCatalogCompact != null -> emptyList()
            else -> scored.filter { it.score > -800 }
        }

        return finalPool
            .sortedByDescending { it.score }
            .map { it.item }
            .take(50)
    }

    private data class ScoredCandidate(
        val item: SubtitleSearchItem,
        val score: Int,
        val isRelevant: Boolean
    )

    private fun shouldUseVideoContext(
        trimmedKeyword: String,
        parsedKeyword: ParsedVideoQuery,
        rawFileName: String?,
        parsedRaw: ParsedVideoQuery?
    ): Boolean {
        if (rawFileName.isNullOrBlank() || parsedRaw == null) return false
        if (trimmedKeyword.isBlank()) return true
        if (trimmedKeyword.equals(parsedRaw.buildSearchKeyword(), ignoreCase = true)) return true
        if (trimmedKeyword.equals(rawFileName, ignoreCase = true)) return true
        if (parsedKeyword.catalogCode != null && parsedRaw.catalogCode != null) {
            return parsedKeyword.catalogCode.equals(parsedRaw.catalogCode, ignoreCase = true)
        }
        val kwTokens = tokenizeForMatch(parsedKeyword.cleanTitle)
        val rawTokens = tokenizeForMatch(parsedRaw.cleanTitle)
        return computeOverlapRatio(kwTokens, rawTokens) >= 0.4
    }

    private fun languageScore(language: String, title: String, langFilter: String): Int {
        val text = "$language $title".lowercase()
        val isSimplified = text.contains("简体") || text.contains("chs") || text.contains("zh-cn") ||
            text.contains("simplified") || text.contains("双语") || text.contains("简英")
        val isTraditional = text.contains("繁体") || text.contains("正體") || text.contains("cht") ||
            text.contains("zh-tw") || text.contains("traditional")
        val isChinese = isSimplified || isTraditional || text.contains("中文") || text.contains("zh") || text.contains("chi")
        val isEnglish = text.contains("英") || text.contains("eng") || text.contains("english")

        return when (langFilter) {
            "zh" -> when {
                isSimplified -> 900
                isTraditional -> 780
                isChinese -> 720
                isEnglish -> 120
                else -> -250
            }
            "en" -> when {
                isEnglish -> 900
                isChinese -> 150
                else -> -200
            }
            else -> when {
                isSimplified -> 400
                isChinese -> 320
                isEnglish -> 250
                else -> 0
            }
        }
    }

    private fun tokenizeForMatch(text: String): Set<String> {
        val tokens = HashSet<String>()
        val lower = text.lowercase()
        // Latin / digit words (len >= 2)
        for (m in Regex("""[a-z0-9]{2,}""").findAll(lower)) {
            val w = m.value
            if (w !in STOP_WORDS) tokens.add(w)
        }
        // CJK character runs + bigrams
        for (m in Regex("""[\u4e00-\u9fff\u3040-\u30ff]+""").findAll(lower)) {
            val run = m.value
            if (run.length <= 2) {
                tokens.add(run)
            } else {
                for (i in 0 until run.length - 1) {
                    tokens.add(run.substring(i, i + 2))
                }
            }
        }
        return tokens
    }

    private fun computeOverlapRatio(queryTokens: Set<String>, candidateTokens: Set<String>): Double {
        if (queryTokens.isEmpty() || candidateTokens.isEmpty()) return 0.0
        var matched = 0
        for (q in queryTokens) {
            if (q in candidateTokens || candidateTokens.any { it.contains(q) && q.length >= 3 }) {
                matched++
            }
        }
        return matched.toDouble() / queryTokens.size.toDouble()
    }

    private fun isLikelyCrossLanguageMatch(query: String, candidate: String): Boolean {
        val queryHasCjk = CJK_REGEX.containsMatchIn(query)
        val candHasCjk = CJK_REGEX.containsMatchIn(candidate)
        return queryHasCjk != candHasCjk
    }

    private fun cleanPossiblyEncodedTitle(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return if (trimmed.contains('%')) {
            runCatching { URLDecoder.decode(trimmed, StandardCharsets.UTF_8.name()) }
                .getOrDefault(trimmed)
        } else {
            trimmed
        }
    }

    private fun chooseBestDisplayTitle(rawName: String, simpleName: String): String {
        val rawHasGarbage = rawName.isBlank() ||
            rawName.contains('\uFFFD') ||
            MOJIBAKE_REGEX.containsMatchIn(rawName) ||
            rawName.matches(Regex("""^[A-Fa-f0-9]{24,}\.[a-zA-Z0-9]+$"""))
        return when {
            rawHasGarbage && simpleName.isNotBlank() -> simpleName
            rawName.isNotBlank() -> rawName
            else -> simpleName
        }
    }

    private fun inferLanguageFromTitle(title: String): String {
        val lower = title.lowercase()
        return when {
            lower.contains("双语") || lower.contains("简英") || lower.contains("chs&eng") -> "中英双语"
            lower.contains("简体") || lower.contains("chs") || lower.contains(".sc.") -> "简体"
            lower.contains("繁体") || lower.contains("正體") || lower.contains("cht") || lower.contains(".tc.") -> "繁体"
            lower.contains("zh") || lower.contains("中") -> "中文"
            lower.contains("eng") || lower.contains(".en.") -> "英文"
            else -> "多语言"
        }
    }

    private fun JsonElement.asJsonObjectOrNull(): JsonObject? = this as? JsonObject
    private fun JsonElement.asJsonArrayOrNull(): JsonArray? = this as? JsonArray
    private fun JsonElement.asStringOrNull(): String? = (this as? JsonPrimitive)?.contentOrNull
    private fun JsonElement.asIntOrNull(): Int? = (this as? JsonPrimitive)?.intOrNull
    private fun JsonElement.asLongOrNull(): Long? = (this as? JsonPrimitive)?.longOrNull
    private fun JsonElement.asDoubleOrNull(): Double? = (this as? JsonPrimitive)?.doubleOrNull

    companion object {
        private const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        private const val OPENSUBTITLES_LEGACY_UA = "TemporaryUserAgent"
        private val YEAR_MATCH_REGEX = Regex("""\b(19[5-9]\d|20[0-3]\d)\b""")
        private val CJK_REGEX = Regex("""[\u4e00-\u9fff\u3040-\u30ff]""")
        private val MOJIBAKE_REGEX = Regex("""[ÃÂÄÅÆÇÈÉÊËÌÍÎÏÐÑÒÓÔÕÖØÙÚÛÜÝÞß]{2,}""")
        private val STOP_WORDS = setOf(
            "the", "of", "and", "in", "on", "at", "to", "for", "by", "with", "from",
            "1080p", "720p", "2160p", "4k", "bluray", "webrip", "web", "dl", "x264", "x265",
            "h264", "h265", "hevc", "aac", "mp4", "mkv", "avi", "srt", "ass", "ssa", "vtt",
            "chs", "cht", "eng", "sub", "subs", "hd"
        )
    }
}
