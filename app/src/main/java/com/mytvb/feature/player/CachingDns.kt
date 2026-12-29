package com.mytvb.feature.player

import com.mytvb.core.common.log.AppLog
import okhttp3.Dns
import java.net.InetAddress

/**
 * 进程内 DNS 缓存，实现 [Dns]，套在底层 delegate（默认 [Dns.SYSTEM]）之前。
 *
 * 背景（issue：低配设备 rebuffer）：极米投影/Android 6.0 上 SYSTEM 解析每次 10~16s
 * （PlaybackNet cdn_net 行 dns=16028ms），Android 无进程内 DNS 缓存，播放中音视频流
 * 每隔几十秒重开 OkHttp 连接（new=true）就重查 DNS，撞死约 1.2s 的缓冲导致 rebuffer；
 * 连接建立后速度正常，唯一慢的就是 DNS。此类把解析结果按 host 缓存后，重开连接
 * 直接复用缓存地址，DNS 耗时归零。
 *
 * 语义：
 * - TTL [DEFAULT_TTL_MS] ms，从写入算起（命中不续期），过期重查 delegate 并刷新。
 * - 查询失败（未知主机等）不缓存，原样抛出 delegate 的异常。
 * - 上限 [MAX_ENTRIES] 个 host，超出淘汰最久未使用条目（LinkedHashMap accessOrder）。
 *
 * 线程安全：查表/写表一把锁；慢查询（低配设备可达 10~16s）在锁外做，不阻塞
 * 其他 host 的并发查询。并发同 host miss 可能重复查一次 delegate，属可接受竞态。
 *
 * delegate 注入便于单测用 fake 计数与控制返回；clock 注入便于冻结时间测 TTL。
 */
class CachingDns(
    private val delegate: Dns = Dns.SYSTEM,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxEntries: Int = MAX_ENTRIES,
    private val clock: () -> Long = System::currentTimeMillis,
) : Dns {

    private class Entry(val addresses: List<InetAddress>, val expiresAtMs: Long)

    // accessOrder=true：每次 get/put 把条目挪到队尾，removeEldestEntry 删队头即最久未使用
    private val cache = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>): Boolean {
            return size > maxEntries
        }
    }

    override fun lookup(hostname: String): List<InetAddress> {
        synchronized(cache) {
            val entry = cache[hostname]
            if (entry != null) {
                if (clock() < entry.expiresAtMs) {
                    AppLog.d(LOG_TAG, "dns_cache hit=memory host=$hostname")
                    return entry.addresses
                }
                AppLog.d(LOG_TAG, "dns_cache hit=expired host=$hostname")
                cache.remove(hostname)
            } else {
                AppLog.d(LOG_TAG, "dns_cache hit=miss host=$hostname")
            }
        }
        val addresses = delegate.lookup(hostname)
        synchronized(cache) {
            cache[hostname] = Entry(addresses, clock() + ttlMs)
            // 并发窗口内可能已超限，逐个淘汰到上限内（队头即最久未使用）
            val iterator = cache.entries.iterator()
            while (cache.size > maxEntries && iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
        return addresses
    }

    companion object {
        // 与 cdn_net / cdn_diag 生态同 tag，排查时可对照同一窗口的解析与连接行为
        private const val LOG_TAG = "PlaybackNet"
        const val DEFAULT_TTL_MS = 300_000L
        const val MAX_ENTRIES = 64
    }
}
