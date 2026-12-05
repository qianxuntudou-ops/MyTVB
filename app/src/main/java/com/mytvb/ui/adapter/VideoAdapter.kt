package com.mytvb.ui.adapter


import android.annotation.SuppressLint
import android.graphics.Outline
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.mytvb.R
import com.mytvb.model.video.Dimension
import com.mytvb.model.video.VideoModel
import com.mytvb.core.ui.base.BaseVideoAdapter
import com.mytvb.core.ui.base.BaseVideoViewHolder
import com.mytvb.core.ui.image.ImageLoader
import com.mytvb.core.common.format.NumberUtils
import com.mytvb.core.common.log.AppLog
import com.mytvb.core.common.log.VideoCardPerfLogger
import com.mytvb.core.common.time.TimeUtils
import com.mytvb.core.ui.focus.VideoCardFocusHelper
import com.mytvb.core.ui.video.VideoLightCardFactory
import com.mytvb.core.ui.video.VideoCardViews
import com.mytvb.core.ui.video.resolveThemedTextColor
import com.mytvb.ui.dialog.VideoCardMenuDialog

class VideoAdapter(
    private val displayStyle: DisplayStyle = DisplayStyle.DEFAULT,
    private val itemWidthPx: Int? = null,
    private val onItemClick: (VideoModel) -> Unit = {},
    private val titleLines: Int = 2,
    private val showOwnerLine: Boolean = true,
    // 深色浮层（播放器内推荐列表/播完推荐页）：文字恒浅色，不随白/粉主题解析成深字（issue#176）
    private val darkSurface: Boolean = false,
    onTopEdgeUp: (() -> Boolean)? = null,
    onBottomEdgeDown: (() -> Boolean)? = null,
    onLeftEdge: (() -> Boolean)? = null,
    onRightEdge: (() -> Boolean)? = null,
    onItemFocused: ((Int) -> Unit)? = null,
    onItemFocusedWithView: ((View, Int) -> Unit)? = null,
    onItemDpad: ((View, Int, KeyEvent) -> Boolean)? = null,
    onItemsChanged: (() -> Unit)? = null,
    private val detectPortraitFromCover: Boolean = true,
    private val fastFirstScreenCovers: Boolean = false,
    private val fastFirstScreenCoverCount: Int = 8
) : BaseVideoAdapter<VideoModel, VideoAdapter.VideoViewHolder>() {

    var currentPlayingAid: Long = 0

    companion object {
        /**
         * 固定 viewType：同一 Adapter 类的所有实例共享同一个桶，跨页（推荐/热门/分区/
         * 历史/播放器相关页）挂 sharedVideoPool 的 holder 才能跨实例命中复用。
         * 旧实现按实例自增 viewType，桶永不命中 → 跨页零复用 + 孤儿桶内存泄漏。
         */
        private const val VIEW_TYPE_DEFAULT = 0x560100
        private const val VIEW_TYPE_DEFAULT_FIXED_WIDTH = 0x560101
        private const val VIEW_TYPE_HISTORY = 0x570100
        private val portraitDetectedBvids = mutableSetOf<String>()

        // 深色浮层（darkSurface）恒浅色文字（issue#176），取值即主题解析失败时的回落值
        private const val DARK_SURFACE_TITLE_COLOR = 0xFFEEEEEE.toInt()
        private const val DARK_SURFACE_OWNER_COLOR = 0xFFCCCCCC.toInt()
    }

    private val contentViewType = when (displayStyle) {
        DisplayStyle.DEFAULT ->
            if (itemWidthPx != null) VIEW_TYPE_DEFAULT_FIXED_WIDTH else VIEW_TYPE_DEFAULT
        DisplayStyle.HISTORY -> VIEW_TYPE_HISTORY
    }

    init {
        this.onTopEdgeUp = onTopEdgeUp
        this.onBottomEdgeDown = onBottomEdgeDown
        this.onLeftEdge = onLeftEdge
        this.onRightEdge = onRightEdge
        this.onItemFocused = onItemFocused
        this.onItemFocusedWithView = onItemFocusedWithView
        this.onItemDpad = onItemDpad
        this.onItemsChanged = onItemsChanged
        setHasStableIds(true)
    }

    override fun itemKey(item: VideoModel): String {
        return when {
            item.bvid.isNotBlank() -> "bvid:${item.bvid}"
            item.aid > 0 -> "aid:${item.aid}"
            item.cid > 0 -> "cid:${item.cid}"
            else -> "title:${item.title}|cover:${item.coverUrl}"
        }
    }

    override fun coverUrlOf(item: VideoModel): String? {
        val raw = item.bangumi?.cover?.takeIf { it.isNotBlank() } ?: item.coverUrl
        return raw.takeIf { it.isNotBlank() }
    }

    override fun areContentsSame(old: VideoModel, new: VideoModel): Boolean =
        old.title == new.title &&
        old.coverUrl == new.coverUrl &&
        old.viewCount == new.viewCount &&
        old.danmakuCount == new.danmakuCount &&
        old.isFollowed == new.isFollowed &&
        old.isPortrait == new.isPortrait &&
        old.isChargingExclusive == new.isChargingExclusive &&
        old.historyProgress == new.historyProgress &&
        old.durationValue == new.durationValue &&
        old.authorName == new.authorName &&
        old.pubDate == new.pubDate &&
        old.createTime == new.createTime &&
        old.bangumi == new.bangumi &&
        old.historyBadge == new.historyBadge &&
        old.historyBusiness == new.historyBusiness &&
        old.historyDevice == new.historyDevice &&
        old.historyRecordKid == new.historyRecordKid &&
        old.historyViewAt == new.historyViewAt &&
        old.isSteinsGate == new.isSteinsGate

    enum class DisplayStyle {
        DEFAULT,
        HISTORY
    }

    private var onItemClickListener: ((View, VideoModel) -> Unit)? = null

    override fun getContentItemViewType(position: Int): Int {
        return contentViewType
    }

    fun setOnItemClickListener(listener: (View, VideoModel) -> Unit) {
        onItemClickListener = listener
    }

    // ===== 事件分发：ViewHolder 不持有创建者闭包，交互经 boundAdapter 转发到当前实例 =====

    /**
     * bind 期接线边缘导航。不能在 ViewHolder.init 里一次性接线：共享池 holder 可能
     * 被回调配置不同的实例复用，而 bindSidebarExit 对 null 回调有专属兜底语义
     * （左边缘环绕侧栏/右边缘吞键），恒非空桥接 lambda 会改变行为，必须按当前
     * Adapter 的实际字段（保持 null）每次 bind 重装（setOnKeyListener 幂等覆盖）。
     */
    internal fun installEdgeNavigation(holder: VideoViewHolder) {
        VideoCardFocusHelper.bindSidebarExit(
            view = holder.itemView,
            onTopEdgeUp = onTopEdgeUp,
            onBottomEdgeDown = onBottomEdgeDown,
            onLeftEdge = onLeftEdge,
            onRightEdge = onRightEdge,
            handleListDpadDown = false,
            chainedListener = holder.keyListener
        )
    }

    /** 卡片点击：position 有效时先走焦点回调，再分发给 click 监听/构造回调。 */
    internal fun dispatchItemClicked(holder: VideoViewHolder, item: VideoModel?) {
        val position = holder.bindingAdapterPosition
        if (position != RecyclerView.NO_POSITION) {
            onItemFocused?.invoke(position)
            onItemFocusedWithView?.invoke(holder.itemView, position)
        }
        if (item == null) {
            AppLog.e("VideoAdapter", "click but currentVideo is null, pos=$position")
            return
        }
        AppLog.d("VideoAdapter", "click: pos=$position, bvid=${item.bvid}, title=${item.title}")
        onItemClickListener?.invoke(holder.itemView, item) ?: onItemClick(item)
    }

    internal fun dispatchItemFocused(view: View, position: Int) {
        onItemFocused?.invoke(position)
        onItemFocusedWithView?.invoke(view, position)
    }

    internal fun dispatchDpad(view: View, keyCode: Int, event: KeyEvent): Boolean {
        return onItemDpad?.invoke(view, keyCode, event) == true
    }

    internal fun dispatchDislikeItem(item: VideoModel) {
        removeItems { itemKey(it) == itemKey(item) }
    }

    internal fun dispatchDislikeUp(upName: String) {
        removeItems { it.authorName.equals(upName, ignoreCase = true) }
    }

    override fun onCreateContentViewHolder(parent: ViewGroup, viewType: Int): VideoViewHolder {
        val views = if (displayStyle == DisplayStyle.HISTORY) {
            VideoCardPerfLogger.measureInflate("VideoAdapter.history") {
                VideoLightCardFactory.create(parent, source = "VideoAdapter.history")
            }
        } else {
            VideoCardPerfLogger.measureInflate("VideoAdapter.light") {
                VideoLightCardFactory.create(parent, source = "VideoAdapter.light")
            }
        }
        itemWidthPx?.let { width ->
            val layoutParams = views.root.layoutParams
                ?: androidx.recyclerview.widget.RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            layoutParams.width = width
            views.root.layoutParams = layoutParams
        }
        return VideoViewHolder(views)
    }

    override fun onBindContentViewHolder(holder: VideoViewHolder, position: Int) {
        // 第一时间挂上当前 Adapter：共享池 holder 可能由别的实例创建（旧 Fragment 已销毁），
        // 监听器统一经 boundAdapter 转发，杜绝旧闭包滞留/回调串台
        holder.boundAdapter = this
        // 固定宽度横滑卡：holder 可能来自不同 itemWidthPx 配置的实例，复用时核对宽度，
        // 错配则校正并触发重布局，防卡片宽度错乱
        itemWidthPx?.let { width ->
            val layoutParams = holder.itemView.layoutParams
            if (layoutParams == null) {
                holder.itemView.layoutParams = RecyclerView.LayoutParams(
                    width,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            } else if (layoutParams.width != width) {
                layoutParams.width = width
                holder.itemView.requestLayout()
            }
        }
        installEdgeNavigation(holder)
        val video = getItem(position) ?: return
        val source = if (displayStyle == DisplayStyle.HISTORY) {
            "VideoAdapter.history"
        } else {
            "VideoAdapter.light"
        }
        VideoCardPerfLogger.measureBind(source) {
            holder.bind(video, video.aid == currentPlayingAid, position)
        }
    }

    override fun onContentViewRecycled(holder: VideoViewHolder) {
        holder.clearImage()
        // 回池的空 holder 不应钉住旧 VideoModel
        holder.clearBoundVideo()
        holder.boundAdapter = null
    }

    class VideoViewHolder(
        private val views: VideoCardViews
    ) : BaseVideoViewHolder(views.root) {

        /**
         * 当前绑定的 Adapter：onBindContentViewHolder 开头刷新为持有者实例，
         * onViewRecycled 清空。ViewHolder 不捕获创建者 Adapter 的任何闭包/隐式 this，
         * 旧实例销毁后不会经 holder 泄漏。
         */
        internal var boundAdapter: VideoAdapter? = null

        internal fun clearImage() {
            ImageLoader.clear(views.imageView)
        }

        internal fun clearBoundVideo() {
            currentVideo = null
        }

        private var currentVideo: VideoModel? = null
        private var titleInPlayingMode = false
        private var titleColor = 0
        // 标题默认色随主题文字色（issue#144：写死 R.color.textColor 白主题下白底白字不可见）；
        // darkSurface adapter 恒浅色。var：共享池 holder 跨页复用，bind 期按当前 adapter 刷新
        private var defaultTitleColor: Int =
            resolveThemedTextColor(views.root.context, android.R.attr.textColorPrimary, fallback = DARK_SURFACE_TITLE_COLOR)

        /** 文字色按当前 adapter 表面模式刷新：深色浮层恒浅色，普通页面随主题（issue#176）。 */
        private fun applySurfaceTheme(adapter: VideoAdapter) {
            val context = views.root.context
            defaultTitleColor = if (adapter.darkSurface) DARK_SURFACE_TITLE_COLOR
            else resolveThemedTextColor(context, android.R.attr.textColorPrimary, fallback = DARK_SURFACE_TITLE_COLOR)
            val ownerColor = if (adapter.darkSurface) DARK_SURFACE_OWNER_COLOR
            else resolveThemedTextColor(context, android.R.attr.textColorSecondary, fallback = DARK_SURFACE_OWNER_COLOR)
            views.textLayer.applySurfaceColors(defaultTitleColor, ownerColor)
        }

        companion object {
            // 封面的圆角半径来自 dimen，但每个 holder resources 一致，半径也一致；
            // 用单例缓存避免每个 holder 创建匿名类。第一次访问时通过 resources 把 px 值算出来锁住。
            @Volatile
            private var coverOutlineProvider: ViewOutlineProvider? = null

            fun coverOutlineProviderFor(resources: android.content.res.Resources): ViewOutlineProvider {
                coverOutlineProvider?.let { return it }
                synchronized(this) {
                    coverOutlineProvider?.let { return it }
                    val radius = resources.getDimension(R.dimen.px15)
                    return object : ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: Outline) {
                            outline.setRoundRect(0, 0, view.width, view.height, radius)
                        }
                    }.also { coverOutlineProvider = it }
                }
            }
        }

        internal val keyListener = View.OnKeyListener { view, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                when (event.action) {
                    KeyEvent.ACTION_DOWN -> {
                        if (event.repeatCount == 0) {
                            startLongPress()
                        }
                    }
                    KeyEvent.ACTION_UP -> {
                        cancelLongPress()
                    }
                }
                false
            } else {
                boundAdapter?.dispatchDpad(view, keyCode, event) == true
            }
        }

        override fun showCardMenu() {
            cancelLongPress()
            val video = currentVideo ?: return
            VideoCardMenuDialog(
                context = itemView.context,
                video = video,
                onDislikeVideo = {
                    boundAdapter?.dispatchDislikeItem(video)
                },
                onDislikeUp = { upName ->
                    boundAdapter?.dispatchDislikeUp(upName)
                }
            ).show()
        }

        init {
            views.imageView.clipToOutline = true
            views.imageView.outlineProvider = coverOutlineProviderFor(views.imageView.resources)
            views.root.setOnClickListener {
                if (longPressTriggered) {
                    longPressTriggered = false
                    AppLog.w("VideoAdapter", "click blocked by longPressTriggered")
                    return@setOnClickListener
                }
                boundAdapter?.dispatchItemClicked(this, currentVideo)
            }
            @SuppressLint("ClickableViewAccessibility")
            views.root.setOnTouchListener { _, event ->
                when(event.action) {
                    MotionEvent.ACTION_DOWN -> startLongPress()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> cancelLongPress()
                }
                false
            }
            // 边缘导航在 bind 期由 VideoAdapter.installEdgeNavigation 按当前实例接线
            // （bindSidebarExit 的 null 回调有专属兜底语义，不能在此一次性装桥接 lambda）
            views.root.setOnFocusChangeListener { view, hasFocus ->
                if (hasFocus) {
                    boundAdapter?.dispatchItemFocused(view, bindingAdapterPosition)
                }
            }
        }

        fun bind(video: VideoModel, isCurrentlyPlaying: Boolean = false, adapterPosition: Int = bindingAdapterPosition) {
            val adapter = boundAdapter ?: return
            currentVideo = video
            applySurfaceTheme(adapter)

            val title = resolveDisplayTitle(video)
            if (isCurrentlyPlaying) {
                titleInPlayingMode = true
                val accentColor = resolveThemedTextColor(views.root.context, androidx.appcompat.R.attr.colorAccent, 0xFFBB86FC.toInt())
                views.textLayer.setTitle(title, lines = adapter.titleLines, isPlaying = true, color = accentColor)
            } else {
                titleInPlayingMode = false
                views.textLayer.setTitle(title, lines = adapter.titleLines, isPlaying = false, color = defaultTitleColor)
            }
            when (adapter.displayStyle) {
                DisplayStyle.DEFAULT -> bindDefault(adapter, video)
                DisplayStyle.HISTORY -> bindHistory(video)
            }

            val coverUrl = resolveCoverUrl(video)
            val cachedPortrait = video.bvid.isNotBlank() && video.bvid in portraitDetectedBvids
            val needPortraitDetect = adapter.detectPortraitFromCover &&
                adapter.displayStyle == DisplayStyle.DEFAULT &&
                !video.isPortrait && !cachedPortrait
            val portraitCallback = if (needPortraitDetect) { isPortrait: Boolean ->
                if (bindingAdapterPosition != androidx.recyclerview.widget.RecyclerView.NO_POSITION
                    && currentVideo === video && isPortrait
                ) {
                    if (video.bvid.isNotBlank()) portraitDetectedBvids.add(video.bvid)
                    val portraitVideo = video.copy(dimension = Dimension(width = 1, height = 2))
                    views.textLayer.setOwner(
                        ownerText = buildOwnerLine(portraitVideo),
                        showAvatar = false,
                        badgeText = badgeTextFor(portraitVideo)
                    )
                }
            } else null

            ImageLoader.loadVideoCover(
                imageView = views.imageView,
                url = coverUrl,
                priority = if (adapter.fastFirstScreenCovers && adapterPosition >= adapter.fastFirstScreenCoverCount) {
                    ImageLoader.Priority.NORMAL
                } else {
                    ImageLoader.Priority.VISIBLE_HIGH
                },
                deferUntilPreDraw = true,
                onPortraitDetected = portraitCallback
            )
        }

        private fun bindDefault(adapter: VideoAdapter, video: VideoModel) {
            views.textLayer.clearHistoryTrailing()

            if (!adapter.showOwnerLine) {
                // 紧凑卡片（如播放结束推荐页）：不设 owner 内容，文字层测量时该行高度归零
                views.textLayer.setOwner(ownerText = "", showAvatar = false)
            } else {
                val ownerName = video.authorName
                val publishLabel = TimeUtils.formatRelativeTime(views.root.context, if (video.pubDate > 0) video.pubDate else video.createTime)
                views.textLayer.setOwner(
                    ownerText = buildOwnerLine(ownerName, publishLabel),
                    showAvatar = ownerName.isNotBlank() && !video.isPortrait,
                    badgeText = badgeTextFor(video)
                )
            }

            val duration = video.durationValue
            val progress = watchedProgress(video.historyProgress, duration)
            val durationText: String
            if (duration > 0 && progress > 0) {
                views.progressBar.visibility = View.VISIBLE
                views.progressBar.max = duration.toInt()
                views.progressBar.progress = progress.coerceAtMost(duration).toInt()
                durationText = if (isWatchedComplete(progress, duration)) {
                    views.root.context.getString(R.string.adapter_watched_complete)
                } else {
                    views.root.context.getString(
                        R.string.video_watch_progress_format,
                        NumberUtils.formatDuration(progress),
                        NumberUtils.formatDuration(duration)
                    )
                }
            } else {
                views.progressBar.visibility = View.GONE
                durationText = NumberUtils.formatDuration(duration.coerceAtLeast(0L))
            }

            views.coverMetaOverlay.bind(
                playCountText = views.root.context.let { NumberUtils.formatCount(it, video.viewCount) },
                showPlayCount = true,
                danmakuText = views.root.context.let { NumberUtils.formatCount(it, video.danmakuCount) },
                // 弹幕数为 0 不画弹幕段：直播回放（x/series/archives）接口不返回弹幕数，
                // 显示固定 "0" 会误导（与搜索页 showDanmakuCount = danmaku > 0 同款降级）
                showDanmakuCount = video.danmakuCount > 0L,
                durationText = durationText,
                // 动态视频「动态视频」右上粉标（issue#151/#172）：UP 空间/弹窗动态视频页签与列表共用 VideoAdapter，
                // 非动态视频为空串不显标，ViewHolder 复用每次显式覆盖防残留
                typeBadgeText = video.dynamicBadgeText,
                showChargeBadge = video.isChargingExclusive,
                showInteractionBadge = video.isSteinsGate,
                // 联合投稿「合作」胶囊（issue#157）：只有搜索/UP 空间投稿接口原生下发该字段
                showCoopBadge = video.isUnionVideo
            )
        }

        private fun bindHistory(video: VideoModel) {
            val ownerName = video.authorName
            views.textLayer.setOwner(
                ownerText = ownerName,
                showAvatar = ownerName.isNotBlank()
            )

            val duration = video.durationValue
            val progress = watchedProgress(video.historyProgress, duration)
            if (duration > 0) {
                views.progressBar.visibility = View.VISIBLE
                views.progressBar.max = duration.toInt()
                views.progressBar.progress = progress.coerceAtMost(duration).toInt()
            } else {
                views.progressBar.visibility = View.GONE
            }

            val durationText = if (video.historyBusiness == "live" && video.historyBadge.isNotBlank()) {
                video.historyBadge
            } else if (isWatchedComplete(progress, duration)) {
                views.root.context.getString(R.string.adapter_watched_complete)
            } else if (duration > 0) {
                "${NumberUtils.formatDuration(progress)}/${NumberUtils.formatDuration(duration)}"
            } else {
                video.historyBadge
            }
            views.textLayer.setHistoryTrailing(
                timeText = TimeUtils.formatHistoryViewTime(views.root.context, video.historyViewAt),
                deviceDrawableRes = HistoryDeviceIcon.resolve(video.historyDevice)?.drawableRes ?: 0
            )
            views.coverMetaOverlay.bind(
                showPlayCount = false,
                showDanmakuCount = false,
                durationText = durationText,
                typeBadgeText = "",
                showChargeBadge = video.isChargingExclusive,
                showInteractionBadge = video.isSteinsGate,
                // 历史接口无合作标识；ViewHolder 跨历史/普通路径复用，必须显式清零防残留
                showCoopBadge = false
            )
        }

        private fun buildOwnerLine(video: VideoModel): String =
            buildOwnerLine(video.authorName, TimeUtils.formatRelativeTime(views.root.context, if (video.pubDate > 0) video.pubDate else video.createTime))

        private fun buildOwnerLine(ownerName: String, publishLabel: String): String = buildString {
            if (ownerName.isNotBlank()) {
                append(ownerName)
            }
            if (publishLabel.isNotBlank()) {
                if (isNotEmpty()) {
                    append(" · ")
                }
                append(publishLabel)
            }
        }

        private fun badgeTextFor(video: VideoModel): String {
            // 对齐官方：每卡只显示一个标签。
            // 已关注/竖屏必显；理由是服务端挑选的（天然稀疏）；
            // 数值类（百万播放/点赞/投币）本地采样约 25% 显示（aid 确定性采样，刷新不变卦）
            return when {
                video.isFollowed -> views.root.context.getString(R.string.followed)
                video.isPortrait -> views.root.context.getString(R.string.adapter_portrait)
                video.rcmdReason.isNotBlank() -> video.rcmdReason
                !isBadgeSampled(video) -> ""
                (video.viewCount) >= 1_000_000L -> "百万播放"
                video.like >= 1_000L -> "${milestoneText(video.like)}点赞"
                video.coinCount >= 1_000L -> "${milestoneText(video.coinCount)}投币"
                else -> ""
            }
        }

        /** 数值类标签采样：aid 稳定散列取约 1/4 的卡，同一卡每次渲染结果一致。 */
        private fun isBadgeSampled(video: VideoModel): Boolean {
            val salt = if (video.bvid.isNotBlank()) video.bvid.hashCode() else video.aid.toInt()
            return (salt and 0xFF) < 64
        }

        /** 里程碑进位：≥1万 显示整万，≥1千 显示整千（调用方保证 ≥1千）。 */
        private fun milestoneText(count: Long): String = when {
            count >= 10_000L -> "${count / 10_000L}万"
            else -> "${count / 1_000L}千"
        }

        private fun resolveDisplayTitle(video: VideoModel): String {
            return video.bangumi?.longTitle?.takeIf { it.isNotBlank() } ?: video.title
        }

        private fun resolveCoverUrl(video: VideoModel): String {
            return video.bangumi?.cover?.takeIf { it.isNotBlank() } ?: video.coverUrl
        }

        private fun watchedProgress(rawProgress: Long, duration: Long): Long {
            if (duration <= 0L) return 0L
            return if (rawProgress < 0L) {
                duration
            } else {
                rawProgress.coerceAtMost(duration)
            }
        }

        private fun isWatchedComplete(progress: Long, duration: Long): Boolean {
            // 对齐官方"播满才算看完"：progress 到达 duration 才显示已看完，
            // 提前 3 秒标记会与官方历史记录（还差 1 秒时官方显示未看完）不一致
            return duration > 3L && progress >= duration
        }

        private fun setTitleColor(color: Int) {
            titleColor = color
            views.textLayer.setTitleColor(color)
        }
    }
}
