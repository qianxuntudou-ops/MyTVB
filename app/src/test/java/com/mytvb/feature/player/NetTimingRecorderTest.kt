package com.mytvb.feature.player

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * NetTimingRecorder / PlaybackNetSummary 纯逻辑验证（issue #210）：
 * 慢阈值 2999/3000 边界、复用连接占位输出、失败 fail 字段与 200 字符截断、
 * DNS/连接分段格式、汇总行计数与清零、30 秒节流窗口。时间源注入冻结，不依赖网络。
 */
class NetTimingRecorderTest {

    // ms → ns 冻结时钟，各用例独立持有
    private val clock = longArrayOf(0L)

    private fun ms(v: Long) = v * 1_000_000L

    private fun newRecorder() = NetTimingRecorder { clock[0] }

    private fun advanceMs(v: Long) {
        clock[0] += ms(v)
    }

    @Before
    fun setUp() {
        PlaybackNetSummary.resetForTest()
        clock[0] = 0L
        PlaybackNetSummary.clock = { clock[0] }
    }

    @After
    fun tearDown() {
        PlaybackNetSummary.resetForTest()
        PlaybackNetSummary.clock = { System.nanoTime() }
    }

    // ===== 慢阈值边界 =====

    @Test
    fun `slow threshold at 3000 emits line and 2999 does not`() {
        val slow = newRecorder()
        slow.onCallStart()
        advanceMs(3000)
        slow.onCallEnd()
        val line = slow.finishedLineOrNull()
        assertNotNull("恰好 3000ms 判慢，逐条打出", line)
        assertTrue(line!!.contains("total=3000"))

        val fast = newRecorder()
        fast.onCallStart()
        advanceMs(2999)
        fast.onCallEnd()
        assertNull("2999ms 不判慢，只进汇总", fast.finishedLineOrNull())
    }

    // ===== 复用连接行格式 =====

    @Test
    fun `reused slow call line marks new false with dash stage placeholders`() {
        val r = newRecorder()
        r.onCallStart()
        advanceMs(120)
        r.onRequestHeadersStart()
        advanceMs(180)
        r.onResponseHeadersEnd("http/1.1", "upos.bilivideo.com", 512L)
        advanceMs(2900)
        r.onCallEnd()

        val line = r.finishedLineOrNull()!!
        assertTrue(line.startsWith("cdn_net host=upos.bilivideo.com"))
        assertTrue(line.contains("proto=http/1.1"))
        assertTrue(line.contains("new=false"))
        assertTrue(line.contains("dns=-(n=- v6=-)"))
        assertTrue(line.contains("connect=- tls=-"))
        assertTrue(line.contains("wait=180"))
        assertTrue(line.contains("total=3200"))
        assertTrue(line.contains("rangeFrom=512"))
        assertTrue(line.endsWith("fail=-"))
    }

    // ===== 失败行：fail 字段与截断 =====

    @Test
    fun `failed call line carries exception summary truncated to 200 chars`() {
        // 走真实链路：Throwable → formatFailure（类名+message 截 200）→ 行内 fail 字段
        val formatted = NetTimingRecorder.formatFailure(java.io.IOException("a".repeat(300)))
        val r = newRecorder()
        r.onCallStart()
        advanceMs(50)
        r.onCallFailed(formatted)

        val line = r.finishedLineOrNull()!!
        assertTrue("失败 call 不受慢阈值限制也逐条打", line.contains("fail="))
        assertEquals("formatFailure 截断到 200 字符", 200, formatted.length)
        assertEquals("行内 fail= 与 formatFailure 产出一致", formatted, line.substringAfterLast("fail="))
        assertTrue(line.contains("total=50"))
        assertTrue(line.contains("new=false"))
    }

    // ===== DNS 分段：地址数与 v6 标记 =====

    @Test
    fun `dns stage reports address count and ipv6 flag`() {
        val r = newRecorder()
        r.onCallStart()
        advanceMs(2)
        r.onDnsStart()
        advanceMs(48)
        r.onDnsEnd(addressCount = 3, hasIpv6 = true)
        advanceMs(3398)
        r.onCallEnd()

        val line = r.finishedLineOrNull()!!
        assertTrue(line.contains("dns=48(n=3 v6=y)"))
        assertTrue("只解析了 DNS 未走到连接，connect 占位", line.contains("connect=-"))
        assertTrue(line.contains("tls=-"))
    }

