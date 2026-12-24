package com.mytvb.feature.player

/**
 * [CandidateLedger.recordSuccess] 的测速结果：[speedBytesPerMs] 为本次更新后的速度 EWMA，
 * [notable] 标记该样本值得记 probe 日志——首个有效样本，或距上一个有效样本已隔满
 * [MultiConnectionParams.SLOW_REPROBE_MS]（被淘汰的慢节点到期重探，否则线上看不到重探节奏）。
 * 本次未计入样本（块太小未达阈值 / 耗时非法）时 speedBytesPerMs 为 NaN、notable = false。
 */
internal data class SpeedSample(val speedBytesPerMs: Double, val notable: Boolean)

/**
 * 候选 CDN 节点的进程级共享账本：按 host 记账，跨引擎实例、跨视频复用实测速度 / 失败 / 拉黑 / SWRR 权重。
 * 背景：播放器每隔一两秒就为下一段视频新建一个并发下载引擎，账本若随引擎实例各记各的，
 * 每个实例都把全部节点重新探测一遍、慢节点每段都被喂一块；收敛到进程单份账后，
 * 新实例直接继承上一段实测出的速度，不再重复交学费。
 *
 * 零 Android / media3 依赖，只用 Kotlin 标准库 + java.util，JVM 可直编直跑。
 * 所有公开方法在 [lock] 内串行化；[CandidateHealth] 对象由账本持有并共享，
 * 外部不得绕过账本改它的字段。host 条目按访问序 LRU 缓存，
 * 超过 [MultiConnectionParams.LEDGER_MAX_HOSTS] 淘汰最久未用的，防长会话内存无界。
 */
internal class CandidateLedger {

    private val lock = Any()

    /** host → 账目；accessOrder = true：get/put 都记访问，迭代序即最久未访问在前（LRU 淘汰从头部删）。 */
    private val healths = LinkedHashMap<String, CandidateHealth>(16, 0.75f, true)

    /** 挑候选的轮询游标：放在账本里跨 pickAndClaim 调用连续自增，轮询不从头开始。 */
    private var cursor = 0

    /** 全局块速度 EWMA（字节/毫秒）；NaN = 无样本。块大小自适应读它。 */
    private var blockSpeed = Double.NaN

    /**
     * 取（或建）该地址所属 host 的共享账目，并把 uri 更新为当前地址
     * （同一 host 在不同视频下 path 不同，账目里的 uri 始终是最近一次的地址）。
     */
    fun healthFor(url: String): CandidateHealth = synchronized(lock) {
        val h = healths.getOrPut(hostOf(url)) { CandidateHealth(uri = url) }
        h.uri = url
        trimIfNeeded()
        h
    }

    /**
     * 挑选并占用：返回 [urls] 中的下标（已 inflight++、lastSelectedAtMs = nowMs）；urls 为空返回 -1。
     * 挑选逻辑复用 [MultiConnectionPlanner.pickCandidate]，游标连续自增保证轮询跨调用推进。
     */
    fun pickAndClaim(urls: List<String>, nowMs: Long): Int = synchronized(lock) {
        if (urls.isEmpty()) return -1
        val candidates = urls.map(::healthFor)
        val idx = MultiConnectionPlanner.pickCandidate(candidates, cursor++, nowMs)
        if (idx >= 0) {
            val h = candidates[idx]
            h.inflight += 1
            h.lastSelectedAtMs = nowMs
        }
        idx
    }

    /** 配对释放占用（inflight--，不低于 0）；条目已被 LRU 淘汰时静默忽略，不复活账目。 */
    fun release(url: String) {
        synchronized(lock) {
            val h = healths[hostOf(url)] ?: return
            h.inflight = (h.inflight - 1).coerceAtLeast(0)
        }
    }

    /**
     * 单连接回退的候选尝试顺序：未拉黑（blockedUntilMs <= nowMs）者在前，各组内保持原下标序。
     * 账本中尚无条目的地址视为未拉黑；本方法只读账目，不创建条目、不影响 LRU 访问序。
     */
    fun tryOrder(urls: List<String>, nowMs: Long): List<Int> = synchronized(lock) {
        val open = ArrayList<Int>(urls.size)
        val blocked = ArrayList<Int>()
        urls.forEachIndexed { idx, url ->
            val h = healths[hostOf(url)]
            if (h != null && h.blockedUntilMs > nowMs) blocked.add(idx) else open.add(idx)
        }
        open + blocked
    }

