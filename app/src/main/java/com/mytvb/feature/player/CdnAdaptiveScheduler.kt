package com.mytvb.feature.player

import android.os.SystemClock
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.Player
import com.mytvb.core.common.log.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * CDN 预测性调度决策器：播放中持续评估「吞吐余量 = 吞吐EWMA / 当前流码率」，
 * 长期喂不饱且存在更优候选时，在缓冲耗尽**前**指挥执行层无缝换线（rotate），
 * 不等打穿后由三判据救援兜底（issue#114 场景的前置防线）。
 *
 * 触发主动换线（饿累计制，带滞回防抖）：
 * - 智能选线开、播放中（READY 且 playWhenReady）、起播 >30s（缓冲冲刺期样本失真豁免）；
 * - 饿累计 ≥ [SUSTAIN_MS]：margin < [CdnProfile.MARGIN_STARVING] 且缓冲前方 < [BUFFERED_AHEAD_GATE_MS]
 *   的 tick 按间隔累加；零星的健康 tick 不清账，只有持续健康（margin ≥
 *   [MARGIN_BETTER_CANDIDATE] 且水位 ≥ 门限）满一个窗口才推翻重算。
 *   早期的单段连续制在低余量稳态下是死锁：缓冲恢复水位 ~10s 起步，跌穿 15s 水位门必然
 *   打穿 BUFFERING（快照 !active 即清零），水位回 15s 以上也清零——60s 单段永远凑不满，
 *   全程 0 次换线。锯齿波里的饿 tick 逐拍记账，凑满即决策。
 * - 打穿即证据：低余量稳态下 BUFFERING 打穿本身就是余量不足的铁证（IDLE/ENDED/用户暂停
 *   不算），置位后饿累计直接视为满窗，下一拍即换线，不等下一轮 60s；
 * - 存在更优候选：margin ≥ [MARGIN_BETTER_CANDIDATE] 或无吞吐记录白纸；
 * - 距上次 rotate ≥ [ROTATE_COOLDOWN_MS]，本视频 rotate < [MAX_ROTATES_PER_VIDEO]。
 *
 * 用尽配额或全池候选皆贴地 → 宣判出口瓶颈（cdn_bottleneck），本轮不再折腾，
 * 三判据救援链仍可用。贴地 host 落档 starvedBitrateBps（跨视频沉底，滞回解禁）。
 *
 * 纯逻辑类：状态快照由宿主（VideoPlayerFragment/PlayerActivity）喂入，rotate 经
 * [EvalSnapshot.onRotate] 回调执行——决策核心不触碰 ExoPlayer/Uri，JVM 单测直接覆盖。
 */
internal class CdnAdaptiveScheduler {

    /**
     * @param sessionKey 会话标识（切集/换画质重建后变化）：变化即自动重置饿累计与配额
     * @param buffering 当前是否 BUFFERING（仅 !active 时用于「打穿即证据」判定；
     *   IDLE/ENDED/用户暂停的 !active 不算打穿）
     * @param onRotate 决策命中时回调（宿主调 VideoPlayerCdnFailoverState.requestRotate）
     */
    data class EvalSnapshot(
        val smartRoutingEnabled: Boolean,
        val active: Boolean,
        val buffering: Boolean = false,
        val bufferedAheadMs: Long,
        val currentUrl: String?,
        val streamBitrateBps: Long,
        val candidateUrlsExcludingCurrent: List<String>,
        val sessionKey: Any?,
        val onRotate: () -> Unit
    )

    companion object {
        // 贴地判定阈值（单一来源）：CdnProfile.MARGIN_STARVING——吞吐/码率余量低于此值
        // 视为喂不饱；排序口径的余量沉底档同源共用，防两处口径漂移。
        // 更优候选门槛：margin 达标或无吞吐记录（白纸允许尝试）。
        internal const val MARGIN_BETTER_CANDIDATE = 2.5f
        // 饿累计窗口：贴地 tick 逐拍累加，零星健康 tick 不清账，60s ≈ 12 个 5s tick。
        internal const val SUSTAIN_MS = 60_000L
        // 起播豁免：缓冲冲刺期吞吐样本失真（一次性全速下载不代表稳态供给）。
        internal const val MIN_ELAPSED_MS = 30_000L
        // 缓冲水位门：缓冲前方高于此值说明还攒得动，不折腾；低于此值时 rotate 的
        // 一次建连（~200ms）也被缓冲盖住，播放无感。
        internal const val BUFFERED_AHEAD_GATE_MS = 15_000L
        internal const val ROTATE_COOLDOWN_MS = 60_000L
        // 每会话换线配额：扩池后大陆池有 8+ 个候选，2 次常在首两只烂候选上耗尽，
        // 3 次给余量贴地的会话多一次换到真快节点的机会；用尽仍贴地 → bottleneck 兜底。
        internal const val MAX_ROTATES_PER_VIDEO = 3
        /** 宿主 tick 周期：与吞吐样本粒度（~5s/条）对齐。 */
        internal const val EVALUATE_INTERVAL_MS = 5_000L
        private const val DECISION_LOG_INTERVAL_MS = 10_000L
        private const val TAG = "PlaybackCdn"
    }

