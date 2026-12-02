package com.mytvb.feature.radio

import com.mytvb.feature.radio.data.RadioRankSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioRankSourceTest {

    @Test
    fun parse_validJson_extractsGeneratedAtAndOrderedSlots() {
        val json = """
            {
              "generated_at": "2026-12-02 03:15 UTC",
              "summary": {"total": 2},
              "stations": {
                "yt_639": {
                  "name": "中国之声",
                  "category": "national",
                  "province": "国家",
                  "lines": [
                    {"provider": "央广网", "slot": "cnr_free", "codec": "aac", "sample_rate": 48000, "channels": 2, "bitrate_kbps": 256, "ok": true, "probe_ms": 420, "error": ""},
                    {"provider": "云听", "slot": "mp3PlayUrlHigh", "codec": "aac", "sample_rate": 44100, "channels": 2, "bitrate_kbps": 192, "ok": true, "probe_ms": 850, "error": ""},
                    {"provider": "云听", "slot": "playUrlMulti", "codec": "aac", "sample_rate": 44100, "channels": 2, "bitrate_kbps": 128, "ok": true, "probe_ms": 910, "error": ""}
                  ]
                },
                "qt_20500149": {
                  "name": "两广之声音乐台",
                  "category": "online",
                  "province": "",
                  "lines": [
                    {"provider": "蜻蜓", "slot": "qt_mp3_64k", "ok": true},
                    {"provider": "蜻蜓", "slot": "qt_hls", "ok": true}
                  ]
                }
              }
            }
        """.trimIndent()

        val (generatedAt, ranks) = RadioRankSource.parse(json)
        assertEquals("2026-12-02 03:15 UTC", generatedAt)
        assertEquals(2, ranks.size)
        assertEquals(listOf("cnr_free", "mp3PlayUrlHigh", "playUrlMulti"), ranks["yt_639"])
        assertEquals(listOf("qt_mp3_64k", "qt_hls"), ranks["qt_20500149"])
    }

    @Test
    fun parse_filtersOutNotOkLines() {
        val json = """
            {
              "generated_at": "2026-12-02 03:15 UTC",
              "stations": {
                "yt_639": {
                  "name": "中国之声",
                  "lines": [
                    {"slot": "mp3PlayUrlHigh", "ok": false, "error": "timeout"},
                    {"slot": "playUrlMulti", "ok": true},
                    {"slot": "mp3PlayUrlLow", "ok": false, "error": "404"},
                    {"slot": "playUrlLow", "ok": true}
                  ]
                },
                "yt_dead": {
                  "name": "全部失败台",
                  "lines": [
                    {"slot": "mp3PlayUrlHigh", "ok": false},
                    {"slot": "playUrlLow"}
                  ]
                }
              }
            }
        """.trimIndent()

        val (generatedAt, ranks) = RadioRankSource.parse(json)
        assertEquals("2026-12-02 03:15 UTC", generatedAt)
        assertEquals(1, ranks.size)
        assertEquals(listOf("playUrlMulti", "playUrlLow"), ranks["yt_639"])
        assertNull(ranks["yt_dead"])
    }

    @Test
    fun parse_malformedOrInvalidJson_returnsEmpty() {
        val cases = listOf(
            "",
            "not json",
            "{}",
            """{"generated_at": "2026-12-02 03:15 UTC", "stations": "bad_type"}""",
            """{"generated_at": "2026-12-02 03:15 UTC", "stations": []}""",
        )
        for (raw in cases) {
            val (gen, ranks) = RadioRankSource.parse(raw)
            assertNull("expected null generatedAt for: $raw", gen)
            assertTrue("expected empty ranks for: $raw", ranks.isEmpty())
        }
    }
}
