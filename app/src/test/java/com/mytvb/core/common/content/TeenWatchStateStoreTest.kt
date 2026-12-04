package com.mytvb.core.common.content

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TeenWatchStateStoreTest {

    @Test
    fun encodeWritesThreeBigEndianLongs() {
        val bytes = TeenWatchStateStore.encode(
            TeenWatchStateStore.State(normalMs = 15001L, psasMs = 25002L, restStartMs = 3L)
        )
        assertEquals(24, bytes.size)
        assertArrayEquals(
            byteArrayOf(
                0, 0, 0, 0, 0, 0, 0x3A, 0x99.toByte(),
                0, 0, 0, 0, 0, 0, 0x61, 0xAA.toByte(),
                0, 0, 0, 0, 0, 0, 0, 3,
            ),
            bytes
        )
    }

    @Test
    fun decodeRoundTripsEncode() {
        val state = TeenWatchStateStore.State(normalMs = 15001L, psasMs = 25002L, restStartMs = 3L)
        assertEquals(state, TeenWatchStateStore.decode(TeenWatchStateStore.encode(state)))
    }

    @Test
    fun decodeRejectsWrongLength() {
        assertNull(TeenWatchStateStore.decode(ByteArray(0)))
        assertNull(TeenWatchStateStore.decode(ByteArray(12)))
        assertNull(TeenWatchStateStore.decode(ByteArray(25)))
    }
}
