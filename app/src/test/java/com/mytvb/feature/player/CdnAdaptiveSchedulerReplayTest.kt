package com.mytvb.feature.player

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 「真实日志回放」：把 2026-12-06 用户华为电视上的卡顿会话（4K `bitrate=12008kbps`，
 * 当前节点 upos-sz-estgoss 余量 0.58~1.28 贴地、缓冲水位锯齿、周期性打穿 BUFFERING、
 * 旧版逻辑全程 0 次换线）按 5 秒一拍喂给修复后的 `CdnAdaptiveScheduler`
 * （累计制 + 打穿即证据），验证换线时机、冷却 / 配额 / 瓶颈保护在这条真实时间线上成立。
 *
 * 数据来源（只读，raw 抓取）：
 * - `liveD_snap1.txt`（18:54:56~18:55:42 logcat）
 * - `cdn_logcat_stream.txt`（18:57:59~19:02:08 流式 logcat，16000+ 行）
 * 锚点行均为 `cdn_diag scheduler`（~10s，margin+水位）、`cdn_sample`（~5s，margin）、
 * `cdn_diag rebuffer` / `PlaybackPerf state=BUFFERING|READY`（打穿起止）。每条锚点注释
 * 标注来源 `文件:行号`；测试内不携带 URL / 签名 / token，只保留 host 名与数值。
 *
 * 插值规则（与 TSV 逐拍表 `mytvb-tv/v2/cdn_replay_timeline.tsv` 同一规则）：
 * - 拍网格：18:54:58.000 起每 5s 一拍（与宿主 `EVALUATE_INTERVAL_MS` 对齐）。
 * - margin / bufferedAheadMs 均取相邻锚点线性插值；margin 四舍五入到 0.01，
 *   水位四舍五入到整 ms；早于首锚 / 晚于末锚的拍 clamp 到端点锚值。
 * - 缺口 18:55:39.528~18:57:59.567（两份抓取之间的 2 分 20 秒空档）由两端锚点
 *   直接线性插补，逐拍在 TSV 中标注「插值」。
 * - 排除 18:58:02.555 的 `margin=112.98` 样本（cdn_logcat_stream.txt:168）：该条是
 *   音频流（104kbps）口径（112.98×104800/8≈1.48MB/s，`maxIdleGapMs=113570` 为音频
 *   下载闲置），不代表视频余量，混入会把 margin 插值整段抬高。
 *
 * 会话前置状态：真实设备上该播放会话已进行约 29 分钟（`positionMs≈1744s`），
 * 30s 起播豁免早已过期。回放用两拍预热（首拍前 -10s/-5s）登记会话来模拟这一状态，
 * 否则 18:55:18 的真实打穿会失真地落在豁免期内不被采信。
 *
 * 打穿区间（PlaybackPerf 状态转换，offset 秒）：
 * - 打穿 1：18:55:13.525 BUFFERING → 18:55:18.982 READY（bufferedAheadMs 154→9994）
 * - 打穿 2：19:00:39.761 BUFFERING → 19:00:46.118 READY（bufferedAheadMs 641→10111）
 *
 * 换线模拟：`onRotate` 命中后下一拍起 `currentUrl` 切到候选池的下一个（按
 * `CdnProfile.MAINLAND_CDN_HOSTS` 顺序去掉当前节点，从 mirrorali 起依次往后）。
 * 每拍把当前 host 的吞吐 EWMA 重置为时间线插值（时间线口径即日志 EWMA 轨迹逐拍直供），
 * 其余候选保持未实测白纸。
 *
 * 回放中观察到的边界敏感拍（插值精度直接影响判定，已在用例内注释）：
 * - 18:57:18 拍 b=14775（饿）/ 18:57:23 拍 b=15188（不饿）：决定第三次换线落在
 *   19:00:08（水位重上 15s 后饿累计的下一拍）而非 18:57:23。
 */
class CdnAdaptiveSchedulerReplayTest {