    /**
     * 块成功：failures 清零；bytes >= [MultiConnectionParams.MIN_SPEED_SAMPLE_BYTES] 且 elapsedMs > 0 时
     * 更新该 host 的速度 EWMA（系数 [MultiConnectionParams.EWMA_ALPHA]，首个样本直接赋值）并记 sampledAtMs。
     * 小块（建连主导耗时）不算速度样本，但仍清零 failures。
     * 返回测速结果：本次计入样本时 [SpeedSample.speedBytesPerMs] 为更新后的 EWMA；
     * [SpeedSample.notable] 标记首个有效样本、或距上一个有效样本已隔满
     * [MultiConnectionParams.SLOW_REPROBE_MS] 的重探样本（判定与更新在同一把账本锁内完成）。未计入时速度为 NaN。
     */
    fun recordSuccess(url: String, bytes: Long, elapsedMs: Long, nowMs: Long): SpeedSample {
        synchronized(lock) {
            val h = healths[hostOf(url)] ?: return SpeedSample(Double.NaN, notable = false)
            h.failures = 0
            if (bytes >= MultiConnectionParams.MIN_SPEED_SAMPLE_BYTES && elapsedMs > 0L) {
                val sample = bytes.toDouble() / elapsedMs
                val first = h.speedBytesPerMs.isNaN()
                h.speedBytesPerMs = if (first) sample
                else h.speedBytesPerMs + (sample - h.speedBytesPerMs) * MultiConnectionParams.EWMA_ALPHA
                // 首个样本，或距上一个有效样本隔满一个重探间隔（慢节点到期重探）才值得记日志
                val notable = first || nowMs - h.sampledAtMs >= MultiConnectionParams.SLOW_REPROBE_MS
                h.sampledAtMs = nowMs
                return SpeedSample(h.speedBytesPerMs, notable)
            }
            return SpeedSample(Double.NaN, notable = false)
        }
    }

    /** 块失败：failures++，blockedUntilMs = nowMs + backoffMs(failures)（指数退避）。 */
    fun recordFailure(url: String, nowMs: Long) {
        synchronized(lock) {
            val h = healths[hostOf(url)] ?: return
            h.failures += 1
            h.blockedUntilMs = nowMs + MultiConnectionPlanner.backoffMs(h.failures)
        }
    }

    /**
     * 块完成的全局样本（不区分候选）：bytes >= [MultiConnectionParams.MIN_SPEED_SAMPLE_BYTES] 且
     * elapsedMs > 0 时更新 [blockSpeedBytesPerMs]（同 [MultiConnectionParams.EWMA_ALPHA] 系数）。
     */
    fun noteBlockCompleted(bytes: Long, elapsedMs: Long) {
        synchronized(lock) {
            if (bytes >= MultiConnectionParams.MIN_SPEED_SAMPLE_BYTES && elapsedMs > 0L) {
                val sample = bytes.toDouble() / elapsedMs
                blockSpeed = if (blockSpeed.isNaN()) sample
                else blockSpeed + (sample - blockSpeed) * MultiConnectionParams.EWMA_ALPHA
            }
        }
    }

    /** 全局块速度 EWMA（字节/毫秒；NaN = 无样本）；块大小自适应读它。 */
    val blockSpeedBytesPerMs: Double
        get() = synchronized(lock) { blockSpeed }

    /** 供单测：当前 host 条目数。 */
    fun hostCount(): Int = synchronized(lock) { healths.size }

    /** 超过 [MultiConnectionParams.LEDGER_MAX_HOSTS] 时按访问序淘汰最久未用的 host（迭代序头部即 LRU 端）。 */
    private fun trimIfNeeded() {
        if (healths.size <= MultiConnectionParams.LEDGER_MAX_HOSTS) return
        val entries = healths.entries.iterator()
        while (healths.size > MultiConnectionParams.LEDGER_MAX_HOSTS && entries.hasNext()) {
            entries.next()
            entries.remove()
        }
    }
}
