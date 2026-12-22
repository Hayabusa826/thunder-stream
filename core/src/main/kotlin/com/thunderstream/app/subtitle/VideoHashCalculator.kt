package com.thunderstream.app.subtitle

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

data class VideoFileHashes(
    val fileSize: Long,
    val xunleiCid: String? = null,
    val openSubtitlesHash: String? = null,
    val shooterHash: String? = null
)

/**
 * Computes industry-standard video content fingerprints used by Xunlei (CID),
 * OpenSubtitles (64-bit head+tail MovieHash), and Shooter/SPlayer (4-block MD5).
 *
 * Includes sparse-file protection so partially downloaded streaming files never
 * produce bogus all-zero hashes.
 */
object VideoHashCalculator {

    private const val XUNLEI_SMALL_FILE_THRESHOLD = 0xF000L // 61,440 bytes
    private const val XUNLEI_BLOCK_SIZE = 0x5000 // 20,480 bytes
    private const val OS_CHUNK_SIZE = 65_536 // 64 KB
    private const val SHOOTER_BLOCK_SIZE = 4_096 // 4 KB
    private const val SHOOTER_MIN_SIZE = 8_192L

    fun computeHashes(
        file: File,
        isComplete: Boolean = false
    ): VideoFileHashes? {
        if (!file.exists() || !file.isFile) return null
        val size = file.length()
        if (size <= 0L) return null

        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val xunleiCid = computeXunleiCid(raf, size, isComplete)
                val osHash = computeOpenSubtitlesHash(raf, size, isComplete)
                val shooterHash = computeShooterHash(raf, size, isComplete)
                VideoFileHashes(
                    fileSize = size,
                    xunleiCid = xunleiCid,
                    openSubtitlesHash = osHash,
                    shooterHash = shooterHash
                )
            }
        }.getOrNull()
    }

    /**
     * Xunlei CID algorithm:
     * - size < 61440: SHA-1 of entire file
     * - size >= 61440: SHA-1 of 20KB at offset 0, 20KB at offset size/3, 20KB at offset size - 20KB
     */
    internal fun computeXunleiCid(
        raf: RandomAccessFile,
        fileSize: Long,
        isComplete: Boolean
    ): String? {
        if (fileSize <= 0L) return null
        val sha1 = MessageDigest.getInstance("SHA-1")

        if (fileSize < XUNLEI_SMALL_FILE_THRESHOLD) {
            val buf = readExact(raf, 0L, fileSize.toInt()) ?: return null
            if (!isComplete && isMostlyZero(buf)) return null
            sha1.update(buf)
        } else {
            val offsets = longArrayOf(
                0L,
                fileSize / 3L,
                fileSize - XUNLEI_BLOCK_SIZE
            )
            for (offset in offsets) {
                val buf = readExact(raf, offset, XUNLEI_BLOCK_SIZE) ?: return null
                // When streaming a sparse BT/HTTP file, middle blocks may still be zero-filled.
                if (!isComplete && isMostlyZero(buf)) return null
                sha1.update(buf)
            }
        }
        return sha1.digest().toHexUpper()
    }

    /**
     * OpenSubtitles standard 64-bit hash:
     * fileSize + sum of little-endian 64-bit longs in first 64KB + last 64KB.
     * Works even during streaming once head & tail pieces have landed!
     */
    internal fun computeOpenSubtitlesHash(
        raf: RandomAccessFile,
        fileSize: Long,
        isComplete: Boolean
    ): String? {
        if (fileSize < OS_CHUNK_SIZE.toLong()) return null
        val head = readExact(raf, 0L, OS_CHUNK_SIZE) ?: return null
        val tail = readExact(raf, fileSize - OS_CHUNK_SIZE, OS_CHUNK_SIZE) ?: return null
        if (!isComplete && (isMostlyZero(head) || isMostlyZero(tail))) return null

        var hash = fileSize
        hash += sumLittleEndianLongs(head)
        hash += sumLittleEndianLongs(tail)
        return "%016x".format(hash)
    }

    /**
     * Shooter / SPlayer 4-point MD5 hash:
     * 4KB blocks at offsets [4096, size/3*2, size/3, size-8192], joined by ';'.
     */
    internal fun computeShooterHash(
        raf: RandomAccessFile,
        fileSize: Long,
        isComplete: Boolean
    ): String? {
        if (fileSize < SHOOTER_MIN_SIZE) return null
        val offsets = longArrayOf(
            4_096L,
            (fileSize / 3L) * 2L,
            fileSize / 3L,
            fileSize - 8_192L
        )
        val hashes = ArrayList<String>(4)
        for (offset in offsets) {
            val safeOffset = offset.coerceIn(0L, (fileSize - SHOOTER_BLOCK_SIZE).coerceAtLeast(0L))
            val len = minOf(SHOOTER_BLOCK_SIZE.toLong(), fileSize - safeOffset).toInt()
            if (len <= 0) return null
            val buf = readExact(raf, safeOffset, len) ?: return null
            if (!isComplete && isMostlyZero(buf)) return null
            val md5 = MessageDigest.getInstance("MD5").digest(buf).toHexLower()
            hashes.add(md5)
        }
        return hashes.joinToString(";")
    }

    private fun readExact(raf: RandomAccessFile, offset: Long, length: Int): ByteArray? {
        if (offset < 0L || length <= 0) return null
        val buf = ByteArray(length)
        raf.seek(offset)
        var readTotal = 0
        while (readTotal < length) {
            val n = raf.read(buf, readTotal, length - readTotal)
            if (n <= 0) return null
            readTotal += n
        }
        return buf
    }

    private fun sumLittleEndianLongs(bytes: ByteArray): Long {
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var sum = 0L
        while (bb.remaining() >= 8) {
            sum += bb.long
        }
        return sum
    }

    /**
     * Returns true if the sampled block appears to be an unallocated/sparse zero region.
     */
    private fun isMostlyZero(bytes: ByteArray): Boolean {
        var nonZero = 0
        val step = (bytes.size / 256).coerceAtLeast(1)
        var i = 0
        while (i < bytes.size) {
            if (bytes[i].toInt() != 0) {
                nonZero++
                if (nonZero >= 8) return false
            }
            i += step
        }
        return true
    }

    private fun ByteArray.toHexUpper(): String {
        val sb = StringBuilder(size * 2)
        for (b in this) {
            sb.append("%02X".format(b))
        }
        return sb.toString()
    }

    private fun ByteArray.toHexLower(): String {
        val sb = StringBuilder(size * 2)
        for (b in this) {
            sb.append("%02x".format(b))
        }
        return sb.toString()
    }
}
