package com.mytv.player

import android.content.Context
import android.os.Environment
import android.os.StatFs
import jcifs.CIFSContext
import jcifs.config.PropertyConfiguration
import jcifs.context.BaseContext
import jcifs.smb.NtlmPasswordAuthenticator
import jcifs.smb.SmbAuthException
import jcifs.smb.SmbFile
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.Properties

interface RandomAccessStream : Closeable {
    fun length(): Long
    fun seek(position: Long)
    fun read(buffer: ByteArray, offset: Int, length: Int): Int
}

interface MediaSource {
    fun listDirectory(path: String): List<MediaEntry>
    fun getFileLength(path: String): Long
    fun openRandomAccess(path: String): RandomAccessStream
}

data class SmbTestResult(
    val success: Boolean,
    val negotiatedDialect: SmbDialect?,
    val message: String,
    val shares: List<String> = emptyList()
)

object StorageHelper {
    data class StorageRoot(
        val label: String,
        val path: String,
        val isExternalUsb: Boolean
    )

    fun isInternalPath(canonicalPath: String): Boolean {
        val internal = try {
            Environment.getExternalStorageDirectory().canonicalPath
        } catch (_: Exception) {
            "/storage/emulated/0"
        }
        return canonicalPath == internal ||
            canonicalPath.startsWith("$internal/") ||
            canonicalPath.startsWith("/storage/emulated") ||
            canonicalPath.startsWith("/sdcard") ||
            canonicalPath.startsWith("/data")
    }

    /**
     * 列出电视内置存储与所有 Android 6/9+ 外接 U 盘挂载点
     */
    fun detectStorageRoots(context: Context): List<StorageRoot> {
        val map = linkedMapOf<String, StorageRoot>()

        fun addDir(dir: File?, labelPrefix: String, isUsb: Boolean) {
            if (dir == null || !dir.exists() || !dir.isDirectory || !dir.canRead()) return
            val canonical = try {
                dir.canonicalPath
            } catch (_: Exception) {
                dir.absolutePath
            }
            if (map.containsKey(canonical)) return
            val label = if (isUsb) "$labelPrefix (${dir.name})" else labelPrefix
            map[canonical] = StorageRoot(label, canonical, isUsb)
        }

        addDir(Environment.getExternalStorageDirectory(), "电视内置存储", false)

        // 系统标准接口反推外置存储根目录
        context.getExternalFilesDirs(null)?.forEach { appDir ->
            val p = appDir?.absolutePath ?: return@forEach
            val idx = p.indexOf("/Android/")
            if (idx > 0) {
                val root = File(p.substring(0, idx))
                val c = try { root.canonicalPath } catch (_: Exception) { root.absolutePath }
                if (!isInternalPath(c)) addDir(root, "外接U盘", true)
            }
        }

        // 标准 /storage 挂载点
        File("/storage").listFiles()?.forEach { dir ->
            if (dir.isDirectory && dir.name != "self" && dir.name != "emulated") {
                addDir(dir, "外接U盘", true)
            }
        }

        // 小米电视 Android 6 专属 U 盘挂载点
        listOf("/mnt/usb", "/mnt/udisk", "/mnt/usbotg", "/mnt/media_rw").forEach { base ->
            val baseDir = File(base)
            if (baseDir.exists() && baseDir.isDirectory) {
                val subs = baseDir.listFiles()?.filter { it.isDirectory && it.canRead() }.orEmpty()
                if (subs.isEmpty()) {
                    addDir(baseDir, "外接U盘", true)
                } else {
                    subs.forEach { sub -> addDir(sub, "外接U盘", true) }
                }
            }
        }
        File("/mnt").listFiles()?.forEach { dir ->
            val lower = dir.name.lowercase(Locale.ROOT)
            if (dir.isDirectory && (lower.startsWith("usb") || lower.startsWith("sd") || lower.startsWith("udisk"))) {
                addDir(dir, "外接U盘", true)
            }
        }

        return map.values.toList()
    }

