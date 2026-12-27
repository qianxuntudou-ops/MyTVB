package com.mytvb.core.ui.image

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.widget.ImageView
import android.os.SystemClock
import androidx.annotation.DrawableRes
import androidx.collection.LruCache
import androidx.core.content.ContextCompat
import com.mytvb.MyBLBLApplication
import com.mytvb.R
import com.mytvb.core.common.cache.GlobalCacheBudget
import com.mytvb.core.common.log.AppLog
import com.mytvb.core.common.settings.AppSettingsDataStore
import com.mytvb.network.NetworkManager
import pl.droidsonroids.gif.GifDrawable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Cache
import org.koin.mp.KoinPlatform
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.WeakHashMap

object ImageLoader {

    private const val TAG = "ImageLoader"
    private const val KEY_IMAGE_QUALITY = "image_quality"
    private const val KEY_IMAGE_QUALITY_LEVEL = "imageQualityLevel"

    private val placeholder = ColorDrawable(0xFF2A2A2A.toInt())

    private val appSettings: AppSettingsDataStore get() = KoinPlatform.getKoin().get()

    @Volatile
    private var cachedImageQualityLevel: Int? = null

    @Volatile
    private var cachedDeviceDefaultQualityLevel: Int? = null
    private var imageQualityFlowStarted = false
    private val imageQualityScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val inFlight = WeakHashMap<ImageView, Job>()
    private val imageIoDispatcher = Executors.newFixedThreadPool(6).asCoroutineDispatcher()
    private val visibleImageDispatcher = Executors.newFixedThreadPool(8).asCoroutineDispatcher()
    private val fastVisibleImageDispatcher = Executors.newFixedThreadPool(6).asCoroutineDispatcher()
    private val highPriorityImageDispatcher = Executors.newFixedThreadPool(4).asCoroutineDispatcher()
    private val normalPriorityImageDispatcher = Executors.newFixedThreadPool(2).asCoroutineDispatcher()
    private val lowPriorityImageDispatcher = Executors.newFixedThreadPool(2).asCoroutineDispatcher()

    private val cache = object : LruCache<String, Bitmap>(maxCacheBytes()) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    // 独立的 OkHttpClient，不走业务 interceptor
    private val imageOkHttpClient: OkHttpClient by lazy { buildImageOkHttpClient() }

    // 前台 bind 与后台 prefetch 共用同 URL 请求，避免首屏重复下载/解码同一张封面。
    private val imageDataScope = CoroutineScope(SupervisorJob() + imageIoDispatcher)
    private val imageDataInFlight = mutableMapOf<String, InFlightImageRequest>()

    private val preheatScope = CoroutineScope(SupervisorJob() + imageIoDispatcher)
    private val preheated = java.util.concurrent.atomic.AtomicBoolean(false)

    private val fastImageOkHttpClient: OkHttpClient by lazy { buildFastImageOkHttpClient() }
    private val fastCoverPerfLock = Any()
    private var fastCoverSessionSource = ""
    private var fastCoverSessionStartMs = 0L
    private var fastCoverLoadedCount = 0
    private var fastCoverFirstLogged = false
    private var fastCoverTargetLogged = false

    enum class Priority {
        VISIBLE_HIGH,
        HIGH,
        NORMAL,
        LOW
    }

    private data class ImageData(
        val bytes: ByteArray,
        val bitmap: Bitmap?,
        val isGif: Boolean,
        val priority: Priority,
        val queueMs: Long,
        val fetchMs: Long,
        val decodeMs: Long,
        val diskCacheHit: Boolean
    )

    /** 网络取回的原始字节与磁盘缓存命中标记。 */
    data class FetchedBytes(
        val bytes: ByteArray,
        val diskCacheHit: Boolean
    )

    private data class ImageDataRequest(
        val deferred: Deferred<ImageData>,
        val priority: Priority,
        val reused: Boolean
    )

    private data class InFlightImageRequest(
        val deferred: Deferred<ImageData>,
        val priority: Priority
    )

    private data class PreDrawDeferredLoad(
        val observer: ViewTreeObserver,
        val listener: ViewTreeObserver.OnPreDrawListener
    )

    // ---------- 公开 API ----------

    fun load(
        imageView: ImageView,
        url: String?,
        placeholder: Int = 0,
        error: Int = 0,
        priority: Priority = Priority.NORMAL,
        // 解码最长边上限（px），0 = 沿用 autoDecodeMaxSide 的 720 兜底；非 B 站图源无 CDN 尺寸档位，按显示尺寸传此参数降采样
        decodeMaxSide: Int = 0,
        // 照片类不透明封面可设 true 把内存减半，带透明的图不要用
        rgb565: Boolean = false
    ) {
        val optimizedUrl = buildOptimizedCommonImageUrl(url)
        val normalizedUrl = normalizeUrl(url)
        loadInto(imageView, optimizedUrl, placeholder, error,
            fallbackUrl = if (optimizedUrl != normalizedUrl) normalizedUrl else null,
            priority = priority,
            decodeMaxSide = decodeMaxSide,
            rgb565 = rgb565
        )
    }

    fun load(
        imageView: ImageView,
        url: String?,
        placeholder: Drawable?,
        error: Drawable?,
        trimTransparent: Boolean = false,
        // 解码最长边上限（px），0 = 沿用 autoDecodeMaxSide 的 720 兜底；非 B 站图源无 CDN 尺寸档位，按显示尺寸传此参数降采样
        decodeMaxSide: Int = 0
    ) {
        val optimizedUrl = buildOptimizedCommonImageUrl(url)
        val normalizedUrl = normalizeUrl(url)
        loadIntoDrawable(imageView, optimizedUrl, placeholder, error,
            fallbackUrl = if (optimizedUrl != normalizedUrl) normalizedUrl else null,
            trimTransparent = trimTransparent,
            decodeMaxSide = decodeMaxSide
        )
    }

    fun loadCircle(
        imageView: ImageView,
        url: String?,
        placeholder: Int = 0,
        error: Int = 0,
        priority: Priority = Priority.VISIBLE_HIGH
    ) {
        val optimizedUrl = buildOptimizedAvatarUrl(url)
        val normalizedUrl = normalizeUrl(url)
        loadInto(
            imageView = imageView,
            url = optimizedUrl,
            placeholderRes = placeholder,
            errorRes = error,
            circleCrop = true,
            fallbackUrl = if (optimizedUrl != normalizedUrl) normalizedUrl else null,
            priority = priority
        )
    }

    /** 原始尺寸加载（评论图片查看器等全屏场景），不做图床尺寸后缀优化；decodeMaxSide > 0 时仅解码侧降采样。 */
    fun loadOriginal(
        imageView: ImageView,
        url: String?,
        priority: Priority = Priority.VISIBLE_HIGH,
        decodeMaxSide: Int = 0
    ) {
        loadInto(
            imageView = imageView,
            url = normalizeUrl(url),
            placeholderRes = 0,
            errorRes = 0,
            priority = priority,
            decodeMaxSide = decodeMaxSide
        )
    }

    /** 评论图片缩略图（评论面板），圆角与回复预览框一致（px10）。 */
    fun loadCommentPicture(
        imageView: ImageView,
        url: String?,
        priority: Priority = Priority.NORMAL
    ) {
        val optimizedUrl = buildOptimizedCommonImageUrl(url)
        val normalizedUrl = normalizeUrl(url)
        val radiusPx = imageView.context.resources.getDimensionPixelSize(R.dimen.px10).toFloat()
        loadInto(imageView, optimizedUrl, 0, 0,
            fallbackUrl = if (optimizedUrl != normalizedUrl) normalizedUrl else null,
            cornerRadius = radiusPx,
            priority = priority
        )
    }

    /**
     * 评论图片大图查看器：
     * - URL 按屏幕宽请求尺寸档位（GIF 除外——格式后缀会被 CDN 转成静图，保动画须原图）；
     * - 先用已缓存的列表缩略图作占位，避免白屏干等，原图到达后替换；
     * - 档位后缀异常时回退原始 URL（fallbackUrl 链路与其他 load 一致）。
     */
    fun loadCommentViewerPicture(
        imageView: ImageView,
        url: String?,
        priority: Priority = Priority.VISIBLE_HIGH
    ) {
        val normalizedUrl = normalizeUrl(url)
        val optimizedUrl = buildOptimizedViewerImageUrl(imageView, normalizedUrl)
        val thumb = peekCommentPicture(url)
        if (thumb != null) {
            // 用 setImageDrawable 而非 setImageBitmap：查看器的 setImageBitmap 会用 bitmap
            // 自身宽高覆盖布局 ratio，_1c 方图占位会把原图比例的布局拉成 1:1 再弹回。
            imageView.setImageDrawable(BitmapDrawable(imageView.resources, thumb))
        }
        loadInto(
            imageView = imageView,
            url = optimizedUrl,
            placeholderRes = 0,
            errorRes = 0,
            fallbackUrl = if (optimizedUrl != normalizedUrl) normalizedUrl else null,
            priority = priority,
            keepCurrentDrawable = thumb != null
        )
    }

    /**
     * 评论图片缩略图的内存缓存查询（与 [loadCommentPicture] 同 key，绝不触发网络）：
     * 大图查看器用它先显低清占位。
     */
    fun peekCommentPicture(url: String?): Bitmap? {
        val optimizedUrl = buildOptimizedCommonImageUrl(url)
        if (optimizedUrl.isBlank()) return null
        return cache.get(optimizedUrl)
    }

