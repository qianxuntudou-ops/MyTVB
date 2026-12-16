package com.mytvb.feature.hongguo

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.media3.ui.TimeBar
import com.mytvb.R
import com.mytvb.core.common.log.AppLog
import com.mytvb.core.common.settings.AppSettingsDataStore
import com.mytvb.core.common.settings.ExitDoubleConfirm
import com.mytvb.core.ui.base.AppToast
import com.mytvb.core.ui.focus.dispatchNavKeyWithSound
import com.mytvb.core.ui.focus.playFocusNavSound
import com.mytvb.core.ui.base.UiOrientation
import com.mytvb.core.ui.base.UiScale
import com.mytvb.databinding.ActivityHongguoPlayerBinding
import com.mytvb.feature.player.PlayerInstancePool
import com.mytvb.feature.player.PlayerPlaybackPolicy
import com.mytvb.feature.player.settings.AudioBalanceSettings
import com.mytvb.feature.player.settings.PlayerSettingsStore
import com.mytvb.feature.player.session.PlaybackService
import com.mytvb.feature.player.session.PlaybackSessionCoordinator
import com.mytvb.feature.player.session.PlaybackSessionInfo
import com.mytvb.feature.player.shortcut.PlayerShortcutAction
import com.mytvb.feature.player.shortcut.PlayerShortcutKeyDispatcher
import com.mytvb.feature.player.shortcut.ShortcutSettingKeys
import com.mytvb.feature.player.shortcut.hasTextInputFocus
import com.mytvb.feature.player.shortcut.showShortcutChoiceDialog
import com.mytvb.feature.player.VideoFrameHeartbeat
import com.mytvb.feature.player.VideoFrameStallDetector
import com.mytvb.feature.player.speed.PlaybackSpeedPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 红果独立播放器（media3）：竖屏剧按比例自适应，UP/DOWN 切集，进度回写红果本地存储。
 * 与 B 站 PlayerActivity 完全隔离；加密流（CENC spade）下载整集解密后播本地缓存。
 *
 * 遥控交互对齐 B 站播放页（MyPlayerView 体系）的轻量实现：
 * - 焦点路由：控制栏显示时方向键在按钮/进度条间导航，UP 显式聚焦进度条（不走 FocusFinder）；
 *   暂停时控制栏常驻且焦点落播放/暂停按钮
 * - 快进：左右键短按累积 ±10s（450ms 无操作合并提交）、长按冻结画面 + tick 连续推进
 *   （步长按片长自适应，恒定 10s 走完全片）+ 松手立即提交；焦点在进度条时同一状态机
 * - 触摸快进（对齐 B 站双路径）：屏幕水平滑动 = 瞬时条+预览浮窗实时预览、松手提交
 *   （滑满一屏 = 100% 时长）；进度条触摸拖动走同一 seek 会话，拖动不冻结画面
 * - 快进预览图：本地解密 MP4 用 MediaMetadataRetriever 取帧，浮窗跟随进度条滑块；
 *   未加密远程直链集降级为纯时间提示
 * - OK 键分流：短按播放/暂停，长按（≥500ms）画质弹窗；控制栏隐藏态短按同时呼出控制栏
 * - 右侧竖版面板（HongguoRightPanelDialog，右缘滑入贴满高度）：画质/选集（纯数字网格）/倍速，
 *   打开即聚焦当前项、关面板焦点回来源按钮、面板期间控制栏不隐藏；倍速会话级（切集保持）
 */
class HongguoPlayerActivity : AppCompatActivity() {

    override fun attachBaseContext(newBase: Context) {
        // 不继承 BaseActivity 的独立宿主须自行钉密度：px 尺寸池按 UiScale 设计倍率渲染，
        // 缺此调用时布局按设备真实 density（如 MuMu 2.0 vs 设计 1.333）放大 1.5 倍，控制栏巨大
        UiScale.apply(newBase.resources, "hongguo_player")
        super.attachBaseContext(newBase)
    }

    private lateinit var binding: ActivityHongguoPlayerBinding
    private val repository by lazy { HongguoRepository.get(this) }
    private var player: ExoPlayer? = null
    private var progressJob: Job? = null
    private var seekPreview: HongguoSeekPreviewView? = null
    private var thumbProvider: HongguoThumbProvider? = null

    private var seriesId = ""
    private var title = ""
    private var cover = ""
    private var episodeIndex = 1
    private var episodeCount = 0
    private var resumeMs = 0L
    /** 会话级倍速（起播取设置页默认倍速；切集/切画质后由 startPlayer 重新应用）。 */
    private var speed = 1.0f
    /** 当前打开的右侧面板（画质/选集/倍速）：hideRunnable 守卫与 dismiss 回焦用。 */
    private var rightPanel: HongguoRightPanelDialog? = null
    /** 当前集视频 id（云端进度上传 item_id）。 */
    private var currentVid = ""
    /** 当前集播放信息（画质弹窗数据源：可用档位 + 正播档位）。 */
    private var currentPlay: com.mytvb.feature.hongguo.net.HongguoPlay.PlayUrl? = null
    /** 换源互斥：画质切换/切集进行中时拦截再入，防止并发起播错乱。 */
    private var switchingSource = false
    /** 直链过期自动重取配额：记录已重取过的 vid，同一集只自动重取一次——新地址仍 403/404
     *  说明不是签名过期（风控/下架等），继续重试只会打爆接口；换集后 currentVid 变化可再触发。 */
    private var urlRefreshVid = ""
    /** runtime 类错误自动重试预算（成功出流即清零，见 attachPlaybackListener 的重试块）。 */
    private var runtimeRetryCount = 0
    /** 本集是否已触发「播到一半预取下下集」：换源（切集/切画质）置回 false，见 startPositionWatcher。 */
    private var secondHalfPrefetched = false
    /** 本次播放是否已渲染首帧：换源置 false，onRenderedFirstFrame 置 true。
     *  STATE_READY 收缓冲圈必须以此为准——media3 报 READY 时画面未必已上屏
     *  （音频先就绪/首帧回调晚到），提前收圈会黑屏干等无反馈。 */
    private var firstFrameRendered = false
    /** 首帧兜底：换源后 4s 仍未收到首帧回调且已 STATE_READY 时收圈，
     *  防首帧回调因故不来（解码器/ROM 兼容性）导致缓冲圈永久转。 */
    private val firstFrameFallbackMs = 4_000L
    private val firstFrameFallbackRunnable = Runnable {
        if (!firstFrameRendered && player?.playbackState == Player.STATE_READY) {
            binding.progressBuffering.visibility = View.GONE
        }
    }
    /** 视频帧心跳：判定「位置在涨、渲染帧数不涨」的解码器停摆并触发原地重建自愈（见 onVideoFrameStall）。 */
    private val videoFrameHeartbeat = VideoFrameHeartbeat(
        onFrameStall = ::onVideoFrameStall,
        videoOutputActive = { !stallSurfaceDetached }
    )
    /** 停摆自愈期间 Surface 处于「已解绑」状态：此时帧数不涨属正常，供心跳暂停停摆检测。 */
    private var stallSurfaceDetached = false
    /** 停摆重建等待中：解绑与重绑必须隔着一条主线程消息（同消息里连做会被渲染器合并成无变化）。 */
    private var decoderRebuildPending = false
    private val decoderRebuildRunnable = Runnable {
        decoderRebuildPending = false
        val p = player ?: return@Runnable
        // 等待期间已被别处重新绑定（如回前台的恢复路径），不重复处理
        if (!stallSurfaceDetached) return@Runnable
        stallSurfaceDetached = false
        when (val surfaceView = binding.playerView.videoSurfaceView) {
            is SurfaceView -> p.setVideoSurfaceView(surfaceView)
            is TextureView -> p.setVideoTextureView(surfaceView)
            else -> Unit
        }
        if (p.playbackState == Player.STATE_READY || p.playbackState == Player.STATE_BUFFERING) {
            p.seekTo(p.currentPosition)
        }
    }
    /** 片尾不发结束事件的卡死兜底：每秒轮询判「片尾窗口内播放头静止」即已播完（见 startPositionWatcher）。 */
    private val endStallDetector = HongguoEndStallDetector()
    /** 本次 OK 键序列是否被路由接管（false = 焦点按钮自身 click，放行框架分发）。 */
    private var okKeyTaken = false
    /** 长按临时 2x 进行中（OK 长按 / 触摸长按共用；松手与生命周期兜底恢复原速）。 */
    private var holdBoostActive = false
    /** 本次 OK 键序列已进入过长按 2x：松手只恢复原速，不再当作短按（播放/暂停）。 */
    private var okHoldConsumed = false
    /** 长按 OK = 临时 2x 倍速：按住满 okLongPressMs 即提速（松手见 handleOkKeyUp；画质弹窗改走 MENU 键）。 */
    private val okHoldRunnable = Runnable {
        if (!okKeyTaken) return@Runnable // 松手前 removeCallbacks 已摘除，此为兜底（如 repeat 期间接管状态反转）
        if (player?.isPlaying != true) return@Runnable // 暂停/缓冲中不提速：松手仍按短按处理（B 站同款）
        okHoldConsumed = true
        startHoldBoost("ok")
    }

    /** 主线程单一 Handler：postDelayed/removeCallbacks 必须与发送时同实例才能移除
     * （MessageQueue.removeMessages 按 target==handler 匹配），每次临时 new 会导致
     * remove 永远无效，退出后延时消息仍钉住 Activity 造成泄漏。 */
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var controlsVisible = false
    private var hideRunnable: Runnable = Runnable { onControlsHideTick() }
    /** 切集提示停留时长：换集不弹控制栏，左下角亮「剧名 · 第N集」。 */
    private val episodeHintDurationMs = 1000L
    private val episodeHintHideRunnable = Runnable { binding.textEpisodeHint.visibility = View.GONE }

    /** 控制栏 4s 超时隐藏：暂停时常驻；右侧面板打开期间续期不隐藏。 */
    private fun onControlsHideTick() {
        // 暂停时控制栏常驻（B 站 shouldShowControllerIndefinitely：!playWhenReady 不自动隐藏）
        if (player?.isPlaying != true) return
        // 右侧面板打开期间控制栏不隐藏，关面板时 bumpControls 重排计时
        if (rightPanel?.isShowing == true) {
            mainHandler.postDelayed(hideRunnable, 500L)
            return
        }
        hideControls()
    }
    /** 双击 BACK 退出确认：与 B 站 PlayerActivity 同款（exitTime/exitInterval）。 */
    private var exitTime = 0L
    private val exitInterval = 2000L

    /** 「时间常驻显示」设置（show_always_on_clock）：开=控制栏隐藏期间右上角常驻时钟。 */
    private var alwaysOnClock = false

    // ==================== seek 状态机（对齐 MyPlayerView 双路径合并） ====================
    private val holdStartDelayMs = 400L      // 长按起步延迟（B 站 holdStartDelayMs）
    private val holdTickMs = 40L             // 长按 tick 间隔（B 站 HOLD_SCRUB_TICK_MS）
    private val holdTraverseMs = 10_000L     // 长按恒定时长走完全片（B 站 HOLD_SCRUB_TRAVERSE_MS）
    private val tapCommitDelayMs = 450L      // 短按累积合并提交延迟（B 站 tapCommitDelayMs）
    private val exitSeekUiDelayMs = 400L     // 瞬时条提交后停留时长
    private val okLongPressMs = 500L         // OK 长按临时 2x 倍速阈值（松手恢复原速）

