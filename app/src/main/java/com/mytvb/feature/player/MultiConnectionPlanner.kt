package com.mytvb.feature.player

import kotlin.math.roundToLong

/**
 * 多连接分块并发下载的纯逻辑规划器：把 `bytes=position-` 请求的 [position, end) 切成定长块、
 * 每块挑一个 CDN 候选拉取（失败候选按指数退避暂时拉黑）、读取窗口限流、412/429 风控整体退回单连接。
 * 全部为纯函数/纯数据：不持有状态、不读时钟——当前时间一律由调用方以 Long 毫秒值传入，JVM 可测。
 *
 * uri 用 String（完整地址，同 path+query 不同 host）：规划器自身从不解引用 uri，
 * 引擎与 JVM 单测因此零 Android 依赖、可直编直跑（android.net.Uri 在 JVM 单测里不可用）。
 */
object MultiConnectionPlanner {

    /** 总长未知（`bytes=position-` 且无 Content-Length）时调用方传入的 endExclusive 哨兵值。 */
    const val UNKNOWN_LENGTH = -1L

    /**
     * 窗口容量：允许同时在途/排队的块数上限 = 并发数 + 余量；并发数 < 1 按 1 起算。
     * 读取指针领先在途窗口太多会白白抢带宽、太少喂不满并发，余量见 [MultiConnectionParams.WINDOW_EXTRA_BLOCKS]。
     */
    fun windowBlocks(concurrency: Int): Int =
        concurrency.coerceAtLeast(1) + MultiConnectionParams.WINDOW_EXTRA_BLOCKS

    /**
     * 下一块的字节区间 [first, last]（闭区间，便于直接写 `Range: bytes=a-b` 请求头）。
     * - startInclusive >= endExclusive：无剩余数据，返回 null（endExclusive 为 [UNKNOWN_LENGTH] 时不适用——
     *   总长未知意味着总还有数据可读，哨兵 -1 不参与该比较，否则一切请求都提前判空）；
     * - endExclusive 为 [UNKNOWN_LENGTH]：块长固定 blockBytes，不截断；
     * - 其余（有界）：末块不足 blockBytes 时在 endExclusive 处截断。
     * blockBytes <= 0 视为非法入参返回 null。
     */
    fun nextBlockRange(startInclusive: Long, endExclusive: Long, blockBytes: Long): LongRange? {
        if (blockBytes <= 0L) return null
        if (endExclusive == UNKNOWN_LENGTH) {
            return startInclusive..blockLastByte(startInclusive, blockBytes)
        }
        if (startInclusive >= endExclusive) return null
        return startInclusive..minOf(blockLastByte(startInclusive, blockBytes), endExclusive - 1L)
    }

    /** 块末字节（闭区间上界），防御 start + blockBytes - 1 上溢（正常业务 position 远达不到，纯兜底）。 */
    private fun blockLastByte(startInclusive: Long, blockBytes: Long): Long =
        if (startInclusive > Long.MAX_VALUE - blockBytes + 1L) Long.MAX_VALUE
        else startInclusive + blockBytes - 1L

    /**
     * 自适应块大小：尚无完成块（completedBlocks == 0，即每次 open 的首块）用 FIRST，
     * seek 后 64KB 即可读、慢链路上不必等整个 MIN 块；速率无效（尚无有效样本 / 负值 / NaN）时用 MIN；
     * 否则 clamp(round(ewmaBytesPerMs × [MultiConnectionParams.TARGET_BLOCK_MS])) 到 [MIN, MAX]，
     * 目标是一块约 800ms 下完：块太大单块卡顿拖长首帧路径，太小则 Range 请求头开销与请求数占比升高。
     * 无预热期：ewma 直接取共享账本继承下来的实测速度，跨引擎实例已暖，首块之后立即自适应。
     */
    fun blockBytesFor(completedBlocks: Int, ewmaBytesPerMs: Double): Long {
        if (completedBlocks == 0) return MultiConnectionParams.FIRST_BLOCK_BYTES
        if (ewmaBytesPerMs.isNaN() || ewmaBytesPerMs <= 0.0) return MultiConnectionParams.MIN_BLOCK_BYTES
        val target = (ewmaBytesPerMs * MultiConnectionParams.TARGET_BLOCK_MS).roundToLong()
        return target.coerceIn(MultiConnectionParams.MIN_BLOCK_BYTES, MultiConnectionParams.MAX_BLOCK_BYTES)
    }