    /**
     * 网络取图字节（64MB 磁盘缓存 + B 站 CDN host 容错，不解码、不进 bitmap 内存缓存）：
     * 供表情等自解码场景复用图片磁盘缓存，必须在工作线程调用。
     */
    fun fetchImageBytes(url: String): FetchedBytes = fetchBytes(url)

    fun loadDrawableRes(
        imageView: ImageView,
        @DrawableRes resId: Int,
        circleCrop: Boolean = false
    ) {
        val ctx = imageView.context
        if (ctx is Activity && ctx.isDestroyed) return

        // GIF 资源：用 GifDrawable 解码并自动播放
        val gifDrawable = runCatching { GifDrawable(ctx.resources, resId) }.getOrNull()
        if (gifDrawable != null) {
            gifDrawable.start()
            imageView.setImageDrawable(gifDrawable)
            return
        }

        // 非静态资源
        val drawable = ContextCompat.getDrawable(ctx, resId)
        if (drawable == null) {
            imageView.setImageResource(resId)
            return
        }

        if (circleCrop && drawable is BitmapDrawable) {
            imageView.setImageBitmap(circleCrop(drawable.bitmap))
        } else {
            imageView.setImageDrawable(drawable)
        }
    }

    fun clear(imageView: ImageView) {
        inFlight.remove(imageView)?.cancel()
        clearAttachDeferredLoad(imageView)
        clearPreDrawDeferredLoad(imageView)
        imageView.setTag(R.id.tag_image_loader_url, null)
        imageView.setImageDrawable(null)
    }

    fun loadBitmap(
        context: Context,
        url: String,
        applyBilibiliHeaders: Boolean = true,
        // 只用于不透明图（雪碧图 jpg）：RGB_565 省一半内存；挂件等带透明 PNG 保持默认 ARGB_8888
        rgb565: Boolean = false,
        // 解码最长边上限（px），0 = 不采样。雪碧图按原始像素坐标裁帧必须 0（采样会让坐标错位）；
        // 头像挂件等只整图显示的场景可按显示尺寸传值降采样
        decodeMaxSide: Int = 0,
        onSuccess: (Bitmap) -> Unit,
        onFailed: () -> Unit = {}
    ): SimpleDisposable {
        val job = scope.launch {
            try {
                val fetched = withContext(imageIoDispatcher) { fetchBytes(url) }
                val bytes = fetched.bytes
                val bmp = withContext(Dispatchers.Default) {
                    decodeBitmap(bytes, url, rgb565 = rgb565, targetMaxSide = decodeMaxSide)
                }
                if (bmp != null) {
                    cache.put(url, bmp)
                    onSuccess(bmp)
                } else {
                    onFailed()
                }
            } catch (t: Throwable) {
                // 协程正常取消（滑动 seek 时丢弃旧请求）不是失败，不打日志、不回调。
                // 与 loadInto/loadFastVideoCoverInto 的 CancellationException 短路保持一致。
                if (t is CancellationException) throw t
                AppLog.w(TAG, "loadBitmap failed url=${url.takeLast(50)}", t)
                onFailed()
            }
        }
        return SimpleDisposable(job)
    }

    fun loadCenterCrop(
        imageView: ImageView,
        url: String?,
        placeholder: Int = 0,
        error: Int = 0
    ) {
        load(imageView, url, placeholder, error)
    }

    /**
     * 通栏横幅图（如用户空间头图）：显示宽度接近屏宽，走通用优化链会被压成
     * 480/960 方图再拉伸，模糊严重。这里按屏幕宽度请求等比大图，CDN 不放大小图。
     */
    fun loadWideBanner(
        imageView: ImageView,
        url: String?,
        placeholder: Int = 0,
        error: Int = 0,
        priority: Priority = Priority.NORMAL
    ) {
        val optimizedUrl = buildOptimizedWideBannerUrl(imageView, url)
        val normalizedUrl = normalizeUrl(url)
        loadInto(imageView, optimizedUrl, placeholder, error,
            fallbackUrl = if (optimizedUrl != normalizedUrl) normalizedUrl else null,
            priority = priority
        )
    }

    fun loadSmallSquare(
        imageView: ImageView,
        url: String?,
        placeholder: Int = 0,
        error: Int = 0,
        priority: Priority = Priority.LOW
    ) {
        val optimizedUrl = buildOptimizedSmallSquareImageUrl(url)
        val normalizedUrl = normalizeUrl(url)
        loadInto(
            imageView = imageView,
            url = optimizedUrl,
            placeholderRes = placeholder,
            errorRes = error,
            fallbackUrl = if (optimizedUrl != normalizedUrl) normalizedUrl else null,
            priority = priority
        )
    }

    /** 电台台标等非 B 站源的小方图:显示尺寸约 176px,原图 600×600 / 400×400 全尺寸解码会把内存缓存占满,
     *  这里解码最长边兜底 320(600→300、400→200)。台标多为带透明的 PNG,所以不用 RGB_565。
     *  图源(radio.cn / qtfm.cn)服务器不给缓存头,额外走 filesDir 专属磁盘持久缓存,免每次回源拉图。 */
    fun loadStationLogo(
        imageView: ImageView,
        url: String?,
        placeholder: Int = 0,
        error: Int = 0,
        priority: Priority = Priority.NORMAL
    ) {
        val (optimizedUrl, fallbackUrl, cacheFile) = stationLogoTargets(url)
        loadInto(
            imageView = imageView,
            url = optimizedUrl,
            placeholderRes = placeholder,
            errorRes = error,
            fallbackUrl = fallbackUrl,
            priority = priority,
            decodeMaxSide = 320,
            logoDiskCacheFile = cacheFile
        )
    }

    /** Drawable 占位版台标入口(CCTV 直播频道台标):显示参数与磁盘缓存行为同 res 版,
     *  额外支持 trimTransparent / decodeMaxSide;与电台台标共用 radio_station_logos 持久缓存。 */
    fun loadStationLogo(
        imageView: ImageView,
        url: String?,
        placeholder: Drawable?,
        error: Drawable?,
        priority: Priority = Priority.NORMAL,
        trimTransparent: Boolean = false,
        decodeMaxSide: Int = 320
    ) {
        val (optimizedUrl, fallbackUrl, cacheFile) = stationLogoTargets(url)
        loadIntoDrawable(
            imageView = imageView,
            url = optimizedUrl,
            placeholderDrawable = placeholder,
            errorDrawable = error,
            fallbackUrl = fallbackUrl,
            priority = priority,
            trimTransparent = trimTransparent,
            decodeMaxSide = decodeMaxSide,
            logoDiskCacheFile = cacheFile
        )
    }

    /** 两版 loadStationLogo 的公共前置:URL 优化/归一化 + fallback 判定 + 按归一化 URL 算磁盘缓存文件。 */
    private fun stationLogoTargets(url: String?): Triple<String, String?, File> {
        val optimizedUrl = buildOptimizedCommonImageUrl(url)
        val normalizedUrl = normalizeUrl(url)
        return Triple(
            optimizedUrl,
            if (optimizedUrl != normalizedUrl) normalizedUrl else null,
            stationLogoCacheFile(normalizedUrl)
        )
    }

    fun loadVideoCover(
        imageView: ImageView,
        url: String?,
        placeholder: Int = R.drawable.default_video,
        error: Int = R.drawable.default_video,
        priority: Priority = Priority.VISIBLE_HIGH,
        deferUntilPreDraw: Boolean = false,
        onPortraitDetected: ((Boolean) -> Unit)? = null
    ) {
        val optimizedUrl = buildOptimizedVideoCoverUrl(url)
        val normalizedUrl = normalizeUrl(url)
        loadInto(imageView, optimizedUrl, placeholder, error,
            fallbackUrl = if (optimizedUrl != normalizedUrl) normalizedUrl else null,
            priority = priority,
            deferUntilPreDraw = deferUntilPreDraw,
            rgb565 = true,
            onSuccess = { bmp ->
                if (onPortraitDetected != null) {
                    onPortraitDetected(bmp.height > bmp.width)
                }
            }
        )
    }

    fun loadSeriesCover(
        imageView: ImageView,
        url: String?,
        placeholder: Int = R.drawable.default_video,
        error: Int = R.drawable.default_video,
        priority: Priority = Priority.LOW,
        // 解码最长边上限（px），0 = 沿用兜底
        decodeMaxSide: Int = 0
    ) {
        val optimizedUrl = buildOptimizedSeriesCoverUrl(url)
        val normalizedUrl = normalizeUrl(url)
        val radiusPx = imageView.context.resources.getDimensionPixelSize(R.dimen.px15).toFloat()
        loadInto(imageView, optimizedUrl, placeholder, error,
            fallbackUrl = if (optimizedUrl != normalizedUrl) normalizedUrl else null,
            cornerRadius = radiusPx,
            priority = priority,
            rgb565 = true,
            decodeMaxSide = decodeMaxSide
        )
    }

    fun loadFastVideoCover(
        imageView: ImageView,
        url: String?,
        placeholder: Int = R.drawable.default_video,
        error: Int = R.drawable.default_video,
        source: String = "video",
        slot: Int = -1,
        targetCount: Int = 8,
        onPortraitDetected: ((Boolean) -> Unit)? = null
    ) {
        val optimizedUrl = buildOptimizedVideoCoverUrl(url)
        val normalizedUrl = normalizeUrl(url)
        loadFastVideoCoverInto(
            imageView = imageView,
            url = optimizedUrl,
            placeholderRes = placeholder,
            errorRes = error,
            fallbackUrl = if (optimizedUrl != normalizedUrl) normalizedUrl else null,
            source = source,
            slot = slot,
            targetCount = targetCount,
            rgb565 = true,
            onSuccess = { bmp ->
                if (onPortraitDetected != null) {
                    onPortraitDetected(bmp.height > bmp.width)
                }
            }
        )
    }

