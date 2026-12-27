package com.mytvb.feature.player

import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import com.mytvb.core.common.log.AppLog
import com.mytvb.feature.player.settings.AfterPlayMode
import com.mytvb.model.video.VideoModel
import com.mytvb.model.video.detail.VideoDetailModel
import java.util.ArrayDeque

@OptIn(UnstableApi::class)
class PlayerSessionCoordinator {

    private companion object {
        const val TAG = "PlayerSession"
    }

    sealed interface ContinuationPlan {
        data class PlayIntent(val intent: ContinuationPlaybackIntent) : ContinuationPlan

        object ExitPlayer : ContinuationPlan

        object ShowController : ContinuationPlan
    }

    private var launchContext: PlayerLaunchContext? = null
    private var launchVideo: VideoModel? = null
    private var currentVideo: VideoModel? = null
    private var launchStartEpisodeIndex: Int = -1
    private val launchQueue = ArrayDeque<VideoModel>()

    private var episodes: List<VideoPlayerViewModel.PlayableEpisode> = emptyList()
    private var selectedEpisodeIndex: Int = 0
    private var relatedVideos: List<VideoModel> = emptyList()
    private var isVideoAllowed: (VideoModel) -> Boolean = { true }
    private var isEpisodeAllowed: (VideoPlayerViewModel.PlayableEpisode) -> Boolean = { true }

    fun setContentGate(
        isVideoAllowed: (VideoModel) -> Boolean,
        isEpisodeAllowed: (VideoPlayerViewModel.PlayableEpisode) -> Boolean
    ) {
        this.isVideoAllowed = isVideoAllowed
        this.isEpisodeAllowed = isEpisodeAllowed
        launchVideo = launchVideo?.takeIf(::isAllowedVideo)
        currentVideo = currentVideo?.takeIf(::isAllowedVideo)
        relatedVideos = relatedVideos.filter(::isAllowedVideo)
        replacePlayQueue(launchQueue.toList())
    }

    fun consumeLaunchContext(arguments: Bundle?): PlayerLaunchContext? {
        val resolved = resolveLaunchContext(arguments) ?: return null
        launchContext = resolved
        launchStartEpisodeIndex = resolved.startEpisodeIndex
        if (launchStartEpisodeIndex >= 0 && selectedEpisodeIndex == 0) {
            selectedEpisodeIndex = launchStartEpisodeIndex
        }
        return resolved
    }

    fun resolveLaunchContext(arguments: Bundle?): PlayerLaunchContext? {
        val args = arguments ?: return null
        return PlayerLaunchContext.create(
            aid = args.getLong(VideoPlayerFragment.ARG_AID, 0L),
            bvid = args.getString(VideoPlayerFragment.ARG_BVID).orEmpty(),
            cid = args.getLong(VideoPlayerFragment.ARG_CID, 0L),
            epId = args.getLong(VideoPlayerFragment.ARG_EP_ID, 0L),
            seasonId = args.getLong(VideoPlayerFragment.ARG_SEASON_ID, 0L),
            seekPositionMs = args.getLong(VideoPlayerFragment.ARG_SEEK_POSITION_MS, 0L),
            startEpisodeIndex = args.getInt(VideoPlayerFragment.ARG_START_EPISODE, -1)
        )
    }

    fun updateVideoInfo(info: VideoDetailModel?) {
        val detailView = info?.view
        trimQueueAgainstCurrent(detailView?.toLaunchVideoModel())
        if (detailView != null) {
            currentVideo = mergeCurrentVideo(currentVideo ?: launchVideo, detailView)
        }
    }

    fun updateCurrentVideo(video: VideoModel?) {
        currentVideo = video?.takeIf(::isAllowedVideo)
    }

