@file:Suppress("SpellCheckingInspection")

package com.mytvb.network.account

import com.mytvb.core.common.log.AppLog
import com.mytvb.model.user.LevelInfo
import com.mytvb.model.user.UserDetailInfoModel

/**
 * [AccountSwitcher] 的可注入实现：会话/凭据读写与网络校验全部收敛到 [SessionOps]，
 * 生产环境由 [AccountSwitchers] 装配到 NetworkManager / CookieManager / UserRepository，
 * JVM 单测用替身注入。
 */
class AccountSwitcherCore(
    private val roster: AccountRosterStore,
    private val sessionOps: SessionOps
) : AccountSwitcher {

    companion object {
        private const val TAG = "AccountSwitcher"
        private const val IDENTITY_COOKIE_KEY = "SESSDATA"
    }

    /** 会话与凭据的读写抽象（生产实现见 [AccountSwitchers.NetworkSessionOps]） */
    interface SessionOps {
        fun currentMid(): Long?
        fun currentUserInfo(): UserDetailInfoModel?
        /**
         * 把本地用户资料快照静默写入会话 store（走不广播的底层路径）；
         * 广播统一由切换流程 activateAfterLogin → clearUserCaches 之后的
         * [notifySessionChanged] 承担，每条流程（切换/回滚）只发一次。
         */
        fun applyUserInfo(info: UserDetailInfoModel)
        fun readIdentityCookies(): Map<String, String>
        /** 只替换身份 cookie 四键，buvid 之类的设备 cookie 不动 */
        fun writeIdentityCookies(values: Map<String, String>)
        fun readAppToken(): AppTokenCredentials
        fun writeAppToken(accessToken: String?, refreshToken: String?, expiresAt: Long)
        fun clearWebRefreshToken()
        suspend fun activateAfterLogin()
        fun clearUserCaches()
        /** 等价 NetworkManager.clearUserSession(clearCookies = true, reason) */
        fun clearUserSession(reason: String)
        fun notifySessionChanged()
        /** 网络校验入口：拉当前用户资料，失败返回 failure */
        suspend fun refreshUserInfo(): Result<UserDetailInfoModel>
    }

    override suspend fun switchTo(mid: Long): AccountSwitchResult {
        if (sessionOps.currentMid() == mid) return AccountSwitchResult.AlreadyCurrent
        val target = roster.findByMid(mid) ?: return AccountSwitchResult.NotFound
        if (target.cookies[IDENTITY_COOKIE_KEY].isNullOrBlank()) return AccountSwitchResult.NotFound

        // 切换前把当前账号（若有）快照进名册，作为回滚备份；null = 原本未登录
        snapshotCurrent()
        val backup = roster.currentAccount()

        applyAccountCredentials(target)
        sessionOps.activateAfterLogin()
        sessionOps.clearUserCaches()
        sessionOps.notifySessionChanged()
        AppLog.i(TAG, "switching to mid=$mid backup=${backup?.mid ?: -1L}")

        val refreshed = runCatching { sessionOps.refreshUserInfo() }.getOrElse { Result.failure(it) }
        val verified = refreshed.getOrNull()
            ?.takeIf { it.isLogin && it.mid == mid }
            ?.takeIf { sessionOps.currentMid() == mid }

        return if (verified != null) {
            snapshotCurrent()
            val account = roster.findByMid(mid)
            if (account != null) {
                AppLog.i(TAG, "switch success mid=$mid")
                AccountSwitchResult.Success(account)
            } else {
                // 理论不达（校验通过后快照必在册）；按回滚失败处理兜底
                AccountSwitchResult.Failed("switched but account missing from roster", rolledBack = false)
            }
        } else {
            val reason = refreshed.exceptionOrNull()?.message
                ?.takeIf { it.isNotBlank() }
                ?: "verify failed: mid mismatch"
            // TransientVerifyException = IO 类临时失败（断网/超时），凭据未必失效：
            // 照常回滚但目标账号保留在名册，用户稍后重试即可
            val transient = refreshed.exceptionOrNull() is TransientVerifyException
            AppLog.w(TAG, "switch to mid=$mid verify failed ($reason, transient=$transient), backup=${backup?.mid ?: -1L}")
            rollback(mid, backup, reason, transient)
        }
    }

    override suspend fun snapshotCurrent() {
        val mid = sessionOps.currentMid() ?: return
        val info = sessionOps.currentUserInfo() ?: return
        val cookies = sessionOps.readIdentityCookies()
        if (cookies[IDENTITY_COOKIE_KEY].isNullOrBlank()) return
        val token = sessionOps.readAppToken()
        roster.upsert(
            StoredAccount(
                mid = mid,
                uname = info.uname,
                face = info.face,
                vipStatus = info.vipStatus,
                vipType = info.vipType,
                level = info.levelInfo?.currentLevel ?: 0,
                cookies = cookies,
                appAccessToken = token.accessToken?.takeIf { it.isNotBlank() },
                appRefreshToken = token.refreshToken?.takeIf { it.isNotBlank() },
                appTokenExpiresAt = token.expiresAt,
                savedAt = 0L
            )
        )
        AppLog.i(TAG, "snapshot account mid=$mid")
    }

    override fun accounts(): List<StoredAccount> = roster.all()

    override fun currentAccount(): StoredAccount? = roster.currentAccount()

    override fun removeAccount(mid: Long) = roster.removeAccount(mid)

    override suspend fun signOutCurrent(reason: String) {
        val mid = sessionOps.currentMid()
        // 与 UserInfoDialog 现有退出登录行为等价：clearUserSession（含清 cookie/app token/web
        // refresh token 并广播）+ 清 5 个用户缓存文件
        sessionOps.clearUserSession(reason)
        sessionOps.clearUserCaches()
        if (mid != null) {
            roster.removeAccount(mid)
            AppLog.i(TAG, "signOut removed account mid=$mid reason=$reason")
        }
    }

    /**
     * 校验失败时回滚：backup 非空写回原账号，否则清会话回到未登录。凭据失效类失败
     * （transient = false）同时把目标移出名册；transient = true（网络类临时失败）时
     * 目标保留在名册，凭据依然有效，稍后可直接重试。
     */
    private suspend fun rollback(
        failedMid: Long,
        backup: StoredAccount?,
        reason: String,
        transient: Boolean = false
    ): AccountSwitchResult {
        return if (backup != null && backup.mid != failedMid) {
            applyAccountCredentials(backup)
            sessionOps.activateAfterLogin()
            sessionOps.clearUserCaches()
            sessionOps.notifySessionChanged()
            if (!transient) roster.removeAccount(failedMid)
            AppLog.w(TAG, "rollback to mid=${backup.mid} after failed switch to mid=$failedMid (transient=$transient)")
            AccountSwitchResult.Failed(reason, rolledBack = true, transient = transient)
        } else {
            sessionOps.clearUserSession("accountSwitch.verifyFailed")
            sessionOps.clearUserCaches()
            if (!transient) roster.removeAccount(failedMid)
            AppLog.w(TAG, "no backup, cleared session after failed switch to mid=$failedMid (transient=$transient)")
            AccountSwitchResult.Failed(reason, rolledBack = false, transient = transient)
        }
    }

    /** 写入目标账号凭据：身份 cookie 四键 → app token 三项 → 清 web refresh token → 本地用户资料 */
    private fun applyAccountCredentials(account: StoredAccount) {
        sessionOps.writeIdentityCookies(account.cookies)
        sessionOps.writeAppToken(account.appAccessToken, account.appRefreshToken, account.appTokenExpiresAt)
        sessionOps.clearWebRefreshToken()
        sessionOps.applyUserInfo(buildLocalUserInfo(account))
    }

    /** 用名册字段构造本地用户资料（头像框/钱包等以服务端后续刷新为准） */
    private fun buildLocalUserInfo(account: StoredAccount): UserDetailInfoModel = UserDetailInfoModel(
        isLogin = true,
        mid = account.mid,
        uname = account.uname,
        face = account.face,
        vipStatus = account.vipStatus,
        vipType = account.vipType,
        levelInfo = LevelInfo(currentLevel = account.level)
    )
}
