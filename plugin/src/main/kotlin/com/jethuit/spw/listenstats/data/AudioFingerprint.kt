package com.jethuit.spw.listenstats.data

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.HexFormat

/**
 * Deterministic, local-only audio content fingerprint.
 *
 * The fingerprint hashes sampled bytes of the audio payload only, so it does not change when the file
 * moves to another drive/path or when tags and embedded covers are edited. Container tag areas are skipped:
 * - MPEG audio (MP3/ADTS): leading ID3v2 tags (several in a row) and trailing ID3v1, APEv2 and appended ID3v2.
 * - FLAC: the whole metadata block chain (STREAMINFO, VORBIS_COMMENT, PICTURE, PADDING, ...).
 * - MP4/M4A: everything except the largest top-level `mdat` box (`moov`, `meta`, covers, `free` ...).
 * - Anything else (WAV, OGG, unknown): the whole file is sampled, so tag edits there do change the result.
 *
 * Only the head, middle and tail [SAMPLE_BYTES] of the payload are read with positioned [FileChannel] reads;
 * an edit that touches only unsampled audio bytes keeps the fingerprint (the payload length still counts).
 * Missing, unreadable or structurally broken files yield null instead of an exception.
 */
object AudioFingerprint {
    const val VERSION = "afp1"
    private const val SAMPLE_BYTES = 16 * 1024
    private const val FULL_READ_LIMIT = 3 * SAMPLE_BYTES
    private const val DIGEST_BYTES = 16
    private const val DURATION_BUCKET_MS = 1_000L

    enum class Format(val tag: String) { MPEG("mpeg"), FLAC("flac"), MP4("mp4"), OTHER("other") }

    /** Byte range of the audio payload inside the file. */
    data class Payload(val format: Format, val start: Long, val length: Long)

    /**
     * Returns `afp1:<32 hex chars>` or null when the file cannot be read or parsed.
     *
     * [durationMs] is optional and mixed in as whole-second buckets. A caller must either always pass it or
     * never pass it for the same matching purpose, because passing it changes the fingerprint. Durations close
     * to a bucket boundary can still fall into different buckets when two players measure slightly differently.
     */
    fun compute(path: Path, durationMs: Long? = null): String? = withChannel(path) { channel ->
        val payload = locate(channel) ?: return@withChannel null
        digest(channel, payload, durationMs)
    }

    /** Diagnostic access to the detected payload range; null under the same conditions as [compute]. */
    fun locatePayload(path: Path): Payload? = withChannel(path) { channel -> locate(channel) }

    private fun <T> withChannel(path: Path, block: (FileChannel) -> T?): T? = try {
        if (!Files.isRegularFile(path)) null
        else FileChannel.open(path, StandardOpenOption.READ).use(block)
    } catch (failure: IOException) {
        null
    } catch (failure: SecurityException) {
        null
    }

    private fun locate(channel: FileChannel): Payload? {
        val size = channel.size()
        if (size <= 0) return null
        val audioStart = skipLeadingId3v2(channel, size) ?: return null
        val hasLeadingId3 = audioStart > 0
        val head = readAt(channel, audioStart, 8)
        return when {
            // FLAC files sometimes carry a prepended ID3v2 tag as well.
            head.startsWith("fLaC") -> locateFlac(channel, audioStart, size)
            !hasLeadingId3 && head.size >= 8 && head.copyOfRange(4, 8).startsWith("ftyp") -> locateMp4(channel, size)
            hasLeadingId3 || isMpegFrameSync(head) -> {
                val end = trailingTagsStart(channel, audioStart, size) ?: return null
                if (end > audioStart) Payload(Format.MPEG, audioStart, end - audioStart) else null
            }
            else -> Payload(Format.OTHER, 0, size)
        }
    }

    /** Returns the first byte after all consecutive leading ID3v2 tags, or null when a tag is malformed. */
    private fun skipLeadingId3v2(channel: FileChannel, size: Long): Long? {
        var position = 0L
        while (true) {
            val header = readAt(channel, position, 10)
            if (header.size < 10 || !header.startsWith("ID3")) return position
            val tagSize = synchsafe(header, 6) ?: return null
            val footerSize = if (header[5].toInt() and 0x10 != 0) 10 else 0
            position += 10 + tagSize + footerSize
            if (position > size) return null
        }
    }

    /** Returns where trailing ID3v1 / APEv2 / appended ID3v2 tags begin, or null when they overlap [floor]. */
    private fun trailingTagsStart(channel: FileChannel, floor: Long, size: Long): Long? {
        var end = size
        while (true) {
            val tagStart = when {
                end - 128 >= floor && readAt(channel, end - 128, 3).startsWith("TAG") -> end - 128
                end - 32 >= floor && readAt(channel, end - 32, 8).startsWith("APETAGEX") -> {
                    val footer = readAt(channel, end - 32, 32)
                    if (footer.size < 32) return null
                    // Tag size counts items plus footer; the optional 32-byte header is extra.
                    val tagSize = littleEndianUInt32(footer, 12)
                    val hasHeader = littleEndianUInt32(footer, 20) and 0x8000_0000L != 0L
                    if (tagSize < 32) return null
                    end - tagSize - (if (hasHeader) 32 else 0)
                }
                end - 10 >= floor && readAt(channel, end - 10, 3).startsWith("3DI") -> {
                    val footer = readAt(channel, end - 10, 10)
                    val tagSize = synchsafe(footer, 6) ?: return null
                    end - 20 - tagSize
                }
                else -> return end
            }
            if (tagStart < floor) return null
            end = tagStart
        }
    }