    private var seekUiActive = false
    /** 触发会话时焦点是否在进度条（决定收尾形态：完整控制栏保持 vs 瞬时条退出） */
    private var seekFromTimebar = false
    private var holdStarted = false
    private var seekForward = true
    private var seekAnchorMs = 0L            // 会话起点位置（中央提示 delta 基准）
    private var holdTargetMs = 0L
    private var holdStartMs = 0L             // 0 = 长 tick 尚未跑过首拍（零位移窗口）
    private var tapBaseMs = 0L
    private var tapDeltaMs = 0L
    private var previewPositionMs: Long? = null
    private var lastHintSeconds = Int.MIN_VALUE
    private var holdPlaybackFrozen = false
    private var holdWasPlaying = false
    private var holdPendingRunnable: Runnable? = null
    private var holdTickRunnable: Runnable? = null
    private var tapCommitRunnable: Runnable? = null
    private var exitSeekUiRunnable: Runnable? = null

    private val trackBounds = Rect()
    private val hostLoc = IntArray(2)

    // ==================== 触摸滑动快进（对齐 B 站 handleSwipeSeekTouch） ====================
    // 构造期 base context 尚未 attach，直接 ViewConfiguration.get(this) 会 NPE，须 lazy
    private val touchSlop by lazy { ViewConfiguration.get(this).scaledTouchSlop }
    private var isSwipeSeeking = false
    private var swipeDownX = 0f
    private var swipeDownY = 0f
    private var swipeStartMs = 0L
    private var swipeTargetMs = 0L
    /** 垂直滑动切集会话（与水平 seek 互斥，按主导轴判定）：画面跟手滑出模式。 */
    private var isSwipeEpisode = false

    /** 触摸长按计时中（按下未满阈值、未挪过 touchSlop）；到点转 [touchHoldTriggered]。 */
    private var touchHoldPending = false
    /** 触摸长按已触发临时 2x：后续移动/抬指只恢复原速，不进入滑动 seek、不当单击。 */
    private var touchHoldTriggered = false
    /** 触摸长按 = 临时 2x：按住画面满 okLongPressMs 触发，抬指恢复（与长按 OK 同阈值、同恢复逻辑）。 */
    private val touchHoldRunnable = Runnable {
        if (!touchHoldPending) return@Runnable
        touchHoldPending = false
        if (player?.isPlaying != true) return@Runnable // 暂停中不提速：抬指照常当作单击
        touchHoldTriggered = true
        // 底栏压着右下角会盖住倍速角标：先收起控制栏（B 站长按加速前 hideController 同款）
        if (controlsVisible) hideControls()
        cancelRootTouch()
        startHoldBoost("touch")
    }
    /** 切集触发阈值：屏高 12%（约 130px）。 */
    private val episodeSwipeThresholdPx by lazy {
        (resources.displayMetrics.heightPixels * 0.12f).toInt().coerceAtLeast(80)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        UiOrientation.applyFromMirror(this)
        super.onCreate(savedInstanceState)
        UiScale.apply(resources, "hongguo_player/onCreate")
        binding = ActivityHongguoPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        seriesId = intent.getStringExtra(EXTRA_SERIES_ID) ?: ""
        title = intent.getStringExtra(EXTRA_TITLE) ?: ""
        cover = intent.getStringExtra(EXTRA_COVER) ?: ""
        episodeIndex = intent.getIntExtra(EXTRA_EPISODE, 1)
        episodeCount = intent.getIntExtra(EXTRA_EPISODE_COUNT, 0)
        resumeMs = intent.getLongExtra(EXTRA_RESUME_MS, 0L)
        PlayerSettingsStore.load(this).let {
            alwaysOnClock = it.showAlwaysOnClock
            speed = it.defaultPlaybackSpeed
        }
        binding.textTitle.text = getString(R.string.hongguo_player_title_episode, title, episodeIndex)
        binding.playerView.useController = false
        binding.playerView.resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
        setupSeekPreview()
        setupTimebarScrub()
        setupExit()
        // 进入播放页不显示播放 UI：先同步隐藏顶/底栏（起播也不再自动呼出）
        setControlsVisible(false)
        loadAndPlay()
    }

    /** 快进预览浮窗 + 本地取帧器（加密集有本地解密文件才有图，远程直链集降级纯时间提示）。 */
    private fun setupSeekPreview() {
        val preview = HongguoSeekPreviewView(this)
        // 竖屏剧预览窗：竖版固定尺寸（约画面 9:16），帧未就绪时降级为纯时间提示
        val widthPx = resources.getDimensionPixelSize(R.dimen.px127)
        val heightPx = resources.getDimensionPixelSize(R.dimen.px225)
        binding.root.addView(preview, FrameLayout.LayoutParams(widthPx, heightPx))
        seekPreview = preview
        thumbProvider = HongguoThumbProvider(widthPx) { _, bitmap ->
            preview.setBitmap(bitmap)
        }
    }

