package com.mytvb.feature.radio

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import com.mytvb.feature.radio.player.RadioFallbackDecision
import com.mytvb.feature.radio.player.RadioFallbackPolicy
import com.mytvb.feature.radio.player.RadioPlayerController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.mockito.Mockito
import java.io.IOException

class RadioFallbackPolicyTest {

    @Test
    fun decide_403_signed_notRefreshed_refreshesAndRetries() {
        val decision = RadioFallbackPolicy.decide(
            httpCode = 403,
            sourceSigned = true,
            alreadyRefreshed = false,
            sourceIndex = 0,
            sourceCount = 3,
        )
        assertEquals(RadioFallbackDecision.RefreshAndRetry, decision)
    }

    @Test
    fun decide_403_signed_alreadyRefreshed_movesToNextSource() {
        val decision = RadioFallbackPolicy.decide(
            httpCode = 403,
            sourceSigned = true,
            alreadyRefreshed = true,
            sourceIndex = 0,
            sourceCount = 3,
        )
        assertEquals(RadioFallbackDecision.NextSource(1), decision)
    }

    @Test
    fun decide_403_unsigned_movesToNextSourceWithoutRefresh() {
        val decision = RadioFallbackPolicy.decide(
            httpCode = 403,
            sourceSigned = false,
            alreadyRefreshed = false,
            sourceIndex = 0,
            sourceCount = 3,
        )
        assertEquals(RadioFallbackDecision.NextSource(1), decision)
    }

    @Test
    fun decide_500_signed_movesToNextSource() {
        val decision = RadioFallbackPolicy.decide(
            httpCode = 500,
            sourceSigned = true,
            alreadyRefreshed = false,
            sourceIndex = 0,
            sourceCount = 3,
        )
        assertEquals(RadioFallbackDecision.NextSource(1), decision)
    }

    @Test
    fun decide_nullCode_lastSource_fails() {
        val decision = RadioFallbackPolicy.decide(
            httpCode = null,
            sourceSigned = true,
            alreadyRefreshed = true,
            sourceIndex = 2,
            sourceCount = 3,
        )
        assertEquals(RadioFallbackDecision.Fail, decision)
    }

    @Test
    fun decide_403_alreadyRefreshed_lastSource_fails() {
        val decision = RadioFallbackPolicy.decide(
            httpCode = 403,
            sourceSigned = true,
            alreadyRefreshed = true,
            sourceIndex = 2,
            sourceCount = 3,
        )
        assertEquals(RadioFallbackDecision.Fail, decision)
    }

    @Test
    fun decide_nullCode_unsigned_middleSource_movesToNextSource() {
        val decision = RadioFallbackPolicy.decide(
            httpCode = null,
            sourceSigned = false,
            alreadyRefreshed = false,
            sourceIndex = 1,
            sourceCount = 3,
        )
        assertEquals(RadioFallbackDecision.NextSource(2), decision)
    }

    @OptIn(UnstableApi::class)
    @Test
    fun findHttpCode_extracts403_handlesPlainIO_andBreaksCauseCycles() {
        val dataSpec = DataSpec.Builder()
            .setUri(Mockito.mock(Uri::class.java))
            .build()
        val httpCause = HttpDataSource.InvalidResponseCodeException(
            403,
            "Forbidden",
            null,
            emptyMap(),
            dataSpec,
            ByteArray(0),
        )
        val wrapped = PlaybackException(
            "x",
            httpCause,
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
        )
        assertEquals(403, RadioPlayerController.findHttpCode(wrapped))

        assertNull(RadioPlayerController.findHttpCode(IOException("network error")))

        val selfCycle = object : Throwable("self-cycle") {
            override val cause: Throwable
                get() = this
        }
        assertNull(RadioPlayerController.findHttpCode(selfCycle))

        val nodeA = RuntimeException("a")
        val nodeB = RuntimeException("b", nodeA)
        nodeA.initCause(nodeB)
        assertNull(RadioPlayerController.findHttpCode(nodeA))
    }
}
