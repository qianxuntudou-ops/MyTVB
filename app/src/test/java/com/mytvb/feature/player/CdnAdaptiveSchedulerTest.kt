package com.mytvb.feature.player

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * CdnAdaptiveScheduler 决策核心验证：饿累计窗口（锯齿波不清账）、BUFFERING 打穿即证据、
 * 持续健康推翻重算、缓冲水位门、起播豁免、更优候选判定、配额与出口瓶颈宣判、会话切换
 * 重置。时间源冻结，margin 经 CdnProfile 真实记账路径构造（决策吃的就是画像查询结果）。
 */
class CdnAdaptiveSchedulerTest {

    private val bitrate = 1_000_000L
    private val currentUrl = "https://host-current.bilivideo.com/v.m4s"
    private val betterUrl = "https://host-better.bilivideo.com/b.m4s"

    private lateinit var scheduler: CdnAdaptiveScheduler
    private val sessionKey = Any()
    private var rotatedCount = 0

    @Before
    fun setUp() {
        CdnProfile.resetForTest()
        CdnProfile.clock = { 1_000_000L }
        scheduler = CdnAdaptiveScheduler()
        scheduler.clock = { 1_000_000L }
        rotatedCount = 0
    }

    @After
    fun tearDown() {
        CdnProfile.resetForTest()
        CdnProfile.clock = { System.currentTimeMillis() }
    }

    private fun advance(ms: Long) {
        val base = scheduler.clock()
        val now = base + ms
        scheduler.clock = { now }
        CdnProfile.clock = { now }
    }

    /** 给 [url] 记吞吐使 margin 精确等于给定值（margin = B/s×8/bps，反推字节速率）。 */
    private fun seedMargin(url: String, margin: Float) {
        CdnProfile.recordThroughput(url, (bitrate * margin / 8f).toLong(), bitrate)
    }

    /**
     * 变档重建：同一 host 改 margin 时先清画像再落档——吞吐 EWMA 有样本平滑，
     * 不清底二次 seed 会被旧值稀释出偏差 margin。
     */
    private fun reseedMargin(url: String, margin: Float) {
        CdnProfile.resetForTest()
        seedMargin(url, margin)
    }

    private fun snapshot(
        bufferedAheadMs: Long = 10_000L,
        candidates: List<String> = listOf(betterUrl),
        smart: Boolean = true,
        active: Boolean = true,
        buffering: Boolean = false,
        session: Any? = sessionKey,
        bitrateBps: Long = bitrate
    ): CdnAdaptiveScheduler.EvalSnapshot {
        return CdnAdaptiveScheduler.EvalSnapshot(
            smartRoutingEnabled = smart,
            active = active,
            buffering = buffering,
            bufferedAheadMs = bufferedAheadMs,
            currentUrl = currentUrl,
            streamBitrateBps = bitrateBps,
            candidateUrlsExcludingCurrent = candidates,
            sessionKey = session,
            onRotate = { rotatedCount++ }
        )
    }

    /** 按 5s tick 逐拍贴地，累计满一个窗口触发 rotate（累计制下的标准饿序列）。 */
    private fun starveTicks(times: Int, bufferedAheadMs: Long = 10_000L, session: Any? = sessionKey) {
        repeat(times) {
            advance(CdnAdaptiveScheduler.EVALUATE_INTERVAL_MS)
            scheduler.evaluate(snapshot(bufferedAheadMs = bufferedAheadMs, session = session))
        }
    }

    /** 推进到可决策状态并持续贴地一个完整累计窗口。 */
    private fun starveForFullWindow(bufferedAheadMs: Long = 10_000L) {
        seedMargin(currentUrl, 1.2f)
        scheduler.evaluate(snapshot(bufferedAheadMs = bufferedAheadMs)) // 会话登记
        advance(CdnAdaptiveScheduler.MIN_ELAPSED_MS + 1_000L)
        scheduler.evaluate(snapshot(bufferedAheadMs = bufferedAheadMs)) // 首个饿 tick
        starveTicks(12, bufferedAheadMs = bufferedAheadMs)             // 累计满窗即 rotate
    }

    @Test
    fun `no rotate within startup exemption`() {
        seedMargin(currentUrl, 1.2f)
        scheduler.evaluate(snapshot())
        advance(5_000L)
        scheduler.evaluate(snapshot())
        assertEquals("起播 30s 豁免期内不决策", 0, rotatedCount)
    }

