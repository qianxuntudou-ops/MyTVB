package com.mytvb.feature.radio

import com.mytvb.feature.radio.data.RadioApiException
import com.mytvb.feature.radio.data.RadioParsers
import com.mytvb.feature.radio.model.RadioCategory
import com.mytvb.feature.radio.model.RadioGenre
import com.mytvb.feature.radio.model.RadioProvince
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RadioParsersTest {

    @Test
    fun provinces_parsesRealSample() {
        val json = """
            {
              "code": 0,
              "message": "SUCCESS",
              "data": [
                {"provinceName": "国家", "provinceCode": 0},
                {"provinceName": "安徽", "provinceCode": 340000},
                {"provinceName": "北京", "provinceCode": 110000}
              ],
              "extInfo": null
            }
        """.trimIndent()

        val result = RadioParsers.provinces(JSONObject(json))
        assertEquals(3, result.size)
        assertEquals(RadioProvince("0", "国家"), result[0])
        assertEquals(RadioProvince("340000", "安徽"), result[1])
        assertEquals(RadioProvince("110000", "北京"), result[2])
    }

    @Test
    fun yuntingList_allFourStreamsPresent_preservesPriorityOrderAndLabels() {
        val json = """
            {
              "code": 0,
              "message": "SUCCESS",
              "data": [
                {
                  "contentId": "692",
                  "title": "环球资讯广播",
                  "subtitle": "正在直播：环球新闻眼",
                  "image": "https://ytmedia.radio.cn/CCYT%2F202302%2F09%2F16%2F78TPTKDEspxwVe2m9DzSNW2xBHcNHIIUkkF2023020916167.png",
                  "playUrlLow": "http://ytlive.radio.cn/130/radios/10692/index_10692.m3u8?type=1&key=bea109306b27cfd37990acecde56fefe&time=6b0e9532",
                  "mp3PlayUrlLow": "http://ytcast2.radio.cn/110/radios/30692/index_30692.m3u8?type=1&key=4493d27918d99fadb041aaf5bfeda438&time=6b0e9532",
                  "mp3PlayUrlHigh": "http://ytcast2.radio.cn/110/radios/40692/index_40692.m3u8?type=1&key=856b2c241e0771cd117b419cbd4c03f9&time=6b0e9532",
                  "playUrlMulti": "http://ytcast2.radio.cn/110/radios/60692/index_60692.m3u8?type=1&key=635c6b075329d626ad404f3052666e93&time=6b0e9532"
                }
              ],
              "extInfo": null
            }
        """.trimIndent()
        val province = RadioProvince("0", "国家")

        val stations = RadioParsers.yuntingList(JSONObject(json), RadioCategory.NATIONAL, province)
        assertEquals(1, stations.size)

        val station = stations[0]
        assertEquals("yt_692", station.id)
        assertEquals("环球资讯广播", station.name)
        assertEquals(RadioCategory.NATIONAL, station.category)
        assertEquals(
            "https://ytmedia.radio.cn/CCYT%2F202302%2F09%2F16%2F78TPTKDEspxwVe2m9DzSNW2xBHcNHIIUkkF2023020916167.png",
            station.logo,
        )
        assertEquals("环球新闻眼", station.program)
        assertEquals("0", station.provinceCode)
        assertEquals("国家", station.provinceName)

        assertEquals(4, station.sources.size)
        assertEquals(
            listOf(
                "http://ytcast2.radio.cn/110/radios/40692/index_40692.m3u8?type=1&key=856b2c241e0771cd117b419cbd4c03f9&time=6b0e9532",
                "http://ytcast2.radio.cn/110/radios/60692/index_60692.m3u8?type=1&key=635c6b075329d626ad404f3052666e93&time=6b0e9532",
                "http://ytcast2.radio.cn/110/radios/30692/index_30692.m3u8?type=1&key=4493d27918d99fadb041aaf5bfeda438&time=6b0e9532",
                "http://ytlive.radio.cn/130/radios/10692/index_10692.m3u8?type=1&key=bea109306b27cfd37990acecde56fefe&time=6b0e9532",
            ),
            station.sources.map { it.url },
        )
        assertEquals(listOf("高", "", "低", "低"), station.sources.map { it.label })
        assertEquals(
            listOf("mp3PlayUrlHigh", "playUrlMulti", "mp3PlayUrlLow", "playUrlLow"),
            station.sources.map { it.slot },
        )
        assertTrue(station.sources.all { it.provider == "云听" && it.format == "HLS" && it.signed })
    }

    @Test
    fun yuntingList_onlyPlayUrlLowAndNullSubtitle_parsesSingleSourceAndEmptyProgram() {
        val json = """
            {
              "code": 0,
              "message": "SUCCESS",
              "data": [
                {
                  "contentId": "357",
                  "title": "北京城市广播副中心之声",
                  "subtitle": null,
                  "image": "https://ytmedia.radio.cn/25010/adfile/202607/28/00/JCTUgBxvCfxNM4ZtlD3SZOnPj69P2026072800788.jpg",
                  "playUrlLow": "http://ytcast.radio.cn/62/radios/10357/index_10357.m3u8?type=1&key=4d6ad7268a2a8042cff3c131a2df8d98&time=6b0e9533",
                  "mp3PlayUrlLow": "",
                  "mp3PlayUrlHigh": null,
                  "playUrlMulti": "null"
                }
              ]
            }
        """.trimIndent()
        val province = RadioProvince("110000", "北京")

        val stations = RadioParsers.yuntingList(JSONObject(json), RadioCategory.LOCAL, province)
        assertEquals(1, stations.size)
        val station = stations[0]
        assertEquals("yt_357", station.id)
        assertEquals("", station.program)
        assertEquals(1, station.sources.size)
        assertEquals("低", station.sources[0].label)
        assertEquals("HLS", station.sources[0].format)
        assertTrue(station.sources[0].signed)
    }

    @Test
    fun yuntingList_allStreamsEmpty_skipsStation() {
        val json = """
            {
              "code": 0,
              "message": "SUCCESS",
              "data": [
                {
                  "contentId": "999",
                  "title": "无流测试台",
                  "subtitle": "停播",
                  "image": "",
                  "playUrlLow": "",
                  "mp3PlayUrlLow": null,
                  "mp3PlayUrlHigh": "null",
                  "playUrlMulti": ""
                },
                {
                  "contentId": "1255",
                  "title": "大兴人民广播电台",
                  "subtitle": "正在直播：大兴新闻",
                  "image": "",
                  "playUrlLow": "http://ytcast.radio.cn/63/radios/11255/index_11255.m3u8?type=1&key=312ab72bc024&time=6b0e9533",
                  "mp3PlayUrlLow": "http://ytcastmp3.radio.cn/63/stream_11255.mp3?type=1&key=4d14f930&time=6b0e9533",
                  "mp3PlayUrlHigh": "http://ytcastmp3.radio.cn/63/stream_21255.mp3?type=1&key=9575910b&time=6b0e9533",
                  "playUrlMulti": ""
                }
              ]
            }
        """.trimIndent()
        val province = RadioProvince("110000", "北京")

        val stations = RadioParsers.yuntingList(JSONObject(json), RadioCategory.LOCAL, province)
        assertEquals(1, stations.size)
        assertEquals("yt_1255", stations[0].id)
        assertEquals(listOf("MP3", "MP3", "HLS"), stations[0].sources.map { it.format })
    }

    @Test
    fun cnrList_parsesRealSampleAndDeduplicatesCategories() {
        val json = """
            {
              "code": "200",
              "data": {
                "categories": [
                  {
                    "detail": [
                      {
                        "id": "1",
                        "name": "中国之声",
                        "other_info11": [
                          {"resolution": "H", "url": "https://ngcdn001.cnr.cn/live/zgzs/index.m3u8?key=e64dbbc254200a7b4428be1124955c1d&time=1796117612"},
                          {"resolution": "M", "url": "https://ngcdn001.cnr.cn/live/zgzs/index.m3u8?key=e64dbbc254200a7b4428be1124955c1d&time=1796117612"}
                        ]
                      },
                      {
                        "id": "2",
                        "name": "经济之声",
                        "other_info11": [
                          {"resolution": "H", "url": "https://ngcdn002.cnr.cn/live/jjzs/index.m3u8?key=f0b99a91932024a716b101f822b49c4c&time=1796117612"}
                        ]
                      },
                      {
                        "id": "4",
                        "name": "音乐之声",
                        "other_info11": [
                          {"resolution": "L", "url": "https://ngcdn003.cnr.cn/live/yyzs/index.m3u8?key=269930536814c706c223a374240df6cc&time=1796117612"}
                        ]
                      }
                    ]
                  },
                  {
                    "detail": [
                      {
                        "id": "1",
                        "name": "中国之声",
                        "other_info11": [
                          {"resolution": "H", "url": "https://ngcdn001.cnr.cn/live/zgzs/index.m3u8?key=e64dbbc254200a7b4428be1124955c1d&time=1796117612"}
                        ]
                      }
                    ]
                  }
                ]
              }
            }
        """.trimIndent()

        val channels = RadioParsers.cnrList(JSONObject(json))
        assertEquals(3, channels.size)
        assertEquals("中国之声", channels[0].name)
        assertEquals(
            "https://ngcdn001.cnr.cn/live/zgzs/index.m3u8?key=e64dbbc254200a7b4428be1124955c1d&time=1796117612",
            channels[0].url,
        )
        assertEquals("cnr_H", channels[0].slot)
        assertEquals("经济之声", channels[1].name)
        assertEquals("cnr_H", channels[1].slot)
        assertEquals("音乐之声", channels[2].name)
        assertEquals(
            "https://ngcdn003.cnr.cn/live/yyzs/index.m3u8?key=269930536814c706c223a374240df6cc&time=1796117612",
            channels[2].url,
        )
        assertEquals("cnr_L", channels[2].slot)
    }

    @Test
    fun qingtingList_parsesRealSampleWithHlsFirstAndMp3Second() {
        val json = """
            {
              "Success": "ok",
              "Data": [
                {
                  "content_id": 20500149,
                  "content_type": "channel",
                  "cover": "http://pic.qtfm.cn/2022/0619/20220619063631.jpeg",
                  "title": "两广之声音乐台"
                },
                {
                  "content_id": 4804,
                  "content_type": "channel",
                  "cover": "http://pic.qtfm.cn/2020/1016/20201016121634.png",
                  "title": "怀集音乐之声"
                },
                {
                  "content_id": 4915,
                  "content_type": "channel",
                  "cover": null,
                  "title": "清晨音乐台"
                }
              ]
            }
        """.trimIndent()

        val stations = RadioParsers.qingtingList(JSONObject(json))
        assertEquals(3, stations.size)

        val first = stations[0]
        assertEquals("qt_20500149", first.id)
        assertEquals("两广之声音乐台", first.name)
        assertEquals(RadioCategory.ONLINE, first.category)
        assertEquals("http://pic.qtfm.cn/2022/0619/20220619063631.jpeg", first.logo)
        assertEquals(2, first.sources.size)
        assertEquals("https://ls.qingting.fm/live/20500149.m3u8", first.sources[0].url)
        assertEquals("HLS", first.sources[0].format)
        assertEquals("蜻蜓", first.sources[0].provider)
        assertEquals("", first.sources[0].label)
        assertFalse(first.sources[0].signed)
        assertEquals("qt_hls", first.sources[0].slot)
        assertEquals("https://lhttp.qingting.fm/live/20500149/64k.mp3", first.sources[1].url)
        assertEquals("MP3", first.sources[1].format)
        assertEquals("蜻蜓", first.sources[1].provider)
        assertEquals("", first.sources[1].label)
        assertFalse(first.sources[1].signed)
        assertEquals("qt_mp3_64k", first.sources[1].slot)

        assertEquals("qt_4915", stations[2].id)
        assertEquals("", stations[2].logo)
    }

    @Test
    fun formatOf_infersExpectedFormats() {
        assertEquals("HLS", RadioParsers.formatOf("https://example.com/live/x.m3u8"))
        assertEquals("HLS", RadioParsers.formatOf("https://example.com/live/x.m3u8?k=1"))
        assertEquals("MP3", RadioParsers.formatOf("https://example.com/live/x.mp3"))
        assertEquals("MP3", RadioParsers.formatOf("http://ytcastmp3.radio.cn/63/stream_21255.mp3?type=1&key=abc"))
        assertEquals("AAC", RadioParsers.formatOf("https://example.com/live/x.aac"))
        assertEquals("STREAM", RadioParsers.formatOf("https://example.com/live/stream"))
    }

    @Test
    fun isSigned_detectsKeyAndTimeQueryParams() {
        assertTrue(RadioParsers.isSigned("https://example.com/live/x.m3u8?key=abc123"))
        assertTrue(RadioParsers.isSigned("https://example.com/live/x.m3u8?type=1&time=1796117612"))
        assertTrue(RadioParsers.isSigned("https://example.com/live/x.m3u8?key=abc&time=123"))
        assertFalse(RadioParsers.isSigned("https://ngcdn001.cnr.cn/live/zgzs/index.m3u8"))
        assertFalse(RadioParsers.isSigned("https://example.com/live/x.m3u8?type=1&monkey=1&datetime=2"))
    }

    @Test
    fun yuntingList_deduplicatesIdenticalUrlsAndStripsLivePrefix() {
        val dupUrl = "http://ytcast2.radio.cn/110/radios/40639/index_40639.m3u8?type=1&key=aaa&time=123"
        val json = """
            {
              "code": 0,
              "message": "SUCCESS",
              "data": [
                {
                  "contentId": "639",
                  "title": "中国之声",
                  "subtitle": "正在直播：新闻晚高峰 ",
                  "image": "https://ytmedia.radio.cn/logo.png?a=1&amp;b=2",
                  "playUrlMulti": "$dupUrl",
                  "mp3PlayUrlHigh": "$dupUrl",
                  "mp3PlayUrlLow": "http://ytcast2.radio.cn/110/radios/30639/index_30639.m3u8?type=1&amp;key=bbb&amp;time=123",
                  "playUrlLow": "http://ytlive.radio.cn/130/radios/10639/index_10639.m3u8?type=1&key=ccc&time=123"
                }
              ]
            }
        """.trimIndent()
        val province = RadioProvince("0", "国家")

        val stations = RadioParsers.yuntingList(JSONObject(json), RadioCategory.NATIONAL, province)
        assertEquals(1, stations.size)
        val station = stations[0]
        assertEquals("新闻晚高峰", station.program)
        assertEquals("https://ytmedia.radio.cn/logo.png?a=1&b=2", station.logo)
        assertEquals(3, station.sources.size)
        assertEquals(3, station.sources.map { it.url }.toSet().size)
        assertEquals("高", station.sources[0].label)
        assertEquals(
            "http://ytcast2.radio.cn/110/radios/30639/index_30639.m3u8?type=1&key=bbb&time=123",
            station.sources[1].url,
        )
        assertTrue(station.sources[1].signed)
    }

    @Test
    fun qingtingList_parsesNowplayingTitle() {
        val json = """
            {
              "Success": "ok",
              "Data": [
                {
                  "content_id": 20500149,
                  "title": "两广之声音乐台",
                  "cover": "http://pic.qtfm.cn/a.jpg?w=100&amp;h=100",
                  "nowplaying": {
                    "title": " 经典金曲连播 "
                  }
                },
                {
                  "content_id": 4804,
                  "title": "怀集音乐之声",
                  "cover": "",
                  "nowplaying": null
                }
              ]
            }
        """.trimIndent()

        val stations = RadioParsers.qingtingList(JSONObject(json))
        assertEquals(2, stations.size)
        assertEquals("经典金曲连播", stations[0].program)
        assertEquals("http://pic.qtfm.cn/a.jpg?w=100&h=100", stations[0].logo)
        assertEquals("", stations[1].program)
    }

    @Test
    fun cnrList_unescapesHtmlAmpersandInUrl() {
        val json = """
            {
              "code": "200",
              "data": {
                "categories": [
                  {
                    "detail": [
                      {
                        "name": "中国之声",
                        "other_info11": [
                          {"resolution": "H", "url": "https://ngcdn001.cnr.cn/live/zgzs/index.m3u8?key=abc&amp;time=999"}
                        ]
                      }
                    ]
                  }
                ]
              }
            }
        """.trimIndent()

        val channels = RadioParsers.cnrList(JSONObject(json))
        assertEquals(1, channels.size)
        assertEquals(
            "https://ngcdn001.cnr.cn/live/zgzs/index.m3u8?key=abc&time=999",
            channels[0].url,
        )
    }

    @Test
    fun qingtingGenres_parsesOrderedChannelCategoriesWithStringIds() {
        val json = """
            {
              "Success": "ok",
              "Data": {
                "channel_categories": [
                  {"id": 433, "title": "资讯台"},
                  {"id": 442, "title": "音乐台"},
                  {"id": 429, "title": "交通台"}
                ],
                "program_categories": [{"id": 999, "title": "不应被读"}],
                "regions": [{"id": 407, "title": "网络台"}]
              }
            }
        """.trimIndent()

        val result = RadioParsers.qingtingGenres(JSONObject(json))
        assertEquals(
            listOf(
                RadioGenre("433", "资讯台"),
                RadioGenre("442", "音乐台"),
                RadioGenre("429", "交通台"),
            ),
            result,
        )
    }

    @Test
    fun qingtingGenres_nonOkSuccessThrowsRadioApiException() {
        val json = """
            {
              "Success": "fail",
              "Data": {
                "channel_categories": [
                  {"id": 442, "title": "音乐台"}
                ]
              }
            }
        """.trimIndent()

        try {
            RadioParsers.qingtingGenres(JSONObject(json))
            fail("Expected RadioApiException")
        } catch (e: RadioApiException) {
            assertEquals(0, e.code)
        }
    }

    @Test
    fun qingtingGenres_filtersOutBlankTitles() {
        val json = """
            {
              "Success": "ok",
              "Data": {
                "channel_categories": [
                  {"id": 433, "title": "资讯台"},
                  {"id": 442, "title": ""},
                  {"id": 429, "title": "   "},
                  {"id": 439, "title": null},
                  {"id": 432, "title": "文艺台"}
                ]
              }
            }
        """.trimIndent()

        val result = RadioParsers.qingtingGenres(JSONObject(json))
        assertEquals(
            listOf(
                RadioGenre("433", "资讯台"),
                RadioGenre("432", "文艺台"),
            ),
            result,
        )
    }

    @Test
    fun qingtingList_withAndWithoutGenreId_setsCategoryAndGenreId() {
        val json = """
            {
              "Success": "ok",
              "Data": [
                {
                  "content_id": 20500149,
                  "cover": "http://pic.qtfm.cn/a.jpg",
                  "title": "两广之声音乐台",
                  "nowplaying": {"title": "经典金曲"}
                }
              ]
            }
        """.trimIndent()

        val genreStations = RadioParsers.qingtingList(JSONObject(json), genreId = "442")
        assertEquals(1, genreStations.size)
        assertEquals(RadioCategory.GENRE, genreStations[0].category)
        assertEquals("442", genreStations[0].genreId)
        assertEquals("qt_20500149", genreStations[0].id)
        assertEquals(listOf("qt_hls", "qt_mp3_64k"), genreStations[0].sources.map { it.slot })

        val onlineStations = RadioParsers.qingtingList(JSONObject(json))
        assertEquals(1, onlineStations.size)
        assertEquals(RadioCategory.ONLINE, onlineStations[0].category)
        assertEquals("", onlineStations[0].genreId)
    }
}
