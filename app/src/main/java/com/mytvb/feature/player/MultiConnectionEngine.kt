package com.mytvb.feature.player

import okhttp3.Call
import okhttp3.Request
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.roundToLong

/**
 * 多连接分块并发下载（issue#200「集成 Bilibili 线程撕裂者」）。
 * 调度思路参考 MrTangLuyao/Bilibili-thread-ripper（MIT 许可）：Range 切块多连接并发、
 * 多 CDN 节点先探测再按实测速度加权分配（速度低于最快节点 1/12 的淘汰、到期重探）、
 * 412/429 风控退避。本文件是按上述思路的独立实现。
 */

/**
 * 非 206/200/412/429 的确定性失败响应（如 403/404/416）：携带状态码供上层按码分流。
 * 200（忽略 Range）与 412/429（风控）不抛它——两者有专门的整场切换语义（见 [MultiConnectionEngine]）。
 */
internal class MultiConnectionHttpException(val responseCode: Int, message: String) : IOException(message)

/** 块生命周期：排队（已入窗口、等 worker 认领）→ 在途 → 完成（数据备好、等 read 按序消费）。 */
private enum class BlockStatus { QUEUED, IN_FLIGHT, DONE }

/**
 * 引擎工作模式：
 * - PARALLEL：并发分块，worker 池干活，read 从有序块表按序交付；
 * - SWITCHING：open/read 线程正在锁外建单连接（中间态，worker 见之即退，其它线程到不了——切单由发起方自己做）；
 * - SINGLE：单连接顺序读（200 忽略 Range / 412/429 风控的整体回退形态）。
 */
private enum class Mode { PARALLEL, SWITCHING, SINGLE }

/** 单块一次网络尝试的结论：除 FAILED 外都终结本块的下载循环。 */
private enum class AttemptResult { DONE, RANGE_IGNORED, RISK_LIMITED, FAILED }

/** read 单轮持锁探测的结论。 */
private enum class ReadPoll { DELIVERED, WAIT, SWITCH_SINGLE, SINGLE_READ, END_OF_INPUT }

/** [ReadPoll] 的载荷：仅 DELIVERED 时 [bytesDelivered] 有意义。 */
private data class ReadPollResult(val action: ReadPoll, val bytesDelivered: Int = 0)

/** open 等待首个响应头的一轮持锁探测的结论。 */
private enum class OpenPoll { READY, SWITCH_SINGLE, WAIT }

/** [OpenPoll] 的载荷：仅 READY 时 [remainingBytes] 有意义；[event] 为 READY 时锁内拼好的 open 事件串（调用方锁外回调）。 */
private data class OpenPollResult(
    val action: OpenPoll,
    val remainingBytes: Long = 0,
    val event: String? = null,
)

/** 一个已调度块：区间 [start, start+length)；DONE 后 [data] 承载实际字节（请求区间越过真实文件尾时短于 length）。 */
private class Block(val start: Long, val length: Long) {
    var status = BlockStatus.QUEUED
    var data: ByteArray? = null
    // 认领时刻（clock 毫秒）：完成时结算本块速率样本（含建连 + 全程传输）
    var startedAtMs = 0L
}

/**
 * 多连接分块并发下载引擎（[MultiConnectionPlanner] 的运行时）：把一个 `bytes=position-` 请求
 * 切成定长块，并发数个 worker 在同一组 CDN 候选上拉不同块，read 按字节序交付，对上层呈现为
 * 一条普通的顺序流。服务端忽略 Range（对带 Range 的请求回 200）或触发风控（412/429）时，
 * 整场退回单连接顺序读；块内失败先短退避换候选，候选失败拉黑走指数退避。
 * 候选的速度 / 失败 / 拉黑账记在 [CandidateLedger]（默认实例私有，数据源可注入进程级共享实例，
 * 速度/淘汰结论跨引擎实例复用）；锁序固定为 引擎锁 → 账本锁，账本锁内不会再取引擎锁。
 *
 * 线程纪律（并发代码的正确性全押在这几条上）：
 * - 调用 open/read/close 的是播放器的单个加载线程，close 可能来自另一线程；
 * - 全部共享状态由 [lock] 一把锁保护；任何 OkHttp 调用（execute/close/cancel）、网络读写、
 *   [onRiskLimited] 回调一律在锁外执行——锁内只有取对象、改账本、块表操作这类纯内存动作；
 * - 每次 open、每次内部切模式、close 都使 [generation] 自增；worker 任何回写前先校验代数，
 *   过期结果直接丢弃（旧代 worker 收工前最后一次飞行的结果不会污染新一代状态）；
 * - 所有 await 都在重查条件的循环或限时等待里，wake 不依赖单次 signal 不丢；
 * - 进程级配额（[connectionBudget]）的 acquire/release 都在锁外：acquire 可中断，
 *   close 打断 worker 时其 InterruptedException 直上 [workerLoop] 收工，finally 的
 *   账本 release 与 activeCalls 记账仍配对执行。
 *
 * 零依赖：只用 Kotlin 标准库 + OkHttp + java.util.concurrent/java.io，可在 JVM 直编直跑。
 */