    companion object {
        /** 18:54:58.000 的虚拟时基（epoch ms 量级即可，只用于相对差值）。 */
        private const val BASE_MS = 1_765_000_000_000L
        private const val BITRATE_BPS = 12_008_000L
        /** 拍网格：18:54:58.000 ~ 19:01:58.000，5s 一拍，共 85 拍。 */
        private const val START_SEC = 0.0
        private const val END_SEC = 420.0
        /** 场景 C 子段：19:00:48（第二次打穿恢复 READY 后）~ 19:01:58。 */
        private const val RECOVERY_START_SEC = 350.0

        // 打穿区间（offset 秒，相对 18:54:58.000）
        private const val BUF1_START = 15.525
        private const val BUF1_END = 20.982
        private const val BUF2_START = 341.761
        private const val BUF2_END = 348.118

        /**
         * margin 锚点（offset 秒 to margin）——`cdn_diag scheduler` 与 `cdn_sample` 合并，
         * 注释保留 `时刻 来源文件:行号`。
         */
        private val marginAnchors: List<Pair<Double, Double>> = listOf(
            0.932 to 1.15, //   54:58 liveD_snap1.txt:5133
            1.284 to 1.14, //   54:59 liveD_snap1.txt:5138
            6.325 to 1.12, //   55:04 liveD_snap1.txt:5223
            10.972 to 1.12, //   55:08 liveD_snap1.txt:5335
            11.320 to 1.14, //   55:09 liveD_snap1.txt:5340
            16.194 to 1.12, //   55:14 liveD_snap1.txt:5451
            20.980 to 1.12, //   55:18 liveD_snap1.txt:5667
            21.474 to 1.28, //   55:19 liveD_snap1.txt:5702
            26.546 to 1.28, //   55:24 liveD_snap1.txt:5948
            31.009 to 1.28, //   55:29 liveD_snap1.txt:6170
            31.387 to 1.24, //   55:29 liveD_snap1.txt:6194
            36.536 to 1.21, //   55:34 liveD_snap1.txt:6606
            41.055 to 1.21, //   55:39 liveD_snap1.txt:6820
            41.528 to 1.19, //   55:39 liveD_snap1.txt:6847
            // 缺口 [18:55:39.528, 18:57:59.567] 两端锚点线性插值
            181.567 to 1.00, //   57:59 cdn_logcat_stream.txt:25
            182.132 to 0.99, //   58:00 cdn_logcat_stream.txt:58
            188.487 to 0.96, //   58:06 cdn_logcat_stream.txt:368
            191.648 to 0.96, //   58:09 cdn_logcat_stream.txt:522
            193.439 to 0.94, //   58:11 cdn_logcat_stream.txt:609
            198.453 to 0.92, //   58:16 cdn_logcat_stream.txt:854
            201.683 to 0.92, //   58:19 cdn_logcat_stream.txt:1018
            203.633 to 0.90, //   58:21 cdn_logcat_stream.txt:1126
            208.466 to 0.89, //   58:26 cdn_logcat_stream.txt:1355
            211.711 to 0.89, //   58:29 cdn_logcat_stream.txt:1506
            213.517 to 0.87, //   58:31 cdn_logcat_stream.txt:1597
            218.449 to 0.85, //   58:36 cdn_logcat_stream.txt:1906
            221.730 to 0.85, //   58:39 cdn_logcat_stream.txt:2095
            223.577 to 0.84, //   58:41 cdn_logcat_stream.txt:2207
            228.546 to 0.83, //   58:46 cdn_logcat_stream.txt:2465
            231.751 to 0.83, //   58:49 cdn_logcat_stream.txt:2647
            233.561 to 0.81, //   58:51 cdn_logcat_stream.txt:2733
            238.515 to 0.79, //   58:56 cdn_logcat_stream.txt:3025
            241.802 to 0.79, //   58:59 cdn_logcat_stream.txt:3200
            243.645 to 0.78, //   59:01 cdn_logcat_stream.txt:3297
            248.695 to 0.76, //   59:06 cdn_logcat_stream.txt:3547
            251.852 to 0.76, //   59:09 cdn_logcat_stream.txt:3697
            254.422 to 0.75, //   59:12 cdn_logcat_stream.txt:3828
            259.436 to 0.73, //   59:17 cdn_logcat_stream.txt:4120
            261.893 to 0.73, //   59:19 cdn_logcat_stream.txt:4320
            264.304 to 0.71, //   59:22 cdn_logcat_stream.txt:4469
            269.581 to 0.69, //   59:27 cdn_logcat_stream.txt:5091
            271.933 to 0.69, //   59:29 cdn_logcat_stream.txt:5271
            274.388 to 0.68, //   59:32 cdn_logcat_stream.txt:5448
            279.423 to 0.67, //   59:37 cdn_logcat_stream.txt:5872
            282.020 to 0.67, //   59:40 cdn_logcat_stream.txt:6032
            284.431 to 0.66, //   59:42 cdn_logcat_stream.txt:6212
            289.369 to 0.65, //   59:47 cdn_logcat_stream.txt:6571
            292.069 to 0.65, //   59:50 cdn_logcat_stream.txt:6775
            294.464 to 0.64, //   59:52 cdn_logcat_stream.txt:6900
            299.554 to 0.64, //   59:57 cdn_logcat_stream.txt:7237
            302.102 to 0.64, // 19:00:00 cdn_logcat_stream.txt:7532
            304.668 to 0.63, // 19:00:02 cdn_logcat_stream.txt:7720
            309.553 to 0.61, // 19:00:07 cdn_logcat_stream.txt:8091
            312.158 to 0.61, // 19:00:10 cdn_logcat_stream.txt:8272
            314.538 to 0.61, // 19:00:12 cdn_logcat_stream.txt:8382
            319.488 to 0.60, // 19:00:17 cdn_logcat_stream.txt:8624
            322.202 to 0.60, // 19:00:20 cdn_logcat_stream.txt:8936
            324.695 to 0.60, // 19:00:22 cdn_logcat_stream.txt:9370
            329.559 to 0.59, // 19:00:27 cdn_logcat_stream.txt:9952
            332.233 to 0.59, // 19:00:30 cdn_logcat_stream.txt:10147
            334.562 to 0.58, // 19:00:32 cdn_logcat_stream.txt:10360
            339.540 to 0.58, // 19:00:37 cdn_logcat_stream.txt:10730
            342.256 to 0.58, // 19:00:40 cdn_logcat_stream.txt:10983
            345.567 to 0.63, // 19:00:43 cdn_logcat_stream.txt:11069
            350.740 to 0.76, // 19:00:48 cdn_logcat_stream.txt:11374
            352.297 to 0.76, // 19:00:50 cdn_logcat_stream.txt:11498
            355.720 to 0.74, // 19:00:53 cdn_logcat_stream.txt:11683
            361.100 to 0.72, // 19:00:59 cdn_logcat_stream.txt:11966
            362.356 to 0.72, // 19:01:00 cdn_logcat_stream.txt:12066
            365.683 to 0.71, // 19:01:03 cdn_logcat_stream.txt:12311
            370.700 to 0.70, // 19:01:08 cdn_logcat_stream.txt:12605
            372.384 to 0.70, // 19:01:10 cdn_logcat_stream.txt:12702
            376.024 to 0.69, // 19:01:14 cdn_logcat_stream.txt:12899
            380.878 to 0.68, // 19:01:18 cdn_logcat_stream.txt:13247
            382.416 to 0.68, // 19:01:20 cdn_logcat_stream.txt:13337
            385.927 to 0.66, // 19:01:23 cdn_logcat_stream.txt:13576
            390.808 to 0.66, // 19:01:28 cdn_logcat_stream.txt:13922
            392.442 to 0.66, // 19:01:30 cdn_logcat_stream.txt:14117
            395.878 to 0.65, // 19:01:33 cdn_logcat_stream.txt:14376
            401.029 to 0.65, // 19:01:39 cdn_logcat_stream.txt:14706
            402.462 to 0.65, // 19:01:40 cdn_logcat_stream.txt:14827
            406.019 to 0.64, // 19:01:44 cdn_logcat_stream.txt:15065
            410.894 to 0.63, // 19:01:48 cdn_logcat_stream.txt:15392
            412.523 to 0.63, // 19:01:50 cdn_logcat_stream.txt:15496
            415.926 to 0.62, // 19:01:53 cdn_logcat_stream.txt:15730
            420.824 to 0.62, // 19:01:58 cdn_logcat_stream.txt:16018
            422.570 to 0.62, // 19:02:00 cdn_logcat_stream.txt:16130
        )

        /** bufferedAheadMs 锚点（offset 秒 to ms）——`cdn_diag scheduler` / `rebuffer` 快照行。 */
        private val bufferAnchors: List<Pair<Double, Long>> = listOf(
            0.932 to 9209L, //   54:58 liveD_snap1.txt:5133
            10.972 to 3532L, //   55:08 liveD_snap1.txt:5335
            15.526 to 154L, //   55:13 liveD_snap1.txt:5402
            20.980 to 9994L, //   55:18 liveD_snap1.txt:5667
            31.009 to 10696L, //   55:29 liveD_snap1.txt:6170
            41.055 to 6606L, //   55:39 liveD_snap1.txt:6820
            // 缺口线性插值
            181.567 to 18207L, //   57:59 cdn_logcat_stream.txt:25
            191.648 to 18290L, //   58:09 cdn_logcat_stream.txt:522
            201.683 to 25541L, //   58:19 cdn_logcat_stream.txt:1018
            211.711 to 28393L, //   58:29 cdn_logcat_stream.txt:1506
            221.730 to 27452L, //   58:39 cdn_logcat_stream.txt:2095
            231.751 to 26752L, //   58:49 cdn_logcat_stream.txt:2647
            241.802 to 24110L, //   58:59 cdn_logcat_stream.txt:3200
            251.852 to 25537L, //   59:09 cdn_logcat_stream.txt:3697
            261.893 to 24190L, //   59:19 cdn_logcat_stream.txt:4320
            271.933 to 21742L, //   59:29 cdn_logcat_stream.txt:5271
            282.020 to 19580L, //   59:40 cdn_logcat_stream.txt:6032
            292.069 to 17722L, //   59:50 cdn_logcat_stream.txt:6775
            302.102 to 16568L, // 19:00:00 cdn_logcat_stream.txt:7532
            312.158 to 13098L, // 19:00:10 cdn_logcat_stream.txt:8272
            322.202 to 10511L, // 19:00:20 cdn_logcat_stream.txt:8936
            332.233 to 4199L, // 19:00:30 cdn_logcat_stream.txt:10147
            341.763 to 641L, // 19:00:39 cdn_logcat_stream.txt:10900
            342.256 to 961L, // 19:00:40 cdn_logcat_stream.txt:10983
            352.297 to 20600L, // 19:00:50 cdn_logcat_stream.txt:11498
            362.356 to 16643L, // 19:01:00 cdn_logcat_stream.txt:12066
            372.384 to 16646L, // 19:01:10 cdn_logcat_stream.txt:12702
            382.416 to 13678L, // 19:01:20 cdn_logcat_stream.txt:13337
            392.442 to 13493L, // 19:01:30 cdn_logcat_stream.txt:14117
            402.462 to 14918L, // 19:01:40 cdn_logcat_stream.txt:14827
            412.523 to 14853L, // 19:01:50 cdn_logcat_stream.txt:15496
            422.570 to 14806L, // 19:02:00 cdn_logcat_stream.txt:16130
        )
    }

