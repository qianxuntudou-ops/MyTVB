package com.mytvb.feature.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MultiConnectionPlanner 的纯逻辑单测：切块区间 / 自适应块大小 / 候选挑选 / 指数退避 /
 * 并发准入 / 风控码 / Content-Range 解析。时间一律显式传毫秒，不读时钟。
 * uri 为 String（规划器从不解引用），零 Android/Mockito 依赖，JVM 直跑。
 */
class MultiConnectionPlannerTest {

    /** 造一个从不被解引用的 uri 占位地址。 */
    private val ANY_URI = "https://cdn.example.test/video.mp4"

    private fun health(
        failures: Int = 0,
        blockedUntilMs: Long = 0L,
        inflight: Int = 0,
        speedBytesPerMs: Double = Double.NaN,
        lastSelectedAtMs: Long = Long.MIN_VALUE,
        sampledAtMs: Long = 0L,
    ) = CandidateHealth(
        uri = ANY_URI,
        failures = failures,
        blockedUntilMs = blockedUntilMs,
        inflight = inflight,
        speedBytesPerMs = speedBytesPerMs,
        lastSelectedAtMs = lastSelectedAtMs,
        sampledAtMs = sampledAtMs,
    )

    // ===== nextBlockRange：切块数学 =====

    @Test
    fun `next block range splits aligned blocks from zero`() {
        val range = MultiConnectionPlanner.nextBlockRange(0L, 5_000L, 1_000L)!!
        assertEquals(0L, range.first)
        assertEquals(999L, range.last)
    }

    @Test
    fun `next block range advances from nonzero position`() {
        // 播放器从 position=1000 发起 bytes=1000- 的续播请求：首块不从 0 起切
        val range = MultiConnectionPlanner.nextBlockRange(1_000L, 5_000L, 1_000L)!!
        assertEquals(1_000L, range.first)
        assertEquals(1_999L, range.last)
    }

    @Test
    fun `next block range truncates final block at bounded end`() {
        // 末块不足 blockBytes：在 endExclusive 处截断
        val range = MultiConnectionPlanner.nextBlockRange(4_500L, 5_000L, 1_000L)!!
        assertEquals(4_500L, range.first)
        assertEquals(4_999L, range.last)

        // 恰好整除时末块保持满长
        val exact = MultiConnectionPlanner.nextBlockRange(4_000L, 5_000L, 1_000L)!!
        assertEquals(4_000L, exact.first)
        assertEquals(4_999L, exact.last)
    }

    @Test
    fun `next block range keeps full block for unknown length`() {
        // 总长未知（UNKNOWN_LENGTH）：不截断、块长固定，也不适用 start >= end 判空
        val range = MultiConnectionPlanner.nextBlockRange(5_000L, MultiConnectionPlanner.UNKNOWN_LENGTH, 1_000L)!!
        assertEquals(5_000L, range.first)
        assertEquals(5_999L, range.last)
    }

    @Test
    fun `next block range returns null when nothing remains`() {
        assertNull(MultiConnectionPlanner.nextBlockRange(500L, 500L, 1_000L))
        assertNull(MultiConnectionPlanner.nextBlockRange(600L, 500L, 1_000L))
    }

    // ===== blockBytesFor：自适应块大小 =====

    @Test
    fun `block bytes uses small first block then adapts immediately`() {
        // 首块（尚无完成块）固定 64KB：seek 后尽快可读，慢链路上比 MIN 少等约 1 秒
        assertEquals(
            MultiConnectionParams.FIRST_BLOCK_BYTES,
            MultiConnectionPlanner.blockBytesFor(0, ewmaBytesPerMs = 1.0E9)
        )
        // 预热期已取消：completedBlocks == 1 且有有效样本时立即自适应（1000 B/ms × 800ms = 800KB）
        assertEquals(
            800_000L,
            MultiConnectionPlanner.blockBytesFor(1, ewmaBytesPerMs = 1_000.0)
        )
    }

