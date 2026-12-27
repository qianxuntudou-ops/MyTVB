@file:Suppress("SpellCheckingInspection")

package com.mytvb.feature.player

import com.mytvb.core.common.log.AppLog
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.Protocol
import okhttp3.Response
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy

/**
 * 单个 OkHttp call 的分段耗时记录器（issue #210）。
 *
 * 纯观测：只统计 DNS / TCP 连接 / TLS 握手 / 等响应头各段耗时，不改变任何网络行为。
 * 纯逻辑无网络依赖——时间源经构造注入（nowNanos），各阶段时长由 EventListener 回调
 * 驱动；结算后 [finishedLineOrNull] 产出慢/失败日志行，供单测直接断言文案。
 */
internal class NetTimingRecorder(private val nowNanos: () -> Long = System::nanoTime) {

    private var callStartNanos = -1L
    private var callEndNanos = -1L
    private var finished = false

    // DNS 可能多轮（换路由重解析），累计时长；地址数与 v6 记最后一次
    private var dnsAccumNanos = 0L
    private var dnsStartNanos = -1L
    private var lastDnsCount = -1
    private var lastDnsHasV6: Boolean? = null

    // 连接可能多次尝试（多路由失败重试），累计时长并记单次最大；connectFailed 也要结算计时
    private var connectAccumNanos = 0L
    private var connectStartNanos = -1L
    private var connectMaxNanos = -1L
    private var connectStartCount = 0

    private var secureAccumNanos = 0L
    private var secureStartNanos = -1L
    private var secureSeen = false

    private var requestHeadersStartNanos = -1L
    private var waitNanos = -1L

    private var protocol: String? = null
    private var host: String? = null
    private var rangeFrom = -1L
    private var failure: String? = null

    @Synchronized
    fun onCallStart() {
        callStartNanos = nowNanos()
    }

    @Synchronized
    fun onDnsStart() {
        dnsStartNanos = nowNanos()
    }

    @Synchronized
    fun onDnsEnd(addressCount: Int, hasIpv6: Boolean) {
        if (dnsStartNanos >= 0) {
            dnsAccumNanos += nowNanos() - dnsStartNanos
            dnsStartNanos = -1L
        }
        lastDnsCount = addressCount
        lastDnsHasV6 = hasIpv6
    }

    @Synchronized
    fun onConnectStart() {
        connectStartCount++
        connectStartNanos = nowNanos()
    }

    @Synchronized
    fun onConnectEnd() {
        settleConnect()
    }

    @Synchronized
    fun onConnectFailed() {
        settleConnect()
    }

    @Synchronized
    fun onSecureStart() {
        secureStartNanos = nowNanos()
    }

    @Synchronized
    fun onSecureEnd() {
        if (secureStartNanos >= 0) {
            secureAccumNanos += nowNanos() - secureStartNanos
            secureStartNanos = -1L
        }
        secureSeen = true
    }

    @Synchronized
    fun onRequestHeadersStart() {
        requestHeadersStartNanos = nowNanos()
    }

    @Synchronized
    fun onResponseHeadersEnd(protocol: String, host: String, rangeFrom: Long) {
        if (requestHeadersStartNanos >= 0) {
            waitNanos = nowNanos() - requestHeadersStartNanos
        }
        // 重定向链会回调多次，以最终请求的响应为准
        this.protocol = protocol
        this.host = host
        this.rangeFrom = rangeFrom
    }

    @Synchronized
    fun onCallEnd() {
        callEndNanos = nowNanos()
        finished = true
    }

    @Synchronized
    fun onCallFailed(failure: String) {
        this.failure = failure
        callEndNanos = nowNanos()
        finished = true
    }

    private fun settleConnect() {
        if (connectStartNanos >= 0) {
            val took = nowNanos() - connectStartNanos
            connectAccumNanos += took
            if (took > connectMaxNanos) connectMaxNanos = took
            connectStartNanos = -1L
        }
    }

    internal val isNewConnect: Boolean
        get() = connectStartCount > 0

    internal val isFailed: Boolean
        get() = failure != null

    internal val isSlow: Boolean
        get() = totalNanos?.let { it >= SLOW_CALL_THRESHOLD_NANOS } ?: false

    internal val totalMillis: Long?
        get() = totalNanos?.let { it / NANOS_PER_MS }

