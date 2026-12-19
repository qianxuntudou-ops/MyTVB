package com.mytvb.feature.player.view

import com.mytvb.core.common.format.NumberUtils
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.graphics.Rect
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView


import androidx.annotation.OptIn
import androidx.core.view.isVisible
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.TimeBar
import com.mytvb.R
import com.mytvb.core.common.log.AppLog
import com.mytvb.feature.player.controlbar.ControlBarButton
import com.mytvb.feature.player.controlbar.PlayerWakeFocusStore

import com.mytvb.feature.player.sponsor.SponsorSegment
import com.mytvb.feature.player.viewpoint.NormalizedViewPointSegment
import com.mytvb.feature.player.viewpoint.ViewPointSegments
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.LazyThreadSafetyMode
import com.mytvb.core.ui.base.AppToast

@OptIn(UnstableApi::class)
class MyPlayerControlView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    companion object {
        const val DEFAULT_SHOW_TIMEOUT_MS = 3000
        const val DEFAULT_FAST_FORWARD_MS = 10000L
        const val DEFAULT_REWIND_MS = 10000L
        const val DEFAULT_TIME_BAR_MIN_UPDATE_INTERVAL_MS = 200
        /** BUFFERING 持续满此时长才弹 loading 转圈（对齐 blbl DEFAULT_BUFFERING_OVERLAY_SHOW_DELAY_MS） */
        private const val BUFFERING_SHOW_DELAY_MS = 1_000L
        private const val ENABLED_BUTTON_ALPHA = 1f
        private const val DISABLED_BUTTON_ALPHA = 0.3f
        private const val LIVE_UI_LOG_ENABLED = false
    }

    private val handler = Handler(Looper.getMainLooper())
    var uiCoordinator: com.mytvb.feature.player.PlaybackUiCoordinator? = null
    private val controlViewLayoutManager by lazy(LazyThreadSafetyMode.NONE) {
        MyPlayerControlViewLayoutManager(this, uiCoordinator)
    }
    
    private var player: Player? = null
    private var attachedToWindow: Boolean = false
    internal var showTimeoutMs: Int = DEFAULT_SHOW_TIMEOUT_MS
    
    private val visibilityListeners = CopyOnWriteArrayList<VisibilityListener>()
    private var onMenuShowImpl: OnMenuShowImpl? = null
    private var onDmEnableChangeImpl: OnDmEnableChangeImpl? = null
    private var onVideoSettingChangeListener: OnVideoSettingChangeListener? = null

    // Owns multi-window time-bar math so the control view can stay centered on input handling.
    private val timelineCoordinator = PlayerControlTimelineCoordinator()
    
    private val progressRunnable = object : Runnable {
        override fun run() {
            updateProgress()
            val p = player ?: return
            val state = p.playbackState
            if ((state == Player.STATE_ENDED || state == Player.STATE_IDLE) && !p.playWhenReady) {
                return // Don't reschedule when not actively playing
            }
            val delayMs = calculateProgressUpdateDelay()
            handler.postDelayed(this, delayMs)
        }
    }

    private lateinit var textTitle: TextView
    private lateinit var textSubTitle: TextView
    private lateinit var timeBar: DefaultTimeBar
    private lateinit var exoPosition: TextView
    private lateinit var exoDuration: TextView
    private lateinit var buttonPlay: ImageView
    private lateinit var buttonPrevious: ImageView
    private lateinit var buttonNext: ImageView
    private lateinit var buttonRewind: ImageView
    private lateinit var buttonFastForward: ImageView
    private lateinit var buttonDmSwitch: ImageView
    private lateinit var buttonScSwitch: ImageView
    private lateinit var buttonMirror: ImageView
    private lateinit var buttonPlaySpeed: ImageView
    private lateinit var buttonSettings: ImageView
    private lateinit var buttonChooseEpisode: ImageView
    private lateinit var buttonMore: ImageView
    private lateinit var buttonUpInfo: ImageView
    private lateinit var buttonComment: ImageView
    private lateinit var buttonSubtitle: ImageView
    private lateinit var buttonRelated: ImageView
    private lateinit var buttonRepeat: ImageView
    private lateinit var buttonLiveSettings: ImageView
    private lateinit var buttonRefresh: ImageView
    private lateinit var buttonLine: ImageView
    private lateinit var buttonClose: ImageView
    private lateinit var buttonBack: PlayerControlButton
    private lateinit var textLiveDuration: TextView
    private lateinit var loadingProgressBar: ProgressBar
    private lateinit var titleContainer: View
    private lateinit var viewChapterEntry: View
    private lateinit var textChapterName: TextView
    private lateinit var centerControls: ViewGroup
    private lateinit var bottomBar: ViewGroup

    private var dmEnabled: Boolean = true
    private var mirrorEnabled: Boolean = false
    private var ffDuration: Long = DEFAULT_FAST_FORWARD_MS
    private var isScrubbing: Boolean = false
    private var viewPointSegments: List<NormalizedViewPointSegment> = emptyList()
    private var lastChapterName: String = ""
    private var timeBarMinUpdateIntervalMs: Int = DEFAULT_TIME_BAR_MIN_UPDATE_INTERVAL_MS
    private var showMultiWindowTimeBar: Boolean = false
    private var seekPreviewListener: SeekPreviewListener? = null
    private var seekCommitListener: ((Long) -> Unit)? = null
    private var previousButtonEnabled: Boolean = true
    private var nextButtonEnabled: Boolean = true
    private var simpleKeyPressEnabled: Boolean = false
    private lateinit var focusCoordinator: PlayerControlFocusCoordinator
    private var focusTooltip: PlayerControlFocusTooltip? = null
    private var externalSeekPreviewActive: Boolean = false
    private val externalSeekPreviewFinishRunnable = Runnable {
        finishExternalSeekPreview()
    }

    interface VisibilityListener {
        fun onVisibilityChange(visibility: Int)
    }

    interface SeekPreviewListener {
        fun onSeekPreview(targetPositionMs: Long, durationMs: Long, deltaMs: Long)
    }

    private val componentListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (events.containsAny(
                    Player.EVENT_PLAY_WHEN_READY_CHANGED,
                    Player.EVENT_PLAYBACK_STATE_CHANGED
                )
            ) {
                updatePlayPauseButton()
                updateLoadingState()
            }
            if (events.containsAny(
                    Player.EVENT_PLAY_WHEN_READY_CHANGED,
                    Player.EVENT_PLAYBACK_STATE_CHANGED,
                    Player.EVENT_POSITION_DISCONTINUITY
                )
            ) {
                updateProgress()
            }
            if (events.containsAny(
                    Player.EVENT_AVAILABLE_COMMANDS_CHANGED,
                    Player.EVENT_TIMELINE_CHANGED
                )
            ) {
                updateNavigation()
            }
            if (events.contains(Player.EVENT_TIMELINE_CHANGED)) {
                updateTimeline()
            }
        }
    }

    init {
        LayoutInflater.from(context).inflate(R.layout.my_player_control_view, this, true)
        descendantFocusability = FOCUS_AFTER_DESCENDANTS
        controlViewLayoutManager.setAnimationEnabled(true)
        initViews()
        setupClickListeners()
        hideImmediately()
    }

    private fun initViews() {
        textTitle = findViewById(R.id.text_title)
        textSubTitle = findViewById(R.id.text_sub_title)
        timeBar = findViewById(R.id.exo_progress)
        exoPosition = findViewById(R.id.exo_position)
        exoDuration = findViewById(R.id.exo_duration)
        buttonPlay = findViewById(R.id.button_play)
        buttonPrevious = findViewById(R.id.button_previous)
        buttonNext = findViewById(R.id.button_next)
        buttonRewind = findViewById(R.id.button_rewind)
        buttonFastForward = findViewById(R.id.button_fast_forward)
        buttonDmSwitch = findViewById(R.id.button_dm_switch)
        buttonScSwitch = findViewById(R.id.button_sc_switch)
        buttonMirror = findViewById(R.id.button_mirror)
        buttonPlaySpeed = findViewById(R.id.button_play_speed)
        buttonSettings = findViewById(R.id.exo_settings)
        buttonChooseEpisode = findViewById(R.id.button_choose_episode)
        buttonMore = findViewById(R.id.button_more)
        buttonUpInfo = findViewById(R.id.button_up_info)
        buttonComment = findViewById(R.id.button_comment)
        buttonSubtitle = findViewById(R.id.button_subtitle)
        buttonRelated = findViewById(R.id.button_related)
        buttonRepeat = findViewById(R.id.button_repeat)
        buttonLiveSettings = findViewById(R.id.button_live_settings)
        buttonRefresh = findViewById(R.id.button_refresh)
        buttonLine = findViewById(R.id.button_line)
        buttonClose = findViewById(R.id.button_close)
        buttonBack = findViewById(R.id.button_back)
        // 返回按钮触摸点击给按压变色反馈（同设置页按钮，一次性动作需要确认点到了）
        buttonBack.touchPressFeedback = true
        textLiveDuration = findViewById(R.id.text_live_duration)
        loadingProgressBar = findViewById(R.id.loading_progress_bar)
        centerControls = findViewById(R.id.exo_center_controls)
        bottomBar = findViewById(R.id.exo_bottom_bar)
        titleContainer = findViewById(R.id.view_title)
        viewChapterEntry = findViewById(R.id.view_chapter_entry)
        textChapterName = findViewById(R.id.text_chapter_name)

        // Focus routing is kept in a dedicated coordinator so player actions stay separate.
        focusCoordinator = PlayerControlFocusCoordinator(
            buttonPlay = buttonPlay,
            buttonPrevious = buttonPrevious,
            buttonNext = buttonNext,
            buttonRewind = buttonRewind,
            buttonFastForward = buttonFastForward,
            buttonDmSwitch = buttonDmSwitch,
            buttonMirror = buttonMirror,
            buttonSettings = buttonSettings,
            buttonChooseEpisode = buttonChooseEpisode,
            buttonMore = buttonMore,
            buttonUpInfo = buttonUpInfo,
            buttonComment = buttonComment,
            buttonSubtitle = buttonSubtitle,
            buttonRelated = buttonRelated,
            buttonRepeat = buttonRepeat,
            buttonLiveSettings = buttonLiveSettings,
            buttonRefresh = buttonRefresh,
            buttonLine = buttonLine,
            buttonClose = buttonClose,
            buttonBack = buttonBack,
            buttonPlaySpeed = buttonPlaySpeed,
            timeBar = timeBar,
            bottomBar = bottomBar
        )
        // 控制条唤醒焦点落点（issue#150）：设置存按钮显示名，这里做名字→视图映射
        // （含 coordinator 未持有的 SC 开关按钮）；目标不可见由 coordinator 回落播放/暂停
        focusCoordinator.wakeFocusViewProvider = {
            PlayerWakeFocusStore.currentTarget { context.getString(it.labelRes) }
                ?.let(::viewForWakeFocusTarget)
        }
        focusCoordinator.setupFocusTracking(
            handler,
            ::isVisible,
            ::resetHideCallbacks,
            buttonPlay,
            buttonPrevious,
            buttonNext,
            buttonRewind,
            buttonFastForward,
            buttonDmSwitch,
            buttonScSwitch,
            buttonMirror,
            buttonPlaySpeed,
            buttonSettings,
            buttonChooseEpisode,
            buttonMore,
            buttonUpInfo,
            buttonComment,
            buttonSubtitle,
            buttonRelated,
            buttonRepeat,
            buttonLiveSettings,
            buttonRefresh,
            buttonLine,
            buttonClose,
            buttonBack,
            viewChapterEntry,
            timeBar
        )
        focusTooltip = PlayerControlFocusTooltip(
            host = this,
            tooltip = findViewById(R.id.text_focus_tooltip),
            buttonScope = bottomBar
        ).also { it.attach() }
        timeBar.setKeyCountIncrement(60)
        updateButtonEnabled(buttonPrevious, previousButtonEnabled)
        updateButtonEnabled(buttonNext, nextButtonEnabled)
        syncManagedButtonVisibility()
        logLiveUi("initViews: buttonRefresh id=${buttonRefresh.id} vis=${buttonRefresh.visibility}")
    }

    private fun setupClickListeners() {
        buttonPlay.setOnClickListener {
            resetHideCallbacks()
            player?.let { p -> dispatchPlayPause(p) }
        }
        
        buttonPrevious.setOnClickListener {
            resetHideCallbacks()
            onVideoSettingChangeListener?.onPrevious()
        }

        buttonNext.setOnClickListener {
            resetHideCallbacks()
            onVideoSettingChangeListener?.onNext()
        }

        buttonRewind.setOnClickListener {
            resetHideCallbacks()
            player?.let { p -> dispatchRewind(p) }
        }

        buttonFastForward.setOnClickListener {
            resetHideCallbacks()
            player?.let { p -> dispatchFastForward(p) }
        }
        
        buttonDmSwitch.setOnClickListener {
            resetHideCallbacks()
            dmEnabled = !dmEnabled
            updateDmSwitchIcon()
            onDmEnableChangeImpl?.onDmEnable(dmEnabled)
            onVideoSettingChangeListener?.onDmEnableChange(dmEnabled)
        }

        buttonScSwitch.setOnClickListener {
            resetHideCallbacks()
            scEnabled = !scEnabled
            updateScSwitchIcon()
            val label = if (scEnabled) context.getString(R.string.on) else context.getString(R.string.off)
            AppToast.show(context, "${context.getString(R.string.sc_switch)}：$label")
            onVideoSettingChangeListener?.onSuperChatSwitch(scEnabled)
        }

        buttonMirror.setOnClickListener {
            resetHideCallbacks()
            mirrorEnabled = !mirrorEnabled
            updateMirrorIcon()
            val label = if (mirrorEnabled) context.getString(R.string.on) else context.getString(R.string.off)
            AppToast.show(context, "${context.getString(R.string.screen_mirror)}：$label")
            onVideoSettingChangeListener?.onMirrorChange(mirrorEnabled)
        }

        buttonPlaySpeed.setOnClickListener {
            resetHideCallbacks()
            onVideoSettingChangeListener?.onPlaybackSpeedClick()
        }

        buttonSettings.setOnClickListener {
            resetHideCallbacks()
            onMenuShowImpl?.onShowHide(true)
        }

        buttonChooseEpisode.setOnClickListener {
            resetHideCallbacks()
            onVideoSettingChangeListener?.onChooseEpisode()
        }

        viewChapterEntry.setOnClickListener {
            resetHideCallbacks()
            onVideoSettingChangeListener?.onChapterClick()
        }

        buttonMore.setOnClickListener {
            resetHideCallbacks()
            onVideoSettingChangeListener?.onMore()
        }

        buttonUpInfo.setOnClickListener {
            resetHideCallbacks()
            onVideoSettingChangeListener?.onUpInfo()
        }
        buttonComment.setOnClickListener {
            resetHideCallbacks()
            onVideoSettingChangeListener?.onComments()
        }

        buttonSubtitle.setOnClickListener {
            resetHideCallbacks()
            onVideoSettingChangeListener?.onSubtitle()
        }

        buttonRelated.setOnClickListener {
            resetHideCallbacks()
            onVideoSettingChangeListener?.onRelated()
        }

        buttonRepeat.setOnClickListener {
            resetHideCallbacks()
            onVideoSettingChangeListener?.onRepeat()
        }

        buttonLiveSettings.setOnClickListener {
            removeHideCallbacks()
            onVideoSettingChangeListener?.onLiveSettings()
        }

        buttonLine.setOnClickListener {
            removeHideCallbacks()
            onVideoSettingChangeListener?.onLiveLineSettings()
        }

        buttonRefresh.setOnClickListener {
            resetHideCallbacks()
            onVideoSettingChangeListener?.onRefresh()
        }

        buttonClose.setOnClickListener {
            resetHideCallbacks()
            onVideoSettingChangeListener?.onClose()
        }

        buttonBack.setOnClickListener {
            resetHideCallbacks()
            onVideoSettingChangeListener?.onClose()
        }

        timeBar.addListener(object : TimeBar.OnScrubListener {
            override fun onScrubStart(timeBar: TimeBar, position: Long) {
                cancelExternalSeekPreview(resetHideCallbacks = false)
                isScrubbing = true
                removeHideCallbacks()
                exoPosition.text = NumberUtils.formatTimeMs(position)
                hideInfoOnlyLeftTimeBar()
            }

            override fun onScrubMove(timeBar: TimeBar, position: Long) {
                exoPosition.text = NumberUtils.formatTimeMs(position)
            }

            override fun onScrubStop(timeBar: TimeBar, position: Long, canceled: Boolean) {
                isScrubbing = false
                if (!canceled) {
                    player?.let { seekToTimeBarPosition(it, position) }
                }
                resetHideCallbacks()
                showInfoAfterEndFF()
            }
        })
    }

    fun setPlayer(player: Player?) {
        if (this.player === player) return
        this.player?.removeListener(componentListener)
        this.player = player
        player?.addListener(componentListener)
        updateAll()
        setRepeatMode(player?.repeatMode ?: Player.REPEAT_MODE_OFF)
    }

    fun show(focusPlayPause: Boolean = false) {
        controlViewLayoutManager.show(focusPlayPause)
    }

    fun hide() {
        focusTooltip?.hide()
        controlViewLayoutManager.hide()
    }

    fun hideImmediately() {
        focusTooltip?.hide()
        controlViewLayoutManager.hideImmediately()
    }

    fun isFullyVisible(): Boolean = controlViewLayoutManager.isFullyVisible()

    fun isScrubbingTimeBar(): Boolean = isScrubbing

    fun isTimebarFocused(): Boolean = ::timeBar.isInitialized && timeBar.hasFocus() && isFullyVisible()

    fun enterSeekProgressOnly() {
        controlViewLayoutManager.enterSeekProgressOnly()
        // 控制栏隐藏期间 progressRunnable 已停（NONE_VISIBLE 会 stopProgressUpdates），
        // timeBar 位置冻结在收起瞬间：直接显形会先画一帧旧值——本会话一次都没显示过是
        // 片头(0)，上次快进过则是上次落点，表现为「进度条的头第一帧不在真实进度」。
        // 显形后立刻按实时进度对齐；renderPosition 有 lastRenderedPositionMs 去重，
        // 位置本就正确时是 no-op，不会与随后的 seek tick 打架。
        val frozenMs = if (::timeBar.isInitialized) timeBar.currentPositionMs() else -1L
        updateProgress()
        AppLog.d(
            "SeekHead",
            "align frozen=${frozenMs}ms aligned=${timeBar.currentPositionMs()}ms real=${player?.currentPosition}ms"
        )
    }

    fun exitSeekProgressOnly() {
        controlViewLayoutManager.exitSeekProgressOnly()
    }

    fun setShowTimeoutMs(timeoutMs: Int) {
        showTimeoutMs = timeoutMs
        if (isFullyVisible()) {
            resetHideCallbacks()
        }
    }

    fun getShowTimeoutMs(): Int = showTimeoutMs

    private fun updatePlayPauseButton() {
        if (!isVisible() || !attachedToWindow) {
            return
        }
        player?.let { p ->
            if (p.isPlaying) {
                buttonPlay.setImageResource(R.drawable.ic_pause)
                buttonPlay.contentDescription = resources.getString(R.string.pause)
            } else {
                buttonPlay.setImageResource(R.drawable.ic_play)
                buttonPlay.contentDescription = resources.getString(R.string.play)
            }
        }
        focusTooltip?.refresh()
    }

    private fun updateProgress() {
        timelineCoordinator.updateProgress(
            player = player,
            isVisible = isVisible(),
            attachedToWindow = attachedToWindow,
            isScrubbing = isScrubbing || externalSeekPreviewActive,
            renderPosition = ::renderPosition,
            renderDuration = ::renderDuration,
            renderBufferedPosition = ::renderBufferedPosition,
            stopUpdates = { handler.removeCallbacks(progressRunnable) }
        )
    }

    private fun updateLoadingState() {
        val isLoading = player?.playbackState == Player.STATE_BUFFERING
        if (isLoading) {
            // blbl 同款观感（DEFAULT_BUFFERING_OVERLAY_SHOW_DELAY_MS）：
            // BUFFERING 持续满 1s 才弹转圈——seek 后几百 ms 的正常缓冲不打扰画面
            if (loadingProgressBar.visibility != VISIBLE) {
                postDelayed(loadingIndicatorCheckRunnable, BUFFERING_SHOW_DELAY_MS)
            }
        } else {
            removeCallbacks(loadingIndicatorCheckRunnable)
            if (loadingProgressBar.visibility != GONE) {
                loadingProgressBar.visibility = GONE
            }
        }
    }

    private val loadingIndicatorCheckRunnable = Runnable {
        if (player?.playbackState == Player.STATE_BUFFERING) {
            loadingProgressBar.visibility = VISIBLE
        }
    }

    private fun calculateProgressUpdateDelay(): Long {
        return timelineCoordinator.calculateProgressUpdateDelay(
            player = player,
            preferredDelayMs = timeBar.getPreferredUpdateDelay(),
            minUpdateIntervalMs = timeBarMinUpdateIntervalMs
        )
    }

    private fun updatePlaybackSpeedList() {
    }

    private fun updateTimeline() {
        timelineCoordinator.updateTimeline(
            player = player,
            showMultiWindowTimeBar = showMultiWindowTimeBar,
            renderDuration = ::renderDuration,
            updateProgress = ::updateProgress
        )
    }

    private fun renderPosition(positionMs: Long) {
        timelineCoordinator.renderPosition(positionMs) { sanitizedPositionMs ->
            exoPosition.text = NumberUtils.formatTimeMs(sanitizedPositionMs)
            timeBar.setPosition(sanitizedPositionMs)
            updateChapterName(sanitizedPositionMs)
        }
    }

    private fun renderBufferedPosition(bufferedPositionMs: Long) {
        timelineCoordinator.renderBufferedPosition(bufferedPositionMs) { sanitizedBufferedPositionMs ->
            timeBar.setBufferedPosition(sanitizedBufferedPositionMs)
        }
    }

    private fun renderDuration(durationMs: Long) {
        timelineCoordinator.renderDuration(durationMs) { sanitizedDurationMs ->
            exoDuration.text = NumberUtils.formatTimeMs(sanitizedDurationMs)
            timeBar.setDuration(sanitizedDurationMs)
        }
    }

    private fun seekToTimeBarPosition(player: Player, positionMs: Long) {
        timelineCoordinator.seekTo(player, positionMs, ::updateProgress)
        seekCommitListener?.invoke(positionMs.coerceAtLeast(0L))
    }

    fun setTitle(title: String?) {
        textTitle.text = title ?: ""
    }

    fun setSubTitle(subTitle: String?) {
        textSubTitle.text = subTitle ?: ""
    }

    fun setFfDuration(duration: Long) {
        ffDuration = duration
    }

    fun setOnSeekCommitListener(listener: ((Long) -> Unit)?) {
        seekCommitListener = listener
    }

    fun dmEnableButtonChange(enabled: Boolean) {
        dmEnabled = enabled
        updateDmSwitchIcon()
    }

    private fun updateDmSwitchIcon() {
        if (dmEnabled) {
            buttonDmSwitch.setImageResource(R.drawable.ic_dm_enable)
        } else {
            buttonDmSwitch.setImageResource(R.drawable.ic_dm_disable)
        }
    }

    fun showHideDmSwitchButton(show: Boolean) {
        setButtonVisibility(buttonDmSwitch, show)
    }

    // ---- 直播 SC（醒目留言）开关 ----

    private var scEnabled: Boolean = true

    fun scSwitchButtonChange(enabled: Boolean) {
        scEnabled = enabled
        updateScSwitchIcon()
    }

    private fun updateScSwitchIcon() {
        buttonScSwitch.setImageResource(if (scEnabled) R.drawable.ic_sc_enable else R.drawable.ic_sc_disable)
    }

    fun showHideScSwitchButton(show: Boolean) {
        setButtonVisibility(buttonScSwitch, show)
    }

    private fun updateMirrorIcon() {
        buttonMirror.setImageResource(if (mirrorEnabled) R.drawable.ic_mirror_on else R.drawable.ic_mirror_off)
    }

    fun showHideMirrorButton(show: Boolean) {
        setButtonVisibility(buttonMirror, show)
    }

    fun showHidePlaySpeedButton(show: Boolean) {
        setButtonVisibility(buttonPlaySpeed, show)
    }

    /** 上/下集按钮独立显隐：没有上一集/下一集时直接隐藏对应按钮，不灰置占位（issue#128）。 */
    fun showHideNextPrevious(previousShow: Boolean, nextShow: Boolean) {
        setButtonVisibility(buttonPrevious, previousShow)
        setButtonVisibility(buttonNext, nextShow)
        updateButtonEnabled(buttonPrevious, previousShow && previousButtonEnabled)
        updateButtonEnabled(buttonNext, nextShow && nextButtonEnabled)
    }

    fun setEpisodeNavigationEnabled(previousEnabled: Boolean, nextEnabled: Boolean) {
        previousButtonEnabled = previousEnabled
        nextButtonEnabled = nextEnabled
        updateButtonEnabled(buttonPrevious, previousEnabled)
        updateButtonEnabled(buttonNext, nextEnabled)
    }

    fun showHideFfRe(show: Boolean) {
        setButtonVisibility(buttonRewind, show)
        setButtonVisibility(buttonFastForward, show)
    }

    fun showHideEpisodeButton(show: Boolean) {
        setButtonVisibility(buttonChooseEpisode, show)
    }

    fun showHideActionButton(show: Boolean) {
        setButtonVisibility(buttonMore, show)
    }

    fun showHideRelatedButton(show: Boolean) {
        setButtonVisibility(buttonRelated, show)
    }

    fun showHideCommentButton(show: Boolean) {
        setButtonVisibility(buttonComment, show)
    }

    fun isRelatedButtonVisible(): Boolean {
        return buttonRelated.visibility == View.VISIBLE
    }

    fun onRelatedButtonClick() {
        onVideoSettingChangeListener?.onRelated()
    }

    fun showHideRepeatButton(show: Boolean) {
        setButtonVisibility(buttonRepeat, show)
    }

    fun setRepeatMode(repeatMode: Int) {
        buttonRepeat.setImageResource(
            if (repeatMode == Player.REPEAT_MODE_ONE) R.drawable.ic_loop_one_play else R.drawable.ic_order_all_play
        )
    }

    fun showHideSubtitleButton(show: Boolean) {
        setButtonVisibility(buttonSubtitle, show)
    }

    fun showHideLiveSettingButton(show: Boolean) {
        setButtonVisibility(buttonLiveSettings, show)
    }

    fun showHideRefreshButton(show: Boolean) {
        logLiveUi("showHideRefreshButton: show=$show, before vis=${buttonRefresh.visibility}")
        setButtonVisibility(buttonRefresh, show)
        logLiveUi("showHideRefreshButton: after vis=${buttonRefresh.visibility}")
    }

    fun showHideLineButton(show: Boolean) {
        setButtonVisibility(buttonLine, show)
    }

    fun showHideTimeBar(show: Boolean) {
        timeBar.visibility = if (show) VISIBLE else GONE
        logLiveUi("showHideTimeBar: show=$show vis=${timeBar.visibility}")
    }

    fun showHideTimeText(show: Boolean) {
        controlViewLayoutManager.setTimeViewVisible(show)
        logLiveUi("showHideTimeText: show=$show vis=${(exoPosition.parent as? View)?.visibility}")
    }

    fun showSettingButton(show: Boolean) {
        setButtonVisibility(buttonSettings, show)
    }

    fun setLiveDuration(text: String) {
        if (text.isNotEmpty()) {
            textLiveDuration.text = text
            textLiveDuration.visibility = VISIBLE
        } else {
            textLiveDuration.visibility = GONE
        }
    }

    fun setShowHideOwnerButton(show: Boolean) {
        setButtonVisibility(buttonUpInfo, show)
    }

    fun setOnMenuShowImpl(impl: OnMenuShowImpl?) {
        onMenuShowImpl = impl
    }

    fun setOnDmEnableChangeImpl(impl: OnDmEnableChangeImpl?) {
        onDmEnableChangeImpl = impl
    }

    fun setOnVideoSettingChangeListener(listener: OnVideoSettingChangeListener?) {
        onVideoSettingChangeListener = listener
    }

    fun clearVideoSettingChangeListener() {
        onVideoSettingChangeListener = null
    }

    fun addVisibilityListener(listener: VisibilityListener) {
        visibilityListeners.add(listener)
    }

    fun removeVisibilityListener(listener: VisibilityListener) {
        visibilityListeners.remove(listener)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        return dispatchMediaKeyEvent(event) || super.dispatchKeyEvent(event)
    }

    fun dispatchMediaKeyEvent(event: KeyEvent): Boolean {
        val p = player ?: return false
        val keyCode = event.keyCode
        if (!isHandledMediaKey(keyCode)) return false

        if (event.action != KeyEvent.ACTION_DOWN) return true

        if (keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) {
            dispatchFastForward(p)
            return true
        }

        if (keyCode == KeyEvent.KEYCODE_MEDIA_REWIND) {
            dispatchRewind(p)
            return true
        }

        if (event.repeatCount > 0) return true

        when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                p.play()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                p.pause()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> {
                dispatchPlayPause(p)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                onVideoSettingChangeListener?.onNext()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                onVideoSettingChangeListener?.onPrevious()
                return true
            }
        }
        return true
    }

    private fun dispatchPlayPause(p: Player) {
        val state = p.playbackState
        // [DEBUG] 诊断小米电视确定键播放/暂停失效问题，定位后删除
        AppLog.d("DpadCenter", "dispatchPlayPause state=$state playWhenReady=${p.playWhenReady}")
        if (state == Player.STATE_IDLE || state == Player.STATE_ENDED || !p.playWhenReady) {
            dispatchPlay(p)
        } else {
            p.pause()
        }
    }

    /**
     * 切换播放/暂停，不依赖 buttonPlay 的可见性或焦点状态。
     *
     * 背景：部分 Android 9 ROM（如小米电视）在控制器刚开始淡入、Button 尚未完成
     * 布局/获取焦点时，调用 buttonPlay.performClick() 会被框架丢弃，导致第一次
     * 按确定键只弹出播控栏却无法暂停/播放。这里直接走与 OnClickListener 完全
     * 一致的逻辑（重置隐藏定时器 + dispatchPlayPause），规避 performClick 的时序问题。
     */
    fun togglePlayPauseFromKey() {
        resetHideCallbacks()
        player?.let { p -> dispatchPlayPause(p) }
    }

    private fun dispatchFastForward(p: Player) {
        if (p.playbackState == Player.STATE_ENDED) {
            return
        }
        val duration = p.duration
        val target = p.currentPosition + ffDuration
        val targetPositionMs = if (duration != C.TIME_UNSET && duration > 0L) {
            // 上限距片尾留安全余量（同连按右键/长按 tick 各路径）：seekTo 恰好落在
            // duration 上会被 media3 立即判定播完，触发自动连播，进度条从 0 开始
            target.coerceAtMost(com.mytvb.feature.player.SeekSession.seekUpperBoundMs(duration))
        } else {
            target
        }
        p.seekTo(targetPositionMs)
        seekCommitListener?.invoke(targetPositionMs.coerceAtLeast(0L))
        beginSeekPreview(targetPositionMs.coerceAtLeast(0L))
        endSeekPreview(targetPositionMs.coerceAtLeast(0L))
    }

    private fun dispatchRewind(p: Player) {
        val target = (p.currentPosition - ffDuration).coerceAtLeast(0L)
        p.seekTo(target)
        seekCommitListener?.invoke(target)
        beginSeekPreview(target)
        endSeekPreview(target)
    }

    private fun dispatchPlay(p: Player) {
        val state = p.playbackState
        if (state == Player.STATE_IDLE) {
            p.prepare()
        } else if (state == Player.STATE_ENDED) {
            p.seekTo(p.currentMediaItemIndex, androidx.media3.common.C.TIME_UNSET)
            seekCommitListener?.invoke(0L)
        }
        p.play()
    }

    private fun isHandledMediaKey(keyCode: Int): Boolean {
        return keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD ||
            keyCode == KeyEvent.KEYCODE_MEDIA_REWIND ||
            keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
            keyCode == KeyEvent.KEYCODE_HEADSETHOOK ||
            keyCode == KeyEvent.KEYCODE_MEDIA_PLAY ||
            keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE ||
            keyCode == KeyEvent.KEYCODE_MEDIA_NEXT ||
            keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS
    }

    fun handleDpadWhenSuperNotHandled(event: KeyEvent): Boolean {
        if (simpleKeyPressEnabled) return false
        val focused = findFocus()
        return focusCoordinator.handleDpadWhenSuperNotHandled(event, focused)
    }

    fun setSimpleKeyPressEnabled(enabled: Boolean) {
        simpleKeyPressEnabled = enabled
    }

    fun focusButtonByKeyDown(event: KeyEvent) {
        // [DEBUG] 诊断小米电视确定键播放/暂停失效问题，定位后删除
        AppLog.d("DpadCenter", "focusButtonByKeyDown code=${event.keyCode} action=${event.action} btnPlayVis=${buttonPlay.visibility == VISIBLE}")
        focusCoordinator.focusButtonByKeyDown(
            event = event,
            onPlayPauseClick = {
                AppLog.d("DpadCenter", "onPlayPauseClick -> performClick")
                buttonPlay.performClick()
            },
            onRewind = { player?.let { dispatchRewind(it) } },
            onFastForward = { player?.let { dispatchFastForward(it) } }
        )
    }

    fun requestPlayPauseFocus() {
        focusCoordinator.requestPlayPauseFocus()
    }

    /** 唤醒落点按钮（issue#150）→ 控制栏视图；覆盖 [ControlBarButton] 全部枚举项。 */
    private fun viewForWakeFocusTarget(button: ControlBarButton): View? = when (button) {
        ControlBarButton.PREVIOUS -> buttonPrevious
        ControlBarButton.PLAY -> buttonPlay
        ControlBarButton.NEXT -> buttonNext
        ControlBarButton.MORE -> buttonMore
        ControlBarButton.COMMENT -> buttonComment
        ControlBarButton.DANMAKU -> buttonDmSwitch
        ControlBarButton.SUBTITLE -> buttonSubtitle
        ControlBarButton.SPEED -> buttonPlaySpeed
        ControlBarButton.EPISODE -> buttonChooseEpisode
        ControlBarButton.UP_INFO -> buttonUpInfo
        ControlBarButton.RELATED -> buttonRelated
        ControlBarButton.REPEAT -> buttonRepeat
        ControlBarButton.SETTINGS -> buttonSettings
        ControlBarButton.REFRESH -> buttonRefresh
        ControlBarButton.REWIND -> buttonRewind
        ControlBarButton.FORWARD -> buttonFastForward
        ControlBarButton.SC_SWITCH -> buttonScSwitch
        ControlBarButton.MIRROR -> buttonMirror
        ControlBarButton.LIVE_SETTINGS -> buttonLiveSettings
        ControlBarButton.CLOSE -> buttonClose
    }

    fun requestSettingButtonFocus() {
        focusCoordinator.requestSettingButtonFocus()
    }

    fun requestRelatedButtonFocus() {
        focusCoordinator.requestRelatedButtonFocus()
    }

    fun requestEpisodeButtonFocus() {
        focusCoordinator.requestEpisodeButtonFocus()
    }

    fun isChapterEntryVisible(): Boolean = viewChapterEntry.isVisible

    fun requestChapterEntryFocus() {
        if (viewChapterEntry.isVisible) {
            viewChapterEntry.requestFocus()
        }
    }

    fun requestMoreButtonFocus() {
        focusCoordinator.requestMoreButtonFocus()
    }

    fun requestOwnerButtonFocus() {
        focusCoordinator.requestOwnerButtonFocus()
    }

    fun requestCommentButtonFocus() {
        focusCoordinator.requestCommentButtonFocus()
    }

    fun requestSubtitleButtonFocus() {
        focusCoordinator.requestSubtitleButtonFocus()
    }

    fun rememberCurrentFocusTarget() {
        focusCoordinator.rememberCurrentFocusTarget()
    }

    fun rememberPlaySpeedTarget() {
        focusCoordinator.rememberPlaySpeedTarget()
    }

    fun restoreRememberedFocus() {
        focusCoordinator.restoreRememberedFocus()
    }

    fun requestTimeBarFocus() {
        focusCoordinator.requestTimeBarFocus()
    }

    /** 进度条 track 在窗口坐标系下的矩形；timeBar 未初始化/未附着时返回 false。 */
    fun getTimeBarTrackBounds(out: Rect): Boolean {
        if (!::timeBar.isInitialized) return false
        if (!timeBar.isAttachedToWindow || timeBar.width <= 0) return false
        val loc = IntArray(2)
        timeBar.getLocationInWindow(loc)
        out.set(loc[0], loc[1], loc[0] + timeBar.width, loc[1] + timeBar.height)
        return true
    }

    fun beginSeekPreview(positionMs: Long) {
        removeCallbacks(externalSeekPreviewFinishRunnable)
        if (!externalSeekPreviewActive) {
            externalSeekPreviewActive = true
            removeHideCallbacks()
            hideInfoOnlyLeftTimeBar()
        }
        renderPosition(positionMs)
    }

    fun endSeekPreview(positionMs: Long, delayMs: Long = 650L) {
        if (!externalSeekPreviewActive) {
            return
        }
        renderPosition(positionMs)
        removeCallbacks(externalSeekPreviewFinishRunnable)
        postDelayed(externalSeekPreviewFinishRunnable, delayMs)
    }

    fun cancelSeekPreview() {
        cancelExternalSeekPreview(resetHideCallbacks = true)
    }

    /**
     * 瞬时进度条模式的松手收尾：结束预览但**不**恢复标题/按钮排
     * （cancelSeekPreview 的 showInfoAfterEndFF 会把信息层闪出来），
     * 进度条+时间停留后动画淡出；淡出不可用时立即收起。
     */
    fun finishSeekPreviewProgressOnly() {
        removeCallbacks(externalSeekPreviewFinishRunnable)
        // externalSeekPreviewActive 为 false 不代表无需收尾：长按期间换线（duration 归 0）
        // 会让所有 tick 早退、一次 beginSeekPreview 都没发生，但 progress-only 已经进入
        // ——此时同样要收尾，否则进度条永久停留（v2.1.13 进度条卡住第二路径）
        if (!externalSeekPreviewActive && !controlViewLayoutManager.isProgressOnlyVisible()) return
        externalSeekPreviewActive = false
        if (!controlViewLayoutManager.scheduleProgressOnlyFadeOutIfApplicable()) {
            exitSeekProgressOnly()
        }
    }

    fun isTouchWithinInteractiveArea(x: Float, y: Float): Boolean {
        return isPointInsideView(centerControls, x, y) ||
            isPointInsideView(bottomBar, x, y) ||
            isPointInsideView(titleContainer, x, y)
    }

    fun previewSeek(targetPositionMs: Long, durationMs: Long, deltaMs: Long) {
        seekPreviewListener?.onSeekPreview(targetPositionMs, durationMs, deltaMs)
        beginSeekPreview(targetPositionMs)
    }

    private fun setButtonVisibility(button: View, show: Boolean) {
        if (controlViewLayoutManager.getShowButton(button) == show) {
            logLiveUi("setButtonVisibility: skip ${button.transitionName} show=$show (already set)")
            return
        }
        logLiveUi("setButtonVisibility: ${button.transitionName} show=$show")
        val needsFocusFallback = !show && button.isFocused
        controlViewLayoutManager.setShowButton(button, show)
        if (needsFocusFallback && isVisible()) {
            post { requestPlayPauseFocus() }
        }
    }

    private fun logLiveUi(message: String) {
        if (LIVE_UI_LOG_ENABLED) {
            AppLog.d("LiveUI", message)
        }
    }

    private fun syncManagedButtonVisibility() {
        listOf(
            buttonPlay,
            buttonPrevious,
            buttonNext,
            buttonRewind,
            buttonFastForward,
            buttonDmSwitch,
            buttonScSwitch,
            buttonMirror,
            buttonPlaySpeed,
            buttonSettings,
            buttonChooseEpisode,
            buttonMore,
            buttonUpInfo,
            buttonComment,
            buttonSubtitle,
            buttonRelated,
            buttonRepeat,
            buttonLiveSettings,
            buttonRefresh,
            buttonLine,
            buttonClose
        ).forEach { button ->
            controlViewLayoutManager.setShowButton(button, button.visibility == VISIBLE)
        }
    }

    private fun updateButtonEnabled(button: View, enabled: Boolean) {
        button.isEnabled = enabled
        button.alpha = if (enabled) ENABLED_BUTTON_ALPHA else DISABLED_BUTTON_ALPHA
        if (!enabled && button.isFocused && isVisible()) {
            post { requestPlayPauseFocus() }
        }
    }

    private fun cancelExternalSeekPreview(resetHideCallbacks: Boolean) {
        if (!externalSeekPreviewActive) {
            return
        }
        removeCallbacks(externalSeekPreviewFinishRunnable)
        finishExternalSeekPreview(resetHideCallbacks)
    }

    private fun finishExternalSeekPreview(resetHideCallbacks: Boolean = true) {
        externalSeekPreviewActive = false
        showInfoAfterEndFF()
        if (resetHideCallbacks) {
            resetHideCallbacks()
        }
    }

    private fun isPointInsideView(view: View, x: Float, y: Float): Boolean {
        if (view.visibility != VISIBLE) {
            return false
        }
        val bounds = Rect()
        view.getHitRect(bounds)
        return bounds.contains(x.toInt(), y.toInt())
    }

    fun hideInfoOnlyLeftTimeBar() {
        controlViewLayoutManager.hideInfoOnlyLeftTimeBar()
    }

    fun showInfoAfterEndFF() {
        controlViewLayoutManager.showInfoAfterEndFF()
    }

    fun removeHideCallbacks() {
        controlViewLayoutManager.removeHideCallbacks()
    }

    fun resetHideCallbacks() {
        controlViewLayoutManager.resetHideCallbacks()
    }

    fun setHideCallbacksSuspended(suspended: Boolean) {
        controlViewLayoutManager.setHideCallbacksSuspended(suspended)
    }

    fun setAnimationEnabled(enabled: Boolean) {
        controlViewLayoutManager.setAnimationEnabled(enabled)
    }

    fun setProgressOnlyUiEnabled(enabled: Boolean) {
        controlViewLayoutManager.setProgressOnlyUiEnabled(enabled)
    }

    fun updateAll() {
        updatePlayPauseButton()
        updateNavigation()
        updatePlaybackSpeedList()
        updateTimeline()
        updateLoadingState()
    }

    fun setTimeBarMinUpdateInterval(intervalMs: Int) {
        timeBarMinUpdateIntervalMs = intervalMs.coerceIn(16, 1000)
    }

    fun setShowMultiWindowTimeBar(show: Boolean) {
        showMultiWindowTimeBar = show
        updateTimeline()
    }

    private fun updateNavigation() {
        if (!isVisible() || !attachedToWindow) {
            return
        }
        val p = player
        if (p == null) {
            timeBar.isEnabled = false
            return
        }
        timeBar.isEnabled = p.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
    }

    internal fun isAnyPrimaryControlFocused(): Boolean {
        return focusCoordinator.isAnyPrimaryControlFocused()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        controlViewLayoutManager.onAttachedToWindow()
        attachedToWindow = true
        updateAll()
        if (isFullyVisible()) {
            resetHideCallbacks()
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        controlViewLayoutManager.onLayout(changed, left, top, right, bottom)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        focusTooltip?.hide()
        controlViewLayoutManager.onDetachedFromWindow()
        attachedToWindow = false
        handler.removeCallbacks(progressRunnable)
        removeCallbacks(loadingIndicatorCheckRunnable)
        focusCoordinator.clearPendingFocusStabilization(handler)
        removeHideCallbacks()
    }

    internal fun startProgressUpdates() {
        handler.removeCallbacks(progressRunnable)
        handler.post(progressRunnable)
    }

    internal fun stopProgressUpdates() {
        handler.removeCallbacks(progressRunnable)
    }

    fun notifyOnVisibilityChange() {
        if (visibility != VISIBLE) focusTooltip?.hide()
        visibilityListeners.forEach { it.onVisibilityChange(visibility) }
    }

    internal fun notifyChromeState(effectiveVisibility: Int) {
        if (effectiveVisibility != VISIBLE) focusTooltip?.hide()
        visibilityListeners.forEach { it.onVisibilityChange(effectiveVisibility) }
    }

    fun isVisible(): Boolean = visibility == VISIBLE

    fun setSponsorSegments(segments: List<SponsorSegment>) {
        timeBar.setSponsorSegments(segments)
    }

    fun setSponsorDuration(durationMs: Long) {
        timeBar.setSponsorDuration(durationMs)
    }

    /** 章节（view_points）分段：驱动进度条高亮、章节条显隐与当前章节名。 */
    fun setViewPointSegments(segments: List<NormalizedViewPointSegment>) {
        viewPointSegments = segments
        timeBar.setViewPointSegments(segments)
        viewChapterEntry.isVisible = segments.isNotEmpty()
        updateChapterName(player?.currentPosition ?: 0L)
    }

    fun setViewPointDuration(durationMs: Long) {
        timeBar.setViewPointDuration(durationMs)
    }

    fun getViewPointSegments(): List<NormalizedViewPointSegment> = viewPointSegments

    private fun updateChapterName(positionMs: Long) {
        val segment = ViewPointSegments.findSegmentAt(viewPointSegments, positionMs)
        val name = segment?.content.orEmpty()
        if (lastChapterName != name) {
            lastChapterName = name
            textChapterName.text = name
        }
    }

}