    fun loadFastAvatar(
        imageView: ImageView,
        url: String?,
        placeholder: Int = R.drawable.default_avatar,
        error: Int = R.drawable.default_avatar,
        source: String = "avatar",
        slot: Int = -1,
        targetCount: Int = 8
    ) {
        val optimizedUrl = buildFastAvatarUrl(url)
        val normalizedUrl = normalizeUrl(url)
        loadFastVideoCoverInto(
            imageView = imageView,
            url = optimizedUrl,
            placeholderRes = placeholder,
            errorRes = error,
            fallbackUrl = if (optimizedUrl != normalizedUrl) normalizedUrl else null,
            source = source,
            slot = slot,
            targetCount = targetCount
        )
    }

    fun loadWithListener(
        imageView: ImageView,
        url: String?,
        onLoadSuccess: () -> Unit = {},
        onLoadFailed: () -> Unit = {}
    ) {
        val optimizedUrl = buildOptimizedCommonImageUrl(url)
        loadInto(imageView, optimizedUrl, 0, 0,
            onSuccess = { onLoadSuccess() },
            onError = { onLoadFailed() }
        )
    }

    fun clearMemory(context: Context) {
        cache.evictAll()
    }

    fun clearDiskCache(context: Context) {
        runCatching { imageOkHttpClient.cache?.evictAll() }
            .onFailure { AppLog.w(TAG, "clearDiskCache failed", it) }
    }

    fun prefetchVideoCovers(context: Context, urls: List<String?>) {
        if (urls.isEmpty()) return
        val finalUrls = urls.asSequence()
            .mapNotNull { it?.takeIf { u -> u.isNotBlank() } }
            .distinct()
            .map { buildVideoCoverUrl(it) }
            .filter { it.isNotBlank() }
            .toList()
        finalUrls.forEach { prefetch(it, rgb565 = true) }
    }

    fun prefetchSeriesCovers(context: Context, urls: List<String?>) {
        if (urls.isEmpty()) return
        val finalUrls = urls.asSequence()
            .mapNotNull { it?.takeIf { u -> u.isNotBlank() } }
            .distinct()
            .map { buildSeriesCoverUrl(it) }
            .filter { it.isNotBlank() }
            .toList()
        finalUrls.forEach { prefetch(it, rgb565 = true) }
    }

    fun invalidateImageQualityCache() {
        cachedImageQualityLevel = null
    }

    fun prewarm() {
        prewarmSettings()
        prewarmCdn()
    }

    fun prewarmSettings() {
        resolveImageQualityLevel()
    }

    fun prewarmCdn() {
        preheatCdnHosts()
    }

    /**
     * 并发 HEAD 请求预热图片 CDN：触发 DNS + TCP + TLS 握手，
     * 连接放入 ConnectionPool，首屏图片请求 0 RTT 复用。
     */
    private fun preheatCdnHosts() {
        if (!preheated.compareAndSet(false, true)) return
        val hosts = listOf(
            "https://i0.hdslb.com/",
            "https://i1.hdslb.com/",
            "https://i2.hdslb.com/"
        )
        hosts.forEach { url ->
            preheatScope.launch {
                runCatching {
                    val request = Request.Builder().url(url).head().build()
                    imageOkHttpClient.newCall(request).execute().use { /* discard */ }
                }.onFailure {
                    AppLog.w(TAG, "CDN preheat failed: $url ${it.message}")
                }
                AppLog.i(TAG, "CDN preheat done: $url")
            }
        }
    }

    fun buildVideoCoverUrl(url: String?): String {
        val normalized = normalizeUrl(url)
        if (!isBilibiliImageUrl(normalized)) return normalized
        val suffix = when (resolveImageQualityLevel()) {
            0 -> "@240w_135h_1c.webp"
            2 -> "@672w_378h_1c.webp"
            else -> "@480w_270h_1c.webp"
        }
        return appendImageSuffix(normalized, suffix)
    }

    fun buildSeriesCoverUrl(url: String?): String {
        val normalized = normalizeUrl(url)
        if (!isBilibiliImageUrl(normalized)) return normalized
        val suffix = when (resolveImageQualityLevel()) {
            0 -> "@160w_213h_1c.webp"
            2 -> "@466w_622h_1c.webp"
            else -> "@320w_426h_1c.webp"
        }
        return appendImageSuffix(normalized, suffix)
    }

    private fun isGifBytes(bytes: ByteArray): Boolean {
        return bytes.size >= 6 &&
            bytes[0] == 'G'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte()
    }

    // ---------- 内部实现 ----------

