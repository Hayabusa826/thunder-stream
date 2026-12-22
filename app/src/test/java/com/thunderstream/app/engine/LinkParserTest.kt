package com.thunderstream.app.engine

import com.thunderstream.app.data.LinkType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.Base64

class LinkParserTest {

    @Test
    fun parsesMagnetLinkWithDisplayNameAndHash() {
        val magnet = "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567&dn=Big.Buck.Bunny.1080p.mkv"
        val parsed = LinkParser.parse(magnet)
        assertEquals(LinkType.MAGNET, parsed.type)
        assertEquals("Big.Buck.Bunny.1080p.mkv", parsed.suggestedTitle)
        assertEquals("0123456789abcdef0123456789abcdef01234567", parsed.infoHash)
    }

    @Test
    fun decodesThunderLinkWrappingHttp() {
        val inner = "https://example.com/videos/demo_movie.mp4"
        val encoded = Base64.getEncoder().encodeToString("AA${inner}ZZ".toByteArray(StandardCharsets.UTF_8))
        val parsed = LinkParser.parse("thunder://$encoded")
        assertEquals(LinkType.HTTP, parsed.type)
        assertEquals(inner, parsed.resolvedUri)
        assertEquals("demo_movie.mp4", parsed.suggestedTitle)
    }

    @Test
    fun decodesFlashgetAndQqdlLinks() {
        val inner = "magnet:?xt=urn:btih:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa&dn=TestVideo.mkv"
        val fg = Base64.getEncoder().encodeToString("[FLASHGET]$inner[FLASHGET]".toByteArray(StandardCharsets.UTF_8))
        val qq = Base64.getEncoder().encodeToString(inner.toByteArray(StandardCharsets.UTF_8))

        val parsedFg = LinkParser.parse("flashget://$fg&12345")
        val parsedQq = LinkParser.parse("qqdl://$qq")

        assertEquals(LinkType.MAGNET, parsedFg.type)
        assertEquals("TestVideo.mkv", parsedFg.suggestedTitle)
        assertEquals(LinkType.MAGNET, parsedQq.type)
        assertEquals("TestVideo.mkv", parsedQq.suggestedTitle)
    }

    @Test
    fun recognizesSupportedLinkPrefixes() {
        assertTrue(LinkParser.isRecognizedLink("magnet:?xt=urn:btih:1234567890"))
        assertTrue(LinkParser.isRecognizedLink("thunder://QUFodHRwOi8vYS5jb20vYi5tcDRaWg=="))
        assertTrue(LinkParser.isRecognizedLink("https://cdn.example.com/a.mkv"))
    }

    @Test
    fun recognizesRemoteTorrentUrlsAndSharedChromeText() {
        val remote = LinkParser.parse("https://webtorrent.io/torrents/sintel.torrent?dl=1")
        assertEquals(LinkType.TORRENT_FILE, remote.type)
        assertEquals("sintel.torrent", remote.suggestedTitle)

        val wrapped = "AAhttps://webtorrent.io/torrents/big-buck-bunny.torrentZZ"
        val thunderTorrent = "thunder://" + Base64.getEncoder().encodeToString(wrapped.toByteArray(StandardCharsets.UTF_8))
        val parsedThunder = LinkParser.parse(thunderTorrent)
        assertEquals(LinkType.TORRENT_FILE, parsedThunder.type)
        assertEquals("big-buck-bunny.torrent", parsedThunder.suggestedTitle)

        val shared = "分享电影种子：https://webtorrent.io/torrents/sintel.torrent 点击下载"
        assertEquals(
            "https://webtorrent.io/torrents/sintel.torrent",
            LinkParser.extractFirstLink(shared)
        )
    }

