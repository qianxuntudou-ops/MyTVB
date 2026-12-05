package com.mytvb.feature.player.danmaku.model

import android.graphics.Bitmap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 共享缓存条目：相同内容（text+color+textSize+stroke+typeface）的弹幕共享同一份缓存。
 *
 * 两种形态：
 * - 单层：[bitmap] 为整张 ARGB_8888（默认构造，历史路径）。
 * - 双层（纯文字，API 26+）：[bitmap] 为描边层（ALPHA_8），[fillBitmap] 为填充层（ALPHA_8），
 *   两张同尺寸/同坐标；绘制时 paint.color 分别取 [strokeColor]/[fillColor]。
 *
 * 引用计数管理生命周期：
 * - 构建后入共享表时 acquire（表持有一份）
 * - item 命中复用时 acquire（每个 item 持有一份）
 * - item 退场/失效时 release；共享表淘汰时 release
 * - refCount 归零时所有层可安全回收（双层两张同生共死，回收/入池必须成对处理）
 *
 * 只在 CacheManager 的 HandlerThread（构建/查询/淘汰）和 release 队列排空时访问，
 * 但 refCount 用 AtomicInteger 保证跨线程可见性（item 在 action 线程读写引用）。
 */
internal class SharedCacheEntry(
    /**
     * 主位图：单层 = 整张 ARGB_8888；双层 = 描边层（ALPHA_8）。
     * 生命周期判定（isRecycled/tryAcquire）覆盖本位图与 [fillBitmap] 两层。
     */
    val bitmap: Bitmap,
    /** 双层填充层（仅双层纯文字条目非空，与主位图同尺寸）。单层条目为 null。 */
    val fillBitmap: Bitmap? = null,
    /** 双层绘制描边色（paint.color，不透明烘焙口径）。单层条目为 0。 */
    val strokeColor: Int = 0,
    /** 双层绘制填充色（paint.color，不透明烘焙口径）。单层条目为 0。 */
    val fillColor: Int = 0,
) {
    private val refCount = AtomicInteger(0)

    companion object {
        /** 全局 acquire/release 对账（诊断引用泄漏用）：acquire 总数 - release 总数 = 活引用数。 */
        @JvmField val acquiredTotal = java.util.concurrent.atomic.AtomicLong(0)
        @JvmField val releasedTotal = java.util.concurrent.atomic.AtomicLong(0)
    }

    /** 引用计数 +1（item 命中或共享表持有时调用）。 */
    fun acquire() {
        acquiredTotal.incrementAndGet()
        refCount.incrementAndGet()
    }

    fun tryAcquire(): Boolean {
        while (true) {
            val current = refCount.get()
            if (current <= 0 || isRecycled) return false
            if (refCount.compareAndSet(current, current + 1)) {
                acquiredTotal.incrementAndGet()
                return true
            }
        }
    }

    /**
     * 引用计数 -1，返回 true 表示归零，调用方应回收所有层。
     * 返回 false 表示仍有引用持有，位图必须保持存活。
     */
    fun release(): Boolean {
        releasedTotal.incrementAndGet()
        return refCount.decrementAndGet() <= 0
    }

    /** 任一层被回收即视为条目已失效（双层同生共死，正常路径两层同时回收）。 */
    val isRecycled: Boolean
        get() = bitmap.isRecycled || (fillBitmap?.isRecycled ?: false)

    /** 条目持有的全部位图层（单层 1 张、双层 2 张），归零回收/记账遍历用。 */
    val layers: List<Bitmap>
        get() = if (fillBitmap == null) listOf(bitmap) else listOf(bitmap, fillBitmap)
}
