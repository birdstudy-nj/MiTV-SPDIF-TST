package com.mytv.player

import android.content.Context
import android.graphics.Color
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.Inflater

data class SubtitleSpan(
    val text: String,
    val colorOverride: Int? = null,
    val relativeScale: Float = 1.0f // 相对基准字号的比例，还原 ASS 中文大/英文小
)

data class SubtitleLine(
    val spans: List<SubtitleSpan>
)

data class SubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val lines: List<SubtitleLine>,
    val alignTop: Boolean = false
)

enum class SubtitleSourceKind {
    OFF,
    EXTERNAL,
    EMBEDDED_LOCAL,
    EMBEDDED_SMB_LIVE,
    EMBEDDED_GRAPHIC_UNSUPPORTED
}

data class SubtitleTrackOption(
    val id: String,
    val label: String,
    val kind: SubtitleSourceKind,
    val externalPath: String = "",
    val externalName: String = "",
    val embeddedTrack: ParsedSubtitleTrack? = null
)

object SmartCharsetDecoder {
    fun decode(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        // 1. BOM 探测
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, StandardCharsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE)
        }
        // 2. 严格 UTF-8 校验
        try {
            val decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            return decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
        }
        // 3. 回退 GB18030 / GBK（兼容老字幕组中文字幕）
        for (csName in listOf("GB18030", "GBK", "Big5")) {
            if (Charset.isSupported(csName)) {
                return String(bytes, Charset.forName(csName))
            }
        }
        return String(bytes, StandardCharsets.UTF_8)
    }
}

// ==================== SRT / WebVTT 解析器 ====================

object SrtParser {
    private val TIME_LINE_REGEX = Regex(
        """(\d{1,2}:)?(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*(\d{1,2}:)?(\d{2}):(\d{2})[,.](\d{1,3})"""
    )
    private val FONT_COLOR_REGEX = Regex("""<font[^>]*color\s*=\s*["']?#?([0-9a-fA-F]{6})["']?[^>]*>""", RegexOption.IGNORE_CASE)
    private val HTML_TAG_REGEX = Regex("""<[^>]+>""")
    private val BRACE_TAG_REGEX = Regex("""\{[^}]*}""")

    fun parse(rawText: String): List<SubtitleCue> {
        val text = rawText.replace("\r\n", "\n").replace("\r", "\n")
        val blocks = text.split(Regex("\n\\s*\n"))
        val cues = mutableListOf<SubtitleCue>()

        for (block in blocks) {
            val lines = block.trim().split("\n").map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) continue
            val timeIdx = lines.indexOfFirst { TIME_LINE_REGEX.containsMatchIn(it) }
            if (timeIdx < 0) continue

            val match = TIME_LINE_REGEX.find(lines[timeIdx]) ?: continue
            val startMs = parseTime(match.groupValues[1], match.groupValues[2], match.groupValues[3], match.groupValues[4])
            val endMs = parseTime(match.groupValues[5], match.groupValues[6], match.groupValues[7], match.groupValues[8])
            if (endMs <= startMs) continue

            val bodyLines = lines.drop(timeIdx + 1)
            val parsedLines = parsePlainOrHtmlLines(bodyLines)
            if (parsedLines.isNotEmpty()) {
                cues.add(SubtitleCue(startMs, endMs, parsedLines))
            }
        }
        return cues.sortedBy { it.startMs }
    }

    fun parseSingleBlock(text: String, startMs: Long, endMs: Long): SubtitleCue? {
        val rawLines = text.replace("\r\n", "\n").replace("\r", "\n")
            .split("\n").map { it.trim() }.filter { it.isNotEmpty() }
        val lines = parsePlainOrHtmlLines(rawLines)
        return if (lines.isEmpty()) null else SubtitleCue(startMs, endMs, lines)
    }

    private fun parsePlainOrHtmlLines(rawLines: List<String>): List<SubtitleLine> {
        val out = mutableListOf<SubtitleLine>()
        for (raw in rawLines) {
            val colorHex = FONT_COLOR_REGEX.find(raw)?.groupValues?.getOrNull(1)
            val color = colorHex?.let {
                try { Color.parseColor("#$it") } catch (_: Exception) { null }
            }
            val cleaned = raw
                .replace(HTML_TAG_REGEX, "")
                .replace(BRACE_TAG_REGEX, "")
                .trim()
            if (cleaned.isNotEmpty()) {
                out.add(SubtitleLine(listOf(SubtitleSpan(cleaned, colorOverride = color, relativeScale = 1.0f))))
            }
        }
        return out
    }

    private fun parseTime(hGroup: String, mStr: String, sStr: String, msStr: String): Long {
        val h = hGroup.removeSuffix(":").toLongOrNull() ?: 0L
        val m = mStr.toLongOrNull() ?: 0L
        val s = sStr.toLongOrNull() ?: 0L
        val ms = when (msStr.length) {
            1 -> (msStr.toLongOrNull() ?: 0L) * 100L
            2 -> (msStr.toLongOrNull() ?: 0L) * 10L
            else -> msStr.take(3).toLongOrNull() ?: 0L
        }
        return ((h * 3600L) + (m * 60L) + s) * 1000L + ms
    }
}

// ==================== 轻量 ASS / SSA 解析器（保留字号与颜色差异） ====================

data class AssStyleDef(
    val name: String,
    val fontSize: Float,
    val primaryColor: Int?,
    val alignTop: Boolean
)

data class AssStyleSheet(
    val playResY: Float = 720f,
    val baseFontSize: Float = 42f,
    val styles: Map<String, AssStyleDef> = emptyMap(),
    val eventFields: List<String> = emptyList()
)

