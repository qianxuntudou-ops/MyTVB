package com.mytvb.feature.marmot.quality

import com.mytvb.feature.cctv.CctvLiveQuality

/**
 * CCTV 直播画质 Provider（直播固定最高真实画质）。
 *
 * 对标 v1.5.8 `CctvPlayerActivity`：CCTV HLS 直播是单条 master 清单，**运行时页面无可切换的
 * 画质 DOM**（实测 `#player_resolution_bar_player` 不存在，`[itemvalue]` 匹配到的是音效按钮）。
 * 因此起播固定最高档 [CctvLiveQuality.P1080]（档位定义见 [CctvLiveQuality]），换流 = 按当前
 * 档位重建播放器 HTML（[CctvLiveQualityHook] 改写 master 清单的 `b=` 码率窗口真正切流，
 * br 参数官方已忽略）。画质弹窗/用户手选已移除（2026-12-30）：换台由 Activity 调 [resetToTop]
 * 复位到最高档；假档校验（[fallbackToRealTier]）与卡顿恢复（[dropForRecovery]）仍可自动降档。
 *
 * 当前档位保存在本对象（[current]），切台/重建时由 Activity 读取生成 HTML。
 */
class CctvQualityProvider() {

    /** 当前实际生效档位（重建 HTML/解析流时读它；自动降档会改它）。 */
    var current: CctvLiveQuality = CctvLiveQuality.P1080
        private set

    /** 换台复位：回到最高真实档（画质弹窗已移除，直播固定从最高档起播）。 */
    fun resetToTop() {
        current = CctvLiveQuality.P1080
    }

    /**
     * 播放停滞自动恢复用：降一档（由调用方自行重建播放页）。
     * 注意 1080 档顶格锁的仍是 1800k 720p（`_pd`「1080P」变体经实测多数频道是 360P 假档），
     * 因此从 1080/720 都要降到 540 才是真实降码率；已在 360 则无可降，返回 false。
     */
    fun dropForRecovery(): Boolean {
        val next = when (current) {
            CctvLiveQuality.P1080, CctvLiveQuality.P720 -> CctvLiveQuality.P540
            CctvLiveQuality.P540 -> CctvLiveQuality.P360
            CctvLiveQuality.P360 -> null
        } ?: return false
        current = next
        return true
    }

    /**
     * 假档回落（运行时画质校验，2026-11-30）：当前档实际解码高度不达标时降**一档**
     * （不跳档——各档假档情况独立：1080 假档应回落 720 真档，而不是一律跳到 540）。
     * 调用方保证同一频道只回落一次，防多档连续触发。
     * @return 是否还有可降档位
     */
    fun fallbackToRealTier(): Boolean {
        val next = current.nextLower() ?: return false
        current = next
        return true
    }
}
