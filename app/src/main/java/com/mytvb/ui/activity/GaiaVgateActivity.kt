package com.mytvb.ui.activity

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.mytvb.R
import com.mytvb.core.common.log.AppLog
import com.mytvb.core.ui.base.ScaledTextView
import com.mytvb.core.ui.base.UiOrientation
import com.mytvb.core.ui.base.UiScale
import com.mytvb.network.security.NetworkWebGateway
import com.mytvb.network.session.SessionStateRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import org.json.JSONObject

/**
 * 登录风控（gaia vgate）流程壳：register / validate 请求在主进程发（要带主进程的 cookie 与网络栈），
 * geetest 验证网页交给 :web 进程的 [GaiaVgateWebActivity]，主进程不再创建 WebView。
 */
class GaiaVgateActivity : AppCompatActivity() {

    private lateinit var status: TextView
    private val sessionGateway: SessionStateRepository by inject()
    private val webGateway: NetworkWebGateway by inject()

    /** register 拿到的 token，validate 时回传；页面重建后会丢，此时送来的验证结果一律作废 */
    private var pendingToken: String? = null

    private val geetestLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val token = pendingToken ?: return@registerForActivityResult
        if (result.resultCode != RESULT_OK) {
            if (result.data?.getBooleanExtra(GaiaVgateWebActivity.EXTRA_RENDER_GONE, false) == true) {
                // 验证网页的渲染进程没了：留在本页提示，用户返回后重试
                pendingToken = null
                status.text = getString(R.string.activity_verify_page_crashed)
            } else {
                setResult(RESULT_CANCELED)
                finish()
            }
            return@registerForActivityResult
        }
        submitValidate(
            token = token,
            validate = result.data?.getStringExtra(GaiaVgateWebActivity.EXTRA_VALIDATE).orEmpty().trim(),
            seccode = result.data?.getStringExtra(GaiaVgateWebActivity.EXTRA_SECCODE).orEmpty().trim(),
            challenge = result.data?.getStringExtra(GaiaVgateWebActivity.EXTRA_CHALLENGE).orEmpty().trim(),
        )
    }

    override fun attachBaseContext(newBase: Context) {
        UiScale.apply(newBase.resources, "gaia")
        super.attachBaseContext(newBase)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        UiOrientation.applyFromMirror(this)
        super.onCreate(savedInstanceState)

        val vVoucher = intent.getStringExtra(EXTRA_V_VOUCHER).orEmpty().trim()
        if (vVoucher.isBlank()) {
            setResult(RESULT_CANCELED)
            finish()
            return
        }

        status = ScaledTextView(this).apply {
            text = getString(R.string.activity_verifying_request)
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(
                android.util.TypedValue.COMPLEX_UNIT_PX,
                resources.getDimension(R.dimen.px30)
            )
            val pad = resources.getDimensionPixelSize(R.dimen.px20)
            setPadding(pad, pad, pad, pad)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                status,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        setContentView(root)

        lifecycleScope.launch {
            try {
                val reg = withContext(Dispatchers.IO) {
                    gaiaVgateRegister(vVoucher, sessionGateway, webGateway)
                }
                pendingToken = reg.token
                status.text = getString(R.string.activity_verify_waiting)
                geetestLauncher.launch(
                    Intent(this@GaiaVgateActivity, GaiaVgateWebActivity::class.java).apply {
                        putExtra(GaiaVgateWebActivity.EXTRA_GT, reg.gt)
                        putExtra(GaiaVgateWebActivity.EXTRA_CHALLENGE, reg.challenge)
                    }
                )
                // 壳页与验证页是同一步操作的两个画面，去掉中间的切换动画
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
                } else {
                    @Suppress("DEPRECATION")
                    overridePendingTransition(0, 0)
                }
            } catch (t: Throwable) {
                AppLog.e(TAG, "register failed", t)
                status.text = getString(R.string.risk_register_failed_format, t.message)
            }
        }
    }

    private fun submitValidate(token: String, validate: String, seccode: String, challenge: String) {
        if (validate.isBlank() || seccode.isBlank() || challenge.isBlank()) {
            setResult(RESULT_CANCELED)
            finish()
            return
        }
        lifecycleScope.launch {
            try {
                status.text = getString(R.string.activity_verify_success_submitting)
                val grisk = withContext(Dispatchers.IO) {
                    gaiaVgateValidate(
                        token = token,
                        geetestChallenge = challenge,
                        validate = validate,
                        seccode = seccode,
                        sessionGateway = sessionGateway,
                        webGateway = webGateway
                    )
                }
                val out = Intent().putExtra(EXTRA_GAIA_VTOKEN, grisk)
                setResult(RESULT_OK, out)
                finish()
            } catch (t: Throwable) {
                AppLog.e(TAG, "validate failed", t)
                status.text = getString(R.string.risk_submit_failed_format, t.message)
            }
        }
    }

    companion object {
        private const val TAG = "GaiaVgate"
        const val EXTRA_V_VOUCHER = "v_voucher"
        const val EXTRA_GAIA_VTOKEN = "gaia_vtoken"
    }
}

