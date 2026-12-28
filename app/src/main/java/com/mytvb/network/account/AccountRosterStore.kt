@file:Suppress("SpellCheckingInspection")

package com.mytvb.network.account

import com.google.gson.Gson
import com.mytvb.core.common.json.GsonHolder
import com.mytvb.core.common.log.AppLog

/**
 * 账号名册存储：整份名册序列化为 JSON，经注入的 encrypt 加密后交给注入的 saveRaw 落盘
 * （生产装配写 `network_session_store` SP 的 `account_roster` 键，密文同 [com.mytvb.network.security.SessionStorageCipher] 格式）。
 *
 * 所有依赖（读/写/加密/解密/当前 mid/时钟）均可注入，保证 JVM 单测可跑。
 * encrypt 返回 null（Keystore 不可用）时：不落盘、保留内存态、打一条不含凭据内容的 warn；
 * 解密得空串按空名册处理。
 *
 * 上限 [MAX_ACCOUNTS]（8）：[upsert] 把该账号置顶并刷新 savedAt，超出上限时淘汰
 * savedAt 最小的非当前账号。
 */
class AccountRosterStore(
    private val loadRaw: () -> String?,
    private val saveRaw: (String?) -> Unit,
    private val encrypt: (String) -> String?,
    private val decrypt: (String) -> String,
    private val currentMid: () -> Long? = { null },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val gson: Gson = GsonHolder.DEFAULT
) {

    companion object {
        private const val TAG = "AccountRoster"
        /** 名册容量上限：超出时淘汰 savedAt 最小的非当前账号 */
        const val MAX_ACCOUNTS = 8
    }

    private val lock = Any()

    /** null = 尚未从磁盘加载 */
    private var cached: List<StoredAccount>? = null

    fun findByMid(mid: Long): StoredAccount? = synchronized(lock) { load().firstOrNull { it.mid == mid } }

    fun currentAccount(): StoredAccount? {
        val mid = currentMid() ?: return null
        return synchronized(lock) { load().firstOrNull { it.mid == mid } }
    }

    /** 当前账号排最前，其余按 savedAt 倒序 */
    fun all(): List<StoredAccount> = synchronized(lock) {
        val cur = currentMid()
        load().sortedWith(
            compareByDescending<StoredAccount> { it.mid == cur }.thenByDescending { it.savedAt }
        )
    }

    /**
     * 置顶写入并刷新 savedAt；超出上限时淘汰 savedAt 最小的非当前账号。
     * 返回写入后的账号快照（savedAt 已刷新）。
     */
    fun upsert(account: StoredAccount): StoredAccount = synchronized(lock) {
        val stamped = account.copy(savedAt = clock())
        val rest = load().filterNot { it.mid == stamped.mid }
        var list = rest + stamped
        val cur = currentMid()
        while (list.size > MAX_ACCOUNTS) {
            val victim = list.filter { it.mid != cur }.minByOrNull { it.savedAt } ?: break
            list = list - victim
            AppLog.w(TAG, "roster full, evict mid=${victim.mid} savedAt=${victim.savedAt}")
        }
        cached = list
        persist()
        stamped
    }

    /** 只移除非当前账号；传当前 mid 时不做任何事 */
    fun removeAccount(mid: Long) = synchronized(lock) {
        if (mid != currentMid()) {
            val before = load()
            val after = before.filterNot { it.mid == mid }
            if (after.size != before.size) {
                cached = after
                persist()
                AppLog.i(TAG, "removed account mid=$mid size=${after.size}")
            }
        }
    }

    /**
     * 凭据保鲜钩子（CookieManager 持久化身份 cookie 后回调）：只更新名册里已存在的
     * 当前 mid 条目的四键值，不新建条目（新建由 snapshotCurrent 负责）。
     * 值一致时不写盘，避免无谓 IO。
     */
    fun onIdentityCookiesPersisted(mid: Long?, cookies: Map<String, String>) {
        if (mid == null || mid <= 0L || cookies.isEmpty()) return
        synchronized(lock) {
            val existing = load().firstOrNull { it.mid == mid } ?: return
            if (existing.cookies == cookies) return
            cached = load().map { if (it.mid == mid) it.copy(cookies = cookies) else it }
            persist()
            AppLog.i(TAG, "refreshed identity cookies of mid=$mid")
        }
    }

    /**
     * 凭据保鲜钩子（app token 写入后回调）：只更新已存在的当前 mid 条目的 token 三项，
     * 不新建条目。
     */
    fun onAppTokenPersisted(mid: Long?, token: AppTokenCredentials) {
        if (mid == null || mid <= 0L) return
        synchronized(lock) {
            val existing = load().firstOrNull { it.mid == mid } ?: return
            val newAccess = token.accessToken?.takeIf { it.isNotBlank() }
            val newRefresh = token.refreshToken?.takeIf { it.isNotBlank() }
            if (existing.appAccessToken == newAccess &&
                existing.appRefreshToken == newRefresh &&
                existing.appTokenExpiresAt == token.expiresAt
            ) return
            cached = load().map {
                if (it.mid == mid) {
                    it.copy(appAccessToken = newAccess, appRefreshToken = newRefresh, appTokenExpiresAt = token.expiresAt)
                } else {
                    it
                }
            }
            persist()
            AppLog.i(TAG, "refreshed app token of mid=$mid")
        }
    }

    /** 未加载则先从磁盘解密加载；解密空串/解析失败按空名册处理 */
    private fun load(): List<StoredAccount> {
        cached?.let { return it }
        val raw = runCatching { loadRaw() }.getOrNull()
        cached = if (raw.isNullOrBlank()) {
            emptyList()
        } else {
            val plain = decrypt(raw)
            if (plain.isBlank()) {
                AppLog.w(TAG, "roster decrypt blank, treat as empty")
                emptyList()
            } else {
                runCatching {
                    gson.fromJson(plain, Array<StoredAccount>::class.java).toList()
                }.onFailure {
                    AppLog.w(TAG, "roster json parse failed, treat as empty")
                }.getOrDefault(emptyList())
            }
        }
        return cached.orEmpty()
    }

    /** encrypt 失败（返回 null）时不落盘，保留内存态 */
    private fun persist() {
        val list = cached.orEmpty()
        if (list.isEmpty()) {
            saveRaw(null)
            return
        }
        val plain = runCatching { gson.toJson(list) }.getOrNull() ?: return
        val cipher = encrypt(plain)
        if (cipher == null) {
            AppLog.w(TAG, "roster encrypt failed, keep memory only (size=${list.size})")
            return
        }
        saveRaw(cipher)
    }
}