internal class MultiConnectionEngine(
    private val callFactory: Call.Factory,
    // 每个请求都带上（UA / Referer）：CDN 风控常按头指纹放行
    private val requestHeaders: Map<String, String>,
    private val concurrency: Int = MultiConnectionParams.DEFAULT_CONCURRENCY,
    // 单调毫秒时钟，测试可注入
    private val clock: () -> Long,
    // 收到 HTTP 412/429 时在锁外回调（每次都调）：上层据此记 RISK_COOLDOWN_MS 冷却
    private val onRiskLimited: () -> Unit,
    // 进程级总连接配额：多条流（视频 / 音频）同时加载时共享同一个信号量，封顶全局在途
    // 连接数；null = 不限。仅并发分块的块连接占用，单连接回退（SINGLE）不占
    private val connectionBudget: Semaphore? = null,
    // 诊断事件回调：引擎零依赖（不 import android.*），只吐紧凑的 key=value 事件串、不带
    // 前缀，日志由上层接 AppLog。持锁时只拼字符串存局部变量，回调一律在锁外执行；回调抛
    // 出的异常不得影响下载（见 [emit]，只吞 RuntimeException，不吞中断）
    private val onEvent: (String) -> Unit = {},
    // 候选账本（速度 / 失败 / 拉黑 / SWRR 权重的记账处）：默认私有实例，现有调用与测试不受
    // 影响；数据源注入进程级共享实例后，实测速度与淘汰结论跨引擎实例、跨视频复用
    private val ledger: CandidateLedger = CandidateLedger(),
) {

    @Volatile
    private var _responseHeaders: Map<String, List<String>> = emptyMap()

    /** 最近一次成功响应的响应头快照（只读，供上层透传） */
    val responseHeaders: Map<String, List<String>> get() = _responseHeaders

    // ===== 共享状态：全部只在 lock 内读写 =====
    private val lock = ReentrantLock()
    private val ready = lock.newCondition()

    private var closed = false
    private var opened = false
    // 代数：open / 内部切模式 / close 各自增；worker 回写前校验，过期直接丢弃
    private var generation = 0
    private var mode = Mode.PARALLEL
    // 本代候选地址（open 时去重）：挑候选 / 记账 / 发请求都按下标从它取地址，
    // 账目本体（速度 / 失败 / 拉黑 / 游标）在共享账本 [ledger] 里，跨引擎实例复用
    private var candidateUrls: List<String> = emptyList()
    // 读取指针（消费水位）与区间右端（UNKNOWN_LENGTH = 总长未知，等首块响应头补全）
    private var readPosition = 0L
    private var endExclusive = MultiConnectionPlanner.UNKNOWN_LENGTH
    // 已调度水位：下一个待调度块起点，连续推进、不重叠、不遗漏
    private var nextOffset = 0L
    // 当前块大小：首块 FIRST（64KB）起步，每完成一块按账本的全局速度自适应更新
    private var currentBlockBytes = MultiConnectionParams.FIRST_BLOCK_BYTES
    private var completedBlocks = 0
    // 已调度未消费的块表（按 start 升序维护；含排队 / 在途 / 完成三种状态）。
    // 规模被窗口上限（并发数 + 余量）封顶在个位数，线性查找足够。
    private val blocks = ArrayList<Block>()
    // close 汇总的 open 上下文：open 起点与起始时刻，每次 open 重置（锁内读写）
    private var openPosition = 0L
    private var openedAtMs = 0L
    // open 是否等到响应头 / 切单完成而正常返回。open 抛错（终错 / 关闭 / 中断）路径上游会
    // 补一次 close，那种 close 不打汇总（openCompleted 只在 open 正常退出的持锁路径置位）
    private var openCompleted = false
    // 排队块起点 FIFO：worker 按序认领——最早的块正是 read 最先要的
    private val queue = ArrayDeque<Long>()
    // 活跃 call 按块起点登记：close / 切模式时统一 cancel。SINGLE 的 call 单独走 singleCall
    private val activeCalls = HashMap<Long, Call>()

    // PARALLEL 整场失败信号：read 一看就抛、worker 一看就收工（如某块耗尽全部尝试、切单建连全败）
    private var terminalError: IOException? = null
    // 服务端忽略 Range（带 Range 的请求回了 200）：并发分块的前提不成立，read 切单连接
    private var rangeIgnored = false
    // 412/429 风控：同样切单连接；上层另收到 onRiskLimited 回调做冷却记账
    private var riskLimited = false
    // 首个 206 响应头已到达（worker 在读 body 前置位）：open 阻塞等待的就是它
    private var headersArrived = false

    // SINGLE 模式的唯一连接：read 线程独占读，close 可从别的线程关流
    private var singleCall: Call? = null
    private var singleStream: InputStream? = null

    private var executor: ExecutorService? = null

    private val workerCount = concurrency.coerceAtLeast(1)
    private val windowLimit = MultiConnectionPlanner.windowBlocks(concurrency)

    // ===== open：初始化与首批调度后阻塞，直到首个 206 响应头到达（或整场切单/终错/关闭） =====

    /**
     * 打开一条 `bytes=position-` 的并发流，返回剩余可读字节数（终点已知为 endExclusive - position，
     * 否则 [MultiConnectionPlanner.UNKNOWN_LENGTH]）。初始化与首批调度后阻塞，直到下列之一：
     * - 首个 206 响应头到达（worker 读 body 前置位 [headersArrived]）：按上式返回；
     * - 需切单连接（200 忽略 Range / 412、429 风控）：本线程锁外 [switchToSingle]，成功后同样返回；
     * - 整场终错（[terminalError]）：抛出该 IOException；
     * - 等待中被 close()：抛 IOException("DataSource closed")；
     * - 被中断：恢复中断标志后抛 InterruptedIOException。
     */
    fun open(candidates: List<String>, position: Long, length: Long): Long {
        var staleCalls: List<Call> = emptyList()
        var staleStream: InputStream? = null
        var stalePool: ExecutorService? = null
        lock.withLock {
            if (closed) throw IOException("DataSource closed")
            // 兜底：调用方没 close 就再次 open（media3 每次新实例不该发生；发生也别泄漏线程/连接）
            staleCalls = drainActiveCallsLocked()
            staleStream = singleStream
            stalePool = executor
            singleCall = null
            singleStream = null
            executor = null

            generation += 1
            val gen = generation
            // 候选去重后登记本代地址；账目从共享账本取（无则建、有则更新 uri），
            // 速度 / 失败 / 拉黑账不再随引擎实例重建，而是继承进程级实测结果
            candidateUrls = candidates.distinct()
            candidateUrls.forEach(ledger::healthFor)
            mode = Mode.PARALLEL
            readPosition = position
            endExclusive = if (length >= 0) position + length else MultiConnectionPlanner.UNKNOWN_LENGTH
            nextOffset = position
            currentBlockBytes = MultiConnectionParams.FIRST_BLOCK_BYTES
            completedBlocks = 0
            terminalError = null
            rangeIgnored = false
            riskLimited = false
            headersArrived = false
            blocks.clear()
            queue.clear()

            opened = true
            openCompleted = false
            openPosition = position
            openedAtMs = clock()
            _responseHeaders = emptyMap()
            // 线程池在锁内创建/启动：建线程是纯内存动作，不在"锁外才许 OkHttp"的禁区
            var seq = 0
            val pool = Executors.newFixedThreadPool(workerCount) { task ->
                seq += 1
                // 守护线程：宿主进程退出不被未 close 的引擎拦住
                Thread(task, "MultiConn-$gen-$seq").apply { isDaemon = true }
            }
            executor = pool
            repeat(workerCount) { pool.execute { workerLoop(gen) } }
            scheduleMoreLocked()
            ready.signalAll()
        }
        // 锁外收掉上一代：cancel 让旧代在途下载立刻失败，其回写被代数校验丢弃
        staleCalls.forEach { it.cancel() }
        staleStream?.let(::closeQuietly)
        stalePool?.shutdownNow()
        // 阻塞等首个响应头/整场切换：限时 await 循环，醒后重查全部条件，不依赖单次 signal
        try {
            while (true) {
                val poll = lock.withLock { openPollLocked(position) }
                when (poll.action) {
                    OpenPoll.READY -> {
                        // open 事件串在锁内拼好（openDoneEventLocked），这里锁外回调
                        poll.event?.let(::emit)
                        return poll.remainingBytes
                    }
                    // 切单要建连（网络 IO）：由 open 线程在锁外完成，切完回来重试
                    OpenPoll.SWITCH_SINGLE -> switchToSingle()
                    OpenPoll.WAIT -> Unit
                }
            }
        } catch (e: InterruptedException) {
            // 与 read 同款口径：恢复中断标志后转抛 InterruptedIOException——media3 加载链路只认 IOException
            Thread.currentThread().interrupt()
            throw InterruptedIOException("open interrupted while waiting for first response")
        }
    }

    /** open 等待循环的一轮持锁判定；WAIT 时顺带在锁内 timed await 过一轮再返回。 */
    private fun openPollLocked(position: Long): OpenPollResult {
        if (closed) throw IOException("DataSource closed")
        terminalError?.let { throw it }
        // 终点已到（有界请求 length=0 等极端入参）：无剩余数据，直接返回 0（read 也会立刻 EOF）
        if (endExclusive != MultiConnectionPlanner.UNKNOWN_LENGTH && readPosition >= endExclusive) {
            return OpenPollResult(OpenPoll.READY, 0L, openDoneEventLocked())
        }
        when (mode) {
            // 切单成功：单连接已建好，按剩余量返回
            Mode.SINGLE -> return OpenPollResult(OpenPoll.READY, remainingBytesForOpenLocked(position), openDoneEventLocked())
            // open 线程自己切单，本线程正常见不到 SWITCHING；防御等待
            Mode.SWITCHING -> Unit
            Mode.PARALLEL -> {
                // 200 忽略 Range / 412/429 风控：整场退回单连接（与 readPollLocked 同序）
                if (rangeIgnored || riskLimited) return OpenPollResult(OpenPoll.SWITCH_SINGLE)
                if (headersArrived) {
                    return OpenPollResult(OpenPoll.READY, remainingBytesForOpenLocked(position), openDoneEventLocked())
                }
            }
        }
        // 什么都没等到：限时等待，醒来由循环头重查终错/风控/响应头到达（状态变化处都有 signalAll）
        ready.await(MultiConnectionParams.WAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        return OpenPollResult(OpenPoll.WAIT)
    }

    /** open 正常退出时的事件串（锁内拼、调用方锁外回调）；顺带置位 openCompleted 供 close 汇总判定。 */
    private fun openDoneEventLocked(): String {
        openCompleted = true
        val totalBytes = if (endExclusive == MultiConnectionPlanner.UNKNOWN_LENGTH) "unknown" else endExclusive.toString()
        return "open mode=${if (mode == Mode.SINGLE) "single" else "parallel"} " +
            "totalBytes=$totalBytes waitMs=${clock() - openedAtMs}"
    }

    /** open 的返回值：终点已知为 endExclusive - position，否则 [MultiConnectionPlanner.UNKNOWN_LENGTH]。 */
    private fun remainingBytesForOpenLocked(position: Long): Long =
        if (endExclusive == MultiConnectionPlanner.UNKNOWN_LENGTH) MultiConnectionPlanner.UNKNOWN_LENGTH
        else endExclusive - position

    // ===== read：阻塞直到数据就绪；返回读到的字节数或 RESULT_END_OF_INPUT =====

    fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        try {
            while (true) {
                val (action, delivered) = lock.withLock {
                    val result = readPollLocked(buffer, offset, length)
                    if (result.action == ReadPoll.WAIT) {
                        // 块未就绪：限时等待，醒来重查终错/风控/数据到达（状态变化处都有 signalAll）
                        ready.await(MultiConnectionParams.WAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    }
                    result
                }
                when (action) {
                    ReadPoll.DELIVERED -> return delivered
                    ReadPoll.END_OF_INPUT -> return MultiConnectionParams.RESULT_END_OF_INPUT
                    ReadPoll.WAIT -> continue
                    // 切单要建连（网络 IO）：由 read 线程在锁外完成，切完回来重试
                    ReadPoll.SWITCH_SINGLE -> switchToSingle()
                    ReadPoll.SINGLE_READ -> return readSingle(buffer, offset, length)
                }
            }
        } catch (e: InterruptedException) {
            // 加载线程被打断 = 宿主在收摊：恢复中断标志后转抛 InterruptedIOException——
            // media3 加载链路（DataSource.read）只认 IOException，裸的 InterruptedException
            // 是受检异常之外的 Error 通道，会击穿播放线程
            Thread.currentThread().interrupt()
            throw InterruptedIOException("read interrupted while waiting for data")
        }
    }

    /** read 的一轮持锁判定；WAIT 时顺带在锁内 timed await 过一轮再返回。 */
    private fun readPollLocked(buffer: ByteArray, offset: Int, length: Int): ReadPollResult {
        if (closed) throw IOException("DataSource closed")
        if (!opened) throw IllegalStateException("read() before open()")
        // 全部请求数据已到手 → 干净 EOF。放在终错判定之前：越界探测块的失败
        // （EOF 收口后残留的 416）不该遮住"要的数据一字不少已交付"这个事实。
        if (endExclusive != MultiConnectionPlanner.UNKNOWN_LENGTH && readPosition >= endExclusive) {
            return ReadPollResult(ReadPoll.END_OF_INPUT)
        }
        terminalError?.let { throw it }
        return when (mode) {
            Mode.SINGLE -> ReadPollResult(ReadPoll.SINGLE_READ)
            // read 线程自己切单，本线程正常见不到 SWITCHING；防御等待
            Mode.SWITCHING -> ReadPollResult(ReadPoll.WAIT)
            Mode.PARALLEL -> {
                // 200 忽略 Range / 412/429 风控：整场退回单连接（在途块随切单一并取消）
                if (rangeIgnored || riskLimited) return ReadPollResult(ReadPoll.SWITCH_SINGLE)
                val block = findBlockCoveringLocked(readPosition) ?: return ReadPollResult(ReadPoll.WAIT)
                if (block.status != BlockStatus.DONE) return ReadPollResult(ReadPoll.WAIT)
                val data = block.data!!
                val within = (readPosition - block.start).toInt()
                if (within >= data.size) {
                    // 块被 EOF 截断且指针已越过实际数据：真实终点就在这（防御分支，
                    // 正常路径已被上面的 endExclusive EOI 检查拦住）
                    return ReadPollResult(ReadPoll.END_OF_INPUT)
                }
                val n = minOf(length, data.size - within)
                if (n <= 0) return ReadPollResult(ReadPoll.DELIVERED, 0)
                System.arraycopy(data, within, buffer, offset, n)
                readPosition += n
                if (within + n >= data.size) {
                    // 本块耗尽：出表让出窗口，触发补调度并唤醒等窗口的 worker
                    blocks.remove(block)
                    scheduleMoreLocked()
                    ready.signalAll()
                }
                ReadPollResult(ReadPoll.DELIVERED, n)
            }
        }
    }

    /** SINGLE 模式锁外读 body：已知剩余量时不超过 endExclusive；EOF 返回哨兵。 */
    private fun readSingle(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length <= 0) return 0
        val (stream, toRead) = lock.withLock {
            if (closed) throw IOException("DataSource closed")
            if (endExclusive != MultiConnectionPlanner.UNKNOWN_LENGTH && readPosition >= endExclusive) {
                return MultiConnectionParams.RESULT_END_OF_INPUT
            }
            val stream = singleStream ?: throw IOException("single connection lost")
            val toRead = if (endExclusive == MultiConnectionPlanner.UNKNOWN_LENGTH) length
            else minOf(length.toLong(), endExclusive - readPosition).toInt()
            if (toRead <= 0) return MultiConnectionParams.RESULT_END_OF_INPUT
            stream to toRead
        }
        // 锁外网络读（read 线程独占该流）；close 并发关流时表现为此处抛 IOException
        val n = stream.read(buffer, offset, toRead)
        if (n < 0) return MultiConnectionParams.RESULT_END_OF_INPUT
        lock.withLock {
            if (closed) throw IOException("DataSource closed")
            readPosition += n
        }
        return n
    }

    // ===== 切单连接（由 open/read 线程发起：建连是网络 IO，不能持锁）=====

    private fun switchToSingle() {
        var staleCalls: List<Call> = emptyList()
        var switchReason = "range_ignored"
        lock.withLock {
            if (closed) throw IOException("DataSource closed")
            // 切单原因（诊断事件用）：两标志同置时取 riskLimited（更晚置位、语义更具体）
            switchReason = if (riskLimited) "risk_limited" else "range_ignored"
            generation += 1
            // 锁内只做登记表出列，cancel 统一挪到锁外（锁内不做任何 OkHttp 调用）
            staleCalls = drainActiveCallsLocked()
            blocks.clear()
            queue.clear()
            mode = Mode.SWITCHING
            ready.signalAll()
        }
        staleCalls.forEach { it.cancel() }
        // readPosition / endExclusive 保留：单连接从消费水位续读
        var lastError: IOException? = null
        var tried = 0
        for (idx in candidateTryOrder()) {
            tried += 1
            lock.withLock {
                if (closed) throw IOException("DataSource closed")
            }
            val url = candidateUrls[idx]
            try {
                val request = try {
                    Request.Builder()
                        .url(url)
                        .header("Range", singleRangeHeader())
                        .apply {
                            for ((name, value) in requestHeaders) header(name, value)
                        }
                        .build()
                } catch (e: IllegalArgumentException) {
                    // 地址非法抛的是 IAE 不是 IOE：转成失败换下一个候选，别击穿 read 线程
                    throw IOException("Bad candidate url: ${e.message}", e)
                }
                val call = callFactory.newCall(request)
                val response = call.execute()
                var success = false
                try {
                    val code = response.code
                    // 200 只有读位置为 0 时才可接受：Range 被忽略时 200 的 body 从文件头开始，
                    // readPosition > 0 会整体错位——宁失败换候选，绝不静默错位交付
                    val acceptable = code == 206 || (code == 200 && readPosition == 0L)
                    if (!acceptable) throw MultiConnectionHttpException(code, "HTTP $code")
                    val snapshot = response.headers.toMultimap()
                    val stream = response.body?.byteStream() ?: throw IOException("Empty response body")
                    var switchEvent: String? = null
                    lock.withLock {
                        if (closed) throw IOException("DataSource closed")
                        singleCall = call
                        singleStream = stream
                        _responseHeaders = snapshot
                        mode = Mode.SINGLE
                        // 锁内拼好切单成功事件，锁外回调
                        switchEvent = "switch_single reason=$switchReason host=${hostOf(url)} code=$code position=$readPosition"
                        ready.signalAll()
                    }
                    switchEvent?.let(::emit)
                    success = true
                } finally {
                    if (!success) response.close()
                }
                return
            } catch (e: IOException) {
                lastError = e
                // 该候选记一次失败与拉黑退避（进程级账本），换下一个
                ledger.recordFailure(url, clock())
            }
        }
        // 全部候选失败：置终错（下一次 read 立刻抛，不会卡在 SWITCHING），并按规格上抛最后一个
        val error = lastError ?: IOException("Failed to open single connection")
        var failEvent: String? = null
        lock.withLock {
            if (!closed && terminalError == null) terminalError = error
            failEvent = "switch_single_failed tried=$tried error=${errorDesc(error)}"
            ready.signalAll()
        }
        failEvent?.let(::emit)
        // 切单建连全败的抛出也按终错口径打一条，与 block_failed 的终错事件互补
        emit("terminal error=${errorDesc(error)}")
        throw error
    }

    /** 单连接建连的候选尝试顺序：未拉黑者优先，各组内保持原下标序（顺序由账本按拉黑账给出）。 */
    private fun candidateTryOrder(): List<Int> = ledger.tryOrder(candidateUrls, clock())

    /** SINGLE 请求的 Range 头：从消费水位读到 endExclusive（未知则到文件尾）。 */
    private fun singleRangeHeader(): String =
        if (endExclusive == MultiConnectionPlanner.UNKNOWN_LENGTH) "bytes=$readPosition-"
        else "bytes=$readPosition-${endExclusive - 1}"

    // ===== worker（线程池侧）：认领 → 下载 → 回写，循环至收工 =====

    private fun workerLoop(gen: Int) {
        try {
            while (true) {
                val block = claimBlock(gen) ?: return
                downloadBlock(gen, block)
            }
        } catch (e: InterruptedException) {
            // shutdownNow（close）的打断：恢复中断标志后收工。被打断必然伴随 close 已清表升代，
            // 块表已被清，不存在无人认领的在途块残留
            Thread.currentThread().interrupt()
        } catch (e: RuntimeException) {
            // 引擎 bug 不许拖死 read：转成终错让调用方立刻看到，而不是块永远挂在 IN_FLIGHT
            failTerminal(gen, IOException("worker crashed: ${e.javaClass.simpleName}: ${e.message}", e))
        }
    }

    /** 持锁认领一个排队块；收工条件满足（关闭/代数过期/非 PARALLEL/终错）返回 null 退出 worker。 */
    private fun claimBlock(gen: Int): Block? {
        lock.withLock {
            while (true) {
                if (closed || generation != gen || mode != Mode.PARALLEL || terminalError != null) return null
                val start = queue.removeFirstOrNull()
                if (start == null) {
                    // 无任务：等任何状态变化（新块入队 / 切模式 / close），唤醒后重查全部条件
                    ready.await()
                    continue
                }
                val block = blocks.firstOrNull { it.start == start } ?: continue // 已被 EOF 收口裁掉：换下一个
                if (block.status != BlockStatus.QUEUED) continue
                block.status = BlockStatus.IN_FLIGHT
                block.startedAtMs = clock()
                return block
            }
        }
    }

    /** 置整场终错并唤醒 read（代数已过期或已关闭则忽略）。 */
    private fun failTerminal(gen: Int, error: IOException) {
        var event: String? = null
        lock.withLock {
            if (closed || generation != gen) return
            if (terminalError == null) terminalError = error
            // 锁内拼好事件，锁外回调
            event = "terminal error=${errorDesc(error)}"
            ready.signalAll()
        }
        event?.let(::emit)
    }

    /**
     * 下载一个块：最多 MAX_ATTEMPTS_PER_BLOCK 次尝试，每次失败短退避后换候选。
     * RANGE_IGNORED / RISK_LIMITED 直接结束本块（read 会切单），成功回写后结束；
     * 响应体读不满且不能证明是「区间越过真实文件尾」时按失败处理（换候选重试）。
     */
    private fun downloadBlock(gen: Int, block: Block) {
        var attempt = 1
        var lastError: IOException? = null
        while (true) {
            // ---- 持引擎锁：代数校验 + 挑候选；锁内调账本 pickAndClaim（锁序固定：引擎锁 → 账本锁，
            //      占用 inflight / 游标推进 / 选中时刻都由账本在同一次调用内完成）----
            var idx = -1
            lock.withLock {
                if (closed || generation != gen || mode != Mode.PARALLEL || terminalError != null) return
                if (blocks.firstOrNull { it.start == block.start } !== block) return // 已被收口裁掉：无需再下
                idx = ledger.pickAndClaim(candidateUrls, clock())
            }
            val url = if (idx >= 0) candidateUrls[idx] else null
            var outcome = AttemptResult.FAILED
            // 风控响应码（412/429）：响应处理处在锁外，worker 线程局部，供 risk_limited 事件用
            var riskCode = 0
            var data: ByteArray? = null
            var info: ContentRangeInfo? = null
            var snapshot: Map<String, List<String>>? = null
            // 期望 body 长度：短读判定的基准（endExclusive 可能刚被本块响应头补全）
            var expected = 0L
            // 进程级配额许可只在 acquire 成功后持有：被中断的 acquire（InterruptedException）
            // 不占许可、不计作本块的失败尝试，finally 里据此判断是否释放
            var budgetHeld = false
            try {
                if (url != null) {
                    // 锁外可中断获取总连接许可（每条在途块连接一个，建连前占住）：
                    // close 打断 worker 时 acquire 抛 InterruptedException，不被下面的
                    // catch 捕获、直上 workerLoop 收工；此时 call/账本占用尚未释放，
                    // finally 的记账（ledger.release 与 activeCalls.remove）仍配对执行
                    connectionBudget?.acquire()
                    budgetHeld = true
                    val request = Request.Builder()
                        .url(url)
                        .header("Range", blockRangeHeader(block))
                        .apply {
                            for ((name, value) in requestHeaders) header(name, value)
                        }
                        .build()
                    val call = callFactory.newCall(request)
                    // 登记进活跃表供 close / 切模式 cancel（锁内只放 map，纯内存动作）
                    lock.withLock { activeCalls[block.start] = call }
                    val response = call.execute()
                    try {
                        when (val code = response.code) {
                            200 -> outcome = AttemptResult.RANGE_IGNORED
                            412, 429 -> {
                                outcome = AttemptResult.RISK_LIMITED
                                riskCode = code
                            }
                            else -> {
                                if (code != 206) throw MultiConnectionHttpException(code, "HTTP $code")
                                // Range 语义要求响应起点与请求起点严格对齐，不对即坏响应
                                val parsed = MultiConnectionPlanner.parseContentRange(
                                    response.header("Content-Range"), block.start
                                ) ?: throw IOException("Bad Content-Range")
                                info = parsed
                                // 首个 206 响应头到达：读 body 之前先持锁回写一次——阻塞中的 open
                                // 立刻返回、其余 worker 立刻开始并行下载后续块（不等首块 body 读完）
                                val headerSnapshot = response.headers.toMultimap()
                                snapshot = headerSnapshot
                                lock.withLock {
                                    publishHeadersArrivedLocked(gen, parsed, headerSnapshot)
                                }.forEach { it.cancel() }
                                // 期望长度：endExclusive 可能刚被本块响应头补全，用补全后的值
                                expected = expectedBodyBytes(block)
                                data = readBodyInto(response.body?.byteStream(), expected)
                                // 短读严格化：读不满期望长度时，只有「区间越过真实文件尾」才是
                                // 合法截断；服务端中途断流一律按失败处理，绝不静默当文件尾
                                if (data.size < expected) {
                                    val totalBytes = parsed.totalBytes
                                    if (totalBytes < 0 || block.start + data.size != totalBytes) {
                                        throw IOException("short read: expected=$expected got=${data.size}")
                                    }
                                }
                                outcome = AttemptResult.DONE
                            }
                        }
                    } finally {
                        response.close()
                    }
                } else {
                    // pickAndClaim 返回 -1（候选列表为空）：按失败处理
                    lastError = IOException("No CDN candidate available")
                }
            } catch (e: IOException) {
                lastError = e
            } catch (e: IllegalArgumentException) {
                // 候选地址非法（Request.Builder.url 抛 IAE）：转成失败走退避换候选
                lastError = IOException("Bad candidate url: ${e.message}", e)
            } finally {
                // 响应已关闭（body 读完 / 提前失败），归还进程级配额许可（acquire 成功过才释放）
                if (budgetHeld) connectionBudget?.release()
                // 无论成败：注销活跃 call、回收账本占用（与 pickAndClaim 的 inflight++ 严格配对，
                // 中断路径也走这里）
                lock.withLock {
                    activeCalls.remove(block.start)
                    if (url != null) ledger.release(url)
                }
            }
            when (outcome) {
                AttemptResult.DONE -> {
                    val (toCancel, probeEvent) = lock.withLock {
                        if (closed || generation != gen) return
                        if (blocks.firstOrNull { it.start == block.start } !== block) return
                        // 成功即清零该候选的连续失败账（recordSuccess 内完成）并回写块
                        commitBlockLocked(block, url!!, data!!, info!!, snapshot!!, expected)
                    }
                    // 该 host 首个速度样本的 probe 事件：锁内拼好，这里锁外回调
                    probeEvent?.let(::emit)
                    // 终点收口可能裁掉了在途的越界块：锁外 cancel，让它们的失败路径安静退场
                    toCancel.forEach { it.cancel() }
                    return
                }
                AttemptResult.RANGE_IGNORED -> {
                    var event: String? = null
                    lock.withLock {
                        if (!closed && generation == gen) {
                            rangeIgnored = true
                            event = "range_ignored host=${if (url != null) hostOf(url) else "none"}"
                            ready.signalAll()
                        }
                    }
                    event?.let(::emit)
                    return
                }
                AttemptResult.RISK_LIMITED -> {
                    // 规格顺序：关响应（上面 finally）→ 锁外回调（每次都调）→ 持锁置位
                    onRiskLimited()
                    var event: String? = null
                    lock.withLock {
                        if (!closed && generation == gen) {
                            riskLimited = true
                            event = "risk_limited code=$riskCode host=${if (url != null) hostOf(url) else "none"}"
                            ready.signalAll()
                        }
                    }
                    event?.let(::emit)
                    return
                }
                AttemptResult.FAILED -> {
                    val error = lastError ?: IOException("block download failed")
                    var event: String? = null
                    // 收工标记：尝试额度用尽或块已被裁。不能用 withLock lambda 内的非局部
                    // return 收工——那会连锁外的 emit 一起跳过，block_failed 就丢了
                    var exhausted = false
                    lock.withLock {
                        if (closed || generation != gen) {
                            exhausted = true
                            return@withLock
                        }
                        val stillRelevant = blocks.firstOrNull { it.start == block.start } === block
                        if (attempt >= MultiConnectionParams.MAX_ATTEMPTS_PER_BLOCK) {
                            // 尝试额度用尽：整场终错，read 一读就抛（块已被收口裁掉的除外，
                            // 被裁的块本就没有终错可言，静默退场不打事件）
                            if (stillRelevant) {
                                if (terminalError == null) terminalError = error
                                event = "block_failed start=${block.start} attempts=${MultiConnectionParams.MAX_ATTEMPTS_PER_BLOCK} " +
                                    "host=${if (url != null) hostOf(url) else "none"} error=${errorDesc(error)}"
                            }
                            ready.signalAll()
                            exhausted = true
                        } else if (!stillRelevant) {
                            // 块已被收口裁掉：不会真重试（下一轮持锁校验也过不了），不打事件
                            exhausted = true
                        } else {
                            var blockedMs = 0L
                            var candidateFailures = 0
                            if (url != null) {
                                // 拉黑该候选（指数退避，进程级账本），下轮挑候选自然避开；
                                // 事件里的失败数 / 退避时长取该候选的共享账目（recordFailure 之后读）
                                ledger.recordFailure(url, clock())
                                val health = ledger.healthFor(url)
                                candidateFailures = health.failures
                                blockedMs = MultiConnectionPlanner.backoffMs(health.failures)
                            }
                            // 持锁短退避（await 期间锁已释放）：close / 切模式 signalAll 立即唤醒；
                            // 醒来由循环头重查关闭 / 代数 / 终错，过期就地收工
                            val backoffMs = minOf(
                                MultiConnectionParams.RETRY_MAX_MS,
                                MultiConnectionParams.RETRY_BASE_MS shl (attempt - 1)
                            )
                            // 锁内拼好重试事件（await 抛中断时不会走到 emit），锁外回调
                            event = "block_retry start=${block.start} attempt=$attempt/${MultiConnectionParams.MAX_ATTEMPTS_PER_BLOCK} " +
                                "host=${if (url != null) hostOf(url) else "none"} " +
                                "candidate_failures=$candidateFailures " +
                                "backoff_ms=$blockedMs error=${errorDesc(error)}"
                            ready.await(backoffMs, TimeUnit.MILLISECONDS)
                        }
                    }
                    event?.let(::emit)
                    if (exhausted) return
                    attempt += 1
                }
            }
        }
    }

    /** 块请求的 Range 头：闭区间 [start, start+length-1]，直接可写 `bytes=a-b`。 */
    private fun blockRangeHeader(block: Block): String =
        "bytes=${block.start}-${block.start + block.length - 1}"

    /**
     * 读 body 直到填满 expected 或 EOF；返回实际字节。读不满时是否为合法的文件尾截断由调用方
     * 按 Content-Range total 判定（见 [downloadBlock]），本方法不做取舍。
     */
    private fun readBodyInto(stream: InputStream?, expected: Long): ByteArray {
        if (stream == null) throw IOException("Empty response body")
        // expected ≤ MAX_BLOCK_BYTES(2MB)，Long→Int 收窄安全
        val buffer = ByteArray(expected.toInt())
        var filled = 0
        while (filled < buffer.size) {
            val n = stream.read(buffer, filled, buffer.size - filled)
            if (n < 0) break
            filled += n
        }
        return if (filled == buffer.size) buffer else buffer.copyOf(filled)
    }

    /**
     * 块响应体的期望长度：endExclusive 已知时不超过终点（endExclusive 可能刚被本块响应头的
     * Content-Range 补全，用补全后的值），总长未知时为整个块。在读 body 前调用，
     * 持引擎锁只读一个字段。
     */
    private fun expectedBodyBytes(block: Block): Long = lock.withLock {
        if (endExclusive == MultiConnectionPlanner.UNKNOWN_LENGTH) block.length
        else minOf(block.length, endExclusive - block.start)
    }

    // ===== 持锁回写与调度 =====

    /**
     * 首个 206 响应头到达（worker 在读 body 前调用）：快照响应头、按需补全总长终点、放行后续块
     * 并行下载、唤醒阻塞中的 open。代数/关闭/模式校验不过时静默跳过（本块结果随后由 commit
     * 阶段的同款校验丢弃）。返回应 cancel 的越界在途 call（调用方锁外 cancel）。
     * 与 [commitBlockLocked] 的总长补全幂等。
     */
    private fun publishHeadersArrivedLocked(
        gen: Int,
        info: ContentRangeInfo,
        snapshot: Map<String, List<String>>,
    ): List<Call> {
        if (closed || generation != gen || mode != Mode.PARALLEL) return emptyList()
        _responseHeaders = snapshot
        var cancelled: List<Call> = emptyList()
        if (endExclusive == MultiConnectionPlanner.UNKNOWN_LENGTH &&
            info.totalBytes != MultiConnectionPlanner.UNKNOWN_LENGTH
        ) {
            // 总长已知：补全终点并裁掉越界在途块（cancel 由调用方锁外执行）
            endExclusive = info.totalBytes
            cancelled = purgeBeyondEndLocked()
        }
        headersArrived = true
        scheduleMoreLocked()
        ready.signalAll()
        return cancelled
    }

    /**
     * 块完成回写（代数与在表校验已由调用方完成）：快照响应头、按需补全/收口 endExclusive、
     * 记速度账与自适应块大小、补调度。速度账记进共享账本（[CandidateLedger.recordSuccess]
     * 清零该候选失败并按 EWMA 更新该 host 速度，加权调度的依据；失败路径不改速度），
     * 全局块速度喂 [CandidateLedger.noteBlockCompleted]，块大小自适应读账本的全局速度。
     * [expected] 为本次读 body 的期望长度：data 短于它必然是已判定合法的文件尾截断
     * （调用方区间越过真实文件尾），此时以实际字节收口终点（endExclusive 与真实尾一致时
     * 为空操作）；断流短读走不到这里（在 [downloadBlock] 已转失败重试）。
     * 返回「应 cancel 的越界在途 call（调用方锁外 cancel）」与「该 host 首个有效速度样本的
     * probe 事件串（锁内拼好，调用方锁外回调；非首个样本为 null）」。
     */
    private fun commitBlockLocked(
        block: Block,
        url: String,
        data: ByteArray,
        info: ContentRangeInfo,
        snapshot: Map<String, List<String>>,
        expected: Long,
    ): Pair<List<Call>, String?> {
        _responseHeaders = snapshot
        var endAdjusted = false
        if (endExclusive == MultiConnectionPlanner.UNKNOWN_LENGTH &&
            info.totalBytes != MultiConnectionPlanner.UNKNOWN_LENGTH
        ) {
            // 总长未知：首个成功响应的 Content-Range total 补全终点，放开并发窗口
            endExclusive = info.totalBytes
            endAdjusted = true
        }
        if (data.size < expected) {
            // 合法的文件尾截断：调用方传入的区间越过真实文件尾，以实际字节收口终点并裁掉
            // 越界块，让 read 干净 EOF；终点本就等于实际末尾时为空操作
            val actualEnd = block.start + data.size
            if (endExclusive != actualEnd) {
                endExclusive = actualEnd
                endAdjusted = true
            }
        }
        val toCancel = if (endAdjusted) purgeBeyondEndLocked() else emptyList()
        block.data = data
        block.status = BlockStatus.DONE
        // 速率样本 → 账本 EWMA → 自适应下一块大小：账本继承的实测速度跨引擎已暖，
        // 首块之后立即自适应（无预热期）
        val elapsedMs = clock() - block.startedAtMs
        val sample = ledger.recordSuccess(url, data.size.toLong(), elapsedMs, clock())
        ledger.noteBlockCompleted(data.size.toLong(), elapsedMs)
        completedBlocks += 1
        currentBlockBytes = MultiConnectionPlanner.blockBytesFor(completedBlocks, ledger.blockSpeedBytesPerMs)
        scheduleMoreLocked()
        ready.signalAll()
        // 该 host 首个有效速度样本、或慢节点到期重探的样本：锁内拼好 probe 事件，调用方锁外回调
        // （其余样本不打，避免每段刷屏）
        val probeEvent = if (sample.notable) {
            "probe host=${hostOf(url)} " +
                "kbps=${(sample.speedBytesPerMs * 8).roundToLong()} " +
                "block_bytes=${data.size} cost_ms=$elapsedMs"
        } else null
        return toCancel to probeEvent
    }

    /**
     * 补调度：把 [nextOffset, endExclusive) 尽量填满读取窗口（窗口上限约束
     * 排队 + 在途 + 已完成未消费的总块数）。总长未知时只放行 1 个未消费块
     * （在途或排队）——首块用响应头探测总长，确定后才放开到窗口上限并发；
     * 不能只看 IN_FLIGHT：open 先行调度出的排队块会让窗口在探测前就打满。
     * 调用点：open 首批调度、首个 206 响应头到达（[publishHeadersArrivedLocked]）、
     * 块完成（[commitBlockLocked]）与 read 消费完一块。
     */
    private fun scheduleMoreLocked() {
        while (true) {
            if (endExclusive != MultiConnectionPlanner.UNKNOWN_LENGTH && nextOffset >= endExclusive) return
            if (endExclusive == MultiConnectionPlanner.UNKNOWN_LENGTH && blocks.isNotEmpty()) return
            if (blocks.size >= windowLimit) return
            val range = MultiConnectionPlanner.nextBlockRange(nextOffset, endExclusive, currentBlockBytes) ?: return
            blocks.add(Block(range.first, range.last - range.first + 1))
            queue.addLast(range.first)
            nextOffset = range.last + 1
        }
    }

    /** 裁掉完全落在新终点之外的已调度块；在途者连同其 call 一起出列（返回待 cancel）。 */
    private fun purgeBeyondEndLocked(): List<Call> {
        val cancelled = ArrayList<Call>()
        val iterator = blocks.iterator()
        while (iterator.hasNext()) {
            val block = iterator.next()
            if (block.start >= endExclusive) {
                iterator.remove()
                queue.remove(block.start)
                activeCalls.remove(block.start)?.let { cancelled.add(it) }
            }
        }
        return cancelled
    }

    /** 定位起点 ≤ position 的最后一个块，且 position 落在块区间内。 */
    private fun findBlockCoveringLocked(position: Long): Block? {
        var candidate: Block? = null
        for (block in blocks) {
            if (block.start > position) break
            candidate = block
        }
        if (candidate != null && position < candidate.start + candidate.length) return candidate
        return null
    }

    /** 取走全部活跃 call 并清空登记表；cancel 由调用方锁外执行。 */
    private fun drainActiveCallsLocked(): List<Call> {
        val calls = ArrayList(activeCalls.values)
        activeCalls.clear()
        return calls
    }

    // ===== close =====

    fun close() {
        var calls: List<Call> = emptyList()
        var stream: InputStream? = null
        var pool: ExecutorService? = null
        var summaryEvent: String? = null
        lock.withLock {
            if (closed) return
            closed = true
            generation += 1
            // 锁内只出列不执行 OkHttp 调用；cancel / 关流 / 关线程池在锁外
            calls = drainActiveCallsLocked()
            singleCall?.let { calls = calls + it }
            stream = singleStream
            pool = executor
            singleCall = null
            singleStream = null
            executor = null
            blocks.clear()
            queue.clear()
            // close 汇总（锁内只读字段拼串，锁外回调）：仅本次实例成功 open 过才打——
            // open 抛错路径上游也会补一次 close，那种 close 不打，免得污染正常会话统计。
            // 全局块速度读共享账本；kbps 按 字节/毫秒 × 8 = kbit/s 口径输出
            if (openCompleted) {
                val blockSpeed = ledger.blockSpeedBytesPerMs
                val ewmaKbps = if (blockSpeed.isNaN()) -1L else (blockSpeed * 8).roundToLong()
                summaryEvent = "close bytes=${readPosition - openPosition} blocks_done=$completedBlocks " +
                    "mode=${if (mode == Mode.SINGLE) "SINGLE" else "PARALLEL"} lived_ms=${clock() - openedAtMs} " +
                    "block_bytes=$currentBlockBytes ewma_kbps=$ewmaKbps candidates=${candidateUrls.size}"
            }
            ready.signalAll()
        }
        calls.forEach { it.cancel() }
        stream?.let(::closeQuietly)
        pool?.shutdownNow()
        summaryEvent?.let(::emit)
    }

    /** 关流容忍失败：连接交给连接池回收，不影响 close 语义。 */
    private fun closeQuietly(stream: InputStream) {
        try {
            stream.close()
        } catch (e: IOException) {
            // 无计可施，吞掉（runCatching 会连 InterruptedException 一起吞，故用具体类型）
        }
    }

    // ===== 诊断事件（引擎零依赖：只吐紧凑的 key=value 串，日志由上层接 AppLog）=====

    /**
     * 事件回调出口：所有事件点都先在锁内拼好字符串，出锁后经这里回调上层。回调抛出的
     * 任何异常不得影响下载——只 catch RuntimeException（诊断回调不该吞 InterruptedException，
     * runCatching 会把它一起吞掉，故不用）。
     */
    private fun emit(event: String) {
        try {
            onEvent(event)
        } catch (e: RuntimeException) {
            // 诊断回调的异常与下载无关，吞掉即可
        }
    }

    /** 事件串用的 host：取 `://` 之后到下一个 `/` 或 `?` 之前的 authority；取不到写 raw。 */
    private fun hostOf(url: String): String {
        val schemeEnd = url.indexOf("://")
        if (schemeEnd < 0) return "raw"
        val rest = url.substring(schemeEnd + 3)
        val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' }
        val authority = if (authorityEnd < 0) rest else rest.substring(0, authorityEnd)
        return authority.ifEmpty { "raw" }
    }

    /** 事件串里的异常摘要：类名:message（与 cdn_open failed 等既有诊断日志同款格式）。 */
    private fun errorDesc(e: IOException): String = "${e.javaClass.simpleName}:${e.message}"
}
