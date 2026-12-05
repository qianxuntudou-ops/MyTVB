package com.mytvb.core.ui.image

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 低内存设备默认图片质量档的纯函数测试：
 * 总内存 ≤ 2GB（恰好等于也算低端）默认低尺寸(0)，否则中尺寸(1)；0/负值（读取失败）回中尺寸。
 */
class ImageQualityDefaultTest {

    private val gb: Long = 1024L * 1024L * 1024L

    @Test
    fun exactlyTwoGiB_defaultsLow() {
        assertEquals(0, defaultImageQualityLevelForTotalMem(2L * gb))
    }

    @Test
    fun justUnderTwoGiB_defaultsLow() {
        assertEquals(0, defaultImageQualityLevelForTotalMem(2L * gb - 1))
    }

    @Test
    fun justOverTwoGiB_defaultsMedium() {
        assertEquals(1, defaultImageQualityLevelForTotalMem(2L * gb + 1))
    }

    @Test
    fun fourGiB_defaultsMedium() {
        assertEquals(1, defaultImageQualityLevelForTotalMem(4L * gb))
    }

    @Test
    fun zero_fallsBackMedium() {
        assertEquals(1, defaultImageQualityLevelForTotalMem(0L))
    }

    @Test
    fun negative_fallsBackMedium() {
        assertEquals(1, defaultImageQualityLevelForTotalMem(-1L))
    }
}
