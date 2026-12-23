package io.github.brownkemosabe.dynamoscrobble

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.Inflater

data class AudioTags(
    val artist: String = "",
    val title: String = "",
    val album: String = "",
    val albumArtist: String = "",
    val trackNumber: String = "",
    val releaseMbid: String = "",
    val artistMbids: List<String> = emptyList(),
    val recordingMbid: String = "",
    val releaseTrackMbid: String = "",
    val releaseGroupMbid: String = "",
    val genres: List<String> = emptyList(),
    val artistsList: List<String> = emptyList(),
    val composer: String = "",
) {
    val hasAnyMbids: Boolean
        get() = recordingMbid.isNotEmpty() || releaseMbid.isNotEmpty() || artistMbids.isNotEmpty()
}

object AudioTagReader {
    private val UUID_REGEX =
        Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    private const val MAX_TAG_BYTES = 16 * 1024 * 1024 // 16 MB safety cap

    fun extractUuids(raw: String): List<String> =
        UUID_REGEX.findAll(raw).map { it.value.lowercase(Locale.US) }.distinct().toList()

    fun extractFirstUuid(raw: String): String =
        UUID_REGEX.find(raw)?.value?.lowercase(Locale.US).orEmpty()

    fun readFromFile(file: File): AudioTags? {
        if (!file.exists() || !file.canRead()) return null
        return FileInputStream(file).use { fis ->
            readFromChannel(fis.channel, file.extension.lowercase(Locale.US))
        }
    }

    fun readFromChannel(channel: FileChannel, extensionHint: String = ""): AudioTags? {
        val fileSize = channel.size()
        if (fileSize < 12) return null

        channel.position(0)
        val header = readExact(channel, 12) ?: return null

        if (header[0] == 'I'.code.toByte() && header[1] == 'D'.code.toByte() && header[2] == '3'.code.toByte()) {
            return parseId3v2(channel, header)
        }
        if (header[4] == 'f'.code.toByte() && header[5] == 't'.code.toByte() &&
            header[6] == 'y'.code.toByte() && header[7] == 'p'.code.toByte()
        ) {
            return parseMp4(channel, fileSize)
        }
        if (header[0] == 'f'.code.toByte() && header[1] == 'L'.code.toByte() &&
            header[2] == 'a'.code.toByte() && header[3] == 'C'.code.toByte()
        ) {
            return parseFlac(channel, fileSize)
        }
        if (header[0] == 'O'.code.toByte() && header[1] == 'g'.code.toByte() &&
            header[2] == 'g'.code.toByte() && header[3] == 'S'.code.toByte()
        ) {
            return parseOgg(channel, fileSize)
        }

        if (extensionHint == "mp3" && fileSize >= 128) {
            return parseId3v1(channel, fileSize)
        }
        return null
    }

    private fun readExact(channel: FileChannel, len: Int): ByteArray? {
        if (len < 0 || len > MAX_TAG_BYTES) return null
        val buf = ByteBuffer.allocate(len)
        while (buf.hasRemaining()) {
            val n = channel.read(buf)
            if (n < 0) return null
        }
        return buf.array()
    }

    private fun readExactAt(channel: FileChannel, pos: Long, len: Int): ByteArray? {
        channel.position(pos)
        return readExact(channel, len)
    }

    // ==================== ID3v2 ====================

    private fun synchsafeToInt(bytes: ByteArray, offset: Int): Int {
        return ((bytes[offset].toInt() and 0x7F) shl 21) or
            ((bytes[offset + 1].toInt() and 0x7F) shl 14) or
            ((bytes[offset + 2].toInt() and 0x7F) shl 7) or
            (bytes[offset + 3].toInt() and 0x7F)
    }