    private fun loadInto(
        imageView: ImageView,
        url: String,
        placeholderRes: Int,
        errorRes: Int,
        circleCrop: Boolean = false,
        cornerRadius: Float = 0f,
        fallbackUrl: String? = null,
        priority: Priority = Priority.NORMAL,
        onSuccess: ((Bitmap) -> Unit)? = null,
        onError: (() -> Unit)? = null,
        deferUntilPreDraw: Boolean = false,
        keepCurrentDrawable: Boolean = false,
        // RGB_565 只用于不透明封面（视频封面 / 系列竖封），省一半位图内存；
        // 头像、表情、弹幕、评论图等可能带透明的入口保持默认 ARGB_8888。
        rgb565: Boolean = false,
        // 解码最长边兜底：>0 时按 2 的幂降采样（如台标显示约 176px，原图 600×600 不必全尺寸解码）；
        // 0 表示沿用 autoDecodeMaxSide 的结果。
        decodeMaxSide: Int = 0,
        // 台标磁盘持久缓存文件：非 null 时 loadImageData 先读该文件，未命中网络回源后回写（仅台标入口传）
        logoDiskCacheFile: File? = null
    ) {
        val ctx = imageView.context
        if (ctx is Activity && ctx.isDestroyed) return

        // 圆角走 view outline 裁剪（屏幕像素口径），不画进 bitmap：见 applyCoverCornerClip
        applyCoverCornerClip(imageView, cornerRadius)

        // URL 为空：清空
        if (url.isBlank()) {
            inFlight.remove(imageView)?.cancel()
            clearAttachDeferredLoad(imageView)
            clearPreDrawDeferredLoad(imageView)
            imageView.setTag(R.id.tag_image_loader_url, null)
            if (placeholderRes != 0) imageView.setImageResource(placeholderRes)
            else imageView.setImageDrawable(placeholder)
            return
        }

        // 同 URL 防复写
        val lastUrl = imageView.getTag(R.id.tag_image_loader_url) as? String
        if (lastUrl == url) {
            val job = inFlight[imageView]
            if (job != null && job.isActive) return
        } else {
            imageView.setTag(R.id.tag_image_loader_url, url)
            inFlight.remove(imageView)?.cancel()
            clearAttachDeferredLoad(imageView)
            clearPreDrawDeferredLoad(imageView)
        }

        transformCacheKey(url, circleCrop)?.let { key ->
            val transformedCached = cache.get(key)
            if (transformedCached != null) {
                AppLog.i(TAG) { "cover transform memory hit url=${url.takeLast(50)}" }
                imageView.setImageBitmap(transformedCached)
                onSuccess?.invoke(transformedCached)
                return
            }
        }

        // 内存缓存命中
        val cached = cache.get(url)
        if (cached != null) {
            AppLog.i(TAG) { "cover memory hit url=${url.takeLast(50)}" }
            imageView.setImageBitmap(applyTransform(url, cached, circleCrop))
            onSuccess?.invoke(cached)
            return
        }

        // 设占位图（keepCurrentDrawable：调用方已塞好低清占位，如大图查看器先显缩略图）
        if (keepCurrentDrawable && imageView.drawable != null) {
            // 保留当前 drawable，不覆盖
        } else if (placeholderRes != 0) {
            imageView.setImageResource(placeholderRes)
        } else if (imageView.drawable !== placeholder) {
            imageView.setImageDrawable(placeholder)
        }

        if (!imageView.isAttachedToWindow) {
            deferLoadUntilAttached(imageView, url) {
                loadInto(
                    imageView = imageView,
                    url = url,
                    placeholderRes = placeholderRes,
                    errorRes = errorRes,
                    circleCrop = circleCrop,
                    cornerRadius = cornerRadius,
                    fallbackUrl = fallbackUrl,
                    priority = priority,
                    onSuccess = onSuccess,
                    onError = onError,
                    deferUntilPreDraw = deferUntilPreDraw,
                    keepCurrentDrawable = keepCurrentDrawable,
                    rgb565 = rgb565,
                    decodeMaxSide = decodeMaxSide,
                    logoDiskCacheFile = logoDiskCacheFile
                )
            }
            return
        }

        if (deferUntilPreDraw && (priority == Priority.NORMAL || priority == Priority.LOW)) {
            deferLoadUntilPreDraw(imageView, url) {
                loadInto(
                    imageView = imageView,
                    url = url,
                    placeholderRes = placeholderRes,
                    errorRes = errorRes,
                    circleCrop = circleCrop,
                    cornerRadius = cornerRadius,
                    fallbackUrl = fallbackUrl,
                    priority = priority,
                    onSuccess = onSuccess,
                    onError = onError,
                    deferUntilPreDraw = false,
                    keepCurrentDrawable = keepCurrentDrawable,
                    rgb565 = rgb565,
                    decodeMaxSide = decodeMaxSide,
                    logoDiskCacheFile = logoDiskCacheFile
                )
            }
            return
        }

        val startMs = SystemClock.elapsedRealtime()
        val job = scope.launch {
            try {
                val request = loadImageData(url, priority, rgb565, decodeMaxSide, logoDiskCacheFile)
                val awaitStartMs = SystemClock.elapsedRealtime()
                val data = request.deferred.await()
                val awaitMs = SystemClock.elapsedRealtime() - awaitStartMs
                val bytes = data.bytes
                val fetchMs = data.fetchMs
                if (data.isGif) {
                    if ((imageView.getTag(R.id.tag_image_loader_url) as? String) == url) {
                        val gifDrawable = withContext(imageIoDispatcher) {
                            GifDrawable(bytes).also { it.start() }
                        }
                        imageView.setImageDrawable(gifDrawable)
                    }
                    AppLog.i(TAG) { "gif loaded: elapsed=${SystemClock.elapsedRealtime() - startMs}ms await=${awaitMs}ms queue=${data.queueMs}ms fetch=${fetchMs}ms priority=${data.priority} diskCache=${data.diskCacheHit} bytes=${bytes.size} url=${url.takeLast(50)}" }
                } else {
                    val bmp = data.bitmap
                    val decodeMs = data.decodeMs
                    if (bmp != null) {
                        cache.put(url, bmp)
                        var applyMs = 0L
                        if ((imageView.getTag(R.id.tag_image_loader_url) as? String) == url) {
                            val applyStartMs = SystemClock.elapsedRealtime()
                            imageView.setImageBitmap(applyTransform(url, bmp, circleCrop))
                            applyMs = SystemClock.elapsedRealtime() - applyStartMs
                        }
                        AppLog.i(TAG) { "cover loaded: elapsed=${SystemClock.elapsedRealtime() - startMs}ms await=${awaitMs}ms queue=${data.queueMs}ms fetch=${fetchMs}ms decode=${decodeMs}ms apply=${applyMs}ms priority=${data.priority} shared=${request.reused} diskCache=${data.diskCacheHit} bytes=${bytes.size} url=${url.takeLast(50)}" }
                        onSuccess?.invoke(bmp)
                    } else {
                        AppLog.w(TAG) { "cover decode null: elapsed=${SystemClock.elapsedRealtime() - startMs}ms queue=${data.queueMs}ms fetch=${fetchMs}ms decode=${decodeMs}ms priority=${data.priority} diskCache=${data.diskCacheHit} url=${url.takeLast(50)}" }
                        handleLoadError(imageView, url, errorRes, fallbackUrl, circleCrop, cornerRadius, priority, onSuccess, onError, rgb565, decodeMaxSide, logoDiskCacheFile)
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) {
                    return@launch
                }
                val elapsed = SystemClock.elapsedRealtime() - startMs
                AppLog.w(TAG, "cover error: elapsed=${elapsed}ms url=${url.takeLast(50)}", t)
                handleLoadError(imageView, url, errorRes, fallbackUrl, circleCrop, cornerRadius, priority, onSuccess, onError, rgb565, decodeMaxSide, logoDiskCacheFile)
            }
        }
        inFlight[imageView] = job
    }

    private fun loadFastVideoCoverInto(
        imageView: ImageView,
        url: String,
        placeholderRes: Int,
        errorRes: Int,
        fallbackUrl: String?,
        source: String,
        slot: Int,
        targetCount: Int,
        onSuccess: ((Bitmap) -> Unit)? = null,
        retriedFallback: Boolean = false,
        // RGB_565 只用于不透明封面（loadFastVideoCover）；loadFastAvatar 走默认 ARGB_8888。
        rgb565: Boolean = false
    ) {
        val ctx = imageView.context
        if (ctx is Activity && ctx.isDestroyed) return

        if (url.isBlank()) {
            inFlight.remove(imageView)?.cancel()
            clearAttachDeferredLoad(imageView)
            clearPreDrawDeferredLoad(imageView)
            imageView.setTag(R.id.tag_image_loader_url, null)
            if (placeholderRes != 0) imageView.setImageResource(placeholderRes)
            else imageView.setImageDrawable(placeholder)
            return
        }

        val lastUrl = imageView.getTag(R.id.tag_image_loader_url) as? String
        if (lastUrl == url) {
            val job = inFlight[imageView]
            if (job != null && job.isActive) return
        } else {
            imageView.setTag(R.id.tag_image_loader_url, url)
            inFlight.remove(imageView)?.cancel()
            clearAttachDeferredLoad(imageView)
            clearPreDrawDeferredLoad(imageView)
        }

        if (slot == 0 && !retriedFallback) {
            startFastCoverPerfSession(source)
        }

        cache.get(url)?.let { cached ->
            imageView.setImageBitmap(cached)
            onSuccess?.invoke(cached)
            recordFastCoverLoaded(source, slot, targetCount, cacheHit = true)
            return
        }

        if (placeholderRes != 0) imageView.setImageResource(placeholderRes)
        else if (imageView.drawable !== placeholder) imageView.setImageDrawable(placeholder)

        if (!imageView.isAttachedToWindow) {
            deferLoadUntilAttached(imageView, url) {
                loadFastVideoCoverInto(
                    imageView = imageView,
                    url = url,
                    placeholderRes = placeholderRes,
                    errorRes = errorRes,
                    fallbackUrl = fallbackUrl,
                    source = source,
                    slot = slot,
                    targetCount = targetCount,
                    onSuccess = onSuccess,
                    retriedFallback = retriedFallback,
                    rgb565 = rgb565
                )
            }
            return
        }

        val startMs = SystemClock.elapsedRealtime()
        val job = scope.launch {
            try {
                val fetchStartMs = SystemClock.elapsedRealtime()
                val bytes = withContext(fastVisibleImageDispatcher) { fetchBytesFast(url) }
                val fetchMs = SystemClock.elapsedRealtime() - fetchStartMs
                val decodeStartMs = SystemClock.elapsedRealtime()
                val bmp = withContext(Dispatchers.Default) {
                    decodeBitmap(bytes, url, rgb565, autoDecodeMaxSide(url))
                }
                val decodeMs = SystemClock.elapsedRealtime() - decodeStartMs
                if (bmp != null) {
                    cache.put(url, bmp)
                    var applyMs = 0L
                    var applied = false
                    if ((imageView.getTag(R.id.tag_image_loader_url) as? String) == url) {
                        val applyStartMs = SystemClock.elapsedRealtime()
                        imageView.setImageBitmap(bmp)
                        applyMs = SystemClock.elapsedRealtime() - applyStartMs
                        applied = true
                    }
                    AppLog.i(TAG) {
                        "fast cover loaded: elapsed=${SystemClock.elapsedRealtime() - startMs}ms fetch=${fetchMs}ms decode=${decodeMs}ms apply=${applyMs}ms source=$source slot=$slot bytes=${bytes.size} url=${url.takeLast(50)}"
                    }
                    if (applied) {
                        onSuccess?.invoke(bmp)
                        recordFastCoverLoaded(source, slot, targetCount, cacheHit = false)
                    }
                } else if (fallbackUrl != null && !retriedFallback) {
                    loadFastVideoCoverInto(
                        imageView = imageView,
                        url = fallbackUrl,
                        placeholderRes = errorRes,
                        errorRes = errorRes,
                        fallbackUrl = null,
                        source = source,
                        slot = slot,
                        targetCount = targetCount,
                        onSuccess = onSuccess,
                        retriedFallback = true,
                        rgb565 = rgb565
                    )
                } else {
                    if ((imageView.getTag(R.id.tag_image_loader_url) as? String) == url) {
                        if (errorRes != 0) imageView.setImageResource(errorRes)
                    }
                    AppLog.w(TAG) { "fast cover decode null: elapsed=${SystemClock.elapsedRealtime() - startMs}ms source=$source slot=$slot url=${url.takeLast(50)}" }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) {
                    return@launch
                }
                if (fallbackUrl != null && !retriedFallback) {
                    loadFastVideoCoverInto(
                        imageView = imageView,
                        url = fallbackUrl,
                        placeholderRes = errorRes,
                        errorRes = errorRes,
                        fallbackUrl = null,
                        source = source,
                        slot = slot,
                        targetCount = targetCount,
                        onSuccess = onSuccess,
                        retriedFallback = true,
                        rgb565 = rgb565
                    )
                } else {
                    if ((imageView.getTag(R.id.tag_image_loader_url) as? String) == url) {
                        if (errorRes != 0) imageView.setImageResource(errorRes)
                    }
                    AppLog.w(TAG, "fast cover error: elapsed=${SystemClock.elapsedRealtime() - startMs}ms source=$source slot=$slot url=${url.takeLast(50)}", t)
                }
            }
        }
        inFlight[imageView] = job
    }

    private fun loadIntoDrawable(
        imageView: ImageView,
        url: String,
        placeholderDrawable: Drawable?,
        errorDrawable: Drawable?,
        fallbackUrl: String? = null,
        priority: Priority = Priority.NORMAL,
        trimTransparent: Boolean = false,
        // 解码最长边上限（px），0 = 沿用 autoDecodeMaxSide 的 720 兜底
        decodeMaxSide: Int = 0,
        // 台标磁盘持久缓存文件：非 null 时 loadImageData 先读该文件，未命中网络回源后回写（仅台标入口传）
        logoDiskCacheFile: File? = null
    ) {
        val ctx = imageView.context
        if (ctx is Activity && ctx.isDestroyed) return

        if (url.isBlank()) {
            inFlight.remove(imageView)?.cancel()
            clearAttachDeferredLoad(imageView)
            clearPreDrawDeferredLoad(imageView)
            imageView.setTag(R.id.tag_image_loader_url, null)
            imageView.setImageDrawable(placeholderDrawable ?: placeholder)
            return
        }

        val lastUrl = imageView.getTag(R.id.tag_image_loader_url) as? String
        if (lastUrl == url) {
            val job = inFlight[imageView]
            if (job != null && job.isActive) return
        } else {
            imageView.setTag(R.id.tag_image_loader_url, url)
            inFlight.remove(imageView)?.cancel()
            clearAttachDeferredLoad(imageView)
            clearPreDrawDeferredLoad(imageView)
        }

        val cached = cache.get(url)
        if (cached != null) {
            imageView.setImageBitmap(cached)
            return
        }

        imageView.setImageDrawable(placeholderDrawable ?: placeholder)

        if (!imageView.isAttachedToWindow) {
            deferLoadUntilAttached(imageView, url) {
                loadIntoDrawable(imageView, url, placeholderDrawable, errorDrawable, fallbackUrl, priority, trimTransparent, decodeMaxSide, logoDiskCacheFile)
            }
            return
        }

        val job = scope.launch {
            try {
                val data = loadImageData(url, priority, decodeMaxSide = decodeMaxSide, logoDiskCacheFile = logoDiskCacheFile).deferred.await()
                val bytes = data.bytes
                if (data.isGif) {
                    if ((imageView.getTag(R.id.tag_image_loader_url) as? String) == url) {
                        val gifDrawable = withContext(imageIoDispatcher) {
                            GifDrawable(bytes).also { it.start() }
                        }
                        imageView.setImageDrawable(gifDrawable)
                    }
                } else {
                    val bmp = withContext(imageIoDispatcher) {
                        if (trimTransparent) data.bitmap?.trimTransparentPadding() else data.bitmap
                    }
                    if (bmp != null) {
                        cache.put(url, bmp)
                        if ((imageView.getTag(R.id.tag_image_loader_url) as? String) == url) {
                            imageView.setImageBitmap(bmp)
                        }
                    } else if (fallbackUrl != null) {
                        loadIntoDrawable(imageView, fallbackUrl, placeholderDrawable, errorDrawable, priority = priority, trimTransparent = trimTransparent, decodeMaxSide = decodeMaxSide, logoDiskCacheFile = logoDiskCacheFile)
                    } else {
                        if ((imageView.getTag(R.id.tag_image_loader_url) as? String) == url) {
                            imageView.setImageDrawable(errorDrawable)
                        }
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) {
                    return@launch
                }
                AppLog.w(TAG, "load failed url=${url.takeLast(50)}", t)
                if (fallbackUrl != null) {
                    loadIntoDrawable(imageView, fallbackUrl, placeholderDrawable, errorDrawable, priority = priority, trimTransparent = trimTransparent, decodeMaxSide = decodeMaxSide, logoDiskCacheFile = logoDiskCacheFile)
                } else if ((imageView.getTag(R.id.tag_image_loader_url) as? String) == url) {
                    imageView.setImageDrawable(errorDrawable)
                }
            }
        }
        inFlight[imageView] = job
    }

    /**
     * 裁掉四周的纯透明边。台标源图（logos 仓库）画布比例/留白不一：固定 2:1 容器
     * fitCenter 下，留白大的省台标显小、字形小到看不清；裁边后字形满幅显示，
     * 本就满幅的央视标（180x90 顶格）是 no-op。全透明时返回原图；
     * RGB_565 等无有效 alpha 的图整图命中 → 满幅 → no-op。
     */
    private fun Bitmap.trimTransparentPadding(): Bitmap {
        val w = width
        val h = height
        if (w <= 2 || h <= 2) return this
        val pixels = IntArray(w * h)
        getPixels(pixels, 0, w, 0, 0, w, h)
        var left = w
        var top = h
        var right = -1
        var bottom = -1
        // 阈值 8：忽略抗锯齿/淡阴影级别的近透明噪点
        val alphaThreshold = 8
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                if ((pixels[row + x] ushr 24) > alphaThreshold) {
                    if (x < left) left = x
                    if (x > right) right = x
                    if (y < top) top = y
                    if (y > bottom) bottom = y
                }
            }
        }
        if (right < left || bottom < top) return this
        if (left == 0 && top == 0 && right == w - 1 && bottom == h - 1) return this
        return Bitmap.createBitmap(this, left, top, right - left + 1, bottom - top + 1)
    }

