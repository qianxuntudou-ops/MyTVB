package com.mytvb.feature.radio

import com.mytvb.feature.radio.data.NATIONAL_PROVINCE
import com.mytvb.feature.radio.data.RadioApi
import com.mytvb.feature.radio.data.RadioApiException
import com.mytvb.feature.radio.data.RadioApiSource
import com.mytvb.feature.radio.data.RadioCatalogCache
import com.mytvb.feature.radio.data.RadioCatalogRepository
import com.mytvb.feature.radio.model.CnrChannel
import com.mytvb.feature.radio.model.RadioCategory
import com.mytvb.feature.radio.model.RadioGenre
import com.mytvb.feature.radio.model.RadioProvince
import com.mytvb.feature.radio.model.RadioSource
import com.mytvb.feature.radio.model.RadioStation
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicInteger

class RadioCatalogRepositoryTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private class FakeRadioApi : RadioApiSource {
        var provincesResult: List<RadioProvince> = emptyList()
        var provincesError: Throwable? = null
        val provincesCalls = AtomicInteger(0)

        var yuntingResult: List<RadioStation> = emptyList()
        var yuntingError: Throwable? = null
        var yuntingDelayMs: Long = 0L
        val yuntingCalls = AtomicInteger(0)

        var cnrResult: List<CnrChannel> = emptyList()
        var cnrError: Throwable? = null
        val cnrCalls = AtomicInteger(0)

        var qingtingResult: List<RadioStation> = emptyList()
        var qingtingError: Throwable? = null
        val qingtingCalls = AtomicInteger(0)

        var qingtingGenresResult: List<RadioGenre> = emptyList()
        var qingtingGenresError: Throwable? = null
        val qingtingGenresCalls = AtomicInteger(0)

        var qingtingGenreResult: List<RadioStation> = emptyList()
        var qingtingGenreError: Throwable? = null
        val qingtingGenreCalls = AtomicInteger(0)

        override suspend fun fetchProvinces(): List<RadioProvince> {
            provincesCalls.incrementAndGet()
            provincesError?.let { throw it }
            return provincesResult
        }

        override suspend fun fetchYunting(
            province: RadioProvince,
            category: RadioCategory,
        ): List<RadioStation> {
            yuntingCalls.incrementAndGet()
            if (yuntingDelayMs > 0L) delay(yuntingDelayMs)
            yuntingError?.let { throw it }
            return yuntingResult
        }

        override suspend fun fetchCnr(): List<CnrChannel> {
            cnrCalls.incrementAndGet()
            cnrError?.let { throw it }
            return cnrResult
        }

        override suspend fun fetchQingting(): List<RadioStation> {
            qingtingCalls.incrementAndGet()
            qingtingError?.let { throw it }
            return qingtingResult
        }

        override suspend fun fetchQingtingGenres(): List<RadioGenre> {
            qingtingGenresCalls.incrementAndGet()
            qingtingGenresError?.let { throw it }
            return qingtingGenresResult
        }

