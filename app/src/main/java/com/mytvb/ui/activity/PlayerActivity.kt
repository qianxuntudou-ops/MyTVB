@file:Suppress("SpellCheckingInspection", "OVERRIDE_DEPRECATION")

package com.mytvb.ui.activity

import com.mytvb.feature.player.PlayerScreenLogic
import com.mytvb.feature.player.PlayerContentGuards
import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.core.app.ActivityOptionsCompat
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.graphics.Rect
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import com.mytvb.feature.player.ContinuationPlaybackIntent
import com.mytvb.feature.player.sponsor.SponsorProgressMarkerView
import android.widget.TextView
import android.widget.Toast
import com.mytvb.core.ui.base.AppToast
import com.mytvb.core.common.ext.toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.AppCompatImageView
import androidx.core.view.isVisible

import androidx.lifecycle.lifecycleScope
import com.mytvb.feature.player.CdnAdaptiveSchedulerHost
import com.mytvb.feature.player.VideoFrameHeartbeat
import com.mytvb.feature.player.VideoFrameStallDetector
import com.mytvb.feature.player.snapshotPlaybackDiag
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.common.C
import androidx.recyclerview.widget.RecyclerView
import com.mytvb.R
import com.mytvb.core.common.content.ContentFilter
import com.mytvb.core.common.log.AppLog
import com.mytvb.core.common.log.MainThreadJankMonitor
import com.mytvb.core.common.settings.ExitDoubleConfirm
import com.mytvb.feature.player.viewpoint.ChapterSegmentBarView
import com.mytvb.feature.player.viewpoint.ViewPointSegments
import com.mytvb.core.ui.base.BaseActivity
import com.mytvb.core.ui.base.ScaledTextView
import com.mytvb.core.ui.system.ViewUtils
import com.mytvb.databinding.FragmentVideoPlayerBinding
import com.mytvb.event.AppEventHub
import com.mytvb.feature.cast.NvaCastController
import com.mytvb.feature.cast.NvaPlayerBridge
import com.mytvb.feature.cast.NvaPlayerSnapshot
import com.mytvb.feature.cast.NvaQnOption
import com.mytvb.feature.player.PlayerInstancePool
import com.mytvb.feature.player.session.PlaybackService
import com.mytvb.feature.player.session.PlaybackSessionCoordinator
import com.mytvb.feature.player.session.PlaybackSessionInfo
import com.mytvb.feature.player.PlaybackStartSeekResolver
import com.mytvb.feature.player.PlaybackStartupTrace
import com.mytvb.feature.player.PlaybackUiCoordinator
import com.mytvb.feature.player.PlayerOverlayCoordinator
import com.mytvb.feature.player.PlayerSessionCoordinator
import com.mytvb.feature.player.PortraitPlayerHalfScreenController
import com.mytvb.feature.player.SeekSession
import com.mytvb.feature.player.SlimTimelineRenderer
import com.mytvb.feature.player.VideoPlayerAutoPlayController
import com.mytvb.feature.player.VideoPlayerOverlayController
import com.mytvb.feature.player.VideoPlayerProgressCoordinator
import com.mytvb.feature.player.VideoPlayerResumeHintController
import com.mytvb.feature.player.VideoPlayerViewModel
import com.mytvb.feature.player.settings.AfterPlayMode
import com.mytvb.feature.player.settings.PlayerSettings
import com.mytvb.feature.player.settings.PlayerSettingsStore
import com.mytvb.feature.player.interaction.InteractionOverlayView
import com.mytvb.feature.player.PlaybackPreloadTarget
import com.mytvb.feature.player.PlaybackEndPanelController
import com.mytvb.feature.player.douyin.DouyinModeManager
import com.mytvb.feature.player.douyin.DouyinPlaybackCoordinator
import com.mytvb.feature.player.view.DouyinModeKeyListener
import com.mytvb.feature.player.view.DouyinModePreview
import com.mytvb.feature.player.view.MyPlayerView
import com.mytvb.feature.player.view.OnPlayerSettingChange
import com.mytvb.feature.player.view.OnVideoSettingChangeListener
import com.mytvb.model.player.ViewPoint
import com.mytvb.model.video.VideoModel
import com.mytvb.model.video.detail.VideoDetailModel
import com.mytvb.model.video.quality.AudioQuality
import com.mytvb.model.video.quality.VideoCodecEnum
import com.mytvb.model.video.quality.VideoQuality
import com.mytvb.ui.adapter.VideoAdapter
import com.mytvb.feature.player.settings.SubtitleDefaultMode
import com.mytvb.feature.player.shortcut.PlayerShortcutAction
import com.mytvb.feature.player.shortcut.PlayerShortcutKeyDispatcher
import com.mytvb.feature.player.shortcut.ShortcutSettingKeys
import com.mytvb.feature.player.shortcut.hasTextInputFocus
import com.mytvb.feature.player.shortcut.showShortcutChoiceDialog
import com.mytvb.feature.player.speed.PlaybackSpeedPolicy
import com.mytvb.core.common.ext.localizedSettingLabel
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

private val riskControlUserHintShown = AtomicBoolean(false)

@UnstableApi
class PlayerActivity : BaseActivity<FragmentVideoPlayerBinding>() {

    companion object {
        private const val TAG = "PlayerActivity"
        private const val EXTRA_AID = "player_aid"
        private const val EXTRA_BVID = "player_bvid"
        private const val EXTRA_CID = "player_cid"
        private const val EXTRA_EP_ID = "player_ep_id"
        private const val EXTRA_SEASON_ID = "player_season_id"
        private const val EXTRA_SEEK_MS = "player_seek_ms"
        private const val EXTRA_START_EPISODE = "player_start_episode"
        private const val EXTRA_STARTUP_TRACE_ID = "player_startup_trace_id"
        private const val EXTRA_STARTUP_TRACE_START_MS = "player_startup_trace_start_ms"
        // 出窗判定容差：seek 回退/重播后 remaining 抬升超过它才取消提前弹的卡（正常播放 remaining 单调减不误伤）
        private const val AUTO_NEXT_PREQUEUE_TOLERANCE_MS = 1000L
        /** 青少年模式-公益广告锁死模式：屏蔽所有操作，播完自动退出。 */
        private const val EXTRA_PSAS_LOCKED = "player_psas_locked"
        /** 期望清晰度 qn（手机投屏下发；0=无偏好，走默认清晰度设置）。 */
        private const val EXTRA_DESIRED_QN = "player_desired_qn"
        /** 本次播放来自手机投屏：跳过 tag 内容过滤拦截（视频是用户手机端主动选的）。 */
        private const val EXTRA_FROM_CAST = "player_from_cast"
        private var pendingPlayQueue: List<VideoModel> = emptyList()

        fun start(
            context: Context,
            aid: Long = 0L,
            bvid: String = "",
            cid: Long = 0L,
            epId: Long = 0L,
            seasonId: Long = 0L,
            seekPositionMs: Long = 0L,
            initialVideo: VideoModel? = null,
            playQueue: List<VideoModel> = emptyList(),
            startEpisodeIndex: Int = -1,
            startupTraceId: String = PlaybackStartupTrace.NO_TRACE,
            startupTraceStartElapsedMs: Long = 0L,
            psasLocked: Boolean = false,
            desiredQn: Int = 0,
            fromCast: Boolean = false
        ) {
            val resolvedAid = aid.takeIf { it > 0L } ?: initialVideo?.aid ?: 0L
            val resolvedBvid = bvid.takeIf { it.isNotBlank() } ?: initialVideo?.bvid.orEmpty()
            // 只带 bvid 的入口（评论内视频链接等）拿本地记录补上次观看的分P；
            // 已带 cid 的入口保持原样，明确点 P 的意图由 VideoRouteNavigator 负责。
            val resolvedCid = cid.takeIf { it > 0L }
                ?: initialVideo?.cid
                ?: com.mytvb.feature.player.progress.PlaybackProgressStore
                    .getLastWatchedCid(resolvedBvid).takeIf { it > 0L }
                ?: 0L
            val resolvedEpId = epId.takeIf { it > 0L } ?: initialVideo?.playbackEpId ?: 0L
            val resolvedSeasonId = seasonId.takeIf { it > 0L }
                ?: initialVideo?.playbackSeasonId
                ?: 0L
            // 锁死模式（公益广告）不污染全局播放队列，避免影响下次正常播放
            if (!psasLocked) {
                pendingPlayQueue = playQueue.filter(::isPlayableVideo)
            }
            val intent = Intent(context, PlayerActivity::class.java).apply {
                if (context !is Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(EXTRA_AID, resolvedAid)
                putExtra(EXTRA_BVID, resolvedBvid)
                putExtra(EXTRA_CID, resolvedCid)
                putExtra(EXTRA_EP_ID, resolvedEpId)
                putExtra(EXTRA_SEASON_ID, resolvedSeasonId)
                putExtra(EXTRA_SEEK_MS, seekPositionMs.coerceAtLeast(0L))
                putExtra(EXTRA_START_EPISODE, startEpisodeIndex)
                putExtra(EXTRA_STARTUP_TRACE_ID, startupTraceId)
                putExtra(EXTRA_STARTUP_TRACE_START_MS, startupTraceStartElapsedMs)
                if (psasLocked) putExtra(EXTRA_PSAS_LOCKED, true)
                if (desiredQn > 0) putExtra(EXTRA_DESIRED_QN, desiredQn)
                if (fromCast) putExtra(EXTRA_FROM_CAST, true)
            }
            val options = ActivityOptionsCompat.makeCustomAnimation(
                context, R.anim.slide_in_to_right, R.anim.slide_out_to_left
            )
            if (context is Activity) {
                context.startActivity(intent, options.toBundle())
            } else {
                context.startActivity(intent)
            }
        }

        fun start(
            context: Context,
            video: VideoModel,
            seekPositionMs: Long = 0L,
            playQueue: List<VideoModel> = emptyList(),
            startEpisodeIndex: Int = -1,
            startupTraceId: String = PlaybackStartupTrace.NO_TRACE,
            startupTraceStartElapsedMs: Long = 0L
        ) {
            start(
                context = context,
                aid = video.aid,
                bvid = video.bvid,
                cid = video.cid,
                epId = video.playbackEpId,
                seasonId = video.playbackSeasonId,
                seekPositionMs = seekPositionMs,
                initialVideo = video,
                playQueue = playQueue,
                startEpisodeIndex = startEpisodeIndex,
                startupTraceId = startupTraceId,
                startupTraceStartElapsedMs = startupTraceStartElapsedMs
            )
        }

        fun start(
            context: Context,
            bvid: String,
            cid: Long,
            epId: Long = 0L,
            seasonId: Long = 0L,
            seekPositionMs: Long = 0L
        ) {
            start(
                context = context,
                aid = 0L,
                bvid = bvid,
                cid = cid,
                epId = epId,
                seasonId = seasonId,
                seekPositionMs = seekPositionMs
            )
        }

        fun buildPlayQueue(items: List<VideoModel>, current: VideoModel): ArrayList<VideoModel> {
            if (items.isEmpty()) {
                return arrayListOf()
            }
            val currentIndex = items.indexOfFirst { isSameVideo(it, current) }
            val queueSource = when {
                currentIndex >= 0 && currentIndex < items.lastIndex -> items.subList(currentIndex + 1, items.size)
                currentIndex >= 0 -> emptyList()
                else -> items.filterNot { isSameVideo(it, current) }
            }
            return ArrayList(queueSource.filter(::isPlayableVideo))
        }

        private fun isPlayableVideo(video: VideoModel): Boolean {
            return video.hasPlaybackIdentity
        }

        private fun isSameVideo(left: VideoModel, right: VideoModel): Boolean {
            return when {
                left.playbackEpId > 0L && right.playbackEpId > 0L -> left.playbackEpId == right.playbackEpId
                // 多P稿件所有分P共用 bvid，必须用 cid 区分；否则点 P2 会被当成 P1，
                // 播放队列从 P1 之后截断（issue#181 详情页分P入口接回后暴露）
                left.cid > 0L && right.cid > 0L -> left.cid == right.cid
                left.bvid.isNotBlank() && right.bvid.isNotBlank() -> left.bvid == right.bvid
                left.aid > 0L && right.aid > 0L -> left.aid == right.aid
                else -> left.title == right.title && left.coverUrl == right.coverUrl
            }
        }
    }

    private val appEventHub: AppEventHub by inject()
    private val videoRepository: com.mytvb.repository.VideoRepository by inject()
    private val douyinModeManager: DouyinModeManager by inject()
    private val personalFeedPrewarmer: com.mytvb.repository.PersonalFeedPrewarmer by inject()

    override fun getViewBinding(): FragmentVideoPlayerBinding {
        val startMs = SystemClock.elapsedRealtime()
        return FragmentVideoPlayerBinding.inflate(layoutInflater).also {
            AppLog.i(TAG, "PLAYER_STARTUP binding inflate elapsed=${SystemClock.elapsedRealtime() - startMs}ms")
        }
    }

    private val viewModel: VideoPlayerViewModel by viewModel()

    private var player: ExoPlayer? = null

    // CDN 预测性调度（双宿主共用 Host，见 CdnAdaptiveSchedulerHost）
    private var cdnAdaptiveSchedulerHost: CdnAdaptiveSchedulerHost? = null

    private fun startCdnAdaptiveScheduler() {
        cdnAdaptiveSchedulerHost = CdnAdaptiveSchedulerHost(
            lifecycleOwner = this,
            playerProvider = { player },
            viewModelProvider = { viewModel }
        ).also { it.start() }
    }

    private val uiCoordinator = PlaybackUiCoordinator()

    /**
     * 投屏桥接：手机端哔哩必连指令翻译到本地播放链路。
     * [NvaCastController] 全部投递到主线程回调，这里无需加锁；
     * pause/resume 与暂停按钮同款行为（弹幕渲染同步暂停/恢复）。
     */
    private val castBridge = object : NvaPlayerBridge {
        override fun pause() {
            player?.pause()
            if (::playerView.isInitialized) playerView.pauseDanmaku()
        }

        override fun resume() {
            player?.play()
            if (::playerView.isInitialized) playerView.resumeDanmaku()
        }

        override fun stopAndExit() {
            player?.stop()
            finish()
        }

        override fun seekTo(positionMs: Long) {
            player?.seekTo(positionMs.coerceAtLeast(0L))
        }

        override fun setSpeed(speed: Float) {
            if (::playerView.isInitialized) playerView.setPlaySpeed(speed)
        }

        override fun setDanmakuEnabled(enabled: Boolean) {
            if (::playerView.isInitialized) playerView.setDanmakuEnabled(enabled)
        }

        override fun selectQuality(qn: Int) {
            if (qn <= 0) return
            val qualities = viewModel.qualities.value
            // 档位由 playurl 下发：优先精确匹配，其次不高于目标的最高档（手机端请求超权限
            // 档位时收敛到本端可用档），全都不满足则忽略。
            val target = qualities.firstOrNull { it.id == qn }
                ?: qualities.filter { it.id <= qn }.maxByOrNull { it.id }
                ?: return
            val p = player ?: return
            if (::playerView.isInitialized) {
                playerView.showQualitySwitchingHint(target.displayName(this@PlayerActivity))
            }
            viewModel.selectVideoQuality(target, p.currentPosition, p.playWhenReady)
        }

        override fun stateSnapshot(): NvaPlayerSnapshot {
            val p = player ?: return NvaPlayerSnapshot(playState = 7)
            return NvaPlayerSnapshot(
                durationSec = (p.duration / 1000L).coerceAtLeast(0L),
                positionSec = (p.currentPosition / 1000L).coerceAtLeast(0L),
                playState = mapNvaPlayState(p.playbackState, p.isPlaying),
                currentQn = viewModel.selectedQuality.value?.id ?: 0,
                supportQnList = viewModel.qualities.value
                    .sortedByDescending { it.id }
                    .map { q ->
                        NvaQnOption(
                            quality = q.id,
                            displayDesc = q.resolution.ifBlank { q.name },
                            description = q.name,
                            // B 站档位规则：1080P 起需登录，1080P+/4K 等高码率档需大会员
                            needVip = q.id >= 112,
                            needLogin = q.id >= 80,
                        )
                    },
            )
        }
    }

    /** Media3 播放状态 → NVA 约定：3 加载中 / 4 播放中 / 5 暂停 / 6 结束 / 7 停止。 */
    private fun mapNvaPlayState(playbackState: Int, isPlaying: Boolean): Int =
        when (playbackState) {
            Player.STATE_BUFFERING -> 3
            Player.STATE_READY -> if (isPlaying) 4 else 5
            Player.STATE_ENDED -> 6
            else -> 7
        }

    // coordinator 状态（面板开关、chrome 超时等）变化后即时重算字幕让位高度
    private val coordinatorStateListener = object : PlaybackUiCoordinator.OnStateChangedListener {
        override fun onStateChanged(coordinator: PlaybackUiCoordinator) {
            if (::textSubtitle.isInitialized && ::playerSettings.isInitialized) {
                renderControllerChrome()
            }
        }
    }
    private val overlayCoordinator = PlayerOverlayCoordinator()

    private lateinit var playerView: MyPlayerView
    private lateinit var bottomProgressBar: SponsorProgressMarkerView
    private lateinit var chapterSegmentBar: ChapterSegmentBarView
    private lateinit var textSubtitle: TextView
    private lateinit var viewOnlineWatching: View
    private lateinit var textOnlineWatching: TextView
    private var latestOnlineWatchingText: String? = null
    private var lastOnlineWatchingShown: Boolean? = null
    private lateinit var viewNext: View
    private lateinit var viewRelated: View
    private lateinit var recyclerViewRelated: RecyclerView
    private lateinit var textMoreTitle: TextView
    private lateinit var buttonCloseRelated: View
    private lateinit var imageNext: AppCompatImageView
    private lateinit var textNext: TextView
    private lateinit var countdownView: com.mytvb.feature.player.view.CountdownView
    private lateinit var interactionView: InteractionOverlayView

    private lateinit var relatedAdapter: VideoAdapter
    private lateinit var autoPlayController: VideoPlayerAutoPlayController
    private lateinit var playbackEndPanelController: PlaybackEndPanelController
    private lateinit var overlayUiController: VideoPlayerOverlayController
    private lateinit var resumeHintController: VideoPlayerResumeHintController
    private var portraitHalfScreenController: PortraitPlayerHalfScreenController? = null

    override fun recreateOnOrientationChange(): Boolean = false

    override fun applyPortraitCutoutInset(): Boolean = false

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        portraitHalfScreenController?.onConfigurationChanged()
    }