    @Test
    fun `no rotate when buffered ahead sufficient`() {
        starveForFullWindow(bufferedAheadMs = 30_000L)
        assertEquals("缓冲攒得动（>15s）不折腾", 0, rotatedCount)
    }

    @Test
    fun `no rotate on healthy margin`() {
        seedMargin(currentUrl, 2.0f)
        scheduler.evaluate(snapshot())
        advance(CdnAdaptiveScheduler.MIN_ELAPSED_MS + CdnAdaptiveScheduler.SUSTAIN_MS + 10_000L)
        repeat(3) { scheduler.evaluate(snapshot()) }
        assertEquals("margin 健康永不 rotate", 0, rotatedCount)
    }

    @Test
    fun `no rotate when smart routing disabled`() {
        seedMargin(currentUrl, 1.2f)
        scheduler.evaluate(snapshot(smart = false))
        advance(CdnAdaptiveScheduler.MIN_ELAPSED_MS + CdnAdaptiveScheduler.SUSTAIN_MS + 10_000L)
        repeat(3) { scheduler.evaluate(snapshot(smart = false)) }
        assertEquals(0, rotatedCount)
    }

    @Test
    fun `rotate dispatches after sustained starvation with blank candidate`() {
        starveForFullWindow()
        assertEquals("贴地满窗口且存在白纸候选 → rotate", 1, rotatedCount)
    }

    @Test
    fun `starved host gets marked on rotate`() {
        starveForFullWindow()
        assertEquals(1, rotatedCount)
        val signal = CdnProfile.snapshotForTest()["host-current.bilivideo.com"]
        assertEquals("rotate 时对当前 host 落档贴地码率", bitrate, signal?.starvedBitrateBps)
    }

    @Test
    fun `no better candidate declares bottleneck`() {
        // 唯一其它候选实测 margin 1.2（<2.5 且有记录）→ 不算更优 → 出口瓶颈
        seedMargin(currentUrl, 1.2f)
        seedMargin(betterUrl, 1.2f)
        scheduler.evaluate(snapshot())
        advance(CdnAdaptiveScheduler.MIN_ELAPSED_MS + 1_000L)
        scheduler.evaluate(snapshot())
        starveTicks(12)
        assertEquals("全池贴地不 rotate", 0, rotatedCount)
        // 瓶颈宣判后换白纸候选出现也不再生效（本视频内）
        starveTicks(12, session = sessionKey)
        scheduler.evaluate(
            snapshot(candidates = listOf("https://host-paper.bilivideo.com/p.m4s"))
        )
        advance(CdnAdaptiveScheduler.MIN_ELAPSED_MS + 1_000L)
        starveTicks(12, session = sessionKey)
        assertEquals("bottleneck 后停手", 0, rotatedCount)
    }

    @Test
    fun `rotate quota exhausts to bottleneck`() {
        // 第一轮 rotate
        starveForFullWindow()
        assertEquals(1, rotatedCount)
        // 第二轮：贴地重现满窗口（60s 累计走完冷却恰好同步过期）
        starveTicks(12)
        assertEquals("第二次 rotate 用掉配额", 2, rotatedCount)
        // 第三轮：配额 3，仍可换线
        starveTicks(12)
        assertEquals("第三次 rotate 用掉配额", 3, rotatedCount)
        // 第四轮：配额用尽 → bottleneck，不再 rotate
        starveTicks(12)
        assertEquals("配额用尽后停手", 3, rotatedCount)
    }

    @Test
    fun `session change resets quota and bottleneck`() {
        starveForFullWindow()
        assertEquals(1, rotatedCount)
        // 新会话（切集/重建产生新 state）：豁免期 → 贴地累计 → 满窗口
        val newSession = Any()
        seedMargin(currentUrl, 1.2f)
        scheduler.evaluate(snapshot(session = newSession))
        advance(CdnAdaptiveScheduler.MIN_ELAPSED_MS + 1_000L)
        scheduler.evaluate(snapshot(session = newSession))
        starveTicks(12, session = newSession)
        assertEquals("会话切换重置配额", 2, rotatedCount)
    }

    @Test
    fun `better candidate requires measured margin`() {
        // 白纸候选（无吞吐记录）允许尝试
        seedMargin(currentUrl, 1.2f)
        scheduler.evaluate(snapshot(candidates = listOf("https://host-paper.bilivideo.com/p.m4s")))
        advance(CdnAdaptiveScheduler.MIN_ELAPSED_MS + 1_000L)
        scheduler.evaluate(snapshot(candidates = listOf("https://host-paper.bilivideo.com/p.m4s")))
        starveTicks(12)
        assertEquals(1, rotatedCount)
    }