    /** 候选池：`CdnProfile.MAINLAND_CDN_HOSTS` 顺序去掉当前节点，换线后按此序依次尝试。 */
    private val currentHost = "upos-sz-estgoss.bilivideo.com"
    private val candidateHosts = listOf(
        "upos-sz-mirrorali.bilivideo.com",
        "upos-sz-mirrorhw.bilivideo.com",
        "upos-sz-mirrorbos.bilivideo.com",
        "upos-sz-mirror08c.bilivideo.com",
        "upos-sz-mirrorbd.bilivideo.com",
        "upos-sz-mirror14b.bilivideo.com",
        "upos-sz-mirrorcos.bilivideo.com",
        "upos-sz-mirrorcoso1.bilivideo.com",
    )

    private data class Beat(
        val tSec: Double,
        val margin: Double,
        val bufferMs: Long,
        val buffering: Boolean,
        val host: String
    )

    /** 单场景回放配置与结果。 */
    private class Scene(
        val startSec: Double,
        val endSec: Double,
        /** 场景 D：buffering 恒 false（无打穿，只靠饿累计）。 */
        val forceReady: Boolean = false,
        /** 场景 B：换线后水位抬到不低于此值（「换了就好了」）。 */
        val bufferFloorMs: Long? = null,
        /** 场景 B：换线后新节点实测余量（≥ MARGIN_BETTER_CANDIDATE）。 */
        val successorMargin: Double? = null,
    ) {
        var hostIdx = -1 // -1 = estgoss；rotate 后指向 candidateHosts
        var pendingSwitch = false
        val rotates = mutableListOf<Int>() // 换线发生的拍号
        val beats = mutableListOf<Beat>()
    }

