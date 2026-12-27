package com.mytvb.feature.cctv.h5e

import com.mytvb.core.common.log.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/**
 * CCTV 直播起播预取器（issue#106 换台提速，借鉴 nTv 的 startup gate 机制）。
 *
 * vdn 解析完成后立刻（与 ExoPlayer 构建/prepare 并行）预取 ExoPlayer 将请求的清单 URL →
 * 尾部 2 个分片并完成 H5e 解密，全部存入一次性交接缓存；ExoPlayer 首个清单/分片
 * 请求经 [CctvH5eDataSource] 命中缓存直接回放，把「清单往返 + 分片下载解密」
 * 从播放器起播关键路径中移除。锁档成功时预取 URL 是选定变体的 media playlist
 * （内容无变体条目，直接取尾部分片）；选定失败回退时是按档位改窗的 master
 * （含变体条目，取第一个变体的 media playlist）。
 *
 * 交接缓存为 take 即删语义（同 nTv HlsStartupPlaylistCache）：媒体清单只在播放器
 * **首次**请求时命中，后续 reload 走网络拿到最新窗口，不缓存滚动清单。
 * 预取在任何阶段失败都静默放弃——缓存不命中即回退纯网络路径，行为与无预取一致。
 */
object CctvLivePrefetcher {

    private const val TAG = "CctvLivePrefetcher"

    /** 交接缓存条目寿命：超过视为过期不交付（起播窗口短，防陈旧清单）。 */
    private const val ENTRY_MAX_AGE_MS = 15_000L

    /** 预取的分片数（CCTV 分片 4s/段：尾部 2 段 ≈ 起播门槛 1.5s + 追边余量）。 */
    private const val PREFETCH_SEGMENTS = 2

    private data class Entry(val body: ByteArray, val at: Long)

    private val entries = HashMap<String, Entry>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var prefetchJob: Job? = null

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    /**
     * 启动一次预取（换台/重试入口调用）。会取消上一次未完成的预取。
     *
     * [playlistUrl] 即 ExoPlayer 将请求的清单 URL（锁档成功=选定变体 media playlist，
     * 选定失败回退=按档位改窗的 master），预取缓存以该 URL 为键，与 [CctvH5eDataSource]
     * 按 dataSpec.uri.toString() 的精确匹配对齐。拉到清单后按内容分流：
     * 无 `#EXT-X-STREAM-INF` 即 media playlist 直接取尾部分片；有则按 master 处理，
     * 取第一个变体的 media playlist。
     */
    fun prefetchAsync(playlistUrl: String, referer: String) {
        cancel()
        entries.clear()
        prefetchJob = scope.launch {
            val startedAt = android.os.SystemClock.elapsedRealtime()
            try {
                val body = fetch(playlistUrl, referer)
                    ?: return@launch AppLog.w(TAG, "预取清单失败，放弃")
                put(playlistUrl, body)
                val text = body.decodeToString()
                val mediaUrl: String
                val mediaBody: ByteArray
                if (text.contains("#EXT-X-STREAM-INF")) {
                    // master 路径（回退兜底）：取第一个变体（b= 锁档后通常恰一条）的媒体清单
                    val variantUrl = pickVariantUrl(text, playlistUrl)
                    if (variantUrl != null) {
                        val media = fetch(variantUrl, referer) ?: return@launch AppLog.w(TAG, "预取媒体清单失败，放弃")
                        put(variantUrl, media)
                        mediaUrl = variantUrl
                        mediaBody = media
                    } else {
                        // 畸形 master（有变体条目但没取到 URI 行）：同旧实现按原样回落
                        mediaUrl = playlistUrl
                        mediaBody = body
                    }
                } else {
                    // 传入 URL 本身就是 media playlist（锁档选定路径）
                    mediaUrl = playlistUrl
                    mediaBody = body
                }
                val segments = pickTailSegments(mediaBody.decodeToString(), mediaUrl, PREFETCH_SEGMENTS)
                if (segments.isEmpty()) return@launch AppLog.w(TAG, "媒体清单无分片，放弃")
                // 尾段并发下载 + 解密（native 每线程独立 wasm 上下文，与播放线程互不干扰）
                val decrypted = segments.map { seg ->
                    async {
                        try {
                            val body = fetch(seg, referer) ?: return@async null
                            if (!looksLikeTransportStream(body)) return@async null
                            CctvH5eDecryptor.decryptTransportStream(body)
                        } catch (t: Throwable) {
                            // 协程取消信号必须重抛（同本文件外层 catch 的口径），
                            // 否则 prefetchAsync 的 cancel() 停不住在途解密。
                            if (t is kotlinx.coroutines.CancellationException) throw t
                            AppLog.w(TAG, "预取分片解密异常: ${t.message}")
                            null
                        } finally {
                            // 用完即放：预取跑在 Dispatchers.IO 线程池上，线程长期存活、
                            // 不会触发原生侧的 pthread 退出析构；不在这里放，每次起播/换台
                            // 都会多留一份 16~96MB 的 wasm 线性内存
                            // （见 cctv_h5e_decryptor.c 的 __thread 状态说明）。
                            // 同线程后续若再解密，ensure_module_ready 会重新初始化。
                            runCatching { CctvH5eDecryptor.releaseThreadContext() }
                        }
                    }
                }.map { it.await() }
                var ok = 0
                segments.forEachIndexed { i, seg ->
                    decrypted[i]?.let { put(seg, it); ok++ }
                }
                AppLog.i(TAG, "预取完成 ${ok}/${segments.size} 段 清单${if (mediaUrl == playlistUrl) 1 else 2}张 耗时${android.os.SystemClock.elapsedRealtime() - startedAt}ms")
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                AppLog.w(TAG, "预取异常（忽略，走网络路径）: ${t.message}")
            }
        }
    }

