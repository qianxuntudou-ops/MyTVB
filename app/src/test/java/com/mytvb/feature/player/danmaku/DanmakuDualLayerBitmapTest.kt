package com.mytvb.feature.player.danmaku

import android.graphics.Bitmap
import com.mytvb.feature.player.danmaku.common.estimatedAlpha8Bytes
import com.mytvb.feature.player.danmaku.common.estimatedArgb8888Bytes
import com.mytvb.feature.player.danmaku.common.estimatedDualAlpha8Bytes
import com.mytvb.feature.player.danmaku.model.SharedCacheEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

/**
 * 纯文字双层位图（描边/填充各一张 ALPHA_8）的记账、条目生命周期与池过滤行为。
 * Bitmap 用 Mockito mock（纯 JVM 单测无真实像素），只依赖元数据接口
 * （config/allocationByteCount/isRecycled/recycle/width/height）。
 */
class DanmakuDualLayerBitmapTest {

    private fun mockLayer(config: Bitmap.Config, bytes: Int, w: Int = 200, h: Int = 40): Bitmap {
        val bmp = Mockito.mock(Bitmap::class.java)
        `when`(bmp.config).thenReturn(config)
        `when`(bmp.allocationByteCount).thenReturn(bytes)
        `when`(bmp.width).thenReturn(w)
        `when`(bmp.height).thenReturn(h)
        return bmp
    }

    // ---- 字节估算 ----

    @Test
    fun dualLayerBytesEstimateEqualsWidthTimesHeightTimesTwo() {
        assertEquals(200L * 40L * 2L, estimatedDualAlpha8Bytes(200, 40))
        assertEquals(1234L * 56L * 2L, estimatedDualAlpha8Bytes(1234, 56))
        // 单层 ALPHA_8 = 1B/px；ARGB_8888 = 4B/px（对照）。
        assertEquals(200L * 40L, estimatedAlpha8Bytes(200, 40))
        assertEquals(200L * 40L * 4L, estimatedArgb8888Bytes(200, 40))
    }

    @Test
    fun estimateClampsNonPositiveSizesToOnePixel() {
        assertEquals(2L, estimatedDualAlpha8Bytes(0, 0))
        assertEquals(2L, estimatedDualAlpha8Bytes(-10, -10))
    }

    // ---- SharedCacheEntry 双层生命周期 ----

    @Test
    fun dualLayerEntryReleaseReachesZeroOnlyAfterAllRefsGone() {
        val stroke = mockLayer(Bitmap.Config.ALPHA_8, 200 * 40)
        val fill = mockLayer(Bitmap.Config.ALPHA_8, 200 * 40)
        val entry = SharedCacheEntry(
            bitmap = stroke,
            fillBitmap = fill,
            strokeColor = 0xFF000000.toInt(),
            fillColor = 0xFFFFFFFF.toInt(),
        )
        entry.acquire() // 表持有
        entry.acquire() // item 持有
        assertFalse(entry.release()) // item release，仍被表持有
        assertTrue(entry.release()) // 表 release → 归零
        assertEquals(2, entry.layers.size)
        assertFalse(entry.isRecycled)
    }

    @Test
    fun recycledAnyLayerMarksEntryRecycled() {
        val stroke = mockLayer(Bitmap.Config.ALPHA_8, 100)
        val fill = mockLayer(Bitmap.Config.ALPHA_8, 100)
        val entry = SharedCacheEntry(stroke, fill, 1, 2)
        `when`(fill.isRecycled).thenReturn(true)
        assertTrue(entry.isRecycled)
    }

    // ---- 归零后的回收：两层都处理，不能漏 ----

    @Test
    fun dualLayerEntryPutsBothLayersIntoPoolWhenAccepted() {
        val pool = BitmapPool(maxBytes = 1L shl 20, maxCount = 8, onEvict = {})
        val stroke = mockLayer(Bitmap.Config.ALPHA_8, 8_000)
        val fill = mockLayer(Bitmap.Config.ALPHA_8, 8_000)
        val entry = SharedCacheEntry(stroke, fill, 1, 2)

        val pooled = recycleEntryBitmapLayers(entry, pool) { it.recycle() }

        assertEquals(2, pooled)
        assertEquals(2, pool.snapshot().count)
        verify(stroke, never()).recycle()
        verify(fill, never()).recycle()
    }

    @Test
    fun dualLayerEntryRecyclesBothLayersWhenPoolRejects() {
        // 池字节上限极小：两张都被拒收，必须两张都走 recycle（漏一张=预算记账泄漏）。
        val pool = BitmapPool(maxBytes = 16L, maxCount = 8, onEvict = {})
        val stroke = mockLayer(Bitmap.Config.ALPHA_8, 8_000)
        val fill = mockLayer(Bitmap.Config.ALPHA_8, 8_000)
        val entry = SharedCacheEntry(stroke, fill, 1, 2)

        val pooled = recycleEntryBitmapLayers(entry, pool) { it.recycle() }

        assertEquals(0, pooled)
        assertEquals(0, pool.snapshot().count)
        verify(stroke).recycle()
        verify(fill).recycle()
    }

    @Test
    fun singleLayerEntryStillRecyclesWhenPoolRejects() {
        val pool = BitmapPool(maxBytes = 16L, maxCount = 8, onEvict = {})
        val bmp = mockLayer(Bitmap.Config.ARGB_8888, 16_000)
        val entry = SharedCacheEntry(bmp)

        val pooled = recycleEntryBitmapLayers(entry, pool) { it.recycle() }

        assertEquals(0, pooled)
        verify(bmp).recycle()
    }

    // ---- 池按 config 过滤：ALPHA_8 与 ARGB_8888 互不复用 ----

    @Test
    fun poolFiltersByRequestedConfig() {
        val pool = BitmapPool(maxBytes = 1L shl 20, maxCount = 8, onEvict = {})
        val alpha1 = mockLayer(Bitmap.Config.ALPHA_8, 8_000)
        val alpha2 = mockLayer(Bitmap.Config.ALPHA_8, 8_000)
        val argb = mockLayer(Bitmap.Config.ARGB_8888, 32_000)
        assertTrue(pool.tryPut(alpha1))
        assertTrue(pool.tryPut(alpha2))
        assertTrue(pool.tryPut(argb))
        assertEquals(3, pool.snapshot().count)

        val gotAlpha = pool.acquire(minWidth = 200, minHeight = 40, config = Bitmap.Config.ALPHA_8)
        assertEquals(alpha1, gotAlpha)
        val gotArgb = pool.acquire(minWidth = 200, minHeight = 40, config = Bitmap.Config.ARGB_8888)
        assertEquals(argb, gotArgb)
        // 只剩 alpha2；再要 ARGB 应落空。
        val none = pool.acquire(minWidth = 200, minHeight = 40, config = Bitmap.Config.ARGB_8888)
        assertEquals(null, none)
        val anotherAlpha = pool.acquire(minWidth = 200, minHeight = 40, config = Bitmap.Config.ALPHA_8)
        assertEquals(alpha2, anotherAlpha)
    }

    @Test
    fun poolRejectsUnknownConfigs() {
        val pool = BitmapPool(maxBytes = 1L shl 20, maxCount = 8, onEvict = { it.recycle() })
        val rgb565 = mockLayer(Bitmap.Config.RGB_565, 16_000)
        assertFalse(pool.tryPut(rgb565))
        assertEquals(0, pool.snapshot().count)
    }
}
