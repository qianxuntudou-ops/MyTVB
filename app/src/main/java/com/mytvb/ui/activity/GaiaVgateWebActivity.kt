package com.mytvb.ui.activity

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import com.mytvb.R
import com.mytvb.core.common.log.AppLog
import com.mytvb.core.ui.base.UiOrientation
import com.mytvb.core.ui.base.UiScale

/**
 * 登录风控的 geetest 验证网页，跑在 :web 进程：register / validate 请求仍由主进程的 [GaiaVgateActivity] 发，
 * 本页只加载验证网页并把 geetest 结果交回去。
 */
class GaiaVgateWebActivity : AppCompatActivity() {

    private var webView: WebView? = null

    override fun attachBaseContext(newBase: Context) {
        UiScale.apply(newBase.resources, "gaia")
        super.attachBaseContext(newBase)
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        UiOrientation.applyFromMirror(this)
        super.onCreate(savedInstanceState)

        val gt = intent.getStringExtra(EXTRA_GT).orEmpty().trim()
        val challenge = intent.getStringExtra(EXTRA_CHALLENGE).orEmpty().trim()
        if (gt.isBlank() || challenge.isBlank()) {
            finishWith(RESULT_CANCELED, renderGone = false)
            return
        }

        val wv = WebView(this)
        webView = wv
        wv.settings.javaScriptEnabled = true
        wv.settings.domStorageEnabled = true
        wv.settings.mediaPlaybackRequiresUserGesture = false
        wv.webChromeClient = WebChromeClient()
        // 渲染进程没了必须返回 true，否则 :web 整个进程被系统杀
        wv.webViewClient = object : WebViewClient() {
            @RequiresApi(Build.VERSION_CODES.O)
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                handleRenderProcessGone(detail.didCrash())
                return true
            }
        }
        wv.addJavascriptInterface(Bridge(), "Android")
        wv.loadDataWithBaseURL(
            "https://api.bilibili.com/",
            geetestHtml(gt = gt, challenge = challenge),
            "text/html", "utf-8", null,
        )
        setContentView(wv)
    }

    override fun onDestroy() {
        // 渲染崩溃后的实例已在 handleRenderProcessGone 里单独销毁，这里只走正常销毁
        webView?.let { wv ->
            runCatching {
                wv.removeJavascriptInterface("Android")
                wv.destroy()
            }
        }
        webView = null
        super.onDestroy()
    }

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
        if (!isFinishing && !isDestroyed) finishWith(RESULT_CANCELED, renderGone = true)
    }

    private fun finishWith(resultCode: Int, renderGone: Boolean) {
        val data = if (renderGone) Intent().putExtra(EXTRA_RENDER_GONE, true) else null
        setResult(resultCode, data)
        finish()
    }

    private inner class Bridge {
        @JavascriptInterface
        fun onGeetestResult(validate: String?, seccode: String?, geetestChallenge: String?) {
            val v = validate.orEmpty().trim()
            val s = seccode.orEmpty().trim()
            val c = geetestChallenge.orEmpty().trim()
            if (v.isBlank() || s.isBlank() || c.isBlank()) return
            // 回调在 WebView 的 JavaBridge 线程，切回主线程再 setResult / finish
            runOnUiThread {
                if (isFinishing || isDestroyed || webView == null) return@runOnUiThread
                setResult(
                    RESULT_OK,
                    Intent()
                        .putExtra(EXTRA_VALIDATE, v)
                        .putExtra(EXTRA_SECCODE, s)
                        .putExtra(EXTRA_CHALLENGE, c)
                )
                finish()
            }
        }
    }

    private fun geetestHtml(gt: String, challenge: String): String {
        val safeGt = gt.replace("'", "\\'")
        val safeChallenge = challenge.replace("'", "\\'")
        return """
<!DOCTYPE html>
<html>
<head>
  <meta name="viewport" content="width=device-width, initial-scale=1.0"/>
  <script src="https://static.geetest.com/static/tools/gt.js"></script>
  <style>
    body { font-family: sans-serif; margin: 0; padding: 16px; background:#1a1a2e; color:#fff; font-size: 20px; }
    #captcha { margin-top: 16px; }
    #btnStart { margin-top: 16px; padding: 12px 20px; font-size: 20px; }
  </style>
</head>
<body>
    <div>${getString(R.string.activity_geetest_title)}</div>
    <button id="btnStart" disabled>${getString(R.string.activity_geetest_start)}</button>
  <div id="captcha"></div>
  <script>
    function start() {
      if (typeof initGeetest !== 'function') {
        document.body.innerHTML = '<div>${getString(R.string.activity_geetest_load_failed)}</div>';
        return;
      }
      initGeetest({
        gt: '$safeGt',
        challenge: '$safeChallenge',
        new_captcha: true,
        product: 'bind',
        offline: false,
        https: true
      }, function (captchaObj) {
        captchaObj.appendTo('#captcha');
        captchaObj.onReady(function () {
          var btn = document.getElementById('btnStart');
          if (btn) btn.disabled = false;
        });
        var btn = document.getElementById('btnStart');
        if (btn) {
          btn.addEventListener('click', function () {
            captchaObj.verify();
          });
        }
        captchaObj.onSuccess(function () {
          var res = captchaObj.getValidate();
          if (!res) return;
          if (window.Android && window.Android.onGeetestResult) {
            window.Android.onGeetestResult(res.geetest_validate, res.geetest_seccode, res.geetest_challenge);
          }
        });
      });
    }
    start();
  </script>
</body>
</html>
        """.trimIndent()
    }

    companion object {
        private const val TAG = "GaiaVgateWeb"
        const val EXTRA_GT = "gt"
        const val EXTRA_CHALLENGE = "challenge"
        const val EXTRA_VALIDATE = "geetest_validate"
        const val EXTRA_SECCODE = "geetest_seccode"
        const val EXTRA_RENDER_GONE = "render_gone"
    }
}