    /**
     * 切集（选集面板 / 上一集 / 下一集）时登记当前播放身份。
     *
     * 就地切集（番剧同季、同稿件分P）不重新拉 detail，若宿主不登记，`currentVideo`
     * 会一直是入口那一集的 aid/bvid——评论区、视频信息、UP 主入口全串到上一集
     * （issue#137，021e3ccc 只覆盖了自动连播链）。身份字段取新集，其余展示字段
     * 沿用旧值，避免详情描述的等信息被清空。
     */
    fun updateCurrentEpisode(episode: VideoPlayerViewModel.PlayableEpisode?) {
        if (episode == null) return
        val aid = episode.aid.takeIf { it > 0L }
        val bvid = episode.bvid.takeIf { it.isNotBlank() }
        // 新集没有任何可辨识身份时不动：否则会把 currentVideo 清成空壳
        if (aid == null && bvid == null) return
        val base = getCurrentVideo() ?: VideoModel()
        val merged = base.copy(
            aid = aid ?: base.aid,
            bvid = bvid ?: base.bvid,
            cid = episode.cid.takeIf { it > 0L } ?: base.cid,
            title = episode.title.takeIf { it.isNotBlank() } ?: base.title,
            pic = episode.cover.takeIf { it.isNotBlank() } ?: base.pic,
            cover = episode.cover.takeIf { it.isNotBlank() } ?: base.cover,
            duration = episode.duration.takeIf { it > 0L } ?: base.duration,
            epid = episode.epId.takeIf { it > 0L } ?: base.epid,
            sid = episode.seasonId.takeIf { it > 0L } ?: base.sid
        )
        // 内容门槛（青少年模式）拦截时不登记，也不清空原值
        if (isAllowedVideo(merged)) {
            currentVideo = merged
            AppLog.i(
                TAG,
                "current episode registered aid=${merged.aid} bvid=${merged.bvid} cid=${merged.cid} " +
                    "epId=${merged.epid} title=${merged.title.take(24)}"
            )
        }
    }

    fun updateEpisodes(value: List<VideoPlayerViewModel.PlayableEpisode>) {
        episodes = value
    }

    fun updateSelectedEpisodeIndex(index: Int) {
        selectedEpisodeIndex = index
    }

    fun updateRelatedVideos(value: List<VideoModel>) {
        relatedVideos = value.filter(::isAllowedVideo)
    }

    fun replacePlayQueue(playQueue: List<VideoModel>) {
        launchQueue.clear()
        launchQueue.addAll(playQueue.filter(::isAllowedVideo))
    }

    fun getLaunchVideo(): VideoModel? = launchVideo

    fun getCurrentVideo(): VideoModel? = currentVideo ?: launchVideo

    fun getEpisodes(): List<VideoPlayerViewModel.PlayableEpisode> = episodes

    fun getSelectedEpisodeIndex(): Int = selectedEpisodeIndex

    fun getSelectedEpisode(): VideoPlayerViewModel.PlayableEpisode? = episodes.getOrNull(selectedEpisodeIndex)

    fun canPlayEpisode(index: Int): Boolean {
        val episode = episodes.getOrNull(index) ?: return false
        return isAllowedEpisode(episode)
    }