    @Test
    fun `block bytes falls back to minimum for invalid speed`() {
        val min = MultiConnectionParams.MIN_BLOCK_BYTES
        assertEquals(min, MultiConnectionPlanner.blockBytesFor(10, ewmaBytesPerMs = 0.0))
        assertEquals(min, MultiConnectionPlanner.blockBytesFor(10, ewmaBytesPerMs = -3.0))
        assertEquals(min, MultiConnectionPlanner.blockBytesFor(10, ewmaBytesPerMs = Double.NaN))
        // 无样本（NaN）在首个完成块之后同样走 MIN 兜底，直到账本结算出首个速度样本
        assertEquals(min, MultiConnectionPlanner.blockBytesFor(1, ewmaBytesPerMs = Double.NaN))
    }

    @Test
    fun `block bytes maps normal speed to target block`() {
        // 1000 B/ms × 800ms = 800KB，落在 [MIN, MAX] 内不钳制
        assertEquals(800_000L, MultiConnectionPlanner.blockBytesFor(10, ewmaBytesPerMs = 1_000.0))
    }

    @Test
    fun `block bytes clamps to maximum for very fast speed`() {
        // 10000 B/ms × 800ms = 8MB > MAX(2MB)，钳到上限
        assertEquals(MultiConnectionParams.MAX_BLOCK_BYTES, MultiConnectionPlanner.blockBytesFor(10, ewmaBytesPerMs = 10_000.0))
    }

    @Test
    fun `block bytes clamps to minimum for very slow speed`() {
        // 0.1 B/ms × 800ms = 80B < MIN(128KB)，钳到下限
        assertEquals(MultiConnectionParams.MIN_BLOCK_BYTES, MultiConnectionPlanner.blockBytesFor(10, ewmaBytesPerMs = 0.1))
    }

    // ===== pickCandidate：候选挑选（测速加权调度：先探测 → 平滑加权轮询 → 慢速淘汰 → 到期重探） =====

    @Test
    fun `pick candidate probes unsampled candidates in turn by cursor`() {
        // 初次全无样本：探测优先，按 cursor 轮流给每个节点一次首探机会
        val candidates = listOf(health(), health(), health())
        assertEquals(0, MultiConnectionPlanner.pickCandidate(candidates, cursor = 0, nowMs = 0L))
        assertEquals(1, MultiConnectionPlanner.pickCandidate(candidates, cursor = 1, nowMs = 0L))
        assertEquals(2, MultiConnectionPlanner.pickCandidate(candidates, cursor = 2, nowMs = 0L))
        assertEquals(0, MultiConnectionPlanner.pickCandidate(candidates, cursor = 3, nowMs = 0L))
    }

    @Test
    fun `pick candidate skips inflight unsampled candidate for probe`() {
        // 正在途的首探（无样本且 inflight > 0）不被重复挑：探测名额让给空闲者
        val candidates = listOf(health(inflight = 1), health())
        assertEquals(1, MultiConnectionPlanner.pickCandidate(candidates, cursor = 0, nowMs = 0L))
    }

    @Test
    fun `pick candidate distributes by smooth weighted speed`() {
        // 速度 2:1、都刚被选中（不到重探间隔）→ 加权池内 SWRR：连挑 3 次快的拿 2 次、慢的拿 1 次
        val candidates = listOf(
            health(speedBytesPerMs = 2000.0, lastSelectedAtMs = 0L),
            health(speedBytesPerMs = 1000.0, lastSelectedAtMs = 0L),
        )
        val picked = listOf(0, 1, 2).map { MultiConnectionPlanner.pickCandidate(candidates, cursor = it, nowMs = 0L) }
        assertEquals(listOf(0, 1, 0), picked)
    }

    @Test
    fun `pick candidate eliminates slow candidates below ratio`() {
        // B(10) < A(1000)/12 ≈ 83.3 且都刚被选中（不重探）：加权池只剩 A，多次挑选都落 A
        val candidates = listOf(
            health(speedBytesPerMs = 1000.0, lastSelectedAtMs = 0L),
            health(speedBytesPerMs = 10.0, lastSelectedAtMs = 0L),
        )
        for (c in 0 until 5) {
            assertEquals(0, MultiConnectionPlanner.pickCandidate(candidates, cursor = c, nowMs = 0L))
        }
    }

