package com.mytvb.ui.activity

import com.mytvb.model.video.VideoModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerActivityPlayQueueTest {

    @Test
    fun buildPlayQueueReturnsItemsAfterCurrentVideo() {
        val first = VideoModel(aid = 1L, bvid = "BV1", title = "one")
        val second = VideoModel(aid = 2L, bvid = "BV2", title = "two")
        val third = VideoModel(aid = 3L, bvid = "BV3", title = "three")

        val queue = PlayerActivity.buildPlayQueue(listOf(first, second, third), second)

        assertEquals(listOf(third), queue)
    }

    @Test
    fun buildPlayQueueIsEmptyForLastItem() {
        val first = VideoModel(aid = 1L, bvid = "BV1", title = "one")
        val second = VideoModel(aid = 2L, bvid = "BV2", title = "two")

        val queue = PlayerActivity.buildPlayQueue(listOf(first, second), second)

        assertTrue(queue.isEmpty())
    }

    @Test
    fun buildPlayQueueDistinguishesPagesOfSameArchive() {
        val p1 = VideoModel(aid = 1L, bvid = "BV1", cid = 101L, title = "p1")
        val p2 = VideoModel(aid = 1L, bvid = "BV1", cid = 102L, title = "p2")
        val p3 = VideoModel(aid = 1L, bvid = "BV1", cid = 103L, title = "p3")

        val queue = PlayerActivity.buildPlayQueue(listOf(p1, p2, p3), p2)

        assertEquals(listOf(p3), queue)
    }
}