    /**
     * 严格筛选“外接且可写、可用空间 >= 400MB”的 U 盘目录用于第 3 档缓存，绝不返回电视内置闪存
     */
    fun detectWritableUsbCacheDirs(context: Context): List<File> {
        val result = mutableListOf<File>()
        val candidates = mutableListOf<File>()

        // 优先使用外接 U 盘上的应用专属目录（Android 6+ 对自身包目录通常有稳定写入权限）
        context.getExternalFilesDirs(null)?.drop(1)?.forEach { dir ->
            if (dir != null) candidates.add(dir)
        }
        detectStorageRoots(context).filter { it.isExternalUsb }.forEach { root ->
            candidates.add(File(root.path))
        }

        val seen = mutableSetOf<String>()
        for (dir in candidates) {
            val canonical = try { dir.canonicalPath } catch (_: Exception) { dir.absolutePath }
            if (isInternalPath(canonical) || !seen.add(canonical)) continue
            if (isWritableUsbDir(dir)) {
                result.add(dir)
            }
        }
        return result
    }

    fun isWritableUsbDir(dir: File): Boolean {
        return try {
            val canonical = dir.canonicalPath
            if (isInternalPath(canonical)) return false
            if (!dir.exists() || !dir.isDirectory) return false
            val stat = StatFs(canonical)
            if (stat.availableBytes < 350L * 1024 * 1024) return false
            val cacheDir = File(dir, ".shellplayer_cache")
            if (!cacheDir.exists()) cacheDir.mkdirs()
            val probe = File(cacheDir, ".write_probe")
            probe.writeText("ok")
            val ok = probe.exists()
            probe.delete()
            ok
        } catch (_: Exception) {
            false
        }
    }

    fun cleanAllTempCaches(context: Context): Int {
        var count = 0
        // 清理外部 U 盘残留缓存
        detectStorageRoots(context).filter { it.isExternalUsb }.forEach { root ->
            count += deleteCacheFolder(File(root.path, ".shellplayer_cache"))
        }
        context.getExternalFilesDirs(null)?.forEach { dir ->
            if (dir != null) count += deleteCacheFolder(File(dir, ".shellplayer_cache"))
        }
        // 清理 App 自身临时缓存目录（字幕/缩略图缓存）
        count += deleteCacheFolder(File(context.cacheDir, "shell_temp"))
        return count
    }

    private fun deleteCacheFolder(folder: File): Int {
        if (!folder.exists() || !folder.isDirectory) return 0
        var removed = 0
        folder.listFiles()?.forEach { f ->
            if (f.isFile && f.delete()) removed++
        }
        return removed
    }
}

class LocalMediaSource : MediaSource {
    override fun listDirectory(path: String): List<MediaEntry> {
        val dir = File(path)
        if (!dir.exists() || !dir.isDirectory || !dir.canRead()) {
            throw IllegalStateException("目录不可读或外接 U 盘未连接：$path")
        }
        val files = dir.listFiles() ?: return emptyList()
        val subtitleBases = files
            .filter { it.isFile && MediaFormats.isSubtitle(it.name) }
            .map { MediaFormats.baseNameOf(it.name).lowercase(Locale.ROOT) }
            .toSet()

        val entries = mutableListOf<MediaEntry>()
        for (f in files) {
            if (f.name.startsWith(".")) continue
            if (f.isDirectory) {
                entries.add(MediaEntry(f.name, f.absolutePath, true, 0L, f.lastModified()))
            } else if (MediaFormats.isVideo(f.name)) {
                val base = MediaFormats.baseNameOf(f.name).lowercase(Locale.ROOT)
                val hasSub = subtitleBases.any { it == base || it.startsWith("$base.") }
                entries.add(MediaEntry(f.name, f.absolutePath, false, f.length(), f.lastModified(), hasSub))
            }
        }
        return entries
    }

    override fun getFileLength(path: String): Long = File(path).length()

    override fun openRandomAccess(path: String): RandomAccessStream {
        val raf = RandomAccessFile(File(path), "r")
        return object : RandomAccessStream {
            override fun length(): Long = raf.length()
            override fun seek(position: Long) = raf.seek(position)
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = raf.read(buffer, offset, length)
            override fun close() = raf.close()
        }
    }
}

