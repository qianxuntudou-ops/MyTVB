package com.mytvb.feature.player.danmaku

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import com.mytvb.BuildConfig
import com.mytvb.core.common.log.AppLog
import com.mytvb.feature.player.danmaku.common.BiliDanmakuStyle
import com.mytvb.feature.player.danmaku.common.DanmakuVipGradientStyle
import com.mytvb.feature.player.danmaku.common.VipDanmakuTextureCache
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max

/**
 * 新旧弹幕描边画法对比自检（仅 debug 构建可达）。
 *
 * 旧画法 = Paint STROKE 画字（Skia 字形缓存会为描边字额外存一份不记账、不淘汰的
 * 轮廓 path，是长时间播放 native 堆增长的主因）；新画法 = FILL + 整数偏移并集
 * （DanmakuStrokeOffsets.drawText）。对固定样本与真实弹幕条目各烘「旧」「新」两版
 * （先描边层 ALPHA_8 再填充层 ALPHA_8，按描边色/填充色合成 ARGB），导出对比图
 * 与统计日志，供人工核对新描边的粗细与实心区一致性。
 *
 * 开关与 DualLayerSelfCheck 完全相同：BuildConfig.DEBUG + 系统属性
 * `debug.mytvb.dm_selfcheck`（共用 [isDanmakuSelfCheckEnabled]）。
 * 导出目录沿用 externalCacheDir/dm_selfcheck/（由 CacheManager 注入）。
 * 仅 cache 线程调用（buildCache / buildDualLayerEntry 调用链），字段无需并发保护；
 * 自检关闭时只是一次布尔判断，不影响正常烘焙路径。
 */
internal object StrokeStyleSelfCheck {
    private const val TAG = "StrokeSelfCheck"
    private const val EXPORT_DIR = "dm_selfcheck"
    private const val REAL_MAX = 30

    /** 导出图放大后的像素内存上限（ARGB 字节）：超出则倍率逐级递减兜底，防一次性大位图 OOM。 */
    private const val EXPORT_MAX_BYTES = 64L * 1024 * 1024

    private const val LABEL_OLD = "STROKE"
    private const val LABEL_NEW = "OFFSETS"

    /** 与 DualLayerSelfCheck 同目录（externalCacheDir/dm_selfcheck）。 */
    @Volatile
    private var exportDir: File? = null

    /** 首次访问时读开关并缓存；release 构建下 BuildConfig.DEBUG 短路，lazy 永不初始化。 */
    private val enabledOnce: Boolean by lazy { isDanmakuSelfCheckEnabled() }

    fun initExportDir(appExternalCacheDir: File?) {
        if (!BuildConfig.DEBUG || !enabledOnce) return
        val dir = appExternalCacheDir?.let { File(it, EXPORT_DIR) }
        if (dir == null) {
            exportDir = null
            return
        }
        // externalCacheDir/dm_selfcheck 可能还不存在（首装首次进入播放页），先建好，
        // 否则首张导出图会静默失败且 fixedSamplesDone 已置 true 不会重试。
        exportDir = if (!dir.exists() && !dir.mkdirs()) {
            AppLog.w(TAG, "export dir create failed: ${dir.absolutePath}")
            null
        } else {
            dir
        }
    }

    // ---- 固定样本（只跑一次）----

    private val FIXED_TEXTS = listOf(
        "弹幕描边对比 ABC xyz 123",
        "濑导说的对不对？666",
        "こんにちは世界",
        "ＨＥＬＬＯｗｏｒｌｄ",
        "★☆※→←↑↓",
        "aglbqrpdfj 0O oQ 1lI",
        "前面后面 wwiii mmnnn 111",
        "永和九年岁在癸丑暮春之初",
    )

    /** 彩色样本字色（带 FF alpha）：亮黄→黑边、红/深蓝→白边，亮度阈值两分支各验一遍。 */
    private val COLOR_SAMPLE_RGBS = listOf(0xFFFFD700.toInt(), 0xFFFF2A2A.toInt(), 0xFF1E5BFF.toInt())
    private const val COLOR_SAMPLE_TEXT = "彩色弹幕描边对比 666"

    /** VIP 渐变样本：单层 ARGB_8888 + 贴图 shader 路径。 */
    private const val VIP_SAMPLE_TEXT = "会员渐变弹幕 ABC 123"

    private var fixedSamplesDone = false