    fun buildContinuationPlan(
        afterPlayMode: AfterPlayMode,
        exitPlayerWhenPlaybackFinished: Boolean,
        hasNextEpisode: Boolean,
        nextEpisode: VideoPlayerViewModel.PlayableEpisode?
    ): ContinuationPlan {
        fun finishPlan(): ContinuationPlan {
            return if (exitPlayerWhenPlaybackFinished) {
                ContinuationPlan.ExitPlayer
            } else {
                ContinuationPlan.ShowController
            }
        }

        return when (afterPlayMode) {
            AfterPlayMode.NOTHING -> finishPlan()
            AfterPlayMode.RECOMMEND -> {
                val related = nextRelatedVideo()
                AppLog.i(TAG, "continuation recommend pool=${relatedVideos.size} next=${related?.bvid ?: "none"}")
                val target = related?.toPreloadTarget(PlaybackPreloadTarget.Source.AUTOPLAY_COUNTDOWN)
                if (related != null && target != null) {
                    ContinuationPlan.PlayIntent(
                        ContinuationPlaybackIntent(
                            mode = afterPlayMode,
                            kind = ContinuationPlaybackIntent.Kind.RECOMMEND,
                            title = related.title,
                            coverUrl = related.coverUrl,
                            target = target,
                            video = related
                        )
                    )
                } else {
                    finishPlan()
                }
            }
            AfterPlayMode.PLAY_QUEUE -> {
                val intent = buildPlayQueueIntent(afterPlayMode)
                if (intent != null) {
                    ContinuationPlan.PlayIntent(intent)
                } else {
                    finishPlan()
                }
            }
            AfterPlayMode.NEXT_EPISODE -> {
                // 严格按“播放合集中的下一个”执行；没有下一集时不再兜底播队列或推荐。
                val intent = buildNextEpisodeIntent(afterPlayMode, hasNextEpisode, nextEpisode)
                if (intent != null) {
                    ContinuationPlan.PlayIntent(intent)
                } else {
                    finishPlan()
                }
            }
            AfterPlayMode.NEXT_EPISODE_THEN_QUEUE -> {
                // 优先合集中的下一个；没有合集下一集时回退播放列表中的下一个；都没有再结束。
                val intent = buildNextEpisodeIntent(afterPlayMode, hasNextEpisode, nextEpisode)
                    ?: buildPlayQueueIntent(afterPlayMode)
                if (intent != null) {
                    ContinuationPlan.PlayIntent(intent)
                } else {
                    finishPlan()
                }
            }
        }
    }

    private fun buildNextEpisodeIntent(
        mode: AfterPlayMode,
        hasNextEpisode: Boolean,
        nextEpisode: VideoPlayerViewModel.PlayableEpisode?
    ): ContinuationPlaybackIntent? {
        if (!hasNextEpisode || nextEpisode == null || !isAllowedEpisode(nextEpisode)) return null
        return ContinuationPlaybackIntent(
            mode = mode,
            kind = ContinuationPlaybackIntent.Kind.NEXT_EPISODE,
            title = nextEpisode.title,
            coverUrl = nextEpisode.cover,
            target = PlaybackPreloadTarget(
                aid = nextEpisode.aid.takeIf { it > 0L },
                bvid = nextEpisode.bvid.takeIf { it.isNotBlank() },
                cid = nextEpisode.cid,
                epId = nextEpisode.epId.takeIf { it > 0L },
                seasonId = nextEpisode.seasonId.takeIf { it > 0L },
                source = PlaybackPreloadTarget.Source.AUTOPLAY_COUNTDOWN
            ),
            episodeIndex = selectedEpisodeIndex + 1,
            // 连播执行时由宿主登记 currentVideo（合集分集可能跨稿件，
            // aid 与上一集不同，缺了会让评论区等仍指向上一个视频）
            video = VideoModel(
                aid = nextEpisode.aid,
                bvid = nextEpisode.bvid,
                cid = nextEpisode.cid,
                title = nextEpisode.title,
                pic = nextEpisode.cover,
                duration = nextEpisode.duration,
                // 番剧条目可能没有 aid/bvid（老接口只给 ep_id），带上 ep/sid
                // 才不会被内容门槛当「无播放身份」过滤掉
                epid = nextEpisode.epId,
                sid = nextEpisode.seasonId
            )
        )
    }