object AssParser {
    private val ASS_TIME_REGEX = Regex("""(\d+):(\d{2}):(\d{2})[.:](\d{2,3})""")
    private val TAG_BLOCK_REGEX = Regex("""\{([^}]*)}""")
    private val FS_TAG_REGEX = Regex("""\\fs(\d+(?:\.\d+)?)""")
    private val COLOR_TAG_REGEX = Regex("""\\(?:1?c)&?H?([0-9a-fA-F]{6,8})&?""")
    private val ALIGN_TAG_REGEX = Regex("""\\an(\d)""")
    private val DRAW_TAG_REGEX = Regex("""\\p[1-9]""")
    private val POS_TAG_REGEX = Regex("""\\(?:pos|move)\(""")

    fun parseHeader(headerText: String): AssStyleSheet {
        val lines = headerText.replace("\r\n", "\n").replace("\r", "\n").split("\n")
        var playResY = 0f
        var section = ""
        var styleFormat = listOf<String>()
        var eventFormat = listOf<String>()
        val styles = mutableMapOf<String, AssStyleDef>()

        for (raw in lines) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith(";")) continue
            if (line.startsWith("[") && line.endsWith("]")) {
                section = line.lowercase(Locale.ROOT)
                continue
            }
            when {
                section.contains("script info") -> {
                    if (line.startsWith("PlayResY:", true)) {
                        playResY = line.substringAfter(":").trim().toFloatOrNull() ?: 0f
                    }
                }
                section.contains("styles") -> {
                    if (line.startsWith("Format:", true)) {
                        styleFormat = line.substringAfter(":").split(",").map { it.trim().lowercase(Locale.ROOT) }
                    } else if (line.startsWith("Style:", true)) {
                        val vals = line.substringAfter(":").split(",").map { it.trim() }
                        val idxName = styleFormat.indexOf("name").takeIf { it >= 0 } ?: 0
                        val idxSize = styleFormat.indexOf("fontsize").takeIf { it >= 0 } ?: 2
                        val idxColor = styleFormat.indexOf("primarycolour").takeIf { it >= 0 } ?: 3
                        val idxAlign = styleFormat.indexOf("alignment").takeIf { it >= 0 } ?: 18

                        val name = vals.getOrNull(idxName)?.trimStart('*') ?: continue
                        val fSize = vals.getOrNull(idxSize)?.toFloatOrNull() ?: 36f
                        val pColor = vals.getOrNull(idxColor)?.let { parseAssColor(it) }
                        val alignVal = vals.getOrNull(idxAlign)?.toIntOrNull() ?: 2
                        val isTop = alignVal in 7..9
                        styles[name.lowercase(Locale.ROOT)] = AssStyleDef(name, fSize, pColor, isTop)
                    }
                }
                section.contains("events") -> {
                    if (line.startsWith("Format:", true)) {
                        eventFormat = line.substringAfter(":").split(",").map { it.trim().lowercase(Locale.ROOT) }
                    }
                }
            }
        }

        // 以默认样式或最大常见对白样式作为基准字号，从而精准映射相对缩放（中大英小）
        val defaultStyle = styles["default"] ?: styles["chs"] ?: styles["cn"] ?: styles.values.maxByOrNull { it.fontSize }
        val baseSize = (defaultStyle?.fontSize ?: if (playResY > 0f) playResY * 0.055f else 40f).coerceAtLeast(12f)
        return AssStyleSheet(
            playResY = if (playResY > 0f) playResY else 720f,
            baseFontSize = baseSize,
            styles = styles,
            eventFields = eventFormat
        )
    }

    fun parseFullFile(rawText: String): List<SubtitleCue> {
        val sheet = parseHeader(rawText)
        val lines = rawText.replace("\r\n", "\n").replace("\r", "\n").split("\n")
        val cues = mutableListOf<SubtitleCue>()

        val fields = sheet.eventFields.ifEmpty {
            listOf("layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text")
        }
        val idxStart = fields.indexOf("start").takeIf { it >= 0 } ?: 1
        val idxEnd = fields.indexOf("end").takeIf { it >= 0 } ?: 2
        val idxStyle = fields.indexOf("style").takeIf { it >= 0 } ?: 3
        val idxText = fields.indexOf("text").takeIf { it >= 0 } ?: (fields.size - 1)

        for (raw in lines) {
            val line = raw.trim()
            if (!line.startsWith("Dialogue:", true)) continue
            val content = line.substringAfter(":").trimStart()
            val parts = splitWithLimit(content, ',', idxText + 1)
            if (parts.size <= idxText) continue

            val startMs = parseAssTime(parts[idxStart].trim()) ?: continue
            val endMs = parseAssTime(parts[idxEnd].trim()) ?: continue
            if (endMs <= startMs) continue
            val styleName = parts.getOrNull(idxStyle)?.trim()?.trimStart('*') ?: "Default"
            val payload = parts[idxText]

            parseDialogueText(payload, styleName, startMs, endMs, sheet)?.let { cues.add(it) }
        }
        return cues.sortedBy { it.startMs }
    }

    /**
     * 解析 MKV 内嵌 ASS/SSA Block（格式：ReadOrder,Layer,Style,Name,MarginL,MarginR,MarginV,Effect,Text）
     */
    fun parseMkvBlock(payload: String, startMs: Long, endMs: Long, sheet: AssStyleSheet): SubtitleCue? {
        val trimmed = payload.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("Dialogue:", true)) {
            val parts = splitWithLimit(trimmed.substringAfter(":").trimStart(), ',', 10)
            if (parts.size < 10) return null
            return parseDialogueText(parts[9], parts[3].trim().trimStart('*'), startMs, endMs, sheet)
        }
        val parts = splitWithLimit(trimmed, ',', 9)
        if (parts.size < 9) {
            return parseDialogueText(trimmed, "Default", startMs, endMs, sheet)
        }
        val styleName = parts[2].trim().trimStart('*')
        val textField = parts[8]
        return parseDialogueText(textField, styleName, startMs, endMs, sheet)
    }

    private fun parseDialogueText(
        rawPayload: String,
        styleName: String,
        startMs: Long,
        endMs: Long,
        sheet: AssStyleSheet
    ): SubtitleCue? {
        // 过滤纯矢量绘图特效行（避免屏幕上弹出乱码坐标）
        if (DRAW_TAG_REGEX.containsMatchIn(rawPayload)) return null

        val styleDef = sheet.styles[styleName.lowercase(Locale.ROOT)]
        var currentScale = if (styleDef != null) {
            (styleDef.fontSize / sheet.baseFontSize).coerceIn(0.45f, 1.85f)
        } else 1.0f
        var currentColor: Int? = styleDef?.primaryColor
        var alignTop = styleDef?.alignTop ?: false

        // 检查全局定位标签（顶部注释等）
        val alignMatch = ALIGN_TAG_REGEX.find(rawPayload)
        if (alignMatch != null) {
            val an = alignMatch.groupValues[1].toIntOrNull() ?: 2
            alignTop = an in 7..9
        }

        // 跳过复杂屏幕任意坐标特效（如字幕组满屏 Logo，仅在含 \pos 且文字很短且无对白时才略过；常规双语行保留）
        val normalized = rawPayload
            .replace("\\N", "\n")
            .replace("\\n", "\n")
            .replace("\\h", " ")

        val rawLines = normalized.split("\n")
        val parsedLines = mutableListOf<SubtitleLine>()

        for (rawLine in rawLines) {
            val spans = mutableListOf<SubtitleSpan>()
            var lastIdx = 0
            for (m in TAG_BLOCK_REGEX.findAll(rawLine)) {
                if (m.range.first > lastIdx) {
                    val seg = rawLine.substring(lastIdx, m.range.first)
                    if (seg.isNotEmpty()) {
                        spans.add(SubtitleSpan(seg, currentColor, currentScale))
                    }
                }
                val tags = m.groupValues[1]
                // 还原 \r 样式重置
                if (tags.contains("\\r")) {
                    val resetName = Regex("""\\r([^\\]*)""").find(tags)?.groupValues?.getOrNull(1)?.trim()
                    val resetStyle = if (!resetName.isNullOrBlank()) {
                        sheet.styles[resetName.lowercase(Locale.ROOT)] ?: styleDef
                    } else styleDef
                    currentScale = if (resetStyle != null) {
                        (resetStyle.fontSize / sheet.baseFontSize).coerceIn(0.45f, 1.85f)
                    } else 1.0f
                    currentColor = resetStyle?.primaryColor
                }
                // 提取行内字号 \fs
                FS_TAG_REGEX.find(tags)?.let { fsM ->
                    val fs = fsM.groupValues[1].toFloatOrNull()
                    if (fs != null && fs > 4f) {
                        currentScale = (fs / sheet.baseFontSize).coerceIn(0.45f, 1.85f)
                    }
                }
                // 提取行内主色 \c 或 \1c (&HBBGGRR&)
                COLOR_TAG_REGEX.find(tags)?.let { cM ->
                    parseAssColor("&H${cM.groupValues[1]}&")?.let { currentColor = it }
                }
                lastIdx = m.range.last + 1
            }
            if (lastIdx < rawLine.length) {
                val tail = rawLine.substring(lastIdx)
                if (tail.isNotEmpty()) {
                    spans.add(SubtitleSpan(tail, currentColor, currentScale))
                }
            }
            val nonBlank = spans.filter { it.text.isNotBlank() }
            if (nonBlank.isNotEmpty()) {
                parsedLines.add(SubtitleLine(nonBlank))
            }
        }

        // 若是复杂多坐标屏幕特效且超过 6 行，避免铺满屏幕
        if (parsedLines.isEmpty() || (POS_TAG_REGEX.containsMatchIn(rawPayload) && parsedLines.size > 6)) {
            return null
        }
        return SubtitleCue(startMs, endMs, parsedLines, alignTop)
    }

    /**
     * ASS 颜色为 BGR(A) 顺序：&HAABBGGRR 或 &HBBGGRR&
     */
    private fun parseAssColor(raw: String): Int? {
        val hex = raw.trim().removePrefix("&H").removePrefix("&h").removeSuffix("&").trim()
        if (hex.length != 6 && hex.length != 8) return null
        return try {
            val bgr = if (hex.length == 8) hex.substring(2) else hex
            val b = bgr.substring(0, 2).toInt(16)
            val g = bgr.substring(2, 4).toInt(16)
            val r = bgr.substring(4, 6).toInt(16)
            Color.rgb(r, g, b)
        } catch (_: Exception) {
            null
        }
    }

    private fun parseAssTime(str: String): Long? {
        val m = ASS_TIME_REGEX.find(str) ?: return null
        val h = m.groupValues[1].toLongOrNull() ?: 0L
        val min = m.groupValues[2].toLongOrNull() ?: 0L
        val sec = m.groupValues[3].toLongOrNull() ?: 0L
        val frac = m.groupValues[4]
        val ms = if (frac.length == 2) (frac.toLongOrNull() ?: 0L) * 10L else frac.take(3).toLongOrNull() ?: 0L
        return ((h * 3600L) + (min * 60L) + sec) * 1000L + ms
    }

    private fun splitWithLimit(s: String, delim: Char, maxParts: Int): List<String> {
        val out = mutableListOf<String>()
        var start = 0
        for (i in 0 until maxParts - 1) {
            val idx = s.indexOf(delim, start)
            if (idx < 0) break
            out.add(s.substring(start, idx))
            start = idx + 1
        }
        out.add(s.substring(start))
        return out
    }
}