    /**
     * CacheManager 首次执行 buildCache（未命中路径，paint 的 textSize/strokeWidth/颜色
     * 已按首条弹幕设置）时触发一次。位图尺寸、pad、baseline 与 buildDualLayerEntry 同口径。
     */
    fun maybeBakeFixedSamples(
        textSizePx: Float,
        strokeWidthPx: Float,
        outlinePadPx: Float,
        strokeColor: Int,
        fillColor: Int,
    ) {
        if (!BuildConfig.DEBUG || !enabledOnce || fixedSamplesDone) return
        fixedSamplesDone = true
        val dir = exportDir ?: return
        runCatching {
            val rows = ArrayList<Pair<String, Bitmap>>(FIXED_TEXTS.size * 2)
            FIXED_TEXTS.forEachIndexed { i, text ->
                val baked = bakeFixedSample(text, textSizePx, strokeWidthPx, outlinePadPx, strokeColor, fillColor)
                logStats("idx=f$i", baked.stats)
                rows += LABEL_OLD to baked.oldArgb
                rows += LABEL_NEW to baked.newArgb
            }
            // 彩色样本（双层纯文字路径，与白色样本同构，仅换字色；描边色按亮度规则解析，
            // 颜色不进位图）。一并追加进 fixed 长图，另单独导出 8 倍 color 图。
            val colorRows = ArrayList<Pair<String, Bitmap>>(COLOR_SAMPLE_RGBS.size * 2)
            COLOR_SAMPLE_RGBS.forEachIndexed { i, argb ->
                val rgb = argb and 0xFFFFFF
                val baked = bakeFixedSample(
                    COLOR_SAMPLE_TEXT, textSizePx, strokeWidthPx, outlinePadPx,
                    strokeColor = BiliDanmakuStyle.resolveStrokeColor(rgb, opacityAlpha = 255),
                    fillColor = (0xFF shl 24) or rgb,
                )
                logStats("idx=c$i", baked.stats)
                rows += LABEL_OLD to baked.oldArgb
                rows += LABEL_NEW to baked.newArgb
                colorRows += LABEL_OLD to baked.oldArgb
                colorRows += LABEL_NEW to baked.newArgb
            }
            val file = File(dir, "stroke_cmp_fixed.png")
            exportComparison(file, rows, requestedScale = 4)
            // 固定样本第 2 条（「濑导说的对不对？666」）单独导出 8 倍最近邻放大图，
            // 不 recycle 位图（exportComparison 只 recycle 自己合成的长图）。
            val zoomFile = File(dir, "stroke_cmp_zoom_fixed.png")
            exportComparison(zoomFile, rows.subList(2, 4), requestedScale = 8)
            val colorFile = File(dir, "stroke_cmp_color.png")
            exportComparison(colorFile, colorRows, requestedScale = 8)
            // VIP 渐变样本（单层 ARGB_8888 + 贴图 shader），内部导出 stroke_cmp_vip.png。
            val vipFile = bakeVipGradientSample(
                text = VIP_SAMPLE_TEXT,
                textSizePx = textSizePx,
                outlinePadPx = outlinePadPx,
            )
            // rows 已包含彩色样本（与 colorRows 共享同一批位图），统一在这里回收。
            rows.forEach { it.second.recycle() }
            AppLog.w(
                TAG,
                "stroke_cmp exported fixed=${file.absolutePath} zoomFixed=${zoomFile.absolutePath} " +
                    "color=${colorFile.absolutePath} vip=${vipFile ?: "failed"} " +
                    "textSize=$textSizePx strokeWidth=$strokeWidthPx outlinePad=$outlinePadPx " +
                    "radius=${DanmakuStrokeOffsets.radiusPx(strokeWidthPx)}"
            )
        }.onFailure {
            AppLog.w(TAG, "fixed samples failed: ${it.message}")
        }
    }

    private class FixedSample(
        val oldArgb: Bitmap,
        val newArgb: Bitmap,
        val stats: CmpStats,
    )

