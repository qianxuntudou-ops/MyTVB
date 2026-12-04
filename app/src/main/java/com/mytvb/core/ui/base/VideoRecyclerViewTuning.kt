package com.mytvb.core.ui.base

import androidx.recyclerview.widget.RecyclerView

object VideoRecyclerViewTuning {
    /**
     * mCachedViews 里的 holder 不触发 onViewRecycled，位图一直挂在已 detach 的卡片上；
     * 每个 RecyclerView 最多滞留 8 张（旧值）封面对回收后的内存滞留贡献明显，
     * 降到 2 已足够覆盖小幅来回滚动的复用（跨页复用靠 sharedVideoPool 承接）。
     */
    private const val DEFAULT_ITEM_VIEW_CACHE_SIZE = 2

    /**
     * 跨页共享池单桶上限。TV 一屏视频卡约 8~16 张，32 个 holder 足够覆盖两个整屏，
     * 又能把常驻 Bitmap 内存相对旧值 60 近乎减半。
     */
    private const val DEFAULT_MAX_RECYCLED_VIEWS = 32

    /**
     * 传入 [recycledViewPool] = null 时不挂共享池（保持 RecyclerView 自带私有池，
     * 随页面销毁自动释放）：用于自增 viewType / 不跨页复用的 Adapter（如
     * SearchItemAdapter、HomeLaneAdapter、StaffMemberAdapter），避免它们把
     * 孤儿桶塞进全局 sharedVideoPool（自增 viewType 的桶永远不会被别的实例命中）。
     */
    fun apply(
        recyclerView: RecyclerView,
        adapter: RecyclerView.Adapter<*>,
        itemViewCacheSize: Int = DEFAULT_ITEM_VIEW_CACHE_SIZE,
        recycledViewPool: RecyclerView.RecycledViewPool? = BaseListFragment.sharedVideoPool,
        maxRecycledViews: Int = DEFAULT_MAX_RECYCLED_VIEWS
    ) {
        recyclerView.itemAnimator = null
        recyclerView.setHasFixedSize(true)
        recyclerView.setItemViewCacheSize(itemViewCacheSize)
        val pool = recycledViewPool ?: return
        recyclerView.setRecycledViewPool(pool)
        val viewType = runCatching { adapter.getItemViewType(0) }.getOrNull() ?: return
        pool.setMaxRecycledViews(viewType, maxRecycledViews)
    }
}
