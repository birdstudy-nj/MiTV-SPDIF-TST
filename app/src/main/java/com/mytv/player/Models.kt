package com.mytv.player

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.Collator
import java.util.Locale
import java.util.UUID

enum class SourceType(val displayName: String) {
    LOCAL("本地 / U盘"),
    SMB("SMB"),
    FTP("FTP"),
    WEBDAV("WebDAV");

    companion object {
        fun fromName(name: String?): SourceType {
            return values().firstOrNull { it.name.equals(name, ignoreCase = true) } ?: LOCAL
        }
    }
}

enum class SmbDialect(val label: String) {
    AUTO("自动探测"),
    SMB3("SMB 3.0"),
    SMB2("SMB 2.0"),
    SMB1("SMB 1.0");

    companion object {
        fun fromName(name: String?): SmbDialect {
            return values().firstOrNull { it.name.equals(name, ignoreCase = true) } ?: AUTO
        }
    }
}

enum class AspectMode(val label: String) {
    ORIGINAL("原始比例"),
    FILL("铺满全屏"),
    RATIO_16_9("16:9"),
    RATIO_4_3("4:3");

    fun next(): AspectMode {
        val all = values()
        return all[(ordinal + 1) % all.size]
    }
}

data class SubtitleSettings(
    val scalePercent: Int = 100,       // 60 ~ 200
    val bottomMarginPercent: Int = 8,  // 2 ~ 45
    val colorIndex: Int = 0,           // 0=白, 1=暖黄, 2=冰青, 3=浅绿, 4=银灰
    val strokeMode: Int = 1,           // 0=无, 1=细描边, 2=粗描边
    val bgMode: Int = 1,               // 0=无背景, 1=半透明黑, 2=深黑底框
    val preserveAssStyle: Boolean = true
) {
    fun colorValue(): Int = COLOR_VALUES[colorIndex.coerceIn(0, COLOR_VALUES.lastIndex)]
    fun colorLabel(): String = COLOR_LABELS[colorIndex.coerceIn(0, COLOR_LABELS.lastIndex)]
    fun strokeLabel(): String = STROKE_LABELS[strokeMode.coerceIn(0, STROKE_LABELS.lastIndex)]
    fun bgLabel(): String = BG_LABELS[bgMode.coerceIn(0, BG_LABELS.lastIndex)]

    companion object {
        val COLOR_VALUES = intArrayOf(
            0xFFFFFFFF.toInt(),
            0xFFFFE082.toInt(),
            0xFF80DEEA.toInt(),
            0xFFA5D6A7.toInt(),
            0xFFCFD8DC.toInt()
        )
        val COLOR_LABELS = arrayOf("纯白", "暖黄", "冰青", "浅绿", "银灰")
        val STROKE_LABELS = arrayOf("无描边", "细描边", "粗描边")
        val BG_LABELS = arrayOf("无背景", "半透明", "深黑框")
    }
}

data class ShortcutItem(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val type: SourceType,
    val host: String = "", // SMB/FTP 为主机IP；WebDAV 为完整服务地址如 http://192.168.1.9:5244/dav
    val port: Int = 445,
    val share: String = "",
    val username: String = "",
    val password: String = "",
    val dialect: SmbDialect = SmbDialect.AUTO,
    val negotiatedDialect: String = "",
    val path: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("type", type.name)
        put("host", host)
        put("port", port)
        put("share", share)
        put("username", username)
        put("password", password)
        put("dialect", dialect.name)
        put("negotiatedDialect", negotiatedDialect)
        put("path", path)
    }

    fun subtitle(): String {
        return when (type) {
            SourceType.LOCAL -> path
            SourceType.SMB -> {
                val portPart = if (port != 445) ":$port" else ""
                val sharePart = if (share.isNotBlank()) "/$share" else ""
                val subPart = if (path.isNotBlank()) "/${path.trim('/')}" else ""
                "//$host$portPart$sharePart$subPart"
            }
            SourceType.FTP -> {
                val portPart = if (port != 21 && port > 0) ":$port" else ""
                val subPart = if (path.isNotBlank()) "/${path.trim('/')}" else ""
                "ftp://$host$portPart$subPart"
            }
            SourceType.WEBDAV -> {
                val base = host.trimEnd('/')
                val subPart = path.trim('/')
                if (subPart.isBlank()) base else "$base/$subPart"
            }
        }
    }

    companion object {
        fun fromJson(obj: JSONObject): ShortcutItem {
            val type = SourceType.fromName(obj.optString("type", SourceType.LOCAL.name))
            val defaultPort = when (type) {
                SourceType.FTP -> 21
                SourceType.SMB -> 445
                else -> 0
            }
            return ShortcutItem(
                id = obj.optString("id", UUID.randomUUID().toString()),
                name = obj.optString("name", "未命名目录"),
                type = type,
                host = obj.optString("host", ""),
                port = obj.optInt("port", defaultPort),
                share = obj.optString("share", ""),
                username = obj.optString("username", ""),
                password = obj.optString("password", ""),
                dialect = SmbDialect.fromName(obj.optString("dialect", "AUTO")),
                negotiatedDialect = obj.optString("negotiatedDialect", ""),
                path = obj.optString("path", "")
            )
        }
    }
}

