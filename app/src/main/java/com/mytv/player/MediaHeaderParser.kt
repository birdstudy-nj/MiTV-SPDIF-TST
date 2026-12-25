package com.mytv.player

import java.nio.charset.StandardCharsets
import java.util.Locale

data class ParsedAudioTrack(
    val index: Int,
    val name: String,
    val language: String,
    val codec: String,
    val channels: Int
) {
    fun displayLabel(orderOneBased: Int): String {
        val parts = mutableListOf<String>()
        val langLabel = MediaHeaderParser.friendlyLanguage(language)
        if (name.isNotBlank()) {
            parts.add(name)
            if (langLabel.isNotBlank() && !name.contains(langLabel, ignoreCase = true)) {
                parts.add(langLabel)
            }
        } else if (langLabel.isNotBlank()) {
            parts.add(langLabel)
        } else {
            parts.add("音轨 $orderOneBased")
        }

        val fmt = buildString {
            if (codec.isNotBlank()) append(codec)
            val ch = MediaHeaderParser.friendlyChannels(channels)
            if (ch.isNotBlank()) {
                if (isNotEmpty()) append(" ")
                append(ch)
            }
        }
        if (fmt.isNotBlank()) parts.add(fmt)
        return parts.joinToString(" · ")
    }
}

data class ParsedSubtitleTrack(
    val index: Int,
    val trackNumber: Int,      // MKV TrackNumber 或 MP4 trak 序号
    val name: String,
    val language: String,
    val codec: String,         // "SRT" / "ASS" / "SSA" / "PGS" / "VOBSUB" / "TX3G"
    val codecId: String,
    val codecPrivate: String = "",
    val compAlgo: Int = -1,    // -1=无压缩, 0=Zlib, 3=HeaderStripping
    val compSettings: ByteArray = ByteArray(0),
    val isGraphic: Boolean = false
) {
    fun displayLabel(orderOneBased: Int): String {
        val parts = mutableListOf<String>()
        val langLabel = MediaHeaderParser.friendlyLanguage(language)
        if (name.isNotBlank()) {
            parts.add(name)
            if (langLabel.isNotBlank() && !name.contains(langLabel, ignoreCase = true)) {
                parts.add(langLabel)
            }
        } else if (langLabel.isNotBlank()) {
            parts.add(langLabel)
        } else {
            parts.add("内嵌字幕 $orderOneBased")
        }
        if (codec.isNotBlank()) parts.add(codec)
        if (isGraphic) parts.add("图形字幕")
        return parts.joinToString(" · ")
    }
}

data class MediaHeaderInfo(
    val videoCodec: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val timecodeScale: Long = 1_000_000L,
    val audioTracks: List<ParsedAudioTrack> = emptyList(),
    val subtitleTracks: List<ParsedSubtitleTrack> = emptyList()
)

object MediaHeaderParser {

    fun parse(source: MediaSource, filePath: String, fileName: String): MediaHeaderInfo {
        val ext = MediaFormats.extOf(fileName)
        var stream: RandomAccessStream? = null
        return try {
            stream = source.openRandomAccess(filePath)
            when (ext) {
                "mkv", "webm", "mka" -> parseMkv(stream)
                "mp4", "m4v", "mov" -> parseMp4(stream)
                else -> MediaHeaderInfo()
            }
        } catch (_: Exception) {
            MediaHeaderInfo()
        } finally {
            try { stream?.close() } catch (_: Exception) {}
        }
    }

    // ==================== MKV (EBML) 解析 ====================

