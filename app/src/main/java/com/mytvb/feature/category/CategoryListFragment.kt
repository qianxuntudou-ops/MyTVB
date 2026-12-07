package com.mytvb.feature.category

import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.ViewTreeObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import com.mytvb.model.video.VideoModel
import com.mytvb.ui.adapter.VideoAdapter
import com.mytvb.core.ui.base.BaseListFragment
import com.mytvb.core.ui.base.adaptiveSpanCount
import com.mytvb.core.common.content.ContentFilter
import com.mytvb.core.common.ext.toast
import com.mytvb.core.common.log.AppLog
import com.mytvb.core.ui.focus.tv.TvDataChangeReason
import com.mytvb.core.navigation.VideoRouteNavigator
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.viewModel

class CategoryListFragment : BaseListFragment<VideoModel>(), com.mytvb.ui.activity.MainActivity.OnVideoBlockedListener {
    companion object {
        private const val TAG = "CategoryFocus"
        private const val ARG_CATEGORY_ID = "category_id"
        private const val ARG_CATEGORY_NAME = "category_name"
        private const val CACHE_TTL_MS = 20 * 60 * 1000L

        fun newInstance(categoryId: Int, categoryName: String): CategoryListFragment {
            val fragment = CategoryListFragment()
            val args = Bundle()
            args.putInt(ARG_CATEGORY_ID, categoryId)
            args.putString(ARG_CATEGORY_NAME, categoryName)
            fragment.arguments = args
            return fragment
        }
    }

    private val viewModel: CategoryViewModel by viewModel()
    private var categoryId: Int = 0
    private var pendingRestoreScrollFromCache: Boolean = false

