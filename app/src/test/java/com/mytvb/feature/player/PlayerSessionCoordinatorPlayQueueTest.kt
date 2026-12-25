package com.mytvb.feature.player

import com.mytvb.feature.player.settings.AfterPlayMode
import com.mytvb.model.video.VideoModel
import com.mytvb.model.video.detail.VideoDetailModel
import com.mytvb.model.video.detail.VideoView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerSessionCoordinatorPlayQueueTest {

    @Test
    fun playQueueBuildsContinuationForListItemWithoutCid() {
        val coordinator = PlayerSessionCoordinator()
        val next = VideoModel(aid = 2L, bvid = "BV2", title = "next", cid = 0L)
        coordinator.updateCurrentVideo(VideoModel(aid = 1L, bvid = "BV1", title = "current", cid = 101L))
        coordinator.replacePlayQueue(listOf(next))

        val plan = coordinator.buildContinuationPlan(
            afterPlayMode = AfterPlayMode.PLAY_QUEUE,
            exitPlayerWhenPlaybackFinished = false,
            hasNextEpisode = false,
            nextEpisode = null
        )

        assertTrue(plan is PlayerSessionCoordinator.ContinuationPlan.PlayIntent)
        val intent = (plan as PlayerSessionCoordinator.ContinuationPlan.PlayIntent).intent
        assertEquals(ContinuationPlaybackIntent.Kind.PLAY_QUEUE, intent.kind)
        assertEquals(2L, intent.target.aid)
        assertEquals("BV2", intent.target.bvid)
        assertEquals(0L, intent.target.cid)
    }

    @Test
    fun playQueueSkipsBlockedVideosBeforeBuildingContinuation() {
        val coordinator = PlayerSessionCoordinator()
        val blocked = VideoModel(aid = 2L, bvid = "BV2", title = "blocked")
        val allowed = VideoModel(aid = 3L, bvid = "BV3", title = "allowed")
        coordinator.setContentGate(
            isVideoAllowed = { it.aid != blocked.aid },
            isEpisodeAllowed = { true }
        )
        coordinator.updateCurrentVideo(VideoModel(aid = 1L, bvid = "BV1", title = "current"))
        coordinator.replacePlayQueue(listOf(blocked, allowed))

        val plan = coordinator.buildContinuationPlan(
            afterPlayMode = AfterPlayMode.PLAY_QUEUE,
            exitPlayerWhenPlaybackFinished = false,
            hasNextEpisode = false,
            nextEpisode = null
        )

        assertTrue(plan is PlayerSessionCoordinator.ContinuationPlan.PlayIntent)
        val intent = (plan as PlayerSessionCoordinator.ContinuationPlan.PlayIntent).intent
        assertEquals(ContinuationPlaybackIntent.Kind.PLAY_QUEUE, intent.kind)
        assertEquals(3L, intent.target.aid)
    }

    @Test
    fun recommendContinuationIgnoresBlockedRelatedVideo() {
        val coordinator = PlayerSessionCoordinator()
        val blocked = VideoModel(aid = 2L, bvid = "BV2", title = "blocked")
        val allowed = VideoModel(aid = 3L, bvid = "BV3", title = "allowed")
        coordinator.setContentGate(
            isVideoAllowed = { it.aid != blocked.aid },
            isEpisodeAllowed = { true }
        )
        coordinator.updateCurrentVideo(VideoModel(aid = 1L, bvid = "BV1", title = "current"))
        coordinator.updateRelatedVideos(listOf(blocked, allowed))

        val plan = coordinator.buildContinuationPlan(
            afterPlayMode = AfterPlayMode.RECOMMEND,
            exitPlayerWhenPlaybackFinished = false,
            hasNextEpisode = false,
            nextEpisode = null
        )

        assertTrue(plan is PlayerSessionCoordinator.ContinuationPlan.PlayIntent)
        val intent = (plan as PlayerSessionCoordinator.ContinuationPlan.PlayIntent).intent
        assertEquals(ContinuationPlaybackIntent.Kind.RECOMMEND, intent.kind)
        assertEquals(3L, intent.target.aid)
    }

    @Test
    fun blockedNextEpisodeDoesNotBuildContinuation() {
        val coordinator = PlayerSessionCoordinator()
        val nextEpisode = VideoPlayerViewModel.PlayableEpisode(
            cid = 20L,
            title = "blocked",
            aid = 2L,
            bvid = "BV2"
        )
        coordinator.setContentGate(
            isVideoAllowed = { true },
            isEpisodeAllowed = { it.aid != nextEpisode.aid }
        )

        val plan = coordinator.buildContinuationPlan(
            afterPlayMode = AfterPlayMode.NEXT_EPISODE,
            exitPlayerWhenPlaybackFinished = false,
            hasNextEpisode = true,
            nextEpisode = nextEpisode
        )

        assertTrue(plan is PlayerSessionCoordinator.ContinuationPlan.ShowController)
    }

    @Test
    fun canPlayEpisodeUsesContentGateWithoutChangingEpisodeIndexes() {
        val coordinator = PlayerSessionCoordinator()
        val allowed = VideoPlayerViewModel.PlayableEpisode(cid = 10L, title = "allowed", aid = 1L)
        val blocked = VideoPlayerViewModel.PlayableEpisode(cid = 20L, title = "blocked", aid = 2L)
        coordinator.setContentGate(
            isVideoAllowed = { true },
            isEpisodeAllowed = { it.aid != blocked.aid }
        )

        coordinator.updateEpisodes(listOf(allowed, blocked))

        assertEquals(listOf(allowed, blocked), coordinator.getEpisodes())
        assertTrue(coordinator.canPlayEpisode(0))
        assertTrue(!coordinator.canPlayEpisode(1))
    }

    @Test
    fun playQueueDoesNotSkipOtherPagesOfSameArchive() {
        // 多P稿件所有分P共用 bvid：队列里的下一个分P不能被当成「当前视频」跳过
        val coordinator = PlayerSessionCoordinator()
        val nextPage = VideoModel(aid = 1L, bvid = "BV1", cid = 102L, title = "p2")
        coordinator.updateCurrentVideo(VideoModel(aid = 1L, bvid = "BV1", cid = 101L, title = "p1"))
        coordinator.replacePlayQueue(listOf(nextPage))

        val plan = coordinator.buildContinuationPlan(
            afterPlayMode = AfterPlayMode.PLAY_QUEUE,
            exitPlayerWhenPlaybackFinished = false,
            hasNextEpisode = false,
            nextEpisode = null
        )

        assertTrue(plan is PlayerSessionCoordinator.ContinuationPlan.PlayIntent)
        val intent = (plan as PlayerSessionCoordinator.ContinuationPlan.PlayIntent).intent
        assertEquals(ContinuationPlaybackIntent.Kind.PLAY_QUEUE, intent.kind)
        assertEquals(102L, intent.target.cid)
    }

    @Test
    fun nextEpisodeContinuationCarriesVideoModelForCurrentVideoRegistration() {
        // 连播切合集下一集（跨稿件 aid 不同于当前集）：intent 必须携带 video 供宿主在
        // 真正切换时登记 currentVideo，否则 detail 回调以旧视频为 base 合并，评论区等
        // 仍指向上一个视频
        val coordinator = PlayerSessionCoordinator()
        val nextEpisode = VideoPlayerViewModel.PlayableEpisode(
            cid = 20L,
            title = "next episode",
            cover = "http://pic/next.jpg",
            aid = 2L,
            bvid = "BV2",
            duration = 100L
        )

        val plan = coordinator.buildContinuationPlan(
            afterPlayMode = AfterPlayMode.NEXT_EPISODE,
            exitPlayerWhenPlaybackFinished = false,
            hasNextEpisode = true,
            nextEpisode = nextEpisode
        )

        assertTrue(plan is PlayerSessionCoordinator.ContinuationPlan.PlayIntent)
        val intent = (plan as PlayerSessionCoordinator.ContinuationPlan.PlayIntent).intent
        val video = intent.video
        assertTrue("NEXT_EPISODE intent should carry video for currentVideo registration", video != null)
        assertEquals(2L, video?.aid)
        assertEquals("BV2", video?.bvid)
        assertEquals(20L, video?.cid)
    }

    @Test
    fun continuationSwitchThenDetailMergeKeepsNewAid() {
        // 连播切换的完整时序：宿主登记新视频（updateCurrentVideo）→ 新视频 detail
        // 回调合并（updateVideoInfo）→ currentVideo 的 aid 必须是新视频的。
        // 未登记时 merge 会以旧视频为 base 把 aid 钉死，评论区串到上一个视频。
        val coordinator = PlayerSessionCoordinator()
        coordinator.updateCurrentVideo(VideoModel(aid = 1L, bvid = "BV1", title = "old", cid = 101L))
        coordinator.updateCurrentVideo(VideoModel(aid = 2L, bvid = "BV2", title = "new", cid = 202L))
        coordinator.updateVideoInfo(
            VideoDetailModel(view = VideoView(aid = 2L, bvid = "BV2", cid = 202L, title = "new"))
        )
        assertEquals(2L, coordinator.getCurrentVideo()?.aid)
    }

    @Test
    fun updateCurrentEpisodeSwitchesIdentityAndKeepsPresentationFields() {
        // 手动切集（上一集/下一集/选集）就地切换不重拉 detail：宿主必须登记新集身份，
        // 否则评论区/视频信息一直停在上一个视频（issue#137）。登记只换身份字段，
        // 描述/UP 主等展示字段沿用旧值，不能让视频信息弹窗变空。
        val coordinator = PlayerSessionCoordinator()
        coordinator.updateCurrentVideo(
            VideoModel(
                aid = 1L,
                bvid = "BV1",
                cid = 101L,
                title = "ep1",
                desc = "old desc",
                duration = 600L
            )
        )

        coordinator.updateCurrentEpisode(
            VideoPlayerViewModel.PlayableEpisode(
                cid = 202L,
                title = "ep2",
                cover = "http://pic/ep2.jpg",
                aid = 2L,
                bvid = "BV2",
                epId = 55L,
                seasonId = 77L,
                duration = 700L
            )
        )

        val current = coordinator.getCurrentVideo()!!
        assertEquals(2L, current.aid)
        assertEquals("BV2", current.bvid)
        assertEquals(202L, current.cid)
        assertEquals("ep2", current.title)
        assertEquals("http://pic/ep2.jpg", current.coverUrl)
        assertEquals(700L, current.duration)
        assertEquals(55L, current.epid)
        assertEquals(77L, current.sid)
        // 展示字段沿用旧值
        assertEquals("old desc", current.desc)
    }

    @Test
    fun updateCurrentEpisodeIgnoresEpisodeWithoutIdentity() {
        val coordinator = PlayerSessionCoordinator()
        coordinator.updateCurrentVideo(VideoModel(aid = 1L, bvid = "BV1", title = "ep1", cid = 101L))

        coordinator.updateCurrentEpisode(
            VideoPlayerViewModel.PlayableEpisode(cid = 0L, title = "", aid = 0L, bvid = "")
        )

        assertEquals(1L, coordinator.getCurrentVideo()?.aid)
        assertEquals(101L, coordinator.getCurrentVideo()?.cid)
    }

    @Test
    fun nextEpisodeThenQueuePrefersCollectionNext() {
        // 优先合集再列表:有合集下一集时按合集下一集连播,不碰播放队列
        val coordinator = PlayerSessionCoordinator()
        val nextEpisode = VideoPlayerViewModel.PlayableEpisode(
            cid = 20L,
            title = "next episode",
            aid = 2L,
            bvid = "BV2"
        )
        coordinator.updateCurrentVideo(VideoModel(aid = 1L, bvid = "BV1", title = "current", cid = 101L))
        coordinator.replacePlayQueue(listOf(VideoModel(aid = 3L, bvid = "BV3", title = "queued", cid = 301L)))

        val plan = coordinator.buildContinuationPlan(
            afterPlayMode = AfterPlayMode.NEXT_EPISODE_THEN_QUEUE,
            exitPlayerWhenPlaybackFinished = false,
            hasNextEpisode = true,
            nextEpisode = nextEpisode
        )

        assertTrue(plan is PlayerSessionCoordinator.ContinuationPlan.PlayIntent)
        val intent = (plan as PlayerSessionCoordinator.ContinuationPlan.PlayIntent).intent
        assertEquals(ContinuationPlaybackIntent.Kind.NEXT_EPISODE, intent.kind)
        assertEquals(2L, intent.target.aid)
    }

    @Test
    fun nextEpisodeThenQueueFallsBackToPlayQueueWithoutCollectionNext() {
        // 没有合集下一集时回退播放列表中的下一个
        val coordinator = PlayerSessionCoordinator()
        coordinator.updateCurrentVideo(VideoModel(aid = 1L, bvid = "BV1", title = "current", cid = 101L))
        coordinator.replacePlayQueue(listOf(VideoModel(aid = 3L, bvid = "BV3", title = "queued", cid = 301L)))

        val plan = coordinator.buildContinuationPlan(
            afterPlayMode = AfterPlayMode.NEXT_EPISODE_THEN_QUEUE,
            exitPlayerWhenPlaybackFinished = false,
            hasNextEpisode = false,
            nextEpisode = null
        )

        assertTrue(plan is PlayerSessionCoordinator.ContinuationPlan.PlayIntent)
        val intent = (plan as PlayerSessionCoordinator.ContinuationPlan.PlayIntent).intent
        assertEquals(ContinuationPlaybackIntent.Kind.PLAY_QUEUE, intent.kind)
        assertEquals(3L, intent.target.aid)
    }

    @Test
    fun nextEpisodeThenQueueFinishesWhenNothingLeftToPlay() {
        // 合集与播放队列都没有可播内容时结束(不弹控制器/不退出由 exitPlayer 决定)
        val coordinator = PlayerSessionCoordinator()
        coordinator.updateCurrentVideo(VideoModel(aid = 1L, bvid = "BV1", title = "current", cid = 101L))

        val plan = coordinator.buildContinuationPlan(
            afterPlayMode = AfterPlayMode.NEXT_EPISODE_THEN_QUEUE,
            exitPlayerWhenPlaybackFinished = false,
            hasNextEpisode = false,
            nextEpisode = null
        )

        assertTrue(plan is PlayerSessionCoordinator.ContinuationPlan.ShowController)
    }
}
