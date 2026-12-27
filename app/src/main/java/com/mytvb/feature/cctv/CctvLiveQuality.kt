package com.mytvb.feature.cctv

import androidx.annotation.StringRes
import com.mytvb.R

/**
 * CCTV 直播画质档。
 *
 * 官方新版 liveplayer.js 已忽略 createLivePlayer 的 br 参数（2026-10 MuMu 实测：br=1080 与
 * br=360 拉到的都是同一条 720p 流）。真实机制：vdn 接口只下发一条 master 清单 URL（形如
 * `.../index.m3u8?b=200-2100`），CDN 按该 `b=` 码率窗口(kbps)过滤 master 里的变体
 * （BANDWIDTH 落窗才保留；窗口为空时返回全量变体）。因此切画质 = 改写 master
 * 请求的 `b=` 窗口，让清单只含目标档变体，MSE 播放器自然锁档。
 *
 * 各档窗口经 cctv1/cctv13 实测标定（CDN 变体为 1800k/1350k/900k/600k）。
 *
 * 2026-11-30 修正（此前 11-26 的「假档」结论有误，起因是离线探测时 media playlist 请求
 * 未带 `b=` 参数，CDN 对不同 BR 返回同一路流，分片字节数必然相同——不是假档证据）：
 * - 多数频道**确有真 1080p 变体**（3200k/3600k）。此前 P1080 窗口上限 3000 把它过滤在外，
 *   导致「1080P 档实际只拉 720p」。现窗口放宽到 1800-4000，并在播放时把窗口收成 3200-9999
 *   单选 1080p 变体（MixPlayer 自适应选择器会按初始带宽估计选低档，必须单选）；
 * - 少数频道（央3/6/8 等）服务端只配 720p 及以下变体，窗口收窄时 CDN 回落返回 1800k 兜底；
 * - 另有一类「名不副实」：部分频道的 1800k 变体声明 1280x720 实际解码 960x540（频道物理
 *   上限），[isRealDecode] 用 0.7 容差避免误判这类为假档而降档劣化。
 * 档位文案（[displayNameRes]）保持相对档位「超清/高清/标清/流畅」，不对具体分辨率作承诺；
 * [label] 仅作日志与持久化稳定键（沿用历史值，兼容旧存储）。
 */
enum class CctvLiveQuality(
    /** 稳定键：日志与持久化（跨语言/跨版本不变，沿用历史值"1080P"等以兼容旧存储）。 */
    val label: String,
    /** 菜单显示文案（本地化、相对档位；源端分辨率逐频道变化，不对具体分辨率作承诺）。 */
    @StringRes val displayNameRes: Int,
    /** master 清单请求的 `b=` 码率窗口（kbps 低-高），窗口内恰含本档唯一变体。 */
    val bRange: String,
    /** [com.mytvb.feature.marmot.domain.HzItem.level] 档位匹配与显示排序用数值。 */
    val level: Int,
    /** 本档位声明的解码高度（假档判定基准，见 [isRealDecode]）。 */
    val expectedHeight: Int
) {
    // 2026-11-30 修复：原窗口上限 3000 把真 1080p 变体（3200k/3600k）过滤在外，
    // 而多数频道的 1080p 变体是 360p 假档（分片与 600k 档等长）——放宽窗口让真档进候选，
    // 假档由播放后的 [isRealDecode] 运行时校验兜住（假档自动回落真档，见 fallbackToRealTier）
    P1080("1080P", R.string.cctv_quality_best, "1800-4000", 1080, 1080),
    P720("720P", R.string.cctv_quality_high, "1400-2100", 720, 720),
    P540("540P", R.string.cctv_quality_medium, "1200-1400", 540, 576),
    P360("360P", R.string.cctv_quality_low, "200-600", 360, 360);

    fun nextLower(): CctvLiveQuality? = entries.getOrNull(entries.indexOf(this) + 1)

    /** [bRange] 数值化码率窗口（kbps，含边界）：app 端自选变体按此窗过滤 master 变体。 */
    val kbpsWindow: IntRange
        get() {
            val lo = bRange.substringBefore('-').toInt()
            val hi = bRange.substringAfter('-').toInt()
            return lo..hi
        }

    /**
     * 按频道最高变体码率收窗：P1080 且最高变体 ≥ [HAS_TRUE_1080_MIN_KBPS]（有真 1080p
     * 变体）时收成 3200..9999 单选 1080p 变体（原 MarmotLiveActivity `b=3200-9999` 收窗
     * 规则的下沉，app 端选变体与 CDN 收窗兜底共用）；其余档位/情形恒用常规窗口。
     */
    fun selectWindowKbps(maxVariantKbps: Int): IntRange =
        if (this == P1080 && maxVariantKbps >= HAS_TRUE_1080_MIN_KBPS) {
            P1080_SINGLE_WINDOW
        } else {
            kbpsWindow
        }

    companion object {
        /** master 最高变体达到此 kbps 视为频道有真 1080p 变体（3200k 档起）。 */
        const val HAS_TRUE_1080_MIN_KBPS = 3000

        /** P1080 单选收窗：下限高于次档 1800k 只留 1080p 变体，上限盖住 3600k 档。 */
        private val P1080_SINGLE_WINDOW = 3200..9999
    }

    /**
     * 实际解码高度是否达到本档位声明（运行时假档校验，2026-11-30）。
     *
     * 容差 30%：CCTV 变体的声明分辨率与实际解码有出入（部分频道 1800k 声明 1280x720 实际
     * 解码 960x540，属频道物理上限而非假档），取 0.7 系数只识别「远低于声明」的真假档
     * （如声明 1080p 实际仅 360p = 33%），避免把物理上限较低的频道误判降档导致画质劣化。
     */
    fun isRealDecode(actualHeight: Int): Boolean =
        actualHeight > 0 && actualHeight >= expectedHeight * 0.7
}

/**
 * m3u8 master 请求改写脚本：包装 `XMLHttpRequest.open` / `fetch`，把 `...m3u8?b=低-高`
 * 的码率窗口替换为目标档（变体清单 `BR=` 与 `.ts` 分片不改写），master 只含目标变体 →
 * MSE 锁档。必须在 createLivePlayer 之前执行（官方脚本动态加载的 hlsp2p 走 prototype/
 * 全局引用，后装库同样被 hook 覆盖）。
 */
object CctvLiveQualityHook {

    fun script(bRange: String): String = """
        (function() {
          var RANGE = '$bRange';
          function rewrite(url) {
            if (typeof url !== 'string' || url.indexOf('.m3u8') < 0) return url;
            if (!/[?&]b=\d+-\d+/.test(url)) return url;
            var next = url.replace(/([?&]b=)(\d+-\d+)/, function(m, p1) { return p1 + RANGE; });
            if (next !== url) {
              console.log('mybili cctv qualityHook range=' + RANGE + ' url=' + url.slice(0, 120));
            }
            return next;
          }
          var origOpen = XMLHttpRequest.prototype.open;
          XMLHttpRequest.prototype.open = function() {
            if (typeof arguments[1] === 'string') arguments[1] = rewrite(arguments[1]);
            return origOpen.apply(this, arguments);
          };
          if (window.fetch) {
            var origFetch = window.fetch;
            window.fetch = function(input, init) {
              try {
                if (typeof input === 'string') {
                  input = rewrite(input);
                } else if (input && typeof input.url === 'string') {
                  var u = rewrite(input.url);
                  if (u !== input.url) input = new Request(u, input);
                }
              } catch (e) {}
              return origFetch.call(this, input, init);
            };
          }
        })();
    """.trimIndent()
}
