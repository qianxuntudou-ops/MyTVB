package com.mytvb.feature.player

import com.mytvb.feature.player.PlayerScreenLogic
import com.mytvb.feature.player.PlayerContentGuards
import com.mytvb.core.common.format.NumberUtils
import android.content.Intent
import android.os.Bundle
import android.os.Build
import android.os.SystemClock
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.mytvb.feature.player.sponsor.SponsorProgressMarkerView
import android.widget.TextView
import android.widget.Toast
import com.mytvb.core.ui.base.AppToast
import com.mytvb.core.common.ext.toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.AppCompatImageView
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.commit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.recyclerview.widget.RecyclerView
import com.mytvb.R
import com.mytvb.databinding.FragmentVideoPlayerBinding
import com.mytvb.event.AppEventHub
import com.mytvb.model.player.ViewPoint
import com.mytvb.model.video.VideoModel
import com.mytvb.model.video.detail.VideoDetailModel
import com.mytvb.model.video.quality.AudioQuality
import com.mytvb.model.video.quality.VideoCodecEnum
import com.mytvb.model.video.quality.VideoQuality
import com.mytvb.ui.activity.GaiaVgateActivity
import com.mytvb.ui.activity.MainActivity
import com.mytvb.ui.activity.PlayerActivity
import com.mytvb.ui.adapter.VideoAdapter
import com.mytvb.feature.player.interaction.InteractionOverlayView
import com.mytvb.feature.player.view.MyPlayerView
import com.mytvb.feature.player.view.OnPlayerSettingChange
import com.mytvb.feature.player.view.OnVideoSettingChangeListener
import com.mytvb.feature.player.view.DouyinModeKeyListener
import com.mytvb.feature.player.view.DouyinModePreview
import com.mytvb.feature.player.viewpoint.ChapterSegmentBarView
import com.mytvb.feature.player.viewpoint.ViewPointSegments
import com.mytvb.core.common.log.AppLog
import com.mytvb.core.lifecycle.AppBackgroundMonitor
import com.mytvb.core.common.content.ContentFilter
import com.mytvb.feature.player.settings.PlayerSettings
import com.mytvb.feature.player.settings.PlayerSettingsStore
import com.mytvb.feature.player.session.PlaybackService
import com.mytvb.feature.player.session.PlaybackSessionCoordinator
import com.mytvb.feature.player.session.PlaybackSessionInfo
import com.mytvb.feature.player.settings.AfterPlayMode
import com.mytvb.core.common.time.TimeUtils
import com.mytvb.core.ui.base.ScaledTextView
import com.mytvb.core.ui.navigation.navigateBackFromUi
import com.mytvb.core.ui.system.ViewUtils
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import androidx.media3.common.Format
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.common.C

private val riskControlUserHintShown = AtomicBoolean(false)

@UnstableApi
class VideoPlayerFragment : Fragment() {

    companion object {
        private const val TAG = "VideoPlayerFragment"
        const val ARG_AID = "aid"
        const val ARG_BVID = "bvid"
        const val ARG_CID = "cid"
        const val ARG_EP_ID = "ep_id"
        const val ARG_SEASON_ID = "season_id"
        const val ARG_SEEK_POSITION_MS = "seek_position_ms"
        const val ARG_START_EPISODE = "start_episode"
        const val ARG_IS_STEINS_GATE = "is_steins_gate"

        fun newInstance(
            aid: Long = 0L,
            bvid: String = "",
            cid: Long = 0L,
            epId: Long = 0L,
            seasonId: Long = 0L,
            seekPositionMs: Long = 0L,
            startEpisodeIndex: Int = -1,
            isSteinsGate: Boolean = false
        ): VideoPlayerFragment {
            return VideoPlayerFragment().apply {
                arguments = Bundle().apply {
                    putLong(ARG_AID, aid)
                    putString(ARG_BVID, bvid)
                    putLong(ARG_CID, cid)
                    putLong(ARG_EP_ID, epId)
                    putLong(ARG_SEASON_ID, seasonId)
                    putLong(ARG_SEEK_POSITION_MS, seekPositionMs)
                    putInt(ARG_START_EPISODE, startEpisodeIndex)
                    putBoolean(ARG_IS_STEINS_GATE, isSteinsGate)
                }
            }
        }
    }

    private var _binding: FragmentVideoPlayerBinding? = null
    private val binding get() = _binding!!

    private val appEventHub: AppEventHub by inject()
    private val personalFeedPrewarmer: com.mytvb.repository.PersonalFeedPrewarmer by inject()
    private val viewModel: VideoPlayerViewModel by viewModel()

    private var player: ExoPlayer? = null
    private val uiCoordinator = PlaybackUiCoordinator()

    // coordinator 状态（面板开关、chrome 超时等）变化后即时重算字幕让位高度；
    // listener 与 Fragment 同生命周期，onDestroyView 移除，回调内判空防 view 销毁后崩溃。
    private val coordinatorStateListener = object : PlaybackUiCoordinator.OnStateChangedListener {
        override fun onStateChanged(coordinator: PlaybackUiCoordinator) {
            if (_binding != null) {
                renderControllerChrome()
            }
        }
    }
    private val overlayCoordinator = PlayerOverlayCoordinator()
    private var backgroundListener: AppBackgroundMonitor.BackgroundStateListener? = null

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

    private var latestVideoInfo: VideoDetailModel? = null
    private lateinit var playerSettings: PlayerSettings
    private var latestControllerVisibility: Int = View.GONE
    private var latestPlaybackPositionMs: Long = 0L
    private var latestPlaybackDurationMs: Long = 0L
    // 空降助手静音片段：记录原音量与恢复点，播放到片段尾（或状态归 Hidden/释放播放器）恢复
    private var sponsorMutedOriginalVolume: Float? = null
    private var sponsorMuteRestoreAtMs: Long? = null
    private lateinit var slimTimelineRenderer: SlimTimelineRenderer
    private val sessionCoordinator = PlayerSessionCoordinator()
    private val douyinModeManager: com.mytvb.feature.player.douyin.DouyinModeManager by inject()
    private var douyinSourceAid: Long = 0L
    private var douyinSourceKey: String = ""
    private var douyinInitializing: Boolean = false
    private var douyinTransitionRunning: Boolean = false
    private var douyinInternalNavigationKey: String = ""
    private var douyinPendingNextAfterInit: Boolean = false
    private var resumePlaybackWhenStarted: Boolean = false
    private var startupTrace: StartupTrace? = null
    private var startupTraceSequence: Int = 0
    private var suppressPlaybackEnvironmentSync: Boolean = false
    private var lastKeepScreenOnState: Boolean? = null

    /** 最近排队的连播 kind：连播执行时判断是否消费播放队列队头（仅 PLAY_QUEUE，issue#210） */
    private var lastQueuedAutoNextKind: ContinuationPlaybackIntent.Kind? = null

