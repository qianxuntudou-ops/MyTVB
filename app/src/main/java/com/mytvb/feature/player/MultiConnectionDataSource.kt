package com.mytvb.feature.player

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import com.mytvb.core.common.log.AppLog
import okhttp3.Call
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * 进程级风控冷却：任一实例收到 412/429 后，[MultiConnectionParams.RISK_COOLDOWN_MS] 内
 * 所有实例的 open 都直接走单连接。[arm] 只会更晚、不会被更早的覆盖——并发场景下多个
 * 实例几乎同时收到风控，彼此 arm 的时刻相差无几，取晚者避免冷却窗口被提前撕开。
 */
internal object MultiConnectionRiskBackoff {

    @Volatile
    private var untilMs = 0L

    fun blockedUntilMs(): Long = untilMs

    fun arm(nowMs: Long, cooldownMs: Long = MultiConnectionParams.RISK_COOLDOWN_MS) {
        val candidate = nowMs + cooldownMs
        synchronized(this) {
            if (candidate > untilMs) untilMs = candidate
        }
    }

    /** 供单测。 */
    fun reset() {
        untilMs = 0L
    }
}

/**
 * 进程级总连接配额：多条流（视频 / 音频）同时加载时各自持有引擎、共享这同一个信号量，
 * 封顶全局在途连接数（许可数 = 单流默认并发），避免总连接数随流数翻倍。
 * 许可由引擎在每条块连接建连前 acquire、响应关闭后 release（单连接回退不占用）。
 */
internal object MultiConnectionConnectionBudget {

    /**
     * 公平信号量：先到先得，避免某条流长期饿死。许可数可由 [adjustLimit] 动态调整
     * （设置页改「多连接线程数」时重建信号量），引擎在 open 时从 [semaphore] 取引用，
     * 改动后新引擎拿新信号量、旧引擎持旧引用自然收敛。
     */
    @Volatile
    internal var semaphore =
        java.util.concurrent.Semaphore(MultiConnectionParams.DEFAULT_CONCURRENCY, true)
        private set

    @Volatile
    private var limit: Int = MultiConnectionParams.DEFAULT_CONCURRENCY

    /**
     * 设置变更时动态调整全局连接预算（[newLimit] 夹回 2..16）。重建信号量、不转移旧许可：
     * 旧引擎持旧引用，release 也回到旧信号量，随其连接关闭自然退出；新引擎从新信号量取
     * 全额额度。设置变更瞬间的过渡期里新旧两份信号量并存，总在途连接短时可达新旧上限
     * 之和，多占的许可随旧流关闭释放，可接受。
     */
    fun adjustLimit(newLimit: Int) {
        val clamped = newLimit.coerceIn(2, 16)
        synchronized(this) {
            if (clamped == limit) return
            limit = clamped
            semaphore = java.util.concurrent.Semaphore(clamped, true)
        }
    }

    /** 供单测：恢复为默认满额许可。 */
    fun resetForTest() {
        synchronized(this) {
            limit = MultiConnectionParams.DEFAULT_CONCURRENCY
            semaphore = java.util.concurrent.Semaphore(MultiConnectionParams.DEFAULT_CONCURRENCY, true)
        }
    }
}

/**
 * 多连接分块并发下载的 [DataSource] 薄包装：设置开关开着、地址适用（见
 * [CdnProfile.isMultiConnectionSupported]）且已过风控冷却时，把一次 `bytes=position-`
 * 请求交给 [MultiConnectionEngine] 切块并发下载；其余情况整体委托 [fallbackFactory]
 * 走原单连接链路，行为与未接此层完全一致。
 *
 * 传输事件统一由本类经 [BaseDataSource] 上报（initializing → open 成功 start → 字节 →
 * close end，与 OkHttpDataSource 同款时序）：并发分支按引擎实际读到的字节数上报，无缝
 * 切流靠这些字节估带宽，漏报会让自动码率选档失准；fallback 分支不向下游实例转发监听——
 * media3 的 BaseDataSource.addTransferListener 是 final，截获不了外部注册的监听再转发，
 * 两条分支由自身上报反而是所有注册路径都覆盖、且无双报的唯一直通做法。
 */
