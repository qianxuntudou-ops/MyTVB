package com.mytvb.feature.player.danmaku

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import com.mytvb.BuildConfig
import com.mytvb.core.common.log.AppLog
import java.io.File
import java.util.Locale

/**
 * 弹幕 debug 自检总开关（DualLayerSelfCheck 与 StrokeStyleSelfCheck 共用）：
 * 仅 debug 构建（BuildConfig.DEBUG）且系统属性 `debug.mytvb.dm_selfcheck` 为 "1"
 * （`adb shell setprop debug.mytvb.dm_selfcheck 1` 后重启 app）；反射读取，
 * 读不到/异常一律当关闭，绝不抛出。release 构建下 BuildConfig.DEBUG 为编译期
 * false，R8 整段删除。
 */
internal fun isDanmakuSelfCheckEnabled(): Boolean = runCatching {
    if (!BuildConfig.DEBUG) return@runCatching false
    val cls = Class.forName("android.os.SystemProperties")
    val get = cls.getMethod("get", String::class.java)
    get.invoke(null, "debug.mytvb.dm_selfcheck") as? String == "1"
}.getOrDefault(false)

/**
 * 双层纯文字烘焙的 debug 逐像素自检（release 不可达）。
 *
 * 每成功烘焙一条双层弹幕，用同样的输入走一遍现有单层画法（drawTextSegments 的
 * segments==null 分支，由 CacheManager 传入闭包复用），再模拟 DanmakuEngine.draw
 * 的双层合成（先描边色画描边层、再填充色画填充层），逐像素比较并累计统计。
 *
 * 开关：仅 debug 构建（BuildConfig.DEBUG 守卫）且系统属性
 * `debug.mytvb.dm_selfcheck` 为 "1"（见 [isDanmakuSelfCheckEnabled]，两自检共用）。
 * release 构建下 BuildConfig.DEBUG 为编译期 false，R8 整段删除。
 *
 * 尺寸口径：两层各自从池 acquire，池容许借出比 box 大的位图（宽 +512、高 +24），
 * 所以两层位图尺寸可以不同——这不是异常。内容都从位图 (0,0) 系的
 * (outlinePad, baseline) 起笔、超出 box 的区域保持 eraseColor 后的全透明，
 * 绘制侧按同 drawX/yTop 画两张即自然对齐。因此比较区域取两层左上对齐后的
 * 公共交集（min 宽 × min 高）；交集之外任何一层出现非零像素计入 dirtyOutside
 * （必须为 0）。sizeMismatch 只留给「交集装不下内容区（box）」这类真异常。
 *
 * Paint 与 engine bitmapPaint 同参（ANTI_ALIAS、filterBitmap=false）；alpha 取
 * 不透明基线 255——engine 把 opacity 作为同一系数统一乘在两种形态整图上，
 * 差值只差全局缩放因子，比较结论不变。
 *
 * 仅 cache 线程调用（buildDualLayerEntry 调用链），统计字段无需并发保护；
 * 比较用临时位图用完立即 recycle。maxDiff 历史最大那条会把三张图（单层/合成/
 * 差异放大灰度）导出到 externalCacheDir/dm_selfcheck/（始终覆盖同一组文件）。
 */
internal object DualLayerSelfCheck {
    private const val TAG = "DanmakuCache"
    private const val LOG_EVERY = 50
    private const val WORST_TEXT_LEN = 12
    private const val DIFF_EXPORT_DIR = "dm_selfcheck"

    /** 首次调用时反射读系统属性并缓存；debug 包运行期不重读（重启生效）。 */
    private val enabledOnce: Boolean by lazy { isDanmakuSelfCheckEnabled() }

    /** 导出目录（externalCacheDir/dm_selfcheck），由 CacheManager 构造时注入；不可用时 null。 */
    @Volatile
    private var exportDir: File? = null

    fun initExportDir(appExternalCacheDir: File?) {
        if (!BuildConfig.DEBUG || !enabledOnce) return
        exportDir = appExternalCacheDir?.let { File(it, DIFF_EXPORT_DIR) }
    }

