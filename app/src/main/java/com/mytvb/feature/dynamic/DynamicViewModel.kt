package com.mytvb.feature.dynamic

import android.util.LruCache
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mytvb.core.common.settings.AppSettingsDataStore
import com.mytvb.model.user.FollowingModel
import com.mytvb.model.video.VideoModel
import com.mytvb.model.video.toVideoModel
import com.mytvb.repository.UserRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import android.os.SystemClock
import com.mytvb.core.common.log.AppLog

class DynamicViewModel(
    private val userRepository: UserRepository,
    private val appSettings: AppSettingsDataStore
) : ViewModel() {
    private var lastLoadedAt = 0L

    enum class ScreenState {
        Content,
        NotLoggedIn,
        Error
    }

    enum class DynamicStatus {
        Idle,
        Content,
        NotLoggedIn,
        NoFollowing,
        Empty,
        Error
    }

    companion object {
        private const val TAG = "DynamicVM"
        private const val ALL_DYNAMIC_ID = "0"
        private const val FOLLOWING_PAGE_SIZE = 50
        // 动态页 UP 主排序设置（issue#142），与 SettingsFragment.KEY_DYNAMIC_UP_SORT 同键
        private const val KEY_DYNAMIC_UP_SORT = "dynamic_up_sort"
        private const val UP_SORT_MOST_VISITED = "最常访问"
        // x/relation/followings 的 order_type=attention 即「最常访问」，留空/缺省为关注顺序
        private const val ORDER_TYPE_ATTENTION = "attention"

        // 动态流起始页全被非视频动态（图文/转发/番剧）占满时最多自动续翻的空页数（issue#151）
        private const val MAX_EMPTY_PAGE_SKIPS = 2
    }

    private val _followingList = MutableStateFlow<List<FollowingModel>>(emptyList())
    val followingList: StateFlow<List<FollowingModel>> = _followingList.asStateFlow()

    private val _videos = MutableStateFlow<List<VideoModel>>(emptyList())
    val videos: StateFlow<List<VideoModel>> = _videos.asStateFlow()

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _hasMoreVideos = MutableStateFlow(true)
    val hasMoreVideos: StateFlow<Boolean> = _hasMoreVideos.asStateFlow()

    private val _status = MutableStateFlow(DynamicStatus.Idle)
    val status: StateFlow<DynamicStatus> = _status.asStateFlow()

    private val _screenState = MutableStateFlow(ScreenState.Content)
    val screenState: StateFlow<ScreenState> = _screenState.asStateFlow()

    private val _loadedPage = MutableStateFlow(0)
    val loadedPage: StateFlow<Int> = _loadedPage.asStateFlow()

    private var currentUpId: String = ""
    // 网页版 v1 动态流翻页游标（数字字符串；空串表示到头，不可用 Long）
    private var currentAllDynamicOffset: String? = null
    private var currentUpDynamicOffset: String? = null
    private var currentPage = 0
    private var currentUserMid: Long = 0L
    private var hasFollowingUsers = false
    private var currentVideoItems: List<VideoModel> = emptyList()
    private var followingPage = 0
    private var followingTotal = 0
    private var followingHasMore = false
    private var followingLoading = false
    private val loadedFollowingMidIds = linkedSetOf<Long>()

    private data class CachedUpVideos(
        val videos: List<VideoModel>,
        val page: Int,
        val hasMore: Boolean,
        /** 翻页游标：缓存命中恢复后加载下一页必须续用 */
        val offset: String? = null
    )

    private val videoCache = LruCache<String, CachedUpVideos>(15)
    private var loadJob: Job? = null
    private var preloadJob: Job? = null
    private var followingLoadJob: Job? = null
    private var lastPageSize = 20
    private var loadGeneration = 0
    // 当前关注列表实际使用的排序参数（null=关注顺序）；设置变更后据此判断是否要整体重拉
    private var appliedOrderType: String? = null

    private fun desiredOrderType(): String? =
        if (appSettings.getCachedString(KEY_DYNAMIC_UP_SORT) == UP_SORT_MOST_VISITED) {
            ORDER_TYPE_ATTENTION
        } else {
            null
        }

    /** 设置页改了排序后由宿主在 onResume 调用，返回 true 表示需要重载关注列表（issue#142）。 */
    fun hasUpSortChanged(): Boolean = desiredOrderType() != appliedOrderType

    /**
     * 取关后从已加载的关注 UP 列表本地移除该人：接口有短缓存，立刻重拉可能仍返回旧数据，
     * 本地移除是确定性操作（保留用户自定义排序，不整表重拉）。
     */
    fun removeFollowingByMid(mid: Long) {
        if (mid <= 0L) return
        _followingList.value = _followingList.value.filterNot { it.mid == mid }
    }

    fun loadFollowingList() {
        val orderType = desiredOrderType()
        if (followingLoadJob?.isActive == true) {
            // 排序未变则沿用现有任务；排序刚被改掉则作废旧任务按新顺序重拉
            if (orderType == appliedOrderType) return
            followingLoadJob?.cancel()
        }
        appliedOrderType = orderType
        if (!userRepository.isLoggedIn()) {
            _loading.value = false
            _error.value = null
            _followingList.value = emptyList()
            _videos.value = emptyList()
            _hasMoreVideos.value = false
            currentVideoItems = emptyList()
            currentUpId = ""
            currentAllDynamicOffset = null
            currentUpDynamicOffset = null
            currentPage = 0
            currentUserMid = 0L
            hasFollowingUsers = false
            followingPage = 0
            followingTotal = 0
            followingHasMore = false
            followingLoading = false
            loadedFollowingMidIds.clear()
            _status.value = DynamicStatus.NotLoggedIn
            _screenState.value = ScreenState.NotLoggedIn
            return
        }

        followingLoadJob = viewModelScope.launch {
            AppLog.i(TAG, "DYN D0 loadFollowingList start")
            _loading.value = true
            _error.value = null
            _status.value = DynamicStatus.Idle
            _screenState.value = ScreenState.Content
            currentUserMid = 0L
            followingPage = 0
            followingTotal = 0
            followingHasMore = false
            followingLoading = false
            loadedFollowingMidIds.clear()

            val defaultItems = listOf(
                FollowingModel(
                    mid = 0,
                    uname = "全部动态"
                )
            )

            val midStartMs = SystemClock.elapsedRealtime()
            userRepository.resolveCurrentUserMid()
                .onSuccess { mid ->
                    currentUserMid = mid
                    AppLog.i(TAG, "DYN D1 resolveMid end elapsed=${SystemClock.elapsedRealtime() - midStartMs}ms mid=$mid")
                    launch { loadFollowingPage(mid, 1, defaultItems, orderType) }
                    launch { selectUp(ALL_DYNAMIC_ID, lastPageSize) }
                }
                .onFailure { exception ->
                    AppLog.w(TAG, "DYN D1 resolveMid failed elapsed=${SystemClock.elapsedRealtime() - midStartMs}ms err=${exception.message}")
                    _loading.value = false
                    _followingList.value = defaultItems
                    _videos.value = emptyList()
                    currentVideoItems = emptyList()
                    _error.value = exception.message
                    _status.value = DynamicStatus.Error
                    _screenState.value = ScreenState.Error
                }
        }
    }

    private suspend fun loadFollowingPage(
        mid: Long,
        page: Int,
        defaultItems: List<FollowingModel>,
        orderType: String?
    ) {
        val startMs = SystemClock.elapsedRealtime()
        AppLog.i(TAG, "DYN D2 getFollowing start mid=$mid page=$page order=${orderType ?: "default"}")
        userRepository.getFollowing(mid, page, FOLLOWING_PAGE_SIZE, orderType)
            .onSuccess { followingResponse ->
                AppLog.i(TAG, "DYN D3 getFollowing end elapsed=${SystemClock.elapsedRealtime() - startMs}ms success=${followingResponse.isSuccess}")
                _loading.value = false
                if (followingResponse.isSuccess) {
                    val wrapper = followingResponse.data
                    val list = wrapper?.list.orEmpty()
                    followingTotal = wrapper?.total ?: 0
                    hasFollowingUsers = followingTotal > 0 || list.isNotEmpty()
                    applyFollowingItems(
                        defaultItems = defaultItems,
                        items = list,
                        page = if (list.isNotEmpty()) page else 0,
                        total = followingTotal
                    )
                    lastLoadedAt = System.currentTimeMillis()
                    _status.value = DynamicStatus.Idle
                    _error.value = null
                    _screenState.value = ScreenState.Content
                } else {
                    _followingList.value = defaultItems
                    _error.value = followingResponse.errorMessage
                    _videos.value = emptyList()
                    currentVideoItems = emptyList()
                    _status.value = DynamicStatus.Error
                    _screenState.value = ScreenState.Error
                }
            }
            .onFailure { exception ->
                AppLog.w(TAG, "DYN D3 getFollowing failed elapsed=${SystemClock.elapsedRealtime() - startMs}ms err=${exception.message}")
                _loading.value = false
                    _followingList.value = defaultItems
                    hasFollowingUsers = false
                    followingTotal = 0
                    _error.value = exception.message
                    _videos.value = emptyList()
                    currentVideoItems = emptyList()
                _status.value = DynamicStatus.Error
                _screenState.value = ScreenState.Error
            }
    }

    fun loadMoreFollowingIfNeeded() {
        if (currentUserMid <= 0L || !userRepository.isLoggedIn() || followingLoading || !followingHasMore) {
            return
        }

        val nextPage = followingPage + 1
        followingLoading = true

        viewModelScope.launch {
            userRepository.getFollowing(currentUserMid, nextPage, FOLLOWING_PAGE_SIZE, appliedOrderType)
                .onSuccess { response ->
                    if (response.isSuccess) {
                        val wrapper = response.data
                        val pageItems = wrapper?.list.orEmpty()
                        followingTotal = wrapper?.total ?: followingTotal
                        followingPage = nextPage
                        if (pageItems.isNotEmpty()) {
                            val appendedItems = pageItems.filter { loadedFollowingMidIds.add(it.mid) }
                            if (appendedItems.isNotEmpty()) {
                                _followingList.value += appendedItems
                            }
                        }
                        followingHasMore = shouldLoadMoreFollowing()
                    } else {
                        followingHasMore = false
                    }
                    followingLoading = false
                }
                .onFailure {
                    followingLoading = false
                }
        }
    }

    fun selectUp(upId: String, pageSize: Int, forceRefresh: Boolean = false) {
        if (upId.isBlank()) {
            return
        }
        if (!forceRefresh && upId == currentUpId && (currentPage > 0 || loadJob?.isActive == true)) {
            return
        }

        lastPageSize = pageSize
        loadGeneration++
        loadJob?.cancel()
        preloadJob?.cancel()
        currentUpId = upId
        currentPage = 0
        currentAllDynamicOffset = null
        currentUpDynamicOffset = null
        _loadedPage.value = 0
        _hasMoreVideos.value = true
        _screenState.value = ScreenState.Content

        if (!forceRefresh) {
            val cached = videoCache.get(upId)
            if (cached != null) {
                AppLog.i(TAG, "DYN D4 selectUp cache hit upId=$upId items=${cached.videos.size}")
                loadJob = null
                currentVideoItems = cached.videos
                currentPage = cached.page
                if (upId == ALL_DYNAMIC_ID) {
                    currentAllDynamicOffset = cached.offset
                } else {
                    currentUpDynamicOffset = cached.offset
                }
                _hasMoreVideos.value = cached.hasMore
                _loadedPage.value = cached.page
                _status.value = resolveStatus(upId, cached.videos)
                _videos.value = cached.videos
                _loading.value = false
                return
            }
        }

        currentVideoItems = emptyList()
        _videos.value = emptyList()
        loadNextPage(pageSize)
    }

    fun loadNextPage(pageSize: Int) {
        if (currentUpId.isBlank() || !_hasMoreVideos.value) {
            return
        }
        if (loadJob?.isActive == true) {
            return
        }

        val nextPage = currentPage + 1
        val gen = loadGeneration
        loadJob = viewModelScope.launch {
            val startMs = SystemClock.elapsedRealtime()
            AppLog.i(TAG, "DYN D4 selectUp network start upId=$currentUpId page=$nextPage")
            _loading.value = true
            _error.value = null
            if (currentPage == 0) {
                _status.value = DynamicStatus.Idle
                _screenState.value = ScreenState.Content
            }

            val isAllDynamic = currentUpId == ALL_DYNAMIC_ID

            try {
                loadDynamicFeedPages(isAllDynamic, nextPage, startMs)
            } finally {
                if (gen == loadGeneration) {
                    _loading.value = false
                }
            }
        }
    }

    /**
     * 网页版 v1 动态流加载（全部动态 v1/feed/all + 单 UP 动态 v1/feed/space，issue#151/#172）：
     * 两者响应结构同构，均携带 listOnlyfans 特性以返回充电专属视频，并由映射层直接解析
     * 充电专属 / 合作视频 / 动态视频原生标识。若整页均为图文/转发等非视频动态且还有游标，
     * 最多自动续翻 [MAX_EMPTY_PAGE_SKIPS] 页；游标缺失时禁止继续防重复刷首屏。
     */
    private suspend fun loadDynamicFeedPages(
        isAllDynamic: Boolean,
        nextPage: Int,
        startMs: Long
    ) {
        var page = nextPage
        var offset: String? = if (nextPage > 1) {
            if (isAllDynamic) currentAllDynamicOffset else currentUpDynamicOffset
        } else {
            null
        }
        var emptyPagesSkipped = 0
        val logName = if (isAllDynamic) "getAllDynamic" else "getUpDynamicFeed"
        while (true) {
            val result = if (isAllDynamic) {
                userRepository.getAllDynamic(page = page, offset = offset)
            } else {
                userRepository.getUpDynamicFeed(
                    hostMid = currentUpId.toLongOrNull() ?: 0L,
                    offset = offset
                )
            }
            if (result.isFailure) {
                if (nextPage == 1) {
                    currentVideoItems = emptyList()
                    _videos.value = emptyList()
                }
                _hasMoreVideos.value = false
                _error.value = result.exceptionOrNull()?.message
                _status.value = resolveStatus(currentUpId, currentVideoItems)
                return
            }
            val response = result.getOrNull() ?: return
            if (!response.isSuccess) {
                if (nextPage == 1) {
                    currentVideoItems = emptyList()
                    _videos.value = emptyList()
                }
                _hasMoreVideos.value = false
                _error.value = response.errorMessage
                _status.value = resolveStatus(currentUpId, currentVideoItems)
                return
            }
            val data = response.data
            val rawItems = data?.items.orEmpty()
            // 只渲染视频类动态（含普通投稿/充电专属/合作/动态视频），图文/转发/文字过滤掉
            val items = rawItems.mapNotNull { it.toVideoModel() }
            val nextOffset = data?.offset.orEmpty()
            AppLog.i(
                TAG,
                "DYN D5 $logName end elapsed=${SystemClock.elapsedRealtime() - startMs}ms page=$page raw=${rawItems.size} items=${items.size} charging=${items.count { it.isChargingExclusive }} dynamic=${items.count { it.dynamicBadgeText.isNotBlank() }} hasMore=${data?.hasMore} offset=$nextOffset"
            )
            // 游标缺失即视为到头，不带 offset 重发会重复下发第一页
            val hasMore = data?.hasMore == true && nextOffset.isNotBlank()
            if (items.isEmpty() && hasMore && emptyPagesSkipped < MAX_EMPTY_PAGE_SKIPS) {
                emptyPagesSkipped++
                offset = nextOffset
                page++
                continue
            }
            currentVideoItems = if (nextPage == 1) items else currentVideoItems + items
            lastLoadedAt = System.currentTimeMillis()
            _hasMoreVideos.value = hasMore
            if (hasMore) {
                if (isAllDynamic) {
                    currentAllDynamicOffset = nextOffset
                } else {
                    currentUpDynamicOffset = nextOffset
                }
            }
            currentPage = page
            _loadedPage.value = page
            _videos.value = items
            _status.value = resolveStatus(currentUpId, currentVideoItems)
            _screenState.value = ScreenState.Content
            if (nextPage == 1) {
                videoCache.put(
                    currentUpId,
                    CachedUpVideos(items, page, hasMore, nextOffset.takeIf { hasMore })
                )
                schedulePreload()
            }
            return
        }
    }

    private fun schedulePreload() {
        preloadJob?.cancel()
        preloadJob = viewModelScope.launch {
            val list = _followingList.value
            if (list.isEmpty()) return@launch
            val currentIndex = list.indexOfFirst { it.mid.toString() == currentUpId }
            if (currentIndex < 0) return@launch

            val candidates = mutableListOf<FollowingModel>()
            list.getOrNull(currentIndex + 1)?.let { candidates.add(it) }
            list.getOrNull(currentIndex - 1)?.takeIf { it.mid != 0L }?.let { candidates.add(it) }

            for (up in candidates) {
                val upId = up.mid.toString()
                if (upId == ALL_DYNAMIC_ID || videoCache.get(upId) != null) continue
                userRepository.getUpDynamicFeed(up.mid)
                    .onSuccess { response ->
                        if (response.isSuccess) {
                            val data = response.data
                            val items = data?.items.orEmpty().mapNotNull { it.toVideoModel() }
                            if (items.isNotEmpty()) {
                                val nextOffset = data?.offset.orEmpty()
                                val hasMore = data?.hasMore == true && nextOffset.isNotBlank()
                                videoCache.put(
                                    upId,
                                    CachedUpVideos(items, 1, hasMore, nextOffset.takeIf { hasMore })
                                )
                            }
                        }
                    }
            }
        }
    }

    private fun resolveStatus(upId: String, items: List<VideoModel>): DynamicStatus {
        if (items.isNotEmpty()) {
            return DynamicStatus.Content
        }
        if (upId == ALL_DYNAMIC_ID && !hasFollowingUsers) {
            return DynamicStatus.NoFollowing
        }
        return DynamicStatus.Empty
    }

    private fun applyFollowingItems(
        defaultItems: List<FollowingModel>,
        items: List<FollowingModel>,
        page: Int,
        total: Int
    ) {
        loadedFollowingMidIds.clear()
        val uniqueItems = items.filter { loadedFollowingMidIds.add(it.mid) }
        _followingList.value = defaultItems + uniqueItems
        followingPage = page
        followingHasMore = when {
            total > 0 -> loadedFollowingMidIds.size < total
            else -> uniqueItems.size >= FOLLOWING_PAGE_SIZE
        }
    }

    fun shouldRefresh(ttlMs: Long): Boolean {
        if (_screenState.value != ScreenState.Content || _followingList.value.isEmpty()) {
            return true
        }
        return System.currentTimeMillis() - lastLoadedAt >= ttlMs
    }

    override fun onCleared() {
        super.onCleared()
        loadJob?.cancel()
        preloadJob?.cancel()
        followingLoadJob?.cancel()
        videoCache.evictAll()
        AppLog.i(TAG, "onCleared: keep global ImageLoader memory cache, only clear dynamic page cache")
        _followingList.value = emptyList()
        _videos.value = emptyList()
        currentVideoItems = emptyList()
        loadedFollowingMidIds.clear()
    }

    private fun shouldLoadMoreFollowing(): Boolean {
        return when {
            followingTotal > 0 -> loadedFollowingMidIds.size < followingTotal
            else -> loadedFollowingMidIds.isNotEmpty() && loadedFollowingMidIds.size % FOLLOWING_PAGE_SIZE == 0
        }
    }
}