    /**
     * 挑候选，返回 [healths] 中的下标；空列表返回 -1。BTR 式测速加权调度：
     * 1) 全被拉黑（blockedUntilMs > nowMs）→ 取 blockedUntilMs 最小者（最早解禁），并列取下标小；
     * 2) 未拉黑集合里有「待探测」候选（无速度样本或速度低于最快节点 1/[MultiConnectionParams.SLOW_RATIO]、
     *    空闲、且从未被选中或距上次被选已过 [MultiConnectionParams.SLOW_REPROBE_MS]）→ 按 cursor
     *    正模轮询挑一个去探测：每个节点先各试一次（首探），慢节点到期重探；正在途的首探不被重复挑；
     * 3) 否则按实测速度平滑加权轮询（SWRR）：权重 = 速度（无样本按最快速度计），低于淘汰线的候选
     *    不参与分配（已被淘汰且未到重探时间），每挑一次被选中者的累计权重减去本轮权重总和。
     * 该分支不再看 inflight / failures：在途压力与失败退避分别由窗口、拉黑账本兜住。
     *
     * 速度样本有 TTL：共享账本继承下来的样本若超过 [MultiConnectionParams.SPEED_TTL_MS] 未刷新，
     * 视为无样本（参与「待探测」、不参与 fastest 与加权），过期节点到期即被重新实测。
     */
    fun pickCandidate(healths: List<CandidateHealth>, cursor: Int, nowMs: Long): Int {
        // 速度样本按 sampledAtMs 判 TTL：过期视为无样本（NaN），与从未有样本走同一套探测/加权路径
        fun effectiveSpeed(h: CandidateHealth): Double =
            if (h.sampledAtMs > 0L && nowMs - h.sampledAtMs > MultiConnectionParams.SPEED_TTL_MS) Double.NaN
            else h.speedBytesPerMs

        val size = healths.size
        if (size == 0) return -1
        // 未拉黑集合（blockedUntilMs <= nowMs，含恰好到期）
        val eligible = ArrayList<Int>(size)
        for (i in 0 until size) {
            if (healths[i].blockedUntilMs <= nowMs) eligible.add(i)
        }
        if (eligible.isEmpty()) {
            // 全部被拉黑：取最早解禁者；严格小于才替换，并列自然落在下标小者
            var best = 0
            for (i in 1 until size) {
                if (healths[i].blockedUntilMs < healths[best].blockedUntilMs) best = i
            }
            return best
        }
        // 最快实测速度（有效样本 = 非 NaN 且 > 0 且未过期）；无任何有效样本记为 NaN
        var fastest = Double.NaN
        for (i in eligible) {
            val speed = effectiveSpeed(healths[i])
            if (!speed.isNaN() && speed > 0.0 && (fastest.isNaN() || speed > fastest)) fastest = speed
        }
        val slowThreshold = if (fastest.isNaN()) Double.NaN else fastest / MultiConnectionParams.SLOW_RATIO
        // 待探测：无样本（含样本过期）或低于淘汰线，且空闲、且到了（重）探间隔
        val toProbe = ArrayList<Int>()
        for (i in eligible) {
            val h = healths[i]
            val speed = effectiveSpeed(h)
            val noSample = slowThreshold.isNaN() || speed.isNaN() || speed <= 0.0
            if (!noSample && speed >= slowThreshold) continue
            if (h.inflight != 0) continue
            if (h.lastSelectedAtMs != Long.MIN_VALUE &&
                nowMs - h.lastSelectedAtMs < MultiConnectionParams.SLOW_REPROBE_MS
            ) continue
            toProbe.add(i)
        }
        if (toProbe.isNotEmpty()) {
            // cursor 可能越界或为负，先归一到 [0, toProbe.size)
            val start = ((cursor % toProbe.size) + toProbe.size) % toProbe.size
            return toProbe[start]
        }
        // 加权池：速度 >= 淘汰线；无样本视为通过（尚在途的首探）
        val pool = ArrayList<Int>()
        for (i in eligible) {
            val h = healths[i]
            val speed = effectiveSpeed(h)
            if (slowThreshold.isNaN() || speed.isNaN() || speed <= 0.0 || speed >= slowThreshold) pool.add(i)
        }
        if (pool.isEmpty()) pool.addAll(eligible) // 理论不可达（最快者自身必过线），纯兜底
        // 平滑加权轮询：权重 = 速度，无样本按最快速度计（都没有则 1.0），下限防 0 权重饿死
        var totalWeight = 0.0
        var best = -1
        var bestWeight = Double.NEGATIVE_INFINITY
        for (i in pool) {
            val h = healths[i]
            val speed = effectiveSpeed(h)
            var w = when {
                !speed.isNaN() && speed > 0.0 -> speed
                !fastest.isNaN() && fastest > 0.0 -> fastest
                else -> 1.0
            }
            w = w.coerceAtLeast(1.0E-6)
            h.currentWeight += w
            totalWeight += w
            // 严格大于才替换：pool 按下标升序构建，并列自然落在下标小者
            if (h.currentWeight > bestWeight) {
                bestWeight = h.currentWeight
                best = i
            }
        }
        healths[best].currentWeight -= totalWeight
        return best
    }

