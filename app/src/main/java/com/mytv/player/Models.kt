package com.mytv.player

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

enum class SourceType {
    LOCAL,
    SMB
    // V4 预留: FTP, WEBDAV
}

enum class SmbDialect(val label: String) {
    AUTO("自动 (3.0→2.0→1.0)"),
    SMB3("SMB 3.0"),
    SMB2("SMB 2.0"),
    SMB1("SMB 1.0");

    companion object {
        fun fromName(name: String?): SmbDialect {
            return values().firstOrNull { it.name.equals(name, ignoreCase = true) } ?: AUTO
        }
    }
}

data class ShortcutItem(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val type: SourceType,
    val host: String = "",
    val port: Int = 445,
    val share: String = "",
    val username: String = "",
    val password: String = "",
    val dialect: SmbDialect = SmbDialect.AUTO,
    val negotiatedDialect: String = "",
    val path: String = "" // 本地绝对路径，或 SMB 相对共享的目录路径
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
        }
    }

    companion object {
        fun fromJson(obj: JSONObject): ShortcutItem {
            return ShortcutItem(
                id = obj.optString("id", UUID.randomUUID().toString()),
                name = obj.optString("name", "未命名目录"),
                type = if (obj.optString("type") == SourceType.SMB.name) SourceType.SMB else SourceType.LOCAL,
                host = obj.optString("host", ""),
                port = obj.optInt("port", 445),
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

data class AppSettings(
    val usbCachePath: String = "", // 空串表示禁用第3档落盘，仅使用纯内存缓存
    val tmdbApiKey: String = "",
    val tmdbProxyHost: String = ""
)

data class CacheStats(
    val tier: Int,             // 1=默认内存, 2=扩容内存, 3=外接U盘
    val tierLabel: String,
    val bufferedBytes: Long,
    val maxBytes: Long,
    val speedBytesPerSec: Long,
    val bufferedPosition: Long,
    val totalLength: Long,
    val alertMessage: String = ""
)

object AppStore {
    private const val PREF_NAME = "shell_player_v1"
    private const val KEY_SHORTCUTS = "shortcuts_json"
    private const val KEY_USB_CACHE = "usb_cache_path"
    private const val KEY_TMDB_KEY = "tmdb_api_key"
    private const val KEY_TMDB_PROXY = "tmdb_proxy_host"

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

    fun getSettings(context: Context): AppSettings {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return AppSettings(
            usbCachePath = prefs.getString(KEY_USB_CACHE, "") ?: "",
            tmdbApiKey = prefs.getString(KEY_TMDB_KEY, "") ?: "",
            tmdbProxyHost = prefs.getString(KEY_TMDB_PROXY, "") ?: ""
        )
    }

    fun saveSettings(context: Context, settings: AppSettings) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_USB_CACHE, settings.usbCachePath.trim())
            .putString(KEY_TMDB_KEY, settings.tmdbApiKey.trim())
            .putString(KEY_TMDB_PROXY, settings.tmdbProxyHost.trim())
            .apply()
    }
}

object MediaFormats {
    val VIDEO_EXTS = setOf(
        "mp4", "mkv", "ts", "m2ts", "avi", "mov", "flv", "webm", "wmv", "mpg", "mpeg", "rmvb", "iso"
    )
    val SUBTITLE_EXTS = setOf("srt", "ass", "ssa", "vtt", "sub", "sup")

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
}

/**
 * 自然数字排序：保证 第2集 / E02 排在 第10集 / E10 前面
 */
object NaturalOrderComparator : Comparator<String> {
    override fun compare(a: String, b: String): Int {
        var ia = 0
        var ib = 0
        val la = a.length
        val lb = b.length
        while (ia < la && ib < lb) {
            val ca = a[ia]
            val cb = b[ib]
            if (ca.isDigit() && cb.isDigit()) {
                var endA = ia
                while (endA < la && a[endA].isDigit()) endA++
                var endB = ib
                while (endB < lb && b[endB].isDigit()) endB++

                val numA = a.substring(ia, endA).trimStart('0')
                val numB = b.substring(ib, endB).trimStart('0')
                if (numA.length != numB.length) return numA.length - numB.length
                val cmp = numA.compareTo(numB)
                if (cmp != 0) return cmp
                ia = endA
                ib = endB
            } else {
                val cmp = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (cmp != 0) return cmp
                ia++
                ib++
            }
        }
        return (la - ia) - (lb - ib)
    }
}
