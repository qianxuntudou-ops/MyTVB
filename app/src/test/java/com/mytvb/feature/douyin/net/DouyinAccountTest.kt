package com.mytvb.feature.douyin.net

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * DouyinAccount 登录管理语义的单测（不联网）：selfProfileStub 注入登录态校验桩替换
 * [DouyinClient.selfProfile] 的网络路径。口径（2026-12 用户拍板，红果 HongguoAccount 同款）：
 * 代次只在登出 / 一次登录成功递增；落盘前核对代次，不符即作废不落盘（LOGIN_CANCELLED）；
 * cookie 落盘前经 selfProfile 校验，失败或 sec_uid 空不保存并还原登录前会话
 * （VALIDATE_FAILED）且置失效标记；校验通过才落盘并清失效标记；登出清 cookie 并递增代次。
 */
class DouyinAccountTest {

    private val store = InMemoryDouyinSessionStore()

    /** client 实例自带 store（InMemoryDouyinSessionStore），account 与断言共用同一个。 */
    private fun client(): DouyinClient =
        DouyinClient(OkHttpClient(), store, DouyinAbogus(DouyinClient.USER_AGENT))

    private fun account(client: DouyinClient): DouyinAccount =
        DouyinAccount(client, store, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))

    private fun profile(secUid: String): DouyinProfile =
        DouyinProfile(
            secUid = secUid, nickname = "昵称", signature = "", avatar = "",
            uniqueId = "dy-id", uid = "1",
            followingCount = 0L, followerCount = 0L, awemeCount = 0L, totalFavorited = 0L
        )

    // ---- 校验通过：才落盘且代次递增 ----

    @Test
    fun validCookiePersistedAndGenerationAdvanced() = runBlocking {
        val client = client()
        client.selfProfileStub = { profile("sec-1") }
        val acc = account(client)
        assertEquals(0, acc.currentGeneration())

        val p = acc.applyLoginCookie(COOKIE_OK, acc.currentGeneration())

        assertEquals("sec-1", p.secUid)
        assertEquals(COOKIE_OK, store.get(DouyinClient.KEY_LOGIN_COOKIE))
        assertEquals(1, acc.currentGeneration())
        assertFalse(acc.isSessionExpired())
    }

    /** 前置失效标记（如上层在登录前查到会话失效）：重登成功即清（红果 saveAccount 同款）。 */
    @Test
    fun reloginClearsExpiredMark() = runBlocking {
        store.put(DouyinClient.KEY_LOGIN_COOKIE, COOKIE_OLD)
        store.put(DouyinAccount.KEY_SESSION_EXPIRED, "1")
        val client = client()
        client.selfProfileStub = { profile("sec-1") }
        val acc = account(client)
        assertTrue(acc.isSessionExpired())

        acc.applyLoginCookie(COOKIE_OK, acc.currentGeneration())

        assertFalse(acc.isSessionExpired())
    }

    // ---- 代次不符：不落盘 ----

    @Test
    fun staleAttemptRejectedWithoutPersisting() = runBlocking {
        val client = client()
        client.selfProfileStub = { profile("sec-1") }
        val acc = account(client)
        acc.logout() // 期间发生过登出：代次 0 → 1
        assertEquals(1, acc.currentGeneration())

        try {
            acc.applyLoginCookie(COOKIE_OK, 0)
            fail("代次不符应抛 DouyinLoginStaleException")
        } catch (e: DouyinLoginStaleException) {
            assertEquals("LOGIN_CANCELLED", e.code)
            assertEquals(0, e.attempt)
            assertEquals(1, e.current)
        }
        // 不落盘：登录 cookie 保持登出后的空串，代次不因失败递增
        assertEquals("", store.get(DouyinClient.KEY_LOGIN_COOKIE))
        assertEquals(1, acc.currentGeneration())
    }

    // ---- 校验失败：不落盘、还原会话、置失效标记 ----

    @Test
    fun invalidCookieRejectedAndSessionRestored() = runBlocking {
        store.put(DouyinClient.KEY_LOGIN_COOKIE, COOKIE_OLD)
        val client = client()
        client.selfProfileStub = { throw DouyinLoginRequiredException("/aweme/v1/web/user/profile/self/") }
        val acc = account(client)

        try {
            acc.applyLoginCookie(COOKIE_BAD, acc.currentGeneration())
            fail("校验失败应抛 DouyinLoginValidationException")
        } catch (e: DouyinLoginValidationException) {
            assertEquals("VALIDATE_FAILED", e.code)
        }
        // 还原登录前会话内容；失效标记上层可见（旧登录在位 → 已过期态）
        assertEquals(COOKIE_OLD, store.get(DouyinClient.KEY_LOGIN_COOKIE))
        assertTrue(acc.isSessionExpired())
    }

    /** client 生产口径的 sec_uid 空判定在 Account 侧同样兜住：不落盘、还原、置失效。 */
    @Test
    fun emptySecUidRejectedAndSessionRestored() = runBlocking {
        store.put(DouyinClient.KEY_LOGIN_COOKIE, COOKIE_OLD)
        val client = client()
        client.selfProfileStub = { profile("") }
        val acc = account(client)

        try {
            acc.applyLoginCookie(COOKIE_BAD, acc.currentGeneration())
            fail("sec_uid 为空应抛 DouyinLoginValidationException")
        } catch (e: DouyinLoginValidationException) {
            assertEquals("VALIDATE_FAILED", e.code)
        }
        assertEquals(COOKIE_OLD, store.get(DouyinClient.KEY_LOGIN_COOKIE))
        assertTrue(acc.isSessionExpired())
    }

    // ---- 登出：清登录 cookie 并递增代次 ----

    @Test
    fun logoutClearsCookieAndAdvancesGeneration() = runBlocking {
        val client = client()
        client.selfProfileStub = { profile("sec-1") }
        val acc = account(client)
        acc.applyLoginCookie(COOKIE_OK, acc.currentGeneration())
        assertEquals(1, acc.currentGeneration())

        acc.logout()

        assertFalse(acc.isLoggedIn())
        assertEquals("", store.get(DouyinClient.KEY_LOGIN_COOKIE))
        assertEquals(2, acc.currentGeneration())
        assertFalse(acc.isSessionExpired())
    }

    /** markSessionExpired 后上层可见；登出后回到未登录而非已过期（红果 logout 同款）。 */
    @Test
    fun markSessionExpiredVisibleToCaller() = runBlocking {
        store.put(DouyinClient.KEY_LOGIN_COOKIE, COOKIE_OLD)
        val client = client()
        val acc = account(client)
        assertTrue(acc.isLoggedIn())
        assertFalse(acc.isSessionExpired())

        acc.markSessionExpired()

        assertTrue(acc.isSessionExpired())
        acc.logout()
        assertFalse(acc.isSessionExpired())
    }

    private companion object {
        /** 整串登录 cookie 形态样例（含 sessionid 与 ttwid，对照 DouyinClient 口径）。 */
        const val COOKIE_OK = "ttwid=t1; sessionid=s1"
        const val COOKIE_BAD = "ttwid=t1; sessionid=bad"
        const val COOKIE_OLD = "ttwid=t0; sessionid=old"
    }
}
