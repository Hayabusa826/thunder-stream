package com.thunderstream.app.subtitle

data class ParsedVideoQuery(
    val rawFileName: String,
    val cleanTitle: String,
    val year: Int? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val catalogCode: String? = null
) {
    fun buildSearchKeyword(): String {
        if (!catalogCode.isNullOrBlank()) {
            return catalogCode
        }
        val parts = mutableListOf(cleanTitle)
        if (season != null && episode != null) {
            parts.add("S%02dE%02d".format(season, episode))
        } else if (episode != null) {
            parts.add("E%02d".format(episode))
        } else if (year != null) {
            parts.add(year.toString())
        }
        return parts.joinToString(" ").trim()
    }
}

/**
 * Extracts clean movie / TV show / anime / catalog-code search queries from scene/torrent video filenames.
 * Examples:
 * - "Inception.2010.1080p.BluRay.x264-GROUP.mkv" -> title="Inception", year=2010
 * - "Breaking.Bad.S01E02.720p.WEB-DL.H264.mp4" -> title="Breaking Bad", season=1, episode=2
 * - "[Fansub] 葬送的芙莉莲 - 01 [1080p][HEVC].mkv" -> title="葬送的芙莉莲", episode=1
 * - "IPX-811-C.mp4" -> catalogCode="IPX-811", title="IPX-811"
 * - "FC2-PPV-1234567.mp4" -> catalogCode="FC2-PPV-1234567", title="FC2-PPV-1234567"
 */
object VideoTitleParser {

    private val SEASON_EPISODE_REGEX = Regex(
        """(?i)(?:S(\d{1,2})\s*E(\d{1,3})|(\d{1,2})x(\d{1,3}))"""
    )
    private val ANIME_EPISODE_REGEX = Regex(
        """(?i)(?:(?:\s-\s|\[|\bEP?|\b第)\s*(\d{1,3})(?:\s*\]|\s*集|\s*话|\b))"""
    )
    private val YEAR_REGEX = Regex("""\b(19[5-9]\d|20[0-3]\d)\b""")
    private val BRACKET_TAG_REGEX = Regex("""\[[^\]]*]|\([^)]*\)|【[^】]*】""")
    private val SITE_PREFIX_REGEX = Regex("""(?i)^(?:[a-z0-9-]+\.(?:com|net|org|tv|cc|me|xyz|la|io|pw|info)\s*[@\-_ ]+)+""")
    private val FC2_CODE_REGEX = Regex("""(?i)(?<![A-Za-z0-9])FC2[\s\-_]*PPV[\s\-_]*(\d{5,8})(?![0-9])""")
    private val CATALOG_CODE_REGEX = Regex("""(?i)(?<![A-Za-z0-9])([A-Za-z]{2,6})[-_](\d{3,5})(?![0-9])""")
    private val NON_CATALOG_PREFIXES = setOf(
        "h", "x", "hevc", "avc", "aac", "dts", "ddp", "dd", "web", "blu", "hd", "uhd",
        "mp", "ac", "hdr", "dv", "bit", "fps", "ch", "ep", "vol", "cd", "pt", "part", "iso"
    )
    private val NOISE_TOKENS_REGEX = Regex(
        """(?i)\b(2160p|1080p|720p|480p|4k|uhd|fhd|hdr|hdr10|hdr10plus|dv|dolby|vision|bluray|blu-ray|bdrip|brrip|web-dl|webdl|webrip|hdtv|dvdrip|remux|x264|x265|h264|h265|h\.264|h\.265|hevc|av1|vp9|10bit|8bit|aac|ac3|dts|ddp5\.1|dd5\.1|atmos|truehd|flac|mp3|chs|cht|eng|multi|dual|sub|subs|subbed|dubbed|repack|proper|extended|uncut|directors\.cut|internal|amzn|nf|dsnp|hmax|uncensored|leaked)\b.*"""
    )
    // Only strip trailing release group like "-FLUX" or "-GROUP" when it starts with a letter (never pure digits like "-811")
    private val RELEASE_GROUP_REGEX = Regex("""\s*-\s*(?=[A-Za-z])[A-Za-z0-9]{2,15}\s*$""")

