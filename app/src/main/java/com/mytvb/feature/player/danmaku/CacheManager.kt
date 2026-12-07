package com.mytvb.feature.player.danmaku

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
import android.os.Process
import androidx.appcompat.content.res.AppCompatResources
import com.mytvb.R
import com.mytvb.core.common.log.AppLog
import com.mytvb.feature.player.danmaku.model.DanmakuInlineSegment
import com.mytvb.feature.player.danmaku.model.DanmakuItem
import com.mytvb.feature.player.danmaku.model.SharedCacheEntry
import com.mytvb.feature.player.danmaku.common.BiliDanmakuStyle
import com.mytvb.feature.player.danmaku.common.BitmapMemoryBudget
import com.mytvb.feature.player.danmaku.common.DanmakuInlineParser
import com.mytvb.feature.player.danmaku.common.VipDanmakuTextureCache
import com.mytvb.feature.player.danmaku.common.estimatedAlpha8Bytes
import com.mytvb.feature.player.danmaku.common.estimatedArgb8888Bytes
import com.mytvb.feature.player.danmaku.common.reclaimUntilBitmapBudgetFits
import com.mytvb.feature.player.danmaku.common.resolveDanmakuBitmapBudgetBytes
import com.mytvb.feature.player.danmaku.emote.DanmakuEmoteRepository
import com.mytvb.core.ui.emote.EmoteBitmapLoader
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

internal data class CacheStyle(
    val textSizePx: Float,
    val fontWeight: DanmakuFontWeight,
    val strokeWidthPx: Float,
    val outlinePadPx: Float,
    val generation: Int,
    /** 高赞弹幕头部点赞图标开关（影响烘焙内容，参与样式指纹与解析缓存失效）。 */
    val showHighLikeIcon: Boolean,
)

internal data class CacheBuildResult(
    val item: DanmakuItem,
    val entry: SharedCacheEntry?,
    val generation: Int,
)

