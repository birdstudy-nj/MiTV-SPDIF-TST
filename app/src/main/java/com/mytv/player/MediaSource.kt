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
import java.io.ByteArrayOutputStream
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
    fun listSubtitles(dirPath: String): List<MediaEntry>
    fun getFileLength(path: String): Long
    fun openRandomAccess(path: String): RandomAccessStream
    fun readSmallFile(path: String, maxBytes: Int = 8 * 1024 * 1024): ByteArray
}

object MediaPathHelper {
    fun parentDir(type: SourceType, filePath: String): String {
        return when (type) {
            SourceType.LOCAL -> File(filePath).parent ?: ""
            SourceType.SMB -> {
                val clean = filePath.trim('/')
                val slash = clean.lastIndexOf('/')
                if (slash > 0) clean.substring(0, slash) else ""
            }
        }
    }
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

        context.getExternalFilesDirs(null)?.forEach { appDir ->
            val p = appDir?.absolutePath ?: return@forEach
            val idx = p.indexOf("/Android/")
            if (idx > 0) {
                val root = File(p.substring(0, idx))
                val c = try { root.canonicalPath } catch (_: Exception) { root.absolutePath }
                if (!isInternalPath(c)) addDir(root, "外接U盘", true)
            }
        }

        File("/storage").listFiles()?.forEach { dir ->
            if (dir.isDirectory && dir.name != "self" && dir.name != "emulated") {
                addDir(dir, "外接U盘", true)
            }
        }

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