    private fun buildPlayQueueIntent(mode: AfterPlayMode): ContinuationPlaybackIntent? {
        trimQueueAgainstCurrent(getCurrentVideo())
        // 只「看」不「取」：弹卡/预加载阶段不弹队头，真正执行连播时才由
        // [consumePlayQueueHead] 消费。否则 BACK 取消连播/onStop 清 pending 后会话
        // 重建 plan 时队头已丢失，队列只剩一项时直接落结束面板（issue#210）
        val queuedVideo = peekNextAllowedQueuedVideo()
        val target = queuedVideo?.toPreloadTarget(PlaybackPreloadTarget.Source.AUTOPLAY_COUNTDOWN)
        if (queuedVideo == null || target == null) return null
        return ContinuationPlaybackIntent(
            mode = mode,
            kind = ContinuationPlaybackIntent.Kind.PLAY_QUEUE,
            title = queuedVideo.title,
            coverUrl = queuedVideo.coverUrl,
            target = target,
            video = queuedVideo
        )
    }

    private fun nextRelatedVideo(): VideoModel? {
        val current = getCurrentVideo()
        return relatedVideos.firstOrNull { candidate ->
            isAllowedVideo(candidate) && (current == null || !isSameVideo(candidate, current))
        }
    }

    private fun peekNextAllowedQueuedVideo(): VideoModel? {
        return launchQueue.firstOrNull { isAllowedVideo(it) }
    }

    /**
     * kind=PLAY_QUEUE 的连播真正执行（起播切换）时才消费队头：从队头逐个弹出，
     * 直到命中 [expected]（[buildPlayQueueIntent] 预览时选中的同一视频）。
     * 弹空仍未命中（队列已被替换/清空）返回 false 并打日志。
     */
    fun consumePlayQueueHead(expected: VideoModel?): Boolean {
        if (expected == null) return false
        while (launchQueue.isNotEmpty()) {
            val head = launchQueue.pollFirst()
            if (head != null && isSameVideo(head, expected)) {
                return true
            }
        }
        AppLog.i(
            TAG,
            "play_queue consume missed expected=${expected.bvid} remaining=${launchQueue.size}"
        )
        return false
    }

    /** 播放队列剩余长度（诊断日志 queueRemaining 用），只读不消费。 */
    fun getPlayQueueSize(): Int = launchQueue.size

    private fun trimQueueAgainstCurrent(current: VideoModel?) {
        val currentVideo = current ?: return
        while (launchQueue.peekFirst()?.let { isSameVideo(it, currentVideo) } == true) {
            launchQueue.removeFirst()
        }
    }

    private fun isPlayableVideo(video: VideoModel): Boolean {
        return video.hasPlaybackIdentity
    }

    private fun isAllowedVideo(video: VideoModel): Boolean {
        return isPlayableVideo(video) && isVideoAllowed(video)
    }

    private fun isAllowedEpisode(episode: VideoPlayerViewModel.PlayableEpisode): Boolean {
        return isEpisodeAllowed(episode)
    }

    private fun isSameVideo(left: VideoModel, right: VideoModel): Boolean {
        return when {
            left.playbackEpId > 0L && right.playbackEpId > 0L -> left.playbackEpId == right.playbackEpId
            // 多P稿件所有分P共用 bvid，必须用 cid 区分；否则消费播放队列时会把
            // 同稿件的下一个分P误判成「当前视频」跳过，连播丢集（issue#181）
            left.cid > 0L && right.cid > 0L -> left.cid == right.cid
            left.bvid.isNotBlank() && right.bvid.isNotBlank() -> left.bvid == right.bvid
            left.aid > 0L && right.aid > 0L -> left.aid == right.aid
            else -> left.title == right.title && left.coverUrl == right.coverUrl
        }
    }