    private fun locateFlac(channel: FileChannel, markerStart: Long, size: Long): Payload? {
        var position = markerStart + 4
        while (true) {
            val header = readAt(channel, position, 4)
            if (header.size < 4) return null
            val isLastBlock = header[0].toInt() and 0x80 != 0
            val blockLength = (unsigned(header[1]) shl 16) or (unsigned(header[2]) shl 8) or unsigned(header[3])
            position += 4 + blockLength
            if (position > size) return null
            if (isLastBlock) break
        }
        // A valid FLAC stream starts its first audio frame with the 0xFFF8/0xFFF9 sync code.
        val sync = readAt(channel, position, 2)
        if (sync.size < 2 || unsigned(sync[0]) != 0xFF || unsigned(sync[1]) and 0xFE != 0xF8) return null
        val end = trailingTagsStart(channel, position, size) ?: return null
        return if (end > position) Payload(Format.FLAC, position, end - position) else null
    }

    /** Walks top-level boxes and keeps the largest `mdat` payload; any inconsistent box size means corrupt. */
    private fun locateMp4(channel: FileChannel, size: Long): Payload? {
        var position = 0L
        var largestMdat: Payload? = null
        while (size - position >= 8) {
            val header = readAt(channel, position, 16)
            var boxSize = bigEndianUInt32(header, 0)
            var headerSize = 8
            when (boxSize) {
                1L -> {
                    if (header.size < 16) return null
                    boxSize = bigEndianInt64(header, 8)
                    headerSize = 16
                    if (boxSize < 16) return null // Also rejects a 64-bit size that overflowed to negative.
                }
                0L -> boxSize = size - position // The last box extends to the end of the file.
                else -> if (boxSize < 8) return null
            }
            if (boxSize > size - position) return null
            if (header.copyOfRange(4, 8).startsWith("mdat")) {
                val payloadLength = boxSize - headerSize
                if (payloadLength > 0 && (largestMdat == null || payloadLength > largestMdat.length)) {
                    largestMdat = Payload(Format.MP4, position + headerSize, payloadLength)
                }
            }
            position += boxSize
        }
        return largestMdat
    }

    private fun digest(channel: FileChannel, payload: Payload, durationMs: Long?): String {
        val sha = MessageDigest.getInstance("SHA-256")
        sha.update("$VERSION\u0000${payload.format.tag}\u0000".toByteArray(Charsets.US_ASCII))
        sha.update(ByteBuffer.allocate(16)
            .putLong(payload.length)
            .putLong(durationMs?.takeIf { it >= 0 }?.div(DURATION_BUCKET_MS) ?: -1L)
            .array())
        if (payload.length <= FULL_READ_LIMIT) {
            sha.update(readExactly(channel, payload.start, payload.length.toInt()))
        } else {
            val middle = payload.start + (payload.length - SAMPLE_BYTES) / 2
            val tail = payload.start + payload.length - SAMPLE_BYTES
            for (offset in listOf(payload.start, middle, tail)) sha.update(readExactly(channel, offset, SAMPLE_BYTES))
        }
        return VERSION + ":" + HexFormat.of().formatHex(sha.digest().copyOf(DIGEST_BYTES))
    }

    /** Reads up to [maxBytes]; the result is shorter near the end of the file. */
    private fun readAt(channel: FileChannel, position: Long, maxBytes: Int): ByteArray {
        if (position < 0 || position >= channel.size()) return ByteArray(0)
        val buffer = ByteBuffer.allocate(minOf(maxBytes.toLong(), channel.size() - position).toInt())
        while (buffer.hasRemaining()) {
            if (channel.read(buffer, position + buffer.position()) < 0) break
        }
        return buffer.array().copyOf(buffer.position())
    }

    /** Reads exactly [length] bytes; a file truncated meanwhile is reported as an [IOException]. */
    private fun readExactly(channel: FileChannel, position: Long, length: Int): ByteArray {
        val bytes = readAt(channel, position, length)
        if (bytes.size != length) throw IOException("Audio file changed while fingerprinting")
        return bytes
    }

    private fun isMpegFrameSync(head: ByteArray): Boolean =
        head.size >= 2 && unsigned(head[0]) == 0xFF && unsigned(head[1]) and 0xE0 == 0xE0

    private fun ByteArray.startsWith(ascii: String): Boolean =
        size >= ascii.length && ascii.indices.all { this[it] == ascii[it].code.toByte() }

    private fun unsigned(value: Byte): Int = value.toInt() and 0xFF

    /** ID3v2 sizes use four 7-bit bytes; a set high bit means the tag is malformed. */
    private fun synchsafe(bytes: ByteArray, offset: Int): Long? {
        if (bytes.size < offset + 4) return null
        var result = 0L
        for (index in offset until offset + 4) {
            val value = unsigned(bytes[index])
            if (value >= 0x80) return null
            result = (result shl 7) or value.toLong()
        }
        return result
    }

    private fun bigEndianUInt32(bytes: ByteArray, offset: Int): Long =
        (0 until 4).fold(0L) { result, index -> (result shl 8) or unsigned(bytes[offset + index]).toLong() }

    private fun bigEndianInt64(bytes: ByteArray, offset: Int): Long =
        (0 until 8).fold(0L) { result, index -> (result shl 8) or unsigned(bytes[offset + index]).toLong() }

    private fun littleEndianUInt32(bytes: ByteArray, offset: Int): Long =
        (3 downTo 0).fold(0L) { result, index -> (result shl 8) or unsigned(bytes[offset + index]).toLong() }
}
