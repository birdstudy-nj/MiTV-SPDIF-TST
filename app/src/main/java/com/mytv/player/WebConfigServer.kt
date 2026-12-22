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
    private val onDataChanged: () -> Unit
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
                        AppStore.getShortcuts(context).forEach { arr.put(it.toJson()) }
                        put("shortcuts", arr)
                        val s = AppStore.getSettings(context)
                        put("tmdbApiKey", s.tmdbApiKey)
                        put("tmdbProxyHost", s.tmdbProxyHost)
                    }
                    sendResponse(output, "200 OK", "application/json; charset=utf-8", resp.toString())
                }
                method == "POST" && path == "/api/test-smb" -> {
                    val json = JSONObject(bodyStr)
                    val probe = parseSmbFromJson(json)
                    val res = SmbMediaSource.testConnection(probe)
                    val out = JSONObject().apply {
                        put("success", res.success)
                        put("message", res.message)
                        put("dialect", res.negotiatedDialect?.name ?: "")
                        put("shares", JSONArray(res.shares))
                    }
                    sendResponse(output, "200 OK", "application/json; charset=utf-8", out.toString())
                }
                method == "POST" && path == "/api/add-smb" -> {
                    val json = JSONObject(bodyStr)
                    val item = parseSmbFromJson(json)
                    if (item.host.isBlank()) {
                        sendResponse(output, "400 Bad Request", "application/json; charset=utf-8", """{"ok":false,"msg":"IP 不能为空"}""")
                        return
                    }
                    AppStore.addOrUpdateShortcut(context, item)
                    onDataChanged()
                    sendResponse(output, "200 OK", "application/json; charset=utf-8", """{"ok":true}""")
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

    private fun parseSmbFromJson(json: JSONObject): ShortcutItem {
        val host = json.optString("host").trim()
        val share = json.optString("share").trim().trim('/')
        val subPath = json.optString("path").trim().trim('/')
        val name = json.optString("name").trim().ifBlank {
            if (share.isNotBlank()) "$host/$share" else host
        }
        return ShortcutItem(
            name = name,
            type = SourceType.SMB,
            host = host,
            port = json.optInt("port", 445).takeIf { it > 0 } ?: 445,
            share = share,
            username = json.optString("username").trim(),
            password = json.optString("password"),
            dialect = SmbDialect.fromName(json.optString("dialect", "AUTO")),
            negotiatedDialect = json.optString("negotiatedDialect", ""),
            path = subPath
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
button.sec{background:#374151}
button.del{flex:0 0 auto;background:#c62828;padding:6px 12px;font-size:13px}
#msg{margin-top:10px;font-size:14px;color:#80cbc4;white-space:pre-wrap}
.item{display:flex;align-items:center;justify-content:space-between;padding:8px 0;border-bottom:1px solid #2a303c}
.sub{font-size:12px;color:#9aa4b2}
</style>
</head>
<body>
<div class="card">
  <h2>添加 SMB 快捷目录</h2>
  <label>快捷方式名称（可选）</label><input id="name" placeholder="例如：NAS 4K电影 或 VPN 影库">
  <label>服务器 IP / 主机名 *</label><input id="host" placeholder="192.168.1.9">
  <label>端口（默认 445）</label><input id="port" type="number" value="445">
  <label>共享名（可留空，连接后在电视上浏览选择）</label><input id="share" placeholder="Movies">
  <label>子目录路径（可选，如 电影/4K）</label><input id="path" placeholder="">
  <label>用户名（匿名访问留空）</label><input id="username">
  <label>密码</label><input id="password" type="password">
  <label>SMB 协议版本</label>
  <select id="dialect">
    <option value="AUTO">自动协商 (SMB 3.0 → 2.0 → 1.0)</option>
    <option value="SMB3">强制 SMB 3.0</option>
    <option value="SMB2">强制 SMB 2.0</option>
    <option value="SMB1">强制 SMB 1.0</option>
  </select>
  <input type="hidden" id="negotiated">
  <div class="row">
    <button class="sec" onclick="testSmb()">测试连接</button>
    <button onclick="saveSmb()">钉到电视首页</button>
  </div>
  <div id="msg"></div>
</div>

<div class="card">
  <h2>TMDB 配置（预留 V4 按需影片信息）</h2>
  <label>TMDB API Key</label><input id="tmdbKey" placeholder="输入你自己的 TMDB Key">
  <label>自定义反代域名（可选，解决国内直连超时）</label><input id="tmdbProxy" placeholder="例如 https://api.tmdb.org">
  <div class="row"><button onclick="saveSettings()">保存设置</button></div>
</div>

<div class="card">
  <h2>电视首页现有快捷方式</h2>
  <div id="list">加载中...</div>
</div>

<script>
function payload(){
  return {
    name: document.getElementById('name').value,
    host: document.getElementById('host').value,
    port: parseInt(document.getElementById('port').value || '445'),
    share: document.getElementById('share').value,
    path: document.getElementById('path').value,
    username: document.getElementById('username').value,
    password: document.getElementById('password').value,
    dialect: document.getElementById('dialect').value,
    negotiatedDialect: document.getElementById('negotiated').value
  };
}
async function testSmb(){
  document.getElementById('msg').innerText = '正在按 3.0→2.0→1.0 探测连接...';
  const r = await fetch('/api/test-smb',{method:'POST',body:JSON.stringify(payload())});
  const d = await r.json();
  document.getElementById('msg').style.color = d.success ? '#80cbc4' : '#ef9a9a';
  let txt = d.message;
  if(d.dialect) document.getElementById('negotiated').value = d.dialect;
  if(d.shares && d.shares.length) txt += '\n发现共享目录：' + d.shares.join(', ');
  document.getElementById('msg').innerText = txt;
}
async function saveSmb(){
  const r = await fetch('/api/add-smb',{method:'POST',body:JSON.stringify(payload())});
  const d = await r.json();
  if(d.ok){
    document.getElementById('msg').style.color = '#80cbc4';
    document.getElementById('msg').innerText = '已同步到电视首页！';
    loadState();
  } else {
    alert(d.msg || '保存失败');
  }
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
  const el = document.getElementById('list');
  if(!d.shortcuts.length){ el.innerText = '暂无快捷方式'; return; }
  el.innerHTML = d.shortcuts.map(x =>
    '<div class="item"><div><div>' + x.name + '</div><div class="sub">' + x.type + ' · ' + (x.host || x.path) + '</div></div>' +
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