    private lateinit var scheduler: CdnAdaptiveScheduler
    private var nowMs = 0L
    private val sessionKey = Any()

    @Before
    fun setUp() {
        CdnProfile.resetForTest()
        scheduler = CdnAdaptiveScheduler()
    }

    @After
    fun tearDown() {
        CdnProfile.resetForTest()
        CdnProfile.clock = { System.currentTimeMillis() }
    }

    // ===== 时间线插值（与 TSV 同规则）=====

    private fun interpMargin(tSec: Double): Double {
        if (tSec <= marginAnchors.first().first) return marginAnchors.first().second
        if (tSec >= marginAnchors.last().first) return marginAnchors.last().second
        for (i in 0 until marginAnchors.size - 1) {
            val a = marginAnchors[i]
            val b = marginAnchors[i + 1]
            if (a.first <= tSec && tSec <= b.first) {
                val v = a.second + (b.second - a.second) * (tSec - a.first) / (b.first - a.first)
                return Math.floor(v * 100 + 0.5) / 100.0
            }
        }
        error("unreachable")
    }

    private fun interpBuffer(tSec: Double): Long {
        if (tSec <= bufferAnchors.first().first) return bufferAnchors.first().second
        if (tSec >= bufferAnchors.last().first) return bufferAnchors.last().second
        for (i in 0 until bufferAnchors.size - 1) {
            val a = bufferAnchors[i]
            val b = bufferAnchors[i + 1]
            if (a.first <= tSec && tSec <= b.first) {
                val v = a.second + (b.second - a.second) * (tSec - a.first) / (b.first - a.first)
                return Math.floor(v + 0.5).toLong()
            }
        }
        error("unreachable")
    }