    private val gaiaVgateLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == androidx.appcompat.app.AppCompatActivity.RESULT_OK) {
            val gaiaVtoken = result.data?.getStringExtra(GaiaVgateActivity.EXTRA_GAIA_VTOKEN)
            if (!gaiaVtoken.isNullOrBlank()) {
                viewModel.onGaiaVgateResult(gaiaVtoken)
            }
        }
    }

    private val resumePlaybackRunnable = Runnable {
        resumePlaybackIfNeeded(reason = "delayed_resume")
    }
    private val progressCoordinator = VideoPlayerProgressCoordinator(
        playerProvider = { player },
        publishProgressStateProvider = { _binding != null },
        onProgressPublished = { positionMs, durationMs, publishProgressState ->
            val progressAccepted =
                viewModel.updatePlaybackPosition(positionMs, durationMs, publishProgressState)
            // 空降静音片段到点恢复（独立于 publish 节奏，每轮 500ms 检查）
            val restoreAt = sponsorMuteRestoreAtMs
            if (restoreAt != null && positionMs >= restoreAt) {
                restoreSponsorMuteVolumeIfNeeded()
            }
            // 与 PlayerActivity 同款收口：换源完成前旧源的 position 不属于当前会话，
            // VM 已丢弃，UI 也不能拿它刷新常驻细条（会先显示上个视频的进度）。
            if (publishProgressState && progressAccepted && _binding != null) {
                latestPlaybackPositionMs = positionMs.coerceAtLeast(0L)
                latestPlaybackDurationMs = durationMs.coerceAtLeast(0L)
                renderBottomProgressBar()
            }
        },
        onPlaybackPositionChanged = { positionMs ->
            playerView.syncDanmakuPosition(positionMs)
            interactionView.onPositionUpdate(positionMs)
        },
        onPlaybackStalled = { positionMs, stalledMs ->
            recoverFromPlaybackStall(positionMs, stalledMs)
        },
        onHeartbeatTick = {
            viewModel.reportPlaybackHeartbeat()
        },
        onNetworkStalled = { positionMs, stalledMs ->
            recoverFromNetworkStall(positionMs, stalledMs)
        }
    )

    private fun cancelResume(): Boolean = resumeHintController.cancelResume()

    /** 空降静音片段开始/顺延：首次记录原音量并置 0，之后仅顺延恢复点。 */
    private fun applySponsorMute(segment: com.mytvb.feature.player.sponsor.SponsorSegment) {
        val currentPlayer = player ?: return
        if (sponsorMutedOriginalVolume == null) {
            sponsorMutedOriginalVolume = currentPlayer.volume
            currentPlayer.volume = 0f
            context?.let { ctx ->
                ctx.toast(
                    ctx.getString(
                        R.string.player_mute_segment_toast_format,
                        segment.categoryName(ctx)
                    )
                )
            }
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
        override fun onLoadStarted(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData
        ) {
            val trace = playerPerfTrace
            AppLog.i("VideoPlayerViewModel", "PLAYER_PERF onLoadStarted dataType=${mediaLoadData.dataType} trace=$trace uri=${loadEventInfo.uri}")
            if (trace == null || trace.firstLoadStartedMs != 0L) return
            trace.firstLoadStartedMs = System.currentTimeMillis()
            AppLog.i("VideoPlayerViewModel", "PLAYER_PERF [A] load started (CDN) +${trace.firstLoadStartedMs - trace.prepareMs}ms")
        }

        override fun onLoadCompleted(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData
        ) {
            val trace = playerPerfTrace
            if (trace == null || trace.firstLoadCompletedMs != 0L) return
            trace.firstLoadCompletedMs = System.currentTimeMillis()
            AppLog.i("VideoPlayerViewModel", "PLAYER_PERF [B] load completed (buffer) +${trace.firstLoadCompletedMs - trace.prepareMs}ms bytes=${loadEventInfo.bytesLoaded}")
        }

        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            elapsedInitializationMs: Long
        ) {
            val trace = playerPerfTrace ?: return
            val now = System.currentTimeMillis()
            trace.videoDecoderInitMs = now
            // 解码器分类：与 VideoCodecSupport.isHardwareDecoder 同款前缀逻辑，用于诊断是否落到软解。
            // google/android 前缀为软解器，其余 c2./OMX. 视为硬解。
            val hw = isHardwareDecoderName(decoderName)
            AppLog.i(
                "VideoPlayerViewModel",
                "PLAYER_PERF [C] video decoder init ($decoderName hw=$hw) hw_init=${elapsedInitializationMs}ms +${now - trace.prepareMs}ms"
            )
            if (!hw) {
                AppLog.w("PlaybackPerf", "video running on SOFTWARE decoder=$decoderName (may cause stutter)")
            }
        }

        override fun onAudioDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            elapsedInitializationMs: Long
        ) {
            val trace = playerPerfTrace ?: return
            val now = System.currentTimeMillis()
            trace.audioDecoderInitMs = now
            AppLog.i("VideoPlayerViewModel", "PLAYER_PERF [C] audio decoder init ($decoderName) hw_init=${elapsedInitializationMs}ms +${now - trace.prepareMs}ms")
        }

        // —— 帧率/流畅度可观测性（Media3 帧率匹配黑盒化问题的诊断入口）——

        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?
        ) {
            val fps = format.frameRate
            // Format.NO_VALUE（-1）对 float 字段同样适用；frameRate 无效时为 NO_VALUE。
            val hasFps = fps > 1f
            AppLog.i(
                "PlaybackPerf",
                "video_format ${format.width}x${format.height} fps=${if (hasFps) fps.toInt() else "?"} " +
                    "mime=${format.sampleMimeType ?: "?"} codec=${format.codecs ?: "?"}"
            )
            // 关键诊断：流无帧率元数据 → Media3 不会自动调 Surface.setFrameRate()，
            // 帧率匹配无法生效（常见于 b 站部分老番/裸流）。当前不做盲目 setFrameRate（无真实帧率依据，
            // 乱设会强制刷新率切换反而更糟），仅告警暴露问题。后续可从 DashVideo.realFrameRate 反推兜底。
            if (!hasFps) {
                AppLog.w("PlaybackPerf", "video stream has NO frame rate metadata, Surface.setFrameRate skipped by Media3")
            }
            // 无缝清晰度切换：从多清晰度 MPD 的 Representation id 解析出真实生效的 (qn, codec)，
            // 回读给 VM 纠正 UI 选择态与心跳上报档位；非无缝源 id 解析为 null，无副作用。
            parseVideoRepresentationId(format.id)?.let { (qn, codecid) ->
                viewModel.onSeamlessVideoTrackChanged(qn, codecid)
                // 新档真实出流 = 切换完成，撤掉左下角「画质切换中」提示
                playerView.hideQualitySwitchingHint()
            }
        }

        override fun onDroppedVideoFrames(
            eventTime: AnalyticsListener.EventTime,
            droppedFrames: Int,
            elapsedMs: Long
        ) {
            droppedVideoFramesAccumulator += droppedFrames
            val now = SystemClock.elapsedRealtime()
            // 节流：每 2 秒汇总一次，避免逐帧刷屏（参考 maybeLogMaskGeometry 的 lastXxxLogMs 模式）。
            if (now - lastDroppedFramesLogMs >= 2_000L && droppedVideoFramesAccumulator > 0) {
                AppLog.w(
                    "PlaybackPerf",
                    "dropped_frames=${droppedVideoFramesAccumulator} over ${now - lastDroppedFramesLogMs}ms"
                )
                droppedVideoFramesAccumulator = 0
                lastDroppedFramesLogMs = now
            }
        }

        override fun onVideoFrameProcessingOffset(
            eventTime: AnalyticsListener.EventTime,
            totalProcessingOffsetUs: Long,
            frameCount: Int
        ) {
            if (frameCount <= 0) return
            // 平均每帧处理偏移：正值=帧晚到（解码/渲染跟不上），是最强的"帧率匹配/流畅度健康度"信号。
            // 超过约一帧时长（按 60fps 取 16ms 阈值）视为明显异常。
            val avgOffsetMs = totalProcessingOffsetUs / 1000.0 / frameCount
            if (avgOffsetMs > 16.0) {
                AppLog.w(
                    "PlaybackPerf",
                    "frame_processing_offset avg=${String.format("%.1f", avgOffsetMs)}ms frames=$frameCount (late, possible judder)"
                )
            }
        }
    }

    /**
     * 按 MediaCodec 名称前缀判断是否硬件解码器。
     * 与 [com.mytvb.core.common.media.VideoCodecSupport.isHardwareDecoder] 同款规则，
     * 因后者为 private，此处内联复刻用于运行时解码器分类诊断。
     */
    private fun isHardwareDecoderName(name: String): Boolean {
        val n = name.lowercase()
        return when {
            n.startsWith("omx.google.") -> false
            n.startsWith("c2.android.") -> false
            n.startsWith("c2.google.") -> false
            n.contains(".sw.") -> false
            n.contains("software") -> false
            n.contains("ffmpeg") -> false
            else -> n.startsWith("omx.") || n.startsWith("c2.")
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            val isSeeking = playerView.seekSession?.isActive() == true
            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    viewModel.setLoading(true)
                }
                Player.STATE_READY -> {
                    // 非无缝切换重建完成后回到 READY，撤掉「画质切换中」提示（超时兜底之外的主路径之一）
                    playerView.hideQualitySwitchingHint()
                    // 标题/UP 名此时才齐全，刷新媒体会话信息（幂等）
                    attachPlaybackSession()
                    startupTrace
                        ?.takeIf { !it.readyLogged }
                        ?.also {
                            it.readyLogged = true
                    }
                    viewModel.setLoading(false)
                    hideNextPreview()
                    // 起播零帧救援（issue#196）：READY 时首帧通常尚未渲染，提前把帧心跳跑起来
                    // （幂等，正常路径零扰动）；首帧未出则进入宽限模式——宽限内零帧不计停摆，
                    // 宽限后视频零出帧（音频照常、位置在涨）照常触发解码器重建/换编码救援链。
                    if (!viewModel.playbackHasReachedFirstFrame) {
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
                    // 播完瞬间强制补发收尾心跳+直写历史（对齐 blbl）：
                    // 心跳循环随 isPlaying=false 已停，不补发的话最后一条停在结束前。
                    progressCoordinator.syncNow()
                    viewModel.reportPlaybackHeartbeat(force = true, videoEnded = true)
                    handlePlaybackEnded()
                }
                Player.STATE_IDLE -> {
                    viewModel.setLoading(false)
                }
            }
            // CDN 健康分事件回流（READY/BUFFERING），seek 态由宿主判定后传入。
            viewModel.reportCdnPlaybackState(playbackState, isSeeking)
            syncPlaybackEnvironment()
        }

        override fun onPlayerError(error: PlaybackException) {
            startupTrace = null
            viewModel.setLoading(false)
            viewModel.handlePlaybackError(error, player?.currentPosition ?: 0L)
            AppLog.e(TAG, "player error: ${error.message} code=${error.errorCode}", error)
            playerView.cancelQualitySwitchingHint()
            playerView.pauseDanmaku()
            syncPlaybackEnvironment()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            val isSeeking = playerView.seekSession?.isActive() == true
            if (isPlaying && !isSeeking) {
                playerView.resumeDanmaku()
                progressCoordinator.restart()
                // 青少年模式：累计观看时长埋点（仅时间限制启用时计时）
                com.mytvb.core.common.content.TeenModeTimer.onPlayStart()
            } else if (!isPlaying) {
                // BUFFERING 下 isPlaying 也为 false，但它不是"停了"——解码器停摆的现场就是 BUFFERING。
                // 这里若照旧 stop()，卡顿监控与自救链会一并停摆，故缓冲中保留轮询。
                if (player?.playbackState != Player.STATE_BUFFERING) {
                    playerView.pauseDanmaku()
                    progressCoordinator.stop()
                }
                progressCoordinator.syncNow(publishProgressState = true)
                // 青少年模式：结算本段观看时长，达上限则触发休息
                com.mytvb.core.common.content.TeenModeTimer.onPlayStop()
            }
            syncPlaybackEnvironment()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            resumePlaybackWhenStarted = playWhenReady
            syncPlaybackEnvironment()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentVideoPlayerBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // 进入播放会话即作废「我的」预取缓存（本次进程内永久失效，prewarm 只跑一次）：
        // 本次播放会推进服务端历史，启动时预取的旧快照若被消费会把新进度顶回旧的
        personalFeedPrewarmer.invalidatePlaybackSensitiveCache()
        initViews(view)
        playerSettings = PlayerSettingsStore.load(requireContext())
        uiCoordinator.addListener(coordinatorStateListener)
        consumeLaunchContext()
        setupOverlayController()
        setupPlayer()
        setupObservers()
        view.post {
            if (_binding == null) return@post
            setupAdapters()
            setupBackHandler()
        }

        resolveLaunchContext()?.let { launchContext ->
            if (
                launchContext.aid > 0L ||
                launchContext.bvid.isNotBlank() ||
                launchContext.epId > 0L ||
                launchContext.seasonId > 0L
            ) {
                viewModel.loadVideoInfo(
                    aid = launchContext.aid,
                    bvid = launchContext.bvid,
                    cid = launchContext.cid,
                    seasonId = launchContext.seasonId,
                    epId = launchContext.epId,
                    seekPositionMs = launchContext.seekPositionMs,
                    startEpisodeIndex = launchContext.startEpisodeIndex,
                    isSteinsGate = arguments?.getBoolean(ARG_IS_STEINS_GATE, false) == true
                )
            } else {
                val snapshot = viewModel.consumeSavedSnapshot()
                if (snapshot != null) {
                    viewModel.loadVideoInfo(
                        aid = snapshot.aid,
                        bvid = snapshot.bvid,
                        cid = snapshot.cid,
                        seasonId = snapshot.seasonId,
                        epId = snapshot.epId,
                        seekPositionMs = snapshot.seekPositionMs,
                        startEpisodeIndex = snapshot.episodeIndex,
                        preferredQualityId = snapshot.qualityId,
                        preferredAudioQualityId = snapshot.audioQualityId
                    )
                }
            }
        }
    }

    private fun initViews(rootView: View) {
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
        textMoreTitle = rootView.findViewById(R.id.title_more)
        buttonCloseRelated = rootView.findViewById(R.id.button_close_related)
        imageNext = rootView.findViewById(R.id.imageView_next)
        textNext = rootView.findViewById(R.id.text_next)
        countdownView = rootView.findViewById(R.id.countdown_view)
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

        buttonCloseRelated.setOnClickListener {
            hideContentPanel()
        }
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
                requireContext().toast(getString(R.string.player_minor_protection_blocked))
            } else {
                playerView.hideController()
                hideContentPanel()
                hideNextPreview(VideoPlayerAutoPlayController.CLEAR_REASON_PICK_VIDEO)
                sessionCoordinator.replacePlayQueue(PlayerActivity.buildPlayQueue(relatedAdapter.getItemsSnapshot(), item))
                sessionCoordinator.updateCurrentVideo(item)
                viewModel.playRelatedVideo(item)
            }
        }
    }

    private fun setupOverlayController() {
        autoPlayController = VideoPlayerAutoPlayController(
            activity = requireActivity() as androidx.appcompat.app.AppCompatActivity,
            viewNext = viewNext,
            imageNext = imageNext,
            textNext = textNext,
            countdownView = countdownView,
            canExecutePendingAction = { _binding != null && player?.playbackState == Player.STATE_ENDED },
            // 连播真正切换时才登记 currentVideo（倒计时取消则不登记），
            // 否则 detail 回调以旧视频为 base 合并，评论区仍指向上一个视频
            onExecutePendingSession = { sessionId ->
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
            },
            onPendingActionCleared = { reason ->
                AppLog.i(TAG, "auto_next pending cleared reason=$reason")
                viewModel.clearPendingContinuation()
            }
        )
        playbackEndPanelController = PlaybackEndPanelController(
            activity = requireActivity() as androidx.appcompat.app.AppCompatActivity,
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
                    requireContext().toast(getString(R.string.player_minor_protection_blocked))
                } else {
                    playerView.hideController()
                    playbackEndPanelController.hide()
                    hideNextPreview(VideoPlayerAutoPlayController.CLEAR_REASON_PICK_VIDEO)
                    sessionCoordinator.replacePlayQueue(
                        PlayerActivity.buildPlayQueue(relatedAdapter.getItemsSnapshot(), video)
                    )
                    sessionCoordinator.updateCurrentVideo(video)
                    viewModel.playRelatedVideo(video)
                }
            }
        )
        overlayUiController = VideoPlayerOverlayController(
            activity = requireActivity() as androidx.appcompat.app.AppCompatActivity,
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
                    requireContext().toast(getString(R.string.player_minor_protection_blocked))
                } else {
                    playerView.hideController()
                    // 切集后登记当前身份，否则就地切集时评论区等仍停在上一集（issue#137）
                    sessionCoordinator.updateCurrentEpisode(viewModel.playEpisode(index))
                }
            },
            onPlayRelatedVideo = { video, playQueue ->
                if (isVideoBlockedByMinorProtection(video)) {
                    requireContext().toast(getString(R.string.player_minor_protection_blocked))
                } else {
                    playerView.hideController()
                    sessionCoordinator.replacePlayQueue(playQueue)
                    sessionCoordinator.updateCurrentVideo(video)
                    viewModel.playRelatedVideo(video)
                }
            },
            onOpenFragmentFromHost = ::openFragmentFromPlayerHost,
            onHideNextPreview = { autoPlayController.hideNextPreview() },
            isViewActive = { _binding != null }
        )
        resumeHintController = VideoPlayerResumeHintController(
            activity = requireActivity() as androidx.appcompat.app.AppCompatActivity,
            playerProvider = { player },
            onCancelResume = { viewModel.cancelResumeProgress() },
            onClearResumeHint = { viewModel.clearResumeHint() },
            onShowResumeHint = { text -> playerView.showResumeHint(text) },
            onHideResumeHint = { playerView.hideResumeHint() }
        )
    }

    // ===== CDN 预测性调度（双宿主共用 Host，见 CdnAdaptiveSchedulerHost）=====

    private var cdnAdaptiveSchedulerHost: CdnAdaptiveSchedulerHost? = null

    private fun startCdnAdaptiveScheduler() {
        cdnAdaptiveSchedulerHost = CdnAdaptiveSchedulerHost(
            lifecycleOwner = viewLifecycleOwner,
            playerProvider = { player },
            viewModelProvider = { viewModel }
        ).also { it.start() }
    }

    private fun setupPlayer() {
        val startMs = SystemClock.elapsedRealtime()
        AppLog.i("VideoPlayerViewModel", "PLAYER_PERF setupPlayer() called")
        player = PlayerInstancePool.acquire(requireContext()).also {
            it.playWhenReady = false
            if (::playerSettings.isInitialized) {
                it.playbackParameters = PlaybackParameters(playerSettings.defaultPlaybackSpeed)
            }
            it.addListener(playerListener)
            it.addAnalyticsListener(playerPerfListener)
        }
        // 首帧看门狗判因与 rebuffer 诊断读实时播放状态：lambda 每次读当前字段，player 释放后返回 null
        viewModel.livePlaybackDiagProvider = { player?.let(::snapshotPlaybackDiag) }
        playerView.setPlayer(player)
        startCdnAdaptiveScheduler()
        playerView.setRenderEventListener(object : MyPlayerView.RenderEventListener {
            override fun onRenderedFirstFrame() {
                videoFrameHeartbeat.start { player }
                // 首帧已渲染：撤起播零帧宽限，停摆检测回到常规口径（issue#196）
                videoFrameHeartbeat.onFirstFrameRendered()
                val trace = playerPerfTrace
                if (trace != null) {
                    trace.firstFrameMs = System.currentTimeMillis()
                    val prepareToFrame = trace.firstFrameMs - trace.prepareMs
                    val loadStartDelta = if (trace.firstLoadStartedMs > 0) trace.firstLoadStartedMs - trace.prepareMs else -1
                    val loadDoneDelta = if (trace.firstLoadCompletedMs > 0) trace.firstLoadCompletedMs - trace.prepareMs else -1
                    val videoDecoderDelta = if (trace.videoDecoderInitMs > 0) trace.videoDecoderInitMs - trace.prepareMs else -1
                    AppLog.i("VideoPlayerViewModel", "PLAYER_PERF first-frame breakdown: total=${prepareToFrame}ms " +
                        "cdn_connect=${loadStartDelta}ms buffer=${if (loadStartDelta > 0 && loadDoneDelta > 0) loadDoneDelta - loadStartDelta else -1}ms " +
                        "decoder_init=${if (loadDoneDelta > 0 && videoDecoderDelta > 0) videoDecoderDelta - loadDoneDelta else -1}ms " +
                        "decode_render=${if (videoDecoderDelta > 0) trace.firstFrameMs - trace.videoDecoderInitMs else -1}ms")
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
                if (visibility != View.VISIBLE) {
                    progressCoordinator.syncNow(publishProgressState = true)
                } else {
                    // 呼出控制栏时重算弹幕开关可见性（issue#203①加固）：开关显示原先只靠
                    // danmaku 数据事件驱动，首段弹幕失败重试等场景下事件可能错序，呼出时补一次刷新。
                    updateDanmakuSwitchVisibility()
                }
            }
        })
        playerView.setControllerAutoShow(false)
        playerView.hideController()
        playerView.douyinModeKeyListener = object : DouyinModeKeyListener {
            override fun isDouyinModeActive(): Boolean {
                val currentVideo = sessionCoordinator.getCurrentVideo()
                return douyinModeManager.isApplicable(currentVideo)
            }
            override fun onDouyinNavigateNext(): Boolean = handleDouyinNext()
            override fun onDouyinNavigatePrevious(): Boolean = handleDouyinPrevious()
            override fun peekDouyinNext(): DouyinModePreview? {
                return douyinModeManager.peekNext()?.toDouyinPreview()
                    ?: if (!douyinModeManager.hasList()) {
                        DouyinModePreview(title = getString(R.string.player_loading_recommendations), coverUrl = "")
                    } else {
                        null
                    }
            }
            override fun peekDouyinPrevious(): DouyinModePreview? = douyinModeManager.peekPrevious()?.toDouyinPreview()
        }
        playerView.onResumeProgressCancelled = {
            cancelResume()
        }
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
                    slimTimelineRenderer.showPreview(targetMs, durationMs)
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
        syncPlaybackEnvironment()
        playerView.setOnPlayerSettingChange(object : OnPlayerSettingChange {
            override fun onVideoQualityChange(quality: VideoQuality) {
                playerView.showQualitySwitchingHint(quality.displayName(requireContext()))
                val playbackSnapshot = capturePlaybackSnapshot()
                viewModel.selectVideoQuality(
                    quality = quality,
                    currentPositionMs = playbackSnapshot.first,
                    playWhenReady = playbackSnapshot.second
                )
                playerView.showHideSettingView(false)
            }

            override fun onAudioQualityChange(quality: AudioQuality) {
                val playbackSnapshot = capturePlaybackSnapshot()
                viewModel.selectAudioQuality(
                    quality = quality,
                    currentPositionMs = playbackSnapshot.first,
                    playWhenReady = playbackSnapshot.second
                )
                playerView.showHideSettingView(false)
            }

            override fun onPlaybackSpeedChange(speed: Float) {
                playerView.setPlaySpeed(speed)
            }

            override fun onSubtitleChange(position: Int) {
                viewModel.selectSubtitle(position)
                playerView.showHideSettingView(false)
            }

            override fun onVideoCodecChange(codec: VideoCodecEnum) {
                val playbackSnapshot = capturePlaybackSnapshot()
                viewModel.selectVideoCodec(
                    codec = codec,
                    currentPositionMs = playbackSnapshot.first,
                    playWhenReady = playbackSnapshot.second
                )
                playerView.showHideSettingView(false)
            }

            override fun onSoftwareDecoderChange(enabled: Boolean) {
                val playbackSnapshot = capturePlaybackSnapshot()
                viewModel.setSoftwareDecoderEnabled(
                    enabled = enabled,
                    currentPositionMs = playbackSnapshot.first,
                    playWhenReady = playbackSnapshot.second
                )
                playerView.showHideSettingView(false)
            }

            override fun onAspectRatioChange(ratio: Int) {
            }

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

            override fun onClose() {
                exitPlayerHost()
            }

            override fun onChooseEpisode() {
                showChooseEpisodeDialog()
            }

            override fun onChapterClick() {
                showChapterDialog()
            }

            override fun onRelated() {
                showRelatedPanel()
            }

            override fun onUpInfo() {
                showOwnerDetailDialog()
            }

            override fun onMore() {
                showPlayerActionDialog()
            }

            override fun onComments() {
                showCommentPanel()
            }

            override fun onVideoInfo() {
                showVideoInfoDialog()
            }

            override fun onSubtitle() {
                if (viewModel.subtitles.value.orEmpty().isNotEmpty()) {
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
                AppToast.show(requireContext(),if (currentPlayer.repeatMode == Player.REPEAT_MODE_ONE) getString(R.string.player_repeat_mode_one) else getString(R.string.player_repeat_mode_all))
            }

            override fun onDmEnableChange(enabled: Boolean) {
                playerView.setDanmakuEnabled(enabled)
            }

            override fun onPlaybackSpeedClick() {
                playerView.showPlaybackSpeedSettingView()
            }
        })
        playerView.onUserSeekListener = { positionMs ->
            viewModel.sponsorUserSeek(positionMs)
        }
        playerView.onChapterPanelRequestListener = { showChapterDialog() }

        backgroundListener = object : AppBackgroundMonitor.BackgroundStateListener {
            override fun onAppBackgroundStateChanged(isInBackground: Boolean) {
                val p = player ?: return
                if (isInBackground) {
                    p.trackSelectionParameters = p.trackSelectionParameters
                        .buildUpon()
                        .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, true)
                        .build()
                } else {
                    val pos = p.currentPosition
                    p.trackSelectionParameters = p.trackSelectionParameters
                        .buildUpon()
                        .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, false)
                        .build()
                    if (p.playbackState == Player.STATE_READY || p.playbackState == Player.STATE_BUFFERING) {
                        p.seekTo(pos)
                    }
                }
            }
        }.also(AppBackgroundMonitor::addListener)
        renderControllerChrome(View.GONE)
    }

    private fun setupBackHandler() {
        requireActivity().onBackPressedDispatcher.addCallback(
            viewLifecycleOwner,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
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
                        // 手机宿主无片尾提前预览，保持旧行为语义：连播 pending 恒硬优先
                        // （先于关面板/收控制栏），不随 ENDED 与否变化（issue#210 只改 Activity 宿主）
                        isPlayerEnded = true,
                        cancelAutoPlayAndShowEndPanel = {
                            // 隐藏右下角倒计时卡=取消连播（触发 clearPendingContinuation），并展示推荐页
                            AppLog.i(
                                TAG,
                                "auto_next cancelled by BACK " +
                                    "playerEnded=${player?.playbackState == Player.STATE_ENDED} " +
                                    "panelVisible=${uiCoordinator.hasVisiblePanel()} " +
                                    "controllerVisible=${playerView.isControllerFullyVisible()}"
                            )
                            hideNextPreview(VideoPlayerAutoPlayController.CLEAR_REASON_BACK)
                            playbackEndPanelController.show()
                        },
                        isControllerFullyVisible = playerView.isControllerFullyVisible(),
                        hideController = { playerView.hideController() },
                        hidePanel = { hideContentPanel() },
                        exitPlayer = {
                            isEnabled = false
                            exitPlayerHost()
                            isEnabled = true
                        },
                    )
                }
            }
        )
    }

    private fun resolvePlaybackStartSeekPosition(
        playbackRequest: VideoPlayerViewModel.PlaybackRequest,
        currentPlayer: Player
    ): Long {
        return PlayerScreenLogic.resolvePlaybackStartSeekPosition(playbackRequest, currentPlayer, TAG)
    }

    private fun setupObservers() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.playbackRequest.collect { request ->
                val currentPlayer = player ?: return@collect
                val playbackRequest = request ?: return@collect
                viewModel.setErrorMessage(null)
                resumePlaybackWhenStarted = playbackRequest.playWhenReady

                if (playbackRequest.replaceInPlace) {
                    playerView.showController()
                    playerView.removeControllerHideCallbacks()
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
                AppLog.i("VideoPlayerViewModel", "PLAYER_PERF trace created prepareMs=${playerPerfTrace!!.prepareMs}")
                suppressPlaybackEnvironmentSync = true
                try {
                    currentPlayer.playWhenReady = false
                    if (playbackRequest.reuseSameSource) {
                        // 暖路径：MediaSource 仍挂载在 player 上，跳过 setMediaSource()
                        PlaybackStartupTrace.log(
                            traceId = activeStartupTraceId,
                            startElapsedMs = activeStartupTraceStartElapsedMs,
                            step = "warm_reuse_prepare",
                            message = "seek=$startSeekPositionMs"
                        )
                        currentPlayer.prepare()
                        currentPlayer.seekTo(startSeekPositionMs)
                        currentPlayer.playWhenReady = playbackRequest.playWhenReady
                    } else {
                        currentPlayer.stop()
                        currentPlayer.setMediaSource(playbackRequest.mediaSource, startSeekPositionMs)
                        // 记录 player 实际挂载的源，供后续 zero_overhead_reuse 查询，
                        // 避免"VM 缓存命中但 player 挂的是别的视频"导致串台。
                        PlayerInstancePool.rememberAttachedSource(playbackRequest.bvid, playbackRequest.cid)
                        PlaybackStartupTrace.log(
                            traceId = activeStartupTraceId,
                            startElapsedMs = activeStartupTraceStartElapsedMs,
                            step = "media_source_set",
                            message = "intentId=${playbackRequest.playbackIntentId} seek=$startSeekPositionMs"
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
                scheduleDouyinPreloadAfterPlaybackRequest(playbackRequest)
            }
        }

        AppLog.d(TAG, "setupObservers: viewModel=${viewModel.hashCode()}, onDmMaskReady was=${viewModel.onDmMaskReady}")
        viewModel.onDmMaskReady = { maskUrl, cid, fps ->
            AppLog.d(TAG, "onDmMaskReady callback: cid=$cid, fps=$fps, vm=${viewModel.hashCode()}")
            playerView.setDmMaskRepository(viewModel.dmMaskRepository)
            viewLifecycleOwner.lifecycleScope.launch {
                AppLog.d(TAG, "loadDmMask: cid=$cid, fps=$fps")
                val success = playerView.loadDmMask(maskUrl, cid, fps)
                AppLog.d(TAG, "loadDmMask result: $success")
            }
        }
        viewModel.onDmMaskReset = {
            AppLog.d(TAG, "onDmMaskReset callback")
            playerView.releaseDmMask()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.onlineWatching.collect { text ->
                        latestOnlineWatchingText = text
                        renderOnlineWatching()
                    }
                }

                launch {
                    viewModel.riskControlVVoucher.collect { vVoucher ->
                        if (vVoucher.isNullOrBlank()) return@collect
                        viewModel.consumeRiskControlVVoucher() ?: return@collect
                        AppLog.w(TAG, "risk-control v_voucher received, launching GaiaVgateActivity")
                        val intent = Intent(requireContext(), GaiaVgateActivity::class.java).apply {
                            putExtra(GaiaVgateActivity.EXTRA_V_VOUCHER, vVoucher)
                        }
                        gaiaVgateLauncher.launch(intent)
                    }
                }

                launch {
                    viewModel.riskControlTryLookBypass.collect { bypassed ->
                        if (bypassed != true) return@collect
                        if (riskControlUserHintShown.compareAndSet(false, true)) {
                            AppToast.show(requireContext(), getString(R.string.player_risk_control_hint), Toast.LENGTH_LONG)
                        }
                    }
                }

                launch {
                    viewModel.videoInfo.collect { info ->
                        latestVideoInfo = info
                        sessionCoordinator.updateVideoInfo(info)
                                resetDouyinModeIfNeeded()
                        ensureDouyinQueueStarted()
                        schedulePreloadAndHeaderRefresh()
                        updatePrimaryActionVisibility()
                        applyMusicZoneDefaultSpeedIfNeeded(info)
                    }
                }

                launch {
                    viewModel.resumeHint.collect { hint ->
                        resumeHintController.onHintChanged(hint)
                    }
                }

                launch {
                    viewModel.qualities.collect { qualities ->
                        playerView.setQualities(qualities)
                    }
                }

                launch {
                    viewModel.selectedQuality.collect { quality ->
                        quality?.let(playerView::selectQuality)
                    }
                }

                launch {
                    viewModel.audioQualities.collect { qualities ->
                        playerView.setAudiosSelect(qualities)
                    }
                }

                launch {
                    viewModel.selectedAudioQuality.collect { quality ->
                        quality?.let(playerView::selectAudio)
                    }
                }

                launch {
                    viewModel.videoCodecs.collect { codecs ->
                        playerView.setVideoCodec(codecs)
                    }
                }

                launch {
                    viewModel.selectedVideoCodec.collect { codec ->
                        codec?.let(playerView::selectVideoCodec)
                    }
                }

                launch {
                    viewModel.softwareDecoderEnabled.collect { enabled ->
                        playerView.setSoftwareDecoderEnabled(enabled)
                    }
                }

                launch {
                    viewModel.subtitles.collect { subtitles ->
                        playerView.setSubtitles(subtitles)
                        playerView.showHideSubtitleButton(subtitles.isNotEmpty())
                    }
                }

                launch {
                    viewModel.selectedSubtitleIndex.collect { index ->
                        playerView.selectSubtitle(index)
                    }
                }

                launch {
                    viewModel.currentSubtitleText.collect { subtitle ->
                        val visible = !subtitle.isNullOrBlank()
                        textSubtitle.isVisible = visible
                        textSubtitle.text = subtitle.orEmpty()
                        if (::playerSettings.isInitialized) {
                            textSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_PX, playerSettings.subtitleTextSizePx.toFloat())
                        }
                    }
                }

                launch {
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

                launch {
                    viewModel.danmaku.collect {
                        updateDanmakuSwitchVisibility()
                    }
                }

                launch {
                    viewModel.interactionModel.collect { model ->
                        if (model == null) {
                            interactionView.hideAll()
                        } else {
                            interactionView.visibility = View.VISIBLE
                            interactionView.onNodeLoaded(model)
                        }
                    }
                }

                launch {
                    viewModel.interactionHiddenVars.collect { hiddenVars ->
                        interactionView.updateVariablesDisplay(hiddenVars)
                    }
                }

                launch {
                    viewModel.videoSnapshot.collect { snapshot ->
                        playerView.setSeekPreviewSnapshot(snapshot)
                    }
                }

                launch {
                    viewModel.episodes.collect { episodes ->
                        sessionCoordinator.updateEpisodes(episodes)
                        schedulePreloadAndHeaderRefresh()
                        playerView.showHideEpisodeButton(episodes.isNotEmpty())
                        updateEpisodeNavigationVisibility()
                    }
                }

                launch {
                    viewModel.selectedEpisodeIndex.collect { index ->
                        sessionCoordinator.updateSelectedEpisodeIndex(index)
                        schedulePreloadAndHeaderRefresh()
                        updateEpisodeNavigationVisibility()
                    }
                }

                launch {
                    viewModel.relatedVideos.collect { rawRelated ->
                        val related = ContentFilter.filterVideos(requireContext(), rawRelated)
                        AppLog.i(TAG, "applyRelatedVideos raw=${rawRelated.size} filtered=${related.size}")
                        sessionCoordinator.updateRelatedVideos(related)
                        schedulePreloadAndHeaderRefresh()
                        relatedAdapter.setData(related)
                        playerView.showHideRelatedButton(related.isNotEmpty())
                    }
                }

                launch {
                    viewModel.currentPosition.collect { position ->
                        latestPlaybackPositionMs = position.coerceAtLeast(0L)
                        renderBottomProgressBar()
                    }
                }

                launch {
                    viewModel.duration.collect { duration ->
                        latestPlaybackDurationMs = duration.coerceAtLeast(0L)
                        renderBottomProgressBar()
                    }
                }

                launch {
                    viewModel.isLoading.collect { _ ->
                    }
                }

                launch {
                    viewModel.error.collect { error ->
                        if (!error.isNullOrBlank()) {
                            AppLog.e(TAG, "viewModel error: $error")
                            playerView.forceOpenShutter()
                        }
                        playerView.setCustomErrorMessage(error)
                    }
                }

                launch {
                    viewModel.sponsorSkipState.collect { state ->
                        when (state) {
                            is VideoPlayerViewModel.SponsorSkipUiState.Hidden -> {
                                // 换视频/用户手动 seek 归位时兜底恢复音量
                                restoreSponsorMuteVolumeIfNeeded()
                            }
                            is VideoPlayerViewModel.SponsorSkipUiState.ShowButton -> {}
                            is VideoPlayerViewModel.SponsorSkipUiState.AutoSkipped -> {
                                context?.let { ctx ->
                                    ctx.toast(
                                        ctx.getString(
                                            R.string.player_skip_segment_toast_format,
                                            state.segment.categoryName(ctx)
                                        )
                                    )
                                }
                                player?.seekTo(state.targetPositionMs)
                            }
                            is VideoPlayerViewModel.SponsorSkipUiState.Muted -> {
                                applySponsorMute(state.segment)
                            }
                        }
                    }
                }

                launch {
                    viewModel.sponsorSegments.collect { segments ->
                        val controller = playerView.getController()
                        controller?.setSponsorSegments(segments)
                        controller?.setSponsorDuration(viewModel.duration.value)
                        if (::slimTimelineRenderer.isInitialized) {
                            slimTimelineRenderer.setSegments(segments)
                            slimTimelineRenderer.setSponsorDuration(viewModel.duration.value)
                        }
                    }
                }
                launch {
                    viewModel.viewPoints.collect { points ->
                        applyViewPoints(points)
                    }
                }
                launch {
                    viewModel.duration.collect { _ ->
                        applyViewPoints(viewModel.viewPoints.value)
                    }
                }
                launch {
                    viewModel.duration.collect { durationMs ->
                        playerView.getController()?.setSponsorDuration(durationMs)
                        if (::slimTimelineRenderer.isInitialized) {
                            slimTimelineRenderer.setSponsorDuration(durationMs)
                        }
                    }
                }
            }
        }
    }

    private var preloadHeaderRefreshPosted = false

    private fun schedulePreloadAndHeaderRefresh() {
        if (preloadHeaderRefreshPosted) return
        preloadHeaderRefreshPosted = true
        view?.post {
            preloadHeaderRefreshPosted = false
            renderPlayerHeader()
        }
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
        activity?.let { ViewUtils.keepScreenOn(it, keepScreenOn) }
    }

    private fun recoverFromPlaybackStall(positionMs: Long, stalledMs: Long) {
        val currentPlayer = player ?: return
        // 播放中解码器停摆的表现就是掉进 BUFFERING 且时间轴不再推进（数据其实是够的），
        // 旧守卫只放行 STATE_READY，等于把这类卡死挡在自救链之外。
        val isStallableState =
            currentPlayer.playbackState == Player.STATE_READY ||
                currentPlayer.playbackState == Player.STATE_BUFFERING
        if (!isStallableState || !currentPlayer.playWhenReady) {
            return
        }
        AppLog.w(
            TAG,
            "playback stall detected: position=$positionMs, stalledMs=$stalledMs, state=${currentPlayer.playbackState.toPlaybackStateName()}, bufferedPosition=${currentPlayer.bufferedPosition}"
        )
        if (viewModel.handlePlaybackStall(positionMs, stalledMs)) {
            viewModel.setLoading(true)
            playerView.pauseDanmaku()
            progressCoordinator.restart()
            // 停摆重建同样清网络窗口：解码停摆掉 BUFFERING 也被网络监控记了事件，脏数据留着会误触发
            progressCoordinator.clearNetworkStallStats()
            return
        }
        val snapshotPosition = currentPlayer.currentPosition
        currentPlayer.seekTo(snapshotPosition.coerceAtLeast(0L))
        playerView.syncDanmakuPosition(snapshotPosition, forceSeek = true)
        progressCoordinator.restart()
    }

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
            AppToast.show(requireContext(), getString(R.string.player_frame_stall_give_up))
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
            AppToast.show(requireContext(), getString(R.string.player_frame_stall_recovering))
        }
    }

    /**
     * 网络性卡顿救援入口（issue#114）：高频短 rebuffer 循环 / 长时间 BUFFERING 无恢复。
     * 与 [recoverFromPlaybackStall] 的分工：那条链管画面停摆（含 seek nudge 兜底），
     * 本链管网络断粮——只换 CDN 不降画质（用户约束），未接管时不做 seek nudge
     * （网络型卡顿 seek 无益，白闪一次加载圈）。
     */
    private fun recoverFromNetworkStall(positionMs: Long, stalledMs: Long) {
        val currentPlayer = player ?: return
        if (!currentPlayer.playWhenReady) {
            return
        }
        AppLog.w(
            TAG,
            "network stall detected: position=$positionMs, stalledMs=$stalledMs, " +
                "state=${currentPlayer.playbackState.toPlaybackStateName()}, " +
                "bufferedPosition=${currentPlayer.bufferedPosition}, isLoading=${currentPlayer.isLoading}"
        )
        if (viewModel.handleNetworkStall(positionMs, stalledMs)) {
            viewModel.setLoading(true)
            playerView.pauseDanmaku()
            progressCoordinator.restart()
            progressCoordinator.clearNetworkStallStats()
        }
    }

    private fun Int.toPlaybackStateName(): String {
        return when (this) {
            Player.STATE_IDLE -> "IDLE"
            Player.STATE_BUFFERING -> "BUFFERING"
            Player.STATE_READY -> "READY"
            Player.STATE_ENDED -> "ENDED"
            else -> "UNKNOWN($this)"
        }
    }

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
        updateEpisodeNavigationVisibility()
        updateDanmakuSwitchVisibility()
        updatePlaySpeedButtonVisibility()
        renderControllerChrome()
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

            ::playerSettings.isInitialized && playerSettings.showBottomProgressBar -> R.dimen.px80
            else -> R.dimen.px60
        }
        (textSubtitle.layoutParams as? FrameLayout.LayoutParams)?.let { params ->
            val targetMargin = resources.getDimensionPixelSize(subtitleBottomMarginRes)
            if (params.bottomMargin != targetMargin) {
                params.bottomMargin = targetMargin
                textSubtitle.layoutParams = params
            }
        }
        renderBottomProgressBar()
        renderOnlineWatching()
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
        // 有常驻细进度条时抬到进度条上方一点点；无进度条时贴底（对齐官方无条时的高度）。
        val slimBarVisible = ::bottomProgressBar.isInitialized && bottomProgressBar.isVisible
        val marginRes = if (slimBarVisible) R.dimen.px7 else R.dimen.px3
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
        // 章节分段条接管：控制栏隐藏且有章节时显示，抑制常驻细进度条（互斥）
        val chapterBarActive = ::chapterSegmentBar.isInitialized &&
            chapterSegmentBar.hasSegments() &&
            latestControllerVisibility == View.GONE
        if (chapterBarActive) {
            slimTimelineRenderer.hide()
            chapterSegmentBar.isVisible = true
            chapterSegmentBar.setProgress(latestPlaybackPositionMs, latestPlaybackDurationMs)
            return
        }
        if (::chapterSegmentBar.isInitialized) {
            chapterSegmentBar.isVisible = false
        }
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

    private fun updateEpisodeNavigationVisibility() {
        val episodes = sessionCoordinator.getEpisodes()
        val showNavigation = playerSettings.showNextPrevious && episodes.size > 1
        // 显隐拆开：已是第一集/最后一集时对应按钮直接隐藏，不灰置占位（issue#128 第4条）
        val hasPrevious = showNavigation && viewModel.hasPreviousEpisode()
        val hasNext = showNavigation && viewModel.hasNextEpisode()
        playerView.showHideNextPrevious(hasPrevious, hasNext)
        playerView.setEpisodeNavigationEnabled(hasPrevious, hasNext)
    }

    private fun updateDanmakuSwitchVisibility() {
        val hasDanmaku = viewModel.danmaku.value.orEmpty().isNotEmpty()
        playerView.showHideDmSwitchButton(playerSettings.showDanmakuSwitch && hasDanmaku)
    }

    /** 播放速度按键：设置开关打开即常驻显示在控制栏。 */
    private fun updatePlaySpeedButtonVisibility() {
        if (!::playerSettings.isInitialized) return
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

    private fun updatePrimaryActionVisibility() {
        val (hasOwner, hasVideoIdentity) = PlayerScreenLogic.primaryActionFlags(latestVideoInfo?.view)
        playerView.setShowHideOwnerInfo(hasOwner)
        playerView.showHideCommentButton(hasVideoIdentity)
        playerView.showHideActionButton(hasVideoIdentity)
        playerView.showSettingButton(hasVideoIdentity)
    }

    private fun renderPlayerHeader() {
        val video = latestVideoInfo?.view ?: return
        val selectedEpisode = sessionCoordinator.getSelectedEpisode()
        playerView.setTitle(PlayerScreenLogic.buildHeaderTitle(video.title, selectedEpisode))
        playerView.setSubTitle(PlayerScreenLogic.buildHeaderMetaParts(requireContext(), video).joinToString(" · "))
    }


    private fun restartProgressUpdates() {
        progressCoordinator.restart()
    }

    private fun stopProgressUpdates() {
        progressCoordinator.stop()
        autoPlayController.cancelPendingAction(VideoPlayerAutoPlayController.CLEAR_REASON_ON_STOP)
    }

    private fun handlePlaybackEnded() {
        val plan = sessionCoordinator.buildContinuationPlan(
            afterPlayMode = playerSettings.afterPlayMode,
            exitPlayerWhenPlaybackFinished = playerSettings.exitPlayerWhenPlaybackFinished,
            hasNextEpisode = viewModel.hasNextEpisode(),
            nextEpisode = viewModel.getNextEpisode()
        )
        com.mytvb.feature.player.PlaybackCompletionDispatcher.dispatch(
            plan = plan,
            mode = playerSettings.afterPlayMode,
            // 推荐页已在显示（用户 BACK 取消连播时弹出的那页）：终结一切自动动作，
            // 治好「取消连播后播完仍重建倒计时自动切集」的既有矛盾（issue#168）
            endPanelShowing = playbackEndPanelController.isShowing(),
            play = { intent ->
                val session = viewModel.prepareContinuation(intent)
                if (session != null) {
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
                }
            },
            showRecommendations = { playbackEndPanelController.show() },
            exit = { exitPlayerHost() },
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

    private fun isVideoBlockedByMinorProtection(video: VideoModel): Boolean {
        return PlayerContentGuards.isVideoBlocked(requireContext(), video)
    }

    private fun isEpisodeBlockedByMinorProtection(episode: VideoPlayerViewModel.PlayableEpisode): Boolean {
        return PlayerContentGuards.isEpisodeBlocked(requireContext(), episode)
    }

    private fun showChooseEpisodeDialog() {
        overlayUiController.showChooseEpisodeDialog()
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
        val enabled = PlayerSettingsStore.load(requireContext()).showChapterBar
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
            renderBottomProgressBar()
        }
    }

    private fun showRelatedPanel() {
        overlayUiController.showRelatedPanel()
    }

    private fun hideContentPanel(restoreFocus: Boolean = true) {
        overlayUiController.hideContentPanel(restoreFocus)
    }

    private fun showVideoInfoDialog() {
        overlayUiController.showVideoInfoDialog()
    }

    private fun consumeLaunchContext() {
        sessionCoordinator.consumeLaunchContext(arguments) ?: return
        renderLaunchHeader()
    }

    private fun resolveLaunchContext(): PlayerLaunchContext? {
        return sessionCoordinator.resolveLaunchContext(arguments)
    }

    private fun renderLaunchHeader() {
        val video = sessionCoordinator.getLaunchVideo() ?: return
        playerView.setTitle(video.title)
        playerView.setSubTitle(
            buildList {
                video.owner?.name?.takeIf { it.isNotBlank() }?.let(::add)
                video.viewCount.takeIf { it > 0L }?.let { add(getString(R.string.player_view_count_play_format, NumberUtils.formatCount(it))) }
                val publishTime = when {
                    video.pubDate > 0L -> video.pubDate
                    video.createTime > 0L -> video.createTime
                    else -> 0L
                }
                if (publishTime > 0L) {
                    add(TimeUtils.formatTime(publishTime))
                }
            }.joinToString(" · ")
        )
    }

    private fun showPlayerActionDialog() {
        overlayUiController.showPlayerActionDialog()
    }

    private fun exitPlayerHost() {
        navigateBackFromUi(skipNextFocusRestore = activity is MainActivity)
    }

    private fun showOwnerDetailDialog() {
        overlayUiController.showOwnerDetailDialog()
    }

    private fun showCommentPanel() {
        overlayUiController.showCommentPanel()
    }

    private fun openFragmentFromPlayerHost(fragment: Fragment, tag: String) {
        val mainActivity = activity as? MainActivity
        if (mainActivity != null) {
            mainActivity.openInHostContainer(fragment)
            return
        }
        parentFragmentManager.commit {
            replace(R.id.player_container, fragment, tag)
            addToBackStack(tag)
        }
    }

    override fun onStart() {
        super.onStart()
        // 回到前台：撤掉后台播放前台服务，避免通知常驻
        PlaybackService.stop(requireContext())
        resumePlaybackIfNeeded(reason = "onStart")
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
            PlaybackSessionCoordinator.startBackgroundIfAttached(requireContext(), player)
        ) {
            // 后台播放：保持播放与音频输出，只停弹幕/进度刷新；起前台服务防止进程被回收。
            // resumePlaybackWhenStarted 置 false，回前台不再走 seek+play（会打断已在播的流）。
            resumePlaybackWhenStarted = false
        } else {
            player?.playWhenReady = false
        }
        playerView.pauseDanmaku()
        stopProgressUpdates()
        syncPlaybackEnvironment()
    }

    override fun onResume() {
        super.onResume()
        // 系统设置（字幕大小/底部进度条等）可能在播放器存活期间被修改，返回时重新加载并应用
        if (_binding != null && ::playerSettings.isInitialized) {
            playerSettings = PlayerSettingsStore.load(requireContext())
            textSubtitle.setTextSize(
                TypedValue.COMPLEX_UNIT_PX,
                playerSettings.subtitleTextSizePx.toFloat()
            )
            renderControllerChrome()
        }
    }

    override fun onDestroyView() {
        // 起播零帧模拟桩兜底清理：退出播放页防污染后续会话（仅 debug 生效，幂等）
        ZeroFrameSimStub.clear("player_page_exit")
        uiCoordinator.removeListener(coordinatorStateListener)
        playerView.removeCallbacks(resumePlaybackRunnable)
        stopProgressUpdates()
        resumeHintController.release()
        backgroundListener?.let(AppBackgroundMonitor::removeListener)
        backgroundListener = null
        player?.removeListener(playerListener)
        // playerPerfListener 此前未移除：player 是 PlayerInstancePool 的共享单例，
        // 不移除会跨 Fragment 重建累积泄漏，每次重建都叠加一份 AnalyticsListener。
        player?.removeAnalyticsListener(playerPerfListener)
        videoFrameHeartbeat.stop()
        cdnAdaptiveSchedulerHost?.stop()
        cdnAdaptiveSchedulerHost = null
        playerView.destroy()
        playerView.stopDanmaku()
        // player 归还共享池前恢复空降静音的原音量，避免静音态串到下一个会话
        restoreSponsorMuteVolumeIfNeeded()
        context?.let(PlaybackService::stop)
        PlaybackSessionCoordinator.detach(player)
        PlayerInstancePool.softDetach(player)
        lastKeepScreenOnState = false
        activity?.let { ViewUtils.keepScreenOn(it, false) }
        viewRelated.clearAnimation()
        player = null
        progressCoordinator.reset()
        _binding = null
        super.onDestroyView()
    }

    private fun capturePlaybackSnapshot(): Pair<Long, Boolean> {
        val currentPlayer = player
        val positionMs = currentPlayer?.currentPosition?.coerceAtLeast(0L)
            ?: viewModel.currentPosition.value
            ?: 0L
        val playWhenReady = currentPlayer?.playWhenReady ?: resumePlaybackWhenStarted
        return positionMs to playWhenReady
    }

    private data class StartupTrace(
        val sequence: Int,
        val startedAtMs: Long,
        var readyLogged: Boolean = false,
        var firstFrameLogged: Boolean = false
    )

    /** 追踪单次播放请求的 ExoPlayer 内部阶段耗时 */
    private var playerPerfTrace: PlayerPerfTrace? = null
    /** 丢帧累计计数器（playerPerfListener 节流汇总用，每 2s 一报） */
    private var droppedVideoFramesAccumulator: Int = 0
    private var lastDroppedFramesLogMs: Long = 0L
    private var activeStartupTraceId: String = PlaybackStartupTrace.NO_TRACE
    private var activeStartupTraceStartElapsedMs: Long = 0L
    private var activeStartupFirstFrameLogged: Boolean = false

    private data class PlayerPerfTrace(
        val prepareMs: Long,       // prepare() 被调用的时间
        var firstLoadStartedMs: Long = 0L,   // 首个媒体数据开始加载
        var firstLoadCompletedMs: Long = 0L, // 首个媒体数据加载完成
        var videoDecoderInitMs: Long = 0L,   // 视频解码器初始化完成
        var audioDecoderInitMs: Long = 0L,   // 音频解码器初始化完成
        var firstFrameMs: Long = 0L          // 首帧渲染
    )

    /** 把当前播放器挂进媒体会话（后台播放/媒体通知用）。幂等：player 未变只刷新标题。 */
    private fun attachPlaybackSession() {
        val currentPlayer = player ?: return
        if (!isAdded) return
        val view = latestVideoInfo?.view
        PlaybackSessionCoordinator.attach(
            context = requireContext(),
            player = currentPlayer,
            info = PlaybackSessionInfo(
                title = view?.title ?: getString(R.string.app_name),
                artist = view?.owner?.name.orEmpty(),
                isLive = false
            ),
            activityIntent = Intent(requireContext(), com.mytvb.ui.activity.MainActivity::class.java)
        )
    }

    private fun resumePlaybackIfNeeded(reason: String) {
        val currentPlayer = player ?: return
        if (!resumePlaybackWhenStarted) {
            return
        }
        if (currentPlayer.playbackState == Player.STATE_ENDED) {
            return
        }
        if (currentPlayer.playbackState == Player.STATE_IDLE) {
            if (currentPlayer.mediaItemCount <= 0) {
                return
            }
            currentPlayer.prepare()
        }
        currentPlayer.playWhenReady = true
        currentPlayer.play()
    }

    private fun postPlaybackProgressEvent(positionMs: Long) {
        PlayerScreenLogic.postPlaybackProgressEvent(
            appEventHub = appEventHub,
            latestView = latestVideoInfo?.view,
            sessionCoordinator = sessionCoordinator,
            positionMs = positionMs
        )
    }

    private fun syncChromeStateToCoordinator(visibility: Int) {
        PlayerScreenLogic.syncChromeStateToCoordinator(
            coordinator = uiCoordinator,
            showBottomProgressBar = playerSettings.showBottomProgressBar,
            visibility = visibility
        )
    }

    // region 抖音模式

    private fun handleDouyinNext(): Boolean {
        val currentVideo = sessionCoordinator.getCurrentVideo() ?: return false
        if (!douyinModeManager.isApplicable(currentVideo)) return false

        if (!douyinModeManager.hasList() && !douyinInitializing) {
            douyinPendingNextAfterInit = true
            startDouyinQueueInitialization(currentVideo)
            return true
        }
        if (douyinInitializing) {
            douyinPendingNextAfterInit = true
            return true
        }

        val next = douyinModeManager.next()
        if (next == null) {
            // 边界静默：画面飞出后归位即可（对齐红果/CCTV 滑动切换的到头反馈）
            playerView.cancelDouyinPageTransition()
            return true
        }
        playDouyinVideo(next, direction = 1)
        return true
    }

    private fun handleDouyinPrevious(): Boolean {
        val currentVideo = sessionCoordinator.getCurrentVideo() ?: return false
        if (!douyinModeManager.isApplicable(currentVideo)) return false

        // 抖音模式激活时，始终消费上键事件，不弹出控制器
        if (!douyinModeManager.hasList()) {
            playerView.cancelDouyinPageTransition()
            return true
        }
        val prev = douyinModeManager.previous()
        if (prev != null) {
            playDouyinVideo(prev, direction = -1)
        } else {
            playerView.cancelDouyinPageTransition()
        }
        return true
    }

    /**
     * 播放抖音模式视频
     * @param direction 1=向上滑出（下键下一个），-1=向下滑出（上键上一个），0=无动画
     */
    private fun playDouyinVideo(video: com.mytvb.model.video.VideoModel?, direction: Int = 0) {
        if (video == null) return
        if (isVideoBlockedByMinorProtection(video)) {
            requireContext().toast(getString(R.string.player_minor_protection_blocked))
            return
        }
        playerView.hideController()
        douyinInternalNavigationKey = video.douyinIdentityKey()
        sessionCoordinator.updateCurrentVideo(video)
        renderDouyinTargetHeader(video)

        val playTarget = {
            viewModel.playRelatedVideo(video, preferLastPlayTime = false)
        }

        if (direction != 0 && playerView.consumeDouyinGestureTransition()) {
            playTarget()
        } else if (direction != 0 && !douyinTransitionRunning) {
            douyinTransitionRunning = true
            val transitionStarted = playerView.startDouyinPageTransition(
                direction
            ) {
                playTarget()
                douyinTransitionRunning = false
            }
            if (!transitionStarted) {
                playTarget()
                douyinTransitionRunning = false
            }
        } else {
            playTarget()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            douyinModeManager.appendMore()
        }
    }

    private fun scheduleDouyinPreloadAfterPlaybackRequest(playbackRequest: VideoPlayerViewModel.PlaybackRequest) {
        if (!douyinModeManager.hasList()) return
        val currentVideo = sessionCoordinator.getCurrentVideo() ?: return
        if (!douyinModeManager.isApplicable(currentVideo)) return
        val requestMatchesCurrent = when {
            playbackRequest.cid > 0L && currentVideo.cid > 0L -> playbackRequest.cid == currentVideo.cid
            playbackRequest.aid != null && currentVideo.aid > 0L -> playbackRequest.aid == currentVideo.aid
            !playbackRequest.bvid.isNullOrBlank() && currentVideo.bvid.isNotBlank() -> playbackRequest.bvid == currentVideo.bvid
            else -> false
        }
        if (!requestMatchesCurrent) return
        viewLifecycleOwner.lifecycleScope.launch {
            douyinModeManager.appendMore()
            preloadNextDouyinVideo()
        }
    }

    /** 预加载抖音列表中下一个视频的 MediaSource */
    private fun preloadNextDouyinVideo() {
        val nextVideo = douyinModeManager.peekNext() ?: return
        val aid = nextVideo.aid.takeIf { it > 0 }
        val bvid = nextVideo.bvid.takeIf { it.isNotBlank() }
        val cid = nextVideo.cid
        if (cid <= 0L) return
        viewModel.preloadPlayback(
            PlaybackPreloadTarget(
                aid = aid,
                bvid = bvid,
                cid = cid,
                source = PlaybackPreloadTarget.Source.DOUYIN_MODE
            )
        )
    }

    private fun renderDouyinTargetHeader(video: com.mytvb.model.video.VideoModel) {
        playerView.setTitle(video.title)
        playerView.setSubTitle(video.authorName.takeIf { it.isNotBlank() }.orEmpty())
    }

    private fun resetDouyinModeIfNeeded() {
        val currentVideo = sessionCoordinator.getCurrentVideo()
        val currentAid = currentVideo?.aid ?: 0L
        val currentKey = currentVideo?.douyinIdentityKey().orEmpty()
        if (currentKey.isNotBlank() && currentKey == douyinInternalNavigationKey) {
            douyinSourceAid = currentAid
            douyinSourceKey = currentKey
            douyinInternalNavigationKey = ""
            return
        }
        if (currentKey.isNotBlank() && currentKey != douyinSourceKey) {
            AppLog.i(TAG, "DouyinQueue reset_external current=${currentVideo?.douyinDebugId().orEmpty()} sourceKey=$douyinSourceKey internalKey=$douyinInternalNavigationKey")
            douyinSourceAid = currentAid
            douyinSourceKey = currentKey
            douyinModeManager.reset()
            douyinInitializing = false
            douyinInternalNavigationKey = ""
            douyinPendingNextAfterInit = false
        }
    }

    private fun ensureDouyinQueueStarted() {
        val currentVideo = sessionCoordinator.getCurrentVideo() ?: return
        if (!douyinModeManager.isApplicable(currentVideo)) {
            if (douyinModeManager.hasList()) {
                AppLog.i(TAG, "DouyinQueue ensure_reset_unplayable current=${currentVideo.douyinDebugId()}")
                douyinModeManager.reset()
            }
            douyinInitializing = false
            return
        }
        if (douyinModeManager.hasList() || douyinInitializing) return

        startDouyinQueueInitialization(currentVideo)
    }

    private fun startDouyinQueueInitialization(currentVideo: com.mytvb.model.video.VideoModel) {
        if (douyinInitializing) return
        douyinInitializing = true
        viewLifecycleOwner.lifecycleScope.launch {
            douyinModeManager.initialize(currentVideo)
            douyinInitializing = false
            val latestVideo = sessionCoordinator.getCurrentVideo()
            if (!currentVideo.isSameDouyinVideo(latestVideo)) {
                AppLog.i(TAG, "DouyinQueue ensure_stale initialized=${currentVideo.douyinDebugId()} latest=${latestVideo?.douyinDebugId().orEmpty()}")
                douyinPendingNextAfterInit = false
                return@launch
            }
            if (!douyinModeManager.hasList()) {
                if (douyinPendingNextAfterInit) {
                    // 边界静默：画面归位即可，无弹跳无 Toast
                    playerView.cancelDouyinPageTransition()
                }
                douyinPendingNextAfterInit = false
                return@launch
            }

            if (douyinPendingNextAfterInit) {
                douyinPendingNextAfterInit = false
                val next = douyinModeManager.next()
                if (next == null) {
                    playerView.cancelDouyinPageTransition()
                } else {
                    playDouyinVideo(next, direction = 1)
                }
            } else {
                preloadNextDouyinVideo()
            }
        }
    }

    // endregion
}

