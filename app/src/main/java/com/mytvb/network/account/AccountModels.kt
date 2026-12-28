@file:Suppress("SpellCheckingInspection")

package com.mytvb.network.account

/**
 * 多账号名册中的单个账号快照。凭据字段（cookies / app token）与当前登录会话同源，
 * 由 [AccountSwitcher.snapshotCurrent] 或凭据保鲜钩子写入，落盘前整份名册统一加密。
 */
data class StoredAccount(
    val mid: Long,
    val uname: String,
    val face: String,
    val vipStatus: Int,
    val vipType: Int,
    val level: Int,
    /** 身份 cookie 四键（SESSDATA / bili_jct / DedeUserID / DedeUserID__ckMd5）的值 */
    val cookies: Map<String, String>,
    val appAccessToken: String?,
    val appRefreshToken: String?,
    val appTokenExpiresAt: Long,
    /** 最近一次成为当前账号或刷新快照的时间，用于上限淘汰与排序 */
    val savedAt: Long,
)

sealed interface AccountSwitchResult {
    data class Success(val account: StoredAccount) : AccountSwitchResult
    data object AlreadyCurrent : AccountSwitchResult
    data object NotFound : AccountSwitchResult
    /**
     * @param transient true = 网络/IO 类临时失败（断网、超时、DNS），凭据未必失效，
     * 目标账号已保留在名册，稍后可直接重试；false = 凭据失效类失败，目标已被移出名册
     */
    data class Failed(
        val reason: String,
        val rolledBack: Boolean,
        val transient: Boolean = false
    ) : AccountSwitchResult
}

/**
 * 网络校验因 IO 类临时失败（OkHttp 网络层统一抛 [java.io.IOException] 及子类：
 * DNS 失败 [java.net.UnknownHostException]、连接/读超时 [java.net.SocketTimeoutException]、
 * 连接被拒 [java.net.ConnectException]、TLS 失败 [javax.net.ssl.SSLException]、
 * 会话代际切换作废请求的 [java.net.ProtocolException] 系）时由生产 SessionOps 包装标记；
 * HTTP 非 2xx 的 retrofit2.HttpException 属服务端有响应，不算临时失败。
 */
class TransientVerifyException(cause: Throwable) :
    Exception("transient verify failure: ${cause.message}", cause)

interface AccountSwitcher {
    suspend fun switchTo(mid: Long): AccountSwitchResult
    suspend fun snapshotCurrent()
    /** 当前账号排最前，其余按 savedAt 倒序 */
    fun accounts(): List<StoredAccount>
    fun currentAccount(): StoredAccount?
    /** 只移除非当前账号；传当前 mid 时不做任何事 */
    fun removeAccount(mid: Long)
    /** 现有退出登录的全部清理 + 把当前账号移出名册 */
    suspend fun signOutCurrent(reason: String)
}

/** app 端 token 三项的快照（access / refresh / 绝对过期时间戳 ms） */
data class AppTokenCredentials(
    val accessToken: String?,
    val refreshToken: String?,
    val expiresAt: Long,
)