    /** 沉浸全屏：独立 Activity 不走 BaseActivity 全屏逻辑，状态栏须自行隐藏。 */
    private fun enterImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        UiScale.apply(resources, "hongguo_player/config")
        // 旋转后重申全屏按钮可见性/图标；控制栏在场时重排计时保持可见
        applyFullscreenButtonVisibility()
        if (controlsVisible) bumpControls()
    }

    /** 全屏按钮：仅竖屏偏好用户可见（横屏偏好恒 GONE），图标随物理横竖屏切换。 */
    private fun applyFullscreenButtonVisibility() {
        if (!UiOrientation.isPortraitMode()) {
            binding.buttonFullscreen.visibility = View.GONE
            return
        }
        binding.buttonFullscreen.visibility = View.VISIBLE
        binding.buttonFullscreen.setImageResource(
            if (UiOrientation.isPortraitScreen(resources)) R.drawable.ic_fullscreen_enter
            else R.drawable.ic_fullscreen_exit
        )
    }

    /** 竖屏↔横屏全屏切换：按当前物理形态请求反向旋转（无需状态位，onConfigurationChanged 收口 UI）。 */
    private fun toggleFullscreenOrientation() {
        bumpControls()
        requestedOrientation = if (UiOrientation.isPortraitScreen(resources)) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // 焦点恢复时系统栏可能被系统重新带出，重新压回去
        if (hasFocus) enterImmersiveFullscreen()
    }

    /** 退出按钮单击直接退出（对齐 B 站 button_back → onClose → finish）；BACK 双击确认。 */
    private fun setupExit() {
        binding.buttonExit.setOnClickListener {
            bumpControls()
            finish()
        }
        // 触屏点击画面 toggle 播放 UI（对齐 B 站点击显隐控制层；按钮自身点击被消费不冒泡）
        binding.root.setOnClickListener {
            if (seekUiActive) {
                cancelSeekSession()
                return@setOnClickListener
            }
            if (controlsVisible) hideControls() else showControls(focusPlayPause = true)
        }
        // 播放/暂停按钮（组件复用 B 站 PlayerControlButton，点击接全局按键同款逻辑）
        binding.buttonPlay.setOnClickListener { togglePlayPause() }
        // 画质/选集/倍速：各开右侧竖版面板
        binding.buttonQuality.setOnClickListener { showQualityDialog() }
        binding.buttonEpisodes.setOnClickListener { showEpisodePanel() }
        binding.buttonSpeed.setOnClickListener { showSpeedPanel() }
        // 顶栏画质文本=画质弹窗入口（触屏；遥控走 MENU 键，OK 长按已改为临时 2x 倍速）
        binding.textQuality.setOnClickListener {
            bumpControls()
            showQualityDialog()
        }
        // 全屏切换（B 站 PortraitPlayerHalfScreenController.toggleFullscreen 同款）
        binding.buttonFullscreen.setOnClickListener { toggleFullscreenOrientation() }
        applyFullscreenButtonVisibility()
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (UiOrientation.isPortraitMode() && !UiOrientation.isPortraitScreen(resources)) {
                    // 竖屏偏好用户的临时横屏全屏态：BACK 先退回竖屏（不计入双击退出确认）
                    requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    return
                }
                if (seekUiActive) {
                    // BACK 取消进行中的快进（B 站 handleBackCancelSeekKeys 同款）
                    cancelSeekSession()
                    return
                }
                if (controlsVisible) {
                    // BACK 优先收播放 UI（对齐 B 站：控制条 → 双击确认退出）
                    hideControls()
                    return
                }
                // 退出二次确认（设置默认开）：关闭后单次 BACK 直接退出
                if (!ExitDoubleConfirm.enabled() ||
                    System.currentTimeMillis() - exitTime <= exitInterval
                ) {
                    finish()
                } else {
                    exitTime = System.currentTimeMillis()
                    AppToast.show(applicationContext, R.string.activity_exit_player_hint)
                }
            }
        })
    }

    /**
     * 播放地址 → 播放源三级决策（Repository.resolvePlayableSource）：
     * 明文直链 / 预取落地的解密文件 / ClearKey DRM 直链流式（加密流不再整集等待）。
     */
    private suspend fun resolvePlayable(play: com.mytvb.feature.hongguo.net.HongguoPlay.PlayUrl): HongguoRepository.PlayableSource =
        repository.resolvePlayableSource(play)

    /** 本集画质面板（右侧竖版）：列实际下发档位（降序），当前档高亮；无档位/仅一档时提示后不弹。 */
    private fun showQualityDialog() {
        val play = currentPlay ?: return
        val options = play.availableQualities
        if (options.isEmpty() || options.size <= 1) {
            AppToast.show(this, getString(R.string.hongguo_quality_single, play.quality.ifEmpty { getString(R.string.hongguo_quality_only_one) }))
            return
        }
        val labels = options.map { "${it}P" }
        val selectedIndex = options.indexOf(play.pixels).takeIf { it >= 0 } ?: 0
        val panel = HongguoRightPanelDialog.show(
            this, getString(R.string.hongguo_quality_pick), labels, selectedIndex
        ) { index ->
            rightPanel?.dismiss()
            val target = options.getOrNull(index) ?: return@show
            if (target != play.pixels) switchQuality(target)
        }
        registerPanel(panel, binding.buttonQuality)
    }

    /** 选集面板（右侧竖版纯数字网格）：当前集高亮，点击切集（选当前集仅关面板）。 */
    private fun showEpisodePanel() {
        if (episodeCount <= 0) {
            AppToast.show(this, getString(R.string.hongguo_no_episodes))
            return
        }
        val labels = (1..episodeCount).map { it.toString() }
        // 标题带总数：面板一屏约 9 行，标出"共N集"防止误读为只有可见数量
        val panel = HongguoRightPanelDialog.show(
            this, getString(R.string.hongguo_pick_episode_title, episodeCount), labels, episodeIndex - 1, spanCount = 6
        ) { index ->
            rightPanel?.dismiss()
            val target = index + 1
            if (target != episodeIndex) switchEpisode(target)
        }
        registerPanel(panel, binding.buttonEpisodes)
    }

    /** 倍速面板（右侧竖版）：档位与 B 站同源（PlaybackSpeedPolicy），当前档高亮；选中即时生效。 */
    private fun showSpeedPanel() {
        val options = PlaybackSpeedPolicy.DEFAULT_PLAYBACK_SPEED_OPTIONS
        val arrayLabels = resources.getStringArray(R.array.exo_controls_playback_speeds)
        val labels = if (arrayLabels.size == options.size) arrayLabels.toList()
        else options.map { if (it == it.toInt().toFloat()) "${it.toInt()}x" else "${it}x" }
        val selectedIndex = options.indexOfFirst { kotlin.math.abs(it - speed) < 0.01f }
            .takeIf { it >= 0 } ?: options.indexOfFirst { it == 1.0f }.coerceAtLeast(0)
        val panel = HongguoRightPanelDialog.show(
            this, getString(R.string.playSpeed), labels, selectedIndex
        ) { index ->
            rightPanel?.dismiss()
            options.getOrNull(index)?.let { picked ->
                speed = picked
                player?.playbackParameters = PlaybackParameters(speed)
            }
        }
        registerPanel(panel, binding.buttonSpeed)
    }

    /** 面板登记：dismiss 后焦点回来源按钮 + 控制栏重置 4s 计时（面板期间 hideRunnable 守卫不隐藏）。 */
    private fun registerPanel(panel: HongguoRightPanelDialog, sourceButton: View) {
        rightPanel = panel
        panel.setOnDismissListener {
            if (rightPanel === panel) rightPanel = null
            bumpControls()
            binding.root.post { sourceButton.requestFocus() }
        }
    }

    /** 临时切画质：按目标档重新解析地址，从当前进度续播（不影响设置页默认画质）。 */
    private fun switchQuality(pixels: Int) {
        if (switchingSource || currentVid.isEmpty()) return
        switchingSource = true
        val resumePos = player?.currentPosition ?: 0L
        player?.pause()
        lifecycleScope.launch {
            try {
                // 切画质立即出圈（旧画面已定格），覆盖重解析+下载全程
                binding.progressBuffering.visibility = View.VISIBLE
                val play = resolvePlayUrl(currentVid, pixels)
                val playable = resolvePlayable(play)
                currentPlay = play
                binding.textQuality.text = play.quality.ifEmpty { play.codec }
                repository.cleanupOtherQualityCaches(play)
                resumeMs = resumePos
                bindThumbs(play)
                startPlayer(playable)
                resumeMs = 0L
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w("Hongguo", "switch quality failed", e)
                AppToast.show(this@HongguoPlayerActivity, playUrlFailureMessage(e, R.string.hongguo_quality_switch_failed))
            } finally {
                switchingSource = false
                binding.progressBuffering.visibility = View.GONE
                bumpControls()
            }
        }
    }

    /** 取播放地址（纯 Kotlin 签名+JVM okhttp 传输；WebView 通道已删——实证从未成功）。
     *  默认按设置页「红果短剧·默认画质」就近选档；临时切档时显式传 [preferredPixels]。 */
    private suspend fun resolvePlayUrl(
        vid: String,
        preferredPixels: Int = repository.defaultQualityPixels()
    ): com.mytvb.feature.hongguo.net.HongguoPlay.PlayUrl =
        repository.playUrl(vid, preferredPixels)

    /** 取址失败的用户提示:已分类的错误显示对应文案,其余沿用异常 message 或调用方给的通用文案。 */
    private fun playUrlFailureMessage(e: Throwable, fallbackRes: Int = R.string.hongguo_play_failed): String {
        return when ((e as? com.mytvb.feature.hongguo.net.HongguoPlay.PlayException)?.code) {
            com.mytvb.feature.hongguo.net.HongguoPlay.AUTH_REQUIRED -> getString(R.string.hongguo_play_auth_required)
            com.mytvb.feature.hongguo.net.HongguoPlay.CONTENT_UNAVAILABLE -> getString(R.string.hongguo_play_content_unavailable)
            com.mytvb.feature.hongguo.net.HongguoPlay.DEVICE_REJECTED -> getString(R.string.hongguo_play_device_rejected)
            else -> e.message ?: getString(fallbackRes)
        }
    }

    /** 本集官方雪碧图（big_thumbs）绑定；未下发/解码失败 = 预览降级纯时间提示。 */
    private fun bindThumbs(play: com.mytvb.feature.hongguo.net.HongguoPlay.PlayUrl) {
        thumbProvider?.bind(play.bigThumbs)
    }

    /** 起播/切集成功后预取下一集地址（含媒体头部）；下下集等播到一半再由 prefetchNextNextEpisode 预取
     *  （逐集限速，见 Repository.preloadUpcoming）。快速划走时每集少打一次取址接口，
     *  看到一半的用户总请求数不变。 */
    private fun preloadFollowingEpisodes() {
        if (seriesId.isEmpty()) return
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                val episodes = repository.detail(seriesId).episodes
                // episodeIndex 为 1-based：下一集 = drop(episodeIndex)；起播只预取下一集（含媒体头部），
                // 播到一半再预取下下集（不拉头部）
                val upcoming = episodes.drop(episodeIndex).take(1).map { it.videoId }
                if (upcoming.isNotEmpty()) repository.preloadUpcoming(upcoming)
            }
        }
    }

    /** 播到一半时预取下下集地址（不拉媒体头部——头部只对即将播放的下一集预取，逐集全拉是流量浪费）。 */
    private fun prefetchNextNextEpisode() {
        if (seriesId.isEmpty()) return
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                val episodes = repository.detail(seriesId).episodes
                // episodeIndex 为 1-based：下下集 = drop(episodeIndex + 1)
                val upcoming = episodes.drop(episodeIndex + 1).take(1).map { it.videoId }
                if (upcoming.isNotEmpty()) repository.preloadUpcoming(upcoming, withHeadPrefetch = false)
            }
        }
    }

    private fun loadAndPlay() {
        val vid = intent.getStringExtra(EXTRA_VID) ?: return
        currentVid = vid
        // 登录态心跳（30 分钟阈值内部判定，未登录空操作）
        repository.beatIfNeeded()
        switchingSource = true
        lifecycleScope.launch {
            try {
                // 进播放即出圈（B 站同款观感）：地址解析黑屏段也有加载反馈，收圈统一在 finally
                binding.progressBuffering.visibility = View.VISIBLE
                AppLog.d("Hongguo", "player load vid=$vid ep=$episodeIndex")
                val play = resolvePlayUrl(vid).also { currentPlay = it }
                // 官方行为足迹：起播 video_play 事件（官方 PLAYING 首发去重上报）
                com.mytvb.feature.hongguo.net.HongguoApplog.onVideoPlay(
                    "cold", seriesId, vid, episodeIndex
                )
                AppLog.d("Hongguo", "player got url codec=${play.codec} q=${play.quality} key=${play.contentKeyHex != null}")
                val source = resolvePlayable(play)
                binding.textQuality.text = play.quality.ifEmpty { play.codec }
                bindThumbs(play)
                startPlayer(source)
                preloadFollowingEpisodes()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w("Hongguo", "player load failed", e)
                finish()
                AppToast.show(
                    this@HongguoPlayerActivity,
                    playUrlFailureMessage(e),
                    relayOnFinish = true
                )
            } finally {
                switchingSource = false
                binding.progressBuffering.visibility = View.GONE
            }
        }
    }

    /** 当前播放源（软解密失败回落判定用）。 */
    private var activeSource: HongguoRepository.PlayableSource? = null

    /**
     * 软解密流式源（2026-11-18 P3，HGTV 同款架构，全面替代 ClearKey/MediaDrm 路线）：
     * [CencDecryptDataSource] 在 read 透传路上按 moov 加密样本区间做 AES-128-CTR 还原，
     * codec 只见明文——零设备 DRM 栈依赖。背景：荣耀/华为系 ClearKey HAL 判定商业
     * 用户后不建会话（日志实证无 getKeyRequest），MediaCodec 无 mCrypto 收加密样本
     * 必崩；MuMu 上也是靠竞态重试侥幸通过。头部缓存同层复用（moov 零网络重读）。
     */
    private fun buildSoftDecryptMediaSource(source: HongguoRepository.PlayableSource): androidx.media3.exoplayer.source.MediaSource =
        HongguoSoftDecryptSources.build(this, source)

    /** 软解密流式播放失败回落：整集下载解密再播一次（每源仅一次）。 */
    private var clearKeyFallbackTried = false
    private fun maybeFallbackFromClearKey(error: Exception): Boolean {
        val source = activeSource ?: return false
        if (source.keyHex == null) return false
        if (clearKeyFallbackTried) return false
        val play = currentPlay ?: return false
        clearKeyFallbackTried = true
        AppLog.w("Hongguo", "soft-decrypt play fail (${error.message}), fallback to full download vid=${play.vid}")
        lifecycleScope.launch {
            try {
                binding.progressBuffering.visibility = View.VISIBLE
                val uri = repository.fallbackDownload(play)
                startPlayer(HongguoRepository.PlayableSource(uri, null, null))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                finish()
                AppToast.show(
                    this@HongguoPlayerActivity,
                    e.message ?: getString(R.string.hongguo_play_failed),
                    relayOnFinish = true
                )
            } finally {
                binding.progressBuffering.visibility = View.GONE
            }
        }
        return true
    }

    /**
     * 直链过期（HTTP 403/404）自愈：重取一次播放地址并从当前位置续播，不再只报错让用户退出重进。
     * 直链带签名时效，播到中途过期是常态；只重取一次（配额见 [urlRefreshVid]）——重取后仍失败
     * 说明不是过期，走 onPlayerError 原有的软解密回落/runtime 重试/报错路径终局。
     * 流程同 [switchQuality]（记进度 → 暂停 → 重解析 → resumeMs 续播），复用 switchingSource 防再入。
     */
    private fun refreshPlayUrlAndResume(httpCode: Int) {
        if (switchingSource) return
        switchingSource = true
        val resumePos = player?.currentPosition ?: 0L
        player?.pause()
        lifecycleScope.launch {
            try {
                // 旧画面已断流，立即出圈覆盖重解析全程，收圈统一在 finally
                binding.progressBuffering.visibility = View.VISIBLE
                // 保持用户当前画质档（currentPlay 须在下方重新赋值前读取）；无档位信息时回落设置页默认画质
                val play = resolvePlayUrl(currentVid, currentPlay?.pixels?.takeIf { it > 0 } ?: repository.defaultQualityPixels())
                val playable = resolvePlayable(play)
                currentPlay = play
                binding.textQuality.text = play.quality.ifEmpty { play.codec }
                bindThumbs(play)
                resumeMs = resumePos
                startPlayer(playable)
                resumeMs = 0L
                AppLog.w("Hongguo", "url_refresh ok http=$httpCode vid=$currentVid resume=${resumePos}ms")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 不 finish()：与 403 清缓存后仅报错的现状终局一致，留在播放页提示
                AppLog.w("Hongguo", "url_refresh failed http=$httpCode", e)
                AppToast.show(this@HongguoPlayerActivity, playUrlFailureMessage(e))
            } finally {
                switchingSource = false
                binding.progressBuffering.visibility = View.GONE
            }
        }
    }

    /**
     * 播放错误详细日志（2026-11-24 排查 "Source error"）：PlaybackException 在 source /
     * 解码层抛出时 message 是通用文案（"Source error"），根因只藏在 cause 链里——此处逐层
     * 打类名+message，遇到数据源异常连 dataSpec 的位置/长度、HTTP 响应码、容器解析信息
     * 一起打：position 能直接区分「首段就挂」和「播到中途续传挂」。
     * 只走错误路径，不影响正常播放。
     */
    private fun logPlaybackError(error: androidx.media3.common.PlaybackException) {
        AppLog.w(
            "Hongguo",
            "player error detail code=0x${Integer.toHexString(error.errorCode)} " +
                "name=${error.errorCodeName} msg=${error.message} " +
                "position=${runCatching { player?.currentPosition }.getOrNull() ?: -1} " +
                "soft=${activeSource?.keyHex != null} cacheKey=${activeSource?.cacheKey.orEmpty()}"
        )
        var cause: Throwable? = error.cause
        var depth = 0
        while (cause != null && depth < 8) {
            val c = cause
            val extra = when (c) {
                is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException ->
                    " httpCode=${c.responseCode} pos=${c.dataSpec.position} len=${c.dataSpec.length}"
                is androidx.media3.datasource.HttpDataSource.HttpDataSourceException ->
                    " httpType=${c.type} pos=${c.dataSpec.position} len=${c.dataSpec.length}"
                is androidx.media3.common.ParserException -> " container"
                else -> ""
            }
            AppLog.w(
                "Hongguo",
                "player error cause[$depth] ${cause.javaClass.name}: ${cause.message}$extra"
            )
            cause = cause.cause
            depth++
        }
    }

    /** 沿 cause 链（最多 8 层）找 HTTP 响应码：PlaybackException 的根因常包在更深层
     *  （如 ExoPlaybackException → IOException → InvalidResponseCodeException），
     *  只看 error.cause 第一层会漏判，遍历写法同 [logPlaybackError]。找不到返回 null。 */
    private fun findHttpResponseCode(error: Throwable): Int? {
        var cause: Throwable? = error.cause
        var depth = 0
        while (cause != null && depth < 8) {
            if (cause is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
                return cause.responseCode
            }
            cause = cause.cause
            depth++
        }
        return null
    }

    /** player 懒加载单例（二轮，2026-11-18）：Activity 生命周期内复用——切集/切画质
     *  只 setMediaSource 换源不重建（对齐 HGTV 播放器常驻架构）。listener 只注册一次。
     *  音频焦点托管 media3：B 站等其它播放器起播抢焦点时红果自动让位暂停。 */
    /** 把当前播放器挂进媒体会话（后台播放/媒体通知用）。幂等：player 未变只刷新标题。 */
    private fun attachPlaybackSession() {
        val p = player ?: return
        PlaybackSessionCoordinator.attach(
            context = this,
            player = p,
            info = PlaybackSessionInfo(
                title = title.ifBlank { getString(R.string.app_name) },
                artist = "",
                isLive = false
            ),
            activityIntent = intent
        )
    }

    private fun obtainPlayer(): ExoPlayer {
        player?.let { return it }
        // 音量均衡档位在构建 player 前同步到全局 store（对齐 B 站 PlayerInstancePool.
        // buildPlayer）：渲染器工厂里的 VolumeBalanceAudioProcessor 每个音频块读全局
        // 档位，设置页切换即时生效，无需重建播放器。此前红果从不同步，档位恒为默认关。
        AudioBalanceSettings.level = PlayerSettingsStore.load(this).audioBalance
        val p = ExoPlayer.Builder(this)
            // 缓冲窗口对齐 BT（BT 反编译 NativePlayerActivity:17089 读设置项
            // buffer_max_sec，默认 30s，minBufferMs = maxBufferMs / 2 = 15s；
            // 起播 1.5s / 重缓冲后 2.5s）。此前这里没设 LoadControl，走 media3
            // 默认 50s~50s——红果是渐进式 MP4 单文件、码率中等，50s 前向窗口纯属
            // 白占 Java 堆（默认字节上限视频 2000 段≈128MB + 音频≈13MB，窗口越宽
            // 越容易逼近上限）。30s 在 8Mbps 下约 30MB，仍覆盖常见网络抖动。
            .setLoadControl(
                androidx.media3.exoplayer.DefaultLoadControl.Builder()
                    .setBufferDurationsMs(15_000, 30_000, 2_500, 5_000)
                    .build()
            )
            // 统一渲染器工厂（对齐 B 站三处播放器）：decoderFallback 兜底、软解开关、
            // FFmpeg 音频兜底、frameRate 超 codec 声明剥除防御（BT 对拍，issue#113）。
            // 之前裸 Builder 走 media3 默认 DefaultRenderersFactory，这些全没有。
            .setRenderersFactory(PlayerInstancePool.createRenderersFactory(this))
            .build()
            // 音频属性/焦点与拔耳机自动暂停统一走 B 站同款 PlayerPlaybackPolicy：
            // USAGE_MEDIA / CONTENT_TYPE_MOVIE / handleAudioFocus=true 与原手写等价，
            // 额外补上 setHandleAudioBecomingNoisy(true)（此前缺失，拔耳机/断蓝牙不暂停）。
            .also(PlayerPlaybackPolicy::apply)
        player = p
        binding.playerView.player = p
        attachPlaybackListener(p)
        attachPlaybackSession()
        return p
    }

    /** [revealControls]=false（默认）：进入播放/切集/切画质均保持控制栏隐藏，只有用户主动呼出才显示。
     *  加密流（keyHex/kidHex 非空）走软解密流式（DataSource 层 CTR 还原，零 DRM 依赖），
     *  失败在 [maybeFallbackFromClearKey] 回落整集下载解密重试。 */
    private fun startPlayer(source: HongguoRepository.PlayableSource, revealControls: Boolean = false, resetFallback: Boolean = true) {
        if (resetFallback) {
            clearKeyFallbackTried = false
        }
        val p = obtainPlayer()
        activeSource = source
        // 新源尚未出画面：首帧标记清零并重排兜底（4s 内无首帧回调且已 READY 则收圈）
        firstFrameRendered = false
        // 新集的「播到一半预取下下集」重新起算
        secondHalfPrefetched = false
        // 换集/换画质后片尾卡死计时重新起算（同一集只触发一次的配额也随新源重置）
        endStallDetector.reset()
        mainHandler.removeCallbacks(firstFrameFallbackRunnable)
        mainHandler.postDelayed(firstFrameFallbackRunnable, firstFrameFallbackMs)
        if (source.keyHex != null) {
            p.setMediaSource(buildSoftDecryptMediaSource(source))
        } else {
            p.setMediaItem(MediaItem.fromUri(source.uri))
        }
        p.prepare()
        if (resumeMs > 0) p.seekTo(resumeMs)
        p.playWhenReady = true
        // 切集/切画质换源后保持会话倍速（B 站换视频速度不重置）；长按 2x 按住期间换源则保持 2x（角标与实际一致）
        p.playbackParameters = PlaybackParameters(
            if (holdBoostActive) PlaybackSpeedPolicy.holdBoostSpeed(speed) else speed
        )
        startPositionWatcher()
        if (revealControls) bumpControls()
    }

    /** 播放事件监听（player 常驻后只注册一次）：状态/错误/轨道/画面尺寸联动 UI。 */
    private fun attachPlaybackListener(p: ExoPlayer) {
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                AppLog.d("Hongguo", "player state=$state")
                binding.progressBuffering.visibility = when (state) {
                    Player.STATE_BUFFERING -> View.VISIBLE
                    // READY 不直接收圈：等首帧真渲染上屏（onRenderedFirstFrame）才收，
                    // 首帧未到期间保持现状，由 firstFrameFallbackRunnable 兜底
                    Player.STATE_READY ->
                        if (firstFrameRendered) View.GONE else binding.progressBuffering.visibility
                    // IDLE/ENDED 无画面可等，直接收
                    else -> View.GONE
                }
                updatePauseBigIcon()
                if (state == Player.STATE_READY) {
                    saveProgress(p.currentPosition)
                    runtimeRetryCount = 0
                    attachPlaybackSession()
                }
                if (state == Player.STATE_ENDED) {
                    saveProgress(durationMs())
                    playNext()
                }
            }

            // 首帧真渲染上屏（同 MyPlayerView 的 Player.Listener.onRenderedFirstFrame）：
            // 标记已出画面，解除 READY 收圈的限制；仍处 BUFFERING（如 seek 后未缓冲段）
            // 时圈交由状态回调管理
            override fun onRenderedFirstFrame() {
                firstFrameRendered = true
                mainHandler.removeCallbacks(firstFrameFallbackRunnable)
                if (player?.playbackState != Player.STATE_BUFFERING) {
                    binding.progressBuffering.visibility = View.GONE
                }
                // 首帧已渲染：从这一刻起开始帧心跳（含解码器停摆检测）
                videoFrameHeartbeat.start { player }
            }

            // 暂停/恢复第一时间联动右下角大图标（isPlaying 要等状态机确认，慢半拍）
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                updatePauseBigIcon()
            }

            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                tracks.groups.forEach { g ->
                    AppLog.d("Hongguo", "track fmt=${g.getTrackFormat(0)}")
                }
            }

            // 画质对账：解码器实测分辨率，与 play picked 的接口标签/元数据对照，
            // 验证服务端 quality 标签（如 1080P）是否虚标（2026-11-15 画质核查）
            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                AppLog.d(
                    "Hongguo",
                    "decoded size ${videoSize.width}x${videoSize.height} par=${videoSize.pixelWidthHeightRatio}"
                )
            }

            // 播放/暂停按钮图标跟随真实状态（对齐 B 站 updatePlayPauseButton）
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                binding.buttonPlay.setImageResource(
                    if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play
                )
                binding.buttonPlay.contentDescription = getString(
                    if (isPlaying) R.string.pause else R.string.play
                )
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                AppLog.w("Hongguo", "player error code=0x${Integer.toHexString(error.errorCode)}", error)
                logPlaybackError(error)
                // 签名地址过期（403/404）：清三层缓存（内存地址/磁盘地址/头部），重进重试即重新解析。
                // 响应码用 findHttpResponseCode 沿 cause 链找，包在深层时 error.cause 第一层拿不到
                val respCode = findHttpResponseCode(error)
                if (respCode == 403 || respCode == 404) {
                    currentPlay?.let { repository.dropPlayUrlCache(it.vid, it.pixels) }
                }
                // 直链过期自愈：自动重取一次地址并从当前位置续播，不让用户手动退出重进。
                // 每集只重试一次（urlRefreshVid 记配额，换集后 currentVid 变化可再次触发）；
                // 重取期间仍失败走下面原有的软解密回落 / runtime 重试 / 报错路径。
                if ((respCode == 403 || respCode == 404) && currentVid.isNotEmpty() && urlRefreshVid != currentVid) {
                    urlRefreshVid = currentVid
                    AppLog.w("Hongguo", "url_refresh retry http=$respCode vid=$currentVid")
                    refreshPlayUrlAndResume(respCode)
                    return
                }
                // ClearKey 源失败先回落整集下载解密（每源一次），仍失败才报错退出
                if (maybeFallbackFromClearKey(error)) return
                // runtime 类内部错误（2026-11-28 MuMu 实证：切集瞬间 audio codec 已 Released
                // 又被 flush → ERROR_CODE_FAILED_RUNTIME_CHECK，ExoPlayer 停 IDLE 黑屏死寂且
                // 不自动恢复）：re-prepare 重建解码器重试，每集最多 2 次，仍跪才报错退出。
                // 偶发竞态，重建 codec 即愈；重试期间 STATE_BUFFERING 转圈已有 UI。
                if (error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK &&
                    runtimeRetryCount < 2
                ) {
                    runtimeRetryCount++
                    AppLog.w("Hongguo", "runtime error retry #$runtimeRetryCount re-prepare")
                    p.prepare()
                    p.play()
                    return
                }
                AppToast.show(this@HongguoPlayerActivity, getString(R.string.hongguo_play_error, error.errorCodeName))
            }
        })
    }

    // ==================== 按键路由（对齐 MyPlayerView.dispatchKeyEvent 模型） ====================

    private fun isSeekKeyCode(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (player == null) return super.dispatchKeyEvent(event)
        val keyCode = event.keyCode
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            return super.dispatchKeyEvent(event) // BACK 走 OnBackPressedCallback（Android13+ 双通道安全）
        }
        // 自定义快捷键（issue#116）：数字键等绑定候选键对本播放器无其他用途，最先消费
        // （DOWN/UP 判定短按/长按槽位）
        if (shortcutKeyDispatcher.dispatch(event)) return true
        // seek 会话激活：非 seek 键先取消会话（清 UI 不 seek），按键继续正常分发（B 站同款）
        if (seekUiActive && event.action == KeyEvent.ACTION_DOWN && !isSeekKeyCode(keyCode)) {
            cancelSeekSession()
        }
        if (seekUiActive && isSeekKeyCode(keyCode)) {
            return routeSeekKey(event)
        }
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (event.action == KeyEvent.ACTION_DOWN && routeVerticalKey(keyCode)) return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    okKeyTaken = routeOkKeyDown()
                    if (okKeyTaken) {
                        if (event.repeatCount == 0) {
                            // 长按 OK = 临时 2x：按住满 okLongPressMs 即触发（松手在 handleOkKeyUp 恢复）
                            mainHandler.removeCallbacks(okHoldRunnable)
                            okHoldConsumed = false
                            mainHandler.postDelayed(okHoldRunnable, okLongPressMs)
                        }
                        return true
                    }
                } else if (okKeyTaken) {
                    okKeyTaken = false
                    handleOkKeyUp()
                    return true
                }
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> return routeSeekKey(event)
        }
        // 未被路由接管的按键走框架默认分发:方向键移动焦点成功时播导航音(公共分发器)
        return window.dispatchNavKeyWithSound(event) { super.dispatchKeyEvent(event) }
    }

    // ==================== 自定义快捷键（issue#116）：红果支持子集 ====================

    private val shortcutKeyDispatcher = PlayerShortcutKeyDispatcher(
        isTextInputActive = { hasTextInputFocus() },
    ) { performShortcutAction(it) }

    private fun performShortcutAction(action: PlayerShortcutAction) {
        when (action) {
            PlayerShortcutAction.DEFAULT_SPEED -> showShortcutSpeedDialog()
            PlayerShortcutAction.ALWAYS_CLOCK -> {
                val enabled = !PlayerSettingsStore.load(this).showAlwaysOnClock
                appSettingsDataStore().putStringBlocking(
                    ShortcutSettingKeys.SHOW_ALWAYS_ON_CLOCK,
                    if (enabled) "开" else "关",
                )
                alwaysOnClock = enabled
                updateAlwaysClock()
                AppToast.show(this, "${getString(R.string.show_always_on_clock)}：${getString(if (enabled) R.string.on else R.string.off)}")
            }
            PlayerShortcutAction.DOUBLE_BACK_EXIT -> {
                val enabled = !ExitDoubleConfirm.enabled()
                appSettingsDataStore().putStringBlocking(
                    ExitDoubleConfirm.KEY,
                    if (enabled) "开" else "关",
                )
                AppToast.show(this, "${getString(R.string.exit_double_confirm)}：${getString(if (enabled) R.string.on else R.string.off)}")
            }
            else -> AppToast.show(this, R.string.shortcut_not_supported_here)
        }
    }

    /** 默认播放倍速：写全局设置（红果起播与 B 站共用同一键）并即时作用于当前会话。 */
    private fun showShortcutSpeedDialog() {
        val options = PlaybackSpeedPolicy.storedSpeedOptions()
        val currentIndex = options.indexOf(speed.toString()).coerceAtLeast(0)
        showShortcutChoiceDialog(this, getString(R.string.default_play_speed), options, currentIndex) { index ->
            val picked = options.getOrNull(index)?.toFloatOrNull() ?: return@showShortcutChoiceDialog
            appSettingsDataStore().putStringBlocking(ShortcutSettingKeys.DEFAULT_PLAY_SPEED, picked.toString())
            speed = picked
            player?.playbackParameters = PlaybackParameters(speed)
            AppToast.show(this, "${getString(R.string.default_play_speed)}：${speed}x")
        }
    }

    private fun appSettingsDataStore(): AppSettingsDataStore =
        org.koin.mp.KoinPlatform.getKoin().get()

    /**
     * UP/DOWN 路由。控制栏可见：UP 显式聚焦进度条（B 站对齐，不走 FocusFinder），
     * 进度条持焦时 UP 收控制栏、DOWN 回播放按钮；控制栏隐藏：UP/DOWN 切集
     * （红果语义，对应 B 站隐藏态 UP 呼选集面板）。
     */
    private fun routeVerticalKey(keyCode: Int): Boolean {
        if (controlsVisible) {
            if (binding.timeBar.hasFocus()) {
                if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                    hideControls()
                } else {
                    binding.buttonPlay.requestFocus()
                    binding.buttonPlay.playFocusNavSound(keyCode)
                }
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                binding.timeBar.requestFocus()
                binding.timeBar.playFocusNavSound(keyCode)
                return true
            }
            return false // DOWN：焦点在按钮上走默认导航
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
            if (episodeIndex > 1) switchEpisode(episodeIndex - 1)
        } else if (episodeCount == 0 || episodeIndex < episodeCount) {
            switchEpisode(episodeIndex + 1)
        }
        return true
    }

    /**
     * OK DOWN 路由。焦点在控制栏按钮上：返回 false 放行框架（按钮自身 click）。
     * 控制栏隐藏 / 进度条持焦：接管本次 OK 序列（DOWN 排长按计时，UP 分流临时倍速/短按）。
     */
    private fun routeOkKeyDown(): Boolean {
        if (controlsVisible && !binding.timeBar.hasFocus()) {
            return false // 焦点按钮自身 click（super 分发）
        }
        return true
    }

    /** 进入长按临时 2x：提速并亮右下角倍速角标（OK 长按与触摸长按共用；仅播放中生效）。 */
    private fun startHoldBoost(source: String) {
        if (holdBoostActive || player?.isPlaying != true) return
        holdBoostActive = true
        val boostSpeed = PlaybackSpeedPolicy.holdBoostSpeed(speed)
        binding.textHoldBoost.text = PlaybackSpeedPolicy.speedBadgeText(boostSpeed)
        binding.textHoldBoost.visibility = View.VISIBLE
        player?.playbackParameters = PlaybackParameters(boostSpeed)
        AppLog.d("Hongguo", "hold_boost on src=$source speed=${speed}")
    }

    /** 退出长按临时 2x：恢复原速并收起倍速角标（未在 2x 中则不动）。 */
    private fun stopHoldBoost() {
        if (!holdBoostActive) return
        holdBoostActive = false
        binding.textHoldBoost.visibility = View.GONE
        player?.playbackParameters = PlaybackParameters(speed)
        AppLog.d("Hongguo", "hold_boost off speed=${speed}")
    }

    /**
     * OK UP 分流：长按已由 okHoldRunnable 进入临时 2x 倍速 → 恢复原速（画质弹窗改走 MENU 键，
     * 见 onKeyDown）；短按隐藏态=呼出控制栏+切换播放暂停，进度条持焦=播放暂停。
     */
    private fun handleOkKeyUp() {
        mainHandler.removeCallbacks(okHoldRunnable)
        if (okHoldConsumed) {
            okHoldConsumed = false
            stopHoldBoost()
            return
        }
        if (!controlsVisible) {
            showControls(focusPlayPause = true)
            togglePlayPause()
        } else {
            togglePlayPause() // 进度条持焦：OK=播放/暂停（B 站对齐，红果无章节弹窗）
        }
    }

    /** 长按临时倍速兜底：摘除待触发的 OK 长按与触摸长按计时；已在 2x 中则恢复原速（松手/抬指事件丢失防呆）。 */
    private fun cancelOkHoldBoost() {
        mainHandler.removeCallbacks(okHoldRunnable)
        cancelTouchHold()
        stopHoldBoost()
    }

    /** LEFT/RIGHT 路由：会话中/控制栏隐藏/进度条持焦 → seek 状态机；按钮持焦 → 默认导航。 */
    private fun routeSeekKey(event: KeyEvent): Boolean {
        val forward = event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
        return if (event.action == KeyEvent.ACTION_DOWN) {
            if (seekUiActive || !controlsVisible || binding.timeBar.hasFocus()) {
                handleSeekKeyDown(forward)
                true
            } else {
                false
            }
        } else {
            if (seekUiActive) {
                handleSeekKeyUp(forward)
                true
            } else {
                false
            }
        }
    }

    // ==================== seek 状态机 ====================

    private fun handleSeekKeyDown(forward: Boolean) {
        cancelExitSeekUi()
        if (!seekUiActive) {
            seekUiActive = true
            seekFromTimebar = controlsVisible && binding.timeBar.hasFocus()
            seekForward = forward
            seekAnchorMs = player?.currentPosition ?: 0L
            enterSeekUi()
            scheduleHoldStart()
        } else if (holdStarted && seekForward != forward) {
            // 长按中换向：停 tick 重排起步延迟（B 站 SeekSession.changeDirection 同款）
            cancelHoldTick()
            seekForward = forward
            holdStartMs = 0L
            scheduleHoldStart()
        }
    }

    private fun handleSeekKeyUp(forward: Boolean) {
        if (!holdStarted || holdStartMs == 0L) {
            // 短按（含 400ms 已过但首个 40ms tick 未跑的零位移窗口，B 站同款回退短按）：
            // 累积 ±10s，450ms 无操作合并提交（连按一次跳 N×10s）
            cancelPendingHoldStart()
            cancelHoldTick()
            accumulateTap(forward)
        } else {
            // 长按松手：立即停 tick 并提交（B 站 finishHoldSeekNow：延迟提交会凭空多跳）
            commitHoldSeek()
        }
    }

    /** 起会话时若控制栏隐藏 → 瞬时条模式（只留进度条+时间，标题/按钮 INVISIBLE 不塌缩）。 */
    private fun enterSeekUi() {
        if (!seekFromTimebar) {
            binding.panelTop.visibility = View.GONE
            binding.textTitle.visibility = View.INVISIBLE
            binding.buttonPlay.visibility = View.INVISIBLE
            binding.panelBottom.visibility = View.VISIBLE
            binding.timeBar.requestFocus()
        }
        updateAlwaysClock()
    }

    private fun scheduleHoldStart() {
        cancelPendingHoldStart()
        val r = Runnable {
            holdPendingRunnable = null
            if (!seekUiActive) return@Runnable
            holdStarted = true
            beginHoldFreeze()
            startHoldTick()
        }
        holdPendingRunnable = r
        binding.root.postDelayed(r, holdStartDelayMs)
    }

    private fun startHoldTick() {
        cancelHoldTick()
        val r = object : Runnable {
            override fun run() {
                if (!holdStarted || !seekUiActive) return
                doHoldTick()
                binding.root.postDelayed(this, holdTickMs)
            }
        }
        holdTickRunnable = r
        binding.root.postDelayed(r, holdTickMs)
    }

    /** 长按 tick：步长按片长自适应（duration×tick/traverse，恒定 traverse 走完全片）。 */
    private fun doHoldTick() {
        val p = player ?: return
        val dur = p.duration.coerceAtLeast(0L)
        if (dur <= 0L) return
        if (holdStartMs == 0L) {
            holdTargetMs = p.currentPosition
            holdStartMs = SystemClock.uptimeMillis()
        }
        val dir = if (seekForward) 1L else -1L
        val step = kotlin.math.round(dur.toDouble() * holdTickMs / holdTraverseMs)
            .toLong().coerceAtLeast(1L) * dir
        holdTargetMs = (holdTargetMs + step).coerceIn(0L, seekUpperBoundMs(dur))
        renderSeekPreview(holdTargetMs, dur)
    }

    /** 短按累积 ±10s：统一进度条预览 + 浮窗 + 中央提示，450ms 无操作提交。 */
    private fun accumulateTap(forward: Boolean) {
        val p = player ?: return
        val dur = p.duration.coerceAtLeast(0L)
        if (dur <= 0L) return
        cancelTapCommit()
        if (tapDeltaMs == 0L) tapBaseMs = p.currentPosition
        tapDeltaMs += 10_000L * if (forward) 1L else -1L
        val target = (tapBaseMs + tapDeltaMs).coerceIn(0L, seekUpperBoundMs(dur))
        renderSeekPreview(target, dur)
        val r = Runnable {
            tapCommitRunnable = null
            val pp = player ?: return@Runnable
            // duration 暂不可用（切集/换流窗口期）时放弃本次提交，防 seekTo(0) 凭空跳回片头
            if (pp.duration > 0L) {
                pp.seekTo((tapBaseMs + tapDeltaMs).coerceIn(0L, seekUpperBoundMs(pp.duration)))
            }
            finishSeekUi()
        }
        tapCommitRunnable = r
        binding.root.postDelayed(r, tapCommitDelayMs)
    }

    private fun commitHoldSeek() {
        cancelHoldTick()
        cancelPendingHoldStart()
        val p = player ?: return
        endHoldFreeze()
        if (holdStartMs != 0L) p.seekTo(holdTargetMs)
        finishSeekUi()
    }

    /** 其它键（OK/UP/DOWN）打断 seek：清 UI 不 seek，解冻恢复播放（B 站同款）。 */
    private fun cancelSeekSession() {
        cancelPendingHoldStart()
        cancelHoldTick()
        cancelTapCommit()
        cancelExitSeekUi()
        endHoldFreeze()
        previewPositionMs = null
        seekUiActive = false
        holdStarted = false
        holdStartMs = 0L
        tapBaseMs = 0L
        tapDeltaMs = 0L
        val wasInstantBar = !seekFromTimebar // 瞬时条会话（控制栏隐藏态按键/触摸滑动）才立即收
        seekFromTimebar = false
        seekPreview?.hideNow()
        hideSeekHint()
        if (wasInstantBar && binding.panelBottom.visibility == View.VISIBLE) {
            exitSeekUi() // 瞬时条立即收（B 站取消路径 exitSeekProgressOnly 同款）
        }
        updateAlwaysClock()
    }

    /** 短按/长按正常提交后的收尾：预览淡出、状态复位、按触发路径决定瞬时条去留。 */
    private fun finishSeekUi() {
        previewPositionMs = null
        seekPreview?.hideAfter(500L)
        hideSeekHint()
        seekUiActive = false
        holdStarted = false
        holdStartMs = 0L
        tapBaseMs = 0L
        tapDeltaMs = 0L
        if (seekFromTimebar) {
            // 焦点在进度条路径：完整控制栏保持，进度条回真实位置（progressJob 恢复驱动）
            if (controlsVisible) binding.timeBar.requestFocus()
        } else {
            // 瞬时条路径：进度条停留片刻后整体退出回隐藏态（B 站 finishSeekPreviewProgressOnly）
            val r = Runnable {
                exitSeekUiRunnable = null
                exitSeekUi()
            }
            exitSeekUiRunnable = r
            binding.root.postDelayed(r, exitSeekUiDelayMs)
        }
        seekFromTimebar = false
        updateAlwaysClock()
    }

    /** 瞬时条退出回隐藏态：还原底栏完整元素（下次呼出无残留）。 */
    private fun exitSeekUi() {
        binding.textTitle.visibility = View.VISIBLE
        binding.buttonPlay.visibility = View.VISIBLE
        binding.panelTop.visibility = View.GONE
        binding.panelBottom.visibility = View.GONE
        controlsVisible = false
        updateAlwaysClock()
    }

    /** 长按拖动期间暂停播放器（画面定格），幂等（B 站 beginHoldPlaybackFreeze 同款）。 */
    private fun beginHoldFreeze() {
        if (holdPlaybackFrozen) return
        val p = player ?: return
        holdWasPlaying = p.playWhenReady
        holdPlaybackFrozen = true
        if (holdWasPlaying) p.pause()
    }

    /** 长按结束后恢复原播放状态；返回是否把播放从冻结暂停中恢复。 */
    private fun endHoldFreeze(): Boolean {
        if (!holdPlaybackFrozen) return false
        holdPlaybackFrozen = false
        val wasPlaying = holdWasPlaying
        holdWasPlaying = false
        if (wasPlaying) player?.play()
        return wasPlaying
    }

    // ==================== seek 预览渲染 ====================

    private fun renderSeekPreview(targetMs: Long, durationMs: Long) {
        if (durationMs <= 0L) return
        previewPositionMs = targetMs
        binding.timeBar.setPosition(targetMs)
        binding.timeBar.setDuration(durationMs)
        binding.textPosition.text = formatMs(targetMs)
        showSeekPreviewWindow(targetMs, durationMs)
        showSeekHint(targetMs - seekAnchorMs)
    }

    /** 预览浮窗定位到进度条上方并跟随预览位置；取帧器异步出图。 */
    private fun showSeekPreviewWindow(targetMs: Long, durationMs: Long) {
        val preview = seekPreview ?: return
        val timeBar = binding.timeBar
        if (!timeBar.isAttachedToWindow || timeBar.width <= 0) return
        timeBar.getLocationInWindow(hostLoc)
        trackBounds.set(hostLoc[0], hostLoc[1], hostLoc[0] + timeBar.width, hostLoc[1] + timeBar.height)
        binding.root.getLocationInWindow(hostLoc)
        trackBounds.offset(-hostLoc[0], -hostLoc[1])
        preview.show(targetMs, durationMs, trackBounds)
        thumbProvider?.request(targetMs)
    }

    /** 中央快进/快退提示：秒数变化才刷文本（长按 tick 40ms 一次不能每拍都重排）。 */
    private fun showSeekHint(deltaMs: Long) {
        val seconds = kotlin.math.abs(deltaMs / 1000L).toInt().coerceAtLeast(1)
        if (seconds == lastHintSeconds) return
        lastHintSeconds = seconds
        binding.textSeekHint.text = if (deltaMs >= 0)
            getString(R.string.hongguo_seek_forward, seconds)
        else getString(R.string.hongguo_seek_backward, seconds)
        binding.textSeekHint.visibility = View.VISIBLE
    }

    private fun hideSeekHint() {
        lastHintSeconds = Int.MIN_VALUE
        binding.textSeekHint.visibility = View.GONE
    }

    private fun cancelPendingHoldStart() {
        holdPendingRunnable?.let { binding.root.removeCallbacks(it) }
        holdPendingRunnable = null
    }

    private fun cancelHoldTick() {
        holdTickRunnable?.let { binding.root.removeCallbacks(it) }
        holdTickRunnable = null
    }

    private fun cancelTapCommit() {
        tapCommitRunnable?.let { binding.root.removeCallbacks(it) }
        tapCommitRunnable = null
    }

    private fun cancelExitSeekUi() {
        exitSeekUiRunnable?.let { binding.root.removeCallbacks(it) }
        exitSeekUiRunnable = null
    }

    private fun seekUpperBoundMs(durationMs: Long): Long =
        (durationMs - 1_000L).coerceAtLeast(0L) // 距片尾留余量防误触连播（B 站 SEEK_END_GUARD_MS）

    /** 播放/暂停切换（按钮与遥控 OK 键共用）。暂停时控制栏常驻（hideRunnable 守卫）。 */
    private fun togglePlayPause() {
        player?.let {
            val willPause = it.isPlaying
            if (willPause) it.pause() else it.play()
            // 变暂停即把焦点收到播放键：暂停后控制栏常驻，播放键是常驻控制栏的操作起点
            //（覆盖 OK 隐藏态呼出/进度条持焦/按钮 click 全部暂停路径；恢复播放不抢焦点）
            if (willPause && binding.buttonPlay.visibility == View.VISIBLE) {
                binding.buttonPlay.requestFocus()
            }
        }
        bumpControls()
    }

    private fun startPositionWatcher() {
        progressJob?.cancel()
        progressJob = lifecycleScope.launch {
            while (true) {
                delay(1000)
                player?.let { p ->
                    val dur = p.duration.coerceAtLeast(0)
                    binding.textDuration.text = formatMs(dur)
                    binding.timeBar.setDuration(dur)
                    val preview = previewPositionMs
                    if (preview != null) {
                        // seek 预览期间进度条由预览位置驱动，真实位置不覆盖
                        binding.timeBar.setPosition(preview)
                    } else {
                        binding.textPosition.text = formatMs(p.currentPosition)
                        binding.timeBar.setPosition(p.currentPosition)
                        saveProgress(p.currentPosition)
                    }
                    // 播到一半时预取下下集地址（每轮都判，与 seek 预览分支无关；本集只触发一次）
                    if (!secondHalfPrefetched && dur > 0L && p.currentPosition * 2 >= dur) {
                        secondHalfPrefetched = true
                        prefetchNextNextEpisode()
                    }
                    // 片尾不发结束事件的解码器卡死兜底：每轮都判（与 seek 预览分支无关），
                    // 判定已播完则落进度并按播完连播
                    if (endStallDetector.onTick(
                            p.currentPosition, dur,
                            playing = p.playWhenReady && p.playbackState == Player.STATE_READY,
                            nowMs = SystemClock.uptimeMillis()
                        )
                    ) {
                        saveProgress(durationMs())
                        AppLog.w("Hongguo", "end_stall fired pos=${p.currentPosition}")
                        playNext()
                    }
                }
            }
        }
    }

    private fun durationMs(): Long = player?.duration?.coerceAtLeast(0) ?: 0L

    private fun saveProgress(positionMs: Long) {
        if (seriesId.isEmpty()) return
        repository.saveProgress(
            HongguoRepository.WatchRecord(
                // WatchRecord.episodeIndex 全链 0-based（云上传 +1 / 弹窗续播 +1 对齐），
                // 本 Activity 的 episodeIndex 是 1-based（intent 传入、顶栏显示），落库前 -1
                seriesId, title, cover, episodeIndex - 1, episodeCount,
                positionMs, durationMs(), System.currentTimeMillis()
            ),
            vid = currentVid.ifEmpty { seriesId }
        )
    }

    private fun playNext() {
        if (episodeCount > 0 && episodeIndex < episodeCount) {
            switchEpisode(episodeIndex + 1)
        } else {
            finish()
        }
    }

    /**
     * 视频解码器停摆自愈：画面定格、音频继续，且暂停/播放、seek 都救不回时调用
     * （由 VideoFrameHeartbeat 判定后触发，做法同 MyPlayerView.recoverVideoDecoderStall）。
     *
     * 手段：先解绑 Surface 让 video renderer 释放视频解码器，隔一条主线程消息后重绑让它重建，
     * 最后 seek 到当前位置逼它出帧；MediaSource、编码、音频都不动。
     * 解绑与重绑之间必须让出时间：同一消息里连着调用，渲染器看到的前后输出相同，会被合并成无变化。
     *
     * @return 是否已发起重建（正在重建中或没有播放器/画面时返回 false）。
     */
    private fun recoverVideoDecoderStall(reason: String): Boolean {
        val p = player ?: return false
        val surfaceView = binding.playerView.videoSurfaceView ?: return false
        if (stallSurfaceDetached || decoderRebuildPending) return false
        stallSurfaceDetached = true
        decoderRebuildPending = true
        AppLog.w(
            "Hongguo",
            "decoder_stall_rebuild reason=$reason surface=${surfaceView.javaClass.simpleName} " +
                "state=${p.playbackState} pos=${p.currentPosition}"
        )
        when (surfaceView) {
            is SurfaceView -> p.clearVideoSurfaceView(surfaceView)
            is TextureView -> p.clearVideoTextureView(surfaceView)
            else -> p.clearVideoSurface()
        }
        mainHandler.removeCallbacks(decoderRebuildRunnable)
        mainHandler.postDelayed(decoderRebuildRunnable, DECODER_REBUILD_DELAY_MS)
        return true
    }

    /**
     * 帧心跳判定视频解码器停摆后的处理：原地重建解码器（编码不变，同一视频最多两次）；
     * 配额用尽只提示，不自动换流。
     */
    private fun onVideoFrameStall(trigger: VideoFrameStallDetector.Trigger) {
        if (trigger.attempt <= 0) {
            AppLog.w("Hongguo", "frame_stall give_up pos=${trigger.positionMs} stalledMs=${trigger.stalledMs}")
            AppToast.show(this, getString(R.string.player_frame_stall_give_up))
            return
        }
        if (recoverVideoDecoderStall(reason = "frame_stall_${trigger.attempt}")) {
            AppLog.w(
                "Hongguo",
                "frame_stall rebuild pos=${trigger.positionMs}ms stalledMs=${trigger.stalledMs} attempt=${trigger.attempt}"
            )
            AppToast.show(this, getString(R.string.player_frame_stall_recovering))
        }
    }

    private fun switchEpisode(index: Int) {
        if (switchingSource) return
        switchingSource = true
        lifecycleScope.launch {
            try {
                cancelSeekSession()
                binding.progressBuffering.visibility = View.VISIBLE
                val detail = repository.detail(seriesId)
                val episode = detail.episodes.getOrNull(index - 1) ?: return@launch
                episodeIndex = index
                resumeMs = 0L
                currentVid = episode.videoId
                binding.textTitle.text = getString(R.string.hongguo_player_title_episode, title, episodeIndex)
                val play = resolvePlayUrl(episode.videoId).also { currentPlay = it }
                // 官方行为足迹：切集 video_play 事件（官方每次换内容重发）
                com.mytvb.feature.hongguo.net.HongguoApplog.onVideoPlay(
                    "episode", seriesId, episode.videoId, index
                )
                val playable = resolvePlayable(play)
                binding.textQuality.text = play.quality.ifEmpty { play.codec }
                bindThumbs(play)
                startPlayer(playable, revealControls = false)
                flashEpisodeHint()
                preloadFollowingEpisodes()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppToast.show(this@HongguoPlayerActivity, playUrlFailureMessage(e, R.string.hongguo_switch_failed))
            } finally {
                switchingSource = false
                binding.progressBuffering.visibility = View.GONE
            }
        }
    }

    // ==================== 控制栏显隐与焦点 ====================

    private fun bumpControls() {
        setControlsVisible(true)
        mainHandler.removeCallbacks(hideRunnable)
        mainHandler.postDelayed(hideRunnable, 4000)
    }

    /** 呼出控制栏并路由焦点：焦点已在进度条上不抢（B 站 LayoutManager.show 同款）。 */
    private fun showControls(focusPlayPause: Boolean) {
        setControlsVisible(true)
        binding.root.post {
            if (binding.timeBar.hasFocus()) return@post
            if (focusPlayPause) binding.buttonPlay.requestFocus()
        }
        bumpControls()
    }

    private fun hideControls() {
        mainHandler.removeCallbacks(hideRunnable)
        setControlsVisible(false)
    }

    private fun setControlsVisible(visible: Boolean) {
        controlsVisible = visible
        binding.panelTop.visibility = if (visible) View.VISIBLE else View.GONE
        binding.panelBottom.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) {
            // 从瞬时条恢复时还原底栏完整元素
            binding.textTitle.visibility = View.VISIBLE
            binding.buttonPlay.visibility = View.VISIBLE
            // 底栏标题在场，切集浮层让位（1s 窗口内呼出控制栏的场景）
            binding.root.removeCallbacks(episodeHintHideRunnable)
            binding.textEpisodeHint.visibility = View.GONE
        }
        updateAlwaysClock()
    }

    /** 切集提示：换集不弹控制栏，左下角短暂亮出标题行 1s 告知已换到第 N 集。 */
    private fun flashEpisodeHint() {
        if (controlsVisible) return
        binding.textEpisodeHint.text = binding.textTitle.text
        binding.root.removeCallbacks(episodeHintHideRunnable)
        binding.textEpisodeHint.visibility = View.VISIBLE
        binding.root.postDelayed(episodeHintHideRunnable, episodeHintDurationMs)
    }

    /** 常驻时钟：设置开 + 控制栏隐藏 + 无 seek 界面时显示（B 站 setAlwaysOnClock 避让逻辑）。 */
    private fun updateAlwaysClock() {
        binding.textClockAlways.visibility =
            if (alwaysOnClock && !controlsVisible && !seekUiActive) View.VISIBLE else View.GONE
        updatePauseBigIcon()
    }

    /** 暂停大图标：用户暂停（playWhenReady=false 且 READY）即显示，与控制栏并存叠加（对齐 B 站
     * updatePauseIndicator，无 controlsVisible 条件——红果暂停时控制栏常驻，旧条件会把图标永远压住）。
     * 布局中位于底部控制栏之后，z 序天然在上层。用 playWhenReady 判定而非 isPlaying——
     * BUFFERING 的 isPlaying=false 不是"停了"，不能亮图标。 */
    private fun updatePauseBigIcon() {
        val p = player
        binding.imagePauseBig.visibility =
            if (p != null && !p.playWhenReady && p.playbackState == Player.STATE_READY
            ) View.VISIBLE else View.GONE
    }

    // ==================== 触摸 seek（对齐 B 站双路径） ====================

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        // 滑动会话进行中优先接管（含从按钮起滑被拦截的流）；否则检测水平滑动起会话
        if (handleSwipeSeekTouch(event)) return true
        return super.dispatchTouchEvent(event)
    }

    /** 撤销触摸长按计时并复位触发标志（未触发 / 已触发都回到初始态）。 */
    private fun cancelTouchHold() {
        mainHandler.removeCallbacks(touchHoldRunnable)
        touchHoldPending = false
        touchHoldTriggered = false
    }

    /** 触点是否落在可见的控制栏面板（顶栏 / 底栏）上：面板上的按钮与进度条各自响应触摸，不参与长按倍速。 */
    private fun touchOnControls(x: Float, y: Float): Boolean =
        touchInside(binding.panelTop, x, y) || touchInside(binding.panelBottom, x, y)

    /** 触点（窗口坐标）是否落在当前可见的 View 范围内。 */
    private fun touchInside(view: View, x: Float, y: Float): Boolean {
        if (view.visibility != View.VISIBLE) return false
        val loc = IntArray(2)
        view.getLocationInWindow(loc)
        return x >= loc[0] && x <= loc[0] + view.width && y >= loc[1] && y <= loc[1] + view.height
    }

    /** 向根布局补发 CANCEL，清掉它的按压态与待执行单击（长按已接管这次触摸，抬指不再 toggle 控制栏）。 */
    private fun cancelRootTouch() {
        val cancel = MotionEvent.obtain(
            android.os.SystemClock.uptimeMillis(),
            android.os.SystemClock.uptimeMillis(),
            MotionEvent.ACTION_CANCEL,
            swipeDownX,
            swipeDownY,
            0
        )
        binding.root.dispatchTouchEvent(cancel)
        cancel.recycle()
    }

    /** 屏幕滑动（B 站 MyPlayerView.handleSwipeSeekTouch 同款）：
     * - 水平为主的拖动 → 快进：瞬时条+预览浮窗实时预览，松手提交、取消回退，
     *   滑动期间画面不冻结（与 B 站一致），交由现有 seek 会话状态机统一渲染
     * - 垂直为主的拖动 → 切集：旧画面 1:1 跟手移出（黑底跟随），松手过阈值飞出屏
     *   切集、没过/边界弹回（CCTV 直播/影视两页同款交互） */
    private fun handleSwipeSeekTouch(event: MotionEvent): Boolean {
        val p = player ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                swipeDownX = event.x
                swipeDownY = event.y
                swipeStartMs = p.currentPosition.coerceAtLeast(0L)
                swipeTargetMs = swipeStartMs
                isSwipeEpisode = false
                // 触摸长按 = 临时 2x：按在画面上满 okLongPressMs 触发；按在控制栏面板上不起表（按钮 / 进度条各自响应）
                cancelTouchHold()
                touchHoldPending = !touchOnControls(event.x, event.y)
                if (touchHoldPending) mainHandler.postDelayed(touchHoldRunnable, okLongPressMs)
            }
            MotionEvent.ACTION_MOVE -> {
                if (touchHoldTriggered) return true // 长按已接管：移动不再进入滑动 seek / 切集
                // 挪过触摸阈值 = 滑动意图，撤掉长按计时（滑动 seek / 切集照常）
                if (touchHoldPending && (kotlin.math.abs(event.x - swipeDownX) > touchSlop ||
                        kotlin.math.abs(event.y - swipeDownY) > touchSlop)
                ) {
                    touchHoldPending = false
                    mainHandler.removeCallbacks(touchHoldRunnable)
                }
                val dx = event.x - swipeDownX
                val dy = event.y - swipeDownY
                if (!isSwipeSeeking && !isSwipeEpisode) {
                    val horizontal = kotlin.math.abs(dx) > touchSlop &&
                        kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.2f
                    val vertical = kotlin.math.abs(dy) > touchSlop &&
                        kotlin.math.abs(dy) > kotlin.math.abs(dx) * 1.2f
                    if (horizontal) {
                        val dur = p.duration.coerceAtLeast(0L)
                        if (dur <= 0L || !p.isCurrentMediaItemSeekable) return false
                        isSwipeSeeking = true
                        cancelExitSeekUi()
                        seekUiActive = true
                        seekFromTimebar = false // 瞬时条形态（B 站 enterSeekProgressOnly）
                        seekAnchorMs = swipeStartMs
                        enterSeekUi()
                    } else if (vertical) {
                        // 垂直滑动 = 切集（上滑下一集 / 下滑上一集），与水平 seek 按主导轴区分
                        isSwipeEpisode = true
                        // 画面开始跟手滑出，控制面板杵在原地很怪，顺手收掉
                        if (binding.panelBottom.visibility == View.VISIBLE) hideControls()
                    } else {
                        return false
                    }
                }
                if (isSwipeEpisode) {
                    // 旧画面 1:1 跟手移出（translationY 纯绘制位移，不影响播放）
                    translatePlayerSurface(dy)
                    return true
                }
                val dur = p.duration.coerceAtLeast(0L)
                if (dur <= 0L) return false
                swipeTargetMs = (swipeStartMs + computeSwipeDeltaMs(dx, dur))
                    .coerceIn(0L, seekUpperBoundMs(dur))
                renderSeekPreview(swipeTargetMs, dur)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                mainHandler.removeCallbacks(touchHoldRunnable)
                touchHoldPending = false
                if (touchHoldTriggered) {
                    touchHoldTriggered = false
                    stopHoldBoost()
                    return true // 长按已接管：抬指不当作单击（不 toggle 控制栏）
                }
                if (isSwipeEpisode) {
                    val dy = event.y - swipeDownY
                    isSwipeEpisode = false
                    hideSeekHint()
                    val delta = if (dy < 0) 1 else -1
                    // 边界（第 1 集再下滑/末集再上滑）：画面能动但松手必弹回，跟手-弹回
                    // 本身就是"到头了"的反馈；switchingSource 期间同弹回
                    val target = episodeIndex + delta
                    val inRange = target >= 1 && (episodeCount <= 0 || target <= episodeCount)
                    if (event.actionMasked == MotionEvent.ACTION_UP &&
                        kotlin.math.abs(dy) >= episodeSwipeThresholdPx && inRange && !switchingSource
                    ) {
                        // 先播飞出动画，结束后再切集；归位用 post 排在 switchEpisode 的
                        // launch 体（progressBuffering 亮起）之后，画面跳回藏在圈亮后
                        animatePlayerSurfaceOut(dy) {
                            switchEpisodeRelative(delta)
                            binding.playerView.post { resetPlayerSurfaceTranslation() }
                        }
                    } else {
                        animatePlayerSurfaceBack()
                    }
                    return true
                }
                if (!isSwipeSeeking) return false
                isSwipeSeeking = false
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    p.seekTo(swipeTargetMs)
                    finishSeekUi()
                } else {
                    cancelSeekSession()
                }
                return true
            }
        }
        return false
    }

    /** 上下滑动切集：+1=下一集，-1=上一集（边界静默忽略）。 */
    private fun switchEpisodeRelative(delta: Int) {
        val target = episodeIndex + delta
        if (target < 1) return
        if (episodeCount > 0 && target > episodeCount) return
        if (switchingSource) return
        switchEpisode(target)
    }

    /** 播放画面层位移——垂直滑动切集跟手/飞出/弹回共用。 */
    private fun translatePlayerSurface(dy: Float) {
        // cancel 掉上一轮未跑完的弹回/飞出动画，避免动画持续回写覆盖跟手位移
        binding.playerView.animate().cancel()
        binding.playerView.translationY = dy
    }

    /** 松手切集：画面沿滑动方向飞出屏（黑底跟随），动画结束后回调切集。 */
    private fun animatePlayerSurfaceOut(dy: Float, onEnd: () -> Unit) {
        val out = if (dy < 0) -resources.displayMetrics.heightPixels.toFloat()
        else resources.displayMetrics.heightPixels.toFloat()
        binding.playerView.animate().translationY(out).setDuration(200L).withEndAction(onEnd).start()
    }

    /** 未过阈值/边界/系统打断：画面弹回原位。 */
    private fun animatePlayerSurfaceBack() {
        binding.playerView.animate().translationY(0f).setDuration(200L).start()
    }

    /** 画面层归位（取消动画+清位移）。 */
    private fun resetPlayerSurfaceTranslation() {
        binding.playerView.animate().cancel()
        translatePlayerSurface(0f)
    }

    /** 滑满一整屏宽 = 100% 时长，滑动比例即时长比例（B 站 computeSwipeSeekDeltaMs 同款手感）。 */
    private fun computeSwipeDeltaMs(deltaX: Float, durationMs: Long): Long {
        val widthPx = binding.root.width.coerceAtLeast(1).toFloat()
        val ratio = (deltaX / widthPx).coerceIn(-1f, 1f)
        return (durationMs * ratio).toLong()
    }

    /** 进度条触摸拖动（B 站 MyPlayerControlView OnScrubListener 同款）：拖动不冻结画面，
     * 实时预览（浮窗+时间），松手提交走 finishSeekUi 完整控制栏路径收尾。 */
    private fun setupTimebarScrub() {
        binding.timeBar.addListener(object : TimeBar.OnScrubListener {
            override fun onScrubStart(timeBar: TimeBar, position: Long) {
                cancelExitSeekUi()
                seekUiActive = true
                seekFromTimebar = true // 控制栏显示态拖动，完整控制栏保持
                seekAnchorMs = player?.currentPosition ?: 0L
            }

            override fun onScrubMove(timeBar: TimeBar, position: Long) {
                val dur = durationMs()
                if (dur > 0L) renderSeekPreview(position.coerceIn(0L, seekUpperBoundMs(dur)), dur)
            }

            override fun onScrubStop(timeBar: TimeBar, position: Long, canceled: Boolean) {
                val p = player
                if (!canceled && p != null && p.duration > 0L) {
                    // duration 暂不可用（切集窗口期）时放弃提交，防 seekTo(0) 凭空跳回片头
                    p.seekTo(position.coerceIn(0L, seekUpperBoundMs(p.duration)))
                    finishSeekUi()
                } else {
                    cancelSeekSession()
                }
            }
        })
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        // DPAD 全部在 dispatchKeyEvent 路由消费，到不了这里；MENU 只剩画质弹窗入口
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            showQualityDialog()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onPause() {
        super.onPause()
        // 长按 OK 临时倍速兜底：退后台收不到 UP 事件时恢复原速，防止一直停在 2x
        cancelOkHoldBoost()
        // 后台播放开启时保持出声；Service 由 onStop 启动（此处 onStop 紧随其后）
        if (!PlaybackSessionCoordinator.isBackgroundPlaybackEnabled(this)) {
            player?.playWhenReady = false
        }
    }

    // ---- 后台资源让位（2026-11-18）：退后台（切 B 站/切 App）即停播放；后台超 10 分钟
    //  自动 finish 整页释放解码器/连接——「看一小时 B 站回来」红果不该还占着资源。 ----

    private var backgroundTimeout: Runnable? = null
    private var resumePlayOnStart = false

    override fun onStart() {
        super.onStart()
        PlaybackService.stop(this)
        backgroundTimeout?.let { mainHandler.removeCallbacks(it) }
        backgroundTimeout = null
        if (resumePlayOnStart) {
            resumePlayOnStart = false
            player?.playWhenReady = true
        }
    }

    override fun onStop() {
        super.onStop()
        val p = player ?: return
        if (PlaybackSessionCoordinator.startBackgroundIfAttached(this, p)) {
            // 后台播放：保持播放，不起「10 分钟自动 finish」计时；前台服务防进程回收
            resumePlayOnStart = false
            return
        }
        resumePlayOnStart = p.playWhenReady && p.playbackState != Player.STATE_ENDED
        if (p.playWhenReady) p.playWhenReady = false
        val timeout = Runnable {
            backgroundTimeout = null
            if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
                AppLog.d("Hongguo", "background timeout, finish player")
                finish()
            }
        }.also { backgroundTimeout = it }
        mainHandler.postDelayed(timeout, 10 * 60 * 1000L)
    }

    override fun onDestroy() {
        // 后台超时/播放错误 finish 时面板可能仍开着，不关会滞留持 Activity context 的 Dialog 窗口；
        // 重复 dismiss 安全（Dialog 未显示时为 no-op，dismiss 回调只清引用与回焦）。
        rightPanel?.dismiss()
        super.onDestroy()
        backgroundTimeout?.let { mainHandler.removeCallbacks(it) }
        backgroundTimeout = null
        progressJob?.cancel()
        cancelPendingHoldStart()
        cancelHoldTick()
        cancelTapCommit()
        cancelExitSeekUi()
        mainHandler.removeCallbacks(hideRunnable)
        mainHandler.removeCallbacks(firstFrameFallbackRunnable)
        mainHandler.removeCallbacks(decoderRebuildRunnable)
        cancelOkHoldBoost()
        thumbProvider?.release()
        PlaybackService.stop(this)
        PlaybackSessionCoordinator.detach(player)
        videoFrameHeartbeat.stop()
        player?.release()
        player = null
    }

    private fun formatMs(ms: Long): String {
        val s = ms / 1000
        return "%02d:%02d".format(s / 60, s % 60)
    }

    companion object {
        private const val EXTRA_SERIES_ID = "hg_series_id"
        private const val EXTRA_TITLE = "hg_title"
        private const val EXTRA_COVER = "hg_cover"
        private const val EXTRA_VID = "hg_vid"
        private const val EXTRA_EPISODE = "hg_episode"
        private const val EXTRA_EPISODE_COUNT = "hg_episode_count"
        private const val EXTRA_RESUME_MS = "hg_resume_ms"

        /** 停摆自愈：解绑 Surface 与重绑之间隔的毫秒数（同 MyPlayerView.DECODER_REBUILD_DELAY_MS）。 */
        private const val DECODER_REBUILD_DELAY_MS = 150L

        fun start(
            context: Context, seriesId: String, title: String,
            vid: String, episode: Int, episodeCount: Int, resumeMs: Long,
            cover: String = ""
        ) {
            context.startActivity(
                Intent(context, HongguoPlayerActivity::class.java).apply {
                    putExtra(EXTRA_SERIES_ID, seriesId)
                    putExtra(EXTRA_TITLE, title)
                    putExtra(EXTRA_COVER, cover)
                    putExtra(EXTRA_VID, vid)
                    putExtra(EXTRA_EPISODE, episode)
                    putExtra(EXTRA_EPISODE_COUNT, episodeCount)
                    putExtra(EXTRA_RESUME_MS, resumeMs)
                }
            )
        }
    }
}