internal class CacheManager(
    private val appContext: Context,
    private val onCacheResult: (CacheBuildResult) -> Unit,
) {
    companion object {
        private const val TAG = "DanmakuCache"

        /**
         * 纯文字双层（描边/填充各一张 ALPHA_8）总开关：置 false 切回单张 ARGB_8888，
         * 供 debug 构建在设备上做像素对比（改常量重编 debug 包即生效）。
         * release 构建保持 true：R8 内联常量后单张纯文字分支成为死代码被删除，线上只有双层。
         * 双层另要求 API 26+（见 [dualLayerTextEnabled]），低版本保持单张 ARGB_8888 现状。
         */
        private const val DUAL_LAYER_TEXT_BITMAPS = true

        /** 高赞图标着色（对齐 blbl / 官方的高赞弹幕点赞图标金色）。 */
        private val HIGH_LIKE_ICON_COLOR = Color.parseColor("#F6C343")

        private const val MSG_BUILD_CACHE = 2001
        private const val MSG_CLEAR = 2002
        private const val MSG_RELEASE = 2099
        private const val MSG_FLUSH_RELEASED = 2003
        private const val MSG_RECYCLE_ZERO = 2004

        private const val CACHE_POOL_MAX_COUNT: Int = 72

        /**
         * 位图池独立字节上限闸：min(弹幕预算的 25%, 8MB)。
         * 此前池的 maxBytes = 整个弹幕预算，逐出路径改走"先入池"后，高密度手机
         * （36MB 预算）池最多可吃满全部预算，挤占共享缓存表。给池一个独立上限，
         * 超限照旧拒收（tryPut 返回 false）并 recycle。
         */
        private const val POOL_MAX_BYTES_CAP: Long = 8L * 1024 * 1024

        // 洪峰段快照每帧重建、每次 lease ~同屏数条引用：acquire 可达 ~8500/s（50fps×170），
        // 本 drain 是唯一的释放出口——24/帧（1200/s）会让释放持续欠账数十万条，
        // 旧位图 refcount 永远 >0 → 预算无法回收 → 建图失败 → 弹幕变稀。
        // 单条出队成本极低（重活由 cache 线程在 MSG_FLUSH_RELEASED 执行），放大到 256/帧。
        private const val MAX_RELEASE_PER_DRAIN = 256

        /**
         * 共享缓存表条数上限 96：离线 LRU 模拟（BV1pAxf6iE3C 9600 条弹幕、按实际缓存键）
         * 显示相对 256 上限重画仅多 1.3%（64 多 2.1%、128 多 0.9%），每秒重画峰值与上限
         * 无关；同屏弹幕实测 12~34 条，256 条远超工作集，压缩后显著降低缓存驻留内存。
         */
        private const val MAX_SHARED_CACHE = 96

        // FNV-1a 64-bit（与 akdanmaku sharedCacheKey 同算法）
        private const val FNV_OFFSET = -3750763034362895579L
        private const val FNV_PRIME = 1099511628211L
    }

    private val thread: HandlerThread =
        HandlerThread("Danmaku-Cache").apply {
            start()
            // 不再用 THREAD_PRIORITY_BACKGROUND：TV 盒子的 big.LITTLE 调度会把后台线程压到小核，
            // 视频解码繁忙时建图饥饿 → 弹幕缓存等待超时丢弃（"半路消失"路径之一）。
            // 建图是短促突发（每条 ~1ms 级），默认优先级不会干扰解码，却显著降低入场延迟。
            runCatching { Process.setThreadPriority(threadId, Process.THREAD_PRIORITY_DEFAULT) }
        }

    private val handler: Handler = CacheHandler(thread.looper)

    private val bitmapBudget = BitmapMemoryBudget(
        resolveDanmakuBitmapBudgetBytes(
            screenWidth = appContext.resources.displayMetrics.widthPixels,
            screenHeight = appContext.resources.displayMetrics.heightPixels,
        )
    )

    /**
     * 纯文字双层生效条件：总开关 + API 26+（ALPHA_8 在 API 26 起才走标准纹理路径，
     * 更低版本保持单张 ARGB_8888 现状，行为与历史版本完全一致）。
     */
    private val dualLayerTextEnabled =
        DUAL_LAYER_TEXT_BITMAPS && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O

    init {
        // debug 自检（DualLayerSelfCheck / StrokeStyleSelfCheck）导出目录；release/开关关时内部直接返回。
        val selfCheckDir = runCatching { appContext.externalCacheDir }.getOrNull()
        DualLayerSelfCheck.initExportDir(selfCheckDir)
        StrokeStyleSelfCheck.initExportDir(selfCheckDir)
    }

    private val pool = BitmapPool(
        maxBytes = minOf(bitmapBudget.maxBytes / 4, POOL_MAX_BYTES_CAP),
        maxCount = CACHE_POOL_MAX_COUNT,
        onEvict = ::recycleBitmap,
    )

    /**
     * 共享缓存表：相同内容（text+color+textSize+stroke+typeface）的弹幕共享同一个 SharedCacheEntry。
     * accessOrder=true 实现 LRU，超 MAX_SHARED_CACHE 时淘汰最久未访问条目。
     * 只在 CacheHandler 线程访问（buildCache/查询/淘汰），无需加锁。
     * 淘汰时 release 表持有的那份引用；bitmap 是否回收由引用计数决定（item 可能还在用）。
     * 归零后走 recycleEntryBitmap：先归还位图池（换视频/长视频逐出后新弹幕可复用），
     * 池满才 recycle。
     */
    private val sharedCacheStore = object : java.util.LinkedHashMap<Long, SharedCacheEntry>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, SharedCacheEntry>?): Boolean {
            if (size <= MAX_SHARED_CACHE) return false
            eldest?.value?.let { entry ->
                sharedTableSize.decrementAndGet()
                // 释放共享表持有的那份引用。若此时已无 item 引用，bitmap 立刻可归还池/回收；
                // 若仍有 item 在用，bitmap 等最后一个 item release 时才回收。
                if (entry.release()) {
                    recycleEntryBitmap(entry)
                }
            }
            return true
        }
    }
    private var sharedCacheGeneration = -1

    // 共享表条目数近似值（仅诊断用：cache 线程写、主线程读）。
    private val sharedTableSize = java.util.concurrent.atomic.AtomicInteger(0)
    private var lastBudgetLogMs = 0L
    private var buildCounter = 0
    private val sharedHit = AtomicLong(0L)

    private val queueDepth = AtomicInteger(0)

    /**
     * 延迟释放队列：SPSC 有界环形数组。
     * - 生产者：action 线程（enqueueRelease，快照发布/退场路径，密集场景每帧可达上百条）；
     * - 消费者：主线程（drainReleasedBitmaps，每帧 draw 开头）；
     * - release 时序（view detach）保证生产停止（action 队列已清+线程退出）且主线程消费停止
     *   （released 早退），cache 线程的 drainAll 独占消费。
     * 替代 ConcurrentLinkedQueue<PendingRelease>：此前每条释放都要分配 PendingRelease 对象
     * + CLQ 节点（密集场景 ~1.2 万个小对象/秒的 GC churn），环形数组零稳态分配。
     * 极端溢出（容量耗尽，约 10 帧发布量）回退到无锁 CLQ，drain 时优先处理。
     */
    private val releaseRing = PendingReleaseRing(capacity = 1024)
    private val releaseOverflowQueue: ConcurrentLinkedQueue<PendingRelease> = ConcurrentLinkedQueue()

    private val bitmapCreated = AtomicLong(0L)
    private val bitmapReused = AtomicLong(0L)
    private val bitmapPutToPool = AtomicLong(0L)
    private val bitmapRecycled = AtomicLong(0L)

    // Cache draw tools (cache thread only).
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        // 对齐 akdanmaku SimpleRenderer + DanmakuEngine.drawFill：不开 subpixel，
        // 避免 TV/OLED 上纯色文字边缘 RGB 子像素分离导致整体发灰。
    }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        // 描边不再用 Paint.Style.STROKE：Skia 字形缓存会给描边字额外存一份描边轮廓 path，
        // 这份 path 不计入缓存上限、也不会被淘汰，是长时间播放 native 堆增长的主因。
        // 改为默认 FILL + 多个整数偏移各画一遍的并集（见 DanmakuStrokeOffsets.drawText）；
        // strokeWidth 照常赋值，仅作为偏移半径的来源。
    }
    private val fontMetrics = Paint.FontMetrics()

    // ---- 内联段（表情/高赞图标）绘制工具（cache 线程专用）----
    private val emotePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isFilterBitmap = true }
    private val emotePlaceholderFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = (0x22 shl 24) or 0x000000
    }
    private val emotePlaceholderStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = (0x66 shl 24) or 0xFFFFFF
        strokeWidth = max(1f, appContext.resources.displayMetrics.density)
    }
    private val emoteRect = RectF()
    private val inlineLikeIcon by lazy(LazyThreadSafetyMode.NONE) {
        AppCompatResources.getDrawable(appContext, R.drawable.ic_like)?.mutate()?.apply {
            setTint(HIGH_LIKE_ICON_COLOR)
        }
    }

    fun queueDepth(): Int = queueDepth.get().coerceAtLeast(0)

    fun poolSnapshot(): PoolSnapshot = pool.snapshot()

    fun statsSnapshot(): StatsSnapshot {
        val budget = bitmapBudget.snapshot()
        val poolSnap = pool.snapshot()
        val snapshot = StatsSnapshot(
            bitmapCreated = bitmapCreated.get(),
            bitmapReused = bitmapReused.get(),
            bitmapPutToPool = bitmapPutToPool.get(),
            bitmapRecycled = bitmapRecycled.get(),
            sharedHit = sharedHit.get(),
            bitmapBytes = budget.usedBytes,
            bitmapMaxBytes = budget.maxBytes,
            bitmapCount = budget.bitmapCount,
            sharedTableSize = sharedTableSize.get(),
        )
        // 预算水位诊断（30s 限频）：定位"预算耗尽 → 建图失败 → 弹幕变稀"时
        // 36MB 到底被谁占着——表内条目 / 池 / 在外引用（item+快照 lease）。
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (budget.usedBytes * 10L >= budget.maxBytes * 9L && nowMs - lastBudgetLogMs >= 30_000L) {
            lastBudgetLogMs = nowMs
            AppLog.w(
                TAG,
                "budget HIGH used=${budget.usedBytes / 1024}KB/${budget.maxBytes / 1024}KB " +
                    "count=${budget.bitmapCount} table=${snapshot.sharedTableSize} " +
                    "poolBytes=${poolSnap.bytes / 1024}KB poolCount=${poolSnap.count} " +
                    "queue=${queueDepth.get()} created=${bitmapCreated.get()} recycled=${bitmapRecycled.get()} " +
                    "putToPool=${bitmapPutToPool.get()} " +
                    "refs=${SharedCacheEntry.acquiredTotal.get() - SharedCacheEntry.releasedTotal.get()} " +
                    "(+${SharedCacheEntry.acquiredTotal.get()}/-${SharedCacheEntry.releasedTotal.get()})"
            )
        }
        return snapshot
    }

    fun requestBuildCache(
        item: DanmakuItem,
        textWidthPx: Float,
        style: CacheStyle,
    ) {
        val payload = CacheRequest(item = item, textWidthPx = textWidthPx, style = style)
        queueDepth.incrementAndGet()
        handler.obtainMessage(MSG_BUILD_CACHE, payload).sendToTarget()
    }

    fun enqueueRelease(entry: SharedCacheEntry?, releaseAtFrameId: Int) {
        if (entry == null) return
        if (entry.isRecycled) return
        if (!releaseRing.add(entry, releaseAtFrameId)) {
            releaseOverflowQueue.add(PendingRelease(entry = entry, releaseAtFrameId = releaseAtFrameId))
        }
    }

    /**
     * 快照租约直达释放（action 线程调用，publishSnapshot 时归还可写缓冲的租约）：
     * 只递减引用计数，不投递帧号延迟队列。归零时该 entry 必然不在 latest 快照的租约
     * 持有中（latest 的租约会维持计数 >0），主线程只读 latest，不存在"画到已回收
     * bitmap"的窗口；此时计数已归零，不能走 processReleasedEntry（会二次递减），
     * 由 [MSG_RECYCLE_ZERO] 在 cache 线程直接入池/回收。
     *
     * 此前快照租约也走 enqueueRelease 环形队列：洪峰时快照每帧重建，每次全部同屏
     * 条目 入队→主线程 drain（每条一次 synchronized）→cache 线程 flush，三线程
     * 每秒数千次接力空转（计数归零前的 release 无回收副作用），是与 blbl 流畅度
     * 差距的主要每帧成本之一。
     */
    fun releaseSnapshotLease(entry: SharedCacheEntry?) {
        if (entry == null || entry.isRecycled) return
        if (entry.release()) {
            runCatching { handler.obtainMessage(MSG_RECYCLE_ZERO, entry).sendToTarget() }
        }
    }

    /**
     * 延迟回收队列：主线程（drainReleasedBitmaps）只做出队并转投本队列，
     * 真正的 pool 归还/bitmap.recycle()（触发 NativeAllocationRegistry 与驱动侧纹理释放，
     * 突发时可达每帧 24 条）由 cache 线程在 MSG_FLUSH_RELEASED 中执行，避免顶到 vsync。
     * recycleFlushPosted 去重：同时最多挂起一个 flush 消息。
     */
    private val recycleLock = Any()
    private val recycleQueue = ArrayDeque<SharedCacheEntry>()
    private val recycleFlushPosted = java.util.concurrent.atomic.AtomicBoolean(false)

    fun drainReleasedBitmaps(currentFrameId: Int) {
        var drained = 0
        // 溢出队列持有更早的条目：非空时优先处理，其头部若未到期则环形队列同样等待。
        while (drained < MAX_RELEASE_PER_DRAIN) {
            val entry: SharedCacheEntry =
                if (!releaseOverflowQueue.isEmpty()) {
                    val head = releaseOverflowQueue.peek() ?: break
                    if (head.releaseAtFrameId > currentFrameId) return
                    releaseOverflowQueue.poll()?.entry ?: break
                } else {
                    if (releaseRing.isEmpty()) break
                    if (releaseRing.peekReleaseAtFrameId() > currentFrameId) return
                    releaseRing.pollEntry() ?: break
                }
            drained++
            synchronized(recycleLock) { recycleQueue.addLast(entry) }
        }
        if (drained > 0) flushRecycleQueueAsync()
    }

    private fun flushRecycleQueueAsync() {
        if (!recycleFlushPosted.compareAndSet(false, true)) return
        val sent = runCatching { handler.sendEmptyMessage(MSG_FLUSH_RELEASED) }.isSuccess
        if (!sent) {
            // cache 线程已退出（release 后的迟到 drain）：主线程兜底同步回收。
            recycleFlushPosted.set(false)
            flushRecycleQueueSync()
        }
    }

    private fun flushRecycleQueueSync() {
        while (true) {
            val entry = synchronized(recycleLock) { recycleQueue.removeFirstOrNull() } ?: break
            processReleasedEntry(entry)
        }
    }

    private fun processReleasedEntry(entry: SharedCacheEntry) {
        if (entry.isRecycled) return
        // release() 归零说明没有其他持有者（item 已退场 + 共享表已淘汰），可安全回收。
        if (!entry.release()) return
        recycleEntryBitmap(entry)
    }

    /**
     * 已归零条目的实际回收（先入池，池拒收才 recycle）；isRecycled 防重入。
     * 表逐出路径（LRU 回调/硬上限驱逐/脏条目剔除/表清空/pending 排空）统一出口，
     * 调用方必须在 entry.release() 返回 true（引用归零）后才可进入本方法。
     * 注意预算腾挪（ensureBitmapCapacity 的 evictShared）不走这里：池内位图仍计入
     * 预算，入池腾不出额度，必须直接 recycleBitmap。
     */
    private fun recycleEntryBitmap(entry: SharedCacheEntry) {
        if (entry.isRecycled) return
        val pooledLayers = recycleEntryBitmapLayers(entry, pool, ::recycleBitmap)
        repeat(pooledLayers) { bitmapPutToPool.incrementAndGet() }
    }

    /**
     * 清空位图缓存（共享表 + 位图池），换视频（bvid/cid 变化）时调用。
     * [reason] 仅用于诊断日志。同视频分段加载（appendData，bvid/cid 不变）不得调用。
     *
     * 不能 removeCallbacksAndMessages(null)：会把已归零条目的回收消息（MSG_RECYCLE_ZERO /
     * MSG_FLUSH_RELEASED）一并丢弃，其 bitmap 预算记账（bitmapBudget）从此无人 release，
     * 多次换视频后预算虚高挤压建图（弹幕变稀）。这里只移除在建建图请求（作废旧视频的
     * 在途缓存请求，queueDepth 由 MSG_CLEAR 归零兜底）；归零回收消息保留，随后在本消息
     * 之前依次消化。清理动作全部在 cache 线程（MSG_CLEAR）执行。
     */
    fun clear(reason: String) {
        handler.removeMessages(MSG_BUILD_CACHE)
        handler.obtainMessage(MSG_CLEAR, reason).sendToTarget()
    }

    fun release() {
        handler.removeCallbacksAndMessages(null)
        handler.sendEmptyMessage(MSG_RELEASE)
    }

    private inner class CacheHandler(looper: Looper) : Handler(looper) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                MSG_BUILD_CACHE -> {
                    val req = msg.obj as? CacheRequest ?: return
                    queueDepth.decrementAndGet()
                    buildCache(req)
                }
                MSG_FLUSH_RELEASED -> {
                    recycleFlushPosted.set(false)
                    flushRecycleQueueSync()
                    // drain 与本消息竞态新入队：再挂一个 flush 兜底。
                    if (synchronized(recycleLock) { recycleQueue.isNotEmpty() }) {
                        flushRecycleQueueAsync()
                    }
                }

                MSG_RECYCLE_ZERO -> {
                    // releaseSnapshotLease 归零直达：计数已归零，只入池/回收，不再递减。
                    val entry = msg.obj as? SharedCacheEntry ?: return
                    recycleEntryBitmap(entry)
                }
                MSG_CLEAR -> {
                    recycleFlushPosted.set(false)
                    queueDepth.set(0)
                    val reason = msg.obj as? String ?: "clear"
                    // 清空前的存量取样（仅日志开启时才遍历求和）：表条目数/字节 + 池存量。
                    val tableEntriesBefore = sharedCacheStore.size
                    val tableBytesBefore =
                        if (AppLog.isEnabled) {
                            // 双层条目两层都计入（stroke + fill ALPHA_8）。
                            sharedCacheStore.values.sumOf { entry ->
                                entry.layers.sumOf { layer ->
                                    runCatching { layer.allocationByteCount.toLong() }.getOrDefault(0L)
                                }
                            }
                        } else {
                            0L
                        }
                    val poolBefore = if (AppLog.isEnabled) pool.snapshot() else null
                    clearSharedCacheStore()
                    // 与 MSG_RELEASE 不同：换视频时 action 线程仍在生产 releaseRing、主线程
                    // 仍在 drainReleasedBitmaps 消费，本线程不得并发 drainAll（pollEntry 非原子，
                    // 双消费者会把同一条目 release 两次 → 引用计数错乱）。在途延迟释放交给
                    // 主线程 drain → MSG_FLUSH_RELEASED 正常收尾；这里只同步消费已进入
                    // recycleQueue 的部分（与主线程 add/remove 互斥，安全）。
                    flushRecycleQueueSync()
                    pool.clear()
                    if (AppLog.isEnabled && (tableEntriesBefore > 0 || (poolBefore?.count ?: 0) > 0)) {
                        AppLog.i(
                            TAG,
                            "bitmap cache CLEARED reason=$reason " +
                                "table=$tableEntriesBefore/${tableBytesBefore / 1024}KB " +
                                "pool=${poolBefore?.count ?: 0}/${(poolBefore?.bytes ?: 0L) / 1024}KB"
                        )
                    }
                }
                MSG_RELEASE -> {
                    removeCallbacksAndMessages(null)
                    recycleFlushPosted.set(false)
                    queueDepth.set(0)
                    clearSharedCacheStore()
                    releaseAllPendingEntries()
                    flushRecycleQueueSync()
                    pool.clear()
                    // 自检提前收尾：真实条目不足 30 条也导出 zoom 图并回收样本位图。
                    StrokeStyleSelfCheck.onCacheRelease()
                    runCatching { thread.quitSafely() }
                }
            }
        }
    }

    private fun buildCache(req: CacheRequest) {
        val item = req.item
        val style = req.style

        if (style.textSizePx <= 0f || !style.textSizePx.isFinite()) {
            publishResult(req, null)
            return
        }

        // 样式 generation 变化时清空共享表（旧 bitmap 内容已不匹配新样式）。
        if (sharedCacheGeneration != style.generation) {
            clearSharedCacheStore()
            sharedCacheGeneration = style.generation
        }

        // 共享缓存命中：相同内容（text+color+textSize+stroke+typeface）的弹幕复用同一 bitmap。
        val danmaku = item.data
        // 内联段（表情/高赞图标）：VIP 渐变走整行贴图，不掺内联段。
        // 表情位图未就绪的占位版本与完整版本分开存（emotePlaceholder 掺 key），
        // 避免"占位 bitmap 被共享后，表情就绪的弹幕永远命中占位版"。
        val segments =
            if (danmaku.vipGradient) null else resolveInlineSegments(item, style)
        val emotePlaceholder = segments != null && segments.any {
            it is DanmakuInlineSegment.Emote && EmoteBitmapLoader.getCached(it.url) == null
        }
        val key = sharedCacheKey(
            text = danmaku.text,
            color = danmaku.color and 0xFFFFFF,
            textSizePx = style.textSizePx,
            typefaceOrdinal = style.fontWeight.ordinal,
            strokeWidthPx = style.strokeWidthPx,
            outlinePadPx = style.outlinePadPx,
            vipGradient = danmaku.vipGradient,
            vipFillTextureUrl = danmaku.vipGradientStyle.fillTextureUrl,
            vipStrokeTextureUrl = danmaku.vipGradientStyle.strokeTextureUrl,
            vipFillTextureLoaded = danmaku.vipGradient && VipDanmakuTextureCache.getBitmap(danmaku.vipGradientStyle.fillTextureUrl) != null,
            vipStrokeTextureLoaded = danmaku.vipGradient && VipDanmakuTextureCache.getBitmap(danmaku.vipGradientStyle.strokeTextureUrl) != null,
            emotePlaceholder = emotePlaceholder,
        )
        val shared = sharedCacheStore[key]
        if (shared != null && !shared.isRecycled) {
            sharedHit.incrementAndGet()
            publishResult(req, shared)
            return
        }
        // 命中失败（bitmap 已回收）时剔除脏条目。
        if (shared != null) {
            sharedCacheStore.remove(key)
            sharedTableSize.decrementAndGet()
            if (shared.release()) {
                recycleEntryBitmap(shared)
            }
        }

        // ---- 未命中：构建新 bitmap（原有逻辑）----
        val outlinePad = style.outlinePadPx.coerceAtLeast(0f)
        val strokeWidth = style.strokeWidthPx.coerceAtLeast(0f)

        val desiredTypeface = style.fontWeight.typeface
        if (fill.typeface != desiredTypeface) fill.typeface = desiredTypeface
        if (stroke.typeface != desiredTypeface) stroke.typeface = desiredTypeface

        fill.textSize = style.textSizePx
        stroke.textSize = style.textSizePx
        stroke.strokeWidth = strokeWidth

        fill.getFontMetrics(fontMetrics)
        // 度量高度对齐 akdanmaku 与 DanmakuEngine.act()：descent - ascent + leading。
        val textHeightPx = (fontMetrics.descent - fontMetrics.ascent + fontMetrics.leading).coerceAtLeast(1f)
        val boxHeight = ceil(textHeightPx + outlinePad * 2f).toInt().coerceAtLeast(1)
        val boxWidth = ceil(req.textWidthPx.coerceAtLeast(outlinePad * 2f)).toInt().coerceAtLeast(1)

        val rgb = danmaku.color and 0xFFFFFF
        // 描边规则不变：亮字配黑描边，暗字配白描边。
        // 缓存图按原始不透明样式烘焙，播放透明度由 drawBitmap 统一施加，保证缓存路径和直绘路径一致。
        stroke.color = BiliDanmakuStyle.resolveStrokeColor(rgb, opacityAlpha = 255)
        fill.color = (0xFF shl 24) or rgb

        val baseline = outlinePad - fontMetrics.ascent
        val text = danmaku.text
        val drawStrokeEnabled = strokeWidth > 0.01f

        // debug 自检（只跑一次、release 不可达）：固定样本的新旧描边画法对比，
        // 用首条弹幕的样式参数（textSize/strokeWidth/pad/描边色/填充色）烘焙。
        StrokeStyleSelfCheck.maybeBakeFixedSamples(
            textSizePx = style.textSizePx,
            strokeWidthPx = strokeWidth,
            outlinePadPx = outlinePad,
            strokeColor = stroke.color,
            fillColor = fill.color,
        )

        // ---- 双层纯文字分支：描边/填充各一张 ALPHA_8（2B/px，替代 ARGB_8888 的 4B/px）----
        // 仅限非 VIP 渐变且 segments == null（无表情/高赞内联段）。注意 segments == null
        // 有两种来源（VIP 渐变走整行贴图 / 无内联段），必须显式排除 vipGradient；
        // 含表情段、高赞图标、VIP 渐变的行整张保持 ARGB_8888，走下面的单层路径。
        if (dualLayerTextEnabled && !danmaku.vipGradient && segments == null) {
            val entry = buildDualLayerEntry(
                text = text,
                outlinePad = outlinePad,
                baseline = baseline,
                drawStrokeEnabled = drawStrokeEnabled,
                boxWidth = boxWidth,
                boxHeight = boxHeight,
            ) ?: run {
                publishResult(req, null)
                return
            }
            if (sharedCacheStore[key] == null) sharedTableSize.incrementAndGet()
            sharedCacheStore[key] = entry
            enforceSharedCacheBound()
            publishResult(req, entry)
            return
        }

        // ---- 单层路径（VIP/内联段/低版本/开关关闭）----
        val bmp =
            pool.acquire(minWidth = boxWidth, minHeight = boxHeight, config = Bitmap.Config.ARGB_8888)
                ?.also { bitmapReused.incrementAndGet() }
                ?: createBitmapWithinBudget(boxWidth, boxHeight, Bitmap.Config.ARGB_8888, estimatedArgb8888Bytes(boxWidth, boxHeight))
                    ?.also { bitmapCreated.incrementAndGet() }
                ?: run {
                    publishResult(req, null)
                    return
                }

        // Always clear when reusing.
        runCatching { bmp.eraseColor(0x00000000) }

        val canvas = Canvas(bmp)

        if (text.isNotBlank()) {
            val vipDrawn = if (danmaku.vipGradient) {
                // VIP 弹幕：完全复刻 B 站，用 colorful_src 贴图。贴图未加载时返回 false。
                VipGradientRenderer.draw(
                    canvas = canvas,
                    text = text,
                    style = danmaku.vipGradientStyle,
                    startX = outlinePad,
                    baselineY = baseline,
                    textSizePx = style.textSizePx,
                    fillPaint = fill,
                    strokePaint = stroke
                )
            } else {
                false
            }
            if (vipDrawn && AppLog.isEnabled) AppLog.d(TAG, "vip gradient baked len=${text.length}")
            if (!vipDrawn) {
                // 普通弹幕（或 VIP 贴图未加载时的白字兜底）：含表情/高赞图标时分段烘焙。
                drawTextSegments(
                    canvas = canvas,
                    text = text,
                    segments = segments,
                    outlinePad = outlinePad,
                    baseline = baseline,
                    textHeightPx = textHeightPx,
                    drawStrokeEnabled = drawStrokeEnabled,
                )
            }
        }

        // 构建完成后只由共享表持有。Action 线程接收结果时再申请 item 引用。
        val entry = SharedCacheEntry(bmp)
        entry.acquire()
        if (sharedCacheStore[key] == null) sharedTableSize.incrementAndGet()
        sharedCacheStore[key] = entry
        enforceSharedCacheBound()
        publishResult(req, entry)
    }

    private fun publishResult(req: CacheRequest, entry: SharedCacheEntry?) {
        runCatching {
            onCacheResult(CacheBuildResult(req.item, entry, req.style.generation))
        }.onFailure {
            AppLog.w(TAG, "cache result dispatch failed", it)
        }
    }

    /**
     * 纯文字双层烘焙（cache 线程）：描边一张 ALPHA_8、填充一张 ALPHA_8，
     * 两张同尺寸/同坐标/同 outlinePad 与 baseline（与单层路径的先描边后填充两遍
     * drawText 完全同参）。内存口径：ARGB_8888 4B/px → 双层合计 2B/px（约省一半）；
     * 两张各自走预算预留与 allocationByteCount 校正。
     * ALPHA_8 只存 alpha 通道，绘制时 paint.color 分别取描边色/填充色，透明度由
     * paint.color 的 alpha 乘 opacity（"烘焙不透明、绘制统一乘"口径不变；注意不能先
     * setAlpha 再 setColor，setColor 会覆盖 alpha，见 DanmakuEngine.draw issue#185）。
     * 成功返回的条目已持有表引用（acquire），调用方直接入表。
     */
    private fun buildDualLayerEntry(
        text: String,
        outlinePad: Float,
        baseline: Float,
        drawStrokeEnabled: Boolean,
        boxWidth: Int,
        boxHeight: Int,
    ): SharedCacheEntry? {
        val estimateBytes = estimatedAlpha8Bytes(boxWidth, boxHeight)
        val strokeBmp =
            pool.acquire(minWidth = boxWidth, minHeight = boxHeight, config = Bitmap.Config.ALPHA_8)
                ?.also { bitmapReused.incrementAndGet() }
                ?: createBitmapWithinBudget(boxWidth, boxHeight, Bitmap.Config.ALPHA_8, estimateBytes)
                    ?.also { bitmapCreated.incrementAndGet() }
                ?: return null
        runCatching { strokeBmp.eraseColor(0x00000000) }
        val fillBmp =
            pool.acquire(minWidth = boxWidth, minHeight = boxHeight, config = Bitmap.Config.ALPHA_8)
                ?.also { bitmapReused.incrementAndGet() }
                ?: createBitmapWithinBudget(boxWidth, boxHeight, Bitmap.Config.ALPHA_8, estimateBytes)
                    ?.also { bitmapCreated.incrementAndGet() }
                ?: run {
                    // 填充层失败：回滚描边层（预算记账与 recycle 都由 recycleBitmap 处理）。
                    recycleBitmap(strokeBmp)
                    return null
                }
        runCatching { fillBmp.eraseColor(0x00000000) }

        // 与单层纯文字分支同参烘焙（描边关闭时描边层保持全透明，行为与单层一致；
        // 空白文本两层都不画，同单层的透明整图）。
        if (text.isNotBlank()) {
            if (drawStrokeEnabled) {
                DanmakuStrokeOffsets.drawText(Canvas(strokeBmp), text, outlinePad, baseline, stroke)
            }
            Canvas(fillBmp).drawText(text, outlinePad, baseline, fill)
        }
        // stroke.color/fill.color 此刻为不透明烘焙色（buildCache 已设置），随条目保存，
        // 绘制侧直接作为 paint.color 使用。
        // debug 自检（release 不可达）：同输入走现有单层画法，逐像素对比双层结果。
        DualLayerSelfCheck.compareWithSingleLayer(
            text, boxWidth, boxHeight, strokeBmp, fillBmp, stroke.color, fill.color,
        ) { bmp -> drawTextSegments(Canvas(bmp), text, null, outlinePad, baseline, 0f, drawStrokeEnabled) }
        // debug 自检（release 不可达）：新旧描边画法对比（前 30 条真实条目）。
        StrokeStyleSelfCheck.onDualLayerEntry(
            text = text,
            outlinePad = outlinePad,
            baseline = baseline,
            drawStrokeEnabled = drawStrokeEnabled,
            strokePaint = stroke,
            fillPaint = fill,
            newStrokeBmp = strokeBmp,
            fillBmp = fillBmp,
            boxWidth = boxWidth,
            boxHeight = boxHeight,
        )
        return SharedCacheEntry(
            bitmap = strokeBmp,
            fillBitmap = fillBmp,
            strokeColor = stroke.color,
            fillColor = fill.color,
        ).also { it.acquire() }
    }

    /**
     * 取/解析内联段（cache 线程侧副本，与 Engine.parseInlineSegmentsFor 同逻辑）：
     * 缓存命中要求词典版本与高赞图标开关一致；词典未就绪时不缓存解析结果。
     * 与 action 线程并发写 item.inlineSegments 幂等（同输入同输出），volatile 保证可见性。
     */
    private fun resolveInlineSegments(
        item: DanmakuItem,
        style: CacheStyle,
    ): List<DanmakuInlineSegment>? {
        val emoteVersion = DanmakuEmoteRepository.version()
        val cached = item.inlineSegments
        if (cached != null && item.inlineSegmentsEmoteVersion == emoteVersion &&
            item.inlineSegmentsShowIcon == style.showHighLikeIcon
        ) return cached
        val parsed = DanmakuInlineParser.parse(
            text = item.data.text,
            isHighLiked = item.data.isHighLiked,
            showHighLikeIcon = style.showHighLikeIcon,
            canParseEmote = emoteVersion > 0,
            urlForToken = DanmakuEmoteRepository::urlForToken,
        )
        if (parsed != null && DanmakuInlineParser.shouldCacheParsedSegments(item.data.text, emoteVersion > 0)) {
            item.inlineSegments = parsed
            item.inlineSegmentsEmoteVersion = emoteVersion
            item.inlineSegmentsShowIcon = style.showHighLikeIcon
        }
        return parsed
    }

    /**
     * 分段烘焙：Text 段描边+填充，表情段画位图（缺失时圆角占位框 + prefetch），高赞段画点赞图标。
     * 行高/间隙口径与 DanmakuEngine.measureTextWidthWithInlineSegments 一致，保证不裁内容。
     */
    private fun drawTextSegments(
        canvas: Canvas,
        text: String,
        segments: List<DanmakuInlineSegment>?,
        outlinePad: Float,
        baseline: Float,
        textHeightPx: Float,
        drawStrokeEnabled: Boolean,
    ) {
        if (segments == null) {
            if (drawStrokeEnabled) DanmakuStrokeOffsets.drawText(canvas, text, outlinePad, baseline, stroke)
            canvas.drawText(text, outlinePad, baseline, fill)
            return
        }
        val emoteSizePx = textHeightPx.coerceAtLeast(1f)
        val emoteTop = outlinePad
        val radius = (emoteSizePx * 0.18f).coerceIn(2f, 10f)
        val iconGapPx = inlineIconGapPx(emoteSizePx)
        var cursorX = outlinePad
        for (seg in segments) {
            when (seg) {
                is DanmakuInlineSegment.Text -> {
                    if (seg.end > seg.start) {
                        if (drawStrokeEnabled) {
                            DanmakuStrokeOffsets.drawText(canvas, text, seg.start, seg.end, cursorX, baseline, stroke)
                        }
                        canvas.drawText(text, seg.start, seg.end, cursorX, baseline, fill)
                        cursorX += fill.measureText(text, seg.start, seg.end)
                    }
                }
                is DanmakuInlineSegment.Emote -> {
                    val emote = EmoteBitmapLoader.getCached(seg.url)
                    if (emote != null && !emote.isRecycled) {
                        emoteRect.set(cursorX, emoteTop, cursorX + emoteSizePx, emoteTop + emoteSizePx)
                        canvas.drawBitmap(emote, null, emoteRect, emotePaint)
                    } else {
                        // Engine 建图前已做就绪检查，此处缺失属极端竞态（烘焙瞬间被逐出）：
                        // 画占位框兜底，prefetch 让下一次重建拿到完整版本。
                        EmoteBitmapLoader.prefetch(seg.url)
                        emoteRect.set(cursorX, emoteTop, cursorX + emoteSizePx, emoteTop + emoteSizePx)
                        canvas.drawRoundRect(emoteRect, radius, radius, emotePlaceholderFill)
                        canvas.drawRoundRect(emoteRect, radius, radius, emotePlaceholderStroke)
                    }
                    cursorX += emoteSizePx
                }
                is DanmakuInlineSegment.HighLikeIcon -> {
                    drawInlineLikeIcon(cursorX, emoteTop, emoteSizePx, canvas)
                    cursorX += emoteSizePx + iconGapPx
                }
            }
        }
    }

    private fun inlineIconGapPx(iconSizePx: Float): Float = (iconSizePx * 0.14f).coerceAtLeast(density * 2f)

    private val density: Float = appContext.resources.displayMetrics.density.takeIf { it.isFinite() && it > 0f } ?: 1f

    private fun drawInlineLikeIcon(
        left: Float,
        top: Float,
        sizePx: Float,
        canvas: Canvas,
    ) {
        val icon = inlineLikeIcon ?: return
        val right = (left + sizePx).roundToInt()
        val bottom = (top + sizePx).roundToInt()
        icon.setBounds(left.roundToInt(), top.roundToInt(), right, bottom)
        icon.draw(canvas)
    }

    /** 清空共享表，释放每项表持有的引用（item 引用不受影响）。归零位图先归还池再 recycle。 */
    private fun clearSharedCacheStore() {
        if (sharedCacheStore.isEmpty()) return
        val entries = sharedCacheStore.values.toList()
        sharedCacheStore.clear()
        sharedTableSize.set(0)
        for (entry in entries) {
            if (entry.release()) {
                recycleEntryBitmap(entry)
            }
        }
    }

    /**
     * 共享表硬上限驱逐（cache 线程，buildCache 插入后调用）。
     *
     * 为什么不用 removeEldestEntry 回调：真机实测该回调驱动的淘汰未生效
     * （表一度涨到 1600+ 条、recycled=0、36MB 预算被撑爆 → 建图全部失败 →
     * 弹幕一批批变稀）。这里在插入后按访问序主动驱逐，把上限变成硬约束；
     * 被驱逐条目若仍有 item/快照 lease 持有，bitmap 等最后一个引用释放时才回收；
     * 归零后先归还位图池（新弹幕可复用），池满才 recycle。
     */
    private fun enforceSharedCacheBound() {
        var evicted = 0
        while (sharedCacheStore.size > MAX_SHARED_CACHE) {
            val eldestIt = sharedCacheStore.entries.iterator()
            if (!eldestIt.hasNext()) break
            val eldest = eldestIt.next()
            eldestIt.remove()
            sharedTableSize.decrementAndGet()
            evicted++
            if (eldest.value.release()) {
                recycleEntryBitmap(eldest.value)
            }
        }
        if (evicted > 0 && buildCounter++ % 32 == 0) {
            AppLog.w(
                TAG,
                "shared cache evict batch=$evicted size=${sharedCacheStore.size} limit=$MAX_SHARED_CACHE"
            )
        }
    }

    private fun releaseAllPendingEntries() {
        // 仅在 MSG_RELEASE（cache 线程）执行：此刻 action 线程已停（队列为空 + quitSafely）、
        // 主线程 draw 已停（view detach → released 早退），本方法独占消费环形队列。
        while (true) {
            val pending = releaseOverflowQueue.poll() ?: break
            val entry = pending.entry
            if (!entry.isRecycled && entry.release()) recycleEntryBitmap(entry)
        }
        releaseRing.drainAll { entry ->
            if (!entry.isRecycled && entry.release()) recycleEntryBitmap(entry)
        }
    }

    /**
     * 预算内新建位图。[estimatedBytes] 按请求 config 的像素字节数传入
     * （ARGB_8888 用 [estimatedArgb8888Bytes]，ALPHA_8 用 [estimatedAlpha8Bytes]），
     * 预留 → 创建 → allocationByteCount 校正，双层条目两张各自走一遍。
     */
    private fun createBitmapWithinBudget(
        width: Int,
        height: Int,
        config: Bitmap.Config,
        estimatedBytes: Long,
    ): Bitmap? {
        if (!ensureBitmapCapacity(estimatedBytes)) return null
        val reservation = Any()
        if (!bitmapBudget.trySetBytes(reservation, estimatedBytes)) return null
        val bitmap = runCatching { Bitmap.createBitmap(width, height, config) }.getOrNull()
            ?: run {
                bitmapBudget.release(reservation)
                return null
            }
        val actualBytes = bitmap.allocationByteCount.toLong().coerceAtLeast(0L)
        if (actualBytes <= 0L || !bitmapBudget.replaceOwner(reservation, bitmap, actualBytes)) {
            bitmapBudget.release(reservation)
            runCatching { bitmap.recycle() }
            return null
        }
        return bitmap
    }

    private fun ensureBitmapCapacity(requiredBytes: Long): Boolean {
        return reclaimUntilBitmapBudgetFits(
            budget = bitmapBudget,
            requiredBytes = requiredBytes,
            evictPooled = {
                val pooled = pool.evictOne() ?: return@reclaimUntilBitmapBudgetFits false
                recycleBitmap(pooled)
                true
            },
            evictShared = {
                val iterator = sharedCacheStore.entries.iterator()
                if (!iterator.hasNext()) return@reclaimUntilBitmapBudgetFits false
                val eldest = iterator.next().value
                iterator.remove()
                if (eldest.release()) recycleBitmap(eldest.bitmap)
                true
            },
        )
    }

    private fun recycleBitmap(bitmap: Bitmap) {
        bitmapBudget.release(bitmap)
        runCatching { if (!bitmap.isRecycled) bitmap.recycle() }
        // 统一在此计数：此前仅 tryPut 失败路径计数，预算腾挪（ensureBitmapCapacity
        // 的 evictPooled/evictShared、池 clear、共享表淘汰）大量回收不计入，
        // 日志 recycled=0 掩盖了"进池即被腾挪回收"的真实链路。
        bitmapRecycled.incrementAndGet()
    }

    /**
     * 共享缓存内容指纹（FNV-1a 块混，与 akdanmaku sharedCacheKey 同算法）。
     * 必须包含所有影响 bitmap 渲染输出的字段，漏一个会出现"不同弹幕共享同一 bitmap"的视觉错乱。
     */
    private fun sharedCacheKey(
        text: String,
        color: Int,
        textSizePx: Float,
        typefaceOrdinal: Int,
        strokeWidthPx: Float,
        outlinePadPx: Float,
        vipGradient: Boolean,
        vipFillTextureUrl: String,
        vipStrokeTextureUrl: String,
        vipFillTextureLoaded: Boolean,
        vipStrokeTextureLoaded: Boolean,
        emotePlaceholder: Boolean,
    ): Long {
        var acc = FNV_OFFSET
        acc = mix(acc, text.hashCode().toLong())
        acc = mix(acc, text.length.toLong())
        acc = mix(acc, color.toLong())
        acc = mix(acc, textSizePx.toBits().toLong())
        acc = mix(acc, typefaceOrdinal.toLong())
        acc = mix(acc, strokeWidthPx.toBits().toLong())
        acc = mix(acc, outlinePadPx.toBits().toLong())
        acc = mix(acc, if (emotePlaceholder) 1L else 0L)
        acc = mix(acc, if (vipGradient) 1L else 0L)
        if (vipGradient) {
            acc = mix(acc, vipFillTextureUrl.hashCode().toLong())
            acc = mix(acc, vipStrokeTextureUrl.hashCode().toLong())
            acc = mix(acc, if (vipFillTextureLoaded) 1L else 0L)
            acc = mix(acc, if (vipStrokeTextureLoaded) 1L else 0L)
        }
        return acc
    }

    private fun mix(acc: Long, value: Long): Long = (acc xor value) * FNV_PRIME

    private data class CacheRequest(
        val item: DanmakuItem,
        val textWidthPx: Float,
        val style: CacheStyle,
    )

    private data class PendingRelease(
        val entry: SharedCacheEntry,
        val releaseAtFrameId: Int,
    )

    /**
     * 单生产者（action 线程 add）单消费者（主线程 poll / release 时 cache 线程 drainAll）
     * 的有界环形数组队列。稳态零分配：替代 ConcurrentLinkedQueue 每条释放的节点分配。
     *
     * 内存序：生产者先写槽位再 volatile 发布 tail（AtomicInteger.set），
     * 消费者读 tail 后读槽位，借助 volatile 的 happens-before 保证内容可见。
     * capacity 必须为 2 的幂（位掩码取模）。
     */
    private class PendingReleaseRing(private val capacity: Int) {
        private val mask: Int = capacity - 1
        private val entries = arrayOfNulls<SharedCacheEntry?>(capacity)
        private val frameIds = IntArray(capacity)
        private val head = AtomicInteger(0)
        private val tail = AtomicInteger(0)

        init {
            require(capacity > 0 && (capacity and mask) == 0) { "capacity must be a power of two: $capacity" }
        }

        fun add(entry: SharedCacheEntry, releaseAtFrameId: Int): Boolean {
            val currentTail = tail.get()
            if (currentTail - head.get() >= capacity) return false
            val slot = currentTail and mask
            entries[slot] = entry
            frameIds[slot] = releaseAtFrameId
            tail.set(currentTail + 1)
            return true
        }

        fun isEmpty(): Boolean = head.get() == tail.get()

        fun peekReleaseAtFrameId(): Int {
            val currentHead = head.get()
            if (currentHead == tail.get()) return Int.MIN_VALUE
            return frameIds[currentHead and mask]
        }

        fun pollEntry(): SharedCacheEntry? {
            val currentHead = head.get()
            if (currentHead == tail.get()) return null
            val slot = currentHead and mask
            val entry = entries[slot] ?: return null
            entries[slot] = null
            head.set(currentHead + 1)
            return entry
        }

        fun drainAll(consumer: (SharedCacheEntry) -> Unit) {
            while (true) {
                val entry = pollEntry() ?: return
                consumer(entry)
            }
        }
    }

    internal data class StatsSnapshot(
        val bitmapCreated: Long,
        val bitmapReused: Long,
        val bitmapPutToPool: Long,
        val bitmapRecycled: Long,
        val sharedHit: Long = 0L,
        val bitmapBytes: Long = 0L,
        val bitmapMaxBytes: Long = 0L,
        val bitmapCount: Int = 0,
        val sharedTableSize: Int = 0,
    )
}

