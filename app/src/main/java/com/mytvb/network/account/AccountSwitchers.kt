@file:Suppress("SpellCheckingInspection")

package com.mytvb.network.account

import android.content.Context
import android.content.SharedPreferences
import com.mytvb.core.common.log.AppLog
import com.mytvb.model.user.UserDetailInfoModel
import com.mytvb.network.NetworkManager
import com.mytvb.core.common.cache.FileCacheManager
import com.mytvb.network.security.SessionStorageCipher
import org.koin.mp.KoinPlatform
import java.io.IOException

/**
 * [AccountSwitcher] 的生产装配入口。因为 DI 模块声明文件不在本次改动白名单内，
 * 不走 Koin 注册，改用 object 懒装配；界面层直接持有接口引用：
 *
 * ```
 * private val accountSwitcher: AccountSwitcher = AccountSwitchers.default
 * ```
 *
 * [roster] 单独暴露给 CookieManager / NetworkManager 的凭据保鲜钩子使用。
 */
object AccountSwitchers {

    const val SESSION_PREFS_NAME = "network_session_store"
    const val KEY_ROSTER = "account_roster"

    private const val TAG = "AccountSwitchers"

    val default: AccountSwitcher by lazy {
        AccountSwitcherCore(roster, NetworkSessionOps())
    }

    val roster: AccountRosterStore by lazy {
        AccountRosterStore(
            loadRaw = { prefs()?.getString(KEY_ROSTER, null) },
            saveRaw = { value ->
                val editor = prefs()?.edit()
                if (editor != null) {
                    if (value == null) editor.remove(KEY_ROSTER) else editor.putString(KEY_ROSTER, value)
                    editor.commit()
                }
            },
            encrypt = { value -> SessionStorageCipher.encrypt(value) },
            decrypt = { value -> SessionStorageCipher.decrypt(value) },
            currentMid = { NetworkManager.currentMid() }
        )
    }

    private fun prefs(): SharedPreferences? = runCatching {
        KoinPlatform.getKoin().get<Context>().applicationContext
            .getSharedPreferences(SESSION_PREFS_NAME, Context.MODE_PRIVATE)
    }.onFailure {
        AppLog.w(TAG, "roster prefs unavailable: ${it.message}")
    }.getOrNull()

    /**
     * 生产 [AccountSwitcherCore.SessionOps]：全部转发到 NetworkManager / CookieManager /
     * FileCacheManager / UserRepository。日志只打 mid 与结果，绝不打印凭据值。
     */
    internal class NetworkSessionOps : AccountSwitcherCore.SessionOps {

        override fun currentMid(): Long? = NetworkManager.currentMid()

        override fun currentUserInfo(): UserDetailInfoModel? = NetworkManager.getUserInfo()

        override fun applyUserInfo(info: UserDetailInfoModel) {
            // 静默写入（不广播）：广播统一由 AccountSwitcherCore 在
            // activateAfterLogin → clearUserCaches 之后显式 notifySessionChanged 一次
            NetworkManager.updateUserSessionSilently(info)
        }

        override fun readIdentityCookies(): Map<String, String> =
            NetworkManager.getCookieManager().getIdentityCookieValues()

        override fun writeIdentityCookies(values: Map<String, String>) {
            NetworkManager.getCookieManager().replaceIdentityCookies(values)
        }

        override fun readAppToken(): AppTokenCredentials = AppTokenCredentials(
            accessToken = NetworkManager.getAppAccessToken().takeIf { it.isNotBlank() },
            refreshToken = NetworkManager.getAppRefreshToken()?.takeIf { it.isNotBlank() },
            expiresAt = NetworkManager.getAppTokenExpiresAt()
        )

        override fun writeAppToken(accessToken: String?, refreshToken: String?, expiresAt: Long) {
            NetworkManager.restoreAppToken(accessToken, refreshToken, expiresAt)
        }

        override fun clearWebRefreshToken() {
            NetworkManager.clearWebRefreshToken()
        }

        override suspend fun activateAfterLogin() {
            NetworkManager.activateAfterLogin()
        }

        override fun clearUserCaches() {
            FileCacheManager.clearUserCaches()
        }

        override fun clearUserSession(reason: String) {
            NetworkManager.clearUserSession(clearCookies = true, reason = reason)
        }

        override fun notifySessionChanged() {
            NetworkManager.notifySessionChanged()
        }

        override suspend fun refreshUserInfo(): Result<UserDetailInfoModel> {
            val repository = KoinPlatform.getKoin().get<com.mytvb.repository.UserRepository>()
            val result = repository.refreshCurrentUserInfo()
            val error = result.exceptionOrNull() ?: return result
            // OkHttp 网络层失败统一抛 IOException 及子类（DNS/超时/连接/TLS）——请求未达
            // 服务端，凭据未必失效，标记为临时失败；HttpException（HTTP 非 2xx，服务端有
            // 响应）与业务失败（如 syncUserSession 判未登录）保持原样
            if (error is IOException) {
                AppLog.w(TAG, "refreshUserInfo transient network failure: ${error.message}")
                return Result.failure(TransientVerifyException(error))
            }
            return result
        }
    }
}