    internal val dnsMillis: Long?
        get() = if (lastDnsCount >= 0) dnsAccumNanos / NANOS_PER_MS else null

    internal val connectMillis: Long?
        get() = if (connectStartCount > 0) connectAccumNanos / NANOS_PER_MS else null

    internal val tlsMillis: Long?
        get() = if (secureSeen) secureAccumNanos / NANOS_PER_MS else null

    internal val waitMillis: Long?
        get() = if (waitNanos >= 0) waitNanos / NANOS_PER_MS else null

    private val totalNanos: Long?
        get() = if (callStartNanos >= 0 && callEndNanos >= 0) callEndNanos - callStartNanos else null

    /**
     * call 结算后的慢/失败日志行；非慢且未失败返回 null（由调用方计入汇总计数即可）。
     */
    @Synchronized
    internal fun finishedLineOrNull(): String? {
        if (!finished) return null
        val total = totalMillis ?: return null
        if (failure == null && total < SLOW_CALL_THRESHOLD_MS) return null
        return buildString {
            append("cdn_net host=").append(host ?: "-")
            append(" proto=").append(protocol ?: "-")
            append(" new=").append(isNewConnect)
            append(" dns=")
            if (lastDnsCount >= 0) {
                append(dnsAccumNanos / NANOS_PER_MS)
                    .append("(n=").append(lastDnsCount)
                    .append(" v6=").append(if (lastDnsHasV6 == true) "y" else "n")
                    .append(')')
            } else {
                append("-(n=- v6=-)")
            }
            append(" connect=").append(connectMillis ?: "-")
            append(" tls=").append(tlsMillis ?: "-")
            append(" wait=").append(waitMillis ?: "-")
            append(" total=").append(total)
            append(" rangeFrom=").append(rangeFrom)
            append(" fail=").append(failure ?: "-")
        }
    }

    companion object {
        internal const val SLOW_CALL_THRESHOLD_MS = 3000L
        internal val SLOW_CALL_THRESHOLD_NANOS = SLOW_CALL_THRESHOLD_MS * NANOS_PER_MS
        private const val NANOS_PER_MS = 1_000_000L

        /** IOException 类名 + message，整体截断到 200 字符（防超长 URL 报错刷屏）。 */
        internal fun formatFailure(e: Throwable): String = buildString {
            append(e.javaClass.simpleName)
            e.message?.takeIf { it.isNotEmpty() }?.let { append(": ").append(it) }
        }.take(200)

        /** Range 请求头起始字节（"bytes=123-" → 123）；无 Range 或格式不合法返回 -1。 */
        internal fun parseRangeStart(header: String?): Long {
            if (header.isNullOrBlank() || !header.startsWith("bytes=")) return -1L
            return header.removePrefix("bytes=").substringBefore('-').trim()
                .toLongOrNull() ?: -1L
        }
    }
}

/**
 * 进程级窗口计数器：非慢非失败的 call 不逐条打，累计后每 [SUMMARY_INTERVAL_MS]
 * 打一条汇总（到点且窗口内有 call 才打，打后清零）。与 playerOkHttpClient 同生命周期，
 * 线程安全；时间源 [clock] 可注入供单测冻结推进。
 */
internal object PlaybackNetSummary {

    internal const val SUMMARY_INTERVAL_MS = 30_000L

    internal var clock: () -> Long = System::nanoTime

    private var windowStartNanos = 0L
    private var calls = 0
    private var newConnects = 0
    private var slow = 0
    private var failed = 0
    private var dnsMax = -1L
    private var connectMax = -1L
    private var tlsMax = -1L
    private var waitMax = -1L
    private var totalMax = -1L

    @Synchronized
    internal fun record(recorder: NetTimingRecorder) {
        val now = clock()
        if (windowStartNanos == 0L) windowStartNanos = now
        calls++
        if (recorder.isNewConnect) newConnects++
        if (recorder.isSlow) slow++
        if (recorder.isFailed) failed++
        recorder.dnsMillis?.let { if (it > dnsMax) dnsMax = it }
        recorder.connectMillis?.let { if (it > connectMax) connectMax = it }
        recorder.tlsMillis?.let { if (it > tlsMax) tlsMax = it }
        recorder.waitMillis?.let { if (it > waitMax) waitMax = it }
        recorder.totalMillis?.let { if (it > totalMax) totalMax = it }
    }

