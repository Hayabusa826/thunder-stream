package com.thunderstream.app.engine

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.BitSet
import java.util.zip.Inflater

data class Ed2kServerEntry(
    val host: String,
    val port: Int,
    val name: String = ""
)

data class Ed2kPacket(
    val protocol: Int,
    val opcode: Int,
    val payload: ByteArray
)

/**
 * Low-level eDonkey2000 / eMule binary wire protocol codec, server.met parser,
 * and sequential + seek-aware block scheduler (180 KiB eMule blocks).
 */
object Ed2kProtocol {

    const val PROTO_EDONKEY = 0xE3
    const val PROTO_EMULE = 0xC5
    const val PROTO_PACKED = 0xD4

    // Server opcodes (0xE3)
    const val OP_LOGINREQUEST = 0x01
    const val OP_GETSOURCES = 0x19
    const val OP_SERVERSTATUS = 0x34
    const val OP_SERVERMESSAGE = 0x38
    const val OP_IDCHANGE = 0x40
    const val OP_FOUNDSOURCES = 0x42
    const val OP_FOUNDSOURCES_OBFU = 0x44
    const val OP_GLOBGETSOURCES2 = 0x94
    const val OP_GLOBFOUNDSOURCES = 0x96

    // Peer opcodes (0xE3)
    const val OP_HELLO = 0x01
    const val OP_SENDINGPART = 0x46
    const val OP_REQUESTPARTS = 0x47
    const val OP_FILEREQANSNOFIL = 0x48
    const val OP_END_OF_DOWNLOAD = 0x49
    const val OP_HELLOANSWER = 0x4C
    const val OP_SETREQFILEID = 0x4F
    const val OP_FILESTATUS = 0x50
    const val OP_STARTUPLOADREQ = 0x54
    const val OP_ACCEPTUPLOADREQ = 0x55
    const val OP_OUTOFPARTREQS = 0x56
    const val OP_REQUESTFILENAME = 0x58
    const val OP_REQFILENAMEANSWER = 0x59
    const val OP_QUEUERANKING = 0x5C

    // Extended eMule peer opcodes (0xC5)
    const val OP_EMULEINFO = 0x01
    const val OP_EMULEINFOANSWER = 0x02
    const val OP_COMPRESSEDPART = 0x40
    const val OP_QUEUERANK = 0x60
    const val OP_REQUESTSOURCES = 0x81
    const val OP_ANSWERSOURCES = 0x82
    const val OP_REQUESTSOURCES2 = 0x83
    const val OP_ANSWERSOURCES2 = 0x84
    const val OP_SENDINGPART_I64 = 0xA1
    const val OP_COMPRESSEDPART_I64 = 0xA2
    const val OP_REQUESTPARTS_I64 = 0xA3

    // Standard eMule sizes
    const val PART_SIZE = 9_728_000L // 9.28 MiB per eD2k chunk
    const val BLOCK_SIZE = 184_320L  // 180 KiB per request block
    private const val MAX_PACKET_SIZE = 4 * 1024 * 1024

    val DEFAULT_SERVERS = listOf(
        Ed2kServerEntry("176.123.5.89", 4725, "eMule Sunrise"),
        Ed2kServerEntry("176.125.242.230", 5555, "emule-qt.org - eNode"),
        Ed2kServerEntry("91.208.162.87", 4232, "Sharing-Devils No.4"),
        Ed2kServerEntry("85.121.5.137", 4232, "Sharing-Devils No.2"),
        Ed2kServerEntry("176.116.0.62", 7555, "Razorback 4"),
        Ed2kServerEntry("91.208.162.55", 4235, "Sharing-Devils No.3"),
        Ed2kServerEntry("176.116.0.51", 6555, "BiG BanG eNode"),
        Ed2kServerEntry("212.95.35.240", 4232, "eMule Cosmic"),
        Ed2kServerEntry("91.208.162.182", 4232, "MO-Server")
    )