private data class GaiaVgateRegisterResult(
    val gt: String,
    val challenge: String,
    val token: String
)

private suspend fun gaiaVgateRegister(
    vVoucher: String,
    sessionGateway: SessionStateRepository,
    webGateway: NetworkWebGateway
): GaiaVgateRegisterResult {
    val csrf = sessionGateway.getCsrfToken()
    val baseUrl = "https://api.bilibili.com/x/gaia-vgate/v1/register"
    val url = if (csrf.isNotBlank()) "$baseUrl?csrf=$csrf" else baseUrl

    val form = mutableMapOf("v_voucher" to vVoucher)
    if (csrf.isNotBlank()) form["csrf"] = csrf

    val headers = webGateway.buildPiliWebHeaders(url, includeCookie = true)
    val json = webGateway.postFormJson(url, form, headers)

    val code = json.optInt("code", 0)
    if (code != 0) {
        val msg = json.optString("message", json.optString("msg", ""))
        throw RuntimeException("gaia_vgate_register code=$code msg=$msg")
    }
    val data = json.optJSONObject("data") ?: JSONObject()
    val token = data.optString("token", "").trim()
    val geetest = data.optJSONObject("geetest") ?: JSONObject()
    val gt = geetest.optString("gt", "").trim()
    val challenge = geetest.optString("challenge", "").trim()
    if (token.isBlank() || gt.isBlank() || challenge.isBlank()) {
        throw RuntimeException("gaia_vgate_register invalid data: token=${token.take(8)} gt=${gt.take(6)} challenge=${challenge.take(6)}")
    }
    return GaiaVgateRegisterResult(gt = gt, challenge = challenge, token = token)
}

private suspend fun gaiaVgateValidate(
    token: String,
    geetestChallenge: String,
    validate: String,
    seccode: String,
    sessionGateway: SessionStateRepository,
    webGateway: NetworkWebGateway
): String {
    val csrf = sessionGateway.getCsrfToken()
    val baseUrl = "https://api.bilibili.com/x/gaia-vgate/v1/validate"
    val url = if (csrf.isNotBlank()) "$baseUrl?csrf=$csrf" else baseUrl

    val form = mutableMapOf(
        "token" to token,
        "challenge" to geetestChallenge,
        "validate" to validate,
        "seccode" to seccode
    )
    if (csrf.isNotBlank()) form["csrf"] = csrf

    val headers = webGateway.buildPiliWebHeaders(url, includeCookie = true)
    val json = webGateway.postFormJson(url, form, headers)

    val code = json.optInt("code", 0)
    if (code != 0) {
        val msg = json.optString("message", json.optString("msg", ""))
        throw RuntimeException("gaia_vgate_validate code=$code msg=$msg")
    }
    val data = json.optJSONObject("data") ?: JSONObject()
    val isValid = data.optInt("is_valid", 0)
    if (isValid != 1) throw RuntimeException("gaia_vgate_validate_invalid")
    val griskId = data.optString("grisk_id", "").trim()
    if (griskId.isBlank()) throw RuntimeException("gaia_vgate_validate_missing_grisk_id")
    return griskId
}