private fun com.mytvb.model.video.VideoModel.toDouyinPreview(): DouyinModePreview {
    return DouyinModePreview(
        title = title,
        coverUrl = effectiveCoverUrl
    )
}

private fun com.mytvb.model.video.VideoModel.douyinDebugId(): String {
    return "aid=$aid,bvid=$bvid,title=${title.take(18)}"
}

private fun com.mytvb.model.video.VideoModel.douyinIdentityKey(): String {
    // 规范形身份键，与 isSameDouyinVideo 同语义（aid 优先）。不能用逐段拼接：
    // APP 端推荐流条目 bvid 有意留空（parseAppFeedItem），detail 回来后
    // mergeCurrentVideo 会把真实 bvid 修正进 currentVideo，拼接键必漂移，
    // resetDouyinModeIfNeeded 会把队列内导航误判成外部导航整队 reset，
    // 重建从 freshIdx=1 拉回同一批第 1 页 → 上下滑永远切到同一个视频（issue#164）
    return when {
        aid > 0L -> "aid:$aid"
        bvid.isNotBlank() -> "bvid:$bvid"
        playbackEpId > 0L -> "ep:$playbackEpId"
        else -> ""
    }
}

private fun com.mytvb.model.video.VideoModel.isSameDouyinVideo(other: com.mytvb.model.video.VideoModel?): Boolean {
    if (other == null) return false
    return when {
        aid > 0L && other.aid > 0L -> aid == other.aid
        bvid.isNotBlank() && other.bvid.isNotBlank() -> bvid == other.bvid
        else -> false
    }
}