// ==================== 字幕压缩解包工具（兼容 MKV Zlib / HeaderStripping） ====================

object MkvBlockDecoder {
    fun decompressIfNeeded(raw: ByteArray, track: ParsedSubtitleTrack): ByteArray {
        return when (track.compAlgo) {
            0 -> inflateZlib(raw)
            3 -> {
                if (track.compSettings.isEmpty()) raw
                else track.compSettings + raw
            }
            else -> raw
        }
    }

    private fun inflateZlib(input: ByteArray): ByteArray {
        val inflater = Inflater()
        return try {
            inflater.setInput(input)
            val baos = ByteArrayOutputStream(input.size * 2)
            val buf = ByteArray(4096)
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n > 0) {
                    baos.write(buf, 0, n)
                } else {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                }
            }
            if (baos.size() > 0) baos.toByteArray() else input
        } catch (_: Exception) {
            input
        } finally {
            inflater.end()
        }
    }

    fun decodeBlockToCue(
        rawBlock: ByteArray,
        clusterTimecode: Long,
        blockDuration: Long,
        timecodeScale: Long,
        track: ParsedSubtitleTrack,
        styleSheet: AssStyleSheet?
    ): SubtitleCue? {
        if (rawBlock.size < 4) return null
        // 跳过 TrackNumber VINT
        val first = rawBlock[0].toInt() and 0xFF
        var mask = 0x80
        var vintLen = 1
        while (vintLen <= 4 && (first and mask) == 0) {
            mask = mask shr 1
            vintLen++
        }
        val headerEnd = vintLen + 3 // TrackNumber + 2字节相对时间戳 + 1字节Flags
        if (headerEnd >= rawBlock.size) return null

        val relTime = ((rawBlock[vintLen].toInt() shl 8) or (rawBlock[vintLen + 1].toInt() and 0xFF)).toShort().toLong()
        val payloadRaw = rawBlock.copyOfRange(headerEnd, rawBlock.size)
        val payloadBytes = decompressIfNeeded(payloadRaw, track)
        val text = SmartCharsetDecoder.decode(payloadBytes).trim()
        if (text.isEmpty()) return null

        val startMs = ((clusterTimecode + relTime) * timecodeScale) / 1_000_000L
        val durMs = if (blockDuration > 0L) {
            (blockDuration * timecodeScale) / 1_000_000L
        } else {
            4000L
        }
        val endMs = (startMs + durMs.coerceIn(500L, 25_000L)).coerceAtLeast(startMs + 500L)

        return if (track.codec == "ASS" || track.codec == "SSA") {
            AssParser.parseMkvBlock(text, startMs, endMs, styleSheet ?: AssStyleSheet())
        } else {
            SrtParser.parseSingleBlock(text, startMs, endMs)
        }
    }
}

