package com.mytvb.feature.cctv

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [CctvLiveQuality] 码率窗口纯逻辑单测：kbpsWindow 与 bRange 数值一致性、
 * selectWindowKbps 的 P1080 收窗规则（最高变体 ≥3000k 收成 3200..9999 单选 1080p
 * 变体，其余恒用本档常规窗口）。
 */
class CctvLiveQualityWindowTest {

    @Test
    fun kbpsWindow_matchesBRange() {
        assertEquals(1800..4000, CctvLiveQuality.P1080.kbpsWindow)
        assertEquals(1400..2100, CctvLiveQuality.P720.kbpsWindow)
        assertEquals(1200..1400, CctvLiveQuality.P540.kbpsWindow)
        assertEquals(200..600, CctvLiveQuality.P360.kbpsWindow)
        assertEquals("1800-4000", "${CctvLiveQuality.P1080.kbpsWindow.first}-${CctvLiveQuality.P1080.kbpsWindow.last}")
        assertEquals("1400-2100", "${CctvLiveQuality.P720.kbpsWindow.first}-${CctvLiveQuality.P720.kbpsWindow.last}")
        assertEquals("1200-1400", "${CctvLiveQuality.P540.kbpsWindow.first}-${CctvLiveQuality.P540.kbpsWindow.last}")
        assertEquals("200-600", "${CctvLiveQuality.P360.kbpsWindow.first}-${CctvLiveQuality.P360.kbpsWindow.last}")
    }

    @Test
    fun p1080SelectWindow_narrowsOnTrue1080Variant() {
        assertEquals(3200..9999, CctvLiveQuality.P1080.selectWindowKbps(3200))
        // 边界：恰好 3000k 也视为有真 1080p 变体
        assertEquals(3200..9999, CctvLiveQuality.P1080.selectWindowKbps(3000))
        assertEquals(1800..4000, CctvLiveQuality.P1080.selectWindowKbps(2999))
        assertEquals(1800..4000, CctvLiveQuality.P1080.selectWindowKbps(0))
    }

    @Test
    fun otherQualities_windowUnaffectedByMaxVariant() {
        for (maxKbps in listOf(0, 1800, 3000, 99999)) {
            assertEquals(CctvLiveQuality.P720.kbpsWindow, CctvLiveQuality.P720.selectWindowKbps(maxKbps))
            assertEquals(CctvLiveQuality.P540.kbpsWindow, CctvLiveQuality.P540.selectWindowKbps(maxKbps))
            assertEquals(CctvLiveQuality.P360.kbpsWindow, CctvLiveQuality.P360.selectWindowKbps(maxKbps))
        }
    }
}
