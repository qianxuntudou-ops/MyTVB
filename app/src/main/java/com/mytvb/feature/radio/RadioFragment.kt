package com.mytvb.feature.radio

import android.content.res.ColorStateList
import android.graphics.Outline
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.ImageView
import androidx.core.widget.ImageViewCompat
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
import com.mytvb.core.ui.decoration.GridSpacingItemDecoration
import com.mytvb.core.ui.image.ImageLoader
import com.mytvb.core.ui.layout.WrapContentGridLayoutManager
import com.mytvb.core.ui.tab.enableDirectTabNavigation
import com.mytvb.core.ui.tab.focusSelectedTab
import com.mytvb.databinding.FragmentRadioBinding
import com.mytvb.feature.radio.data.RadioCatalogRepository
import com.mytvb.feature.radio.data.RadioFavoriteStore
import com.mytvb.feature.radio.data.RadioJson
import com.mytvb.feature.radio.data.RadioRankSource
import com.mytvb.feature.radio.model.RadioCategory
import com.mytvb.feature.radio.model.RadioGenre
import com.mytvb.feature.radio.model.RadioProvince
import com.mytvb.feature.radio.model.RadioStation
import com.mytvb.feature.radio.player.RadioPlaybackState
import com.mytvb.feature.radio.player.RadioPlaybackStatus
import com.mytvb.feature.radio.player.RadioPlayerController
import com.mytvb.feature.radio.ui.RadioEqualizerView
import com.mytvb.feature.radio.ui.RadioGenreAdapter
import com.mytvb.feature.radio.ui.RadioProvinceAdapter
import com.mytvb.feature.radio.ui.RadioStationAdapter
import com.mytvb.feature.radio.ui.resolveThemeColor
import com.mytvb.ui.activity.MainActivity
import com.mytvb.ui.fragment.main.MainNavigationViewModel
import com.mytvb.ui.fragment.main.MainTabFocusTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.koin.mp.KoinPlatform