    private var latestVideoInfo: VideoDetailModel? = null
    private lateinit var playerSettings: PlayerSettings
    private var latestControllerVisibility: Int = View.GONE
    private var latestPlaybackPositionMs: Long = 0L
    private var latestPlaybackDurationMs: Long = 0L
    // 空降助手静音片段：记录原音量与恢复点，播放到片段尾（或状态归 Hidden/释放播放器）恢复
    private var sponsorMutedOriginalVolume: Float? = null
    private var sponsorMuteRestoreAtMs: Long? = null

    /** 青少年模式累计观看时长定时器：每 15 秒结算一次，达上限触发休息退出。 */
    private val teenModeHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val teenModeTicker = object : Runnable {
        override fun run() {
            com.mytvb.core.common.content.TeenModeTimer.tick()
            // 公益广告触发：达间隔且广告列表就绪 → 暂停原播放 + 启动锁死播放
            if (com.mytvb.core.common.content.TeenModeTimer.checkAndConsumePsasTrigger()) {
                player?.pause()
                if (com.mytvb.core.common.content.PsasRepository.launchRandomPsas(this@PlayerActivity)) {
                    // 启动成功，本次 tick 结束（onResume 会恢复播放）
                    teenModeHandler.postDelayed(this, 15_000L)
                    return
                }
            }
            teenModeHandler.postDelayed(this, 15_000L)
        }
    }

    private fun startTeenModeTicker() {
        // 公益广告锁死模式：自身不计入观看时长，也不触发休息/公益广告
        if (psasLocked) return
        teenModeHandler.removeCallbacks(teenModeTicker)
        teenModeHandler.postDelayed(teenModeTicker, 15_000L)
    }

    private fun stopTeenModeTicker() {
        teenModeHandler.removeCallbacks(teenModeTicker)
    }
    private lateinit var slimTimelineRenderer: SlimTimelineRenderer
    private val sessionCoordinator = PlayerSessionCoordinator()
    private var resumePlaybackWhenStarted: Boolean = false
    /**
     * 前台恢复（onStart）的起点时间戳，配合首帧渲染统计切后台回来后的黑屏时长。
     * 0 表示当前不在"等待恢复首帧"状态。
     */
    private var surfaceRecoverStartMs: Long = 0L
    /**
     * 标记 onResume 是否紧随 onStart（正常的前台进入/后台返回）。
     * onStart 已做 surface 恢复，紧随的 onResume 应跳过自愈，避免重复 seekTo。
     * 仅在 onPause→onResume（如系统弹窗返回、未走 onStop）的独立 onResume 里触发自愈。
     */
    private var resumedFromStart: Boolean = false
    private var startupTrace: StartupTrace? = null
    private var startupTraceSequence: Int = 0
    private var suppressPlaybackEnvironmentSync: Boolean = false
    private var lastKeepScreenOnState: Boolean? = null
    private var exitTime: Long = 0
    private val exitInterval = 2000L

    /** 青少年模式-公益广告锁死模式：屏蔽所有操作，播完自动退出。仅通过 EXTRA_PSAS_LOCKED 进入。 */
    private var psasLocked: Boolean = false

    /** 本次播放由手机投屏下发：tag 内容过滤对投屏视频不生效（用户手机端主动选择的内容）。 */
    private var castPlayback: Boolean = false

    // 抖音模式（编排逻辑已迁出至 DouyinPlaybackCoordinator）
    private lateinit var douyinCoordinator: DouyinPlaybackCoordinator

