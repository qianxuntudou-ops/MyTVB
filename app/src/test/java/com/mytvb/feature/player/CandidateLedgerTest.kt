package com.mytvb.feature.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * CandidateLedger 的纯 JVM 单测：按 host 共享 / 占用与释放 / 速度样本阈值与 EWMA /
 * 失败指数退避 / 全局块速度 / 轮询游标连续 / LRU 淘汰上限 / 实例间隔离。
 * 时间一律显式传毫秒，不读时钟；零 Android 依赖，JVM 直跑。
 */
class CandidateLedgerTest {

    // ===== healthFor：按 host 共享 =====

    @Test
    fun `health for shares one entry across paths of same host`() {
        val ledger = CandidateLedger()
        val first = ledger.healthFor("https://cdn.example.test/v1/movie.mp4")
        // 同 host 不同 path+query：拿的是同一账目对象，且 uri 更新为最近一次的地址
        val second = ledger.healthFor("https://cdn.example.test/v2/other.mp4?token=x")
        assertSame(first, second)
        assertEquals("https://cdn.example.test/v2/other.mp4?token=x", second.uri)
        assertEquals(1, ledger.hostCount())
        // 不同 host 各自独立成账
        val otherHost = ledger.healthFor("https://mirror.example.net/v1/movie.mp4")
        assertNotSame(first, otherHost)
        assertEquals(2, ledger.hostCount())
    }

    // ===== pickAndClaim / release：占用与释放 =====

    @Test
    fun `pick and claim tracks inflight and release zeroes it`() {
        val ledger = CandidateLedger()
        val urls = listOf("https://a.test/v.mp4", "https://b.test/v.mp4")
        val idx = ledger.pickAndClaim(urls, nowMs = 1_000L)
        assertTrue(idx == 0 || idx == 1)
        // pickAndClaim 内部即 healthFor：拿回的是同一个被占用的账目对象
        val picked = ledger.healthFor(urls[idx])
        assertEquals(1, picked.inflight)
        assertEquals(1_000L, picked.lastSelectedAtMs)
        ledger.release(urls[idx])
        assertEquals(0, picked.inflight)
        // 重复 release 不会变负
        ledger.release(urls[idx])
        assertEquals(0, picked.inflight)
        // urls 为空返回 -1
        assertEquals(-1, ledger.pickAndClaim(emptyList(), nowMs = 0L))
    }

    // ===== recordSuccess：失败清零与速度样本 =====

    @Test
    fun `record success clears failures and updates ewma only above threshold`() {
        val ledger = CandidateLedger()
        val url = "https://a.test/v.mp4"
        ledger.pickAndClaim(listOf(url), nowMs = 0L)
        ledger.recordFailure(url, nowMs = 1_000L)
        // 小于 MIN_SPEED_SAMPLE_BYTES 的块不作为速度样本（sampledAtMs 仍为 0），但 failures 仍清零
        ledger.recordSuccess(
            url,
            bytes = MultiConnectionParams.MIN_SPEED_SAMPLE_BYTES - 1,
            elapsedMs = 10L,
            nowMs = 2_000L,
        )
        val h = ledger.healthFor(url)
        assertEquals(0, h.failures)
        assertEquals(0L, h.sampledAtMs)
        assertTrue(h.speedBytesPerMs.isNaN())
        // 达到阈值：首个样本直接赋值（32768B / 32ms = 1024 B/ms）
        ledger.recordSuccess(url, bytes = 32_768L, elapsedMs = 32L, nowMs = 3_000L)
        assertEquals(1_024.0, h.speedBytesPerMs, 0.0)
        assertEquals(3_000L, h.sampledAtMs)
        // 第二个样本按 EWMA_ALPHA 滑动（32768B / 16ms = 2048 B/ms）
        ledger.recordSuccess(url, bytes = 32_768L, elapsedMs = 16L, nowMs = 4_000L)
        assertEquals(
            1_024.0 + (2_048.0 - 1_024.0) * MultiConnectionParams.EWMA_ALPHA,
            h.speedBytesPerMs,
            1.0E-9,
        )
    }

    // ===== recordFailure：指数退避 =====