    @Test
    fun parsesEd2kLinksWithWebSourcesPeersAndThunderWrapper() {
        val ed2k = "ed2k://|file|%E5%B0%8F%E5%81%B7%E5%AE%B6%E6%97%8F.Shoplifters.2018.1080p.mkv|2147483648|0123456789ABCDEF0123456789ABCDEF|h=AABBCCDD|s=https://cdn.example.com/movie.mkv|/|sources,176.123.5.89:4662,91.208.162.87:4232|/"
        val parsed = LinkParser.parse(ed2k)

        assertEquals(LinkType.ED2K, parsed.type)
        assertEquals("小偷家族.Shoplifters.2018.1080p.mkv", parsed.suggestedTitle)
        assertEquals("0123456789abcdef0123456789abcdef", parsed.infoHash)
        assertEquals(2147483648L, parsed.fileSizeBytes)
        val info = parsed.ed2kInfo!!
        assertEquals("AABBCCDD", info.aichRootHash)
        assertEquals(listOf("https://cdn.example.com/movie.mkv"), info.webSources)
        assertEquals(2, info.peerSources.size)
        assertEquals("176.123.5.89", info.peerSources[0].host)
        assertEquals(4662, info.peerSources[0].port)

        // thunder:// wrapping ed2k://
        val thunderWrapped = "thunder://" + Base64.getEncoder().encodeToString(
            "AA${ed2k}ZZ".toByteArray(StandardCharsets.UTF_8)
        )
        val parsedThunderEd2k = LinkParser.parse(thunderWrapped)
        assertEquals(LinkType.ED2K, parsedThunderEd2k.type)
        assertEquals("小偷家族.Shoplifters.2018.1080p.mkv", parsedThunderEd2k.suggestedTitle)

        // Chrome Share text extraction
        val shared = "分享电驴资源：$ed2k 欢迎下载"
        assertEquals(ed2k, LinkParser.extractFirstLink(shared))
    }

    @Test
    fun ed2kProtocolCodecAndBlockSchedulerWorkCorrectly() {
        // 1) Packet write/read roundtrip
        val payload = byteArrayOf(1, 2, 3, 4, 5)
        val baos = java.io.ByteArrayOutputStream()
        Ed2kProtocol.writePacket(baos, Ed2kProtocol.PROTO_EDONKEY, Ed2kProtocol.OP_IDCHANGE, payload)
        val decoded = Ed2kProtocol.readPacket(java.io.ByteArrayInputStream(baos.toByteArray()))!!
        assertEquals(Ed2kProtocol.PROTO_EDONKEY, decoded.protocol)
        assertEquals(Ed2kProtocol.OP_IDCHANGE, decoded.opcode)
        assertTrue(payload.contentEquals(decoded.payload))

        // 2) OP_FOUNDSOURCES filters LowID (< 0x01000000) and keeps HighID
        val srcBuf = java.nio.ByteBuffer.allocate(16 + 1 + 12).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        srcBuf.put(ByteArray(16))
        srcBuf.put(2.toByte())
        // LowID peer: 94.252.236.0 (b3 == 0 -> uint32 < 16777216)
        srcBuf.put(byteArrayOf(94, 252.toByte(), 236.toByte(), 0))
        srcBuf.putShort(4662)
        // HighID peer: 176.123.5.89:4725
        srcBuf.put(byteArrayOf(176.toByte(), 123, 5, 89))
        srcBuf.putShort(4725)
        val peers = Ed2kProtocol.parseFoundSources(Ed2kProtocol.OP_FOUNDSOURCES, srcBuf.array())
        assertEquals(1, peers.size)
        assertEquals("176.123.5.89", peers[0].host)
        assertEquals(4725, peers[0].port)

        // 3) Block scheduler prioritizes head + tail first and persists bitmap
        val bmp = java.io.File.createTempFile("ed2k_bmp_test", ".bitmap")
        try {
            val fileSize = Ed2kProtocol.BLOCK_SIZE * 10L
            val scheduler = Ed2kBlockScheduler(fileSize, bmp)
            assertEquals(10, scheduler.totalBlocks)
            val firstBatch = scheduler.leaseNextBlocks(6)
            // First 4 head blocks (0..3) + last 2 tail blocks (8..9)
            assertEquals(listOf(0, 1, 2, 3, 8, 9), firstBatch)
            scheduler.recordReceivedRange(0L, Ed2kProtocol.BLOCK_SIZE)
            assertTrue(scheduler.isBlockCompleted(0))

            // Reload from persisted bitmap
            val reloaded = Ed2kBlockScheduler(fileSize, bmp)
            assertTrue(reloaded.isBlockCompleted(0))
            assertEquals(Ed2kProtocol.BLOCK_SIZE, reloaded.completedBytes)
        } finally {
            bmp.delete()
        }
    }
}
