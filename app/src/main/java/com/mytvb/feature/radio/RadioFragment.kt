package com.mytvb.feature.radio

import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.tabs.TabLayout
import com.mytvb.R
import com.mytvb.core.common.log.AppLog
import com.mytvb.core.common.settings.AppSettingsDataStore
import com.mytvb.core.ui.base.AppToast
import com.mytvb.core.ui.base.OnBackPressedHandler
import com.mytvb.core.ui.base.isPortraitScreen
import com.mytvb.core.ui.decoration.GridSpacingItemDecoration
import com.mytvb.core.ui.image.ImageLoader
import com.mytvb.core.ui.layout.WrapContentGridLayoutManager
import com.mytvb.core.ui.tab.enableDirectTabNavigation
import com.mytvb.core.ui.tab.focusSelectedTab
import com.mytvb.databinding.FragmentRadioBinding
import com.mytvb.feature.radio.data.RadioCatalogRepository
import com.mytvb.feature.radio.data.RadioFavoriteStore
import com.mytvb.feature.radio.data.RadioRankSource
import com.mytvb.feature.radio.model.RadioCategory
import com.mytvb.feature.radio.model.RadioGenre
import com.mytvb.feature.radio.model.RadioProvince
import com.mytvb.feature.radio.model.RadioStation
import com.mytvb.feature.radio.player.RadioPlaybackStatus
import com.mytvb.feature.radio.player.RadioPlayerController
import com.mytvb.feature.radio.ui.RadioGenreAdapter
import com.mytvb.feature.radio.ui.RadioProvinceAdapter
import com.mytvb.feature.radio.ui.RadioStationAdapter
import com.mytvb.ui.activity.MainActivity
import com.mytvb.ui.fragment.main.MainNavigationViewModel
import com.mytvb.ui.fragment.main.MainTabFocusTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.mp.KoinPlatform

/**
 * 网络收音机主页面（侧栏「广播」tab）：
 * 顶部五页签（中央广播 / 地方台 / 网络台 / 分类 / 我的收藏）+ 省份/分类筛选 chip + 四列电台列表。
 * OK 正在播的台 = 播放/暂停切换，长按 = 收藏；线路失败由 RadioFallbackPolicy 自动换线。
 */
class RadioFragment : Fragment(), MainTabFocusTarget, OnBackPressedHandler {

    private enum class ListStatus { LOADING, READY, EMPTY, ERROR }

    private var _binding: FragmentRadioBinding? = null
    private val binding get() = _binding!!
    private val mainNavigationViewModel: MainNavigationViewModel by activityViewModels()

    private var currentTab: Int = TAB_NATIONAL
    private var provinces: List<RadioProvince> = emptyList()
    private var selectedProvince: RadioProvince? = null
    private var rememberedProvinceCode: String? = null
    private var genres: List<RadioGenre> = emptyList()
    private var selectedGenre: RadioGenre? = null
    private var rememberedGenreId: String? = null
    private var stations: List<RadioStation> = emptyList()
    private var favoriteIds: Set<String> = emptySet()
    private var listStatus: ListStatus = ListStatus.LOADING
    private var errorToastShown: Boolean = false

    private var lastFocusedPosition: Int = 0
    private var chipFocusSeq: Int = 0
    private var loadGeneration: Long = 0L
    private var loadJob: Job? = null

    private val repository: RadioCatalogRepository get() = RadioCatalogRepository.instance
    private val favoriteStore: RadioFavoriteStore get() = RadioFavoriteStore.instance
    private val playerController: RadioPlayerController get() = RadioPlayerController.instance

    private val stationAdapter = RadioStationAdapter(
        onClick = ::playStation,
        onLongClick = ::toggleFavorite,
        onItemFocused = { position -> lastFocusedPosition = position },
        onTopEdgeUp = ::focusAboveStationList,
        onLeftEdge = ::focusSidebar,
        onBottomEdgeDown = { true },
    )