    @Test
    fun `record failure backs off exponentially`() {
        val ledger = CandidateLedger()
        val url = "https://a.test/v.mp4"
        ledger.healthFor(url)
        ledger.recordFailure(url, nowMs = 0L)
        val h = ledger.healthFor(url)
        assertEquals(1, h.failures)
        assertEquals(MultiConnectionPlanner.backoffMs(1), h.blockedUntilMs)
        ledger.recordFailure(url, nowMs = 10_000L)
        assertEquals(2, h.failures)
        assertEquals(10_000L + MultiConnectionPlanner.backoffMs(2), h.blockedUntilMs)
    }

    // ===== noteBlockCompleted：全局块速度 =====

    @Test
    fun `note block completed updates global speed above threshold only`() {
        val ledger = CandidateLedger()
        assertTrue(ledger.blockSpeedBytesPerMs.isNaN())
        // 阈值以下不计
        ledger.noteBlockCompleted(bytes = MultiConnectionParams.MIN_SPEED_SAMPLE_BYTES - 1, elapsedMs = 10L)
        assertTrue(ledger.blockSpeedBytesPerMs.isNaN())
        // 阈值以上：首个样本直接赋值（32768B / 32ms = 1024 B/ms）
        ledger.noteBlockCompleted(bytes = 32_768L, elapsedMs = 32L)
        assertEquals(1_024.0, ledger.blockSpeedBytesPerMs, 0.0)
        // 第二个样本按 EWMA_ALPHA 滑动（65536B / 32ms = 2048 B/ms）
        ledger.noteBlockCompleted(bytes = 65_536L, elapsedMs = 32L)
        assertEquals(
            1_024.0 + (2_048.0 - 1_024.0) * MultiConnectionParams.EWMA_ALPHA,
            ledger.blockSpeedBytesPerMs,
            1.0E-9,
        )
    }

    // ===== cursor：轮询游标跨调用连续 =====

    @Test
    fun `pick and claim rotates cursor across hosts`() {
        val ledger = CandidateLedger()
        val urls = listOf("https://a.test/v", "https://b.test/v", "https://c.test/v")
        val first = ledger.pickAndClaim(urls, nowMs = 0L)
        ledger.release(urls[first])
        val second = ledger.pickAndClaim(urls, nowMs = 0L)
        ledger.release(urls[second])
        val third = ledger.pickAndClaim(urls, nowMs = 0L)
        // 游标连续自增：3 个全新候选连挑 3 次，分散到 3 个不同 host
        assertEquals(setOf(0, 1, 2), setOf(first, second, third))
    }

    // ===== LRU：条目上限淘汰 =====

    @Test
    fun `ledger evicts least recently used hosts beyond cap`() {
        val ledger = CandidateLedger()
        val firstUrl = "https://h0.test/v"
        val original = ledger.healthFor(firstUrl)
        ledger.recordFailure(firstUrl, nowMs = 0L) // 给 h0 一个可区分的旧状态
        // 再插 LEDGER_MAX_HOSTS + 10 - 1 个新 host，总量超限
        for (i in 1 until MultiConnectionParams.LEDGER_MAX_HOSTS + 10) {
            ledger.healthFor("https://h$i.test/v")
        }
        assertEquals(MultiConnectionParams.LEDGER_MAX_HOSTS, ledger.hostCount())
        // 最先插入的 h0 已被淘汰：重新取到的是全新账目，旧状态不复活
        val rebuilt = ledger.healthFor(firstUrl)
        assertNotSame(original, rebuilt)
        assertEquals(0, rebuilt.failures)
        assertEquals(MultiConnectionParams.LEDGER_MAX_HOSTS, ledger.hostCount())
    }

    // ===== 实例隔离 =====

    @Test
    fun `separate ledger instances do not share state`() {
        val one = CandidateLedger()
        val two = CandidateLedger()
        val inOne = one.healthFor("https://a.test/v")
        val inTwo = two.healthFor("https://a.test/v")
        assertNotSame(inOne, inTwo)
        // one 只记失败、two 只记成功，各自互不可见（默认实例私有，不是进程单例）
        one.recordFailure("https://a.test/v", nowMs = 0L)
        two.recordSuccess("https://a.test/v", bytes = 32_768L, elapsedMs = 32L, nowMs = 5_000L)
        assertEquals(1, inOne.failures)
        assertTrue(inOne.speedBytesPerMs.isNaN())
        assertEquals(0, inTwo.failures)
        assertEquals(1_024.0, inTwo.speedBytesPerMs, 0.0)
        assertEquals(1, one.hostCount())
        assertEquals(1, two.hostCount())
    }
}
