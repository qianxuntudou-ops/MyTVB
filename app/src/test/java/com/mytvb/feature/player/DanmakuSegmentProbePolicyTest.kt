package com.mytvb.feature.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DanmakuSegmentProbePolicyTest {

    @Test
    fun parseFailure_isAlwaysSuspicious() {
        val probe = VideoPlayerPlayInfoGateway.DanmakuSegmentProbe(
            bytes = ByteArray(300),
            elemCount = -1,
            state = -1
        )
        val expectation = VideoPlayerPlayInfoGateway.DanmakuSegmentExpectation(
            expectedCount = 1000,
            minimumUsefulCount = 600
        )

        assertTrue(VideoPlayerPlayInfoGateway.isSuspiciousDanmakuSegment(probe, null))
        assertTrue(VideoPlayerPlayInfoGateway.isSuspiciousDanmakuSegment(probe, expectation))
    }

    @Test
    fun tinyEmptyPayload_isSuspicious() {
        val probe = VideoPlayerPlayInfoGateway.DanmakuSegmentProbe(
            bytes = ByteArray(64),
            elemCount = 0,
            state = 0
        )

        assertTrue(VideoPlayerPlayInfoGateway.isSuspiciousDanmakuSegment(probe, null))
    }

    @Test
    fun emptyPayloadAboveTinyRange_withoutExpectation_isNotSuspicious() {
        val probe = VideoPlayerPlayInfoGateway.DanmakuSegmentProbe(
            bytes = ByteArray(65),
            elemCount = 0,
            state = 0
        )

        assertFalse(VideoPlayerPlayInfoGateway.isSuspiciousDanmakuSegment(probe, null))
    }

    @Test
    fun zeroBytePayload_isNotSuspicious() {
        val probe = VideoPlayerPlayInfoGateway.DanmakuSegmentProbe(
            bytes = ByteArray(0),
            elemCount = 0,
            state = 0
        )

        assertFalse(VideoPlayerPlayInfoGateway.isSuspiciousDanmakuSegment(probe, null))
    }

    @Test
    // 仅 state 的 1..64 字节空包既有设计即判可疑、走兜底。
    fun stateOnlyEmptySegment_isTreatedAsSuspicious() {
        val probe = VideoPlayerPlayInfoGateway.DanmakuSegmentProbe(
            bytes = byteArrayOf(0x10, 0x01),
            elemCount = 0,
            state = 1
        )

        assertTrue(VideoPlayerPlayInfoGateway.isSuspiciousDanmakuSegment(probe, null))
    }

    @Test
    fun shrunkPayload_withExpectation_isSuspicious() {
        val expectation = VideoPlayerPlayInfoGateway.DanmakuSegmentExpectation(
            expectedCount = 1000,
            minimumUsefulCount = 600
        )
        val shrunk = VideoPlayerPlayInfoGateway.DanmakuSegmentProbe(
            bytes = ByteArray(1024),
            elemCount = 300,
            state = 0
        )

        assertTrue(VideoPlayerPlayInfoGateway.isSuspiciousDanmakuSegment(shrunk, expectation))
        assertFalse(VideoPlayerPlayInfoGateway.isSuspiciousDanmakuSegment(shrunk.copy(elemCount = 600), expectation))
    }

    @Test
    fun expectation_belowThreshold_isNull() {
        assertNull(VideoPlayerPlayInfoGateway.buildDanmakuSegmentExpectation(199))
        val expectation = VideoPlayerPlayInfoGateway.buildDanmakuSegmentExpectation(200)

        assertEquals(120, expectation!!.minimumUsefulCount)
    }
}