    // ---- 累计统计（cache 线程独占）----
    private var compared = 0
    private var sizeMismatch = 0
    private var maxDiff = 0
    private var pxOver2Total = 0L
    private var diffSum = 0L
    private var diffCount = 0L
    private var dirtyOutsideTotal = 0L
    private var edgeSum = 0L
    private var edgeCount = 0L
    private var edgeMax = 0
    private var solidSum = 0L
    private var solidCount = 0L
    private var solidMax = 0
    private var worstMaxDiff = -1
    private var worstText = ""
    private var sizeMismatchLogged = false

    /**
     * [strokeBmp]/[fillBmp] 为刚烘焙的双层结果（尺寸可以不同：池借出容差），
     * [boxWidth]/[boxHeight] 是本次请求的内容区尺寸；[bakeSingleLayer] 复用
     * CacheManager 现有单层纯文字画法。
     */
    fun compareWithSingleLayer(
        text: String,
        boxWidth: Int,
        boxHeight: Int,
        strokeBmp: Bitmap,
        fillBmp: Bitmap,
        strokeColor: Int,
        fillColor: Int,
        bakeSingleLayer: (Bitmap) -> Unit,
    ) {
        if (!BuildConfig.DEBUG || !enabledOnce) return
        val strokeW = strokeBmp.width
        val strokeH = strokeBmp.height
        val fillW = fillBmp.width
        val fillH = fillBmp.height
        // 真异常：交集装不下内容区。正常借出（isReusable 保证 ≥ 请求尺寸）与新建
        // （按 box 尺寸）都不可能小于 box；出现即说明借出校验/创建路径有 bug。
        if (minOf(strokeW, fillW) < boxWidth || minOf(strokeH, fillH) < boxHeight) {
            sizeMismatch++
            if (!sizeMismatchLogged) {
                sizeMismatchLogged = true
                AppLog.w(
                    TAG,
                    "DualLayerSelfCheck sizeMismatch cause box=${boxWidth}x$boxHeight " +
                        "stroke=${strokeW}x$strokeH fill=${fillW}x$fillH（交集装不下内容区）"
                )
            }
            return
        }
        // 公共交集：左上对齐（两层内容同 (0,0) 系起笔），取 min 宽高。
        val w = minOf(strokeW, fillW)
        val h = minOf(strokeH, fillH)

        // 单层结果：现有画法烘焙到透明 ARGB_8888（位图本身，不乘 opacity）。
        val single = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) ?: return
        bakeSingleLayer(single)
        // 双层结果：透明画布先描边色后填充色，Paint 同 engine bitmapPaint。
        val composed: Bitmap? = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        if (composed == null) {
            single.recycle()
            return
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isFilterBitmap = false }
        val canvas = Canvas(composed)
        paint.color = strokeColor
        canvas.drawBitmap(strokeBmp, 0f, 0f, paint)
        paint.color = fillColor
        canvas.drawBitmap(fillBmp, 0f, 0f, paint)

        val singlePx = IntArray(w * h)
        val composedPx = IntArray(w * h)
        single.getPixels(singlePx, 0, w, 0, 0, w, h)
        composed.getPixels(composedPx, 0, w, 0, 0, w, h)

