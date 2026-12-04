package com.mytvb.feature.cctv.h5e

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import android.webkit.WebViewClient
import com.mytvb.core.common.log.AppLog
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/**
 * CCTV H5e 影视点播解密——离屏 WebView 方案。
 *
 * 背景（2026-11-22 定案）：native wasm2c 宿主对 VOD 大 NAL 存在尚未定位的
 * VMP 状态分叉（jsdecVOD8 算出越界地址 trap），逐层排查（黄金内存注入/时钟
 * 对齐/globals/table）均无法收敛。而官方 worker（emscripten JS glue + wasm）
 * 在真 JS 引擎里被上游参照项目（cctv-h5e-decrypt-ref，MIT）与本地浏览器
 * 双重实证：三个分片与 node CLI 输出字节级一致。
 *
 * 因此 VOD 解密改走离屏 WebView：assets/h5e/h5e_bundle.js 内嵌官方 worker
 * （H5player.json 拉取已替换为 data:URI，无网络依赖），bridge 协议：
 *   控制通道（小数据，Promise + onResult 回调）：
 *     H5EBridge.beginSession() / endSession() -> "ok"
 *   分片通道（2026-12-04 起，分块传输协议；evaluateJavascript 只传 id 和长度，
 *   避免整片 base64 过桥——2.5MB 分片 base64 后 ~3.4MB 字符串，Java 堆每片
 *   25-40MB 大对象垃圾）：
 *     1. Java 建会话 segments[id]（input 引用加密分片），
 *        调 H5EBridge.decryptSegment(id, totalLen)
 *     2. JS 按 48KB 原始字节（base64 后 64KB）主动拉输入：
 *        H5eNative.pullChunk(id, offset, 49152) -> b64（offset 越界返回空串=EOF）
 *     3. JS 按 48KB 分块推输出：H5eNative.pushChunk(id, b64)
 *     4. JS 推完返回 "ok"（失败 "err:..."），经 H5eNative.onResult(id, r)
 *        唤醒等待线程，输出从会话的 ByteArrayOutputStream 收
 * 会话模型与上游 CLI 一致：一个视频一个 session，跨分片保持状态；
 * 换视频（新 guid/换集）调用 [endSession] 后下一次解密自动重建。
 * 直播仍走 native（CctvH5eDecryptor）——直播短会话 + 小 NAL native 一直正常。
 */
object H5eWebViewDecryptor {

    private const val TAG = "H5eWebViewDecrypt"
    private const val INIT_TIMEOUT_MS = 15_000L
    private const val SEGMENT_TIMEOUT_MS = 20_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private var webView: WebView? = null
    private var initLatch = CountDownLatch(1)
    private var initFailed: Throwable? = null
    private var sessionBegun = false
    private val requestIds = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, (String) -> Unit>()

    /** 分片传输会话（id -> 会话）：加密分片由 JS pullChunk 拉、解密结果由 JS pushChunk 推。 */
    private val segments = ConcurrentHashMap<Int, SegmentSession>()

    /** 首次解密前调用（主线程之外也可）：确保 WebView 就绪 + session 建立。失败返回 false。 */
    @Synchronized
    fun ensureReady(context: Context): Boolean {
        if (initFailed != null) return false
        if (webView != null && sessionBegun) return true
        if (webView == null) {
            val appContext = context.applicationContext
            val latch = CountDownLatch(1)
            mainHandler.post {
                try {
                    webView = createWebView(appContext)
                    initLatch.countDown()
                } catch (t: Throwable) {
                    initFailed = t
                    initLatch.countDown()
                } finally {
                    latch.countDown()
                }
            }
            if (!latch.await(10, TimeUnit.SECONDS) || initFailed != null) {
                AppLog.e(TAG, "WebView 初始化失败", initFailed)
                return false
            }
        }
        // 等 bundle（3.1MB 含内嵌 wasm）解析完成、bridge 可用
        if (!waitForBridge(INIT_TIMEOUT_MS)) {
            AppLog.e(TAG, "H5EBridge 未就绪（bundle 加载失败？）")
            initFailed = IllegalStateException("bridge not ready")
            return false
        }
        // session 建立（JS 侧 InitPlayer + H5player.json data:URI 拉取，~600ms）
        if (!sessionBegun) {
            val result = evaluateBlocking("H5EBridge.beginSession()", INIT_TIMEOUT_MS)
            if (result != "ok") {
                AppLog.e(TAG, "beginSession 失败: $result")
                initFailed = IllegalStateException("beginSession: $result")
                return false
            }
            sessionBegun = true
            AppLog.i(TAG, "WebView 解密会话就绪")
        }
        return true
    }