    private fun handleLoadError(
        imageView: ImageView,
        url: String,
        errorRes: Int,
        fallbackUrl: String?,
        circleCrop: Boolean,
        cornerRadius: Float,
        priority: Priority,
        onSuccess: ((Bitmap) -> Unit)?,
        onError: (() -> Unit)?,
        rgb565: Boolean = false,
        decodeMaxSide: Int = 0,
        logoDiskCacheFile: File? = null
    ) {
        if (fallbackUrl != null) {
            loadInto(imageView, fallbackUrl, errorRes, errorRes,
                circleCrop = circleCrop,
                cornerRadius = cornerRadius,
                priority = priority,
                onSuccess = onSuccess,
                onError = onError,
                rgb565 = rgb565,
                decodeMaxSide = decodeMaxSide,
                logoDiskCacheFile = logoDiskCacheFile
            )
        } else {
            if ((imageView.getTag(R.id.tag_image_loader_url) as? String) == url) {
                if (errorRes != 0) imageView.setImageResource(errorRes)
            }
            onError?.invoke()
        }
    }

    private fun deferLoadUntilAttached(
        imageView: ImageView,
        url: String,
        startLoad: () -> Unit
    ) {
        val listener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                clearAttachDeferredLoad(imageView)
                if ((imageView.getTag(R.id.tag_image_loader_url) as? String) == url) {
                    startLoad()
                }
            }