data class MediaEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val size: Long,
    val lastModified: Long,
    val hasSubtitle: Boolean = false
)

data class PlaylistItem(
    val name: String,
    val path: String,
    val size: Long
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("path", path)
        put("size", size)
    }

    companion object {
        fun fromJson(obj: JSONObject): PlaylistItem {
            return PlaylistItem(
                name = obj.optString("name", ""),
                path = obj.optString("path", ""),
                size = obj.optLong("size", 0L)
            )
        }
    }
}

data class PlaybackRecord(
    val videoKey: String,
    val fileName: String,
    val filePath: String,
    val fileSize: Long,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAt: Long,
    val shortcutJson: String,
    val subtitleDelayMs: Long = 0L
) {
    fun progressPercent(): Int {
        if (durationMs <= 0L) return 0
        return ((positionMs * 100L) / durationMs).toInt().coerceIn(0, 100)
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("videoKey", videoKey)
        put("fileName", fileName)
        put("filePath", filePath)
        put("fileSize", fileSize)
        put("positionMs", positionMs)
        put("durationMs", durationMs)
        put("updatedAt", updatedAt)
        put("shortcutJson", shortcutJson)
        put("subtitleDelayMs", subtitleDelayMs)
    }

    companion object {
        fun fromJson(obj: JSONObject): PlaybackRecord {
            return PlaybackRecord(
                videoKey = obj.optString("videoKey", ""),
                fileName = obj.optString("fileName", ""),
                filePath = obj.optString("filePath", ""),
                fileSize = obj.optLong("fileSize", 0L),
                positionMs = obj.optLong("positionMs", 0L),
                durationMs = obj.optLong("durationMs", 0L),
                updatedAt = obj.optLong("updatedAt", 0L),
                shortcutJson = obj.optString("shortcutJson", ""),
                subtitleDelayMs = obj.optLong("subtitleDelayMs", 0L)
            )
        }
    }
}

data class AppSettings(
    val usbCachePath: String = "",
    val tmdbApiKey: String = "",
    val tmdbProxyHost: String = ""
)

data class CacheStats(
    val tier: Int,
    val tierLabel: String,
    val bufferedBytes: Long,
    val maxBytes: Long,
    val speedBytesPerSec: Long,
    val bufferedPosition: Long,
    val totalLength: Long,
    val alertMessage: String = ""
)

/**
 * 50MB 硬上限临时缓存管理器（字幕缓存 + TMDB 影片元数据/海报缩略图，防止 8GB 老电视爆存储）
 */
object TempCacheManager {
    private const val MAX_BYTES = 50L * 1024 * 1024

    fun cacheDir(context: Context): File {
        val dir = File(context.cacheDir, "shell_temp")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun fileFor(context: Context, key: String, ext: String, prefix: String = "sub"): File {
        val safeHash = key.hashCode().toUInt().toString(16)
        return File(cacheDir(context), "${prefix}_${safeHash}.$ext")
    }

    fun touch(file: File) {
        if (file.exists()) {
            file.setLastModified(System.currentTimeMillis())
        }
    }

    fun enforceLimit(context: Context) {
        val dir = cacheDir(context)
        val files = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        for (f in files) {
            if (total <= MAX_BYTES) break
            val len = f.length()
            if (f.delete()) {
                total -= len
            }
        }
    }
}

object AppStore {
    private const val PREF_NAME = "shell_player_v1"
    private const val KEY_SHORTCUTS = "shortcuts_json"
    private const val KEY_RECORDS = "playback_records_json"
    private const val KEY_USB_CACHE = "usb_cache_path"
    private const val KEY_TMDB_KEY = "tmdb_api_key"
    private const val KEY_TMDB_PROXY = "tmdb_proxy_host"
    private const val KEY_SUB_SCALE = "sub_scale"
    private const val KEY_SUB_MARGIN = "sub_margin"
    private const val KEY_SUB_COLOR = "sub_color"
    private const val KEY_SUB_STROKE = "sub_stroke"
    private const val KEY_SUB_BG = "sub_bg"
    private const val KEY_SUB_ASS = "sub_preserve_ass"
    private const val MAX_RECORDS = 60

