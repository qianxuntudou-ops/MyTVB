package com.mytvb.ui.adapter

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.mytvb.R
import com.mytvb.model.video.HistoryVideoModel
import com.mytvb.core.ui.image.ImageLoader
import com.mytvb.core.common.format.NumberUtils
import com.mytvb.core.common.log.VideoCardPerfLogger
import com.mytvb.core.common.time.TimeUtils
import com.mytvb.core.ui.focus.VideoCardFocusHelper
import com.mytvb.core.ui.focus.tv.TvFocusableAdapter
import com.mytvb.core.ui.video.VideoCardViews
import com.mytvb.core.ui.video.VideoLightCardFactory
import com.mytvb.ui.dialog.VideoCardMenuDialog

class FavoriteHistoryAdapter(
    private val onItemClick: (HistoryVideoModel) -> Unit,
    private val onItemFocused: ((Int) -> Unit)? = null,
    private val onItemFavoriteRemoved: ((HistoryVideoModel) -> Unit)? = null,
    private val onItemFocusedWithView: ((View, Int) -> Unit)? = null,
    private val onItemDpad: ((View, Int, KeyEvent) -> Boolean)? = null,
    private val onItemsChanged: (() -> Unit)? = null
) : ListAdapter<HistoryVideoModel, FavoriteHistoryAdapter.ViewHolder>(DiffCallback), TvFocusableAdapter {

    private var focusedPosition = RecyclerView.NO_POSITION

    init {
        setHasStableIds(true)
    }

    fun setData(newItems: List<HistoryVideoModel>) {
        val deduplicated = newItems.distinctBy(::favoriteHistoryItemKey)
        focusedPosition = focusedPosition
            .takeIf { it != RecyclerView.NO_POSITION && it < deduplicated.size }
            ?: RecyclerView.NO_POSITION
        submitList(deduplicated)
    }

    fun addData(newItems: List<HistoryVideoModel>) {
        val deduplicated = newItems
            .distinctBy(::favoriteHistoryItemKey)
            .filter { incoming ->
                currentList.none { existing ->
                    favoriteHistoryItemKey(existing) == favoriteHistoryItemKey(incoming)
                }
            }
        if (deduplicated.isEmpty()) return
        submitList(currentList + deduplicated)
    }

    fun getItemsSnapshot(): List<HistoryVideoModel> = currentList.toList()

    fun getFocusedPosition(): Int = focusedPosition

    override fun focusableItemCount(): Int = itemCount

    override fun stableKeyAt(position: Int): String? {
        return currentList.getOrNull(position)?.let(::favoriteHistoryItemKey)
    }

    override fun findPositionByStableKey(key: String): Int {
        return currentList.indexOfFirst { favoriteHistoryItemKey(it) == key }
            .takeIf { it >= 0 }
            ?: RecyclerView.NO_POSITION
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val views = VideoCardPerfLogger.measureInflate("FavoriteHistoryAdapter.light") {
            VideoLightCardFactory.create(parent, source = "FavoriteHistoryAdapter.light")
        }
        return ViewHolder(views)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        // 第一时间挂上当前 Adapter：共享池 holder 可能由别的实例创建（旧页面已销毁），
        // 监听器统一经 boundAdapter 转发，杜绝旧闭包滞留/回调串台
        holder.boundAdapter = this
        // touch mode（触摸设备）下不给锚点位视觉状态：focusedPosition 会被 click 记录，
        // 返回后数据刷新 rebind 时按它恢复 selected 会重现孤儿灰底
        holder.bind(getItem(position), position == focusedPosition && !holder.itemView.isInTouchMode)
    }

    override fun getItemViewType(position: Int): Int = VIEW_TYPE_CONTENT

    override fun getItemId(position: Int): Long = favoriteHistoryItemKey(getItem(position)).hashCode().toLong()

    // ===== 事件分发：ViewHolder 不持有创建者闭包，交互经 boundAdapter 转发到当前实例 =====

    /** 卡片点击：position 有效时记录焦点锚点（含视觉态），onItemClick 无条件分发。 */
    internal fun dispatchItemClicked(holder: ViewHolder, item: HistoryVideoModel?) {
        val position = holder.bindingAdapterPosition
        if (position != RecyclerView.NO_POSITION) {
            onItemFocused?.invoke(position)
            updateFocusedAnchor(holder.itemView, position)
        }
        item?.let(onItemClick)
    }

    internal fun dispatchItemFocused(position: Int) {
        onItemFocused?.invoke(position)
    }

    /** 记录焦点锚点：更新 focusedPosition、局部刷新旧锚点、按焦点真实持有态给视觉。 */
    internal fun updateFocusedAnchor(view: View, position: Int) {
        val previous = focusedPosition
        focusedPosition = position
        if (previous != RecyclerView.NO_POSITION && previous != position) {
            notifyItemChanged(previous)
        }
        // click（触摸）与 focus 共用此入口：touch mode 下点击的卡片没有真焦点，
        // 手动 selected 设上后没有失焦回调可清，进播放返回会孤儿残留（同
        // HistoryVideoAdapter cf6ac562）。只在真持有焦点或非 touch mode 时才给视觉。
        if (view.hasFocus() || !view.isInTouchMode) {
            setFocusedState(view, true)
        }
        onItemFocusedWithView?.invoke(view, position)
    }

    internal fun clearFocusedState(view: View) {
        setFocusedState(view, false)
    }

    internal fun dispatchDislikedItem(item: HistoryVideoModel) {
        removeDislikedItem(item)
    }

    internal fun dispatchBlockedUp(upName: String) {
        removeBlockedItems(upName)
    }

    internal fun dispatchFavoriteRemoved(item: HistoryVideoModel) {
        removeDislikedItem(item)
    }

    internal fun dispatchDpad(view: View, keyCode: Int, event: KeyEvent): Boolean {
        return onItemDpad?.invoke(view, keyCode, event) == true
    }

    private fun removeBlockedItems(blockedName: String) {
        val filtered = currentList.filter { !it.displayAuthorName.equals(blockedName, ignoreCase = true) }
        if (filtered.size == currentList.size) return
        submitList(filtered) {
            onItemsChanged?.invoke()
        }
    }

    private fun removeDislikedItem(item: HistoryVideoModel) {
        val key = favoriteHistoryItemKey(item)
        val filtered = currentList.filter { favoriteHistoryItemKey(it) != key }
        if (filtered.size == currentList.size) return
        submitList(filtered) {
            onItemsChanged?.invoke()
        }
    }

    class ViewHolder(
        private val views: VideoCardViews
    ) : RecyclerView.ViewHolder(views.root) {

        /**
         * 当前绑定的 Adapter：onBindViewHolder 开头刷新为持有者实例，onViewRecycled 清空。
         * ViewHolder 不捕获创建者 Adapter 的任何闭包/隐式 this，旧实例销毁后不会经 holder 泄漏。
         */
        internal var boundAdapter: FavoriteHistoryAdapter? = null

        internal fun clearImage() {
            ImageLoader.clear(views.imageView)
        }

        private var currentItem: HistoryVideoModel? = null
        private val handler = Handler(Looper.getMainLooper())
        private var longPressRunnable: Runnable? = null
        private var longPressTriggered = false

        private val keyListener = View.OnKeyListener { view, keyCode, event ->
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

        private fun showCardMenu() {
            cancelLongPress()
            val item = currentItem ?: return
            val video = item.toVideoModel()
            VideoCardMenuDialog(
                context = itemView.context,
                video = video,
                onDislikeVideo = { boundAdapter?.dispatchDislikedItem(item) },
                onDislikeUp = { upName -> boundAdapter?.dispatchBlockedUp(upName) },
                onFavoriteRemoved = { boundAdapter?.dispatchFavoriteRemoved(item) }
            ).show()
        }

        private fun startLongPress() {
            cancelLongPress()
            longPressTriggered = false
            longPressRunnable = Runnable {
                longPressTriggered = true
                showCardMenu()
            }
            handler.postDelayed(longPressRunnable!!, ViewConfiguration.getLongPressTimeout().toLong())
        }

        private fun cancelLongPress() {
            longPressRunnable?.let { handler.removeCallbacks(it) }
            longPressRunnable = null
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
            views.root.setOnFocusChangeListener { _, hasFocus ->
                val position = bindingAdapterPosition
                if (position == RecyclerView.NO_POSITION) {
                    return@setOnFocusChangeListener
                }
                val adapter = boundAdapter ?: return@setOnFocusChangeListener
                if (hasFocus) {
                    adapter.dispatchItemFocused(position)
                    adapter.updateFocusedAnchor(views.root, position)
                } else {
                    adapter.clearFocusedState(views.root)
                }
            }
            VideoCardFocusHelper.bindSidebarExit(
                view = views.root,
                handleListDpadDown = false,
                chainedListener = keyListener
            )
            views.textLayer.setTitle("", lines = 1)
            views.textLayer.setOwner(ownerText = "", showAvatar = false, show = false)
            views.textLayer.clearHistoryTrailing()
            views.coverMetaOverlay.bind(
                showPlayCount = false,
                showDanmakuCount = false,
                durationText = "",
                showChargeBadge = false,
                showInteractionBadge = false
            )
        }

        fun bind(item: HistoryVideoModel, isFocused: Boolean) {
            currentItem = item
            views.root.isSelected = isFocused
            views.textLayer.isSelected = isFocused
            views.textLayer.setTitle(item.title.ifBlank { item.showTitle }, lines = 1)
            // 观看进度对齐历史卡片：收藏夹接口（fav/resource/list）实测不下发 progress
            // （恒为 0），有进度才显示轨道，避免空槽误导；接口将来下发即自动生效
            val durationValue = item.duration.coerceAtLeast(0L)
            val progressValue = watchedProgress(item.progress, durationValue)
            if (durationValue > 0L && progressValue > 0L) {
                views.progressBar.visibility = View.VISIBLE
                views.progressBar.max = durationValue.toInt()
                views.progressBar.progress = progressValue.toInt()
            } else {
                views.progressBar.visibility = View.GONE
            }
            val authorName = item.displayAuthorName
            val hasAuthorName = authorName.isNotBlank()
            views.textLayer.setOwner(
                ownerText = formatFavoriteOwnerLine(item),
                showAvatar = hasAuthorName,
                badgeText = if (!hasAuthorName && item.isPortrait) {
                    views.root.context.getString(R.string.adapter_portrait)
                } else ""
            )
            views.textLayer.clearHistoryTrailing()

            val stat = item.cntInfo
            val durationText = when {
                isWatchedComplete(progressValue, durationValue) ->
                    views.root.context.getString(R.string.adapter_watched_complete)
                progressValue > 0L ->
                    "${NumberUtils.formatDuration(progressValue)}/${NumberUtils.formatDuration(durationValue)}"
                durationValue > 0L -> NumberUtils.formatDuration(durationValue)
                else -> ""
            }
            views.coverMetaOverlay.bind(
                playCountText = stat?.let { NumberUtils.formatCount(views.root.context, it.play) }.orEmpty(),
                showPlayCount = stat != null,
                danmakuText = stat?.let { NumberUtils.formatCount(views.root.context, it.danmaku) }.orEmpty(),
                showDanmakuCount = stat != null,
                durationText = durationText,
                showChargeBadge = item.isChargingExclusive,
                showInteractionBadge = item.isSteinsGate
            )

            ImageLoader.loadVideoCover(
                imageView = views.imageView,
                url = item.cover,
                deferUntilPreDraw = true
            )
        }

        private fun formatFavoriteOwnerLine(item: HistoryVideoModel): String {
            val favoriteTime = TimeUtils.formatRelativeTime(views.root.context, item.favTime)
                .takeIf { it.isNotBlank() }
                ?.let { views.root.context.getString(R.string.adapter_favorited_at_format, it) }
                .orEmpty()
            return listOf(item.displayAuthorName, favoriteTime)
                .filter { it.isNotBlank() }
                .joinToString(" · ")
        }
    }

    override fun onViewRecycled(holder: ViewHolder) {
        setFocusedState(holder.itemView, false)
        super.onViewRecycled(holder)
        holder.clearImage()
        holder.boundAdapter = null
    }

    private fun setFocusedState(view: View?, focused: Boolean) {
        view ?: return
        view.isSelected = focused
        view.findViewById<View>(R.id.textView)?.isSelected = focused
    }

    companion object {
        /**
         * 固定 viewType：收藏页列表挂 sharedVideoPool，与历史/推荐等其他实例共享桶。
         * 旧实现按实例自增 viewType，桶永不命中（跨页零复用 + 孤儿桶泄漏）。
         */
        private const val VIEW_TYPE_CONTENT = 0x590100

        // 与 HistoryVideoAdapter 同语义的进度清洗：负进度视为看完，正进度钳到时长内
        private fun watchedProgress(rawProgress: Long, duration: Long): Long {
            if (duration <= 0L) return 0L
            return if (rawProgress < 0L) {
                duration
            } else {
                rawProgress.coerceAtMost(duration)
            }
        }

        // 对齐官方"播满才算看完"：progress 到达 duration 才显示已看完
        private fun isWatchedComplete(progress: Long, duration: Long): Boolean {
            return duration > 3L && progress >= duration
        }

        private val DiffCallback = object : DiffUtil.ItemCallback<HistoryVideoModel>() {
            override fun areItemsTheSame(oldItem: HistoryVideoModel, newItem: HistoryVideoModel): Boolean {
                return favoriteHistoryItemKey(oldItem) == favoriteHistoryItemKey(newItem)
            }

            override fun areContentsTheSame(oldItem: HistoryVideoModel, newItem: HistoryVideoModel): Boolean {
                return oldItem == newItem
            }
        }
    }
}

private fun favoriteHistoryItemKey(item: HistoryVideoModel): String {
    return when {
        item.bvid.isNotBlank() -> "bvid:${item.bvid}"
        (item.history?.oid ?: 0L) > 0L -> "aid:${item.history?.oid}"
        else -> "title:${item.title}|cover:${item.cover}"
    }
}