/** 位图池水位快照（诊断日志用）。 */
internal data class PoolSnapshot(
    val count: Int,
    val bytes: Long,
    val maxBytes: Long,
)

/**
 * 条目各层逐张归还位图池（config/上限校验照旧），池拒收的层回调 [recycle] 真回收。
 * 双层条目两张同生共死，逐层处理不能漏一张；已 recycled 的层跳过（防重入）。
 * 调用方必须保证 [entry] 已 release 归零（无 item/快照持有）。
 * 返回成功入池的层数（供 CacheManager 的 bitmapPutToPool 计数）。
 */
internal fun recycleEntryBitmapLayers(
    entry: SharedCacheEntry,
    pool: BitmapPool,
    recycle: (Bitmap) -> Unit,
): Int {
    var pooledCount = 0
    for (layer in entry.layers) {
        if (layer.isRecycled) continue
        if (pool.tryPut(layer)) {
            pooledCount++
        } else {
            recycle(layer)
        }
    }
    return pooledCount
}

/**
 * 弹幕位图复用池（单队列，ARGB_8888 与 ALPHA_8 混存、按请求 config 过滤命中）。
 * 所有方法在 pool 实例锁上同步，跨线程调用安全；热路径调用方是 cache 线程。
 * pool 内位图仍计入 BitmapMemoryBudget 预算（预算腾挪时先 evictOne 回收池位图）。
 */
