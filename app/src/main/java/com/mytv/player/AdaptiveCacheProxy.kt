package com.mytv.player

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

object AdaptiveCacheProxy {

    private const val CHUNK_SIZE = 512 * 1024 // 512KB 大块预读，对抗 VPN 高延迟

    private var serverSocket: ServerSocket? = null
    private var port: Int = -1
    private val running = AtomicBoolean(false)
    private val clientPool = Executors.newCachedThreadPool()

    @Volatile
    private var activeSession: StreamSession? = null

    @Synchronized
    fun ensureStarted(): Int {
        if (running.get() && port > 0) return port
        val ss = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        port = ss.localPort
        running.set(true)
        Thread({
            while (running.get()) {
                try {
                    val client = ss.accept()
                    clientPool.execute { handleClient(client) }
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
        }, "ShellProxyAccept").start()
        return port
    }

    fun startSession(
        context: Context,
        source: MediaSource,
        filePath: String,
        fileName: String,
        fileLength: Long,
        sniffer: MkvLiveSubtitleSniffer? = null,
        onAlert: (String) -> Unit
    ): String {
        stopCurrentSession()
        val p = ensureStarted()
        val token = UUID.randomUUID().toString().replace("-", "")
        val settings = AppStore.getSettings(context)
        val session = StreamSession(
            token = token,
            context = context.applicationContext,
            source = source,
            filePath = filePath,
            fileName = fileName,
            totalLength = fileLength,
            configuredUsbPath = settings.usbCachePath,
            initialSniffer = sniffer,
            onAlert = onAlert
        )
        activeSession = session
        session.startPrefetch()
        val encoded = try {
            URLEncoder.encode(fileName, "UTF-8")
        } catch (_: Exception) {
            "video.mkv"
        }
        return "http://127.0.0.1:$p/stream/$token/$encoded"
    }

    fun setLiveSubtitleSniffer(sniffer: MkvLiveSubtitleSniffer?, replayCached: Boolean = true) {
        activeSession?.setSniffer(sniffer, replayCached)
    }

    fun stopCurrentSession() {
        activeSession?.close()
        activeSession = null
    }

    fun reportPlayerBufferingStall() {
        activeSession?.triggerStallUpgrade("播放器缓冲等待")
    }

    fun currentStats(): CacheStats? = activeSession?.snapshotStats()

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 30_000
            val input = socket.getInputStream()
            val output = socket.getOutputStream()

            val requestLine = readAsciiLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val uriPath = parts[1]

            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] =
                        line.substring(colon + 1).trim()
                }
            }

            val session = activeSession
            if (session == null || !uriPath.startsWith("/stream/${session.token}/")) {
                writeSimpleResponse(output, "404 Not Found", "No active stream")
                return
            }

            val mime = MediaFormats.mimeType(session.fileName)

            // 未知长度流式兼容模式（当老旧 FTP 服务端不返回 >2GB 文件大小时启用）
            if (session.isUnknownLength) {
                val respHeader = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: $mime\r\n" +
                    "Connection: close\r\n\r\n"
                output.write(respHeader.toByteArray(Charsets.US_ASCII))
                output.flush()
                if (method == "HEAD") return
                session.streamSequentially(output)
                return
            }

            val total = session.totalLength
            var rangeStart = 0L
            var rangeEnd = total - 1
            var isRangeRequest = false

            val rangeHeader = headers["range"]
            if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                isRangeRequest = true
                val spec = rangeHeader.removePrefix("bytes=").substringBefore(",").trim()
                val dash = spec.indexOf('-')
                if (dash >= 0) {
                    val sPart = spec.substring(0, dash).trim()
                    val ePart = spec.substring(dash + 1).trim()
                    if (sPart.isNotEmpty()) {
                        rangeStart = sPart.toLongOrNull()?.coerceIn(0L, total - 1) ?: 0L
                        if (ePart.isNotEmpty()) {
                            rangeEnd = ePart.toLongOrNull()?.coerceIn(rangeStart, total - 1) ?: (total - 1)
                        }
                    } else if (ePart.isNotEmpty()) {
                        val suffixLen = ePart.toLongOrNull() ?: 0L
                        rangeStart = (total - suffixLen).coerceAtLeast(0L)
                    }
                }
            }

            val contentLen = (rangeEnd - rangeStart + 1).coerceAtLeast(0L)
            val respHeader = StringBuilder()
            if (isRangeRequest) {
                respHeader.append("HTTP/1.1 206 Partial Content\r\n")
                respHeader.append("Content-Range: bytes $rangeStart-$rangeEnd/$total\r\n")
            } else {
                respHeader.append("HTTP/1.1 200 OK\r\n")
            }
            respHeader.append("Content-Type: $mime\r\n")
            respHeader.append("Accept-Ranges: bytes\r\n")
            respHeader.append("Content-Length: $contentLen\r\n")
            respHeader.append("Connection: close\r\n\r\n")
            output.write(respHeader.toString().toByteArray(Charsets.US_ASCII))
            output.flush()

            if (method == "HEAD") return

            if (session.isTailProbe(rangeStart, contentLen)) {
                session.serveTailDirectly(rangeStart, contentLen, output)
                return
            }

            val buf = ByteArray(64 * 1024)
            var pos = rangeStart
            var remaining = contentLen
            while (remaining > 0 && !session.isClosed()) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val n = session.readAt(pos, buf, 0, toRead)
                if (n <= 0) break
                output.write(buf, 0, n)
                pos += n
                remaining -= n
            }
            output.flush()
        } catch (_: Exception) {
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun readAsciiLine(input: InputStream): String? {
        val baos = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b == -1) return if (baos.size() == 0) null else baos.toString("ISO-8859-1")
            if (b == '\n'.code) break
            if (b != '\r'.code) baos.write(b)
        }
        return baos.toString("ISO-8859-1")
    }

    private fun writeSimpleResponse(output: OutputStream, status: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $status\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(bytes)
        output.flush()
    }

    private class StreamSession(
        val token: String,
        private val context: Context,
        private val source: MediaSource,
        private val filePath: String,
        val fileName: String,
        val totalLength: Long,
        private val configuredUsbPath: String,
        initialSniffer: MkvLiveSubtitleSniffer?,
        private val onAlert: (String) -> Unit
    ) {
        val isUnknownLength: Boolean = totalLength <= 0L

        private val lock = Object()
        private val diskLock = Any()
        private val closed = AtomicBoolean(false)

        private val totalChunks: Long = if (totalLength > 0L) (totalLength + CHUNK_SIZE - 1) / CHUNK_SIZE else 0L

        @Volatile private var sniffer: MkvLiveSubtitleSniffer? = initialSniffer
        private val snifferExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "ShellSubSniff").apply { isDaemon = true }
        }

        @Volatile private var tier: Int = 1
        @Volatile private var maxChunks: Int = 40 // 第1档默认 20MB 纯内存
        @Volatile private var lastUpgradeTimeMs: Long = System.currentTimeMillis()
        @Volatile private var playbackStarted: Boolean = false
        @Volatile private var lastAlert: String = ""

        @Volatile private var readChunkCursor: Long = 0L
        @Volatile private var lastReadOffset: Long = 0L

        private val ramChunks = LinkedHashMap<Long, ByteArray>(64, 0.75f, false)

        private var usbFile: File? = null
        private var usbRaf: RandomAccessFile? = null
        private var usbSlotCount: Int = 600 // 300MB
        private val usbChunkToSlot = LinkedHashMap<Long, Int>(600, 0.75f, false)
        private val usbChunkLen = HashMap<Long, Int>(600)
        private var nextFreeSlot: Int = 0

        @Volatile private var speedBytesPerSec: Long = 0L
        private var speedWindowBytes: Long = 0L
        private var speedWindowStartMs: Long = System.currentTimeMillis()

        private val tailLock = Any()
        private var tailCacheStart: Long = -1L
        private var tailCacheBytes: ByteArray? = null

        fun isClosed(): Boolean = closed.get()

        fun setSniffer(newSniffer: MkvLiveSubtitleSniffer?, replayCached: Boolean) {
            sniffer = newSniffer
            if (!isUnknownLength && newSniffer != null && newSniffer.hasTargetTracks() && replayCached && !closed.get()) {
                snifferExecutor.execute { replayCachedChunks(newSniffer) }
            }
        }

        private fun feedSnifferAsync(chunkIdx: Long, data: ByteArray) {
            val s = sniffer ?: return
            if (!s.hasTargetTracks() || closed.get()) return
            val offset = chunkIdx * CHUNK_SIZE
            val copy = data.copyOf()
            snifferExecutor.execute {
                if (!closed.get() && sniffer === s) {
                    try {
                        s.onChunk(offset, copy)
                    } catch (_: Exception) {
                    }
                }
            }
        }

        private fun replayCachedChunks(target: MkvLiveSubtitleSniffer) {
            try {
                val ramSnap: List<Pair<Long, ByteArray>>
                val usbSnap: List<Triple<Long, Int, Int>>
                synchronized(lock) {
                    if (tier == 3 && usbRaf != null) {
                        ramSnap = emptyList()
                        usbSnap = usbChunkToSlot.entries
                            .sortedBy { it.key }
                            .map { Triple(it.key, it.value, usbChunkLen[it.key] ?: 0) }
                    } else {
                        ramSnap = ramChunks.entries
                            .sortedBy { it.key }
                            .map { it.key to it.value.copyOf() }
                        usbSnap = emptyList()
                    }
                }

                for ((idx, bytes) in ramSnap) {
                    if (closed.get() || sniffer !== target) return
                    try { target.onChunk(idx * CHUNK_SIZE, bytes) } catch (_: Exception) {}
                }

                for ((idx, slot, len) in usbSnap) {
                    if (closed.get() || sniffer !== target || len <= 0) return
                    val buf = ByteArray(len)
                    val ok = synchronized(diskLock) {
                        val raf = usbRaf ?: return@synchronized false
                        try {
                            raf.seek(slot.toLong() * CHUNK_SIZE)
                            raf.readFully(buf, 0, len)
                            true
                        } catch (_: Exception) {
                            false
                        }
                    }
                    if (ok) {
                        try { target.onChunk(idx * CHUNK_SIZE, buf) } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {
            }
        }

        fun streamSequentially(output: OutputStream) {
            var stream: RandomAccessStream? = null
            try {
                stream = source.openRandomAccess(filePath)
                val buf = ByteArray(64 * 1024)
                var offset = 0L
                while (!closed.get()) {
                    val n = stream.read(buf, 0, buf.size)
                    if (n <= 0) break
                    output.write(buf, 0, n)
                    recordSpeed(n)
                    val s = sniffer
                    if (s != null && s.hasTargetTracks()) {
                        val copy = buf.copyOf(n)
                        val curOff = offset
                        snifferExecutor.execute {
                            if (!closed.get() && sniffer === s) {
                                try { s.onChunk(curOff, copy) } catch (_: Exception) {}
                            }
                        }
                    }
                    offset += n
                }
                output.flush()
            } catch (e: Exception) {
                if (!closed.get()) {
                    emitAlert("远程视频拉流失败：${e.message ?: e.javaClass.simpleName}")
                }
            } finally {
                try { stream?.close() } catch (_: Exception) {}
            }
        }

        fun isTailProbe(start: Long, length: Long): Boolean {
            if (isUnknownLength || totalLength < 16L * 1024 * 1024) return false
            val nearEnd = start >= totalLength - 4L * 1024 * 1024
            val farAhead = start > lastReadOffset + 12L * 1024 * 1024
            return nearEnd && farAhead && length <= 4L * 1024 * 1024
        }

        fun serveTailDirectly(start: Long, length: Long, output: OutputStream) {
            synchronized(tailLock) {
                val cached = tailCacheBytes
                if (cached != null && start >= tailCacheStart &&
                    start + length <= tailCacheStart + cached.size
                ) {
                    val off = (start - tailCacheStart).toInt()
                    output.write(cached, off, length.toInt())
                    output.flush()
                    return
                }
            }

            val fetchStart = maxOf(0L, totalLength - 2L * 1024 * 1024).coerceAtMost(start)
            val fetchLen = (totalLength - fetchStart).coerceAtMost(4L * 1024 * 1024).toInt()
            var stream: RandomAccessStream? = null
            try {
                stream = source.openRandomAccess(filePath)
                stream.seek(fetchStart)
                val data = ByteArray(fetchLen)
                var got = 0
                while (got < fetchLen && !closed.get()) {
                    val n = stream.read(data, got, fetchLen - got)
                    if (n <= 0) break
                    got += n
                }
                val trimmed = if (got == fetchLen) data else data.copyOf(got)
                synchronized(tailLock) {
                    tailCacheStart = fetchStart
                    tailCacheBytes = trimmed
                }
                val off = (start - fetchStart).toInt().coerceAtLeast(0)
                val avail = (trimmed.size - off).coerceAtLeast(0)
                val toWrite = minOf(length.toInt(), avail)
                if (toWrite > 0) {
                    output.write(trimmed, off, toWrite)
                    output.flush()
                }
            } finally {
                try { stream?.close() } catch (_: Exception) {}
            }
        }

        fun startPrefetch() {
            if (isUnknownLength) return
            Thread({ prefetchLoop() }, "ShellPrefetch").start()
        }

        private fun prefetchLoop() {
            var stream: RandomAccessStream? = null
            var streamPos = -1L
            var consecutiveErrors = 0

            try {
                while (!closed.get()) {
                    val targetChunk = synchronized(lock) {
                        findNextChunkToFetch()
                    }
                    if (targetChunk < 0) {
                        synchronized(lock) {
                            if (!closed.get()) lock.wait(150)
                        }
                        continue
                    }

                    val chunkOffset = targetChunk * CHUNK_SIZE
                    val expectedLen = minOf(CHUNK_SIZE.toLong(), totalLength - chunkOffset).toInt()
                    if (expectedLen <= 0) break

                    try {
                        if (stream == null) {
                            stream = source.openRandomAccess(filePath)
                            streamPos = 0L
                        }
                        if (streamPos != chunkOffset) {
                            stream.seek(chunkOffset)
                            streamPos = chunkOffset
                        }

                        val buf = ByteArray(expectedLen)
                        var readTotal = 0
                        while (readTotal < expectedLen && !closed.get()) {
                            val n = stream.read(buf, readTotal, expectedLen - readTotal)
                            if (n <= 0) break
                            readTotal += n
                            streamPos += n
                            recordSpeed(n)
                        }
                        if (closed.get()) break
                        if (readTotal <= 0) {
                            throw IOException("读取提前结束")
                        }

                        consecutiveErrors = 0
                        val finalData = if (readTotal == expectedLen) buf else buf.copyOf(readTotal)
                        storeChunk(targetChunk, finalData)
                        feedSnifferAsync(targetChunk, finalData)
                    } catch (e: Exception) {
                        try { stream?.close() } catch (_: Exception) {}
                        stream = null
                        streamPos = -1L
                        consecutiveErrors++
                        if (consecutiveErrors == 1) {
                            emitAlert("网络波动，后台正在自动重连...")
                        }
                        val backoffMs = (consecutiveErrors * 600L).coerceAtMost(3000L)
                        try { Thread.sleep(backoffMs) } catch (_: InterruptedException) { break }
                    }
                }
            } finally {
                try { stream?.close() } catch (_: Exception) {}
            }
        }

        private fun findNextChunkToFetch(): Long {
            val base = readChunkCursor.coerceIn(0L, (totalChunks - 1).coerceAtLeast(0L))
            val lookAheadLimit = (base + maxChunks - 4).coerceAtMost(totalChunks - 1)
            for (c in base..lookAheadLimit) {
                if (!hasChunkLocked(c)) return c
            }
            return -1L
        }

        private fun hasChunkLocked(chunkIdx: Long): Boolean {
            return if (tier == 3 && usbRaf != null) {
                usbChunkToSlot.containsKey(chunkIdx)
            } else {
                ramChunks.containsKey(chunkIdx)
            }
        }

        private fun storeChunk(chunkIdx: Long, data: ByteArray) {
            val useDisk = (tier == 3 && usbRaf != null)
            if (useDisk) {
                val slot: Int = synchronized(lock) {
                    evictIfNeededLocked()
                    usbChunkToSlot[chunkIdx] ?: allocateUsbSlotLocked()
                }
                synchronized(diskLock) {
                    val raf = usbRaf ?: return
                    raf.seek(slot.toLong() * CHUNK_SIZE)
                    raf.write(data)
                }
                synchronized(lock) {
                    usbChunkToSlot[chunkIdx] = slot
                    usbChunkLen[chunkIdx] = data.size
                    lock.notifyAll()
                }
            } else {
                synchronized(lock) {
                    evictIfNeededLocked()
                    ramChunks[chunkIdx] = data
                    lock.notifyAll()
                }
            }
        }

        private fun allocateUsbSlotLocked(): Int {
            if (nextFreeSlot < usbSlotCount) {
                return nextFreeSlot++
            }
            val victim = pickEvictionCandidateLocked(usbChunkToSlot.keys)
            val slot = usbChunkToSlot.remove(victim) ?: 0
            usbChunkLen.remove(victim)
            return slot
        }

        private fun evictIfNeededLocked() {
            val keepBehind = 4L
            if (tier == 3 && usbRaf != null) {
                while (usbChunkToSlot.size >= usbSlotCount) {
                    val victim = pickEvictionCandidateLocked(usbChunkToSlot.keys)
                    usbChunkToSlot.remove(victim)
                    usbChunkLen.remove(victim)
                }
            } else {
                val iter = ramChunks.entries.iterator()
                while (iter.hasNext() && ramChunks.size >= maxChunks) {
                    val key = iter.next().key
                    if (key < readChunkCursor - keepBehind) {
                        iter.remove()
                    }
                }
                while (ramChunks.size >= maxChunks && ramChunks.isNotEmpty()) {
                    val victim = pickEvictionCandidateLocked(ramChunks.keys)
                    ramChunks.remove(victim)
                }
            }
        }

        private fun pickEvictionCandidateLocked(keys: Set<Long>): Long {
            var bestKey = keys.first()
            var bestScore = Long.MIN_VALUE
            for (k in keys) {
                val score = if (k < readChunkCursor) {
                    1_000_000L + (readChunkCursor - k)
                } else {
                    k - readChunkCursor
                }
                if (score > bestScore) {
                    bestScore = score
                    bestKey = k
                }
            }
            return bestKey
        }

        fun readAt(offset: Long, dest: ByteArray, destOff: Int, len: Int): Int {
            if (offset >= totalLength) return -1
            val chunkIdx = offset / CHUNK_SIZE
            val inChunkOff = (offset % CHUNK_SIZE).toInt()

            lastReadOffset = offset
            if (chunkIdx >= 4) playbackStarted = true

            val waitStart = System.currentTimeMillis()
            var stalledNotified = false

            while (!closed.get()) {
                var ramHit: ByteArray? = null
                var usbSlot = -1
                var usbLen = 0

                synchronized(lock) {
                    if (readChunkCursor != chunkIdx) {
                        readChunkCursor = chunkIdx
                        lock.notifyAll()
                    }
                    if (tier == 3 && usbRaf != null) {
                        val s = usbChunkToSlot[chunkIdx]
                        if (s != null) {
                            usbSlot = s
                            usbLen = usbChunkLen[chunkIdx] ?: 0
                        }
                    } else {
                        ramHit = ramChunks[chunkIdx]
                    }
                }

                if (ramHit != null) {
                    val avail = (ramHit!!.size - inChunkOff).coerceAtLeast(0)
                    if (avail == 0) return -1
                    val toCopy = minOf(len, avail)
                    System.arraycopy(ramHit!!, inChunkOff, dest, destOff, toCopy)
                    return toCopy
                }

                if (usbSlot >= 0 && usbLen > 0) {
                    val avail = (usbLen - inChunkOff).coerceAtLeast(0)
                    if (avail == 0) return -1
                    val toCopy = minOf(len, avail)
                    synchronized(diskLock) {
                        val raf = usbRaf ?: return -1
                        raf.seek(usbSlot.toLong() * CHUNK_SIZE + inChunkOff)
                        raf.readFully(dest, destOff, toCopy)
                    }
                    return toCopy
                }

                val waited = System.currentTimeMillis() - waitStart
                if (playbackStarted && !stalledNotified && waited >= 600) {
                    stalledNotified = true
                    triggerStallUpgrade("代理缓冲见底")
                }
                if (waited > 35_000) return -1

                synchronized(lock) {
                    if (!closed.get()) lock.wait(120)
                }
            }
            return -1
        }

        fun triggerStallUpgrade(reason: String) {
            if (isUnknownLength) return
            synchronized(lock) {
                val now = System.currentTimeMillis()
                if (now - lastUpgradeTimeMs < 15_000) return

                if (tier == 1) {
                    val rt = Runtime.getRuntime()
                    val used = rt.totalMemory() - rt.freeMemory()
                    val avail = (rt.maxMemory() - used).coerceAtLeast(0L)
                    val targetBytes = (avail * 45 / 100).coerceIn(48L * 1024 * 1024, 128L * 1024 * 1024)
                    val newChunks = (targetBytes / CHUNK_SIZE).toInt().coerceAtLeast(96)
                    tier = 2
                    maxChunks = newChunks
                    lastUpgradeTimeMs = now
                    val mb = (newChunks.toLong() * CHUNK_SIZE) / (1024 * 1024)
                    emitAlert("检测到网络卡顿，纯内存缓存已自动扩容至 ${mb}MB")
                    lock.notifyAll()
                } else if (tier == 2) {
                    lastUpgradeTimeMs = now
                    val usbDir = resolveWritableUsbDir()
                    if (usbDir != null) {
                        if (switchToUsbTierLocked(usbDir)) {
                            emitAlert("网络持续波动，已切换至外接 U 盘 300MB 缓存（保护内置闪存）")
                            lock.notifyAll()
                        }
                    } else {
                        emitAlert("网络持续波动，但未插可写外接 U 盘；为保护电视寿命维持纯内存缓存")
                    }
                }
            }
        }

        private fun resolveWritableUsbDir(): File? {
            if (configuredUsbPath.isNotBlank()) {
                val f = File(configuredUsbPath)
                if (StorageHelper.isWritableUsbDir(f)) return f
            }
            return StorageHelper.detectWritableUsbCacheDirs(context).firstOrNull()
        }

        private fun switchToUsbTierLocked(usbRoot: File): Boolean {
            return try {
                val cacheFolder = File(usbRoot, ".shellplayer_cache")
                if (!cacheFolder.exists()) cacheFolder.mkdirs()
                val f = File(cacheFolder, "stream_${token.take(8)}.tmp")
                val raf = RandomAccessFile(f, "rw")
                synchronized(diskLock) {
                    usbFile = f
                    usbRaf = raf
                }
                usbSlotCount = 600 // 300MB
                nextFreeSlot = 0
                usbChunkToSlot.clear()
                usbChunkLen.clear()

                val snapshot = ramChunks.entries.toList()
                ramChunks.clear()
                for ((idx, bytes) in snapshot) {
                    if (idx >= readChunkCursor - 2 && nextFreeSlot < usbSlotCount) {
                        val slot = nextFreeSlot++
                        synchronized(diskLock) {
                            raf.seek(slot.toLong() * CHUNK_SIZE)
                            raf.write(bytes)
                        }
                        usbChunkToSlot[idx] = slot
                        usbChunkLen[idx] = bytes.size
                    }
                }
                tier = 3
                maxChunks = usbSlotCount
                true
            } catch (_: Exception) {
                false
            }
        }

        private fun recordSpeed(bytes: Int) {
            val now = System.currentTimeMillis()
            speedWindowBytes += bytes
            val elapsed = now - speedWindowStartMs
            if (elapsed >= 800) {
                speedBytesPerSec = (speedWindowBytes * 1000L) / elapsed
                speedWindowBytes = 0L
                speedWindowStartMs = now
            }
        }

        private fun emitAlert(msg: String) {
            lastAlert = msg
            onAlert(msg)
        }

        fun snapshotStats(): CacheStats {
            if (isUnknownLength) {
                return CacheStats(
                    tier = 1,
                    tierLabel = "流式直通",
                    bufferedBytes = 0L,
                    maxBytes = 0L,
                    speedBytesPerSec = speedBytesPerSec,
                    bufferedPosition = 0L,
                    totalLength = 0L,
                    alertMessage = lastAlert
                )
            }
            return synchronized(lock) {
                var forwardChunks = 0L
                var c = readChunkCursor
                while (c < totalChunks && hasChunkLocked(c)) {
                    forwardChunks++
                    c++
                }
                val bufferedBytes = forwardChunks * CHUNK_SIZE
                val maxBytes = maxChunks.toLong() * CHUNK_SIZE
                val bufferedPos = (c * CHUNK_SIZE).coerceAtMost(totalLength)
                val label = when (tier) {
                    1 -> "T1 纯内存"
                    2 -> "T2 扩容内存"
                    else -> "T3 外接U盘"
                }
                CacheStats(
                    tier = tier,
                    tierLabel = label,
                    bufferedBytes = bufferedBytes,
                    maxBytes = maxBytes,
                    speedBytesPerSec = speedBytesPerSec,
                    bufferedPosition = bufferedPos,
                    totalLength = totalLength,
                    alertMessage = lastAlert
                )
            }
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            sniffer = null
            snifferExecutor.shutdownNow()
            synchronized(lock) {
                ramChunks.clear()
                usbChunkToSlot.clear()
                usbChunkLen.clear()
                lock.notifyAll()
            }
            synchronized(diskLock) {
                try { usbRaf?.close() } catch (_: Exception) {}
                usbRaf = null
                try { usbFile?.delete() } catch (_: Exception) {}
                usbFile = null
            }
        }
    }
}
