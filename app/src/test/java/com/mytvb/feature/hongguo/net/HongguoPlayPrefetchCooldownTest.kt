package com.mytvb.feature.hongguo.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 预取防续期（2026-12-23）：playUrlBatch 在熔断冷却期内必须整批零请求直接返回空 Map——
 * 冷却期发真请求只会给服务端限流续期（越等越久；11-23/12-03 封禁成因同款）。进程内状态
 * 驱动，不打网络。
 */
class HongguoPlayPrefetchCooldownTest {

    private fun identity() = HongguoDeviceRegister.Identity(
        deviceId = "7301234567890123",
        installId = "7301234567890124",
        cdid = "cdid-0000-1111-2222",
        openUdid = "openUdidHex",
        cookies = emptyMap(),
        klinkEgdi = "KLINK_EGDI_VALUE",
        deviceToken = "TOKEN_VALUE",
        clientUdid = "client-uuid",
    )

    @Test
    fun playUrlBatchSkipsAllRequestsDuringCooldown() {
        val play = HongguoPlay()
        HongguoPlay.resetCooldownForTest()
        try {
            // 制造冷却态（3 分钟起）：与前台空 body 熔断同一状态源
            HongguoPlay.noteEmptyBody()
            assertTrue(HongguoPlay.cooldownRemainingMs() > 0)
            val beforeIdle = HongguoHttp.ok.connectionPool.idleConnectionCount()
            val beforeStreak = HongguoPlay.identityBlackCount()
            val t0 = System.currentTimeMillis()
            val out = play.playUrlBatch(listOf("1", "2", "3"), identity())
            val elapsed = System.currentTimeMillis() - t0
            // 整批放弃：返回空 Map
            assertTrue(out.isEmpty())
            // 零请求断言：冷却短路是纯内存判断（<10ms）。若短路缺失会真发网络请求
            // （TncDns 解析 + 连接/超时至少秒级），耗时与连接池都会露馅
            assertTrue("耗时 ${elapsed}ms，疑似发了网络请求", elapsed < 3_000)
            assertEquals("连接池出现新空闲连接", beforeIdle, HongguoHttp.ok.connectionPool.idleConnectionCount())
            // 短路路径不碰任何熔断/拉黑状态
            assertEquals(beforeStreak, HongguoPlay.identityBlackCount())
        } finally {
            HongguoPlay.resetCooldownForTest()
        }
    }

    @Test
    fun playUrlBatchStillRequiresNonEmptyVids() {
        // 冷却短路在参数校验之后：非法入参照旧抛 IllegalArgument
        HongguoPlay.resetCooldownForTest()
        try {
            HongguoPlay.noteEmptyBody()
            try {
                HongguoPlay().playUrlBatch(emptyList(), identity())
                throw AssertionError("空 vids 应抛 IllegalArgumentException")
            } catch (expected: IllegalArgumentException) {
                // 预期
            }
        } finally {
            HongguoPlay.resetCooldownForTest()
        }
    }
}