class SmbMediaSource(private val config: ShortcutItem) : MediaSource {

    @Volatile
    private var activeDialect: SmbDialect = resolveInitialDialect()

    private fun resolveInitialDialect(): SmbDialect {
        if (config.dialect != SmbDialect.AUTO) return config.dialect
        return if (config.negotiatedDialect.isNotBlank()) {
            SmbDialect.fromName(config.negotiatedDialect)
        } else {
            SmbDialect.AUTO
        }
    }

    private fun buildContext(dialect: SmbDialect): CIFSContext {
        val props = Properties().apply {
            setProperty("jcifs.smb.client.connTimeout", "5000")
            setProperty("jcifs.smb.client.responseTimeout", "12000")
            setProperty("jcifs.smb.client.soTimeout", "15000")
            setProperty("jcifs.smb.client.dfs.disabled", "true")
            setProperty("jcifs.resolveOrder", "DNS")
            when (dialect) {
                SmbDialect.SMB3 -> {
                    setProperty("jcifs.smb.client.minVersion", "SMB300")
                    setProperty("jcifs.smb.client.maxVersion", "SMB311")
                    setProperty("jcifs.smb.client.useSMB2Negotiation", "true")
                }
                SmbDialect.SMB2 -> {
                    setProperty("jcifs.smb.client.minVersion", "SMB202")
                    setProperty("jcifs.smb.client.maxVersion", "SMB210")
                    setProperty("jcifs.smb.client.useSMB2Negotiation", "true")
                }
                SmbDialect.SMB1 -> {
                    setProperty("jcifs.smb.client.minVersion", "SMB1")
                    setProperty("jcifs.smb.client.maxVersion", "SMB1")
                    setProperty("jcifs.smb.client.useSMB2Negotiation", "false")
                }
                SmbDialect.AUTO -> {
                    setProperty("jcifs.smb.client.minVersion", "SMB1")
                    setProperty("jcifs.smb.client.maxVersion", "SMB311")
                }
            }
        }
        val base = BaseContext(PropertyConfiguration(props))
        return if (config.username.isBlank()) {
            base.withAnonymousCredentials()
        } else {
            base.withCredentials(NtlmPasswordAuthenticator(null, config.username, config.password))
        }
    }

    private fun buildSmbUrl(relativePath: String, isDir: Boolean): String {
        val hostPart = if (config.port != 445 && config.port > 0) "${config.host}:${config.port}" else config.host
        val cleanShare = config.share.trim('/')
        val cleanPath = relativePath.trim('/')
        val sb = StringBuilder("smb://").append(hostPart).append("/")
        if (cleanShare.isNotBlank()) {
            sb.append(cleanShare).append("/")
        }
        if (cleanPath.isNotBlank()) {
            sb.append(cleanPath)
            if (isDir) sb.append("/")
        }
        return sb.toString()
    }

    private fun <T> executeWithAutoDialect(block: (CIFSContext, SmbDialect) -> T): T {
        val candidates = if (activeDialect != SmbDialect.AUTO) {
            listOf(activeDialect)
        } else {
            listOf(SmbDialect.SMB3, SmbDialect.SMB2, SmbDialect.SMB1)
        }

        var lastError: Exception? = null
        for (dialect in candidates) {
            try {
                val ctx = buildContext(dialect)
                val result = block(ctx, dialect)
                activeDialect = dialect
                return result
            } catch (e: SmbAuthException) {
                throw e // 账密错误直接抛出，无需继续降级浪费时间
            } catch (e: Exception) {
                lastError = e
                // 网络根本不通时直接中断降级
                if (isNetworkUnreachable(e)) throw e
            }
        }
        throw lastError ?: IllegalStateException("SMB 连接失败")
    }

