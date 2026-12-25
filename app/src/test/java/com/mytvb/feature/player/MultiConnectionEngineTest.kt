package com.mytvb.feature.player

import okhttp3.OkHttpClient
import okhttp3.Protocol
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.Collections
import kotlin.random.Random

/**
 * MultiConnectionEngine 的纯 JVM 集成测试：手写 ServerSocket 假 HTTP 服务（纯 java.base，
 * AGP 的安卓单测编译 classpath 看不到 JDK 内置的 http server 包）+ 真实 OkHttp，
 * 端到端验证分块并发、按序交付、候选切换、风控/忽略 Range 回退、close 打断等行为。
 *
 * 基建（每用例独立）：
 * - FakeServer：固定种子随机数据（默认 3MB），解析 `Range: bytes=a-b` 回 206 切片，无 Range 回 200 全量；
 *   记录每个请求（path、Range 头、请求头快照、响应码）与在途峰值并发；可配置响应前延迟、
 *   响应头后写 body 前延迟、前 N 个请求回指定状态码、一律回指定状态码、一律忽略 Range 回 200、
 *   Content-Range total 谎报、前 N 个请求半截断流（声明完整 Content-Length 只写一半即断开）。
 * - OkHttp 强制 HTTP/1.1 + 30s callTimeout；clock 用可手动推进的假时钟（用例中不推进，
 *   使候选拉黑在假时刻判定下持续生效、行为确定；用例 21 例外：测速淘汰需要真实块耗时进
 *   速度样本，改用真实毫秒时钟）；onRiskLimited 用计数器。
 * - 每个用例 @Test(timeout = 60_000) 防并发缺陷挂死；@After 里 close 引擎、打断并停掉服务。
 *
 * 用例编号（与任务清单一一对应）：
 * 1 顺序读全量与并发 2 自适应块 3 有界请求 4 seek 5 close 打断阻塞读 6 多候选轮询
 * 7 坏候选自动切换 8 全部候选失败（open 即抛） 9 忽略 Range 10 412 风控 11 小文件
 * 12 非对齐长度 13 带 offset 读取 14 候选重复 15 进程级配额封顶（多引擎共享）
 * 16 无配额对照（峰值超限） 17 close 唤醒等配额的 worker（含阻塞中的 open）
 * 18 close 打断阻塞的 open 19 open 返回真实长度与响应头 20 首响应头后其余块立即并行
 * 21 慢候选测速淘汰、快候选拿绝大部分请求 22 事件序列（风控） 23 事件序列（并发）
 * 24 共享账本（第二引擎不再探测慢节点） 25 共享账本（第二引擎跳过被拉黑的坏节点）
 * 26 响应体中途断流按短读失败重试（前 2 个请求截断 + 全截断终错对照）
 */
class MultiConnectionEngineTest {

    private lateinit var client: OkHttpClient
    private val servers = ArrayList<FakeServer>()
    private val engines = ArrayList<MultiConnectionEngine>()
    private val clock = FakeClock()
    private val riskLimitedCount = AtomicInteger(0)
    // 用例 15/16：两个读线程各自交付的全量结果
    private val resultA = AtomicReference<ByteArray?>(null)
    private val resultB = AtomicReference<ByteArray?>(null)

    /** 引擎默认数据量；用例 2（自适应块）单独用 8MB 保证预热后必然出现放大块。 */
    private val defaultDataBytes = 3 * 1024 * 1024

    private val testHeaders = mapOf(
        "User-Agent" to "MultiConnTest/1.0",
        "Referer" to "https://cdn.example.test/player",
    )

