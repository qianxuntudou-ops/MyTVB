package com.mytvb.core.ui.base

import org.junit.Assert.assertEquals
import org.junit.Test

class UiPortraitScaleTest {

    @Test
    fun landscapeDesignScaleRemainsUnchanged() {
        assertEquals(0.667f, UiScale.designScale(1280, 720), 0.001f)
        assertEquals(1.0f, UiScale.designScale(1920, 1080), 0.001f)
        assertEquals(1.333f, UiScale.designScale(2560, 1440), 0.001f)
        assertEquals(2.0f, UiScale.designScale(3840, 2160), 0.001f)
        assertEquals(1600f / 1008f, UiScale.designScale(5120, 1600), 0.001f)
    }

    @Test
    fun portraitDesignScaleMatchesPhoneBaseline() {
        assertEquals(1.0f, UiScale.designScale(720, 1280), 0.001f)
        assertEquals(1.5f, UiScale.designScale(1080, 2400), 0.001f)
        assertEquals(1.5f, UiScale.designScale(1080, 1920), 0.001f)
        assertEquals(2.0f, UiScale.designScale(1440, 3200), 0.001f)
        assertEquals(2.0f, UiScale.designScale(1600, 2560), 0.001f)
    }

    @Test
    fun orientationDefaultsToLandscape() {
        assertEquals(UiOrientation.VALUE_LANDSCAPE, UiOrientation.normalize(null))
        assertEquals(UiOrientation.VALUE_LANDSCAPE, UiOrientation.normalize(""))
        assertEquals(UiOrientation.VALUE_LANDSCAPE, UiOrientation.normalize("未知"))
        assertEquals(UiOrientation.VALUE_LANDSCAPE, UiOrientation.normalize("横屏"))
        assertEquals(UiOrientation.VALUE_PORTRAIT, UiOrientation.normalize("竖屏"))
    }
}