// ==================== 本地 / U 盘 MKV & MP4 内嵌字幕高速提取器 ====================

object LocalSubtitleExtractor {

    /**
     * 提取本地 MKV 指定内嵌字幕（EBML 跳读法跳过视频体，并将结果缓存至 50MB 上限临时区）
     */
    fun extractLocalMkvTrack(
        context: Context,
        filePath: String,
        headerInfo: MediaHeaderInfo,
        targetTrack: ParsedSubtitleTrack,
        isCancelled: () -> Boolean
    ): List<SubtitleCue> {
        val file = File(filePath)
        if (!file.exists()) return emptyList()

        val cacheKey = "${file.absolutePath}_${file.length()}_${file.lastModified()}_t${targetTrack.trackNumber}"
        val isAss = targetTrack.codec == "ASS" || targetTrack.codec == "SSA"
        val cacheFile = TempCacheManager.fileFor(context, cacheKey, if (isAss) "ass" else "srt")

        // 命中临时缓存秒开
        if (cacheFile.exists() && cacheFile.length() > 16) {
            TempCacheManager.touch(cacheFile)
            val txt = SmartCharsetDecoder.decode(cacheFile.readBytes())
            return if (isAss) AssParser.parseFullFile(txt) else SrtParser.parse(txt)
        }

        val styleSheet = if (isAss) AssParser.parseHeader(targetTrack.codecPrivate) else null
        val cues = mutableListOf<SubtitleCue>()
        val rawDump = StringBuilder()
        if (isAss && targetTrack.codecPrivate.isNotBlank()) {
            rawDump.append(targetTrack.codecPrivate.trim()).append("\n")
            if (!targetTrack.codecPrivate.contains("[Events]", true)) {
                rawDump.append("[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")
            }
        }

        val source = LocalMediaSource()
        var stream: RandomAccessStream? = null
        try {
            stream = source.openRandomAccess(filePath)
            val total = stream.length()
            val reader = FastSkipReader(stream, total)

            // 跳过 EBML Header，找到 Segment
            val ebmlId = reader.readEbmlId()
            if (ebmlId != 0x1A45DFA3L) return emptyList()
            val ebmlSize = reader.readEbmlSize()
            if (ebmlSize < 0) return emptyList()
            reader.seek(reader.pos + ebmlSize)

            while (reader.pos < total && !isCancelled()) {
                val id = reader.readEbmlId()
                if (id < 0) break
                val size = reader.readEbmlSize()
                if (size == -2L) break
                if (id == 0x18538067L) { // Segment
                    val segEnd = if (size < 0) total else minOf(total, reader.pos + size)
                    scanClusters(reader, segEnd, headerInfo.timecodeScale, targetTrack, styleSheet, cues, isCancelled)
                    break
                } else {
                    if (size < 0) break
                    reader.seek(reader.pos + size)
                }
            }
        } catch (_: Exception) {
        } finally {
            try { stream?.close() } catch (_: Exception) {}
        }

        val sorted = cues.sortedBy { it.startMs }
        // 写入 50MB 限额缓存，供下次秒开
        if (sorted.isNotEmpty() && !isCancelled()) {
            try {
                writeCuesToCacheFile(cacheFile, sorted)
                TempCacheManager.enforceLimit(context)
            } catch (_: Exception) {
            }
        }
        return sorted
    }