    @Test
    fun `pick candidate reprobes eliminated candidate after interval`() {
        // B 被淘汰但距上次被选已满 SLOW_REPROBE_MS：优先给 B 重探
        val candidates = listOf(
            health(speedBytesPerMs = 1000.0, lastSelectedAtMs = 60_000L),
            health(speedBytesPerMs = 10.0, lastSelectedAtMs = 0L),
        )
        assertEquals(1, MultiConnectionPlanner.pickCandidate(candidates, cursor = 0, nowMs = 60_000L))
    }

    @Test
    fun `pick candidate ignores blocked candidate even if fastest`() {
        // A 最快但被拉黑：eligible 内 B 即最快（自身必过淘汰线），只会选 B
        val candidates = listOf(
            health(speedBytesPerMs = 10_000.0, lastSelectedAtMs = 0L, blockedUntilMs = 2_000L),
            health(speedBytesPerMs = 10.0, lastSelectedAtMs = 0L),
        )
        assertEquals(1, MultiConnectionPlanner.pickCandidate(candidates, cursor = 0, nowMs = 1_000L))
    }

    @Test
    fun `pick candidate skips blocked ones`() {
        val candidates = listOf(health(blockedUntilMs = 2_000L), health())
        assertEquals(1, MultiConnectionPlanner.pickCandidate(candidates, cursor = 0, nowMs = 1_000L))
    }

    @Test
    fun `pick candidate treats expiry at now as unblocked`() {
        // blockedUntilMs == nowMs 视为已解禁
        val candidates = listOf(health(blockedUntilMs = 1_000L), health(blockedUntilMs = 2_000L))
        assertEquals(0, MultiConnectionPlanner.pickCandidate(candidates, cursor = 0, nowMs = 1_000L))
    }

    @Test
    fun `pick candidate takes earliest unblock when all blocked`() {
        val candidates = listOf(
            health(blockedUntilMs = 6_000L),
            health(blockedUntilMs = 3_000L),
            health(blockedUntilMs = 3_000L),
        )
        // 全拉黑取 blockedUntilMs 最小者，并列取下标小
        assertEquals(1, MultiConnectionPlanner.pickCandidate(candidates, cursor = 0, nowMs = 1_000L))
    }

    @Test
    fun `pick candidate returns negative one for empty list`() {
        assertEquals(-1, MultiConnectionPlanner.pickCandidate(emptyList(), cursor = 0, nowMs = 0L))
    }

    @Test
    fun `pick candidate weights unsampled candidate at fastest speed`() {
        // B 无样本但刚被选中（尚在途的首探，不进探测分支）：进加权池按 fastest 计权，等权轮流
        val candidates = listOf(
            health(speedBytesPerMs = 1000.0, lastSelectedAtMs = 0L),
            health(speedBytesPerMs = Double.NaN, lastSelectedAtMs = 0L),
        )
        val first = MultiConnectionPlanner.pickCandidate(candidates, cursor = 0, nowMs = 0L)
        val second = MultiConnectionPlanner.pickCandidate(candidates, cursor = 1, nowMs = 0L)
        assertEquals(0, first)
        assertEquals(1, second)
    }

    @Test
    fun `pick candidate normalizes negative and huge cursors`() {
        // 探测分支按 cursor 的正模取名额：负数与超大值都归一到 [0, size)
        val candidates = listOf(health(), health(), health())
        assertEquals(2, MultiConnectionPlanner.pickCandidate(candidates, cursor = -1, nowMs = 0L))
        assertEquals(1, MultiConnectionPlanner.pickCandidate(candidates, cursor = 4, nowMs = 0L))
        assertEquals(1, MultiConnectionPlanner.pickCandidate(candidates, cursor = Int.MAX_VALUE, nowMs = 0L))
    }

