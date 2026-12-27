package com.mytvb.feature.cctv.h5e

import com.mytvb.feature.cctv.CctvLiveQuality
import java.net.URI

/**
 * CCTV 官方线路 HLS master 变体解析与锁档选变体（纯 Kotlin，不依赖 Android、不打日志）。
 *
 * 背景：5 家 CDN 里网宿（域名含 wscdns.com）不认 master URL 的 `b=` 码率窗口参数，恒回
 * 全量变体清单，ExoPlayer 自适应（ABR）自选变体会播出 360p，画质校验把 720P 真档误判为
 * 假档。改为 app 自己解析 master 文本，按档位码率窗口选定唯一变体，只把该变体的 media
 * playlist 绝对 URL 交给 ExoPlayer（预取同一 URL）；选定失败时调用方回退 CDN `b=` 收窗。
 *
 * 解析按 HLS 规范：属性行 `#EXT-X-STREAM-INF:...` 之后第一个非空、非 `#` 开头的行是它的
 * URI 行。清单文本不含 `#EXT-X-STREAM-INF`（已是 media playlist）或 masterUrl 非法时返回
 * 空表；单条变体解析失败跳过该条，不影响其它。
 */
object CctvHlsVariantSelector {

    /** master 清单里的一个变体条目。BANDWIDTH 换算 kbps（bps/1000）；RESOLUTION 缺失记 0。 */
    data class Variant(
        val bandwidthKbps: Int,
        val width: Int,
        val height: Int,
        val absoluteUrl: String
    )

    /** 前缀限定 `(?:^|[,:])` 防止把 AVERAGE-BANDWIDTH 的数字误当 BANDWIDTH。 */
    private val BANDWIDTH_RE = Regex("(?:^|[,:])BANDWIDTH=(\\d+)")

    private val RESOLUTION_RE = Regex("(?:^|[,:])RESOLUTION=(\\d+)x(\\d+)")

    /** 解析 master 全部变体；文本非 master（无变体条目）或 masterUrl 非法返回空表。 */
    fun parseVariants(masterText: String, masterUrl: String): List<Variant> {
        if (!masterText.contains("#EXT-X-STREAM-INF")) return emptyList()
        val base = runCatching { URI(masterUrl) }.getOrNull() ?: return emptyList()
        // masterUrl 必须是绝对 URL（有 scheme），否则变体 URI 无法绝对化
        // （java.net.URI 对空串等相对引用不抛异常，需显式拦）
        if (base.scheme == null) return emptyList()
        val variants = ArrayList<Variant>()
        var pendingAttrs: String? = null
        for (rawLine in masterText.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                // 连续属性行（畸形清单）：后者覆盖前者，URI 归属最新属性行
                pendingAttrs = line
                continue
            }
            if (line.startsWith("#")) continue
            val attrs = pendingAttrs ?: continue
            pendingAttrs = null
            parseVariant(attrs, line, base)?.let(variants::add)
        }
        return variants
    }

    /**
     * 码率落在 [minKbps, maxKbps]（含边界）里取最高者；码率相同取先出现者；无候选返回 null。
     */
    fun selectHighestInWindow(variants: List<Variant>, minKbps: Int, maxKbps: Int): Variant? {
        var best: Variant? = null
        for (v in variants) {
            if (v.bandwidthKbps < minKbps || v.bandwidthKbps > maxKbps) continue
            if (best == null || v.bandwidthKbps > best.bandwidthKbps) best = v
        }
        return best
    }

    /**
     * 按档位选变体：窗口取 [quality.selectWindowKbps]（P1080 且频道有真 1080p 变体时收成
     * 3200-9999 单选，否则常规档位窗口）。
     */
    fun pick(
        masterText: String,
        masterUrl: String,
        quality: CctvLiveQuality,
        maxVariantKbps: Int
    ): Variant? {
        val variants = parseVariants(masterText, masterUrl)
        if (variants.isEmpty()) return null
        val window = quality.selectWindowKbps(maxVariantKbps)
        return selectHighestInWindow(variants, window.first, window.last)
    }

    /** 单条变体解析：无 BANDWIDTH、URI 无法绝对化都视为解析失败，跳过该条。 */
    private fun parseVariant(attrs: String, uriLine: String, base: URI): Variant? {
        val bps = BANDWIDTH_RE.find(attrs)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        val resolution = RESOLUTION_RE.find(attrs)
        val absoluteUrl = runCatching { base.resolve(uriLine).toString() }.getOrNull() ?: return null
        return Variant(
            bandwidthKbps = bps / 1000,
            width = resolution?.groupValues?.get(1)?.toIntOrNull() ?: 0,
            height = resolution?.groupValues?.get(2)?.toIntOrNull() ?: 0,
            absoluteUrl = absoluteUrl
        )
    }
}
