package com.mytv.player

import android.content.Context
import android.os.Environment
import android.os.StatFs
import android.util.Xml
import jcifs.CIFSContext
import jcifs.config.PropertyConfiguration
import jcifs.context.BaseContext
import jcifs.smb.NtlmPasswordAuthenticator
import jcifs.smb.SmbAuthException
import jcifs.smb.SmbFile
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPClientConfig
import org.apache.commons.net.ftp.FTPFile
import org.apache.commons.net.ftp.FTPFileEntryParser
import org.apache.commons.net.ftp.FTPFileEntryParserImpl
import org.apache.commons.net.ftp.FTPReply
import org.apache.commons.net.ftp.parser.DefaultFTPFileEntryParserFactory
import org.apache.commons.net.ftp.parser.FTPFileEntryParserFactory
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.io.StringReader
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.UnknownHostException
import java.nio.charset.Charset
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.Properties
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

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

data class SourceTestResult(
    val success: Boolean,
    val negotiatedDialect: SmbDialect? = null,
    val message: String,
    val shares: List<String> = emptyList()
)

object MediaSourceFactory {
    fun create(shortcut: ShortcutItem): MediaSource {
        return when (shortcut.type) {
            SourceType.LOCAL -> LocalMediaSource()
            SourceType.SMB -> SmbMediaSource(shortcut)
            SourceType.FTP -> FtpMediaSource(shortcut)
            SourceType.WEBDAV -> WebDavMediaSource(shortcut)
        }
    }

    fun testConnection(shortcut: ShortcutItem): SourceTestResult {
        return when (shortcut.type) {
            SourceType.SMB -> SmbMediaSource.testConnection(shortcut)
            SourceType.FTP -> FtpMediaSource.testConnection(shortcut)
            SourceType.WEBDAV -> WebDavMediaSource.testConnection(shortcut)
            SourceType.LOCAL -> {
                val ok = File(shortcut.path).let { it.exists() && it.canRead() }
                SourceTestResult(ok, null, if (ok) "本地目录可访问" else "目录不存在或无权限")
            }
        }
    }
}

object MediaPathHelper {
    fun parentDir(type: SourceType, filePath: String): String {
        return when (type) {
            SourceType.LOCAL -> File(filePath).parent ?: ""
            SourceType.SMB, SourceType.FTP, SourceType.WEBDAV -> {
                val clean = filePath.trim('/')
                val slash = clean.lastIndexOf('/')
                if (slash > 0) clean.substring(0, slash) else ""
            }
        }
    }
}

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

// ==================== 本地 / U 盘驱动 ====================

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

// ==================== SMB 3.0 / 2.0 / 1.0 自动探测驱动 ====================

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

        fun testConnection(config: ShortcutItem): SourceTestResult {
            if (config.host.isBlank()) {
                return SourceTestResult(false, null, "请填写服务器 IP 或主机名")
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
                    return SourceTestResult(
                        success = true,
                        negotiatedDialect = dialect,
                        message = "连接成功 · 已自动探测为 ${dialect.label}（共 ${entries.size} 项）",
                        shares = shares
                    )
                } catch (e: SmbAuthException) {
                    return SourceTestResult(false, null, "认证失败：账号或密码不正确")
                } catch (e: Exception) {
                    if (isNetworkUnreachable(e)) {
                        return SourceTestResult(false, null, "网络不通或端口超时：请检查 IP、端口或 VPN 是否在线")
                    }
                    errors.add("${dialect.name}: ${e.message ?: e.javaClass.simpleName}")
                }
            }
            return SourceTestResult(false, null, "SMB 3.0/2.0/1.0 均探测失败：${errors.lastOrNull() ?: "未知错误"}")
        }
    }
}

// ==================== FTP 驱动（UTF-8/GB18030 自动探测 + 32位溢出大小还原 + NLST 合并） ====================

class FtpMediaSource(private val config: ShortcutItem) : MediaSource {

    private class RawLineRecorder {
        var totalCount = 0
        var failedCount = 0
        var firstSample = ""
        var failedSample = ""

        fun recordRaw(line: String) {
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("total ", ignoreCase = true)) return
            totalCount++
            if (firstSample.isEmpty()) firstSample = t.take(64)
        }