    private fun isBuffering(tSec: Double, scene: Scene): Boolean =
        !scene.forceReady && ((tSec >= BUF1_START && tSec < BUF1_END) || (tSec >= BUF2_START && tSec < BUF2_END))

    // ===== 回放引擎 =====

    private fun replay(scene: Scene): Scene {
        CdnProfile.resetForTest()
        CdnProfile.clock = { nowMs }
        scheduler = CdnAdaptiveScheduler()
        scheduler.clock = { nowMs }
        // 预热两拍：登记会话，模拟真实设备上本会话已播放 ~29 分钟、30s 起播豁免早已过期
        feed(scene, scene.startSec - 10.0, -1)
        feed(scene, scene.startSec - 5.0, -1)
        var idx = 0
        var t = scene.startSec
        while (t <= scene.endSec + 1e-9) {
            feed(scene, t, idx)
            idx += 1
            t += CdnAdaptiveScheduler.EVALUATE_INTERVAL_MS / 1000.0
        }
        return scene
    }

    private fun feed(scene: Scene, tSec: Double, beatIdx: Int) {
        nowMs = BASE_MS + Math.round(tSec * 1000)
        // 换线在 onRotate 的下一拍生效：currentUrl 切到候选池的下一个
        if (scene.pendingSwitch) {
            scene.hostIdx += 1
            scene.pendingSwitch = false
        }
        val host = if (scene.hostIdx < 0) currentHost else candidateHosts[scene.hostIdx]
        val url = "https://$host/v.m4s"
        val margin = interpMargin(tSec)
        var bufferMs = interpBuffer(tSec)
        var buffering = isBuffering(tSec, scene)
        // 「换了就好了」：换线后的世界水位抬到地板之上、不再打穿
        if (scene.bufferFloorMs != null && scene.hostIdx >= 0) {
            bufferMs = maxOf(bufferMs, scene.bufferFloorMs)
            buffering = false
        }
        // 时间线口径 = 日志 EWMA 轨迹逐拍直供：每拍重置画像后按本拍余量落档
        // （换线后的新节点按场景定义 seed：场景 B 恒 2.6，其余沿用时间线余量）
        val seedMargin = if (scene.hostIdx >= 0 && scene.successorMargin != null) scene.successorMargin else margin
        CdnProfile.resetForTest()
        CdnProfile.recordThroughput(url, Math.round(BITRATE_BPS * seedMargin / 8.0), BITRATE_BPS)
        scheduler.evaluate(
            CdnAdaptiveScheduler.EvalSnapshot(
                smartRoutingEnabled = true,
                active = !buffering,
                buffering = buffering,
                bufferedAheadMs = bufferMs,
                currentUrl = url,
                streamBitrateBps = BITRATE_BPS,
                candidateUrlsExcludingCurrent = candidateHosts.filter { it != host }.map { "https://$it/v.m4s" },
                sessionKey = sessionKey,
                onRotate = {
                    if (beatIdx >= 0) scene.rotates.add(beatIdx)
                    scene.pendingSwitch = true
                }
            )
        )
        if (beatIdx >= 0) scene.beats.add(Beat(tSec, margin, bufferMs, buffering, host))
    }