internal class BitmapPool(
    private val maxBytes: Long,
    private val maxCount: Int,
    private val onEvict: (Bitmap) -> Unit,
) {
    private val pool = ArrayDeque<Bitmap>()
    private var pooledBytes: Long = 0L

    @Synchronized
    fun acquire(minWidth: Int, minHeight: Int, config: Bitmap.Config): Bitmap? {
        if (pool.isEmpty()) return null
        val it = pool.iterator()
        while (it.hasNext()) {
            val b = it.next()
            if (b.isRecycled) {
                it.remove()
                continue
            }
            // 按请求 config 过滤（ALPHA_8 与 ARGB_8888 互不复用：像素布局不兼容）。
            if (b.config != config) continue
            if (!isReusable(b, minWidth, minHeight)) continue
            it.remove()
            pooledBytes -= b.allocationByteCount.toLong().coerceAtLeast(0L)
            return b
        }
        return null
    }

    @Synchronized
    fun tryPut(bitmap: Bitmap): Boolean {
        if (bitmap.isRecycled) return true
        val config = bitmap.config
        // 只收烘焙路径会产生的两种 config；其余拒收走 recycle。
        if (config != Bitmap.Config.ARGB_8888 && config != Bitmap.Config.ALPHA_8) return false
        val bytes = bitmap.allocationByteCount.toLong().coerceAtLeast(0L)
        if (bytes <= 0L) return false
        if (bytes > maxBytes) return false
        if (pool.size >= maxCount) return false
        if (pooledBytes + bytes > maxBytes) return false
        pool.addLast(bitmap)
        pooledBytes += bytes
        return true
    }

    @Synchronized
    fun clear() {
        val it = pool.iterator()
        while (it.hasNext()) {
            val b = it.next()
            it.remove()
            onEvict(b)
        }
        pooledBytes = 0L
    }

    @Synchronized
    fun evictOne(): Bitmap? {
        if (pool.isEmpty()) return null
        var largest: Bitmap? = null
        var largestBytes = Long.MIN_VALUE
        for (bitmap in pool) {
            val bytes = bitmap.allocationByteCount.toLong().coerceAtLeast(0L)
            if (bytes > largestBytes) {
                largest = bitmap
                largestBytes = bytes
            }
        }
        val bitmap = largest ?: return null
        pool.remove(bitmap)
        pooledBytes = (pooledBytes - largestBytes.coerceAtLeast(0L)).coerceAtLeast(0L)
        return bitmap
    }

    @Synchronized
    fun snapshot(): PoolSnapshot =
        PoolSnapshot(
            count = pool.size,
            bytes = pooledBytes,
            maxBytes = maxBytes,
        )

    private fun isReusable(bitmap: Bitmap, minWidth: Int, minHeight: Int): Boolean {
        // config 匹配已由 acquire 按请求过滤，此处只校尺寸窗口。
        if (bitmap.width < minWidth || bitmap.height < minHeight) return false
        val dw = bitmap.width - minWidth
        val dh = bitmap.height - minHeight
        // 宽度窗口 48px 时池几乎永不命中（弹幕位图宽度随文本长度 100~2000px 不等，
        // 池化形同虚设，日志表现为 putToPool>0 而 poolCount≈0）。位图借出后会
        // eraseColor 清底并按本次 metrics 重绘，多出的右侧/底部只是透明像素，
        // 视觉无差异；放宽到 512px 换取实际复用（单次最多多占 ~300KB 纹理）。
        // 高度由字号决定、会话内基本恒定，保留 24px 容差即可。
        return dw <= 512 && dh <= 24
    }
}