    /**
     * 解密一段 VOD TS 分片。返回解密后的字节数组；失败（初始化/超时/JS 错误）返回 null，
     * 调用方走既有回退链（native → WebView 播放兜底）。
     */
    fun decryptVodSegment(context: Context, segment: ByteArray): ByteArray? {
        if (!ensureReady(context)) {
            // 前置失败（WebView 初始化失败/bridge 未就绪/beginSession 失败），细节见 ensureReady 内部日志
            AppLog.w(TAG, "decryptSegment 前置失败（WebView 未就绪），分片=${segment.size}B（id 未分配）")
            return null
        }
        val id = requestIds.getAndIncrement()
        val session = SegmentSession(segment)
        segments[id] = session
        // evaluateJavascript 只传 id 和长度；加密分片由 JS pullChunk 分块拉，解密结果由 JS pushChunk 分块推
        val js = "(function(){var id=$id;var len=${segment.size};H5EBridge.decryptSegment(id,len)" +
            ".then(function(r){H5eNative.onResult(id,r)})" +
            ".catch(function(e){H5eNative.onResult(id,'err:'+(e&&e.message||e))});})()"
        val posted = mainHandler.post {
            runCatching { webView?.evaluateJavascript(js, null) }
                .onFailure {
                    session.result = "err:${it.message}"
                    session.latch.countDown()
                }
        }
        if (!posted) {
            // 主线程 post 失败，evaluateJavascript 根本没发出去
            segments.remove(id)
            AppLog.w(TAG, "decryptSegment 调度失败（主线程 post 返回 false），id=$id 分片=${segment.size}B")
            return null
        }
        try {
            if (!session.latch.await(SEGMENT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                // 等待超时：JS 侧没在时限内回调 onResult（segments 已移除，后续 pullChunk 会报 no-session）
                segments.remove(id)
                AppLog.w(TAG, "decryptSegment 等待超时（${SEGMENT_TIMEOUT_MS}ms 内无终态回调），id=$id 分片=${segment.size}B")
                return null
            }
        } catch (e: InterruptedException) {
            // 等待线程被中断（media3 seek/cancelLoading 打断加载线程）：恢复中断标志，
            // 清掉会话后抛取消信号——不返回 null，null 会被调用方当成解密失败去回退
            // native 白解一遍
            Thread.currentThread().interrupt()
            segments.remove(id)
            AppLog.w(TAG, "decryptSegment 等待被中断（加载线程被 seek/取消打断），id=$id 分片=${segment.size}B")
            throw java.io.InterruptedIOException("decrypt interrupted id=$id")
        }
        segments.remove(id)
        val result = session.result
        if (result != "ok") {
            if (result == null) {
                // latch 被唤醒但没有任何终态回调写入 result（异常路径，需排查是谁 countDown 的）
                AppLog.w(TAG, "decryptSegment 失败：无终态回调（result=null 就被唤醒），id=$id 分片=${segment.size}B")
            } else {
                // JS 返回 "err:..." / pushChunk 置 "err:bad-chunk" / release 置 "err:released" 等，原样打出
                AppLog.w(TAG, "decryptSegment 失败：id=$id 分片=${segment.size}B result=$result")
            }
            return null
        }
        return session.output.toByteArray()
    }

    /** 换视频/退出播放时调用：结束会话（下一次解密自动重建 session）。 */
    @Synchronized
    fun endSession() {
        if (!sessionBegun) return
        sessionBegun = false
        val wv = webView ?: return
        mainHandler.post {
            runCatching { wv.evaluateJavascript("H5EBridge.endSession().then(function(){H5eNative.onResult(-1,'ok')})", null) }
        }
        AppLog.i(TAG, "会话已结束（下次解密重建）")
    }

    /**
     * 释放 WebView（播放器销毁时调用；保持常驻可省去下次初始化开销）。
     *
     * 这个离屏 WebView 装着 3MB 的 h5e bundle 和一份 wasm 实例（线性内存 16MB 起），
     * 只调 `destroy()` 会留下页面上下文与 JS 侧 wasm 内存到 GC 前。补全清理顺序：
     * 停加载 → 切空白页让页面卸载 → 摘 JS 接口 → 清历史/缓存 → 剥子 View → destroy。
     * 同时清 [pending] 与 [segments]：里面是各调用线程的 latch，留着会吊住等待方。
     */
    @Synchronized
    fun release() {
        sessionBegun = false
        val wv = webView
        webView = null
        initFailed = null
        pending.clear()
        segments.values.forEach {
            it.result = "err:released"
            it.latch.countDown()
        }
        segments.clear()
        if (wv != null) mainHandler.post {
            runCatching { wv.stopLoading() }
            runCatching { wv.loadUrl("about:blank") }
            runCatching { wv.removeJavascriptInterface("H5eNative") }
            runCatching { wv.clearHistory() }
            runCatching { wv.clearCache(true) }
            runCatching { wv.removeAllViews() }
            runCatching { wv.destroy() }
            AppLog.i(TAG, "离屏解密 WebView 已销毁")
        }
    }

    /** WebView 是否可用（车机等无 WebView 环境返回 false，调用方直接走 native/回退）。 */
    fun isWebViewAvailable(context: Context): Boolean = runCatching {
        android.webkit.WebView.getCurrentWebViewPackage() != null
    }.getOrDefault(true)

    /**
     * 离屏 WebView 渲染进程丢失兜底（回调在主线程）：返回 true 保住宿主进程。
     *
     * 字段清理口径与 [release] 一致，下一次 [ensureReady] 会自动重建 WebView 并重开会话；
     * 在途/等待中的解密请求按失败收尾（逐个唤醒闭包内的 latch，等待方不会永久挂着）。
     * 旧实例只剥离销毁，不能 loadUrl("about:blank")——渲染进程已没了，切空白页会白白
     * 再拉起一个。不持对象锁：解密线程可能在锁内等重建 latch，持锁会让主线程跟着阻塞。
     */
    fun handleRenderProcessGone(wv: WebView): Boolean {
        AppLog.e(TAG, "离屏解密 WebView 渲染进程丢失，销毁待重建")
        pending.values.forEach { it("err:render process gone") }
        pending.clear()
        segments.values.forEach {
            it.result = "err:render process gone"
            it.latch.countDown()
        }
        segments.clear()
        webView = null
        initFailed = null
        sessionBegun = false
        mainHandler.post {
            runCatching { wv.removeAllViews() }
            runCatching { wv.destroy() }
            AppLog.i(TAG, "崩溃的离屏解密 WebView 已销毁")
        }
        return true
    }

    // ---- 内部 ----

    /** 轮询 H5EBridge 就绪（bundle 异步加载 + wasm instantiate）。 */
    private fun waitForBridge(timeoutMs: Long): Boolean {
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        var probeCount = 0
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            val latch = CountDownLatch(1)
            var ready = false
            var diag = ""
            mainHandler.post {
                val wv = webView
                if (wv == null) {
                    diag = "no-webview"
                    latch.countDown()
                    return@post
                }
                runCatching {
                    wv.evaluateJavascript(
                        "(typeof H5EBridge !== 'undefined' && typeof H5EBridge.beginSession === 'function')" +
                            "+'|'+document.readyState+'|'+(document.scripts?document.scripts.length:-1)"
                    ) { v ->
                        diag = v ?: "null"
                        // evaluateJavascript 返回 JSON 编码字符串（带双引号），剥掉再判
                        ready = v?.trim('"')?.startsWith("true") == true
                        latch.countDown()
                    }
                }.onFailure {
                    diag = "eval-fail:${it.message}"
                    latch.countDown()
                }
            }
            latch.await(3, TimeUnit.SECONDS)
            probeCount++
            if (probeCount <= 3 || probeCount % 20 == 0) {
                AppLog.i(TAG, "bridgeProbe #$probeCount -> $diag")
            }
            if (ready) return true
            Thread.sleep(150)
        }
        return false
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(context: Context): WebView {
        val wv = WebView(context)
        wv.settings.apply {
            javaScriptEnabled = true
            allowFileAccess = true
            allowContentAccess = false
            // 离屏解密专用：无渲染需求，禁掉一切网络与定位
            blockNetworkLoads = false // bundle 内 H5player.json 已是 data:URI，无真实网络
            mediaPlaybackRequiresUserGesture = false
        }
        wv.setBackgroundColor(0)
        wv.layoutParams = android.view.ViewGroup.LayoutParams(1, 1)
        wv.layout(0, 0, 1, 1)
        wv.addJavascriptInterface(Bridge(), "H5eNative")
        // 渲染进程崩溃兜底：返回 true 让宿主进程不被系统连坐杀掉（默认 false 会杀进程）
        wv.webViewClient = object : WebViewClient() {
            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean = handleRenderProcessGone(view ?: wv)
        }
        wv.loadUrl("file:///android_asset/h5e/h5e_decrypt.html")
        return wv
    }

    /** evaluateJavascript 的 Promise 版：requestId 回调对齐（beginSession 等小调用）。 */
    private fun evaluateBlocking(expr: String, timeoutMs: Long): String? {
        // 一次性小调用：直接用负 id 通道
        val id = -requestIds.getAndIncrement()
        val latch = CountDownLatch(1)
        var out: String? = null
        pending[id] = { r -> out = r; latch.countDown() }
        val posted = mainHandler.post {
            runCatching {
                webView?.evaluateJavascript(
                    "$expr.then(function(out){H5eNative.onResult($id,out)})", null)
            }.onFailure {
                out = "err:${it.message}"
                latch.countDown()
            }
        }
        if (!posted || !latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            pending.remove(id)
            return null
        }
        return out
    }

    /**
     * 单个分片的传输会话：[input] 引用加密分片（不拷贝），解密输出经 pushChunk
     * 分块写入 [output]；[result] 为终态（"ok" 或 "err:..."），由 onResult 写入并唤醒等待线程。
     */
    private class SegmentSession(val input: ByteArray) {
        val output = ByteArrayOutputStream(input.size)
        val latch = CountDownLatch(1)

        @Volatile
        var result: String? = null
    }

    /**
     * JS -> Java 桥。JavascriptInterface 方法都运行在 JavaBridge 线程，同步执行、
     * 不切主线程；分块协议见文件头注释（块 48KB 原始字节，base64 后 64KB）。
     */
    private class Bridge {
        /** 回调入口：分片会话终态（segments）优先，负 id 小调用通道（pending）兜底。 */
        @JavascriptInterface
        fun onResult(id: Int, result: String) {
            val session = segments.remove(id)
            if (session != null) {
                session.result = result
                session.latch.countDown()
            } else {
                pending.remove(id)?.invoke(result)
            }
        }

        /** JS 按 48KB 块拉加密分片：offset 越界返回空串（EOF），会话不存在返回 "err:no-session"。 */
        @JavascriptInterface
        fun pullChunk(id: Int, offset: Int, length: Int): String {
            val session = segments[id] ?: run {
                // 会话不存在：多半是等待超时/释放后会话已被移除，而 JS 还在拉输入
                AppLog.i(TAG, "pullChunk 无会话（续播 seek 取消后的预期行为） id=$id offset=$offset 现存会话=${segments.keys}")
                return "err:no-session"
            }
            val input = session.input
            if (offset < 0 || offset >= input.size) return ""
            val len = minOf(length, input.size - offset)
            return android.util.Base64.encodeToString(input, offset, len, android.util.Base64.NO_WRAP)
        }

        /** JS 按 48KB 块推解密输出：解码/写入失败置 "err:bad-chunk" 并唤醒，异常不抛回 WebView。 */
        @JavascriptInterface
        fun pushChunk(id: Int, b64: String) {
            val session = segments[id] ?: return
            runCatching {
                session.output.write(java.util.Base64.getDecoder().decode(b64))
            }.onFailure {
                AppLog.w(TAG, "pushChunk 写入失败 id=$id b64长度=${b64.length} 异常=${it.javaClass.name}: ${it.message}")
                session.result = "err:bad-chunk"
                session.latch.countDown()
            }
        }
    }
}
