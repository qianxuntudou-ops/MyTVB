package com.mytvb.feature.player

import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 播放状态快照（看门狗判因 / 诊断日志的统一口径）的可测部分。 */
class PlaybackDiagTest {

    @Test
    fun `state names are stable for log grepping`() {
        fun name(state: Int) = PlaybackDiag(state, true, false, 0L, 0L, 0, 0).stateName
        assertEquals("IDLE", name(Player.STATE_IDLE))
        assertEquals("BUFFERING", name(Player.STATE_BUFFERING))
        assertEquals("READY", name(Player.STATE_READY))
        assertEquals("ENDED", name(Player.STATE_ENDED))
    }

    @Test
    fun `format exposes the fields watchdog triage depends on`() {
        val diag = PlaybackDiag(
            state = Player.STATE_BUFFERING,
            playWhenReady = true,
            isLoading = true,
            positionMs = 845_711L,
            bufferedAheadMs = 30_000L,
            videoWidth = 3840,
            videoHeight = 2160
        ).format()
        assertTrue(diag.contains("state=BUFFERING"))
        assertTrue(diag.contains("bufferedAheadMs=30000"))
        assertTrue(diag.contains("positionMs=845711"))
        assertTrue(diag.contains("videoSize=3840x2160"))
        assertFalse(diag.contains("PlaybackDiag"))
    }
}