    private class BufferedReader(
        private val stream: RandomAccessStream,
        private val maxScanBytes: Long
    ) {
        private val buf = ByteArray(64 * 1024)
        private var bufStartPos = 0L
        private var bufLen = 0
        var pos = 0L
            private set
        val totalLength = stream.length()

        fun seek(newPos: Long) {
            pos = newPos
            if (newPos < bufStartPos || newPos >= bufStartPos + bufLen) {
                bufLen = 0
            }
        }

        private fun ensureAvailable(): Boolean {
            if (pos >= totalLength || pos >= maxScanBytes) return false
            if (pos >= bufStartPos && pos < bufStartPos + bufLen) return true
            stream.seek(pos)
            bufStartPos = pos
            val toRead = minOf(buf.size.toLong(), totalLength - pos).toInt()
            var got = 0
            while (got < toRead) {
                val n = stream.read(buf, got, toRead - got)
                if (n <= 0) break
                got += n
            }
            bufLen = got
            return bufLen > 0
        }

        fun readByte(): Int {
            if (!ensureAvailable()) return -1
            val b = buf[(pos - bufStartPos).toInt()].toInt() and 0xFF
            pos++
            return b
        }

        fun readBytes(len: Int): ByteArray? {
            if (len < 0 || len > 512 * 1024) return null
            val out = ByteArray(len)
            for (i in 0 until len) {
                val b = readByte()
                if (b < 0) return null
                out[i] = b.toByte()
            }
            return out
        }

        fun readUInt(len: Int): Long {
            if (len <= 0 || len > 8) return 0L
            var v = 0L
            for (i in 0 until len) {
                val b = readByte()
                if (b < 0) return v
                v = (v shl 8) or b.toLong()
            }
            return v
        }

        fun readEbmlId(): Long {
            val first = readByte()
            if (first < 0) return -1L
            var mask = 0x80
            var len = 1
            while (len <= 4 && (first and mask) == 0) {
                mask = mask shr 1
                len++
            }
            if (len > 4) return -1L
            var id = first.toLong()
            for (i in 1 until len) {
                val b = readByte()
                if (b < 0) return -1L
                id = (id shl 8) or b.toLong()
            }
            return id
        }

        fun readEbmlSize(): Long {
            val first = readByte()
            if (first < 0) return -2L
            var mask = 0x80
            var len = 1
            while (len <= 8 && (first and mask) == 0) {
                mask = mask shr 1
                len++
            }
            if (len > 8) return -2L
            var value = (first and (mask - 1)).toLong()
            for (i in 1 until len) {
                val b = readByte()
                if (b < 0) return -2L
                value = (value shl 8) or b.toLong()
            }
            val allOnes = (1L shl (7 * len)) - 1L
            return if (value == allOnes) -1L else value
        }
    }

    private fun parseMkv(stream: RandomAccessStream): MediaHeaderInfo {
        val scanLimit = minOf(stream.length(), 4L * 1024 * 1024)
        val reader = BufferedReader(stream, scanLimit)

        val firstId = reader.readEbmlId()
        if (firstId != 0x1A45DFA3L) return MediaHeaderInfo()
        val ebmlSize = reader.readEbmlSize()
        if (ebmlSize < 0) return MediaHeaderInfo()
        reader.seek(reader.pos + ebmlSize)

        var videoCodec = ""
        var videoW = 0
        var videoH = 0
        var timecodeScale = 1_000_000L
        val audioTracks = mutableListOf<ParsedAudioTrack>()
        val subtitleTracks = mutableListOf<ParsedSubtitleTrack>()
        var gotTracks = false
        var gotInfo = false

        while (reader.pos < scanLimit) {
            val id = reader.readEbmlId()
            if (id < 0) break
            val size = reader.readEbmlSize()
            if (size == -2L) break

            if (id == 0x18538067L) { // Segment
                val segEnd = if (size < 0) scanLimit else minOf(scanLimit, reader.pos + size)
                while (reader.pos < segEnd) {
                    val childId = reader.readEbmlId()
                    if (childId < 0) break
                    val childSize = reader.readEbmlSize()
                    if (childSize == -2L) break

                    if (childId == 0x1F43B675L) break // Cluster 开始，头部结束
                    val nextPos = if (childSize < 0) segEnd else reader.pos + childSize

                    if (childId == 0x1549A966L && childSize > 0) { // Info
                        timecodeScale = parseMkvInfo(reader, minOf(segEnd, nextPos))
                        gotInfo = true
                    } else if (childId == 0x1654AE6BL && childSize > 0) { // Tracks
                        parseMkvTracks(reader, minOf(segEnd, nextPos)) { vCodec, w, h, audio, sub ->
                            if (vCodec.isNotBlank() && videoCodec.isBlank()) videoCodec = vCodec
                            if (w > 0 && videoW == 0) videoW = w
                            if (h > 0 && videoH == 0) videoH = h
                            if (audio != null) audioTracks.add(audio)
                            if (sub != null) subtitleTracks.add(sub)
                        }
                        gotTracks = true
                    }

                    if (gotTracks && gotInfo) break
                    if (nextPos <= reader.pos) break
                    reader.seek(nextPos)
                }
                break
            } else {
                if (size < 0) break
                val nextPos = reader.pos + size
                if (nextPos <= reader.pos) break
                reader.seek(nextPos)
            }
        }

        return MediaHeaderInfo(videoCodec, videoW, videoH, timecodeScale, audioTracks, subtitleTracks)
    }