/**
 * 网络收音机主页面（侧栏「广播」tab）：
 * 顶部五页签（中央广播 / 地方台 / 网络台 / 分类 / 我的收藏）+ 省份/分类筛选 chip + 三列电台列表 + 右侧播放面板。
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
    private var pendingGenreId: String? = null
    private var stations: List<RadioStation> = emptyList()
    private var favoriteIds: Set<String> = emptySet()
    private var listStatus: ListStatus = ListStatus.LOADING

    private var lastFocusedPosition: Int = 0
    private var chipFocusSeq: Int = 0
    private var loadGeneration: Long = 0L
    private var loadJob: Job? = null
    private var lastPersistedStationId: String? = null
    private var autoResumeInFlight: Boolean = false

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
        onRightEdge = ::focusPanelFromList,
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
        setupPanel()
        renderPanel(playerController.state.value)
        observePlaybackState()
        observeNavigationEvents()
        val cachedRanks = RadioRankSource.instance.loadCached()
        repository.setLineRanks(cachedRanks)
        loadTab(currentTab)
        ensureAutoResume()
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
        return focusTopTab()
    }

    override fun onBackPressed(): Boolean {
        val currentBinding = _binding ?: return false
        if (!currentBinding.root.hasFocus()) {
            return false
        }
        if (currentBinding.tabRadio.hasFocus()) {
            return false
        }
        val inContentArea = currentBinding.radioPanel.root.hasFocus() ||
            currentBinding.rvRadioStations.hasFocus() ||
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
        _binding?.radioPanel?.eqPanel?.setMode(RadioEqualizerView.Mode.HIDDEN)
        chipFocusSeq++
        loadJob?.cancel()
        loadJob = null
        super.onDestroyView()
        _binding = null
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden) ensureAutoResume()
        updateSidebarPlayingIndicator()
    }

    override fun onResume() {
        super.onResume()
        if (!isHidden) ensureAutoResume()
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
        val spacing = resources.getDimensionPixelSize(R.dimen.px16)
        val spacingDecoration = GridSpacingItemDecoration(
            spanCount = STATION_SPAN_COUNT,
            spacing = spacing,
            includeEdge = false,
        ).apply {
            setHSpacing(spacing)
        }
        binding.rvRadioStations.layoutManager = WrapContentGridLayoutManager(
            requireContext(),
            STATION_SPAN_COUNT,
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

    private fun setupPanel() {
        val panel = binding.radioPanel
        val radius = resources.getDimension(R.dimen.px28)
        panel.ivPanelLogo.clipToOutline = true
        panel.ivPanelLogo.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }

        panel.chipPanelLine.setOnClickListener {
            switchSourceManually()
        }
        panel.chipPanelLine.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> focusStationListOrTopTab()
                KeyEvent.KEYCODE_DPAD_DOWN -> panel.btnPanelPlay.requestFocus()
                KeyEvent.KEYCODE_DPAD_LEFT -> focusStationListOrTopTab()
                KeyEvent.KEYCODE_DPAD_RIGHT -> true
                else -> false
            }
        }

        panel.btnPanelFavorite.setOnClickListener {
            playerController.state.value.station?.let(::toggleFavorite)
        }
        panel.btnPanelPrev.setOnClickListener {
            switchStation(delta = -1)
        }
        panel.btnPanelPlay.setOnClickListener {
            playerController.togglePlayPause()
        }
        panel.btnPanelNext.setOnClickListener {
            switchStation(delta = 1)
        }

        val onButtonUp: () -> Boolean = {
            if (panel.chipPanelLine.visibility == View.VISIBLE) {
                panel.chipPanelLine.requestFocus()
            } else {
                focusStationListOrTopTab()
            }
        }
        bindPanelButtonFocus(
            button = panel.btnPanelFavorite,
            onLeft = ::focusStationListOrTopTab,
            onRight = { panel.btnPanelPrev.requestFocus() },
            onUp = onButtonUp,
        )
        bindPanelButtonFocus(
            button = panel.btnPanelPrev,
            onLeft = { panel.btnPanelFavorite.requestFocus() },
            onRight = { panel.btnPanelPlay.requestFocus() },
            onUp = onButtonUp,
        )
        bindPanelButtonFocus(
            button = panel.btnPanelPlay,
            onLeft = { panel.btnPanelPrev.requestFocus() },
            onRight = { panel.btnPanelNext.requestFocus() },
            onUp = onButtonUp,
        )
        bindPanelButtonFocus(
            button = panel.btnPanelNext,
            onLeft = { panel.btnPanelPlay.requestFocus() },
            onRight = { true },
            onUp = onButtonUp,
        )
    }

    private fun bindPanelButtonFocus(
        button: View,
        onLeft: () -> Boolean,
        onRight: () -> Boolean,
        onUp: () -> Boolean,
    ) {
        button.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> onUp()
                KeyEvent.KEYCODE_DPAD_LEFT -> onLeft()
                KeyEvent.KEYCODE_DPAD_RIGHT -> onRight()
                KeyEvent.KEYCODE_DPAD_DOWN -> true
                else -> false
            }
        }
    }

    private fun switchSourceManually() {
        val station = playerController.state.value.station ?: return
        if (station.sources.size <= 1) {
            AppToast.show(requireContext(), R.string.radio_switch_source_single)
            return
        }
        if (playerController.switchToNextSource()) {
            val next = playerController.state.value.sourceIndex
            AppToast.show(
                requireContext(),
                getString(R.string.radio_switch_source_done, next + 1, station.sources.size),
            )
        }
    }

    private fun observePlaybackState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                playerController.state.collect { playbackState ->
                    if (_binding == null) return@collect
                    renderPanel(playbackState)
                    stationAdapter.updatePlayingStationId(
                        if (playbackState.isActive) playbackState.station?.id else null,
                        playbackState.status == RadioPlaybackStatus.PLAYING,
                    )
                    updateSidebarPlayingIndicator()
                    persistLastStation(playbackState)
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

    /** 记住最近一次正常播放的电台，供下次进入广播页自动续播。 */
    private fun persistLastStation(state: RadioPlaybackState) {
        val station = state.station ?: return
        if (state.status != RadioPlaybackStatus.PLAYING) return
        if (station.id == lastPersistedStationId) return
        lastPersistedStationId = station.id
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                KoinPlatform.getKoin().get<AppSettingsDataStore>()
                    .putString(KEY_LAST_STATION, RadioJson.stationToJson(station).toString())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG, "保存上次播放电台失败", e)
            }
        }
    }

    /** 进入广播页时自动续播上次选择的频道（无历史或已在播放则跳过）。 */
    private fun ensureAutoResume() {
        if (playerController.state.value.status != RadioPlaybackStatus.IDLE) return
        if (autoResumeInFlight) return
        autoResumeInFlight = true
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val saved = try {
                    KoinPlatform.getKoin().get<AppSettingsDataStore>().getString(KEY_LAST_STATION)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLog.w(TAG, "读取上次播放电台失败", e)
                    null
                }
                if (saved.isNullOrBlank()) return@launch
                val station = runCatching {
                    RadioJson.stationFromJson(JSONObject(saved))
                }.getOrNull()
                if (_binding == null) return@launch
                if (station == null) return@launch
                if (playerController.state.value.status != RadioPlaybackStatus.IDLE) return@launch

                if (station.category == RadioCategory.GENRE && station.genreId.isNotBlank()) {
                    pendingGenreId = station.genreId
                }
                val tabIndex = when (station.category) {
                    RadioCategory.NATIONAL -> TAB_NATIONAL
                    RadioCategory.LOCAL -> TAB_LOCAL
                    RadioCategory.ONLINE -> TAB_ONLINE
                    RadioCategory.GENRE -> TAB_GENRE
                }
                if (tabIndex != currentTab) {
                    binding.tabRadio.getTabAt(tabIndex)?.select()
                }
                if (station.category == RadioCategory.LOCAL && station.provinceCode.isNotBlank()) {
                    provinceAdapter.selectProvince(station.provinceCode)
                }
                playStation(station)
            } finally {
                autoResumeInFlight = false
            }
        }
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
        renderPanel(playerController.state.value)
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
        if (_binding != null) {
            renderPanel(playerController.state.value)
        }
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
        val pending = pendingGenreId
        pendingGenreId = null
        if (!pending.isNullOrBlank()) {
            genreList.firstOrNull { it.id == pending }?.let { return it }
        }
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

    private fun playStation(station: RadioStation) {
        playerController.play(station)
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
            renderPanel(playerController.state.value)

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

    private fun switchStation(delta: Int) {
        val list = stations
        if (list.isEmpty()) return
        val currentId = playerController.state.value.station?.id
        val index = list.indexOfFirst { it.id == currentId }
        val targetIndex = if (index >= 0) {
            (index + delta + list.size) % list.size
        } else if (delta > 0) {
            0
        } else {
            list.lastIndex
        }
        playerController.play(list[targetIndex])
    }

    private fun renderPanel(state: RadioPlaybackState) {
        val currentBinding = _binding ?: return
        val panel = currentBinding.radioPanel
        val context = panel.root.context
        val secondaryTextColor = resolveThemeColor(context, android.R.attr.textColorSecondary)

        val station = state.station
        if (!state.isActive || station == null) {
            ImageLoader.clear(panel.ivPanelLogo)
            val pad = resources.getDimensionPixelSize(R.dimen.px40)
            panel.ivPanelLogo.setPadding(pad, pad, pad, pad)
            panel.ivPanelLogo.scaleType = ImageView.ScaleType.FIT_CENTER
            panel.ivPanelLogo.setColorFilter(secondaryTextColor)
            panel.ivPanelLogo.imageAlpha = EMPTY_LOGO_IMAGE_ALPHA
            panel.ivPanelLogo.setImageResource(R.drawable.ic_radio_station_placeholder)

            panel.tvPanelName.text = getString(R.string.radio_panel_empty)
            panel.tvPanelProgram.visibility = View.GONE
            panel.chipPanelLine.visibility = View.GONE
            panel.eqPanel.setMode(RadioEqualizerView.Mode.HIDDEN)
            panel.eqPanel.visibility = View.GONE
            panel.panelControls.visibility = View.GONE
            return
        }

        panel.ivPanelLogo.setPadding(0, 0, 0, 0)
        panel.ivPanelLogo.imageAlpha = FULL_IMAGE_ALPHA
        if (station.logo.isBlank()) {
            ImageLoader.clear(panel.ivPanelLogo)
            panel.ivPanelLogo.scaleType = ImageView.ScaleType.CENTER_INSIDE
            panel.ivPanelLogo.setColorFilter(secondaryTextColor)
            panel.ivPanelLogo.setImageResource(R.drawable.ic_radio_station_placeholder)
        } else {
            panel.ivPanelLogo.scaleType = ImageView.ScaleType.CENTER_CROP
            panel.ivPanelLogo.clearColorFilter()
            ImageLoader.load(
                imageView = panel.ivPanelLogo,
                url = station.logo,
                placeholder = R.drawable.ic_radio_station_placeholder,
                error = R.drawable.ic_radio_station_placeholder,
            )
        }

        panel.tvPanelName.text = station.name
        panel.panelControls.visibility = View.VISIBLE

        when (state.status) {
            RadioPlaybackStatus.PLAYING -> {
                panel.eqPanel.visibility = View.VISIBLE
                panel.eqPanel.setMode(RadioEqualizerView.Mode.PLAYING)
            }
            RadioPlaybackStatus.CONNECTING -> {
                panel.eqPanel.visibility = View.VISIBLE
                panel.eqPanel.setMode(RadioEqualizerView.Mode.CONNECTING)
            }
            RadioPlaybackStatus.PAUSED -> {
                panel.eqPanel.visibility = View.VISIBLE
                panel.eqPanel.setMode(RadioEqualizerView.Mode.PAUSED)
            }
            RadioPlaybackStatus.ERROR,
            RadioPlaybackStatus.IDLE,
            -> {
                panel.eqPanel.setMode(RadioEqualizerView.Mode.HIDDEN)
                panel.eqPanel.visibility = View.GONE
            }
        }

        val programText = when {
            state.buffering -> getString(R.string.radio_reconnecting)
            state.status == RadioPlaybackStatus.CONNECTING -> getString(R.string.radio_connecting)
            state.status == RadioPlaybackStatus.ERROR -> getString(R.string.radio_play_failed)
            station.program.isNotBlank() -> getString(R.string.radio_now_playing, station.program)
            else -> ""
        }
        if (programText.isNotBlank()) {
            panel.tvPanelProgram.text = programText
            panel.tvPanelProgram.visibility = View.VISIBLE
        } else {
            panel.tvPanelProgram.text = ""
            panel.tvPanelProgram.visibility = View.GONE
        }

        if (station.sources.size > 1) {
            val parts = ArrayList<String>(3)
            parts.add(
                getString(
                    R.string.radio_line_format,
                    state.sourceIndex + 1,
                    station.sources.size,
                ),
            )
            val source = state.currentSource
            if (source != null) {
                if (source.provider.isNotBlank()) {
                    parts.add(source.provider)
                }
                if (source.format.isNotBlank()) {
                    parts.add(source.format)
                }
            }
            panel.chipPanelLine.text = parts.joinToString(SUBTITLE_SEPARATOR)
            panel.chipPanelLine.visibility = View.VISIBLE
        } else {
            val chipHadFocus = panel.chipPanelLine.hasFocus()
            panel.chipPanelLine.text = ""
            panel.chipPanelLine.visibility = View.GONE
            if (chipHadFocus) {
                panel.btnPanelPlay.requestFocus()
            }
        }

        val showPause = state.status == RadioPlaybackStatus.PLAYING ||
            state.status == RadioPlaybackStatus.CONNECTING ||
            (state.status == RadioPlaybackStatus.PAUSED && state.buffering)
        panel.btnPanelPlay.setImageResource(
            if (showPause) R.drawable.ic_radio_pause else R.drawable.ic_radio_play,
        )
        panel.btnPanelPlay.contentDescription = getString(
            if (showPause) R.string.radio_pause else R.string.radio_play,
        )

        val isFav = station.id in favoriteIds
        panel.btnPanelFavorite.setImageResource(
            if (isFav) R.drawable.ic_radio_favorite_filled else R.drawable.ic_radio_favorite,
        )
        panel.btnPanelFavorite.contentDescription = getString(
            if (isFav) R.string.radio_unfavorite else R.string.radio_favorite,
        )
        val favTintColor = resolveThemeColor(
            context,
            if (isFav) androidx.appcompat.R.attr.colorAccent else android.R.attr.textColorPrimary,
        )
        ImageViewCompat.setImageTintList(panel.btnPanelFavorite, ColorStateList.valueOf(favTintColor))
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

    private fun focusStationListOrTopTab(): Boolean {
        return focusStationList() || focusTopTab()
    }

    private fun focusPanelFromList(): Boolean {
        val currentBinding = _binding ?: return true
        val state = playerController.state.value
        if (!state.isActive || state.station == null) {
            return true
        }
        return currentBinding.radioPanel.btnPanelPlay.requestFocus()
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

        private const val STATION_SPAN_COUNT = 3
        private const val KEY_LAST_PROVINCE = "radio_last_province"
        private const val KEY_LAST_GENRE = "radio_last_genre"
        private const val KEY_LAST_STATION = "radio_last_station"
        private const val SUBTITLE_SEPARATOR = " · "
        private const val EMPTY_LOGO_IMAGE_ALPHA = 97
        private const val FULL_IMAGE_ALPHA = 255

        /** 异步落焦后补焦的延迟,兜住 chip 刚获焦即被回收重排的窗口。 */
        private const val CHIP_REFOCUS_DELAY_MS = 48L

        /** 刚从网络拿回来的目录不再立刻强刷。 */
        private const val BACKGROUND_REFRESH_MIN_AGE_MS = 60_000L

        fun newInstance(): RadioFragment = RadioFragment()
    }
}
