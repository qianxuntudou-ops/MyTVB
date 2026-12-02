package com.mytvb.feature.radio

import com.mytvb.feature.radio.data.CachedCatalog
import com.mytvb.feature.radio.data.RadioJson
import com.mytvb.feature.radio.model.RadioCategory
import com.mytvb.feature.radio.model.RadioProvince
import com.mytvb.feature.radio.model.RadioSource
import com.mytvb.feature.radio.model.RadioStation
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RadioJsonTest {

    private fun sampleStation(): RadioStation = RadioStation(
        id = "yt_639",
        name = "中国之声",
        category = RadioCategory.NATIONAL,
        logo = "https://example.com/logo.png",
        program = "新闻和报纸摘要",
        provinceCode = "0",
        provinceName = "国家",
        sources = listOf(
            RadioSource(
                url = "https://example.com/live/1.m3u8?key=aaa&time=123",
                format = "HLS",
                provider = "云听",
                label = "高",
                signed = true,
                slot = "mp3PlayUrlHigh",
            ),
            RadioSource(
                url = "https://example.com/live/1.mp3",
                format = "MP3",
                provider = "云听",
                label = "低",
                signed = false,
                slot = "mp3PlayUrlLow",
            ),
        ),
    )

    @Test
    fun station_roundTripPreservesAllFieldsAndSources() {
        val original = sampleStation()
        val json = RadioJson.stationToJson(original)
        val restored = RadioJson.stationFromJson(JSONObject(json.toString()))
        assertEquals(original, restored)
    }

    @Test
    fun catalog_roundTripPreservesProvincesAndStations() {
        val provCatalog = CachedCatalog(
            fetchedAt = 1_700_000_000_000L,
            provinces = listOf(
                RadioProvince("110000", "北京"),
                RadioProvince("310000", "上海"),
            ),
        )
        assertEquals(provCatalog, RadioJson.catalogFromJson(RadioJson.catalogToJson(provCatalog)))

        val stationCatalog = CachedCatalog(
            fetchedAt = 1_700_000_123_456L,
            stations = listOf(sampleStation()),
        )
        assertEquals(stationCatalog, RadioJson.catalogFromJson(RadioJson.catalogToJson(stationCatalog)))
    }

    @Test
    fun catalogFromJson_invalidInputReturnsNull() {
        assertNull(RadioJson.catalogFromJson("{bad"))
        assertNull(RadioJson.catalogFromJson("{}"))
        assertNull(RadioJson.catalogFromJson("""{"fetchedAt":"not_a_number","stations":[]}"""))
        assertNull(RadioJson.catalogFromJson("""{"fetchedAt":123,"stations":"bad"}"""))
    }

    @Test
    fun favorite_roundTripAndInvalidInput() {
        val station = sampleStation()
        val addedAt = 1_750_000_000_000L
        val text = RadioJson.favoriteToJson(addedAt, station)
        assertEquals(addedAt to station, RadioJson.favoriteFromJson(text))
        assertNull(RadioJson.favoriteFromJson("oops"))
        assertNull(RadioJson.favoriteFromJson("""{"addedAt":123}"""))
    }

    @Test
    fun stationFromJson_unknownCategoryFallsBackToLocal() {
        val json = RadioJson.stationToJson(sampleStation()).apply {
            put("category", "UNKNOWN_CAT")
        }
        val restored = RadioJson.stationFromJson(json)
        assertEquals(RadioCategory.LOCAL, restored.category)
    }

    @Test
    fun source_slotRoundTrip() {
        val source = RadioSource(
            url = "https://ls.qingting.fm/live/20500149.m3u8",
            format = "HLS",
            provider = "蜻蜓",
            label = "",
            signed = false,
            slot = "qt_hls",
        )
        val json = RadioJson.sourceToJson(source)
        assertEquals("qt_hls", json.getString("slot"))
        assertEquals(source, RadioJson.sourceFromJson(JSONObject(json.toString())))
    }

    @Test
    fun sourceFromJson_missingSlotDefaultsToEmpty() {
        val legacyJson = JSONObject(
            """
            {
              "url": "https://example.com/live/1.m3u8",
              "format": "HLS",
              "provider": "云听",
              "label": "高",
              "signed": true
            }
            """.trimIndent()
        )
        val restored = RadioJson.sourceFromJson(legacyJson)
        assertEquals("", restored.slot)
    }

    @Test
    fun station_genreCategoryAndGenreIdRoundTrip() {
        val genreStation = RadioStation(
            id = "qt_20500149",
            name = "两广之声音乐台",
            category = RadioCategory.GENRE,
            logo = "http://pic.qtfm.cn/a.jpg",
            program = "经典金曲",
            sources = listOf(
                RadioSource(
                    url = "https://ls.qingting.fm/live/20500149.m3u8",
                    format = "HLS",
                    provider = "蜻蜓",
                    label = "",
                    signed = false,
                    slot = "qt_hls",
                )
            ),
            genreId = "442",
        )
        val json = RadioJson.stationToJson(genreStation)
        assertEquals("GENRE", json.getString("category"))
        assertEquals("442", json.getString("genreId"))

        val restored = RadioJson.stationFromJson(JSONObject(json.toString()))
        assertEquals(genreStation, restored)
    }

    @Test
    fun stationFromJson_legacyJsonMissingGenreIdDefaultsToEmpty() {
        val legacyJson = JSONObject(
            """
            {
              "id": "qt_4804",
              "name": "怀集音乐之声",
              "category": "ONLINE",
              "logo": "",
              "program": "",
              "provinceCode": "",
              "provinceName": "",
              "sources": []
            }
            """.trimIndent()
        )
        val restored = RadioJson.stationFromJson(legacyJson)
        assertEquals(RadioCategory.ONLINE, restored.category)
        assertEquals("", restored.genreId)
    }
}