    private fun parseMkvInfo(reader: BufferedReader, endPos: Long): Long {
        var scale = 1_000_000L
        while (reader.pos < endPos) {
            val id = reader.readEbmlId()
            if (id < 0) break
            val size = reader.readEbmlSize()
            if (size < 0) break
            val next = minOf(endPos, reader.pos + size)
            if (id == 0x2AD7B1L && size in 1..8) { // TimecodeScale
                val v = reader.readUInt(size.toInt())
                if (v > 0) scale = v
            }
            reader.seek(next)
        }
        return scale
    }

    private fun parseMkvTracks(
        reader: BufferedReader,
        tracksEnd: Long,
        onTrack: (
            videoCodec: String,
            w: Int,
            h: Int,
            audio: ParsedAudioTrack?,
            sub: ParsedSubtitleTrack?
        ) -> Unit
    ) {
        var audioOrdinal = 0
        var subOrdinal = 0
        while (reader.pos < tracksEnd) {
            val id = reader.readEbmlId()
            if (id < 0) break
            val size = reader.readEbmlSize()
            if (size < 0) break
            val entryEnd = minOf(tracksEnd, reader.pos + size)
            if (id == 0xAEL) { // TrackEntry
                var trackType = 0
                var trackNumber = 0
                var name = ""
                var lang = ""
                var codecId = ""
                var codecPrivateBytes: ByteArray? = null
                var channels = 0
                var w = 0
                var h = 0
                var compAlgo = -1
                var compSettings = ByteArray(0)

                while (reader.pos < entryEnd) {
                    val fId = reader.readEbmlId()
                    if (fId < 0) break
                    val fSize = reader.readEbmlSize()
                    if (fSize < 0) break
                    val fEnd = minOf(entryEnd, reader.pos + fSize)

                    when (fId) {
                        0xD7L -> trackNumber = reader.readUInt(fSize.toInt()).toInt()
                        0x83L -> trackType = reader.readUInt(fSize.toInt()).toInt()
                        0x536EL -> {
                            val bytes = reader.readBytes(fSize.toInt())
                            if (bytes != null) name = String(bytes, StandardCharsets.UTF_8).trim('\u0000', ' ')
                        }
                        0x22B59CL -> {
                            val bytes = reader.readBytes(fSize.toInt())
                            if (bytes != null && lang.isBlank()) {
                                lang = String(bytes, StandardCharsets.US_ASCII).trim('\u0000', ' ')
                            }
                        }
                        0x22B59DL -> {
                            val bytes = reader.readBytes(fSize.toInt())
                            if (bytes != null) {
                                lang = String(bytes, StandardCharsets.US_ASCII).trim('\u0000', ' ')
                            }
                        }
                        0x86L -> {
                            val bytes = reader.readBytes(fSize.toInt())
                            if (bytes != null) codecId = String(bytes, StandardCharsets.US_ASCII).trim('\u0000', ' ')
                        }
                        0x63A2L -> { // CodecPrivate (ASS/SSA 样式表头)
                            if (fSize in 1..(256 * 1024)) {
                                codecPrivateBytes = reader.readBytes(fSize.toInt())
                            }
                        }
                        0x6D80L -> { // ContentEncodings
                            val enc = parseContentEncodings(reader, fEnd)
                            compAlgo = enc.first
                            compSettings = enc.second
                        }
                        0xE0L -> { // Video
                            while (reader.pos < fEnd) {
                                val vId = reader.readEbmlId()
                                if (vId < 0) break
                                val vSize = reader.readEbmlSize()
                                if (vSize < 0) break
                                val vEnd = minOf(fEnd, reader.pos + vSize)
                                when (vId) {
                                    0xB0L -> w = reader.readUInt(vSize.toInt()).toInt()
                                    0xBAL -> h = reader.readUInt(vSize.toInt()).toInt()
                                }
                                reader.seek(vEnd)
                            }
                        }
                        0xE1L -> { // Audio
                            while (reader.pos < fEnd) {
                                val aId = reader.readEbmlId()
                                if (aId < 0) break
                                val aSize = reader.readEbmlSize()
                                if (aSize < 0) break
                                val aEnd = minOf(fEnd, reader.pos + aSize)
                                if (aId == 0x9FL) {
                                    channels = reader.readUInt(aSize.toInt()).toInt()
                                }
                                reader.seek(aEnd)
                            }
                        }
                    }
                    reader.seek(fEnd)
                }

                when (trackType) {
                    1 -> onTrack(friendlyMkvCodec(codecId), w, h, null, null)
                    2 -> onTrack(
                        "", 0, 0,
                        ParsedAudioTrack(
                            index = audioOrdinal++,
                            name = name,
                            language = lang,
                            codec = friendlyMkvCodec(codecId),
                            channels = channels
                        ),
                        null
                    )
                    17 -> { // Subtitle
                        val (subCodec, isGraphic) = friendlyMkvSubtitleCodec(codecId)
                        val privStr = if (!isGraphic && codecPrivateBytes != null) {
                            SmartCharsetDecoder.decode(codecPrivateBytes)
                        } else ""
                        onTrack(
                            "", 0, 0, null,
                            ParsedSubtitleTrack(
                                index = subOrdinal++,
                                trackNumber = trackNumber,
                                name = name,
                                language = lang,
                                codec = subCodec,
                                codecId = codecId,
                                codecPrivate = privStr,
                                compAlgo = compAlgo,
                                compSettings = compSettings,
                                isGraphic = isGraphic
                            )
                        )
                    }
                }
            }
            reader.seek(entryEnd)
        }
    }

