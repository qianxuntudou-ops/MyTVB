package com.mytvb.core.common.log

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 主线程卡死判定状态机（MainThreadFreezeGuard 的取证判定核心）。
 * 场景（issue #194）：车机熄火待机唤醒后主线程卡死弹 ANR，需在后台自动取证落盘。
 * 时间轴按真实阈值构造：阈值 8s（输入 ANR 5s 弹窗先出，取证稍后跟上）、复查 2s。
 */
class FreezeTriageStateTest {

    private fun triage() = FreezeTriageState(freezeThresholdMs = 8_000L, recheckDelayMs = 2_000L)

    private fun tick(t: FreezeTriageState, nowMs: Long, lastHeartbeatMs: Long) =
        t.onTick(nowMs = nowMs, lastHeartbeatMs = lastHeartbeatMs)

    @Test
    fun `healthy heartbeat stays healthy`() {
        val t = triage()
        assertEquals(FreezeTriageState.TriageResult.HEALTHY, tick(t, nowMs = 1_000L, lastHeartbeatMs = 500L))
        assertEquals(FreezeTriageState.TriageResult.HEALTHY, tick(t, nowMs = 7_000L, lastHeartbeatMs = 6_900L))
    }

    @Test
    fun `silence at threshold becomes suspect then confirms after recheck window`() {
        val t = triage()
        // 静默恰好等于阈值（不小于）进入嫌疑
        assertEquals(FreezeTriageState.TriageResult.SUSPECTED, tick(t, nowMs = 8_000L, lastHeartbeatMs = 0L))
        // 复查间隔未到
        assertEquals(FreezeTriageState.TriageResult.SUSPECTED, tick(t, nowMs = 9_000L, lastHeartbeatMs = 0L))
        // 复查仍静默 → 确认取证
        assertEquals(FreezeTriageState.TriageResult.CONFIRMED, tick(t, nowMs = 10_000L, lastHeartbeatMs = 0L))
    }

    @Test
    fun `confirmed freeze never confirms twice while still frozen`() {
        val t = triage()
        tick(t, nowMs = 8_000L, lastHeartbeatMs = 0L)
        assertEquals(FreezeTriageState.TriageResult.CONFIRMED, tick(t, nowMs = 10_000L, lastHeartbeatMs = 0L))
        // 主线程继续卡死：不再重复取证
        assertEquals(FreezeTriageState.TriageResult.STILL_FROZEN, tick(t, nowMs = 11_000L, lastHeartbeatMs = 0L))
        assertEquals(FreezeTriageState.TriageResult.STILL_FROZEN, tick(t, nowMs = 60_000L, lastHeartbeatMs = 0L))
    }

    @Test
    fun `recovery resets state and allows a second confirmation`() {
        val t = triage()
        tick(t, nowMs = 8_000L, lastHeartbeatMs = 0L)
        assertEquals(FreezeTriageState.TriageResult.CONFIRMED, tick(t, nowMs = 10_000L, lastHeartbeatMs = 0L))
        // 主线程缓过来（心跳更新）
        assertEquals(FreezeTriageState.TriageResult.HEALTHY, tick(t, nowMs = 12_000L, lastHeartbeatMs = 11_000L))
        // 第二次卡死要重新走完整的嫌疑+复查链，且能再次确认
        assertEquals(FreezeTriageState.TriageResult.SUSPECTED, tick(t, nowMs = 19_000L, lastHeartbeatMs = 11_000L))
        assertEquals(FreezeTriageState.TriageResult.CONFIRMED, tick(t, nowMs = 21_000L, lastHeartbeatMs = 11_000L))
    }

    @Test
    fun `suspect state cleared when main thread recovers mid-suspect`() {
        val t = triage()
        assertEquals(FreezeTriageState.TriageResult.SUSPECTED, tick(t, nowMs = 8_000L, lastHeartbeatMs = 0L))
        // 嫌疑期间主线程恢复（心跳更新到 7_500）：清除嫌疑，不能沿用旧嫌疑窗口
        assertEquals(FreezeTriageState.TriageResult.HEALTHY, tick(t, nowMs = 8_500L, lastHeartbeatMs = 7_500L))
        // 再卡：从新基准重新计时
        assertEquals(FreezeTriageState.TriageResult.SUSPECTED, tick(t, nowMs = 15_500L, lastHeartbeatMs = 7_500L))
        assertEquals(FreezeTriageState.TriageResult.CONFIRMED, tick(t, nowMs = 17_500L, lastHeartbeatMs = 7_500L))
    }
}