    /**
     * 拉黑时长（指数退避）：failuresAfter < 1 返回 0；否则
     * min(BACKOFF_MAX_MS, BACKOFF_BASE_MS shl (failuresAfter - 1))。
     * 移位档位封顶 5（连续第 6 次失败起 BASE shl 5 已超上限，直接吃满 BACKOFF_MAX_MS），
     * 超大入参因此不再 shl 溢出成负数。
     */
    fun backoffMs(failuresAfter: Int): Long {
        if (failuresAfter < 1) return 0L
        val shift = (failuresAfter - 1).coerceAtMost(5)
        return (MultiConnectionParams.BACKOFF_BASE_MS shl shift)
            .coerceAtMost(MultiConnectionParams.BACKOFF_MAX_MS)
    }

    /**
     * 是否走多连接并发：开关打开 && scheme 为 http/https（大小写不敏感，null 视为不行）&&
     * length 不为 0（总长未知即负值不拦，未知总长同样可分块）&& 已过风控冷却
     * （nowMs >= riskBlockedUntilMs，含恰好到期）。
     */
    fun shouldUseMultiConnection(
        scheme: String?,
        length: Long,
        enabled: Boolean,
        riskBlockedUntilMs: Long,
        nowMs: Long
    ): Boolean {
        if (!enabled) return false
        if (length == 0L) return false
        if (nowMs < riskBlockedUntilMs) return false
        val s = scheme?.lowercase() ?: return false
        return s == "http" || s == "https"
    }

    /**
     * 412 Precondition Failed / 429 Too Many Requests 视为风控信号：调用方应记
     * [MultiConnectionParams.RISK_COOLDOWN_MS] 冷却并整体退回单连接，避免高并发请求继续触发风控。
     */
    fun isRiskResponse(responseCode: Int): Boolean = responseCode == 412 || responseCode == 429

    /**
     * 解析 `Content-Range: bytes a-b/total`：前缀大小写不敏感（部分服务器回 "Bytes"）、容忍首尾空白；
     * 格式非法或 a != expectedStart（Range 语义要求块起点严格对齐）返回 null；
     * total 为 `*` 时 totalBytes = [UNKNOWN_LENGTH]。
     */
    fun parseContentRange(header: String?, expectedStart: Long): ContentRangeInfo? {
        if (header == null) return null
        val trimmed = header.trim()
        if (!trimmed.startsWith("bytes", ignoreCase = true)) return null
        val rest = trimmed.substring(5).trim()
        val slash = rest.indexOf('/')
        if (slash <= 0) return null
        val dash = rest.indexOf('-')
        // dash 必须落在数字段内且在 slash 之前，否则 substring 越界/语义错
        if (dash <= 0 || dash >= slash) return null
        val start = rest.substring(0, dash).trim().toLongOrNull() ?: return null
        if (start != expectedStart) return null
        val end = rest.substring(dash + 1, slash).trim().toLongOrNull() ?: return null
        val totalPart = rest.substring(slash + 1).trim()
        val total = if (totalPart == "*") UNKNOWN_LENGTH else totalPart.toLongOrNull() ?: return null
        return ContentRangeInfo(start, end, total)
    }
}

