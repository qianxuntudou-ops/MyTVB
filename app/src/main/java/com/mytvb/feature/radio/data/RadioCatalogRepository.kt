package com.mytvb.feature.radio.data

import com.mytvb.core.common.log.AppLog
import com.mytvb.feature.radio.model.CnrChannel
import com.mytvb.feature.radio.model.RadioCategory
import com.mytvb.feature.radio.model.RadioGenre
import com.mytvb.feature.radio.model.RadioProvince
import com.mytvb.feature.radio.model.RadioSource
import com.mytvb.feature.radio.model.RadioStation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/** 云听「国家」地区（国家级 19 台：央广 + 国广）。 */
val NATIONAL_PROVINCE = RadioProvince("0", "国家")

class RadioCatalogRepository(
    private val api: RadioApiSource,
    private val cache: RadioCatalogCache,
    private val clock: () -> Long = System::currentTimeMillis,
    private val yuntingMinIntervalMs: Long = DEFAULT_YUNTING_MIN_INTERVAL_MS,
) {
    companion object {
        /** 目录缓存有效期（节目名等字段会变，不宜过长）。 */
        const val CATALOG_TTL_MS = 60 * 60 * 1000L

        /** 带签名流地址的安全播放窗口：小台 5~7 分钟过期，留余量。 */
        const val SIGNED_URL_FRESH_MS = 4 * 60 * 1000L

        const val DEFAULT_YUNTING_MIN_INTERVAL_MS = 180L

        private const val TAG = "RadioCatalog"
        private const val KEY_PROVINCES = "provinces"
        private const val KEY_NATIONAL = "national"
        private const val KEY_ONLINE = "online"
        private const val KEY_GENRES = "qt_genres"

        private val PAREN_CONTENT_REGEX = Regex("\\([^)]*\\)")
        private val WHITESPACE_REGEX = Regex("\\s+")

        val instance: RadioCatalogRepository by lazy {
            RadioCatalogRepository(RadioApi(), RadioCatalogCache.instance)
        }
    }

    private val memory = ConcurrentHashMap<String, CachedCatalog>()
    private val keyLocks = HashMap<String, Mutex>()
    private val yuntingSemaphore = Semaphore(3)
    private val yuntingThrottleMutex = Mutex()
    private var lastYuntingRequestAt: Long = Long.MIN_VALUE
    private val cnrMutex = Mutex()
    private var cnrChannels: List<CnrChannel>? = null
    private var cnrFetchedAt: Long = Long.MIN_VALUE

    @Volatile
    private var lineRanks: Map<String, List<String>> = emptyMap()

    /** 更新云端音质排名表（stationId → slot 优先序）。 */
    fun setLineRanks(ranks: Map<String, List<String>>) {
        lineRanks = ranks
    }

    /** 按云端音质排名稳定重排电台线路；未命中或不足两条线路时原样返回。 */
    fun applyLineRanks(station: RadioStation): RadioStation {
        if (station.sources.size < 2) return station
        val order = lineRanks[station.id]
        if (order.isNullOrEmpty()) return station
        val rankIndex = HashMap<String, Int>(order.size)
        order.forEachIndexed { idx, slot ->
            if (slot.isNotEmpty() && !rankIndex.containsKey(slot)) {
                rankIndex[slot] = idx
            }
        }
        if (rankIndex.isEmpty()) return station
        val sorted = station.sources
            .withIndex()
            .sortedWith(
                compareBy<IndexedValue<RadioSource>>(
                    { rankIndex[it.value.slot] ?: Int.MAX_VALUE },
                    { it.index },
                )
            )
            .map { it.value }
        return station.copy(sources = sorted)
    }

    /** 地区列表（不含「国家」） */
    suspend fun provinces(forceRefresh: Boolean = false): List<RadioProvince> {
        val catalog = load(KEY_PROVINCES, forceRefresh) {
            val list = withYuntingThrottle { api.fetchProvinces() }
            CachedCatalog(fetchedAt = clock(), provinces = list)
        }
        return catalog.provinces.filterNot { it.code == NATIONAL_PROVINCE.code }
    }

    /** 中央广播：云听国家 19 台 + 央广网同台名备线 + 两条免签裸地址兜底 */
    suspend fun national(
        forceRefresh: Boolean = false,
        allowStaleOnFailure: Boolean = true,
    ): List<RadioStation> {
        val base = load(KEY_NATIONAL, forceRefresh, allowStaleOnFailure) {
            val list = withYuntingThrottle {
                api.fetchYunting(NATIONAL_PROVINCE, RadioCategory.NATIONAL)
            }
            CachedCatalog(fetchedAt = clock(), stations = list)
        }.stations

        val cnrList = loadCnrChannels(forceRefresh)

        return mergeNationalSources(base, cnrList).map(::applyLineRanks)
    }

    /** 某地区地方台 */
    suspend fun local(
        province: RadioProvince,
        forceRefresh: Boolean = false,
        allowStaleOnFailure: Boolean = true,
    ): List<RadioStation> {
        val key = localKey(province.code)
        val catalog = load(key, forceRefresh, allowStaleOnFailure) {
            val list = withYuntingThrottle { api.fetchYunting(province, RadioCategory.LOCAL) }
            CachedCatalog(fetchedAt = clock(), stations = list)
        }
        return catalog.stations.map(::applyLineRanks)
    }

    /** 网络台（蜻蜓） */
    suspend fun online(
        forceRefresh: Boolean = false,
        allowStaleOnFailure: Boolean = true,
    ): List<RadioStation> {
        val catalog = load(KEY_ONLINE, forceRefresh, allowStaleOnFailure) {
            val list = api.fetchQingting()
            CachedCatalog(fetchedAt = clock(), stations = list)
        }
        return catalog.stations.map(::applyLineRanks)
    }

    /** 蜻蜓内容分类列表（复用 CachedCatalog.provinces 存放 RadioGenre(id, name) ↔ RadioProvince(code, name)） */
    suspend fun genres(
        forceRefresh: Boolean = false,
        allowStaleOnFailure: Boolean = true,
    ): List<RadioGenre> {
        val catalog = load(KEY_GENRES, forceRefresh, allowStaleOnFailure) {
            val list = api.fetchQingtingGenres()
            CachedCatalog(
                fetchedAt = clock(),
                provinces = list.map { RadioProvince(code = it.id, name = it.name) },
            )
        }
        return catalog.provinces.map { RadioGenre(id = it.code, name = it.name) }
    }

    /** 蜻蜓某内容分类电台列表 */
    suspend fun genre(
        genreId: String,
        forceRefresh: Boolean = false,
        allowStaleOnFailure: Boolean = true,
    ): List<RadioStation> {
        val key = genreKey(genreId)
        val catalog = load(key, forceRefresh, allowStaleOnFailure) {
            val list = api.fetchQingtingGenre(genreId)
            CachedCatalog(fetchedAt = clock(), stations = list)
        }
        return catalog.stations.map(::applyLineRanks)
    }

    /** 播放前判断：有带签名线路 且 其目录数据已超过安全窗口 → true；无签名线路（蜻蜓）恒 false */
    suspend fun needsRefresh(station: RadioStation): Boolean {
        if (station.sources.none { it.signed }) return false
        val cached = memory[cacheKeyFor(station)] ?: return true
        return clock() - cached.fetchedAt > SIGNED_URL_FRESH_MS
    }

    /** 对应目录缓存的年龄（毫秒）；无缓存返回 null。category=ONLINE 忽略 provinceCode；category=GENRE 优先取 genreId，未传时兼容从 provinceCode 取。 */
    suspend fun cachedAgeMs(
        category: RadioCategory,
        provinceCode: String = "",
        genreId: String = "",
    ): Long? {
        val subKey = if (category == RadioCategory.GENRE) genreId.ifEmpty { provinceCode } else provinceCode
        val key = cacheKeyFor(category, subKey)
        val cached = memory[key] ?: withContext(Dispatchers.IO) { cache.read(key) }
        return cached?.let { clock() - it.fetchedAt }
    }

    /** 续签：重拉该台所属目录，返回同 id 的新鲜电台；重拉失败或找不到同 id → 抛异常 */
    suspend fun refresh(station: RadioStation): RadioStation {
        if (station.sources.none { it.signed }) return applyLineRanks(station)
        val refreshedList = when (station.category) {
            RadioCategory.NATIONAL -> national(forceRefresh = true, allowStaleOnFailure = false)
            RadioCategory.LOCAL -> {
                if (station.provinceCode.isBlank()) {
                    throw RadioApiException(0, "地方台缺少地区编码: ${station.name}")
                }
                local(
                    RadioProvince(station.provinceCode, station.provinceName),
                    forceRefresh = true,
                    allowStaleOnFailure = false,
                )
            }
            RadioCategory.ONLINE -> online(forceRefresh = true, allowStaleOnFailure = false)
            RadioCategory.GENRE -> {
                if (station.genreId.isBlank()) {
                    throw RadioApiException(0, "分类台缺少分类编码: ${station.name}")
                }
                genre(
                    station.genreId,
                    forceRefresh = true,
                    allowStaleOnFailure = false,
                )
            }
        }
        return refreshedList.firstOrNull { it.id == station.id }
            ?: throw RadioApiException(0, "续签后未找到电台 ${station.name}")
    }

    private suspend fun loadCnrChannels(forceRefresh: Boolean): List<CnrChannel> {
        return cnrMutex.withLock {
            val cached = cnrChannels
            if (!forceRefresh && cached != null && clock() - cnrFetchedAt < SIGNED_URL_FRESH_MS) {
                return@withLock cached
            }
            try {
                val fresh = api.fetchCnr()
                cnrChannels = fresh
                cnrFetchedAt = clock()
                fresh
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (cached != null && clock() - cnrFetchedAt < SIGNED_URL_FRESH_MS) {
                    AppLog.w(TAG, "央广网备线拉取失败，沿用缓存", e)
                    cached
                } else {
                    AppLog.w(TAG, "央广网备线拉取失败，跳过合并", e)
                    emptyList()
                }
            }
        }
    }

    private suspend fun load(
        key: String,
        forceRefresh: Boolean,
        allowStaleOnFailure: Boolean = true,
        fetch: suspend () -> CachedCatalog,
    ): CachedCatalog {
        if (!forceRefresh) {
            val fast = memory[key]
            if (fast != null && isFresh(fast)) {
                return fast
            }
        }
        return lockFor(key).withLock {
            if (!forceRefresh) {
                val cached = memory[key] ?: withContext(Dispatchers.IO) { cache.read(key) }?.also {
                    memory[key] = it
                }
                if (cached != null && isFresh(cached)) {
                    return@withLock cached
                }
            }

            try {
                val fresh = fetch()
                memory[key] = fresh
                withContext(Dispatchers.IO) {
                    cache.write(key, fresh)
                }
                fresh
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (allowStaleOnFailure) {
                    val fallback = memory[key] ?: withContext(Dispatchers.IO) { cache.read(key) }?.also {
                        memory[key] = it
                    }
                    if (fallback != null) {
                        AppLog.w(TAG, "目录 $key 刷新失败，沿用缓存", e)
                        return@withLock fallback
                    }
                }
                throw e
            }
        }
    }

    private fun isFresh(entry: CachedCatalog): Boolean {
        return clock() - entry.fetchedAt < CATALOG_TTL_MS
    }

    private fun lockFor(key: String): Mutex = synchronized(keyLocks) {
        keyLocks.getOrPut(key) { Mutex() }
    }

    private suspend fun <T> withYuntingThrottle(block: suspend () -> T): T {
        return yuntingSemaphore.withPermit {
            if (yuntingMinIntervalMs > 0L) {
                yuntingThrottleMutex.withLock {
                    val now = clock()
                    if (lastYuntingRequestAt != Long.MIN_VALUE) {
                        val waitMs = yuntingMinIntervalMs - (now - lastYuntingRequestAt)
                        if (waitMs > 0L) {
                            delay(waitMs)
                        }
                    }
                    lastYuntingRequestAt = clock()
                }
            }
            block()
        }
    }

    private fun mergeNationalSources(
        stations: List<RadioStation>,
        cnrChannels: List<CnrChannel>,
    ): List<RadioStation> {
        val cnrNormalized = cnrChannels.map { normalizeName(it.name) to it }
        return stations.map { station ->
            val seen = station.sources.mapTo(HashSet()) { it.url }
            val extra = ArrayList<RadioSource>(2)
            val stationNorm = normalizeName(station.name)
            val matched = findMatchingCnr(stationNorm, cnrNormalized)
            if (matched != null && seen.add(matched.url)) {
                extra.add(
                    RadioSource(
                        url = matched.url,
                        format = RadioParsers.formatOf(matched.url),
                        provider = "央广网",
                        label = "",
                        signed = RadioParsers.isSigned(matched.url),
                        slot = matched.slot,
                    )
                )
            }
            val freeUrl = RadioApi.CNR_FREE_URLS[stationNorm]
            if (freeUrl != null && seen.add(freeUrl)) {
                extra.add(
                    RadioSource(
                        url = freeUrl,
                        format = "HLS",
                        provider = "央广网",
                        label = "",
                        signed = false,
                        slot = "cnr_free",
                    )
                )
            }
            if (extra.isEmpty()) station else station.copy(sources = station.sources + extra)
        }
    }

    private fun findMatchingCnr(
        stationNorm: String,
        cnrNormalized: List<Pair<String, CnrChannel>>,
    ): CnrChannel? {
        if (stationNorm.isEmpty()) return null
        cnrNormalized.firstOrNull { (cnrNorm, _) -> cnrNorm == stationNorm }?.let { return it.second }
        return cnrNormalized.firstOrNull { (cnrNorm, _) ->
            cnrNorm.isNotEmpty() && (stationNorm.contains(cnrNorm) || cnrNorm.contains(stationNorm))
        }?.second
    }

    private fun normalizeName(raw: String): String {
        val halfWidth = raw
            .replace('（', '(')
            .replace('）', ')')
            .replace(PAREN_CONTENT_REGEX, "")
        return halfWidth.replace(WHITESPACE_REGEX, "")
    }

    private fun cacheKeyFor(station: RadioStation): String = when (station.category) {
        RadioCategory.GENRE -> genreKey(station.genreId)
        else -> cacheKeyFor(station.category, station.provinceCode)
    }

    private fun cacheKeyFor(category: RadioCategory, subKey: String): String = when (category) {
        RadioCategory.NATIONAL -> KEY_NATIONAL
        RadioCategory.LOCAL -> localKey(subKey)
        RadioCategory.ONLINE -> KEY_ONLINE
        RadioCategory.GENRE -> genreKey(subKey)
    }

    private fun localKey(provinceCode: String): String = "local_$provinceCode"

    private fun genreKey(genreId: String): String = "qt_genre_$genreId"
}
