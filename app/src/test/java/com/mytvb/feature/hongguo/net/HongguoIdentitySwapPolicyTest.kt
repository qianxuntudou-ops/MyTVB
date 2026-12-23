package com.mytvb.feature.hongguo.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 红果身份拉黑换号策略（HongguoIdentitySwapPolicy）验证：触发阈值（2026-12-23 自由化：
 * 1 次空 body 即触发——200 空 body 是设备级拉黑，退避等待不解封）、24h 防风暴窗口裁剪、
 * 30 次上限与用尽回退、旧版本 stamps（≤3 个）升级兼容、持久化序列化容错，以及
 * HongguoPlay 侧出口 code 映射与计数联动（noteIdentityBlack → 触发 → noteSuccess 重置）。
 * 全部纯函数/进程内状态，不打网络。
 */
class HongguoIdentitySwapPolicyTest {

    // ---- shouldTriggerSwap：1 次空 body 即触发（设备级拉黑，等退避不解封） ----

    @Test
    fun zeroDoesNotTrigger() {
        assertFalse(HongguoIdentitySwapPolicy.shouldTriggerSwap(0))
    }

    @Test
    fun oneAndMoreTrigger() {
        assertTrue(HongguoIdentitySwapPolicy.shouldTriggerSwap(1))
        assertTrue(HongguoIdentitySwapPolicy.shouldTriggerSwap(2))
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

    // ---- canSwap / swapCount：24h 内至多 30 次（防注册风暴护栏），用尽回普通熔断 ----

    @Test
    fun canSwapUpToLimit() {
        val now = 2_000_000_000_000L
        assertEquals(30, HongguoIdentitySwapPolicy.MAX_SWAPS_PER_WINDOW)
        // 窗口内 29 次 → 还能换第 30 次；满 30 次 → 用尽，上层回普通熔断退避
        val nearLimit = (1..29).map { now - it.toLong() }
        assertTrue(HongguoIdentitySwapPolicy.canSwap(nearLimit, now))
        assertEquals(29, HongguoIdentitySwapPolicy.swapCount(nearLimit, now))
        val atLimit = (1..30).map { now - it.toLong() }
        assertFalse(HongguoIdentitySwapPolicy.canSwap(atLimit, now))
        assertEquals(30, HongguoIdentitySwapPolicy.swapCount(atLimit, now))
    }

    @Test
    fun exhaustedSwapsFallBackToCooldownBackoff() {
        val now = 2_000_000_000_000L
        // 30 次用尽后：canSwap=false（上层据此抛 COOLDOWN 形态回普通退避，不再换号）
        val stamps = (1..HongguoIdentitySwapPolicy.MAX_SWAPS_PER_WINDOW).map { now - it.toLong() }
        assertFalse(HongguoIdentitySwapPolicy.canSwap(stamps, now))
        // 老化一条出窗口（25h 前）→ 立即恢复可换：上限是滑动窗口不是终身额度
        val aged = listOf(now - HongguoIdentitySwapPolicy.WINDOW_MS - 3_600_000L) + stamps.dropLast(1)
        assertTrue(HongguoIdentitySwapPolicy.canSwap(aged, now))
        assertEquals(29, HongguoIdentitySwapPolicy.swapCount(aged, now))
    }

    @Test
    fun oldSwapsOutsideWindowDoNotCount() {
        val now = 2_000_000_000_000L
        val day = HongguoIdentitySwapPolicy.WINDOW_MS
        // 窗口外的不计
        assertTrue(HongguoIdentitySwapPolicy.canSwap(listOf(now - day, now - day - 1, now - day - 2), now))
        // 混合：只计窗口内的
        val mixed = listOf(now - day, now - day - 1, now - 100, now - 200)
        assertTrue(HongguoIdentitySwapPolicy.canSwap(mixed, now))
        assertEquals(2, HongguoIdentitySwapPolicy.swapCount(mixed, now))
    }

    // ---- 旧版本兼容：旧版存 ≤3 个 stamp（旧上限 3 时代落盘），升级后必须还能继续换 ----

    @Test
    fun legacyStampsFromOldVersionStillAllowSwap() {
        val now = 2_000_000_000_000L
        // 旧版本（上限 3）用户窗口内已存满 3 个 stamp：按新上限 30 仍可换
        val legacy = HongguoIdentitySwapPolicy.fromJson(
            HongguoIdentitySwapPolicy.toJson(listOf(now - 10_000L, now - 20_000L, now - 30_000L))
        )
        assertTrue(HongguoIdentitySwapPolicy.canSwap(legacy, now))
        assertEquals(3, HongguoIdentitySwapPolicy.swapCount(legacy, now))
        // 极端：窗口内已存 3 个 + 新版继续换了 27 个 = 满 30 → 用尽回退
        val full = legacy + (1..27).map { now - it.toLong() }
        assertFalse(HongguoIdentitySwapPolicy.canSwap(full, now))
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
        // 1 次即达阈值（2026-12-23 自由化）
        assertEquals(HongguoPlay.IDENTITY_BLOCKED, HongguoPlay.emptyBodyExitCode(1))
        assertEquals(HongguoPlay.IDENTITY_BLOCKED, HongguoPlay.emptyBodyExitCode(5))
    }

    @Test
    fun singleEmptyBodyExitsAsIdentityBlocked() {
        HongguoPlay.resetCooldownForTest()
        try {
            // 第 1 次空 body：拉黑计数 1 = 阈值 → IDENTITY_BLOCKED 出口（交上层换号）；
            // 熔断冷却同时设置（换号链 noteSuccess 清零后立即重试；新身份再空则退避表从头涨）
            assertEquals(1, HongguoPlay.noteIdentityBlack())
            assertEquals(HongguoPlay.IDENTITY_BLOCKED, HongguoPlay.emptyBodyExitCode(HongguoPlay.identityBlackCount()))
            assertTrue(HongguoPlay.noteEmptyBody() >= HongguoPlay.backoffMs(1))
        } finally {
            HongguoPlay.resetCooldownForTest()
        }
    }

    @Test
    fun blacklistStreakAccumulatesAndSuccessResets() {
        HongguoPlay.resetCooldownForTest()
        assertEquals(1, HongguoPlay.noteIdentityBlack())
        assertEquals(2, HongguoPlay.noteIdentityBlack())
        assertEquals(2, HongguoPlay.identityBlackCount())
        // 已超阈值 → IDENTITY_BLOCKED 出口
        assertEquals(HongguoPlay.IDENTITY_BLOCKED, HongguoPlay.emptyBodyExitCode(HongguoPlay.identityBlackCount()))
        // 换号自愈链重置后：计数清零（新身份从零计，含退避表）
        HongguoPlay.noteSuccess()
        assertEquals(0, HongguoPlay.identityBlackCount())
        assertEquals(HongguoPlay.EMPTY_BODY, HongguoPlay.emptyBodyExitCode(HongguoPlay.identityBlackCount()))
        // 重置后一次空 body 回到退避表起点（3 分钟）
        assertEquals(3L * 60_000L, HongguoPlay.backoffMs(1))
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
