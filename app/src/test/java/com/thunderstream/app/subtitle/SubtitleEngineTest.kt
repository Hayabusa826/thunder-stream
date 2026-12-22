package com.thunderstream.app.subtitle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleEngineTest {

    @Test
    fun cleansSceneMovieAndTvFileNames() {
        val movie = VideoTitleParser.parse("Dune.Part.Two.2024.2160p.WEB-DL.DDP5.1.Atmos.H.265-FLUX.mkv")
        assertEquals("Dune Part Two", movie.cleanTitle)
        assertEquals(2024, movie.year)
        assertEquals("Dune Part Two 2024", movie.buildSearchKeyword())

        val tv = VideoTitleParser.parse("Breaking.Bad.S02E09.1080p.BluRay.x264-GROUP.mkv")
        assertEquals("Breaking Bad", tv.cleanTitle)
        assertEquals(2, tv.season)
        assertEquals(9, tv.episode)
        assertEquals("Breaking Bad S02E09", tv.buildSearchKeyword())
    }

    @Test
    fun parsesSrtAndAssSubtitles() {
        val srt = """
            1
            00:00:01,000 --> 00:00:04,500
            <i>Hello</i> world!

            2
            00:00:05,000 --> 00:00:08,000
            第二行中文字幕
        """.trimIndent()

        val track = SubtitleParser.parseText(srt, "test.srt")
        assertEquals("SRT", track.format)
        assertEquals(2, track.cues.size)
        assertEquals("Hello world!", track.cues[0].text)
        assertEquals(1000L, track.cues[0].startMs)
        assertEquals("第二行中文字幕", track.cues[1].text)

        val ass = """
            [Script Info]
            Title: Demo
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:10.00,0:00:13.50,Default,,0,0,0,,{\pos(320,240)}Line1\NLine2
        """.trimIndent()

        val assTrack = SubtitleParser.parseText(ass, "demo.ass")
        assertEquals("ASS", assTrack.format)
        assertEquals(1, assTrack.cues.size)
        assertEquals(10_000L, assTrack.cues[0].startMs)
        assertEquals("Line1\nLine2", assTrack.cues[0].text)
    }

    @Test
    fun subtitleSpeedAndAnchorSyncWorksAccurately() {
        val cues = listOf(
            SubtitleCue(10_000L, 12_000L, "First"),
            SubtitleCue(20_000L, 22_000L, "Second"),
            SubtitleCue(25_000L, 27_000L, "Third")
        )

        // 1) Normal speed 1.0x
        val normal = SubtitleSyncConfig(speed = 1.0f, offsetMs = 0L, anchorVideoMs = 0L)
        assertEquals("Second", SubtitleSyncEngine.getActiveSubtitleText(cues, 21_000L, normal))

        // 2) Speed 2.0x: at video time 10.5s, subtitle timeline reaches 21.0s -> "Second"
        val doubleSpeed = SubtitleSyncConfig(speed = 2.0f, offsetMs = 0L, anchorVideoMs = 0L)
        assertEquals("Second", SubtitleSyncEngine.getActiveSubtitleText(cues, 10_500L, doubleSpeed))

        // 3) Anchor locked at 10s with 1.5x speed:
        //    at video time 10s -> subtitle time stays 10s ("First")
        //    at video time 20s -> subtitle time = 10s + (20s-10s)*1.5 = 25s ("Third")
        val anchored = SubtitleSyncConfig(speed = 1.5f, offsetMs = 0L, anchorVideoMs = 10_000L)
        assertEquals("First", SubtitleSyncEngine.getActiveSubtitleText(cues, 10_000L, anchored))
        assertEquals("Third", SubtitleSyncEngine.getActiveSubtitleText(cues, 20_000L, anchored))

        // 4) Offset +10s shifts subtitle earlier: at video time 11s -> subtitle time 21s ("Second")
        val shifted = SubtitleSyncConfig(speed = 1.0f, offsetMs = 10_000L, anchorVideoMs = 0L)
        assertEquals("Second", SubtitleSyncEngine.getActiveSubtitleText(cues, 11_000L, shifted))
        assertTrue(SubtitleSyncEngine.getActiveSubtitleText(cues, 50_000L, normal).isEmpty())
    }

    @Test
    fun parsesWebVttAndSmartDecodesUtf8BomAndGbk() {
        val vtt = """
            WEBVTT

            01:02.500 --> 01:05.000
            WebVTT 短时间戳测试
        """.trimIndent()
        val track = SubtitleParser.parseText(vtt, "demo.vtt")
        assertEquals("VTT", track.format)
        assertEquals(1, track.cues.size)
        assertEquals(62_500L, track.cues[0].startMs)
        assertEquals("WebVTT 短时间戳测试", track.cues[0].text)

        val chinese = "雷影下载中文字幕防乱码测试"
        val utf8BomBytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            chinese.toByteArray(Charsets.UTF_8)
        assertEquals(chinese, SubtitleParser.decodeBytesSmart(utf8BomBytes))

        val gbkBytes = chinese.toByteArray(java.nio.charset.Charset.forName("GBK"))
        assertEquals(chinese, SubtitleParser.decodeBytesSmart(gbkBytes))
    }

    @Test
    fun cinemaFpsPresetCorrectsLongMovieDrift() {
        // 25fps PAL subtitle drifting on a 23.976fps NTSC video at 1 hour mark
        val oneHourMs = 3_600_000L
        val preset = SubtitleSyncEngine.SPEED_PRESETS.first { it.label == "0.959x" }
        val cfg = SubtitleSyncConfig(speed = preset.speed)
        val mapped = cfg.mapVideoTimeToSubtitleTime(oneHourMs)
        // 3,600,000 * 0.95904 = 3,452,544 ms (~147.45s correction)
        assertEquals(3_452_544L, mapped)
    }

    @Test
    fun preservesCatalogCodesAndAnimeEpisodesInTitleParser() {
        val code1 = VideoTitleParser.parse("hhd800.com@IPX-811-C.mp4")
        assertEquals("IPX-811", code1.catalogCode)
        assertEquals("IPX-811", code1.buildSearchKeyword())

        val code2 = VideoTitleParser.parse("SSIS-001.1080p.mkv")
        assertEquals("SSIS-001", code2.catalogCode)
        assertEquals("SSIS-001", code2.buildSearchKeyword())

        val fc2 = VideoTitleParser.parse("FC2-PPV-1234567_HD.mp4")
        assertEquals("FC2-PPV-1234567", fc2.catalogCode)
        assertEquals("FC2-PPV-1234567", fc2.buildSearchKeyword())

        val anime = VideoTitleParser.parse("[VCB-Studio] Sousou no Frieren [01][Ma10p_1080p][x265_flac].mkv")
        assertEquals("Sousou no Frieren", anime.cleanTitle)
        assertEquals(1, anime.episode)
        assertEquals("Sousou no Frieren E01", anime.buildSearchKeyword())
    }

    @Test
    fun computesVideoHashesAndGuardsSparseZeroFiles() {
        val tempFile = java.io.File.createTempFile("thunder_hash_test", ".mkv")
        val sparseFile = java.io.File.createTempFile("thunder_sparse_test", ".mkv")
        try {
            // 1) Real non-zero 256 KB file produces all 3 fingerprints
            val data = ByteArray(256 * 1024) { idx -> ((idx * 31 + 7) and 0xFF).toByte() }
            tempFile.writeBytes(data)
            val hashes = VideoHashCalculator.computeHashes(tempFile, isComplete = true)
            assertTrue(hashes != null)
            assertEquals(40, hashes!!.xunleiCid!!.length)
            assertEquals(16, hashes.openSubtitlesHash!!.length)
            assertEquals(4, hashes.shooterHash!!.split(";").size)

            // 2) Sparse all-zero streaming file returns null hashes when not complete
            sparseFile.writeBytes(ByteArray(256 * 1024))
            val sparseHashes = VideoHashCalculator.computeHashes(sparseFile, isComplete = false)
            assertTrue(sparseHashes != null)
            assertEquals(null, sparseHashes!!.xunleiCid)
            assertEquals(null, sparseHashes.openSubtitlesHash)
            assertEquals(null, sparseHashes.shooterHash)
        } finally {
            tempFile.delete()
            sparseFile.delete()
        }
    }

    @Test
    fun ranksExactHashAndCatalogMatchesAboveFalsePositives() {
        val repo = SubtitleSearchRepository()

        // 1) Catalog code search must reject unrelated fuzzy hits like "SS-25-1.ass" for "SSIS-001"
        val parsedCode = VideoTitleParser.parse("SSIS-001.mp4")
        val codeCandidates = listOf(
            SubtitleSearchItem(
                id = "wrong1",
                provider = SubtitleProviderId.XUNLEI_ORACLE,
                title = "SS-25-1.ass",
                language = "简体",
                format = "ASS",
                downloadUrl = "https://example.com/wrong.ass",
                downloadCount = 400
            ),
            SubtitleSearchItem(
                id = "right1",
                provider = SubtitleProviderId.XUNLEI_ORACLE,
                title = "SSIS-001.chs.srt",
                language = "简体",
                format = "SRT",
                downloadUrl = "https://example.com/right.srt",
                downloadCount = 10
            ),
            SubtitleSearchItem(
                id = "hash1",
                provider = SubtitleProviderId.XUNLEI_CID,
                title = "exact_match.srt",
                language = "简体",
                format = "SRT",
                downloadUrl = "https://example.com/hash.srt",
                isExactHashMatch = true
            )
        )
        val rankedCode = repo.rankAndFilterResults(
            items = codeCandidates,
            context = SubtitleSearchContext(keyword = "SSIS-001", rawFileName = "SSIS-001.mp4"),
            parsedQuery = parsedCode,
            languageFilter = "zh"
        )
        assertEquals(2, rankedCode.size)
        assertEquals("hash1", rankedCode[0].id)
        assertEquals("指纹精准匹配", rankedCode[0].matchTag)
        assertEquals("right1", rankedCode[1].id)
        assertEquals("编号精确匹配", rankedCode[1].matchTag)

        // 2) Episode & duration relevance ranks matching episode & duration first
        val parsedTv = VideoTitleParser.parse("Breaking.Bad.S01E02.1080p.mkv")
        val tvCandidates = listOf(
            SubtitleSearchItem(
                id = "wrong_ep",
                provider = SubtitleProviderId.SUBTITLECAT,
                title = "Breaking Bad S01E05",
                language = "中文",
                format = "SRT",
                downloadUrl = "https://example.com/e05.srt",
                downloadCount = 300
            ),
            SubtitleSearchItem(
                id = "right_ep_duration",
                provider = SubtitleProviderId.XUNLEI_ORACLE,
                title = "Breaking.Bad.S01E02.BluRay.chs.srt",
                language = "简体",
                format = "SRT",
                downloadUrl = "https://example.com/e02.srt",
                durationMs = 2_880_000L
            )
        )
        val rankedTv = repo.rankAndFilterResults(
            items = tvCandidates,
            context = SubtitleSearchContext(
                keyword = "Breaking Bad S01E02",
                rawFileName = "Breaking.Bad.S01E02.1080p.mkv",
                videoDurationMs = 2_885_000L
            ),
            parsedQuery = parsedTv,
            languageFilter = "zh"
        )
        assertTrue(rankedTv.isNotEmpty())
        assertEquals("right_ep_duration", rankedTv.first().id)
    }
}
