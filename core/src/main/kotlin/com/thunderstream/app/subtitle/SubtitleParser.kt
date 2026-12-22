package com.thunderstream.app.subtitle

import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

data class SubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val text: String
)

data class ParsedSubtitleTrack(
    val name: String,
    val format: String,
    val cues: List<SubtitleCue>
)

/**
 * Multi-format subtitle parser supporting SRT, WebVTT (.vtt), and ASS/SSA (.ass/.ssa).
 * Includes automatic ZIP/GZIP archive unpacking and UTF-8 / UTF-16 / GB18030 charset detection
 * so Chinese and international subtitles render cleanly without garbled text.
 */
object SubtitleParser {

    private val SUPPORTED_EXTENSIONS = setOf("srt", "ass", "ssa", "vtt")

    private val SRT_TIME_REGEX = Regex(
        """(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})"""
    )
    private val VTT_SHORT_TIME_REGEX = Regex(
        """(\d{2}):(\d{2})\.(\d{1,3})\s*-->\s*(\d{2}):(\d{2})\.(\d{1,3})"""
    )
    private val ASS_TAG_REGEX = Regex("""\{[^}]*\}""")
    private val HTML_TAG_REGEX = Regex("""<[^>]+>""")

    fun parseBytes(rawBytes: ByteArray, fileNameHint: String): ParsedSubtitleTrack {
        val (entryName, contentBytes) = unpackIfCompressed(rawBytes, fileNameHint)
        val text = decodeBytesSmart(contentBytes)
        val ext = entryName.substringAfterLast('.', "").lowercase()

        val format = when {
            ext == "ass" || ext == "ssa" || text.contains("[Script Info]", ignoreCase = true) -> "ASS"
            ext == "vtt" || text.trimStart().startsWith("WEBVTT", ignoreCase = true) -> "VTT"
            else -> "SRT"
        }

        val cues = when (format) {
            "ASS" -> parseAss(text)
            "VTT" -> parseSrtOrVtt(text)
            else -> parseSrtOrVtt(text)
        }.sortedBy { it.startMs }

        return ParsedSubtitleTrack(
            name = entryName,
            format = format,
            cues = cues
        )
    }

    fun parseText(text: String, name: String = "Subtitle", formatHint: String? = null): ParsedSubtitleTrack {
        val format = formatHint?.uppercase() ?: when {
            text.contains("[Script Info]", ignoreCase = true) -> "ASS"
            text.trimStart().startsWith("WEBVTT", ignoreCase = true) -> "VTT"
            else -> "SRT"
        }
        val cues = when (format) {
            "ASS", "SSA" -> parseAss(text)
            else -> parseSrtOrVtt(text)
        }.sortedBy { it.startMs }

        return ParsedSubtitleTrack(name = name, format = format, cues = cues)
    }

    private fun parseSrtOrVtt(raw: String): List<SubtitleCue> {
        val normalized = raw.replace("\r\n", "\n").replace('\r', '\n')
        val blocks = normalized.split(Regex("""\n{2,}"""))
        val cues = mutableListOf<SubtitleCue>()

        for (block in blocks) {
            val lines = block.lines().map { it.trimEnd() }.filter { it.isNotBlank() }
            if (lines.isEmpty()) continue

            var timeLineIndex = -1
            var startMs = -1L
            var endMs = -1L

            for (i in lines.indices) {
                val line = lines[i]
                val fullMatch = SRT_TIME_REGEX.find(line)
                if (fullMatch != null) {
                    startMs = toMillis(
                        fullMatch.groupValues[1].toLong(),
                        fullMatch.groupValues[2].toLong(),
                        fullMatch.groupValues[3].toLong(),
                        normalizeMillis(fullMatch.groupValues[4])
                    )
                    endMs = toMillis(
                        fullMatch.groupValues[5].toLong(),
                        fullMatch.groupValues[6].toLong(),
                        fullMatch.groupValues[7].toLong(),
                        normalizeMillis(fullMatch.groupValues[8])
                    )
                    timeLineIndex = i
                    break
                }
                val shortMatch = VTT_SHORT_TIME_REGEX.find(line)
                if (shortMatch != null) {
                    startMs = toMillis(
                        0L,
                        shortMatch.groupValues[1].toLong(),
                        shortMatch.groupValues[2].toLong(),
                        normalizeMillis(shortMatch.groupValues[3])
                    )
                    endMs = toMillis(
                        0L,
                        shortMatch.groupValues[4].toLong(),
                        shortMatch.groupValues[5].toLong(),
                        normalizeMillis(shortMatch.groupValues[6])
                    )
                    timeLineIndex = i
                    break
                }
            }

            if (timeLineIndex >= 0 && startMs >= 0 && endMs > startMs) {
                val textLines = lines.drop(timeLineIndex + 1)
                val cleaned = textLines
                    .joinToString("\n")
                    .let { HTML_TAG_REGEX.replace(it, "") }
                    .let { ASS_TAG_REGEX.replace(it, "") }
                    .trim()
                if (cleaned.isNotEmpty()) {
                    cues.add(SubtitleCue(startMs = startMs, endMs = endMs, text = cleaned))
                }
            }
        }
        return cues
    }