    fun parse(fileName: String): ParsedVideoQuery {
        val rawNoDir = fileName
            .substringAfterLast('/')
            .substringAfterLast('\\')
        val baseName = if (rawNoDir.contains('.')) rawNoDir.substringBeforeLast('.') else rawNoDir
        val withoutSitePrefix = SITE_PREFIX_REGEX.replace(baseName.trim(), "").trim()

        // 1) Detect catalog codes (e.g. FC2-PPV-1234567, IPX-811, SSIS-001) BEFORE stripping anything
        val fc2Match = FC2_CODE_REGEX.find(withoutSitePrefix)
        if (fc2Match != null) {
            val code = "FC2-PPV-${fc2Match.groupValues[1]}"
            return ParsedVideoQuery(
                rawFileName = fileName,
                cleanTitle = code,
                catalogCode = code
            )
        }

        val catMatch = CATALOG_CODE_REGEX.find(withoutSitePrefix)
        if (catMatch != null) {
            val prefix = catMatch.groupValues[1]
            val num = catMatch.groupValues[2]
            if (prefix.lowercase() !in NON_CATALOG_PREFIXES && !isLikelyYear(num)) {
                // Make sure this isn't a normal movie like "Spider-Man-2002" or "Web-1080p"
                val afterMatch = withoutSitePrefix.substring(catMatch.range.last + 1)
                val looksLikeResolution = afterMatch.startsWith("p", ignoreCase = true) ||
                    afterMatch.startsWith("i", ignoreCase = true)
                if (!looksLikeResolution) {
                    val code = "${prefix.uppercase()}-$num"
                    return ParsedVideoQuery(
                        rawFileName = fileName,
                        cleanTitle = code,
                        catalogCode = code
                    )
                }
            }
        }

        // 2) Extract SxxExx before stripping noise
        val seMatch = SEASON_EPISODE_REGEX.find(withoutSitePrefix)
        val season = seMatch?.let { (it.groupValues[1].ifBlank { it.groupValues[3] }).toIntOrNull() }
        var episode = seMatch?.let { (it.groupValues[2].ifBlank { it.groupValues[4] }).toIntOrNull() }

        // If no SxxExx, check bracketed or anime-style episode numbers like "[01]" or "- 01" or "EP01"
        if (episode == null) {
            val animeMatch = ANIME_EPISODE_REGEX.findAll(withoutSitePrefix).firstOrNull { m ->
                val epNum = m.groupValues[1].toIntOrNull() ?: return@firstOrNull false
                epNum in 1..200 && !isLikelyYear(m.groupValues[1])
            }
            if (animeMatch != null) {
                episode = animeMatch.groupValues[1].toIntOrNull()
            }
        }

        // 3) Remove bracketed fansub/group tags
        var working = BRACKET_TAG_REGEX.replace(withoutSitePrefix, " ")

        // Replace dots/underscores with spaces
        working = working.replace('.', ' ').replace('_', ' ')

        // Truncate from SxxExx onwards if present
        val seIndex = SEASON_EPISODE_REGEX.find(working)?.range?.first
        if (seIndex != null && seIndex > 0) {
            working = working.substring(0, seIndex)
        }

        // Extract year and truncate from year onwards if it follows title
        val yearMatch = YEAR_REGEX.findAll(working).lastOrNull()
        val year = yearMatch?.groupValues?.get(1)?.toIntOrNull()
        if (yearMatch != null && yearMatch.range.first > 1) {
            working = working.substring(0, yearMatch.range.first)
        }

        // Strip common video quality/codec suffixes
        working = NOISE_TOKENS_REGEX.replace(working, " ")

        // Strip trailing episode tag like "- 01" or "EP01" from title
        if (season == null && episode != null) {
            working = working.replace(Regex("""(?i)(?:\s-\s*0*$episode\b|\bEP?0*$episode\b|第\s*0*$episode\s*[集话])"""), " ")
        }

        // Strip trailing release group like "-FLUX" only when title before it is meaningful
        val withoutGroup = RELEASE_GROUP_REGEX.replace(working, "")
        if (withoutGroup.trim().length >= 3) {
            working = withoutGroup
        }

        val cleaned = working
            .replace(Regex("""\s+"""), " ")
            .trim(' ', '-', '_', '.', '—')
            .ifBlank { withoutSitePrefix.ifBlank { baseName } }

        return ParsedVideoQuery(
            rawFileName = fileName,
            cleanTitle = cleaned,
            year = year,
            season = season,
            episode = episode,
            catalogCode = null
        )
    }

    private fun isLikelyYear(numStr: String): Boolean {
        val n = numStr.toIntOrNull() ?: return false
        return numStr.length == 4 && n in 1950..2039
    }
}
