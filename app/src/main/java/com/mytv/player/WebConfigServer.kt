package com.mytv.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

class WebConfigServer(
    private val context: Context,
    private val onDataChanged: () -> Unit,
    private val onOpenRemoteOnTv: (ShortcutItem) -> Unit
) {
    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)
    var port: Int = 18080
        private set

    fun start(): String? {
        if (running.get()) return buildAccessUrl()
        return try {
            val ss = try {
                ServerSocket(18080)
            } catch (_: Exception) {
                ServerSocket(0)
            }
            serverSocket = ss
            port = ss.localPort
            running.set(true)
            Thread({
                while (running.get()) {
                    try {
                        val client = ss.accept()
                        Thread { handleClient(client) }.start()
                    } catch (_: Exception) {
                        if (!running.get()) break
                    }
                }
            }, "ShellWebConfig").start()
            buildAccessUrl()
        } catch (_: Exception) {
            null
        }
    }

    fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }

    private fun buildAccessUrl(): String {
        val ip = getLocalLanIp() ?: "127.0.0.1"
        return "http://$ip:$port"
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 15_000
            val input = socket.getInputStream()
            val output = socket.getOutputStream()

            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore("?")

            var contentLength = 0
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0 && line.substring(0, colon).trim().equals("content-length", true)) {
                    contentLength = line.substring(colon + 1).trim().toIntOrNull() ?: 0
                }
            }

            val bodyStr = if (contentLength > 0 && contentLength < 256 * 1024) {
                val buf = ByteArray(contentLength)
                var read = 0
                while (read < contentLength) {
                    val n = input.read(buf, read, contentLength - read)
                    if (n <= 0) break
                    read += n
                }
                String(buf, 0, read, Charsets.UTF_8)
            } else ""

            when {
                method == "GET" && path == "/" -> {
                    sendResponse(output, "200 OK", "text/html; charset=utf-8", renderHtml())
                }
                method == "GET" && path == "/api/state" -> {
                    val resp = JSONObject().apply {
                        val arr = JSONArray()
                        AppStore.getShortcuts(context).forEach {
                            val o = it.toJson()
                            o.put("displaySubtitle", it.subtitle())
                            arr.put(o)
                        }
                        put("shortcuts", arr)
                        val s = AppStore.getSettings(context)
                        put("tmdbApiKey", s.tmdbApiKey)
                        put("tmdbProxyHost", s.tmdbProxyHost)
                        put("hasDefaultTmdbKey", BuildConfig.DEFAULT_TMDB_API_KEY.isNotBlank())
                    }
                    sendResponse(output, "200 OK", "application/json; charset=utf-8", resp.toString())
                }
                method == "POST" && path == "/api/test-and-open" -> {
                    val json = JSONObject(bodyStr)
                    val probe = parseRemoteFromJson(json)
                    val res = MediaSourceFactory.testConnection(probe)
                    val out = JSONObject().apply {
                        put("success", res.success)
                        put("message", res.message)
                    }
                    if (res.success) {
                        val readyItem = probe.copy(
                            dialect = SmbDialect.AUTO,
                            negotiatedDialect = res.negotiatedDialect?.name ?: ""
                        )
                        onOpenRemoteOnTv(readyItem)
                    }
                    sendResponse(output, "200 OK", "application/json; charset=utf-8", out.toString())
                }
                method == "POST" && path == "/api/delete" -> {
                    val id = JSONObject(bodyStr).optString("id")
                    if (id.isNotBlank()) {
                        AppStore.deleteShortcut(context, id)
                        onDataChanged()
                    }
                    sendResponse(output, "200 OK", "application/json; charset=utf-8", """{"ok":true}""")
                }
                method == "POST" && path == "/api/settings" -> {
                    val json = JSONObject(bodyStr)
                    val old = AppStore.getSettings(context)
                    AppStore.saveSettings(
                        context,
                        old.copy(
                            tmdbApiKey = json.optString("tmdbApiKey", old.tmdbApiKey),
                            tmdbProxyHost = json.optString("tmdbProxyHost", old.tmdbProxyHost)
                        )
                    )
                    onDataChanged()
                    sendResponse(output, "200 OK", "application/json; charset=utf-8", """{"ok":true}""")
                }
                else -> {
                    sendResponse(output, "404 Not Found", "text/plain; charset=utf-8", "Not Found")
                }
            }
        } catch (_: Exception) {
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun parseRemoteFromJson(json: JSONObject): ShortcutItem {
        val type = SourceType.fromName(json.optString("type", "SMB"))
        val rawHost = json.optString("host").trim()
        val finalHost = if (type == SourceType.WEBDAV) WebDavMediaSource.normalizeBaseUrl(rawHost) else rawHost
        val defaultPort = when (type) {
            SourceType.FTP -> 21
            SourceType.SMB -> 445
            else -> 0
        }
        val portVal = if (type == SourceType.WEBDAV) 0 else (json.optInt("port", defaultPort).takeIf { it > 0 } ?: defaultPort)
        val label = when (type) {
            SourceType.WEBDAV -> finalHost.substringAfter("://").substringBefore("/").ifBlank { "WebDAV" }
            else -> finalHost
        }
        return ShortcutItem(
            name = label,
            type = type,
            host = finalHost,
            port = portVal,
            share = "",
            username = json.optString("username").trim(),
            password = json.optString("password"),
            dialect = SmbDialect.AUTO,
            negotiatedDialect = "",
            path = ""
        )
    }

    private fun readLine(input: InputStream): String? {
        val baos = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b == -1) return if (baos.size() == 0) null else baos.toString("ISO-8859-1")
            if (b == '\n'.code) break
            if (b != '\r'.code) baos.write(b)
        }
        return baos.toString("ISO-8859-1")
    }

    private fun sendResponse(output: OutputStream, status: String, contentType: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $status\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(bytes)
        output.flush()
    }

    private fun renderHtml(): String = """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>外壳播放器 · 手机配置</title>
<style>
body{background:#0f1115;color:#f5f7fa;font-family:-apple-system,sans-serif;margin:0;padding:16px}
.card{background:#1b1f27;border:1px solid #2a303c;border-radius:10px;padding:16px;margin-bottom:14px}
h2{margin:0 0 12px;font-size:18px;color:#fff}
label{display:block;font-size:13px;color:#9aa4b2;margin:8px 0 4px}
input,select{width:100%;box-sizing:border-box;padding:10px;border-radius:6px;border:1px solid #333b4a;background:#12151c;color:#fff;font-size:15px}
.row{display:flex;gap:10px;margin-top:12px}
button{flex:1;padding:11px;border:none;border-radius:6px;font-size:15px;color:#fff;background:#2979ff;cursor:pointer}
button.del{flex:0 0 auto;background:#c62828;padding:6px 12px;font-size:13px}
#msg{margin-top:10px;font-size:14px;color:#80cbc4;white-space:pre-wrap}
.tip{font-size:12px;color:#9aa4b2;margin-top:6px}
.item{display:flex;align-items:center;justify-content:space-between;padding:8px 0;border-bottom:1px solid #2a303c}
.sub{font-size:12px;color:#9aa4b2;word-break:break-all}
</style>
</head>
<body>
<div class="card">
  <h2>连接网络服务器（SMB / FTP / WebDAV）</h2>
  <label>协议类型</label>
  <select id="proto" onchange="onProtoChange()">
    <option value="SMB">SMB 共享（自动探测 3.0 → 2.0 → 1.0）</option>
    <option value="FTP">FTP 服务器（UTF-8 / 被动模式）</option>
    <option value="WEBDAV">WebDAV（兼容 Alist / NAS / HTTPS）</option>
  </select>
  <label id="hostLabel">服务器 IP / 主机名 *</label>
  <input id="host" placeholder="192.168.1.9">
  <div id="portWrap">
    <label>端口</label>
    <input id="port" type="number" value="445">
  </div>
  <label>用户名（匿名访问留空）</label><input id="username">
  <label>密码</label><input id="password" type="password">
  <div class="row">
    <button onclick="testAndOpen()">连接测试并在电视直接进入</button>
  </div>
  <div class="tip">测试成功后电视会自动进入目录浏览，找到想看的文件夹点【保存并钉到首页】即可。</div>
  <div id="msg"></div>
</div>

<div class="card">
  <h2>TMDB 影片信息配置</h2>
  <div id="tmdbHint" class="tip">按需查询电影海报、评分与简介</div>
  <label>TMDB API Key（可选，填入后覆盖内置默认 Key）</label><input id="tmdbKey" placeholder="留空即使用内置默认 Key">
  <label>自定义反代域名（可选，解决直连超时）</label><input id="tmdbProxy" placeholder="例如 https://api.tmdb.org">
  <div class="row"><button onclick="saveSettings()">保存设置</button></div>
</div>

<div class="card">
  <h2>电视首页现有快捷方式</h2>
  <div id="list">加载中...</div>
</div>

<script>
function onProtoChange(){
  const p = document.getElementById('proto').value;
  const hl = document.getElementById('hostLabel');
  const h = document.getElementById('host');
  const pw = document.getElementById('portWrap');
  const pt = document.getElementById('port');
  if(p === 'SMB'){
    hl.innerText = '服务器 IP / 主机名 *';
    h.placeholder = '192.168.1.9';
    pw.style.display = 'block';
    pt.value = '445';
  } else if(p === 'FTP'){
    hl.innerText = 'FTP 服务器 IP / 主机名 *';
    h.placeholder = '192.168.1.9';
    pw.style.display = 'block';
    pt.value = '21';
  } else {
    hl.innerText = 'WebDAV 完整地址 *';
    h.placeholder = 'http://192.168.1.9:5244/dav';
    pw.style.display = 'none';
  }
}
async function testAndOpen(){
  const p = document.getElementById('proto').value;
  document.getElementById('msg').style.color = '#ffa726';
  document.getElementById('msg').innerText = '正在测试 ' + p + ' 连接...';
  const r = await fetch('/api/test-and-open',{
    method:'POST',
    body:JSON.stringify({
      type: p,
      host: document.getElementById('host').value,
      port: parseInt(document.getElementById('port').value || '0'),
      username: document.getElementById('username').value,
      password: document.getElementById('password').value
    })
  });
  const d = await r.json();
  document.getElementById('msg').style.color = d.success ? '#80cbc4' : '#ef9a9a';
  document.getElementById('msg').innerText = d.success ? (d.message + '\n电视端已自动进入浏览！') : d.message;
}
async function delItem(id){
  await fetch('/api/delete',{method:'POST',body:JSON.stringify({id})});
  loadState();
}
async function saveSettings(){
  await fetch('/api/settings',{method:'POST',body:JSON.stringify({
    tmdbApiKey: document.getElementById('tmdbKey').value,
    tmdbProxyHost: document.getElementById('tmdbProxy').value
  })});
  alert('设置已保存到电视');
}
async function loadState(){
  const r = await fetch('/api/state');
  const d = await r.json();
  document.getElementById('tmdbKey').value = d.tmdbApiKey || '';
  document.getElementById('tmdbProxy').value = d.tmdbProxyHost || '';
  document.getElementById('tmdbHint').innerText = d.hasDefaultTmdbKey
    ? '状态：已内置默认 TMDB Key（留空即可直接使用，填入则优先用自定义 Key）'
    : '状态：未内置默认 Key，如需查询电影简介请在此填入 TMDB API Key';
  const el = document.getElementById('list');
  if(!d.shortcuts.length){ el.innerText = '暂无快捷方式'; return; }
  el.innerHTML = d.shortcuts.map(x =>
    '<div class="item"><div><div>' + x.name + '</div><div class="sub">' + x.type + ' · ' + (x.displaySubtitle || x.path) + '</div></div>' +
    '<button class="del" onclick="delItem(\'' + x.id + '\')">删除</button></div>'
  ).join('');
}
loadState();
</script>
</body>
</html>
""".trimIndent()

    companion object {
        fun getLocalLanIp(): String? {
            return try {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
                var fallback: String? = null
                while (ifaces.hasMoreElements()) {
                    val ni = ifaces.nextElement()
                    if (!ni.isUp || ni.isLoopback) continue
                    val addrs = ni.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            val ip = addr.hostAddress ?: continue
                            if (ip.startsWith("192.168.") || ip.startsWith("10.")) return ip
                            fallback = ip
                        }
                    }
                }
                fallback
            } catch (_: Exception) {
                null
            }
        }

        fun generateQrBitmap(content: String, sizePx: Int): Bitmap {
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx)
            val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.RGB_565)
            for (x in 0 until sizePx) {
                for (y in 0 until sizePx) {
                    bmp.setPixel(x, y, if (matrix.get(x, y)) Color.BLACK else Color.WHITE)
                }
            }
            return bmp
        }
    }
}