    private fun scanClusters(
        reader: FastSkipReader,
        segEnd: Long,
        timecodeScale: Long,
        targetTrack: ParsedSubtitleTrack,
        styleSheet: AssStyleSheet?,
        outCues: MutableList<SubtitleCue>,
        isCancelled: () -> Boolean
    ) {
        while (reader.pos < segEnd && !isCancelled()) {
            val id = reader.readEbmlId()
            if (id < 0) break
            val size = reader.readEbmlSize()
            if (size == -2L) break
            val elemEnd = if (size < 0) segEnd else minOf(segEnd, reader.pos + size)

            if (id == 0x1F43B675L) { // Cluster
                var clusterTime = 0L
                while (reader.pos < elemEnd && !isCancelled()) {
                    val cId = reader.readEbmlId()
                    if (cId < 0) break
                    val cSize = reader.readEbmlSize()
                    if (cSize == -2L) break
                    if (cId == 0x1F43B675L) {
                        // 遇到未知长度 Cluster 里的下一个 Cluster，回退处理
                        reader.seek(reader.pos - 4)
                        break
                    }
                    val cNext = if (cSize < 0) elemEnd else minOf(elemEnd, reader.pos + cSize)

                    when (cId) {
                        0xE7L -> { // Cluster Timecode
                            if (cSize in 1..8) clusterTime = reader.readUInt(cSize.toInt())
                        }
                        0xA3L -> { // SimpleBlock
                            if (cSize in 4..(128 * 1024)) {
                                val peekTrack = reader.peekVintTrackNumber()
                                if (peekTrack == targetTrack.trackNumber) {
                                    val blockBytes = reader.readBytes(cSize.toInt())
                                    if (blockBytes != null) {
                                        MkvBlockDecoder.decodeBlockToCue(
                                            blockBytes, clusterTime, -1L, timecodeScale, targetTrack, styleSheet
                                        )?.let { outCues.add(it) }
                                    }
                                }
                            }
                        }
                        0xA0L -> { // BlockGroup
                            var matchedBlock: ByteArray? = null
                            var duration = -1L
                            while (reader.pos < cNext) {
                                val bId = reader.readEbmlId()
                                if (bId < 0) break
                                val bSize = reader.readEbmlSize()
                                if (bSize < 0) break
                                val bNext = minOf(cNext, reader.pos + bSize)
                                when (bId) {
                                    0xA1L -> {
                                        if (bSize in 4..(128 * 1024) && reader.peekVintTrackNumber() == targetTrack.trackNumber) {
                                            matchedBlock = reader.readBytes(bSize.toInt())
                                        }
                                    }
                                    0x9BL -> {
                                        if (bSize in 1..8) duration = reader.readUInt(bSize.toInt())
                                    }
                                }
                                reader.seek(bNext)
                            }
                            if (matchedBlock != null) {
                                MkvBlockDecoder.decodeBlockToCue(
                                    matchedBlock, clusterTime, duration, timecodeScale, targetTrack, styleSheet
                                )?.let { outCues.add(it) }
                            }
                        }
                    }
                    if (cNext <= reader.pos) break
                    reader.seek(cNext)
                }
            } else {
                if (elemEnd <= reader.pos) break
                reader.seek(elemEnd)
            }
        }
    }

