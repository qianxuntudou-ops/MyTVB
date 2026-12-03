package com.mytvb.feature.radio

import com.mytvb.feature.radio.data.RadioFavoriteStorage
import com.mytvb.feature.radio.data.RadioFavoriteStore
import com.mytvb.feature.radio.data.RadioJson
import com.mytvb.feature.radio.model.RadioCategory
import com.mytvb.feature.radio.model.RadioSource
import com.mytvb.feature.radio.model.RadioStation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class RadioFavoriteStoreTest {

    private class InMemoryFavoriteStorage(initial: Set<String> = emptySet()) : RadioFavoriteStorage {
        var data: Set<String> = initial
        var writeError: Throwable? = null
        override suspend fun read(): Set<String> = data
        override fun write(value: Set<String>) {
            writeError?.let { throw it }
            data = value
        }
    }

    private fun station(id: String, name: String): RadioStation = RadioStation(
        id = id,
        name = name,
        category = RadioCategory.NATIONAL,
        sources = listOf(RadioSource("https://example.com/$id.m3u8", "HLS", "云听")),
    )

    @Test
    fun addAndRemove_updatesListAndIsFavorite() = runTest {
        val storage = InMemoryFavoriteStorage()
        val store = RadioFavoriteStore(storage) { 1000L }
        val s1 = station("yt_1", "中国之声")

        store.add(s1)
        assertEquals(listOf(s1), store.all())
        assertTrue(store.isFavorite("yt_1"))

        store.remove("yt_1")
        assertTrue(store.all().isEmpty())
        assertFalse(store.isFavorite("yt_1"))
    }

    @Test
    fun toggle_switchesStateBackAndForth() = runTest {
        val storage = InMemoryFavoriteStorage()
        val store = RadioFavoriteStore(storage) { 1000L }
        val s1 = station("yt_1", "中国之声")

        assertTrue(store.toggle(s1))
        assertTrue(store.isFavorite("yt_1"))

        assertFalse(store.toggle(s1))
        assertFalse(store.isFavorite("yt_1"))
        assertTrue(store.all().isEmpty())
    }

    @Test
    fun addOrder_returnsMostRecentFirst() = runTest {
        var now = 1000L
        val storage = InMemoryFavoriteStorage()
        val store = RadioFavoriteStore(storage) { now }
        val a = station("yt_a", "台A")
        val b = station("yt_b", "台B")

        store.add(a)
        now = 2000L
        store.add(b)

        assertEquals(listOf(b, a), store.all())
    }

    @Test
    fun corruptedStorageEntry_isSkippedGracefully() = runTest {
        val valid = station("yt_ok", "正常台")
        val storage = InMemoryFavoriteStorage(
            setOf(
                "not a json at all",
                """{"addedAt":"bad","station":{}}""",
                RadioJson.favoriteToJson(5000L, valid),
            )
        )
        val store = RadioFavoriteStore(storage) { 6000L }

        assertEquals(listOf(valid), store.all())
        assertTrue(store.isFavorite("yt_ok"))
    }

    @Test
    fun add_writeThrowsIOException_doesNotMutateMemory() = runTest {
        val storage = InMemoryFavoriteStorage()
        val store = RadioFavoriteStore(storage) { 1000L }
        val s1 = station("yt_1", "中国之声")
        val s2 = station("yt_2", "经济之声")

        store.add(s1)
        storage.writeError = IOException("disk full")

        try {
            store.add(s2)
            fail("Expected IOException")
        } catch (_: IOException) {
            // expected
        }

        assertEquals(listOf(s1), store.all())
        assertFalse(store.isFavorite("yt_2"))
    }
}