    fun getShortcuts(context: Context): MutableList<ShortcutItem> {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_SHORTCUTS, "[]") ?: "[]"
        val list = mutableListOf<ShortcutItem>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                list.add(ShortcutItem.fromJson(arr.getJSONObject(i)))
            }
        } catch (_: Exception) {
        }
        return list
    }

    fun saveShortcuts(context: Context, list: List<ShortcutItem>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SHORTCUTS, arr.toString())
            .apply()
    }

    fun addOrUpdateShortcut(context: Context, item: ShortcutItem) {
        val list = getShortcuts(context)
        val idx = list.indexOfFirst { it.id == item.id }
        if (idx >= 0) {
            list[idx] = item
        } else {
            list.add(item)
        }
        saveShortcuts(context, list)
    }

    fun deleteShortcut(context: Context, id: String) {
        val list = getShortcuts(context).filterNot { it.id == id }
        saveShortcuts(context, list)
    }

    fun findShortcut(context: Context, id: String): ShortcutItem? {
        return getShortcuts(context).firstOrNull { it.id == id }
    }

    fun videoKeyOf(shortcut: ShortcutItem, filePath: String): String {
        return when (shortcut.type) {
            SourceType.LOCAL -> "local:$filePath"
            SourceType.SMB -> {
                val sharePart = shortcut.share.trim('/')
                val relPart = filePath.trim('/')
                val fullRel = listOf(sharePart, relPart).filter { it.isNotBlank() }.joinToString("/")
                "smb:${shortcut.host}:${shortcut.port}/$fullRel"
            }
            SourceType.FTP -> "ftp:${shortcut.host}:${shortcut.port}/${filePath.trim('/')}"
            SourceType.WEBDAV -> "webdav:${shortcut.host.trimEnd('/')}/${filePath.trim('/')}"
        }
    }

    fun getPlaybackRecords(context: Context): MutableList<PlaybackRecord> {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_RECORDS, "[]") ?: "[]"
        val list = mutableListOf<PlaybackRecord>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val r = PlaybackRecord.fromJson(arr.getJSONObject(i))
                if (r.videoKey.isNotBlank()) list.add(r)
            }
        } catch (_: Exception) {
        }
        return list.sortedByDescending { it.updatedAt }.toMutableList()
    }

    fun getRecentRecords(context: Context, limit: Int = 4): List<PlaybackRecord> {
        return getPlaybackRecords(context).take(limit)
    }

    fun getProgressMap(context: Context): Map<String, PlaybackRecord> {
        return getPlaybackRecords(context).associateBy { it.videoKey }
    }

    fun getProgress(context: Context, videoKey: String): PlaybackRecord? {
        return getPlaybackRecords(context).firstOrNull { it.videoKey == videoKey }
    }

    fun saveProgress(context: Context, record: PlaybackRecord) {
        val list = getPlaybackRecords(context).filterNot { it.videoKey == record.videoKey }.toMutableList()
        list.add(0, record)
        val trimmed = list.take(MAX_RECORDS)
        val arr = JSONArray()
        trimmed.forEach { arr.put(it.toJson()) }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_RECORDS, arr.toString())
            .apply()
    }

    fun removePlaybackRecord(context: Context, videoKey: String) {
        val list = getPlaybackRecords(context).filterNot { it.videoKey == videoKey }
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_RECORDS, arr.toString())
            .apply()
    }

    fun clearPlaybackRecords(context: Context) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_RECORDS, "[]")
            .apply()
    }

    fun getSettings(context: Context): AppSettings {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return AppSettings(
            usbCachePath = prefs.getString(KEY_USB_CACHE, "") ?: "",
            tmdbApiKey = prefs.getString(KEY_TMDB_KEY, "") ?: "",
            tmdbProxyHost = prefs.getString(KEY_TMDB_PROXY, "") ?: ""
        )
    }

    fun effectiveTmdbApiKey(context: Context): String {
        val userKey = getSettings(context).tmdbApiKey.trim()
        return if (userKey.isNotBlank()) userKey else BuildConfig.DEFAULT_TMDB_API_KEY
    }

    fun saveSettings(context: Context, settings: AppSettings) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_USB_CACHE, settings.usbCachePath.trim())
            .putString(KEY_TMDB_KEY, settings.tmdbApiKey.trim())
            .putString(KEY_TMDB_PROXY, settings.tmdbProxyHost.trim())
            .apply()
    }

    fun getSubtitleSettings(context: Context): SubtitleSettings {
        val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return SubtitleSettings(
            scalePercent = p.getInt(KEY_SUB_SCALE, 100).coerceIn(60, 200),
            bottomMarginPercent = p.getInt(KEY_SUB_MARGIN, 8).coerceIn(2, 45),
            colorIndex = p.getInt(KEY_SUB_COLOR, 0).coerceIn(0, SubtitleSettings.COLOR_VALUES.lastIndex),
            strokeMode = p.getInt(KEY_SUB_STROKE, 1).coerceIn(0, 2),
            bgMode = p.getInt(KEY_SUB_BG, 1).coerceIn(0, 2),
            preserveAssStyle = p.getBoolean(KEY_SUB_ASS, true)
        )
    }

    fun saveSubtitleSettings(context: Context, s: SubtitleSettings) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_SUB_SCALE, s.scalePercent)
            .putInt(KEY_SUB_MARGIN, s.bottomMarginPercent)
            .putInt(KEY_SUB_COLOR, s.colorIndex)
            .putInt(KEY_SUB_STROKE, s.strokeMode)
            .putInt(KEY_SUB_BG, s.bgMode)
            .putBoolean(KEY_SUB_ASS, s.preserveAssStyle)
            .apply()
    }
}