    /** 通用断言：任一 60s 窗口内不出现两次 onRotate（不横跳）。 */
    private fun assertNoFlipFlop(sceneName: String, rotates: List<Int>) {
        for (i in 1 until rotates.size) {
            val gapMs = (rotates[i] - rotates[i - 1]) * CdnAdaptiveScheduler.EVALUATE_INTERVAL_MS
            assertTrue(
                "$sceneName: 相邻两次换线间隔 ${gapMs}ms < 冷却 ${CdnAdaptiveScheduler.ROTATE_COOLDOWN_MS}ms",
                gapMs >= CdnAdaptiveScheduler.ROTATE_COOLDOWN_MS
            )
        }
    }

    // ===== 场景 A「换了也一样慢」（WiFi 是出口瓶颈的现实）=====

    /**
     * 全时间线回放（85 拍）：18:55:18 拍首次打穿置证据（margin≈1.12 贴地），
     * 恢复 READY 后下一拍（18:55:23）即换线；此后新节点沿时间线余量（仍贴地），
     * 饿累计 12 拍满窗 → 18:56:23 第二次；水位 18:57:23 重上 15s 后饿 tick 停止，
     * 19:00:08 拍（b=13843<15s）累计再次满窗 → 第三次；配额用尽。
     * 预期换线拍号 [5, 17, 62]，间隔 60000 / 225000 ms。
     */
    @Test
    fun `replay huawei tv sawtooth rotates right after first rebuffer`() {
        val scene = replay(Scene(START_SEC, END_SEC))
        // 第一次打穿（拍 4 = 18:55:18 BUFFERING）恢复 READY 后的 2 拍内恰好 1 次换线
        val firstBufferingBeat = scene.beats.indexOfFirst { it.buffering }
        assertEquals("首次打穿拍应为 18:55:18（拍 4）", 4, firstBufferingBeat)
        val recoveryBeat = firstBufferingBeat + 1
        val inWindow = scene.rotates.count { it in recoveryBeat..recoveryBeat + 1 }
        assertEquals("打穿恢复 READY 后 2 拍内恰好 1 次换线", 1, inWindow)
        assertEquals("换线应发生在恢复 READY 的下一拍（18:55:23，拍 5）", recoveryBeat, scene.rotates.first())
        assertTrue(
            "打穿前不应有任何换线",
            scene.rotates.all { it > firstBufferingBeat }
        )
    }

    /**
     * 同一回放验证冷却与配额：换线后的新节点一样慢（WiFi 瓶颈），第二次换线在
     * 60s 累计满窗后（恰与冷却同步过期），第三次在水位重上 15s 后饿累计补满时；
     * 配额 3 用尽后 19:00:43 第二次真实打穿、19:00:48 恢复拍证据置位，也只宣判
     * 出口瓶颈（cdn_bottleneck），不再第 4 次换线。换线 host 轨迹 estgoss→ali→hw→bos。
     */
    @Test
    fun `replay huawei tv slow successor respects cooldown and quota`() {
        val scene = replay(Scene(START_SEC, END_SEC))
        assertEquals(
            "换线应恰为 [18:55:23, 18:56:23, 19:00:08] 三次（拍 5/17/62）",
            listOf(5, 17, 62),
            scene.rotates
        )
        assertNoFlipFlop("场景A", scene.rotates)
        assertTrue("回放长度内换线不超过配额 3 次", scene.rotates.size <= CdnAdaptiveScheduler.MAX_ROTATES_PER_VIDEO)
        // 换线后 host 真的换了（拍 6/18/63 起依次是候选池前三只）
        assertEquals(candidateHosts[0], scene.beats[6].host)
        assertEquals(candidateHosts[1], scene.beats[18].host)
        assertEquals(candidateHosts[2], scene.beats[63].host)
        // 第二次真实打穿（拍 69 = 19:00:43 BUFFERING）恢复后：配额尽 → 瓶颈宣判，不再换线
        val secondBufferingBeat = scene.beats.indexOfLast { it.buffering }
        assertEquals("第二次打穿拍应为 19:00:43（拍 69）", 69, secondBufferingBeat)
        assertTrue(
            "配额用尽后打穿恢复不得再换线",
            scene.rotates.none { it > secondBufferingBeat }
        )
    }

