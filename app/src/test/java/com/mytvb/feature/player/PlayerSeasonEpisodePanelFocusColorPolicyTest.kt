package com.mytvb.feature.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * issue#203②：合集面板卡片/分P格焦点态文字色判定。
 *
 * 锁定六主题的两条色值判定结论（色值与 res/values/colors.xml、styles.xml 保持同步）：
 * 1. 卡片行焦点底 ?attr/colorControlHighlight「亮实色」判定：
 *    经典/白/粉 = #FB7299 实粉 → true（聚焦标题切白字，否则 accent==聚焦底粉字不可见）；
 *    黑/蓝/紫/红基座 = #88BB86FC 半透明紫 → false（维持 accent/主题文字色）。
 * 2. 分P格焦点底 ?attr/focusFillColor 合成面板底 ?attr/thirdBackgroundColor 后的明暗判定：
 *    经典（#5CFB7299 粉雾压暗壁纸）与黑/蓝/紫/红雾底 → 偏暗 → 聚焦切白字；
 *    白/粉（浅底黑雾）→ 偏亮 → 维持 accent/主题文字色（白字反而不见）。
 */
class PlayerSeasonEpisodePanelFocusColorPolicyTest {

    private fun argb(alpha: Int, rgb: Long): Int =
        (alpha shl 24).toInt() or rgb.toInt()

    // ===== 卡片行：colorControlHighlight 亮实色判定 =====

    @Test
    fun cardHighlight_solidPinkThemes_classicWhitePink_areSolidLight() {
        val biliPink = 0xFFFB7299.toInt()
        // 经典 highlightClassic、白/粉 colorControlHighlight=biliPink（实色粉）
        assertTrue(isSolidLightColor(biliPink))
    }

    @Test
    fun cardHighlight_baseThemes_translucentPurple_isNotSolidLight() {
        // 基座（黑/蓝/紫/红）colorControlHighlight = colorAccent2 #88BB86FC 半透明紫
        val translucentPurple = argb(0x88, 0xBB86FC)
        assertFalse(isSolidLightColor(translucentPurple))
    }

    @Test
    fun solidLight_judgmentRequiresFullAlphaAndLightLuminance() {
        // 同色半透明 → 非亮实色
        assertFalse(isSolidLightColor(argb(0x5C, 0xFB7299)))
        // 实色但偏暗 → 非亮实色
        assertFalse(isSolidLightColor(0xFF222222.toInt()))
    }

    // ===== 分P格：focusFillColor 合成面板底后的明暗判定 =====

    @Test
    fun chipFill_classicPinkMistOverDarkPanel_isDark() {
        // 经典：focusFillClassic #5CFB7299 压 thirdBackgroundColorClassic #2E1A24（暗壁纸壳）
        val classic = isCompositeFillLightOnSurface(
            surface = 0xFF2E1A24.toInt(),
            fill = argb(0x5C, 0xFB7299)
        )
        assertFalse(classic)
    }

    @Test
    fun chipFill_baseThemesMistOverDarkPanel_isDark() {
        // 黑（基座 focusFillDark #1AFFFFFF 压 thirdBackgroundColor #454545）
        assertFalse(
            isCompositeFillLightOnSurface(surface = 0xFF454545.toInt(), fill = argb(0x1A, 0xFFFFFF))
        )
        // 蓝：focusFillBlue #667F97D2 压 thirdBackgroundColorBlue #00288E
        assertFalse(
            isCompositeFillLightOnSurface(surface = 0xFF00288E.toInt(), fill = argb(0x66, 0x7F97D2))
        )
        // 紫：focusFillPurple #66A78BB8 压 thirdBackgroundColorPurple #3C2D45
        assertFalse(
            isCompositeFillLightOnSurface(surface = 0xFF3C2D45.toInt(), fill = argb(0x66, 0xA78BB8))
        )
        // 红：focusFillRed #66C4526E 压 thirdBackgroundColorRed #640019
        assertFalse(
            isCompositeFillLightOnSurface(surface = 0xFF640019.toInt(), fill = argb(0x66, 0xC4526E))
        )
    }

    @Test
    fun chipFill_lightThemesMistOverLightPanel_isLight() {
        // 白：focusFillLight #0F000000 压浅色面板底
        assertTrue(
            isCompositeFillLightOnSurface(surface = 0xFFF6F7F8.toInt(), fill = argb(0x0F, 0x000000))
        )
        // 粉：focusFillPink #2E000000 压 thirdBackgroundColorPink #C4A6B4
        assertTrue(
            isCompositeFillLightOnSurface(surface = 0xFFC4A6B4.toInt(), fill = argb(0x2E, 0x000000))
        )
    }

    @Test
    fun opaqueFill_judgedByOwnLuminance() {
        // 全不透明雾底退化为自身亮度判定
        assertTrue(isCompositeFillLightOnSurface(surface = 0xFF000000.toInt(), fill = 0xFFFB7299.toInt()))
        assertFalse(isCompositeFillLightOnSurface(surface = 0xFFFFFFFF.toInt(), fill = 0xFF333333.toInt()))
    }
}