    /** 时间源注入：单测冻结时间验证持续窗口/冷却。 */
    @Volatile
    internal var clock: () -> Long = System::currentTimeMillis

    private var sessionStartedAtMs = -1L
    private var lastSessionKey: Any? = Any() // 初值占位：首帧快照即视为新会话
    private var lastRotateAtMs = -1L
    private var rotateCount = 0
    private var bottleneckDeclared = false
    private var lastDecisionLogAtMs = -1L

    // ===== 饿累计制观察状态（v2.1.37 起取代单段连续 starvedSinceMs）=====
    /** 贴地 tick 逐拍累加的饿时长；零星健康 tick 不清账，持续健康满窗才推翻。 */
    private var starvedAccumMs = 0L
    /** 持续健康（margin ≥ 2.5 且水位 ≥ 门限）累计，满窗推翻饿累计。 */
    private var healthyAccumMs = 0L
    /** 打穿即证据：BUFFERING 且余量贴地的铁证，置位后饿累计视为满窗。 */
    private var rebufferEvidence = false
    /** 上一 tick 时刻：tick 间隔计账用（间隔夹在 [0, 2×tick] 防时钟跳变）。 */
    private var lastTickAtMs = -1L
    /** 上一快照是否 BUFFERING：同一轮 BUFFERING 事件只采一次证据。 */
    private var lastSnapshotBuffering = false

    /** 单测隔离。 */
    internal fun resetForTest() {
        sessionStartedAtMs = -1L
        lastSessionKey = Any()
        lastRotateAtMs = -1L
        rotateCount = 0
        bottleneckDeclared = false
        lastDecisionLogAtMs = -1L
        resetTracking()
        lastTickAtMs = -1L
        lastSnapshotBuffering = false
    }

    fun evaluate(snapshot: EvalSnapshot) {
        val nowMs = clock()
        if (snapshot.sessionKey !== lastSessionKey) {
            // 切集/换画质重建产生新 state：重置饿累计、证据与配额（出口瓶颈结论不跨视频）
            lastSessionKey = snapshot.sessionKey
            sessionStartedAtMs = nowMs
            lastRotateAtMs = -1L
            rotateCount = 0
            bottleneckDeclared = false
            resetTracking()
            lastTickAtMs = -1L
            lastSnapshotBuffering = false
        }
        val prevTickMs = lastTickAtMs
        val prevBuffering = lastSnapshotBuffering
        lastTickAtMs = nowMs
        lastSnapshotBuffering = snapshot.buffering
        val url = snapshot.currentUrl
        if (!snapshot.smartRoutingEnabled || url.isNullOrBlank()) {
            resetTracking()
            return
        }
        if (!snapshot.active) {
            // 打穿即证据：BUFFERING 打穿是「余量喂不饱」的铁证，不清零累计，采信后
            // 饿累计直接视为满窗，恢复播放的下一拍即换线。IDLE/ENDED/用户暂停不算打穿。
            if (snapshot.buffering && !prevBuffering &&
                sessionStartedAtMs >= 0L && nowMs - sessionStartedAtMs >= MIN_ELAPSED_MS
            ) {
                val margin = CdnProfile.margin(url, snapshot.streamBitrateBps)
                if (margin > 0f && margin < CdnProfile.MARGIN_STARVING) {
                    rebufferEvidence = true
                    AppLog.w(
                        TAG,
                        "cdn_starve_evidence host=${CdnProfile.extractHost(url)} accum=${starvedAccumMs}ms " +
                            "margin=${"%.2f".format(margin)}"
                    )
                }
            }
            return
        }
        if (sessionStartedAtMs < 0L || nowMs - sessionStartedAtMs < MIN_ELAPSED_MS) {
            resetTracking()
            return
        }
        val bitrate = snapshot.streamBitrateBps
        if (bitrate <= 0L) {
            // 无码率上下文不预测：绝对慢吞吐兜底仍由排序口径负责
            resetTracking()
            return
        }
        val margin = CdnProfile.margin(url, bitrate)
        if (margin < 0f) {
            // 吞吐白纸（新 host 或样本未攒够）：不预测，等实测沉淀
            resetTracking()
            return
        }

        // tick 间隔计账：夹在 [0, 2×tick] 防时钟跳变/长暂停夸大单拍贡献；
        // 无前序 tick 时按一个整 tick 计（防御路径，正常流首拍必先走会话登记）。
        val tickDeltaMs = if (prevTickMs < 0L) {
            EVALUATE_INTERVAL_MS
        } else {
            (nowMs - prevTickMs).coerceIn(0L, 2 * EVALUATE_INTERVAL_MS)
        }

        val starving = margin < CdnProfile.MARGIN_STARVING && snapshot.bufferedAheadMs < BUFFERED_AHEAD_GATE_MS
        if (starving) {
            // 贴地：逐拍记账；单段连续制凑不满的锯齿波靠累计制凑满
            starvedAccumMs += tickDeltaMs
            healthyAccumMs = 0L
        } else if (margin >= MARGIN_BETTER_CANDIDATE && snapshot.bufferedAheadMs >= BUFFERED_AHEAD_GATE_MS) {
            // 持续健康满窗才推翻饿累计：中间插一脚的健康 tick 不清账
            healthyAccumMs += tickDeltaMs
            if (healthyAccumMs >= SUSTAIN_MS) {
                starvedAccumMs = 0L
                rebufferEvidence = false
            }
        } else {
            // 半吊子健康（水位门/候选门不满足）不推进健康观察窗
            healthyAccumMs = 0L
        }
        if (rebufferEvidence) {
            starvedAccumMs = maxOf(starvedAccumMs, SUSTAIN_MS)
        }
        if (starvedAccumMs >= SUSTAIN_MS) {
            decideRotate(snapshot, url, bitrate, margin, nowMs)
        }
    }

