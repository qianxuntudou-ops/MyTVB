package com.mytvb.feature.player

import android.net.Uri
import android.os.SystemClock
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import com.mytvb.core.common.log.AppLog
import java.io.IOException

/**
 * rotate 续传的 Range 数学：新 position = open 起点 + 已读字节；确定长度扣减已读，
 * UNSET（负值）透传。抽纯函数供 JVM 单测（Uri 依赖使连接切换全流程测试不可行）。
 */
internal fun computeRotatedRange(position: Long, length: Long, bytesSinceOpen: Long): Pair<Long, Long> {
    val newPosition = position + bytesSinceOpen
    val newLength = if (length >= 0L) length - bytesSinceOpen else length
    return newPosition to newLength
}

/** 吞吐窗口结算动作：REPORT 上报并重置窗口；NONE 保留累计等下一拍。 */
internal enum class SettleAction { NONE, REPORT }

// 常规结算节奏：窗口满 5s 才按字节门槛结算；至少 256KB 才算稳态样本，
// 避免 BUFFERING 尾段"只读了几十 KB"的窗口把速率记成 0.0xMB/s
private const val THROUGHPUT_SAMPLE_INTERVAL_MS = 5_000L
private const val THROUGHPUT_MIN_SAMPLE_BYTES = 256 * 1024L
// 极慢节点兜底线：窗口拖到 30s 也强制结算（不论字节、不论 force），防止吞吐塌方样本被无限推迟
private const val THROUGHPUT_FORCE_SETTLE_MS = 30_000L

/**
 * 吞吐窗口结算决策（纯函数，供 JVM 单测）：
 * - 窗口满 30s：极慢节点兜底，不论字节多少、不论 force，强制结算——小窗不再"丢弃并清零"，
 *   吞吐塌方的样本（恰是缓冲打穿前最有价值的证据）丢弃会系统性高估余量；
 * - 字节达 256KB 且（force 或窗口满 5s）：force 只豁免"满 5s"的时长门槛，不豁免字节门槛——
 *   close / rotate 收尾的极短小残片（如 100KB / 3s）速率估计噪声大，不专门上报；
 * - 其余：保留已累计字节与窗口起点，不清零，等下一拍合并结算。
 */
internal fun settleAction(windowMs: Long, bytes: Long, force: Boolean): SettleAction = when {
    windowMs >= THROUGHPUT_FORCE_SETTLE_MS -> SettleAction.REPORT
    bytes >= THROUGHPUT_MIN_SAMPLE_BYTES && (force || windowMs >= THROUGHPUT_SAMPLE_INTERVAL_MS) -> SettleAction.REPORT
    else -> SettleAction.NONE
}

/**
 * 救援链记账用的 host 列表：只取真正 open 过的流，并按 host 去重。
 * 视频流和音频流常落在同一个 host 上，逐流记账会让一次卡顿对该 host 扣两倍的分
 * （峰米实测：一次首帧超时把同一节点连记两次 fft）。
 */
internal fun List<VideoPlayerCdnFailoverState>.openedHostUrls(): List<String> =
    asSequence()
        .filter { it.hasOpened() }
        .mapNotNull { it.currentHostUrl() }
        .distinct()
        .toList()

/**
 * 一条媒体流（一个 Representation / 一段 durl）的 CDN 候选状态。
 *
 * [streamBitrateBps] 携带该流码率上下文：吞吐样本上报 margin、贴地沉底判定、
 * rotate 选优都以它为分母（同一 host 对 480P 健康可能对 4K50 贴地）。
 * [isVideoStream] 区分视频主承载流：主动调度（CdnAdaptiveScheduler）只对视频流
 * 决策——音频流码率低几乎不会贴地，且音视频双流各持独立 host，混判会互相干扰。
 */
