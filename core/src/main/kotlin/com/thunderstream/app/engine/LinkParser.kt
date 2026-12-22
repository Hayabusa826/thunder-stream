package com.thunderstream.app.engine

import com.thunderstream.app.data.LinkType
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Base64

data class Ed2kPeerEndpoint(
    val host: String,
    val port: Int
)

data class Ed2kLinkInfo(
    val fileName: String,
    val fileSize: Long,
    val md4HashHex: String,
    val aichRootHash: String? = null,
    val partHashes: List<String> = emptyList(),
    val webSources: List<String> = emptyList(),
    val peerSources: List<Ed2kPeerEndpoint> = emptyList()
)

data class ParsedLink(
    val originalUri: String,
    val resolvedUri: String,
    val type: LinkType,
    val suggestedTitle: String,
    val infoHash: String? = null,
    val fileSizeBytes: Long = 0L,
    val ed2kInfo: Ed2kLinkInfo? = null,
    val warningMessage: String? = null
)

/**
 * Parses mainstream download links:
 * - magnet:?xt=urn:btih:...
 * - local / remote .torrent paths
 * - http:// and https:// direct download links
 * - ed2k://|file|<name>|<size>|<md4hash>|...|/ (eDonkey2000 / eMule links, including web & peer sources)
 * - thunder:// (Base64 AA...ZZ), flashget:// ([FLASHGET]...), qqdl:// (Base64)
 */
object LinkParser {

    private val BTIH_REGEX = Regex("xt=urn:btih:([a-zA-Z0-9]{32,40})", RegexOption.IGNORE_CASE)
    private val MAGNET_DN_REGEX = Regex("[?&]dn=([^&]+)", RegexOption.IGNORE_CASE)
    private val ED2K_FILE_REGEX = Regex(
        """^ed2k://\|file\|([^|]+)\|(\d+)\|([a-fA-F0-9]{32})\|(.*)$""",
        RegexOption.IGNORE_CASE
    )
    private val MD4_HEX_REGEX = Regex("^[a-fA-F0-9]{32}$")

    fun isRecognizedLink(raw: String?): Boolean {
        val text = raw?.trim().orEmpty()
        if (text.isBlank()) return false
        val lower = text.lowercase()
        return lower.startsWith("magnet:?") ||
            lower.startsWith("http://") ||
            lower.startsWith("https://") ||
            lower.startsWith("thunder://") ||
            lower.startsWith("flashget://") ||
            lower.startsWith("qqdl://") ||
            lower.startsWith("ed2k://")
    }

    fun parse(rawInput: String): ParsedLink {
        val trimmed = rawInput.trim()
        if (trimmed.isBlank()) {
            return ParsedLink(
                originalUri = trimmed,
                resolvedUri = trimmed,
                type = LinkType.UNSUPPORTED,
                suggestedTitle = "空链接",
                warningMessage = "请输入有效的下载链接"
            )
        }

        // Unwrap Chinese proprietary base64 schemes recursively (e.g. thunder:// -> magnet:, ed2k://, or http://)
        val unwrapped = unwrapProprietaryScheme(trimmed)
        val lower = unwrapped.lowercase()

        return when {
            lower.startsWith("magnet:?") -> parseMagnet(trimmed, unwrapped)
            lower.startsWith("ed2k://") -> parseEd2k(trimmed, unwrapped)
            (lower.startsWith("http://") || lower.startsWith("https://")) && isRemoteTorrentUrl(unwrapped) -> {
                val httpParsed = parseHttp(trimmed, unwrapped)
                httpParsed.copy(type = LinkType.TORRENT_FILE)
            }
            lower.startsWith("http://") || lower.startsWith("https://") -> parseHttp(trimmed, unwrapped)
            lower.endsWith(".torrent") || lower.startsWith("content://") || lower.startsWith("file://") -> ParsedLink(
                originalUri = trimmed,
                resolvedUri = unwrapped,
                type = LinkType.TORRENT_FILE,
                suggestedTitle = safeUrlDecode(unwrapped.substringAfterLast('/')).ifBlank { "BT 种子任务" }
            )
            else -> ParsedLink(
                originalUri = trimmed,
                resolvedUri = unwrapped,
                type = LinkType.UNSUPPORTED,
                suggestedTitle = "未知链接",
                warningMessage = "不支持的协议格式，请输入 magnet:、ed2k:、http(s):、thunder:、flashget:、qqdl: 或选择 .torrent 文件"
            )
        }
    }