    /** 用户刷新（列表已有内容）落地后回顶 + 焦点刷新到第一项，对齐首页热门 tab。 */
    private var pendingScrollToTopAfterRefresh: Boolean = false
    private var lastFocusedItemKey: String? = null
    override val deferSwipeRefreshUntilFirstDraw: Boolean = true
    override val autoLoad: Boolean = false
    override val enableLoadMoreFocusController: Boolean = false
    override val enableTvListFocusController: Boolean = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        categoryId = arguments?.getInt(ARG_CATEGORY_ID) ?: 0
    }

    override fun createAdapter(): VideoAdapter {
        return VideoAdapter(
            onItemClick = ::onVideoClick,
            onTopEdgeUp = ::focusTopTab,
            onLeftEdge = ::switchToPrevCategoryTab,
            onRightEdge = ::switchToNextCategoryTab,
            onBottomEdgeDown = ::keepCurrentFocus,
            onItemFocusedWithView = { view, position ->
                tvFocusController?.onItemFocused(view, position)
                lastFocusedItemKey = adapter?.stableKeyAt(position)
            },
            onItemDpad = { view, keyCode, event ->
                tvFocusController?.handleKey(view, keyCode, event) == true
            },
            onItemsChanged = {
                notifyTvListDataChanged(TvDataChangeReason.REMOVE_ITEM)
            }
        )
    }

    override fun getSpanCount(): Int = resources.adaptiveSpanCount()

    override fun loadData(page: Int) {
        if (page <= 1) {
            if (viewModel.loading.value) {
                return
            }
            currentPage = 1
            pendingRestoreScrollFromCache = false
            lastFocusedItemKey = null
            hasMore = true
            isLoading = true
            if ((adapter?.contentCount() ?: 0) > 0) {
                // 对齐首页热门 tab 的刷新表现：旧列表保留可见，只转顶部小圈不弹大圈；
                // 数据落地后回顶 + 焦点刷新到第一项（见 videos collect 的 pendingScrollToTopAfterRefresh）
                pendingScrollToTopAfterRefresh = true
                clearTvFocusAnchorForUserRefresh()
                setRefreshing(true)
            } else {
                showLoading(true)
            }
            viewModel.clearError()
            viewModel.loadCategoryVideos(categoryId, forceRefresh = true)
        } else {
            // 追加下一批（滚到底由基类 checkLoadMore 触发）：不弹大圈，
            // 失败 ViewModel 静默且游标不前进，继续滚动自然重试
            if (viewModel.loadingMore.value || viewModel.loading.value) {
                return
            }
            isLoading = true
            viewModel.loadMore(categoryId)
        }
    }

    override fun initView() {
        super.initView()
        adapter?.showLoadMore = false
        installFocusDebugListeners()
    }

    private var globalFocusListener: ViewTreeObserver.OnGlobalFocusChangeListener? = null

    private fun installFocusDebugListeners() {
        val rootView = view ?: return
        globalFocusListener = ViewTreeObserver.OnGlobalFocusChangeListener { oldFocus, newFocus ->
            if (!AppLog.isEnabled) return@OnGlobalFocusChangeListener
            val rv = recyclerView ?: return@OnGlobalFocusChangeListener
            val oldPos = oldFocus?.let { rv.findContainingItemView(it) }?.let { rv.getChildAdapterPosition(it) }
            val newPos = newFocus?.let { rv.findContainingItemView(it) }?.let { rv.getChildAdapterPosition(it) }
            if (oldPos != null || newPos != null) {
                AppLog.d(TAG) {
                    val oldDesc = oldFocus?.let { viewId(it) } ?: "null"
                    val newDesc = newFocus?.let { viewId(it) } ?: "null"
                    "focusChange: $oldDesc(pos=$oldPos) → $newDesc(pos=$newPos)"
                }
            }
        }
        rootView.viewTreeObserver.addOnGlobalFocusChangeListener(globalFocusListener)
    }

    private var childDetachListener: RecyclerView.OnChildAttachStateChangeListener? = null


    private fun isDescendantOf(view: android.view.View, ancestor: android.view.View): Boolean {
        var current: android.view.View? = view
        while (current != null) {
            if (current === ancestor) return true
            current = current.parent as? android.view.View
        }
        return false
    }

    private fun viewId(view: android.view.View): String {
        val idName = try { view.context.resources.getResourceEntryName(view.id) } catch (_: Exception) { "${view.id}" }
        return "${view.javaClass.simpleName}($idName)"
    }

    override fun onPause() {
        saveCurrentScrollState()
        super.onPause()
    }

    override fun onDestroyView() {
        saveCurrentScrollState()
        globalFocusListener?.let {
            view?.viewTreeObserver?.removeOnGlobalFocusChangeListener(it)
        }
        globalFocusListener = null
        childDetachListener?.let {
            recyclerView?.removeOnChildAttachStateChangeListener(it)
        }
        childDetachListener = null
        super.onDestroyView()
    }

    private fun saveCurrentScrollState() {
        if (pendingRestoreScrollFromCache) return
        val rv = recyclerView ?: return
        val lm = layoutManager ?: return
        if ((adapter?.contentCount() ?: 0) <= 0) return
        val firstPos = lm.findFirstVisibleItemPosition()
        if (firstPos == RecyclerView.NO_POSITION) return
        val firstView = lm.findViewByPosition(firstPos)
        val offset = firstView?.let { it.top - rv.paddingTop } ?: 0
        viewModel.saveScrollState(
            rid = categoryId,
            firstVisiblePosition = firstPos,
            firstVisibleOffset = offset,
            focusedItemKey = lastFocusedItemKey
        )
    }

    private fun restoreScrollStateFromCache(itemCount: Int) {
        if (itemCount <= 0) return
        val state = viewModel.getScrollState(categoryId) ?: return
        lastFocusedItemKey = state.focusedItemKey
        if (state.firstVisiblePosition > 0 || state.firstVisibleOffset != 0) {
            val targetPos = state.firstVisiblePosition.coerceIn(0, itemCount - 1)
            // 仅恢复视觉滚动位置，严禁调用 requestFocus() 抢占停留在顶部 TabLayout 的焦点；
            // 用户按 DOWN 进入内容区时由 focusNearestVisibleContent 自然落焦到可见区域。
            layoutManager?.scrollToPositionWithOffset(targetPos, state.firstVisibleOffset)
        }
    }

    override fun scrollToTop() {
        pendingRestoreScrollFromCache = false
        lastFocusedItemKey = null
        super.scrollToTop()
    }

    override fun initObserver() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.videos.collectLatest { rawVideos ->
                    val videos = ContentFilter.filterVideos(requireContext(), rawVideos)
                    isLoading = false
                    setRefreshing(false)
                    // 推荐流语义：刷新后条数与现列表一致（每批条数固定）是常态且内容已换，
                    // 必须重设列表——旧排行榜「条数一致不重设」的提前返回分支已随数据源下线
                    val changeReason = if (pendingScrollToTopAfterRefresh) {
                        TvDataChangeReason.USER_REFRESH
                    } else {
                        TvDataChangeReason.REPLACE_PRESERVE_ANCHOR
                    }
                    adapter?.setData(videos) {
                        if (!isAdded || view == null) return@setData
                        if (pendingScrollToTopAfterRefresh) {
                            // 用户刷新落地：回顶 + 焦点仍在列表内时刷新到第一项（对齐热门）；
                            // 焦点在 tab 栏等列表外位置时不抢焦点
                            pendingScrollToTopAfterRefresh = false
                            scrollToTop()
                            // 同步归零静态缓存滚动位，防止离屏销毁重建后回放到刷新前的旧位置
                            viewModel.saveScrollState(categoryId, firstVisiblePosition = 0, firstVisibleOffset = 0)
                            val rv = recyclerView
                            val focused = activity?.currentFocus
                            if (rv != null && focused != null && rv.findContainingItemView(focused) != null) {
                                rv.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                                    override fun onPreDraw(): Boolean {
                                        rv.viewTreeObserver.removeOnPreDrawListener(this)
                                        if (isAdded && view != null) {
                                            tvFocusController?.requestRefreshFocus(0)
                                        }
                                        return true
                                    }
                                })
                            }
                        } else if (pendingRestoreScrollFromCache && videos.isNotEmpty()) {
                            pendingRestoreScrollFromCache = false
                            restoreScrollStateFromCache(videos.size)
                        } else if (pendingRestoreScrollFromCache && viewModel.hasLoaded.value && !viewModel.loading.value) {
                            pendingRestoreScrollFromCache = false
                        }
                    }
                    notifyTvListDataChanged(changeReason)
                    // 到底后停用基类滚动的加载更多触发
                    hasMore = viewModel.hasMoreToLoad(categoryId)
                    if (videos.isEmpty() && viewModel.hasLoaded.value && !viewModel.loading.value) {
                        showEmpty()
                    } else {
                        showContent()
                        showLoading(false)
                    }
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.loading.collectLatest { loading ->
                    if (loading) {
                        if (adapter?.itemCount == 0) {
                            showContent()
                            showLoading(true)
                        }
                    } else {
                        // 大圈收尾统一由 loading=false 驱动：两次拉取内容完全一致时 StateFlow
                        // 值去重不发射 videos，上面那条 collectLatest 不会跑，圈收不掉；
                        // 同时清 isLoading 残留，避免 onTabSelected 被永远早退
                        isLoading = false
                        showLoading(false)
                        // 刷新小圈（setRefreshing(true) 由 loadData 有内容分支置起）同样在此收尾
                        setRefreshing(false)
                    }
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                // 追加加载收尾：清 isLoading 让基类 checkLoadMore 可再触发，
                // 并按 ViewModel 的到底判定同步 hasMore（失败时保持 true=可重试）
                viewModel.loadingMore.collectLatest { loadingMore ->
                    if (!loadingMore) {
                        isLoading = false
                        hasMore = viewModel.hasMoreToLoad(categoryId)
                    }
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.error.collectLatest { error ->
                    if (!error.isNullOrBlank()) {
                        isLoading = false
                        setRefreshing(false)
                        // 大圈 addView 在根布局末尾（Z 序最顶层），不关会盖住 error 视图的重试按钮
                        showLoading(false)
                        if ((adapter?.contentCount() ?: 0) > 0) {
                            // 对齐热门：刷新失败不打断已加载列表，只 toast 提示（error 视图只给空列表首载失败用）
                            requireContext().toast(error)
                        } else {
                            showError(error)
                        }
                        viewModel.clearError()
                    }
                }
            }
        }
    }

    private fun onVideoClick(video: VideoModel) {
        VideoRouteNavigator.openVideo(
            context = requireContext(),
            video = video,
            playQueue = com.mytvb.ui.activity.PlayerActivity.buildPlayQueue(
                (adapter as? VideoAdapter)?.getItemsSnapshot().orEmpty(),
                video
            )
        )
    }

    override fun onRetryClick() {
        refresh()
    }

    fun onTabSelected() {
        if (!isAdded || view == null || viewModel.loading.value || isLoading) {
            return
        }
        if (adapter?.itemCount == 0) {
            if (viewModel.isCacheStale(categoryId, CACHE_TTL_MS)) {
                pendingRestoreScrollFromCache = false
                loadData(1)
            } else {
                // 离屏 tab 的 Fragment 被 ViewPager2 销毁重建（列表空），但静态缓存里已有
                // 该分区已加载的全部批次且未过期：直接回放，不发请求——推荐流每次内容
                // 都变，重拉会导致「切个 tab 卡片全换」（旧排行榜数据确定感知不到这一点）
                pendingRestoreScrollFromCache = true
                viewModel.loadCategoryVideos(categoryId, forceRefresh = false)
            }
            return
        }
        if (viewModel.isCacheStale(categoryId, CACHE_TTL_MS)) {
            loadData(1)
        }
    }

    override fun focusPrimaryContent(): Boolean {
        if (!isAdded || view == null) {
            return false
        }
        if (viewError?.visibility == View.VISIBLE && buttonRetry?.isShown == true) {
            val handled = buttonRetry?.requestFocus() == true
            return handled
        }
        val handled = super.focusPrimaryContent()
        return handled
    }

    private fun focusTopTab(): Boolean {
        // UP 顶行落"当前选中的分区 tab"（不切页），与首页一致
        return (parentFragment as? CategoryFragment)?.focusSelectedTabFromContent() == true
    }

    /** tab 栏 DOWN 的落点：就近聚焦可见第一项，位置保持不动，半截轻滚补齐。 */
    fun focusNearestVisibleContent(): Boolean {
        return focusNearestVisibleListItem()
    }

    /** 重选 tab 的回顶：滚动到顶并聚焦第一项。 */
    fun scrollToTopAndFocus(): Boolean {
        if (!isAdded || view == null) return false
        scrollToTop()
        val rv = recyclerView ?: return false
        val controller = tvFocusController ?: return false
        rv.post {
            if (isAdded && view != null) {
                controller.requestRefreshFocus(0)
            }
        }
        return true
    }

    private fun switchToPrevCategoryTab(): Boolean {
        return (parentFragment as? CategoryFragment)?.switchAdjacentTabFromContentEdge(-1) == true
    }

    private fun switchToNextCategoryTab(): Boolean {
        return (parentFragment as? CategoryFragment)?.switchAdjacentTabFromContentEdge(1) == true
    }

    private fun keepCurrentFocus(): Boolean {
        val rv = recyclerView ?: return true
        val focused = activity?.currentFocus
        if (focused != null && focused.isAttachedToWindow && isDescendantOf(focused, rv)) {
            return true
        }
        rv.post {
            if (!isAdded || view == null) return@post
            val currentFocus = activity?.currentFocus
            if (currentFocus != null && isDescendantOf(currentFocus, rv)) return@post
            val lm = layoutManager ?: return@post
            val first = lm.findFirstVisibleItemPosition()
            val last = lm.findLastVisibleItemPosition()
            if (first == RecyclerView.NO_POSITION) return@post
            for (pos in last downTo first) {
                val holder = rv.findViewHolderForAdapterPosition(pos)
                if (holder?.itemView?.requestFocus() == true) return@post
            }
        }
        return true
    }

    override fun onVideoBlocked(aid: Long, bvid: String) {
        (adapter as? VideoAdapter)?.removeByVideoId(aid, bvid)
    }
}