internal class VideoPlayerCdnFailoverState(
    val candidates: List<Uri>,
    val streamBitrateBps: Long = 0L,
    val isVideoStream: Boolean = false,
    /** 时间源注入（[markBytesReceived] / [hasRecentBytes]）：单测可冻结时间。 */
    private val clock: () -> Long = SystemClock::elapsedRealtime
) {
    private companion object {
        private const val TAG = "PlaybackCdn"
        private const val DIAG_VERBOSE_OPEN_COUNT = 12
        private const val DIAG_SUMMARY_INTERVAL_MS = 30_000L
    }

    @Volatile
    private var preferredIndex: Int = 0
    private var diagnosticOpenCount: Int = 0
    // 主线程（调度器/宿主）置位、加载线程消费：三处访问统一加锁，保证跨线程可见与读改写原子。
    private var rotateRequested = false

    /** 本 state 是否真正 open 成功过（= 该流确实在用它传数据）。 */
    @Volatile
    private var opened = false

    /** 最近一次收到媒体字节的时刻（elapsedRealtime），0 = 尚未收到过。 */
    @Volatile
    private var lastByteAtMs = 0L

    @Synchronized
    fun preferredIndex(): Int {
        val lastIndex = candidates.lastIndex.coerceAtLeast(0)
        return preferredIndex.coerceIn(0, lastIndex)
    }

    /**
     * 该 state 是否承载过真实数据传输。健康分记账（首帧超时/卡顿降权等）只应归因到
     * 真正用过的流：无缝目录挂载时 cdnStates 含全部档位的 state，未 open 的 state
     * 的 currentHostUrl() 返回的是 candidates[0]（并未使用），全池记账会把好 host
     * 冤枉成负分（S65 现场：一次看门狗 fired 对 19 个 state 记 fft，hwo1 被刷到 36 次）。
     */
    fun hasOpened(): Boolean = opened

    /** 收到媒体字节（open 成功或 read 返回数据）时打点，供首帧看门狗判断"数据是否还在到"。 */
    fun markBytesReceived() {
        lastByteAtMs = clock()
    }

    /**
     * 该流在 [windowMs] 内是否有新字节到达。首帧迟迟不出时用它区分两类原因：
     * 数据还在到（解码/初始化慢，换线无益）与彻底断粮（线路卡死，该换线）。
     * 从未 open 或从未收到字节的流一律返回 false。
     */
    fun hasRecentBytes(windowMs: Long): Boolean {
        if (!opened) return false
        val lastMs = lastByteAtMs
        if (lastMs <= 0L) return false
        return clock() - lastMs <= windowMs
    }

    /** 最近一次收到媒体字节的时刻（elapsedRealtime），未 open 或从未收到过返回 0。 */
    fun lastByteAtElapsedMs(): Long = if (opened) lastByteAtMs else 0L

    @Synchronized
    fun markPreferred(index: Int) {
        val lastIndex = candidates.lastIndex.coerceAtLeast(0)
        preferredIndex = index.coerceIn(0, lastIndex)
        opened = true
    }

    /** 当前实际使用的候选 URL（open 成功后由 markPreferred 持续更新），供健康事件回流取 host。 */
    @Synchronized
    fun currentHostUrl(): String? {
        return candidates.getOrNull(preferredIndex())?.toString()
    }

    @Synchronized
    fun nextDiagnosticOpenCount(): Int = ++diagnosticOpenCount

    // ===== open TTFB 诊断（挂在 state 上跨 DataSource 实例累计：DASH 每个 chunk 新建实例）=====
    private var diagOpenCount = 0
    private var diagTtfbSumMs = 0L
    private var diagTtfbMinMs = Long.MAX_VALUE
    private var diagTtfbMaxMs = 0L
    private var diagSummaryAtMs = 0L

    /**
     * 诊断：open 成功的 TTFB 记账。起播期（前 [DIAG_VERBOSE_OPEN_COUNT] 次）每次一条，
     * 之后每 [DIAG_SUMMARY_INTERVAL_MS] 汇总一条——DASH 每个 chunk 一次 open，逐条打会刷屏。
     * TTFB 明显小于一次完整握手耗时即连接被复用（拿不到 response.protocol，以此近似）。
     */
    @Synchronized
    fun recordOpenTtfbForDiag(ttfbMs: Long, openCount: Int, host: String?) {
        diagOpenCount += 1
        diagTtfbSumMs += ttfbMs
        if (ttfbMs < diagTtfbMinMs) diagTtfbMinMs = ttfbMs
        if (ttfbMs > diagTtfbMaxMs) diagTtfbMaxMs = ttfbMs
        val stream = if (isVideoStream) "video" else "audio"
        if (openCount <= DIAG_VERBOSE_OPEN_COUNT) {
            AppLog.i(TAG, "cdn_diag open stream=$stream sequence=$openCount host=$host ttfbMs=$ttfbMs")
        }
        val nowMs = SystemClock.elapsedRealtime()
        if (openCount > DIAG_VERBOSE_OPEN_COUNT && nowMs - diagSummaryAtMs >= DIAG_SUMMARY_INTERVAL_MS) {
            diagSummaryAtMs = nowMs
            AppLog.i(
                TAG,
                "cdn_diag open_summary stream=$stream host=$host opens=$diagOpenCount " +
                    "ttfbMinMs=$diagTtfbMinMs avgMs=${diagTtfbSumMs / diagOpenCount} maxMs=$diagTtfbMaxMs"
            )
            diagOpenCount = 0
            diagTtfbSumMs = 0L
            diagTtfbMinMs = Long.MAX_VALUE
            diagTtfbMaxMs = 0L
        }
    }

    /** 请求无缝换线：只置标志，DataSource 在 read 间隙（或下次 open）执行，不中断当前传输。 */
    @Synchronized
    fun requestRotate() {
        rotateRequested = true
    }

    /** 消费 rotate 请求（读走即清）。 */
    @Synchronized
    fun consumeRotateRequest(): Boolean {
        val requested = rotateRequested
        rotateRequested = false
        return requested
    }

    /** 是否有待执行的 rotate 请求（诊断用）。 */
    @Synchronized
    fun isRotatePending(): Boolean = rotateRequested

    /** 排除当前 host 后的候选 URL 列表（决策器快照用；host 维度去重）。 */
    @Synchronized
    fun candidateUrlsExcludingCurrentHost(): List<String> {
        val currentHost = candidates.getOrNull(preferredIndex())?.host ?: return emptyList()
        val seen = mutableSetOf<String>()
        return candidates.asSequence()
            .filter { it.host != currentHost }
            .map { it.toString() }
            .filter { seen.add(it) }
            .toList()
    }

    /**
     * rotate 目标：排除当前 host 后按最新画像（含码率余量）重排取最优。
     * 无其它 host 候选返回 -1（rotate 换了个寂寞的场景由调用方跳过）。
     */
    @Synchronized
    fun rotateTargetIndex(): Int {
        val currentIndex = preferredIndex()
        val currentHost = candidates.getOrNull(currentIndex)?.host ?: return -1
        val others = candidates.withIndex().filter { it.value.host != currentHost }
        if (others.isEmpty()) return -1
        val ranked = CdnProfile.rankCandidates(others.map { it.value.toString() }, streamBitrateBps)
        val bestUrl = ranked.firstOrNull() ?: return -1
        return others.firstOrNull { it.value.toString() == bestUrl }?.index ?: -1
    }

    /**
     * 卡顿降权：对当前 host 记惩罚窗口（排序键按惩罚值计），过期自动恢复。
     */
    @Synchronized
    fun penalizeCurrentHost() {
        val index = preferredIndex()
        val url = candidates.getOrNull(index)?.toString() ?: return
        CdnProfile.penalizeHost(url)
    }
}