    val SERVER_MET_URLS = listOf(
        "http://upd.emule-security.org/server.met",
        "http://www.gruk.org/server.met"
    )

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0) { "Invalid hex length" }
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    fun generateClientHash(): ByteArray {
        val bytes = ByteArray(16)
        java.security.SecureRandom().nextBytes(bytes)
        // Standard eMule user-hash marker bytes
        bytes[5] = 14
        bytes[14] = 111
        return bytes
    }

    fun writePacket(out: OutputStream, protocol: Int, opcode: Int, payload: ByteArray) {
        val totalLen = 1 + payload.size
        val frame = ByteBuffer.allocate(5 + totalLen).order(ByteOrder.LITTLE_ENDIAN)
        frame.put(protocol.toByte())
        frame.putInt(totalLen)
        frame.put(opcode.toByte())
        frame.put(payload)
        out.write(frame.array())
        out.flush()
    }

    fun readPacket(input: InputStream): Ed2kPacket? {
        val header = ByteArray(5)
        if (!readFullyOrNull(input, header, 0, 5)) return null
        val protocol = header[0].toInt() and 0xFF
        val len = ByteBuffer.wrap(header, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int
        if (len <= 0 || len > MAX_PACKET_SIZE) {
            throw IllegalStateException("Invalid eD2k packet length: $len (proto=0x${protocol.toString(16)})")
        }
        val body = ByteArray(len)
        readFully(input, body, 0, len)
        val opcode = body[0].toInt() and 0xFF
        val rawPayload = body.copyOfRange(1, len)

        return if (protocol == PROTO_PACKED) {
            val inflated = inflateZlib(rawPayload)
            Ed2kPacket(protocol = PROTO_EMULE, opcode = opcode, payload = inflated)
        } else {
            Ed2kPacket(protocol = protocol, opcode = opcode, payload = rawPayload)
        }
    }

    fun buildServerLoginPayload(userHash: ByteArray, tcpPort: Int = 4662, nick: String = "ThunderStream"): ByteArray {
        val nickBytes = nick.toByteArray(StandardCharsets.UTF_8)
        val bb = ByteBuffer.allocate(64 + nickBytes.size).order(ByteOrder.LITTLE_ENDIAN)
        bb.put(userHash, 0, 16)
        bb.putInt(0) // ClientID = 0
        bb.putShort(tcpPort.toShort())
        bb.putInt(4) // 4 tags

        // Tag 1: CT_NAME (0x02 string, tagId=0x01)
        bb.put(0x02.toByte())
        bb.putShort(1)
        bb.put(0x01.toByte())
        bb.putShort(nickBytes.size.toShort())
        bb.put(nickBytes)

        // Tag 2: CT_VERSION (0x03 uint32, tagId=0x11, val=0x3C)
        bb.put(0x03.toByte())
        bb.putShort(1)
        bb.put(0x11.toByte())
        bb.putInt(0x3C)

        // Tag 3: CT_SERVER_FLAGS (0x03 uint32, tagId=0x20, ZLIB|NEWTAGS|UNICODE|LARGEFILES = 0x119)
        bb.put(0x03.toByte())
        bb.putShort(1)
        bb.put(0x20.toByte())
        bb.putInt(0x119)

        // Tag 4: CT_EMULE_VERSION (0x03 uint32, tagId=0xFB)
        val emuleVer = (0 shl 24) or (0 shl 17) or (50 shl 10)
        bb.put(0x03.toByte())
        bb.putShort(1)
        bb.put(0xFB.toByte())
        bb.putInt(emuleVer)

        return bb.array().copyOf(bb.position())
    }

    fun buildGetSourcesPayload(fileHash: ByteArray, fileSize: Long): ByteArray {
        return if (fileSize > 0xFFFFFFFFL) {
            val bb = ByteBuffer.allocate(16 + 4 + 8).order(ByteOrder.LITTLE_ENDIAN)
            bb.put(fileHash, 0, 16)
            bb.putInt(0) // signals 64-bit size follows
            bb.putLong(fileSize)
            bb.array()
        } else {
            val bb = ByteBuffer.allocate(16 + 4).order(ByteOrder.LITTLE_ENDIAN)
            bb.put(fileHash, 0, 16)
            bb.putInt(fileSize.toInt())
            bb.array()
        }
    }

    fun parseFoundSources(opcode: Int, payload: ByteArray): List<Ed2kPeerEndpoint> {
        if (payload.size < 17) return emptyList()
        val bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        bb.position(16) // skip 16-byte file hash
        val count = bb.get().toInt() and 0xFF
        val peers = ArrayList<Ed2kPeerEndpoint>(count)
        val isObfu = (opcode == OP_FOUNDSOURCES_OBFU)

        for (i in 0 until count) {
            if (bb.remaining() < 6) break
            val b0 = bb.get().toInt() and 0xFF
            val b1 = bb.get().toInt() and 0xFF
            val b2 = bb.get().toInt() and 0xFF
            val b3 = bb.get().toInt() and 0xFF
            val port = bb.short.toInt() and 0xFFFF

            if (isObfu && bb.remaining() >= 1) {
                val cryptOpts = bb.get().toInt() and 0xFF
                if ((cryptOpts and 0x80) != 0 && bb.remaining() >= 16) {
                    bb.position(bb.position() + 16)
                }
            }

            // HighID public IPv4 peers have uint32Ip >= 0x01000000 (i.e. b3 != 0) and non-zero first octet
            val isHighId = b3 != 0 && b0 != 0 && b0 != 127 && port in 1..65535
            if (isHighId) {
                peers.add(Ed2kPeerEndpoint("$b0.$b1.$b2.$b3", port))
            }
        }
        return peers
    }

    fun buildPeerHelloPayload(
        userHash: ByteArray,
        clientId: Int,
        tcpPort: Int = 4662,
        nick: String = "ThunderStream"
    ): ByteArray {
        val nickBytes = nick.toByteArray(StandardCharsets.UTF_8)
        val bb = ByteBuffer.allocate(96 + nickBytes.size).order(ByteOrder.LITTLE_ENDIAN)
        bb.put(16.toByte()) // hash length = 16
        bb.put(userHash, 0, 16)
        bb.putInt(clientId)
        bb.putShort(tcpPort.toShort())
        bb.putInt(3) // 3 tags

        // Tag 1: CT_NAME
        bb.put(0x02.toByte())
        bb.putShort(1)
        bb.put(0x01.toByte())
        bb.putShort(nickBytes.size.toShort())
        bb.put(nickBytes)

        // Tag 2: CT_VERSION (0x3C)
        bb.put(0x03.toByte())
        bb.putShort(1)
        bb.put(0x11.toByte())
        bb.putInt(0x3C)

        // Tag 3: CT_EMULE_MISCOPTIONS2 (tagId=0xFE, supports LargeFiles bit 0x10)
        bb.put(0x03.toByte())
        bb.putShort(1)
        bb.put(0xFE.toByte())
        bb.putInt(0x10)

        // Server IP + Port (0 = none)
        bb.putInt(0)
        bb.putShort(0)

        return bb.array().copyOf(bb.position())
    }

    fun buildEmuleInfoPayload(): ByteArray {
        val bb = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        bb.put(0x32.toByte()) // client version 0.50
        bb.put(0x01.toByte()) // eMule protocol version 1
        bb.putInt(3)          // 3 tags: compression + source exchange + extended requests
        // Tag 1: ET_COMPRESSION (0x20) = 1
        bb.put(0x03.toByte())
        bb.putShort(1)
        bb.put(0x20.toByte())
        bb.putInt(1)
        // Tag 2: ET_SOURCEEXCHANGE (0x23) = 4 (supports OP_REQUESTSOURCES2 / OP_ANSWERSOURCES2)
        bb.put(0x03.toByte())
        bb.putShort(1)
        bb.put(0x23.toByte())
        bb.putInt(4)
        // Tag 3: ET_EXTENDEDREQUEST (0x25) = 2
        bb.put(0x03.toByte())
        bb.putShort(1)
        bb.put(0x25.toByte())
        bb.putInt(2)
        return bb.array().copyOf(bb.position())
    }

    fun buildRequestSources2Payload(fileHash: ByteArray, fileSize: Long): ByteArray {
        val bb = ByteBuffer.allocate(1 + 2 + 16 + 8).order(ByteOrder.LITTLE_ENDIAN)
        bb.put(1.toByte()) // SourceExchange2 protocol version 1
        bb.putShort(0)     // options = 0
        bb.put(fileHash, 0, 16)
        bb.putLong(fileSize)
        return bb.array()
    }

    fun parseAnswerSources(opcode: Int, payload: ByteArray): List<Ed2kPeerEndpoint> {
        val bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val version: Int
        if (opcode == OP_ANSWERSOURCES2) {
            if (payload.size < 1 + 16 + 2) return emptyList()
            version = bb.get().toInt() and 0xFF
            bb.position(1 + 16)
        } else {
            if (payload.size < 16 + 2) return emptyList()
            version = 1
            bb.position(16)
        }
        val count = (bb.short.toInt() and 0xFFFF).coerceAtMost(200)
        val peers = ArrayList<Ed2kPeerEndpoint>(count)
        for (i in 0 until count) {
            if (bb.remaining() < 12) break
            val b0 = bb.get().toInt() and 0xFF
            val b1 = bb.get().toInt() and 0xFF
            val b2 = bb.get().toInt() and 0xFF
            val b3 = bb.get().toInt() and 0xFF
            val port = bb.short.toInt() and 0xFFFF
            // Skip peer's server IP (4) + server port (2)
            bb.position(bb.position() + 6)
            // Version >= 2 includes 16-byte userHash; version >= 4 includes 1-byte cryptOpts
            if (version >= 2 && bb.remaining() >= 16) {
                bb.position(bb.position() + 16)
            }
            if (version >= 4 && bb.remaining() >= 1) {
                bb.get()
            }
            val isHighId = b3 != 0 && b0 != 0 && b0 != 127 && port in 1..65535
            if (isHighId) {
                peers.add(Ed2kPeerEndpoint("$b0.$b1.$b2.$b3", port))
            }
        }
        return peers
    }

    fun buildUdpGlobGetSources2Packet(fileHash: ByteArray, fileSize: Long): ByteArray {
        val payload = buildGetSourcesPayload(fileHash, fileSize)
        val bb = ByteBuffer.allocate(2 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        bb.put(PROTO_EDONKEY.toByte())
        bb.put(OP_GLOBGETSOURCES2.toByte())
        bb.put(payload)
        return bb.array()
    }

    fun parseUdpGlobFoundSourcesPacket(packet: ByteArray, length: Int): List<Ed2kPeerEndpoint> {
        if (length < 2 + 16 + 1) return emptyList()
        val proto = packet[0].toInt() and 0xFF
        val opcode = packet[1].toInt() and 0xFF
        if (proto != PROTO_EDONKEY || opcode != OP_GLOBFOUNDSOURCES) return emptyList()
        val payload = packet.copyOfRange(2, length)
        return parseFoundSources(OP_FOUNDSOURCES, payload)
    }

    fun buildRequestPartsPayload(
        fileHash: ByteArray,
        ranges: List<Pair<Long, Long>>,
        use64Bit: Boolean
    ): ByteArray {
        val padded = List(3) { idx -> ranges.getOrNull(idx) ?: (0L to 0L) }
        return if (use64Bit) {
            val bb = ByteBuffer.allocate(16 + 48).order(ByteOrder.LITTLE_ENDIAN)
            bb.put(fileHash, 0, 16)
            for ((s, _) in padded) bb.putLong(s)
            for ((_, e) in padded) bb.putLong(e)
            bb.array()
        } else {
            val bb = ByteBuffer.allocate(16 + 24).order(ByteOrder.LITTLE_ENDIAN)
            bb.put(fileHash, 0, 16)
            for ((s, _) in padded) bb.putInt(s.toInt())
            for ((_, e) in padded) bb.putInt(e.toInt())
            bb.array()
        }
    }

    /**
     * Parses peer OP_FILESTATUS (0x50) bitfield.
     * Returns null when the peer holds the COMPLETE file (partCount == 0).
     */
    fun parseFileStatusBitfield(payload: ByteArray): BitSet? {
        if (payload.size < 18) return null
        val bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        bb.position(16)
        val partCount = bb.short.toInt() and 0xFFFF
        if (partCount == 0) return null // complete source
        val bits = BitSet(partCount)
        val neededBytes = (partCount + 7) / 8
        for (i in 0 until minOf(neededBytes, bb.remaining())) {
            val b = bb.get().toInt() and 0xFF
            for (bit in 0 until 8) {
                val partIdx = i * 8 + bit
                if (partIdx < partCount && ((b ushr bit) and 1) == 1) {
                    bits.set(partIdx)
                }
            }
        }
        return bits
    }

    /**
     * Parses standard eMule binary server.met file (header 0x0E or 0xE0).
     */
    fun parseServerMet(data: ByteArray): List<Ed2kServerEntry> {
        if (data.size < 5) return emptyList()
        val header = data[0].toInt() and 0xFF
        if (header != 0x0E && header != 0xE0) return emptyList()

        val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        bb.position(1)
        val count = bb.int.coerceIn(0, 500)
        val result = ArrayList<Ed2kServerEntry>(count)

        for (i in 0 until count) {
            if (bb.remaining() < 10) break
            val b0 = bb.get().toInt() and 0xFF
            val b1 = bb.get().toInt() and 0xFF
            val b2 = bb.get().toInt() and 0xFF
            val b3 = bb.get().toInt() and 0xFF
            val port = bb.short.toInt() and 0xFFFF
            val tagCount = bb.int.coerceIn(0, 128)
            var name = ""
            var parseOk = true

            for (t in 0 until tagCount) {
                if (bb.remaining() < 3) {
                    parseOk = false
                    break
                }
                val rawType = bb.get().toInt() and 0xFF
                val isShortTag = (rawType and 0x80) != 0
                val type = rawType and 0x7F
                val tagId: Int
                if (isShortTag) {
                    if (bb.remaining() < 1) { parseOk = false; break }
                    tagId = bb.get().toInt() and 0xFF
                } else {
                    if (bb.remaining() < 2) { parseOk = false; break }
                    val nameLen = bb.short.toInt() and 0xFFFF
                    if (bb.remaining() < nameLen) { parseOk = false; break }
                    tagId = if (nameLen == 1) bb.get().toInt() and 0xFF else {
                        bb.position(bb.position() + nameLen)
                        -1
                    }
                }

                when (type) {
                    0x02 -> { // String
                        if (bb.remaining() < 2) { parseOk = false; break }
                        val sLen = bb.short.toInt() and 0xFFFF
                        if (bb.remaining() < sLen) { parseOk = false; break }
                        val bytes = ByteArray(sLen)
                        bb.get(bytes)
                        if (tagId == 0x01) {
                            name = String(bytes, StandardCharsets.UTF_8)
                        }
                    }
                    0x03, 0x04 -> { // uint32 / float
                        if (bb.remaining() < 4) { parseOk = false; break }
                        bb.int
                    }
                    0x08 -> { // uint16
                        if (bb.remaining() < 2) { parseOk = false; break }
                        bb.short
                    }
                    0x09 -> { // uint8
                        if (bb.remaining() < 1) { parseOk = false; break }
                        bb.get()
                    }
                    0x0B -> { // uint64
                        if (bb.remaining() < 8) { parseOk = false; break }
                        bb.long
                    }
                    in 0x11..0x20 -> { // short string (length = type - 0x10)
                        val sLen = type - 0x10
                        if (bb.remaining() < sLen) { parseOk = false; break }
                        val bytes = ByteArray(sLen)
                        bb.get(bytes)
                        if (tagId == 0x01) {
                            name = String(bytes, StandardCharsets.UTF_8)
                        }
                    }
                    else -> {
                        parseOk = false
                        break
                    }
                }
            }

            if (b0 != 0 && b3 != 0 && port in 1..65535) {
                result.add(Ed2kServerEntry("$b0.$b1.$b2.$b3", port, name))
            }
            if (!parseOk) break
        }
        return result
    }

    fun inflateZlib(compressed: ByteArray): ByteArray {
        val inflater = Inflater()
        return try {
            inflater.setInput(compressed)
            val out = ByteArrayOutputStream(compressed.size * 2)
            val buf = ByteArray(8192)
            var total = 0
            while (!inflater.finished() && total < MAX_PACKET_SIZE) {
                val n = inflater.inflate(buf)
                if (n > 0) {
                    out.write(buf, 0, n)
                    total += n
                } else if (inflater.needsInput() || inflater.needsDictionary()) {
                    break
                }
            }
            out.toByteArray()
        } finally {
            inflater.end()
        }
    }

    private fun readFullyOrNull(input: InputStream, buf: ByteArray, off: Int, len: Int): Boolean {
        var read = 0
        while (read < len) {
            val n = input.read(buf, off + read, len - read)
            if (n < 0) {
                if (read == 0) return false
                throw EOFException("Unexpected EOF after $read/$len bytes")
            }
            read += n
        }
        return true
    }

    private fun readFully(input: InputStream, buf: ByteArray, off: Int, len: Int) {
        if (!readFullyOrNull(input, buf, off, len)) {
            throw EOFException("Unexpected EOF")
        }
    }
}

/**
 * Thread-safe block scheduler for eD2k downloads supporting:
 * - 180 KiB block granularity
 * - Video head/tail bootstrap prioritization + dynamic streaming seek lookahead
 * - Bitmap persistence for pause/resume across restarts
 */
class Ed2kBlockScheduler(
    val fileSize: Long,
    private val bitmapFile: File? = null
) {
    val blockSize: Long = Ed2kProtocol.BLOCK_SIZE
    val totalBlocks: Int = ((fileSize + blockSize - 1L) / blockSize).toInt().coerceAtLeast(1)

    private val completed = BitSet(totalBlocks)
    private val inFlightExpiry = HashMap<Int, Long>()
    private val blockReceivedBytes = HashMap<Int, Long>()

    @Volatile
    private var priorityAnchorBlock: Int = 0

    @Volatile
    var completedBytes: Long = 0L
        private set

    init {
        loadBitmap()
    }

    @Synchronized
    fun setStreamingAnchorByte(byteOffset: Long) {
        val idx = (byteOffset / blockSize).toInt().coerceIn(0, totalBlocks - 1)
        priorityAnchorBlock = idx
    }

    fun blockRange(blockIndex: Int): Pair<Long, Long> {
        val start = blockIndex.toLong() * blockSize
        val end = minOf(start + blockSize, fileSize)
        return start to end
    }

    fun partIndexForBlock(blockIndex: Int): Int {
        val byteStart = blockIndex.toLong() * blockSize
        return (byteStart / Ed2kProtocol.PART_SIZE).toInt()
    }

    @Synchronized
    fun isComplete(): Boolean = completed.cardinality() >= totalBlocks

    @Synchronized
    fun isBlockCompleted(blockIndex: Int): Boolean =
        blockIndex in 0 until totalBlocks && completed.get(blockIndex)

    @Synchronized
    fun isByteRangeCompleted(startOffset: Long, endOffsetInclusive: Long): Boolean {
        if (fileSize <= 0L) return false
        val firstBlock = (startOffset / blockSize).toInt().coerceIn(0, totalBlocks - 1)
        val lastBlock = (endOffsetInclusive / blockSize).toInt().coerceIn(0, totalBlocks - 1)
        for (b in firstBlock..lastBlock) {
            if (!completed.get(b)) return false
        }
        return true
    }

    @Synchronized
    fun leaseNextBlocks(
        maxCount: Int,
        peerPartBitfield: BitSet? = null,
        leaseDurationMs: Long = 45_000L
    ): List<Int> {
        val now = System.currentTimeMillis()
        inFlightExpiry.entries.removeIf { it.value <= now }

        val picked = ArrayList<Int>(maxCount)
        fun tryPick(blockIdx: Int): Boolean {
            if (picked.size >= maxCount) return false
            if (blockIdx !in 0 until totalBlocks) return false
            if (completed.get(blockIdx) || inFlightExpiry.containsKey(blockIdx)) return false
            if (peerPartBitfield != null && !peerPartBitfield.get(partIndexForBlock(blockIdx))) return false
            inFlightExpiry[blockIdx] = now + leaseDurationMs
            picked.add(blockIdx)
            return true
        }

        // 1) Video container header & footer blocks (moov/cues instant startup)
        for (b in 0 until minOf(4, totalBlocks)) {
            if (picked.size >= maxCount) break
            tryPick(b)
        }
        for (b in (totalBlocks - 2).coerceAtLeast(0) until totalBlocks) {
            if (picked.size >= maxCount) break
            tryPick(b)
        }

        // 2) Streaming seek lookahead window
        val anchor = priorityAnchorBlock
        for (b in anchor until minOf(anchor + 24, totalBlocks)) {
            if (picked.size >= maxCount) break
            tryPick(b)
        }

        // 3) Sequential fill for remaining file
        for (b in 0 until totalBlocks) {
            if (picked.size >= maxCount) break
            tryPick(b)
        }

        return picked
    }

    @Synchronized
    fun releaseLease(blockIndex: Int) {
        inFlightExpiry.remove(blockIndex)
    }

    /**
     * Records received byte range [start, endExclusive) and marks any fully received blocks as done.
     */
    @Synchronized
    fun recordReceivedRange(start: Long, endExclusive: Long): Long {
        if (endExclusive <= start || start < 0L) return 0L
        val clampedEnd = minOf(endExclusive, fileSize)
        var cursor = start
        var newlyAddedBytes = 0L
        var anyCompleted = false

        while (cursor < clampedEnd) {
            val blockIdx = (cursor / blockSize).toInt()
            if (blockIdx !in 0 until totalBlocks) break
            val (bStart, bEnd) = blockRange(blockIdx)
            val segEnd = minOf(clampedEnd, bEnd)
            val segLen = segEnd - cursor

            if (!completed.get(blockIdx)) {
                val expectedLen = bEnd - bStart
                val prev = blockReceivedBytes[blockIdx] ?: 0L
                val next = (prev + segLen).coerceAtMost(expectedLen)
                newlyAddedBytes += (next - prev)
                if (next >= expectedLen) {
                    completed.set(blockIdx)
                    inFlightExpiry.remove(blockIdx)
                    blockReceivedBytes.remove(blockIdx)
                    anyCompleted = true
                } else {
                    blockReceivedBytes[blockIdx] = next
                }
            }
            cursor = segEnd
        }

        recomputeCompletedBytes()
        if (anyCompleted) {
            saveBitmap()
        }
        return newlyAddedBytes
    }

    @Synchronized
    fun markBlockCompleted(blockIndex: Int) {
        if (blockIndex !in 0 until totalBlocks) return
        if (!completed.get(blockIndex)) {
            completed.set(blockIndex)
            inFlightExpiry.remove(blockIndex)
            blockReceivedBytes.remove(blockIndex)
            recomputeCompletedBytes()
            saveBitmap()
        }
    }

    private fun recomputeCompletedBytes() {
        var total = 0L
        var idx = completed.nextSetBit(0)
        while (idx >= 0) {
            val (s, e) = blockRange(idx)
            total += (e - s)
            idx = completed.nextSetBit(idx + 1)
        }
        for ((_, partial) in blockReceivedBytes) {
            total += partial
        }
        completedBytes = total.coerceAtMost(fileSize)
    }

    private fun loadBitmap() {
        val f = bitmapFile ?: return
        if (!f.exists() || f.length() <= 0L) return
        runCatching {
            val bytes = f.readBytes()
            val loaded = BitSet.valueOf(bytes)
            for (i in 0 until totalBlocks) {
                if (loaded.get(i)) completed.set(i)
            }
            recomputeCompletedBytes()
        }
    }

    private fun saveBitmap() {
        val f = bitmapFile ?: return
        runCatching {
            f.parentFile?.mkdirs()
            f.writeBytes(completed.toByteArray())
        }
    }
}