    private fun parseContentEncodings(reader: BufferedReader, endPos: Long): Pair<Int, ByteArray> {
        var algo = -1
        var settings = ByteArray(0)
        while (reader.pos < endPos) {
            val id = reader.readEbmlId()
            if (id < 0) break
            val size = reader.readEbmlSize()
            if (size < 0) break
            val next = minOf(endPos, reader.pos + size)
            if (id == 0x6240L) { // ContentEncoding
                while (reader.pos < next) {
                    val eId = reader.readEbmlId()
                    if (eId < 0) break
                    val eSize = reader.readEbmlSize()
                    if (eSize < 0) break
                    val eNext = minOf(next, reader.pos + eSize)
                    if (eId == 0x5034L) { // ContentCompression
                        algo = 0 // MKV 规范默认算法为 0 (zlib)
                        while (reader.pos < eNext) {
                            val cId = reader.readEbmlId()
                            if (cId < 0) break
                            val cSize = reader.readEbmlSize()
                            if (cSize < 0) break
                            val cNext = minOf(eNext, reader.pos + cSize)
                            when (cId) {
                                0x4254L -> algo = reader.readUInt(cSize.toInt()).toInt()
                                0x4255L -> settings = reader.readBytes(cSize.toInt()) ?: ByteArray(0)
                            }
                            reader.seek(cNext)
                        }
                    }
                    reader.seek(eNext)
                }
            }
            reader.seek(next)
        }
        return algo to settings
    }

    // ==================== MP4 (ISOBMFF) 解析 ====================