    private fun bakeFixedSample(
        text: String,
        textSizePx: Float,
        strokeWidthPx: Float,
        outlinePadPx: Float,
        strokeColor: Int,
        fillColor: Int,
    ): FixedSample {
        val measure = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.DEFAULT_BOLD
            this.textSize = textSizePx
        }
        val fm = Paint.FontMetrics()
        measure.getFontMetrics(fm)
        val textHeightPx = (fm.descent - fm.ascent + fm.leading).coerceAtLeast(1f)
        val outlinePad = outlinePadPx.coerceAtLeast(0f)
        val baseline = outlinePad - fm.ascent
        val boxWidth = ceil(measure.measureText(text) + outlinePad * 2f).toInt().coerceAtLeast(1)
        val boxHeight = ceil(textHeightPx + outlinePad * 2f).toInt().coerceAtLeast(1)
        // 旧画法：STROKE + ROUND join/cap（改动前的生产画法）。
        val oldStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.DEFAULT_BOLD
            textSize = textSizePx
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            strokeWidth = strokeWidthPx
            color = strokeColor
        }
        // 新画法：FILL + 整数偏移并集（与改动后生产 stroke paint 同构，strokeWidth 仅作半径来源）。
        val newStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.DEFAULT_BOLD
            textSize = textSizePx
            strokeWidth = strokeWidthPx
            color = strokeColor
        }
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.DEFAULT_BOLD
            textSize = textSizePx
            color = fillColor
        }
        val oldStrokeBmp: Bitmap? = Bitmap.createBitmap(boxWidth, boxHeight, Bitmap.Config.ALPHA_8)
        val newStrokeBmp: Bitmap? = Bitmap.createBitmap(boxWidth, boxHeight, Bitmap.Config.ALPHA_8)
        val fillBmp: Bitmap? = Bitmap.createBitmap(boxWidth, boxHeight, Bitmap.Config.ALPHA_8)
        if (oldStrokeBmp != null && newStrokeBmp != null && fillBmp != null && text.isNotBlank() && strokeWidthPx > 0.01f) {
            Canvas(oldStrokeBmp).drawText(text, outlinePad, baseline, oldStrokePaint)
            DanmakuStrokeOffsets.drawText(Canvas(newStrokeBmp), text, outlinePad, baseline, newStrokePaint)
        }
        if (fillBmp != null && text.isNotBlank()) {
            Canvas(fillBmp).drawText(text, outlinePad, baseline, fillPaint)
        }
        val oldArgb = if (oldStrokeBmp == null || fillBmp == null) {
            Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)!!
        } else {
            composeArgb(oldStrokeBmp, fillBmp, strokeColor, fillColor)
        }
        val newArgb = if (newStrokeBmp == null || fillBmp == null) {
            Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)!!
        } else {
            composeArgb(newStrokeBmp, fillBmp, strokeColor, fillColor)
        }
        val stats = if (oldStrokeBmp == null || newStrokeBmp == null || fillBmp == null) {
            CmpStats(0, 0, 0, 0)
        } else {
            compareStats(oldArgb, newArgb, oldStrokeBmp, newStrokeBmp, fillBmp)
        }
        oldStrokeBmp?.recycle()
        newStrokeBmp?.recycle()
        fillBmp?.recycle()
        return FixedSample(oldArgb, newArgb, stats)
    }

    // ---- VIP 渐变样本（单层 ARGB_8888 + 贴图 shader 路径，只跑一次）----

    private class VipStats(
        val maxAlphaDiff: Int,
        val coreColorDiffPx: Int,
        val outlineColorDiffPx: Int,
        val oldOutlinePx: Int,
        val newOutlinePx: Int,
        /** 实心区（fillOnly alpha=255）旧/新两图 R/G/B 通道最大差（忽略 alpha）。 */
        val maxCoreChannelDiff: Int,
        /** 描边区（fillOnly alpha=0 且两图 alpha 都>0）旧/新两图 R/G/B 通道最大差。 */
        val maxOutlineChannelDiff: Int,
    )

    /**
     * VIP 渐变弹幕新旧描边对比：位图尺寸/startX/baseline 与 CacheManager 单层路径同口径
     * （ARGB_8888）。新画法直接调生产 [VipGradientRenderer.draw]（偏移并集 + 贴图 shader）；
     * 旧画法按改动前的生产逻辑另烘一张（STROKE 单遍 drawText，见 [drawVipLegacy]）；再烘一张
     * 只画填充的参考图供分区统计。贴图用三段硬边色带：新画法逐偏移重画字形，shader 映射固定
     * 不随偏移平移，采样一旦错位，对比图上会直接看到色带断裂、统计数也会飙起来。
     * 返回 stroke_cmp_vip.png 的绝对路径，失败返回 null（不阻断固定样本收尾日志）。
     */
    private fun bakeVipGradientSample(text: String, textSizePx: Float, outlinePadPx: Float): String? {
        return runCatching {
            val measure = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = Typeface.DEFAULT_BOLD
                this.textSize = textSizePx
            }
            val fm = Paint.FontMetrics()
            measure.getFontMetrics(fm)
            val textHeightPx = (fm.descent - fm.ascent + fm.leading).coerceAtLeast(1f)
            val outlinePad = outlinePadPx.coerceAtLeast(0f)
            val baseline = outlinePad - fm.ascent
            val boxWidth = ceil(measure.measureText(text) + outlinePad * 2f).toInt().coerceAtLeast(1)
            val boxHeight = ceil(textHeightPx + outlinePad * 2f).toInt().coerceAtLeast(1)
            // 三段硬边色带贴图：填充侧洋红/青/黄，描边侧深红/深绿/深蓝。
            val fillTex = makeVipStripTexture(0xFFFF3EA5.toInt(), 0xFF00E5FF.toInt(), 0xFFFFE24A.toInt())
            val strokeTex = makeVipStripTexture(0xFF7A0016.toInt(), 0xFF00540D.toInt(), 0xFF002B7A.toInt())
            // 注入自检专用贴图（normalizeUrl 对 selfcheck:// 原样放行，getBitmap 能取回）。
            VipDanmakuTextureCache.putForSelfCheck("selfcheck://vip_fill", fillTex)
            VipDanmakuTextureCache.putForSelfCheck("selfcheck://vip_stroke", strokeTex)
            val style = DanmakuVipGradientStyle(
                fillTextureUrl = "selfcheck://vip_fill",
                strokeTextureUrl = "selfcheck://vip_stroke",
            )
            fun newPaint(): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = Typeface.DEFAULT_BOLD
                textSize = textSizePx
            }
            // 新画法：生产 VipGradientRenderer.draw 原样调用。
            val newArgb = Bitmap.createBitmap(boxWidth, boxHeight, Bitmap.Config.ARGB_8888)!!
            VipGradientRenderer.draw(
                canvas = Canvas(newArgb),
                text = text,
                style = style,
                startX = outlinePad,
                baselineY = baseline,
                textSizePx = textSizePx,
                fillPaint = newPaint(),
                strokePaint = newPaint(),
            )
            // 旧画法：改动前的生产逻辑（STROKE 单遍）。
            val oldArgb = Bitmap.createBitmap(boxWidth, boxHeight, Bitmap.Config.ARGB_8888)!!
            drawVipLegacy(
                Canvas(oldArgb), text, outlinePad, baseline, textSizePx,
                newPaint(), newPaint(), fillTex, strokeTex,
            )
            // 参考图：只画填充、不画描边（划分实心区/描边区用）。
            val fillOnly = Bitmap.createBitmap(boxWidth, boxHeight, Bitmap.Config.ARGB_8888)!!
            drawVipFillOnly(Canvas(fillOnly), text, outlinePad, baseline, newPaint(), fillTex)
            val stats = compareVipStats(oldArgb, newArgb, fillOnly)
            AppLog.w(
                TAG,
                "stroke_cmp idx=vip maxAlphaDiff=${stats.maxAlphaDiff} " +
                    "coreColorDiffPx=${stats.coreColorDiffPx} outlineColorDiffPx=${stats.outlineColorDiffPx} " +
                    "oldOutlinePx=${stats.oldOutlinePx} newOutlinePx=${stats.newOutlinePx} " +
                    "maxCoreChannelDiff=${stats.maxCoreChannelDiff} maxOutlineChannelDiff=${stats.maxOutlineChannelDiff}"
            )
            var path: String? = null
            val vipDir = exportDir
            if (vipDir != null) {
                val vipFile = File(vipDir, "stroke_cmp_vip.png")
                exportComparison(vipFile, listOf(LABEL_OLD to oldArgb, LABEL_NEW to newArgb), requestedScale = 8)
                path = vipFile.absolutePath
            }
            oldArgb.recycle()
            newArgb.recycle()
            fillOnly.recycle()
            // 贴图不 recycle：已由 VipDanmakuTextureCache 持有（体积 96×8×4B×2 张，可忽略）。
            path
        }.onFailure {
            AppLog.w(TAG, "vip sample failed: ${it.message}")
        }.getOrNull()
    }

    /**
     * 旧画法（改动前 VipGradientRenderer.draw 原文，仅保留贴图齐全分支、alpha 固定 255）：
     * 描边 STROKE + ROUND join/cap 单遍 drawText，填充 FILL + 贴图 shader 单遍 drawText。
     */
    private fun drawVipLegacy(
        canvas: Canvas,
        text: String,
        startX: Float,
        baselineY: Float,
        textSizePx: Float,
        fillPaint: Paint,
        strokePaint: Paint,
        fillTex: Bitmap,
        strokeTex: Bitmap,
    ) {
        val alpha = 255
        val textWidth = fillPaint.measureText(text).coerceAtLeast(1f)
        val top = baselineY + fillPaint.ascent()
        val bottom = baselineY + fillPaint.descent()
        val textHeight = (bottom - top).coerceAtLeast(1f)

        strokePaint.style = Paint.Style.STROKE
        strokePaint.strokeJoin = Paint.Join.ROUND
        strokePaint.strokeCap = Paint.Cap.ROUND
        strokePaint.clearShadowLayer()
        strokePaint.strokeWidth = BiliDanmakuStyle.resolveVipStrokeWidth(textSizePx)
        strokePaint.shader = with(VipGradientRenderer) {
            strokeTex.createTextShader(startX, top, textWidth, textHeight)
        }
        strokePaint.color = (alpha shl 24) or 0x00FFFFFF
        strokePaint.alpha = alpha

        fillPaint.style = Paint.Style.FILL
        fillPaint.shader = with(VipGradientRenderer) {
            fillTex.createTextShader(startX, top, textWidth, textHeight)
        }
        fillPaint.color = (alpha shl 24) or 0x00FFFFFF
        fillPaint.alpha = alpha

        canvas.drawText(text, startX, baselineY, strokePaint)
        canvas.drawText(text, startX, baselineY, fillPaint)

        strokePaint.shader = null
        fillPaint.shader = null
        strokePaint.clearShadowLayer()
    }

    /** 只画填充、不画描边的参考图（与新旧两版填充那一步完全同参）。 */
    private fun drawVipFillOnly(
        canvas: Canvas,
        text: String,
        startX: Float,
        baselineY: Float,
        fillPaint: Paint,
        fillTex: Bitmap,
    ) {
        val textWidth = fillPaint.measureText(text).coerceAtLeast(1f)
        val top = baselineY + fillPaint.ascent()
        val bottom = baselineY + fillPaint.descent()
        val textHeight = (bottom - top).coerceAtLeast(1f)
        fillPaint.style = Paint.Style.FILL
        fillPaint.shader = with(VipGradientRenderer) {
            fillTex.createTextShader(startX, top, textWidth, textHeight)
        }
        fillPaint.color = (255 shl 24) or 0x00FFFFFF
        fillPaint.alpha = 255
        canvas.drawText(text, startX, baselineY, fillPaint)
        fillPaint.shader = null
    }

    /** 96×8 ARGB 三段硬边色带（左/中/右各一色，横向等分）。 */
    private fun makeVipStripTexture(left: Int, mid: Int, right: Int): Bitmap {
        val bmp = Bitmap.createBitmap(96, 8, Bitmap.Config.ARGB_8888)!!
        val px = IntArray(96 * 8)
        for (y in 0 until 8) {
            for (x in 0 until 96) {
                px[y * 96 + x] = when {
                    x < 32 -> left
                    x < 64 -> mid
                    else -> right
                }
            }
        }
        bmp.setPixels(px, 0, 96, 0, 0, 96, 8)
        return bmp
    }

    /**
     * VIP 样本统计（三张同尺寸 ARGB）：
     * maxAlphaDiff = 旧/新两图 alpha 最大差；coreColorDiffPx = fillOnly alpha=255 处两图
     * 颜色（ARGB 全等）不等的像素数（期望恒 0，实心区不该变）；outlineColorDiffPx =
     * fillOnly alpha=0 且两图 alpha 都>0 处按通道差（max(|r1−r2|,|g1−g2|,|b1−b2|)>8，
     * 半透明边缘像素存储时有 ±1~3 的舍入误差，ARGB 全等口径会虚高计数）计为颜色不等
     * 的像素数（反映描边取色是否随偏移错位，期望接近 0）；maxCoreChannelDiff /
     * maxOutlineChannelDiff = 实心区/描边区旧/新两图 R/G/B 通道最大差（全局，忽略 alpha）；
     * old/newOutlinePx = fillOnly alpha=0 且对应图 alpha>0 的像素数（描边粗细口径）。
     */
    private fun compareVipStats(oldArgb: Bitmap, newArgb: Bitmap, fillOnly: Bitmap): VipStats {
        val w = minOf(oldArgb.width, newArgb.width, fillOnly.width)
        val h = minOf(oldArgb.height, newArgb.height, fillOnly.height)
        if (w <= 0 || h <= 0) return VipStats(0, 0, 0, 0, 0, 0, 0)
        val n = w * h
        val oldPx = IntArray(n)
        val newPx = IntArray(n)
        val fillPx = IntArray(n)
        oldArgb.getPixels(oldPx, 0, w, 0, 0, w, h)
        newArgb.getPixels(newPx, 0, w, 0, 0, w, h)
        fillOnly.getPixels(fillPx, 0, w, 0, 0, w, h)
        var maxAlphaDiff = 0
        var coreDiff = 0
        var outlineColorDiff = 0
        var oldOutline = 0
        var newOutline = 0
        var maxCoreDiff = 0
        var maxOutlineDiff = 0
        for (i in 0 until n) {
            val oa = (oldPx[i] ushr 24) and 0xFF
            val na = (newPx[i] ushr 24) and 0xFF
            val d = if (oa > na) oa - na else na - oa
            if (d > maxAlphaDiff) maxAlphaDiff = d
            val fa = (fillPx[i] ushr 24) and 0xFF
            if (fa == 255) {
                if (oldPx[i] != newPx[i]) coreDiff++
                val cd = maxChannelDiff(oldPx[i], newPx[i])
                if (cd > maxCoreDiff) maxCoreDiff = cd
            } else if (fa == 0) {
                if (oa > 0) oldOutline++
                if (na > 0) newOutline++
                if (oa > 0 && na > 0) {
                    val cd = maxChannelDiff(oldPx[i], newPx[i])
                    if (cd > maxOutlineDiff) maxOutlineDiff = cd
                    if (cd > 8) outlineColorDiff++
                }
            }
        }
        return VipStats(maxAlphaDiff, coreDiff, outlineColorDiff, oldOutline, newOutline, maxCoreDiff, maxOutlineDiff)
    }

    /** 两个 ARGB 像素 R/G/B 通道最大差（忽略 alpha）。 */
    private fun maxChannelDiff(px1: Int, px2: Int): Int {
        val dr = abs(((px1 shr 16) and 0xFF) - ((px2 shr 16) and 0xFF))
        val dg = abs(((px1 shr 8) and 0xFF) - ((px2 shr 8) and 0xFF))
        val db = abs((px1 and 0xFF) - (px2 and 0xFF))
        return max(dr, max(dg, db))
    }

    // ---- 真实弹幕条目（buildDualLayerEntry 烘焙的前 [REAL_MAX] 条）----

    private class RealSample(
        val idx: Int,
        val text: String,
        val oldArgb: Bitmap,
        val newArgb: Bitmap,
        /** 描边像素数相对差：abs(new - old) / max(old, 1)。 */
        val outlineDiff: Float,
    )

    private class CmpStats(
        val maxAlphaDiff: Int,
        val coreDiffPx: Int,
        val oldOutlinePx: Int,
        val newOutlinePx: Int,
    )

    private val realSamples = ArrayList<RealSample>(REAL_MAX)
    private var realFinished = false

    /**
     * 每条双层条目烘焙完成后调用：用旧画法（STROKE）另烘一张描边层，与条目自带的
     * 描边层（新画法）各配同一个填充层合成「旧」「新」两图，统计并覆盖写对比图。
     * [strokePaint]/[fillPaint] 为 CacheManager 生产 paint（此刻颜色/尺寸已是烘焙态）。
     */
    fun onDualLayerEntry(
        text: String,
        outlinePad: Float,
        baseline: Float,
        drawStrokeEnabled: Boolean,
        strokePaint: Paint,
        fillPaint: Paint,
        newStrokeBmp: Bitmap,
        fillBmp: Bitmap,
        boxWidth: Int,
        boxHeight: Int,
    ) {
        if (!BuildConfig.DEBUG || !enabledOnce) return
        if (realFinished || realSamples.size >= REAL_MAX) return
        val idx = realSamples.size
        runCatching {
            handleRealEntry(
                text, outlinePad, baseline, drawStrokeEnabled,
                strokePaint, fillPaint, newStrokeBmp, fillBmp,
                boxWidth, boxHeight, idx,
            )
        }.onFailure {
            AppLog.w(TAG, "real entry failed idx=$idx: ${it.message}")
        }
    }

    private fun handleRealEntry(
        text: String,
        outlinePad: Float,
        baseline: Float,
        drawStrokeEnabled: Boolean,
        strokePaint: Paint,
        fillPaint: Paint,
        newStrokeBmp: Bitmap,
        fillBmp: Bitmap,
        boxWidth: Int,
        boxHeight: Int,
        idx: Int,
    ) {
        // 旧画法描边层：复制生产 stroke paint，改回 STROKE + ROUND join/cap（改动前画法）。
        val oldStrokePaint = Paint(strokePaint).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
        val w = newStrokeBmp.width
        val h = newStrokeBmp.height
        val oldStrokeBmp: Bitmap? = Bitmap.createBitmap(w, h, Bitmap.Config.ALPHA_8)
        if (oldStrokeBmp != null && drawStrokeEnabled && text.isNotBlank()) {
            Canvas(oldStrokeBmp).drawText(text, outlinePad, baseline, oldStrokePaint)
        }
        val strokeColor = strokePaint.color
        val fillColor = fillPaint.color
        if (oldStrokeBmp == null) return
        // 条目位图从池里借的，可能比内容区大（宽 +512、高 +24），合成上限裁到条目实际
        // 内容尺寸，避免导出图右侧多出一大块空白。
        val oldArgb = composeArgb(oldStrokeBmp, fillBmp, strokeColor, fillColor, boxWidth, boxHeight)
        val newArgb = composeArgb(newStrokeBmp, fillBmp, strokeColor, fillColor, boxWidth, boxHeight)
        val stats = compareStats(oldArgb, newArgb, oldStrokeBmp, newStrokeBmp, fillBmp)
        oldStrokeBmp.recycle()
        logStats("idx=$idx", stats, extra = " len=${text.length}")
        // zoom 图挑选口径用相对差（绝对差会挑到最长的弹幕而不是差异最大的）。
        val relDiff = abs(stats.newOutlinePx - stats.oldOutlinePx).toFloat() / max(stats.oldOutlinePx, 1)
        realSamples += RealSample(idx, text, oldArgb, newArgb, relDiff)
        // 每追加一条就覆盖写一次（中途也能取到图）。
        val dir = exportDir
        if (dir != null) {
            exportComparison(File(dir, "stroke_cmp_real.png"), realRows(), requestedScale = 4)
        }
        if (realSamples.size >= REAL_MAX) finishReal()
    }

    private fun realRows(): List<Pair<String, Bitmap>> {
        val rows = ArrayList<Pair<String, Bitmap>>(realSamples.size * 2)
        for (sample in realSamples) {
            rows += LABEL_OLD to sample.oldArgb
            rows += LABEL_NEW to sample.newArgb
        }
        return rows
    }

    /**
     * 真实条目对比收尾：导出描边像素数相对差最大的那条的 8 倍放大图、打完成日志、
     * 回收样本位图。攒够 [REAL_MAX] 或 CacheManager MSG_RELEASE 提前结束时都会走到。
     */
    private fun finishReal() {
        if (realFinished) return
        realFinished = true
        val dir = exportDir
        val worst = realSamples.maxByOrNull { it.outlineDiff }
        if (dir != null && worst != null) {
            runCatching {
                val rows = listOf(LABEL_OLD to worst.oldArgb, LABEL_NEW to worst.newArgb)
                exportComparison(File(dir, "stroke_cmp_zoom.png"), rows, requestedScale = 8)
                AppLog.w(
                    TAG,
                    "stroke_cmp exported real=${File(dir, "stroke_cmp_real.png").absolutePath} " +
                        "zoom=${File(dir, "stroke_cmp_zoom.png").absolutePath} " +
                        "zoomIdx=${worst.idx} zoomRelDiff=%.4f".format(worst.outlineDiff)
                )
            }.onFailure {
                AppLog.w(TAG, "zoom export failed: ${it.message}")
            }
        }
        realSamples.forEach { sample ->
            sample.oldArgb.recycle()
            sample.newArgb.recycle()
        }
        realSamples.clear()
    }

    /** CacheManager MSG_RELEASE（终局释放）时收尾：不足 30 条也导出 zoom 图并回收样本。 */
    fun onCacheRelease() {
        if (!BuildConfig.DEBUG || !enabledOnce) return
        if (realSamples.isNotEmpty() && !realFinished) finishReal()
    }

    // ---- 统计与合成 ----

    private fun logStats(idxLabel: String, stats: CmpStats, extra: String = "") {
        AppLog.w(
            TAG,
            "stroke_cmp $idxLabel maxAlphaDiff=${stats.maxAlphaDiff} coreDiffPx=${stats.coreDiffPx} " +
                "oldOutlinePx=${stats.oldOutlinePx} newOutlinePx=${stats.newOutlinePx}$extra"
        )
    }

    /**
     * 交集口径统计：
     * maxAlphaDiff = 两图 alpha 最大差；coreDiffPx = 填充层 alpha=255 处两图不相等的像素数
     * （期望恒 0，实心区不该变）；old/newOutlinePx = 填充层 alpha=0 且对应描边层 alpha>0
     * 的像素数（描边粗细口径）。
     */
    private fun compareStats(
        oldArgb: Bitmap,
        newArgb: Bitmap,
        oldStrokeBmp: Bitmap,
        newStrokeBmp: Bitmap,
        fillBmp: Bitmap,
    ): CmpStats {
        val w = minOf(oldArgb.width, newArgb.width, oldStrokeBmp.width, newStrokeBmp.width, fillBmp.width)
        val h = minOf(oldArgb.height, newArgb.height, oldStrokeBmp.height, newStrokeBmp.height, fillBmp.height)
        if (w <= 0 || h <= 0) return CmpStats(0, 0, 0, 0)
        val n = w * h
        val oldPx = IntArray(n)
        val newPx = IntArray(n)
        val oldStrokePx = IntArray(n)
        val newStrokePx = IntArray(n)
        val fillPx = IntArray(n)
        oldArgb.getPixels(oldPx, 0, w, 0, 0, w, h)
        newArgb.getPixels(newPx, 0, w, 0, 0, w, h)
        oldStrokeBmp.getPixels(oldStrokePx, 0, w, 0, 0, w, h)
        newStrokeBmp.getPixels(newStrokePx, 0, w, 0, 0, w, h)
        fillBmp.getPixels(fillPx, 0, w, 0, 0, w, h)
        var maxAlphaDiff = 0
        var coreDiff = 0
        var oldOutline = 0
        var newOutline = 0
        for (i in 0 until n) {
            val oa = (oldPx[i] ushr 24) and 0xFF
            val na = (newPx[i] ushr 24) and 0xFF
            val d = if (oa > na) oa - na else na - oa
            if (d > maxAlphaDiff) maxAlphaDiff = d
            val fa = (fillPx[i] ushr 24) and 0xFF
            if (fa == 255) {
                if (oldPx[i] != newPx[i]) coreDiff++
            } else if (fa == 0) {
                if (((oldStrokePx[i] ushr 24) and 0xFF) > 0) oldOutline++
                if (((newStrokePx[i] ushr 24) and 0xFF) > 0) newOutline++
            }
        }
        return CmpStats(maxAlphaDiff, coreDiff, oldOutline, newOutline)
    }

    /**
     * 透明底合成：先描边色画描边层、再填充色画填充层（各层交集尺寸再不超过
     * [maxWidth]/[maxHeight]，与 engine 双层叠加同序）。真实条目位图从池里借、
     * 可能比内容区大，用条目 boxWidth/boxHeight 把导出图裁到实际内容尺寸。
     */
    private fun composeArgb(
        strokeBmp: Bitmap,
        fillBmp: Bitmap,
        strokeColor: Int,
        fillColor: Int,
        maxWidth: Int = Int.MAX_VALUE,
        maxHeight: Int = Int.MAX_VALUE,
    ): Bitmap {
        val w = minOf(strokeBmp.width, fillBmp.width, maxWidth)
        val h = minOf(strokeBmp.height, fillBmp.height, maxHeight)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            ?: return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)!!
        val canvas = Canvas(out)
        val paint = Paint()
        paint.color = strokeColor
        canvas.drawBitmap(strokeBmp, 0f, 0f, paint)
        paint.color = fillColor
        canvas.drawBitmap(fillBmp, 0f, 0f, paint)
        return out
    }

    // ---- 对比长图导出 ----

    /**
     * 每行 = Pair(行首标签, 弹幕 ARGB 图)。行首小字标 STROKE / OFFSETS，上行旧、下行新；
     * 背景统一横向线性渐变（深灰 #FF202020 → 浅灰 #FFD0D0D0）模拟明暗画面；
     * 最近邻放大（createScaledBitmap filter=false），倍率受 [EXPORT_MAX_BYTES] 约束逐级递减。
     */
    private fun exportComparison(file: File, rows: List<Pair<String, Bitmap>>, requestedScale: Int) {
        val raw = buildRawImage(rows) ?: return
        runCatching {
            val scale = pickScale(raw.width, raw.height, requestedScale)
            val out = if (scale <= 1) raw
            else Bitmap.createScaledBitmap(raw, raw.width * scale, raw.height * scale, false) ?: raw
            // 写文件前再确保一次父目录存在（initExportDir 已建，此处兜底）。
            val parent = file.parentFile
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                throw IllegalStateException("mkdirs failed: ${parent.absolutePath}")
            }
            FileOutputStream(file).use { stream ->
                if (!out.compress(Bitmap.CompressFormat.PNG, 100, stream)) {
                    throw IllegalStateException("compress failed: ${file.name}")
                }
            }
            if (out !== raw) out.recycle()
        }.onFailure {
            AppLog.w(TAG, "export failed ${file.name}: ${it.message}")
        }
        raw.recycle()
    }

    private fun buildRawImage(rows: List<Pair<String, Bitmap>>): Bitmap? {
        if (rows.isEmpty()) return null
        val maxRowH = rows.maxOf { it.second.height }
        val maxRowW = rows.maxOf { it.second.width }
        val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.DEFAULT_BOLD
            textSize = (maxRowH * 0.30f).coerceIn(14f, 40f)
            color = 0xFFFFFFFF.toInt()
        }
        val fm = Paint.FontMetrics()
        labelPaint.getFontMetrics(fm)
        val labelW = ceil(maxOf(labelPaint.measureText(LABEL_OLD), labelPaint.measureText(LABEL_NEW))).toInt()
        val gap = 12
        val margin = 8
        val rowGap = 6
        val w = margin + labelW + gap + maxRowW + margin
        val h = rows.sumOf { it.second.height } + rowGap * (rows.size - 1) + margin * 2
        if (w <= 0 || h <= 0) return null
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) ?: return null
        val canvas = Canvas(out)
        val bg = Paint().apply {
            shader = LinearGradient(
                0f, 0f, w.toFloat(), 0f,
                0xFF202020.toInt(), 0xFFD0D0D0.toInt(), Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bg)
        val drawPaint = Paint().apply { isFilterBitmap = false }
        var y = margin
        for ((label, bmp) in rows) {
            val labelBaseline = y + bmp.height / 2f - (fm.ascent + fm.descent) / 2f
            canvas.drawText(label, margin.toFloat(), labelBaseline, labelPaint)
            canvas.drawBitmap(bmp, (margin + labelW + gap).toFloat(), y.toFloat(), drawPaint)
            y += bmp.height + rowGap
        }
        return out
    }

    private fun pickScale(w: Int, h: Int, requested: Int): Int {
        var scale = requested.coerceAtLeast(1)
        while (scale > 1 && w.toLong() * h * scale.toLong() * scale.toLong() * 4L > EXPORT_MAX_BYTES) scale--
        return scale
    }
}