    private fun decideRotate(
        snapshot: EvalSnapshot,
        url: String,
        bitrateBps: Long,
        margin: Float,
        nowMs: Long
    ) {
        if (nowMs - lastDecisionLogAtMs >= DECISION_LOG_INTERVAL_MS) {
            lastDecisionLogAtMs = nowMs
            AppLog.i(
                TAG,
                "cdn_margin_check host=${CdnProfile.extractHost(url)} margin=${"%.2f".format(margin)} " +
                    "bufferedAheadMs=${snapshot.bufferedAheadMs} accum=${starvedAccumMs}ms " +
                    "rotates=$rotateCount bottleneck=$bottleneckDeclared"
            )
        }
        if (bottleneckDeclared) {
            return
        }
        val betterExists = hasBetterCandidate(snapshot.candidateUrlsExcludingCurrent, bitrateBps)
        if (rotateCount >= MAX_ROTATES_PER_VIDEO || !betterExists) {
            // 配额用尽仍贴地，或全池候选皆贴地：出口瓶颈，换谁都一样，
            // 落档后停止主动换线（救援链仍可用），避免无意义的连接抖动。
            bottleneckDeclared = true
            CdnProfile.markStarved(url, bitrateBps)
            AppLog.w(
                TAG,
                "cdn_bottleneck bitrate=${bitrateBps / 1000}kbps margin=${"%.2f".format(margin)} " +
                    "reason=${if (betterExists) "rotate_exhausted" else "no_better_candidate"} " +
                    "candidates=${snapshot.candidateUrlsExcludingCurrent.size + 1}"
            )
            starvedAccumMs = 0L
            rebufferEvidence = false
            return
        }
        if (lastRotateAtMs > 0L && nowMs - lastRotateAtMs < ROTATE_COOLDOWN_MS) {
            return
        }
        CdnProfile.markStarved(url, bitrateBps)
        snapshot.onRotate()
        lastRotateAtMs = nowMs
        rotateCount += 1
        starvedAccumMs = 0L
        rebufferEvidence = false
        AppLog.w(
            TAG,
            "cdn_rotate_dispatch host=${CdnProfile.extractHost(url)} margin=${"%.2f".format(margin)} " +
                "bitrate=${bitrateBps / 1000}kbps rotate=$rotateCount/$MAX_ROTATES_PER_VIDEO"
        )
    }

    /** 更优候选：margin 达标，或无吞吐记录（白纸允许尝试——实测过的贴地候选不算）。 */
    private fun hasBetterCandidate(candidateUrls: List<String>, bitrateBps: Long): Boolean {
        if (candidateUrls.isEmpty()) return false
        return candidateUrls.any { candidate ->
            val ewma = CdnProfile.throughputEwmaBps(candidate)
            ewma < 0L || CdnProfile.margin(candidate, bitrateBps) >= MARGIN_BETTER_CANDIDATE
        }
    }

    /** 清空饿累计观察状态（无法判定的分支与决策命中后统一回白纸）。 */
    private fun resetTracking() {
        starvedAccumMs = 0L
        healthyAccumMs = 0L
        rebufferEvidence = false
    }
}

/**
 * [CdnAdaptiveScheduler] 的宿主接线（双宿主共用：VideoPlayerFragment 与 PlayerActivity）：
 * 5s tick 采集快照喂决策器。TV 宿主（PlayerActivity）与 Fragment 宿主是并行的两套
 * 播放 UI（MuMu/电视走 PlayerActivity，曾因只接 Fragment 导致决策静默不跑的实锤），
 * 状态源（player+viewModel）两宿主同名，provider 注入。
 */
