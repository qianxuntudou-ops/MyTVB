package com.mytvb.feature.douyin

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import com.mytvb.R
import com.mytvb.core.common.log.AppLog
import com.mytvb.core.ui.base.UiOrientation
import com.mytvb.core.ui.base.UiScale
import com.mytvb.databinding.ActivityDouyinLoginBinding
import org.json.JSONObject
import java.security.SecureRandom

/**
 * 抖音扫码登录页，跑在 :web 进程：WebView 铺满屏幕加载抖音登录页（有正常视口，
 * 不被抖音风控识破），但被上层不透明遮罩完全盖住，用户只看到弹窗；
 * 轮询页面状态把二维码画到弹窗上，登录成功后把 douyin.com 域 cookie 整串
 * 经 ActivityResult 回传主进程（主进程不出现 WebView 创建点）。
 *
 * 页面探测 JS 见 [DouyinLoginJs]（margbug01/MyDouyin 移植）；状态机对照
 * Go 桌面端 QRPoll：verify > 出码 > 登录成功(check) > 已扫 > 过期(3 秒宽限) > 取码中。
 */
class DouyinLoginActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDouyinLoginBinding
    private var webView: WebView? = null

    /** 轮询/重试共用一个 Handler，post 与 removeCallbacks 同实例，onDestroy 成对移除 */
    private val handler = Handler(Looper.getMainLooper())

    private val statePoller: Runnable = object : Runnable {
        override fun run() {
            if (!pollOnce()) return
            handler.postDelayed(this, STATE_POLL_MS)
        }
    }

    private val checkPoller: Runnable = object : Runnable {
        override fun run() {
            val wv = webView ?: return
            if (finished) return
            wv.evaluateJavascript(DouyinLoginJs.LOGIN_CHECK_POLL) { json ->
                if (finished) return@evaluateJavascript
                when (json?.trim()?.removeSurrounding("\"")) {
                    "valid" -> finishWithCookie()
                    "invalid", "unknown" -> checking = false // 对照参考实现：check 未过回到等待，下一轮再试
                    else -> if (++checkTick * CHECK_POLL_MS < CHECK_TIMEOUT_MS) {
                        handler.postDelayed(checkPoller, CHECK_POLL_MS)
                    } else {
                        checking = false
                    }
                }
            }
        }
    }

    private var sessionId = ""
    private var expireAt = 0L
    private var finished = false
    private var qrReady = false
    private var lastQrSrc = ""
    private var expiredSince = 0L
    private var expiredShown = false
    private var checking = false
    private var checkTick = 0
    private var loadRetried = false

    override fun attachBaseContext(newBase: Context) {
        UiScale.apply(newBase.resources, "douyin")
        super.attachBaseContext(newBase)
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        UiOrientation.applyFromMirror(this)
        super.onCreate(savedInstanceState)
        binding = ActivityDouyinLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                finishCanceled()
            }
        })
        binding.buttonLoginClose.setOnClickListener { finishCanceled() }
        binding.buttonQrRefresh.setOnClickListener { reloadPage() }
        // 窗口 attach 后再聚焦（onCreate 时 view 未 attach，requestFocus 会被根容器吃掉）
        binding.buttonLoginClose.post { binding.buttonLoginClose.requestFocus() }

        CookieManager.getInstance().setAcceptCookie(true)
        sessionId = newSessionId()
        expireAt = SystemClock.elapsedRealtime() + SESSION_TTL_MS
        attachWebView()
        webView?.loadUrl(pageUrl())
    }

    /**
     * WebView 铺满 web_host（最底层），视口必须是正常尺寸且可见——
     * 不让用户看到网页的做法是「遮」（上层不透明 web_mask + 弹窗）而不是「藏」
     * （0 尺寸或 GONE 会让抖音风控判定环境异常）。UA 保持系统默认。
     */
    @SuppressLint("SetJavaScriptEnabled")
    private fun attachWebView() {
        val wv = WebView(this)
        webView = wv
        wv.settings.javaScriptEnabled = true
        wv.settings.domStorageEnabled = true
        // 遥控焦点绝不能落进网页
        wv.isFocusable = false
        wv.webChromeClient = WebChromeClient()
        wv.webViewClient = object : WebViewClient() {
            @RequiresApi(Build.VERSION_CODES.O)
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                handleRenderProcessGone(detail.didCrash())
                return true
            }

            override fun onPageFinished(view: WebView, url: String) {
                startPolling()
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) handleLoadFailed()
            }
        }
        binding.webHost.addView(wv, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
    }

    // ---- 状态机 ----

    private fun pageUrl() = "https://creator.douyin.com/?tv_login=$sessionId"

    private fun startPolling() {
        handler.removeCallbacks(statePoller)
        handler.post(statePoller)
    }

    /** 一次页面探测。返回 false = 轮询结束（到期/完成/销毁），不再续约。 */
    private fun pollOnce(): Boolean {
        if (finished) return false
        val wv = webView ?: return false
        if (SystemClock.elapsedRealtime() >= expireAt) {
            showExpired(stopPolling = true)
            return false
        }
        wv.evaluateJavascript(DouyinLoginJs.LOGIN_STATE_JS) { json -> handleState(json) }
        return true
    }

    /** 状态优先级对照参考实现 QRPoll：verify > 出码 > 登录成功 > 已扫 > 过期 > 取码中。 */
    private fun handleState(json: String?) {
        if (finished) return
        val state = runCatching { JSONObject(json.orEmpty()) }.getOrNull() ?: return
        if (state.optBoolean("verify")) {
            binding.textQrStatus.setText(R.string.douyin_login_status_verify)
            return
        }
        val src = state.optString("src")
        if (src.isNotEmpty()) {
            showQr(src)
            return
        }
        // 二维码已从页面消失：cookie 里出现 sessionid 即登录动作完成，校验后回传
        if (hasSessionCookie()) {
            startLoginCheck()
            return
        }
        if (state.optBoolean("scanned")) {
            binding.textQrStatus.setText(R.string.douyin_login_status_scanned)
            return
        }
        if (state.optBoolean("expired")) {
            // 脚本已自动点页面刷新；3 秒宽限内等新码，超时才报过期
            if (expiredSince == 0L) expiredSince = SystemClock.elapsedRealtime()
            if (!expiredShown && SystemClock.elapsedRealtime() - expiredSince >= EXPIRED_GRACE_MS) {
                showExpired(stopPolling = false)
            }
            return
        }
        if (!qrReady) binding.textQrStatus.setText(R.string.douyin_login_status_loading)
    }

    /** 显示二维码（data URL 解码成 Bitmap 后 setImageBitmap，同红果口径）。 */
    private fun showQr(src: String) {
        expiredSince = 0
        expiredShown = false
        if (qrReady && src == lastQrSrc) return
        lastQrSrc = src
        val bitmap = dataUrlToBitmap(src) ?: return
        qrReady = true
        binding.imageQr.setImageBitmap(bitmap)
        binding.progressQr.visibility = View.GONE
        binding.textQrStatus.setText(R.string.douyin_login_status_wait_scan)
    }

    /** 报过期：焦点交给刷新钮让用户一键重开（轮询是否继续由调用方定）。 */
    private fun showExpired(stopPolling: Boolean) {
        expiredShown = true
        binding.textQrStatus.setText(R.string.douyin_login_status_expired)
        binding.buttonQrRefresh.requestFocus()
        if (stopPolling) handler.removeCallbacks(statePoller)
    }

    /** WebView 的 CookieManager 里 douyin.com 域已有非空 sessionid。 */
    private fun hasSessionCookie(): Boolean {
        val raw = CookieManager.getInstance().getCookie("https://www.douyin.com") ?: return false
        return raw.split(";").map { it.trim() }.any {
            it.startsWith("sessionid=") && it.length > "sessionid=".length
        }
    }

    private fun startLoginCheck() {
        if (checking) return
        val wv = webView ?: return
        checking = true
        checkTick = 0
        binding.textQrStatus.setText(R.string.douyin_login_status_syncing)
        wv.evaluateJavascript(DouyinLoginJs.LOGIN_CHECK_KICK, null)
        handler.post(checkPoller)
    }

    /**
     * 收集 host 为 douyin.com 或以 .douyin.com 结尾的全部 cookie，拼成
     * `name=value; name=value` 整串（对照 web.go 导出口径）。CookieManager
     * 无法按域枚举，用主域 + 登录用子域 getCookie 取并集，天然限定在
     * douyin.com 后缀内，按整对去重。
     */
    private fun collectCookieString(): String {
        val seen = LinkedHashSet<String>()
        for (url in COOKIE_URLS) {
            val raw = CookieManager.getInstance().getCookie(url) ?: continue
            raw.split(";").map { it.trim() }.filterTo(seen) { part ->
                part.indexOf('=') > 0
            }
        }
        return seen.joinToString("; ")
    }

    private fun dataUrlToBitmap(src: String): Bitmap? {
        if (!src.startsWith("data:image/")) return null
        val b64 = src.substringAfter("base64,", "")
        if (b64.isEmpty()) return null
        val bytes = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull() ?: return null
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    // ---- 刷新 / 结束 ----

    /** 「刷新二维码」：换新会话重载页面，重置 180 秒计时。 */
    private fun reloadPage() {
        sessionId = newSessionId()
        expireAt = SystemClock.elapsedRealtime() + SESSION_TTL_MS
        qrReady = false
        lastQrSrc = ""
        expiredSince = 0
        expiredShown = false
        checking = false
        loadRetried = false
        binding.imageQr.setImageBitmap(null)
        binding.progressQr.visibility = View.VISIBLE
        binding.textQrStatus.setText(R.string.douyin_login_status_loading)
        webView?.loadUrl(pageUrl())
        startPolling()
    }

    /** 主 frame 加载失败：重试一次，仍失败才按 load_failed 结束。 */
    private fun handleLoadFailed() {
        if (finished) return
        handler.removeCallbacks(statePoller)
        if (!loadRetried) {
            loadRetried = true
            AppLog.w(TAG, "登录页加载失败，重试一次")
            handler.postDelayed({ if (!finished) webView?.loadUrl(pageUrl()) }, LOAD_RETRY_MS)
            return
        }
        AppLog.e(TAG, "登录页重试后仍加载失败")
        finishWithError(ERROR_LOAD_FAILED)
    }

    /** 渲染进程没了必须返回 true，否则 :web 整个进程被系统杀（同 GaiaVgateWebActivity）。 */
    private fun handleRenderProcessGone(didCrash: Boolean) {
        AppLog.e(TAG, "WebView 渲染进程丢失 didCrash=$didCrash")
        // 实例已失效：只移除并销毁，不再 loadUrl（会白拉一个渲染进程）
        val wv = webView
        webView = null
        if (wv != null) {
            runCatching { wv.removeJavascriptInterface("Android") }
            runCatching { (wv.parent as? ViewGroup)?.removeView(wv) }
            runCatching { wv.destroy() }
        }
        if (!isFinishing && !isDestroyed) finishWithError(ERROR_RENDER_GONE)
    }

    private fun finishWithCookie() {
        val cookie = collectCookieString()
        if (cookie.isEmpty()) {
            checking = false
            return
        }
        finished = true
        handler.removeCallbacks(statePoller)
        handler.removeCallbacks(checkPoller)
        setResult(RESULT_OK, Intent().putExtra(EXTRA_COOKIE, cookie))
        finish()
    }

    /** 关闭钮 / BACK：取消，不附带 cookie。 */
    private fun finishCanceled() {
        finished = true
        handler.removeCallbacks(statePoller)
        handler.removeCallbacks(checkPoller)
        setResult(RESULT_CANCELED)
        finish()
    }

    private fun finishWithError(error: String) {
        finished = true
        handler.removeCallbacks(statePoller)
        handler.removeCallbacks(checkPoller)
        setResult(RESULT_CANCELED, Intent().putExtra(EXTRA_ERROR, error))
        finish()
    }

    private fun newSessionId(): String {
        val bytes = ByteArray(SESSION_ID_BYTES)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    override fun onDestroy() {
        handler.removeCallbacks(statePoller)
        handler.removeCallbacks(checkPoller)
        // 渲染崩溃后的实例已在 handleRenderProcessGone 里单独销毁，这里只走正常销毁：
        // removeJavascriptInterface → 从父布局移除 → destroy
        webView?.let { wv ->
            runCatching { wv.removeJavascriptInterface("Android") }
            runCatching { (wv.parent as? ViewGroup)?.removeView(wv) }
            runCatching { wv.destroy() }
        }
        webView = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "DouyinLogin"
        const val EXTRA_COOKIE = "douyin_login_cookie"
        const val EXTRA_ERROR = "douyin_login_error"
        const val ERROR_RENDER_GONE = "render_gone"
        const val ERROR_LOAD_FAILED = "load_failed"

        /** 会话有效期 180 秒（对照参考实现 QRStart lifetime） */
        private const val SESSION_TTL_MS = 180_000L
        private const val SESSION_ID_BYTES = 12
        private const val STATE_POLL_MS = 1_000L
        private const val EXPIRED_GRACE_MS = 3_000L
        private const val LOAD_RETRY_MS = 1_000L
        private const val CHECK_POLL_MS = 300L
        private const val CHECK_TIMEOUT_MS = 5_000L
        private val COOKIE_URLS = arrayOf(
            "https://www.douyin.com",
            "https://creator.douyin.com",
        )
    }
}
