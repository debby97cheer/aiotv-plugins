package com.aiotv.boxmanager

import android.content.Context
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 纯 Kotlin 轻量级局域网 HTTP 跨屏快传与万能导源服务。
 * 支持大文件流式上传（不 OOM）、ZIP/单文件一键自动识别导源、普通文件快传与下载、盒子状态接口。
 */
class LanTransferServer(
    private val context: Context,
    private val onImportCompleted: (ImportReport) -> Unit,
    private val onFileUploaded: (File) -> Unit,
) {
    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)
    private val pool = Executors.newCachedThreadPool()

    @Volatile
    var port: Int = 0
        private set

    fun start(): Int {
        if (running.get() && port > 0) return port
        for (p in 18998..19020) {
            val sock = runCatching { ServerSocket(p) }.getOrNull()
            if (sock != null) {
                serverSocket = sock
                port = p
                HostReflectBridge.loopbackBaseUrl = "http://127.0.0.1:$p"
                running.set(true)
                pool.execute { acceptLoop(sock) }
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
            val client = runCatching { sock.accept() }.getOrNull() ?: break
            pool.execute { handleClient(client) }
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 30_000
            val input = BufferedInputStream(socket.getInputStream(), 16 * 1024)
            val output = socket.getOutputStream()

            val reqLine = readLineAscii(input) ?: return
            val parts = reqLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase(Locale.ROOT)
            val rawTarget = parts[1]
            val path = rawTarget.substringBefore('?')
            val query = parseQuery(rawTarget.substringAfter('?', ""))

            val headers = HashMap<String, String>()
            while (true) {
                val line = readLineAscii(input) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) {
                    headers[line.substring(0, idx).trim().lowercase(Locale.ROOT)] = line.substring(idx + 1).trim()
                }
            }
            val contentLength = headers["content-length"]?.toLongOrNull() ?: 0L

            when {
                method == "GET" && (path == "/" || path == "/index.html") -> {
                    sendResponse(output, 200, "text/html; charset=utf-8", WEB_HTML.toByteArray(Charsets.UTF_8))
                }
                method == "GET" && path == "/api/status" -> {
                    val metrics = DeviceMonitor.sample(context).toJson()
                    sendResponse(output, 200, "application/json; charset=utf-8", metrics.toString().toByteArray(Charsets.UTF_8))
                }
                method == "GET" && path == "/api/files" -> {
                    val dir = SourceAutoImporter.transferDir(context)
                    val arr = JSONArray()
                    dir.listFiles()?.sortedByDescending { it.lastModified() }?.forEach { f ->
                        if (f.isFile) {
                            arr.put(JSONObject().apply {
                                put("name", f.name)
                                put("size", DeviceMonitor.formatBytes(f.length()))
                                put("downloadUrl", "/api/download?name=" + URLEncoder.encode(f.name, "UTF-8"))
                            })
                        }
                    }
                    sendResponse(output, 200, "application/json; charset=utf-8", arr.toString().toByteArray(Charsets.UTF_8))
                }
                method == "GET" && path == "/api/download" -> {
                    val name = query["name"]?.substringAfterLast('/')?.substringAfterLast('\\').orEmpty()
                    val file = File(SourceAutoImporter.transferDir(context), name)
                    if (name.isBlank() || !file.isFile) {
                        sendResponse(output, 404, "text/plain; charset=utf-8", "File not found".toByteArray())
                    } else {
                        sendFile(output, file, asAttachment = true)
                    }
                }
                method == "GET" && path.startsWith("/local-source/") -> {
                    val token = path.removePrefix("/local-source/")
                    val file = HostReflectBridge.resolveLoopbackFile(token)
                    if (file == null || !file.isFile) {
                        sendResponse(output, 404, "text/plain; charset=utf-8", "Not found".toByteArray())
                    } else {
                        sendFile(output, file, asAttachment = false)
                    }
                }
                method == "POST" && path == "/api/import-file" -> {
                    val rawName = query["name"].orEmpty().ifBlank { "upload_${System.currentTimeMillis()}.bin" }
                    val safeName = rawName.substringAfterLast('/').substringAfterLast('\\')
                    val tmp = File(context.cacheDir, "imp_${System.currentTimeMillis()}_$safeName")
                    streamToFile(input, contentLength, tmp)
                    val report = runBlocking { SourceAutoImporter.importFile(context, tmp, safeName) }
                    runCatching { tmp.delete() }
                    onImportCompleted(report)
                    sendResponse(output, 200, "application/json; charset=utf-8", report.toJson().toString().toByteArray(Charsets.UTF_8))
                }
                method == "POST" && path == "/api/import-text" -> {
                    val body = readBytesLimited(input, contentLength, 2 * 1024 * 1024).toString(Charsets.UTF_8)
                    val report = runBlocking { SourceAutoImporter.importRawText(context, body) }
                    onImportCompleted(report)
                    sendResponse(output, 200, "application/json; charset=utf-8", report.toJson().toString().toByteArray(Charsets.UTF_8))
                }
                method == "POST" && path == "/api/upload" -> {
                    val rawName = query["name"].orEmpty().ifBlank { "file_${System.currentTimeMillis()}.bin" }
                    val safeName = rawName.substringAfterLast('/').substringAfterLast('\\')
                    val dest = File(SourceAutoImporter.transferDir(context), safeName)
                    streamToFile(input, contentLength, dest)
                    onFileUploaded(dest)
                    val res = JSONObject().apply {
                        put("ok", true)
                        put("name", dest.name)
                        put("size", DeviceMonitor.formatBytes(dest.length()))
                        put("path", dest.absolutePath)
                    }
                    sendResponse(output, 200, "application/json; charset=utf-8", res.toString().toByteArray(Charsets.UTF_8))
                }
                else -> {
                    sendResponse(output, 404, "text/plain; charset=utf-8", "Not Found".toByteArray())
                }
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun readLineAscii(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) return if (out.size() == 0) null else out.toString("ISO-8859-1")
            if (b == '\n'.code) {
                val bytes = out.toByteArray()
                val len = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, Charsets.ISO_8859_1)
            }
            out.write(b)
            prev = b
        }
    }

    private fun streamToFile(input: InputStream, contentLength: Long, dest: File) {
        dest.parentFile?.mkdirs()
        FileOutputStream(dest).use { fos ->
            val buf = ByteArray(32 * 1024)
            var remaining = contentLength
            while (remaining > 0) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val n = input.read(buf, 0, toRead)
                if (n <= 0) break
                fos.write(buf, 0, n)
                remaining -= n
            }
        }
    }

    private fun readBytesLimited(input: InputStream, contentLength: Long, maxBytes: Int): ByteArray {
        val len = contentLength.coerceAtMost(maxBytes.toLong()).toInt().coerceAtLeast(0)
        val out = ByteArrayOutputStream(len)
        val buf = ByteArray(8192)
        var rem = len
        while (rem > 0) {
            val n = input.read(buf, 0, minOf(buf.size, rem))
            if (n <= 0) break
            out.write(buf, 0, n)
            rem -= n
        }
        return out.toByteArray()
    }

    private fun sendResponse(output: OutputStream, code: Int, contentType: String, body: ByteArray) {
        val statusText = when (code) {
            200 -> "OK"
            404 -> "Not Found"
            else -> "Error"
        }
        val header = "HTTP/1.1 $code $statusText\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Connection: close\r\n\r\n"
        output.write(header.toByteArray(Charsets.ISO_8859_1))
        output.write(body)
        output.flush()
    }

    private fun sendFile(output: OutputStream, file: File, asAttachment: Boolean) {
        val mime = when (file.extension.lowercase(Locale.ROOT)) {
            "json" -> "application/json; charset=utf-8"
            "m3u", "m3u8", "txt" -> "text/plain; charset=utf-8"
            "js" -> "application/javascript; charset=utf-8"
            "apk" -> "application/vnd.android.package-archive"
            else -> "application/octet-stream"
        }
        val disp = if (asAttachment) {
            "Content-Disposition: attachment; filename=\"${URLEncoder.encode(file.name, "UTF-8")}\"\r\n"
        } else ""
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: $mime\r\n" +
            "Content-Length: ${file.length()}\r\n" +
            disp +
            "Connection: close\r\n\r\n"
        output.write(header.toByteArray(Charsets.ISO_8859_1))
        FileInputStream(file).use { fis ->
            val buf = ByteArray(32 * 1024)
            while (true) {
                val n = fis.read(buf)
                if (n <= 0) break
                output.write(buf, 0, n)
            }
        }
        output.flush()
    }

    private fun parseQuery(q: String): Map<String, String> {
        if (q.isBlank()) return emptyMap()
        val map = HashMap<String, String>()
        q.split('&').forEach { kv ->
            val idx = kv.indexOf('=')
            if (idx > 0) {
                val k = runCatching { URLDecoder.decode(kv.substring(0, idx), "UTF-8") }.getOrDefault(kv.substring(0, idx))
                val v = runCatching { URLDecoder.decode(kv.substring(idx + 1), "UTF-8") }.getOrDefault(kv.substring(idx + 1))
                map[k] = v
            }
        }
        return map
    }

    companion object {
        private val WEB_HTML = """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8"/>
<meta name="viewport" content="width=device-width,initial-scale=1"/>
<title>AioTV 盒子管家 · 跨屏快传与万能导源</title>
<style>
  *{box-sizing:border-box}
  body{margin:0;background:#0b0f17;color:#e6edf7;font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif;padding:16px;max-width:760px;margin:0 auto}
  h1{font-size:20px;margin:4px 0 14px;color:#58b4ff}
  .card{background:#141b29;border:1px solid #24324a;border-radius:14px;padding:16px;margin-bottom:14px}
  .card h2{font-size:15px;margin:0 0 10px;color:#9cc8ff}
  .hint{font-size:12px;color:#8a9bb5;margin:6px 0 10px;line-height:1.5}
  input[type=file],textarea{width:100%;background:#0d1320;color:#e6edf7;border:1px solid #2b3c58;border-radius:10px;padding:10px;font-size:14px}
  textarea{min-height:92px;resize:vertical}
  .btn{display:inline-block;margin-top:10px;background:#1f7aff;color:#fff;border:none;border-radius:10px;padding:10px 18px;font-size:14px;font-weight:600;cursor:pointer}
  .btn.sec{background:#23324b}
  .prog{height:6px;background:#1c273b;border-radius:4px;overflow:hidden;margin-top:10px;display:none}
  .prog div{height:100%;background:#38c172;width:0;transition:width .15s}
  pre{background:#090d15;border:1px solid #1e2a3f;border-radius:10px;padding:10px;font-size:12px;white-space:pre-wrap;word-break:break-all;max-height:260px;overflow:auto;margin-top:10px}
  .grid{display:grid;grid-template-columns:1fr 1fr;gap:8px;font-size:13px}
  .kv{background:#0e1522;padding:8px 10px;border-radius:8px}
  .kv b{display:block;color:#7fa3cc;font-size:11px;margin-bottom:2px}
  .file-row{display:flex;justify-content:space-between;align-items:center;padding:8px 0;border-bottom:1px solid #1e293d;font-size:13px}
  .file-row a{color:#58b4ff;text-decoration:none}
</style>
</head>
<body>
<h1>AioTV 盒子管家 · 跨屏控制台</h1>

<div class="card">
  <h2>1. 万能自动导源（支持 ZIP 压缩包 / 11 类源）</h2>
  <div class="hint">可上传含多层文件夹的 .zip 压缩包，或任意 .json / .m3u / .txt / .webox.js / .webox.enc / .apk / .cbz / .mp3 文件，系统自动识别并分发到对应模块。</div>
  <input id="impFile" type="file" multiple/>
  <button class="btn" onclick="uploadImportFiles()">上传并自动导源</button>
  <div class="prog" id="impProg"><div id="impBar"></div></div>
  <pre id="impLog">等待上传...</pre>
</div>

<div class="card">
  <h2>2. 粘贴订阅链接 / JSON / 直播源文本</h2>
  <textarea id="rawText" placeholder="粘贴 TVBox 订阅 URL、苹果CMS API、M3U/TXT 直播源、Legado 书源 JSON、插件直链或 registry.json（支持多行 URL）"></textarea>
  <button class="btn" onclick="submitRawText()">自动识别并导入</button>
</div>

<div class="card">
  <h2>3. 局域网文件快传（传 APK / 视频 / 任意文件到电视）</h2>
  <input id="transFile" type="file" multiple/>
  <button class="btn sec" onclick="uploadTransferFiles()">发送到电视快传目录</button>
  <div class="prog" id="transProg"><div id="transBar"></div></div>
  <div id="fileList" style="margin-top:10px"></div>
</div>

<div class="card">
  <h2>4. 盒子实时状态</h2>
  <div class="grid" id="statusGrid">加载中...</div>
</div>

<script>
function sendStream(url, file, barId, progId) {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    xhr.open('POST', url + '?name=' + encodeURIComponent(file.name), true);
    document.getElementById(progId).style.display = 'block';
    xhr.upload.onprogress = e => {
      if (e.lengthComputable) {
        document.getElementById(barId).style.width = Math.round(e.loaded * 100 / e.total) + '%';
      }
    };
    xhr.onload = () => resolve(xhr.responseText);
    xhr.onerror = () => reject(new Error('网络传输失败'));
    xhr.send(file);
  });
}

async function uploadImportFiles() {
  const files = document.getElementById('impFile').files;
  if (!files.length) return alert('请先选择文件');
  const log = document.getElementById('impLog');
  log.textContent = '正在上传并自动识别导入，请稍候...\n';
  for (const f of files) {
    try {
      const txt = await sendStream('/api/import-file', f, 'impBar', 'impProg');
      const j = JSON.parse(txt);
      log.textContent += '\n[' + f.name + ']\n' + j.summary + '\n' +
        j.items.map(i => (i.success ? '[OK] ' : '[ERR] ') + '[' + i.category + '] ' + i.name + ' -> ' + i.message).join('\n') + '\n';
    } catch (e) {
      log.textContent += '\n[' + f.name + '] 失败: ' + e.message + '\n';
    }
  }
  loadFiles();
}

async function submitRawText() {
  const txt = document.getElementById('rawText').value.trim();
  if (!txt) return alert('请先粘贴内容');
  const log = document.getElementById('impLog');
  log.textContent = '正在识别并导入文本/链接...';
  const r = await fetch('/api/import-text', { method: 'POST', body: txt });
  const j = await r.json();
  log.textContent = j.summary + '\n' +
    j.items.map(i => (i.success ? '[OK] ' : '[ERR] ') + '[' + i.category + '] ' + i.name + ' -> ' + i.message).join('\n');
}

async function uploadTransferFiles() {
  const files = document.getElementById('transFile').files;
  if (!files.length) return alert('请先选择文件');
  for (const f of files) {
    await sendStream('/api/upload', f, 'transBar', 'transProg');
  }
  loadFiles();
  alert('传输完成，可在电视「管家 -> 局域网快传」中查看或安装');
}

async function loadFiles() {
  const r = await fetch('/api/files');
  const arr = await r.json();
  const box = document.getElementById('fileList');
  if (!arr.length) { box.innerHTML = '<div class="hint">快传目录暂无文件</div>'; return; }
  box.innerHTML = arr.map(f => '<div class="file-row"><span>' + f.name + ' (' + f.size + ')</span><a href="' + f.downloadUrl + '">下载</a></div>').join('');
}

async function refreshStatus() {
  try {
    const r = await fetch('/api/status');
    const s = await r.json();
    document.getElementById('statusGrid').innerHTML =
      '<div class="kv"><b>设备型号</b>' + s.deviceModel + '</div>' +
      '<div class="kv"><b>CPU</b>' + s.cpuModel + ' (' + s.cpuCores + '核 ' + s.cpuFreqMhz + 'MHz)</div>' +
      '<div class="kv"><b>内存占用</b>' + s.memUsed + ' / ' + s.memTotal + ' (' + s.memPercent + '%)</div>' +
      '<div class="kv"><b>存储空间</b>' + s.storageUsed + ' / ' + s.storageTotal + ' (' + s.storagePercent + '%)</div>' +
      '<div class="kv"><b>实时网速</b>下行 ' + s.rxSpeed + ' / 上行 ' + s.txSpeed + '</div>' +
      '<div class="kv"><b>网络 / Wi-Fi</b>' + s.networkType + ' · ' + s.wifiSsid + '</div>';
  } catch (e) {}
}
loadFiles();
refreshStatus();
setInterval(refreshStatus, 2500);
</script>
</body>
</html>
        """.trimIndent()
    }
}