    @Test
    fun `pick candidate treats expired speed sample as unsampled`() {
        // A 曾是最快(1000)，但样本距 nowMs 已超 SPEED_TTL_MS：视为无样本，进待探测集合被优先选中；
        // B 无样本但刚被选中(距上次被选不足 SLOW_REPROBE_MS)不进待探测
        val candidates = listOf(
            health(speedBytesPerMs = 1_000.0, sampledAtMs = 5_000L),
            health(lastSelectedAtMs = 90_000L),
        )
        assertEquals(0, MultiConnectionPlanner.pickCandidate(candidates, cursor = 0, nowMs = 100_000L))
    }

    @Test
    fun `pick candidate keeps speed sample exactly at ttl boundary`() {
        // 恰好 SPEED_TTL_MS(判断为严格大于)未过期：A 仍是有效样本(过淘汰线，不进待探测)，低速 B 走待探测
        val a = health(speedBytesPerMs = 1_000.0, sampledAtMs = 10_000L)
        val b = health(speedBytesPerMs = 10.0)
        assertEquals(1, MultiConnectionPlanner.pickCandidate(listOf(a, b), cursor = 0, nowMs = 100_000L))
        // 同场景样本再老 1ms 即过期：A 也进待探测集合，cursor=0 轮到 A 优先被重探
        a.sampledAtMs = 9_999L
        assertEquals(0, MultiConnectionPlanner.pickCandidate(listOf(a, b), cursor = 0, nowMs = 100_000L))
    }

    // ===== backoffMs：指数退避 =====

    @Test
    fun `backoff is zero for fewer than one failure`() {
        assertEquals(0L, MultiConnectionPlanner.backoffMs(0))
        assertEquals(0L, MultiConnectionPlanner.backoffMs(-7))
    }

    @Test
    fun `backoff doubles per failure up to five`() {
        assertEquals(3_000L, MultiConnectionPlanner.backoffMs(1))
        assertEquals(6_000L, MultiConnectionPlanner.backoffMs(2))
        assertEquals(12_000L, MultiConnectionPlanner.backoffMs(3))
        assertEquals(24_000L, MultiConnectionPlanner.backoffMs(4))
        assertEquals(48_000L, MultiConnectionPlanner.backoffMs(5))
    }

    @Test
    fun `backoff saturates at max from six failures on`() {
        assertEquals(60_000L, MultiConnectionPlanner.backoffMs(6))
        assertEquals(60_000L, MultiConnectionPlanner.backoffMs(7))
    }

    @Test
    fun `backoff caps huge failure counts without overflow`() {
        assertEquals(60_000L, MultiConnectionPlanner.backoffMs(Int.MAX_VALUE))
    }

    // ===== shouldUseMultiConnection：并发准入 =====

    @Test
    fun `multi connection off when switch disabled`() {
        assertFalse(
            MultiConnectionPlanner.shouldUseMultiConnection(
                scheme = "https", length = 1_000L, enabled = false, riskBlockedUntilMs = 0L, nowMs = 1_000L
            )
        )
    }

    @Test
    fun `multi connection rejects non http scheme`() {
        assertFalse(
            MultiConnectionPlanner.shouldUseMultiConnection(
                scheme = "ftp", length = 1_000L, enabled = true, riskBlockedUntilMs = 0L, nowMs = 1_000L
            )
        )
        assertFalse(
            MultiConnectionPlanner.shouldUseMultiConnection(
                scheme = null, length = 1_000L, enabled = true, riskBlockedUntilMs = 0L, nowMs = 1_000L
            )
        )
    }

    @Test
    fun `multi connection rejects zero length`() {
        assertFalse(
            MultiConnectionPlanner.shouldUseMultiConnection(
                scheme = "https", length = 0L, enabled = true, riskBlockedUntilMs = 0L, nowMs = 1_000L
            )
        )
    }

    @Test
    fun `multi connection blocked during risk cooldown`() {
        assertFalse(
            MultiConnectionPlanner.shouldUseMultiConnection(
                scheme = "https", length = 1_000L, enabled = true, riskBlockedUntilMs = 2_000L, nowMs = 1_999L
            )
        )
    }