    @Before
    fun setUp() {
        client = OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .callTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    @After
    fun tearDown() {
        // 先关引擎（cancel 在途 call），再打断服务端 handler 线程（可能有 5s sleep）并停服务
        for (engine in engines) runCatching { engine.close() }
        for (server in servers) runCatching { server.shutdown() }
        runCatching {
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }

    // ===== 用例 1：顺序读全量 + 真并发 + 区间连续覆盖 + 透传请求头 =====

    @Test(timeout = 60_000)
    fun `sequential read delivers exact bytes with parallel range requests`() {
        val server = newServer()
        // 每个响应前睡 50ms：本地回环太快时请求会首尾相接，睡一下稳定制造并发重叠
        server.delayMsPerResponse = 50
        val engine = newEngine()
        engine.open(listOf(server.url), 0, MultiConnectionPlanner.UNKNOWN_LENGTH)
        val result = readAllToEnd(engine)
        assertTrue("应暴露最近一次成功响应头", engine.responseHeaders.isNotEmpty())
        engine.close()

        assertArrayEquals("全量内容应与原始数据逐字节一致", server.data, result)
        val ranged = server.rangedSuccessRequests
        assertTrue("服务端应收到 >1 个带 Range 的请求，实际 ${ranged.size} 个", ranged.size > 1)
        assertTrue(
            "峰值并发应 ≥ 2，实际 ${server.maxConcurrentObserved}",
            server.maxConcurrentObserved >= 2,
        )
        assertRangesCoverExactly(
            ranged.map { it.rangeStart..it.rangeEndInclusive },
            startExpected = 0L,
            endExpected = server.data.size - 1L,
        )
        for (request in server.allRequests) {
            assertEquals(
                "每个请求都应带上传入的 UA 头",
                "MultiConnTest/1.0",
                request.header("User-Agent"),
            )
            assertEquals(
                "每个请求都应带上传入的 Referer 头",
                "https://cdn.example.test/player",
                request.header("Referer"),
            )
        }
    }

    // ===== 用例 2：自适应块（超过 MIN 后放大，且不超上限） =====

    @Test(timeout = 60_000)
    fun `block size adapts beyond minimum after warmup`() {
        val server = newServer(sizeBytes = 8 * 1024 * 1024)
        // 自适应块依据共享账本的全局速度 EWMA：不前进的假时钟没有有效速度样本（elapsedMs=0
        // 不计样本），块会永远停在 MIN——改真实时钟并给每个响应固定延迟，让样本稳定、放大必然出现
        server.delayMsPerResponse = 30
        val engine = newEngine(clock = { System.nanoTime() / 1_000_000L })
        engine.open(listOf(server.url), 0, MultiConnectionPlanner.UNKNOWN_LENGTH)
        val result = readAllToEnd(engine)
        engine.close()

        assertArrayEquals(server.data, result)
        val lengths = server.rangedSuccessRequests.map { it.rangeEndInclusive - it.rangeStart + 1 }
        assertTrue("应收集到 Range 区间", lengths.isNotEmpty())
        assertTrue(
            "自适应应出现 > MIN_BLOCK_BYTES 的块，块长集合=$lengths",
            lengths.any { it > MultiConnectionParams.MIN_BLOCK_BYTES },
        )
        assertTrue(
            "任何块都不得超过 MAX_BLOCK_BYTES，块长集合=$lengths",
            lengths.all { it <= MultiConnectionParams.MAX_BLOCK_BYTES },
        )
    }

    // ===== 用例 3：有界请求（position + length） =====

    @Test(timeout = 60_000)
    fun `bounded open only requests bytes within range`() {
        val server = newServer()
        val engine = newEngine()
        val position = 12_345L
        val length = 4_096L
        engine.open(listOf(server.url), position, length)
        val result = readExactly(engine, length.toInt())
        engine.close()

        assertArrayEquals(
            "内容应等于 data[12345, 16441)",
            server.data.copyOfRange(position.toInt(), (position + length).toInt()),
            result,
        )
        val ranged = server.rangedSuccessRequests
        assertTrue("应至少收到一个 Range 请求", ranged.isNotEmpty())
        for (request in ranged) {
            assertTrue(
                "Range 起点 ${request.rangeStart} 越过区间左端 $position",
                request.rangeStart >= position,
            )
            assertTrue(
                "Range 终点 ${request.rangeEndInclusive} 越过区间右端 ${position + length - 1}",
                request.rangeEndInclusive <= position + length - 1,
            )
        }
    }

    // ===== 用例 4：seek（新位置重新 open 读到文件尾） =====

    @Test(timeout = 60_000)
    fun `seek reopens at new position and delivers remaining bytes`() {
        val server = newServer()
        server.delayMsPerResponse = 20
        // media3 每次 open 用新的 DataSource 实例：这里用两个引擎会话模拟一次 seek
        val first = newEngine()
        first.open(listOf(server.url), 0, MultiConnectionPlanner.UNKNOWN_LENGTH)
        val head = readExactly(first, 100_000)
        first.close()
        assertArrayEquals(
            "前 100KB 应与原数据一致",
            server.data.copyOfRange(0, 100_000),
            head,
        )

        val second = newEngine()
        second.open(listOf(server.url), 2_000_000, MultiConnectionPlanner.UNKNOWN_LENGTH)
        val tail = readAllToEnd(second)
        second.close()
        assertArrayEquals(
            "seek 后内容应等于 data[2_000_000, end)",
            server.data.copyOfRange(2_000_000, server.data.size),
            tail,
        )
    }

    // ===== 用例 5：close 打断阻塞中的 read =====

    @Test(timeout = 60_000)
    fun `close interrupts a blocked read within three seconds`() {
        val server = newServer()
        // 响应头立即回、body 前 5 秒才给：open 在首个响应头处返回，read 长时间等不到首块 body 而阻塞
        server.delayMsBeforeBody = 5_000
        val engine = newEngine()
        engine.open(listOf(server.url), 0, MultiConnectionPlanner.UNKNOWN_LENGTH)
        val outcome = AtomicReference("UNFINISHED")
        val reader = Thread {
            try {
                val n = engine.read(ByteArray(4096), 0, 4096)
                outcome.set("returned n=$n")
            } catch (e: IOException) {
                outcome.set("threw IOException: ${e.message}")
            } catch (e: RuntimeException) {
                outcome.set("threw RuntimeException: ${e.javaClass.simpleName}")
            }
        }
        reader.isDaemon = true
        reader.start()
        Thread.sleep(300)
        engine.close()
        val joinStart = System.nanoTime()
        reader.join(3_000)
        val waitedMs = (System.nanoTime() - joinStart) / 1_000_000
        assertFalse(
            "close 后 read 线程应在 3 秒内结束（等待了 $waitedMs ms，结果=${outcome.get()}）",
            reader.isAlive,
        )
        assertNotEquals("read 应返回或抛 IOException，而不是永远挂起", "UNFINISHED", outcome.get())
    }

    // ===== 用例 6：多候选轮询（两台 server 都应收到请求） =====

    @Test(timeout = 60_000)
    fun `round robin distributes requests across candidates`() {
        // 同一固定种子：两台服务的字节数据完全一致
        val serverA = newServer()
        val serverB = newServer()
        serverA.delayMsPerResponse = 30
        serverB.delayMsPerResponse = 30
        val engine = newEngine()
        engine.open(listOf(serverA.url, serverB.url), 0, MultiConnectionPlanner.UNKNOWN_LENGTH)
        val result = readAllToEnd(engine)
        engine.close()

        assertArrayEquals(serverA.data, result)
        assertTrue("候选 A 应收到请求", serverA.allRequests.isNotEmpty())
        assertTrue("候选 B 应收到请求", serverB.allRequests.isNotEmpty())
    }

    // ===== 用例 7：坏候选自动切换（A 一律 500，B 正常） =====

    @Test(timeout = 60_000)
    fun `engine switches to healthy candidate when one fails`() {
        val serverA = newServer()
        val serverB = newServer()
        serverA.alwaysStatus = 500
        val engine = newEngine()
        engine.open(listOf(serverA.url, serverB.url), 0, MultiConnectionPlanner.UNKNOWN_LENGTH)
        val result = readAllToEnd(engine)
        engine.close()

        assertArrayEquals("坏候选不应影响最终内容", serverA.data, result)
        val aCount = serverA.allRequests.size
        assertTrue(
            "serverA 被拉黑后应只收到零星请求（实际 $aCount 个）",
            aCount <= 2,
        )
        assertTrue("serverA 的请求应全部失败", serverA.allRequests.none { it.responseCode == 206 })
        val bRanges = serverB.rangedSuccessRequests
        assertTrue("serverB 应服务绝大多数块，实际 ${bRanges.size} 个成功块", bRanges.size > 1)
        assertRangesCoverExactly(
            bRanges.map { it.rangeStart..it.rangeEndInclusive },
            startExpected = 0L,
            endExpected = serverA.data.size - 1L,
        )
    }

    // ===== 用例 8：全部候选失败 → open 直接抛 MultiConnectionHttpException(500) 且不无限重试 =====

    @Test(timeout = 60_000)
    fun `open throws http exception when all candidates fail`() {
        val serverA = newServer()
        val serverB = newServer()
        serverA.alwaysStatus = 500
        serverB.alwaysStatus = 500
        val engine = newEngine()
        val startMs = System.currentTimeMillis()
        var thrown: Throwable? = null
        try {
            engine.open(listOf(serverA.url, serverB.url), 0, MultiConnectionPlanner.UNKNOWN_LENGTH)
        } catch (e: Throwable) {
            thrown = e
        }
        val elapsedMs = System.currentTimeMillis() - startMs
        engine.close()

        assertTrue("全部候选 500 时 open 应抛异常，实际正常返回", thrown != null)
        assertTrue(
            "异常类型应为 MultiConnectionHttpException，实际 ${thrown?.javaClass?.name}",
            thrown is MultiConnectionHttpException,
        )
        assertEquals(
            "responseCode 应为 500",
            500,
            (thrown as MultiConnectionHttpException).responseCode,
        )
        assertTrue(
            "块内重试上限应让 open 在 20 秒内返回，实际 ${elapsedMs}ms",
            elapsedMs < 20_000,
        )
    }

    // ===== 用例 9：服务端忽略 Range（一律回 200 全量）→ 退回单连接 =====

    @Test(timeout = 60_000)
    fun `falls back to single connection when range ignored`() {
        val server = newServer()
        server.ignoreRange = true
        val engine = newEngine()
        engine.open(listOf(server.url), 0, MultiConnectionPlanner.UNKNOWN_LENGTH)
        val result = readAllToEnd(engine)
        engine.close()

        assertArrayEquals("忽略 Range 时内容仍应完整一致", server.data, result)
        assertTrue(
            "服务端应以 200 全量响应所有请求",
            server.allRequests.all { it.responseCode == 200 },
        )
    }

    // ===== 用例 10：首个请求 412 → 风控回调 + 退回单连接 =====

    @Test(timeout = 60_000)
    fun `risk response 412 triggers callback and single connection fallback`() {
        val server = newServer()
        server.failFirstN = 1
        server.failStatus = 412
        val engine = newEngine()
        engine.open(listOf(server.url), 0, MultiConnectionPlanner.UNKNOWN_LENGTH)
        val result = readAllToEnd(engine)
        engine.close()

        assertArrayEquals(server.data, result)
        assertTrue(
            "onRiskLimited 应至少回调一次，实际 ${riskLimitedCount.get()} 次",
            riskLimitedCount.get() >= 1,
        )
        val requests = server.allRequests
        assertTrue(
            "412 后应退回单连接（412 一次 + 单连接一次），实际 ${requests.size} 个请求",
            requests.size <= 2,
        )
        assertEquals("第一个请求应被 412 拒绝", 412, requests.first().responseCode)
        val successes = requests.filter { it.responseCode == 206 }
        assertEquals(
            "退回单连接后应恰好一次成功请求读完剩余部分",
            1,
            successes.size,
        )
        assertEquals("单连接请求应从 0 起读整个文件", 0L, successes.first().rangeStart)
        assertEquals(
            "单连接请求应覆盖到文件末字节",
            server.data.size - 1L,
            successes.first().rangeEndInclusive,
        )
    }

    // ===== 用例 11：小文件（10KB） =====

    @Test(timeout = 60_000)
    fun `small file delivers fully and returns end of input`() {
        val server = newServer(sizeBytes = 10 * 1024)
        val engine = newEngine()
        engine.open(listOf(server.url), 0, MultiConnectionPlanner.UNKNOWN_LENGTH)
        val result = readAllToEnd(engine)
        engine.close()

        assertEquals("小文件应完整交付", 10 * 1024, result.size)
        assertArrayEquals(server.data, result)
    }

    // ===== 用例 12：非对齐长度（1_000_003 字节，末块截断） =====

    @Test(timeout = 60_000)
    fun `non aligned file size truncates final block correctly`() {
        val size = 1_000_003
        val server = newServer(sizeBytes = size)
        val engine = newEngine()
        engine.open(listOf(server.url), 0, MultiConnectionPlanner.UNKNOWN_LENGTH)
        val result = readAllToEnd(engine)
        engine.close()

        assertEquals(size, result.size)
        assertArrayEquals(server.data, result)
        assertRangesCoverExactly(
            server.rangedSuccessRequests.map { it.rangeStart..it.rangeEndInclusive },
            startExpected = 0L,
            endExpected = size - 1L,
        )
    }

    // ===== 用例 13：带 offset 读取（数据写入调用方 buffer 的指定位置） =====

    @Test(timeout = 60_000)
    fun `read writes into caller buffer at given offset`() {
        val server = newServer()
        val engine = newEngine()
        engine.open(listOf(server.url), 0, MultiConnectionPlanner.UNKNOWN_LENGTH)
        val buffer = ByteArray(256)
        val n = engine.read(buffer, offset = 7, length = 100)
        engine.close()

        assertEquals("应恰好读满请求的 100 字节", 100, n)
        for (i in 0 until 7) {
            assertEquals("offset 之前的区域不应被写入（索引 $i）", 0.toByte(), buffer[i])
        }
        for (i in 0 until 100) {
            assertEquals(
                "buffer[7+$i] 应等于 data[$i]",
                server.data[i],
                buffer[7 + i],
            )
        }
        for (i in 107 until buffer.size) {
            assertEquals("写入末尾之后的区域不应被触碰（索引 $i）", 0.toByte(), buffer[i])
        }
    }

    // ===== 用例 14：候选重复（同一 url 传两次） =====

    @Test(timeout = 60_000)
    fun `duplicate candidates do not break download`() {
        val server = newServer()
        val engine = newEngine()
        engine.open(listOf(server.url, server.url), 0, MultiConnectionPlanner.UNKNOWN_LENGTH)
        val result = readAllToEnd(engine)
        engine.close()

        assertArrayEquals(server.data, result)
    }

    // ===== 用例 15：进程级配额封顶（两引擎共享 Semaphore，合计峰值 ≤ 许可数） =====

    @Test(timeout = 60_000)
    fun `shared connection budget caps total concurrent connections across engines`() {
        val serverA = newServer(sizeBytes = 8 * 1024 * 1024)
        val serverB = newServer(sizeBytes = 8 * 1024 * 1024)
        // 每响应睡 80ms 稳定制造在途重叠：8MB 数据让每个引擎自然并发需求打满 8 连接
        serverA.delayMsPerResponse = 80
        serverB.delayMsPerResponse = 80
        // 合计峰值观测器挂到两台 server：单台 server 各自的峰值无法反映跨引擎的瞬时合计
        val observer = SharedConcurrencyObserver()
        serverA.concurrencyObserver = observer
        serverB.concurrencyObserver = observer
        // 模拟播放器视频流 + 音频流并存：两个引擎 concurrency=8，共享 8 许可的进程级配额
        val budget = MeteredBudget(8)
        val engineA = newEngine(connectionBudget = budget)
        val engineB = newEngine(connectionBudget = budget)
        engineA.open(listOf(serverA.url), 0, MultiConnectionPlanner.UNKNOWN_LENGTH)
        engineB.open(listOf(serverB.url), 0, MultiConnectionPlanner.UNKNOWN_LENGTH)
        val errorA = AtomicReference<Throwable?>(null)
        val errorB = AtomicReference<Throwable?>(null)
        val readerA = Thread { try { readAllToEnd(engineA).let { resultA.set(it) } } catch (t: Throwable) { errorA.set(t) } }
        val readerB = Thread { try { readAllToEnd(engineB).let { resultB.set(it) } } catch (t: Throwable) { errorB.set(t) } }
        readerA.isDaemon = true
        readerB.isDaemon = true
        readerA.start()
        readerB.start()
        readerA.join(50_000)
        readerB.join(50_000)
        engineA.close()
        engineB.close()

        assertEquals("引擎 A 读线程不应抛异常", null, errorA.get())
        assertEquals("引擎 B 读线程不应抛异常", null, errorB.get())
        assertArrayEquals("引擎 A 应完整交付", serverA.data, resultA.get())
        assertArrayEquals("引擎 B 应完整交付", serverB.data, resultB.get())
        assertTrue(
            "确实发生了并发（单引擎峰值 ${serverA.maxConcurrentObserved}）",
            serverA.maxConcurrentObserved >= 2,
        )
        assertTrue(
            "引擎侧同时在途连接应 ≤ 8（配额许可数），实际 ${budget.maxInFlight}",
            budget.maxInFlight <= 8
        )
        assertTrue(
            "服务端合计峰值应 ≤ 引擎侧峰值+1（允许 release 归还与服务端 handler 退场之间的滞后），实际 " +
                "${observer.maxObserved} vs ${budget.maxInFlight}",
            observer.maxObserved <= budget.maxInFlight + 1
        )
    }

    // ===== 用例 16：无配额对照——两引擎各 8 并发，合计峰值应突破 8 =====

    @Test(timeout = 60_000)
    fun `engines without budget exceed eight total concurrent connections`() {
        val serverA = newServer(sizeBytes = 8 * 1024 * 1024)
        val serverB = newServer(sizeBytes = 8 * 1024 * 1024)
        serverA.delayMsPerResponse = 60
        serverB.delayMsPerResponse = 60
        val observer = SharedConcurrencyObserver()
        serverA.concurrencyObserver = observer
        serverB.concurrencyObserver = observer
        // 不传配额（null）：两引擎合计自然峰值应接近 16
        val engineA = newEngine()
        val engineB = newEngine()
        engineA.open(listOf(serverA.url), 0, MultiConnectionPlanner.UNKNOWN_LENGTH)
        engineB.open(listOf(serverB.url), 0, MultiConnectionPlanner.UNKNOWN_LENGTH)
        val errorA = AtomicReference<Throwable?>(null)
        val errorB = AtomicReference<Throwable?>(null)
        val readerA = Thread { try { readAllToEnd(engineA).let { resultA.set(it) } } catch (t: Throwable) { errorA.set(t) } }
        val readerB = Thread { try { readAllToEnd(engineB).let { resultB.set(it) } } catch (t: Throwable) { errorB.set(t) } }
        readerA.isDaemon = true
        readerB.isDaemon = true
        readerA.start()
        readerB.start()
        readerA.join(50_000)
        readerB.join(50_000)
        engineA.close()
        engineB.close()

        assertEquals("引擎 A 读线程不应抛异常", null, errorA.get())
        assertEquals("引擎 B 读线程不应抛异常", null, errorB.get())
        assertArrayEquals(serverA.data, resultA.get())
        assertArrayEquals(serverB.data, resultB.get())
        assertTrue(
            "无配额时两服务端合计峰值应 ≥ 9（各引擎 8 并发未被钳制），实际 ${observer.maxObserved}",
            observer.maxObserved >= 9,
        )
    }

    // ===== 用例 17：close 唤醒卡在配额 acquire 上的 worker（与阻塞中的 open）=====

    @Test(timeout = 60_000)
    fun `close wakes workers blocked on exhausted connection budget`() {
        // 先等此前用例的引擎线程全部退场，让下面的存活统计只反映本用例
        val initialCount = waitForMultiConnThreadsDrained()
        assertEquals("本用例开始前不应有存活的 MultiConn 线程", 0, initialCount)
        val server = newServer()
        server.delayMsPerResponse = 100
        // 外部把 8 个许可全部取走：引擎 open 后 worker 认领首块、卡在 acquire 上，
        // open 也因此等不到首个响应头而阻塞——把 open 放到另一线程
        val budget = Semaphore(8, true)
        repeat(8) { budget.acquire() }
        assertEquals(0, budget.availablePermits())
        val engine = newEngine(connectionBudget = budget)
        val openOutcome = AtomicReference("UNFINISHED")
        val opener = Thread {
            try {
                engine.open(listOf(server.url), 0, MultiConnectionPlanner.UNKNOWN_LENGTH)
                openOutcome.set("returned")
            } catch (e: IOException) {
                openOutcome.set("threw IOException: ${e.message}")
            } catch (e: RuntimeException) {
                openOutcome.set("threw RuntimeException: ${e.javaClass.simpleName}")
            }
        }
        opener.isDaemon = true
        opener.start()
        Thread.sleep(500)
        assertTrue(
            "配额耗尽时 worker 应卡在 acquire 上（存活 ${multiConnThreadCount()} 个）",
            multiConnThreadCount() > 0,
        )
        // close：shutdownNow 打断 worker，acquire / await 的 InterruptedException 让线程收工；
        // open 线程的等待循环醒来见到 closed 抛 IOException
        val closeStartNs = System.nanoTime()
        engine.close()
        val closeMs = (System.nanoTime() - closeStartNs) / 1_000_000
        assertTrue("close 应很快返回且不抛异常（耗时 $closeMs ms）", closeMs < 2_000)
        opener.join(3_000)
        assertFalse(
            "close 后阻塞的 open 线程应在 3 秒内结束（结果=${openOutcome.get()}）",
            opener.isAlive,
        )
        // 2 秒内 MultiConn- 线程全部退出
        val deadlineNs = System.nanoTime() + 2_000_000_000L
        var remaining = -1
        while (System.nanoTime() < deadlineNs) {
            remaining = multiConnThreadCount()
            if (remaining == 0) break
            Thread.sleep(50)
        }
        assertEquals("close 后 MultiConn- 线程应在 2 秒内归零", 0, remaining)
    }

    // ===== 用例 18：close 打断阻塞中的 open =====

    @Test(timeout = 60_000)
    fun `close interrupts a blocked open within three seconds`() {
        val server = newServer()
        // 每个响应前睡 5 秒：open 会长时间等不到首个响应头而阻塞在等待循环里
        server.delayMsPerResponse = 5_000
        val engine = newEngine()
        val outcome = AtomicReference("UNFINISHED")
        val opener = Thread {
            try {
                engine.open(listOf(server.url), 0, MultiConnectionPlanner.UNKNOWN_LENGTH)
                outcome.set("returned")
            } catch (e: IOException) {
                outcome.set("threw IOException: ${e.message}")
            } catch (e: RuntimeException) {
                outcome.set("threw RuntimeException: ${e.javaClass.simpleName}")
            }
        }
        opener.isDaemon = true
        opener.start()
        Thread.sleep(300)
        engine.close()
        val joinStart = System.nanoTime()
        opener.join(3_000)
        val waitedMs = (System.nanoTime() - joinStart) / 1_000_000
        assertFalse(
            "close 后 open 线程应在 3 秒内结束（等待了 $waitedMs ms，结果=${outcome.get()}）",
            opener.isAlive,
        )
        assertEquals(
            "open 应以 DataSource closed 的 IOException 结束",
            "threw IOException: DataSource closed",
            outcome.get(),
        )
    }

    // ===== 用例 19：open 返回真实剩余长度并暴露响应头 =====

    @Test(timeout = 60_000)
    fun `open returns real remaining length and exposes response headers`() {
        val server = newServer()
        val unbounded = newEngine()
        val unboundedLength = unbounded.open(listOf(server.url), 0, MultiConnectionPlanner.UNKNOWN_LENGTH)
        assertEquals(
            "无界请求 open 应返回文件总长（来自首个响应头）",
            server.data.size.toLong(),
            unboundedLength,
        )
        assertTrue("open 返回后响应头应已可用且非空", unbounded.responseHeaders.isNotEmpty())
        val contentRange = unbounded.responseHeaders.entries
            .firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }
        assertTrue("响应头应含 Content-Range", contentRange != null)
        assertTrue(
            "Content-Range 应为 bytes 区间，实际 ${contentRange?.value}",
            contentRange?.value?.firstOrNull()?.startsWith("bytes") == true,
        )
        unbounded.close()

        val bounded = newEngine()
        val position = 12_345L
        val length = 4_096L
        val boundedLength = bounded.open(listOf(server.url), position, length)
        assertEquals("有界请求 open 应返回请求长度", length, boundedLength)
        bounded.close()
    }

    // ===== 用例 20：首个响应头到达后，其余块在首块 body 读完之前即开始并行 =====

    @Test(timeout = 60_000)
    fun `remaining blocks start before first block body completes`() {
        val server = newServer(sizeBytes = 8 * 1024 * 1024)
        // 响应头立即回、body 前睡 3 秒：open 在首响应头返回时，首块 body 还远未读完
        server.delayMsBeforeBody = 3_000
        val engine = newEngine()
        engine.open(listOf(server.url), 0, MultiConnectionPlanner.UNKNOWN_LENGTH)
        // 给其余 worker 一点认领并发起请求的时间；此刻首块 body 仍在 body 延迟中
        Thread.sleep(500)
        val requestsSeen = server.allRequests.size
        engine.close()

        assertTrue(
            "open 返回且首块 body 未读完时，其余块请求应已发出（实际 $requestsSeen 个）",
            requestsSeen >= 2,
        )
    }

    // ===== 用例 21：慢候选被测速淘汰，快候选拿绝大部分请求（加权调度端到端） =====

    @Test(timeout = 60_000)
    fun `slow candidate is eliminated and fast candidate serves most requests`() {
        val serverA = newServer(sizeBytes = 8 * 1024 * 1024)
        val serverB = newServer(sizeBytes = 8 * 1024 * 1024)
        serverA.delayMsPerResponse = 400
        serverB.delayMsPerResponse = 5
        // 并发 = 1（单 worker 串行认领）：每块分发时上一块的速度样本必然已落账，分发时序确定、
        // 消除多 worker 并发认领的竞争。时钟用真实时间：速度样本 = 字节数 / 真实块耗时，
        // 400ms 与 5ms 的差异才能进样本（不前进的假时钟会让样本退化为块大小、最大只差 4 倍，
        // 达不到 1/12 淘汰线）；淘汰后重探需距上次被选 ≥ 60s，本用例秒级跑完，慢节点不会到期重探。
        val engine = newEngine(concurrency = 1, clock = { System.nanoTime() / 1_000_000L })
        engine.open(listOf(serverA.url, serverB.url), 0, MultiConnectionPlanner.UNKNOWN_LENGTH)
        val result = readAllToEnd(engine)
        engine.close()

        assertArrayEquals("慢候选首探的块同样要完整交付", serverA.data, result)
        val aCount = serverA.allRequests.size
        val bCount = serverB.allRequests.size
        assertTrue(
            "快候选收到的请求数应 ≥ 慢候选的 5 倍（A=$aCount，B=$bCount）",
            bCount >= 5 * aCount,
        )
    }

    // ===== 用例 22：事件序列（风控）：risk_limited → switch_single → close 汇总（mode=SINGLE）=====

    @Test(timeout = 60_000)
    fun `risk scenario emits risk_limited switch_single and close summary events`() {
        val server = newServer()
        server.failFirstN = 1
        server.failStatus = 412
        val events = Collections.synchronizedList(ArrayList<String>())
        val engine = newEngine(events = events)
        engine.open(listOf(server.url), 0, MultiConnectionPlanner.UNKNOWN_LENGTH)
        val result = readAllToEnd(engine)
        engine.close()

        assertArrayEquals("风控回退不应影响交付内容", server.data, result)
        val snapshot = snapshotOf(events)
        assertTrue(
            "应存在以 risk_limited code=412 开头的事件，实际 $snapshot",
            snapshot.any { it.startsWith("risk_limited code=412") },
        )
        assertTrue(
            "应存在以 switch_single 开头的事件，实际 $snapshot",
            snapshot.any { it.startsWith("switch_single") },
        )
        val last = snapshot.last()
        assertTrue(
            "最后一项应以 close 开头且含 mode=SINGLE，实际 $snapshot",
            last.startsWith("close ") && last.contains("mode=SINGLE"),
        )
    }

    // ===== 用例 23：事件序列（并发）：open mode=parallel → probe → close 汇总（blocks_done≥2）=====

    @Test(timeout = 60_000)
    fun `parallel scenario emits open probe and close summary events`() {
        val server = newServer()
        // 每个响应前睡 30ms：稳定制造并发重叠，保证完成块数 ≥ 2
        server.delayMsPerResponse = 30
        val events = Collections.synchronizedList(ArrayList<String>())
        // probe 事件 = 该 host 的首个有效速度样本：不前进的假时钟没有有效样本（elapsedMs=0
        // 不计样本），probe 永不触发——改真实时钟，配合既有 30ms 延迟既有样本又保留并发重叠
        val engine = newEngine(clock = { System.nanoTime() / 1_000_000L }, events = events)
        engine.open(listOf(server.url), 0, MultiConnectionPlanner.UNKNOWN_LENGTH)
        val result = readAllToEnd(engine)
        engine.close()

        assertArrayEquals(server.data, result)
        val snapshot = snapshotOf(events)
        assertTrue(
            "应存在 open mode=parallel 事件，实际 $snapshot",
            snapshot.any { it.startsWith("open mode=parallel") },
        )
        assertTrue(
            "应存在 probe host= 事件，实际 $snapshot",
            snapshot.any { it.startsWith("probe host=") },
        )
        val closeEvent = snapshot.lastOrNull { it.startsWith("close ") }
        assertTrue("应以 close 汇总收尾，实际 $snapshot", closeEvent != null)
        assertTrue(
            "close 汇总应含 mode=PARALLEL 与 blocks_done=，实际 $closeEvent",
            closeEvent!!.contains("mode=PARALLEL") && closeEvent.contains("blocks_done="),
        )
        val blocksDone = closeEvent.substringAfter("blocks_done=").substringBefore(' ').toLong()
        assertTrue("blocks_done 应 ≥ 2，实际 $closeEvent", blocksDone >= 2)
    }

    // ===== 用例 24：共享账本——第二个引擎不再探测慢节点 =====

    @Test(timeout = 60_000)
    fun `shared ledger lets second engine skip slow candidate entirely`() {
        val serverA = newServer(sizeBytes = 8 * 1024 * 1024)
        val serverB = newServer(sizeBytes = 8 * 1024 * 1024)
        serverA.delayMsPerResponse = 400
        serverB.delayMsPerResponse = 5
        // 两引擎共用同一份账本：引擎 1 实测出 A 慢之后，引擎 2 应直接沿用结论，不再给 A 喂请求。
        // 时钟用真实时间（理由同「慢候选测速淘汰」用例）：速度样本 = 字节数 / 真实块耗时，
        // 不前进的假时钟会让样本退化，400ms 与 5ms 的差异进不了账；共享账本的用例自己 new 账本
        val sharedLedger = CandidateLedger()
        val engine1 = newEngine(concurrency = 1, clock = { System.nanoTime() / 1_000_000L }, ledger = sharedLedger)
        engine1.open(listOf(serverA.url, serverB.url), 0, MultiConnectionPlanner.UNKNOWN_LENGTH)
        val result1 = readAllToEnd(engine1)
        engine1.close()
        val aCountAfterEngine1 = serverA.allRequests.size
        assertTrue("引擎 1 首探应至少喂过 A 一块，实际 $aCountAfterEngine1", aCountAfterEngine1 >= 1)

        val engine2 = newEngine(concurrency = 1, clock = { System.nanoTime() / 1_000_000L }, ledger = sharedLedger)
        engine2.open(listOf(serverA.url, serverB.url), 0, MultiConnectionPlanner.UNKNOWN_LENGTH)
        val result2 = readAllToEnd(engine2)
        engine2.close()

        assertEquals(
            "引擎 2 不应再向慢候选 A 发任何请求（A 请求数 ${serverA.allRequests.size}）",
            aCountAfterEngine1,
            serverA.allRequests.size,
        )
        assertArrayEquals("引擎 1 内容应完整一致", serverA.data, result1)
        assertArrayEquals("引擎 2 内容应完整一致（同账本不改变交付）", serverA.data, result2)
    }

    // ===== 用例 25：共享账本——坏节点被拉黑后第二个引擎直接跳过 =====

    @Test(timeout = 60_000)
    fun `shared ledger lets second engine skip blocked candidate entirely`() {
        val serverA = newServer()
        val serverB = newServer()
        serverA.alwaysStatus = 500
        // 共用账本 + 不前进的假时钟：引擎 1 给 A 记下的拉黑（指数退避）在假时刻下永不到期，
        // 引擎 2 一启动就该看到 A 仍被拉黑，直接全部走 B
        val sharedLedger = CandidateLedger()
        val engine1 = newEngine(ledger = sharedLedger)
        engine1.open(listOf(serverA.url, serverB.url), 0, MultiConnectionPlanner.UNKNOWN_LENGTH)
        val result1 = readAllToEnd(engine1)
        engine1.close()
        val aCountAfterEngine1 = serverA.allRequests.size
        assertTrue("引擎 1 首探应至少喂过 A 一个请求，实际 $aCountAfterEngine1", aCountAfterEngine1 >= 1)

        val engine2 = newEngine(ledger = sharedLedger)
        engine2.open(listOf(serverA.url, serverB.url), 0, MultiConnectionPlanner.UNKNOWN_LENGTH)
        val result2 = readAllToEnd(engine2)
        engine2.close()

        assertEquals(
            "引擎 2 不应再向坏候选 A 发任何请求（A 请求数 ${serverA.allRequests.size}）",
            aCountAfterEngine1,
            serverA.allRequests.size,
        )
        assertArrayEquals("引擎 1 内容应完整一致", serverA.data, result1)
        assertArrayEquals("引擎 2 内容应完整一致（同账本不改变交付）", serverA.data, result2)
    }

    // ===== 用例 26：响应体中途断流不会被当成文件结尾（短读严格化）=====

    @Test(timeout = 60_000)
    fun `truncated bodies are retried and full content still delivered`() {
        val server = newServer()
        // 前 2 个请求按 Content-Length 声明完整长度、只写一半就断开：严格化后必须重试补全，
        // 绝不允许把半截数据当文件尾交付（不在半截处返回结束哨兵 = 读到全量才收口）
        server.truncateFirstN = 2
        val engine = newEngine()
        engine.open(listOf(server.url), 0, MultiConnectionPlanner.UNKNOWN_LENGTH)
        val result = readAllToEnd(engine)
        engine.close()

        assertArrayEquals("断流重试后内容应完整一致", server.data, result)
    }

    @Test(timeout = 60_000)
    fun `always truncated bodies fail with IOException instead of end of input`() {
        val server = newServer()
        // 对照：所有请求都截断 → 块耗尽重试额度整场终错，read 抛 IOException，
        // 绝不能把半截数据当干净 EOF 返回结束哨兵
        server.truncateFirstN = Int.MAX_VALUE
        val engine = newEngine()
        engine.open(listOf(server.url), 0, MultiConnectionPlanner.UNKNOWN_LENGTH)
        var thrown: IOException? = null
        try {
            readAllToEnd(engine)
        } catch (e: IOException) {
            thrown = e
        }
        engine.close()

        assertTrue("全部断流应耗尽重试并抛 IOException，实际 thrown=$thrown", thrown != null)
    }

    // ===== 基建 helper =====

    private fun newServer(sizeBytes: Int = defaultDataBytes, configure: FakeServer.() -> Unit = {}): FakeServer {
        val server = FakeServer.start(sizeBytes, seed = 0x5EED5EEDL)
        server.configure()
        servers.add(server)
        return server
    }

    private fun newEngine(
        concurrency: Int = MultiConnectionParams.DEFAULT_CONCURRENCY,
        connectionBudget: Semaphore? = null,
        clock: () -> Long = this.clock::now,
        events: MutableCollection<String>? = null,
        ledger: CandidateLedger? = null,
    ): MultiConnectionEngine {
        val engine = MultiConnectionEngine(
            callFactory = client,
            requestHeaders = testHeaders,
            concurrency = concurrency,
            clock = clock,
            onRiskLimited = { riskLimitedCount.incrementAndGet() },
            connectionBudget = connectionBudget,
            // 诊断事件收集（用例 22/23 传线程安全的 synchronizedList，事件来自 worker 与
            // 调用线程）；不传时退化为空操作，既有用例行为不受影响
            onEvent = { event -> events?.add(event) },
            // 默认每个引擎私有账本：既有用例互不串扰；共享账本用例（24/25）显式传同一实例
            ledger = ledger ?: CandidateLedger(),
        )
        engines.add(engine)
        return engine
    }

    /** 快照式读取事件列表：synchronizedList 的迭代须持锁，断言前统一转快照。 */
    private fun snapshotOf(events: List<String>): List<String> = synchronized(events) { events.toList() }

    /** 碎读直到引擎报结束：每轮随机长度（1..16KB-1）的小 buffer，模拟播放器的不规则碎读。 */
    private fun readAllToEnd(engine: MultiConnectionEngine): ByteArray {
        val out = ByteArrayOutputStream(8 * 1024 * 1024)
        val rng = Random(20261224)
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val want = rng.nextInt(buffer.size - 1) + 1
            val n = engine.read(buffer, 0, want)
            if (n == MultiConnectionParams.RESULT_END_OF_INPUT) break
            assertTrue("read 返回非法值 n=$n（请求 $want 字节）", n in 1..want)
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    /** 恰好读满 count 字节；数据不足提前 EOF 视为失败。 */
    private fun readExactly(engine: MultiConnectionEngine, count: Int): ByteArray {
        val out = ByteArray(count)
        val rng = Random(4242)
        var filled = 0
        while (filled < count) {
            val want = minOf(count - filled, rng.nextInt(4095) + 1)
            val n = engine.read(out, filled, want)
            assertTrue(
                "数据不足：已读 $filled / $count，read 返回 $n",
                n > 0,
            )
            filled += n
        }
        return out
    }

    /** 断言一组 206 区间排序后恰好连续拼满 [startExpected, endExpected]：无重叠、无空洞、无重复。 */
    private fun assertRangesCoverExactly(ranges: List<LongRange>, startExpected: Long, endExpected: Long) {
        assertTrue("服务端应收到至少一个成功 Range 请求", ranges.isNotEmpty())
        val sorted = ranges.sortedBy { it.first }
        assertEquals(
            "首个块起点应为 $startExpected，实际 ${sorted.first().first}",
            startExpected,
            sorted.first().first,
        )
        assertEquals(
            "末块终点应为 $endExpected，实际 ${sorted.last().last}",
            endExpected,
            sorted.last().last,
        )
        for (i in 1 until sorted.size) {
            assertEquals(
                "块区间应连续不重叠不遗漏：${sorted.map { "${it.first}-${it.last}" }}",
                sorted[i - 1].last + 1,
                sorted[i].first,
            )
        }
    }

    /** 当前存活的引擎 worker 线程数（线程名前缀 MultiConn-）。 */
    private fun multiConnThreadCount(): Int =
        Thread.getAllStackTraces().keys.count { it.isAlive && it.name.startsWith("MultiConn-") }

    /** 等待存活的 MultiConn- 线程归零；返回等待结束时的剩余数（超时非 0）。 */
    private fun waitForMultiConnThreadsDrained(timeoutMs: Long = 5_000): Int {
        val deadlineNs = System.nanoTime() + timeoutMs * 1_000_000L
        var remaining = multiConnThreadCount()
        while (remaining > 0 && System.nanoTime() < deadlineNs) {
            Thread.sleep(50)
            remaining = multiConnThreadCount()
        }
        return remaining
    }
}

/** 服务端记录下的单个请求：path、Range 头、请求头快照、响应码、解析出的 206 区间与到达时间。 */
private class RecordedRequest(
    val seq: Int,
    val path: String,
    val rangeHeader: String?,
    val requestHeaders: Map<String, List<String>>,
    val responseCode: Int,
    val rangeStart: Long,
    val rangeEndInclusive: Long,
    val receivedAtMs: Long,
) {
    val isRangedSuccess: Boolean get() = responseCode == 206

    /** 大小写不敏感地取第一个请求头值（手写解析保留 OkHttp 发出的原始键大小写）。 */
    fun header(name: String): String? =
        requestHeaders.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
}

/**
 * 跨 server 的合计在途并发观测器：多台 FakeServer 挂同一个实例，进入 handler +1、离开 -1，
 * 记录瞬时合计峰值——单台 server 的 maxConcurrentObserved 相加不等于合计瞬时峰值。
 */
private class SharedConcurrencyObserver {
    private val inFlight = AtomicInteger(0)
    private val maxLock = Any()
    private var maxConcurrent = 0

    fun onEnter() {
        val current = inFlight.incrementAndGet()
        synchronized(maxLock) { if (current > maxConcurrent) maxConcurrent = current }
    }

    fun onExit() {
        inFlight.decrementAndGet()
    }

    val maxObserved: Int
        get() = synchronized(maxLock) { maxConcurrent }
}

/**
 * 引擎侧配额计量：与许可同生命周期记账（acquire 之后 +1、release 之前 -1）。
 * 服务端侧的并发计数靠 handler 线程在写完响应后的 finally 里递减，与客户端「读完即 release」
 * 之间没有同步点：服务端 handler 若在被抢占的间隙里晚一步退场，另一引擎的新连接已被接受，
 * 服务端合计计数会瞬时多出 1，拿它做硬断言会偶发失败。
 */
private class MeteredBudget(permits: Int) : Semaphore(permits, true) {
    private val inFlight = AtomicInteger(0)

    @Volatile
    var maxInFlight: Int = 0
        private set

    override fun acquire() {
        super.acquire()
        val current = inFlight.incrementAndGet()
        if (current > maxInFlight) maxInFlight = current
    }

    override fun release() {
        inFlight.decrementAndGet()
        super.release()
    }
}

/**
 * 本地假 HTTP 服务（纯 java.base 手写：ServerSocket 监听 127.0.0.1 随机端口，替代 JDK 内置
 * http server 包——AGP 的安卓单测编译 classpath 看不到它）：
 * - 16 线程池，每连接提交一个 handler 任务；同一连接上循环「读请求 → 写响应」直到对端关闭
 *   或出错（OkHttp keep-alive 连接复用必须支持），响应一律带 Content-Length（无 chunked）
 *   与 Connection: keep-alive；
 * - 固定种子随机数据 + 标准 Range 语义 + 可配置故障注入（含前 N 个请求半截断流）；
 * - 观测能力与旧实现一致：请求记录（path、Range 头、请求头快照、响应码、到达时间）、
 *   在途计数与峰值 maxConcurrent、跨 server 合计观测器挂钩；
 * - 客户端取消/断开时 handler 静默退场（捕获 IOException/InterruptedException，不刷 stderr）。
 * 仅在测试主线程 open 前改配置、引擎线程只读，字段用 @Volatile 足够。
 */
private class FakeServer private constructor(
    val data: ByteArray,
    private val serverSocket: ServerSocket,
) {
    /** 每次响应前睡眠的毫秒数：稳定制造请求在途重叠。 */
    @Volatile var delayMsPerResponse: Long = 0
    /** 响应头发出后、写 body 前睡眠的毫秒数：拉大「首响应头到达」与「首块 body 读完」的间隔。 */
    @Volatile var delayMsBeforeBody: Long = 0
    /** 前 N 个请求回 [failStatus]（无 body）。 */
    @Volatile var failFirstN: Int = 0
    @Volatile var failStatus: Int = 500
    /** 一律回该状态码（0 = 不启用），优先级最高。 */
    @Volatile var alwaysStatus: Int = 0
    /** 一律忽略 Range 回 200 全量。 */
    @Volatile var ignoreRange: Boolean = false
    /** Content-Range total 谎报（null = 如实回报 data.size）。 */
    @Volatile var totalOverride: Long? = null
    /** 前 N 个请求按 Content-Length 声明完整长度、只写一半 body 就断开连接（测短读严格化）。 */
    @Volatile var truncateFirstN: Int = 0
    /** 跨 server 的合计在途观测器（用例 15/16）：进入 handler +1、离开 -1，记录合计峰值。 */
    @Volatile var concurrencyObserver: SharedConcurrencyObserver? = null

    private val requests = ArrayList<RecordedRequest>()
    private val requestLock = Any()
    private val requestSeq = AtomicInteger(0)
    private val inFlight = AtomicInteger(0)
    private val maxLock = Any()
    private var maxConcurrent = 0
    /** 存活连接登记：shutdown 时统一强制关闭，解除阻塞在 read/write 上的 handler。 */
    private val connections = ArrayList<Socket>()
    private val connectionsLock = Any()
    private var connectionSeq = 0
    @Volatile private var stopped = false
    private val executor: ExecutorService = Executors.newFixedThreadPool(16) { task ->
        val seq = synchronized(connectionsLock) { connectionSeq += 1; connectionSeq }
        Thread(task, "FakeServer-conn-$seq").apply { isDaemon = true }
    }

    val url: String get() = "http://127.0.0.1:${serverSocket.localPort}/video.mp4"

    val allRequests: List<RecordedRequest>
        get() = synchronized(requestLock) { requests.toList() }

    /** 成功的 206 区间请求（失败响应与 200 全量不算）。 */
    val rangedSuccessRequests: List<RecordedRequest>
        get() = allRequests.filter { it.isRangedSuccess }

    val maxConcurrentObserved: Int
        get() = synchronized(maxLock) { maxConcurrent }

    companion object {
        /** keep-alive 空闲等待的轮询周期：读请求超时后回轮检查 stopped，让 handler 能感知 shutdown。 */
        private const val IDLE_POLL_MS = 1_000

        fun start(sizeBytes: Int, seed: Long): FakeServer {
            val data = Random(seed).nextBytes(sizeBytes)
            val serverSocket = ServerSocket()
            serverSocket.bind(InetSocketAddress("127.0.0.1", 0), 64)
            val fake = FakeServer(data, serverSocket)
            fake.startAcceptor()
            return fake
        }
    }

    /** acceptor 循环：每连接提交一个 handler 任务；shutdown 关闭监听后 accept 抛异常退出。 */
    private fun startAcceptor() {
        val thread = Thread({
            while (!stopped) {
                val socket = try {
                    serverSocket.accept()
                } catch (e: IOException) {
                    break // 监听已被 shutdown 关闭（或异常）：收工
                }
                try {
                    executor.execute { handleConnection(socket) }
                } catch (e: RejectedExecutionException) {
                    // 池已停（shutdown 竞态）：丢弃该连接
                    runCatching { socket.close() }
                }
            }
        }, "FakeServer-acceptor")
        thread.isDaemon = true
        thread.start()
    }

    /** 单连接 handler：循环读请求 → 写响应，直到对端关闭 / 出错 / shutdown。 */
    private fun handleConnection(socket: Socket) {
        synchronized(connectionsLock) { connections.add(socket) }
        try {
            socket.tcpNoDelay = true
            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            while (!stopped) {
                try {
                    socket.soTimeout = IDLE_POLL_MS
                    val head = try {
                        readRequestHead(input)
                    } catch (e: SocketTimeoutException) {
                        continue // 空闲 keep-alive：回轮检查 stopped
                    } ?: return // EOF：对端已关闭，连接收尾
                    if (handleRequest(head, output)) return // 半截断流：客户端按短读处理，连接不再复用
                } catch (e: IOException) {
                    // 客户端取消/断开（读抛 reset/closed、写抛 broken pipe/reset）：静默退场
                    return
                }
            }
        } catch (e: InterruptedException) {
            // shutdownNow 打断延迟中的 sleep：静默退场
        } finally {
            synchronized(connectionsLock) { connections.remove(socket) }
            runCatching { socket.close() }
        }
    }

    /**
     * 处理单个请求：故障注入 → 记录 → 写响应。inFlight/observer 计数在 finally 配对。
     * 返回是否为本响应半截断流（true 时调用方须立即断开连接）。
     */
    private fun handleRequest(head: RequestHead, output: OutputStream): Boolean {
        val observer = concurrencyObserver
        observer?.onEnter()
        val current = inFlight.incrementAndGet()
        try {
            synchronized(maxLock) { if (current > maxConcurrent) maxConcurrent = current }
            val delay = delayMsPerResponse
            if (delay > 0) Thread.sleep(delay)
            val seq = requestSeq.incrementAndGet()
            val rangeHeader = head.firstHeader("Range")
            var responseCode: Int
            var body: ByteArray = ByteArray(0)
            var contentRange: String? = null
            var rangeStart = -1L
            var rangeEndInclusive = -1L
            when {
                alwaysStatus > 0 -> responseCode = alwaysStatus
                seq <= failFirstN -> responseCode = failStatus
                rangeHeader == null || ignoreRange -> {
                    responseCode = 200
                    body = data
                }
                else -> {
                    val range = parseRange(rangeHeader, data.size.toLong())
                    if (range == null) {
                        // 引擎只会发合法的 bytes=a-b / bytes=a-；起点越界按 416 拒绝，
                        // 引擎侧会把它转成失败，测试立刻可见
                        responseCode = 416
                    } else {
                        rangeStart = range.first
                        rangeEndInclusive = range.last
                        responseCode = 206
                        body = data.copyOfRange(range.first.toInt(), range.last.toInt() + 1)
                        val total = totalOverride ?: data.size.toLong()
                        contentRange = "bytes ${range.first}-${range.last}/$total"
                    }
                }
            }
            // 短读注入：成功的 206 才有可截断的 body；Content-Length 声明完整长度、只写一半
            val truncate = responseCode == 206 && body.isNotEmpty() && seq <= truncateFirstN
            // 请求头快照：浅拷贝即可（键保留 OkHttp 发出的原始大小写，值收集同名多值）
            val snapshot = HashMap<String, List<String>>(head.headers)
            synchronized(requestLock) {
                requests.add(
                    RecordedRequest(
                        seq = seq,
                        path = head.path,
                        rangeHeader = rangeHeader,
                        requestHeaders = snapshot,
                        responseCode = responseCode,
                        rangeStart = rangeStart,
                        rangeEndInclusive = rangeEndInclusive,
                        receivedAtMs = System.currentTimeMillis(),
                    )
                )
            }
            writeResponse(output, responseCode, body, contentRange, truncate)
            return truncate
        } finally {
            inFlight.decrementAndGet()
            observer?.onExit()
        }
    }

    /**
     * 写响应：头（含 Content-Length / Connection: keep-alive）先发并 flush，body 随后
     * （先睡 [delayMsBeforeBody]）。[truncate] 时只写 body 前一半就返回，由调用方断开连接：
     * 客户端读到短于 Content-Length 的 body，必须按短读处理。
     */
    private fun writeResponse(output: OutputStream, code: Int, body: ByteArray, contentRange: String?, truncate: Boolean) {
        val head = buildString {
            append("HTTP/1.1 ").append(code).append(' ').append(reasonPhrase(code)).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            if (contentRange != null) append("Content-Range: ").append(contentRange).append("\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Connection: keep-alive\r\n")
            append("\r\n")
        }
        output.write(head.toByteArray(Charsets.ISO_8859_1))
        output.flush()
        if (body.isNotEmpty()) {
            val bodyDelay = delayMsBeforeBody
            if (bodyDelay > 0) Thread.sleep(bodyDelay)
            if (truncate) {
                output.write(body, 0, body.size / 2)
            } else {
                output.write(body)
            }
            output.flush()
        }
    }

    private fun reasonPhrase(code: Int): String = when (code) {
        200 -> "OK"
        206 -> "Partial Content"
        412 -> "Precondition Failed"
        416 -> "Range Not Satisfiable"
        429 -> "Too Many Requests"
        500 -> "Internal Server Error"
        else -> "Status $code"
    }

    /** 逐字节读一行（CRLF / LF 结尾均可）；流结束返回 null。仅用于请求行与请求头，量级几百字节。 */
    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return null
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') sb.setLength(sb.length - 1)
                return sb.toString()
            }
            sb.append(b.toChar())
        }
    }

    /** 读完整请求头（请求行 + 头行，直到空行）；流结束或空请求行返回 null。 */
    private fun readRequestHead(input: InputStream): RequestHead? {
        val requestLine = readLine(input) ?: return null
        if (requestLine.isEmpty()) return null
        val firstSpace = requestLine.indexOf(' ')
        if (firstSpace <= 0) return null
        val secondSpace = requestLine.indexOf(' ', firstSpace + 1)
        val target = if (secondSpace > firstSpace) requestLine.substring(firstSpace + 1, secondSpace)
        else requestLine.substring(firstSpace + 1)
        val headers = HashMap<String, MutableList<String>>()
        while (true) {
            val line = readLine(input) ?: return null
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            headers.getOrPut(line.substring(0, colon).trim()) { mutableListOf() }
                .add(line.substring(colon + 1).trim())
        }
        return RequestHead(
            method = requestLine.substring(0, firstSpace),
            path = target.substringBefore('?'),
            headers = headers,
        )
    }

    /** 解析引擎会发出的 `bytes=a-b` / `bytes=a-`；起点越界或格式非法返回 null。 */
    private fun parseRange(header: String, size: Long): LongRange? {
        if (!header.startsWith("bytes=")) return null
        val spec = header.substring("bytes=".length).trim()
        val dash = spec.indexOf('-')
        if (dash <= 0) return null
        val start = spec.substring(0, dash).trim().toLongOrNull() ?: return null
        if (start >= size) return null
        val endToken = spec.substring(dash + 1).trim()
        val end = if (endToken.isEmpty()) size - 1 else (endToken.toLongOrNull() ?: return null)
        return start..minOf(end, size - 1)
    }

    /** 先关监听与全部存活连接（解除阻塞在 read/write 上的 handler），再停线程池；等价旧 server.stop(0) + shutdownNow。 */
    fun shutdown() {
        stopped = true
        runCatching { serverSocket.close() }
        val live = synchronized(connectionsLock) { connections.toList() }
        for (socket in live) runCatching { socket.close() }
        executor.shutdownNow()
    }
}

/** 手写解析出的单个请求头：请求行 method、path（去 query）与请求头（键保留原始大小写）。 */
private class RequestHead(
    val method: String,
    val path: String,
    val headers: Map<String, List<String>>,
) {
    /** 大小写不敏感地取第一个同名头值。 */
    fun firstHeader(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
}

/** 可手动推进的假毫秒时钟：用例中不推进，使拉黑/退避按固定假时刻判定，行为确定。 */
private class FakeClock(startMs: Long = 0L) {
    private val nowMs = AtomicLong(startMs)

    fun advance(ms: Long) {
        nowMs.addAndGet(ms)
    }

    fun now(): Long = nowMs.get()
}