    private val gaiaVgateLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val gaiaVtoken = result.data?.getStringExtra(GaiaVgateActivity.EXTRA_GAIA_VTOKEN)
            if (!gaiaVtoken.isNullOrBlank()) {
                viewModel.onGaiaVgateResult(gaiaVtoken)
            }
        }
    }

    private val resumePlaybackRunnable = Runnable {
        resumePlaybackIfNeeded()
    }

    // ===== 片尾提前连播（弹卡时机=剩余时长等于倒计时总长，数完正好衔接切集）=====
    /** 本视频剩余窗口内只尝试构建一次提前连播计划（防 500ms 轮询重复构建/刷日志），出窗重置 */
    private var autoNextPrequeueChecked = false

    /** 用户在片尾提前倒计时中按过 BACK：本视频播完不再自动连播（避免取消后 ENDED 又重新弹卡重数） */
    private var autoNextCancelledByUser = false

    /** 最近排队的连播 kind：连播执行时判断是否消费播放队列队头（仅 PLAY_QUEUE，issue#210） */
    private var lastQueuedAutoNextKind: ContinuationPlaybackIntent.Kind? = null

    private val progressCoordinator = VideoPlayerProgressCoordinator(
        playerProvider = { player },
        // 常驻进度显示（细条或章节分段条）任一可见时才高频发布位置状态（节流）；
        // 章节条接管时细条被抑制，必须把章节条算进来，否则进度推送停摆、条冻结在首帧。
        publishProgressStateProvider = {
            bottomProgressBar.isVisible || (::chapterSegmentBar.isInitialized && chapterSegmentBar.isVisible)
        },
        onProgressPublished = { positionMs, durationMs, publishProgressState ->
            val progressAccepted =
                viewModel.updatePlaybackPosition(positionMs, durationMs, publishProgressState)
            // 空降静音片段到点恢复（独立于 publish 节奏，每轮 500ms 检查）
            val restoreAt = sponsorMuteRestoreAtMs
            if (restoreAt != null && positionMs >= restoreAt) {
                restoreSponsorMuteVolumeIfNeeded()
            }
            // 归属校验不通过（换源完成前 player 仍挂上个视频的源）时不刷新常驻进度条：
            // VM 已丢弃这条进度，UI 必须用同一条判据，否则新视频打开会先画出上个视频的
            // 进度，等新源挂载后才跳正。细条与章节条共用 latest，这里一次收口。
            if (publishProgressState && progressAccepted) {
                latestPlaybackPositionMs = positionMs.coerceAtLeast(0L)
                latestPlaybackDurationMs = durationMs.coerceAtLeast(0L)
                renderBottomProgressBar()
            }
            // 连播判定同源收口：归属校验不通过（换源窗口内 player 仍挂旧源）时，
            // position/duration 属于上个视频，不送进提前连播判定——否则旧源片尾
            // 进度可能在换源窗口内误触弹卡/出窗取消。复用 VM updatePlaybackPosition
            // 的 progressAccepted 判据，与上方进度条门控一致，不在 Activity 重建校验。
            if (progressAccepted) {
                maybePrequeueAutoNext(positionMs, durationMs)
            }
        },
        onPlaybackPositionChanged = { positionMs ->
            playerView.syncDanmakuPosition(positionMs)
            interactionView.onPositionUpdate(positionMs)
        },
        onPlaybackStalled = { positionMs, stalledMs ->
            recoverFromPlaybackStall(positionMs, stalledMs)
        },
        onNetworkStalled = { positionMs, stalledMs ->
            onNetworkStallDetected(positionMs, stalledMs)
        },
        onHeartbeatTick = {
            viewModel.reportPlaybackHeartbeat()
        }
    )

    private fun cancelResume(): Boolean = resumeHintController.cancelResume()

    /** 空降静音片段开始/顺延：首次记录原音量并置 0，之后仅顺延恢复点。 */
    private fun applySponsorMute(segment: com.mytvb.feature.player.sponsor.SponsorSegment) {
        val currentPlayer = player ?: return
        if (sponsorMutedOriginalVolume == null) {
            sponsorMutedOriginalVolume = currentPlayer.volume
            currentPlayer.volume = 0f
            toast(getString(R.string.player_mute_segment_toast_format, segment.categoryName()))
        }
        sponsorMuteRestoreAtMs = segment.endTimeMs
    }

    /** 恢复空降静音的原音量（到点/换视频/手动 seek/释放播放器四路兜底共用）。 */
    private fun restoreSponsorMuteVolumeIfNeeded() {
        val original = sponsorMutedOriginalVolume ?: return
        player?.volume = original
        sponsorMutedOriginalVolume = null
        sponsorMuteRestoreAtMs = null
    }

    private val videoFrameHeartbeat = VideoFrameHeartbeat(
        onFrameStall = ::onVideoFrameStall,
        videoOutputActive = { playerView.isVideoSurfaceDetached.not() }
    )

    private val playerPerfListener = object : AnalyticsListener {
        // 当前视频流规格缓存：掉帧(video_dropped_frames)行尾自动附带，
        // 中途导出的日志无需依赖起播时的 video_format 行也能判断 4K/帧率/编码。
        private var lastVideoFormatDesc: String = "?"

        override fun onLoadStarted(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData
        ) {
            val trace = playerPerfTrace
            if (trace == null || trace.firstLoadStartedMs != 0L) return
            trace.firstLoadStartedMs = System.currentTimeMillis()
            AppLog.i("VideoPlayerViewModel", "PLAYER_PERF [A] load started +${trace.firstLoadStartedMs - trace.prepareMs}ms dataType=${mediaLoadData.dataType}")
        }

        override fun onLoadCompleted(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData
        ) {
            val trace = playerPerfTrace
            if (trace == null || trace.firstLoadCompletedMs != 0L) return
            trace.firstLoadCompletedMs = System.currentTimeMillis()
            AppLog.i("VideoPlayerViewModel", "PLAYER_PERF [B] load completed +${trace.firstLoadCompletedMs - trace.prepareMs}ms bytes=${loadEventInfo.bytesLoaded}")
        }

        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            elapsedInitializationMs: Long
        ) {
            // 仅记录首次初始化时刻用于 render 统计。解码器可能因 reattach/硬解探测被重建,
            // 若每次都覆盖 videoDecoderInitMs 会导致 render = 首帧 - 偏早时刻 = 虚高。
            val trace = playerPerfTrace
            if (trace != null && trace.videoDecoderInitMs == 0L) {
                trace.videoDecoderInitMs = System.currentTimeMillis()
                AppLog.i("VideoPlayerViewModel", "PLAYER_PERF [C] video decoder ($decoderName) hw=${elapsedInitializationMs}ms +${trace.videoDecoderInitMs - trace.prepareMs}ms")
            }
            if (decoderName.isSoftwareVideoDecoderName()) {
                val positionMs = player?.currentPosition ?: eventTime.eventPlaybackPositionMs
                AppLog.w(
                    "PlaybackPerf",
                    "software_decoder decoder=$decoderName pos=${positionMs}ms " +
                        "quality=${viewModel.selectedQuality.value?.id} codec=${viewModel.selectedVideoCodec.value}"
                )
                viewModel.onSoftwareVideoDecoderDetected(
                    decoderName = decoderName,
                    currentPositionMs = positionMs,
                    playWhenReady = player?.playWhenReady ?: true
                )
            }
        }

        override fun onAudioDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            elapsedInitializationMs: Long
        ) {
            val trace = playerPerfTrace ?: return
            trace.audioDecoderInitMs = System.currentTimeMillis()
            AppLog.i("VideoPlayerViewModel", "PLAYER_PERF [C] audio decoder ($decoderName) hw=${elapsedInitializationMs}ms +${trace.audioDecoderInitMs - trace.prepareMs}ms")
        }

        override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) {
            AppLog.i(
                "PlaybackPerf",
                "state=${state.nameOfPlaybackState()} pos=${eventTime.eventPlaybackPositionMs}ms " +
                    "buffered=${player?.bufferedPosition ?: -1L}ms playWhenReady=${player?.playWhenReady}"
            )
        }

        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: androidx.media3.common.Format,
            decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?
        ) {
            // 无缝切档时状态恒为 READY 不触发状态回调，视频格式变化即切换真实生效，
            // 以此作为「画质切换中」提示的撤除信号（起播首次回调时无提示，hide 幂等无害）。
            if (::playerView.isInitialized) playerView.hideQualitySwitchingHint()
            val desc = buildString {
                append("${format.width}x${format.height}")
                append(" fps=${if (format.frameRate > 0f) format.frameRate.toInt() else "?"}")
                append(" codec=${format.sampleMimeType ?: format.codecs ?: "?"}")
                append(" bitrate=${if (format.bitrate > 0) "${format.bitrate / 1000}kbps" else "?"}")
            }
            if (desc != lastVideoFormatDesc) {
                lastVideoFormatDesc = desc
                AppLog.i(
                    "PlaybackPerf",
                    "video_format pos=${eventTime.eventPlaybackPositionMs}ms $desc"
                )
            }
        }

        override fun onDownstreamFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            mediaLoadData: MediaLoadData
        ) {
            // 无缝切档（同 codec 的 DASH representation 切换）不触发 onVideoInputFormatChanged，
            // 这里才是切档真实生效的信号；不更新缓存会让 video_dropped_frames 行尾附带的规格变成陈旧值。
            if (mediaLoadData.trackType != C.TRACK_TYPE_VIDEO) return
            val format = mediaLoadData.trackSelectionData as? androidx.media3.common.Format ?: return
            val desc = buildString {
                append("${format.width}x${format.height}")
                append(" fps=${if (format.frameRate > 0f) format.frameRate.toInt() else "?"}")
                append(" codec=${format.sampleMimeType ?: format.codecs ?: "?"}")
                append(" bitrate=${if (format.bitrate > 0) "${format.bitrate / 1000}kbps" else "?"}")
            }
            if (desc != lastVideoFormatDesc) {
                lastVideoFormatDesc = desc
                AppLog.i(
                    "PlaybackPerf",
                    "video_format(downstream) pos=${eventTime.eventPlaybackPositionMs}ms $desc"
                )
            }
        }

        override fun onAudioUnderrun(
            eventTime: AnalyticsListener.EventTime,
            bufferSize: Int,
            bufferSizeMs: Long,
            elapsedSinceLastFeedMs: Long
        ) {
            AppLog.w(
                "PlaybackPerf",
                "audio_underrun pos=${eventTime.eventPlaybackPositionMs}ms " +
                    "bufferSize=${bufferSize} bufferSizeMs=${bufferSizeMs} " +
                    "elapsedSinceLastFeedMs=${elapsedSinceLastFeedMs} " +
                    "state=${player?.playbackState?.nameOfPlaybackState()} isPlaying=${player?.isPlaying}"
            )
        }

        override fun onAudioSinkError(eventTime: AnalyticsListener.EventTime, audioSinkError: Exception) {
            AppLog.w(
                "PlaybackPerf",
                "audio_sink_error pos=${eventTime.eventPlaybackPositionMs}ms " +
                    "error=${audioSinkError.javaClass.simpleName}:${audioSinkError.message}"
            )
        }

        override fun onDroppedVideoFrames(
            eventTime: AnalyticsListener.EventTime,
            droppedFrames: Int,
            elapsedMs: Long
        ) {
            AppLog.w(
                "PlaybackPerf",
                "video_dropped_frames pos=${eventTime.eventPlaybackPositionMs}ms " +
                    "dropped=${droppedFrames} windowMs=${elapsedMs} video=$lastVideoFormatDesc"
            )
        }

        override fun onVideoFrameProcessingOffset(
            eventTime: AnalyticsListener.EventTime,
            totalProcessingOffsetUs: Long,
            frameCount: Int
        ) {
            if (frameCount <= 0) return
            val avgOffsetMs = totalProcessingOffsetUs / frameCount / 1000L
            // 迟到（负数）同样是关键信号：视频帧 PTS 落后播放时钟时会被判迟到并 skip，
            // 表现为"画面定格、声音正常、位置继续涨"（峰米实测 skipped=46）。
            // 只记负数曾让这类故障在日志里完全隐形，这里两侧都记，2s 节流防刷屏。
            if (avgOffsetMs <= 20L && avgOffsetMs >= -100L) return
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastFrameOffsetLogAtMs < 2_000L) return
            lastFrameOffsetLogAtMs = now
            AppLog.w(
                "PlaybackPerf",
                "video_frame_offset pos=${eventTime.eventPlaybackPositionMs}ms " +
                    "avgOffsetMs=${avgOffsetMs} frames=${frameCount} video=$lastVideoFormatDesc"
            )
        }

        private var lastFrameOffsetLogAtMs: Long = 0L
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    viewModel.setLoading(true)
                    playerView.pauseDanmaku()
                }
                Player.STATE_READY -> {
                    // 非无缝切换重建完成后回到 READY，撤掉「画质切换中」提示
                    if (::playerView.isInitialized) playerView.hideQualitySwitchingHint()
                    // 标题/UP 名此时才齐全，刷新媒体会话信息（幂等）
                    attachPlaybackSession()
                    startupTrace
                        ?.takeIf { !it.readyLogged }
                        ?.also {
                            it.readyLogged = true
                        }
                    viewModel.setLoading(false)
                    if (player?.playWhenReady == true) {
                        playerView.resumeDanmaku()
                    }
                    maybeShowPreviewHint()
                    // 片尾提前弹的连播卡不受 rebuffer 重进 READY 影响（缓冲一下卡就没了）；
                    // 其余场景（切集/重播/取消后）hasPendingAction=false，清卡幂等。
                    if (!autoPlayController.hasPendingAction) hideNextPreview()
                    // 起播零帧救援（issue#196）：READY 时首帧通常尚未渲染，提前把帧心跳跑起来
                    // （幂等，正常路径零扰动）；首帧未出则进入宽限模式——宽限内零帧不计停摆，
                    // 宽限后视频零出帧（音频照常、位置在涨）照常触发解码器重建/换编码救援链。
                    if (::playerView.isInitialized && !viewModel.playbackHasReachedFirstFrame) {
                        AppLog.i(
                            "PlaybackPerf",
                            "zero_frame_watch armed state=READY pos=${player?.currentPosition ?: 0L}ms"
                        )
                        videoFrameHeartbeat.start { player }
                        videoFrameHeartbeat.armStartupZeroFrameGrace()
                    }
                }
                Player.STATE_ENDED -> {
                    viewModel.setLoading(false)
                    playerView.stopDanmaku()
                    // 播完瞬间强制补发收尾心跳+直写历史（对齐 blbl），需覆盖下方提前 return 的路径。
                    progressCoordinator.syncNow()
                    viewModel.reportPlaybackHeartbeat(force = true, videoEnded = true)
                    // 公益广告锁死模式：播完唯一出口，先停播放器再退出，避免被 repeatMode/连播逻辑重新触发
                    if (psasLocked) {
                        player?.repeatMode = Player.REPEAT_MODE_OFF
                        player?.pause()
                        finish()
                        return
                    }
                    // 试看流播完：提示后停在控制器，不自动连播（连播只会得到下一集的又一段试看）
                    if (viewModel.isPreviewPlayback) {
                        AppLog.i(TAG, "preview playback ended, show controller instead of autoplay")
                        AppToast.show(applicationContext,R.string.activity_preview_ended_hint,Toast.LENGTH_LONG)
                        playerView.showController()
                        return
                    }
                    // 充电专属未解锁（issue#152）：playurl 只下发试看片段，完整时长≫试看长度，
                    // 未解锁不可能播完——ENDED 即试看到点，同 PGC 试看停控制器不连播
                    if (viewModel.isChargeExclusiveTrial) {
                        AppLog.i(TAG, "charge exclusive trial ended, show controller instead of autoplay")
                        AppToast.show(applicationContext, R.string.player_charge_ended_hint, Toast.LENGTH_LONG)
                        playerView.showController()
                        return
                    }
                    handlePlaybackEnded()
                }
                Player.STATE_IDLE -> {
                    viewModel.setLoading(false)
                    playerView.pauseDanmaku()
                    // 换源/切集/出错重建（IDLE）：旧目标的连播倒计时一律作废，
                    // 否则片尾提前倒计时的挂起目标会在新视频播完时错误触发。
                    if (autoPlayController.hasPendingAction) {
                        autoPlayController.cancelPendingAction()
                    }
                }
            }
            // CDN 健康分事件回流（READY/BUFFERING），seek 态由宿主判定后传入。
            viewModel.reportCdnPlaybackState(playbackState, playerView.seekSession?.isActive() == true)
            syncPlaybackEnvironment()
        }

        override fun onPlayerError(error: PlaybackException) {
            startupTrace = null
            viewModel.setLoading(false)
            viewModel.handlePlaybackError(error, player?.currentPosition ?: 0L)
            AppLog.e(TAG, "player error: ${error.message} code=${error.errorCode}", error)
            if (::playerView.isInitialized) playerView.cancelQualitySwitchingHint()
            playerView.pauseDanmaku()
            syncPlaybackEnvironment()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) {
                playerView.resumeDanmaku()
                progressCoordinator.restart()
            } else {
                playerView.pauseDanmaku()
                progressCoordinator.stop()
                progressCoordinator.syncNow(publishProgressState = true)
            }
            syncPlaybackEnvironment()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            // 不在此同步 resumePlaybackWhenStarted：该字段语义是"切到后台前的播放意图"，
            // 仅由 onStop 快照写入、onStart 读取恢复。若在此实时覆盖，onStop 里
            // player.playWhenReady=false 会触发本回调把它改成 false，导致回到前台后
            // 弹幕和播放都不恢复（实测切后台回来弹幕消失）。
            syncPlaybackEnvironment()
        }
    }

    private var initialized = false
    private var jankMonitorToken: MainThreadJankMonitor.Token? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 进入播放会话即作废「我的」预取缓存（历史/稍后观看；本次进程内永久失效，prewarm 只跑一次）：
        // 播放会推进服务端历史，启动时预取的旧快照若被消费会把新进度顶回旧的
        personalFeedPrewarmer.invalidatePlaybackSensitiveCache()
        jankMonitorToken = MainThreadJankMonitor.attach("Player", thresholdMs = 10L)
        installFrameStageProbe()
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent) {
        psasLocked = intent.getBooleanExtra(EXTRA_PSAS_LOCKED, false)
        castPlayback = intent.getBooleanExtra(EXTRA_FROM_CAST, false)
        val aid = intent.getLongExtra(EXTRA_AID, 0L)
        val bvid = intent.getStringExtra(EXTRA_BVID).orEmpty()
        val cid = intent.getLongExtra(EXTRA_CID, 0L)
        val epId = intent.getLongExtra(EXTRA_EP_ID, 0L)
        val seasonId = intent.getLongExtra(EXTRA_SEASON_ID, 0L)
        val playQueue = pendingPlayQueue
        pendingPlayQueue = emptyList()
        val startupTraceId = intent.getStringExtra(EXTRA_STARTUP_TRACE_ID).orEmpty()
        val startupTraceStartMs = intent.getLongExtra(EXTRA_STARTUP_TRACE_START_MS, 0L)
        PlaybackStartupTrace.log(
            traceId = startupTraceId,
            startElapsedMs = startupTraceStartMs,
            step = "activity_handle_intent",
            message = "aid=$aid bvid=$bvid cid=$cid epId=$epId seasonId=$seasonId"
        )
        if (aid <= 0L && bvid.isBlank() && epId <= 0L && seasonId <= 0L) {
            finish()
            return
        }

        val seekPositionMs = intent.getLongExtra(EXTRA_SEEK_MS, 0L)
        val startEpisodeIndex = intent.getIntExtra(EXTRA_START_EPISODE, -1)
        val desiredQn = intent.getIntExtra(EXTRA_DESIRED_QN, 0)
        val shouldStartLoadBeforeUiInit = !initialized
        if (shouldStartLoadBeforeUiInit) {
            tagCheckDoneForCurrentVideo = false
            sessionCoordinator.replacePlayQueue(playQueue)
            beginPlaybackLoad(
                aid = aid,
                bvid = bvid,
                cid = cid,
                seasonId = seasonId,
                epId = epId,
                playQueue = playQueue,
                seekPositionMs = seekPositionMs,
                startEpisodeIndex = startEpisodeIndex,
                startupTraceId = startupTraceId,
                startupTraceStartElapsedMs = startupTraceStartMs,
                desiredQn = desiredQn
            )
        }

        if (!initialized) {
            initialized = true
            val initStartMs = SystemClock.elapsedRealtime()
            initViews()
            val settingsStartMs = SystemClock.elapsedRealtime()
            playerSettings = PlayerSettingsStore.load(this)
            uiCoordinator.addListener(coordinatorStateListener)
            AppLog.i(TAG, "PLAYER_STARTUP PlayerSettingsStore.load elapsed=${SystemClock.elapsedRealtime() - settingsStartMs}ms")
            setupAdapters()
            setupOverlayController()
            val setupPlayerStartMs = SystemClock.elapsedRealtime()
            setupPlayer()
            AppLog.i(TAG, "PLAYER_STARTUP setupPlayer elapsed=${SystemClock.elapsedRealtime() - setupPlayerStartMs}ms")
            setupObservers()
            AppLog.i(TAG, "PLAYER_STARTUP first init block elapsed=${SystemClock.elapsedRealtime() - initStartMs}ms")
            binding.root.post {
                setupBackHandler()
            }
            preparePlaybackUiForNewRequest()
        }

        if (!shouldStartLoadBeforeUiInit) {
            startPlayback(
                aid = aid,
                bvid = bvid,
                cid = cid,
                seasonId = seasonId,
                epId = epId,
                playQueue = playQueue,
                seekPositionMs = seekPositionMs,
                startEpisodeIndex = startEpisodeIndex,
                startupTraceId = startupTraceId,
                startupTraceStartElapsedMs = startupTraceStartMs,
                desiredQn = desiredQn
            )
        }
    }

    private fun startPlayback(
        aid: Long,
        bvid: String,
        cid: Long,
        seasonId: Long,
        epId: Long,
        playQueue: List<VideoModel>,
        seekPositionMs: Long,
        startEpisodeIndex: Int,
        startupTraceId: String,
        startupTraceStartElapsedMs: Long,
        desiredQn: Int = 0
    ) {
        preparePlaybackUiForNewRequest()
        sessionCoordinator.replacePlayQueue(playQueue)
        beginPlaybackLoad(
            aid = aid,
            bvid = bvid,
            cid = cid,
            seasonId = seasonId,
            epId = epId,
            playQueue = playQueue,
            seekPositionMs = seekPositionMs,
            startEpisodeIndex = startEpisodeIndex,
            startupTraceId = startupTraceId,
            startupTraceStartElapsedMs = startupTraceStartElapsedMs,
            desiredQn = desiredQn
        )
    }

    private fun preparePlaybackUiForNewRequest() {
        if (::playerView.isInitialized) {
            playerView.hideController()
            playerView.pauseDanmaku()
        }
        tagCheckDoneForCurrentVideo = false
    }

    private fun beginPlaybackLoad(
        aid: Long,
        bvid: String,
        cid: Long,
        seasonId: Long,
        epId: Long,
        playQueue: List<VideoModel>,
        seekPositionMs: Long,
        startEpisodeIndex: Int,
        startupTraceId: String,
        startupTraceStartElapsedMs: Long,
        desiredQn: Int = 0
    ) {
        viewModel.loadVideoInfo(
            aid = aid,
            bvid = bvid,
            cid = cid,
            seasonId = seasonId,
            epId = epId,
            seekPositionMs = seekPositionMs,
            startEpisodeIndex = startEpisodeIndex,
            startupTraceId = startupTraceId,
            startupTraceStartElapsedMs = startupTraceStartElapsedMs,
            isSteinsGate = playQueue.firstOrNull()?.isSteinsGate == true,
            preferredQualityId = desiredQn
        )
    }

    private fun initViews() {
        playerView = binding.playerView
        playerView.setUiCoordinator(uiCoordinator)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            playerView.defaultFocusHighlightEnabled = false
        }
        bottomProgressBar = binding.bottomProgressBar
        slimTimelineRenderer = SlimTimelineRenderer(bottomProgressBar)
        chapterSegmentBar = binding.chapterSegmentBar
        chapterSegmentBar.setOnSegmentClickListener { targetMs ->
            player?.seekTo(targetMs)
            viewModel.sponsorUserSeek(targetMs)
        }
        textSubtitle = binding.textSubtitle
        // 字幕有独立字号设置，不与 UI 文字缩放叠加
        ScaledTextView.exempt(textSubtitle)
        viewOnlineWatching = binding.viewOnlineWatching
        textOnlineWatching = binding.textOnlineWatching
        viewNext = binding.viewNext
        viewRelated = binding.viewRelated
        recyclerViewRelated = binding.recyclerViewRelated
        textMoreTitle = binding.root.findViewById(R.id.title_more)
        buttonCloseRelated = binding.root.findViewById(R.id.button_close_related)
        imageNext = binding.root.findViewById(R.id.imageView_next)
        textNext = binding.root.findViewById(R.id.text_next)
        countdownView = binding.root.findViewById(R.id.countdown_view)
        interactionView = playerView.findViewById(R.id.interaction_view)

        viewRelated.visibility = View.GONE
        viewNext.visibility = View.GONE
        textSubtitle.visibility = View.GONE
        interactionView.visibility = View.GONE
        interactionView.setEngine(viewModel.getInteractionEngine())
        interactionView.setCallback(object : InteractionOverlayView.Callback {
            override fun onPauseVideo() {
                player?.pause()
                playerView.pauseDanmaku()
            }
            override fun onResumeVideo() {
                player?.play()
                playerView.resumeDanmaku()
            }
            override fun onHidePlayerUI() {
                playerView.hideController()
                playerView.removeControllerHideCallbacks()
            }
            override fun onShowPlayerUI() {
                playerView.showController()
                playerView.resumeDanmaku()
            }
            override fun onJumpToChoice(targetEdgeId: Long, targetCid: Long) {
                viewModel.playInteractionChoice(targetCid, targetEdgeId)
            }
            override fun onGoBackToNode(edgeId: Long, cid: Long) {
                viewModel.playInteractionChoice(cid, edgeId)
            }
            override fun onGetVideoSurfaceRect(): android.graphics.Rect? {
                val surface = playerView.getVideoSurfaceView() ?: return null
                val loc = IntArray(2)
                surface.getLocationInWindow(loc)
                return android.graphics.Rect(loc[0], loc[1], loc[0] + surface.width, loc[1] + surface.height)
            }
        })
        buttonCloseRelated.setOnClickListener { hideContentPanel() }
    }

    private fun setupAdapters() {
        sessionCoordinator.setContentGate(
            isVideoAllowed = { video -> !isVideoBlockedByMinorProtection(video) },
            isEpisodeAllowed = { episode -> !isEpisodeBlockedByMinorProtection(episode) }
        )
        relatedAdapter = VideoAdapter(
            itemWidthPx = (resources.displayMetrics.widthPixels / 5).coerceAtLeast(1),
            // 推荐列表叠播放器深底，标题恒浅色（issue#176）
            darkSurface = true
        )
        relatedAdapter.setOnItemClickListener { _, item ->
            if (isVideoBlockedByMinorProtection(item)) {
                toast(getString(R.string.activity_teen_mode_blocked_video))
            } else {
                playerView.hideController()
                hideContentPanel()
                hideNextPreview(VideoPlayerAutoPlayController.CLEAR_REASON_PICK_VIDEO)
                sessionCoordinator.replacePlayQueue(buildPlayQueue(relatedAdapter.getItemsSnapshot(), item))
                sessionCoordinator.updateCurrentVideo(item)
                viewModel.playRelatedVideo(item)
            }
        }
    }

    private fun setupOverlayController() {
        autoPlayController = VideoPlayerAutoPlayController(
            activity = this,
            viewNext = viewNext,
            imageNext = imageNext,
            textNext = textNext,
            countdownView = countdownView,
            canExecutePendingAction = { player?.playbackState == Player.STATE_ENDED },
            onExecutePendingSession = { sessionId ->
                // 公益广告锁死模式：禁止连播下一个，由 STATE_ENDED 直接 finish
                // 连播真正切换时登记 currentVideo（倒计时取消则不登记），
                // 否则 detail 回调以旧视频为 base 合并，评论区仍指向上一个视频
                if (!psasLocked) {
                    val played = viewModel.playContinuation(sessionId)
                    val queuedKind = lastQueuedAutoNextKind
                    lastQueuedAutoNextKind = null
                    if (played != null) {
                        // PLAY_QUEUE 连播真正切换时才消费队头：弹卡/预加载阶段只 peek
                        // 不 poll，BACK 取消/会话被清后播完重建 plan 时队头还在（issue#210）
                        if (queuedKind == ContinuationPlaybackIntent.Kind.PLAY_QUEUE) {
                            sessionCoordinator.consumePlayQueueHead(played)
                        }
                        sessionCoordinator.updateCurrentVideo(played)
                    }
                }
            },
            onPendingActionCleared = { reason ->
                AppLog.i(TAG, "auto_next pending cleared reason=$reason")
                viewModel.clearPendingContinuation()
            }
        )
        playbackEndPanelController = PlaybackEndPanelController(
            activity = this,
            panel = binding.viewPlayEndPanel,
            recyclerView = binding.recyclerViewPlayEnd,
            replayButton = binding.buttonReplay,
            relatedTitle = binding.titlePlayEndRelated,
            relatedProvider = {
                if (::relatedAdapter.isInitialized) relatedAdapter.getItemsSnapshot() else emptyList()
            },
            onReplay = { replayCurrentVideo() },
            onPlayVideo = { video ->
                if (isVideoBlockedByMinorProtection(video)) {
                    toast(getString(R.string.activity_teen_mode_blocked_video))
                } else {
                    playerView.hideController()
                    playbackEndPanelController.hide()
                    hideNextPreview(VideoPlayerAutoPlayController.CLEAR_REASON_PICK_VIDEO)
                    sessionCoordinator.replacePlayQueue(
                        buildPlayQueue(relatedAdapter.getItemsSnapshot(), video)
                    )
                    sessionCoordinator.updateCurrentVideo(video)
                    viewModel.playRelatedVideo(video)
                }
            }
        )
        overlayUiController = VideoPlayerOverlayController(
            activity = this,
            playerView = playerView,
            overlayCoordinator = overlayCoordinator,
            uiCoordinator = uiCoordinator,
            sessionCoordinator = sessionCoordinator,
            latestVideoInfoProvider = { latestVideoInfo },
            relatedAdapter = relatedAdapter,
            viewRelated = viewRelated,
            dimBackground = binding.dimBackground,
            recyclerViewRelated = recyclerViewRelated,
            textMoreTitle = textMoreTitle,
            onPlayEpisode = { index ->
                if (!sessionCoordinator.canPlayEpisode(index)) {
                    toast(getString(R.string.activity_teen_mode_blocked_video))
                } else {
                    playerView.hideController()
                    // 切集后登记当前身份：就地切集（番剧同季/同稿件分P）不重拉 detail，
                    // 不登记评论区等会停留在上一集（issue#137）
                    sessionCoordinator.updateCurrentEpisode(viewModel.playEpisode(index))
                }
            },
            onPlayRelatedVideo = { video, playQueue ->
                if (isVideoBlockedByMinorProtection(video)) {
                    toast(getString(R.string.activity_teen_mode_blocked_video))
                } else {
                    playerView.hideController()
                    sessionCoordinator.replacePlayQueue(playQueue)
                    sessionCoordinator.updateCurrentVideo(video)
                    viewModel.playRelatedVideo(video)
                }
            },
            onOpenFragmentFromHost = { _, _ -> },
            onHideNextPreview = { autoPlayController.hideNextPreview() },
            isViewActive = { true },
            onPanelDismissedFocusIntercept = {
                // 播完推荐页已在面板后面等着（如评论区开着时视频播完）：
                // 关掉面板后焦点交给重播按钮，而不是恢复到面板打开前的控制栏焦点
                if (playbackEndPanelController.isShowing()) {
                    playbackEndPanelController.refocusReplay()
                    true
                } else {
                    false
                }
            },
            onCommentSplitscreenChanged = { active -> applyCommentSplitscreenChrome(active) }
        )
        resumeHintController = VideoPlayerResumeHintController(
            activity = this,
            playerProvider = { player },
            onCancelResume = { viewModel.cancelResumeProgress() },
            onClearResumeHint = { viewModel.clearResumeHint() },
            onShowResumeHint = { text -> playerView.showResumeHint(text) },
            onHideResumeHint = { playerView.hideResumeHint() }
        )
    }

    private fun setupPlayer() {
        douyinCoordinator = DouyinPlaybackCoordinator(
            douyinModeManager = douyinModeManager,
            sessionCoordinator = sessionCoordinator,
            playerView = playerView,
            viewModel = viewModel,
            lifecycleScope = lifecycleScope,
            context = this,
            host = object : DouyinPlaybackCoordinator.Host {
                override fun toast(message: String) = this@PlayerActivity.toast(message)
                override fun isVideoBlockedByMinorProtection(video: VideoModel) =
                    this@PlayerActivity.isVideoBlockedByMinorProtection(video)
            }
        )
        player = PlayerInstancePool.acquire(
            context = this,
            expectBvid = intent.getStringExtra(EXTRA_BVID),
            expectCid = intent.getLongExtra(EXTRA_CID, 0L)
        ).also {
            it.playWhenReady = false
            enableVideoTrack(it)
            if (::playerSettings.isInitialized) {
                it.playbackParameters = PlaybackParameters(playerSettings.defaultPlaybackSpeed)
            }
            it.addListener(playerListener)
            it.addAnalyticsListener(playerPerfListener)
        }
        // 首帧看门狗判因与 rebuffer 诊断读实时播放状态：lambda 每次读当前字段，player 释放后返回 null
        viewModel.livePlaybackDiagProvider = { player?.let(::snapshotPlaybackDiag) }
        playerView.setPlayer(player)
        attachPlaybackSession()
        // CDN 预测性调度：TV 宿主同样接决策器（MuMu/电视端点播走本宿主，
        // 只接 VideoPlayerFragment 会导致决策静默不跑）
        startCdnAdaptiveScheduler()
        // 公益广告锁死模式：关闭控制器（不显示暂停/进度条/设置面板），隐藏各种按钮，强制不循环
        if (psasLocked) {
            playerView.setUseController(false)
            playerView.showSettingButton(false)
            playerView.showHideNextPrevious(false, false)
            playerView.showHideFfRe(false)
            playerView.showHideActionButton(false)
            playerView.showHideEpisodeButton(false)
            playerView.showHideRelatedButton(false)
            playerView.showHideCommentButton(false)
            playerView.showHideDmSwitchButton(false)
            playerView.showHideLiveSettingButton(false)
            playerView.showHideSubtitleButton(false)
            playerView.setRepeatMode(Player.REPEAT_MODE_OFF)
            player?.repeatMode = Player.REPEAT_MODE_OFF
            playerView.hideController()
        }
        playerView.setRenderEventListener(object : MyPlayerView.RenderEventListener {
            override fun onRenderedFirstFrame() {
                videoFrameHeartbeat.start { player }
                // 首帧已渲染：撤起播零帧宽限，停摆检测回到常规口径（issue#196）
                videoFrameHeartbeat.onFirstFrameRendered()
                // 统计切后台回来后的黑屏时长（onStart 到首帧渲染）。
                val recoverStart = surfaceRecoverStartMs
                if (recoverStart > 0L) {
                    surfaceRecoverStartMs = 0L
                    val blackMs = SystemClock.elapsedRealtime() - recoverStart
                    AppLog.i("SurfaceLifecycle", "first_frame_after_resume blackMs=$blackMs")
                }
                val trace = playerPerfTrace
                if (trace != null) {
                    trace.firstFrameMs = System.currentTimeMillis()
                    val total = trace.firstFrameMs - trace.prepareMs
                    val cdn = if (trace.firstLoadStartedMs > 0) trace.firstLoadStartedMs - trace.prepareMs else -1
                    val buffer = if (trace.firstLoadStartedMs > 0 && trace.firstLoadCompletedMs > 0) trace.firstLoadCompletedMs - trace.firstLoadStartedMs else -1
                    val decoder = if (trace.firstLoadCompletedMs > 0 && trace.videoDecoderInitMs > 0) trace.videoDecoderInitMs - trace.firstLoadCompletedMs else -1
                    val render = if (trace.videoDecoderInitMs > 0) trace.firstFrameMs - trace.videoDecoderInitMs else -1
                    // endToEnd = card_click→首帧(基于 elapsedRealtime，与 PLAYBACK_TRACE 同源)。
                    // 它与 total(prepare→首帧) 的差值即为 card_click→prepare 的盲区(playinfo+媒源构建)。
                    val endToEndMs = if (activeStartupTraceStartElapsedMs > 0L) {
                        SystemClock.elapsedRealtime() - activeStartupTraceStartElapsedMs
                    } else -1L
                    AppLog.i("VideoPlayerViewModel", "PLAYER_PERF breakdown: total=${total}ms cdn=${cdn}ms buffer=${buffer}ms decoder=${decoder}ms render=${render}ms endToEnd=${endToEndMs}ms blindSpot=${endToEndMs - total}ms")
                    playerPerfTrace = null
                }
                if (!activeStartupFirstFrameLogged) {
                    activeStartupFirstFrameLogged = true
                    PlaybackStartupTrace.log(
                        traceId = activeStartupTraceId,
                        startElapsedMs = activeStartupTraceStartElapsedMs,
                        step = "first_frame"
                    )
                }
                viewModel.onPlaybackFirstFrame()
                startupTrace
                    ?.takeIf { !it.firstFrameLogged }
                    ?.also {
                        it.firstFrameLogged = true
                    }
            }
        })
        playerView.setControllerVisibilityListener(object : MyPlayerView.ControllerVisibilityListener {
            override fun onVisibilityChanged(visibility: Int) {
                renderControllerChrome(visibility)
                portraitHalfScreenController?.onControllerVisibilityChanged(visibility)
                if (visibility != View.VISIBLE) {
                    progressCoordinator.syncNow(publishProgressState = true)
                }
            }
        })
        playerView.setControllerAutoShow(false)
        playerView.hideController()
        playerView.douyinModeKeyListener = object : DouyinModeKeyListener {
            override fun isDouyinModeActive(): Boolean = douyinCoordinator.isModeActive()
            override fun onDouyinNavigateNext(): Boolean = douyinCoordinator.handleNext()
            override fun onDouyinNavigatePrevious(): Boolean = douyinCoordinator.handlePrevious()
            override fun peekDouyinNext(): DouyinModePreview? = douyinCoordinator.peekNextPreview()
            override fun peekDouyinPrevious(): DouyinModePreview? = douyinCoordinator.peekPreviousPreview()
        }
        playerView.onResumeProgressCancelled = { cancelResume() }
        playerView.seekPreviewUpdateListener = object : MyPlayerView.SeekPreviewUpdateListener {
            override fun onSeekPreviewUpdated() {
                renderBottomProgressBar()
            }
        }
        playerView.seekSession = SeekSession(
            coordinator = uiCoordinator,
            playerProvider = { player },
            seekPreviewRenderer = { targetMs, durationMs ->
                val controllerHandling = playerView.getController()?.isVisible() == true
                if (controllerHandling) {
                    playerView.getController()?.beginSeekPreview(targetMs)
                }
                // 控制器进度条已处理 preview 时，不更新细进度条，避免 hide/show 互相打架
                if (!controllerHandling && ::slimTimelineRenderer.isInitialized) {
                    if (::chapterSegmentBar.isInitialized && chapterSegmentBar.isVisible) {
                        // 章节分段条接管常驻条：盲操 seek 预览位置画在分段条上
                        chapterSegmentBar.setProgress(targetMs, durationMs)
                    } else {
                        slimTimelineRenderer.showPreview(targetMs, durationMs)
                    }
                }
            },
            danmakuSync = { positionMs -> playerView.syncDanmakuPosition(positionMs, forceSeek = true) },
            holdSeekOverlayRenderer = { targetMs, durationMs, deltaMs ->
                playerView.showHoldSeekOverlay(targetMs, durationMs, deltaMs)
            }
        )
        playerView.showSettingButton(false)
        playerView.showHideNextPrevious(false, false)
        playerView.showHideFfRe(playerSettings.showRewindFastForward)
        playerView.showHideActionButton(false)
        playerView.showHideEpisodeButton(false)
        playerView.showHideRelatedButton(false)
        playerView.showHideCommentButton(false)
        playerView.showHideDmSwitchButton(false)
        playerView.showHideLiveSettingButton(false)
        playerView.showHideSubtitleButton(false)
        playerView.setShowHideOwnerInfo(false)
        playerView.setRepeatMode(Player.REPEAT_MODE_OFF)
        applyPlayerSettings(playerSettings)
        // 公益广告锁死模式：applyPlayerSettings 之后再次强制不循环（用户可能保存了单集循环设置）
        if (psasLocked) {
            playerView.setRepeatMode(Player.REPEAT_MODE_OFF)
            player?.repeatMode = Player.REPEAT_MODE_OFF
        }
        syncPlaybackEnvironment()
        playerView.setOnPlayerSettingChange(object : OnPlayerSettingChange {
            override fun onVideoQualityChange(quality: VideoQuality) {
                playerView.showQualitySwitchingHint(quality.displayName(this@PlayerActivity))
                val snapshot = capturePlaybackSnapshot()
                viewModel.selectVideoQuality(quality = quality, currentPositionMs = snapshot.first, playWhenReady = snapshot.second)
                playerView.showHideSettingView(false)
            }
            override fun onAudioQualityChange(quality: AudioQuality) {
                val snapshot = capturePlaybackSnapshot()
                viewModel.selectAudioQuality(quality = quality, currentPositionMs = snapshot.first, playWhenReady = snapshot.second)
                playerView.showHideSettingView(false)
            }
            override fun onPlaybackSpeedChange(speed: Float) { playerView.setPlaySpeed(speed) }
            override fun onSubtitleChange(position: Int) {
                viewModel.selectSubtitle(position)
                playerView.showHideSettingView(false)
            }
            override fun onVideoCodecChange(codec: VideoCodecEnum) {
                val snapshot = capturePlaybackSnapshot()
                viewModel.selectVideoCodec(codec = codec, currentPositionMs = snapshot.first, playWhenReady = snapshot.second)
                playerView.showHideSettingView(false)
            }
            override fun onSoftwareDecoderChange(enabled: Boolean) {
                val snapshot = capturePlaybackSnapshot()
                viewModel.setSoftwareDecoderEnabled(enabled = enabled, currentPositionMs = snapshot.first, playWhenReady = snapshot.second)
                playerView.showHideSettingView(false)
            }
            override fun onAspectRatioChange(ratio: Int) {}
            override fun onScreenMirrorChange(enabled: Boolean) {
                playerView.setMirrorEnabled(enabled)
            }
            override fun onAfterPlayModeChange(mode: AfterPlayMode) {
                playerSettings = playerSettings.copy(afterPlayMode = mode)
                playerView.setAfterPlayMode(mode)
                PlayerSettingsStore.saveAfterPlayMode(mode)
            }
        })
        playerView.setOnVideoSettingChangeListener(object : OnVideoSettingChangeListener {
            override fun onPrevious() {
                sessionCoordinator.updateCurrentEpisode(viewModel.playPrevious())
            }
            override fun onNext() {
                sessionCoordinator.updateCurrentEpisode(viewModel.playNext())
            }
            override fun onClose() { finish() }
            override fun onChooseEpisode() { showChooseEpisodeDialog() }
            override fun onChapterClick() { showChapterDialog() }
            override fun onRelated() { showRelatedPanel() }
            override fun onUpInfo() { showOwnerDetailDialog() }
            override fun onMore() { showPlayerActionDialog() }
            override fun onComments() { showCommentPanel() }
            override fun onVideoInfo() { showVideoInfoDialog() }
            override fun onSubtitle() {
                if (viewModel.subtitles.value.isNotEmpty()) {
                    playerView.showSubtitleSettingView()
                }
            }
            override fun onRepeat() {
                val currentPlayer = player ?: return
                currentPlayer.repeatMode = if (currentPlayer.repeatMode == Player.REPEAT_MODE_ONE) {
                    Player.REPEAT_MODE_OFF
                } else {
                    Player.REPEAT_MODE_ONE
                }
                playerView.setRepeatMode(currentPlayer.repeatMode)
                AppToast.show(applicationContext, if (currentPlayer.repeatMode == Player.REPEAT_MODE_ONE) R.string.activity_repeat_one else R.string.activity_repeat_all)
            }
            override fun onDmEnableChange(enabled: Boolean) { playerView.setDanmakuEnabled(enabled) }
            override fun onPlaybackSpeedClick() { playerView.showPlaybackSpeedSettingView() }
        })
        playerView.onUserSeekListener = { positionMs ->
            // 起播期用户 seek 顺延首帧看门狗计时，避免 seek 后瞬间开火换线作废刚提交的进度
            viewModel.extendFirstFrameWatchdogForUserSeek()
            viewModel.sponsorUserSeek(positionMs)
        }
        playerView.onChapterPanelRequestListener = { showChapterDialog() }
        // UP 直达选集/合集面板来自控制栏隐藏态：不弹控制栏，面板关闭后保持隐藏
        playerView.onEpisodePanelRequestListener = { showChooseEpisodeDialog(fromHiddenDpad = true) }
        renderControllerChrome(View.GONE)

        portraitHalfScreenController = PortraitPlayerHalfScreenController(
            activity = this,
            onOpenUploader = { showOwnerDetailDialog() },
            onOpenActions = { showPlayerActionDialog() },
            onOpenEpisodes = { showChooseEpisodeDialog() },
            onOpenSettings = { playerView.showHideSettingView(true) },
            onPlayRelatedVideo = { item ->
                if (isVideoBlockedByMinorProtection(item)) {
                    toast(getString(R.string.activity_teen_mode_blocked_video))
                } else {
                    playerView.hideController()
                    hideContentPanel()
                    hideNextPreview(VideoPlayerAutoPlayController.CLEAR_REASON_PICK_VIDEO)
                    sessionCoordinator.replacePlayQueue(buildPlayQueue(relatedAdapter.getItemsSnapshot(), item))
                    sessionCoordinator.updateCurrentVideo(item)
                    viewModel.playRelatedVideo(item)
                }
            }
        ).also { it.attach(binding.root) }
    }

    private fun enableVideoTrack(targetPlayer: ExoPlayer) {
        targetPlayer.trackSelectionParameters = targetPlayer.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false)
            .build()
    }

    private fun setupBackHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // 公益广告锁死模式：吞掉返回键，不允许退出（dispatchKeyEvent 已拦截，这里是双重保险）
                if (psasLocked) return
                // 竖屏模式临时切横屏全屏时，返回键优先退回竖屏半屏态
                if (portraitHalfScreenController?.handleBackFromFullscreen() == true) {
                    return
                }
                if (cancelResume()) {
                    AppLog.i(TAG, "BACK consumed by cancelResume")
                    return
                }
                AppLog.i(
                    TAG,
                    "BACK state: pending=${autoPlayController.hasPendingAction} " +
                        "endPanel=${playbackEndPanelController.isShowing()} " +
                        "setting=${playerView.isSettingViewShowing()} " +
                        "panel=${uiCoordinator.hasVisiblePanel()} " +
                        "controller=${playerView.isControllerFullyVisible()} " +
                        "controllerPartial=${playerView.isControllerPartiallyVisible()} " +
                        "ended=${player?.playbackState == Player.STATE_ENDED}"
                )
                uiCoordinator.handleBackPress(
                    isSettingShowing = playerView.isSettingViewShowing(),
                    hideSetting = { playerView.showHideSettingView(false) },
                    isEndPanelShowing = playbackEndPanelController.isShowing(),
                    // 播完推荐页按返回=收页回控制栏（issue#168）：ENDED 态常驻显示控制栏，
                    // 焦点落播放/暂停键，可继续操作（如 UP 头像进主页）；宿主关掉了
                    // controllerAutoShow，普通 showController 会超时自动收起，故用常驻版
                    dismissEndPanel = {
                        playbackEndPanelController.hide()
                        playerView.showControllerIndefinitely()
                    },
                    isAutoPlayPending = autoPlayController.hasPendingAction,
                    // issue#210：播放器是否已 ENDED 决定连播 pending 硬/软优先
                    // （ENDED=播完倒计时仍先取消；未 ENDED=片尾预览先关面板/收控制栏）
                    isPlayerEnded = player?.playbackState == Player.STATE_ENDED,
                    cancelAutoPlayAndShowEndPanel = {
                        val playerEnded = player?.playbackState == Player.STATE_ENDED
                        AppLog.i(
                            TAG,
                            "auto_next cancelled by BACK playerEnded=$playerEnded " +
                                "panelVisible=${uiCoordinator.hasVisiblePanel()} " +
                                "controllerVisible=${playerView.isControllerFullyVisible() || playerView.isControllerPartiallyVisible()}"
                        )
                        if (playerEnded) {
                            // 播完倒计时中取消：视频已停在结束画面，展示推荐页（原行为）
                            hideNextPreview(VideoPlayerAutoPlayController.CLEAR_REASON_BACK)
                            playbackEndPanelController.show()
                        } else {
                            // 片尾提前倒计时中取消：视频还在播，只取消连播不弹面板；
                            // 播完经 handlePlaybackEnded 落到结束面板，不再弹卡重数
                            autoNextCancelledByUser = true
                            hideNextPreview(VideoPlayerAutoPlayController.CLEAR_REASON_BACK)
                        }
                    },
                    // 部分可见（仅进度条/淡出动画中）时 BACK 也要先收控制层：
                    // 否则一旦进度条卡在部分可见态，BACK 会穿透成退出播放器
                    isControllerFullyVisible = playerView.isControllerFullyVisible() ||
                        playerView.isControllerPartiallyVisible(),
                    hideController = { playerView.hideController() },
                    hidePanel = { hideContentPanel() },
                    exitPlayer = {
                        // 退出二次确认（设置默认开）：关闭后单次 BACK 直接退出
                        if (!ExitDoubleConfirm.enabled(appSettings) ||
                            System.currentTimeMillis() - exitTime <= exitInterval
                        ) {
                            finish()
                        } else {
                            exitTime = System.currentTimeMillis()
                            AppToast.show(applicationContext, R.string.activity_exit_player_hint)
                        }
                    },
                )
            }
        })
    }

    /**
     * 公益广告锁死模式：在 Activity 层吞掉所有按键事件，只放行音量/系统键。
     * 返回键在这里也被吞掉（不放行到 onBackPressedDispatcher）。
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (psasLocked) {
            // 只放行音量键，让用户能调音量；其余全部吞掉
            if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
                event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ||
                event.keyCode == KeyEvent.KEYCODE_VOLUME_MUTE
            ) {
                return super.dispatchKeyEvent(event)
            }
            return true
        }
        // 自定义快捷键（issue#116）：绑定键在 Activity 层最先消费（DOWN/UP 判定短按/长按槽位）。
        // 数字键等绑定候选键对本播放器本无用途，且设置面板/seek 会话内数字键亦无功能，前置消费无副作用。
        if (shortcutKeyDispatcher.dispatch(event)) return true
        return super.dispatchKeyEvent(event)
    }

    private val shortcutKeyDispatcher = PlayerShortcutKeyDispatcher(
        isTextInputActive = { hasTextInputFocus() },
    ) { performShortcutAction(it) }

    // ================= 自定义快捷键（issue#116）：动作执行 =================

    private fun performShortcutAction(action: PlayerShortcutAction) {
        when (action) {
            PlayerShortcutAction.LIKE -> shortcutLikeToggle()
            PlayerShortcutAction.COIN -> shortcutGiveCoin()
            PlayerShortcutAction.TRIPLE -> shortcutTriple()
            PlayerShortcutAction.DEFAULT_SPEED -> showShortcutSpeedDialog()
            PlayerShortcutAction.SUBTITLE_MODE -> showShortcutSubtitleModeDialog()
            PlayerShortcutAction.SPONSOR_TOGGLE -> toggleShortcutSwitch(
                ShortcutSettingKeys.SPONSOR_BLOCK_ENABLED,
                getString(R.string.sponsor_block),
                current = playerSettings.sponsorBlockEnabled,
            ) { enabled ->
                viewModel.updateSponsorBlockEnabled(enabled)
            }
            PlayerShortcutAction.BOTTOM_PROGRESS -> toggleShortcutSwitch(
                ShortcutSettingKeys.SHOW_BOTTOM_PROGRESS_BAR,
                getString(R.string.show_bottom_progress_bar),
                current = playerSettings.showBottomProgressBar,
            ) { enabled ->
                playerSettings = playerSettings.copy(showBottomProgressBar = enabled)
                playerView.setPersistentBottomProgressEnabled(enabled)
                renderBottomProgressBar()
            }
            PlayerShortcutAction.CHAPTER_BAR -> toggleShortcutSwitch(
                ShortcutSettingKeys.SHOW_CHAPTER_BAR,
                getString(R.string.show_chapter_bar),
                current = playerSettings.showChapterBar,
            ) { enabled ->
                playerSettings = playerSettings.copy(showChapterBar = enabled)
                // applyViewPoints 内部实时读落盘值重算段落并联动常驻条互斥
                applyViewPoints(viewModel.viewPoints.value)
            }
            PlayerShortcutAction.ONLINE_WATCHING -> toggleShortcutSwitch(
                ShortcutSettingKeys.SHOW_ONLINE_WATCHING,
                getString(R.string.show_online_watching),
                current = playerSettings.showOnlineWatching,
            ) { enabled ->
                playerSettings = playerSettings.copy(showOnlineWatching = enabled)
                renderOnlineWatching()
            }
            PlayerShortcutAction.SUPER_CHAT -> {
                // SC 醒目留言是直播页能力，点播宿主给出指引
                AppToast.show(this, R.string.shortcut_super_chat_live_only)
            }
            PlayerShortcutAction.ALWAYS_CLOCK -> toggleShortcutSwitch(
                ShortcutSettingKeys.SHOW_ALWAYS_ON_CLOCK,
                getString(R.string.show_always_on_clock),
                current = playerSettings.showAlwaysOnClock,
            ) { enabled ->
                playerSettings = playerSettings.copy(showAlwaysOnClock = enabled)
                playerView.showAlwaysOnClock(enabled)
            }
            PlayerShortcutAction.DANMAKU -> {
                val enabled = !playerView.isDanmakuEnabled()
                playerView.setDanmakuEnabled(enabled)
                AppToast.show(this, "${getString(R.string.dm_switch)}：${getString(if (enabled) R.string.on else R.string.off)}")
            }
            PlayerShortcutAction.COMMENT_PANEL -> showCommentPanel()
            PlayerShortcutAction.SMART_SHIELD -> playerView.toggleDmSmartShield()
            PlayerShortcutAction.MERGE_DUPLICATE -> playerView.toggleDmMergeDuplicate()
            PlayerShortcutAction.DOUBLE_BACK_EXIT -> toggleShortcutSwitch(
                ExitDoubleConfirm.KEY,
                getString(R.string.exit_double_confirm),
                current = ExitDoubleConfirm.enabled(appSettings),
            ) { }
        }
    }

    /** 开关型动作通用：落盘（中文"开/关"口径）+ 即时生效回调 + Toast 反馈。 */
    private fun toggleShortcutSwitch(key: String, title: String, current: Boolean, apply: (Boolean) -> Unit) {
        val newValue = !current
        appSettings.putStringBlocking(key, if (newValue) "开" else "关")
        apply(newValue)
        AppToast.show(this, "$title：${getString(if (newValue) R.string.on else R.string.off)}")
    }

    /** 当前视频的 aid/bvid；视频信息未就绪时 Toast 提示并返回 null。 */
    private fun shortcutVideoIds(): Pair<Long, String>? {
        val view = latestVideoInfo?.view
        val aid = view?.aid ?: 0L
        val bvid = view?.bvid.orEmpty()
        if (aid <= 0L && bvid.isBlank()) {
            AppToast.show(this, R.string.player_video_info_not_loaded)
            return null
        }
        return aid to bvid
    }

    private fun shortcutLikeToggle() {
        val (aid, bvid) = shortcutVideoIds() ?: return
        val safeBvid = bvid.takeIf { it.isNotBlank() }
        lifecycleScope.launch {
            runCatching { videoRepository.getArchiveRelation(aid, safeBvid) }
                .onFailure {
                    AppToast.show(this@PlayerActivity, it.message ?: getString(R.string.dialog_action_failed))
                }
                .onSuccess { relation ->
                    val liked = relation.data?.like == true
                    runCatching { videoRepository.like(aid, safeBvid, if (liked) 2 else 1) }
                        .onSuccess {
                            AppToast.show(
                                this@PlayerActivity,
                                getString(if (liked) R.string.like else R.string.liked_),
                            )
                        }
                        .onFailure {
                            AppToast.show(this@PlayerActivity, it.message ?: getString(R.string.dialog_action_failed))
                        }
                }
        }
    }

    private fun shortcutGiveCoin() {
        val (aid, bvid) = shortcutVideoIds() ?: return
        val safeBvid = bvid.takeIf { it.isNotBlank() }
        val multiply = appSettings.getCachedString("give_coin_number")?.toIntOrNull()?.coerceIn(1, 2) ?: 2
        // 投币同时点赞（issue#140）：与详情页同款开关，走接口原生 select_like
        val alsoLike = appSettings.getCachedString("coin_also_like") != "关"
        lifecycleScope.launch {
            runCatching { videoRepository.giveCoin(aid, safeBvid, multiply = multiply, selectLike = if (alsoLike) 1 else 0) }
                .onSuccess { AppToast.show(this@PlayerActivity, R.string.give_coin_) }
                .onFailure { AppToast.show(this@PlayerActivity, it.message ?: getString(R.string.dialog_action_failed)) }
        }
    }

    private fun shortcutTriple() {
        val (aid, bvid) = shortcutVideoIds() ?: return
        val safeBvid = bvid.takeIf { it.isNotBlank() } ?: bvid
        lifecycleScope.launch {
            runCatching { videoRepository.tripleAction(aid, safeBvid) }
                .onSuccess { AppToast.show(this@PlayerActivity, R.string.triple_action_success) }
                .onFailure { AppToast.show(this@PlayerActivity, it.message ?: getString(R.string.dialog_action_failed)) }
        }
    }

    /** 默认播放倍速：设置页同款档位弹窗，选中后写全局设置并即时作用于当前播放（红果起播也读同一全局键）。 */
    private fun showShortcutSpeedDialog() {
        val options = PlaybackSpeedPolicy.storedSpeedOptions()
        val currentIndex = options.indexOf(playerSettings.defaultPlaybackSpeed.toString()).coerceAtLeast(0)
        showShortcutChoiceDialog(this, getString(R.string.default_play_speed), options, currentIndex) { index ->
            val speed = options.getOrNull(index)?.toFloatOrNull() ?: return@showShortcutChoiceDialog
            appSettings.putStringBlocking(ShortcutSettingKeys.DEFAULT_PLAY_SPEED, speed.toString())
            playerSettings = playerSettings.copy(defaultPlaybackSpeed = speed)
            // 音乐区 1 倍速开关不拦快捷键即时应用：用户显式调整优先
            playerView.setPlaySpeed(speed)
            AppToast.show(this, "${getString(R.string.default_play_speed)}：${speed}x")
        }
    }

    /** 字幕三态：设置页同款弹窗（关闭/开启/自动），选中后写全局设置并即时作用于当前视频。 */
    private fun showShortcutSubtitleModeDialog() {
        val storedOptions = arrayOf("关闭字幕", "开启字幕", "自动字幕")
        val currentStored = when (playerSettings.subtitleDefaultMode) {
            SubtitleDefaultMode.OFF -> storedOptions[0]
            SubtitleDefaultMode.ON -> storedOptions[1]
            SubtitleDefaultMode.AUTO -> storedOptions[2]
        }
        val displayOptions = storedOptions.map { localizedSettingLabel(it) }.toTypedArray()
        showShortcutChoiceDialog(this, getString(R.string.show_subtitle_default), displayOptions, storedOptions.indexOf(currentStored)) { index ->
            val stored = storedOptions.getOrElse(index) { storedOptions[2] }
            appSettings.putStringBlocking(ShortcutSettingKeys.SUBTITLE_DEFAULT_MODE, stored)
            val mode = when (stored) {
                storedOptions[0] -> SubtitleDefaultMode.OFF
                storedOptions[1] -> SubtitleDefaultMode.ON
                else -> SubtitleDefaultMode.AUTO
            }
            viewModel.applySubtitleModeNow(mode)
            AppToast.show(this, "${getString(R.string.show_subtitle_default)}：${localizedSettingLabel(stored)}")
        }
    }

    private var preloadHeaderRefreshPosted = false

    private fun resolvePlaybackStartSeekPosition(
        playbackRequest: VideoPlayerViewModel.PlaybackRequest,
        currentPlayer: Player
    ): Long {
        return PlayerScreenLogic.resolvePlaybackStartSeekPosition(playbackRequest, currentPlayer, TAG)
    }

    private fun setupObservers() {
        startTeenModeTicker()
        lifecycleScope.launch {
            viewModel.playbackRequest.collect { request ->
                val currentPlayer = player ?: return@collect
                val playbackRequest = request ?: return@collect
                viewModel.setErrorMessage(null)
                resumePlaybackWhenStarted = playbackRequest.playWhenReady
                if (playbackRequest.replaceInPlace) {
                    if (playerView.isControllerFullyVisible()) {
                        playerView.resetControllerHideCallbacks()
                    } else {
                        playerView.hideController()
                    }
                }
                progressCoordinator.reset()
                val startSeekPositionMs = resolvePlaybackStartSeekPosition(playbackRequest, currentPlayer)
                if (!playbackRequest.replaceInPlace) {
                    playerView.getController()?.hideImmediately()
                    playerView.prepareForPlaybackTransition(startSeekPositionMs)
                    viewModel.resetPlaybackProgress()
                    latestPlaybackPositionMs = 0L
                    latestPlaybackDurationMs = playbackRequest.durationMs.coerceAtLeast(0L)
                    renderBottomProgressBar()
                } else if (playbackRequest.durationMs > 0L) {
                    latestPlaybackDurationMs = playbackRequest.durationMs
                    renderBottomProgressBar()
                }
                startupTrace = StartupTrace(
                    sequence = ++startupTraceSequence,
                    startedAtMs = SystemClock.elapsedRealtime()
                )
                activeStartupTraceId = playbackRequest.startupTraceId
                activeStartupTraceStartElapsedMs = playbackRequest.startupTraceStartElapsedMs
                activeStartupFirstFrameLogged = false
                playerPerfTrace = PlayerPerfTrace(prepareMs = System.currentTimeMillis())
                // 锚定 breakdown 起点(prepare)相对 card_click 的偏移，暴露 card_click→prepare 的盲区。
                // 该区间含 playinfo 网络请求 + DASH 解析 + 媒源构建，是 breakdown total 未覆盖的部分。
                PlaybackStartupTrace.log(
                    traceId = activeStartupTraceId,
                    startElapsedMs = activeStartupTraceStartElapsedMs,
                    step = "prepare_cold_start"
                )
                suppressPlaybackEnvironmentSync = true
                try {
                    currentPlayer.playWhenReady = false
                    if (playbackRequest.reuseSameSource) {
                        // 暖路径：MediaSource 仍挂载在 player 上，跳过 setMediaSource()
                        // player 被 stop() 过（STATE_IDLE），需 prepare() 重新起播
                        // 诊断：记录 player 实例当前实际挂载的 MediaItem uri，
                        // 对照请求 bvid/cid 与 VM 缓存命中 uri，定位是否串台。
                        val playerUri = runCatching {
                            currentPlayer.currentMediaItem
                                ?.localConfiguration?.uri?.toString()
                        }.getOrNull()
                        AppLog.w(
                            TAG,
                            "warm_reuse_player_state reqBvid=${playbackRequest.bvid} reqCid=${playbackRequest.cid} " +
                                "playerUri=${playerUri?.substringAfterLast('/')} " +
                                "playerMediaCount=${currentPlayer.mediaItemCount}"
                        )
                        PlaybackStartupTrace.log(
                            traceId = activeStartupTraceId,
                            startElapsedMs = activeStartupTraceStartElapsedMs,
                            step = "warm_reuse_prepare",
                            message = "seek=$startSeekPositionMs reqBvid=${playbackRequest.bvid} " +
                                "reqCid=${playbackRequest.cid} playerUri=${playerUri?.substringAfterLast('/')} " +
                                "playerMediaCount=${currentPlayer.mediaItemCount}"
                        )
                        currentPlayer.prepare()
                        currentPlayer.seekTo(startSeekPositionMs)
                        currentPlayer.playWhenReady = playbackRequest.playWhenReady
                    } else {
                        // 冷路径：不同视频，完整重建管线
                        currentPlayer.stop()
                        currentPlayer.setMediaSource(playbackRequest.mediaSource, startSeekPositionMs)
                        // 记录 player 实际挂载的源，供后续 zero_overhead_reuse 查询，
                        // 避免"VM 缓存命中但 player 挂的是别的视频"导致串台。
                        PlayerInstancePool.rememberAttachedSource(playbackRequest.bvid, playbackRequest.cid)
                        // 诊断对照基准：冷路径实际 set 的 uri，与暖路径 playerUri 对照
                        val coldSetUri = runCatching {
                            playbackRequest.mediaSource.mediaItem.localConfiguration?.uri?.toString()
                        }.getOrNull()
                        AppLog.w(
                            TAG,
                            "cold_media_source_set reqBvid=${playbackRequest.bvid} reqCid=${playbackRequest.cid} " +
                                "setUri=${coldSetUri?.substringAfterLast('/')}"
                        )
                        PlaybackStartupTrace.log(
                            traceId = activeStartupTraceId,
                            startElapsedMs = activeStartupTraceStartElapsedMs,
                            step = "media_source_set",
                            message = "intentId=${playbackRequest.playbackIntentId} seek=$startSeekPositionMs " +
                                "reqBvid=${playbackRequest.bvid} reqCid=${playbackRequest.cid} " +
                                "setUri=${coldSetUri?.substringAfterLast('/')}"
                        )
                        currentPlayer.prepare()
                        PlaybackStartupTrace.log(
                            traceId = activeStartupTraceId,
                            startElapsedMs = activeStartupTraceStartElapsedMs,
                            step = "player_prepare_called",
                            message = "playWhenReady=${playbackRequest.playWhenReady}"
                        )
                        currentPlayer.playWhenReady = playbackRequest.playWhenReady
                    }
                } finally {
                    suppressPlaybackEnvironmentSync = false
                }
                playerView.awaitDouyinPageTransitionFirstFrame()
                playerView.syncDanmakuPosition(startSeekPositionMs, forceSeek = true)
                syncPlaybackEnvironment()
                douyinCoordinator.schedulePreloadAfterPlaybackRequest(playbackRequest)
            }
        }

        lifecycleScope.launch {
            viewModel.onlineWatching.collect { text ->
                latestOnlineWatchingText = text
                renderOnlineWatching()
            }
        }

        lifecycleScope.launch {
            viewModel.riskControlVVoucher.collect { vVoucher ->
                if (vVoucher.isNullOrBlank()) return@collect
                viewModel.consumeRiskControlVVoucher() ?: return@collect
                AppLog.w(TAG, "risk-control v_voucher received, launching GaiaVgateActivity")
                val intent = Intent(this@PlayerActivity, GaiaVgateActivity::class.java).apply {
                    putExtra(GaiaVgateActivity.EXTRA_V_VOUCHER, vVoucher)
                }
                gaiaVgateLauncher.launch(intent)
            }
        }

        lifecycleScope.launch {
            viewModel.riskControlTryLookBypass.collect { bypassed ->
                if (!bypassed) return@collect
                if (riskControlUserHintShown.compareAndSet(false, true)) {
                    AppToast.show(applicationContext, R.string.activity_risk_control_settings_hint, Toast.LENGTH_LONG)
                }
            }
        }

        lifecycleScope.launch {
            viewModel.videoInfo.collect { info ->
                latestVideoInfo = info
                portraitHalfScreenController?.onVideoInfoUpdated(info)
                maybeShowChargeExclusiveHint(info)
                sessionCoordinator.updateVideoInfo(info)
                douyinCoordinator.resetIfNeeded()
                douyinCoordinator.ensureQueueStarted()
                schedulePreloadAndHeaderRefresh()
                updatePrimaryActionVisibility()
                applyMusicZoneDefaultSpeedIfNeeded(info)
                checkTagsAndExitIfNeeded(info)
            }
        }

        lifecycleScope.launch {
            viewModel.error.collect { error ->
                if (!error.isNullOrBlank()) {
                    AppLog.e(TAG, "viewModel error: $error")
                }
                playerView.setCustomErrorMessage(error)
            }
        }

        lifecycleScope.launch { viewModel.currentPosition.collect { positionMs ->
            latestPlaybackPositionMs = positionMs.coerceAtLeast(0L)
            renderBottomProgressBar()
        } }
        lifecycleScope.launch { viewModel.duration.collect { durationMs -> latestPlaybackDurationMs = durationMs.coerceAtLeast(0L); renderBottomProgressBar() } }

        // 青少年模式：观看时长达上限进入休息时，立即退出播放器并提示还需休息多久
        lifecycleScope.launch {
            com.mytvb.core.common.content.TeenModeTimer.restingFlow.collect { resting ->
                if (resting) {
                    val restMin = com.mytvb.core.common.content.TeenModeTimer.getRestLimitMin()
                        .coerceAtLeast(1)
                    toast(getString(R.string.activity_teen_rest_needed_format, restMin))
                    finish()
                }
            }
        }

        lifecycleScope.launch {
            viewModel.currentSubtitleText.collect { subtitle ->
                val visible = !subtitle.isNullOrBlank()
                textSubtitle.isVisible = visible
                textSubtitle.text = subtitle.orEmpty()
                if (::playerSettings.isInitialized) {
                    textSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_PX, playerSettings.subtitleTextSizePx.toFloat())
                }
            }
        }

        lifecycleScope.launch {
            viewModel.qualities.collect { qualities -> playerView.setQualities(qualities) }
        }
        lifecycleScope.launch {
            viewModel.selectedQuality.collect { quality -> quality?.let(playerView::selectQuality) }
        }
        lifecycleScope.launch {
            viewModel.audioQualities.collect { qualities -> playerView.setAudiosSelect(qualities) }
        }
        lifecycleScope.launch {
            viewModel.selectedAudioQuality.collect { quality -> quality?.let(playerView::selectAudio) }
        }
        lifecycleScope.launch {
            viewModel.videoCodecs.collect { codecs -> playerView.setVideoCodec(codecs) }
        }
        lifecycleScope.launch {
            viewModel.selectedVideoCodec.collect { codec -> codec?.let(playerView::selectVideoCodec) }
        }

        lifecycleScope.launch {
            viewModel.subtitles.collect { subtitles ->
                playerView.setSubtitles(subtitles)
                playerView.showHideSubtitleButton(subtitles.isNotEmpty())
            }
        }
        lifecycleScope.launch {
            viewModel.selectedSubtitleIndex.collect { index ->
                playerView.selectSubtitle(index)
            }
        }

        lifecycleScope.launch {
            viewModel.danmakuUpdates.collect { update ->
                if (update.replace) {
                    PlaybackStartupTrace.log(
                        traceId = activeStartupTraceId,
                        startElapsedMs = activeStartupTraceStartElapsedMs,
                        step = "danmaku_ui_submitted",
                        message = "replace=true count=${update.items.size}"
                    )
                    playerView.setDanmakuData(
                        data = update.items,
                        filterContext = update.filterContext,
                        startupTraceId = activeStartupTraceId,
                        startupTraceStartElapsedMs = activeStartupTraceStartElapsedMs
                    )
                } else {
                    PlaybackStartupTrace.log(
                        traceId = activeStartupTraceId,
                        startElapsedMs = activeStartupTraceStartElapsedMs,
                        step = "danmaku_ui_submitted",
                        message = "replace=false count=${update.items.size}"
                    )
                    playerView.appendDanmakuData(update.items, update.filterContext)
                }
            }
        }

        lifecycleScope.launch {
            viewModel.danmaku.collect {
                updateDanmakuSwitchVisibility()
            }
        }

        viewModel.onDmMaskReady = { maskUrl, cid, fps ->
            playerView.setDmMaskRepository(viewModel.dmMaskRepository)
            lifecycleScope.launch {
                playerView.loadDmMask(maskUrl, cid, fps)
            }
        }
        viewModel.onDmMaskReset = {
            playerView.releaseDmMask()
        }

        lifecycleScope.launch {
            viewModel.episodes.collect { episodes ->
                sessionCoordinator.updateEpisodes(episodes)
                portraitHalfScreenController?.onEpisodesCountUpdated(episodes.size)
                schedulePreloadAndHeaderRefresh()
                playerView.showHideEpisodeButton(episodes.isNotEmpty())
                updateEpisodeNavigationVisibility()
            }
        }
        lifecycleScope.launch {
            viewModel.selectedEpisodeIndex.collect { index ->
                sessionCoordinator.updateSelectedEpisodeIndex(index)
                schedulePreloadAndHeaderRefresh()
                updateEpisodeNavigationVisibility()
            }
        }

        lifecycleScope.launch {
            // related 直接应用，不做「defer 到首帧」：defer 版本依赖首帧回调消费，
            // 但同一起播内 playbackRequest 二次发射会清 pending、复用 player 实例时
            // 首帧回调也可能不触发，两路都会把 related 数据弄丢（连播池空=播完直接退出）。
            // related 列表未打开时 RecyclerView 处于 GONE，首帧前 setData 开销可忽略。
            viewModel.relatedVideos.collect { rawRelated ->
                applyRelatedVideos(rawRelated)
            }
        }

        lifecycleScope.launch {
            viewModel.resumeHint.collect { hint ->
                resumeHintController.onHintChanged(hint)
            }
        }

        lifecycleScope.launch {
            viewModel.interactionModel.collect { model ->
                if (model == null) {
                    interactionView.hideAll()
                } else {
                    interactionView.visibility = View.VISIBLE
                    interactionView.onNodeLoaded(model)
                }
            }
        }

        lifecycleScope.launch {
            viewModel.interactionHiddenVars.collect { hiddenVars ->
                interactionView.updateVariablesDisplay(hiddenVars)
            }
        }

        lifecycleScope.launch {
            viewModel.videoSnapshot.collect { snapshot ->
                // null 也要透传：切视频时 ViewModel 先清空快照，跳过会让缩略图浮窗
                // 残留上一个视频的雪碧图数据，首次快进秒出旧画面（新快照要等首帧后
                // 2.5s 延迟+网络才就位）。与 VideoPlayerFragment 的收集保持一致。
                playerView.setSeekPreviewSnapshot(snapshot)
            }
        }

        lifecycleScope.launch {
            viewModel.sponsorSkipState.collect { state ->
                when (state) {
                    is VideoPlayerViewModel.SponsorSkipUiState.Hidden -> {
                        // 换视频/用户手动 seek 归位时兜底恢复音量
                        restoreSponsorMuteVolumeIfNeeded()
                    }
                    is VideoPlayerViewModel.SponsorSkipUiState.ShowButton -> {}
                    is VideoPlayerViewModel.SponsorSkipUiState.AutoSkipped -> {
                        toast(getString(R.string.activity_sponsor_skipped_format, state.segment.categoryName()))
                        player?.seekTo(state.targetPositionMs)
                    }
                    is VideoPlayerViewModel.SponsorSkipUiState.Muted -> {
                        applySponsorMute(state.segment)
                    }
                }
            }
        }

        lifecycleScope.launch {
            viewModel.sponsorSegments.collect { segments ->
                playerView.setSponsorSegments(segments)
                playerView.setSponsorDuration(viewModel.duration.value)
                if (::slimTimelineRenderer.isInitialized) {
                    slimTimelineRenderer.setSegments(segments)
                    slimTimelineRenderer.setSponsorDuration(viewModel.duration.value)
                }
            }
        }
        lifecycleScope.launch {
            viewModel.viewPoints.collect { points ->
                applyViewPoints(points)
            }
        }
        lifecycleScope.launch {
            viewModel.duration.collect { _ ->
                applyViewPoints(viewModel.viewPoints.value)
            }
        }
        lifecycleScope.launch {
            viewModel.duration.collect { durationMs ->
                playerView.setSponsorDuration(durationMs)
                if (::slimTimelineRenderer.isInitialized) {
                    slimTimelineRenderer.setSponsorDuration(durationMs)
                }
            }
        }
    }

    // --- Lifecycle ---

    override fun onStart() {
        super.onStart()
        // 回到前台：撤掉后台播放前台服务，避免通知常驻（MediaSession 仍由协调器持有）
        PlaybackService.stop(this)
        val t0 = SystemClock.elapsedRealtime()
        val stateBefore = player?.playbackState
        // 重新绑定 video surface：setVideoSurfaceView 会让 video renderer 在下次 doSomeWork
        // 重建解码器并 attach（仅一次）。不再单独 enableVideoTrack + seekTo：那会触发解码器
        // 被重建两次（实测恢复黑屏多 ~270ms）。onStop 已不再 disable video track。
        playerView.reattachVideoSurface()
        // seekTo 当前位置作为兜底：某些设备上 surface 变更后解码器虽重建但不出新帧，
        // seek 一次逼它重出（此处 renderer 未被 reset，不会二次重建解码器）。
        player?.let { p ->
            if (p.playbackState == Player.STATE_READY || p.playbackState == Player.STATE_BUFFERING) {
                p.seekTo(p.currentPosition)
            }
        }
        // 记录前台恢复起点，配合 onRenderedFirstFrame 统计黑屏时长。
        surfaceRecoverStartMs = t0
        AppLog.i("SurfaceLifecycle", "onStart resumeIntent=$resumePlaybackWhenStarted stateBefore=$stateBefore elapsed=${SystemClock.elapsedRealtime() - t0}ms")
        resumedFromStart = true
        resumePlaybackIfNeeded()
        if (resumePlaybackWhenStarted) {
            playerView.resumeDanmaku()
        } else {
            playerView.pauseDanmaku()
        }
        syncPlaybackEnvironment()
        if (player != null) {
            restartProgressUpdates()
        }
        playerView.removeCallbacks(resumePlaybackRunnable)
        playerView.postDelayed(resumePlaybackRunnable, 250L)
        // 投屏桥接在播放页可见时注册，手机端由此恢复控制条状态
        NvaCastController.get()?.attachBridge(castBridge)
    }

    override fun onResume() {
        super.onResume()
        // 系统设置（字幕大小/底部进度条等）可能在播放器后台期间被修改，
        // 任何 onResume 都先重载并应用，再走原有的 surface 自愈逻辑。
        playerSettings = PlayerSettingsStore.load(this)
        if (::textSubtitle.isInitialized) {
            textSubtitle.setTextSize(
                TypedValue.COMPLEX_UNIT_PX,
                playerSettings.subtitleTextSizePx.toFloat()
            )
            renderControllerChrome()
        }
        // onStart 一定会先于 onResume 执行，且 onStart 里已做 surface 恢复，
        // 这里跳过紧随 onStart 的那次 onResume，避免重复 seekTo。
        if (resumedFromStart) {
            resumedFromStart = false
            return
        }
        // 仅 onPause→onResume（如系统弹窗返回）而未走 onStop→onStart 的场景：
        // Surface 可能被系统静默销毁重建，解码器输出悬空导致画面冻结/黑屏。
        // 重新绑定 Surface + seekTo 当前位置逼解码器重出新帧。
        playerView.recoverVideoRenderIfNeeded(reason = "on_resume_after_pause")
    }

    override fun onStop() {
        super.onStop()
        playerView.removeCallbacks(resumePlaybackRunnable)
        progressCoordinator.syncNow()
        val (snapshotPositionMs, snapshotPlayWhenReady) = capturePlaybackSnapshot()
        postPlaybackProgressEvent(snapshotPositionMs)
        viewModel.reportPlaybackHeartbeat(force = true)
        viewModel.savePlayerSnapshot()
        resumePlaybackWhenStarted = snapshotPlayWhenReady
        if (snapshotPlayWhenReady &&
            PlaybackSessionCoordinator.startBackgroundIfAttached(this, player)
        ) {
            // 后台播放：保持 playWhenReady 与音频输出，只释放视频 surface/弹幕；
            // 起前台服务防止进程在后台被回收。回前台时 onStart 的 resume 逻辑不应再 seek。
            resumePlaybackWhenStarted = false
        } else {
            player?.pause()
            player?.playWhenReady = false
        }
        playerView.stopDanmaku()
        stopProgressUpdates()
        // 提前释放视频解码器，避免后台持有硬件解码器资源。
        // detachVideoSurface (clearVideoSurfaceView) 本身就会释放 video decoder，
        // 无需再 disable video track：disable 后恢复时 enableVideoTrack + seekTo
        // 会触发解码器被重建两次（实测多花 ~270ms），恢复黑屏更久。
        playerView.detachVideoSurface()
        syncPlaybackEnvironment()
    }

    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(R.anim.slide_in_to_left, R.anim.slide_out_to_right)
    }

    override fun onDestroy() {
        // 起播零帧模拟桩兜底清理：退出播放页防污染后续会话（仅 debug 生效，幂等）
        com.mytvb.feature.player.ZeroFrameSimStub.clear("player_page_exit")
        NvaCastController.get()?.detachBridge(castBridge)
        MainThreadJankMonitor.detach(jankMonitorToken)
        jankMonitorToken = null
        uninstallFrameStageProbe()
        uiCoordinator.removeListener(coordinatorStateListener)
        playerView.removeCallbacks(resumePlaybackRunnable)
        stopProgressUpdates()
        stopTeenModeTicker()
        portraitHalfScreenController?.release()
        portraitHalfScreenController = null
        resumeHintController.release()
        player?.removeListener(playerListener)
        // 播放器是跨会话复用的池化实例：不移除的话，本 Activity 的监听器会一直挂在上面，
        // 既让每个事件重复回调 N 次，也让已销毁的 Activity 被播放器持有而无法回收
        //（峰米日志实锤：第 5 次进播放页时每条 PlaybackPerf 打 5 遍、其中 4 遍来自已销毁的旧实例）。
        player?.removeAnalyticsListener(playerPerfListener)
        videoFrameHeartbeat.stop()
        cdnAdaptiveSchedulerHost?.stop()
        cdnAdaptiveSchedulerHost = null
        // 归还池前先让 playerView 与播放器脱钩：destroy() 只摘 playerView 自己的
        // componentListener，控制栏经 setPlayer 挂上的 componentListener 仍在——池化
        // player 存活期间（45s 后才 release）会经 listeners → controlView.mContext
        // 钉住已销毁的 Activity（真机 heap dump 实证）。setPlayer(null) 只移除
        // listener、解绑 surface 并刷新空态 UI，不 release 池化实例，不影响复用。
        playerView.setPlayer(null)
        playerView.destroy()
        playerView.stopDanmaku()
        // player 归还共享池前恢复空降静音的原音量，避免静音态串到下一个会话
        restoreSponsorMuteVolumeIfNeeded()
        // 先解绑媒体会话再归还池化 player，避免 session 攥住已 stop/复用的实例
        PlaybackService.stop(this)
        PlaybackSessionCoordinator.detach(player)
        PlayerInstancePool.softDetach(player)
        lastKeepScreenOnState = false
        ViewUtils.keepScreenOn(this, false)
        viewRelated.clearAnimation()
        player = null
        progressCoordinator.reset()
        super.onDestroy()
    }

    // --- Helper methods (delegated from Fragment logic) ---

    // ==================== 帧分段探针 ====================
    // 已知病症：doFrame 常态 10~40ms 但弹幕 onDraw 仅 0.2ms，慢帧的工作量在现有
    // 日志里不可见。本探针把每帧拆成两段：
    //   preDraw 段 = doFrame 回调(anim 阶段) → onPreDraw：animation 回调 + measure + layout（纯工作量）
    //   其余 = onPreDraw → 下一帧 doFrame：display list 记录 + vsync 等待（含空闲，参考值）
    // preDraw 段大 → 布局/动画风暴；其余段大且 preDraw 小 → draw 记录或帧提交阻塞。
    // 开弹幕时弹幕 view 每帧 invalidate，每帧必有 traversal，onPreDraw 必触发，统计连续。
    private var frameStageCb: Choreographer.FrameCallback? = null
    private var frameStagePreDrawInstalled = false
    private var fsLastStartNs = 0L
    private var fsLastPreDrawNs = 0L
    private var fsFrames = 0
    private var fsSlow = 0
    private var fsPreDrawTotalUs = 0L
    private var fsMaxPreDrawUs = 0L
    private var fsMaxTotalUs = 0L
    private var fsWindowStartMs = 0L
    // frame_stage_slow 明细节流：S65 级设备弹幕场景普遍每帧 22ms+，逐帧打日志
    // 每秒 7 条把 2000 条日志缓冲 3 分钟刷满，真正的播放事件（BUFFERING/fallback）
    // 全被冲掉。慢帧计数仍进 3s 窗口的 frame_stage 汇总，明细最多 2s 一条。
    private var fsLastSlowLogMs = 0L

    private val frameStagePreDrawListener = ViewTreeObserver.OnPreDrawListener {
        fsLastPreDrawNs = System.nanoTime()
        true
    }

    // 慢帧溯源：递归给 view 树挂 layout 监听，慢帧打印时列出该帧内被布局过的 view，
    // 直接指认谁在制造布局风暴（invalidate 不触发 layout，只有 requestLayout/尺寸变化才会）。
    private val fsLayoutHits = ArrayList<String>()

    private fun viewLabel(v: View, depth: Int): String {
        val id = try {
            if (v.id != View.NO_ID) "${v.resources.getResourceEntryName(v.id)}@" else ""
        } catch (_: Exception) {
            ""
        }
        return "${" ".repeat(depth * 2)}${v.javaClass.simpleName}$id"
    }

    private fun installLayoutTracer(view: View, depth: Int) {
        view.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            fsLayoutHits.add(viewLabel(v, depth))
        }
        if (depth < 15 && view is ViewGroup) {
            for (i in 0 until view.childCount) installLayoutTracer(view.getChildAt(i), depth + 1)
        }
    }

    private fun installFrameStageProbe() {
        if (!AppLog.isEnabled) return
        if (frameStageCb != null) return
        val cb = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                val start = fsLastStartNs
                val preDraw = fsLastPreDrawNs
                if (start != 0L && preDraw > start) {
                    val nowNs = System.nanoTime()
                    val preDrawUs = (preDraw - start) / 1000
                    val totalUs = (nowNs - start) / 1000
                    fsFrames++
                    fsPreDrawTotalUs += preDrawUs
                    if (preDrawUs > fsMaxPreDrawUs) fsMaxPreDrawUs = preDrawUs
                    if (totalUs > fsMaxTotalUs) fsMaxTotalUs = totalUs
                    if (totalUs > 22_000) {
                        fsSlow++
                        val nowMs = SystemClock.uptimeMillis()
                        if (nowMs - fsLastSlowLogMs >= 2_000) {
                            fsLastSlowLogMs = nowMs
                            val hits = if (fsLayoutHits.isEmpty()) "" else {
                                " layouts=" + fsLayoutHits.distinct().take(12).joinToString("|")
                            }
                            AppLog.w(
                                "PlaybackPerf",
                                "frame_stage_slow preDraw=${preDrawUs / 1000}ms total=${totalUs / 1000}ms$hits"
                            )
                        }
                    }
                    fsLayoutHits.clear()
                }
                fsLastStartNs = System.nanoTime()
                if (fsWindowStartMs == 0L) fsWindowStartMs = SystemClock.uptimeMillis()
                if (SystemClock.uptimeMillis() - fsWindowStartMs >= 3000 && fsFrames > 0) {
                    AppLog.i(
                        "PlaybackPerf",
                        "frame_stage frames=$fsFrames slow=$fsSlow " +
                            "avgPreDraw=${fsPreDrawTotalUs / fsFrames / 1000}ms " +
                            "maxPreDraw=${fsMaxPreDrawUs / 1000}ms maxFrame=${fsMaxTotalUs / 1000}ms"
                    )
                    fsFrames = 0
                    fsSlow = 0
                    fsPreDrawTotalUs = 0
                    fsMaxPreDrawUs = 0
                    fsMaxTotalUs = 0
                    fsWindowStartMs = 0
                }
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
        frameStageCb = cb
        Choreographer.getInstance().postFrameCallback(cb)
        window?.decorView?.viewTreeObserver?.addOnPreDrawListener(frameStagePreDrawListener)
        frameStagePreDrawInstalled = true
        window?.decorView?.let { installLayoutTracer(it, 0) }
    }

    private fun uninstallFrameStageProbe() {
        frameStageCb?.let { Choreographer.getInstance().removeFrameCallback(it) }
        frameStageCb = null
        if (frameStagePreDrawInstalled) {
            window?.decorView?.viewTreeObserver?.removeOnPreDrawListener(frameStagePreDrawListener)
            frameStagePreDrawInstalled = false
        }
        // layout tracer 不单独卸载：listener 挂在 view 上，随 decorView 整树回收
    }

    private data class StartupTrace(
        val sequence: Int,
        val startedAtMs: Long,
        var firstFrameLogged: Boolean = false,
        var readyLogged: Boolean = false
    )

    private var playerPerfTrace: PlayerPerfTrace? = null
    private var activeStartupTraceId: String = PlaybackStartupTrace.NO_TRACE
    private var activeStartupTraceStartElapsedMs: Long = 0L
    private var activeStartupFirstFrameLogged: Boolean = false

    private data class PlayerPerfTrace(
        val prepareMs: Long,
        var firstLoadStartedMs: Long = 0L,
        var firstLoadCompletedMs: Long = 0L,
        var videoDecoderInitMs: Long = 0L,
        var audioDecoderInitMs: Long = 0L,
        var firstFrameMs: Long = 0L
    )

    private fun schedulePreloadAndHeaderRefresh() {
        if (preloadHeaderRefreshPosted) return
        preloadHeaderRefreshPosted = true
        binding.root.post {
            preloadHeaderRefreshPosted = false
            renderPlayerHeader()
        }
    }

    private var tagCheckDoneForCurrentVideo = false

    private fun applyRelatedVideos(rawRelated: List<VideoModel>) {
        val related = ContentFilter.filterVideos(this@PlayerActivity, rawRelated)
        AppLog.i(TAG, "applyRelatedVideos raw=${rawRelated.size} filtered=${related.size}")
        sessionCoordinator.updateRelatedVideos(related)
        schedulePreloadAndHeaderRefresh()
        relatedAdapter.setData(related)
        portraitHalfScreenController?.onRelatedVideosUpdated(related)
        playerView.showHideRelatedButton(related.isNotEmpty())
    }

    private fun isVideoBlockedByMinorProtection(video: VideoModel): Boolean {
        // 投屏会话不做青少年保护拦截（含 tag 分支与综合判定分支）：内容是用户手机端
        // 主动选的；开关开着时投来命中词表的视频会被"拉黑+点踩+退出播放页"。
        if (castPlayback) return false
        return PlayerContentGuards.isVideoBlocked(this, video)
    }

    private fun isEpisodeBlockedByMinorProtection(episode: VideoPlayerViewModel.PlayableEpisode): Boolean {
        if (castPlayback) return false
        return PlayerContentGuards.isEpisodeBlocked(this, episode)
    }

    private fun checkTagsAndExitIfNeeded(info: VideoDetailModel?) {
        if (info == null || tagCheckDoneForCurrentVideo) return
        val view = info.view ?: return
        if (view.aid <= 0L && view.bvid.isBlank()) return
        tagCheckDoneForCurrentVideo = true

        // 投屏来源跳过：tag 过滤用于净化本地推荐/搜索流，投屏是用户手机端主动选的视频，
        // 拦截会造成"点击投屏直接退出播放页"（还会顺带触发拉黑+点踩的副作用请求）。
        if (castPlayback) return
        if (!ContentFilter.isBlockedByTags(this, info.tags)) return

        AppLog.i(TAG, "Video blocked by tags: aid=${view.aid}, bvid=${view.bvid}, tags=${info.tags?.map { it.tagName }}")
        ContentFilter.addBlockedVideo(
            this,
            aid = view.aid,
            bvid = view.bvid,
            title = view.title,
            coverUrl = view.pic
        )
        appEventHub.dispatch(AppEventHub.Event.VideoBlockedByMinorProtection(
            aid = view.aid,
            bvid = view.bvid
        ))
        lifecycleScope.launch {
            runCatching {
                val video = VideoModel(aid = view.aid, bvid = view.bvid, title = view.title, pic = view.pic)
                videoRepository.dislikeFeed(video, 1)
            }
            finish()
        }
    }

    private fun updatePrimaryActionVisibility() {
        val (hasOwner, hasVideoIdentity) = PlayerScreenLogic.primaryActionFlags(latestVideoInfo?.view)
        playerView.setShowHideOwnerInfo(hasOwner)
        playerView.showHideCommentButton(hasVideoIdentity)
        playerView.showHideActionButton(hasVideoIdentity)
        playerView.showSettingButton(hasVideoIdentity)
    }

    private fun updateDanmakuSwitchVisibility() {
        val hasDanmaku = viewModel.danmaku.value.isNotEmpty()
        playerView.showHideDmSwitchButton(playerSettings.showDanmakuSwitch && hasDanmaku)
    }

    /** 播放速度按键：设置开关打开即常驻显示在控制栏。 */
    private fun updatePlaySpeedButtonVisibility() {
        playerView.showHidePlaySpeedButton(playerSettings.showPlaySpeedButton)
    }

    private var lastVideoKeyForMusicSpeed: String? = null

    /** 音乐区视频起播默认 1 倍速：开关打开且视频属音乐区时生效，每个视频只应用一次。 */
    private fun applyMusicZoneDefaultSpeedIfNeeded(info: VideoDetailModel?) {
        val view = info?.view ?: return
        val key = "${view.bvid}:${view.cid}"
        if (key == lastVideoKeyForMusicSpeed) return
        lastVideoKeyForMusicSpeed = key
        if (!::playerSettings.isInitialized || !playerSettings.musicZoneNormalSpeed) return
        AppLog.d(TAG, "MusicZoneSpeed tid=${view.tid} isMusic=${PlayerScreenLogic.isMusicZone(view)}")
        if (!PlayerScreenLogic.isMusicZone(view)) return
        playerView.setPlaySpeed(1f)
    }

    private fun updateEpisodeNavigationVisibility() {
        val episodes = sessionCoordinator.getEpisodes()
        val showNavigation = playerSettings.showNextPrevious && episodes.size > 1
        // 显隐拆开：已是第一集/最后一集时对应按钮直接隐藏，不灰置占位（issue#128 第4条）
        val hasPrevious = showNavigation && viewModel.hasPreviousEpisode()
        val hasNext = showNavigation && viewModel.hasNextEpisode()
        playerView.showHideNextPrevious(hasPrevious, hasNext)
        playerView.setEpisodeNavigationEnabled(hasPrevious, hasNext)
    }

    private fun renderPlayerHeader() {
        val video = latestVideoInfo?.view ?: return
        val selectedEpisode = sessionCoordinator.getSelectedEpisode()
        playerView.setTitle(PlayerScreenLogic.buildHeaderTitle(video.title, selectedEpisode))
        playerView.setSubTitle(PlayerScreenLogic.buildHeaderMetaParts(this, video).joinToString(" · "))
    }


    private fun syncPlaybackEnvironment() {
        if (suppressPlaybackEnvironmentSync) {
            return
        }
        val currentPlayer = player
        val keepScreenOn = currentPlayer != null &&
            currentPlayer.playWhenReady &&
            currentPlayer.playbackState != Player.STATE_IDLE &&
            currentPlayer.playbackState != Player.STATE_ENDED
        if (lastKeepScreenOnState == keepScreenOn) {
            return
        }
        lastKeepScreenOnState = keepScreenOn
        ViewUtils.keepScreenOn(this, keepScreenOn)
    }

    private fun renderControllerChrome(visibility: Int = latestControllerVisibility) {
        latestControllerVisibility = visibility
        syncChromeStateToCoordinator(visibility)
        // 字幕让位高度以实际可见的 UI 为准，不依赖 coordinator 的名义占用：
        // 面板关闭后名义状态可能仍是 FullChrome（如 ProgressOnly 分支），而控制栏早已收起，
        // 旧逻辑会让字幕一直停在高位（px300）。
        val subtitleBottomMarginRes = when {
            uiCoordinator.bottomOccupant == PlaybackUiCoordinator.BottomOccupant.BottomPanel ||
                visibility == View.VISIBLE -> R.dimen.px300

            playerSettings.showBottomProgressBar -> R.dimen.px80
            else -> R.dimen.px60
        }
        (textSubtitle.layoutParams as? FrameLayout.LayoutParams)?.let { params ->
            // 评论面板分屏（issue#150）时叠加视频小窗下方黑区高度，字幕贴小窗底
            val targetMargin = resources.getDimensionPixelSize(subtitleBottomMarginRes) +
                commentSplitscreenBottomInset
            if (params.bottomMargin != targetMargin) {
                params.bottomMargin = targetMargin
                textSubtitle.layoutParams = params
            }
        }
        renderBottomProgressBar()
        renderOnlineWatching()
    }

    /** 评论面板分屏时视频小窗下方的黑区高度，叠加在字幕让位高度上（0=未分屏）。 */
    private var commentSplitscreenBottomInset = 0

    /** 字幕进分屏前的原布局值备忘（width, layoutGravity, textGravity），退出还原；null=未进分屏。 */
    private var subtitleSplitscreenSaved: Triple<Int, Int, Int>? = null

    /** 字幕进分屏前的原字号（px），退出还原。 */
    private var subtitleSavedTextSizePx: Float = 0f

    /**
     * 评论面板分屏（issue#150）开启时，把 Activity 根层不随播放器缩小的兄弟浮层
     * 钳到视频小窗或还原（幂等，可重复调用）：
     * - 字幕：限宽到小窗（超长字幕在小窗内换行，不再横贯屏幕）、文本水平居中、
     *   整体按小窗/全屏比例 view 缩放（锚点=中心/底，字号视觉随画面等比）；
     *   纵向让位由 [renderControllerChrome] 统一叠加 [commentSplitscreenBottomInset]
     *   贴小窗底（控制栏状态变化重渲时不丢增量）。
     * - 空降细进度条/章节分段条：钳宽到小窗（保留功能，只是变短），退出恢复全宽。
     * 「N人正在看」显示时机=控制栏完全收起，面板期间控制栏常显本就不可见；下一集
     * 卡片被评论面板（独立窗口）覆盖，均无需处理。
     */
    private fun applyCommentSplitscreenChrome(active: Boolean) {
        if (active) {
            val fullW = binding.root.width
            val fullH = binding.root.height
            val frame = Rect()
            if (fullW <= 0 || fullH <= 0 || !playerView.commentSplitscreenVideoFrame(frame)) return
            commentSplitscreenBottomInset = fullH - frame.bottom
            applySubtitleSplitscreenTransform(frame, fullW)
            clampBarsToSplitscreen(frame.width())
        } else {
            // 退出还原不能读 frame：dismiss 链里 exitCommentSplitscreen 已先把 active
            // 置回 false、布局恢复全屏，此时 commentSplitscreenVideoFrame 恒为 false
            commentSplitscreenBottomInset = 0
            applySubtitleSplitscreenTransform(null, 0)
            clampBarsToSplitscreen(0)
        }
        renderControllerChrome()
    }

    /**
     * 字幕的分屏变换/还原。[frame]=null 表示退出。只缩字号不缩视图：字幕框保持
     * 小窗满宽（左右贴边，用户反馈 2026-11-27），文本在满宽内居中换行；view scale
     * 方案会把字幕框也缩成小窗的 60% 宽（两侧大片留白），故弃用。textSize 走
     * COMPLEX_UNIT_PX（字幕已 ScaledTextView.exempt，px 值即真实渲染值）。
     */
    private fun applySubtitleSplitscreenTransform(frame: Rect?, fullW: Int) {
        val subtitle = binding.textSubtitle
        val lp = subtitle.layoutParams as? FrameLayout.LayoutParams
        if (lp == null) {
            subtitleSplitscreenSaved = null
            return
        }
        if (frame != null) {
            if (subtitleSplitscreenSaved == null) {
                subtitleSplitscreenSaved = Triple(lp.width, lp.gravity, subtitle.gravity)
                subtitleSavedTextSizePx = subtitle.textSize
            }
            lp.width = frame.width()
            lp.gravity = Gravity.BOTTOM or Gravity.START
            subtitle.layoutParams = lp
            subtitle.gravity = Gravity.CENTER_HORIZONTAL
            subtitle.setTextSize(TypedValue.COMPLEX_UNIT_PX, subtitleSavedTextSizePx * frame.width() / fullW)
        } else {
            val saved = subtitleSplitscreenSaved
            subtitleSplitscreenSaved = null
            if (subtitleSavedTextSizePx > 0f) {
                subtitle.setTextSize(TypedValue.COMPLEX_UNIT_PX, subtitleSavedTextSizePx)
            }
            subtitleSavedTextSizePx = 0f
            if (saved != null) {
                lp.width = saved.first
                lp.gravity = saved.second
                subtitle.layoutParams = lp
                subtitle.gravity = saved.third
            }
        }
    }

    /** 细进度条/章节条钳宽到小窗（width<=0=恢复全宽原语义），两者互斥显示，一起处理无副作用。 */
    private fun clampBarsToSplitscreen(widthPx: Int) {
        listOf(binding.bottomProgressBar, binding.chapterSegmentBar).forEach { bar ->
            val lp = bar.layoutParams as? FrameLayout.LayoutParams ?: return@forEach
            if (widthPx > 0) {
                lp.width = widthPx
                lp.gravity = Gravity.BOTTOM or Gravity.START
            } else {
                lp.width = FrameLayout.LayoutParams.MATCH_PARENT
                lp.gravity = Gravity.BOTTOM
            }
            bar.layoutParams = lp
        }
    }

    /**
     * 「N人正在看」浮层：数据非空且控制层完全收起（GONE）时显示在左下角，
     * 与常驻细进度条同一时机；控制层展开时隐藏，避免与控制栏内容重叠。
     */
    private fun renderOnlineWatching() {
        if (!::viewOnlineWatching.isInitialized) return
        val text = latestOnlineWatchingText
        val show = ::playerSettings.isInitialized && playerSettings.showOnlineWatching &&
            !text.isNullOrBlank() && latestControllerVisibility == View.GONE
        if (show != lastOnlineWatchingShown) {
            lastOnlineWatchingShown = show
            AppLog.d(TAG, "online_watching render text=$text visibility=$latestControllerVisibility show=$show")
        }
        // 有常驻细进度条/章节分段条时抬到进度条上方一点点；无进度条时贴底（对齐官方无条时的高度）。
        val slimBarVisible = ::bottomProgressBar.isInitialized && bottomProgressBar.isVisible
        val chapterBarActive = ::chapterSegmentBar.isInitialized && chapterSegmentBar.isVisible
        val marginRes = when {
            chapterBarActive -> R.dimen.px10
            slimBarVisible -> R.dimen.px7
            else -> R.dimen.px3
        }
        (viewOnlineWatching.layoutParams as? FrameLayout.LayoutParams)?.let { params ->
            val targetMargin = resources.getDimensionPixelSize(marginRes)
            if (params.bottomMargin != targetMargin) {
                params.bottomMargin = targetMargin
                viewOnlineWatching.layoutParams = params
            }
        }
        viewOnlineWatching.isVisible = show
        if (show) {
            textOnlineWatching.text = getString(R.string.online_watching_format, text)
        }
    }

    private fun renderBottomProgressBar() {
        if (!::slimTimelineRenderer.isInitialized) {
            bottomProgressBar.isVisible = false
            return
        }
        refreshAmbientSlimTimelineState()
        // 章节分段条接管：控制栏隐藏且有章节时显示（官方 TV 版形态），
        // 此时抑制常驻细进度条（两者同为常驻条，互斥，即使细条设置开着）。
        val chapterBarActive = ::chapterSegmentBar.isInitialized &&
            chapterSegmentBar.hasSegments() &&
            latestControllerVisibility == View.GONE
        if (chapterBarActive) {
            slimTimelineRenderer.hide()
            chapterSegmentBar.isVisible = true
            chapterSegmentBar.setProgress(latestPlaybackPositionMs, latestPlaybackDurationMs)
        } else {
            chapterSegmentBar.isVisible = false
            val shouldShow = ::playerSettings.isInitialized && PlayerScreenLogic.shouldShowSlimTimeline(
                showBottomProgressBar = playerSettings.showBottomProgressBar,
                controllerVisibility = latestControllerVisibility,
                coordinator = uiCoordinator
            )
            if (shouldShow) {
                slimTimelineRenderer.show(latestPlaybackPositionMs, latestPlaybackDurationMs)
            } else {
                slimTimelineRenderer.hide()
            }
        }
    }

    private fun refreshAmbientSlimTimelineState() {
        val showBottomProgressBar =
            if (::playerSettings.isInitialized) playerSettings.showBottomProgressBar else null
        if (!PlayerScreenLogic.shouldRefreshAmbientChrome(
                showBottomProgressBar = showBottomProgressBar,
                controllerVisibility = latestControllerVisibility,
                coordinator = uiCoordinator
            )
        ) {
            return
        }
        uiCoordinator.syncAmbientChrome(playerSettings.showBottomProgressBar)
    }

    private fun capturePlaybackSnapshot(): Pair<Long, Boolean> {
        val positionMs = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
        val playWhenReady = player?.playWhenReady ?: resumePlaybackWhenStarted
        return positionMs to playWhenReady
    }

    private fun postPlaybackProgressEvent(positionMs: Long) {
        PlayerScreenLogic.postPlaybackProgressEvent(
            appEventHub = appEventHub,
            latestView = latestVideoInfo?.view,
            sessionCoordinator = sessionCoordinator,
            positionMs = positionMs
        )
    }

    /** 把当前播放器挂进媒体会话（后台播放/媒体通知用）。幂等：player 未变只刷新标题。 */
    private fun attachPlaybackSession() {
        val currentPlayer = player ?: return
        val view = latestVideoInfo?.view
        PlaybackSessionCoordinator.attach(
            context = this,
            player = currentPlayer,
            info = PlaybackSessionInfo(
                title = view?.title ?: getString(R.string.app_name),
                artist = view?.owner?.name.orEmpty(),
                isLive = false
            ),
            activityIntent = intent
        )
    }

    private fun resumePlaybackIfNeeded() {        val currentPlayer = player ?: return
        if (!resumePlaybackWhenStarted) {
            return
        }
        if (currentPlayer.playbackState == Player.STATE_ENDED) {
            return
        }
        if (currentPlayer.playbackState == Player.STATE_IDLE) {
            currentPlayer.prepare()
        }
        currentPlayer.playWhenReady = true
        currentPlayer.play()
    }

    private fun restartProgressUpdates() { progressCoordinator.restart() }
    private fun stopProgressUpdates() {
        progressCoordinator.stop()
        autoPlayController.cancelPendingAction(VideoPlayerAutoPlayController.CLEAR_REASON_ON_STOP)
        // 后台/销毁：片尾提前连播的一次性闸门与用户取消标志随会话作废（回前台重进窗口会重新弹卡）
        autoNextPrequeueChecked = false
        autoNextCancelledByUser = false
    }

    private fun recoverFromPlaybackStall(positionMs: Long, stalledMs: Long) {
        val currentPlayer = player ?: return
        if (stalledMs > 3000L) {
            // 前抛目标钳到片尾安全余量内：越过 duration 会被 media3 判 STATE_ENDED，
            // 走"播完"分发（连播/推荐面板），表现为卡顿自救后进度从 0 开始
            val durationMs = currentPlayer.duration
            val upperBound = if (durationMs > 0L) SeekSession.seekUpperBoundMs(durationMs) else Long.MAX_VALUE
            currentPlayer.seekTo((positionMs + stalledMs).coerceIn(0L, upperBound))
        }
    }

    /**
     * 帧心跳判定视频解码器停摆后的处理（用户 2026-12-09 确认接入）：
     * 原地重建视频解码器（编码不变），同一视频最多两次；仍停摆则只提示，不自动换流。
     */
    /**
     * 帧心跳判定视频解码器停摆后的处理（用户 2026-12-09 确认接入）：
     * 原地重建视频解码器（编码不变），同一视频最多两次；仍停摆则只提示，不自动换流。
     * 起播零帧（issue#196）：重建配额用尽而首帧仍未出时升级到第二层——换编码 → 降画质
     * 重建（每视频整条链最多 1 次），仍失败才落回提示兜底。
     */
    private fun onVideoFrameStall(trigger: VideoFrameStallDetector.Trigger) {
        val zeroFrameSinceStart = !viewModel.playbackHasReachedFirstFrame
        if (zeroFrameSinceStart) {
            AppLog.w(
                "PlaybackPerf",
                "zero_frame_detected pos=${trigger.positionMs}ms stalledMs=${trigger.stalledMs} " +
                    "attempt=${trigger.attempt}"
            )
        }
        if (trigger.attempt <= 0) {
            if (zeroFrameSinceStart && viewModel.handleZeroFrameAfterRebuild(trigger.positionMs)) {
                AppLog.w(
                    "PlaybackPerf",
                    "zero_frame_codec_fallback pos=${trigger.positionMs}ms " +
                        "stalledMs=${trigger.stalledMs} action=codec_switch_or_quality_stepdown"
                )
                viewModel.setLoading(true)
                playerView.pauseDanmaku()
                return
            }
            AppLog.w(TAG, "frame_stall give_up pos=${trigger.positionMs}ms stalledMs=${trigger.stalledMs}")
            AppToast.show(this, getString(R.string.player_frame_stall_give_up))
            return
        }
        if (playerView.recoverVideoDecoderStall(reason = "frame_stall_${trigger.attempt}")) {
            if (zeroFrameSinceStart) {
                AppLog.w(
                    "PlaybackPerf",
                    "zero_frame_rebuild pos=${trigger.positionMs}ms stalledMs=${trigger.stalledMs} " +
                        "attempt=${trigger.attempt}"
                )
            }
            AppLog.w(TAG, "frame_stall rebuild pos=${trigger.positionMs}ms stalledMs=${trigger.stalledMs} attempt=${trigger.attempt}")
            AppToast.show(this, getString(R.string.player_frame_stall_recovering))
        }
    }

    /**
     * 网络性卡顿（issue#114 判据命中：高频短 rebuffer 循环 / 长 BUFFERING 无恢复）。
     * TV 宿主只提示不换线：吞吐普遍低于码率（全线路皆慢）时换线无收益，重建反而
     * 白闪一次加载圈；对症解法是降画质，是否降交用户决定。Fragment 宿主仍是换线版
     * （[VideoPlayerFragment.recoverFromNetworkStall]），两条路各自独立不共享。
     */
    private fun onNetworkStallDetected(positionMs: Long, stalledMs: Long) {
        AppLog.w(
            TAG,
            "network stall detected: position=$positionMs, stalledMs=$stalledMs, action=hint_only"
        )
        toast(getString(R.string.player_network_stall_hint))
    }

    /**
     * 片尾提前连播（对齐 B 站官方体验）：剩余时长（按倍速折算成墙钟）进入倒计时窗口时
     * 提前弹右下角连播卡并开始倒计时，数完正好衔接切集，省掉播完后的整段黑等。
     *
     * 与 ENDED 分发同源：只有能产出 PlayIntent 的模式才提前弹（播放队列构建会消费
     * 队列、取消后无法回退，保持播完再弹）；提前弹卡后 ENDED 重新分发由
     * [VideoPlayerAutoPlayController.queueNextSession] 的同目标幂等兜住。
     */
    private fun maybePrequeueAutoNext(positionMs: Long, durationMs: Long) {
        if (durationMs <= 0L) return
        // 连播提醒卡关闭（issue#149）：不提前弹卡不倒计时，播完由 [handlePlaybackEnded] 直接切集
        if (!playerSettings.autoNextReminder) return
        val remainingMs = durationMs - positionMs
        if (remainingMs <= 0L) return
        val speed = player?.playbackParameters?.speed ?: 1f
        val leadMs = (VideoPlayerAutoPlayController.AUTO_PLAY_COUNTDOWN_MS * speed).toLong()
        if (remainingMs > leadMs + AUTO_NEXT_PREQUEUE_TOLERANCE_MS) {
            // 出窗（切到新视频开头/seek 回退/倍速调大）：重置一次性闸门；
            // 提前弹的卡作废——否则数完的倒计时会挂到几分钟后的 ENDED 才触发。
            autoNextPrequeueChecked = false
            autoNextCancelledByUser = false
            if (autoPlayController.hasPendingAction) {
                AppLog.i(TAG, "auto next prequeue cancelled: remaining=${remainingMs}ms lead=${leadMs}ms")
                autoPlayController.cancelPendingAction(VideoPlayerAutoPlayController.CLEAR_REASON_OUT_OF_WINDOW)
            }
            return
        }
        if (autoNextPrequeueChecked || autoPlayController.hasPendingAction) return
        val currentPlayer = player ?: return
        // 缓冲/暂停中媒体钟不走，此时弹卡会让倒计时超前视频；等恢复播放后的下一轮再触发，
        // 误差方向固定为「视频先 ENDED 等倒计时数完」，数完即切不截尾。
        if (!currentPlayer.isPlaying) return
        if (psasLocked || viewModel.isPreviewPlayback) return
        val mode = playerSettings.afterPlayMode
        if (mode != AfterPlayMode.NEXT_EPISODE && mode != AfterPlayMode.NEXT_EPISODE_THEN_QUEUE && mode != AfterPlayMode.RECOMMEND) return
        autoNextPrequeueChecked = true
        val plan = sessionCoordinator.buildContinuationPlan(
            afterPlayMode = mode,
            exitPlayerWhenPlaybackFinished = playerSettings.exitPlayerWhenPlaybackFinished,
            hasNextEpisode = viewModel.hasNextEpisode(),
            nextEpisode = viewModel.getNextEpisode()
        )
        val intent = (plan as? PlayerSessionCoordinator.ContinuationPlan.PlayIntent)?.intent ?: return
        val session = viewModel.prepareContinuation(intent) ?: return
        // 一次性事件：片尾预览卡弹出（issue#210 诊断链路）
        AppLog.i(
            TAG,
            "auto_next prequeue kind=${intent.kind} mode=${intent.mode} " +
                "queueRemaining=${sessionCoordinator.getPlayQueueSize()} remainingMs=$remainingMs"
        )
        lastQueuedAutoNextKind = intent.kind
        // 手动 seek 拖进窗口时剩余已不足倒计时总长：按实际剩余(墙钟)缩短倒计时，
        // 保证任何进入方式下都「数完正好接上」，而不是数完后再黑等一段。
        val countdownMs = minOf(
            VideoPlayerAutoPlayController.AUTO_PLAY_COUNTDOWN_MS,
            (remainingMs / speed).toLong()
        )
        autoPlayController.queueNextSession(intent.title, intent.coverUrl, session.id, kind = intent.kind, delayMs = countdownMs)
    }

    private fun handlePlaybackEnded() {
        // 片尾提前倒计时已数完挂起：ENDED 一到立即切集（数完即衔接，无黑等）
        if (autoPlayController.consumeEndedPending()) {
            return
        }
        val cancelledByUser = autoNextCancelledByUser
        autoNextCancelledByUser = false
        if (cancelledByUser) {
            // 用户已在片尾提前倒计时中取消连播：播完仍落推荐页（issue#168 修订后保留的
            // 唯一自动弹页路径）——取消=想留在片尾挑内容，静默退出（开关开）违背初衷
            playbackEndPanelController.show()
            return
        }
        val plan = sessionCoordinator.buildContinuationPlan(
            afterPlayMode = playerSettings.afterPlayMode,
            exitPlayerWhenPlaybackFinished = playerSettings.exitPlayerWhenPlaybackFinished,
            hasNextEpisode = viewModel.hasNextEpisode(),
            nextEpisode = viewModel.getNextEpisode()
        )
        com.mytvb.feature.player.PlaybackCompletionDispatcher.dispatch(
            plan = plan,
            mode = playerSettings.afterPlayMode,
            locked = psasLocked,
            endPanelShowing = playbackEndPanelController.isShowing(),
            play = { intent ->
                // 片尾已提前排队同一目标：复用既有 session 续接倒计时（id 幂等），
                // 否则新 UUID 会让 controller 判定目标变化而清零重数。
                val session = viewModel.findReusableContinuationSession(intent.mode, intent.target)
                    ?: viewModel.prepareContinuation(intent)
                if (session != null) {
                    if (playerSettings.autoNextReminder) {
                        if (!autoPlayController.hasPendingAction) {
                            // 一次性事件：播完弹连播预览卡（issue#210 诊断链路）
                            AppLog.i(
                                TAG,
                                "auto_next prequeue kind=${intent.kind} mode=${intent.mode} " +
                                    "queueRemaining=${sessionCoordinator.getPlayQueueSize()} remainingMs=0"
                            )
                        }
                        lastQueuedAutoNextKind = intent.kind
                        autoPlayController.queueNextSession(intent.title, intent.coverUrl, session.id, kind = intent.kind)
                    } else {
                        // 提醒卡关闭：不弹卡不倒计时，播完直接切集；
                        // 登记与公益锁守卫与控制器执行路径（onExecutePendingSession）同款
                        if (!psasLocked) {
                            val played = viewModel.playContinuation(session.id)
                            if (played != null) {
                                if (intent.kind == ContinuationPlaybackIntent.Kind.PLAY_QUEUE) {
                                    sessionCoordinator.consumePlayQueueHead(played)
                                }
                                sessionCoordinator.updateCurrentVideo(played)
                            }
                        }
                    }
                }
            },
            showRecommendations = { playbackEndPanelController.show() },
            exit = { finish() },
            showController = { playerView.showController() }
        )
    }

    private fun hideNextPreview(reason: String = VideoPlayerAutoPlayController.CLEAR_REASON_UNKNOWN) {
        autoPlayController.hideNextPreview(reason)
    }

    /** 播放结束推荐页的重播：回到 0 从头播（ENDED 状态 seek 自动回 READY），复用用户 seek 的进度上报。 */
    private fun replayCurrentVideo() {
        val currentPlayer = player ?: return
        playbackEndPanelController.hide()
        AppLog.i(TAG, "playback end panel: replay from start")
        currentPlayer.seekTo(0)
        if (currentPlayer.playbackState == Player.STATE_IDLE) {
            currentPlayer.prepare()
        }
        currentPlayer.play()
        viewModel.sponsorUserSeek(0)
        restartProgressUpdates()
    }

    /** 试看提示已提示过的 cid，避免 fallback 重建/STATE_READY 反复进入时重复弹 Toast。 */
    private var previewHintShownCid = Long.MIN_VALUE

    /** 起播检测到试看流时提示一次；同一集（cid）只提示一次，切集后重新提示。 */
    private fun maybeShowPreviewHint() {
        if (!viewModel.isPreviewPlayback) return
        val cid = viewModel.previewContextCid
        if (cid == previewHintShownCid) return
        previewHintShownCid = cid
        AppToast.show(applicationContext,R.string.activity_preview_start_hint,Toast.LENGTH_LONG)
    }

    /** 充电专属提示已弹过的 bvid，避免 _videoInfo 重发（fallback 重建/重进同视频）重复 Toast。 */
    private var chargeHintShownBvid: String? = null

    /**
     * 详情数据到位：充电专属且未解锁时提示一次（issue#152）。解锁（is_upower_play=true）
     * 不提示直接完整播放；推荐/历史接口不下发充电字段，详情接口是唯一可靠数据源。
     */
    private fun maybeShowChargeExclusiveHint(info: VideoDetailModel?) {
        val view = info?.view ?: return
        if (!view.isUpowerExclusive || view.isUpowerPlay) return
        val bvid = view.bvid
        if (bvid.isBlank() || bvid == chargeHintShownBvid) return
        chargeHintShownBvid = bvid
        AppToast.show(applicationContext, R.string.player_charge_exclusive_hint, Toast.LENGTH_LONG)
    }

    private fun hideContentPanel() {
        overlayUiController.hideContentPanel()
    }

    private fun showChooseEpisodeDialog(fromHiddenDpad: Boolean = false) {
        overlayUiController.showChooseEpisodeDialog(fromHiddenDpad)
    }
    private fun showChapterDialog() {
        val points = viewModel.viewPoints.value
        if (points.isEmpty()) return
        val currentPositionMs = player?.currentPosition ?: 0L
        overlayUiController.showChapterDialog(points, currentPositionMs) { targetMs ->
            player?.seekTo(targetMs)
            viewModel.sponsorUserSeek(targetMs)
        }
    }

    /**
     * 章节（view_points）应用到播放器：受「章节进度条」设置开关控制（默认关），
     * 按当前时长归一化后驱动进度条高亮、章节条显隐、当前章节名与常驻细条的章节起点标记。
     * duration 晚于章节数据到达时由 duration collect 重算。
     */
    private fun applyViewPoints(points: List<ViewPoint>) {
        val enabled = PlayerSettingsStore.load(applicationContext).showChapterBar
        val durationMs = viewModel.duration.value
        val segments = if (enabled) ViewPointSegments.normalize(points, durationMs) else emptyList()
        AppLog.d(
            TAG,
            "viewpoints_trace ui_apply enabled=$enabled points=${points.size} duration=$durationMs segments=${segments.size}"
        )
        playerView.setViewPointSegments(segments)
        playerView.setViewPointDuration(durationMs)
        if (::slimTimelineRenderer.isInitialized) {
            slimTimelineRenderer.setChapterStarts(segments.map { it.fromMs }, durationMs)
        }
        if (::chapterSegmentBar.isInitialized) {
            chapterSegmentBar.setSegments(segments, durationMs)
            // 章节条与常驻细条互斥，段落到达后立即重算常驻条归属
            renderBottomProgressBar()
        }
    }
    private fun showRelatedPanel() { overlayUiController.showRelatedPanel() }
    private fun showOwnerDetailDialog() { overlayUiController.showOwnerDetailDialog() }
    private fun showPlayerActionDialog() { overlayUiController.showPlayerActionDialog() }
    private fun showCommentPanel() { overlayUiController.showCommentPanel() }
    private fun showVideoInfoDialog() { overlayUiController.showVideoInfoDialog() }

    private fun applyPlayerSettings(settings: PlayerSettings) {
        // 音乐区 1 倍速开关打开且当前是音乐区视频时，忽略默认倍速配置
        val musicZoneNormalSpeed = settings.musicZoneNormalSpeed &&
            PlayerScreenLogic.isMusicZone(latestVideoInfo?.view)
        playerView.setPlaySpeed(if (musicZoneNormalSpeed) 1f else settings.defaultPlaybackSpeed)
        playerView.showPlaybackRateIndicator(settings.showPlaybackRate)
        playerView.showAlwaysOnClock(settings.showAlwaysOnClock)
        playerView.setSeekSecond(settings.fastSeekSeconds)
        playerView.setSimpleKeyPressEnabled(settings.simpleKeyPress)
        playerView.setPersistentBottomProgressEnabled(settings.showBottomProgressBar)
        playerView.showHideFfRe(settings.showRewindFastForward)
        textSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_PX, settings.subtitleTextSizePx.toFloat())
        playerView.setAfterPlayMode(settings.afterPlayMode)
        playerView.setupDanmakuEngine()
        updateEpisodeNavigationVisibility()
        updateDanmakuSwitchVisibility()
        updatePlaySpeedButtonVisibility()
        renderControllerChrome()
    }

    private fun syncChromeStateToCoordinator(visibility: Int) {
        PlayerScreenLogic.syncChromeStateToCoordinator(
            coordinator = uiCoordinator,
            showBottomProgressBar = playerSettings.showBottomProgressBar,
            visibility = visibility
        )
    }

    // 抖音模式编排已迁出至 DouyinPlaybackCoordinator
}

private fun Int.nameOfPlaybackState(): String = when (this) {
    Player.STATE_IDLE -> "IDLE"
    Player.STATE_BUFFERING -> "BUFFERING"
    Player.STATE_READY -> "READY"
    Player.STATE_ENDED -> "ENDED"
    else -> toString()
}

private fun String.isSoftwareVideoDecoderName(): Boolean {
    val name = lowercase(Locale.US)
    return name.startsWith("omx.google.") ||
        name.startsWith("c2.android.") ||
        name.startsWith("c2.google.") ||
        name.contains(".sw.") ||
        name.contains("software") ||
        name.contains("ffmpeg")
}