    /** 一次性取走缓存（命中即删）。返回 null 表示未命中/已过期/已取走。 */
    fun take(url: String): ByteArray? {
        synchronized(entries) {
            val entry = entries.remove(url) ?: return null
            val age = android.os.SystemClock.elapsedRealtime() - entry.at
            if (age > ENTRY_MAX_AGE_MS) return null
            return entry.body
        }
    }

    /** 换台/退出清理：取消在途预取并清空缓存（防旧频道数据被新频道误命中、省内存）。 */
    fun cancel() {
        prefetchJob?.cancel()
        prefetchJob = null
        synchronized(entries) { entries.clear() }
    }

    private fun put(url: String, body: ByteArray) {
        synchronized(entries) { entries[url] = Entry(body, android.os.SystemClock.elapsedRealtime()) }
    }

    private fun fetch(url: String, referer: String): ByteArray? = try {
        val request = Request.Builder().url(url).header("Referer", referer).get().build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) null
            else response.body?.bytes()
        }
    } catch (t: Throwable) {
        AppLog.w(TAG, "预取请求失败 url=${url.take(60)}: ${t.message}")
        null
    }

    /** master 清单取最高档变体 URL（b= 窗口锁档后通常恰一条）；非 master 返回 null。 */
    private fun pickVariantUrl(masterText: String, masterUrl: String): String? {
        if (!masterText.contains("#EXT-X-STREAM-INF")) return null
        val lines = masterText.lines()
        for (i in lines.indices) {
            if (lines[i].startsWith("#EXT-X-STREAM-INF") && i + 1 < lines.size) {
                val uri = lines[i + 1].trim()
                if (uri.isNotEmpty() && !uri.startsWith("#")) {
                    return java.net.URI(masterUrl).resolve(uri).toString()
                }
            }
        }
        return null
    }

    /** 媒体清单取尾部 [count] 个分片 URL（绝对化）。 */
    private fun pickTailSegments(mediaText: String, mediaUrl: String, count: Int): List<String> {
        val uris = ArrayList<String>()
        val base = java.net.URI(mediaUrl)
        for (line in mediaText.lines()) {
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#")) continue
            runCatching { uris.add(base.resolve(t).toString()) }
        }
        return if (uris.size <= count) uris else uris.subList(uris.size - count, uris.size)
    }

    private fun looksLikeTransportStream(bytes: ByteArray): Boolean {
        if (bytes.size < 188 || bytes.size % 188 != 0) return false
        if (bytes[0] != 0x47.toByte()) return false
        if (bytes.size >= 376 && bytes[188] != 0x47.toByte()) return false
        return true
    }
}
