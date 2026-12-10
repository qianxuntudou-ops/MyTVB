package com.mytvb.feature.douyin.net

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

/**
 * 登录代次不符：本次登录发起（取 [DouyinAccount.currentGeneration]）到落盘核对之间，发生过
 * 登出或另一次登录成功，本次结果作废不落盘（红果 HongguoAccount 的 LOGIN_CANCELLED 同语义）。
 */
internal class DouyinLoginStaleException(val attempt: Int, val current: Int) :
    IllegalStateException("抖音登录已取消：登录期间账号状态已变化（attempt=$attempt current=$current）") {

    /** 稳定原因码：上层按码分文案（本次作废，提示重新操作）。 */
    val code: String get() = CODE_LOGIN_CANCELLED

    companion object {
        const val CODE_LOGIN_CANCELLED = "LOGIN_CANCELLED"
    }
}

/**
 * 登录 cookie 校验失败：候选 cookie 已临时落盘但 [DouyinClient.selfProfile] 拉不到资料或
 * sec_uid 为空，会话已还原为登录前内容（红果的「登录态已失效或拉取资料失败」同语义）。
 */
internal class DouyinLoginValidationException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause) {

    /** 稳定原因码。 */
    val code: String get() = CODE_VALIDATE_FAILED

    companion object {
        const val CODE_VALIDATE_FAILED = "VALIDATE_FAILED"
    }
}

/**
 * 抖音账号登录管理：登录 cookie 的校验落盘、登出、登录代次与失效标记。语义照红果
 * HongguoAccount（2026-12 用户拍板）：
 *
 * - 登录代次只在登出、一次登录成功两种情况递增；关闭登录页不递增也不经过本类——本类
 *   不提供任何关窗时调用的方法。在途登录的校验段挂 [scope]（应用级、不随登录页关闭而
 *   取消，由调用方传入，红果 submitLogin 跑 repository.loginScope 同语义），登录页关闭
 *   取消调用协程时校验照常完成。
 * - 登录结果落盘前核对代次：发起时的代次与当前不一致即作废，抛 [DouyinLoginStaleException]。
 * - 登录 cookie 落盘前必须经 [DouyinClient.selfProfile] 校验：失败或 sec_uid 为空不保存，
 *   还原登录前会话内容，置失效标记并抛 [DouyinLoginValidationException]。
 * - 失败一律抛带原因的异常，不做静默兜底。
 */
internal class DouyinAccount(
    private val client: DouyinClient,
    private val store: DouyinSessionStore,
    /**
     * 校验段执行的作用域：必须是不随登录页关闭而取消的应用级 scope（调用方传入，建议
     * SupervisorJob() + Dispatchers.IO）。校验段经 withContext(scope.coroutineContext) 挂到
     * 本 scope 的 Job 下（传入 context 含 Job 即成为校验协程的父），登录页关闭取消调用
     * 协程时不中断，随本 scope 取消。
     */
    private val scope: CoroutineScope
) {

    /** 登录代次：登出 / 一次登录成功各 +1，在途登录落盘前据此作废（红果同款）。 */
    private val loginGeneration = AtomicInteger(0)

    /** 登录判定（转 [DouyinClient] 口径：登录 cookie 串里有非空 sessionid 项）。 */
    fun isLoggedIn(): Boolean = client.isLoggedIn()

    /** 登录态已被校验判定失效（票据仍在，上层应显示未登录并提示重登）。 */
    fun isSessionExpired(): Boolean = client.isLoggedIn() && store.get(KEY_SESSION_EXPIRED) == MARK_EXPIRED

    /** 置失效标记：登录态在校验中被服务端拒绝时调用，上层经 [isSessionExpired] 可见。 */
    fun markSessionExpired() {
        store.put(KEY_SESSION_EXPIRED, MARK_EXPIRED)
    }

    /** 当前登录代次：发起登录时取值，落盘核对时传回 [applyLoginCookie]。 */
    fun currentGeneration(): Int = loginGeneration.get()

    /**
     * 应用一次登录 cookie（浏览器导出的 douyin.com cookie 原文）：先落候选 cookie 供校验
     * 接口读取，[DouyinClient.selfProfile] 校验通过才确认落盘并递增代次；校验失败或代次
     * 不符都还原登录前会话内容（游客三令牌 ttwid/msToken/verifyFp 不在本流程写入，无需
     * 还原）。
     *
     * [attempt] 是发起登录时的 [currentGeneration] 值：落盘前核对，期间发生过登出或另一次
     * 登录成功（代次已变）即抛 [DouyinLoginStaleException] 不落盘。
     */
    suspend fun applyLoginCookie(cookie: String, attempt: Int): DouyinProfile {
        // 登录前会话内容快照：失败时还原的唯一会话键（本流程只写 loginCookie 一个键）
        val snapshot = store.get(DouyinClient.KEY_LOGIN_COOKIE).orEmpty()
        client.setLoginCookie(cookie)
        return try {
            // 校验段挂应用级 scope（见类注释）：登录页关闭取消外层协程时校验照常完成
            withContext(scope.coroutineContext) {
                val profile = client.selfProfile()
                if (profile.secUid.isEmpty()) {
                    // 与 client.selfProfile 的 sec_uid 空口径一致（参考实现 ErrNeedLogin）
                    throw DouyinLoginRequiredException(SELF_PATH)
                }
                // 落盘前核对代次：期间登出 / 另一次成功，本次作废
                if (loginGeneration.get() != attempt) {
                    throw DouyinLoginStaleException(attempt, loginGeneration.get())
                }
                // 校验与代次核对都过：确认落盘；重登成功清失效标记（红果 saveAccount 同款）
                store.put(DouyinClient.KEY_LOGIN_COOKIE, cookie)
                loginGeneration.incrementAndGet()
                store.put(KEY_SESSION_EXPIRED, "")
                profile
            }
        } catch (t: Throwable) {
            // 失败不落盘：候选 cookie 回滚为登录前会话内容（代次不符同样回滚，不留作废结果）
            store.put(DouyinClient.KEY_LOGIN_COOKIE, snapshot)
            if (t is DouyinLoginRequiredException) {
                // 校验判定登录态无效：置失效标记让上层可见（还原后旧登录若有效则照常在位）
                markSessionExpired()
                throw DouyinLoginValidationException("抖音登录 cookie 校验失败：会话无效或已过期", t)
            }
            throw t
        }
    }

    /**
     * 退出：作废在途登录（代次 +1，之后到期的登录结果落盘必被拒）、清登录 cookie、清失效
     * 标记（登出后是未登录，不是「已过期」；游客令牌 ttwid/msToken/verifyFp 保留）。红果
     * logout 同语义。
     */
    fun logout() {
        loginGeneration.incrementAndGet()
        client.clearLogin()
        store.put(KEY_SESSION_EXPIRED, "")
    }

    companion object {
        /** 失效标记的 store 键（字符串 KV；持久化，重启后上层仍可查）。 */
        const val KEY_SESSION_EXPIRED = "sessionExpired"

        private const val MARK_EXPIRED = "1"

        private const val SELF_PATH = "/aweme/v1/web/user/profile/self/"
    }
}