    private fun mergeCurrentVideo(
        base: VideoModel?,
        detailView: com.mytvb.model.video.detail.VideoView
    ): VideoModel {
        val current = base
        val preferredCoverUrl = current?.coverUrl
            ?.takeIf { it.isNotBlank() }
            ?: detailView.pic.takeIf { it.isNotBlank() }
            ?: ""
        return VideoModel(
            aid = current?.aid?.takeIf { it > 0L } ?: detailView.aid,
            bvid = current?.bvid
                ?.takeIf { it.isNotBlank() }
                ?: detailView.bvid,
            cid = detailView.cid.takeIf { it > 0L } ?: current?.cid ?: 0L,
            title = detailView.title
                .takeIf { it.isNotBlank() }
                ?: current?.title.orEmpty(),
            pic = preferredCoverUrl,
            cover = preferredCoverUrl,
            desc = detailView.desc
                .takeIf { it.isNotBlank() }
                ?: current?.desc.orEmpty(),
            duration = detailView.duration.takeIf { it > 0L } ?: current?.duration ?: 0L,
            pubDate = detailView.pubDate.takeIf { it > 0L } ?: current?.pubDate ?: 0L,
            createTime = detailView.createTime.takeIf { it > 0L } ?: current?.createTime ?: 0L,
            owner = detailView.owner ?: current?.owner,
            stat = detailView.stat ?: current?.stat,
            bangumi = current?.bangumi,
            pages = current?.pages,
            ugcSeason = current?.ugcSeason,
            play = current?.play ?: 0L,
            videoReview = current?.videoReview ?: 0L,
            typeName = current?.typeName.orEmpty(),
            typeId = current?.typeId ?: 0,
            dynamicText = current?.dynamicText.orEmpty(),
            dimension = detailView.dimension ?: current?.dimension,
            isLive = current?.isLive ?: false,
            roomId = current?.roomId ?: 0L,
            isFollowed = current?.isFollowed ?: false,
            isLike = current?.isLike ?: false,
            isCoin = current?.isCoin ?: false,
            isFavorite = current?.isFavorite ?: false,
            epid = current?.epid ?: 0L,
            sid = current?.sid ?: 0L,
            seasonType = current?.seasonType ?: 0,
            isOgv = current?.isOgv ?: false,
            redirectUrl = detailView.redirectUrl.takeIf { it.isNotBlank() } ?: current?.redirectUrl.orEmpty(),
            teenageMode = current?.teenageMode ?: 0,
            historyProgress = current?.historyProgress ?: 0L,
            historyViewAt = current?.historyViewAt ?: 0L,
            historyBadge = current?.historyBadge.orEmpty(),
            historyBusiness = current?.historyBusiness.orEmpty(),
            isUpowerExclusive = detailView.isUpowerExclusive || current?.isUpowerExclusive ?: false,
            isChargingArc = detailView.isChargingArc || current?.isChargingArc ?: false,
            elecArcType = detailView.elecArcType.takeIf { it > 0 } ?: current?.elecArcType ?: 0,
            elecArcBadge = detailView.elecArcBadge.ifBlank { current?.elecArcBadge.orEmpty() },
            privilegeType = detailView.privilegeType.takeIf { it > 0 } ?: current?.privilegeType ?: 0
        )
    }

    private fun com.mytvb.model.video.detail.VideoView.toLaunchVideoModel(): VideoModel {
        return VideoModel(
            aid = aid,
            bvid = bvid,
            title = title,
            pic = pic,
            cid = cid,
            desc = desc,
            duration = duration,
            pubDate = pubDate,
            owner = owner,
            stat = stat,
            isUpowerExclusive = isUpowerExclusive,
            isChargingArc = isChargingArc,
            elecArcType = elecArcType,
            elecArcBadge = elecArcBadge,
            privilegeType = privilegeType
        )
    }

    private fun VideoModel.toPreloadTarget(source: PlaybackPreloadTarget.Source): PlaybackPreloadTarget? {
        val targetAid = aid.takeIf { it > 0L }
        val targetBvid = bvid.takeIf { it.isNotBlank() }
        val targetEpId = playbackEpId.takeIf { it > 0L }
        if (targetAid == null && targetBvid.isNullOrBlank() && targetEpId == null) {
            return null
        }
        return PlaybackPreloadTarget(
            aid = targetAid,
            bvid = targetBvid,
            cid = cid,
            epId = targetEpId,
            seasonId = playbackSeasonId.takeIf { it > 0L },
            source = source
        )
    }
}