    private fun parseMp4(stream: RandomAccessStream): MediaHeaderInfo {
        val total = stream.length()
        var pos = 0L
        val hdr = ByteArray(16)
        var moovStart = -1L
        var moovEnd = -1L

        var safety = 0
        while (pos + 8 <= total && safety++ < 64) {
            stream.seek(pos)
            if (readFully(stream, hdr, 8) < 8) break
            var boxSize = readUInt32(hdr, 0)
            val boxType = String(hdr, 4, 4, StandardCharsets.US_ASCII)
            var headerLen = 8L
            if (boxSize == 1L && pos + 16 <= total) {
                if (readFully(stream, hdr, 8) < 8) break
                boxSize = readUInt64(hdr, 0)
                headerLen = 16L
            } else if (boxSize == 0L) {
                boxSize = total - pos
            }
            if (boxSize < headerLen) break
            if (boxType == "moov") {
                moovStart = pos + headerLen
                moovEnd = minOf(total, pos + boxSize)
                break
            }
            pos += boxSize
        }

        if (moovStart < 0 || moovEnd - moovStart <= 0 || moovEnd - moovStart > 8L * 1024 * 1024) {
            return MediaHeaderInfo()
        }

        val moovLen = (moovEnd - moovStart).toInt()
        val moov = ByteArray(moovLen)
        stream.seek(moovStart)
        if (readFully(stream, moov, moovLen) < moovLen) return MediaHeaderInfo()

        var videoCodec = ""
        var videoW = 0
        var videoH = 0
        val audioTracks = mutableListOf<ParsedAudioTrack>()
        val subtitleTracks = mutableListOf<ParsedSubtitleTrack>()
        var trakOrdinal = 0

        walkMp4Boxes(moov, 0, moovLen) { type, start, end ->
            if (type == "trak") {
                val curTrakNum = ++trakOrdinal
                var handler = ""
                var handlerName = ""
                var lang = ""
                var codecFourCc = ""
                var channels = 0
                var w = 0
                var h = 0

                walkMp4Boxes(moov, start, end) { t1, s1, e1 ->
                    if (t1 == "mdia") {
                        walkMp4Boxes(moov, s1, e1) { t2, s2, e2 ->
                            when (t2) {
                                "mdhd" -> {
                                    if (e2 - s2 >= 22) {
                                        val ver = moov[s2].toInt() and 0xFF
                                        val langOff = if (ver == 1) s2 + 32 else s2 + 20
                                        if (langOff + 2 <= e2) {
                                            val packed = ((moov[langOff].toInt() and 0xFF) shl 8) or
                                                (moov[langOff + 1].toInt() and 0xFF)
                                            lang = decodeMp4Lang(packed)
                                        }
                                    }
                                }
                                "hdlr" -> {
                                    if (e2 - s2 >= 12) {
                                        handler = String(moov, s2 + 8, 4, StandardCharsets.US_ASCII)
                                        if (e2 - s2 > 24) {
                                            val rawName = String(moov, s2 + 24, e2 - (s2 + 24), StandardCharsets.UTF_8)
                                                .trim('\u0000', ' ')
                                            if (rawName.isNotBlank() &&
                                                !rawName.equals("SoundHandler", true) &&
                                                !rawName.equals("VideoHandler", true) &&
                                                !rawName.equals("SubtitleHandler", true)
                                            ) {
                                                handlerName = rawName
                                            }
                                        }
                                    }
                                }
                                "minf" -> {
                                    walkMp4Boxes(moov, s2, e2) { t3, s3, e3 ->
                                        if (t3 == "stbl") {
                                            walkMp4Boxes(moov, s3, e3) { t4, s4, e4 ->
                                                if (t4 == "stsd" && e4 - s4 >= 16) {
                                                    val entryStart = s4 + 8
                                                    if (entryStart + 8 <= e4) {
                                                        codecFourCc = String(moov, entryStart + 4, 4, StandardCharsets.US_ASCII)
                                                        if (handler == "soun" && entryStart + 26 <= e4) {
                                                            channels = ((moov[entryStart + 24].toInt() and 0xFF) shl 8) or
                                                                (moov[entryStart + 25].toInt() and 0xFF)
                                                        } else if (handler == "vide" && entryStart + 36 <= e4) {
                                                            w = ((moov[entryStart + 32].toInt() and 0xFF) shl 8) or
                                                                (moov[entryStart + 33].toInt() and 0xFF)
                                                            h = ((moov[entryStart + 34].toInt() and 0xFF) shl 8) or
                                                                (moov[entryStart + 35].toInt() and 0xFF)
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                when (handler) {
                    "vide" -> if (videoCodec.isBlank()) {
                        videoCodec = friendlyMp4Codec(codecFourCc)
                        videoW = w
                        videoH = h
                    }
                    "soun" -> audioTracks.add(
                        ParsedAudioTrack(
                            index = audioTracks.size,
                            name = handlerName,
                            language = lang,
                            codec = friendlyMp4Codec(codecFourCc),
                            channels = channels
                        )
                    )
                    "sbtl", "text", "subt" -> {
                        val low = codecFourCc.lowercase(Locale.ROOT)
                        val isGraphic = low == "mp4s" || low == "subp"
                        subtitleTracks.add(
                            ParsedSubtitleTrack(
                                index = subtitleTracks.size,
                                trackNumber = curTrakNum,
                                name = handlerName,
                                language = lang,
                                codec = if (low == "wvtt") "VTT" else "TX3G",
                                codecId = codecFourCc,
                                isGraphic = isGraphic
                            )
                        )
                    }
                }
            }
        }

        return MediaHeaderInfo(videoCodec, videoW, videoH, 1_000_000L, audioTracks, subtitleTracks)
    }

    private fun walkMp4Boxes(
        data: ByteArray,
        start: Int,
        end: Int,
        onBox: (type: String, payloadStart: Int, boxEnd: Int) -> Unit
    ) {
        var p = start
        while (p + 8 <= end) {
            val size = readUInt32(data, p).toInt()
            if (size < 8 || p + size > end) break
            val type = String(data, p + 4, 4, StandardCharsets.US_ASCII)
            onBox(type, p + 8, p + size)
            p += size
        }
    }

    private fun decodeMp4Lang(packed: Int): String {
        val c1 = ((packed shr 10) and 0x1F) + 0x60
        val c2 = ((packed shr 5) and 0x1F) + 0x60
        val c3 = (packed and 0x1F) + 0x60
        return if (c1 in 97..122 && c2 in 97..122 && c3 in 97..122) {
            String(charArrayOf(c1.toChar(), c2.toChar(), c3.toChar()))
        } else ""
    }

    private fun readFully(stream: RandomAccessStream, buf: ByteArray, len: Int): Int {
        var got = 0
        while (got < len) {
            val n = stream.read(buf, got, len - got)
            if (n <= 0) break
            got += n
        }
        return got
    }

    private fun readUInt32(b: ByteArray, off: Int): Long {
        return ((b[off].toLong() and 0xFF) shl 24) or
            ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or
            (b[off + 3].toLong() and 0xFF)
    }

    private fun readUInt64(b: ByteArray, off: Int): Long {
        return (readUInt32(b, off) shl 32) or readUInt32(b, off + 4)
    }

    private fun friendlyMkvCodec(codecId: String): String {
        val u = codecId.uppercase(Locale.ROOT)
        return when {
            u.contains("HEVC") || u.contains("H265") -> "HEVC"
            u.contains("AVC") || u.contains("H264") -> "H.264"
            u.contains("AV1") -> "AV1"
            u.contains("VP9") -> "VP9"
            u.contains("MPEG2") -> "MPEG-2"
            u.contains("TRUEHD") -> "TrueHD"
            u.contains("EAC3") -> "E-AC3"
            u.contains("AC3") -> "AC3"
            u.contains("DTS") -> "DTS"
            u.contains("AAC") -> "AAC"
            u.contains("FLAC") -> "FLAC"
            u.contains("OPUS") -> "Opus"
            u.contains("PCM") -> "PCM"
            u.contains("MPEG/L3") -> "MP3"
            else -> codecId.removePrefix("A_").removePrefix("V_")
        }
    }

    private fun friendlyMkvSubtitleCodec(codecId: String): Pair<String, Boolean> {
        val u = codecId.uppercase(Locale.ROOT)
        return when {
            u.contains("ASS") -> "ASS" to false
            u.contains("SSA") -> "SSA" to false
            u.contains("UTF8") || u.contains("ASCII") -> "SRT" to false
            u.contains("WEBVTT") -> "VTT" to false
            u.contains("PGS") -> "PGS" to true
            u.contains("VOBSUB") -> "VobSub" to true
            else -> u.removePrefix("S_") to false
        }
    }

    private fun friendlyMp4Codec(fourCc: String): String {
        return when (fourCc.lowercase(Locale.ROOT)) {
            "hvc1", "hev1" -> "HEVC"
            "avc1", "avc3" -> "H.264"
            "av01" -> "AV1"
            "vp09" -> "VP9"
            "ac-3" -> "AC3"
            "ec-3" -> "E-AC3"
            "mlpa" -> "TrueHD"
            "dtsc", "dtsh", "dtsl", "dtse" -> "DTS"
            "mp4a" -> "AAC"
            "flac" -> "FLAC"
            "opus" -> "Opus"
            else -> fourCc.uppercase(Locale.ROOT)
        }
    }

    fun friendlyLanguage(code: String): String {
        val low = code.lowercase(Locale.ROOT).substringBefore("-")
        return when (low) {
            "chi", "zho", "zh", "cmn" -> "中文"
            "yue" -> "粤语"
            "eng", "en" -> "英语"
            "jpn", "ja" -> "日语"
            "kor", "ko" -> "韩语"
            "fre", "fra", "fr" -> "法语"
            "ger", "deu", "de" -> "德语"
            "spa", "es" -> "西语"
            "rus", "ru" -> "俄语"
            "ita", "it" -> "意语"
            "tha", "th" -> "泰语"
            "und", "" -> ""
            else -> code.uppercase(Locale.ROOT)
        }
    }

    fun friendlyChannels(channels: Int): String {
        return when (channels) {
            1 -> "1.0"
            2 -> "2.0"
            6 -> "5.1"
            8 -> "7.1"
            in 3..16 -> "${channels}声道"
            else -> ""
        }
    }
}
