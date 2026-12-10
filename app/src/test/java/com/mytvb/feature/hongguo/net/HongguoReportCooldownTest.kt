package com.mytvb.feature.hongguo.net

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 账号接口限流（code=100）上报冷却解析（HongguoReportCooldown）验证：
 * min_ban_time 服务端两种下发位置（data 字段 / message 文本）与钳制边界，均出自
 * MyDouyin internal/hg/account.go 的 reportCooldown* 口径。纯函数，不打网络。
 */
class HongguoReportCooldownTest {

    // ---- parseMinBanTimeSec：data.min_ban_time 优先，正则兜底 ----

    @Test
    fun parseFromDataNumber() {
        assertEquals(120L, HongguoReportCooldown.parseMinBanTimeSec("""{"code":100,"data":{"min_ban_time":120}}"""))
    }

    @Test
    fun parseFromDataString() {
        assertEquals(45L, HongguoReportCooldown.parseMinBanTimeSec("""{"code":100,"data":{"min_ban_time":"45"}}"""))
    }

    @Test
    fun parseFromMessageText() {
        assertEquals(30L, HongguoReportCooldown.parseMinBanTimeSec("""{"code":100,"message":"rate limited, min_ban_time:30"}"""))
    }

    @Test
    fun missingFieldReturnsZero() {
        assertEquals(0L, HongguoReportCooldown.parseMinBanTimeSec("""{"code":100,"message":"rate limited"}"""))
    }

    @Test
    fun blankOrNullReturnsZero() {
        assertEquals(0L, HongguoReportCooldown.parseMinBanTimeSec(""))
        assertEquals(0L, HongguoReportCooldown.parseMinBanTimeSec(null))
    }

    @Test
    fun zeroValueReturnsZero() {
        assertEquals(0L, HongguoReportCooldown.parseMinBanTimeSec("""{"code":100,"data":{"min_ban_time":0}}"""))
    }

    // ---- cooldownMs：默认值 / 下限钳制 / 原值 / 上限钳制 ----

    @Test
    fun nonPositiveUsesDefault() {
        assertEquals(90_000L, HongguoReportCooldown.cooldownMs(0L))
    }

    @Test
    fun smallValueClampedToMin() {
        assertEquals(30_000L, HongguoReportCooldown.cooldownMs(10L))
    }

    @Test
    fun normalValueKeptAsIs() {
        assertEquals(120_000L, HongguoReportCooldown.cooldownMs(120L))
    }

    @Test
    fun largeValueClampedToMax() {
        assertEquals(600_000L, HongguoReportCooldown.cooldownMs(5000L))
    }
}