/** 分块并发下载的可调参数（集中放一处，方便日后按实测调参）。 */
object MultiConnectionParams {
    /** 单次 open 的默认并发连接数。 */
    const val DEFAULT_CONCURRENCY = 8
    /** 块大小下限：速率无效（尚无有效样本 / 负值 / NaN）时的兜底块长。 */
    const val MIN_BLOCK_BYTES = 128L * 1024
    /** 每次 open 的首块大小：seek 后 64KB 即可读，慢链路上比 MIN 少等约 1 秒。 */
    const val FIRST_BLOCK_BYTES = 64L * 1024
    /** 块大小上限：自适应再快也不超此值，防单块长期占住读取窗口。 */
    const val MAX_BLOCK_BYTES = 2L * 1024 * 1024
    // 自适应目标：一块约 800ms 下完（ewmaBytesPerMs × TARGET_BLOCK_MS = 期望块长），
    // 高吞吐下的 Range 请求数约为 400ms 档的一半
    const val TARGET_BLOCK_MS = 800.0
    /** 速度样本有效期（毫秒）：超过此时长未刷新的样本视为无样本，该候选重新参与探测。 */
    const val SPEED_TTL_MS = 90_000L
    /** 计入速度样本的最小块字节数：小于它的块耗时被建连主导，不作为速度样本。 */
    const val MIN_SPEED_SAMPLE_BYTES = 32L * 1024
    /** 进程级账本的 host 条目上限：超出按访问序 LRU 淘汰最久未用的 host，防长会话内存无界。 */
    const val LEDGER_MAX_HOSTS = 64
    /** 单块内对同一候选的最大尝试次数，超过即换候选。 */
    const val MAX_ATTEMPTS_PER_BLOCK = 3
    // 指数退避基值：连续第 n 次失败拉黑 BASE << (n-1) 毫秒
    const val BACKOFF_BASE_MS = 3_000L
    // 指数退避上限
    const val BACKOFF_MAX_MS = 60_000L
    // 收到 412/429 后，整个进程退回单连接的冷却时长
    const val RISK_COOLDOWN_MS = 180_000L
    /** 读取指针领先窗口：在途 + 已完成未消费的块数上限（相对并发数的额外余量）。 */
    const val WINDOW_EXTRA_BLOCKS = 2
    // 数据读完的哨兵返回值；与 media3 的 C.RESULT_END_OF_INPUT 同值（引擎零依赖，不能直接引用 C）
    const val RESULT_END_OF_INPUT = -1
    // 块内换候选重试的退避基值（短退避：只拖住本块的重试节奏，与候选拉黑的 BACKOFF_BASE_MS 各管一段）
    const val RETRY_BASE_MS = 500L
    // 块内重试退避上限
    const val RETRY_MAX_MS = 2000L
    // 块耗时指数滑动平均的新样本权重：0.3 即最近约 3~4 块主导当前速率估计
    const val EWMA_ALPHA = 0.3
    // 慢速淘汰线：速度低于最快节点 1/SLOW_RATIO 的候选不再参与加权分配，等重探
    const val SLOW_RATIO = 12.0
    // 被淘汰 / 未探测候选的重探最小间隔（毫秒）
    const val SLOW_REPROBE_MS = 60_000L
    // read 等块就绪的单次等待时长：超时醒来重查终错/风控/数据到达，避免条件丢失时永久挂起
    const val WAIT_TIMEOUT_MS = 1000L
}

/**
 * 单个 CDN 候选的健康账目（由进程级共享账本 [CandidateLedger] 持有并在锁内读写，外部不得绕过账本改字段；
 * [uri] 为完整地址字符串，同一 host 在不同视频下 path+query 不同时由账本随时更新为最近一次的地址）。
 */
data class CandidateHealth(
    var uri: String,
    /** 连续失败次数（成功后由账本清零），决定拉黑时长。 */
    var failures: Int = 0,
    /** 拉黑截止时刻（毫秒）；<= 当前时刻视为已解禁。 */
    var blockedUntilMs: Long = 0L,
    /** 在途块数。 */
    var inflight: Int = 0,
    /** 该候选最近一次成功块的指数滑动速度（字节/毫秒）；NaN = 尚无样本 */
    var speedBytesPerMs: Double = Double.NaN,
    /** 最近一次被选中发请求的时刻（毫秒）；Long.MIN_VALUE = 从未 */
    var lastSelectedAtMs: Long = Long.MIN_VALUE,
    /** 平滑加权轮询（SWRR）的累计权重 */
    var currentWeight: Double = 0.0,
    /** 最近一次有效速度样本的记入时刻（毫秒）；0 = 无样本；超过 SPEED_TTL_MS 视为过期、按无样本重探。 */
    var sampledAtMs: Long = 0L,
)

/**
 * 简易 host 截取：`://` 之后到下一个 `/`、`?`、`#` 之前的片段（authority）；
 * 取不到 `://` 或截取结果为空时返回 url 本身。进程级账本按它把同一台 CDN
 * 在不同视频下的地址聚合到同一条账目上，跨引擎实例复用实测速度。
 */
internal fun hostOf(url: String): String {
    val schemeEnd = url.indexOf("://")
    if (schemeEnd < 0) return url
    val start = schemeEnd + 3
    val end = url.indexOfAny(charArrayOf('/', '?', '#'), start)
    val host = if (end < 0) url.substring(start) else url.substring(start, end)
    return host.ifEmpty { url }
}

/** Content-Range 解析结果：totalBytes < 0 表示总长未知（total 段为星号）——KDoc 里不能出现连续的斜杠星号，会嵌套开注释。 */
data class ContentRangeInfo(val start: Long, val end: Long, val totalBytes: Long)