    /**
     * 快速提取 MP4 内嵌文本字幕（tx3g / wvtt）：仅按索引读取字幕样本，毫秒级完成
     */
    fun extractMp4Track(
        source: MediaSource,
        filePath: String,
        targetTrackNumber: Int
    ): List<SubtitleCue> {
        var stream: RandomAccessStream? = null
        try {
            stream = source.openRandomAccess(filePath)
            val total = stream.length()
            var pos = 0L
            val hdr = ByteArray(16)
            var moovStart = -1L
            var moovEnd = -1L

            var safety = 0
            while (pos + 8 <= total && safety++ < 64) {
                stream.seek(pos)
                if (readFully(stream, hdr, 8) < 8) break
                var boxSize = u32(hdr, 0)
                val type = String(hdr, 4, 4, StandardCharsets.US_ASCII)
                var hLen = 8L
                if (boxSize == 1L && pos + 16 <= total) {
                    if (readFully(stream, hdr, 8) < 8) break
                    boxSize = u64(hdr, 0)
                    hLen = 16L
                } else if (boxSize == 0L) {
                    boxSize = total - pos
                }
                if (boxSize < hLen) break
                if (type == "moov") {
                    moovStart = pos + hLen
                    moovEnd = minOf(total, pos + boxSize)
                    break
                }
                pos += boxSize
            }
            if (moovStart < 0 || moovEnd - moovStart > 8L * 1024 * 1024) return emptyList()
            val moovLen = (moovEnd - moovStart).toInt()
            val moov = ByteArray(moovLen)
            stream.seek(moovStart)
            if (readFully(stream, moov, moovLen) < moovLen) return emptyList()

            var trakNum = 0
            var timescale = 1000L
            val sampleSizes = mutableListOf<Int>()
            val chunkOffsets = mutableListOf<Long>()
            val stscEntries = mutableListOf<Triple<Int, Int, Int>>() // firstChunk, samplesPerChunk, descIdx
            val sttsEntries = mutableListOf<Pair<Int, Long>>() // count, delta
            var foundTarget = false

            walkBoxes(moov, 0, moovLen) { type, s, e ->
                if (type == "trak") {
                    trakNum++
                    if (trakNum == targetTrackNumber) {
                        foundTarget = true
                        walkBoxes(moov, s, e) { t1, s1, e1 ->
                            if (t1 == "mdia") {
                                walkBoxes(moov, s1, e1) { t2, s2, e2 ->
                                    when (t2) {
                                        "mdhd" -> {
                                            val ver = moov[s2].toInt() and 0xFF
                                            val tsOff = if (ver == 1) s2 + 20 else s2 + 12
                                            if (tsOff + 4 <= e2) timescale = u32(moov, tsOff).coerceAtLeast(1L)
                                        }
                                        "minf" -> walkBoxes(moov, s2, e2) { t3, s3, e3 ->
                                            if (t3 == "stbl") walkBoxes(moov, s3, e3) { t4, s4, e4 ->
                                                when (t4) {
                                                    "stts" -> if (e4 - s4 >= 8) {
                                                        val cnt = u32(moov, s4 + 4).toInt()
                                                        var p = s4 + 8
                                                        for (i in 0 until cnt) {
                                                            if (p + 8 > e4) break
                                                            sttsEntries.add(u32(moov, p).toInt() to u32(moov, p + 4))
                                                            p += 8
                                                        }
                                                    }
                                                    "stsc" -> if (e4 - s4 >= 8) {
                                                        val cnt = u32(moov, s4 + 4).toInt()
                                                        var p = s4 + 8
                                                        for (i in 0 until cnt) {
                                                            if (p + 12 > e4) break
                                                            stscEntries.add(Triple(u32(moov, p).toInt(), u32(moov, p + 4).toInt(), u32(moov, p + 8).toInt()))
                                                            p += 12
                                                        }
                                                    }
                                                    "stsz" -> if (e4 - s4 >= 12) {
                                                        val fixedSize = u32(moov, s4 + 4).toInt()
                                                        val cnt = u32(moov, s4 + 8).toInt()
                                                        if (fixedSize > 0) {
                                                            repeat(cnt) { sampleSizes.add(fixedSize) }
                                                        } else {
                                                            var p = s4 + 12
                                                            for (i in 0 until cnt) {
                                                                if (p + 4 > e4) break
                                                                sampleSizes.add(u32(moov, p).toInt())
                                                                p += 4
                                                            }
                                                        }
                                                    }
                                                    "stco" -> if (e4 - s4 >= 8) {
                                                        val cnt = u32(moov, s4 + 4).toInt()
                                                        var p = s4 + 8
                                                        for (i in 0 until cnt) {
                                                            if (p + 4 > e4) break
                                                            chunkOffsets.add(u32(moov, p))
                                                            p += 4
                                                        }
                                                    }
                                                    "co64" -> if (e4 - s4 >= 8) {
                                                        val cnt = u32(moov, s4 + 4).toInt()
                                                        var p = s4 + 8
                                                        for (i in 0 until cnt) {
                                                            if (p + 8 > e4) break
                                                            chunkOffsets.add(u64(moov, p))
                                                            p += 8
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
            }

            if (!foundTarget || sampleSizes.isEmpty() || chunkOffsets.isEmpty()) return emptyList()

            // 展开每个 sample 的时间与字节偏移
            val sampleDurations = mutableListOf<Long>()
            for ((cnt, delta) in sttsEntries) {
                repeat(cnt) { sampleDurations.add(delta) }
            }

            val cues = mutableListOf<SubtitleCue>()
            var sampleIdx = 0
            var curTicks = 0L
            for (cIdx in chunkOffsets.indices) {
                val chunkOneBased = cIdx + 1
                var spc = 1
                for (entry in stscEntries) {
                    if (entry.first <= chunkOneBased) spc = entry.second else break
                }
                var fileOff = chunkOffsets[cIdx]
                for (k in 0 until spc) {
                    if (sampleIdx >= sampleSizes.size) break
                    val sz = sampleSizes[sampleIdx]
                    val durTicks = sampleDurations.getOrElse(sampleIdx) { timescale * 2 }
                    val startMs = (curTicks * 1000L) / timescale
                    val endMs = ((curTicks + durTicks) * 1000L) / timescale
                    curTicks += durTicks
                    sampleIdx++

                    if (sz in 3..(64 * 1024) && fileOff + sz <= total) {
                        val buf = ByteArray(sz)
                        stream.seek(fileOff)
                        if (readFully(stream, buf, sz) == sz) {
                            // tx3g 格式前 2 字节为 UTF-8 文本长度
                            val txtLen = ((buf[0].toInt() and 0xFF) shl 8) or (buf[1].toInt() and 0xFF)
                            val text = if (txtLen in 1..(sz - 2)) {
                                String(buf, 2, txtLen, StandardCharsets.UTF_8).trim()
                            } else {
                                SmartCharsetDecoder.decode(buf).trim()
                            }
                            if (text.isNotEmpty()) {
                                SrtParser.parseSingleBlock(text, startMs, endMs)?.let { cues.add(it) }
                            }
                        }
                    }
                    fileOff += sz
                }
            }
            return cues.sortedBy { it.startMs }
        } catch (_: Exception) {
            return emptyList()
        } finally {
            try { stream?.close() } catch (_: Exception) {}
        }
    }

    private fun writeCuesToCacheFile(file: File, cues: List<SubtitleCue>) {
        val sb = StringBuilder()
        cues.forEachIndexed { idx, cue ->
            sb.append(idx + 1).append("\n")
            sb.append(formatSrtTime(cue.startMs)).append(" --> ").append(formatSrtTime(cue.endMs)).append("\n")
            cue.lines.forEach { line ->
                sb.append(line.spans.joinToString("") { it.text }).append("\n")
            }
            sb.append("\n")
        }
        file.writeText(sb.toString(), StandardCharsets.UTF_8)
    }

    private fun formatSrtTime(ms: Long): String {
        val t = ms.coerceAtLeast(0L)
        val h = t / 3_600_000L
        val m = (t % 3_600_000L) / 60_000L
        val s = (t % 60_000L) / 1000L
        val rem = t % 1000L
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", h, m, s, rem)
    }

    private fun walkBoxes(data: ByteArray, start: Int, end: Int, onBox: (String, Int, Int) -> Unit) {
        var p = start
        while (p + 8 <= end) {
            val size = u32(data, p).toInt()
            if (size < 8 || p + size > end) break
            onBox(String(data, p + 4, 4, StandardCharsets.US_ASCII), p + 8, p + size)
            p += size
        }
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

    private fun u32(b: ByteArray, off: Int): Long {
        return ((b[off].toLong() and 0xFF) shl 24) or
            ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or
            (b[off + 3].toLong() and 0xFF)
    }

    private fun u64(b: ByteArray, off: Int): Long = (u32(b, off) shl 32) or u32(b, off + 4)

    private class FastSkipReader(private val stream: RandomAccessStream, private val total: Long) {
        private val buf = ByteArray(16 * 1024)
        private var bufStart = 0L
        private var bufLen = 0
        var pos = 0L
            private set

        fun seek(newPos: Long) {
            pos = newPos
            if (newPos < bufStart || newPos >= bufStart + bufLen) bufLen = 0
        }

        private fun ensure(): Boolean {
            if (pos >= total) return false
            if (pos >= bufStart && pos < bufStart + bufLen) return true
            stream.seek(pos)
            bufStart = pos
            val toRead = minOf(buf.size.toLong(), total - pos).toInt()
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
            if (!ensure()) return -1
            val b = buf[(pos - bufStart).toInt()].toInt() and 0xFF
            pos++
            return b
        }

        fun peekVintTrackNumber(): Int {
            val saved = pos
            val v = readEbmlSize()
            seek(saved)
            return v.toInt()
        }

        fun readBytes(len: Int): ByteArray? {
            if (len < 0) return null
            val out = ByteArray(len)
            var off = 0
            while (off < len) {
                if (!ensure()) return null
                val avail = (bufStart + bufLen - pos).toInt()
                val n = minOf(len - off, avail)
                System.arraycopy(buf, (pos - bufStart).toInt(), out, off, n)
                pos += n
                off += n
            }
            return out
        }

        fun readUInt(len: Int): Long {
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
            var v = (first and (mask - 1)).toLong()
            for (i in 1 until len) {
                val b = readByte()
                if (b < 0) return -2L
                v = (v shl 8) or b.toLong()
            }
            val allOnes = (1L shl (7 * len)) - 1L
            return if (v == allOnes) -1L else v
        }
    }
}

// ==================== SMB 代理 MKV 旁路窃听器（零额外带宽提取内嵌字幕） ====================

class MkvLiveSubtitleSniffer(
    private val timecodeScale: Long,
    subtitleTracks: List<ParsedSubtitleTrack>
) {
    private val trackMap: Map<Int, ParsedSubtitleTrack> = subtitleTracks
        .filter { !it.isGraphic && it.trackNumber > 0 }
        .associateBy { it.trackNumber }

    private val styleSheetMap: Map<Int, AssStyleSheet> = trackMap.mapValues { (_, t) ->
        if (t.codec == "ASS" || t.codec == "SSA") AssParser.parseHeader(t.codecPrivate) else AssStyleSheet()
    }

    private val cuesByTrack = ConcurrentHashMap<Int, MutableList<SubtitleCue>>()
    private val seenKeys = ConcurrentHashMap<String, Boolean>()

    // 流式解析状态机
    private var syncedToCluster = false
    private var expectedOffset = -1L
    private var skipRemaining = 0L
    private var carry = ByteArray(0)
    private var currentClusterTime = 0L

    private var inBlockGroup = false
    private var blockGroupEndStreamPos = -1L
    private var pendingBlockTrack = -1
    private var pendingBlockRaw: ByteArray? = null
    private var pendingDuration = -1L

    fun hasTargetTracks(): Boolean = trackMap.isNotEmpty()

    @Synchronized
    fun onChunk(chunkOffset: Long, chunkData: ByteArray) {
        if (trackMap.isEmpty() || chunkData.isEmpty()) return

        // 如果发生了快进/跳转（偏移不连续），重置状态并在新块里重新锁定 Cluster (1F 43 B6 75)
        if (expectedOffset != chunkOffset) {
            syncedToCluster = false
            skipRemaining = 0L
            carry = ByteArray(0)
            resetBlockGroup()
        }
        expectedOffset = chunkOffset + chunkData.size

        val data: ByteArray
        val baseStreamPos: Long
        if (carry.isNotEmpty()) {
            data = ByteArray(carry.size + chunkData.size)
            System.arraycopy(carry, 0, data, 0, carry.size)
            System.arraycopy(chunkData, 0, data, carry.size, chunkData.size)
            baseStreamPos = chunkOffset - carry.size
            carry = ByteArray(0)
        } else {
            data = chunkData
            baseStreamPos = chunkOffset
        }

        var idx = 0
        val len = data.size

        // O(1) 跳过之前未读完的视频/音频大块
        if (skipRemaining > 0L) {
            val toSkip = minOf(skipRemaining, len.toLong()).toInt()
            idx += toSkip
            skipRemaining -= toSkip
            if (skipRemaining > 0L) return
        }

        while (idx < len) {
            val curStreamPos = baseStreamPos + idx
            if (inBlockGroup && blockGroupEndStreamPos > 0L && curStreamPos >= blockGroupEndStreamPos) {
                flushPendingBlockGroup()
            }

            if (!syncedToCluster) {
                val found = findClusterSync(data, idx, len)
                if (found < 0) {
                    // 保留末尾 3 字节防 Cluster 4 字节魔数跨块
                    val keep = minOf(3, len - idx)
                    if (keep > 0) carry = data.copyOfRange(len - keep, len)
                    return
                }
                idx = found
                syncedToCluster = true
            }

            // 预留至少 16 字节读取 EBML ID + Size
            if (len - idx < 16) {
                carry = data.copyOfRange(idx, len)
                return
            }

            val idRes = readEbmlId(data, idx, len) ?: run {
                syncedToCluster = false
                idx++
                return@onChunk
            }
            val id = idRes.first
            val idEnd = idRes.second
            val sizeRes = readEbmlSize(data, idEnd, len) ?: run {
                syncedToCluster = false
                idx++
                return@onChunk
            }
            val size = sizeRes.first
            val payloadStart = sizeRes.second

            when (id) {
                0x1F43B675L -> { // Cluster
                    flushPendingBlockGroup()
                    currentClusterTime = 0L
                    idx = payloadStart
                }
                0xA0L -> { // BlockGroup
                    flushPendingBlockGroup()
                    inBlockGroup = true
                    blockGroupEndStreamPos = if (size > 0) (baseStreamPos + payloadStart + size) else -1L
                    idx = payloadStart
                }
                0xE7L -> { // Cluster Timecode
                    if (size in 1..8) {
                        if (payloadStart + size.toInt() > len) {
                            carry = data.copyOfRange(idx, len)
                            return
                        }
                        currentClusterTime = readUInt(data, payloadStart, size.toInt())
                        idx = payloadStart + size.toInt()
                    } else {
                        syncedToCluster = false
                        idx = payloadStart
                    }
                }
                0x9BL -> { // BlockDuration
                    if (size in 1..8) {
                        if (payloadStart + size.toInt() > len) {
                            carry = data.copyOfRange(idx, len)
                            return
                        }
                        pendingDuration = readUInt(data, payloadStart, size.toInt())
                        idx = payloadStart + size.toInt()
                    } else {
                        idx = payloadStart
                    }
                }
                0xA1L, 0xA3L -> { // Block / SimpleBlock
                    if (size < 4) {
                        idx = if (size >= 0) payloadStart + size.toInt() else payloadStart
                        continue
                    }
                    // 先读 TrackNumber VINT，不是字幕轨就直接 O(1) 跳过整个视频/音频帧！
                    val trackVint = readEbmlSize(data, payloadStart, len)
                    val trackNum = trackVint?.first?.toInt() ?: -1
                    if (trackNum in trackMap && size <= 64 * 1024) {
                        if (payloadStart + size.toInt() > len) {
                            // 字幕块刚好跨 512KB 块边界，完整留到下一块再解
                            carry = data.copyOfRange(idx, len)
                            return
                        }
                        val blockBytes = data.copyOfRange(payloadStart, payloadStart + size.toInt())
                        if (id == 0xA3L) {
                            emitBlock(trackNum, blockBytes, -1L)
                        } else {
                            pendingBlockTrack = trackNum
                            pendingBlockRaw = blockBytes
                        }
                        idx = payloadStart + size.toInt()
                    } else {
                        val endInBuf = payloadStart + size
                        if (endInBuf <= len) {
                            idx = endInBuf.toInt()
                        } else {
                            skipRemaining = endInBuf - len
                            return
                        }
                    }
                }
                else -> {
                    if (size < 0 || size > 64L * 1024 * 1024) {
                        // 异常元素：重新同步到下一个 Cluster
                        syncedToCluster = false
                        idx++
                    } else {
                        val endInBuf = payloadStart + size
                        if (endInBuf <= len) {
                            idx = endInBuf.toInt()
                        } else {
                            skipRemaining = endInBuf - len
                            return
                        }
                    }
                }
            }
        }
    }

    private fun flushPendingBlockGroup() {
        val raw = pendingBlockRaw
        val tNum = pendingBlockTrack
        if (raw != null && tNum > 0) {
            emitBlock(tNum, raw, pendingDuration)
        }
        resetBlockGroup()
    }

    private fun resetBlockGroup() {
        inBlockGroup = false
        blockGroupEndStreamPos = -1L
        pendingBlockTrack = -1
        pendingBlockRaw = null
        pendingDuration = -1L
    }

    private fun emitBlock(trackNumber: Int, rawBlock: ByteArray, duration: Long) {
        val track = trackMap[trackNumber] ?: return
        val sheet = styleSheetMap[trackNumber]
        val cue = MkvBlockDecoder.decodeBlockToCue(
            rawBlock, currentClusterTime, duration, timecodeScale, track, sheet
        ) ?: return

        val dedupKey = "${trackNumber}_${cue.startMs}_${cue.lines.firstOrNull()?.spans?.firstOrNull()?.text?.take(12)}"
        if (seenKeys.putIfAbsent(dedupKey, true) != null) return

        val list = cuesByTrack.getOrPut(trackNumber) { mutableListOf() }
        synchronized(list) {
            list.add(cue)
            // 控制内存上限（保留最近 3000 条足够一整部 3 小时电影）
            if (list.size > 3000) list.removeAt(0)
        }
    }

    fun queryActiveCues(trackNumber: Int, timeMs: Long): List<SubtitleCue> {
        val list = cuesByTrack[trackNumber] ?: return emptyList()
        synchronized(list) {
            return list.filter { timeMs in it.startMs..it.endMs }
        }
    }

    fun cueCount(trackNumber: Int): Int {
        val list = cuesByTrack[trackNumber] ?: return 0
        synchronized(list) { return list.size }
    }

    private fun findClusterSync(buf: ByteArray, start: Int, end: Int): Int {
        val limit = end - 4
        var i = start
        while (i <= limit) {
            if (buf[i] == 0x1F.toByte() &&
                buf[i + 1] == 0x43.toByte() &&
                buf[i + 2] == 0xB6.toByte() &&
                buf[i + 3] == 0x75.toByte()
            ) {
                return i
            }
            i++
        }
        return -1
    }

    private fun readEbmlId(buf: ByteArray, pos: Int, end: Int): Pair<Long, Int>? {
        if (pos >= end) return null
        val first = buf[pos].toInt() and 0xFF
        var mask = 0x80
        var len = 1
        while (len <= 4 && (first and mask) == 0) {
            mask = mask shr 1
            len++
        }
        if (len > 4 || pos + len > end) return null
        var id = first.toLong()
        for (i in 1 until len) {
            id = (id shl 8) or (buf[pos + i].toLong() and 0xFF)
        }
        return id to (pos + len)
    }

    private fun readEbmlSize(buf: ByteArray, pos: Int, end: Int): Pair<Long, Int>? {
        if (pos >= end) return null
        val first = buf[pos].toInt() and 0xFF
        var mask = 0x80
        var len = 1
        while (len <= 8 && (first and mask) == 0) {
            mask = mask shr 1
            len++
        }
        if (len > 8 || pos + len > end) return null
        var v = (first and (mask - 1)).toLong()
        for (i in 1 until len) {
            v = (v shl 8) or (buf[pos + i].toLong() and 0xFF)
        }
        val allOnes = (1L shl (7 * len)) - 1L
        return (if (v == allOnes) -1L else v) to (pos + len)
    }

    private fun readUInt(buf: ByteArray, pos: Int, len: Int): Long {
        var v = 0L
        for (i in 0 until len) {
            v = (v shl 8) or (buf[pos + i].toLong() and 0xFF)
        }
        return v
    }
}
