package com.mytvb.feature.hongguo.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 红果身份拉黑换号策略（HongguoIdentitySwapPolicy）验证：触发阈值（连续 2 次空 body）、
 * 24h 防打环窗口裁剪、3 次上限、持久化序列化容错，以及 HongguoPlay 侧出口 code 映射与
 * 计数联动（noteIdentityBlack → 触发 → noteSuccess 重置）。全部纯函数/进程内状态，不打网络。
 */
class HongguoIdentitySwapPolicyTest {

    // ---- shouldTriggerSwap：连续 2 次才触发（1 次 = 瞬时抖动只熔断） ----

    @Test
    fun zeroAndOneDoNotTrigger() {
        assertFalse(HongguoIdentitySwapPolicy.shouldTriggerSwap(0))
        assertFalse(HongguoIdentitySwapPolicy.shouldTriggerSwap(1))
    }

    @Test
    fun twoAndMoreTrigger() {
        assertTrue(HongguoIdentitySwapPolicy.shouldTriggerSwap(2))
        assertTrue(HongguoIdentitySwapPolicy.shouldTriggerSwap(3))
        assertTrue(HongguoIdentitySwapPolicy.shouldTriggerSwap(99))
    }

    // ---- prune：24h 窗口裁剪 ----

    @Test
    fun pruneKeepsRecentDropsOld() {
        val now = 1_000_000_000_000L
        val stamps = listOf(now - 1, now - HongguoIdentitySwapPolicy.WINDOW_MS, now - 5_000)
        assertEquals(listOf(now - 1, now - 5_000), HongguoIdentitySwapPolicy.prune(stamps, now))
    }

    @Test
    fun pruneBoundaryExactlyWindowIsDropped() {
        val now = 1_000_000_000_000L
        // 恰好 24h 整：视为窗口外（换号窗口按「严格小于」判定）
        val stamps = listOf(now - HongguoIdentitySwapPolicy.WINDOW_MS)
        assertTrue(HongguoIdentitySwapPolicy.prune(stamps, now).isEmpty())
        // 差 1ms 进窗口：保留
        val inside = listOf(now - HongguoIdentitySwapPolicy.WINDOW_MS + 1)
        assertEquals(inside, HongguoIdentitySwapPolicy.prune(inside, now))
    }

    @Test
    fun pruneDropsInvalidEntries() {
        val now = 1_000_000_000_000L
        val stamps = listOf(0L, -5L, now - 1_000)
        assertEquals(listOf(now - 1_000), HongguoIdentitySwapPolicy.prune(stamps, now))
    }

    // ---- canSwap / swapCount：24h 内至多 3 次，超限回普通熔断 ----

    @Test
    fun canSwapUpToLimit() {
        val now = 2_000_000_000_000L
        assertTrue(HongguoIdentitySwapPolicy.canSwap(emptyList(), now))
        assertTrue(HongguoIdentitySwapPolicy.canSwap(listOf(now - 1), now))
        assertTrue(HongguoIdentitySwapPolicy.canSwap(listOf(now - 1, now - 2), now))
        assertFalse(HongguoIdentitySwapPolicy.canSwap(listOf(now - 1, now - 2, now - 3), now))
    }

    @Test
    fun oldSwapsOutsideWindowDoNotCount() {
        val now = 2_000_000_000_000L
        val day = HongguoIdentitySwapPolicy.WINDOW_MS
        // 3 次都在窗口外 → 还能换
        assertTrue(HongguoIdentitySwapPolicy.canSwap(listOf(now - day, now - day - 1, now - day - 2), now))
        // 2 次窗外 + 2 次窗内 → 计 2/3，还能换一次
        val mixed = listOf(now - day, now - day - 1, now - 100, now - 200)
        assertTrue(HongguoIdentitySwapPolicy.canSwap(mixed, now))
        assertEquals(2, HongguoIdentitySwapPolicy.swapCount(mixed, now))
    }

    // ---- 序列化：持久化（HongguoSession.identitySwapStamps） ----

    @Test
    fun jsonRoundTrip() {
        val stamps = listOf(1_700_000_000_000L, 1_700_000_100_000L, 1_700_000_200_000L)
        assertEquals(stamps, HongguoIdentitySwapPolicy.fromJson(HongguoIdentitySwapPolicy.toJson(stamps)))
    }

    @Test
    fun fromJsonToleratesGarbage() {
        assertEquals(emptyList<Long>(), HongguoIdentitySwapPolicy.fromJson(null))
        assertEquals(emptyList<Long>(), HongguoIdentitySwapPolicy.fromJson(""))
        assertEquals(emptyList<Long>(), HongguoIdentitySwapPolicy.fromJson("   "))
        assertEquals(emptyList<Long>(), HongguoIdentitySwapPolicy.fromJson("not json"))
        assertEquals(emptyList<Long>(), HongguoIdentitySwapPolicy.fromJson("""{"a":1}"""))
        assertEquals(emptyList<Long>(), HongguoIdentitySwapPolicy.fromJson("[]"))
    }

    @Test
    fun fromJsonRecoversValidSubset() {
        // 混入 0/负值项被丢弃，正值保留
        assertEquals(
            listOf(5L, 7L),
            HongguoIdentitySwapPolicy.fromJson("""[0,-3,5,"x",7]""")
        )
    }

    // ---- HongguoPlay 出口 code 映射与计数联动（进程内状态，无网络） ----

    @Test
    fun emptyBodyExitCodeByStreak() {
        assertEquals(HongguoPlay.EMPTY_BODY, HongguoPlay.emptyBodyExitCode(0))
        assertEquals(HongguoPlay.EMPTY_BODY, HongguoPlay.emptyBodyExitCode(1))
        assertEquals(HongguoPlay.IDENTITY_BLOCKED, HongguoPlay.emptyBodyExitCode(2))
        assertEquals(HongguoPlay.IDENTITY_BLOCKED, HongguoPlay.emptyBodyExitCode(5))
    }

    @Test
    fun blacklistStreakAccumulatesAndSuccessResets() {
        HongguoPlay.resetCooldownForTest()
        assertEquals(1, HongguoPlay.noteIdentityBlack())
        assertEquals(2, HongguoPlay.noteIdentityBlack())
        assertEquals(2, HongguoPlay.identityBlackCount())
        // 达到阈值 → IDENTITY_BLOCKED 出口
        assertEquals(HongguoPlay.IDENTITY_BLOCKED, HongguoPlay.emptyBodyExitCode(HongguoPlay.identityBlackCount()))
        // 换号自愈链重置后：计数清零、不再触发
        HongguoPlay.noteSuccess()
        assertEquals(0, HongguoPlay.identityBlackCount())
        assertEquals(HongguoPlay.EMPTY_BODY, HongguoPlay.emptyBodyExitCode(HongguoPlay.identityBlackCount()))
    }

    @Test
    fun backoffCooldownNoteDoesNotTouchBlacklistStreak() {
        HongguoPlay.resetCooldownForTest()
        HongguoPlay.noteIdentityBlack()
        // 熔断退避计数（限流业务码也走这条）不影响拉黑计数——写死规格：仅真·空 body 计入
        HongguoPlay.noteEmptyBody()
        assertEquals(1, HongguoPlay.identityBlackCount())
        HongguoPlay.noteSuccess()
        assertEquals(0, HongguoPlay.identityBlackCount())
    }
}