    @Test
    fun `no bitrate context never rotates`() {
        seedMargin(currentUrl, 1.2f)
        scheduler.evaluate(snapshot(bitrateBps = 0L))
        advance(CdnAdaptiveScheduler.MIN_ELAPSED_MS + CdnAdaptiveScheduler.SUSTAIN_MS + 10_000L)
        repeat(3) { scheduler.evaluate(snapshot(bitrateBps = 0L)) }
        assertEquals("无码率上下文不预测", 0, rotatedCount)
    }

    @Test
    fun `throughput blank paper current host never rotates`() {
        // 当前 host 吞吐白纸（margin=-1）不预测，等实测沉淀
        scheduler.evaluate(snapshot())
        advance(CdnAdaptiveScheduler.MIN_ELAPSED_MS + CdnAdaptiveScheduler.SUSTAIN_MS + 10_000L)
        repeat(3) { scheduler.evaluate(snapshot()) }
        assertEquals(0, rotatedCount)
    }

    // ===== 累计制 + 打穿即证据（卡顿不换线死锁修复）=====

    @Test
    fun `rebuffer counts as evidence and dispatches promptly`() {
        seedMargin(currentUrl, 1.2f)
        scheduler.evaluate(snapshot()) // 会话登记
        advance(CdnAdaptiveScheduler.MIN_ELAPSED_MS + 1_000L)
        scheduler.evaluate(snapshot()) // 首个饿 tick
        starveTicks(4)                 // 饿累计 ~30s（不满窗）
        // 余量不足下打穿 BUFFERING → 铁证
        advance(CdnAdaptiveScheduler.EVALUATE_INTERVAL_MS)
        scheduler.evaluate(snapshot(active = false, buffering = true))
        // 恢复 READY：下一拍即 rotate，不等 60s
        advance(CdnAdaptiveScheduler.EVALUATE_INTERVAL_MS)
        scheduler.evaluate(snapshot())
        assertEquals("打穿证据让饿累计直接满窗", 1, rotatedCount)
    }

    @Test
    fun `starvation accumulates across buffer sawtooth`() {
        // margin 恒贴地，水位 16s/9s 交替：单段连续制下 60s 永远凑不满，累计制能凑满
        seedMargin(currentUrl, 1.2f)
        scheduler.evaluate(snapshot(bufferedAheadMs = 16_000L)) // 会话登记
        advance(CdnAdaptiveScheduler.MIN_ELAPSED_MS + 1_000L)
        scheduler.evaluate(snapshot(bufferedAheadMs = 16_000L)) // !starving 但不清账
        repeat(12) {
            advance(CdnAdaptiveScheduler.EVALUATE_INTERVAL_MS)
            scheduler.evaluate(snapshot(bufferedAheadMs = 9_000L)) // 饿 tick +5s
            advance(CdnAdaptiveScheduler.EVALUATE_INTERVAL_MS)
            scheduler.evaluate(snapshot(bufferedAheadMs = 16_000L)) // 插一脚健康 tick 不清账
        }
        assertEquals("锯齿波饿 tick 逐拍累计满窗 → rotate", 1, rotatedCount)
    }

    @Test
    fun `healthy period clears accumulated starvation`() {
        seedMargin(currentUrl, 1.2f)
        scheduler.evaluate(snapshot())
        advance(CdnAdaptiveScheduler.MIN_ELAPSED_MS + 1_000L)
        scheduler.evaluate(snapshot())
        starveTicks(4) // 饿累计 ~30s
        // 持续健康（margin ≥2.5 且水位 ≥15s）满窗 → 推翻饿累计
        reseedMargin(currentUrl, 2.8f)
        starveTicks(12, bufferedAheadMs = 30_000L)
        // 回到贴地：需重新累计满窗才 rotate
        reseedMargin(currentUrl, 1.2f)
        starveTicks(5)
        assertEquals("持续健康满窗后旧饿累计已清", 0, rotatedCount)
        starveTicks(7) // 25s + 35s = 60s
        assertEquals("重新累计满窗才 rotate", 1, rotatedCount)
    }

