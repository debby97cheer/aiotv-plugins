package com.aiotv.fnnas

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 飞牛插件内置局域网扫码配网与登录服务（免遥控器打字）。
 */
class FnConfigServer(
    private val currentConfigProvider: () -> FnAccountConfig,
    private val discoveredProvider: () -> List<DiscoveredFnDevice>,
    private val onLoginSubmitted: suspend (FnAccountConfig) -> Result<FnAccountConfig>,
) {
    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)
    private val pool = Executors.newCachedThreadPool()

    @Volatile
    var port: Int = 0
        private set

    fun start(): Int {
        if (running.get() && port > 0) return port
        for (p in 19066..19090) {
            val s = runCatching { ServerSocket(p) }.getOrNull()
            if (s != null) {
                serverSocket = s
                port = p
                running.set(true)
                pool.execute { acceptLoop(s) }
                return p
            }
        }
        return 0
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        pool.shutdownNow()
    }

    private fun acceptLoop(sock: ServerSocket) {
        while (running.get() && !sock.isClosed) {
            val c = runCatching { sock.accept() }.getOrNull() ?: break
            pool.execute { handle(c) }
        }
    }

    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = 20_000
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            val reqLine = readLine(input) ?: return
            val parts = reqLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase(Locale.ROOT)
            val path = parts[1].substringBefore('?')
            var contentLen = 0
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Content-Length:", true)) {
                    contentLen = line.substringAfter(':').trim().toIntOrNull() ?: 0
                }
            }

            when {
                method == "GET" && (path == "/" || path == "/index.html") -> {
                    send(output, 200, "text/html; charset=utf-8", PAGE_HTML.toByteArray(Charsets.UTF_8))
                }
                method == "GET" && path == "/api/state" -> {
                    val cfg = currentConfigProvider()
                    val devs = JSONArray()
                    discoveredProvider().forEach { d ->
                        devs.put(JSONObject().apply {
                            put("name", d.name)
                            put("baseUrl", d.baseUrl)
                            put("webDavUrl", "http://${d.ip}:${d.webDavPort}")
                            put("latencyMs", d.latencyMs)
                        })
                    }
                    val obj = JSONObject().apply {
                        put("hostUrl", cfg.hostUrl)
                        put("username", cfg.username)
                        put("webDavUrl", cfg.webDavUrl)
                        put("devices", devs)
                    }
                    send(output, 200, "application/json; charset=utf-8", obj.toString().toByteArray(Charsets.UTF_8))
                }
                method == "POST" && path == "/api/login" -> {
                    val bodyBytes = ByteArray(contentLen.coerceIn(0, 64 * 1024))
                    var off = 0
                    while (off < bodyBytes.size) {
                        val n = input.read(bodyBytes, off, bodyBytes.size - off)
                        if (n <= 0) break
                        off += n
                    }
                    val j = JSONObject(String(bodyBytes, 0, off, Charsets.UTF_8))
                    val candidate = FnAccountConfig(
                        hostUrl = j.optString("hostUrl").trim(),
                        username = j.optString("username").trim(),
                        password = j.optString("password"),
                        webDavUrl = j.optString("webDavUrl").trim(),
                    )
                    val res = runBlocking { onLoginSubmitted(candidate) }
                    val respObj = JSONObject().apply {
                        put("ok", res.isSuccess)
                        put("message", res.fold(onSuccess = { "登录并连接飞牛 NAS 成功" }, onFailure = { it.message ?: "登录失败" }))
                    }
                    send(output, 200, "application/json; charset=utf-8", respObj.toString().toByteArray(Charsets.UTF_8))
                }
                else -> send(output, 404, "text/plain", "Not Found".toByteArray())
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun readLine(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) return if (out.size() == 0) null else out.toString("ISO-8859-1")
            if (b == '\n'.code) {
                val arr = out.toByteArray()
                val len = if (prev == '\r'.code && arr.isNotEmpty()) arr.size - 1 else arr.size
                return String(arr, 0, len, Charsets.ISO_8859_1)
            }
            out.write(b)
            prev = b
        }
    }

    private fun send(out: OutputStream, code: Int, mime: String, body: ByteArray) {
        val hdr = "HTTP/1.1 $code OK\r\nContent-Type: $mime\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        out.write(hdr.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }

    companion object {
        private val PAGE_HTML = """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8"/>
<meta name="viewport" content="width=device-width,initial-scale=1"/>
<title>飞牛 NAS · 电视端极速配网登录</title>
<style>
  *{box-sizing:border-box}
  body{margin:0;background:linear-gradient(180deg,#e9f3ff,#f7faff);color:#0f172a;font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif;padding:18px;max-width:560px;margin:0 auto}
  .brand{display:flex;align-items:center;gap:10px;margin-bottom:14px}
  .logo{width:36px;height:36px;border-radius:10px;background:#1677ff;color:#fff;display:flex;align-items:center;justify-content:center;font-weight:800;font-size:16px}
  h1{font-size:19px;margin:0;color:#0f172a}
  .card{background:#fff;border:1px solid #d5e4fa;border-radius:16px;padding:16px;margin-bottom:14px;box-shadow:0 6px 20px rgba(22,119,255,.06)}
  h2{font-size:14px;margin:0 0 10px;color:#1677ff}
  label{display:block;font-size:12px;color:#475569;margin:10px 0 4px;font-weight:600}
  input{width:100%;padding:10px 12px;border-radius:10px;border:1px solid #cbdcf5;font-size:14px;background:#f8fbff;color:#0f172a}
  .btn{width:100%;margin-top:14px;padding:12px;border:none;border-radius:12px;background:#1677ff;color:#fff;font-size:15px;font-weight:700;cursor:pointer}
  .dev{padding:10px 12px;border-radius:10px;background:#f0f6ff;border:1px solid #cce0ff;margin-bottom:8px;cursor:pointer;display:flex;justify-content:space-between;align-items:center}
  .dev b{font-size:14px;color:#0f172a}
  .dev span{font-size:12px;color:#1677ff}
  #msg{margin-top:10px;font-size:13px;font-weight:600}
</style>
</head>
<body>
<div class="brand"><div class="logo">fn</div><h1>飞牛 NAS · 电视端连接登录</h1></div>

<div class="card">
  <h2>局域网自动发现的飞牛设备（点击自动填入）</h2>
  <div id="devs">加载中...</div>
</div>

<div class="card">
  <h2>飞牛账号登录</h2>
  <label>飞牛主机地址（默认端口 5666 或 8005）</label>
  <input id="hostUrl" placeholder="http://192.168.1.100:5666"/>
  <label>飞牛用户名</label>
  <input id="username" placeholder="输入飞牛账号"/>
  <label>飞牛密码</label>
  <input id="password" type="password" placeholder="输入飞牛密码"/>
  <label>WebDAV 文件服务地址（可选，默认同 IP 的 5005 端口）</label>
  <input id="webDavUrl" placeholder="留空则自动使用 http://同IP:5005"/>
  <button class="btn" onclick="doLogin()">一键登录并同步到电视</button>
  <div id="msg"></div>
</div>

<script>
async function init() {
  const r = await fetch('/api/state');
  const d = await r.json();
  if (d.hostUrl) document.getElementById('hostUrl').value = d.hostUrl;
  if (d.username) document.getElementById('username').value = d.username;
  if (d.webDavUrl) document.getElementById('webDavUrl').value = d.webDavUrl;
  const box = document.getElementById('devs');
  if (!d.devices || !d.devices.length) {
    box.innerHTML = '<div style="font-size:12px;color:#64748b">暂未扫描到设备，可在电视点击「扫描局域网」或直接手动填写下方地址</div>';
  } else {
    box.innerHTML = d.devices.map(x =>
      '<div class="dev" onclick="pick(\'' + x.baseUrl + '\',\'' + x.webDavUrl + '\')">' +
      '<div><b>' + x.name + '</b><div style="font-size:12px;color:#64748b">' + x.baseUrl + '</div></div>' +
      '<span>' + x.latencyMs + 'ms · 填入</span></div>'
    ).join('');
  }
}
function pick(h, dav) {
  document.getElementById('hostUrl').value = h;
  document.getElementById('webDavUrl').value = dav;
}
async function doLogin() {
  const msg = document.getElementById('msg');
  msg.style.color = '#1677ff';
  msg.textContent = '正在连接并登录飞牛 NAS...';
  const body = {
    hostUrl: document.getElementById('hostUrl').value.trim(),
    username: document.getElementById('username').value.trim(),
    password: document.getElementById('password').value,
    webDavUrl: document.getElementById('webDavUrl').value.trim()
  };
  const r = await fetch('/api/login', { method: 'POST', headers: {'Content-Type':'application/json'}, body: JSON.stringify(body) });
  const j = await r.json();
  msg.style.color = j.ok ? '#16a34a' : '#dc2626';
  msg.textContent = j.message;
}
init();
</script>
</body>
</html>
        """.trimIndent()
    }
}