internal class CdnAdaptiveSchedulerHost(
    private val lifecycleOwner: LifecycleOwner,
    private val playerProvider: () -> Player?,
    private val viewModelProvider: () -> VideoPlayerViewModel
) {
    private companion object {
        private const val TAG = "PlaybackCdn"
        private const val HEARTBEAT_LOG_INTERVAL_MS = 10_000L
    }

    private val scheduler = CdnAdaptiveScheduler()
    private var job: Job? = null
    private var lastHeartbeatLogAtMs = 0L

    fun start() {
        job?.cancel()
        job = lifecycleOwner.lifecycleScope.launch {
            while (isActive) {
                delay(CdnAdaptiveScheduler.EVALUATE_INTERVAL_MS)
                runCatching { evaluate() }
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    private fun evaluate() {
        val player = playerProvider() ?: return
        val videoState = viewModelProvider().primaryVideoCdnState() ?: return
        val currentUrl = videoState.currentHostUrl() ?: return
        logHeartbeat(player, videoState, currentUrl)
        scheduler.evaluate(
            CdnAdaptiveScheduler.EvalSnapshot(
                smartRoutingEnabled = CdnProfile.isEnabled(),
                active = player.playbackState == Player.STATE_READY && player.playWhenReady,
                buffering = player.playbackState == Player.STATE_BUFFERING,
                bufferedAheadMs = (player.bufferedPosition - player.currentPosition).coerceAtLeast(0L),
                currentUrl = currentUrl,
                streamBitrateBps = videoState.streamBitrateBps,
                candidateUrlsExcludingCurrent = videoState.candidateUrlsExcludingCurrentHost(),
                sessionKey = videoState,
                onRotate = { videoState.requestRotate() }
            )
        )
    }

    /**
     * 诊断心跳（10s 一条）：稳态下的吞吐余量、缓冲水位与加载状态轨迹。卡顿复盘时对照
     * 「cdn_diag rebuffer」前后几条，即可分清是余量不足（margin 长期贴地）、缓冲攒不起来
     * （bufferedAhead 长期低位），还是水位充足却掉 BUFFERING（与 CDN 无关）。
     */
    private fun logHeartbeat(player: Player, videoState: VideoPlayerCdnFailoverState, currentUrl: String) {
        val nowMs = SystemClock.elapsedRealtime()
        if (lastHeartbeatLogAtMs > 0L && nowMs - lastHeartbeatLogAtMs < HEARTBEAT_LOG_INTERVAL_MS) return
        lastHeartbeatLogAtMs = nowMs
        val bitrate = videoState.streamBitrateBps
        val margin = CdnProfile.margin(currentUrl, bitrate)
        AppLog.i(
            TAG,
            "cdn_diag scheduler host=${CdnProfile.extractHost(currentUrl)} bitrate=${bitrate / 1000}kbps " +
                "margin=${if (margin >= 0f) "%.2f".format(margin) else "n/a"} " +
                "bufferedAheadMs=${(player.bufferedPosition - player.currentPosition).coerceAtLeast(0L)} " +
                "isLoading=${player.isLoading} opened=${viewModelProvider().cdnOpenedHostsDesc()}"
        )
    }
}

/** 诊断用：宿主实时播放状态的快照（看门狗判因与日志共用，双宿主同一口径）。 */
internal data class PlaybackDiag(
    val state: Int,
    val playWhenReady: Boolean,
    val isLoading: Boolean,
    val positionMs: Long,
    val bufferedAheadMs: Long,
    val videoWidth: Int,
    val videoHeight: Int
) {
    val stateName: String
        get() = when (state) {
            Player.STATE_IDLE -> "IDLE"
            Player.STATE_BUFFERING -> "BUFFERING"
            Player.STATE_READY -> "READY"
            Player.STATE_ENDED -> "ENDED"
            else -> "UNKNOWN($state)"
        }

    fun format(): String =
        "state=$stateName playWhenReady=$playWhenReady isLoading=$isLoading " +
            "positionMs=$positionMs bufferedAheadMs=$bufferedAheadMs " +
            "videoSize=${videoWidth}x${videoHeight}"
}

internal fun snapshotPlaybackDiag(player: Player): PlaybackDiag = PlaybackDiag(
    state = player.playbackState,
    playWhenReady = player.playWhenReady,
    isLoading = player.isLoading,
    positionMs = player.currentPosition.coerceAtLeast(0L),
    bufferedAheadMs = (player.bufferedPosition - player.currentPosition).coerceAtLeast(0L),
    videoWidth = player.videoSize.width,
    videoHeight = player.videoSize.height
)
