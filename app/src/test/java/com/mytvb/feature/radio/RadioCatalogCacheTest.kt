package com.mytvb.feature.radio

import com.mytvb.feature.radio.data.CachedCatalog
import com.mytvb.feature.radio.data.RadioCatalogCache
import com.mytvb.feature.radio.model.RadioCategory
import com.mytvb.feature.radio.model.RadioProvince
import com.mytvb.feature.radio.model.RadioSource
import com.mytvb.feature.radio.model.RadioStation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RadioCatalogCacheTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    @Test
    fun writeThenRead_returnsEqualCatalog() {
        val dir = File(tempFolder.root, "sub_cache")
        val cache = RadioCatalogCache(dir)
        val entry = CachedCatalog(
            fetchedAt = 123_456_789L,
            stations = listOf(
                RadioStation(
                    id = "yt_1",
                    name = "测试台",
                    category = RadioCategory.LOCAL,
                    provinceCode = "110000",
                    provinceName = "北京",
                    sources = listOf(RadioSource("https://a/1.m3u8", "HLS", "云听", "高", true)),
                )
            ),
        )

        cache.write("local_110000", entry)
        assertEquals(entry, cache.read("local_110000"))
    }

    @Test
    fun read_missingKey_returnsNull() {
        val cache = RadioCatalogCache(tempFolder.root)
        assertNull(cache.read("not_exists"))
    }

    @Test
    fun read_corruptedFile_returnsNull() {
        val cache = RadioCatalogCache(tempFolder.root)
        File(tempFolder.root, "broken.json").writeText("not valid json {{{")
        assertNull(cache.read("broken"))
    }

    @Test
    fun write_overwritesExistingKeyWithLatest() {
        val cache = RadioCatalogCache(tempFolder.root)
        val first = CachedCatalog(
            fetchedAt = 1000L,
            provinces = listOf(RadioProvince("110000", "北京")),
        )
        val second = CachedCatalog(
            fetchedAt = 2000L,
            provinces = listOf(RadioProvince("310000", "上海"), RadioProvince("440000", "广东")),
        )

        cache.write("provinces", first)
        cache.write("provinces", second)
        assertEquals(second, cache.read("provinces"))
    }
}