            override fun onViewDetachedFromWindow(v: View) = Unit
        }
        imageView.setTag(R.id.tag_image_loader_attach_listener, listener)
        imageView.addOnAttachStateChangeListener(listener)
    }

    private fun clearAttachDeferredLoad(imageView: ImageView) {
        val listener = imageView.getTag(R.id.tag_image_loader_attach_listener) as? View.OnAttachStateChangeListener
        if (listener != null) {
            imageView.removeOnAttachStateChangeListener(listener)
            imageView.setTag(R.id.tag_image_loader_attach_listener, null)
        }
    }

    private fun deferLoadUntilPreDraw(
        imageView: ImageView,
        url: String,
        startLoad: () -> Unit
    ) {
        clearPreDrawDeferredLoad(imageView)
        val observer = imageView.viewTreeObserver
        if (!observer.isAlive) {
            imageView.post {
                if ((imageView.getTag(R.id.tag_image_loader_url) as? String) == url) {
                    startLoad()
                }
            }
            return
        }
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                clearPreDrawDeferredLoad(imageView)
                if ((imageView.getTag(R.id.tag_image_loader_url) as? String) == url) {
                    imageView.post {
                        if ((imageView.getTag(R.id.tag_image_loader_url) as? String) == url) {
                            AppLog.i(TAG, "cover deferred_start after_pre_draw url=${url.takeLast(50)}")
                            startLoad()
                        }
                    }
                }
                return true
            }
        }
        imageView.setTag(R.id.tag_image_loader_predraw_listener, PreDrawDeferredLoad(observer, listener))
        observer.addOnPreDrawListener(listener)
    }

    private fun clearPreDrawDeferredLoad(imageView: ImageView) {
        val deferred = imageView.getTag(R.id.tag_image_loader_predraw_listener) as? PreDrawDeferredLoad
            ?: return
        if (deferred.observer.isAlive) {
            deferred.observer.removeOnPreDrawListener(deferred.listener)
        } else {
            imageView.viewTreeObserver.removeOnPreDrawListener(deferred.listener)
        }
        imageView.setTag(R.id.tag_image_loader_predraw_listener, null)
    }

    private fun prefetch(url: String, priority: Priority = Priority.LOW, rgb565: Boolean = false) {
        if (url.isBlank()) return
        if (cache.get(url) != null) return
        imageDataScope.launch {
            try {
                val request = loadImageData(url, priority, rgb565)
                val data = request.deferred.await()
                val bmp = data.bitmap
                if (bmp != null) {
                    cache.put(url, bmp)
                    AppLog.i(
                        TAG,
                        "prefetch cover cached url=${url.takeLast(50)} priority=${data.priority} shared=${request.reused} diskCache=${data.diskCacheHit} bytes=${data.bytes.size}"
                    )
                }
            } catch (t: Throwable) {
                AppLog.w(TAG, "prefetch failed url=${url.takeLast(50)}", t)
            }
        }
    }

    private fun loadImageData(
        url: String,
        priority: Priority,
        rgb565: Boolean = false,
        decodeMaxSide: Int = 0,
        logoDiskCacheFile: File? = null
    ): ImageDataRequest {
        // 去重 key 带上 rgb565 / decodeMaxSide：同 URL 不同解码配置不共享 in-flight 请求。
        val requestKey = "${priority.name}:$url:rgb565=$rgb565:maxSide=$decodeMaxSide"
        synchronized(imageDataInFlight) {
            imageDataInFlight[requestKey]?.takeIf { it.deferred.isActive }?.let {
                return ImageDataRequest(it.deferred, priority = it.priority, reused = true)
            }
            val queuedAtMs = SystemClock.elapsedRealtime()
            val dispatcher = dispatcherFor(priority)
            val deferred = imageDataScope.async(dispatcher) {
                val fetchStartMs = SystemClock.elapsedRealtime()
                // 台标磁盘缓存：命中直接解码返回；解码失败视为文件损坏，删除坏文件兜底走网络
                if (logoDiskCacheFile != null) {
                    val cachedBytes = readStationLogoCacheBytes(logoDiskCacheFile)
                    if (cachedBytes != null) {
                        val cached = decodeImageBytes(
                            bytes = cachedBytes,
                            url = url,
                            rgb565 = rgb565,
                            decodeMaxSide = decodeMaxSide,
                            priority = priority,
                            queueMs = fetchStartMs - queuedAtMs,
                            fetchMs = 0L,
                            diskCacheHit = true
                        )
                        if (cached.isGif || cached.bitmap != null) {
                            AppLog.i(TAG) { "station logo disk hit bytes=${cachedBytes.size} url=${url.takeLast(50)}" }
                            return@async cached
                        }
                        AppLog.w(TAG) { "station logo disk cache corrupt, refetch url=${url.takeLast(50)}" }
                        runCatching { logoDiskCacheFile.delete() }
                    }
                }
                val fetched = fetchBytes(url)
                val bytes = fetched.bytes
                val fetchMs = SystemClock.elapsedRealtime() - fetchStartMs
                val data = decodeImageBytes(
                    bytes = bytes,
                    url = url,
                    rgb565 = rgb565,
                    decodeMaxSide = decodeMaxSide,
                    priority = priority,
                    queueMs = fetchStartMs - queuedAtMs,
                    fetchMs = fetchMs,
                    diskCacheHit = fetched.diskCacheHit
                )
                if (logoDiskCacheFile != null && (data.isGif || data.bitmap != null)) {
                    writeStationLogoCache(logoDiskCacheFile, bytes)
                }
                data
            }
            deferred.invokeOnCompletion {
                synchronized(imageDataInFlight) {
                    if (imageDataInFlight[requestKey]?.deferred === deferred) {
                        imageDataInFlight.remove(requestKey)
                    }
                }
            }
            imageDataInFlight[requestKey] = InFlightImageRequest(deferred, priority)
            return ImageDataRequest(deferred, priority = priority, reused = false)
        }
    }

    private fun dispatcherFor(priority: Priority) = when (priority) {
        Priority.VISIBLE_HIGH -> visibleImageDispatcher
        Priority.HIGH -> highPriorityImageDispatcher
        Priority.NORMAL -> normalPriorityImageDispatcher
        Priority.LOW -> lowPriorityImageDispatcher
    }

    // 采样兜底：非 B 站图源 / 未带 CDN 尺寸后缀的 URL，解码最长边超过此值时按 2 的幂降采样。
    private const val DECODE_MAX_SIDE_FALLBACK = 720

    /**
     * 解码采样目标上限：hdslb 等带 CDN 尺寸后缀（如 @480w_270h_1c）的图 CDN 已按需缩放，
     * 不采样（返回 0）；其余 URL（非 B 站图源、回退的原始 URL）最长边兜底 720px。
     */
    private fun autoDecodeMaxSide(url: String): Int {
        if (isBilibiliImageUrl(url) && hasCdnSizeSuffix(url)) return 0
        return DECODE_MAX_SIDE_FALLBACK
    }

    /** URL 扩展名之后带 `@` 处理后缀（CDN 尺寸档位）即视为已按需缩放。 */
    private fun hasCdnSizeSuffix(url: String): Boolean {
        val base = url.substringBefore('?')
        val extensionIndex = base.lastIndexOf('.')
        if (extensionIndex == -1) return false
        return base.indexOf('@', startIndex = extensionIndex + 1) != -1
    }

    /**
     * 统一解码入口：
     * - [rgb565]：只用于不透明封面（视频封面 / 系列竖封），省一半位图内存；
     *   头像、表情、弹幕图等可能带透明的路径传 false 保持 ARGB_8888。
     * - [targetMaxSide]：>0 时先 inJustDecodeBounds 取原始尺寸，最长边超限则按 2 的幂设
     *   inSampleSize（向下取整，解码结果允许略小于目标，不追加额外缩放）；0 表示不采样。
     */
    private fun decodeBitmap(bytes: ByteArray, url: String, rgb565: Boolean, targetMaxSide: Int): Bitmap? {
        val opts = BitmapFactory.Options()
        if (rgb565) {
            opts.inPreferredConfig = Bitmap.Config.RGB_565
        }
        if (targetMaxSide > 0) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val longestSide = maxOf(bounds.outWidth, bounds.outHeight)
            if (longestSide > targetMaxSide) {
                var sampleSize = 1
                while (longestSide / sampleSize > targetMaxSide) sampleSize = sampleSize shl 1
                opts.inSampleSize = sampleSize
            }
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    /** fetch/磁盘缓存共用的字节→ImageData 组装（判 GIF + 解码 + 计时）。 */
    private fun decodeImageBytes(
        bytes: ByteArray,
        url: String,
        rgb565: Boolean,
        decodeMaxSide: Int,
        priority: Priority,
        queueMs: Long,
        fetchMs: Long,
        diskCacheHit: Boolean
    ): ImageData {
        val isGif = isGifBytes(bytes)
        val decodeStartMs = SystemClock.elapsedRealtime()
        val bitmap = if (isGif) {
            null
        } else {
            decodeBitmap(bytes, url, rgb565, if (decodeMaxSide > 0) decodeMaxSide else autoDecodeMaxSide(url))
        }
        return ImageData(
            bytes = bytes,
            bitmap = bitmap,
            isGif = isGif,
            priority = priority,
            queueMs = queueMs,
            fetchMs = fetchMs,
            decodeMs = SystemClock.elapsedRealtime() - decodeStartMs,
            diskCacheHit = diskCacheHit
        )
    }

    // ---------- 电台台标磁盘持久缓存 ----------

    // 台标图源（radio.cn / qtfm.cn）服务器不给缓存头，OkHttp 磁盘缓存不可依赖，
    // 用 filesDir 专属目录做持久缓存：key = 归一化 URL 的 SHA-256（无扩展名，
    // BitmapFactory 自动识别格式），容量上限 24MB，超限按 lastModified 淘汰最旧。
    // CCTV 直播频道台标（CctvChannelLogo，源为自家 GitHub raw 镜像）与电台台标共用此缓存。
    private const val STATION_LOGO_CACHE_DIR = "radio_station_logos"
    private const val STATION_LOGO_CACHE_MAX_BYTES = 24L * 1024L * 1024L

    /** 台标持久缓存目录唯一来源;顺带注册进 GlobalCacheBudget 总账(register 内部去重)。 */
    fun stationLogoCacheDir(context: Context = MyBLBLApplication.instance): File =
        File(context.applicationContext.filesDir, STATION_LOGO_CACHE_DIR).also {
            GlobalCacheBudget.register(it)
        }

    private fun stationLogoCacheFile(url: String): File {
        if (url.isBlank()) return File(stationLogoCacheDir(), "blank")
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
        return File(stationLogoCacheDir(), digest.joinToString("") { "%02x".format(it) })
    }

    /** 读台标文件缓存字节，IO 线程调用；空文件/读失败视为未命中并删除残留文件。 */
    private fun readStationLogoCacheBytes(file: File): ByteArray? {
        if (!file.isFile) return null
        val bytes = runCatching { file.readBytes() }.getOrNull()
        if (bytes == null || bytes.isEmpty()) {
            AppLog.w(TAG) { "station logo cache read failed file=${file.name}" }
            runCatching { file.delete() }
            return null
        }
        return bytes
    }

    /** 写台标文件缓存，IO 线程调用；先写临时文件再改名，避免半截文件被下次命中。 */
    private fun writeStationLogoCache(file: File, bytes: ByteArray) {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(file)) {
                tmp.delete()
                file.writeBytes(bytes)
            }
            trimStationLogoCacheDir()
            // 24MB 单目录 trim 后再过一遍跨目录总账兜底（节流在 GlobalCacheBudget 内部）
            GlobalCacheBudget.kick()
        }.onFailure { AppLog.w(TAG, "station logo cache write failed file=${file.name}", it) }
    }

    /** 目录超 24MB 时按 lastModified 从旧到新删，直至回到上限内；失败仅记日志。 */
    private fun trimStationLogoCacheDir() {
        runCatching {
            val files = stationLogoCacheDir().listFiles() ?: return
            var total = files.sumOf { it.length() }
            if (total <= STATION_LOGO_CACHE_MAX_BYTES) return
            for (file in files.sortedBy { it.lastModified() }) {
                if (total <= STATION_LOGO_CACHE_MAX_BYTES) break
                val size = file.length()
                if (file.delete()) total -= size
            }
        }.onFailure { AppLog.w(TAG, "trim station logo cache failed", it) }
    }

    /** 清空台标磁盘持久缓存目录内容(保留根目录);IO 线程异步删,失败仅记日志。 */
    fun clearStationLogoDiskCache() {
        imageDataScope.launch {
            runCatching {
                stationLogoCacheDir().listFiles()?.forEach { it.deleteRecursively() }
            }.onFailure { AppLog.w(TAG, "clearStationLogoDiskCache failed", it) }
        }
    }

    // ---------- 网络 ----------

    // B 站图床的三个等价 CDN，同一 path 换 host 可取到同一张图。
    private val BILI_CDN_HOSTS = listOf("i0.hdslb.com", "i1.hdslb.com", "i2.hdslb.com")

    // 视为可换 host 重试的网络异常：证书/hostname 校验、连接拒绝、超时、域名解析、socket 等。
    // SSLPeerUnverifiedException 是 SSLException 子类，列出仅为可读性。
    private fun isRetryableNetworkError(t: Throwable): Boolean {
        return t is javax.net.ssl.SSLException ||
            t is javax.net.ssl.SSLPeerUnverifiedException ||
            t is java.net.ConnectException ||
            t is java.net.SocketTimeoutException ||
            t is java.net.UnknownHostException ||
            (t is java.io.IOException && t !is CancellationException)
    }

    // 仅对 i0/i1/i2.hdslb.com 的 https URL 换 host，返回除当前 host 外的候选（顺序随机化以分散压力）。
    private fun alternateBiliCdnUrls(url: String): List<String> {
        val currentHost = BILI_CDN_HOSTS.firstOrNull { url.startsWith("https://$it/", ignoreCase = true) }
            ?: return emptyList()
        val tail = url.substringAfter("https://$currentHost", "")
        return (BILI_CDN_HOSTS - currentHost).shuffled().map { "https://$it$tail" }
    }

    // 单次请求，复用 header 构造与磁盘缓存命中判定。抛出的异常由外层 failover 决定是否重试。
    private fun fetchBytesOnce(url: String, client: OkHttpClient): FetchedBytes {
        val requestBuilder = Request.Builder().url(url)
        if (isBilibiliImageUrl(url)) {
            requestBuilder
                .header("Referer", "https://www.bilibili.com/")
                .header("User-Agent", NetworkManager.getCurrentUserAgent())
        }
        return client.newCall(requestBuilder.build()).execute().use { response ->
            val body = response.body ?: throw IllegalStateException("Empty body for $url")
            FetchedBytes(
                bytes = body.bytes(),
                diskCacheHit = response.cacheResponse != null
            )
        }
    }

    private fun fetchBytes(url: String): FetchedBytes {
        // B 站图床 CDN host 容错：某个节点（如 i0）证书/连接异常时自动换 i1/i2 重试。
        val alternates = alternateBiliCdnUrls(url)
        if (alternates.isEmpty()) return fetchBytesOnce(url, imageOkHttpClient)
        var lastError: Throwable? = null
        try {
            return fetchBytesOnce(url, imageOkHttpClient)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            lastError = t
            if (!isRetryableNetworkError(t)) throw t
        }
        for (alt in alternates) {
            try {
                val data = fetchBytesOnce(alt, imageOkHttpClient)
                AppLog.i(TAG, "cover cdn_failover url=${url.takeLast(50)} alt_host=${alt.substringAfter("https://").substringBefore('/')}")
                return data
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                lastError = t
                if (!isRetryableNetworkError(t)) throw t
            }
        }
        throw lastError ?: java.io.IOException("CDN failover exhausted for $url")
    }

    private fun fetchBytesFast(url: String): ByteArray {
        val alternates = alternateBiliCdnUrls(url)
        if (alternates.isEmpty()) return fetchBytesOnce(url, fastImageOkHttpClient).bytes
        var lastError: Throwable? = null
        try {
            return fetchBytesOnce(url, fastImageOkHttpClient).bytes
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            lastError = t
            if (!isRetryableNetworkError(t)) throw t
        }
        for (alt in alternates) {
            try {
                val bytes = fetchBytesOnce(alt, fastImageOkHttpClient).bytes
                AppLog.i(TAG, "cover cdn_failover url=${url.takeLast(50)} alt_host=${alt.substringAfter("https://").substringBefore('/')}")
                return bytes
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                lastError = t
                if (!isRetryableNetworkError(t)) throw t
            }
        }
        throw lastError ?: java.io.IOException("CDN failover exhausted for $url")
    }

    // ---------- 变换 ----------

    private fun applyTransform(url: String, bmp: Bitmap, circleCrop: Boolean): Bitmap {
        if (!circleCrop) return bmp
        val key = transformCacheKey(url, circleCrop) ?: return bmp
        cache.get(key)?.let { return it }
        val transformed = circleCrop(bmp)
        cache.put(key, transformed)
        return transformed
    }

    /** 圆角不进 transform 缓存：圆角由 view 的 outline 裁剪负责（见 applyCoverCornerClip），
     *  同一张图能被不同尺寸的 ImageView 复用，无需按半径各存一份。 */
    private fun transformCacheKey(url: String, circleCrop: Boolean): String? =
        if (circleCrop) "$url#circle" else null

    /**
     * 封面圆角交由 view 的 outline 裁剪，半径是与角标同一套的屏幕像素值。
     *
     * 从前圆角是画进 bitmap 的：bitmap 装进卡片时按 centerCrop 缩小，圆角同比
     * 缩水（如 320w 图源缩到约 180px 宽，px15 只剩一半），而贴着封面角的角标是
     * 矢量背景、恒为 px15，角标圆角处就漏出一点封面图。outline 裁剪不随图源尺寸
     * 变化，与角标、卡片圆角恒等，顺带把占位图与 GIF 图源一起裁住。
     */
    private fun applyCoverCornerClip(imageView: ImageView, cornerRadius: Float) {
        if (cornerRadius <= 0f) return
        val current = imageView.outlineProvider
        if (current !is RoundedCoverOutlineProvider ||
            current.radius != cornerRadius ||
            !imageView.clipToOutline
        ) {
            imageView.outlineProvider = RoundedCoverOutlineProvider(cornerRadius)
            imageView.clipToOutline = true
            imageView.addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
                view.invalidateOutline()
            }
        }
        imageView.invalidateOutline()
    }

    private class RoundedCoverOutlineProvider(val radius: Float) : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, radius)
        }
    }

    private fun circleCrop(src: Bitmap): Bitmap {
        val size = minOf(src.width, src.height)
        val x = (src.width - size) / 2
        val y = (src.height - size) / 2

        val result = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        canvas.translate(-x.toFloat(), -y.toFloat())
        val r = size / 2f
        canvas.drawCircle(x + r, y + r, r, paint)
        return result
    }

    // ---------- OkHttpClient ----------

    private fun buildImageOkHttpClient(): OkHttpClient {
        val mainClient = NetworkManager.getOkHttpClient()
        // :web 进程与主进程分用不同磁盘缓存目录，避免并发写同一个 OkHttp DiskLruCache 的 journal
        val cacheDir = File(
            MyBLBLApplication.instance.cacheDir,
            if (MyBLBLApplication.isWebProcess()) "image_http_cache_web" else "image_http_cache",
        )
        return OkHttpClient.Builder()
            .dns(mainClient.dns)
            .protocols(mainClient.protocols)
            .dispatcher(okhttp3.Dispatcher().apply {
                maxRequests = 64
                maxRequestsPerHost = 16
            })
            .connectionPool(okhttp3.ConnectionPool(16, 5, java.util.concurrent.TimeUnit.MINUTES))
            .connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .writeTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .cache(Cache(cacheDir, 64L * 1024L * 1024L))
            .addNetworkInterceptor { chain ->
                val response = chain.proceed(chain.request())
                if (isCacheableImageUrl(chain.request().url.toString())) {
                    response.newBuilder()
                        .removeHeader("Pragma")
                        .header("Cache-Control", "public, max-age=604800")
                        .build()
                } else {
                    response
                }
            }
            .build()
    }

    private fun buildFastImageOkHttpClient(): OkHttpClient {
        val mainClient = NetworkManager.getOkHttpClient()
        return mainClient.newBuilder()
            .cache(null)
            .dispatcher(okhttp3.Dispatcher().apply {
                maxRequests = 32
                maxRequestsPerHost = 12
            })
            .connectionPool(okhttp3.ConnectionPool(12, 5, java.util.concurrent.TimeUnit.MINUTES))
            .connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .writeTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private fun startFastCoverPerfSession(source: String) {
        synchronized(fastCoverPerfLock) {
            fastCoverSessionSource = source
            fastCoverSessionStartMs = SystemClock.elapsedRealtime()
            fastCoverLoadedCount = 0
            fastCoverFirstLogged = false
            fastCoverTargetLogged = false
        }
        AppLog.i("PagePerf", "$source fast_cover_session start")
    }

    private fun recordFastCoverLoaded(
        source: String,
        slot: Int,
        targetCount: Int,
        cacheHit: Boolean
    ) {
        if (slot < 0) return
        val message: String? = synchronized(fastCoverPerfLock) {
            if (source != fastCoverSessionSource || fastCoverSessionStartMs <= 0L) {
                return
            }
            fastCoverLoadedCount += 1
            val elapsed = SystemClock.elapsedRealtime() - fastCoverSessionStartMs
            when {
                !fastCoverFirstLogged -> {
                    fastCoverFirstLogged = true
                    "$source fast_cover_first elapsed=${elapsed}ms slot=$slot cacheHit=$cacheHit"
                }
                !fastCoverTargetLogged && fastCoverLoadedCount >= targetCount.coerceAtLeast(1) -> {
                    fastCoverTargetLogged = true
                    "$source fast_cover_target elapsed=${elapsed}ms count=$fastCoverLoadedCount target=$targetCount"
                }
                else -> null
            }
        }
        if (message != null) {
            AppLog.i("PagePerf", message)
        }
    }

    // ---------- URL 规范化 / 尺寸优化 ----------

    private fun normalizeUrl(url: String?): String {
        if (url.isNullOrBlank()) return ""
        return when {
            url.startsWith("https://") -> url
            url.startsWith("http://") -> "https://${url.removePrefix("http://")}"
            url.startsWith("//") -> "https:$url"
            url.startsWith("/bfs/") -> "https://i0.hdslb.com$url"
            url.startsWith("/face/") -> "https://i0.hdslb.com/bfs$url"
            url.startsWith("face/") -> "https://i0.hdslb.com/bfs/$url"
            url.startsWith("bfs/") -> "https://i0.hdslb.com/$url"
            else -> url
        }
    }

    private fun buildOptimizedVideoCoverUrl(url: String?): String {
        val normalized = normalizeUrl(url)
        if (!isBilibiliImageUrl(normalized)) return normalized
        val suffix = when (resolveImageQualityLevel()) {
            0 -> "@240w_135h_1c.webp"
            2 -> "@672w_378h_1c.webp"
            else -> "@480w_270h_1c.webp"
        }
        return appendImageSuffix(normalized, suffix)
    }

    private fun buildOptimizedCommonImageUrl(url: String?): String {
        val normalized = normalizeUrl(url)
        if (!isBilibiliImageUrl(normalized)) return normalized
        val suffix = when (resolveImageQualityLevel()) {
            0 -> "@240w_240h_1c.webp"
            2 -> "@960w_960h_1c.webp"
            else -> "@480w_480h_1c.webp"
        }
        return appendImageSuffix(normalized, suffix)
    }

    private fun buildOptimizedWideBannerUrl(imageView: ImageView, url: String?): String {
        val normalized = normalizeUrl(url)
        if (!isBilibiliImageUrl(normalized)) return normalized
        val screenWidth = imageView.resources.displayMetrics.widthPixels
        val targetW = when (resolveImageQualityLevel()) {
            0 -> (screenWidth / 2).coerceAtMost(1280)
            else -> screenWidth
        }.coerceIn(480, 2560)
        return appendImageSuffix(normalized, "@${targetW}w.webp")
    }

    /**
     * 评论图片大图查看器档位：按屏幕宽请求等比大图（CDN 不放大小图），
     * 上限 2560 与通栏横幅一致。GIF 必须绕过——格式后缀会被 CDN 转成 webp 静图丢动画。
     */
    private fun buildOptimizedViewerImageUrl(imageView: ImageView, url: String): String {
        if (!isBilibiliImageUrl(url)) return url
        if (url.substringBefore('?').endsWith(".gif", ignoreCase = true)) return url
        val screenWidth = imageView.resources.displayMetrics.widthPixels
        val targetW = screenWidth.coerceIn(1048, 2560)
        return appendImageSuffix(url, "@${targetW}w.webp")
    }

    private fun buildOptimizedAvatarUrl(url: String?): String {
        val normalized = normalizeUrl(url)
        if (!isBilibiliImageUrl(normalized)) return normalized
        val suffix = when (resolveImageQualityLevel()) {
            0 -> "@80w_80h_1c.webp"
            2 -> "@160w_160h_1c.webp"
            else -> "@100w_100h_1c.webp"
        }
        return appendImageSuffix(normalized, suffix)
    }

    private fun buildFastAvatarUrl(url: String?): String {
        val normalized = normalizeUrl(url)
        if (!isBilibiliImageUrl(normalized)) return normalized
        return appendImageSuffix(normalized, "@80w_80h_1c.webp")
    }

    private fun buildOptimizedSmallSquareImageUrl(url: String?): String {
        val normalized = normalizeUrl(url)
        if (!isBilibiliImageUrl(normalized)) return normalized
        val suffix = when (resolveImageQualityLevel()) {
            0 -> "@80w_80h_1c.webp"
            2 -> "@240w_240h_1c.webp"
            else -> "@160w_160h_1c.webp"
        }
        return appendImageSuffix(normalized, suffix)
    }

    private fun buildOptimizedSeriesCoverUrl(url: String?): String {
        val normalized = normalizeUrl(url)
        if (!isBilibiliImageUrl(normalized)) return normalized
        val suffix = when (resolveImageQualityLevel()) {
            0 -> "@160w_213h_1c.webp"
            2 -> "@466w_622h_1c.webp"
            else -> "@320w_426h_1c.webp"
        }
        return appendImageSuffix(normalized, suffix)
    }

    private fun resolveImageQualityLevel(): Int {
        cachedImageQualityLevel?.let { return it }
        ensureImageQualityFlowCollection()
        appSettings.getCachedString(KEY_IMAGE_QUALITY)?.let { label ->
            return qualityLabelToLevel(label).also { cachedImageQualityLevel = it }
        }
        val level = appSettings.getCachedInt(KEY_IMAGE_QUALITY_LEVEL, -1)
        if (level >= 0) {
            return level.coerceIn(0, 2).also { cachedImageQualityLevel = it }
        }
        // 两个设置 key 都不存在 = 用户从未手动设置过图片质量：默认档由设备内存决定
        return deviceDefaultImageQualityLevel().also { cachedImageQualityLevel = it }
    }

    /**
     * 低内存设备的默认图片质量档：总内存 ≤ 2GB 默认低尺寸(0)，否则中尺寸(1)。
     * totalMem 运行期不变，首次计算后缓存（区别于 [cachedImageQualityLevel]——
     * 那份缓存会在用户改设置时被 flow/invalidate 清掉，这份不会）。
     */
    internal fun deviceDefaultImageQualityLevel(): Int {
        cachedDeviceDefaultQualityLevel?.let { return it }
        val totalMem = runCatching {
            val am = MyBLBLApplication.instance.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val info = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(info)
            info.totalMem
        }.getOrDefault(-1L)
        val level = defaultImageQualityLevelForTotalMem(totalMem)
        cachedDeviceDefaultQualityLevel = level
        AppLog.i(TAG, "device default image quality level=$level totalMem=${totalMem / (1024L * 1024L)}MB")
        return level
    }

    @Synchronized
    private fun ensureImageQualityFlowCollection() {
        if (imageQualityFlowStarted) return
        imageQualityFlowStarted = true
        imageQualityScope.launch {
            kotlinx.coroutines.flow.combine(
                appSettings.getStringFlow(KEY_IMAGE_QUALITY),
                appSettings.getIntFlow(KEY_IMAGE_QUALITY_LEVEL, -1)
            ) { _, _ -> }.collect {
                cachedImageQualityLevel = null
            }
        }
    }

    private fun qualityLabelToLevel(label: String): Int {
        return when (label.trim()) {
            "低尺寸" -> 0
            "高尺寸" -> 2
            else -> 1
        }
    }

    private fun isBilibiliImageUrl(url: String): Boolean {
        return url.contains("hdslb.com", ignoreCase = true) ||
            url.contains("biliimg.com", ignoreCase = true) ||
            url.startsWith("bfs/")
    }

    private fun isCacheableImageUrl(url: String): Boolean {
        return isBilibiliImageUrl(url) ||
            url.contains("cctvpic.com", ignoreCase = true) ||
            // CCTV 台标图床已迁到 gh-proxy.com，其响应头只给 60 秒缓存；
            // jsdelivr 仅透传上游 max-age=300（5 分钟）。
            // 均不强制写 7 天长缓存则每次开 App 缓存皆过期回源重下
            url.contains("gh-proxy.com", ignoreCase = true) ||
            url.contains("cdn.jsdelivr.net", ignoreCase = true) ||
            // 电台台标源（云听 radio.cn / 蜻蜓 qtfm.cn）：服务器不给缓存头，
            // 不强制 max-age 则 OkHttp 磁盘缓存完全不落盘
            url.contains("radio.cn", ignoreCase = true) ||
            url.contains("qtfm.cn", ignoreCase = true)
    }

    private fun appendImageSuffix(url: String, suffix: String): String {
        if (url.isBlank()) return url
        val queryPart = url.substringAfter('?', "")
        val baseUrl = if (queryPart.isEmpty()) url else url.substringBefore('?')
        val cleanedBase = stripExistingImageProcessSuffix(baseUrl)
        val optimized = cleanedBase + suffix
        return if (queryPart.isEmpty()) optimized else "$optimized?$queryPart"
    }

    private fun stripExistingImageProcessSuffix(url: String): String {
        val extensionIndex = url.lastIndexOf('.')
        if (extensionIndex == -1 || extensionIndex >= url.length - 1) return url
        val processSuffixIndex = url.indexOf('@', startIndex = extensionIndex + 1)
        if (processSuffixIndex == -1) return url
        return url.substring(0, processSuffixIndex)
    }

    private fun maxCacheBytes(): Int {
        val maxMemory = Runtime.getRuntime().maxMemory().toInt()
        // heap dump 实测：maxMemory/16（32MB）时占用 97.8% 而命中率仅约 22%，
        // 且卡片控件实际显示尺寸远小于解码位图，缓存的边际收益低。降到 /24（约 21MB），
        // 置换压力换更低的常驻内存。
        return maxMemory / 24
    }
}

class SimpleDisposable(private val job: Job) {
    fun dispose() {
        job.cancel()
    }
}

/**
 * 设备默认图片质量档（可单测的纯函数，放 object 外避免单元测试触发 ImageLoader 的
 * Android 类初始化）：总内存 ≤ 2GB（2×1024³ 字节，恰好等于也算低端）默认低尺寸(0)，
 * 否则中尺寸(1)。totalMem ≤ 0（读取失败/未知）保守回中尺寸，不因读不到内存误降大内存设备。
 */
internal fun defaultImageQualityLevelForTotalMem(totalMemBytes: Long): Int =
    if (totalMemBytes > 0 && totalMemBytes <= 2L * 1024L * 1024L * 1024L) 0 else 1