    private fun bigEndianInt(bytes: ByteArray, offset: Int): Int {
        return ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)
    }

    private fun bigEndian24(bytes: ByteArray, offset: Int): Int {
        return ((bytes[offset].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            (bytes[offset + 2].toInt() and 0xFF)
    }

    private fun removeUnsync(data: ByteArray): ByteArray {
        val out = ByteArray(data.size)
        var j = 0
        var i = 0
        while (i < data.size) {
            val b = data[i]
            out[j++] = b
            if (b == 0xFF.toByte() && i + 1 < data.size && data[i + 1] == 0x00.toByte()) {
                i += 2
            } else {
                i += 1
            }
        }
        return out.copyOf(j)
    }

    private fun decompressZlib(data: ByteArray): ByteArray? {
        return runCatching {
            val inflater = Inflater()
            inflater.setInput(data)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            while (!inflater.finished()) {
                val count = inflater.inflate(buf)
                if (count == 0 && inflater.needsInput()) break
                if (count > 0) out.write(buf, 0, count)
                if (out.size() > MAX_TAG_BYTES) break
            }
            inflater.end()
            out.toByteArray()
        }.getOrNull()
    }

    private fun parseId3v2(channel: FileChannel, header12: ByteArray): AudioTags {
        val major = header12[3].toInt() and 0xFF
        val flags = header12[5].toInt() and 0xFF
        val tagSize = synchsafeToInt(header12, 6).coerceAtMost(MAX_TAG_BYTES)
        if (tagSize <= 0 || major !in 2..4) return AudioTags()

        val rawTag = readExactAt(channel, 10L, tagSize) ?: return AudioTags()
        val tagUnsync = (flags and 0x80) != 0
        val hasExtHeader = (flags and 0x40) != 0

        // Per spec, tag-level unsync applies to the whole body in v2.2/v2.3.
        // In v2.4, tagUnsync means frames have unsync flag set or may be unsynchronised.
        val tagBytes = if (tagUnsync && major < 4) removeUnsync(rawTag) else rawTag
        var pos = 0

        if (hasExtHeader && pos + 4 <= tagBytes.size) {
            if (major == 3) {
                val extSize = bigEndianInt(tagBytes, pos)
                if (extSize < 0 || extSize > tagBytes.size - pos - 4) return AudioTags()
                pos += 4 + extSize
            } else if (major == 4) {
                val extSize = synchsafeToInt(tagBytes, pos)
                if (extSize < 4 || extSize > tagBytes.size - pos) return AudioTags()
                pos += extSize
            }
        }

        val builder = TagBuilder()
        val frameHeaderSize = if (major == 2) 6 else 10

        while (pos + frameHeaderSize <= tagBytes.size) {
            if (tagBytes[pos] == 0.toByte()) break

            val frameId: String
            val frameSize: Int
            var frameFlags = 0
            if (major == 2) {
                frameId = String(tagBytes, pos, 3, StandardCharsets.ISO_8859_1)
                frameSize = bigEndian24(tagBytes, pos + 3)
            } else {
                frameId = String(tagBytes, pos, 4, StandardCharsets.ISO_8859_1)
                frameSize = if (major == 4) synchsafeToInt(tagBytes, pos + 4) else bigEndianInt(tagBytes, pos + 4)
                frameFlags = ((tagBytes[pos + 8].toInt() and 0xFF) shl 8) or (tagBytes[pos + 9].toInt() and 0xFF)
            }

            pos += frameHeaderSize
            if (frameSize <= 0 || pos + frameSize > tagBytes.size) break

            if (frameId == "APIC" || frameId == "PIC" || frameId == "PRIV" || frameId == "GEOB") {
                pos += frameSize
                continue
            }

            var frameData = tagBytes.copyOfRange(pos, pos + frameSize)
            pos += frameSize

            if (major == 3) {
                val compressed = (frameFlags and 0x0080) != 0
                val encrypted = (frameFlags and 0x0040) != 0
                if (encrypted) continue
                if (compressed) {
                    if (frameData.size <= 4) continue
                    frameData = decompressZlib(frameData.copyOfRange(4, frameData.size)) ?: continue
                }
            } else if (major == 4) {
                val compressed = (frameFlags and 0x0008) != 0
                val encrypted = (frameFlags and 0x0004) != 0
                val frameUnsync = (frameFlags and 0x0002) != 0
                val hasDataLengthIndicator = (frameFlags and 0x0001) != 0
                if (encrypted) continue
                if (frameUnsync) {
                    frameData = removeUnsync(frameData)
                }
                if (hasDataLengthIndicator && frameData.size >= 4) {
                    frameData = frameData.copyOfRange(4, frameData.size)
                }
                if (compressed) {
                    frameData = decompressZlib(frameData) ?: continue
                }
            }

            when (frameId) {
                "TPE1", "TP1" -> {
                    decodeId3TextParts(frameData).filter { it.isNotBlank() }.forEach { builder.artists.add(it.trim()) }
                }
                "TCON", "TCO" -> {
                    decodeId3TextParts(frameData).filter { it.isNotBlank() }.forEach { raw ->
                        val cleaned = raw.replace(Regex("^\\(\\d+\\)"), "").trim()
                        if (cleaned.isNotEmpty()) builder.genres.add(cleaned)
                    }
                }
                "TCOM", "TCM" -> {
                    val v = decodeId3TextParts(frameData).firstOrNull().orEmpty().trim()
                    if (v.isNotEmpty()) builder.composer = v
                }
                "TIT2", "TT2" -> {
                    val v = decodeId3TextParts(frameData).filter { it.isNotBlank() }.joinToString(" / ")
                    if (v.isNotEmpty()) builder.titles.add(v)
                }
                "TALB", "TAL" -> {
                    val v = decodeId3TextParts(frameData).filter { it.isNotBlank() }.joinToString(" / ")
                    if (v.isNotEmpty()) builder.albums.add(v)
                }
                "TPE2", "TP2" -> {
                    val v = decodeId3TextParts(frameData).filter { it.isNotBlank() }.joinToString(", ")
                    if (v.isNotEmpty()) builder.albumArtist = v
                }
                "TRCK", "TRK" -> builder.trackNumber = decodeId3TextParts(frameData).firstOrNull().orEmpty()
                "UFID", "UFI" -> {
                    val nullIdx = frameData.indexOf(0)
                    if (nullIdx > 0) {
                        val owner = String(frameData, 0, nullIdx, StandardCharsets.ISO_8859_1)
                        if (owner.equals("http://musicbrainz.org", ignoreCase = true)) {
                            val uid = String(
                                frameData,
                                nullIdx + 1,
                                frameData.size - nullIdx - 1,
                                StandardCharsets.ISO_8859_1
                            )
                            val uuid = extractFirstUuid(uid)
                            if (uuid.isNotEmpty()) builder.recordingMbid = uuid
                        }
                    }
                }
                "TXXX", "TXX" -> {
                    val parts = decodeId3TextParts(frameData)
                    if (parts.size >= 2) {
                        val desc = parts[0].trim()
                        val valueJoined = parts.drop(1).joinToString(" ").trim()
                        builder.applyCustomTag(desc, valueJoined)
                    }
                }
            }
        }

        return builder.build()
    }

    private fun decodeId3TextParts(data: ByteArray): List<String> {
        if (data.isEmpty()) return emptyList()
        val encoding = data[0].toInt() and 0xFF
        val payload = data.copyOfRange(1, data.size)
        return when (encoding) {
            0 -> splitSingleByteStrings(payload, StandardCharsets.ISO_8859_1)
            3 -> splitSingleByteStrings(payload, StandardCharsets.UTF_8)
            1 -> splitUtf16Strings(payload, defaultBigEndian = false)
            2 -> splitUtf16Strings(payload, defaultBigEndian = true)
            else -> splitSingleByteStrings(payload, StandardCharsets.ISO_8859_1)
        }
    }

    private fun splitSingleByteStrings(data: ByteArray, charset: Charset): List<String> {
        val result = mutableListOf<String>()
        var start = 0
        for (i in data.indices) {
            if (data[i] == 0.toByte()) {
                result.add(String(data, start, i - start, charset))
                start = i + 1
            }
        }
        if (start <= data.size) {
            val tail = String(data, start, data.size - start, charset)
            if (tail.isNotEmpty() || result.isEmpty()) {
                result.add(tail)
            }
        }
        return result.map { it.trimEnd('\u0000') }
    }

    private fun splitUtf16Strings(data: ByteArray, defaultBigEndian: Boolean): List<String> {
        val result = mutableListOf<String>()
        var start = 0
        var i = 0
        var lastCharset: Charset = if (defaultBigEndian) StandardCharsets.UTF_16BE else StandardCharsets.UTF_16LE
        while (i + 1 < data.size) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                val slice = data.copyOfRange(start, i)
                val (cs, s) = decodeUtf16Slice(slice, lastCharset)
                lastCharset = cs
                result.add(s)
                i += 2
                start = i
            } else {
                i += 2
            }
        }
        if (start <= data.size) {
            val slice = data.copyOfRange(start, data.size)
            val (_, s) = decodeUtf16Slice(slice, lastCharset)
            if (s.isNotEmpty() || result.isEmpty()) {
                result.add(s)
            }
        }
        return result.map { it.trimEnd('\u0000') }
    }

    private fun decodeUtf16Slice(slice: ByteArray, fallbackCharset: Charset): Pair<Charset, String> {
        if (slice.size >= 2) {
            val b0 = slice[0].toInt() and 0xFF
            val b1 = slice[1].toInt() and 0xFF
            if (b0 == 0xFF && b1 == 0xFE) {
                return StandardCharsets.UTF_16LE to
                    String(slice, 2, slice.size - 2, StandardCharsets.UTF_16LE)
            }
            if (b0 == 0xFE && b1 == 0xFF) {
                return StandardCharsets.UTF_16BE to
                    String(slice, 2, slice.size - 2, StandardCharsets.UTF_16BE)
            }
        }
        return fallbackCharset to String(slice, fallbackCharset)
    }

    private fun parseId3v1(channel: FileChannel, fileSize: Long): AudioTags {
        val buf = readExactAt(channel, fileSize - 128, 128) ?: return AudioTags()
        if (buf[0] != 'T'.code.toByte() || buf[1] != 'A'.code.toByte() || buf[2] != 'G'.code.toByte()) {
            return AudioTags()
        }
        fun field(off: Int, len: Int): String =
            String(buf, off, len, StandardCharsets.ISO_8859_1).trim('\u0000', ' ')
        return AudioTags(
            title = field(3, 30),
            artist = field(33, 30),
            album = field(63, 30),
        )
    }

    // ==================== MP4 / M4A ====================

    private fun parseMp4(channel: FileChannel, fileSize: Long): AudioTags {
        val ilstRange = findMp4IlstBox(channel, 0L, fileSize) ?: return AudioTags()
        val ilstLenLong = (ilstRange.second - ilstRange.first).coerceAtMost(MAX_TAG_BYTES.toLong())
        if (ilstLenLong <= 0L) return AudioTags()
        val ilstBytes = readExactAt(channel, ilstRange.first, ilstLenLong.toInt()) ?: return AudioTags()

        val builder = TagBuilder()
        var pos = 0
        while (pos + 8 <= ilstBytes.size) {
            val boxSize = bigEndianInt(ilstBytes, pos)
            if (boxSize < 8 || pos + boxSize > ilstBytes.size) break
            val boxType = ilstBytes.copyOfRange(pos + 4, pos + 8)
            val boxBody = ilstBytes.copyOfRange(pos + 8, pos + boxSize)
            pos += boxSize

            when {
                isMp4Type(boxType, 0xA9, 'A', 'R', 'T') ->
                    builder.artists.addAll(readMp4DataStrings(boxBody).filter { it.isNotBlank() })
                isMp4Type(boxType, 0xA9, 'n', 'a', 'm') ->
                    builder.titles.addAll(readMp4DataStrings(boxBody).filter { it.isNotBlank() })
                isMp4Type(boxType, 0xA9, 'a', 'l', 'b') ->
                    builder.albums.addAll(readMp4DataStrings(boxBody).filter { it.isNotBlank() })
                isMp4Type(boxType, 'a'.code, 'A', 'R', 'T') ->
                    builder.albumArtist = readMp4DataStrings(boxBody).filter { it.isNotBlank() }.joinToString(", ")
                isMp4Type(boxType, 't'.code, 'r', 'k', 'n') -> {
                    val num = readMp4TrackNumber(boxBody)
                    if (num > 0) builder.trackNumber = num.toString()
                }
                isMp4Type(boxType, '-'.code, '-', '-', '-') -> {
                    parseMp4Freeform(boxBody, builder)
                }
            }
        }
        return builder.build()
    }

    private fun isMp4Type(bytes: ByteArray, b0: Int, c1: Char, c2: Char, c3: Char): Boolean {
        return bytes.size == 4 &&
            (bytes[0].toInt() and 0xFF) == b0 &&
            bytes[1] == c1.code.toByte() &&
            bytes[2] == c2.code.toByte() &&
            bytes[3] == c3.code.toByte()
    }

    private fun findMp4IlstBox(channel: FileChannel, start: Long, end: Long): Pair<Long, Long>? {
        val moov = findChildBox(channel, start, end, "moov") ?: return null
        // Support standard moov/udta/meta/ilst as well as moov/meta/ilst
        val udta = findChildBox(channel, moov.first, moov.second, "udta")
        val meta = if (udta != null) {
            findChildBox(channel, udta.first, udta.second, "meta")
        } else {
            findChildBox(channel, moov.first, moov.second, "meta")
        } ?: return null

        val withFlags = findChildBox(channel, meta.first + 4, meta.second, "ilst")
        if (withFlags != null) return withFlags
        return findChildBox(channel, meta.first, meta.second, "ilst")
    }

    private fun findChildBox(
        channel: FileChannel,
        start: Long,
        end: Long,
        targetType: String
    ): Pair<Long, Long>? {
        var offset = start
        while (offset + 8 <= end) {
            val hdr = readExactAt(channel, offset, 8) ?: return null
            val size32 = bigEndianInt(hdr, 0).toLong() and 0xFFFFFFFFL
            val type = String(hdr, 4, 4, StandardCharsets.ISO_8859_1)
            var headerLen = 8L
            val boxSize = when (size32) {
                0L -> end - offset
                1L -> {
                    val ext = readExactAt(channel, offset + 8, 8) ?: return null
                    headerLen = 16L
                    ByteBuffer.wrap(ext).order(ByteOrder.BIG_ENDIAN).long
                }
                else -> size32
            }
            if (boxSize < headerLen || offset + boxSize > end) return null
            val bodyStart = offset + headerLen
            val bodyEnd = offset + boxSize
            if (type == targetType) {
                return bodyStart to bodyEnd
            }
            offset += boxSize
        }
        return null
    }

    private fun readMp4DataStrings(body: ByteArray): List<String> {
        val out = mutableListOf<String>()
        var pos = 0
        while (pos + 8 <= body.size) {
            val size = bigEndianInt(body, pos)
            if (size < 8 || pos + size > body.size) break
            val type = String(body, pos + 4, 4, StandardCharsets.ISO_8859_1)
            if (type == "data" && size > 16) {
                val dataType = bigEndianInt(body, pos + 8) and 0x00FFFFFF
                val charset = if (dataType == 2) StandardCharsets.UTF_16BE else StandardCharsets.UTF_8
                out.add(String(body, pos + 16, size - 16, charset).trim('\u0000'))
            }
            pos += size
        }
        return out
    }

    private fun readMp4TrackNumber(body: ByteArray): Int {
        var pos = 0
        while (pos + 8 <= body.size) {
            val size = bigEndianInt(body, pos)
            if (size < 8 || pos + size > body.size) break
            val type = String(body, pos + 4, 4, StandardCharsets.ISO_8859_1)
            if (type == "data" && size >= 20) {
                return ((body[pos + 18].toInt() and 0xFF) shl 8) or (body[pos + 19].toInt() and 0xFF)
            }
            pos += size
        }
        return 0
    }

    private fun parseMp4Freeform(body: ByteArray, builder: TagBuilder) {
        var name = ""
        val values = mutableListOf<String>()
        var pos = 0
        while (pos + 8 <= body.size) {
            val size = bigEndianInt(body, pos)
            if (size < 8 || pos + size > body.size) break
            val type = String(body, pos + 4, 4, StandardCharsets.ISO_8859_1)
            when (type) {
                "name" -> if (size > 12) {
                    name = String(body, pos + 12, size - 12, StandardCharsets.UTF_8).trim('\u0000')
                }
                "data" -> if (size > 16) {
                    val dataType = bigEndianInt(body, pos + 8) and 0x00FFFFFF
                    val charset = if (dataType == 2) StandardCharsets.UTF_16BE else StandardCharsets.UTF_8
                    values.add(String(body, pos + 16, size - 16, charset).trim('\u0000'))
                }
            }
            pos += size
        }
        if (name.isNotEmpty() && values.isNotEmpty()) {
            builder.applyCustomTag(name, values.joinToString(" "))
        }
    }

    // ==================== FLAC / OGG / OPUS ====================

    private fun parseFlac(channel: FileChannel, fileSize: Long): AudioTags {
        var offset = 4L
        val builder = TagBuilder()
        while (offset + 4 <= fileSize) {
            val hdr = readExactAt(channel, offset, 4) ?: break
            val isLast = (hdr[0].toInt() and 0x80) != 0
            val blockType = hdr[0].toInt() and 0x7F
            val len = ((hdr[1].toInt() and 0xFF) shl 16) or
                ((hdr[2].toInt() and 0xFF) shl 8) or
                (hdr[3].toInt() and 0xFF)
            offset += 4
            if (len < 0 || offset + len > fileSize) break
            if (blockType == 4 && len <= MAX_TAG_BYTES) {
                val block = readExactAt(channel, offset, len) ?: break
                parseVorbisCommentBlock(block, builder)
                break
            }
            offset += len
            if (isLast) break
        }
        return builder.build()
    }

    /**
     * Walks OggS pages sequentially and deframes packet segments via the lacing table
     * so multi-page VorbisComment/OpusTags packets (e.g. with embedded cover art) parse cleanly.
     */
    private fun parseOgg(channel: FileChannel, fileSize: Long): AudioTags {
        val builder = TagBuilder()
        var offset = 0L
        var packetBuffer = ByteArrayOutputStream()
        var packetIndex = 0

        while (offset + 27 <= fileSize && packetIndex < 4) {
            val pageHdr = readExactAt(channel, offset, 27) ?: break
            if (pageHdr[0] != 'O'.code.toByte() || pageHdr[1] != 'g'.code.toByte() ||
                pageHdr[2] != 'g'.code.toByte() || pageHdr[3] != 'S'.code.toByte()
            ) {
                break
            }
            val numSegments = pageHdr[26].toInt() and 0xFF
            if (offset + 27 + numSegments > fileSize) break
            val segTable = readExactAt(channel, offset + 27, numSegments) ?: break
            var payloadOffset = offset + 27 + numSegments

            for (seg in segTable) {
                val segLen = seg.toInt() and 0xFF
                if (payloadOffset + segLen > fileSize) return builder.build()
                if (segLen > 0) {
                    if (packetBuffer.size() + segLen <= MAX_TAG_BYTES) {
                        val chunk = readExactAt(channel, payloadOffset, segLen) ?: return builder.build()
                        packetBuffer.write(chunk)
                    }
                    payloadOffset += segLen
                }
                if (segLen < 255) {
                    val pkt = packetBuffer.toByteArray()
                    packetBuffer = ByteArrayOutputStream()
                    packetIndex++
                    if (handleOggPacket(pkt, builder)) {
                        return builder.build()
                    }
                }
            }
            offset = payloadOffset
        }
        return builder.build()
    }

    private fun handleOggPacket(pkt: ByteArray, builder: TagBuilder): Boolean {
        if (pkt.size > 8 &&
            pkt[0] == 'O'.code.toByte() && pkt[1] == 'p'.code.toByte() &&
            pkt[2] == 'u'.code.toByte() && pkt[3] == 's'.code.toByte() &&
            pkt[4] == 'T'.code.toByte() && pkt[5] == 'a'.code.toByte() &&
            pkt[6] == 'g'.code.toByte() && pkt[7] == 's'.code.toByte()
        ) {
            parseVorbisCommentBlock(pkt.copyOfRange(8, pkt.size), builder)
            return true
        }
        if (pkt.size > 7 &&
            pkt[0] == 3.toByte() &&
            pkt[1] == 'v'.code.toByte() && pkt[2] == 'o'.code.toByte() &&
            pkt[3] == 'r'.code.toByte() && pkt[4] == 'b'.code.toByte() &&
            pkt[5] == 'i'.code.toByte() && pkt[6] == 's'.code.toByte()
        ) {
            parseVorbisCommentBlock(pkt.copyOfRange(7, pkt.size), builder)
            return true
        }
        return false
    }

    private fun parseVorbisCommentBlock(data: ByteArray, builder: TagBuilder) {
        if (data.size < 8) return
        val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val vendorLen = bb.int.toLong() and 0xFFFFFFFFL
        if (vendorLen + 8L > data.size.toLong()) return
        bb.position((4L + vendorLen).toInt())
        val count = bb.int
        if (count < 0 || count > 10_000) return
        for (i in 0 until count) {
            if (bb.remaining() < 4) break
            val len = bb.int
            if (len < 0 || len > bb.remaining()) break
            val bytes = ByteArray(len)
            bb.get(bytes)
            val entry = String(bytes, StandardCharsets.UTF_8)
            val eq = entry.indexOf('=')
            if (eq > 0) {
                val key = entry.substring(0, eq).trim()
                val value = entry.substring(eq + 1).trim()
                builder.applyVorbisTag(key, value)
            }
        }
    }

    private class TagBuilder {
        val artists: MutableList<String> = mutableListOf()
        val titles: MutableList<String> = mutableListOf()
        val albums: MutableList<String> = mutableListOf()
        var albumArtist: String = ""
        var trackNumber: String = ""
        var releaseMbid: String = ""
        val artistMbids: MutableList<String> = mutableListOf()
        var recordingMbid: String = ""
        var releaseTrackMbid: String = ""
        var releaseGroupMbid: String = ""
        val genres = mutableListOf<String>()
        var composer: String = ""

        fun applyCustomTag(desc: String, value: String) {
            when (desc.lowercase(Locale.US).replace('_', ' ').trim()) {
                "musicbrainz album id" -> {
                    val u = extractFirstUuid(value)
                    if (u.isNotEmpty()) releaseMbid = u
                }
                "musicbrainz artist id" -> {
                    artistMbids.addAll(extractUuids(value))
                }
                "musicbrainz track id", "musicbrainz recording id" -> {
                    val u = extractFirstUuid(value)
                    if (u.isNotEmpty() && recordingMbid.isEmpty()) recordingMbid = u
                }
                "musicbrainz release track id" -> {
                    val u = extractFirstUuid(value)
                    if (u.isNotEmpty()) releaseTrackMbid = u
                }
                "musicbrainz release group id" -> {
                    val u = extractFirstUuid(value)
                    if (u.isNotEmpty()) releaseGroupMbid = u
                }
            }
        }

        fun applyVorbisTag(key: String, value: String) {
            when (key.uppercase(Locale.US)) {
                "ARTIST" -> if (value.isNotBlank()) artists.add(value.trim())
                "TITLE" -> if (value.isNotBlank()) titles.add(value.trim())
                "ALBUM" -> if (value.isNotBlank()) albums.add(value.trim())
                "ALBUMARTIST", "ALBUM ARTIST" -> if (albumArtist.isEmpty()) albumArtist = value.trim()
                "TRACKNUMBER" -> if (trackNumber.isEmpty()) trackNumber = value.trim()
                "GENRE" -> if (value.isNotBlank()) genres.add(value.trim())
                "COMPOSER" -> if (composer.isEmpty() && value.isNotBlank()) composer = value.trim()
                "MUSICBRAINZ_ALBUMID" -> {
                    val u = extractFirstUuid(value)
                    if (u.isNotEmpty()) releaseMbid = u
                }
                "MUSICBRAINZ_ARTISTID" -> artistMbids.addAll(extractUuids(value))
                "MUSICBRAINZ_TRACKID", "MUSICBRAINZ_RECORDINGID" -> {
                    val u = extractFirstUuid(value)
                    if (u.isNotEmpty()) recordingMbid = u
                }
                "MUSICBRAINZ_RELEASETRACKID" -> {
                    val u = extractFirstUuid(value)
                    if (u.isNotEmpty()) releaseTrackMbid = u
                }
                "MUSICBRAINZ_RELEASEGROUPID" -> {
                    val u = extractFirstUuid(value)
                    if (u.isNotEmpty()) releaseGroupMbid = u
                }
            }
        }

        fun build(): AudioTags {
            val distinctArtists = artists.distinct()
            return AudioTags(
                artist = distinctArtists.joinToString(", "),
                title = titles.distinct().joinToString(" / "),
                album = albums.distinct().joinToString(" / "),
                albumArtist = albumArtist.trim(),
                trackNumber = trackNumber.trim(),
                releaseMbid = releaseMbid,
                artistMbids = artistMbids.distinct(),
                recordingMbid = recordingMbid,
                releaseTrackMbid = releaseTrackMbid,
                releaseGroupMbid = releaseGroupMbid,
                genres = genres.distinct(),
                artistsList = distinctArtists,
                composer = composer,
            )
        }
    }
}