        override suspend fun fetchQingtingGenre(genreId: String): List<RadioStation> {
            qingtingGenreCalls.incrementAndGet()
            qingtingGenreError?.let { throw it }
            return qingtingGenreResult
        }
    }

    private fun ytStation(
        id: String,
        name: String,
        category: RadioCategory = RadioCategory.NATIONAL,
        url: String = "https://yt.example.com/$id.m3u8?key=k1&time=100",
        signed: Boolean = true,
        province: RadioProvince = NATIONAL_PROVINCE,
    ): RadioStation = RadioStation(
        id = id,
        name = name,
        category = category,
        provinceCode = province.code,
        provinceName = province.name,
        sources = listOf(
            RadioSource(
                url = url,
                format = "HLS",
                provider = "云听",
                label = "高",
                signed = signed,
            )
        ),
    )

    private fun newRepo(
        api: FakeRadioApi,
        clock: () -> Long,
    ): RadioCatalogRepository = RadioCatalogRepository(
        api = api,
        cache = RadioCatalogCache(tempFolder.newFolder()),
        clock = clock,
        yuntingMinIntervalMs = 0L,
    )

    @Test
    fun national_mergesCnrBackupAndFreeUrlsInExpectedOrder() = runTest {
        val api = FakeRadioApi().apply {
            yuntingResult = listOf(
                ytStation("yt_1", "中国之声"),
                ytStation("yt_2", "经济之声"),
                ytStation("yt_3", "中华之声"),
            )
            cnrResult = listOf(
                CnrChannel("中国之声", "https://ngcdn001.cnr.cn/live/zgzs/index.m3u8?key=ck1&time=999"),
                CnrChannel("经济之声", "https://ngcdn002.cnr.cn/live/jjzs/index.m3u8?key=ck2&time=999"),
            )
        }
        val repo = newRepo(api) { 10_000L }

        val result = repo.national()
        assertEquals(3, result.size)

        val zgzs = result[0]
        assertEquals(3, zgzs.sources.size)
        assertEquals("云听", zgzs.sources[0].provider)
        assertEquals("央广网", zgzs.sources[1].provider)
        assertEquals("https://ngcdn001.cnr.cn/live/zgzs/index.m3u8?key=ck1&time=999", zgzs.sources[1].url)
        assertTrue(zgzs.sources[1].signed)
        assertEquals("央广网", zgzs.sources[2].provider)
        assertEquals(RadioApi.CNR_FREE_URLS["中国之声"], zgzs.sources[2].url)
        assertFalse(zgzs.sources[2].signed)

        val jjzs = result[1]
        assertEquals(3, jjzs.sources.size)
        assertEquals(RadioApi.CNR_FREE_URLS["经济之声"], jjzs.sources.last().url)
        assertFalse(jjzs.sources.last().signed)

        val other = result[2]
        assertEquals(1, other.sources.size)
        assertEquals("云听", other.sources[0].provider)
    }

    @Test
    fun national_cnrFailure_stillReturnsYuntingAndFreeUrls() = runTest {
        val api = FakeRadioApi().apply {
            yuntingResult = listOf(
                ytStation("yt_1", "中国之声"),
                ytStation("yt_2", "经济之声"),
                ytStation("yt_3", "中华之声"),
            )
            cnrError = RadioApiException(502, "CNR down")
        }
        val repo = newRepo(api) { 10_000L }

        val result = repo.national()
        assertEquals(3, result.size)
        val zgzs = result[0]
        assertEquals(2, zgzs.sources.size)
        assertEquals("云听", zgzs.sources[0].provider)
        assertEquals(RadioApi.CNR_FREE_URLS["中国之声"], zgzs.sources[1].url)
        assertFalse(zgzs.sources[1].signed)
        assertEquals(1, result[2].sources.size)
    }

    @Test
    fun yuntingFailure_withCachedData_fallsBackToCache() = runTest {
        var now = 10_000L
        val api = FakeRadioApi().apply {
            yuntingResult = listOf(ytStation("yt_1", "中国之声"))
            cnrResult = emptyList()
        }
        val repo = newRepo(api) { now }

        val first = repo.national()
        assertEquals(1, first.size)

        // 超过 TTL 后网络失败，应回退旧缓存
        now += RadioCatalogRepository.CATALOG_TTL_MS + 1000L
        api.yuntingError = RadioApiException(503, "Yunting 503")

        val fallback = repo.national()
        assertEquals(1, fallback.size)
        assertEquals("yt_1", fallback[0].id)
    }

    @Test
    fun yuntingFailure_withoutCache_throwsRadioApiException() = runTest {
        val api = FakeRadioApi().apply {
            yuntingError = RadioApiException(503, "Yunting 503")
        }
        val repo = newRepo(api) { 10_000L }

        try {
            repo.national()
            fail("Expected RadioApiException")
        } catch (e: RadioApiException) {
            assertEquals(503, e.code)
        }
    }

    @Test
    fun provinces_filtersOutNationalCodeZero() = runTest {
        val list = buildList {
            add(RadioProvince("0", "国家"))
            for (i in 1..32) {
                add(RadioProvince("${100000 + i}", "省$i"))
            }
        }
        assertEquals(33, list.size)

        val api = FakeRadioApi().apply { provincesResult = list }
        val repo = newRepo(api) { 10_000L }

        val result = repo.provinces()
        assertEquals(32, result.size)
        assertTrue(result.none { it.code == "0" })
    }

    @Test
    fun needsRefresh_checksFreshWindowAndSignedFlag() = runTest {
        var now = 100_000L
        val station = ytStation("yt_1", "中国之声")
        val api = FakeRadioApi().apply {
            yuntingResult = listOf(station)
            cnrResult = emptyList()
        }
        val repo = newRepo(api) { now }

        val loaded = repo.national().first()

        now += 60_000L // 1 分钟
        assertFalse(repo.needsRefresh(loaded))

        now += 4 * 60_000L // 共 5 分钟 > 4 分钟窗口
        assertTrue(repo.needsRefresh(loaded))

        val unsignedStation = RadioStation(
            id = "qt_100",
            name = "蜻蜓台",
            category = RadioCategory.ONLINE,
            sources = listOf(RadioSource("https://ls.qingting.fm/live/100.m3u8", "HLS", "蜻蜓", "", signed = false)),
        )
        assertFalse(repo.needsRefresh(unsignedStation))
    }

    @Test
    fun refresh_refreshesSignedStationThrowsWhenMissingAndSkipsUnsigned() = runTest {
        var now = 10_000L
        val oldStation = ytStation("yt_1", "中国之声", url = "https://yt/old.m3u8?key=old&time=1")
        val newStation = ytStation("yt_1", "中国之声", url = "https://yt/new.m3u8?key=new&time=2")
        val api = FakeRadioApi().apply {
            yuntingResult = listOf(newStation)
            cnrResult = emptyList()
        }
        val repo = newRepo(api) { now }

        val refreshed = repo.refresh(oldStation)
        assertEquals(1, api.yuntingCalls.get())
        assertEquals("https://yt/new.m3u8?key=new&time=2", refreshed.sources[0].url)

        // 返回列表不含同 id → 抛 RadioApiException
        api.yuntingResult = listOf(ytStation("yt_999", "其他台"))
        try {
            repo.refresh(oldStation)
            fail("Expected RadioApiException")
        } catch (e: RadioApiException) {
            assertEquals(0, e.code)
        }

        // unsigned 台 → 不调接口
        val callsBefore = api.yuntingCalls.get()
        val unsigned = RadioStation(
            id = "qt_1",
            name = "网络台",
            category = RadioCategory.ONLINE,
            sources = listOf(RadioSource("https://ls.qingting.fm/live/1.m3u8", "HLS", "蜻蜓", "", signed = false)),
        )
        val same = repo.refresh(unsigned)
        assertEquals(unsigned, same)
        assertEquals(callsBefore, api.yuntingCalls.get())
    }

    @Test
    fun national_concurrentRequestsCoalesceIntoSingleApiCall() = runTest {
        val api = FakeRadioApi().apply {
            yuntingResult = listOf(ytStation("yt_1", "中国之声"))
            yuntingDelayMs = 50L
            cnrResult = emptyList()
        }
        val repo = newRepo(api) { 10_000L }

        val results = (1..10).map { async { repo.national() } }.awaitAll()
        assertEquals(10, results.size)
        assertTrue(results.all { it.size == 1 && it[0].id == "yt_1" })
        assertEquals(1, api.yuntingCalls.get())
    }

    @Test
    fun ttlCachesSecondCallAndForceRefreshHitsNetwork() = runTest {
        var now = 10_000L
        val province = RadioProvince("110000", "北京")
        val api = FakeRadioApi().apply {
            yuntingResult = listOf(ytStation("yt_bj", "北京新闻", RadioCategory.LOCAL, province = province))
        }
        val repo = newRepo(api) { now }

        repo.local(province)
        assertEquals(1, api.yuntingCalls.get())

        now += 30_000L
        repo.local(province)
        assertEquals(1, api.yuntingCalls.get())

        repo.local(province, forceRefresh = true)
        assertEquals(2, api.yuntingCalls.get())
    }

    @Test
    fun national_disallowStaleOnFailure_throwsWhenNetworkFailsWithCache() = runTest {
        var now = 10_000L
        val api = FakeRadioApi().apply {
            yuntingResult = listOf(ytStation("yt_1", "中国之声"))
            cnrResult = emptyList()
        }
        val repo = newRepo(api) { now }

        assertEquals(1, repo.national().size)

        now += RadioCatalogRepository.CATALOG_TTL_MS + 1000L
        api.yuntingError = RadioApiException(503, "Yunting 503")

        try {
            repo.national(allowStaleOnFailure = false)
            fail("Expected RadioApiException")
        } catch (e: RadioApiException) {
            assertEquals(503, e.code)
        }
    }

    @Test
    fun national_allowStaleOnFailureDefault_returnsStaleCacheOnFailure() = runTest {
        var now = 10_000L
        val api = FakeRadioApi().apply {
            yuntingResult = listOf(ytStation("yt_1", "中国之声"))
            cnrResult = emptyList()
        }
        val repo = newRepo(api) { now }

        assertEquals(1, repo.national().size)

        now += RadioCatalogRepository.CATALOG_TTL_MS + 1000L
        api.yuntingError = RadioApiException(503, "Yunting 503")

        val fallback = repo.national()
        assertEquals(1, fallback.size)
        assertEquals("yt_1", fallback[0].id)
    }

    @Test
    fun national_mergeDeduplicatesUrls() = runTest {
        val freeUrl = requireNotNull(RadioApi.CNR_FREE_URLS["中国之声"])
        val api = FakeRadioApi().apply {
            yuntingResult = listOf(
                ytStation("yt_1", "中国之声", url = freeUrl, signed = false)
            )
            cnrResult = listOf(CnrChannel("中国之声", freeUrl))
        }
        val repo = newRepo(api) { 10_000L }

        val zgzs = repo.national().first()
        assertEquals(1, zgzs.sources.count { it.url == freeUrl })
        assertEquals(1, zgzs.sources.size)
    }

    @Test
    fun national_cachesCnrWithinFreshWindowAndRefetchesAfterExpiry() = runTest {
        var now = 10_000L
        val api = FakeRadioApi().apply {
            yuntingResult = listOf(ytStation("yt_1", "中国之声"))
            cnrResult = listOf(
                CnrChannel("中国之声", "https://ngcdn001.cnr.cn/live/zgzs/index.m3u8?key=ck1&time=999")
            )
        }
        val repo = newRepo(api) { now }

        repo.national()
        assertEquals(1, api.cnrCalls.get())

        now += 60_000L
        repo.national()
        assertEquals(1, api.cnrCalls.get())

        now += 5 * 60_000L
        repo.national()
        assertEquals(2, api.cnrCalls.get())
    }

    @Test
    fun refresh_localWithBlankProvinceCode_throwsRadioApiException() = runTest {
        val api = FakeRadioApi()
        val repo = newRepo(api) { 10_000L }
        val station = ytStation(
            id = "yt_local",
            name = "某地方台",
            category = RadioCategory.LOCAL,
            province = RadioProvince("", ""),
        )

        try {
            repo.refresh(station)
            fail("Expected RadioApiException")
        } catch (e: RadioApiException) {
            assertEquals(0, e.code)
        }
        assertEquals(0, api.yuntingCalls.get())
    }

    @Test
    fun cachedAgeMs_noCache_returnsNull() = runTest {
        val repo = newRepo(FakeRadioApi()) { 10_000L }

        assertNull(repo.cachedAgeMs(RadioCategory.NATIONAL, ""))
        assertNull(repo.cachedAgeMs(RadioCategory.LOCAL, "110000"))
        assertNull(repo.cachedAgeMs(RadioCategory.ONLINE, ""))
    }

    @Test
    fun cachedAgeMs_afterLoad_returnsAge() = runTest {
        var now = 10_000L
        val province = RadioProvince("110000", "北京")
        val api = FakeRadioApi().apply {
            yuntingResult = listOf(ytStation("yt_1", "中国之声"))
            cnrResult = emptyList()
        }
        val repo = newRepo(api) { now }

        repo.national()
        now += 30_000L
        assertEquals(30_000L, repo.cachedAgeMs(RadioCategory.NATIONAL, ""))

        api.yuntingResult = listOf(
            ytStation("yt_bj", "北京新闻", RadioCategory.LOCAL, province = province)
        )
        repo.local(province)
        assertEquals(0L, repo.cachedAgeMs(RadioCategory.LOCAL, province.code))
    }

    @Test
    fun applyLineRanks_stationNotInTable_returnsUnchanged() {
        val repo = newRepo(FakeRadioApi()) { 10_000L }
        repo.setLineRanks(mapOf("yt_other" to listOf("playUrlLow", "mp3PlayUrlHigh")))
        val station = RadioStation(
            id = "yt_639",
            name = "中国之声",
            category = RadioCategory.NATIONAL,
            sources = listOf(
                RadioSource("https://a", "HLS", "云听", "高", true, "mp3PlayUrlHigh"),
                RadioSource("https://b", "HLS", "云听", "低", true, "playUrlLow"),
            ),
        )

        val result = repo.applyLineRanks(station)
        assertEquals(station, result)
    }

    @Test
    fun applyLineRanks_singleSource_returnsUnchanged() {
        val repo = newRepo(FakeRadioApi()) { 10_000L }
        repo.setLineRanks(mapOf("yt_639" to listOf("playUrlLow", "mp3PlayUrlHigh")))
        val station = RadioStation(
            id = "yt_639",
            name = "中国之声",
            category = RadioCategory.NATIONAL,
            sources = listOf(
                RadioSource("https://a", "HLS", "云听", "高", true, "mp3PlayUrlHigh"),
            ),
        )

        val result = repo.applyLineRanks(station)
        assertEquals(station, result)
    }

    @Test
    fun applyLineRanks_fullReorder_sortsAllSourcesByRank() {
        val repo = newRepo(FakeRadioApi()) { 10_000L }
        repo.setLineRanks(
            mapOf("yt_639" to listOf("cnr_free", "playUrlMulti", "mp3PlayUrlHigh", "playUrlLow"))
        )
        val station = RadioStation(
            id = "yt_639",
            name = "中国之声",
            category = RadioCategory.NATIONAL,
            sources = listOf(
                RadioSource("https://high", "HLS", "云听", "高", true, "mp3PlayUrlHigh"),
                RadioSource("https://multi", "HLS", "云听", "", true, "playUrlMulti"),
                RadioSource("https://low", "HLS", "云听", "低", true, "playUrlLow"),
                RadioSource("https://free", "HLS", "央广网", "", false, "cnr_free"),
            ),
        )

        val result = repo.applyLineRanks(station)
        assertEquals(
            listOf("cnr_free", "playUrlMulti", "mp3PlayUrlHigh", "playUrlLow"),
            result.sources.map { it.slot },
        )
    }

    @Test
    fun applyLineRanks_partialRanks_unrankedRemainAtEndInOriginalOrder() {
        val repo = newRepo(FakeRadioApi()) { 10_000L }
        repo.setLineRanks(mapOf("yt_639" to listOf("mp3PlayUrlLow", "cnr_H")))
        val station = RadioStation(
            id = "yt_639",
            name = "中国之声",
            category = RadioCategory.NATIONAL,
            sources = listOf(
                RadioSource("https://high", "HLS", "云听", "高", true, "mp3PlayUrlHigh"),
                RadioSource("https://multi", "HLS", "云听", "", true, "playUrlMulti"),
                RadioSource("https://mp3low", "MP3", "云听", "低", true, "mp3PlayUrlLow"),
                RadioSource("https://free", "HLS", "央广网", "", false, "cnr_free"),
                RadioSource("https://cnrh", "HLS", "央广网", "", true, "cnr_H"),
            ),
        )

        val result = repo.applyLineRanks(station)
        assertEquals(
            listOf("mp3PlayUrlLow", "cnr_H", "mp3PlayUrlHigh", "playUrlMulti", "cnr_free"),
            result.sources.map { it.slot },
        )
    }

    @Test
    fun catalogOutputsAndRefresh_applyLineRanksOnCacheAndNetworkPaths() = runTest {
        val api = FakeRadioApi().apply {
            yuntingResult = listOf(
                RadioStation(
                    id = "yt_639",
                    name = "中国之声",
                    category = RadioCategory.NATIONAL,
                    provinceCode = NATIONAL_PROVINCE.code,
                    provinceName = NATIONAL_PROVINCE.name,
                    sources = listOf(
                        RadioSource("https://yt/high.m3u8?key=k&time=1", "HLS", "云听", "高", true, "mp3PlayUrlHigh"),
                        RadioSource("https://yt/low.m3u8?key=k&time=1", "HLS", "云听", "低", true, "playUrlLow"),
                    ),
                )
            )
            cnrResult = listOf(
                CnrChannel("中国之声", "https://ngcdn001.cnr.cn/live/zgzs/index.m3u8?key=ck1&time=999", slot = "cnr_H")
            )
            qingtingResult = listOf(
                RadioStation(
                    id = "qt_20500149",
                    name = "两广之声音乐台",
                    category = RadioCategory.ONLINE,
                    sources = listOf(
                        RadioSource("https://ls.qingting.fm/live/20500149.m3u8", "HLS", "蜻蜓", "", false, "qt_hls"),
                        RadioSource("https://lhttp.qingting.fm/live/20500149/64k.mp3", "MP3", "蜻蜓", "", false, "qt_mp3_64k"),
                    ),
                )
            )
        }
        val repo = newRepo(api) { 10_000L }

        // 先无排名表拉取并写入缓存
        val initial = repo.national().first()
        assertEquals(listOf("mp3PlayUrlHigh", "playUrlLow", "cnr_H", "cnr_free"), initial.sources.map { it.slot })

        // 更新排名表后命中缓存路径仍应按新排名重排
        repo.setLineRanks(
            mapOf(
                "yt_639" to listOf("cnr_free", "cnr_H", "playUrlLow"),
                "qt_20500149" to listOf("qt_mp3_64k", "qt_hls"),
            )
        )
        val fromCache = repo.national().first()
        assertEquals(listOf("cnr_free", "cnr_H", "playUrlLow", "mp3PlayUrlHigh"), fromCache.sources.map { it.slot })
        assertEquals(1, api.yuntingCalls.get())

        val refreshed = repo.refresh(initial)
        assertEquals(listOf("cnr_free", "cnr_H", "playUrlLow", "mp3PlayUrlHigh"), refreshed.sources.map { it.slot })

        val online = repo.online().first()
        assertEquals(listOf("qt_mp3_64k", "qt_hls"), online.sources.map { it.slot })
    }

    @Test
    fun genres_cacheHitSkipsNetworkCall() = runTest {
        var now = 10_000L
        val expected = listOf(
            RadioGenre("433", "资讯台"),
            RadioGenre("442", "音乐台"),
        )
        val api = FakeRadioApi().apply { qingtingGenresResult = expected }
        val repo = newRepo(api) { now }

        assertEquals(expected, repo.genres())
        assertEquals(1, api.qingtingGenresCalls.get())

        now += 60_000L
        assertEquals(expected, repo.genres())
        assertEquals(1, api.qingtingGenresCalls.get())
    }

    @Test
    fun genre_cacheHitAndStaleFallbackOnFailure() = runTest {
        var now = 10_000L
        val station = RadioStation(
            id = "qt_20500149",
            name = "两广之声音乐台",
            category = RadioCategory.GENRE,
            sources = listOf(
                RadioSource("https://ls.qingting.fm/live/20500149.m3u8", "HLS", "蜻蜓", "", false, "qt_hls"),
                RadioSource("https://lhttp.qingting.fm/live/20500149/64k.mp3", "MP3", "蜻蜓", "", false, "qt_mp3_64k"),
            ),
            genreId = "442",
        )
        val api = FakeRadioApi().apply { qingtingGenreResult = listOf(station) }
        val repo = newRepo(api) { now }

        assertNull(repo.cachedAgeMs(RadioCategory.GENRE, genreId = "442"))

        val first = repo.genre("442")
        assertEquals(listOf(station), first)
        assertEquals(1, api.qingtingGenreCalls.get())

        now += 30_000L
        val cached = repo.genre("442")
        assertEquals(listOf(station), cached)
        assertEquals(1, api.qingtingGenreCalls.get())
        assertEquals(30_000L, repo.cachedAgeMs(RadioCategory.GENRE, genreId = "442"))
        assertEquals(30_000L, repo.cachedAgeMs(RadioCategory.GENRE, "442"))

        now += RadioCatalogRepository.CATALOG_TTL_MS + 1000L
        api.qingtingGenreError = RadioApiException(502, "Qingting 502")
        val stale = repo.genre("442")
        assertEquals(listOf(station), stale)
        assertEquals(2, api.qingtingGenreCalls.get())
    }

    @Test
    fun refresh_genreStationMissingIdOrBlankGenreIdThrowsRadioApiException() = runTest {
        val signedGenreStation = RadioStation(
            id = "qt_442_1",
            name = "测试音乐台",
            category = RadioCategory.GENRE,
            sources = listOf(
                RadioSource("https://example.com/1.m3u8?key=k&time=1", "HLS", "蜻蜓", "", true, "qt_hls"),
            ),
            genreId = "442",
        )
        val api = FakeRadioApi().apply {
            qingtingGenreResult = listOf(
                RadioStation(
                    id = "qt_other",
                    name = "其他音乐台",
                    category = RadioCategory.GENRE,
                    sources = listOf(
                        RadioSource("https://example.com/2.m3u8?key=k&time=2", "HLS", "蜻蜓", "", true, "qt_hls"),
                    ),
                    genreId = "442",
                )
            )
        }
        val repo = newRepo(api) { 10_000L }

        try {
            repo.refresh(signedGenreStation)
            fail("Expected RadioApiException")
        } catch (e: RadioApiException) {
            assertEquals(0, e.code)
        }
        assertEquals(1, api.qingtingGenreCalls.get())

        val blankGenre = signedGenreStation.copy(genreId = "")
        try {
            repo.refresh(blankGenre)
            fail("Expected RadioApiException")
        } catch (e: RadioApiException) {
            assertEquals(0, e.code)
        }
        assertEquals(1, api.qingtingGenreCalls.get())
    }

    @Test
    fun genre_appliesLineRanksOnNetworkAndCachePaths() = runTest {
        val api = FakeRadioApi().apply {
            qingtingGenreResult = listOf(
                RadioStation(
                    id = "qt_20500149",
                    name = "两广之声音乐台",
                    category = RadioCategory.GENRE,
                    sources = listOf(
                        RadioSource("https://ls.qingting.fm/live/20500149.m3u8", "HLS", "蜻蜓", "", false, "qt_hls"),
                        RadioSource("https://lhttp.qingting.fm/live/20500149/64k.mp3", "MP3", "蜻蜓", "", false, "qt_mp3_64k"),
                    ),
                    genreId = "442",
                )
            )
        }
        val repo = newRepo(api) { 10_000L }

        val initial = repo.genre("442").first()
        assertEquals(listOf("qt_hls", "qt_mp3_64k"), initial.sources.map { it.slot })

        repo.setLineRanks(mapOf("qt_20500149" to listOf("qt_mp3_64k", "qt_hls")))
        val fromCache = repo.genre("442").first()
        assertEquals(listOf("qt_mp3_64k", "qt_hls"), fromCache.sources.map { it.slot })
        assertEquals(1, api.qingtingGenreCalls.get())

        val fromNetwork = repo.genre("442", forceRefresh = true).first()
        assertEquals(listOf("qt_mp3_64k", "qt_hls"), fromNetwork.sources.map { it.slot })
        assertEquals(2, api.qingtingGenreCalls.get())
    }
}