    private fun parseAss(raw: String): List<SubtitleCue> {
        val lines = raw.replace("\r\n", "\n").replace('\r', '\n').lines()
        val cues = mutableListOf<SubtitleCue>()

        var startCol = 1
        var endCol = 2
        var textCol = 9
        var fieldCount = 10

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.startsWith("Format:", ignoreCase = true) && line.contains("Start", ignoreCase = true)) {
                val cols = line.substringAfter(':').split(',').map { it.trim().lowercase() }
                fieldCount = cols.size
                startCol = cols.indexOf("start").takeIf { it >= 0 } ?: 1
                endCol = cols.indexOf("end").takeIf { it >= 0 } ?: 2
                textCol = cols.indexOf("text").takeIf { it >= 0 } ?: (cols.size - 1)
                continue
            }
            if (!line.startsWith("Dialogue:", ignoreCase = true)) continue

            val payload = line.substringAfter(':').trimStart()
            val parts = payload.split(',', limit = fieldCount.coerceAtLeast(textCol + 1))
            if (parts.size <= maxOf(startCol, endCol, textCol)) continue

            val startMs = parseAssTimestamp(parts[startCol].trim()) ?: continue
            val endMs = parseAssTimestamp(parts[endCol].trim()) ?: continue
            if (endMs <= startMs) continue

            val text = parts[textCol]
                .replace("\\N", "\n")
                .replace("\\n", "\n")
                .replace("\\h", " ")
                .let { ASS_TAG_REGEX.replace(it, "") }
                .trim()

            if (text.isNotEmpty()) {
                cues.add(SubtitleCue(startMs = startMs, endMs = endMs, text = text))
            }
        }
        return cues
    }

    private fun parseAssTimestamp(ts: String): Long? {
        // Format: H:MM:SS.cc (centiseconds)
        val match = Regex("""(\d+):(\d{2}):(\d{2})\.(\d{1,3})""").find(ts) ?: return null
        val h = match.groupValues[1].toLong()
        val m = match.groupValues[2].toLong()
        val s = match.groupValues[3].toLong()
        val frac = match.groupValues[4]
        val ms = when (frac.length) {
            1 -> frac.toLong() * 100L
            2 -> frac.toLong() * 10L
            else -> frac.take(3).toLong()
        }
        return toMillis(h, m, s, ms)
    }

    private fun normalizeMillis(raw: String): Long {
        return when (raw.length) {
            1 -> raw.toLong() * 100L
            2 -> raw.toLong() * 10L
            else -> raw.take(3).toLong()
        }
    }

    private fun toMillis(h: Long, m: Long, s: Long, ms: Long): Long {
        return ((h * 3600L) + (m * 60L) + s) * 1000L + ms
    }

    private fun unpackIfCompressed(bytes: ByteArray, fileNameHint: String): Pair<String, ByteArray> {
        if (bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() &&
            bytes[1] == 0x4B.toByte()
        ) {
            // ZIP archive: pick the best Chinese/SRT/ASS entry inside
            val candidates = mutableListOf<Pair<String, ByteArray>>()
            ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (!entry.isDirectory) {
                        val name = entry.name.substringAfterLast('/')
                        val ext = name.substringAfterLast('.', "").lowercase()
                        if (ext in SUPPORTED_EXTENSIONS) {
                            candidates.add(name to zis.readBytes())
                        }
                    }
                    zis.closeEntry()
                }
            }
            if (candidates.isNotEmpty()) {
                val preferred = candidates.maxByOrNull { (name, data) ->
                    var score = 0
                    val lower = name.lowercase()
                    if (lower.contains("chs") || lower.contains("zh") || lower.contains("简体") || lower.contains("双语")) score += 30
                    if (lower.endsWith(".ass")) score += 10
                    if (lower.endsWith(".srt")) score += 8
                    score + (data.size / 10_000).coerceAtMost(5)
                }!!
                return preferred
            }
        }

        if (bytes.size >= 2 &&
            bytes[0] == 0x1F.toByte() &&
            bytes[1] == 0x8B.toByte()
        ) {
            val inflated = GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
            return fileNameHint.removeSuffix(".gz") to inflated
        }

        return fileNameHint to bytes
    }

    fun decodeBytesSmart(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        // BOM checks
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            return String(bytes, 3, bytes.size - 3, StandardCharsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE)
        }

        // Strict UTF-8 validation first
        try {
            val decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            return decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Exception) {
        }

        // Fallback to GB18030 / GBK (common for Chinese subtitles)
        val fallbackCharsets = listOf("GB18030", "GBK", "Big5", "ISO-8859-1")
        for (name in fallbackCharsets) {
            try {
                if (Charset.isSupported(name)) {
                    return String(bytes, Charset.forName(name))
                }
            } catch (_: Exception) {
            }
        }
        return String(bytes, StandardCharsets.UTF_8)
    }
}