    fun parseEd2kInfo(uri: String): Ed2kLinkInfo? {
        val normalized = uri.trim()
            .replace("%7C", "|", ignoreCase = true)
        val match = ED2K_FILE_REGEX.find(normalized) ?: return null
        val rawName = match.groupValues[1]
        val fileSize = match.groupValues[2].toLongOrNull() ?: return null
        if (fileSize <= 0L) return null
        val md4Hash = match.groupValues[3].lowercase()
        val tail = match.groupValues[4]

        val fileName = safeUrlDecode(rawName).trim().ifBlank { "ed2k_${md4Hash.take(10)}.bin" }
        var aichHash: String? = null
        val partHashes = mutableListOf<String>()
        val webSources = mutableListOf<String>()
        val peerSources = mutableListOf<Ed2kPeerEndpoint>()

        val extraParts = tail.split('|').map { it.trim() }.filter { it.isNotEmpty() && it != "/" }
        for (part in extraParts) {
            when {
                part.startsWith("h=", ignoreCase = true) -> {
                    aichHash = part.substring(2).trim().takeIf { it.isNotBlank() }
                }
                part.startsWith("p=", ignoreCase = true) -> {
                    part.substring(2).split(':').forEach { h ->
                        val clean = h.trim()
                        if (MD4_HEX_REGEX.matches(clean)) {
                            partHashes.add(clean.lowercase())
                        }
                    }
                }
                part.startsWith("s=", ignoreCase = true) -> {
                    val url = part.substring(2).trim()
                    if (url.startsWith("http://", ignoreCase = true) ||
                        url.startsWith("https://", ignoreCase = true)
                    ) {
                        webSources.add(url)
                    }
                }
                part.startsWith("sources,", ignoreCase = true) -> {
                    part.substring("sources,".length).split(',').forEach { entry ->
                        val cleaned = entry.trim().trimEnd('/')
                        val colon = cleaned.lastIndexOf(':')
                        if (colon > 0) {
                            val host = cleaned.substring(0, colon).trim()
                            val port = cleaned.substring(colon + 1).trim().toIntOrNull()
                            if (host.isNotBlank() && port != null && port in 1..65535) {
                                peerSources.add(Ed2kPeerEndpoint(host, port))
                            }
                        }
                    }
                }
            }
        }

        return Ed2kLinkInfo(
            fileName = fileName,
            fileSize = fileSize,
            md4HashHex = md4Hash,
            aichRootHash = aichHash,
            partHashes = partHashes,
            webSources = webSources.distinct(),
            peerSources = peerSources.distinct()
        )
    }

    fun isRemoteTorrentUrl(url: String): Boolean {
        val clean = url.substringBefore('?').substringBefore('#').lowercase()
        return clean.endsWith(".torrent")
    }

    /**
     * Extracts the first supported download link from arbitrary shared text (e.g. Chrome Share).
     */
    fun extractFirstLink(sharedText: String?): String? {
        if (sharedText.isNullOrBlank()) return null
        val regex = Regex("""(?i)(magnet:\?[^\s]+|ed2k://[^\s]+|(?:https?|thunder|flashget|qqdl)://[^\s]+)""")
        return regex.find(sharedText)?.value?.trim() ?: sharedText.trim().takeIf { isRecognizedLink(it) }
    }

    private fun parseEd2k(original: String, ed2kUri: String): ParsedLink {
        val info = parseEd2kInfo(ed2kUri)
        if (info == null) {
            return ParsedLink(
                originalUri = original,
                resolvedUri = ed2kUri,
                type = LinkType.UNSUPPORTED,
                suggestedTitle = "无效 eD2k 链接",
                warningMessage = "eD2k 链接格式不完整（仅支持 ed2k://|file|文件名|大小|MD4哈希|.../ 格式）"
            )
        }
        return ParsedLink(
            originalUri = original,
            resolvedUri = ed2kUri,
            type = LinkType.ED2K,
            suggestedTitle = info.fileName,
            infoHash = info.md4HashHex,
            fileSizeBytes = info.fileSize,
            ed2kInfo = info
        )
    }

    private fun unwrapProprietaryScheme(uri: String): String {
        val lower = uri.lowercase()
        return when {
            lower.startsWith("thunder://") -> {
                val payload = uri.substring("thunder://".length).trim()
                val decoded = decodeBase64Flexible(payload) ?: return uri
                val stripped = decoded.removePrefix("AA").removeSuffix("ZZ")
                if (stripped != uri) unwrapProprietaryScheme(stripped) else stripped
            }
            lower.startsWith("flashget://") -> {
                val payload = uri.substring("flashget://".length).substringBefore('&').trim()
                val decoded = decodeBase64Flexible(payload) ?: return uri
                val stripped = decoded.removePrefix("[FLASHGET]").removeSuffix("[FLASHGET]")
                if (stripped != uri) unwrapProprietaryScheme(stripped) else stripped
            }
            lower.startsWith("qqdl://") -> {
                val payload = uri.substring("qqdl://".length).trim()
                val decoded = decodeBase64Flexible(payload) ?: return uri
                if (decoded != uri) unwrapProprietaryScheme(decoded) else decoded
            }
            else -> uri
        }
    }

    private fun parseMagnet(original: String, magnet: String): ParsedLink {
        val hash = BTIH_REGEX.find(magnet)?.groupValues?.getOrNull(1)?.lowercase()
        val rawName = MAGNET_DN_REGEX.find(magnet)?.groupValues?.getOrNull(1)
        val decodedName = rawName?.let { safeUrlDecode(it) }?.takeIf { it.isNotBlank() }
            ?: hash?.let { "Magnet_${it.take(10)}" }
            ?: "磁力任务"

        return ParsedLink(
            originalUri = original,
            resolvedUri = magnet,
            type = LinkType.MAGNET,
            suggestedTitle = decodedName,
            infoHash = hash
        )
    }

    private fun parseHttp(original: String, url: String): ParsedLink {
        val cleanPath = url.substringBefore('?').substringBefore('#')
        val rawFileName = cleanPath.substringAfterLast('/', "")
        val decodedName = safeUrlDecode(rawFileName).takeIf { it.isNotBlank() && it.contains('.') }
            ?: "download_${System.currentTimeMillis() % 100000}"

        return ParsedLink(
            originalUri = original,
            resolvedUri = url,
            type = LinkType.HTTP,
            suggestedTitle = decodedName
        )
    }

    private fun decodeBase64Flexible(input: String): String? {
        return try {
            val normalized = input
                .replace('-', '+')
                .replace('_', '/')
                .let { s ->
                    val mod = s.length % 4
                    if (mod == 0) s else s + "=".repeat(4 - mod)
                }
            val bytes = Base64.getDecoder().decode(normalized)
            String(bytes, StandardCharsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    private fun safeUrlDecode(value: String): String {
        return try {
            URLDecoder.decode(value, StandardCharsets.UTF_8.name())
        } catch (_: Exception) {
            value
        }
    }
}