    private val provinceAdapter = RadioProvinceAdapter(
        onSelect = ::onProvinceSelected,
        onTopEdgeUp = ::focusTopTab,
        onDownToList = { focusStationListOrFallback(); true },
        onLeftEdge = ::focusSidebar,
        onRightEdge = { true },
    )

    private val genreAdapter = RadioGenreAdapter(
        onSelect = ::onGenreSelected,
        onTopEdgeUp = ::focusTopTab,
        onDownToList = { focusStationListOrFallback(); true },
        onLeftEdge = ::focusSidebar,
        onRightEdge = { true },
    )

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentRadioBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setupTabs()
        setupProvinceList()
        setupGenreList()
        setupStationList()
        setupRetryButton()
        observePlaybackState()
        observeNavigationEvents()
        val cachedRanks = RadioRankSource.instance.loadCached()
        repository.setLineRanks(cachedRanks)
        loadTab(currentTab)
        refreshLineRanks(cachedRanks)
    }

    /** 后台拉取最新云端线路音质排名，若比缓存更新则重新应用排序。 */
    private fun refreshLineRanks(previousRanks: Map<String, List<String>>) {
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val fresh = RadioRankSource.instance.fetchAndCache()
                if (fresh.isNotEmpty() && fresh != previousRanks) {
                    withContext(Dispatchers.Main) {
                        if (_binding == null) return@withContext
                        repository.setLineRanks(fresh)
                        loadTab(currentTab)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG, "刷新线路音质排名失败", e)
            }
        }
    }

    override fun focusEntryFromMainTab(): Boolean {
        if (_binding == null) return false
        // 与其他页面统一：进入电台页直接落第一个电台（issue#190 5），
        // 列表未就绪（加载中/空）才退回页签，保证焦点不丢。
        return focusStationListOrFallback() || focusTopTab()
    }

    override fun onBackPressed(): Boolean {
        val currentBinding = _binding ?: return false
        if (!currentBinding.root.hasFocus()) {
            return false
        }
        if (currentBinding.tabRadio.hasFocus()) {
            return false
        }
        val inContentArea = currentBinding.rvRadioStations.hasFocus() ||
            currentBinding.rvRadioProvinces.hasFocus() ||
            currentBinding.rvRadioGenres.hasFocus() ||
            currentBinding.emptyRadio.hasFocus()
        if (inContentArea) {
            return focusTopTab()
        }
        return false
    }

    override fun onDestroyView() {
        (activity as? MainActivity)?.setRadioSidebarPlaying(false)
        chipFocusSeq++
        loadJob?.cancel()
        loadJob = null
        super.onDestroyView()
        _binding = null
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        updateSidebarPlayingIndicator()
    }

    private fun setupTabs() {
        val tabTitles = intArrayOf(
            R.string.radio_tab_national,
            R.string.radio_tab_local,
            R.string.radio_tab_online,
            R.string.radio_tab_genre,
            R.string.radio_tab_favorite,
        )
        tabTitles.forEach { titleRes ->
            binding.tabRadio.addTab(binding.tabRadio.newTab().setText(titleRes))
        }
        binding.tabRadio.getTabAt(currentTab)?.select()
        binding.tabRadio.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                if (tab.position != currentTab) {
                    lastFocusedPosition = 0
                    loadTab(tab.position)
                }
            }

            override fun onTabUnselected(tab: TabLayout.Tab) = Unit

            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })
        binding.tabRadio.enableDirectTabNavigation(
            onNavigateDown = ::focusFromTabsDown,
            onNavigateUp = { true },
            onEdgeLeft = ::focusSidebar,
            onEdgeRight = { true },
            autoSwitchOnFocus = true,
        )
    }

    private fun setupProvinceList() {
        binding.rvRadioProvinces.layoutManager = LinearLayoutManager(
            requireContext(),
            RecyclerView.HORIZONTAL,
            false,
        )
        binding.rvRadioProvinces.adapter = provinceAdapter
        binding.rvRadioProvinces.itemAnimator = null
    }

    private fun setupGenreList() {
        binding.rvRadioGenres.layoutManager = LinearLayoutManager(
            requireContext(),
            RecyclerView.HORIZONTAL,
            false,
        )
        binding.rvRadioGenres.adapter = genreAdapter
        binding.rvRadioGenres.itemAnimator = null
    }

    private fun setupStationList() {
        val spanCount = if (resources.isPortraitScreen()) 2 else STATION_SPAN_COUNT
        val spacing = resources.getDimensionPixelSize(R.dimen.px16)
        val spacingDecoration = GridSpacingItemDecoration(
            spanCount = spanCount,
            spacing = spacing,
            includeEdge = false,
        ).apply {
            setHSpacing(spacing)
        }
        binding.rvRadioStations.layoutManager = WrapContentGridLayoutManager(
            requireContext(),
            spanCount,
        )
        binding.rvRadioStations.adapter = stationAdapter
        binding.rvRadioStations.itemAnimator = null
        binding.rvRadioStations.addItemDecoration(spacingDecoration)
    }

    private fun setupRetryButton() {
        binding.btnRadioRetry.setOnClickListener {
            loadTab(currentTab)
        }
        binding.btnRadioRetry.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> focusAboveStationList()
                KeyEvent.KEYCODE_DPAD_LEFT -> focusSidebar()
                KeyEvent.KEYCODE_DPAD_RIGHT -> true
                KeyEvent.KEYCODE_DPAD_DOWN -> true
                else -> false
            }
        }
    }

    private fun observePlaybackState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                playerController.state.collect { playbackState ->
                    if (_binding == null) return@collect
                    if (playbackState.status == RadioPlaybackStatus.ERROR) {
                        if (!errorToastShown && isAdded && !isHidden) {
                            errorToastShown = true
                            AppToast.show(requireContext(), R.string.radio_play_failed)
                        }
                    } else {
                        errorToastShown = false
                    }
                    val visual = when {
                        playbackState.status == RadioPlaybackStatus.CONNECTING ->
                            RadioStationAdapter.PlaybackVisual.LOADING
                        playbackState.status == RadioPlaybackStatus.PLAYING && playbackState.buffering ->
                            RadioStationAdapter.PlaybackVisual.LOADING
                        playbackState.status == RadioPlaybackStatus.PLAYING ->
                            RadioStationAdapter.PlaybackVisual.PLAYING
                        else -> RadioStationAdapter.PlaybackVisual.NONE
                    }
                    stationAdapter.updatePlayingStationId(
                        if (playbackState.isActive) playbackState.station?.id else null,
                        visual,
                    )
                    updateSidebarPlayingIndicator()
                }
            }
        }
    }

    /** 收音机正在后台播放(当前不在广播页)时,侧栏「广播」图标右下角叠播放动图。 */
    private fun updateSidebarPlayingIndicator() {
        (activity as? MainActivity)?.setRadioSidebarPlaying(
            playerController.state.value.status == RadioPlaybackStatus.PLAYING && isHidden,
        )
    }

    private fun observeNavigationEvents() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                mainNavigationViewModel.events.collectLatest { event ->
                    if (!isResumed || view?.isShown != true) return@collectLatest
                    when (event) {
                        is MainNavigationViewModel.Event.MainTabReselected -> {
                            if (event.index == MAIN_TAB_INDEX) {
                                focusTopTab()
                            }
                        }

                        is MainNavigationViewModel.Event.MenuPressed -> {
                            loadTab(currentTab, force = true)
                        }

                        else -> Unit
                    }
                }
            }
        }
    }

    private fun updateFilterRowVisibility() {
        val currentBinding = _binding ?: return
        currentBinding.rvRadioProvinces.visibility =
            if (currentTab == TAB_LOCAL && provinces.isNotEmpty()) View.VISIBLE else View.GONE
        currentBinding.rvRadioGenres.visibility =
            if (currentTab == TAB_GENRE && genres.isNotEmpty()) View.VISIBLE else View.GONE
    }

    private fun loadTab(tabIndex: Int, force: Boolean = false) {
        currentTab = tabIndex
        val generation = ++loadGeneration
        loadJob?.cancel()

        updateFilterRowVisibility()

        stations = emptyList()
        stationAdapter.submitList(emptyList())
        listStatus = ListStatus.LOADING
        renderState()

        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            syncFavoriteIds()
            if (generation != loadGeneration || _binding == null) return@launch

            when (tabIndex) {
                TAB_NATIONAL -> loadSimpleCatalog(
                    generation = generation,
                    category = RadioCategory.NATIONAL,
                    force = force,
                    fetch = { forceRefresh ->
                        repository.national(
                            forceRefresh = forceRefresh,
                            allowStaleOnFailure = !force,
                        )
                    },
                )

                TAB_LOCAL -> loadLocalCatalog(generation, force = force)

                TAB_ONLINE -> loadSimpleCatalog(
                    generation = generation,
                    category = RadioCategory.ONLINE,
                    force = force,
                    fetch = { forceRefresh ->
                        repository.online(
                            forceRefresh = forceRefresh,
                            allowStaleOnFailure = !force,
                        )
                    },
                )

                TAB_GENRE -> loadGenreCatalog(generation, force = force)

                TAB_FAVORITE -> loadFavorites(generation)
            }
        }
    }

    private suspend fun loadSimpleCatalog(
        generation: Long,
        category: RadioCategory,
        force: Boolean = false,
        fetch: suspend (forceRefresh: Boolean) -> List<RadioStation>,
    ) {
        if (!force) {
            val initial = try {
                fetch(false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG, "加载电台列表失败 tab=$currentTab", e)
                handleLoadFailure(generation)
                return
            }
            if (generation != loadGeneration || _binding == null) return
            applyStations(initial)
            val ageMs = repository.cachedAgeMs(category, "")
            if (generation != loadGeneration || _binding == null) return
            if (ageMs != null && ageMs < BACKGROUND_REFRESH_MIN_AGE_MS) return
        }

        val refreshed = try {
            fetch(true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.w(TAG, "后台刷新电台列表失败 tab=$currentTab", e)
            if (force) {
                handleLoadFailure(generation)
            } else {
                handleBackgroundRefreshFailure(generation)
            }
            return
        }
        if (generation != loadGeneration || _binding == null) return
        if (force || refreshed.isNotEmpty()) {
            applyStations(refreshed)
        }
    }

    private suspend fun loadLocalCatalog(generation: Long, force: Boolean = false) {
        val provinceList = try {
            repository.provinces(forceRefresh = force)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.w(TAG, "加载省份列表失败", e)
            handleLoadFailure(generation)
            return
        }
        if (generation != loadGeneration || _binding == null) return

        provinces = provinceList
        if (provinceList.isEmpty()) {
            updateFilterRowVisibility()
            applyStations(emptyList())
            return
        }

        val targetProvince = resolveSelectedProvince(provinceList)
        if (_binding == null || generation != loadGeneration) return
        selectedProvince = targetProvince
        rememberedProvinceCode = targetProvince.code
        provinceAdapter.submitProvinces(provinceList, targetProvince.code)
        scrollChipRowIntoView(binding.rvRadioProvinces, provinceAdapter::selectedPosition)
        updateFilterRowVisibility()

        loadLocalStations(targetProvince, generation, force = force)
    }

    private suspend fun loadLocalStations(
        province: RadioProvince,
        generation: Long,
        force: Boolean = false,
    ) {
        if (!force) {
            val initial = try {
                repository.local(province, forceRefresh = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG, "加载地方台失败 province=${province.code}", e)
                handleLoadFailure(generation)
                return
            }
            if (generation != loadGeneration || _binding == null) return
            applyStations(initial)
            val ageMs = repository.cachedAgeMs(RadioCategory.LOCAL, province.code)
            if (generation != loadGeneration || _binding == null) return
            if (ageMs != null && ageMs < BACKGROUND_REFRESH_MIN_AGE_MS) return
        }

        val refreshed = try {
            repository.local(
                province,
                forceRefresh = true,
                allowStaleOnFailure = !force,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.w(TAG, "后台刷新地方台失败 province=${province.code}", e)
            if (force) {
                handleLoadFailure(generation)
            } else {
                handleBackgroundRefreshFailure(generation)
            }
            return
        }
        if (generation != loadGeneration || _binding == null) return
        if (force || refreshed.isNotEmpty()) {
            applyStations(refreshed)
        }
    }

    private suspend fun loadGenreCatalog(generation: Long, force: Boolean = false) {
        val genreList = try {
            repository.genres(forceRefresh = force, allowStaleOnFailure = !force)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.w(TAG, "加载分类列表失败", e)
            handleLoadFailure(generation)
            return
        }
        if (generation != loadGeneration || _binding == null) return

        genres = genreList
        if (genreList.isEmpty()) {
            updateFilterRowVisibility()
            applyStations(emptyList())
            return
        }

        val targetGenre = resolveSelectedGenre(genreList)
        if (_binding == null || generation != loadGeneration) return
        selectedGenre = targetGenre
        rememberedGenreId = targetGenre.id
        genreAdapter.submitGenres(genreList, targetGenre.id)
        scrollChipRowIntoView(binding.rvRadioGenres, genreAdapter::selectedPosition)
        updateFilterRowVisibility()

        loadGenreStations(targetGenre, generation, force = force)
    }

    private suspend fun loadGenreStations(
        genre: RadioGenre,
        generation: Long,
        force: Boolean = false,
    ) {
        if (!force) {
            val initial = try {
                repository.genre(genre.id, forceRefresh = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG, "加载分类电台失败 genre=${genre.id}", e)
                handleLoadFailure(generation)
                return
            }
            if (generation != loadGeneration || _binding == null) return
            applyStations(initial)
            val ageMs = repository.cachedAgeMs(RadioCategory.GENRE, genreId = genre.id)
            if (generation != loadGeneration || _binding == null) return
            if (ageMs != null && ageMs < BACKGROUND_REFRESH_MIN_AGE_MS) return
        }

        val refreshed = try {
            repository.genre(
                genre.id,
                forceRefresh = true,
                allowStaleOnFailure = !force,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.w(TAG, "后台刷新分类电台失败 genre=${genre.id}", e)
            if (force) {
                handleLoadFailure(generation)
            } else {
                handleBackgroundRefreshFailure(generation)
            }
            return
        }
        if (generation != loadGeneration || _binding == null) return
        if (force || refreshed.isNotEmpty()) {
            applyStations(refreshed)
        }
    }

    private suspend fun loadFavorites(generation: Long) {
        val favorites = try {
            favoriteStore.all()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.w(TAG, "加载收藏电台失败", e)
            handleLoadFailure(generation)
            return
        }
        if (generation != loadGeneration || _binding == null) return
        favoriteIds = favorites.mapTo(HashSet(favorites.size)) { it.id }
        stationAdapter.updateFavoriteIds(favoriteIds)
        applyStations(favorites)
    }

    private suspend fun syncFavoriteIds() {
        val ids = try {
            favoriteStore.all().mapTo(HashSet()) { it.id }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.w(TAG, "读取收藏列表失败", e)
            favoriteIds
        }
        favoriteIds = ids
        stationAdapter.updateFavoriteIds(ids)
    }

    private suspend fun resolveSelectedProvince(provinceList: List<RadioProvince>): RadioProvince {
        val current = selectedProvince
        if (current != null && provinceList.any { it.code == current.code }) {
            return current
        }
        val savedCode = rememberedProvinceCode ?: readSavedProvinceCode()
        if (!savedCode.isNullOrBlank()) {
            provinceList.firstOrNull { it.code == savedCode }?.let { return it }
        }
        return provinceList.first()
    }

    private suspend fun readSavedProvinceCode(): String? {
        return try {
            KoinPlatform.getKoin().get<AppSettingsDataStore>().getString(KEY_LAST_PROVINCE)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.w(TAG, "读取上次选中省份失败", e)
            null
        }
    }

    private fun persistProvinceCode(code: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                KoinPlatform.getKoin().get<AppSettingsDataStore>().putString(KEY_LAST_PROVINCE, code)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG, "保存上次选中省份失败", e)
            }
        }
    }

    private suspend fun resolveSelectedGenre(genreList: List<RadioGenre>): RadioGenre {
        val current = selectedGenre
        if (current != null && genreList.any { it.id == current.id }) {
            return current
        }
        val savedId = rememberedGenreId ?: readSavedGenreId()
        if (!savedId.isNullOrBlank()) {
            genreList.firstOrNull { it.id == savedId }?.let { return it }
        }
        return genreList.first()
    }

    private suspend fun readSavedGenreId(): String? {
        return try {
            KoinPlatform.getKoin().get<AppSettingsDataStore>().getString(KEY_LAST_GENRE)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.w(TAG, "读取上次选中分类失败", e)
            null
        }
    }

    private fun persistGenreId(id: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                KoinPlatform.getKoin().get<AppSettingsDataStore>().putString(KEY_LAST_GENRE, id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG, "保存上次选中分类失败", e)
            }
        }
    }

    private fun onProvinceSelected(province: RadioProvince) {
        if (selectedProvince?.code == province.code && stations.isNotEmpty()) {
            return
        }
        selectedProvince = province
        rememberedProvinceCode = province.code
        provinceAdapter.selectProvince(province.code)
        persistProvinceCode(province.code)
        lastFocusedPosition = 0

        currentTab = TAB_LOCAL
        val generation = ++loadGeneration
        loadJob?.cancel()
        stations = emptyList()
        stationAdapter.submitList(emptyList())
        listStatus = ListStatus.LOADING
        renderState()

        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            loadLocalStations(province, generation)
        }
    }

    private fun onGenreSelected(genre: RadioGenre) {
        if (selectedGenre?.id == genre.id && stations.isNotEmpty()) {
            return
        }
        selectedGenre = genre
        rememberedGenreId = genre.id
        genreAdapter.selectGenre(genre.id)
        persistGenreId(genre.id)
        lastFocusedPosition = 0

        currentTab = TAB_GENRE
        val generation = ++loadGeneration
        loadJob?.cancel()
        stations = emptyList()
        stationAdapter.submitList(emptyList())
        listStatus = ListStatus.LOADING
        renderState()

        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            loadGenreStations(genre, generation)
        }
    }

    private fun applyStations(list: List<RadioStation>) {
        stations = list
        listStatus = if (list.isEmpty()) ListStatus.EMPTY else ListStatus.READY
        stationAdapter.submitList(list.toList())
        renderState()
    }

    private fun handleLoadFailure(generation: Long) {
        if (generation != loadGeneration || _binding == null) return
        if (stations.isEmpty()) {
            listStatus = ListStatus.ERROR
            renderState()
        } else if (isAdded) {
            AppToast.show(requireContext(), R.string.radio_error)
        }
    }

    private fun handleBackgroundRefreshFailure(generation: Long) {
        if (generation != loadGeneration || _binding == null) return
        if (stations.isEmpty()) {
            listStatus = ListStatus.ERROR
            renderState()
        } else if (isAdded) {
            AppToast.show(requireContext(), R.string.radio_error)
        }
    }

    private fun renderState() {
        val currentBinding = _binding ?: return
        updateFilterRowVisibility()
        val hasData = stations.isNotEmpty()
        val emptyMessage = when {
            listStatus == ListStatus.LOADING && !hasData -> ""
            listStatus == ListStatus.ERROR && !hasData -> getString(R.string.radio_error)
            listStatus == ListStatus.EMPTY && !hasData -> {
                if (currentTab == TAB_FAVORITE) {
                    getString(R.string.radio_empty_favorite)
                } else {
                    getString(R.string.radio_empty)
                }
            }
            else -> ""
        }
        val showOverlay = emptyMessage.isNotBlank() && !hasData

        currentBinding.rvRadioStations.visibility = if (showOverlay) View.INVISIBLE else View.VISIBLE
        currentBinding.progressRadio.visibility =
            if (listStatus == ListStatus.LOADING && !hasData) View.VISIBLE else View.GONE
        currentBinding.emptyRadio.visibility = if (showOverlay) View.VISIBLE else View.GONE
        currentBinding.tvRadioEmpty.text = emptyMessage
        currentBinding.btnRadioRetry.visibility =
            if (listStatus == ListStatus.ERROR && !hasData) View.VISIBLE else View.GONE
    }

    /** OK 列表项：正在播的台切换播放/暂停，其余台从第 0 条线路起播。 */
    private fun playStation(station: RadioStation) {
        val state = playerController.state.value
        if (state.station?.id == station.id) {
            playerController.togglePlayPause()
        } else {
            playerController.play(station)
        }
    }

    private fun toggleFavorite(station: RadioStation) {
        viewLifecycleOwner.lifecycleScope.launch {
            val expectedTab = currentTab
            val expectedGen = loadGeneration
            val added = try {
                favoriteStore.toggle(station)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG, "切换收藏失败 station=${station.id}", e)
                return@launch
            }
            if (_binding == null || !isAdded) return@launch

            favoriteIds = if (added) {
                favoriteIds + station.id
            } else {
                favoriteIds - station.id
            }
            stationAdapter.updateFavoriteIds(favoriteIds)
            AppToast.show(
                requireContext(),
                if (added) R.string.radio_favorite_added else R.string.radio_favorite_removed,
            )

            if (currentTab != expectedTab || loadGeneration != expectedGen) return@launch

            if (currentTab == TAB_FAVORITE) {
                val listHadFocus = binding.rvRadioStations.hasFocus()
                val updatedFavorites = try {
                    favoriteStore.all()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLog.w(TAG, "刷新收藏列表失败", e)
                    return@launch
                }
                if (_binding == null || currentTab != expectedTab || loadGeneration != expectedGen) return@launch
                applyStations(updatedFavorites)
                if (updatedFavorites.isEmpty() && listHadFocus) {
                    if (!isHidden && view?.isShown == true) {
                        focusTopTab()
                    }
                }
            } else {
                val pos = stationAdapter.currentList.indexOfFirst { it.id == station.id }
                if (pos >= 0) {
                    stationAdapter.notifyItemChanged(pos, RadioStationAdapter.PAYLOAD_FAVORITE)
                }
            }
        }
    }

    private fun focusTopTab(): Boolean {
        val currentBinding = _binding ?: return false
        return currentBinding.tabRadio.focusSelectedTab()
    }

    private fun focusSidebar(): Boolean {
        return (activity as? MainActivity)?.focusSidebarCurrentTab() == true
    }

    private fun focusFromTabsDown(): Boolean {
        if (focusVisibleFilterChip()) {
            return true
        }
        focusStationListOrFallback()
        // 加载窗口期列表不可用，DOWN 键不外流到侧栏，焦点停在当前页签。
        return true
    }

    private fun focusAboveStationList(): Boolean {
        if (focusVisibleFilterChip()) {
            return true
        }
        return focusTopTab()
    }

    private fun isProvinceRowVisible(): Boolean {
        val currentBinding = _binding ?: return false
        return currentBinding.rvRadioProvinces.visibility == View.VISIBLE &&
            provinceAdapter.itemCount > 0
    }

    private fun isGenreRowVisible(): Boolean {
        val currentBinding = _binding ?: return false
        return currentBinding.rvRadioGenres.visibility == View.VISIBLE &&
            genreAdapter.itemCount > 0
    }

    private fun focusVisibleFilterChip(): Boolean {
        val currentBinding = _binding ?: return false
        if (isProvinceRowVisible()) {
            return focusChipRow(currentBinding.rvRadioProvinces, provinceAdapter.selectedPosition())
        }
        if (isGenreRowVisible()) {
            return focusChipRow(currentBinding.rvRadioGenres, genreAdapter.selectedPosition())
        }
        return false
    }

    /** 筛选数据提交后把选中 chip 滚进屏,让随后的落焦尽量走同步路径。 */
    private fun scrollChipRowIntoView(rv: RecyclerView, positionProvider: () -> Int) {
        rv.post {
            if (_binding == null) return@post
            val position = positionProvider()
            if (position != RecyclerView.NO_POSITION) {
                rv.scrollToPosition(position)
            }
        }
    }

    private fun focusChipRow(rv: RecyclerView, position: Int): Boolean {
        if (_binding == null) return false
        if (position == RecyclerView.NO_POSITION) return false
        val holder = rv.findViewHolderForAdapterPosition(position)
        if (holder != null && holder.itemView.isShown && holder.itemView.requestFocus()) {
            return true
        }
        // chip 不在屏内:先带偏移滚动再异步落焦。异步落焦后 chip 可能被 RecyclerView
        // 重排回收而掉焦(焦点外流到侧栏),48ms 后守卫补焦一次,seq 作废过期回调。
        val seq = ++chipFocusSeq
        (rv.layoutManager as? LinearLayoutManager)
            ?.scrollToPositionWithOffset(position, rv.paddingStart)
            ?: rv.scrollToPosition(position)
        rv.post {
            if (seq != chipFocusSeq || _binding == null) return@post
            val itemView = rv.findViewHolderForAdapterPosition(position)?.itemView ?: return@post
            if (!itemView.isAttachedToWindow || !itemView.isShown || !itemView.isFocusable) return@post
            itemView.requestFocus()
            itemView.postDelayed(
                {
                    if (seq != chipFocusSeq || _binding == null) return@postDelayed
                    if (itemView.isAttachedToWindow && itemView.isShown && !itemView.isFocused) {
                        itemView.requestFocus()
                    }
                },
                CHIP_REFOCUS_DELAY_MS,
            )
        }
        return true
    }

    private fun focusStationListOrFallback(): Boolean {
        if (focusStationList()) return true
        val currentBinding = _binding ?: return false
        if (currentBinding.btnRadioRetry.visibility == View.VISIBLE &&
            currentBinding.btnRadioRetry.requestFocus()
        ) {
            return true
        }
        return false
    }

    private fun focusStationList(): Boolean {
        val currentBinding = _binding ?: return false
        val count = stationAdapter.itemCount
        if (currentBinding.rvRadioStations.visibility != View.VISIBLE || count <= 0) {
            return false
        }
        val target = lastFocusedPosition.coerceIn(0, count - 1)
        val rv = currentBinding.rvRadioStations
        val holder = rv.findViewHolderForAdapterPosition(target)
        if (holder != null && holder.itemView.requestFocus()) {
            return true
        }
        rv.scrollToPosition(target)
        rv.post {
            if (_binding == null) return@post
            rv.findViewHolderForAdapterPosition(target)?.itemView?.requestFocus()
        }
        return true
    }

    companion object {
        private const val TAG = "RadioFragment"

        /** 本宿主在 MainActivity 侧栏的固定序（MainTabReselected 过滤用）。 */
        private const val MAIN_TAB_INDEX = 6

        private const val TAB_NATIONAL = 0
        private const val TAB_LOCAL = 1
        private const val TAB_ONLINE = 2
        private const val TAB_GENRE = 3
        private const val TAB_FAVORITE = 4

        private const val STATION_SPAN_COUNT = 4
        private const val KEY_LAST_PROVINCE = "radio_last_province"
        private const val KEY_LAST_GENRE = "radio_last_genre"

        /** 异步落焦后补焦的延迟,兜住 chip 刚获焦即被回收重排的窗口。 */
        private const val CHIP_REFOCUS_DELAY_MS = 48L

        /** 刚从网络拿回来的目录不再立刻强刷。 */
        private const val BACKGROUND_REFRESH_MIN_AGE_MS = 60_000L

        fun newInstance(): RadioFragment = RadioFragment()
    }
}