        var over2 = 0L
        var localMax = 0
        var localMaxIdx = -1
        var sum = 0L
        var count = 0L
        var chASum = 0L
        var chRSum = 0L
        var chGSum = 0L
        var chBSum = 0L
        // 按单层 alpha 分桶：0=全透明、(0,255)=边缘、255=实心。
        var transN = 0L
        var transSum = 0L
        var transMax = 0
        var edgeN = 0L
        var edgeSumLocal = 0L
        var edgeMaxLocal = 0
        var solidN = 0L
        var solidSumLocal = 0L
        var solidMaxLocal = 0
        for (i in singlePx.indices) {
            val a = singlePx[i]
            val b = composedPx[i]
            val ca = (a ushr 24) and 0xFF
            val cb = (b ushr 24) and 0xFF
            val sa = ((a ushr 16) and 0xFF) - ((b ushr 16) and 0xFF)
            val sg = ((a ushr 8) and 0xFF) - ((b ushr 8) and 0xFF)
            val sb = (a and 0xFF) - (b and 0xFF)
            val da = ca - cb
            val aa = if (da < 0) -da else da
            val rr = if (sa < 0) -sa else sa
            val gg = if (sg < 0) -sg else sg
            val bb = if (sb < 0) -sb else sb
            var m = if (aa > rr) aa else rr
            if (gg > m) m = gg
            if (bb > m) m = bb
            if (m > 2) over2++
            if (m > localMax) {
                localMax = m
                localMaxIdx = i
            }
            sum += aa + rr + gg + bb
            count += 4
            chASum += aa
            chRSum += rr
            chGSum += gg
            chBSum += bb
            when {
                ca == 0 -> {
                    transN++
                    transSum += aa + rr + gg + bb
                    if (m > transMax) transMax = m
                }
                ca == 255 -> {
                    solidN++
                    solidSumLocal += aa + rr + gg + bb
                    if (m > solidMaxLocal) solidMaxLocal = m
                }
                else -> {
                    edgeN++
                    edgeSumLocal += aa + rr + gg + bb
                    if (m > edgeMaxLocal) edgeMaxLocal = m
                }
            }
        }
        edgeSum += edgeSumLocal
        edgeCount += edgeN
        if (edgeMaxLocal > edgeMax) edgeMax = edgeMaxLocal
        solidSum += solidSumLocal
        solidCount += solidN
        if (solidMaxLocal > solidMax) solidMax = solidMaxLocal

        // 交集之外的溢出区（右侧/底部）任何一层非零都计入 dirtyOutside，必须为 0。
        val dirty = countNonZeroOutside(strokeBmp, w, h) + countNonZeroOutside(fillBmp, w, h)
        dirtyOutsideTotal += dirty

        compared++
        if (localMax > maxDiff) maxDiff = localMax
        pxOver2Total += over2
        diffSum += sum
        diffCount += count

        val refreshWorst = localMax > worstMaxDiff
        if (refreshWorst) {
            worstMaxDiff = localMax
            worstText = text.take(WORST_TEXT_LEN)
        }

        if (compared % LOG_EVERY == 0) {
            val avg = if (diffCount > 0L) diffSum.toDouble() / diffCount.toDouble() else 0.0
            val edgeAvg = if (edgeCount > 0L) edgeSum.toDouble() / edgeCount.toDouble() else 0.0
            val solidAvg = if (solidCount > 0L) solidSum.toDouble() / solidCount.toDouble() else 0.0
            AppLog.i(
                TAG,
                "DualLayerSelfCheck n=$compared sizeMismatch=$sizeMismatch maxDiff=$maxDiff " +
                    "pxOver2=$pxOver2Total avgDiff=" + String.format(Locale.US, "%.2f", avg) +
                    " worst=$worstText edgeAvg=" + String.format(Locale.US, "%.2f", edgeAvg) +
                    " solidAvg=" + String.format(Locale.US, "%.2f", solidAvg) +
                    " solidMax=$solidMax dirtyOutside=$dirtyOutsideTotal"
            )
        }

        // 历史最大差那条：导出三张图 + 详细归因（含 maxDiff 像素的两侧 RGBA 与两层 alpha）。
        if (refreshWorst && localMaxIdx >= 0 && localMax > 2) {
            exportWorst(text, w, h, single, composed, singlePx, composedPx, localMaxIdx)
            logWorstAttribution(text, localMaxIdx, w, singlePx, composedPx, strokeBmp, fillBmp)
        }

