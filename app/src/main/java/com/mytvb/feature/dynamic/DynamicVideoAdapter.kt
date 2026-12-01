@file:Suppress("SpellCheckingInspection")

package com.mytvb.feature.dynamic

import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.RecyclerView.NO_POSITION
import com.mytvb.R
import com.mytvb.model.video.VideoModel
import com.mytvb.core.ui.base.BaseVideoAdapter
import com.mytvb.core.ui.base.BaseVideoViewHolder
import com.mytvb.core.ui.image.ImageLoader
import com.mytvb.core.common.format.NumberUtils
import com.mytvb.core.common.log.VideoCardPerfLogger
import com.mytvb.core.common.time.TimeUtils
import com.mytvb.core.ui.focus.VideoCardFocusHelper
import com.mytvb.core.ui.video.VideoCardViews
import com.mytvb.core.ui.video.VideoLightCardFactory
import com.mytvb.ui.adapter.VideoAdapter
import com.mytvb.ui.dialog.VideoCardMenuDialog

class DynamicVideoAdapter(
    private val onItemClick: (VideoModel) -> Unit,
    onItemFocused: (Int) -> Unit,
    onLeftEdge: (() -> Boolean)? = null,
    onRightEdge: (() -> Boolean)? = null,
    onItemFocusedWithView: ((View, Int) -> Unit)? = null,
    onItemDpad: ((View, Int, KeyEvent) -> Boolean)? = null,
    onItemsChanged: (() -> Unit)? = null
) : BaseVideoAdapter<VideoModel, DynamicVideoAdapter.ViewHolder>() {

    private val portraitDetectedBvids = mutableSetOf<String>()

    init {
        setShowLoadMore(false)
        this.onItemFocused = onItemFocused
        this.onItemFocusedWithView = onItemFocusedWithView
        this.onLeftEdge = onLeftEdge
        this.onRightEdge = onRightEdge
        this.onItemDpad = onItemDpad
        this.onItemsChanged = onItemsChanged
    }

    override fun itemKey(item: VideoModel): String {
        val bvid = item.bvid
        if (bvid.isNotBlank()) return "bvid:$bvid"
        if (item.aid > 0) return "aid:${item.aid}"
        if (item.cid > 0) return "cid:${item.cid}"
        return "title:${item.title}|cover:${item.coverUrl}"
    }

    override fun areContentsSame(old: VideoModel, new: VideoModel): Boolean = old == new

    override fun setData(list: List<VideoModel>, onCommitted: (() -> Unit)?) {
        setDataDeduplicated(list, onCommitted)
    }


    private fun removeBlockedItems(blockedName: String) {
        removeItems { it.authorName.equals(blockedName, ignoreCase = true) }
    }

    private fun removeDislikedItem(video: VideoModel) {
        removeItems { itemKey(it) == itemKey(video) }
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
            onLeftEdge = onLeftEdge,
            onRightEdge = onRightEdge,
            handleListDpadDown = false,
            chainedListener = holder.keyListener
        )
    }

    internal fun dispatchItemClicked(holder: ViewHolder) {
        val position = holder.bindingAdapterPosition
        if (position == NO_POSITION) return
        focusedPosition = position
        onItemFocused?.invoke(position)
        onItemFocusedWithView?.invoke(holder.itemView, position)
        val item = getItem(position) ?: return
        onItemClick(item)
    }

    internal fun dispatchItemFocused(view: View, position: Int) {
        if (position == NO_POSITION) return
        focusedPosition = position
        onItemFocused?.invoke(position)
        onItemFocusedWithView?.invoke(view, position)
    }

    internal fun dispatchDpad(view: View, keyCode: Int, event: KeyEvent): Boolean {
        return onItemDpad?.invoke(view, keyCode, event) == true
    }

    internal fun dispatchDislikedItem(video: VideoModel) {
        removeDislikedItem(video)
    }

    internal fun dispatchBlockedUp(upName: String) {
        removeBlockedItems(upName)
    }

    override fun onCreateContentViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val views = VideoCardPerfLogger.measureInflate("DynamicVideoAdapter.light") {
            VideoLightCardFactory.create(parent, source = "DynamicVideoAdapter.light")
        }
        return ViewHolder(views)
    }

    override fun getContentItemViewType(position: Int): Int = VIEW_TYPE_CONTENT

    override fun onBindContentViewHolder(holder: ViewHolder, position: Int) {
        // 第一时间挂上当前 Adapter：共享池 holder 可能由别的实例创建（旧页面已销毁），
        // 监听器统一经 boundAdapter 转发，杜绝旧闭包滞留/回调串台
        holder.boundAdapter = this
        installEdgeNavigation(holder)
        val item = getItem(position) ?: return
        VideoCardPerfLogger.measureBind("DynamicVideoAdapter.light") {
            holder.bind(item)
        }
    }

    override fun onViewRecycled(holder: ViewHolder) {
        super.onViewRecycled(holder)
        holder.clearImage()
        holder.boundAdapter = null
    }

    class ViewHolder(
        private val views: VideoCardViews
    ) : BaseVideoViewHolder(views.root) {

        /**
         * 当前绑定的 Adapter：onBindContentViewHolder 开头刷新为持有者实例，
         * onViewRecycled 清空。ViewHolder 改为静态嵌套类且不捕获创建者闭包，
         * 旧实例销毁后不会经 holder 泄漏。
         */
        internal var boundAdapter: DynamicVideoAdapter? = null

        internal fun clearImage() {
            ImageLoader.clear(views.imageView)
        }

        private var currentItem: VideoModel? = null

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

        init {
            views.imageView.clipToOutline = true
            views.imageView.outlineProvider =
                VideoAdapter.VideoViewHolder.coverOutlineProviderFor(views.imageView.resources)
            views.root.setOnClickListener {
                if (longPressTriggered) {
                    longPressTriggered = false
                    return@setOnClickListener
                }
                boundAdapter?.dispatchItemClicked(this)
            }
            views.root.setOnFocusChangeListener { view, hasFocus ->
                if (hasFocus) {
                    boundAdapter?.dispatchItemFocused(view, bindingAdapterPosition)
                }
            }
            @Suppress("ClickableViewAccessibility")
            views.root.setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> startLongPress()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> cancelLongPress()
                }
                false
            }
            // 边缘导航在 bind 期由 DynamicVideoAdapter.installEdgeNavigation 按当前实例接线
            // （bindSidebarExit 的 null 回调有专属兜底语义，不能在此一次性装桥接 lambda）
        }

        override fun showCardMenu() {
            cancelLongPress()
            val adapter = boundAdapter ?: return
            val position = bindingAdapterPosition
            if (position == NO_POSITION || position !in adapter.items.indices) return
            val video = adapter.getItem(position) ?: return
            VideoCardMenuDialog(
                context = itemView.context,
                video = video,
                onDislikeVideo = { adapter.dispatchDislikedItem(video) },
                onDislikeUp = { upName -> adapter.dispatchBlockedUp(upName) }
            ).show()
        }

        fun bind(item: VideoModel) {
            currentItem = item
            val adapter = boundAdapter ?: return
            val ownerName = item.authorName
            val publishText = TimeUtils.formatRelativeTime(views.root.context, item.pubDate)

            val coverUrl: String
            if (item.bangumi != null) {
                views.textLayer.setTitle(item.bangumi.longTitle, lines = 2)
                coverUrl = item.bangumi.cover
            } else {
                views.textLayer.setTitle(item.title, lines = 2)
                coverUrl = item.coverUrl
            }
            views.textLayer.clearHistoryTrailing()
            val ownerLine = if (ownerName.isNotBlank()) {
                if (publishText.isNotBlank()) {
                    "$ownerName · $publishText"
                } else {
                    ownerName
                }
            } else {
                publishText
            }
            ImageLoader.loadVideoCover(
                imageView = views.imageView,
                url = coverUrl,
                deferUntilPreDraw = true,
                onPortraitDetected = if (!item.isPortrait && ownerName.isNotBlank() && item.bvid !in adapter.portraitDetectedBvids) { isPortrait ->
                    if (bindingAdapterPosition != NO_POSITION
                        && currentItem === item && isPortrait
                    ) {
                        if (item.bvid.isNotBlank()) adapter.portraitDetectedBvids.add(item.bvid)
                        views.textLayer.setOwner(
                            ownerText = ownerLine,
                            showAvatar = false,
                            badgeText = views.root.context.getString(R.string.badge_portrait)
                        )
                    }
                } else null
            )

            if (ownerName.isNotBlank()) {
                views.textLayer.setOwner(
                    ownerText = ownerLine,
                    showAvatar = !item.isPortrait,
                    badgeText = if (item.isPortrait) views.root.context.getString(R.string.badge_portrait) else ""
                )
            } else {
                views.textLayer.setOwner(
                    ownerText = ownerLine,
                    showAvatar = false
                )
            }

            views.coverMetaOverlay.bind(
                playCountText = NumberUtils.formatCount(views.root.context, item.viewCount),
                showPlayCount = true,
                danmakuText = NumberUtils.formatCount(views.root.context, item.danmakuCount),
                showDanmakuCount = true,
                durationText = NumberUtils.formatDuration(item.durationValue.coerceAtLeast(0L)),
                // 单UP动态流角标（issue#151）：「动态视频」右上粉标（badge.text 只对
                // 动态视频下发；普通投稿动态为空串不显标）。ViewHolder 复用必须每次
                // 显式传值清旧态，防角标跨卡片残留
                typeBadgeText = item.dynamicBadgeText,
                showChargeBadge = item.isChargingExclusive,
                showInteractionBadge = false,
                // 联合投稿「合作」胶囊（issue#157）：关注动态（desktop feed/video）原生下发
                // is_cooperation；单 UP 动态流没有该字段，恒 false 不显标
                showCoopBadge = item.isUnionVideo
            )
        }
    }

    private companion object {
        /**
         * 固定 viewType：动态页列表挂 sharedVideoPool，与其他动态流实例共享桶。
         * 旧实现按实例自增 viewType，桶永不命中（跨页零复用 + 孤儿桶泄漏）。
         */
        private const val VIEW_TYPE_CONTENT = 0x5A0100
    }
}