    @Test
    fun `multi connection resumes exactly when cooldown expires`() {
        assertTrue(
            MultiConnectionPlanner.shouldUseMultiConnection(
                scheme = "https", length = 1_000L, enabled = true, riskBlockedUntilMs = 2_000L, nowMs = 2_000L
            )
        )
    }

    @Test
    fun `multi connection accepts scheme case insensitively`() {
        assertTrue(
            MultiConnectionPlanner.shouldUseMultiConnection(
                scheme = "HTTPS", length = 1_000L, enabled = true, riskBlockedUntilMs = 0L, nowMs = 1_000L
            )
        )
        assertTrue(
            MultiConnectionPlanner.shouldUseMultiConnection(
                scheme = "Http", length = 1_000L, enabled = true, riskBlockedUntilMs = 0L, nowMs = 1_000L
            )
        )
    }

    // ===== isRiskResponse：风控码 =====

    @Test
    fun `risk response flags 412 and 429`() {
        assertTrue(MultiConnectionPlanner.isRiskResponse(412))
        assertTrue(MultiConnectionPlanner.isRiskResponse(429))
    }

    @Test
    fun `risk response ignores other status codes`() {
        assertFalse(MultiConnectionPlanner.isRiskResponse(403))
        assertFalse(MultiConnectionPlanner.isRiskResponse(404))
        assertFalse(MultiConnectionPlanner.isRiskResponse(500))
        assertFalse(MultiConnectionPlanner.isRiskResponse(206))
    }

    // ===== parseContentRange：Content-Range 解析 =====

    @Test
    fun `content range parses bytes header`() {
        val info = MultiConnectionPlanner.parseContentRange("bytes 0-1023/2048", expectedStart = 0L)!!
        assertEquals(0L, info.start)
        assertEquals(1023L, info.end)
        assertEquals(2048L, info.totalBytes)
    }

    @Test
    fun `content range reports unknown total`() {
        val info = MultiConnectionPlanner.parseContentRange("bytes 100-199/*", expectedStart = 100L)!!
        assertEquals(100L, info.start)
        assertEquals(199L, info.end)
        assertEquals(MultiConnectionPlanner.UNKNOWN_LENGTH, info.totalBytes)
    }

    @Test
    fun `content range accepts case and outer whitespace`() {
        val cased = MultiConnectionPlanner.parseContentRange("Bytes 200-299/1000", expectedStart = 200L)!!
        assertEquals(200L, cased.start)
        assertEquals(1_000L, cased.totalBytes)

        val padded = MultiConnectionPlanner.parseContentRange("  bytes 300-399/1000  ", expectedStart = 300L)!!
        assertEquals(300L, padded.start)
        assertEquals(399L, padded.end)
    }

    @Test
    fun `content range rejects mismatched start`() {
        // Range 语义要求块起点与请求 position 严格对齐
        assertNull(MultiConnectionPlanner.parseContentRange("bytes 5-9/100", expectedStart = 0L))
    }

    @Test
    fun `content range rejects malformed header`() {
        assertNull(MultiConnectionPlanner.parseContentRange("garbage", expectedStart = 0L))
        assertNull(MultiConnectionPlanner.parseContentRange("0-9/100", expectedStart = 0L))
        assertNull(MultiConnectionPlanner.parseContentRange("bytes abc-9/100", expectedStart = 0L))
        assertNull(MultiConnectionPlanner.parseContentRange("bytes 0-9", expectedStart = 0L))
    }

    @Test
    fun `content range rejects null header`() {
        assertNull(MultiConnectionPlanner.parseContentRange(null, expectedStart = 0L))
    }

    // ===== windowBlocks：读取窗口容量 =====

    @Test
    fun `window blocks adds margin over concurrency`() {
        assertEquals(
            MultiConnectionParams.DEFAULT_CONCURRENCY + MultiConnectionParams.WINDOW_EXTRA_BLOCKS,
            MultiConnectionPlanner.windowBlocks(MultiConnectionParams.DEFAULT_CONCURRENCY)
        )
        // 非法并发数（0）按 1 起算
        assertEquals(3, MultiConnectionPlanner.windowBlocks(0))
    }
}