        single.recycle()
        composed.recycle()
    }

    /** 统计位图交集区域（[w]×[h]，左上对齐）之外的非零像素数。 */
    private fun countNonZeroOutside(bmp: Bitmap, w: Int, h: Int): Long {
        val bw = bmp.width
        val bh = bmp.height
        if (bw <= w && bh <= h) return 0L
        var dirty = 0L
        // 右侧溢出列：x ∈ [w, bw)，y ∈ [0, min(h, bh))。
        if (bw > w) {
            val cols = bw - w
            val px = IntArray(cols * minOf(h, bh))
            bmp.getPixels(px, 0, cols, w, 0, cols, minOf(h, bh))
            for (p in px) if (p != 0) dirty++
        }
        // 底部溢出行：y ∈ [h, bh)，x ∈ [0, bw)。
        if (bh > h) {
            val px = IntArray(bw * (bh - h))
            bmp.getPixels(px, 0, bw, 0, h, bw, bh - h)
            for (p in px) if (p != 0) dirty++
        }
        return dirty
    }

    private fun logWorstAttribution(
        text: String,
        idx: Int,
        w: Int,
        singlePx: IntArray,
        composedPx: IntArray,
        strokeBmp: Bitmap,
        fillBmp: Bitmap,
    ) {
        val s = singlePx[idx]
        val c = composedPx[idx]
        val x = idx % w
        val y = idx / w
        val strokeA = runCatching { (strokeBmp.getPixel(x, y) ushr 24) and 0xFF }.getOrDefault(-1)
        val fillA = runCatching { (fillBmp.getPixel(x, y) ushr 24) and 0xFF }.getOrDefault(-1)
        AppLog.w(
            TAG,
            "DualLayerSelfCheck EXPORT text=${text.take(WORST_TEXT_LEN)} n=$compared maxDiff=$worstMaxDiff " +
                "at=($x,$y) single=#${Integer.toHexString(s)} composed=#${Integer.toHexString(c)} " +
                "strokeA=$strokeA fillA=$fillA"
        )
    }

    /** 导出 worst 条目的三张图（交集尺寸）：单层、双层合成、差异放大灰度。 */
    private fun exportWorst(
        text: String,
        w: Int,
        h: Int,
        single: Bitmap,
        composed: Bitmap,
        singlePx: IntArray,
        composedPx: IntArray,
        localMax: Int,
    ) {
        val dir = exportDir ?: return
        runCatching {
            if (!dir.exists() && !dir.mkdirs()) return
            savePng(single, File(dir, "single.png"))
            savePng(composed, File(dir, "composed.png"))
            val diffPx = IntArray(w * h)
            for (i in diffPx.indices) {
                val a = singlePx[i]
                val b = composedPx[i]
                val da = ((a ushr 24) and 0xFF) - ((b ushr 24) and 0xFF)
                val dr = ((a ushr 16) and 0xFF) - ((b ushr 16) and 0xFF)
                val dg = ((a ushr 8) and 0xFF) - ((b ushr 8) and 0xFF)
                val db = (a and 0xFF) - (b and 0xFF)
                var m = maxOf(
                    if (da < 0) -da else da,
                    if (dr < 0) -dr else dr,
                    if (dg < 0) -dg else dg,
                    if (db < 0) -db else db,
                )
                m = (m * 8).coerceAtMost(255)
                diffPx[i] = (0xFF shl 24) or (m shl 16) or (m shl 8) or m
            }
            val diffBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) ?: return
            diffBmp.setPixels(diffPx, 0, w, 0, 0, w, h)
            savePng(diffBmp, File(dir, "diff.png"))
            diffBmp.recycle()
            AppLog.i(
                TAG,
                "DualLayerSelfCheck exported text=${text.take(WORST_TEXT_LEN)} maxDiff=$localMax " +
                    "size=${w}x$h dir=$dir"
            )
        }.onFailure {
            AppLog.w(TAG, "DualLayerSelfCheck export failed: ${it.message}")
        }
    }

    private fun savePng(bmp: Bitmap, file: File) {
        java.io.FileOutputStream(file).use { out ->
            if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                throw IllegalStateException("compress failed: ${file.name}")
            }
        }
    }
}