    /** 到点（距窗口起点 ≥30s）且窗口内有 call 才产出汇总行，产出即清零开新窗。 */
    @Synchronized
    internal fun drainIfDue(): String? {
        if (calls <= 0) return null
        val now = clock()
        if (now - windowStartNanos < SUMMARY_INTERVAL_MS * 1_000_000L) return null
        val line = "cdn_net_summary calls=$calls newConnect=$newConnects reused=${calls - newConnects}" +
            " dnsMax=${msOrDash(dnsMax)} connectMax=${msOrDash(connectMax)} tlsMax=${msOrDash(tlsMax)}" +
            " waitMax=${msOrDash(waitMax)} totalMax=${msOrDash(totalMax)}" +
            " slow=$slow failed=$failed"
        calls = 0
        newConnects = 0
        slow = 0
        failed = 0
        dnsMax = -1L
        connectMax = -1L
        tlsMax = -1L
        waitMax = -1L
        totalMax = -1L
        windowStartNanos = now
        return line
    }

    private fun msOrDash(v: Long): String = if (v >= 0) v.toString() else "-"

    internal fun resetForTest() {
        calls = 0
        newConnects = 0
        slow = 0
        failed = 0
        dnsMax = -1L
        connectMax = -1L
        tlsMax = -1L
        waitMax = -1L
        totalMax = -1L
        windowStartNanos = 0L
    }
}

/**
 * 播放网络栈 OkHttp EventListener（issue #210）：拆解「新建连接慢在哪一层」——
 * DNS / TCP 连接 / TLS 握手 / 等响应头分段耗时 + 协议版本 + 是否复用连接 + DNS 地址族。
 * 纯观测，不改任何网络行为；每个 call 一个实例（EventListener.Factory 契约）。
 * 慢 call（总耗时 ≥3s）或失败 call 逐条打 I 级，其余按 30s 窗口打汇总，tag=PlaybackNet。
 */
class PlayerNetEventListener : EventListener() {

    private val recorder = NetTimingRecorder()

    override fun callStart(call: Call) {
        recorder.onCallStart()
    }

    override fun dnsStart(call: Call, domainName: String) {
        recorder.onDnsStart()
    }

    override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
        recorder.onDnsEnd(inetAddressList.size, inetAddressList.any { it is Inet6Address })
    }

    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        recorder.onConnectStart()
    }

    override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) {
        recorder.onConnectEnd()
    }

    override fun connectFailed(
        call: Call,
        inetSocketAddress: InetSocketAddress,
        proxy: Proxy,
        protocol: Protocol?,
        ioe: IOException
    ) {
        recorder.onConnectFailed()
    }

    override fun secureConnectStart(call: Call) {
        recorder.onSecureStart()
    }

    override fun secureConnectEnd(call: Call, handshake: Handshake?) {
        recorder.onSecureEnd()
    }

    override fun requestHeadersStart(call: Call) {
        recorder.onRequestHeadersStart()
    }

    override fun responseHeadersEnd(call: Call, response: Response) {
        recorder.onResponseHeadersEnd(
            protocol = response.protocol.toString(),
            host = response.request.url.host,
            rangeFrom = parseRangeStart(response.request.header("Range"))
        )
    }

    override fun callEnd(call: Call) {
        recorder.onCallEnd()
        publish()
    }

    override fun callFailed(call: Call, ioe: IOException) {
        recorder.onCallFailed(formatFailure(ioe))
        publish()
    }

    private fun publish() {
        recorder.finishedLineOrNull()?.let { AppLog.i(LOG_TAG, it) }
        PlaybackNetSummary.record(recorder)
        PlaybackNetSummary.drainIfDue()?.let { AppLog.i(LOG_TAG, it) }
    }

    companion object {
        const val LOG_TAG = "PlaybackNet"

        internal fun parseRangeStart(header: String?): Long = NetTimingRecorder.parseRangeStart(header)
        internal fun formatFailure(e: Throwable): String = NetTimingRecorder.formatFailure(e)

        val FACTORY: EventListener.Factory = EventListener.Factory { PlayerNetEventListener() }
    }
}
