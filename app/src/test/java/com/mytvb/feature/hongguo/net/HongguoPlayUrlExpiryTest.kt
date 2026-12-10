package com.mytvb.feature.hongguo.net

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 播放地址缓存过期判定（HongguoPlay.isPlayUrlExpired）验证：
 * 写入超 [ttlMs] 或直链已知过期时刻距现在不足安全余量（PLAY_URL_EXPIRY_MARGIN_MS）均视为
 * 不可用；expiresAtMs=0（未知——响应未下发/旧缓存文件）只按 TTL 判。
 * 纯函数，不打网络。
 * 注：parseEntry 为 private，现有单测（HongguoPlayTabEntryTest 只触达 internal 的
 * tabEntryOf）无法直接构造响应验证 expiresAtMs 解析，故此处只测判定函数。
 */
class HongguoPlayUrlExpiryTest {

    /** 与 HongguoRepository.PLAY_URL_TTL_MS 同口径：5h。 */
    private val ttlMs = 5L * 60 * 60 * 1000
    private val marginMs = HongguoPlay.PLAY_URL_EXPIRY_MARGIN_MS

    /** 写入时刻取「now 往回 4h59m」：保证 TTL 分支不命中，用例只考察直链过期分支。 */
    private fun cachedAtJustWithinTtl(nowMs: Long): Long = nowMs - (ttlMs - 60_000L)

    @Test
    fun unknownExpiryFallsBackToTtlOnly() {
        val cachedAt = 0L
        // expiresAtMs=0：写入 4h59m 未超 TTL → 不算过期
        assertFalse(HongguoPlay.isPlayUrlExpired(cachedAt, 0L, cachedAt + ttlMs - 60_000L, ttlMs))
        // 写入 5h01m 超 TTL → 过期
        assertTrue(HongguoPlay.isPlayUrlExpired(cachedAt, 0L, cachedAt + ttlMs + 60_000L, ttlMs))
    }

    @Test
    fun exactlyAtExpiryMarginIsExpired() {
        // 距过期正好 10 分钟（= 安全余量，含等号）→ 过期
        val expiresAt = 2_000_000_000_000L
        val now = expiresAt - marginMs
        assertTrue(HongguoPlay.isPlayUrlExpired(cachedAtJustWithinTtl(now), expiresAt, now, ttlMs))
    }

    @Test
    fun justBeyondExpiryMarginIsUsable() {
        // 距过期还有 11 分钟（余量之外）→ 仍算缓存可用
        val expiresAt = 2_000_000_000_000L
        val now = expiresAt - marginMs - 60_000L
        assertFalse(HongguoPlay.isPlayUrlExpired(cachedAtJustWithinTtl(now), expiresAt, now, ttlMs))
    }

    @Test
    fun alreadyExpiredUrlIsExpired() {
        // 已过直链过期时刻 → 过期
        val expiresAt = 1_000_000_000_000L
        val now = expiresAt + 60_000L
        assertTrue(HongguoPlay.isPlayUrlExpired(cachedAtJustWithinTtl(now), expiresAt, now, ttlMs))
    }
}
