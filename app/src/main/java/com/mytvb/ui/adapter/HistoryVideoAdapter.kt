package com.mytvb.ui.adapter

import android.annotation.SuppressLint
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.mytvb.R
import com.mytvb.model.video.HistoryVideoModel
import com.mytvb.core.ui.base.BaseVideoAdapter
import com.mytvb.core.ui.base.BaseVideoViewHolder
import com.mytvb.core.ui.image.ImageLoader
import com.mytvb.core.common.format.NumberUtils
import com.mytvb.core.common.log.VideoCardPerfLogger
import com.mytvb.core.common.time.TimeUtils
import com.mytvb.core.ui.focus.VideoCardFocusHelper
import com.mytvb.core.ui.video.VIDEO_BADGE_COLOR_OFFICIAL
import com.mytvb.core.ui.video.VideoCardViews
import com.mytvb.core.ui.video.VideoLightCardFactory
import com.mytvb.ui.dialog.VideoCardMenuDialog

class HistoryVideoAdapter(
    private val onItemClick: (HistoryVideoModel) -> Unit,
    onTopEdgeUp: (() -> Boolean)? = null,
    onLeftEdge: (() -> Boolean)? = null,
    onRightEdge: (() -> Boolean)? = null,
    onItemFocused: ((Int) -> Unit)? = null,
    onItemFocusedWithView: ((View, Int) -> Unit)? = null,
    onItemDpad: ((View, Int, KeyEvent) -> Boolean)? = null,
    onItemsChanged: (() -> Unit)? = null,
    private val onHistoryRecordDeleted: ((HistoryVideoModel) -> Unit)? = null,
    private val onItemDisliked: ((HistoryVideoModel) -> Unit)? = null,
    private val onUpDisliked: ((String) -> Unit)? = null
) : BaseVideoAdapter<HistoryVideoModel, HistoryVideoAdapter.ViewHolder>() {

    init {
        setHasStableIds(true)
        setShowLoadMore(false)
        this.onTopEdgeUp = onTopEdgeUp
        this.onLeftEdge = onLeftEdge
        this.onRightEdge = onRightEdge
        this.onItemFocused = onItemFocused
        this.onItemFocusedWithView = onItemFocusedWithView
        this.onItemDpad = onItemDpad
        this.onItemsChanged = onItemsChanged
    }

    override fun itemKey(item: HistoryVideoModel): String {
        return when {
            item.bvid.isNotBlank() -> "bvid:${item.bvid}"
            (item.history?.oid ?: 0L) > 0L -> "aid:${item.history?.oid}"
            else -> "title:${item.title}|cover:${item.cover}"
        }
    }

    override fun areContentsSame(old: HistoryVideoModel, new: HistoryVideoModel): Boolean = old == new

    override fun getContentItemViewType(position: Int): Int = VIEW_TYPE_CONTENT

    override fun setData(
        newItems: List<HistoryVideoModel>,
        onCommitted: (() -> Unit)?
    ) {
        val savedPosition = focusedPosition
        setDataDeduplicated(newItems) {
            if (savedPosition != RecyclerView.NO_POSITION && savedPosition < items.size) {
                focusedPosition = savedPosition
            }
            onCommitted?.invoke()
        }
    }

    fun focusedItemPosition(): Int = focusedPosition

    fun findPositionByKey(key: String): Int = findPositionByStableKey(key)

    override fun onCreateContentViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val views = VideoCardPerfLogger.measureInflate("HistoryVideoAdapter.light") {
            VideoLightCardFactory.create(parent, source = "HistoryVideoAdapter.light")
        }
        return ViewHolder(views)
    }

    override fun onBindContentViewHolder(holder: ViewHolder, position: Int) {
        // 第一时间挂上当前 Adapter：共享池 holder 可能由别的实例创建（旧页面已销毁），
        // 监听器统一经 boundAdapter 转发，杜绝旧闭包滞留/回调串台
        holder.boundAdapter = this
        installEdgeNavigation(holder)
        val item = getItem(position) ?: return
        // touch mode（触摸设备）下不给锚点位视觉状态：focusedPosition 会被 click 记录，
        // 返回后数据刷新 rebind 时按它恢复 selected 会重现孤儿灰底（cf6ac562 补漏）
        holder.bind(item, position == focusedPosition && !holder.itemView.isInTouchMode)
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        focusedPosition = RecyclerView.NO_POSITION
        super.onDetachedFromRecyclerView(recyclerView)
    }

    override fun onContentViewRecycled(holder: ViewHolder) {
        applyFocusedState(holder.itemView, false)
        holder.clearImage()
        holder.boundAdapter = null
    }

    // ===== 事件分发：ViewHolder 不持有创建者闭包，交互经 boundAdapter 转发到当前实例 =====

    /**
     * bind 期接线边缘导航。bindSidebarExit 对 null 回调有专属兜底语义（左边缘环绕
     * 侧栏/右边缘吞键），恒非空桥接 lambda 会改变行为，必须按当前 Adapter 的实际
     * 字段（保持 null）每次 bind 重装（setOnKeyListener 幂等覆盖）。
     */
    internal fun installEdgeNavigation(holder: ViewHolder) {
        VideoCardFocusHelper.bindSidebarExit(
            view = holder.itemView,
            onTopEdgeUp = onTopEdgeUp,
            onLeftEdge = onLeftEdge,
            onRightEdge = onRightEdge,
            handleListDpadDown = false,
            chainedListener = holder.keyListener
        )
    }

    /** 卡片点击：position 有效时记录焦点锚点（局部刷新旧锚点），onItemClick 无条件分发。 */
    internal fun dispatchItemClicked(holder: ViewHolder, item: HistoryVideoModel?) {
        val position = holder.bindingAdapterPosition
        if (position != RecyclerView.NO_POSITION) {
            onItemFocused?.invoke(position)
            updateFocusedAnchor(holder.itemView, position)
            // 不在 click 里手动 applyFocusState(true)：触摸设备卡片无真焦点，
            // selected 设上后没有失焦回调可清，进播放返回后灰底永久残留
            // （22eb28fb 去掉 focusableInTouchMode 后暴露）。遥控 OK 点击时
            // 焦点本就在卡片上，OnFocusChangeListener 已做同样的高亮。
            onItemFocusedWithView?.invoke(holder.itemView, position)
        }
        item?.let(onItemClick)
    }

    internal fun dispatchItemFocused(position: Int) {
        onItemFocused?.invoke(position)
    }

    internal fun dispatchItemFocusedWithView(view: View, position: Int) {
        onItemFocusedWithView?.invoke(view, position)
    }

    /** 记录焦点锚点：更新 focusedPosition，空闲后局部刷新旧锚点。 */
    internal fun updateFocusedAnchor(anchor: View, position: Int) {
        val previous = focusedPosition
        focusedPosition = position
        if (previous != RecyclerView.NO_POSITION && previous != position) {
            anchor.post {
                if (previous != RecyclerView.NO_POSITION && previous < itemCount) {
                    notifyItemChanged(previous)
                }
            }
        }
    }

    internal fun applyFocusedState(view: View?, focused: Boolean) {
        view ?: return
        view.isSelected = focused
        view.findViewById<View>(R.id.textView)?.isSelected = focused
    }

    internal fun dispatchDpad(view: View, keyCode: Int, event: KeyEvent): Boolean {
        return onItemDpad?.invoke(view, keyCode, event) == true
    }

    internal fun dispatchDislikedItem(item: HistoryVideoModel) {
        onItemDisliked?.invoke(item)
    }

    internal fun dispatchBlockedUp(upName: String) {
        onUpDisliked?.invoke(upName)
    }

    internal fun dispatchHistoryRecordDeleted(item: HistoryVideoModel) {
        onHistoryRecordDeleted?.invoke(item)
    }

    class ViewHolder(
        private val views: VideoCardViews
    ) : BaseVideoViewHolder(views.root) {

        /**
         * 当前绑定的 Adapter：onBindContentViewHolder 开头刷新为持有者实例，
         * onViewRecycled 清空。ViewHolder 改为静态嵌套类且不捕获创建者闭包，
         * 旧实例销毁后不会经 holder 泄漏。
         */
        internal var boundAdapter: HistoryVideoAdapter? = null

        internal fun clearImage() {
            ImageLoader.clear(views.imageView)
        }

        private var currentItem: HistoryVideoModel? = null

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
            val item = currentItem ?: return
            val video = item.toVideoModel()
            VideoCardMenuDialog(
                context = itemView.context,
                video = video,
                onDislikeVideo = { boundAdapter?.dispatchDislikedItem(item) },
                onDislikeUp = { upName -> boundAdapter?.dispatchBlockedUp(upName) },
                onHistoryRecordDeleted = {
                    boundAdapter?.dispatchHistoryRecordDeleted(item)
                }
            ).show()
        }

        init {
            views.imageView.clipToOutline = true
            views.imageView.outlineProvider = VideoAdapter.VideoViewHolder.coverOutlineProviderFor(views.imageView.resources)
            views.root.setOnClickListener {
                if (longPressTriggered) {
                    longPressTriggered = false
                    return@setOnClickListener
                }
                boundAdapter?.dispatchItemClicked(this, currentItem)
            }
            @SuppressLint("ClickableViewAccessibility")
            views.root.setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> startLongPress()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> cancelLongPress()
                }
                false
            }
            views.root.setOnFocusChangeListener { view, hasFocus ->
                val position = bindingAdapterPosition
                if (position == RecyclerView.NO_POSITION) {
                    return@setOnFocusChangeListener
                }
                val adapter = boundAdapter ?: return@setOnFocusChangeListener
                if (hasFocus) {
                    adapter.dispatchItemFocused(position)
                    adapter.updateFocusedAnchor(view, position)
                    adapter.applyFocusedState(view, true)
                    adapter.dispatchItemFocusedWithView(view, position)
                } else {
                    adapter.applyFocusedState(views.root, false)
                }
            }
            // 边缘导航在 bind 期由 HistoryVideoAdapter.installEdgeNavigation 按当前实例接线
            // （bindSidebarExit 的 null 回调有专属兜底语义，不能在此一次性装桥接 lambda）
            views.textLayer.setOwner(ownerText = "", showAvatar = false, show = false)
            views.textLayer.clearHistoryTrailing()
            views.coverMetaOverlay.bind(
                showPlayCount = false,
                showDanmakuCount = false,
                durationText = "",
                showChargeBadge = false,
                showInteractionBadge = false,
                typeBadgeText = ""
            )
        }

        fun bind(item: HistoryVideoModel, isFocused: Boolean) {
            currentItem = item

            views.root.isSelected = isFocused
            views.textLayer.isSelected = isFocused
            views.textLayer.setTitle(item.title.ifBlank { item.showTitle }, lines = 2)
            val ownerName = item.displayAuthorName
            // 剧集类条目 author_name 为空：第二行对齐官方网页改显分集标题（「第10集」「第8话 庆忌（下）」）
            views.textLayer.setOwner(
                ownerText = ownerName.ifBlank { item.showTitle },
                showAvatar = ownerName.isNotBlank()
            )

            val durationValue = item.duration.coerceAtLeast(0L)
            val progressValue = watchedProgress(item.progress, durationValue)
            if (durationValue > 0L) {
                views.progressBar.visibility = View.VISIBLE
                views.progressBar.max = durationValue.toInt()
                views.progressBar.progress = progressValue.toInt()
            } else {
                views.progressBar.visibility = View.GONE
            }

            val durationText = when {
                isWatchedComplete(progressValue, durationValue) -> views.root.context.getString(R.string.adapter_watched_complete)
                durationValue > 0L -> "${NumberUtils.formatDuration(progressValue)}/${NumberUtils.formatDuration(durationValue)}"
                item.tagName.isNotBlank() -> item.tagName
                else -> ""
            }
            views.textLayer.setHistoryTrailing(
                timeText = TimeUtils.formatHistoryViewTime(views.root.context, item.viewAt),
                deviceDrawableRes = HistoryDeviceIcon.resolve(item.history?.dt ?: 0)?.drawableRes ?: 0
            )
            // 对齐官方：直播条目右上角「直播中」粉底 /「未开播」灰底（badge 缺失时按
            // live_status 定文案），右下时长位不占位，落到分区名；剧集类类型角标粉色
            val isLive = item.history?.business == "live"
            val typeBadgeText: String
            val typeBadgeColor: Int
            if (isLive) {
                if (item.liveStatus == 1) {
                    typeBadgeText = item.badge.ifBlank { views.root.context.getString(R.string.adapter_live_streaming) }
                    typeBadgeColor = VIDEO_BADGE_COLOR_OFFICIAL
                } else {
                    typeBadgeText = item.badge.ifBlank { views.root.context.getString(R.string.adapter_live_not_started) }
                    typeBadgeColor = 0xFF999999.toInt()
                }
            } else {
                typeBadgeText = item.badge
                typeBadgeColor = VIDEO_BADGE_COLOR_OFFICIAL
            }
            views.coverMetaOverlay.bind(
                showPlayCount = false,
                showDanmakuCount = false,
                durationText = durationText,
                showChargeBadge = item.isChargingExclusive,
                showInteractionBadge = item.isSteinsGate,
                typeBadgeText = typeBadgeText,
                typeBadgeColor = typeBadgeColor
            )

            ImageLoader.loadVideoCover(
                imageView = views.imageView,
                url = item.cover.ifBlank { item.covers?.firstOrNull().orEmpty() },
                deferUntilPreDraw = true
            )
        }

    }

    private companion object {
        /**
         * 固定 viewType：历史页列表挂 sharedVideoPool，与其他历史/收藏等实例共享桶。
         * 旧实现按实例自增 viewType，桶永不命中（跨页零复用 + 孤儿桶泄漏）。
         */
        private const val VIEW_TYPE_CONTENT = 0x580100

        fun watchedProgress(rawProgress: Long, duration: Long): Long {
            if (duration <= 0L) return 0L
            return if (rawProgress < 0L) {
                duration
            } else {
                rawProgress.coerceAtMost(duration)
            }
        }

        fun isWatchedComplete(progress: Long, duration: Long): Boolean {
            // 对齐官方"播满才算看完"：progress 到达 duration 才显示已看完，
            // 提前 3 秒标记会与官方历史记录（还差 1 秒时官方显示未看完）不一致
            return duration > 3L && progress >= duration
        }
    }
}
