package com.mytvb.feature.douyin

/**
 * 抖音扫码登录页用的两段页面探测 JS。
 *
 * 出处：margbug01/MyDouyin（Apache-2.0）internal/dy/web_login.go，逐字移植，
 * 判定逻辑（可见性判定、状态互斥、各选择器）未做任何改动；
 * 仅把 Go 的字符串拼接换成 Kotlin 模板，并把 [LOGIN_CHECK_JS] 的顶层 await
 * 包成 async IIFE + window 变量（Android evaluateJavascript 不支持顶层 await、
 * 也不等待 Promise，结果由 [LOGIN_CHECK_KICK] 写入 window.__dyLoginCheck，
 * Activity 轮询读取）。
 */
object DouyinLoginJs {

    private const val CAPTCHA_FRAME_SELECTOR = "iframe[src*='/verifycenter/captcha/']"

    private const val CAPTCHA_SELECTOR =
        "$CAPTCHA_FRAME_SELECTOR, #vc_captcha_wrapper, .captcha_verify_container, " +
            ".vc-captcha-verify-container, #secsdk-captcha-drag-wrapper"

    private const val SECOND_VERIFY_SELECTOR =
        "#uc-second-verify *, .second-verify-mask, [class*='second_verify_mask'], " +
            "[class*='face_auth_mask'], .vc-second-valid-container, .vc-second-valid-mask"

    private const val VISIBLE_JS = """
const vis = e => {
  if (!e) return false;
  const r = e.getBoundingClientRect();
  return r.width > 0 && r.height > 0 && getComputedStyle(e).visibility === "visible";
};"""

    /**
     * 读登录页当前状态：二维码 src、是否已扫、是否过期、是否要求额外验证。
     * 过期时脚本自己点页面上的刷新控件（与页面「刷新」行为一致）。
     * 只读 DOM 状态、不 patch fetch/XHR 原生函数，避免被抖音安全 SDK
     * （uc-secure-tool-detect）识别为钩子。
     *
     * 函数体含 return，包成 IIFE 供 evaluateJavascript 直接执行（Go 侧由
     * bridgeEval 包函数，这里等价）。
     */
    const val LOGIN_STATE_JS = "(function() {" + VISIBLE_JS + """
if (window.__mdSignPage) return { src: "", scanned: false, expired: false, verify: false, signedIn: false, captchaHidden: false };
const captchaHidden = [...document.querySelectorAll("${CAPTCHA_FRAME_SELECTOR}")].some(e => getComputedStyle(e).visibility === "hidden");
const hasCaptcha = captchaHidden || [...document.querySelectorAll("${CAPTCHA_SELECTOR}")].some(vis)
  || [...document.querySelectorAll("#captcha_container > *")].some(e => e.id !== "nocaptcha-container" && !e.classList.contains("nocaptcha-container") && vis(e));
const hasSecondVerify = [...document.querySelectorAll("${SECOND_VERIFY_SELECTOR}")].some(vis);
const img = (hasCaptcha || hasSecondVerify) ? null : [...document.querySelectorAll("img")].find(e => {
  if (!vis(e) || e.closest("#uc-second-verify, .vc-second-valid-container")) return false;
  const r = e.getBoundingClientRect();
  return r.width >= 100 && Math.abs(r.width - r.height) < 8 && e.src && e.src.startsWith("data:image/");
});
let qrPanel = img;
for (let i = 0; i < 4 && qrPanel && qrPanel.parentElement; i++) qrPanel = qrPanel.parentElement;
const near = qrPanel ? qrPanel.innerText || "" : "";
const body = document.body ? document.body.innerText : "";
const scanAvatar = document.getElementById("douyin_login_comp_scan_code_avatar");
const scanDesc = document.getElementById("douyin_login_comp_scan_code_avatar_desc_id");
const scanText = vis(scanDesc) ? scanDesc.innerText : "";
const expiredEl = document.getElementById("douyin_login_comp_scan_code_qrcode_expired");
const hasExpiredControl = vis(expiredEl);
const expired = !hasCaptcha && !hasSecondVerify && (hasExpiredControl || /失效|过期/.test(near));
if (expired) {
  const scope = hasExpiredControl ? expiredEl : qrPanel;
  const r = [...scope.querySelectorAll("*")].find(e => e.children.length === 0 && /刷新/.test(e.textContent || "") && vis(e)) || (hasExpiredControl ? expiredEl : null);
  if (r) r.click();
}
const profile = document.readyState === "complete" && /抖音号/.test(body) && !/未登录|扫码登录/.test(body);
const verifyText = /身份验证|安全验证|短信验证|二次验证|扫码验证|刷脸验证|验证身份|验证登录密码|接收短信验证码|请使用验证码登录|本次登录需|当前账号未激活/.test(body);
const verify = hasCaptcha || hasSecondVerify || (!img && !profile && verifyText);
const scanned = !expired && !verify && (vis(scanAvatar) || /扫码成功|确认登录|手机上确认|上进行确认|正在登录/.test(near + "\n" + scanText));
const signedIn = !img && !verify && !scanned && !expired && profile;
if (!img && !expired && !verify && !scanned && !signedIn && !window.__mdNoTabClick && !window.__mdQRTabClicked) {
  const tab = [...document.querySelectorAll("button, div, span, li, a")].find(e => e.children.length === 0 && (e.textContent || "").trim() === "扫码登录" && vis(e));
  if (tab) { window.__mdQRTabClicked = true; tab.click(); }
}
return { src: img ? img.src : "", scanned, expired, verify, signedIn, captchaHidden };
})()"""

    /** 问抖音 WebView 里的会话能否访问其个人主页（登录态有效性判定）。 */
    const val LOGIN_CHECK_JS = """try {
	const resp = await fetch("/aweme/v1/web/user/profile/self/?device_platform=webapp&aid=6383&channel=channel_pc_web", { credentials: "include" });
	const r = await resp.json();
	if (!r || typeof r.status_code !== "number") return "unknown";
	if (r.status_code === 0 && r.user && r.user.sec_uid) return "valid";
	if (r.status_code === 8 || (r.status_code === 0 && (!r.user || !r.user.sec_uid))) return "invalid";
	return "unknown";
} catch {
	return "unknown";
}"""

    /** Android 侧执行入口：把 [LOGIN_CHECK_JS] 原文包进双层 async IIFE，结果落到 window 变量。 */
    const val LOGIN_CHECK_KICK = """window.__dyLoginCheck = "pending";
(async () => {
  window.__dyLoginCheck = await (async () => {
$LOGIN_CHECK_JS
  })();
})();"""

    /** 轮询读取 [LOGIN_CHECK_KICK] 的结果（pending = 异步请求还没回来）。 */
    const val LOGIN_CHECK_POLL = "(window.__dyLoginCheck || \"pending\")"
}