        fun recordFailed(line: String) {
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("total ", ignoreCase = true)) return
            failedCount++
            if (failedSample.isEmpty()) failedSample = t.take(64)
        }
    }

    private class TolerantFtpParserFactory(
        private val recorder: RawLineRecorder
    ) : FTPFileEntryParserFactory {
        private val delegate = DefaultFTPFileEntryParserFactory()

        override fun createFileEntryParser(key: String?): FTPFileEntryParser {
            return TolerantFtpEntryParser(delegate.createFileEntryParser(key), recorder)
        }

        override fun createFileEntryParser(config: FTPClientConfig?): FTPFileEntryParser {
            return TolerantFtpEntryParser(delegate.createFileEntryParser(config), recorder)
        }
    }

    private class TolerantFtpEntryParser(
        private val delegate: FTPFileEntryParser,
        private val recorder: RawLineRecorder
    ) : FTPFileEntryParserImpl() {
        override fun parseFTPEntry(listEntry: String?): FTPFile? {
            if (listEntry.isNullOrBlank()) return null
            recorder.recordRaw(listEntry)
            val parsed = delegate.parseFTPEntry(listEntry) ?: parseFallbackListLine(listEntry)
            if (parsed == null) {
                recorder.recordFailed(listEntry)
            } else if (parsed.size < 0L) {
                parsed.size = normalizeFtpSize(parsed.size)
            }
            return parsed
        }
    }

    private fun serverKey(): String = "${config.host.trim()}:${if (config.port > 0) config.port else 21}"

    private fun openClient(encoding: String, recorder: RawLineRecorder? = null): FTPClient {
        val ftp = FTPClient()
        ftp.controlEncoding = encoding
        ftp.connectTimeout = 6000
        ftp.defaultTimeout = 12000
        if (recorder != null) {
            ftp.setParserFactory(TolerantFtpParserFactory(recorder))
        }
        val p = if (config.port > 0) config.port else 21
        ftp.connect(config.host.trim(), p)
        if (!FTPReply.isPositiveCompletion(ftp.replyCode)) {
            ftp.disconnect()
            throw IOException("FTP 服务器拒绝连接 (${ftp.replyCode})")
        }
        ftp.soTimeout = 15000
        val user = config.username.ifBlank { "anonymous" }
        val pass = if (config.username.isBlank()) "anonymous@" else config.password
        if (!ftp.login(user, pass)) {
            ftp.disconnect()
            throw IOException("FTP 登录认证失败：请检查用户名或密码")
        }
        ftp.enterLocalPassiveMode()
        ftp.setFileType(FTP.BINARY_FILE_TYPE)
        if (encoding.equals("UTF-8", ignoreCase = true)) {
            try {
                ftp.sendCommand("OPTS UTF8 ON")
            } catch (_: Exception) {
            }
        }
        return ftp
    }

    private fun closeQuietly(ftp: FTPClient?) {
        if (ftp == null) return
        try { if (ftp.isConnected) ftp.logout() } catch (_: Exception) {}
        try { if (ftp.isConnected) ftp.disconnect() } catch (_: Exception) {}
    }

    private fun remotePath(path: String): String {
        val clean = path.trim('/')
        return if (clean.isEmpty()) "/" else "/$clean"
    }

    private fun splitParentAndLeaf(path: String): Pair<String, String> {
        val clean = path.trim('/')
        val slash = clean.lastIndexOf('/')
        return if (slash > 0) {
            "/${clean.substring(0, slash)}" to clean.substring(slash + 1)
        } else {
            "/" to clean
        }
    }

    private fun hasNonAscii(text: String): Boolean = text.any { it.code > 127 }

    private fun looksGarbledInUtf8(files: Array<FTPFile>): Boolean {
        return files.any { f ->
            val name = f?.name ?: return@any false
            name.indexOf('\uFFFD') >= 0 || name.any { it in '\u0080'..'\u009F' }
        }
    }

    private fun hasValidCjk(files: Array<FTPFile>): Boolean {
        return files.any { f ->
            val name = f?.name ?: return@any false
            name.any { it in '\u4E00'..'\u9FFF' }
        }
    }

    private fun changeDirectorySafely(ftp: FTPClient, dir: String): Boolean {
        if (dir == "/" || dir.isEmpty()) {
            try { ftp.changeWorkingDirectory("/") } catch (_: Exception) {}
            return true
        }
        if (ftp.changeWorkingDirectory(dir)) return true
        try { ftp.changeWorkingDirectory("/") } catch (_: Exception) {}
        val segments = dir.trim('/').split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return true
        for (seg in segments) {
            if (!ftp.changeWorkingDirectory(seg)) {
                return false
            }
        }
        return true
    }

    private fun querySizeByCommand(ftp: FTPClient, target: String): Pair<Long, String> {
        return try {
            val code = ftp.sendCommand("SIZE", target)
            val reply = ftp.replyString?.trim() ?: "code=$code"
            if (FTPReply.isPositiveCompletion(code)) {
                val afterCode = if (reply.length > 3) reply.substring(3).trim() else reply
                val numStr = SIZE_NUMBER_REGEX.find(afterCode)?.groupValues?.get(1)?.replace(",", "")
                val len = normalizeFtpSize(numStr?.toLongOrNull())
                len to reply
            } else {
                0L to reply
            }
        } catch (e: Exception) {
            0L to (e.message ?: e.javaClass.simpleName)
        }
    }

    private fun querySizeByStat(ftp: FTPClient, target: String): Long {
        return try {
            val code = ftp.sendCommand("STAT", target)
            if (!FTPReply.isPositiveCompletion(code)) return 0L
            val lines = ftp.replyStrings ?: return 0L
            for (line in lines) {
                val parsed = parseFallbackListLine(line)
                if (parsed != null && parsed.size > 0L) return parsed.size
            }
            0L
        } catch (_: Exception) {
            0L
        }
    }

    private fun listInCurrentDir(ftp: FTPClient, recorder: RawLineRecorder): Array<FTPFile> {
        val pwd = try { ftp.printWorkingDirectory() ?: "?" } catch (_: Exception) { "?" }
        val result = mutableListOf<FTPFile>()
        var modeTag = "LIST"

        val hasMlsd = try { ftp.hasFeature("MLSD") } catch (_: Exception) { false }
        if (hasMlsd) {
            val mlsd = try {
                ftp.mlistDir()?.filter { f ->
                    val n = f?.name?.trimEnd('/') ?: ""
                    n.isNotEmpty() && n != "." && n != ".."
                }.orEmpty()
            } catch (_: Exception) {
                emptyList()
            }
            if (mlsd.any { it.isDirectory || isVideoLike(it.name?.trimEnd('/') ?: "") }) {
                lastDiag = "MLSD ${mlsd.size}项 | PWD=$pwd"
                return mlsd.toTypedArray()
            }
            if (mlsd.isNotEmpty()) {
                result.addAll(mlsd)
                modeTag = "MLSD"
            }
        }

        if (result.isEmpty()) {
            val listResult = try {
                ftp.listFiles()?.filter { f ->
                    val n = f?.name?.trimEnd('/') ?: ""
                    n.isNotEmpty() && n != "." && n != ".."
                }.orEmpty()
            } catch (_: Exception) {
                emptyList()
            }
            result.addAll(listResult)
            modeTag = "LIST"
        }

        val hasVideoOrDir = result.any { f ->
            val n = f.name?.trimEnd('/') ?: ""
            f.isDirectory || isVideoLike(n)
        }
        var nlstTotal = -1
        var nlstAdded = 0
        if (result.isEmpty() || recorder.failedCount > 0 || !hasVideoOrDir) {
            val names = try { ftp.listNames() } catch (_: Exception) { null }
            if (names != null) {
                nlstTotal = names.size
                val existing = result.mapNotNull { it.name?.trimEnd('/') }.toMutableSet()
                for (raw in names) {
                    val leaf = raw.trimEnd('/').substringAfterLast('/').trim()
                    if (leaf.isEmpty() || leaf == "." || leaf == ".." || leaf.startsWith(".")) continue
                    if (existing.add(leaf)) {
                        val ext = MediaFormats.extOf(leaf)
                        val isKnownFile = isVideoLike(leaf) || MediaFormats.isSubtitle(leaf) || ext in NON_DIR_EXTS
                        val probedSize = if (isVideoLike(leaf)) querySizeByCommand(ftp, leaf).first else 0L
                        result.add(FTPFile().apply {
                            name = leaf
                            type = if (isKnownFile) FTPFile.FILE_TYPE else FTPFile.DIRECTORY_TYPE
                            size = probedSize
                        })
                        nlstAdded++
                    }
                }
            }
        }

        val failPart = if (recorder.failedCount > 0) " 未解析${recorder.failedCount}[${recorder.failedSample}]" else ""
        val nlstPart = if (nlstTotal >= 0) " NLST=$nlstTotal(+$nlstAdded)" else ""
        val rawSummary = if (recorder.totalCount > 0) "${result.size}/${recorder.totalCount}" else "${result.size}"
        lastDiag = "$modeTag ${rawSummary}项$failPart$nlstPart | PWD=$pwd | 首行=${recorder.firstSample}"
        return result.toTypedArray()
    }

    private fun listRawInCurrentEncoding(ftp: FTPClient, dir: String, recorder: RawLineRecorder): Array<FTPFile> {
        if (!changeDirectorySafely(ftp, dir)) {
            throw IOException("无法进入 FTP 目录：$dir (${ftp.replyString?.trim() ?: ""})")
        }
        return listInCurrentDir(ftp, recorder)
    }

    private fun listRawWithAutoEncoding(path: String): Array<FTPFile> {
        val key = serverKey()
        val dir = remotePath(path)
        val cached = encodingCache[key]
        val gb = chineseFallbackCharset()

        if (cached != null) {
            val rec1 = RawLineRecorder()
            val ftp = openClient(cached, rec1)
            try {
                val files = listRawInCurrentEncoding(ftp, dir, rec1)
                if (cached.equals("UTF-8", true) && looksGarbledInUtf8(files)) {
                    encodingCache[key] = gb
                } else {
                    return files
                }
            } catch (e: IOException) {
                if (hasNonAscii(dir)) {
                    val alt = if (cached.equals("UTF-8", true)) gb else "UTF-8"
                    closeQuietly(ftp)
                    val rec2 = RawLineRecorder()
                    val ftp2 = openClient(alt, rec2)
                    return try {
                        val files2 = listRawInCurrentEncoding(ftp2, dir, rec2)
                        encodingCache[key] = alt
                        files2
                    } finally {
                        closeQuietly(ftp2)
                    }
                }
                throw e
            } finally {
                closeQuietly(ftp)
            }
            val recGb = RawLineRecorder()
            val ftpGb = openClient(gb, recGb)
            return try {
                listRawInCurrentEncoding(ftpGb, dir, recGb)
            } finally {
                closeQuietly(ftpGb)
            }
        }

        var utf8Error: IOException? = null
        val recUtf8 = RawLineRecorder()
        val ftpUtf8 = openClient("UTF-8", recUtf8)
        try {
            val files = listRawInCurrentEncoding(ftpUtf8, dir, recUtf8)
            if (!looksGarbledInUtf8(files)) {
                if (hasValidCjk(files)) {
                    encodingCache[key] = "UTF-8"
                }
                return files
            }
        } catch (e: IOException) {
            if (!hasNonAscii(dir)) throw e
            utf8Error = e
        } finally {
            closeQuietly(ftpUtf8)
        }

        val recGb = RawLineRecorder()
        val ftpGb = openClient(gb, recGb)
        return try {
            val filesGb = listRawInCurrentEncoding(ftpGb, dir, recGb)
            encodingCache[key] = gb
            filesGb
        } catch (e: IOException) {
            throw utf8Error ?: e
        } finally {
            closeQuietly(ftpGb)
        }
    }

    private fun encodingTryOrder(path: String): List<String> {
        val gb = chineseFallbackCharset()
        val cached = encodingCache[serverKey()]
        if (cached != null) {
            return if (hasNonAscii(path)) {
                val other = if (cached.equals("UTF-8", true)) gb else "UTF-8"
                listOf(cached, other)
            } else {
                listOf(cached)
            }
        }
        return if (hasNonAscii(path)) listOf("UTF-8", gb) else listOf("UTF-8")
    }

    private fun openFileStream(ftp: FTPClient, path: String, restartOffset: Long = 0L): Pair<InputStream?, String> {
        val (parent, leaf) = splitParentAndLeaf(path)
        var firstReply = ""
        if (leaf.isNotEmpty() && changeDirectorySafely(ftp, parent)) {
            if (restartOffset > 0L) ftp.restartOffset = restartOffset
            val s = ftp.retrieveFileStream(leaf)
            if (s != null) return s to ""
            firstReply = ftp.replyString?.trim() ?: ""
        }
        val rp = remotePath(path)
        if (restartOffset > 0L) ftp.restartOffset = restartOffset
        val s2 = ftp.retrieveFileStream(rp)
        return s2 to firstReply.ifBlank { ftp.replyString?.trim() ?: "未知错误" }
    }

    override fun listDirectory(path: String): List<MediaEntry> {
        val files = listRawWithAutoEncoding(path)
        val subBases = files
            .filter { it != null && !it.isDirectory && MediaFormats.isSubtitle(it.name) }
            .map { MediaFormats.baseNameOf(it.name).lowercase(Locale.ROOT) }
            .toSet()

        val baseRel = path.trim('/')
        val out = mutableListOf<MediaEntry>()
        for (f in files) {
            if (f == null) continue
            val name = f.name?.trimEnd('/') ?: continue
            if (name.isEmpty() || name == "." || name == ".." || name.startsWith(".")) continue
            val rel = if (baseRel.isEmpty()) name else "$baseRel/$name"
            val mtime = f.timestamp?.timeInMillis ?: 0L
            when {
                f.isDirectory -> out.add(MediaEntry(name, rel, true, 0L, mtime))
                isVideoLike(name) -> {
                    val base = MediaFormats.baseNameOf(name).lowercase(Locale.ROOT)
                    val hasSub = subBases.any { it == base || it.startsWith("$base.") }
                    out.add(MediaEntry(name, rel, false, normalizeFtpSize(f.size), mtime, hasSub))
                }
                f.isSymbolicLink && MediaFormats.extOf(name).isEmpty() -> {
                    out.add(MediaEntry(name, rel, true, 0L, mtime))
                }
            }
        }
        return out
    }

    override fun listSubtitles(dirPath: String): List<MediaEntry> {
        return try {
            val files = listRawWithAutoEncoding(dirPath)
            val baseRel = dirPath.trim('/')
            files.filter { it != null && !it.isDirectory && !it.name.startsWith(".") && MediaFormats.isSubtitle(it.name) }
                .map { f ->
                    val rel = if (baseRel.isEmpty()) f.name else "$baseRel/${f.name}"
                    MediaEntry(f.name, rel, false, normalizeFtpSize(f.size), f.timestamp?.timeInMillis ?: 0L)
                }
                .sortedWith(compareBy(NaturalOrderComparator) { it.name })
        } catch (_: Exception) {
            emptyList()
        }
    }

    override fun getFileLength(path: String): Long {
        val rp = remotePath(path)
        val (parent, leaf) = splitParentAndLeaf(path)
        val diagNotes = mutableListOf<String>()

        for (enc in encodingTryOrder(path)) {
            val rec = RawLineRecorder()
            val ftp = openClient(enc, rec)
            try {
                if (leaf.isNotEmpty() && changeDirectorySafely(ftp, parent)) {
                    val (szLeaf, replyLeaf) = querySizeByCommand(ftp, leaf)
                    if (szLeaf > 0L) {
                        if (hasNonAscii(path)) encodingCache[serverKey()] = enc
                        lastSizeDiag = "SIZE=$szLeaf"
                        return szLeaf
                    }
                    diagNotes.add("SIZE:$replyLeaf")

                    val mlstLeaf = try { normalizeFtpSize(ftp.mlistFile(leaf)?.size) } catch (_: Exception) { 0L }
                    if (mlstLeaf > 0L) {
                        if (hasNonAscii(path)) encodingCache[serverKey()] = enc
                        lastSizeDiag = "MLST=$mlstLeaf"
                        return mlstLeaf
                    }

                    val statLeaf = querySizeByStat(ftp, leaf)
                    if (statLeaf > 0L) {
                        if (hasNonAscii(path)) encodingCache[serverKey()] = enc
                        lastSizeDiag = "STAT=$statLeaf"
                        return statLeaf
                    }

                    val found = listInCurrentDir(ftp, rec).firstOrNull { it.name?.trimEnd('/') == leaf }
                    val foundSz = normalizeFtpSize(found?.size)
                    if (foundSz > 0L) {
                        if (hasNonAscii(path)) encodingCache[serverKey()] = enc
                        lastSizeDiag = "LIST=$foundSz"
                        return foundSz
                    }
                } else {
                    diagNotes.add("CWD失败:${ftp.replyString?.trim() ?: ""}")
                }

                val (szFull, replyFull) = querySizeByCommand(ftp, rp)
                if (szFull > 0L) {
                    if (hasNonAscii(path)) encodingCache[serverKey()] = enc
                    lastSizeDiag = "SIZE=$szFull"
                    return szFull
                }
                if (diagNotes.isEmpty()) diagNotes.add("SIZE:$replyFull")
            } catch (e: Exception) {
                diagNotes.add(e.message ?: e.javaClass.simpleName)
            } finally {
                closeQuietly(ftp)
            }
        }
        lastSizeDiag = diagNotes.firstOrNull() ?: "无响应"
        return 0L
    }

    override fun openRandomAccess(path: String): RandomAccessStream {
        val totalLen = getFileLength(path)
        return object : RandomAccessStream {
            private var client: FTPClient? = null
            private var ins: InputStream? = null
            private var cursor: Long = 0L
            private var streamPos: Long = -1L

            override fun length(): Long = totalLen

            override fun seek(position: Long) {
                cursor = position.coerceAtLeast(0L)
            }

            private fun ensureStream() {
                if (ins != null && streamPos == cursor) return
                closeStreamOnly()
                var lastErr = "无法打开文件流"
                for (enc in encodingTryOrder(path)) {
                    val ftp = openClient(enc)
                    val (s, err) = openFileStream(ftp, path, cursor)
                    if (s != null) {
                        if (hasNonAscii(path)) encodingCache[serverKey()] = enc
                        client = ftp
                        ins = s
                        streamPos = cursor
                        return
                    }
                    if (err.isNotBlank()) lastErr = err
                    closeQuietly(ftp)
                }
                throw IOException("FTP 打开视频流失败：$lastErr")
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                ensureStream()
                val n = ins!!.read(buffer, offset, length)
                if (n > 0) {
                    cursor += n
                    streamPos += n
                }
                return n
            }

            private fun closeStreamOnly() {
                try { ins?.close() } catch (_: Exception) {}
                ins = null
                try { client?.disconnect() } catch (_: Exception) {}
                client = null
                streamPos = -1L
            }

            override fun close() = closeStreamOnly()
        }
    }

    override fun readSmallFile(path: String, maxBytes: Int): ByteArray {
        var lastErr = "无法读取 FTP 文件"
        for (enc in encodingTryOrder(path)) {
            val ftp = openClient(enc)
            try {
                val (s, err) = openFileStream(ftp, path, 0L)
                if (s != null) {
                    if (hasNonAscii(path)) encodingCache[serverKey()] = enc
                    val baos = ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    var total = 0
                    s.use { ins ->
                        while (total < maxBytes) {
                            val n = ins.read(buf, 0, minOf(buf.size, maxBytes - total))
                            if (n <= 0) break
                            baos.write(buf, 0, n)
                            total += n
                        }
                    }
                    return baos.toByteArray()
                }
                if (err.isNotBlank()) lastErr = err
            } finally {
                closeQuietly(ftp)
            }
        }
        throw IOException("无法读取 FTP 文件：$lastErr")
    }

    companion object {
        @Volatile
        var lastDiag: String = ""

        @Volatile
        var lastSizeDiag: String = ""

        private val encodingCache = ConcurrentHashMap<String, String>()
        private val EXTRA_VIDEO_EXTS = setOf("m4v", "vob", "tp", "trp", "asf", "f4v", "3gp", "ogm", "divx")
        private val NON_DIR_EXTS = setOf(
            "nfo", "jpg", "jpeg", "png", "webp", "bmp", "gif", "txt", "zip", "rar", "7z",
            "pdf", "ini", "db", "xml", "json", "exe", "dll", "idx", "sup", "sub", "torrent", "sfv", "md5"
        )

        private val SIZE_NUMBER_REGEX = Regex("""(-?\d[\d,]*)""")
        private val WIN_LIST_REGEX = Regex(
            """^\d{2,4}[-/]\d{1,2}[-/]\d{2,4}\s+(?:[上下]午\s*)?\d{1,2}:\d{2}(?::\d{2})?(?:\s*[APap][Mm])?\s*(?:(<DIR>)|(-?[\d,]+))\s+(.+)$"""
        )
        private val UNIX_DATE_NAME_REGEX = Regex(
            """\s+(?:(?:[A-Za-z]{3,4}\s+\d{1,2})|(?:\d{1,2}\s+[A-Za-z]{3,4})|(?:\d{1,2}月\s*\d{1,2}日?))\s+(?:\d{4}|\d{1,2}:\d{2}(?::\d{2})?)\s+(.+)$|\s+\d{4}[-/年]\d{1,2}[-/月]\d{1,2}日?(?:\s+\d{1,2}:\d{2}(?::\d{2})?)?\s+(.+)$"""
        )
        private val TRAILING_SIZE_REGEX = Regex("""(-?\d[\d,]*)$""")

        private fun normalizeFtpSize(raw: Long?): Long {
            if (raw == null || raw == 0L || raw == -1L) return 0L
            if (raw > 0L) return raw
            // 32 位 FTP 服务器在 2GB~4GB 文件上常出现 signed int 溢出为负数，还原为无符号 32 位正数
            if (raw >= Int.MIN_VALUE.toLong()) {
                return raw and 0xFFFFFFFFL
            }
            return 0L
        }

        private fun isVideoLike(name: String): Boolean {
            return MediaFormats.isVideo(name) || MediaFormats.extOf(name) in EXTRA_VIDEO_EXTS
        }

        private fun parseFallbackListLine(raw: String): FTPFile? {
            val line = raw.trimEnd('\r', '\n')
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("total ", ignoreCase = true)) return null

            val winMatch = WIN_LIST_REGEX.find(trimmed)
            if (winMatch != null) {
                val dirTag = winMatch.groupValues[1]
                val sizeStr = winMatch.groupValues[2].replace(",", "")
                val name = winMatch.groupValues[3].trim()
                if (name.isEmpty() || name == "." || name == "..") return null
                return FTPFile().apply {
                    this.name = name
                    this.type = if (dirTag.isNotEmpty()) FTPFile.DIRECTORY_TYPE else FTPFile.FILE_TYPE
                    this.size = normalizeFtpSize(sizeStr.toLongOrNull())
                    this.rawListing = line
                }
            }

            val first = trimmed[0]
            if (first == 'd' || first == '-' || first == 'l') {
                val isDir = first == 'd'
                val isLink = first == 'l'
                val unixMatch = UNIX_DATE_NAME_REGEX.find(trimmed)
                if (unixMatch != null) {
                    val prefixBeforeDate = trimmed.substring(0, unixMatch.range.first).trim()
                    val rawName = unixMatch.groupValues[1].ifEmpty { unixMatch.groupValues[2] }.trim()
                    val name = if (isLink && rawName.contains(" -> ")) {
                        rawName.substringBefore(" -> ").trim()
                    } else rawName
                    if (name.isEmpty() || name == "." || name == "..") return null

                    val sizeStr = TRAILING_SIZE_REGEX.find(prefixBeforeDate)?.groupValues?.get(1)?.replace(",", "")
                    return FTPFile().apply {
                        this.name = name
                        this.type = when {
                            isDir -> FTPFile.DIRECTORY_TYPE
                            isLink && !isVideoLike(name) && !MediaFormats.isSubtitle(name) -> FTPFile.DIRECTORY_TYPE
                            else -> FTPFile.FILE_TYPE
                        }
                        this.size = normalizeFtpSize(sizeStr?.toLongOrNull())
                        this.rawListing = line
                    }
                }
            }
            return null
        }

        private fun chineseFallbackCharset(): String {
            return when {
                Charset.isSupported("GB18030") -> "GB18030"
                Charset.isSupported("GBK") -> "GBK"
                else -> "GB2312"
            }
        }

        fun testConnection(config: ShortcutItem): SourceTestResult {
            if (config.host.isBlank()) {
                return SourceTestResult(false, null, "请填写 FTP 服务器 IP 或主机名")
            }
            return try {
                val key = "${config.host.trim()}:${if (config.port > 0) config.port else 21}"
                encodingCache.remove(key)
                val entries = FtpMediaSource(config).listDirectory(config.path)
                val encLabel = encodingCache[key] ?: "UTF-8/自动"
                SourceTestResult(true, null, "FTP 连接成功 · 编码 $encLabel（共 ${entries.size} 项）")
            } catch (e: Exception) {
                SourceTestResult(false, null, "FTP 连接失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }
}

// ==================== WebDAV 驱动（兼容 Alist / NAS / 自签名 HTTPS） ====================

class WebDavMediaSource(private val config: ShortcutItem) : MediaSource {

    private val baseUrl: String = normalizeBaseUrl(config.host)
    private val basePathDecoded: String = extractDecodedPath(baseUrl).trimEnd('/')
    private val authHeader: String? = if (config.username.isNotBlank()) {
        Credentials.basic(config.username, config.password, Charsets.UTF_8)
    } else null

    private fun buildUrl(relativePath: String, isDir: Boolean): String {
        val clean = relativePath.trim('/')
        if (clean.isEmpty()) return if (isDir) "$baseUrl/" else baseUrl
        val encoded = clean.split("/")
            .filter { it.isNotEmpty() }
            .joinToString("/") { seg ->
                URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
            }
        return if (isDir) "$baseUrl/$encoded/" else "$baseUrl/$encoded"
    }

    private fun reqBuilder(url: String): Request.Builder {
        val b = Request.Builder().url(url)
        if (authHeader != null) b.header("Authorization", authHeader)
        return b
    }

    private data class DavItem(
        val name: String,
        val relPath: String,
        val isDir: Boolean,
        val size: Long,
        val lastModified: Long
    )

    private fun propfind(relativePath: String): List<DavItem> {
        val url = buildUrl(relativePath, true)
        val body = """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:allprop/></d:propfind>"""
            .toRequestBody("application/xml; charset=utf-8".toMediaType())

        val req = reqBuilder(url)
            .method("PROPFIND", body)
            .header("Depth", "1")
            .build()

        val xmlText = sharedClient.newCall(req).execute().use { resp ->
            when (resp.code) {
                401, 403 -> throw IOException("WebDAV 认证失败 (${resp.code})：请检查账号密码")
                404 -> throw IOException("WebDAV 目录不存在 (404)")
            }
            if (resp.code !in 200..299) {
                throw IOException("WebDAV 请求失败 (HTTP ${resp.code})")
            }
            resp.body?.string() ?: ""
        }

        val currentFullDecoded = listOf(basePathDecoded, relativePath.trim('/'))
            .filter { it.isNotBlank() }
            .joinToString("/")
            .trim('/')

        return parsePropfindXml(xmlText, currentFullDecoded)
    }

    private fun parsePropfindXml(xmlText: String, currentFullDecoded: String): List<DavItem> {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setInput(StringReader(xmlText))

        val items = mutableListOf<DavItem>()
        var inResponse = false
        var inResourceType = false
        var curHref = ""
        var curIsDir = false
        var curSize = 0L
        var curModified = 0L
        var curTag = ""

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val name = parser.name?.lowercase(Locale.ROOT) ?: ""
                    curTag = name
                    when (name) {
                        "response" -> {
                            inResponse = true
                            curHref = ""
                            curIsDir = false
                            curSize = 0L
                            curModified = 0L
                        }
                        "resourcetype" -> if (inResponse) inResourceType = true
                        "collection" -> if (inResponse && inResourceType) curIsDir = true
                    }
                }
                XmlPullParser.TEXT -> {
                    if (inResponse) {
                        val txt = parser.text?.trim() ?: ""
                        if (txt.isNotEmpty()) {
                            when (curTag) {
                                "href" -> curHref += txt
                                "getcontentlength" -> curSize = txt.toLongOrNull() ?: curSize
                                "getlastmodified" -> curModified = parseHttpDate(txt)
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    val name = parser.name?.lowercase(Locale.ROOT) ?: ""
                    curTag = ""
                    when (name) {
                        "resourcetype" -> inResourceType = false
                        "response" -> {
                            inResponse = false
                            if (curHref.isNotBlank()) {
                                val decodedFull = extractDecodedPath(curHref).trim('/')
                                if (decodedFull != currentFullDecoded) {
                                    val basePrefix = basePathDecoded.trim('/')
                                    val rel = when {
                                        basePrefix.isEmpty() -> decodedFull
                                        decodedFull.startsWith("$basePrefix/") -> decodedFull.removePrefix("$basePrefix/")
                                        decodedFull == basePrefix -> ""
                                        else -> decodedFull
                                    }.trim('/')
                                    val leafName = rel.substringAfterLast('/')
                                    if (leafName.isNotBlank() && !leafName.startsWith(".")) {
                                        val isDirectory = curIsDir || curHref.endsWith("/")
                                        items.add(DavItem(leafName, rel, isDirectory, curSize, curModified))
                                    }
                                }
                            }
                        }
                    }
                }
            }
            event = parser.next()
        }
        return items
    }

    override fun listDirectory(path: String): List<MediaEntry> {
        val raw = propfind(path)
        val subBases = raw
            .filter { !it.isDir && MediaFormats.isSubtitle(it.name) }
            .map { MediaFormats.baseNameOf(it.name).lowercase(Locale.ROOT) }
            .toSet()

        val out = mutableListOf<MediaEntry>()
        for (item in raw) {
            if (item.isDir) {
                out.add(MediaEntry(item.name, item.relPath, true, 0L, item.lastModified))
            } else if (MediaFormats.isVideo(item.name)) {
                val base = MediaFormats.baseNameOf(item.name).lowercase(Locale.ROOT)
                val hasSub = subBases.any { it == base || it.startsWith("$base.") }
                out.add(MediaEntry(item.name, item.relPath, false, item.size, item.lastModified, hasSub))
            }
        }
        return out
    }

    override fun listSubtitles(dirPath: String): List<MediaEntry> {
        return try {
            propfind(dirPath)
                .filter { !it.isDir && MediaFormats.isSubtitle(it.name) }
                .map { MediaEntry(it.name, it.relPath, false, it.size, it.lastModified) }
                .sortedWith(compareBy(NaturalOrderComparator) { it.name })
        } catch (_: Exception) {
            emptyList()
        }
    }

    override fun getFileLength(path: String): Long {
        val url = buildUrl(path, false)
        val headReq = reqBuilder(url).head().build()
        try {
            sharedClient.newCall(headReq).execute().use { resp ->
                val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                if (resp.isSuccessful && len > 0L) return len
            }
        } catch (_: Exception) {
        }

        val probeReq = reqBuilder(url).header("Range", "bytes=0-0").get().build()
        sharedClient.newCall(probeReq).execute().use { resp ->
            val cr = resp.header("Content-Range")
            val total = cr?.substringAfterLast("/")?.toLongOrNull()
            if (total != null && total > 0L) return total
            return resp.header("Content-Length")?.toLongOrNull() ?: 0L
        }
    }

    override fun openRandomAccess(path: String): RandomAccessStream {
        val totalLen = getFileLength(path)
        val url = buildUrl(path, false)
        return object : RandomAccessStream {
            private var activeResp: Response? = null
            private var ins: InputStream? = null
            private var cursor: Long = 0L
            private var streamPos: Long = -1L

            override fun length(): Long = totalLen

            override fun seek(position: Long) {
                cursor = position.coerceAtLeast(0L)
            }

            private fun ensureStream() {
                if (ins != null && streamPos == cursor) return
                closeStreamOnly()
                val req = reqBuilder(url)
                    .header("Range", "bytes=$cursor-")
                    .get()
                    .build()
                val resp = sharedClient.newCall(req).execute()
                if (!resp.isSuccessful && resp.code != 206) {
                    val code = resp.code
                    resp.close()
                    throw IOException("WebDAV 读取流失败 (HTTP $code)")
                }
                val body = resp.body ?: run {
                    resp.close()
                    throw IOException("WebDAV 响应体为空")
                }
                activeResp = resp
                ins = body.byteStream()
                if (resp.code == 200 && cursor > 0L) {
                    var rem = cursor
                    val skipBuf = ByteArray(16 * 1024)
                    while (rem > 0L) {
                        val n = ins!!.read(skipBuf, 0, minOf(skipBuf.size.toLong(), rem).toInt())
                        if (n <= 0) break
                        rem -= n
                    }
                }
                streamPos = cursor
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                ensureStream()
                val n = ins!!.read(buffer, offset, length)
                if (n > 0) {
                    cursor += n
                    streamPos += n
                }
                return n
            }

            private fun closeStreamOnly() {
                try { ins?.close() } catch (_: Exception) {}
                ins = null
                try { activeResp?.close() } catch (_: Exception) {}
                activeResp = null
                streamPos = -1L
            }

            override fun close() = closeStreamOnly()
        }
    }

    override fun readSmallFile(path: String, maxBytes: Int): ByteArray {
        val req = reqBuilder(buildUrl(path, false)).get().build()
        sharedClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("WebDAV 下载失败 (HTTP ${resp.code})")
            val stream = resp.body?.byteStream() ?: return ByteArray(0)
            val baos = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (total < maxBytes) {
                val n = stream.read(buf, 0, minOf(buf.size, maxBytes - total))
                if (n <= 0) break
                baos.write(buf, 0, n)
                total += n
            }
            return baos.toByteArray()
        }
    }

    companion object {
        private val sharedClient: OkHttpClient by lazy {
            val builder = OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .followRedirects(true)
            try {
                val trustAll = object : X509TrustManager {
                    override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {}
                    override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {}
                    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                }
                val sc = SSLContext.getInstance("TLS")
                sc.init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
                builder.sslSocketFactory(sc.socketFactory, trustAll)
                builder.hostnameVerifier { _, _ -> true }
            } catch (_: Exception) {
            }
            builder.build()
        }

        fun normalizeBaseUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isEmpty()) return ""
            return if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
                trimmed
            } else {
                "http://$trimmed"
            }
        }

        private fun extractDecodedPath(urlOrPath: String): String {
            val rawPath = try {
                if (urlOrPath.startsWith("http://", true) || urlOrPath.startsWith("https://", true)) {
                    URI.create(urlOrPath).rawPath ?: ""
                } else {
                    urlOrPath.substringBefore("?")
                }
            } catch (_: Exception) {
                urlOrPath.substringAfter("://", urlOrPath).substringAfter("/", "").let { "/$it" }
            }
            return try {
                URLDecoder.decode(rawPath.replace("+", "%2B"), "UTF-8")
            } catch (_: Exception) {
                rawPath
            }
        }

        private fun parseHttpDate(raw: String): Long {
            val patterns = listOf(
                "EEE, dd MMM yyyy HH:mm:ss zzz",
                "yyyy-MM-dd'T'HH:mm:ss'Z'"
            )
            for (p in patterns) {
                try {
                    val fmt = SimpleDateFormat(p, Locale.US)
                    fmt.timeZone = TimeZone.getTimeZone("GMT")
                    val d = fmt.parse(raw)
                    if (d != null) return d.time
                } catch (_: Exception) {
                }
            }
            return 0L
        }

        fun testConnection(config: ShortcutItem): SourceTestResult {
            if (config.host.isBlank()) {
                return SourceTestResult(false, null, "请填写 WebDAV 服务地址（如 http://192.168.1.9:5244/dav）")
            }
            return try {
                val entries = WebDavMediaSource(config).listDirectory(config.path)
                SourceTestResult(true, null, "WebDAV 连接成功（共 ${entries.size} 项）")
            } catch (e: Exception) {
                SourceTestResult(false, null, "WebDAV 连接失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }
}
