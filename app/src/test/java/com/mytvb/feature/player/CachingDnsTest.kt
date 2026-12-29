package com.mytvb.feature.player

import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException

/**
 * CachingDns 纯 JVM 验证：命中不重复查底层、过期重查、失败不缓存且抛原异常、
 * 上限 LRU 淘汰。delegate 用 fake（计数 + 可控返回/抛错），时钟注入冻结。
 */
class CachingDnsTest {

    /** 可控 fake delegate：计数调用、按 host 返回预置地址或抛预构造异常。 */
    private class FakeDns(
        private val table: Map<String, List<InetAddress>> = emptyMap(),
        private val failures: Map<String, UnknownHostException> = emptyMap(),
    ) : Dns {
        var callCount = 0
        val queriedHosts = mutableListOf<String>()

        override fun lookup(hostname: String): List<InetAddress> {
            callCount++
            queriedHosts.add(hostname)
            failures[hostname]?.let { throw it }
            return table[hostname]
                ?: throw UnknownHostException("fake dns: no entry for $hostname")
        }
    }

    // ms 冻结时钟，各用例独立推进
    private val clock = longArrayOf(0L)

    private fun addr(ip: String, octets: ByteArray): InetAddress =
        InetAddress.getByAddress("$ip.${octets.joinToString(".")}", octets)

    private fun inet(octet4: Int) = addr(
        "test",
        byteArrayOf(10, 0, 0, octet4.toByte()),
    )

    private fun newCachingDns(delegate: Dns, ttlMs: Long = CachingDns.DEFAULT_TTL_MS) =
        CachingDns(delegate = delegate, ttlMs = ttlMs, clock = { clock[0] })

    private fun advanceMs(v: Long) {
        clock[0] += v
    }

    // ===== 命中不重复查底层 =====

    @Test
    fun `cache hit within ttl does not re-query delegate`() {
        val a = inet(1)
        val fake = FakeDns(table = mapOf("upos.bilivideo.com" to listOf(a)))
        val dns = newCachingDns(fake)

        val first = dns.lookup("upos.bilivideo.com")
        advanceMs(CachingDns.DEFAULT_TTL_MS - 1)
        val second = dns.lookup("upos.bilivideo.com")

        assertEquals("TTL 内第二次命中缓存，底层只查一次", 1, fake.callCount)
        assertEquals(listOf(a), first)
        assertEquals(listOf(a), second)
    }

    // ===== 过期重查 =====

    @Test
    fun `expired entry re-queries delegate and refreshes`() {
        val fake = FakeDns(table = mapOf("upos.bilivideo.com" to listOf(inet(2))))
        val dns = newCachingDns(fake)

        dns.lookup("upos.bilivideo.com")
        advanceMs(CachingDns.DEFAULT_TTL_MS)
        dns.lookup("upos.bilivideo.com")
        assertEquals("恰好到 TTL 即过期重查", 2, fake.callCount)

        // 重查后写入时间刷新：再走一个完整 TTL 内仍命中
        advanceMs(CachingDns.DEFAULT_TTL_MS - 1)
        dns.lookup("upos.bilivideo.com")
        assertEquals("过期重查刷新 TTL，窗口内第三次命中", 2, fake.callCount)
    }

    // ===== 失败不缓存且抛原异常 =====

    @Test
    fun `failure is not cached and rethrows original exception`() {
        val original = UnknownHostException("resolve failed: down.host")
        val fake = FakeDns(
            table = mapOf("upos.bilivideo.com" to listOf(inet(3))),
            failures = mapOf("down.host" to original),
        )
        val dns = newCachingDns(fake)

        // 先缓存成功条目，末尾验证失败不把它挤掉
        assertEquals(listOf(inet(3)), dns.lookup("upos.bilivideo.com"))
        assertEquals(1, fake.callCount)

        val caught = runCatching { dns.lookup("down.host") }.exceptionOrNull()
        assertSame("抛出的是 delegate 的原异常实例", original, caught)
        assertEquals(2, fake.callCount)

        // 失败不缓存：紧接着再查仍走 delegate
        val caught2 = runCatching { dns.lookup("down.host") }.exceptionOrNull()
        assertSame(original, caught2)
        assertEquals("失败条目不落缓存，第二次仍查底层", 3, fake.callCount)

        // 失败不会挤掉缓存里其他 host 的成功条目
        val cached = dns.lookup("upos.bilivideo.com")
        assertEquals(listOf(inet(3)), cached)
        assertEquals("成功条目仍可命中", 3, fake.callCount)
    }

    // ===== 上限淘汰（LRU）=====

    @Test
    fun `evicts least recently used entry beyond capacity`() {
        val fake = FakeDns(
            table = mapOf(
                "a.host" to listOf(inet(4)),
                "b.host" to listOf(inet(5)),
                "c.host" to listOf(inet(6)),
            ),
        )
        val dns = CachingDns(delegate = fake, maxEntries = 2, clock = { clock[0] })

        dns.lookup("a.host") // cache: [a]
        dns.lookup("b.host") // cache: [a, b]
        dns.lookup("c.host") // 超限，淘汰最久未使用的 a → cache: [b, c]

        val callsBefore = fake.callCount
        dns.lookup("b.host")
        assertEquals("b 仍在缓存内命中", callsBefore, fake.callCount)
        dns.lookup("c.host")
        assertEquals("c 仍在缓存内命中", callsBefore, fake.callCount)

        dns.lookup("a.host")
        assertEquals("a 已被淘汰，重查底层", callsBefore + 1, fake.callCount)
        assertTrue(fake.queriedHosts.contains("a.host"))
    }

    @Test
    fun `hit refreshes lru order so older entry is evicted first`() {
        val fake = FakeDns(
            table = mapOf(
                "a.host" to listOf(inet(7)),
                "b.host" to listOf(inet(8)),
                "c.host" to listOf(inet(9)),
            ),
        )
        val dns = CachingDns(delegate = fake, maxEntries = 2, clock = { clock[0] })

        dns.lookup("a.host") // [a]
        dns.lookup("b.host") // [a, b]
        dns.lookup("a.host") // a 续用到队尾（accessOrder），最久未使用变为 b → [b, a]
        dns.lookup("c.host") // 淘汰 b → [a, c]

        val callsBefore = fake.callCount
        dns.lookup("a.host")
        assertEquals("刚续期过的 a 未被淘汰", callsBefore, fake.callCount)
        dns.lookup("c.host")
        assertEquals(callsBefore, fake.callCount)
        dns.lookup("b.host")
        assertEquals("被淘汰的是更久未使用的 b", callsBefore + 1, fake.callCount)
    }
}
