@file:Suppress("SpellCheckingInspection")

package com.mytvb.network.account

import com.mytvb.model.user.UserDetailInfoModel
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AccountSwitcherCoreTest {

    /** 替身会话：记录凭据读写、清理与广播调用，网络校验行为可编程 */
    private class FakeSessionOps(
        var mid: Long? = null
    ) : AccountSwitcherCore.SessionOps {
        var userInfo: UserDetailInfoModel? = null
        var identityCookies: Map<String, String> = emptyMap()
        var appToken = AppTokenCredentials(null, null, 0L)

        /** 非 null 时覆盖默认校验行为；默认返回当前 mid 的资料（模拟真实 nav 探测） */
        var verifyOverride: Result<UserDetailInfoModel>? = null

        var clearUserSessionReasons = mutableListOf<String>()
        var clearUserCachesCount = 0
        var notifyCount = 0
        var activateCount = 0
        var clearWebRefreshTokenCount = 0
        var applyUserInfoCount = 0

        override fun currentMid(): Long = mid ?: -1L
        override fun currentUserInfo(): UserDetailInfoModel? = userInfo
        override fun applyUserInfo(info: UserDetailInfoModel) {
            applyUserInfoCount++
            userInfo = info
        }

        override fun readIdentityCookies(): Map<String, String> = identityCookies
        override fun writeIdentityCookies(values: Map<String, String>) {
            identityCookies = values
            // 与 CookieManager 行为一致：DedeUserID cookie 决定 currentMid
            mid = values["DedeUserID"]?.toLongOrNull()
        }

        override fun readAppToken(): AppTokenCredentials = appToken
        override fun writeAppToken(accessToken: String?, refreshToken: String?, expiresAt: Long) {
            appToken = AppTokenCredentials(accessToken, refreshToken, expiresAt)
        }

        override fun clearWebRefreshToken() {
            clearWebRefreshTokenCount++
        }

        override suspend fun activateAfterLogin() {
            activateCount++
        }

        override fun clearUserCaches() {
            clearUserCachesCount++
        }

        override fun clearUserSession(reason: String) {
            clearUserSessionReasons.add(reason)
            // 与 NetworkManager.clearUserSession 一致：清身份 cookie 与 app token，
            // 且清理后自带一次广播（生产实现）
            identityCookies = emptyMap()
            mid = null
            userInfo = null
            appToken = AppTokenCredentials(null, null, 0L)
            notifyCount++
        }

        override fun notifySessionChanged() {
            notifyCount++
        }

        override suspend fun refreshUserInfo(): Result<UserDetailInfoModel> {
            return verifyOverride ?: Result.success(
                UserDetailInfoModel(isLogin = true, mid = mid ?: -1L, uname = "verified")
            )
        }
    }

    private var tick = 0L
    private fun nextSavedAt(): Long = ++tick

    private fun account(mid: Long, name: String = "user$mid") = StoredAccount(
        mid = mid,
        uname = name,
        face = "https://cdn.example.com/$mid.jpg",
        vipStatus = 1,
        vipType = 2,
        level = 4,
        cookies = mapOf(
            "SESSDATA" to "sess-$mid",
            "bili_jct" to "jct-$mid",
            "DedeUserID" to mid.toString(),
            "DedeUserID__ckMd5" to "md5-$mid"
        ),
        appAccessToken = "access-$mid",
        appRefreshToken = "refresh-$mid",
        appTokenExpiresAt = 42L,
        savedAt = nextSavedAt()
    )

    /** 已登录账号 mid 的完整现场（cookie + token + userinfo） */
    private fun loginAs(ops: FakeSessionOps, acc: StoredAccount) {
        ops.writeIdentityCookies(acc.cookies)
        ops.writeAppToken(acc.appAccessToken, acc.appRefreshToken, acc.appTokenExpiresAt)
        ops.userInfo = UserDetailInfoModel(
            isLogin = true, mid = acc.mid, uname = acc.uname, face = acc.face,
            vipStatus = acc.vipStatus, vipType = acc.vipType
        )
    }

    @Test
    fun switchTo_success_writesTargetCredentials_andSnapshots() = runTest {
        val ops = FakeSessionOps()
        loginAs(ops, account(111L))
        val roster = AccountRosterStore(
            loadRaw = { null }, saveRaw = {},
            encrypt = { "ENC[$it]" }, decrypt = { "" },
            currentMid = { ops.mid }, clock = { nextSavedAt() }
        )
        roster.upsert(account(222L))
        val switcher = AccountSwitcherCore(roster, ops)

        val result = switcher.switchTo(222L)

        assertTrue(result is AccountSwitchResult.Success)
        assertEquals(222L, (result as AccountSwitchResult.Success).account.mid)
        assertEquals(222L, ops.mid)
        assertEquals("sess-222", ops.identityCookies["SESSDATA"])
        assertEquals("access-222", ops.appToken.accessToken)
        assertEquals(42L, ops.appToken.expiresAt)
        // 本地 userInfo 先被置为目标账号构造值，网络校验后又被真实资料覆盖
        assertEquals(222L, ops.userInfo?.mid)
        // 网络校验后目标与原账号都在名册
        assertNotNull(roster.findByMid(111L))
        assertNotNull(roster.findByMid(222L))
        assertTrue(ops.clearUserCachesCount >= 1)
        // 写入目标资料静默，广播只来自显式 notifySessionChanged 这一次
        assertEquals(1, ops.notifyCount)
    }

    @Test
    fun switchTo_sameMid_returnsAlreadyCurrent_andDoesNothing() = runTest {
        val ops = FakeSessionOps()
        loginAs(ops, account(111L))
        val roster = AccountRosterStore(
            loadRaw = { null }, saveRaw = {},
            encrypt = { "ENC[$it]" }, decrypt = { "" },
            currentMid = { ops.mid }, clock = { nextSavedAt() }
        )
        roster.upsert(account(111L))
        val switcher = AccountSwitcherCore(roster, ops)

        val result = switcher.switchTo(111L)

        assertTrue(result is AccountSwitchResult.AlreadyCurrent)
        assertEquals(0, ops.applyUserInfoCount)
        assertEquals(0, ops.notifyCount)
        assertEquals(0, ops.clearUserCachesCount)
    }

    @Test
    fun switchTo_unknownMid_returnsNotFound() = runTest {
        val ops = FakeSessionOps()
        loginAs(ops, account(111L))
        val roster = AccountRosterStore(
            loadRaw = { null }, saveRaw = {},
            encrypt = { "ENC[$it]" }, decrypt = { "" },
            currentMid = { ops.mid }, clock = { nextSavedAt() }
        )
        val switcher = AccountSwitcherCore(roster, ops)

        assertTrue(switcher.switchTo(999L) is AccountSwitchResult.NotFound)

        // 名册里有条目但缺 SESSDATA 同样 NotFound
        roster.upsert(
            account(555L).copy(cookies = mapOf("bili_jct" to "jct-555", "DedeUserID" to "555"))
        )
        assertTrue(switcher.switchTo(555L) is AccountSwitchResult.NotFound)
        assertEquals(111L, ops.mid)
    }

    @Test
    fun switchTo_verifyFailed_withBackup_rollsBackAndRemovesTarget() = runTest {
        val ops = FakeSessionOps()
        val accA = account(111L)
        loginAs(ops, accA)
        val roster = AccountRosterStore(
            loadRaw = { null }, saveRaw = {},
            encrypt = { "ENC[$it]" }, decrypt = { "" },
            currentMid = { ops.mid }, clock = { nextSavedAt() }
        )
        roster.upsert(account(222L))
        val switcher = AccountSwitcherCore(roster, ops)
        // 网络校验失败（-101 风控/网络异常模拟）
        ops.verifyOverride = Result.failure(IllegalStateException("verify down"))

        val result = switcher.switchTo(222L)

        assertTrue(result is AccountSwitchResult.Failed)
        result as AccountSwitchResult.Failed
        assertTrue(result.rolledBack)
        assertEquals("verify down", result.reason)
        // 凭据已回滚到原账号
        assertEquals(111L, ops.mid)
        assertEquals("sess-111", ops.identityCookies["SESSDATA"])
        assertEquals("access-111", ops.appToken.accessToken)
        // 目标账号已从名册移除，原账号保留
        assertNull(roster.findByMid(222L))
        assertNotNull(roster.findByMid(111L))
        assertTrue(ops.clearUserCachesCount >= 2)
        // 两次广播均来自显式 notifySessionChanged（主流程 1 + 回滚 1）；写入资料静默
        assertEquals(2, ops.notifyCount)
    }

    @Test
    fun switchTo_verifyFailed_withoutBackup_clearsSessionAndRemovesTarget() = runTest {
        val ops = FakeSessionOps(mid = null) // 原本未登录
        val roster = AccountRosterStore(
            loadRaw = { null }, saveRaw = {},
            encrypt = { "ENC[$it]" }, decrypt = { "" },
            currentMid = { ops.mid }, clock = { nextSavedAt() }
        )
        roster.upsert(account(222L))
        val switcher = AccountSwitcherCore(roster, ops)
        ops.verifyOverride = Result.failure(IllegalStateException("verify down"))

        val result = switcher.switchTo(222L)

        assertTrue(result is AccountSwitchResult.Failed)
        assertFalse((result as AccountSwitchResult.Failed).rolledBack)
        // 无 backup：走 clearUserSession 全清。广播共两次：主流程显式 notify 1 次
        // （切到 target 的流程通知）+ clearUserSession 清会话自带 1 次；写入资料静默
        assertEquals(1, ops.clearUserSessionReasons.size)
        assertEquals(2, ops.notifyCount)
        assertNull(ops.mid)
        assertNull(ops.userInfo)
        assertTrue(ops.identityCookies.isEmpty())
        assertNull(roster.findByMid(222L))
    }

    @Test
    fun switchTo_transientFailure_withBackup_rollsBackAndKeepsTarget() = runTest {
        val ops = FakeSessionOps()
        loginAs(ops, account(111L))
        val roster = AccountRosterStore(
            loadRaw = { null }, saveRaw = {},
            encrypt = { "ENC[$it]" }, decrypt = { "" },
            currentMid = { ops.mid }, clock = { nextSavedAt() }
        )
        roster.upsert(account(222L))
        val switcher = AccountSwitcherCore(roster, ops)
        // 断网类临时失败：目标凭据未必失效，不应移出名册
        ops.verifyOverride = Result.failure(TransientVerifyException(IOException("net down")))

        val result = switcher.switchTo(222L)

        assertTrue(result is AccountSwitchResult.Failed)
        result as AccountSwitchResult.Failed
        assertTrue(result.rolledBack)
        assertTrue(result.transient)
        // 凭据已回滚到原账号
        assertEquals(111L, ops.mid)
        assertEquals("sess-111", ops.identityCookies["SESSDATA"])
        // 目标账号仍在名册，原账号也在
        assertNotNull(roster.findByMid(222L))
        assertNotNull(roster.findByMid(111L))
        // 两次广播均来自显式 notifySessionChanged（主流程 1 + 回滚 1）
        assertEquals(2, ops.notifyCount)
    }

    @Test
    fun switchTo_transientFailure_withoutBackup_clearsSessionAndKeepsTarget() = runTest {
        val ops = FakeSessionOps(mid = null) // 原本未登录
        val roster = AccountRosterStore(
            loadRaw = { null }, saveRaw = {},
            encrypt = { "ENC[$it]" }, decrypt = { "" },
            currentMid = { ops.mid }, clock = { nextSavedAt() }
        )
        roster.upsert(account(222L))
        val switcher = AccountSwitcherCore(roster, ops)
        ops.verifyOverride = Result.failure(TransientVerifyException(IOException("net down")))

        val result = switcher.switchTo(222L)

        assertTrue(result is AccountSwitchResult.Failed)
        result as AccountSwitchResult.Failed
        assertFalse(result.rolledBack)
        assertTrue(result.transient)
        // 无 backup：会话已清回未登录
        assertEquals(1, ops.clearUserSessionReasons.size)
        assertNull(ops.mid)
        assertNull(ops.userInfo)
        // 目标账号保留在名册，凭据依然有效，稍后可重试
        assertNotNull(roster.findByMid(222L))
    }

    @Test
    fun snapshotCurrent_persistsLoggedInAccount_only() = runTest {
        val ops = FakeSessionOps()
        val roster = AccountRosterStore(
            loadRaw = { null }, saveRaw = {},
            encrypt = { "ENC[$it]" }, decrypt = { "" },
            currentMid = { ops.mid }, clock = { nextSavedAt() }
        )
        val switcher = AccountSwitcherCore(roster, ops)
        val acc = account(111L)
        loginAs(ops, acc)

        switcher.snapshotCurrent()

        val stored = roster.currentAccount()
        assertEquals(111L, stored?.mid)
        assertEquals(acc.uname, stored?.uname)
        assertEquals(acc.cookies, stored?.cookies)
        assertEquals(acc.appAccessToken, stored?.appAccessToken)

        // 缺 SESSDATA 的登录现场：不入册
        val noSessdataOps = FakeSessionOps()
        noSessdataOps.writeIdentityCookies(
            mapOf("bili_jct" to "jct-x", "DedeUserID" to "222", "DedeUserID__ckMd5" to "md5-x")
        )
        noSessdataOps.userInfo = UserDetailInfoModel(isLogin = true, mid = 222L)
        switcher.snapshotCurrent()
        assertNull(roster.findByMid(222L))

        // 未登录：不入册
        val loggedOutOps = FakeSessionOps(mid = null)
        val loggedOutRoster = AccountRosterStore(
            loadRaw = { null }, saveRaw = {},
            encrypt = { "ENC[$it]" }, decrypt = { "" },
            currentMid = { loggedOutOps.mid }, clock = { nextSavedAt() }
        )
        AccountSwitcherCore(loggedOutRoster, loggedOutOps).snapshotCurrent()
        assertTrue(loggedOutRoster.all().isEmpty())
    }

    @Test
    fun removeAccount_currentMidIsNoOp() = runTest {
        val ops = FakeSessionOps()
        loginAs(ops, account(111L))
        val roster = AccountRosterStore(
            loadRaw = { null }, saveRaw = {},
            encrypt = { "ENC[$it]" }, decrypt = { "" },
            currentMid = { ops.mid }, clock = { nextSavedAt() }
        )
        roster.upsert(account(111L))
        val switcher = AccountSwitcherCore(roster, ops)

        switcher.removeAccount(111L)
        assertNotNull(switcher.currentAccount())
    }

    @Test
    fun signOutCurrent_clearsSessionCachesAndRosterEntry() = runTest {
        val ops = FakeSessionOps()
        loginAs(ops, account(111L))
        val roster = AccountRosterStore(
            loadRaw = { null }, saveRaw = {},
            encrypt = { "ENC[$it]" }, decrypt = { "" },
            currentMid = { ops.mid }, clock = { nextSavedAt() }
        )
        val switcher = AccountSwitcherCore(roster, ops)
        switcher.snapshotCurrent()
        assertNotNull(switcher.currentAccount())

        switcher.signOutCurrent("test.signOut")

        assertEquals(listOf("test.signOut"), ops.clearUserSessionReasons)
        assertEquals(1, ops.clearUserCachesCount)
        assertNull(ops.mid)
        assertTrue(switcher.accounts().isEmpty())
    }

    @Test
    fun accounts_currentFirst_thenSavedAtDesc() = runTest {
        val ops = FakeSessionOps()
        loginAs(ops, account(300L))
        val roster = AccountRosterStore(
            loadRaw = { null }, saveRaw = {},
            encrypt = { "ENC[$it]" }, decrypt = { "" },
            currentMid = { ops.mid }, clock = { nextSavedAt() }
        )
        val switcher = AccountSwitcherCore(roster, ops)
        switcher.snapshotCurrent() // 300 置顶
        roster.upsert(account(100L))
        roster.upsert(account(200L))

        val mids = switcher.accounts().map { it.mid }
        assertEquals(300L, mids.first())
        // 其余按 savedAt 倒序（200 后写入）
        assertEquals(listOf(300L, 200L, 100L), mids)
    }
}