    fun detectWritableUsbCacheDirs(context: Context): List<File> {
        val result = mutableListOf<File>()
        val candidates = mutableListOf<File>()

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
        detectStorageRoots(context).filter { it.isExternalUsb }.forEach { root ->
            count += deleteCacheFolder(File(root.path, ".shellplayer_cache"))
        }
        context.getExternalFilesDirs(null)?.forEach { dir ->
            if (dir != null) count += deleteCacheFolder(File(dir, ".shellplayer_cache"))
        }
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

    override fun listSubtitles(dirPath: String): List<MediaEntry> {
        val dir = File(dirPath)
        if (!dir.exists() || !dir.isDirectory || !dir.canRead()) return emptyList()
        return dir.listFiles()
            ?.filter { it.isFile && !it.name.startsWith(".") && MediaFormats.isSubtitle(it.name) }
            ?.map { MediaEntry(it.name, it.absolutePath, false, it.length(), it.lastModified()) }
            ?.sortedWith(compareBy(NaturalOrderComparator) { it.name })
            .orEmpty()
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

    override fun readSmallFile(path: String, maxBytes: Int): ByteArray {
        val f = File(path)
        val len = f.length().coerceAtMost(maxBytes.toLong()).toInt().coerceAtLeast(0)
        val out = ByteArray(len)
        f.inputStream().use { ins ->
            var off = 0
            while (off < len) {
                val n = ins.read(out, off, len - off)
                if (n <= 0) break
                off += n
            }
            return if (off == len) out else out.copyOf(off)
        }
    }
}

class SmbMediaSource(private val config: ShortcutItem) : MediaSource {

    @Volatile
    private var preferredDialect: SmbDialect? = resolvePreferredDialect()

    private fun resolvePreferredDialect(): SmbDialect? {
        if (config.negotiatedDialect.isNotBlank()) {
            val d = SmbDialect.fromName(config.negotiatedDialect)
            if (d != SmbDialect.AUTO) return d
        }
        return if (config.dialect != SmbDialect.AUTO) config.dialect else null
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
        val order = linkedSetOf<SmbDialect>()
        preferredDialect?.let { order.add(it) }
        order.add(SmbDialect.SMB3)
        order.add(SmbDialect.SMB2)
        order.add(SmbDialect.SMB1)

        var lastError: Exception? = null
        for (dialect in order) {
            try {
                val ctx = buildContext(dialect)
                val result = block(ctx, dialect)
                preferredDialect = dialect
                return result
            } catch (e: SmbAuthException) {
                throw e
            } catch (e: Exception) {
                lastError = e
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
                .filter {
                    val isDir = try { it.isDirectory } catch (_: Exception) { true }
                    !isDir && MediaFormats.isSubtitle(it.name.trimEnd('/'))
                }
                .map { MediaFormats.baseNameOf(it.name.trimEnd('/')).lowercase(Locale.ROOT) }
                .toSet()

            val result = mutableListOf<MediaEntry>()
            val baseRel = path.trim('/')
            for (child in children) {
                val rawName = child.name.trimEnd('/')
                if (rawName.startsWith(".") || rawName.endsWith("$")) continue
                val childRel = if (baseRel.isEmpty()) rawName else "$baseRel/$rawName"
                val isDir = try { child.isDirectory } catch (_: Exception) { true }
                val mtime = try { child.lastModified() } catch (_: Exception) { 0L }
                if (isDir) {
                    result.add(MediaEntry(rawName, childRel, true, 0L, mtime))
                } else if (MediaFormats.isVideo(rawName)) {
                    val baseName = MediaFormats.baseNameOf(rawName).lowercase(Locale.ROOT)
                    val hasSub = subBases.any { it == baseName || it.startsWith("$baseName.") }
                    val len = try { child.length() } catch (_: Exception) { 0L }
                    result.add(MediaEntry(rawName, childRel, false, len, mtime, hasSub))
                }
            }
            result
        }
    }

    override fun listSubtitles(dirPath: String): List<MediaEntry> {
        return try {
            executeWithAutoDialect { ctx, _ ->
                val url = buildSmbUrl(dirPath, true)
                val children = SmbFile(url, ctx).listFiles() ?: return@executeWithAutoDialect emptyList()
                val baseRel = dirPath.trim('/')
                val result = mutableListOf<MediaEntry>()
                for (child in children) {
                    val rawName = child.name.trimEnd('/')
                    if (rawName.startsWith(".") || rawName.endsWith("$")) continue
                    val isDir = try { child.isDirectory } catch (_: Exception) { true }
                    if (!isDir && MediaFormats.isSubtitle(rawName)) {
                        val childRel = if (baseRel.isEmpty()) rawName else "$baseRel/$rawName"
                        val len = try { child.length() } catch (_: Exception) { 0L }
                        val mtime = try { child.lastModified() } catch (_: Exception) { 0L }
                        result.add(MediaEntry(rawName, childRel, false, len, mtime))
                    }
                }
                result.sortedWith(compareBy(NaturalOrderComparator) { it.name })
            }
        } catch (_: Exception) {
            emptyList()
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

    override fun readSmallFile(path: String, maxBytes: Int): ByteArray {
        return executeWithAutoDialect { ctx, _ ->
            val smbFile = SmbFile(buildSmbUrl(path, false), ctx)
            val baos = ByteArrayOutputStream()
            val buf = ByteArray(32 * 1024)
            var total = 0
            smbFile.openInputStream().use { ins ->
                while (total < maxBytes) {
                    val toRead = minOf(buf.size, maxBytes - total)
                    val n = ins.read(buf, 0, toRead)
                    if (n <= 0) break
                    baos.write(buf, 0, n)
                    total += n
                }
            }
            baos.toByteArray()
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

        fun testConnection(config: ShortcutItem): SmbTestResult {
            if (config.host.isBlank()) {
                return SmbTestResult(false, null, "请填写服务器 IP 或主机名")
            }
            val tryOrder = listOf(SmbDialect.SMB3, SmbDialect.SMB2, SmbDialect.SMB1)
            val errors = mutableListOf<String>()

            for (dialect in tryOrder) {
                try {
                    val probeConfig = config.copy(dialect = dialect, negotiatedDialect = dialect.name)
                    val source = SmbMediaSource(probeConfig)
                    val entries = source.listDirectory(config.path)
                    val shares = if (config.share.isBlank() && config.path.isBlank()) {
                        entries.filter { it.isDirectory }.map { it.name }
                    } else emptyList()
                    return SmbTestResult(
                        success = true,
                        negotiatedDialect = dialect,
                        message = "连接成功 · 已自动探测为 ${dialect.label}（共 ${entries.size} 项）",
                        shares = shares
                    )
                } catch (e: SmbAuthException) {
                    return SmbTestResult(false, null, "认证失败：账号或密码不正确")
                } catch (e: Exception) {
                    if (isNetworkUnreachable(e)) {
                        return SmbTestResult(false, null, "网络不通或端口超时：请检查 IP、端口或 VPN 是否在线")
                    }
                    errors.add("${dialect.name}: ${e.message ?: e.javaClass.simpleName}")
                }
            }
            return SmbTestResult(false, null, "SMB 3.0/2.0/1.0 均探测失败：${errors.lastOrNull() ?: "未知错误"}")
        }
    }
}