@UnstableApi
class MultiConnectionDataSource private constructor(
    private val callFactory: Call.Factory,
    private val requestHeaders: Map<String, String>,
    private val fallbackFactory: DataSource.Factory,
    private val enabled: () -> Boolean,
    private val supports: (Uri) -> Boolean,
    private val candidateExpander: (Uri) -> List<Uri>,
    private val concurrency: Int = MultiConnectionParams.DEFAULT_CONCURRENCY,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) : BaseDataSource(/* isNetwork= */ true) {

    @UnstableApi
    class Factory(
        private val callFactory: Call.Factory,
        private val requestHeaders: Map<String, String>,
        private val fallbackFactory: DataSource.Factory,
        private val enabled: () -> Boolean,
        private val supports: (Uri) -> Boolean,
        private val candidateExpander: (Uri) -> List<Uri>,
        private val concurrency: Int = MultiConnectionParams.DEFAULT_CONCURRENCY,
    ) : DataSource.Factory {

        private var transferListener: TransferListener? = null

        /** media3 惯例：listener 挂在工厂上，create 时转设到新实例（同 OkHttpDataSource.Factory）。 */
        fun setTransferListener(transferListener: TransferListener?) {
            this.transferListener = transferListener
        }

        override fun createDataSource(): DataSource {
            val dataSource = MultiConnectionDataSource(
                callFactory = callFactory,
                requestHeaders = requestHeaders,
                fallbackFactory = fallbackFactory,
                enabled = enabled,
                supports = supports,
                candidateExpander = candidateExpander,
                concurrency = concurrency,
            )
            transferListener?.let(dataSource::addTransferListener)
            return dataSource
        }
    }

    companion object {
        const val DEFAULT_CONCURRENCY = MultiConnectionParams.DEFAULT_CONCURRENCY

        /**
         * 进程级共享候选账本：所有引擎实例共用一份速度 / 失败 / 拉黑账。播放器每隔一两秒
         * 就为下一段视频新建引擎，账若随实例各记各的，每个实例都要把全部节点重新探测一遍、
         * 慢节点每段都被喂一块；收敛到进程单份账后，新实例直接继承上一段实测出的速度与
         * 淘汰结论，不再重复交学费。
         */
        internal val candidateLedger = CandidateLedger()

        /** 与 VideoPlayerCdnFailoverDataSource 同一条播放诊断日志线，共用同一 TAG。 */
        private const val TAG = "PlaybackCdn"

        /** open 判向日志的详报额度：前 N 次必打，之后仅 (mode, reason) 组合变化再打（DASH 每 chunk 一次 open，逐条打会刷屏）。 */
        private const val OPEN_DIAG_VERBOSE_COUNT = 6

        /** 常规引擎事件（open/probe/close）的实例抽样：前 N 个实例全打，之后每第 N 个实例打一次。 */
        private const val EVENT_SAMPLE_INTERVAL = 20

        // ===== 诊断限流账本（进程级） =====
        private val openDiagCount = AtomicInteger(0)

        @Volatile
        private var lastOpenDiagKey: String? = null

        private val engineInstanceCount = AtomicInteger(0)

        /** 供单测：清空进程级风控冷却。 */
        fun resetRiskBackoffForTest() = MultiConnectionRiskBackoff.reset()

        /** 常规事件抽样的实例序号判定：前 [OPEN_DIAG_VERBOSE_COUNT] 个全打，之后每第 [EVENT_SAMPLE_INTERVAL] 个打一次。 */
        private fun isSampledInstance(instanceSeq: Int): Boolean =
            instanceSeq <= OPEN_DIAG_VERBOSE_COUNT ||
                (instanceSeq - OPEN_DIAG_VERBOSE_COUNT) % EVENT_SAMPLE_INTERVAL == 0

        /**
         * 引擎事件 → AppLog（前缀 `playback_diag mcdn_` + 引擎吐的 key=value 事件串）：
         * 异常类事件（block_retry / block_failed / risk_limited / range_ignored /
         * switch_single / switch_single_failed / terminal）无条件打——标记异常路径，出现
         * 频率低，漏一条就可能丢关键证据；其中终错性质（risk_limited / block_failed /
         * terminal）用 w，其余用 i。常规事件（open / probe / close）每个实例都产生，按
         * 实例序号抽样（[isSampledInstance]），用 i。
         */
        private fun forwardEngineEvent(instanceSeq: Int, event: String) {
            if (event.startsWith("risk_limited") || event.startsWith("block_failed") ||
                event.startsWith("terminal")
            ) {
                AppLog.w(TAG, "playback_diag mcdn_$event")
            } else if (event.startsWith("block_retry") || event.startsWith("range_ignored") ||
                event.startsWith("switch_single")
            ) {
                AppLog.i(TAG, "playback_diag mcdn_$event")
            } else if (isSampledInstance(instanceSeq)) {
                AppLog.i(TAG, "playback_diag mcdn_$event")
            }
        }
    }

    private var engine: MultiConnectionEngine? = null
    private var fallback: DataSource? = null
    private var currentDataSpec: DataSpec? = null
    private var transferStartedNotified = false

    override fun open(dataSpec: DataSpec): Long {
        closeQuietly()
        currentDataSpec = dataSpec
        val useMultiConnection = MultiConnectionPlanner.shouldUseMultiConnection(
            dataSpec.uri.scheme,
            dataSpec.length,
            enabled() && supports(dataSpec.uri),
            MultiConnectionRiskBackoff.blockedUntilMs(),
            clock()
        )
        // open 判向日志：并发与 fallback 两条分支都打（引擎事件只有并发分支才有）
        logOpenDirection(dataSpec, useMultiConnection)
        if (useMultiConnection) {
            transferInitializing(dataSpec)
            // 首位是 dataSpec.uri 自身（expandForMultiConnection 的约定）：首块固定发原地址
            val candidates = candidateExpander(dataSpec.uri).map(Uri::toString)
                .ifEmpty { listOf(dataSpec.uri.toString()) }
            val headers = LinkedHashMap<String, String>(requestHeaders)
            // 伪装头复用工厂份，调用方当次请求附加的头按当次覆盖
            headers.putAll(dataSpec.httpRequestHeaders)
            // 常规引擎事件按进程级实例序号抽样；异常类事件在 forwardEngineEvent 里无条件透传
            val instanceSeq = engineInstanceCount.incrementAndGet()
            val newEngine = MultiConnectionEngine(
                callFactory = callFactory,
                requestHeaders = headers,
                concurrency = concurrency,
                clock = clock,
                onRiskLimited = { MultiConnectionRiskBackoff.arm(clock()) },
                // 进程级总连接配额：视频 / 音频流各自的引擎共享封顶全局在途连接数
                connectionBudget = MultiConnectionConnectionBudget.semaphore,
                onEvent = { event -> forwardEngineEvent(instanceSeq, event) },
                // 进程级共享候选账本：实测速度 / 失败 / 拉黑账跨引擎实例复用
                ledger = candidateLedger,
            )
            // open 已阻塞到首个响应头：返回值即剩余可读长度，与原单连接数据源语义一致
            val openedLength = try {
                newEngine.open(candidates, dataSpec.position, dataSpec.length)
            } catch (error: IOException) {
                runCatching { newEngine.close() }
                throw asMedia3Exception(error, dataSpec)
            }
            engine = newEngine
            transferStarted(dataSpec)
            transferStartedNotified = true
            return openedLength
        }
        val newFallback = fallbackFactory.createDataSource()
        try {
            transferInitializing(dataSpec)
            val openedLength = newFallback.open(dataSpec)
            fallback = newFallback
            transferStarted(dataSpec)
            transferStartedNotified = true
            return openedLength
        } catch (error: IOException) {
            runCatching { newFallback.close() }
            throw error
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val activeEngine = engine
        if (activeEngine != null) {
            val spec = currentDataSpec ?: throw IllegalStateException("read() before open()")
            return try {
                val bytesRead = activeEngine.read(buffer, offset, length)
                if (bytesRead > 0) {
                    bytesTransferred(bytesRead)
                }
                bytesRead
            } catch (error: IOException) {
                throw asMedia3Exception(error, spec)
            }
        }
        val activeFallback = fallback ?: throw IllegalStateException("read() before open()")
        // 单连接分支的下游实例没挂监听，字节由本类代为上报：带宽估计与自动码率选档全靠它，
        // 开关关着（默认）时这条路径就是全部播放流量，漏报等于关掉自适应码率
        val bytesRead = activeFallback.read(buffer, offset, length)
        if (bytesRead > 0) {
            bytesTransferred(bytesRead)
        }
        return bytesRead
    }

    override fun getUri(): Uri? = fallback?.uri ?: currentDataSpec?.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        engine?.responseHeaders ?: fallback?.responseHeaders ?: emptyMap()

    override fun close() {
        closeQuietly()
    }

    private fun closeQuietly() {
        if (transferStartedNotified) {
            transferStartedNotified = false
            transferEnded()
        }
        runCatching { engine?.close() }
        engine = null
        runCatching { fallback?.close() }
        fallback = null
        currentDataSpec = null
    }

    /** 引擎的 412/429 异常转成 media3 同义异常，让上游按响应码走 LoadErrorHandlingPolicy 决策。 */
    private fun asMedia3Exception(error: IOException, dataSpec: DataSpec): IOException =
        if (error is MultiConnectionHttpException) {
            HttpDataSource.InvalidResponseCodeException(
                error.responseCode,
                error.message,
                error,
                emptyMap<String, List<String>>(),
                dataSpec,
                ByteArray(0)
            )
        } else {
            error
        }

    /** scheme 是否 http(s)（大小写不敏感，null 不行），与 shouldUseMultiConnection 同口径。 */
    private fun isHttpScheme(scheme: String?): Boolean {
        val s = scheme?.lowercase() ?: return false
        return s == "http" || s == "https"
    }

    /**
     * open 判向日志（`mcdn_open`）：这次 open 走并发还是单连接回退、原因是什么。reason
     * 与 [MultiConnectionPlanner.shouldUseMultiConnection] 的判定语义对齐（判定顺序只是
     * 诊断呈现顺序：disabled → unsupported → non_http → zero_length → risk_cooldown → ok）。
     * 进程级限流：前 [OPEN_DIAG_VERBOSE_COUNT] 次必打，之后仅当 (mode, reason) 组合相对
     * 上一次变化时再打——mode 相同但 reason 变（如 single:unsupported → single:disabled）
     * 也算变化，照打。
     */
    private fun logOpenDirection(dataSpec: DataSpec, useMultiConnection: Boolean) {
        val reason = when {
            !enabled() -> "disabled"
            !supports(dataSpec.uri) -> "unsupported"
            !isHttpScheme(dataSpec.uri.scheme) -> "non_http"
            dataSpec.length == 0L -> "zero_length"
            clock() < MultiConnectionRiskBackoff.blockedUntilMs() -> "risk_cooldown"
            else -> "ok"
        }
        val mode = if (useMultiConnection) "parallel" else "single"
        val seq = openDiagCount.incrementAndGet()
        // 限流键 = mode + reason 组合：mode 相同但 reason 变化（如用户随后关掉开关，
        // unsupported → disabled）也要打出来，否则无法从日志确认判向已回到单连接
        val diagKey = "$mode:$reason"
        val keyChanged = lastOpenDiagKey != null && lastOpenDiagKey != diagKey
        lastOpenDiagKey = diagKey
        if (seq > OPEN_DIAG_VERBOSE_COUNT && !keyChanged) return
        val length = if (dataSpec.length >= 0) dataSpec.length.toString() else "unknown"
        AppLog.i(
            TAG,
            "playback_diag mcdn_open mode=$mode reason=$reason host=${dataSpec.uri.host.orEmpty()} " +
                "position=${dataSpec.position} length=$length"
        )
    }
}