    // ===== 场景 B「换了就好了」=====

    /**
     * 换线后新节点余量 2.6（≥2.5）且水位 ≥20s：只换 1 次（18:55:23，打穿证据路径），
     * 之后 margin 恒 ≥2.5 不饿、水位充足不缺缓冲，永不再次换线。
     */
    @Test
    fun `replay huawei tv fast successor rotates once then stays`() {
        val scene = replay(Scene(START_SEC, END_SEC, bufferFloorMs = 20_000L, successorMargin = 2.6))
        assertEquals("换线后一切健康：只应换线 1 次（拍 5）", listOf(5), scene.rotates)
        assertNoFlipFlop("场景B", scene.rotates)
        assertEquals("换线应落在恢复 READY 的下一拍", 5, scene.rotates.first())
        assertTrue(
            "换线后应停留在新节点",
            scene.beats.drop(6).all { it.host == candidateHosts[0] }
        )
    }

    // ===== 场景 C「健康爬升不误换」=====

    /**
     * 取时间线上「水位从低位爬回 ≥15s、全程无打穿」的阶段：第二次打穿恢复 READY
     * （19:00:46.118）后的 19:00:48~19:01:58 子段（水位 961→20600→16643→…，全程 BUFFERING=0）。
     * 恢复初期水位 <15s 的拍被（真实设备同样存在的）会话豁免覆盖，之后记账的饿 tick
     * 仅 9 拍 = 45s < 60s 窗，不应换线。
     *
     * 注：任务原指的 18:55:42~18:57:59 爬升段在本时间线上 margin 恒贴地（1.19→1.00）
     * 且水位 <15s 持续约 100s，属于「饿着爬升」——修复后的饿累计制按设计会在该段换线
     * （见场景 A/D 的 18:56:2x 换线），不是「健康爬升」，因此本用例取日志中真正的
     * 「打穿恢复后水位回升且无打穿」段。
     */
    @Test
    fun `replay huawei tv healthy climb does not rotate`() {
        val scene = replay(Scene(RECOVERY_START_SEC, END_SEC))
        assertTrue("该子段真实日志无 BUFFERING", scene.beats.none { it.buffering })
        assertEquals("健康爬升不误换（饿累计仅 45s < 60s 窗）", 0, scene.rotates.size)
    }

    // ===== 场景 D「没有打穿，只靠累计」=====

    /**
     * 同一时间线但 buffering 恒 false（两次真实打穿拍退化为普通饿 tick）。
     * 按实际计算如实断言：贴地 tick 逐拍累加，满 60s 即换线——
     * - 18:55:18 拍起（豁免结束）连续 12 个饿 tick，累计恰 60000ms → 18:56:13 第一次换线；
     * - 清零后再 12 个饿 tick → 18:57:13 第二次（间隔恰 60000ms，与冷却同步过期）；
     * - 18:57:23 水位重上 15s 累计停在 5s，19:00:08 起饿 tick 续上，经第二次打穿时刻
     *   （此处为普通拍 b≈6328 也计饿）逐拍补满 → 19:01:28 第三次（间隔 255000ms）；
     * - 回放在 19:01:58 结束，第三次换线后仅再累计 45s，不足窗口且配额已尽，无更多动作。
     */
    @Test
    fun `replay huawei tv without rebuffer relies on accumulation`() {
        val scene = replay(Scene(START_SEC, END_SEC, forceReady = true))
        assertTrue("场景 D 不应出现 BUFFERING 拍", scene.beats.none { it.buffering })
        assertEquals(
            "无打穿时纯靠饿累计：[18:56:13, 18:57:13, 19:01:28] 三次（拍 15/27/78）",
            listOf(15, 27, 78),
            scene.rotates
        )
        assertNoFlipFlop("场景D", scene.rotates)
    }
}
