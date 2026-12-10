package com.mytvb.feature.player.sponsor

import android.content.Context
import android.net.ConnectivityManager
import com.mytvb.core.common.log.AppLog
import com.mytvb.core.common.json.GsonHolder
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * 空降助手服务器地址扫码配置服务（issue#193 建议落地）。
 * 仿 [com.mytvb.core.common.log.LanLogServer]：设置页扫码弹窗显示期间启动、离开即停；
 * 同网段手机扫码（URL 自带 token）打开网页填写新地址 POST 上来，遥控器免逐字输入。
 *
 * 路由（`api` 路由均需 `t=token` 校验）：
 * - `GET /?t=token` — 配置页（内嵌 HTML，手机浏览器打开）
 * - `GET /api/config?t=token` — 当前自定义地址（空串=未自定义）
 * - `POST /api/config?t=token` — body `{"url":"..."}`，空串=清除恢复内置
 */
internal class SponsorConfigServer {

    companion object {
        private const val TAG = "SponsorConfigServer"
        private const val SOCKET_TIMEOUT_MS = 10_000
        private val gson = GsonHolder.DEFAULT
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var connectionPool: ExecutorService? = null

    @Volatile
    private var acceptThread: Thread? = null

    /** 本次会话随机 token，start() 时重新生成并拼进二维码 URL。 */
    var token: String = ""
        private set

    val isRunning: Boolean get() = serverSocket != null

    val port: Int? get() = serverSocket?.localPort

    fun start(): Boolean {
        if (isRunning) return true
        return runCatching {
            token = List(8) { "0123456789abcdef".random() }.joinToString("")
            serverSocket = ServerSocket(0)
            connectionPool = Executors.newCachedThreadPool { r ->
                Thread(r).apply { isDaemon = true }
            }
            acceptThread = thread(isDaemon = true, name = "SponsorConfigServer-accept") {
                acceptLoop()
            }
            true
        }.getOrElse {
            stop()
            AppLog.e(TAG, "start failed", it)
            false
        }
    }

    fun stop() {
        runCatching { serverSocket?.close() }
        serverSocket = null
        connectionPool?.shutdown()
        connectionPool = null
        acceptThread = null
    }

    /** 展示用完整地址（当前默认网络 IPv4，取法对齐 LanLogServer.firstLanIpv4）。 */
    fun buildUrl(context: Context): String? {
        val p = port ?: return null
        val ip = firstLanIpv4(context) ?: return null
        return "http://$ip:$p/?t=$token"
    }

    private fun acceptLoop() {
        val socket = serverSocket ?: return
        while (!socket.isClosed) {
            val client = runCatching { socket.accept() }.getOrNull() ?: break
            connectionPool?.execute { handleConnection(client) }
        }
    }

    private fun handleConnection(client: Socket) {
        runCatching {
            client.soTimeout = SOCKET_TIMEOUT_MS
            client.use { s ->
                val reader = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                var requestLine = reader.readLine() ?: return
                while (requestLine.isEmpty()) {
                    requestLine = reader.readLine() ?: return
                }
                var contentLength = 0
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    // 只认 Content-Length；手机浏览器对同源 fetch 不会用 chunked
                    if (line.startsWith("Content-Length:", ignoreCase = true)) {
                        contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                    }
                }
                val body = if (contentLength > 0) {
                    val buf = CharArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = reader.read(buf, read, contentLength - read)
                        if (n < 0) break
                        read += n
                    }
                    // reader 按 ISO_8859_1 逐字节映射为 char，此处还原原始字节再按 UTF-8 解析
                    // （POST body 是 UTF-8 JSON，地址可能含中文）
                    String(buf, 0, read).toByteArray(Charsets.ISO_8859_1).toString(Charsets.UTF_8)
                } else ""
                val method = requestLine.substringBefore(' ')
                val rawTarget = requestLine.removePrefix("$method ").substringBefore(' ')
                dispatch(s, method, rawTarget, body)
            }
        }
    }

    private fun dispatch(socket: Socket, method: String, rawTarget: String, body: String) {
        val path = rawTarget.substringBefore('?')
        val query = parseQuery(rawTarget.substringAfter('?', ""))

        if (method != "GET" && method != "POST") {
            respond(socket, 405, "Method Not Allowed", "text/plain; charset=utf-8", "GET/POST only")
            return
        }

        // 配置页放行（手动输 IP 也能打开，API 无 token 会 403）
        if (method == "GET" && (path == "/" || path == "/index.html")) {
            respond(socket, 200, "OK", "text/html; charset=utf-8", configPage())
            return
        }

        if (!path.startsWith("/api/")) {
            respond(socket, 404, "Not Found", "text/plain; charset=utf-8", "not found")
            return
        }

        if (query["t"] != token) {
            respond(socket, 403, "Forbidden", "application/json; charset=utf-8",
                """{"error":"invalid token, scan the QR code on TV"}""")
            return
        }

        when {
            path == "/api/config" && method == "GET" -> respondJson(
                socket, mapOf("url" to SponsorBlockRepository.customBaseUrl())
            )
            path == "/api/config" && method == "POST" -> handleSave(socket, body)
            else -> respond(socket, 404, "Not Found", "application/json; charset=utf-8",
                """{"error":"unknown api"}""")
        }
    }

    /** 写入自定义地址并回显规范化结果；空 url=清除恢复内置。 */
    private fun handleSave(socket: Socket, body: String) {
        val url = runCatching {
            gson.fromJson(body, Map::class.java)?.get("url")?.toString().orEmpty()
        }.getOrElse {
            respond(socket, 400, "Bad Request", "application/json; charset=utf-8",
                """{"error":"invalid json"}""")
            return
        }
        SponsorBlockRepository.setCustomBaseUrl(url)
        AppLog.i(TAG, "扫码配置已写入自定义地址 url=${url.take(60)}")
        respondJson(socket, mapOf(
            "ok" to true,
            "url" to SponsorBlockRepository.customBaseUrl()
        ))
    }

    private fun parseQuery(raw: String): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        return raw.split('&').mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx <= 0) return@mapNotNull null
            val key = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
            val value = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
            key to value
        }.toMap()
    }

    private fun respondJson(socket: Socket, body: Any) {
        respond(socket, 200, "OK", "application/json; charset=utf-8", gson.toJson(body))
    }

    private fun respond(socket: Socket, status: Int, reason: String, contentType: String, body: String) {
        respond(socket, status, reason, contentType, body.toByteArray(Charsets.UTF_8))
    }

    private fun respond(socket: Socket, status: Int, reason: String, contentType: String, body: ByteArray) {
        val head = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }.toByteArray(Charsets.ISO_8859_1)
        socket.getOutputStream().use { out ->
            out.write(head)
            out.write(body)
            out.flush()
        }
    }

    /**
     * 取对外可用的局域网 IPv4（issue#98 同款坑：须排除 Wi-Fi Direct p2p 接口）。
     * 首选 ConnectivityManager 当前默认网络；兜底网卡枚举按 wlan→eth 排序。
     */
    private fun firstLanIpv4(context: Context): String? {
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val linkProps = cm?.activeNetwork?.let { cm.getLinkProperties(it) }
            val activeIp = linkProps?.linkAddresses
                ?.mapNotNull { it.address }
                ?.filterIsInstance<Inet4Address>()
                ?.firstOrNull { !it.isLoopbackAddress }
                ?.hostAddress
            if (activeIp != null) return activeIp
        }
        return runCatching {
            val candidates =
                NetworkInterface.getNetworkInterfaces().asSequence()
                    .filter { it.isUp && !it.isLoopback }
                    .filter { !it.name.contains("p2p", ignoreCase = true) }
                    .flatMap { nic ->
                        nic.inetAddresses.asSequence()
                            .filterIsInstance<Inet4Address>()
                            .filter { !it.isLoopbackAddress }
                            .map { nic.name to it.hostAddress }
                    }
                    .toList()
            val preferred =
                candidates.firstOrNull { (name, _) -> name.startsWith("wlan") }
                    ?: candidates.firstOrNull { (name, _) -> name.startsWith("eth") }
                    ?: candidates.firstOrNull()
            preferred?.second
        }.getOrNull()
    }

    /** 配置页 HTML：手机浏览器打开，读取当前值、填新地址提交。 */
    private fun configPage(): String = """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>空降助手服务器配置</title>
<style>
body{font-family:system-ui,sans-serif;background:#f6f7f8;margin:0;padding:24px;}
.card{max-width:520px;margin:0 auto;background:#fff;border-radius:12px;padding:24px;box-shadow:0 2px 8px rgba(0,0,0,.08);}
h1{font-size:18px;margin:0 0 6px;color:#fb7299;}
p.tip{font-size:13px;color:#666;margin:0 0 16px;}
label{display:block;font-size:13px;color:#333;margin-bottom:6px;}
input{width:100%;box-sizing:border-box;font-size:15px;padding:10px;border:1px solid #ddd;border-radius:8px;margin-bottom:12px;}
button{width:100%;font-size:15px;padding:10px;border:0;border-radius:8px;background:#fb7299;color:#fff;}
.msg{margin-top:12px;font-size:13px;min-height:18px;}
.ok{color:#219653;} .err{color:#d0021b;}
</style>
</head>
<body>
<div class="card">
<h1>空降助手服务器配置</h1>
<p class="tip">填入 SponsorBlock 兼容 API 根地址（如 https://example.com 或 https://example.com/api）；留空并提交即恢复内置地址。</p>
<label for="u">服务器地址</label>
<input id="u" type="url" placeholder="https://..." autocomplete="off">
<button onclick="save()">保存到电视</button>
<div class="msg" id="m"></div>
</div>
<script>
var T=location.search.match(/[?&]t=([^&]+)/);
var TK=T?T[1]:'';
function save(){
  var m=document.getElementById('m');
  m.className='msg';m.textContent='保存中...';
  fetch('/api/config?t='+TK,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({url:document.getElementById('u').value})})
  .then(function(r){return r.json();})
  .then(function(d){
    if(d.ok){m.className='msg ok';m.textContent='已保存：'+(d.url||'（内置默认）');}
    else{m.className='msg err';m.textContent='失败：'+(d.error||'未知错误');}
  })
  .catch(function(e){m.className='msg err';m.textContent='网络错误：'+e;});
}
fetch('/api/config?t='+TK).then(function(r){return r.json();}).then(function(d){document.getElementById('u').value=d.url||'';}).catch(function(){});
</script>
</body>
</html>"""
}