    // ===== 连接失败：计入 new 与 connect 累计 =====

    @Test
    fun `connect failure counts as new connection with accumulated connect time`() {
        val r = newRecorder()
        r.onCallStart()
        advanceMs(30)
        r.onDnsStart()
        advanceMs(70)
        r.onDnsEnd(addressCount = 2, hasIpv6 = false)
        advanceMs(10)
        r.onConnectStart()
        advanceMs(4890)
        r.onConnectFailed()
        r.onCallFailed("ConnectException: connection refused")

        val line = r.finishedLineOrNull()!!
        assertTrue(line.contains("new=true"))
        assertTrue(line.contains("dns=70(n=2 v6=n)"))
        assertTrue("connectFailed 段也计入 connect 耗时", line.contains("connect=4890"))
        assertTrue(line.contains("tls=-"))
        assertTrue("连接期失败未到请求阶段，wait 占位", line.contains("wait=-"))
        assertTrue(line.contains("total=5000"))
        assertTrue(line.contains("rangeFrom=-1"))
        assertTrue(line.contains("fail=ConnectException: connection refused"))
    }

    // ===== Range 起始字节解析 =====

    @Test
    fun `range start parsing covers bytes header forms and absence`() {
        assertEquals(12345L, NetTimingRecorder.parseRangeStart("bytes=12345-"))
        assertEquals(0L, NetTimingRecorder.parseRangeStart("bytes=0-100"))
        assertEquals(-1L, NetTimingRecorder.parseRangeStart(null))
        assertEquals(-1L, NetTimingRecorder.parseRangeStart(""))
        assertEquals(-1L, NetTimingRecorder.parseRangeStart("bytes=abc-"))
        assertEquals(-1L, NetTimingRecorder.parseRangeStart("items=1-2"))
    }

    // ===== 汇总行：计数、max、清零 =====

    @Test
    fun `summary accumulates counts and maxes then resets after drain`() {
        // call1：复用连接（仅 DNS + 等响应头），total=800 非慢
        val r1 = newRecorder()
        r1.onCallStart()
        advanceMs(50)
        r1.onDnsStart()
        advanceMs(50)
        r1.onDnsEnd(addressCount = 2, hasIpv6 = false)
        advanceMs(120)
        r1.onRequestHeadersStart()
        advanceMs(300)
        r1.onResponseHeadersEnd("http/1.1", "h1", -1L)
        advanceMs(280)
        r1.onCallEnd()
        PlaybackNetSummary.record(r1)

        // call2：新建连接（DNS + TCP + TLS），total=680 非慢
        val r2 = newRecorder()
        r2.onCallStart()
        advanceMs(20)
        r2.onDnsStart()
        advanceMs(20)
        r2.onDnsEnd(addressCount = 1, hasIpv6 = false)
        advanceMs(40)
        r2.onConnectStart()
        advanceMs(80)
        r2.onConnectEnd()
        advanceMs(10)
        r2.onSecureStart()
        advanceMs(90)
        r2.onSecureEnd()
        advanceMs(30)
        r2.onRequestHeadersStart()
        advanceMs(250)
        r2.onResponseHeadersEnd("HTTP/2", "h2", 4096L)
        advanceMs(140)
        r2.onCallEnd()
        PlaybackNetSummary.record(r2)

        advanceMs(30_000L)
        val line = PlaybackNetSummary.drainIfDue()
        assertNotNull(line)
        assertTrue(line!!.contains("cdn_net_summary calls=2 newConnect=1 reused=1"))
        assertTrue(line.contains("dnsMax=50 connectMax=80 tlsMax=90 waitMax=300 totalMax=800"))
        assertTrue(line.contains("slow=0 failed=0"))

        // 清零后窗口内无新 call，即使到点也不再打
        advanceMs(30_000L)
        assertNull("打后清零，无新计数不再打", PlaybackNetSummary.drainIfDue())
    }

    // ===== 30 秒节流窗口 =====

    @Test
    fun `summary suppressed before 30 seconds elapse`() {
        val r = newRecorder()
        r.onCallStart()
        advanceMs(100)
        r.onCallEnd()
        PlaybackNetSummary.record(r)

        advanceMs(29_999L)
        assertNull("不足 30 秒不打汇总", PlaybackNetSummary.drainIfDue())

        advanceMs(1L)
        assertNotNull("到点即打", PlaybackNetSummary.drainIfDue())
    }
}