    override fun listDirectory(path: String): List<MediaEntry> {
        return executeWithAutoDialect { ctx, _ ->
            val url = buildSmbUrl(path, true)
            val dir = SmbFile(url, ctx)
            val children = dir.listFiles() ?: return@executeWithAutoDialect emptyList()

            val subBases = children
                .filter { !it.isDirectory && MediaFormats.isSubtitle(it.name.trimEnd('/')) }
                .map { MediaFormats.baseNameOf(it.name.trimEnd('/')).lowercase(Locale.ROOT) }
                .toSet()

            val result = mutableListOf<MediaEntry>()
            val baseRel = path.trim('/')
            for (child in children) {
                val rawName = child.name.trimEnd('/')
                if (rawName.startsWith(".") || rawName.endsWith("$")) continue
                val childRel = if (baseRel.isEmpty()) rawName else "$baseRel/$rawName"
                if (child.isDirectory) {
                    result.add(MediaEntry(rawName, childRel, true, 0L, child.lastModified()))
                } else if (MediaFormats.isVideo(rawName)) {
                    val baseName = MediaFormats.baseNameOf(rawName).lowercase(Locale.ROOT)
                    val hasSub = subBases.any { it == baseName || it.startsWith("$baseName.") }
                    result.add(MediaEntry(rawName, childRel, false, child.length(), child.lastModified(), hasSub))
                }
            }
            result
        }
    }

    override fun getFileLength(path: String): Long {
        return executeWithAutoDialect { ctx, _ ->
            SmbFile(buildSmbUrl(path, false), ctx).length()
        }
    }

    override fun openRandomAccess(path: String): RandomAccessStream {
        return executeWithAutoDialect { ctx, _ ->
            val smbFile = SmbFile(buildSmbUrl(path, false), ctx)
            val raf = smbFile.openRandomAccess("r")
            val len = raf.length()
            object : RandomAccessStream {
                override fun length(): Long = len
                override fun seek(position: Long) = raf.seek(position)
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int = raf.read(buffer, offset, length)
                override fun close() = raf.close()
            }
        }
    }

    companion object {
        private fun isNetworkUnreachable(e: Throwable): Boolean {
            var cur: Throwable? = e
            while (cur != null) {
                if (cur is ConnectException || cur is UnknownHostException || cur is SocketTimeoutException) {
                    return true
                }
                cur = cur.cause
            }
            return false
        }

        /**
         * 测试 SMB 连接：按 SMB 3.0 → 2.0 → 1.0 自动降级探测并返回真实协商版本与可用共享目录
         */
        fun testConnection(config: ShortcutItem): SmbTestResult {
            if (config.host.isBlank()) {
                return SmbTestResult(false, null, "请填写服务器 IP 或主机名")
            }
            val tryOrder = if (config.dialect == SmbDialect.AUTO) {
                listOf(SmbDialect.SMB3, SmbDialect.SMB2, SmbDialect.SMB1)
            } else {
                listOf(config.dialect)
            }

            val errors = mutableListOf<String>()
            for (dialect in tryOrder) {
                try {
                    val probeConfig = config.copy(dialect = dialect, negotiatedDialect = "")
                    val source = SmbMediaSource(probeConfig)
                    val entries = source.listDirectory(config.path)
                    val shares = if (config.share.isBlank()) {
                        entries.filter { it.isDirectory }.map { it.name }
                    } else emptyList()
                    return SmbTestResult(
                        success = true,
                        negotiatedDialect = dialect,
                        message = "连接成功 · 已协商协议：${dialect.label}（共 ${entries.size} 项）",
                        shares = shares
                    )
                } catch (e: SmbAuthException) {
                    return SmbTestResult(false, null, "认证失败：账号或密码不正确（${e.message}）")
                } catch (e: Exception) {
                    if (isNetworkUnreachable(e)) {
                        return SmbTestResult(false, null, "网络不通或端口超时：请检查 IP、端口或 VPN 是否在线")
                    }
                    val msg = e.message ?: e.javaClass.simpleName
                    if (msg.contains("BAD_NETWORK_NAME", ignoreCase = true)) {
                        return SmbTestResult(false, null, "共享目录不存在：请检查共享名“${config.share}”，或留空自动枚举")
                    }
                    errors.add("${dialect.name}: $msg")
                }
            }
            return SmbTestResult(false, null, "所有 SMB 版本均协商失败：${errors.lastOrNull() ?: "未知错误"}")
        }
    }
}