internal class VideoPlayerCdnFailoverDataSourceFactory(
    private val upstreamFactory: DataSource.Factory,
    private val state: VideoPlayerCdnFailoverState
) : DataSource.Factory {
    override fun createDataSource(): DataSource {
        return VideoPlayerCdnFailoverDataSource(
            upstreamFactory = upstreamFactory,
            state = state
        )
    }
}

internal class VideoPlayerCdnFailoverDataSource(
    private val upstreamFactory: DataSource.Factory,
    private val state: VideoPlayerCdnFailoverState
) : DataSource {

    private var upstream: DataSource? = null
    private val transferListeners = ArrayList<TransferListener>(2)
    private var currentDataSpec: DataSpec? = null

    // ===== 吞吐计量 =====
    // 常规每 5s 结算一次增量速率上报 CdnProfile（带流码率上下文算 margin）：
    // 窗口满但字节不足时保留累计、不清零、合并到下一拍；30s 强制结算兜底；
    // 打点而非只在 close 结算——durl 直链整段视频一个长 open，中途换线决策等不到 close。
    private var throughputWindowBytes = 0L
    private var throughputWindowStartedAtMs = 0L
    // 本次 open 以来累计读取字节：rotate 续传时换算新 DataSpec 的 position/length。
    private var totalBytesSinceOpen = 0L
    // ===== 吞吐窗口构成诊断 =====
    // maxIdleGapMs：两次 read 之间调用方没来读的最长空档（Progressive 流缓冲满时
    // loadCondition 暂停会到 20~30s 级）；maxReadBlockMs：单次 read 内部阻塞的最长耗时
    // （网络慢）。两者都会稀释窗口吞吐，但归因完全不同，必须分开记。
    private var lastReadExitMs = 0L
    private var maxIdleGapMs = 0L
    private var maxReadBlockMs = 0L

    private companion object {
        private const val TAG = "PlaybackCdn"
        // read 间空档 0.5~2s 多为分片边界的建连 / 首字节等待，属于真实网络时间，
        // 应计入下载耗时；> 2s 的几乎必是宿主停顿（seek / 暂停 / 缓冲满停载），
        // 超过该时长的空档从吞吐窗口中扣除，以免把样本速率稀释到失真。
        private const val THROUGHPUT_IDLE_GAP_EXCLUDE_MS = 2_000L
    }

    private fun reportThroughputSample(force: Boolean) {
        val source = upstream ?: return
        val nowMs = SystemClock.elapsedRealtime()
        val windowMs = nowMs - throughputWindowStartedAtMs
        if (windowMs <= 0L) return
        if (settleAction(windowMs, throughputWindowBytes, force) == SettleAction.NONE) {
            // 窗口未满 / 字节不足：保留已累计字节与窗口起点，不清零，等下一拍合并结算
            return
        }
        val hostUrl = source.uri?.toString()
        if (hostUrl != null) {
            CdnProfile.recordThroughput(
                hostUrl,
                throughputWindowBytes * 1000L / windowMs,
                state.streamBitrateBps,
                // 窗口构成随样本落进 cdn_sample 日志：rate 低时据此判断是空档稀释还是读阻塞
                windowDiag = "bytes=$throughputWindowBytes windowMs=$windowMs " +
                    "maxIdleGapMs=$maxIdleGapMs maxReadBlockMs=$maxReadBlockMs"
            )
        }
        throughputWindowBytes = 0L
        throughputWindowStartedAtMs = nowMs
        maxIdleGapMs = 0L
        maxReadBlockMs = 0L
    }

    override fun addTransferListener(transferListener: TransferListener) {
        transferListeners += transferListener
        upstream?.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        closeQuietly()
        val candidates = state.candidates
        if (candidates.isEmpty()) {
            throw IOException("No CDN candidates available")
        }

        // rotate 请求在连接自然结束（EOF/close）后由下次 open 消费：
        // 起点直接切到重排后的最优候选，等效于"下一个 chunk 从新 host 拉"。
        val pendingRotate = state.consumeRotateRequest()
        val startIndex = if (pendingRotate) {
            state.rotateTargetIndex().takeIf { it >= 0 } ?: state.preferredIndex()
        } else {
            state.preferredIndex()
        }
        val openCount = state.nextDiagnosticOpenCount()
        val logOpen = openCount <= 2 || pendingRotate
        val openStartedAtMs = SystemClock.elapsedRealtime()
        if (logOpen) {
            AppLog.i(
                TAG,
                "playback_diag cdn_open started sequence=$openCount candidates=${candidates.size} " +
                    "startIndex=$startIndex position=${dataSpec.position}" +
                    (if (pendingRotate) " rotate=pending" else "")
            )
        }
        var lastException: IOException? = null
        for (attempt in candidates.indices) {
            val index = (startIndex + attempt) % candidates.size
            val candidateUri = candidates[index]
            val upstreamSource = upstreamFactory.createDataSource()
            transferListeners.forEach(upstreamSource::addTransferListener)
            val candidateSpec = dataSpec.buildUpon()
                .setUri(candidateUri)
                .build()
            // 单候选计时：TTFB 只计本次尝试的 open 耗时，不含前面失败候选的累计时间。
            val candidateStartedAtMs = SystemClock.elapsedRealtime()
            try {
                val openedLength = upstreamSource.open(candidateSpec)
                upstream = upstreamSource
                state.markPreferred(index)
                state.markBytesReceived()
                currentDataSpec = candidateSpec
                totalBytesSinceOpen = 0L
                throughputWindowBytes = 0L
                lastReadExitMs = 0L
                maxIdleGapMs = 0L
                maxReadBlockMs = 0L
                // 采集 TTFB 到统一画像：open 成功 = 该 CDN 在当前网络下确实可达，
                // 跨视频复用，让后续播放的候选排序把实测快的 host 排到前面。
                val ttfbMs = SystemClock.elapsedRealtime() - candidateStartedAtMs
                CdnProfile.recordTtfb(candidateUri.toString(), ttfbMs)
                state.recordOpenTtfbForDiag(ttfbMs, openCount, candidateUri.host.orEmpty())
                // 吞吐窗口从记账之后起算：recordTtfb 同步落盘，不属于下载耗时，
                // 计入会把小 chunk 的速率拉低。
                throughputWindowStartedAtMs = SystemClock.elapsedRealtime()
                if (logOpen) {
                    AppLog.i(
                        TAG,
                        "playback_diag cdn_open ready sequence=$openCount attempt=${attempt + 1} host=${candidateUri.host.orEmpty()} " +
                            "durationMs=${SystemClock.elapsedRealtime() - openStartedAtMs}"
                    )
                }
                return openedLength
            } catch (error: IOException) {
                runCatching { upstreamSource.close() }
                lastException = error
                AppLog.w(
                    TAG,
                    "playback_diag cdn_open failed sequence=$openCount attempt=${attempt + 1} host=${candidateUri.host.orEmpty()} " +
                        "durationMs=${SystemClock.elapsedRealtime() - openStartedAtMs} error=${error.javaClass.simpleName}:${error.message}"
                )
            }
        }

        throw lastException ?: IOException("Failed to open any CDN candidate")
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val activeUpstream = upstream ?: throw IllegalStateException("read() before open()")
        val enterMs = SystemClock.elapsedRealtime()
        if (lastReadExitMs > 0L) {
            // 距上一次 read 返回的空档：调用方（Loader）没来读的时间，缓冲满暂停时会很大
            val idleGapMs = enterMs - lastReadExitMs
            if (idleGapMs > maxIdleGapMs) maxIdleGapMs = idleGapMs
            // 调用方长时间没来读（缓冲满暂停加载）：这段空档不是下载耗时，从吞吐窗口里扣除。
            // 否则恢复后的首个样本是「暂停前的字节 ÷ 含暂停的墙钟」，好节点被记成几十 KB/s；
            // 网络越好下载期越短，这种稀释样本占比越高。
            if (idleGapMs > THROUGHPUT_IDLE_GAP_EXCLUDE_MS) {
                throughputWindowStartedAtMs = (throughputWindowStartedAtMs + idleGapMs).coerceAtMost(enterMs)
            }
        }
        val bytesRead = activeUpstream.read(buffer, offset, length)
        val exitMs = SystemClock.elapsedRealtime()
        if (bytesRead > 0) {
            throughputWindowBytes += bytesRead
            totalBytesSinceOpen += bytesRead
            state.markBytesReceived()
            val readBlockMs = exitMs - enterMs
            if (readBlockMs > maxReadBlockMs) maxReadBlockMs = readBlockMs
            reportThroughputSample(force = false)
        }
        // read 间隙消费 rotate：当前数据已读走，在下一个字节请求前切换连接。
        // 失败自动回退旧连接续读，绝不因主动换线把播放搞挂。
        if (state.consumeRotateRequest()) {
            rotateUpstream()
        }
        // 出口时刻放在 rotate 之后：换线建连的阻塞不混进下一次 read 的空档统计
        lastReadExitMs = SystemClock.elapsedRealtime()
        return bytesRead
    }

    /**
     * 无缝换线（CdnAdaptiveScheduler 指挥）：Range 续传——新连接从「本次 open 起点 +
     * 已读字节」继续，已缓冲内容全程保留，播放无感，代价仅一次新连接 TTFB。
     * 新候选 open 失败时保留旧连接续读（rotate 放弃，等下个决策周期）。
     */
    private fun rotateUpstream() {
        val spec = currentDataSpec ?: return
        val oldUpstream = upstream ?: return
        val targetIndex = state.rotateTargetIndex()
        val currentIndex = state.preferredIndex()
        if (targetIndex < 0 || targetIndex == currentIndex) {
            AppLog.i(TAG, "cdn_rotate skipped: no better candidate hosts=${state.candidates.size}")
            return
        }
        val fromHost = state.candidates.getOrNull(currentIndex)?.host.orEmpty()
        val targetUri = state.candidates[targetIndex]
        val (newPosition, newLength) = computeRotatedRange(spec.position, spec.length, totalBytesSinceOpen)
        val rotatedSpec = spec.buildUpon()
            .setUri(targetUri)
            .setPosition(newPosition)
            .setLength(newLength)
            .build()
        // 旧连接的吞吐窗口先结算（force），避免最后一截样本丢账
        if (throughputWindowBytes > 0L) {
            reportThroughputSample(force = true)
        }
        val newSource = upstreamFactory.createDataSource()
        transferListeners.forEach(newSource::addTransferListener)
        val startedAtMs = SystemClock.elapsedRealtime()
        try {
            newSource.open(rotatedSpec)
            // 新连接成功后才关旧连接：失败路径保留旧连接继续读
            runCatching { oldUpstream.close() }
            upstream = newSource
            state.markPreferred(targetIndex)
            state.markBytesReceived()
            currentDataSpec = rotatedSpec
            totalBytesSinceOpen = 0L
            throughputWindowBytes = 0L
            lastReadExitMs = 0L
            maxIdleGapMs = 0L
            maxReadBlockMs = 0L
            CdnProfile.recordTtfb(targetUri.toString(), SystemClock.elapsedRealtime() - startedAtMs)
            throughputWindowStartedAtMs = SystemClock.elapsedRealtime()
            AppLog.i(
                TAG,
                "cdn_rotate from=$fromHost to=${targetUri.host.orEmpty()} reason=margin " +
                    "resumeAt=${newPosition} durationMs=${SystemClock.elapsedRealtime() - startedAtMs}"
            )
        } catch (error: IOException) {
            runCatching { newSource.close() }
            AppLog.w(
                TAG,
                "cdn_rotate failed keep=$fromHost error=${error.javaClass.simpleName}:${error.message}"
            )
            // 旧连接不动。无保留字节时重置吞吐窗口起点（open 尝试期间旧连接静止，窗口时间失真）；
            // 若仍有保留字节则不重置起点，让失败的 open 尝试耗时计入分母，样本偏保守。
            if (throughputWindowBytes <= 0L) {
                throughputWindowStartedAtMs = SystemClock.elapsedRealtime()
            }
        }
    }

    override fun getUri(): Uri? = upstream?.uri

    override fun close() {
        closeQuietly()
    }

    private fun closeQuietly() {
        if (upstream != null && throughputWindowBytes > 0L) {
            reportThroughputSample(force = true)
        }
        runCatching { upstream?.close() }
        upstream = null
    }
}