    @Test
    fun `cooldown and quota hold after rebuffer evidence`() {
        seedMargin(currentUrl, 1.2f)
        scheduler.evaluate(snapshot())
        advance(CdnAdaptiveScheduler.MIN_ELAPSED_MS + 1_000L)
        scheduler.evaluate(snapshot())
        starveTicks(4)
        // 证据 rotate 1
        advance(CdnAdaptiveScheduler.EVALUATE_INTERVAL_MS)
        scheduler.evaluate(snapshot(active = false, buffering = true))
        advance(CdnAdaptiveScheduler.EVALUATE_INTERVAL_MS)
        scheduler.evaluate(snapshot())
        assertEquals(1, rotatedCount)
        // 立即再打穿：冷却期内 0 次
        scheduler.evaluate(snapshot(active = false, buffering = true))
        starveTicks(11)
        assertEquals("冷却期内不再 rotate", 1, rotatedCount)
        // 冷却过后 → rotate 2
        advance(CdnAdaptiveScheduler.EVALUATE_INTERVAL_MS)
        scheduler.evaluate(snapshot())
        assertEquals("冷却过期后证据路径用掉第二个配额", 2, rotatedCount)
        // 第三次打穿：证据仍在，但 rotate 2 刚过、冷却期内只累计不换线
        scheduler.evaluate(snapshot(active = false, buffering = true))
        starveTicks(11)
        assertEquals("冷却期内不再 rotate", 2, rotatedCount)
        // 冷却过后 → rotate 3（配额 3）
        advance(CdnAdaptiveScheduler.EVALUATE_INTERVAL_MS)
        scheduler.evaluate(snapshot())
        assertEquals("证据路径用掉第三个配额", 3, rotatedCount)
        // 第四次打穿：配额用尽 → bottleneck，不再 rotate
        scheduler.evaluate(snapshot(active = false, buffering = true))
        advance(CdnAdaptiveScheduler.EVALUATE_INTERVAL_MS)
        scheduler.evaluate(snapshot())
        starveTicks(3)
        assertEquals("配额用尽宣判瓶颈后停手", 3, rotatedCount)
    }

    @Test
    fun `pause is not evidence`() {
        seedMargin(currentUrl, 1.2f)
        scheduler.evaluate(snapshot())
        advance(CdnAdaptiveScheduler.MIN_ELAPSED_MS + 1_000L)
        scheduler.evaluate(snapshot())
        starveTicks(4) // 饿累计 ~30s
        // 用户暂停（READY 且 playWhenReady=false → !active 且非 BUFFERING）：不置证据、不清零
        repeat(2) {
            advance(CdnAdaptiveScheduler.EVALUATE_INTERVAL_MS)
            scheduler.evaluate(snapshot(active = false, buffering = false))
        }
        // 恢复即健康：若有误置证据会立即 rotate
        reseedMargin(currentUrl, 2.8f)
        advance(CdnAdaptiveScheduler.EVALUATE_INTERVAL_MS)
        scheduler.evaluate(snapshot(bufferedAheadMs = 30_000L))
        assertEquals("暂停不是打穿证据", 0, rotatedCount)
        // 回贴地：暂停前的 30s 仍在，再 6 tick 即满窗 rotate（证明暂停不清零）
        reseedMargin(currentUrl, 1.2f)
        starveTicks(6)
        assertEquals("暂停不清饿累计", 1, rotatedCount)
    }

    @Test
    fun `startup exemption still applies`() {
        seedMargin(currentUrl, 1.2f)
        scheduler.evaluate(snapshot()) // 会话登记
        // 起播 30s 豁免期内打穿：不采信
        advance(10_000L)
        scheduler.evaluate(snapshot(active = false, buffering = true))
        advance(10_000L)
        scheduler.evaluate(snapshot(active = false, buffering = true))
        // 恢复播放，仍在豁免期内
        advance(5_000L)
        scheduler.evaluate(snapshot())
        assertEquals("豁免期内不决策", 0, rotatedCount)
        // 豁免期打穿不算证据：贴地仍需完整累计满窗
        advance(CdnAdaptiveScheduler.MIN_ELAPSED_MS + 1_000L)
        scheduler.evaluate(snapshot())
        starveTicks(4) // 累计 ~30s
        assertEquals("豁免期内打穿无证据，不满窗不 rotate", 0, rotatedCount)
        starveTicks(6) // 30s + 30s = 60s
        assertEquals("满窗后正常 rotate", 1, rotatedCount)
    }
}