object MediaFormats {
    val VIDEO_EXTS = setOf(
        "mp4", "mkv", "ts", "m2ts", "avi", "mov", "flv", "webm", "wmv", "mpg", "mpeg", "rmvb", "iso"
    )
    val SUBTITLE_EXTS = setOf("srt", "ass", "ssa", "vtt")

    fun extOf(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot >= 0 && dot < name.length - 1) {
            name.substring(dot + 1).lowercase(Locale.ROOT)
        } else ""
    }

    fun baseNameOf(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) name.substring(0, dot) else name
    }

    fun isVideo(name: String): Boolean = extOf(name) in VIDEO_EXTS
    fun isSubtitle(name: String): Boolean = extOf(name) in SUBTITLE_EXTS

    fun mimeType(name: String): String {
        return when (extOf(name)) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "ts", "m2ts" -> "video/mp2t"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "webm" -> "video/webm"
            "flv" -> "video/x-flv"
            else -> "application/octet-stream"
        }
    }

    fun formatSize(bytes: Long): String {
        if (bytes <= 0) return "-"
        val kb = 1024.0
        val mb = kb * 1024
        val gb = mb * 1024
        return when {
            bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
            bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
            bytes >= kb -> String.format(Locale.US, "%.0f KB", bytes / kb)
            else -> "$bytes B"
        }
    }

    fun formatSpeed(bytesPerSec: Long): String {
        if (bytesPerSec <= 0) return "0 KB/s"
        val mb = 1024.0 * 1024.0
        return if (bytesPerSec >= mb) {
            String.format(Locale.US, "%.2f MB/s", bytesPerSec / mb)
        } else {
            String.format(Locale.US, "%.0f KB/s", bytesPerSec / 1024.0)
        }
    }

    fun formatDuration(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }
}

object NaturalOrderComparator : Comparator<String> {
    private val chinaCollator = object : ThreadLocal<Collator>() {
        override fun initialValue(): Collator {
            return Collator.getInstance(Locale.CHINA).apply {
                strength = Collator.SECONDARY
            }
        }
    }

    private fun isAsciiOrFullWidthDigit(ch: Char): Boolean {
        return ch in '0'..'9' || ch in '０'..'９'
    }

    private fun normalizeDigits(s: String, start: Int, end: Int): String {
        val sb = StringBuilder(end - start)
        for (i in start until end) {
            val d = Character.digit(s[i], 10)
            sb.append(if (d in 0..9) ('0' + d) else s[i])
        }
        return sb.toString()
    }

    override fun compare(a: String, b: String): Int {
        val collator = chinaCollator.get()!!
        var ia = 0
        var ib = 0
        val la = a.length
        val lb = b.length

        while (ia < la && ib < lb) {
            val aIsNum = isAsciiOrFullWidthDigit(a[ia])
            val bIsNum = isAsciiOrFullWidthDigit(b[ib])

            if (aIsNum && bIsNum) {
                var endA = ia
                while (endA < la && isAsciiOrFullWidthDigit(a[endA])) endA++
                var endB = ib
                while (endB < lb && isAsciiOrFullWidthDigit(b[endB])) endB++

                val rawA = normalizeDigits(a, ia, endA)
                val rawB = normalizeDigits(b, ib, endB)
                val trimA = rawA.trimStart('0')
                val trimB = rawB.trimStart('0')

                if (trimA.length != trimB.length) return trimA.length - trimB.length
                val numCmp = trimA.compareTo(trimB)
                if (numCmp != 0) return numCmp
                if (rawA.length != rawB.length) return rawA.length - rawB.length

                ia = endA
                ib = endB
            } else if (aIsNum != bIsNum) {
                return if (aIsNum) -1 else 1
            } else {
                var endA = ia
                while (endA < la && !isAsciiOrFullWidthDigit(a[endA])) endA++
                var endB = ib
                while (endB < lb && !isAsciiOrFullWidthDigit(b[endB])) endB++

                val chunkA = a.substring(ia, endA)
                val chunkB = b.substring(ib, endB)
                val cmp = collator.compare(chunkA, chunkB)
                if (cmp != 0) return cmp

                ia = endA
                ib = endB
            }
        }
        return (la - ia) - (lb - ib)
    }
}
