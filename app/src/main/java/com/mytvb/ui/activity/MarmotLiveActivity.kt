package com.mytvb.ui.activity

import com.mytvb.R
import com.mytvb.core.common.json.GsonHolder
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.KeyEvent
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.LinearLayout

import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatDialog
import androidx.lifecycle.Lifecycle
import com.google.gson.Gson
import com.mytvb.feature.marmot.quality.CctvQualityProvider
import com.mytvb.feature.marmot.quality.MarmotQualityProvider
import com.mytvb.core.common.log.AppLog
import com.mytvb.core.common.settings.ExitDoubleConfirm
import com.mytvb.core.common.ext.toast
import com.mytvb.core.ui.base.AppToast
import com.mytvb.core.ui.base.BaseActivity
import com.mytvb.core.ui.base.ChoiceDialog
import com.mytvb.core.ui.base.DialogWindowFit
import com.mytvb.core.ui.base.ScaledTextView
import com.mytvb.core.ui.base.UiScale
import com.mytvb.core.ui.system.ViewUtils
import com.mytvb.core.ui.video.resolveThemedTextColor
import com.mytvb.databinding.ActivityMarmotLiveBinding
import com.mytvb.feature.cctv.CctvLiveQuality
import com.mytvb.feature.cctv.CctvPlayerPrefs
import com.mytvb.feature.player.settings.PlayerSettingsStore
import com.mytvb.feature.player.PlayerPlaybackPolicy
import com.mytvb.feature.player.session.PlaybackService
import com.mytvb.feature.player.session.PlaybackSessionCoordinator
import com.mytvb.feature.player.session.PlaybackSessionInfo
import com.mytvb.feature.cctv.CctvLiveQualityHook
import com.mytvb.core.ui.image.ImageLoader
import com.mytvb.feature.marmot.ChannelSorter
import com.mytvb.feature.marmot.CctvChannelLogo
import com.mytvb.feature.marmot.CloudChannelMerger
import com.mytvb.feature.marmot.CloudChannelSource
import com.mytvb.feature.marmot.EpgSource
import com.mytvb.feature.marmot.LineSelector
import com.mytvb.feature.marmot.MarmotCloudUpdate
import com.mytvb.feature.marmot.MarmotJsBridge
import com.mytvb.feature.marmot.MarmotLinePrefs
import com.mytvb.feature.marmot.MarmotLiveData
import com.mytvb.feature.marmot.Programme
import com.mytvb.feature.marmot.domain.HzItem
import com.mytvb.feature.marmot.domain.MarmotModels.Live
import com.mytvb.feature.marmot.domain.MarmotModels.Vod
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * TV 直播主界面（对标参考 utao `LiveActivity.java`，基于系统 WebView）。
 *
 * 核心能力：
 * 1. **播放**：系统 WebView 加载官网直播页（如 tv.cctv.com），[MarmotWebViewClient] 注入 tv.user.js 劫持播放。
 * 2. **频道列表**（左键/菜单键弹）：[showChannelMenu] 显示分组+频道，D-pad 左右切分组、上下选频道。
 * 3. **画质档位**（播放UI已无画质按钮，遥控不可手选）：CCTV 原生按 [cctvQualityProvider]
 *    当前档起播，假档校验不达标自动回落一档（[verifyQualityIsReal]）；非 CCTV 源仍按
 *    页面上报数据自动应用最高画质（[applyBestQualityOnce]）。
 * 4. **切台**：上下键触发 [goNext] 在当前选台列表内环形切台，延迟 1s 加载防抖。
 *
 * 按键映射（按需求）：
 * - **确认键(OK/ENTER)** → 呼出/导航播放UI
 * - **左键(LEFT) / 菜单键(MENU)** → [showChannelMenu] 频道列表
 * - **上下键** → 无浮层时 [goNext] 当前列表内环形切台 + 转发页面脚本；播放UI显示时在按钮间导航
 * - **右键(RIGHT)** → 无浮层时无动作（取消跨分组切台）；播放UI显示时在按钮间导航
 * - **返回键** → 优先级 浮层关闭 > 收起播放UI > 双击退出（见 [handleBackKey]）
 */
class MarmotLiveActivity : BaseActivity<ActivityMarmotLiveBinding>() {

    override fun shouldForceLandscape(): Boolean = true

    companion object {
        private const val TAG = "MarmotLiveActivity"
        /** 播放UI无操作自动隐藏延时（对齐普通视频播放器控制栏 5s）。 */
        private const val CONTROLLER_HIDE_DELAY_MS = 5_000L
        /** 切台信息卡「直播播放中」态常驻时长（换台重置计时）。加载中/缓冲中态不自动隐藏。 */
        private const val LIVE_NAME_CARD_VISIBLE_MS = 3_000L
        /** 掀盖后播放停滞监测：轮询间隔 / 判定卡顿阈值 / 单频道自动重载上限。 */
        private const val STALL_WATCH_INTERVAL_MS = 2_000L
        private const val STALL_RECOVER_THRESHOLD_MS = 8_000L
        private const val STALL_MAX_AUTO_RECOVERY = 3
        /** DataStore key：「CCTV直播原生直拉」开关（存"开/关"，默认开，仅主进程写、本页只读）。 */
        private const val KEY_CCTV_NATIVE_LIVE = "cctv_native_live"
        /** 原生直拉起播超时：无首帧先重试一次，再超时回退 WebView。 */
        private const val NATIVE_STARTUP_TIMEOUT_MS = 12_000L

        /** 启动入口。 */
        fun start(context: Context) {
            // 青少年模式：休息期间拦截 TV 直播入口
            com.mytvb.core.common.content.TeenModeTimer.consumeBlockReason(context)?.let {
                context.toast(it)
                return
            }
            context.startActivity(Intent(context, MarmotLiveActivity::class.java))
        }

        /** CCTV 官方直播播放器脚本（createLivePlayer 来源）。 */
        private val CCTV_PLAYER_SCRIPTS = listOf(
            "https://r.img.cctvpic.com/photoAlbum/templet/js/jquery-1.7.2.min.js",
            "https://js.player.cntv.cn/creator/swfobject.js",
            "https://js.player.cntv.cn/creator/liveplayer.js"
        )

        /** 从 url 提取 CCTV 频道 id：`https://tv.cctv.com/live/cctv13/` → `cctv13`；非 CCTV 返回 null。 */
        fun extractCctvChannelId(url: String): String? =
            Regex("""tv\.cctv\.com/live/([a-zA-Z0-9]+)""", RegexOption.IGNORE_CASE)
                .find(url)?.groupValues?.getOrNull(1)

        /**
         * 是否央视频 pid 链接（兜底「央视频超清/卫视」组条目的 url 形态，判定与
         * [LineSelector.yspUrl] 同形态：yangshipin.cn 域 + pid 参数）。
         */
        private fun isYangshipinPidUrl(url: String): Boolean =
            url.contains("yangshipin.cn", ignoreCase = true) && url.contains("pid=", ignoreCase = true)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val gson = GsonHolder.DEFAULT

    /** 青少年模式：直播期间每 15 秒结算观看时长，达上限触发休息退出。 */
    private val teenModeTicker = object : Runnable {
        override fun run() {
            com.mytvb.core.common.content.TeenModeTimer.tick()
            if (com.mytvb.core.common.content.TeenModeTimer.isResting()) {
                val restMin = com.mytvb.core.common.content.TeenModeTimer.getRestLimitMin().coerceAtLeast(1)
                AppToast.show(this@MarmotLiveActivity, getString(R.string.activity_teen_rest_needed_format, restMin))
                finish()
                return
            }
            // 公益广告触发：启动锁死播放，原 CCTV 进入后台暂停，回来 onResume 重新加载当前频道
            if (com.mytvb.core.common.content.TeenModeTimer.checkAndConsumePsasTrigger()) {
                com.mytvb.core.common.content.PsasRepository.launchRandomPsas(this@MarmotLiveActivity)
            }
            mainHandler.postDelayed(this, 15_000L)
        }
    }

    /** 当前播放频道。 */
    private var currentVod: Vod? = null
    /** 控制栏台标占位/失败图（透明，失败就当没有台标，同 ChannelAdapter）。 */
    private val controllerLogoPlaceholder =
        android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
    /** 全部分组（频道列表数据）。 */
    private val provinces = ArrayList<Live>()
    /**
     * initData 是否走了本地兜底分组（云端缓存缺失/损坏，见 [buildLocalFallbackProvinces]）：
     * 置位后后台拉到云端清单时 [applyCloudUpdate] 会把兜底组整体替换为云端组并衔接当前
     * 频道，替换完成即复位（本页 initData 每实例只走一次，无跨次残留）。
     */
    private var usedLocalFallbackGroups = false
    /** 收藏频道 URL 集合（持久化，Vod.favorite 的落盘形态，issue#165）。 */
    private val favoriteUrls = LinkedHashSet<String>()
    /** 「我的收藏」虚拟分组（左排置顶，聚合各分组的收藏频道；vods 由 [rebuildFavoriteLive] 重建）。 */
    private val favoriteLive by lazy {
        // lazy：字段初始化器早于 attach()，getString 不可用（见 cctvQualityProvider 注释）
        Live(tag = "favorite", name = getString(R.string.marmot_favorite_group))
    }
    /**
     * 播放上下文是否来自「我的收藏」组（2026-11-30）：从收藏组选台播放后，
     * 上下键应在收藏组内循环，而不是回到频道的原属分组。其它入口播放时置 false。
     */
    private var playContextFavorites = false
    /** 频道列表当前选中的分组索引（左排显示列表位置，「我的收藏」恒为 0）。 */
    private var currentProvinceIndex = 0
    /** 频道列表是否显示。 */
    private var isChannelMenuShowing = false
    /**
     * 设备是否有 HEVC 硬解。云端源清单同频道会带一条 H264 回退（[FB]），
     * 无硬解时要把 HEVC 源过滤掉，否则用户点到必然失败的台。
     */
    private val deviceSupportsHevc: Boolean by lazy {
        runCatching {
            com.mytvb.core.common.media.VideoCodecSupport.getHardwareSupportedCodecs()
                .contains(com.mytvb.model.video.quality.VideoCodecEnum.HEVC)
        }.getOrDefault(false)
    }
    /** 页面上报的画质数据（JSON 字符串）。 */
    private var videoQualityData: String? = null
    /** 已自动应用最高画质的频道 URL（避免重复执行）。 */
    private var lastQualityAppliedUrl: String? = null
    /**
     * CCTV 画质 Provider（4 档，createLivePlayer 的 br 参数/原生 vdn 的 b= 窗口来源）。
     * by lazy：Activity 字段初始化器在 attach() 之前执行。
     */
    private val cctvQualityProvider by lazy {
        CctvQualityProvider()
    }
    /** 两次返回退出计时（对标 PlayerActivity.setupBackHandler）。 */
    private var exitTime: Long = 0
    private val exitInterval = 2000L
    /** 播放UI（顶部栏+底部控制栏）是否显示。 */
    private var isControllerShowing = false
    /** 「时间常驻显示」开关：开时右上角常驻时钟（顶栏呼出时避让）。 */
    private var alwaysOnClockEnabled = false
    /** 播放UI按钮的 OK 已在 DOWN 消费，对应 UP 直接吞掉（防误触 performClick）。 */
    private var consumeNextOkUp = false
    /** 无浮层时 LEFT 已在 DOWN 弹出频道列表，对应 UP 直接吞掉（防泄漏到浮层）。 */
    private var consumeNextLeftUp = false
    /** 播放UI无操作 5s 自动收起（焦点在按钮上时不计时）。 */
    private val hideControllerRunnable = Runnable { hideController() }

    /** 切台防抖：延迟 1s 后真正加载（避免快速连按）。 */
    private val switchChannelRunnable = Runnable {
        // 切台走 playCurrent（统一保存 URL 记录，以便下次恢复）
        playCurrent()
    }

    private var webEngine: com.mytvb.feature.marmot.web.WebEngine? = null

    /** 渲染进程崩溃节流：30 秒内第 3 次崩溃不再重建，提示后退出页面。 */
    private val renderCrashThrottle = com.mytvb.core.common.app.RenderCrashThrottle()

    /** 崩溃发生在后台：暂不重建（后台加载出声/再被回收），等回前台（onResume）再建。 */
    private var webRebuildPending = false

    /** JS 桥回调实现。 */
    private val jsCallbacks = object : MarmotJsBridge.Callbacks {
        override fun onVideoQuality(rawData: String) {
            videoQualityData = rawData
            AppLog.i(TAG, "收到画质数据（${rawData.length} 字符）: ${rawData.take(120)}")
            Log.i(TAG, "收到画质数据（${rawData.length} 字符）")
            // 自动切换到最高画质：JS 桥回调在子线程，必须切主线程执行 evaluateJavascript
            runOnUiThread { applyBestQualityOnce(rawData) }
        }
        override fun onEvalJs(js: String) {
            runOnUiThread { webEngine?.evaluateJavascript(js) }
        }
        override fun onSimulateKey(keyCodeStr: String) {
            // 页面请求模拟按键（数字），参考 BaseActivity.keyEventAll
            try {
                val keyCode = keyCodeStr.toInt()
                Thread {
                    try {
                        val inst = android.app.Instrumentation()
                        inst.sendKeyDownUpSync(keyCode)
                    } catch (e: Exception) {
                        Log.w(TAG, "模拟按键失败: $keyCode", e)
                    }
                }.start()
            } catch (e: NumberFormatException) {
                // key 事件支持映射（SPACE/F），参考 keyCodeMap
                val mapped = when (keyCodeStr) {
                    "SPACE" -> KeyEvent.KEYCODE_SPACE
                    "F" -> KeyEvent.KEYCODE_F
                    else -> return
                }
                Thread {
                    try {
                        android.app.Instrumentation().sendKeyDownUpSync(mapped)
                    } catch (e: Exception) { }
                }.start()
            }
        }
    }
    private lateinit var jsBridge: MarmotJsBridge

    override fun getViewBinding(): ActivityMarmotLiveBinding =
        ActivityMarmotLiveBinding.inflate(layoutInflater)

    @SuppressLint("SetJavaScriptEnabled")
    override fun initView() {
        // `:web` 独立进程不能写单进程 app_settings，首次使用前幂等迁移至独立 SP
        CctvPlayerPrefs.ensureMigrated(this, appSettings)
        jsBridge = MarmotJsBridge(this, jsCallbacks)
        // BACK 兜底：手势返回等非按键路径统一走 handleBackKey，
        // 防止 OnBackPressedDispatcher 无回调时落到默认 fallback 直接 finish
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = handleBackKey()
        })
        // 青少年模式：启动观看时长定时器
        mainHandler.postDelayed(teenModeTicker, 15_000L)
        initWebView()
        setupChannelMenu()
        setupMenuDismiss()
        setupPlayerController()
        // 「时间常驻显示」：开关开时右上角常驻时钟（顶栏呼出时避让，样式与顶栏时钟一致）。
        // 起播遮罩期间被遮罩自然盖住，掀盖后露出，无需挂掀盖回调。
        alwaysOnClockEnabled = PlayerSettingsStore.load(this).showAlwaysOnClock
        binding.alwaysClock.visibility = if (alwaysOnClockEnabled) View.VISIBLE else View.GONE
    }

    /** 创建并配置 WebView（对标参考 `BaseActivity.initWebView`）。
     *  按 X5 内核是否加载选择系统 WebView 或 X5 WebView（WebEngine 封装）。 */
    @SuppressLint("SetJavaScriptEnabled")
    private fun initWebView() {
        // 对标参考 APP：已安装 X5（installLocalTbsCore 成功过）就直接用 X5 WebView，
        // 不查 canLoadX5（内核加载是异步的，参考 APP 也是直接 new X5 WebView 让 SDK 自行加载）。
        val useX5 = com.mytvb.feature.marmot.x5.X5TbsDownloader.isInstalled(this)
        Log.i(TAG, "WebView 内核：${if (useX5) "X5" else "系统"}")
        val engine = com.mytvb.feature.marmot.web.WebEngine(
            context = this,
            useX5 = useX5,
            jsBridge = jsBridge,
            onProgress = { progress ->
                // 遮罩显示期间保持加载转圈可见（阶段文字由 videoCoverPollRunnable 按 <video> 是否创建判定）
                if (binding.videoCover.visibility == View.VISIBLE) {
                    binding.progressBar.visibility = View.VISIBLE
                } else {
                    binding.progressBar.visibility = if (progress in 1..99) View.VISIBLE else View.GONE
                }
            },
            onPageLoaded = { url ->
                AppLog.i(TAG, "页面加载完成: url=$url")
                // 注意：这里不再调用 showLiveName。
                // 频道名提示已在 goNext / playCurrent / 频道列表选台时显示。
                // 若在此再次显示，实机 WebView 加载慢时 onPageLoaded 可能在
                // showLiveName 的 2s 隐藏计时触发后才回调，导致「频道名消失后又出现」的闪断。
                // 因此页面加载完成仅负责驱动遮罩轮询，不再重复显示频道名。
                // 页面加载完成：遮罩下的阶段文字由 videoCoverPollRunnable 按 <video> 是否创建判定，
                // 这里无需干预，轮询已在 showVideoCover 启动
                if (binding.videoCover.visibility == View.VISIBLE) {
                    startVideoCoverPolling()
                }
            },
            onShowCustomView = { customView ->
                // 全屏视频：把播放器视图加到 fullscreenContainer，隐藏 WebView 容器
                binding.fullscreenContainer.removeAllViews()
                binding.fullscreenContainer.addView(
                    customView,
                    android.widget.FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
                binding.fullscreenContainer.visibility = View.VISIBLE
                binding.webviewWrapper.visibility = View.GONE
                // 注意：不再在此移除遮罩。onShowCustomView 可能在视频刚进全屏但尚未真正出画面时过早触发，
                // 过早移除会露出仍在加载的网页。遮罩移除统一由 videoCoverPollRunnable 检测到
                // <video> 真正播放（currentTime>0 连续 2 次）或 60s 兜底来主导。
            },
            onHideCustomView = {
                binding.fullscreenContainer.removeAllViews()
                binding.fullscreenContainer.visibility = View.GONE
                binding.webviewWrapper.visibility = View.VISIBLE
            },
            onRenderProcessGone = { didCrash ->
                handleRenderProcessGone(didCrash)
            }
        )
        webEngine = engine
        binding.webviewWrapper.addView(
            engine.view,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        engine.requestFocus()
    }

    /**
     * 摘除并销毁已失效的旧 WebView。渲染进程已没了，销毁走
     * WebEngine.destroyAfterRenderCrash（不切 about:blank），避免再拉起渲染进程。
     */
    private fun detachWebEngine() {
        val engine = webEngine ?: return
        webEngine = null
        binding.webviewWrapper.removeView(engine.view)
        engine.removeJavascriptInterface(jsBridge.bridgeName)
        engine.destroyAfterRenderCrash()
    }

    /**
     * WebView 渲染进程丢失（系统 API 26+ 回调，主线程）统一处理：
     * 返回 true 表示已接管，:web 进程不被系统连坐杀掉。重建/退出按
     * 前后台与节流计数决策（短时间反复崩溃提示后退出，前台原地重建，后台等回前台）。
     */
    private fun handleRenderProcessGone(didCrash: Boolean): Boolean {
        AppLog.e(TAG, "WebView 渲染进程丢失 didCrash=$didCrash")
        if (isFinishing || isDestroyed) {
            detachWebEngine()
            return true
        }
        // 30 秒内已崩 3 次：再重建也是白崩（崩溃循环），提示后退出
        if (!renderCrashThrottle.record(android.os.SystemClock.elapsedRealtime())) {
            webRebuildPending = false
            detachWebEngine()
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                AppToast.show(this@MarmotLiveActivity, R.string.cctv_web_render_gone_exit)
                // 提示浮层挂在当前 Activity 上，立刻 finish 窗口随之关闭用户看不到，
                // 延后到提示显示结束（AppToast LENGTH_SHORT=2000ms）再退出
                mainHandler.postDelayed({
                    if (!isFinishing && !isDestroyed) finish()
                }, 2_000L)
            } else {
                finish()
            }
            return true
        }
        // 全屏自定义视图属于已失效的旧 WebView，一并清掉
        binding.fullscreenContainer.removeAllViews()
        binding.fullscreenContainer.visibility = View.GONE
        detachWebEngine()
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            rebuildWebEngineAfterCrash()
        } else {
            // 后台不重建：避免后台加载出声或新 WebView 再被系统回收，等回前台再建
            webRebuildPending = true
        }
        return true
    }

    /**
     * 崩溃后原地重建 WebView 并按当前形态续播：
     * - 原生播放/解析中：新 WebView 只收在后面，不打断原生播放；
     * - 其余（currentVod 已就绪）：走 playCurrent 按当前频道重载；
     * - 数据尚未就绪：新 WebView 保持空白，等正常起播流程使用。
     */
    private fun rebuildWebEngineAfterCrash() {
        initWebView()
        if (nativeLiveJob?.isActive == true || isNativeLiveActive()) {
            binding.webviewWrapper.visibility = View.GONE
        } else if (currentVod != null) {
            // 新页面要重走一次「自动切最高画质」
            lastQualityAppliedUrl = null
            playCurrent()
        }
    }

    override fun initData() {
        // 协程：加载频道 + 播放首个频道；云端更新在首播发起后转后台执行
        CoroutineScope(Dispatchers.Main).launch {
            // 云端更新 tv-web 不在首播路径上串行等待：频道表有 assets 内置种子兜底，
            // 而 MarmotCloudUpdate 的独立 client connectTimeout 有 30s——api.vonchange.com
            // 慢/不可达时会把「点进直播到出画面」拖到半分钟。也不能与 load 并行：
            // 解压 tv2.json 与 load 读取有竞态，半截文件会被 load 判损坏删除，
            // 云端版本号却已记新，更新机制就此假死。故顺序固定为 load → playCurrent → 后台更新。
            // 1. 加载频道表
            val loaded = withContext(Dispatchers.IO) { MarmotLiveData.load(this@MarmotLiveActivity) }
            AppLog.i(TAG, "initData: 频道表加载结果=$loaded")
            if (!loaded) {
                AppLog.e(TAG, "initData: 频道数据加载失败，请检查网络/明文流量权限/filesDir 是否损坏")
                AppToast.show(this@MarmotLiveActivity, R.string.activity_channel_load_failed)
                return@launch
            }
            provinces.clear()
            // 央视合并（2026-12-11，数据层定稿）：频道列表只渲染云端 3 组「央视/卫视/凤凰」
            // （「网络源·」前缀取消）。本地「央视」组（tv2.json）与「央视频超清」组按归一名
            // （ChannelSorter.normKey）并入云端央视组：匹配上的挂 officialUrl（official 本地
            // 线路），匹配不上的（CCTV5+/4K/8K/CGTN 分语种/剧场）作为纯官方单线频道留在
            // 央视组；本地其余组（少儿/教育/省级等）不再单独成组。合并实现收敛在
            // CloudChannelMerger（纯函数），initData 缓存入口与 applyCloudUpdate 新鲜清单
            // 入口共用，保证组结构/收藏键体系一致。
            val allLives = MarmotLiveData.getLives()
            // 先读磁盘缓存让列表秒出；后台拉最新版（下次进入生效，与 MarmotCloudUpdate
            // 同模式，不阻塞首播）。直链 HLS 由 playCurrent 的 startDirectHlsLive 播放。
            val cloudCached = CloudChannelSource.loadCached(this@MarmotLiveActivity)
            val mergedCloud = CloudChannelMerger.merge(cloudCached, allLives)
            var cctvIndex = 0
            if (mergedCloud.isNotEmpty()) {
                // H.264 回退（2026-11-30 用户定；2026-12-11 多线路语义修订）：设备无 HEVC
                // 硬解时，hd 为 HEVC 但 net 档非 HEVC 可播的频道保留且默认线路落 net
                // （[LineSelector.filterHevc] 就地置 line），hd/net 全 HEVC 才隐藏——
                // 留着只会让用户点到必然失败的源（纯官方单线频道 codec 为空不受影响）
                val hasHevcHw = deviceSupportsHevc
                for (live in mergedCloud) {
                    val useVods = if (hasHevcHw) {
                        live.vods
                    } else {
                        live.vods.mapNotNull { LineSelector.filterHevc(it, hasHevcHw) }
                    }
                    if (useVods.isEmpty()) {
                        AppLog.i(TAG, "initData: 云端组 ${live.name} 无 HEVC 硬解且无 H264 源，隐藏")
                        continue
                    }
                    if (!hasHevcHw) {
                        AppLog.i(TAG, "initData: 云端组 ${live.name} ${live.vods.size}→" +
                            "${useVods.size} 条（无 HEVC 硬解，已过滤 HEVC / 可播者默认 net 线）")
                    }
                    val filteredLive = Live(tag = live.tag, name = live.name, index = cctvIndex,
                        vods = useVods.toMutableList())
                    useVods.forEachIndexed { j, vod ->
                        vod.tagIndex = cctvIndex
                        vod.detailIndex = j
                        vod.key = "${cctvIndex}_$j"
                    }
                    provinces.add(filteredLive)
                    cctvIndex++
                }
                AppLog.i(TAG, "initData: 云端合并源 ${mergedCloud.size} 组/" +
                    "${mergedCloud.sumOf { it.vods.size }} 频道")
            } else {
                // 云端缓存为空（首次安装且拉取失败/缓存损坏）：回落纯本地央视体系白名单组
                //（现网兜底行为），本地「央视/央视频超清/卫视」照旧成组。
                // 置位兜底标志：后台拉到云端清单后 applyCloudUpdate 把兜底组整体替换为
                // 云端组（而不是只删 cloud_ 组），避免兜底组与云端组并存成 6 组
                buildLocalFallbackProvinces(allLives)
                usedLocalFallbackGroups = true
            }
            AppLog.i(TAG, "initData: 频道白名单过滤后 ${provinces.size} 个分组，" +
                "${provinces.sumOf { it.vods.size }} 个频道")
            if (provinces.isEmpty()) {
                AppToast.show(this@MarmotLiveActivity, R.string.activity_no_cctv_channels)
                return@launch
            }
            // 收藏回填（issue#165）：读持久化集合 → 标记 Vod.favorite → 聚合「我的收藏」分组
            // 用挂起版 getStringSet 读磁盘真值：getCachedStringSet 在缓存未就绪时返回空集合，
            // 之后任何一次收藏都会把空集合写回，历史收藏整体丢失（2026-12-01 实测踩到）。
            favoriteUrls.clear()
            favoriteUrls.addAll(withContext(Dispatchers.IO) {
                CctvPlayerPrefs.getFavoriteChannelUrls(this@MarmotLiveActivity)
            })
            // 键迁移（一次性，写回后不再执行）：
            // ① 云端：历史 "cloud_组#频道名" → "cloud#频道名"（分组会改名，如 付费→凤凰）
            // ② 本地：历史 URL 键 → "local#频道名"（频道表每日更新，URL 会变，用 URL 必丢）
            var migratedFavorites = favoriteUrls.mapTo(LinkedHashSet()) { key ->
                Regex("^cloud_[^#]+#(.+)$").find(key)?.let { "cloud#${it.groupValues[1]}" } ?: key
            }
            var urlKeyMigrated = 0
            for (live in provinces) {
                val isCloudGroup = live.tag.startsWith("cloud_")
                for (vod in live.vods) {
                    if (vod.url in migratedFavorites) {
                        migratedFavorites.remove(vod.url)
                        migratedFavorites.add(
                            if (isCloudGroup) "cloud#${vod.name}" else "local#${vod.name}"
                        )
                        urlKeyMigrated++
                    }
                }
            }
            // ③ 央视合并迁移（2026-12-11，一次性幂等）：本地官方 URL 键（tv.cctv.com/live/*
            //    / yangshipin.cn/*）对上合并频道 officialUrl 的、以及 local#名字 键归一名
            //    匹配上云端合并频道的 → "cloud#合并频道名"——本地央视/央视频超清组并入云端
            //    央视组后旧键必失配，不迁收藏就丢；匹配不上/已是 cloud# 的原样保留（幂等：
            //    迁移产物不再命中任何迁移分支）。纯函数在 CloudChannelMerger，可单测。
            val beforeCctvMergeSet = LinkedHashSet(migratedFavorites)
            migratedFavorites = CloudChannelMerger.migrateFavoriteKeys(migratedFavorites, provinces)
            val cctvKeyMigrated = beforeCctvMergeSet.count { it !in migratedFavorites }
            if (migratedFavorites != favoriteUrls) {
                favoriteUrls.clear()
                favoriteUrls.addAll(migratedFavorites)
                CctvPlayerPrefs.setFavoriteChannelUrls(this@MarmotLiveActivity, favoriteUrls)
                AppLog.i(TAG, "收藏键迁移: URL 键迁移 $urlKeyMigrated 个，" +
                    "央视合并迁移 $cctvKeyMigrated 个，共 ${favoriteUrls.size} 个键")
            }
            var favoriteMatched = 0
            provinces.flatMap { it.vods }.forEach { vod ->
                if (favoriteKey(vod) in favoriteUrls) {
                    vod.favorite = true
                    favoriteMatched++
                }
            }
            AppLog.i(TAG, "收藏回填: ${favoriteUrls.size} 个键，命中 $favoriteMatched 个频道")
            rebuildFavoriteLive()
            // 3. 恢复上次观看频道：优先按保存的 URL 反查（hd 直链或合并频道的 official
            //    官方链路——上次播的还是本地央视时 url 已是官方链接），否则回退首个频道
            val lastUrl = withContext(Dispatchers.IO) {
                CctvPlayerPrefs.getLastChannelUrl(this@MarmotLiveActivity)
            }
            val savedFavContext = withContext(Dispatchers.IO) {
                CctvPlayerPrefs.getLastPlayContextFavorites(this@MarmotLiveActivity)
            }
            currentVod = provinces.flatMap { it.vods }
                .firstOrNull { it.url == lastUrl || it.officialUrl == lastUrl }
                ?: provinces.first().vods.first()
            if (currentVod == null) {
                AppToast.show(this@MarmotLiveActivity, R.string.activity_no_channels)
                return@launch
            }
            // 上次从「我的收藏」播放且该台仍在收藏内：恢复收藏播放上下文（issue#173）
            val restoreFavContext = savedFavContext && favoriteLive.vods.any { it.url == currentVod?.url }
            playContextFavorites = restoreFavContext
            if (savedFavContext && !restoreFavContext) {
                CctvPlayerPrefs.setLastPlayContextFavorites(this@MarmotLiveActivity, false)
            }
            playCurrent()
            // 2. 首播已发起：后台更新 tv-web（版本变化下次进入生效，不打断当前播放）
            launch {
                val updated = withContext(Dispatchers.IO) {
                    runCatching { MarmotCloudUpdate.checkAndUpdateRes(this@MarmotLiveActivity) }
                        .onFailure { AppLog.e(TAG, "云端更新异常: ${it.javaClass.simpleName}: ${it.message}", it) }
                        .getOrDefault(false)
                }
                AppLog.i(TAG, "initData: 云端更新结果=$updated（后台，下次进入生效）")
            }
            // 3. 后台刷新云端精选源（带镜像轮换；拉到新版立即生效，见 applyCloudUpdate）
            launch {
                val fresh = withContext(Dispatchers.IO) {
                    runCatching { CloudChannelSource.fetchAndCache(this@MarmotLiveActivity) }
                        .onFailure { AppLog.e(TAG, "云端源刷新异常: ${it.javaClass.simpleName}: ${it.message}", it) }
                        .getOrDefault(emptyList())
                }
                if (fresh.isEmpty()) {
                    AppLog.i(TAG, "initData: 云端源无新版（沿用当前列表）")
                } else {
                    applyCloudUpdate(fresh)
                }
            }
            // 4. 后台拉取/解析 EPG 节目单（fanmingming e.xml，24h 磁盘缓存内不重复下载，
            //    进程内解析过则直接复用内存表；全部失败静默回落旧数据，不影响播放主干）。
            //    拉取完成若控制栏正开着，刷新当前频道行补出「正在播/下一期」
            launch {
                val channelNames = provinces.flatMap { it.vods }.mapTo(HashSet()) { it.name }
                val epgReady = withContext(Dispatchers.IO) {
                    runCatching { EpgSource.ensureLoaded(this@MarmotLiveActivity, channelNames) }
                        .onFailure {
                            AppLog.w(TAG, "initData: EPG 加载异常 ${it.javaClass.simpleName}: ${it.message}")
                        }
                        .getOrDefault(false)
                }
                if (epgReady && isControllerShowing) updateControllerTitle()
                // EPG 后台就绪补刷：切台常先于加载完成（首进页要下载 6.4MB e.xml），
                // 卡片显示时 EPG 两行还是空表查询结果（隐藏）；就绪后卡片若仍在
                // 4s 窗口内，补刷一次节目单（频道无匹配数据的行保持隐藏，不硬造）
                if (binding.marmotInfoCard.visibility == View.VISIBLE) {
                    updateCardEpg(currentVod)
                }
                // 进页快照外的云端频道缺口兜底（与 ensureLoaded 同协程串行，无写竞态）
                ensureEpgForProvinces()
            }
        }
    }

    /**
     * 云端合并源为空时的纯本地兜底分组（现网白名单行为，2026-12-11 央视合并前一直是
     * 主路径）：「央视」组（tv.cctv.com/live/ 原生直拉）+ 少儿组 CCTV-14 +「央视频超清」
     * 组（yangshipin pid，旧数据名「央视源2」显示统一）+「卫视」组（yangshipin）；
     * 其余本地组（少儿省级台/教育/各省地方台等）不过白名单不放开。云端缓存恢复后
     * 下次启动自动回到 3 组合并结构。
     */
    private fun buildLocalFallbackProvinces(allLives: List<Live>) {
        // 央视组的 pid 集合（判重复用：央视频超清组里同 pid = 同频道）
        val cctvGroupPids = allLives
            .firstOrNull { it.name == "央视" }?.vods.orEmpty()
            .mapNotNull { Regex("pid=(\\d+)").find(it.url)?.groupValues?.get(1) }
            .toSet()
        // 取消独立「少儿」分组（issue#173）：少儿组只剩 CCTV-14 少儿属央视体系，并入央视组
        val shaoerCctvVods = allLives
            .filter { it.name == "少儿" || it.tag == "shaoer" }
            .flatMap { it.vods }
            .filter { extractCctvChannelId(it.url) != null }
        var cctvIndex = provinces.size
        for (live in allLives) {
            if (live.name == "少儿" || live.tag == "shaoer") continue
            val cctvVods = when (live.name) {
                "央视" -> {
                    val base = live.vods.filter { extractCctvChannelId(it.url) != null }
                    val existingUrls = base.mapTo(HashSet()) { it.url }
                    base + shaoerCctvVods.filter { it.url !in existingUrls }
                }
                "卫视" -> live.vods.filter { it.url.contains("yangshipin.cn") }
                "央视频超清", "央视源2" -> live.vods.filter { vod ->
                    val pid = Regex("pid=(\\d+)").find(vod.url)?.groupValues?.get(1)
                    pid != null && pid !in cctvGroupPids
                }
                else -> live.vods.filter { extractCctvChannelId(it.url) != null }
            }
            if (cctvVods.isEmpty()) continue
            // 构造只含白名单频道的分组副本（重新编 tagIndex/detailIndex）；
            // 「央视源2」是旧数据名，显示统一为「央视频超清」
            val displayName = if (live.name == "央视源2") "央视频超清" else live.name
            val sortedVods = cctvVods.toMutableList()
            // 所有分组统一排序（2026-12-01）：卫视按行政区划，央视等按频道号自然序。
            ChannelSorter.sort(sortedVods, displayName)
            sortedVods.forEachIndexed { j, vod ->
                vod.tagIndex = cctvIndex
                vod.detailIndex = j
                vod.key = "${cctvIndex}_$j"
            }
            provinces.add(Live(tag = live.tag, name = displayName, index = cctvIndex,
                vods = sortedVods))
            cctvIndex++
        }
        AppLog.i(TAG, "initData: 云端合并源为空，纯本地兜底 ${provinces.size} 组")
    }

    /**
     * 应用后台拉到的新版云端精选源（2026-12-01；2026-12-11 起入参先过央视合并）。
     *
     * 原实现只写缓存「下次进入生效」，用户不重启 app 就永远停在旧清单——
     * 旧清单里的 CCTV13 是河北纪实流冒充的 TVU 测试卡，用户反复反馈看不了。
     * 现在拉到新版立即替换列表；正在播的云端频道若换了源，直接切到新源。
     *
     * 本地兜底替换（2026-12-30）：装包后/缓存缺失时 initData 走了本地回落分组，
     * 本次拉到云端清单后把兜底组整体清掉（[usedLocalFallbackGroups] 置位时清空
     * provinces，而不是只删 cloud_ 组），正在播的兜底频道按名字迁到云端合并频道
     * 衔接，避免兜底组与云端组并存成 6 组。
     *
     * 步骤：新鲜清单先与本地官方链路合并（[CloudChannelMerger.merge]，与 initData
     * 同一实现，officialUrl/纯官方单线才不会在热更后丢失）→ 删旧云端分组（兜底
     * 替换时清空全部兜底组）→ 按 HEVC 能力追加新分组并重建导航索引 → 回填收藏 →
     * 浮层若开着就重建两排列表（不抢左排焦点）。
     */
    private fun applyCloudUpdate(rawFresh: List<Live>) {
        val fresh = CloudChannelMerger.merge(rawFresh, MarmotLiveData.getLives())
        if (fresh.isEmpty()) {
            AppLog.i(TAG, "云端源更新: 合并后为空，忽略本次热更")
            return
        }
        // 本地兜底替换锚点在清组前定格：换引用后旧兜底对象不可再读。url 形态决定
        // 「已出画面」时新频道的线路对齐方向（tv.cctv.com/live/ → cctv 线，
        // yangshipin pid → ysp 线），见下方兜底衔接块
        val replacingFallback = usedLocalFallbackGroups
        val fallbackName = currentVod?.takeIf { replacingFallback }?.name
        val fallbackUrl = currentVod?.takeIf { replacingFallback }?.url
        val firstCloud = provinces.indexOfFirst { it.tag.startsWith("cloud_") }
        // 分组要整体重建，先把正在播的云端频道按「频道名」记下来（URL 会变，名字稳定）
        val playingCloudName = currentVod
            ?.takeIf { firstCloud >= 0 && it.tagIndex >= firstCloud }
            ?.name
        val playingCloudUrl = currentVod?.url

        if (replacingFallback) {
            // 兜底替换：provinces 此刻全是本地兜底组（tag 为本地 tag，无 cloud_ 组），整体清掉
            provinces.clear()
        } else if (firstCloud >= 0) {
            provinces.subList(firstCloud, provinces.size).clear()
        }
        var nextIndex = provinces.size
        for (live in fresh) {
            // HEVC 过滤与 initData 同语义（hd HEVC 但 net 可播 → 保留且默认 net，全 HEVC 才隐藏）
            val vods = if (deviceSupportsHevc) {
                live.vods
            } else {
                live.vods.mapNotNull { LineSelector.filterHevc(it, deviceSupportsHevc) }
            }
            if (vods.isEmpty()) {
                AppLog.i(TAG, "云端源更新: ${live.name} 无当前设备可解的源，跳过")
                continue
            }
            vods.forEachIndexed { j, vod ->
                vod.tagIndex = nextIndex
                vod.detailIndex = j
                vod.key = "${nextIndex}_$j"
                // 收藏键不含分组名（分组会改名/重组），按频道名回填
                vod.favorite = "cloud#${vod.name}" in favoriteUrls
            }
            provinces.add(Live(tag = live.tag, name = live.name, index = nextIndex, vods = vods.toMutableList()))
            nextIndex++
        }
        rebuildFavoriteLive()
        AppLog.i(TAG, "云端源更新: 已应用 ${fresh.size} 组/" +
            "${fresh.sumOf { it.vods.size }} 频道，当前共 ${provinces.size} 组")

        // 正在播云端频道：新清单里同名频道换了 URL 就切过去（旧源多是错台/死链）
        if (playingCloudName != null) {
            val replacement = provinces.asSequence()
                .filter { it.tag.startsWith("cloud_") }
                .flatMap { it.vods.asSequence() }
                .firstOrNull { it.name == playingCloudName }
            if (replacement != null) {
                currentVod = replacement
                if (replacement.url != playingCloudUrl) {
                    AppLog.i(TAG, "云端源更新: $playingCloudName 换源，自动切到新源")
                    playCurrent()
                }
            }
        }

        // 兜底替换的当前频道衔接（2026-12-30）：正在播的兜底频道按名字迁到云端合并频道
        //（先精确名，匹配不到再按 [ChannelSorter.normKey] 归一匹配），迁移后走哪个分支
        // 看画面状态：未出首帧直接用云端完整线路重播；已出画面不打断播放，只换引用并对齐线路
        if (replacingFallback) {
            usedLocalFallbackGroups = false
            var migrated = false
            var replayed = false
            if (fallbackName != null) {
                val cloudVods = provinces.filter { it.tag.startsWith("cloud_") }.flatMap { it.vods }
                val replacement = cloudVods.firstOrNull { it.name == fallbackName }
                    ?: cloudVods.firstOrNull {
                        ChannelSorter.normKey(it.name) == ChannelSorter.normKey(fallbackName)
                    }
                if (replacement != null) {
                    migrated = true
                    currentVod = replacement
                    if (binding.videoCover.visibility == View.VISIBLE) {
                        // 封面还盖着（未出首帧）：置云端默认线路重新起播，直接用上央视频等完整线路
                        replacement.line = LineSelector.defaultLine(replacement, deviceSupportsHevc)
                        playCurrent()
                        replayed = true
                    } else {
                        // 已出画面：不打断播放，只换引用并把新频道线路对齐当前实际在播线
                        //（兜底央视组条目在播央视网线、央视频超清/卫视组在播央视频线）；
                        // activeOfficialUrl 保持指向正在播的官方链接，不动
                        when {
                            fallbackUrl != null && extractCctvChannelId(fallbackUrl) != null ->
                                replacement.line = LineSelector.LINE_CCTV
                            fallbackUrl != null && isYangshipinPidUrl(fallbackUrl) ->
                                replacement.line = LineSelector.LINE_YSP
                            // 其它 url 形态保持云端频道的默认线路
                        }
                    }
                }
            }
            val migrationNote = when {
                !migrated -> "未迁移（云端清单无对应频道）"
                replayed -> "已迁移，已重新起播"
                else -> "已迁移，播放不打断"
            }
            AppLog.i(TAG, "云端源更新: 本地兜底组已替换为云端组，当前频道$migrationNote")
        }

        // 云端热更合并进来的频道不在 EPG 进页快照过滤集内（缺口整个会话补不上），
        // 对缺口频道做一次增量补解析（无缺口/无缓存静默；成功且信息卡可见会补刷）
        ensureEpgForProvinces()

        // 频道浮层开着：重建两排列表；焦点在右排才恢复焦点，避免打断左排浏览
        if (!isChannelMenuShowing) return
        val groups = displayGroups
        if (groups.isEmpty()) return
        val focusInChannels = binding.channelList.hasFocus() || binding.channelList.findFocus() != null
        currentProvinceIndex = currentProvinceIndex.coerceIn(0, groups.lastIndex)
        groupAdapter.currentSelected = currentProvinceIndex
        groupAdapter.activeGroupPosition = currentProvinceIndex
        groupAdapter.submitList(groups) {
            val live = groups.getOrNull(currentProvinceIndex) ?: return@submitList
            channelAdapter.currentPlayingUrl = currentVod?.url
            // 提交快照副本而非 live.vods 引用：favoriteLive.vods 会被 rebuildFavoriteLive
            // 原地 clear+addAll，直接引用会让 AsyncListDiffer 的 diff 基线被原地篡改
            // （diff 判定无变化不 notify，RecyclerView 与数据集位移错位 → IndexOutOfBounds，
            // 见 toggleFavorite 处根因注释）
            channelAdapter.submitList(live.vods.toList()) {
                if (!focusInChannels) return@submitList
                binding.channelList.post {
                    val vod = currentVod ?: return@post
                    val idx = when {
                        currentProvinceIndex == 0 -> {
                            live.vods.indexOfFirst { it.url == vod.url }.coerceAtLeast(0)
                        }
                        vod.tagIndex + 1 == currentProvinceIndex -> {
                            vod.detailIndex.coerceAtLeast(0).coerceAtMost(live.vods.lastIndex)
                        }
                        else -> 0
                    }
                    binding.channelList.scrollToPosition(idx)
                    binding.channelList.layoutManager?.findViewByPosition(idx)?.requestFocus()
                }
            }
        }
    }

    /** 播放当前频道，并记录 URL 以便下次恢复（对标参考 `HistoryDaoX.updateChannel`）。 */
    private fun playCurrent() {        val vod = currentVod ?: return
        // 任何换台/重播入口先收掉卡顿换线确认弹窗（弹窗开着时用户换台=已自行处置）
        dismissStallSwitchLineDialog()
        mainHandler.removeCallbacks(switchChannelRunnable)
        // 换频道（含首次进入）：停滞自动重载计数清零；同频道刷新/自动重载不清（防循环）
        if (vod.url != stallWatchChannelUrl) {
            stallWatchChannelUrl = vod.url
            stallRecoveryCount = 0
            nativeErrorCount = 0
            // 官方线路正在使用的官方链接（央视频/央视网）随换台复位，由 startOfficialLine 重设
            activeOfficialUrl = null
            // 新切台周期：链尾绕回首线的资格重置（每周期只自动回一次，防降级循环）
            firstLineRetryUsedForChannel = false
            // 假档校验状态随频道重置（换台才重置；同频道降档重播不重置，防降档循环）
            qualityVerifiedForChannel = false
            qualityFallbackDone = false
            // 自动降档只作用于发生卡顿的那个频道：换台回到最高档（遥控画质按钮已移除，
            // 不再有用户手选档），否则某个台卡顿降档后，后续切到的所有频道都会被拖在低档
            cctvQualityProvider.resetToTop()
            AppLog.i(TAG, "playCurrent: 换台画质档复位至最高档 ${cctvQualityProvider.current.label}")
            // 逐频道手选线路记忆回填（issue#206 方案A）：换台/冷启动首播时，记忆线路仍
            // 在可播链上则优先从记忆线路起播（记忆优先于 filterHevc 无硬解兜底落点）；
            // 已失效不回填也不删记忆（源可能恢复），照常走默认链序。仅新频道触发：同
            // 频道自动降级/链尾绕回重播（url 未变）不回填，自动降级永不写记忆。
            val rememberedLine = MarmotLinePrefs.get(this, vod.name)
            val restoredLine = LineSelector.applyRememberedLine(vod, deviceSupportsHevc, rememberedLine)
            if (restoredLine != null) {
                if (vod.line != restoredLine) {
                    AppLog.i(TAG, "playCurrent: 回填手选线路记忆 ${vod.name} ${vod.line} -> $restoredLine")
                    vod.line = restoredLine
                }
            } else {
                // 无手选记忆：默认央视频优先（defaultLine 取可播链序 ysp→cctv→hd→net 的首个可播档）
                vod.line = LineSelector.defaultLine(vod, deviceSupportsHevc)
            }
        }
        // 同频道换线重播（线路级降级/手选线路）：上一线路的报错不应计入本线路——错误计数
        // 与假档校验状态清零，防止从央视频换到央视网后第一次报错就被当成连续错误
        if (vod.url == stallWatchChannelUrl && vod.line != lastStartedLine) {
            nativeErrorCount = 0
            qualityVerifiedForChannel = false
            qualityFallbackDone = false
        }
        // 线路分发（2026-12-30 四线路）：按 vod.line 取实际播放目标（hd=url 档 / net=net 档
        // 字段 / ysp、cctv=官方链接走页面链路分支），net 缺失回退 hd 时把实际档回写 vod.line，
        // 保证起播失败的降级链从实际失败档起算（见 LineSelector）。
        val target = LineSelector.playTargetFor(vod)
        vod.line = target.line
        // CCTV 直播频道（tv.cctv.com/live/）：优先原生直拉流（vdn 解析 + H5e 原生解密 +
        // ExoPlayer 播放，issue#106 阶段二——WebView 内 JS 解密跟不上是盒子卡顿/先声后画的根因）；
        // 央视频频道（yangshipin.cn/tv/home?pid=，超清/卫视组）：CMG 三步签名链 + 有状态
        // wasm 解密原生直拉（同开关「直播极速模式」）；
        // 原生关闭或失败时回退 WebView 自构 HTML（createLivePlayer，画质可切，对标 v1.5.8）；
        // 其它频道：维持原 Marmot 方式（加载完整页面 + tv.user.js 劫持）。
        // 官方线（ysp=央视频 / cctv=央视网，2026-12-30 拆分）：各线路单候选起播
        // （见 startOfficialLine），失败沿 ysp→cctv→hd→net 线路级降级——失败回退/熔断都
        // 锚定实际在播链接 activeOfficialUrl（不能用 currentVod.url：那是云端直链，
        // 提不到 channelId/pid）。
        val channelId = extractCctvChannelId(target.url)
        if (target.line == LineSelector.LINE_YSP || target.line == LineSelector.LINE_CCTV) {
            startOfficialLine(vod, target.line)
        } else if (channelId != null && nativeLiveEnabled) {
            AppLog.i(TAG, "playCurrent: CCTV 原生直拉 channelId=$channelId quality=${cctvQualityProvider.current.label}")
            startNativeLive(channelId, cctvQualityProvider.current)
        } else {
            val cmgPid = com.mytvb.feature.cctv.cmg.CmgChannelCatalog.pidFromUrl(target.url)
            val cmgCnlid = cmgPid?.let { com.mytvb.feature.cctv.cmg.CmgChannelCatalog.cnlidOf(it) }
            if (cmgPid != null && cmgCnlid != null && nativeLiveEnabled) {
                AppLog.i(TAG, "playCurrent: 央视频原生直拉 pid=$cmgPid cnlid=$cmgCnlid name=${vod.name}")
                startCmgNativeLive(cmgPid, cmgCnlid)
            } else if (channelId != null) {
                playCctvViaWebView(channelId)
            } else if (target.url.contains(".m3u8", ignoreCase = true) || target.flv) {
                // 云端精选源（HLS/FLV 直链）：原生 ExoPlayer 直拉，不走央视 vdn 解密链
                AppLog.i(TAG, "playCurrent: 云端直链 line=${target.line} " +
                    "${if (target.flv) "FLV" else "HLS"} url=${target.url.take(80)}")
                startDirectHlsLive(target.url, target.ua, target.flv)
            } else {
                AppLog.i(TAG, "playCurrent: Marmot 模式 url=${target.url}")
                // 非 CCTV 整页劫持：先显示全黑遮罩，并确保遮罩真正绘制上屏后再加载官网网页，
                // 避免 WebView 首帧快于遮罩布局导致官网网页闪现
                stopNativeLivePlayer()
                showVideoCover {
                    webEngine?.loadUrl(target.url)
                }
            }
        }
        showLiveName(vod.name)
        // 播放UI若还显示着，同步刷新控制栏标题
        if (isControllerShowing) updateControllerTitle()
        // 记录本次实际起播线路（同频道换线重播时的清零判据，见上方换线清零段）
        lastStartedLine = vod.line
        // 记录上次观看频道
        CctvPlayerPrefs.setLastChannelUrl(this, vod.url)
    }

    /**
     * 官方线路起播（2026-12-30 线路级拆分，央视频/央视网各自单候选）：
     * - line=ysp（央视频）：yangshipin 链接走 CMG 原生（nativeLiveEnabled 且 pid/cnlid 齐备，
     *   本会话未熔断）；极速模式关或查不到 cnlid 时整页 WebView 劫持央视频页。
     * - line=cctv（央视网）：tv.cctv.com 链接走 vdn 原生（nativeLiveEnabled 且本会话未熔断），
     *   否则回退 WebView 自构 HTML。
     * 线路链接取不到或会话已熔断时调 [fallbackToNextLine] 降级下一线。实际在播链接记入
     * [activeOfficialUrl]，供失败回退/熔断/假档校验锚定（合并频道 currentVod.url 是云端
     * 直链，不可用）。
     */
    private fun startOfficialLine(vod: Vod, line: String) {
        if (line == LineSelector.LINE_CCTV) {
            val url = LineSelector.cctvUrl(vod)
            if (url.isNullOrEmpty()) {
                fallbackToNextLine("央视网线路无链接")
                return
            }
            activeOfficialUrl = url
            val channelId = extractCctvChannelId(url)
            if (channelId != null && nativeLiveEnabled && !vdnNativeBrokenForSession) {
                AppLog.i(TAG, "playCurrent: 央视网原生直拉(vdn) channelId=$channelId quality=${cctvQualityProvider.current.label}")
                startNativeLive(channelId, cctvQualityProvider.current)
            } else if (channelId != null) {
                playCctvViaWebView(channelId)
            } else {
                // 链接提不到 channelId（异常形态）：整页劫持兜底
                AppLog.i(TAG, "playCurrent: Marmot 模式 url=${url.take(80)}")
                stopNativeLivePlayer()
                showVideoCover {
                    webEngine?.loadUrl(url)
                }
            }
            return
        }
        // line == LINE_YSP（央视频）
        val url = LineSelector.yspUrl(vod)
        if (url.isNullOrEmpty()) {
            fallbackToNextLine("央视频线路无链接")
            return
        }
        val cmgPid = com.mytvb.feature.cctv.cmg.CmgChannelCatalog.pidFromUrl(url)
        val cmgCnlid = cmgPid?.let { com.mytvb.feature.cctv.cmg.CmgChannelCatalog.cnlidOf(it) }
        if (nativeLiveEnabled && cmgPid != null && cmgCnlid != null) {
            if (cmgNativeBrokenForSession) {
                fallbackToNextLine("央视频已熔断")
                return
            }
            activeOfficialUrl = url
            AppLog.i(TAG, "playCurrent: 央视频原生直拉(CMG) pid=$cmgPid cnlid=$cmgCnlid name=${vod.name}")
            startCmgNativeLive(cmgPid, cmgCnlid)
        } else {
            // 极速模式关或查不到 cnlid：整页 WebView 劫持央视频页。先显示全黑遮罩，并确保
            // 遮罩真正绘制上屏后再加载官网网页，避免 WebView 首帧快于遮罩布局导致官网网页闪现
            activeOfficialUrl = url
            AppLog.i(TAG, "playCurrent: Marmot 模式 url=${url.take(80)}")
            stopNativeLivePlayer()
            showVideoCover {
                webEngine?.loadUrl(url)
            }
        }
    }

    // ==================== CCTV 原生直拉流（issue#106 阶段二） ====================

    /** 原生直播 ExoPlayer 实例（独立于 B 站点播池）。 */
    private var nativePlayer: androidx.media3.exoplayer.ExoPlayer? = null

    /** 原生起播协程（vdn 解析 + 播放器组装）。 */
    private var nativeLiveJob: kotlinx.coroutines.Job? = null

    /** 原生路径起播超时（无首帧回退 WebView）。 */
    private val nativeStartupTimeoutRunnable = Runnable { onNativeStartupTimeout() }

    /** 原生路径 BUFFERING 停滞监测（对标 WebView 路径的 stallWatchRunnable）。 */
    private val nativeStallRunnable = object : Runnable {
        override fun run() {
            val player = nativePlayer ?: return
            if (player.playWhenReady && player.playbackState == androidx.media3.common.Player.STATE_BUFFERING) {
                if (nativeBufferingSinceMs == 0L) {
                    nativeBufferingSinceMs = android.os.SystemClock.elapsedRealtime()
                } else if (android.os.SystemClock.elapsedRealtime() - nativeBufferingSinceMs >= STALL_RECOVER_THRESHOLD_MS) {
                    nativeBufferingSinceMs = 0L
                    recoverNativeStall()
                    return
                }
            } else {
                nativeBufferingSinceMs = 0L
            }
            mainHandler.postDelayed(this, STALL_WATCH_INTERVAL_MS)
        }
    }
    private var nativeBufferingSinceMs = 0L

    /** 云端直链 BUFFERING 停滞监测：慢速源缓冲耗尽后数据仍缓续到达（无 error 无读超时），
     *  播放器永久 BUFFERING 无人干预（issue#193 凤凰 FLV 源限速 15KB/s 实测冻死画面）。 */
    private val directHlsStallRunnable = object : Runnable {
        override fun run() {
            val player = nativePlayer ?: return
            if (player.playWhenReady && player.playbackState == androidx.media3.common.Player.STATE_BUFFERING) {
                if (directBufferingSinceMs == 0L) {
                    directBufferingSinceMs = android.os.SystemClock.elapsedRealtime()
                } else if (android.os.SystemClock.elapsedRealtime() - directBufferingSinceMs >= STALL_RECOVER_THRESHOLD_MS) {
                    directBufferingSinceMs = 0L
                    recoverDirectHlsStall()
                    return
                }
            } else {
                directBufferingSinceMs = 0L
            }
            mainHandler.postDelayed(this, STALL_WATCH_INTERVAL_MS)
        }
    }
    private var directBufferingSinceMs = 0L

    /** 当前是否云端直链形态（凤凰 FLV/HLS 直链）：hideVideoCover 据此选直链停滞监测，
     *  防止 CCTV 的 nativeStall 监测在直链频道上误触发、与 directStall 互抢恢复计数。 */
    private var directHlsActive = false

    /** 直链本线路是否已出过首帧：起播失败（error/超时且未出首帧）与播放中失败的分流判据，
     *  起播失败走线路降级（fallbackToNextLine），播放中失败走现有限次重播。 */
    private var directHlsFirstFrame = false

    /** 直链起播超时（无首帧→线路降级），节奏与 CCTV 原生 NATIVE_STARTUP_TIMEOUT_MS 同款 12s。 */
    private val directHlsStartupTimeoutRunnable = Runnable {
        if (directHlsFirstFrame) return@Runnable
        AppLog.w(TAG, "云端直链起播超时（无首帧），尝试线路降级 line=${currentVod?.line}")
        if (!fallbackToNextLine("直链起播超时")) {
            // 链尾（三线全败）：遮罩保留不掀（掀盖会起停滞监测→重播同链路→循环），
            // 停监测后提示手动处理，不再自动循环
            mainHandler.removeCallbacks(hideVideoCoverRunnable)
            stopDirectHlsStallWatch()
            hideLiveNameCardNow()
            AppToast.show(this, R.string.marmot_stall_give_up)
        }
    }

    /** 原生连续错误计数（1 次重试、2 次回退 WebView；切台/手动刷新/同频道换线清零）。 */
    private var nativeErrorCount = 0

    /** 上次实际起播的线路（同频道换线重播时据此清错误计数/假档校验状态，随 playCurrent 更新）。 */
    private var lastStartedLine: String? = null

    /**
     * 假档校验（2026-11-30）：本频道是否已校验过实际解码分辨率（只校验首帧一次）。
     * 换台重置、同频道降档重播不重置。
     */
    private var qualityVerifiedForChannel = false

    /** 假档校验：本频道是否已回落过一次（最多一次，防多档连续降档/循环）。 */
    private var qualityFallbackDone = false

    /** 假档回落重播中：旧播放器紧随其后到达的首帧不掀盖，遮罩保持到新播放器出画，避免露出假档画面。 */
    private var qualityFallbackReplaying = false

    /** 本会话内已确认 1080p 变体为假档的频道 id：再次起播时直接降一档解析，免每次先踩假档再重播。 */
    private val fake1080Channels = HashSet<String>()

    /** 本次会话内 CCTV（vdn）原生是否已被熔断（解析失败/连续错误后不再尝试，直至重进页面）。 */
    private var vdnNativeBrokenForSession = false

    /** 本次会话内央视频（CMG）原生是否已被熔断。与 vdn 链路故障域独立、互不连累（issue#160）。 */
    private var cmgNativeBrokenForSession = false

    /**
     * 官方线路（ysp=央视频 / cctv=央视网）当前实际在播的官方链接（换台复位）。
     * 合并频道的失败回退/重试/熔断/假档校验都从这里提取形态（currentVod.url 是云端直链，
     * 提不到 channelId/pid，用它会把回退打在错误的链路上），见 [startOfficialLine]。
     */
    private var activeOfficialUrl: String? = null

    /** 按当前实际在播链接熔断对应链路：tv.cctv.com 链接熔断 vdn，央视频/其它熔断 CMG。 */
    private fun markNativeBrokenForCurrentChannel() {
        if (extractCctvChannelId(activeOfficialUrl ?: currentVod?.url.orEmpty()) != null) {
            vdnNativeBrokenForSession = true
        } else {
            cmgNativeBrokenForSession = true
        }
    }

    /** 「CCTV直播原生直拉」开关（默认开；关闭后恒走 WebView 自构 HTML 老路径）。 */
    private val nativeLiveEnabled: Boolean by lazy {
        val stored = appSettings.getCachedString(KEY_CCTV_NATIVE_LIVE, null)
        // 存储值"开/关"口径，与设置页 toggle 一致；未设置=默认开
        stored == null || stored == "开"
    }

    /** WebView 回退路径：自构 HTML + createLivePlayer（原 playCurrent CCTV 分支逻辑）。 */
    private fun playCctvViaWebView(channelId: String) {
        stopNativeLivePlayer()
        val baseUrl = "https://tv.cctv.com/live/$channelId/m/" +
            "#${com.mytvb.feature.marmot.web.MarmotSystemWebViewClient.MYBILI_CCTV_NATIVE_MARKER}"
        val html = buildCctvPlayerHtml(channelId, cctvQualityProvider.current)
        AppLog.i(TAG, "playCctvViaWebView: channelId=$channelId quality=${cctvQualityProvider.current.label}")
        // 自构 HTML 同样要走遮罩：官方 liveplayer.js 初始化期间会显示自家 UI（大播放钮 +
        // 红色 loading 圈），起播失败/慢时还会露出官方错误组件——轮询到 <video> 时间轴
        // 真正推进再掀开（切画质重建页面时也顺带盖住换流空窗）
        showVideoCover {
            webEngine?.loadDataWithBaseURL(baseUrl, html)
        }
    }

    /** 原生直拉失败回退：熔断本会话原生路径并走 WebView。 */
    private fun fallbackToWebView(channelId: String, reason: String) {
        AppLog.w(TAG, "原生直拉回退 WebView：$reason")
        vdnNativeBrokenForSession = true
        playCctvViaWebView(channelId)
    }

    /**
     * 云端精选源直链 HLS 原生播放（不经 vdn 解析/解密，普通 ExoPlayer + HttpDataSource）。
     * 首帧回调掀盖；失败只提示不自动回退（直链源没有 WebView 回退路径）。
     */
    private fun startDirectHlsLive(url: String, ua: String = "", flv: Boolean = false) {
        showVideoCover(pollWeb = false) {
            stopNativeLivePlayer()
            binding.webviewWrapper.visibility = View.GONE
            binding.nativePlayerView.visibility = View.VISIBLE
            val httpFactory = androidx.media3.datasource.DefaultHttpDataSource.Factory()
                .setDefaultRequestProperties(
                    mapOf("User-Agent" to ua.ifEmpty { "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36" })
                )
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(8_000)
                .setReadTimeoutMs(8_000)
            val loadControl = androidx.media3.exoplayer.DefaultLoadControl.Builder()
                .setBufferDurationsMs(10_000, 30_000, 1_500, 4_000)
                .build()
            // issue#203 问题③：注入带 FFmpeg 兜底 + 解码回退的 RenderersFactory（与点播侧
            // PlayerInstancePool 对齐）。直链源音轨实测为 MP2 等非 AAC 编码，裸 Builder 无
            // 扩展解码器时设备 MediaCodec 不认就会跳轨无声。
            val player = androidx.media3.exoplayer.ExoPlayer.Builder(this@MarmotLiveActivity)
                .setRenderersFactory(
                    com.mytvb.feature.player.PlayerInstancePool.createRenderersFactory(this@MarmotLiveActivity)
                )
                .setMediaSourceFactory(
                    androidx.media3.exoplayer.source.DefaultMediaSourceFactory(httpFactory)
                )
                .setLoadControl(loadControl)
                .build()
                .also(PlayerPlaybackPolicy::apply)
            nativePlayer = player
            // stopNativeLivePlayer 刚把标记清掉（同块内先停旧播放器），此刻重新立起直链形态
            directHlsActive = true
            binding.nativePlayerView.player = player
            player.addListener(directHlsListener)
            player.addAnalyticsListener(nativeAnalyticsListener)
            attachPlaybackSession()
            player.setMediaItem(
                androidx.media3.common.MediaItem.Builder()
                    .setUri(url)
                    .setMimeType(
                        if (flv) androidx.media3.common.MimeTypes.VIDEO_FLV
                        else androidx.media3.common.MimeTypes.APPLICATION_M3U8
                    )
                    .build()
            )
            player.playWhenReady = true
            player.prepare()
            // 本线路起播判定计时：首帧出即撤；12s 无首帧视为本线路起播失败→沿链降级
            directHlsFirstFrame = false
            mainHandler.removeCallbacks(directHlsStartupTimeoutRunnable)
            mainHandler.postDelayed(directHlsStartupTimeoutRunnable, NATIVE_STARTUP_TIMEOUT_MS)
            AppLog.i(TAG, "云端直链起播 ${if (flv) "FLV" else "HLS"} url=${url.take(80)} ua=${ua.ifEmpty { "默认" }}")
        }
    }

    /** 直链 HLS 播放器监听（失败只提示，不接央视的 vdn 回退链）。 */
    private val directHlsListener = object : androidx.media3.common.Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            val name = when (playbackState) {
                androidx.media3.common.Player.STATE_IDLE -> "IDLE"
                androidx.media3.common.Player.STATE_BUFFERING -> "BUFFERING"
                androidx.media3.common.Player.STATE_READY -> "READY"
                androidx.media3.common.Player.STATE_ENDED -> "ENDED"
                else -> "$playbackState"
            }
            AppLog.i(TAG, "directHls state=$name")
            // 信息卡状态联动（仅卡片可见时生效）：BUFFERING 转「缓冲中」，READY 转「直播播放中」启 3s 计时
            when (playbackState) {
                androidx.media3.common.Player.STATE_BUFFERING -> enterCardBuffering()
                androidx.media3.common.Player.STATE_READY -> enterCardPlaying()
                else -> {}
            }
            if (playbackState == androidx.media3.common.Player.STATE_ENDED) {
                // 直播流被服务器断开（签名入口的 txTime 过期/推流中断）时 ExoPlayer 走
                // ENDED 而非报错，BUFFERING 停滞监测抓不到——按停滞恢复同款限次重播
                AppLog.w(TAG, "云端直链直播流 ENDED（断流），自动重播")
                recoverDirectHlsStall()
            }
        }

        override fun onRenderedFirstFrame() {
            // 本线路起播成功：撤起播超时、立起播成功标记（之后的 error/断流归播放中失败，
            // 走现有限次重播而非线路降级）
            directHlsFirstFrame = true
            mainHandler.removeCallbacks(directHlsStartupTimeoutRunnable)
            enterCardPlaying()
            if (binding.videoCover.visibility == View.VISIBLE) {
                AppLog.i(TAG, "云端直链首帧，掀盖")
                hideVideoCover()
            }
            startDirectHlsStallWatch()
        }

        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
            // HEVC 源在无 HEVC 解码器的设备上会走到这里（MediaCodec 找不到解码器）
            AppLog.e(TAG, "云端直链播放错误: ${error.errorCodeName} ${error.message}")
            // 播放错误立即隐藏信息卡（降级重播由 playCurrent→showLiveName 按缓冲态重新拉起）
            hideLiveNameCardNow()
            // 起播阶段失败（未出首帧）：不再原地限次重播（同链路重播大概率同样失败），
            // 直接沿 ysp→cctv→hd→net 降级；链尾走下方现有放弃提示，不循环
            if (!directHlsFirstFrame) {
                hideVideoCover()
                if (!fallbackToNextLine("起播失败 ${error.errorCodeName}")) {
                    stopDirectHlsStallWatch()
                    AppToast.show(this@MarmotLiveActivity, "该源无法播放: ${error.errorCodeName}")
                }
                return
            }
            hideVideoCover()
            // 播放中失败：与 BUFFERING 停滞共用限次重播（issue#193 凤凰香港限速形态）；
            // 计满后不再原地放弃，弹确认弹窗提示手动换线（issue#199，用户确认才切）
            if (stallRecoveryCount < STALL_MAX_AUTO_RECOVERY) {
                recoverDirectHlsStall()
            } else {
                stopDirectHlsStallWatch()
                promptStallSwitchLine()
            }
        }
    }

    /**
     * 起播失败沿线路链降级（ysp→cctv→hd→net，[LineSelector.nextLineAfter] 从当前
     * 实际失败档继续往下）：切 [Vod.line] 并重播当前频道，toast 提示已切到的线路；
     * 显示名相同的切换（hd↔net 降级，对外都是「网络」，[LineSelector.sameDisplayLine]）
     * 不弹 toast——用户视角线路没变；返回 false=当前已是链尾（全部线路失败且首线重试
     * 兜底也用掉/不可用），调用方走现有放弃提示、不再循环。
     */
    private fun fallbackToNextLine(reason: String): Boolean {
        val vod = currentVod ?: return false
        val from = vod.line
        val next = LineSelector.nextLineAfter(vod, deviceSupportsHevc, vod.line)
        if (next == null) {
            // 链尾兜底绕回：全部线路失败时切回首线重播一次（源瞬时故障，大概率已恢复）。
            // shouldRetryFirstLine 约束链尾+非首线失败+首线可播，配合本切台周期只回一次的
            // 标记（换台/手选线清）防止降级死循环
            val first = LineSelector.firstLine(vod, deviceSupportsHevc)
            if (first != null &&
                LineSelector.shouldRetryFirstLine(vod, deviceSupportsHevc, vod.line, firstLineRetryUsedForChannel)
            ) {
                firstLineRetryUsedForChannel = true
                AppLog.w(TAG, "线路降级: 链尾绕回首线 ${vod.name} $from -> $first（$reason）")
                vod.line = first
                if (!LineSelector.sameDisplayLine(from, first)) {
                    AppToast.show(this, getString(R.string.marmot_line_switched_fmt, lineLabel(first)))
                }
                playCurrent()
                return true
            }
            AppLog.w(TAG, "线路降级: 无更多线路（$reason）line=${vod.line}")
            return false
        }
        AppLog.w(TAG, "线路降级: ${vod.name} $from -> $next（$reason）")
        vod.line = next
        if (!LineSelector.sameDisplayLine(from, next)) {
            AppToast.show(this, getString(R.string.marmot_line_switched_fmt, lineLabel(next)))
        }
        playCurrent()
        return true
    }

    /**
     * 原生直拉主流程：遮罩 → vdn 解析（b= 窗口锁档）→ ExoPlayer + H5e 解密 DataSource。
     * 首帧回调掀盖；12s 无首帧或连续播放错误先降级线路、无下一线才回退 WebView。
     *
     * 起播体经 showVideoCover(deferAfterShown = false) 同步执行，不依赖遮罩可见性：
     * 假档回落重播（verifyQualityIsReal → startNativeLive(720P)）时，旧播放器的首帧回调
     * 会在重播请求之后紧随掀盖（hideVideoCover），若起播体走 videoCover.post 排队，会因
     * 「遮罩已掀开」判定不成立被静默丢弃，旧播放器未 stop、假档流一直播不回落。
     *
     * 会话内假档频道记忆（fake1080Channels）：该频道已确认 1080p 变体为假档时，P1080
     * 请求直接按降一档后的档位解析起播，不再每次切回都先踩假档再回落重播。回落重播
     * 期间（qualityFallbackReplaying）旧播放器紧随到达的首帧
     * 不掀盖，遮罩保持到新播放器出画（stopNativeLivePlayer 释放旧播放器后标志复位）。
     */
    private fun startNativeLive(channelId: String, requested: com.mytvb.feature.cctv.CctvLiveQuality) {
        if (vdnNativeBrokenForSession) {
            stopNativeLivePlayer()
            playCctvViaWebView(channelId)
            return
        }
        // 会话内假档频道记忆：P1080 请求且该频道已确认 1080p 变体为假档时，直接降一档
        // 解析起播（并同步校验标记，跳过假档校验），免每次先踩假档再回落重播闪屏。
        val quality = if (
            requested == com.mytvb.feature.cctv.CctvLiveQuality.P1080 &&
            channelId in fake1080Channels &&
            cctvQualityProvider.fallbackToRealTier()
        ) {
            qualityVerifiedForChannel = true
            qualityFallbackDone = true
            AppLog.i(TAG, "画质: $channelId 本会话已确认 1080p 为假档，直接按 ${cctvQualityProvider.current.label} 起播")
            cctvQualityProvider.current
        } else requested
        // 旧播放器保持到新台解析成功再释放（issue#106 换台提速）：release 耗时移出换台
        // 关键路径，与 vdn 解析并行；解析期间旧画面在遮罩之下保持，失败回退时由
        // fallbackToWebView → playCctvViaWebView 内的 stop 处置旧播放器。
        // 取消上一轮解析 job（快速连按换台）：原由 stopNativeLivePlayer 开头承担，
        // 延迟释放后须显式取消，防两轮解析并发以后完成者播错频道
        nativeLiveJob?.cancel()
        showVideoCover(pollWeb = false, deferAfterShown = false) {
            nativeLiveJob = CoroutineScope(Dispatchers.Main).launch {
                val stream = try {
                    com.mytvb.feature.cctv.h5e.CctvVdnResolver.resolveLive(channelId, quality)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    // 被新一轮换台/退出取消：静默终止，不得走回退（否则旧频道被误拉起 WebView）
                    return@launch
                } catch (e: Exception) {
                    if (isFinishing || isDestroyed) return@launch
                    AppLog.e(TAG, "vdn 解析失败 channel=$channelId: ${e.message}")
                    fallbackToWebView(channelId, "vdn ${e.message}")
                    return@launch
                }
                if (isFinishing || isDestroyed) return@launch
                // 解析成功：此刻才释放旧播放器并切换视图形态（原生视图顶替 WebView，遮罩之下用户无感）
                stopNativeLivePlayer()
                binding.webviewWrapper.visibility = View.GONE
                // 原生起播即停掉旧 WebView 的页面媒体，避免页内双源叠加出声
                webEngine?.onPause()
                binding.nativePlayerView.visibility = View.VISIBLE
                // 锁档选 URL：选定成功只把该档唯一变体的 media playlist 绝对 URL 交给
                // ExoPlayer（绕开 ABR 自选变体——网宿等 CDN 不认 b= 参数时自选会播 360p）；
                // 选定失败回退按档位改窗的 master URL（CDN 收窗兜底，与旧行为一致）。
                // P1080 只选到 <3000k 的变体即无真 1080p 变体（原「保持当前档并跳过假档
                // 校验」语义迁移到这），跳过假档校验避免无谓重播。
                var playUrl: String
                if (stream.selectedMediaUrl != null) {
                    playUrl = stream.selectedMediaUrl
                    AppLog.i(TAG, "画质: 锁定变体 ${stream.selectedBandwidthKbps}k ${stream.selectedResolution ?: "?"} 档位=${quality.label}")
                    if (quality == com.mytvb.feature.cctv.CctvLiveQuality.P1080 && stream.selectedBandwidthKbps in 1..2999) {
                        qualityVerifiedForChannel = true
                        AppLog.i(TAG, "画质: 频道无 1080p 变体（最高 ${stream.maxVariantKbps}k），保持当前档")
                    }
                } else {
                    // 兜底：变体选定失败（宽窗口 master 拉取失败或窗口内无变体），CDN 收窗
                    // 旧行为原样保留——P1080 且有真 1080p 变体（最高 ≥3000k）时把 b= 窗口收
                    // 成 3200-9999 单选 1080p 变体，否则不动窗口并跳过假档校验
                    playUrl = stream.hlsUrl
                    if (quality == com.mytvb.feature.cctv.CctvLiveQuality.P1080) {
                        if (stream.maxVariantKbps >= 3000) {
                            playUrl = playUrl.replace(
                                Regex("([?&])b=\\d+-\\d+"), "$1b=3200-9999"
                            )
                            AppLog.i(TAG, "画质: 频道有 1080p 变体（最高 ${stream.maxVariantKbps}k），窗口单选 1080p")
                        } else {
                            qualityVerifiedForChannel = true
                            AppLog.i(TAG, "画质: 频道无 1080p 变体（最高 ${stream.maxVariantKbps}k），保持当前档")
                        }
                    }
                    AppLog.w(TAG, "画质: 变体选定失败，回退 master URL")
                }
                // 起播预取（与播放器构建/prepare 并行）：预取与 ExoPlayer 同一个请求 URL——
                // 清单+尾部 2 分片（已解密）入一次性交接缓存，ExoPlayer 首个清单/分片请求即
                // 命中——把清单往返与首段下载解密从起播关键路径移除（借鉴 nTv startup gate）
                com.mytvb.feature.cctv.h5e.CctvLivePrefetcher.prefetchAsync(playUrl, stream.referer)
                val httpFactory = androidx.media3.datasource.DefaultHttpDataSource.Factory()
                    .setDefaultRequestProperties(mapOf("Referer" to stream.referer))
                    .setAllowCrossProtocolRedirects(true)
                    .setConnectTimeoutMs(8_000)
                    .setReadTimeoutMs(8_000)
                val dsFactory = com.mytvb.feature.cctv.h5e.CctvH5eDataSource.Factory(httpFactory)
                // 直播缓冲调优（实测标定）：CCTV 媒体清单滑窗仅 3 分片=12s（服务端每 4s
                // 淘汰最老分片），targetOffset 不能超过窗口——15s 无处可退会致播放点钉死
                // 淘汰线，周期性微 BUFFERING（0.2~1s 一次=用户感知卡顿）。
                // targetOffset 8s：播放点距淘汰线恒留 4s（一分片下载+解密耗时）；
                // 起播门槛 1.5s：预取器已把尾段解密就绪，起播无需攒 4s（首段 4s 到手即播）；
                // 二次缓冲门槛保持 4s（网络抖动时多攒一分片，防连环 BUFFERING）。
                val loadControl = androidx.media3.exoplayer.DefaultLoadControl.Builder()
                    .setBufferDurationsMs(
                        /* minBufferMs = */ 10_000,
                        /* maxBufferMs = */ 15_000,
                        /* bufferForPlaybackMs = */ 1_500,
                        /* bufferForPlaybackAfterRebufferMs = */ 4_000
                    )
                    .build()
                // issue#203 问题③：与直链/CMG 处同款，注入 FFmpeg 兜底 RenderersFactory（防
                // 非 AAC 音轨在设备 MediaCodec 不认时跳轨无声），与点播侧配置对齐。
                val player = androidx.media3.exoplayer.ExoPlayer.Builder(this@MarmotLiveActivity)
                    .setRenderersFactory(
                        com.mytvb.feature.player.PlayerInstancePool.createRenderersFactory(this@MarmotLiveActivity)
                    )
                    .setMediaSourceFactory(
                        androidx.media3.exoplayer.source.DefaultMediaSourceFactory(dsFactory)
                    )
                    .setLoadControl(loadControl)
                    .build()
                    .also(PlayerPlaybackPolicy::apply)
                nativePlayer = player
                binding.nativePlayerView.player = player
                attachPlaybackSession()
                player.addListener(nativePlayerListener)
                player.addAnalyticsListener(nativeAnalyticsListener)
                val mediaItem = androidx.media3.common.MediaItem.Builder()
                    .setUri(playUrl)
                    .setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8)
                    // 直播边沿退让（实测窗口 12s）：targetOffset 8s 在窗口内且距淘汰线恒留
                    // 一分片余量（4s）；6~10s 区间内 media3 自动微速维持目标偏移
                    .setLiveConfiguration(
                        androidx.media3.common.MediaItem.LiveConfiguration.Builder()
                            .setTargetOffsetMs(8_000)
                            .setMinOffsetMs(6_000)
                            .setMaxOffsetMs(10_000)
                            .build()
                    )
                    .build()
                player.setMediaItem(mediaItem)
                player.playWhenReady = true
                player.prepare()
                mainHandler.postDelayed(nativeStartupTimeoutRunnable, NATIVE_STARTUP_TIMEOUT_MS)
                AppLog.i(TAG, "原生直拉已起播请求 url=${playUrl.take(80)}")
            }
        }
    }

    /**
     * 央视频（yangshipin）原生直拉主流程：遮罩 → 三步签名链（auth→open/token→
     * get_live_info，纯 HTTP + wasm JNI）→ 配置 CMG 解密会话（自造 tag + 服务器校准
     * 时钟）→ ExoPlayer + [com.mytvb.feature.cctv.cmg.CmgDataSource]。
     * 首帧掀盖；超时/连续错误先降级线路、无下一线才回退 WebView（同 CCTV 原生的重试与熔断节奏）。
     */
    private fun startCmgNativeLive(pid: String, cnlid: String) {
        if (cmgNativeBrokenForSession) {
            stopNativeLivePlayer()
            fallbackCurrentToWebView("央视频原生已被熔断")
            return
        }
        // 同 CCTV 原生路径：旧播放器延迟到三步签名链解析成功后释放（issue#106 换台提速）
        nativeLiveJob?.cancel()
        showVideoCover(pollWeb = false) {
            nativeLiveJob = CoroutineScope(Dispatchers.Main).launch {
                val stream = try {
                    com.mytvb.feature.cctv.cmg.CmgLiveStreamResolver.resolveLive(
                        this@MarmotLiveActivity, pid, cnlid
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    return@launch
                } catch (e: Exception) {
                    if (isFinishing || isDestroyed) return@launch
                    AppLog.e(TAG, "CMG 解析失败 pid=$pid: ${e.message}")
                    fallbackCurrentToWebView("CMG ${e.message}")
                    return@launch
                }
                if (isFinishing || isDestroyed) return@launch
                // 解析成功：此刻才释放旧播放器并切换视图形态
                stopNativeLivePlayer()
                binding.webviewWrapper.visibility = View.GONE
                // 原生起播即停掉旧 WebView 的页面媒体，避免页内双源叠加出声
                webEngine?.onPause()
                binding.nativePlayerView.visibility = View.VISIBLE
                // 配置 CMG 解密会话（自造 tag + 服务器时钟偏移 + 播放页 href）
                runCatching {
                    com.mytvb.feature.cctv.cmg.CmgNativeBridge.configureSession(
                        stream.playerTag, stream.clockOffsetMs,
                        "https://www.yangshipin.cn/tv/home?pid=$pid"
                    )
                }.onFailure {
                    AppLog.e(TAG, "CMG configureSession 异常", it)
                }
                val httpFactory = androidx.media3.datasource.DefaultHttpDataSource.Factory()
                    .setDefaultRequestProperties(
                        mapOf(
                            "Referer" to com.mytvb.feature.cctv.cmg.CmgLiveStreamResolver.REFERER,
                            "Origin" to "https://www.yangshipin.cn",
                            "User-Agent" to com.mytvb.feature.cctv.cmg.CmgLiveStreamResolver.DESKTOP_USER_AGENT
                        )
                    )
                    .setAllowCrossProtocolRedirects(true)
                    .setConnectTimeoutMs(8_000)
                    .setReadTimeoutMs(8_000)
                val dsFactory = com.mytvb.feature.cctv.cmg.CmgDataSource.Factory(httpFactory)
                val loadControl = androidx.media3.exoplayer.DefaultLoadControl.Builder()
                    .setBufferDurationsMs(10_000, 15_000, 4_000, 4_000)
                    .build()
                // issue#203 问题③：与直链/vdn 处同款，注入 FFmpeg 兜底 RenderersFactory（防
                // 非 AAC 音轨在设备 MediaCodec 不认时跳轨无声），与点播侧配置对齐。
                val player = androidx.media3.exoplayer.ExoPlayer.Builder(this@MarmotLiveActivity)
                    .setRenderersFactory(
                        com.mytvb.feature.player.PlayerInstancePool.createRenderersFactory(this@MarmotLiveActivity)
                    )
                    .setMediaSourceFactory(
                        androidx.media3.exoplayer.source.DefaultMediaSourceFactory(dsFactory)
                    )
                    .setLoadControl(loadControl)
                    .build()
                    .also(PlayerPlaybackPolicy::apply)
                nativePlayer = player
                binding.nativePlayerView.player = player
                attachPlaybackSession()
                player.addListener(nativePlayerListener)
                player.addAnalyticsListener(nativeAnalyticsListener)
                val mediaItem = androidx.media3.common.MediaItem.Builder()
                    .setUri(stream.hlsUrl)
                    .setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8)
                    .build()
                player.setMediaItem(mediaItem)
                player.playWhenReady = true
                player.prepare()
                mainHandler.postDelayed(nativeStartupTimeoutRunnable, NATIVE_STARTUP_TIMEOUT_MS)
                AppLog.i(TAG, "央视频原生直拉已起播请求 url=${stream.hlsUrl.take(90)} tag=${stream.playerTag}")
            }
        }
    }

    /**
     * 原生直拉回退：官方线路（ysp/cctv）失败先做线路级降级（fallbackToNextLine，
     * 沿 ysp→cctv→hd→net），没有下一线时才按当前实际在播链接形态回退 WebView——
     * CCTV 走自构 HTML，央视频/其它走整页 WebView。熔断本会话原生路径。
     */
    private fun fallbackCurrentToWebView(reason: String) {
        // 官方线路失败先降级下一线，成功则本轮到此为止（原 official 线内部回落已改为线路级降级）
        val vod = currentVod
        if (vod != null && (vod.line == LineSelector.LINE_YSP || vod.line == LineSelector.LINE_CCTV) &&
            fallbackToNextLine(reason)
        ) {
            return
        }
        AppLog.w(TAG, "原生直拉回退 WebView：$reason")
        markNativeBrokenForCurrentChannel()
        val url = activeOfficialUrl ?: currentVod?.url.orEmpty()
        val channelId = extractCctvChannelId(url)
        if (channelId != null) {
            playCctvViaWebView(channelId)
        } else {
            stopNativeLivePlayer()
            showVideoCover {
                webEngine?.loadUrl(url)
            }
        }
    }

    /** 依当前实际在播链接重启原生播放（错误重试/起播超时/停滞恢复共用入口）。 */
    private fun restartNativeForCurrentChannel(): Boolean {
        val url = activeOfficialUrl ?: currentVod?.url.orEmpty()
        val channelId = extractCctvChannelId(url)
        if (channelId != null) {
            startNativeLive(channelId, cctvQualityProvider.current)
            return true
        }
        val pid = com.mytvb.feature.cctv.cmg.CmgChannelCatalog.pidFromUrl(url)
        val cnlid = pid?.let { com.mytvb.feature.cctv.cmg.CmgChannelCatalog.cnlidOf(it) }
        if (pid != null && cnlid != null) {
            startCmgNativeLive(pid, cnlid)
            return true
        }
        return false
    }

    /** 原生播放诊断：丢帧/解码器（卡顿归因=网络 BUFFERING vs 解码渲染丢帧）。 */
    private val nativeAnalyticsListener = object : androidx.media3.exoplayer.analytics.AnalyticsListener {
        override fun onDroppedVideoFrames(
            eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
            droppedFrames: Int,
            elapsedMs: Long
        ) {
            if (droppedFrames > 0) {
                AppLog.w(TAG, "nativePlayer 丢帧 dropped=$droppedFrames elapsed=${elapsedMs}ms")
            }
        }

        override fun onVideoDecoderInitialized(
            eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long
        ) {
            AppLog.i(TAG, "nativePlayer 解码器=$decoderName")
        }

        /**
         * 实际解码尺寸（issue#132 画质核对）：频道间变体表存在"高码率档=低清流别名"的假档，
         * master 声明的 RESOLUTION 不可信，只有解码器拿到的尺寸才是真实画质。
         */
        override fun onVideoSizeChanged(
            eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
            videoSize: androidx.media3.common.VideoSize
        ) {
            AppLog.i(
                TAG,
                "nativePlayer 视频尺寸 ${videoSize.width}x${videoSize.height} " +
                    "par=${videoSize.pixelWidthHeightRatio}"
            )
            verifyQualityIsReal(videoSize.height)
            // 信息卡显示中则刷新画质小字：换台瞬间读到的是旧流尺寸，真实解码尺寸到位后覆盖
            if (binding.marmotInfoCard.visibility == View.VISIBLE) updateCardTechInfo()
        }
    }

    /** 原生播放事件：首帧掀盖 / 错误重试与回退。 */
    private val nativePlayerListener = object : androidx.media3.common.Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            // 状态流转可观测（2=BUFFERING/3=READY）：BUFFERING→READY 往返一次即一次播放卡顿
            val name = when (playbackState) {
                androidx.media3.common.Player.STATE_IDLE -> "IDLE"
                androidx.media3.common.Player.STATE_BUFFERING -> "BUFFERING"
                androidx.media3.common.Player.STATE_READY -> "READY"
                androidx.media3.common.Player.STATE_ENDED -> "ENDED"
                else -> "$playbackState"
            }
            AppLog.i(TAG, "nativePlayer state=$name")
            // 信息卡状态联动（仅卡片可见时生效）：BUFFERING 转「缓冲中」，READY 转「直播播放中」启 3s 计时
            when (playbackState) {
                androidx.media3.common.Player.STATE_BUFFERING -> enterCardBuffering()
                androidx.media3.common.Player.STATE_READY -> enterCardPlaying()
                else -> {}
            }
        }

        override fun onRenderedFirstFrame() {
            mainHandler.removeCallbacks(nativeStartupTimeoutRunnable)
            if (qualityFallbackReplaying) {
                AppLog.i(TAG, "假档回落重播中，旧播放器首帧不掀盖")
                return
            }
            enterCardPlaying()
            if (binding.videoCover.visibility == View.VISIBLE) {
                AppLog.i(TAG, "原生直拉首帧，掀盖")
                hideVideoCover()
            }
            if (nativeBufferingSinceMs != 0L) nativeBufferingSinceMs = 0L
        }

        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
            AppLog.e(TAG, "原生直拉播放错误 count=$nativeErrorCount: ${error.errorCodeName}")
            // 播放错误立即隐藏信息卡（重试/回退 WebView 成功起播后由 playCurrent 重新拉起）
            hideLiveNameCardNow()
            nativeErrorCount++
            if (nativeErrorCount <= 1) {
                if (!restartNativeForCurrentChannel()) {
                    fallbackCurrentToWebView("连续播放错误 ${error.errorCodeName}")
                }
            } else {
                fallbackCurrentToWebView("连续播放错误 ${error.errorCodeName}")
            }
        }
    }

    private fun onNativeStartupTimeout() {
        // 官方线路（ysp/cctv）起播超时且还有下一线：不再浪费 12s 重试，直接降级下一线
        // （fallbackCurrentToWebView 内部先走线路级降级 fallbackToNextLine）
        val vod = currentVod
        if (vod != null && (vod.line == LineSelector.LINE_YSP || vod.line == LineSelector.LINE_CCTV) &&
            LineSelector.nextLineAfter(vod, deviceSupportsHevc, vod.line) != null
        ) {
            fallbackCurrentToWebView("官方线路起播超时")
            return
        }
        // 12s 无首帧：一次重试机会，再超时回退 WebView（老盒子解码慢时 WebView 路径反而能出）
        nativeErrorCount++
        if (nativeErrorCount <= 1) {
            AppLog.w(TAG, "原生直拉起播超时（无首帧），重试一次")
            if (!restartNativeForCurrentChannel()) {
                if (binding.videoCover.visibility == View.VISIBLE) hideVideoCover()
            }
        } else {
            fallbackCurrentToWebView("起播超时无首帧")
        }
    }

    /** 原生路径卡顿自动恢复：复用 WebView 路径的恢复计数与降档策略。 */
    private fun recoverNativeStall() {
        val name = currentVod?.name ?: "?"
        stallRecoveryCount++
        if (stallRecoveryCount > STALL_MAX_AUTO_RECOVERY) {
            AppLog.w(TAG, "nativeStall: 卡顿超自动重载上限 name=$name，停止监测等手动处理")
            stopNativeStallWatch()
            hideLiveNameCardNow()
            AppToast.show(this@MarmotLiveActivity, R.string.marmot_stall_give_up)
            return
        }
        AppLog.w(TAG, "nativeStall: 缓冲停滞 ${STALL_RECOVER_THRESHOLD_MS}ms 自动恢复 name=$name count=$stallRecoveryCount")
        AppToast.show(this@MarmotLiveActivity, R.string.marmot_stall_auto_recover)
        // 降档仅对 vdn 央视组有意义（CMG 央视频组 fhd 单档）
        if (stallRecoveryCount >= 2 && extractCctvChannelId(activeOfficialUrl ?: currentVod?.url.orEmpty()) != null
            && cctvQualityProvider.dropForRecovery()) {
            AppLog.i(TAG, "nativeStall: 自动降档至 ${cctvQualityProvider.current.label} 后重载")
        }
        restartNativeForCurrentChannel()
    }

    private fun startNativeStallWatch() {
        stopNativeStallWatch()
        nativeBufferingSinceMs = 0L
        mainHandler.postDelayed(nativeStallRunnable, STALL_WATCH_INTERVAL_MS)
    }

    private fun stopNativeStallWatch() {
        mainHandler.removeCallbacks(nativeStallRunnable)
        nativeBufferingSinceMs = 0L
    }

    /** 云端直链停滞恢复：BUFFERING 停滞超阈值或播放错误时重播当前台（换台清零、超限弹窗
     *  提示手动换线，计数与 WebView/native 路径共用 stallRecoveryCount——同一时刻只有一条
     *  链路在播）。 */
    private fun recoverDirectHlsStall() {
        val name = currentVod?.name ?: "?"
        stallRecoveryCount++
        if (stallRecoveryCount > STALL_MAX_AUTO_RECOVERY) {
            AppLog.w(TAG, "directStall: 停滞超自动恢复上限 name=$name，停止监测并提示换线")
            stopDirectHlsStallWatch()
            hideLiveNameCardNow()
            promptStallSwitchLine()
            return
        }
        AppLog.w(TAG, "directStall: 直链停滞 ${STALL_RECOVER_THRESHOLD_MS}ms 自动重播 name=$name count=$stallRecoveryCount")
        AppToast.show(this, R.string.marmot_stall_auto_recover)
        playCurrent()
    }

    private fun startDirectHlsStallWatch() {
        stopDirectHlsStallWatch()
        mainHandler.postDelayed(directHlsStallRunnable, STALL_WATCH_INTERVAL_MS)
    }

    private fun stopDirectHlsStallWatch() {
        mainHandler.removeCallbacks(directHlsStallRunnable)
        directBufferingSinceMs = 0L
    }

    // ==================== 卡顿超限换线确认弹窗（issue#199，不自动换线） ====================

    /** 卡顿超限换线确认弹窗（在显示中持引用；换台 playCurrent / 退出 onDestroy 统一 dismiss）。 */
    private var stallSwitchLineDialog: AppCompatDialog? = null

    /**
     * 卡顿重播超限时的换线目标：新链序下一条可播档（[LineSelector.nextLineAfter]）；
     * 链尾时与 [fallbackToNextLine] 兜底同款判定绕回首线；无任何可切目标
     * （单线频道/兜底资格已用尽）返回 null，调用方维持放弃提示。
     */
    private fun stallSwitchTargetLine(): String? {
        val vod = currentVod ?: return null
        LineSelector.nextLineAfter(vod, deviceSupportsHevc, vod.line)?.let { return it }
        return if (LineSelector.shouldRetryFirstLine(vod, deviceSupportsHevc, vod.line, firstLineRetryUsedForChannel)) {
            LineSelector.firstLine(vod, deviceSupportsHevc)
        } else null
    }

    /**
     * 直链播放中卡顿自动重播超限（3 次后仍失败）：由放弃 toast 改为确认弹窗——
     * 「当前线路卡顿，是否切换到<目标线路名>？」确认走 [fallbackToNextLine] 换线
     * （链尾时走其内置的绕回首线兜底）；取消/BACK/点暗区只关弹窗，保持放弃态
     * 不换线。不自动换：换不换线由用户拍板（issue#199）。
     */
    private fun promptStallSwitchLine() {
        if (stallSwitchLineDialog?.isShowing == true) return
        val target = stallSwitchTargetLine()
        if (target == null) {
            AppLog.w(TAG, "directStall: 无可切线路，维持放弃提示 line=${currentVod?.line}")
            AppToast.show(this, R.string.marmot_stall_give_up)
            return
        }
        AppLog.w(TAG, "directStall: 重播超限，提示手动换线 line=${currentVod?.line} -> $target")
        stallSwitchLineDialog = buildStallSwitchLineDialog(lineLabel(target)).also { dialog ->
            try {
                dialog.show()
            } catch (t: Throwable) {
                // Activity 恰在销毁等极端场景 show 抛 BadToken：复位引用退回放弃态
                AppLog.w(TAG, "stallSwitchLine dialog show failed: ${t.message}")
                stallSwitchLineDialog = null
                AppToast.show(this, R.string.marmot_stall_give_up)
            }
        }
    }

    /** 构建换线确认弹窗（双按钮确认弹窗，与更新确认弹窗同款纯代码结构 + 窗口适配）。 */
    private fun buildStallSwitchLineDialog(targetLabel: String): AppCompatDialog {
        UiScale.ensureApplied(resources)
        val px40 = resources.getDimensionPixelSize(R.dimen.px40)
        val px35 = resources.getDimensionPixelSize(R.dimen.px35)
        val px20 = resources.getDimensionPixelSize(R.dimen.px20)
        val px18 = resources.getDimensionPixelSize(R.dimen.px18)
        val px16 = resources.getDimensionPixelSize(R.dimen.px16)
        val px14 = resources.getDimensionPixelSize(R.dimen.px14)
        val px10 = resources.getDimensionPixelSize(R.dimen.px10)
        val textColor = resolveThemedTextColor(this, android.R.attr.textColorPrimary, 0xFFEEEEEE.toInt())
        val dialog = AppCompatDialog(this, R.style.DialogTheme)
        dialog.setCanceledOnTouchOutside(true)
        dialog.setOnDismissListener { stallSwitchLineDialog = null }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.dialog_background)
            isClickable = true
            setOnClickListener { dialog.dismiss() }
        }
        root.addView(ScaledTextView(this).apply {
            text = getString(R.string.marmot_stall_switch_line_title)
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.px36))
            setTypeface(null, android.graphics.Typeface.BOLD)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(px40, px35, px40, px20)
            layoutParams = lp
        })
        root.addView(View(this).apply {
            setBackgroundColor(0x1FFFFFFF)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                resources.getDimensionPixelSize(R.dimen.px2)
            )
            lp.setMargins(px18, 0, px18, 0)
            layoutParams = lp
        })
        root.addView(ScaledTextView(this).apply {
            text = getString(R.string.marmot_stall_switch_line_prompt, targetLabel)
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.px30))
            setLineSpacing(resources.getDimension(R.dimen.px6), 1f)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(px40, px20, px40, 0)
            layoutParams = lp
        })
        val actionContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(px18, px20, px18, px18)
            layoutParams = lp
        }
        // 「取消」安全侧 + 「切换线路」主操作；确认走 fallbackToNextLine（含链尾绕回首线兜底）
        listOf(
            getString(R.string.cancel) to { dialog.dismiss() },
            getString(R.string.marmot_stall_switch_line_confirm) to {
                dialog.dismiss()
                fallbackToNextLine("卡顿确认换线")
            }
        ).forEach { (text, action) ->
            val button = ScaledTextView(this).apply {
                this.text = text
                setTextColor(textColor)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.px32))
                setPadding(px16, px14, px16, px14)
                isClickable = true
                isFocusable = true
                setOnClickListener { action() }
                setBackgroundResource(R.drawable.bg_dialog_button)
            }
            actionContainer.addView(
                button,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(px10, 0, px10, 0) }
            )
        }
        root.addView(actionContainer)
        DialogWindowFit.overlay(
            dialog,
            DialogWindowFit.wrapContentInScroll(this, root),
            resources.getDimensionPixelSize(R.dimen.px800),
            tag = "stallSwitchLine"
        )
        // TV 弹窗惯例显式落焦点（UpdateFlowDialog 同款 post 等首次布局）：
        // 默认落「切换线路」主操作，OK 键一下即换；取消是退路
        dialog.setOnShowListener {
            root.post {
                (actionContainer.getChildAt(1) as? View)?.requestFocus()
            }
        }
        return dialog
    }

    /** 关闭换线确认弹窗（换台/退出直播页清理；幂等，未显示时为空操作）。 */
    private fun dismissStallSwitchLineDialog() {
        stallSwitchLineDialog?.dismiss()
    }

    /**
     * 假档校验（2026-11-30）：master 清单声明的分辨率不可信——个别频道的变体名不副实
     * （如声明 1280x720 实际解码 960x540）。首帧出画后按实际解码高度与档位声明比对
     * （容差见 [CctvLiveQuality.isRealDecode]），不达标则回落一档重播（每频道最多一次），
     * 保证用户看到的画质与所选档位相符。P1080 档的「有无 1080p 变体」已在 startNativeLive
     * 起播前按 maxVariantKbps 预判，此处只兜底真·假档。
     *
     * 回落重播期间置 qualityFallbackReplaying 抑制旧播放器紧随到达的首帧掀盖（否则旧
     * 假档画面会先出画闪现，约 1s 后才被新档位画面取代），并把频道 id 记入
     * fake1080Channels（会话内记忆）：同频道再次起播时 startNativeLive 直接按降档结果
     * 解析，免反复踩假档。
     */
    private fun verifyQualityIsReal(actualHeight: Int) {
        if (actualHeight <= 0 || qualityVerifiedForChannel) return
        // 只对 vdn 播放做假档校验（channelId 提不出=CMG/直链等非 vdn 播放，直接跳过，
        // 不对它们做降档副作用——4 档画质链只对央视网 vdn 流有意义）
        val channelId = extractCctvChannelId(activeOfficialUrl ?: currentVod?.url.orEmpty())
        if (channelId == null) return
        val quality = cctvQualityProvider.current
        if (quality.isRealDecode(actualHeight)) {
            qualityVerifiedForChannel = true
            AppLog.i(TAG, "画质校验通过: 档位=${quality.label} 实际=${actualHeight}p")
            return
        }
        qualityVerifiedForChannel = true
        if (qualityFallbackDone) {
            AppLog.w(TAG, "画质校验: 档位=${quality.label} 实际=${actualHeight}p 不符，但已回落过一次，不再降")
            return
        }
        qualityFallbackDone = true
        if (!cctvQualityProvider.fallbackToRealTier()) {
            AppLog.w(TAG, "画质校验: 档位=${quality.label} 实际=${actualHeight}p 不符，已无可降档位")
            return
        }
        val after = cctvQualityProvider.current
        AppLog.w(TAG, "画质校验: 档位=${quality.label} 实际=${actualHeight}p 为假档，回落 ${after.label} 重播")
        if (nativeLiveEnabled) {
            qualityFallbackReplaying = true
            fake1080Channels += channelId
            startNativeLive(channelId, after)
        }
    }

    /** 停止并释放原生播放器（切台到 WebView/其它频道、退出页面时）。 */
    private fun stopNativeLivePlayer() {
        qualityFallbackReplaying = false
        nativeLiveJob?.cancel()
        nativeLiveJob = null
        mainHandler.removeCallbacks(nativeStartupTimeoutRunnable)
        stopNativeStallWatch()
        // 云端直链的停滞监测与起播超时随播放器一起停（切台/退出/回 WebView 都经过这里）
        stopDirectHlsStallWatch()
        mainHandler.removeCallbacks(directHlsStartupTimeoutRunnable)
        directHlsActive = false
        com.mytvb.feature.cctv.h5e.CctvH5eDecryptor.cancelPendingDecrypts()
        // 切台/退出：清掉上一轮的预取交接缓存（旧频道分片与已解密数据），
        // 既防新频道误命中，也立即归还那几 MB 字节数组。
        com.mytvb.feature.cctv.h5e.CctvLivePrefetcher.cancel()
        // 分片解密失败计数是静态表（key=分片 URL），此前只有 CCTV 影视页会清；
        // 直播切台/退出不重置的话，长会话看过的每个失败分片都留一条。
        com.mytvb.feature.cctv.h5e.CctvH5eDataSource.resetTrapFailures()
        // CMG 会话整体复位（含 forced tag/时钟与 wasm 堆），防旧频道状态泄入下一次解密
        runCatching { com.mytvb.feature.cctv.cmg.CmgNativeBridge.resetSession() }
            .onFailure { AppLog.w(TAG, "CMG resetSession 异常: ${it.message}") }
        nativePlayer?.run {
            removeListener(nativePlayerListener)
            release()
        }
        nativePlayer = null
        binding.nativePlayerView.player = null
        // 还原视图形态：WebView 重新承担播放（WebView/卫视整页路径需要）
        if (binding.webviewWrapper.visibility != View.VISIBLE) {
            binding.webviewWrapper.visibility = View.VISIBLE
        }
        if (binding.nativePlayerView.visibility != View.GONE) {
            binding.nativePlayerView.visibility = View.GONE
        }
    }

    /** 当前是否处于原生直拉形态（决定掀盖后用哪套停滞监测、切台时的清理路径）。 */
    private fun isNativeLiveActive(): Boolean =
        nativePlayer != null && binding.nativePlayerView.visibility == View.VISIBLE


    /**
     * 构造 CCTV 直播播放 HTML（对标 v1.5.8 `CctvPlayerActivity.buildPlayerHtml`）。
     *
     * 加载 CCTV 官方 liveplayer.js，调 `createLivePlayer({t: channelId})` 初始化播放器。
     * 画质：官方脚本已忽略 br 参数，真正切流靠 [CctvLiveQualityHook] 改写 master 清单
     * 请求的 `b=` 码率窗口（整页重建 = hook 按新档位注入，详见 [CctvLiveQuality]）。
     */
    @SuppressLint("SetJavaScriptEnabled")
    private fun buildCctvPlayerHtml(channelId: String, quality: CctvLiveQuality): String {
        val scriptTags = CCTV_PLAYER_SCRIPTS.joinToString("\n") { url ->
            """              <script src="$url"></script>"""
        }
        return """
            <!doctype html>
            <html>
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
              <title>MyTVB $channelId</title>
              <style>
                html,body,#player{width:100%;height:100%;margin:0;padding:0;background:#000;overflow:hidden;}
                #player{position:fixed;left:0;top:0;z-index:1;}
                video,canvas,object,embed,iframe{
                  position:fixed!important;left:0!important;top:0!important;
                  width:100vw!important;height:100vh!important;max-width:none!important;max-height:none!important;
                  object-fit:contain!important;background:#000!important;
                }
              </style>
$scriptTags
            </head>
            <body>
              <div id="player"></div>
              <script>
                ${CctvLiveQualityHook.script(quality.bRange)}
                (function() {
                  var channel = '$channelId';
                  function size() {
                    return {
                      w: Math.max(document.documentElement.clientWidth || 0, window.innerWidth || 0, 1280),
                      h: Math.max(document.documentElement.clientHeight || 0, window.innerHeight || 0, 720)
                    };
                  }
                  function start() {
                    if (typeof createLivePlayer !== 'function') {
                      console.log('mybili cctv wait createLivePlayer');
                      setTimeout(start, 300);
                      return;
                    }
                    var s = size();
                    var playerParas = {
                      divId: 'player', w: s.w, h: s.h, t: channel,
                      isAutoPlay: 'true', ruleVisible: 'false', br: '',
                      posterImg: '', isLive4k: 'false', isHttps: 'true', wmode: 'opaque',
                      hasBarrage: 'false', playerType: 'hw', webFullScreenOn: 'false',
                      isLeftBottom: 'false', jumpToApp: 'false', others: ''
                    };
                    console.log('mybili cctv createLivePlayer ' + channel + ' ' + s.w + 'x' + s.h + ' target=${quality.label}');
                    createLivePlayer(playerParas);
                    // 画质验证上报：起播后上报实际流分辨率，用于核对码率窗口是否真正切流
                    // （切换无效时各档上报的分辨率会相同）。60s 未起播打一条诊断。
                    var reported = false;
                    var t0 = Date.now();
                    var infoTimer = setInterval(function() {
                      try {
                        var v = document.getElementsByTagName('video')[0];
                        if (!reported && v && (v.videoWidth || 0) > 0 && !v.paused) {
                          reported = true;
                          console.log('mybili cctv videoInfo channel=' + channel + ' target=${quality.label} ' +
                            v.videoWidth + 'x' + v.videoHeight +
                            ' src=' + (v.currentSrc || v.src || ''));
                          clearInterval(infoTimer);
                          return;
                        }
                        if (Date.now() - t0 > 60000) {
                          console.log('mybili cctv videoInfo timeout channel=' + channel + ' target=${quality.label} video=' +
                            (v ? ((v.videoWidth || 0) + 'x' + (v.videoHeight || 0) + ' paused=' + !!v.paused) : 'none'));
                          clearInterval(infoTimer);
                        }
                      } catch (e) {}
                    }, 500);
                  }
                  window.addEventListener('resize', function() {
                    var v = document.getElementsByTagName('video')[0];
                    if (v) { v.play && v.play().catch(function(){}); }
                  });
                  start();
                })();
              </script>
            </body>
            </html>
        """.trimIndent()
    }

    /** 信息卡状态行三态。 */
    private enum class CardPhase {
        /** 加载中：切台/重播入口起、播放器尚未进入 BUFFERING（含解析/取址阶段）。 */
        LOADING,
        /** 缓冲中：ExoPlayer STATE_BUFFERING。 */
        BUFFERING,
        /** 直播播放中：STATE_READY / 首帧 / WebView 掀盖。 */
        PLAYING
    }

    /** 信息卡当前状态行阶段（状态回调去重用），[showLiveName] 换台重置为 [CardPhase.LOADING]。 */
    private var cardPhase = CardPhase.LOADING

    /** 状态行行尾缓冲转圈（代码按比例创建插入 [BufferSpinnerView]，XML 不占位）。 */
    private var cardSpinner: BufferSpinnerView? = null

    /**
     * 切台信息卡自动隐藏任务：仅「直播播放中」态挂 [LIVE_NAME_CARD_VISIBLE_MS] 计时；
     * 加载中/缓冲中态不自动隐藏（2026-12 用户裁决：一直显示直到能播或出错）。
     */
    private val hideLiveNameRunnable = Runnable {
        binding.marmotInfoCard.visibility = View.GONE
    }

    /**
     * 切台提示信息卡（替代原 AppToast 纯文本）：填频道名/EPG/画质小字并按 marmot_root
     * 实测宽比例定尺寸后显示。切台先按「加载中」态展示（**不启动自动隐藏计时**，防
     * 起播慢时卡片空转消失），BUFFERING 后由 [enterCardBuffering] 切「缓冲中」，转
     * READY/首帧/掀盖后由 [enterCardPlaying] 切「直播播放中」并启动
     * [LIVE_NAME_CARD_VISIBLE_MS] 自动隐藏；播放错误/放弃恢复路径由 [hideLiveNameCardNow]
     * 收卡。EPG/画质查不到的行对应 View 隐藏，不占位。
     */
    private fun showLiveName(name: String) {
        val vod = currentVod
        binding.cardChannelName.text = name
        updateCardEpg(vod)
        updateCardTechInfo()
        applyCardMetrics()
        binding.marmotInfoCard.visibility = View.VISIBLE
        // 新一轮切台：强制回「加载中」态（重置去重标记并清掉可能残留的隐藏计时）
        enterCardLoading()
    }

    /**
     * 状态行文本：状态词 + 「 · 线路 n/n」（zh「直播播放中 · 线路 1/1」/ en
     * 「Now playing live · Line 1/1」形，拼接词序按各语言 strings 习惯）。
     */
    private fun cardStatusText(phase: CardPhase): String =
        getString(
            when (phase) {
                CardPhase.LOADING -> R.string.marmot_card_loading
                CardPhase.BUFFERING -> R.string.marmot_card_buffering
                CardPhase.PLAYING -> R.string.marmot_card_playing
            }
        ) + " · " + cardLineText()

    /**
     * 「线路 n/n」数据源：[LineSelector.displayLines] 返回该频道**实际拥有且设备可播**
     * 的对外线路（ysp/cctv/net 三档，hd 折叠进 net，云端源解析挂载的真实多线数据），
     * 当前位次按 [LineSelector.sameDisplayLine] 折叠口径取 [Vod.line]（内部 hd/net 同为
     * 「网络」档）在表中的下标。表空（纯页面链路频道/异常态）如实显示 1/1，不硬造多线路。
     */
    private fun cardLineText(): String {
        val vod = currentVod
        val lines = if (vod != null) LineSelector.displayLines(vod, deviceSupportsHevc) else emptyList()
        val idx = vod?.line?.let { line -> lines.indexOfFirst { LineSelector.sameDisplayLine(it, line) } } ?: -1
        return getString(R.string.marmot_card_line_fmt, idx + 1, max(lines.size, 1))
    }

    /**
     * 信息卡切「加载中 · 线路 n/n」态（解析/取址阶段，播放器尚未进 BUFFERING）：
     * 行尾转圈亮起、取消可能残留的「直播播放中」隐藏计时。加载中态**不自动隐藏**，
     * 一直显示直到 BUFFERING / 能播 / 出错收卡；换台重入经 [showLiveName] 强制回本态。
     */
    private fun enterCardLoading() {
        if (binding.marmotInfoCard.visibility != View.VISIBLE) return
        cardPhase = CardPhase.LOADING
        binding.cardStatus.text = cardStatusText(CardPhase.LOADING)
        cardSpinner?.visibility = View.VISIBLE
        mainHandler.removeCallbacks(hideLiveNameRunnable)
    }

    /**
     * 信息卡切「缓冲中 · 线路 n/n」态：行尾转圈亮起、取消可能残留的隐藏计时。
     * 缓冲中态**不自动隐藏**（原 12s 兜底已撤，用户裁决：一直显示直到能播或出错）。
     * 仅卡片可见时生效（后台偶发 BUFFERING 不重新弹卡）；已在缓冲态时重复回调直接忽略。
     */
    private fun enterCardBuffering() {
        if (binding.marmotInfoCard.visibility != View.VISIBLE) return
        if (cardPhase == CardPhase.BUFFERING) return
        cardPhase = CardPhase.BUFFERING
        binding.cardStatus.text = cardStatusText(CardPhase.BUFFERING)
        cardSpinner?.visibility = View.VISIBLE
        mainHandler.removeCallbacks(hideLiveNameRunnable)
    }

    /**
     * 信息卡切「直播播放中 · 线路 n/n」态：转圈收起并启动 [LIVE_NAME_CARD_VISIBLE_MS]
     * 3s 计时。仅卡片可见时生效；READY/首帧/掀盖会连发，已是播放态时后续回调直接忽略
     * （不反复顺延 3s 窗口）。
     */
    private fun enterCardPlaying() {
        if (binding.marmotInfoCard.visibility != View.VISIBLE) return
        if (cardPhase == CardPhase.PLAYING) return
        cardPhase = CardPhase.PLAYING
        binding.cardStatus.text = cardStatusText(CardPhase.PLAYING)
        cardSpinner?.visibility = View.GONE
        mainHandler.removeCallbacks(hideLiveNameRunnable)
        mainHandler.postDelayed(hideLiveNameRunnable, LIVE_NAME_CARD_VISIBLE_MS)
    }

    /** 播放错误/放弃自动恢复时立即隐藏信息卡（后续重播成功由 [showLiveName] 重新拉起）。 */
    private fun hideLiveNameCardNow() {
        mainHandler.removeCallbacks(hideLiveNameRunnable)
        binding.marmotInfoCard.visibility = View.GONE
    }

    /**
     * 信息卡尺寸机制：按 marmot_root **实测宽度**等比换算后以
     * [TypedValue.COMPLEX_UNIT_PX] 直接设置，与 pxN 池/UiScale 密度链完全解耦。
     *
     * 背景：pxN 池已 dip 化且 UiScale 把 density 钉成「档位倍率 × 用户系数」
     * （横屏 1280×720 命中 1280×672 档倍率 0.667），px660 实渲染仅 ~440px，
     * 与对标目标（665px@1280 实测）整体偏小约 1.6 倍，且档位/用户缩放一变结果
     * 不可控——故不再赌 px 档位。基准取 1280 宽横屏实测值（1280 屏 k=1.0 时
     * 逐项等于目标）：卡宽 52%、内边距上 28 左右 32、频道名 36px 白粗、技术字 22px、
     * 状态/EPG 24px、分隔线 2px 上下距 20、转圈直径 24px（≈字高）、圆角 16px；
     * 竖屏（720 宽）按同比例缩小。幂等，每次显示前执行；root 未布局时延后重试。
     */
    private fun applyCardMetrics() {
        val root = binding.marmotRoot
        if (root.width <= 0) {
            // 首次进入尚未布局：等布局完成再算（幂等，多跑无害）。只按 attached 判定：
            // 页面销毁后 post 链自然断掉，不会对已回收视图空转
            if (root.isAttachedToWindow) root.post { applyCardMetrics() }
            return
        }
        val k = root.width / 1280f
        fun px(design: Int): Int = max(1, (design * k).roundToInt())
        val card = binding.marmotInfoCard
        (card.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.width = (root.width * 0.52f).roundToInt().coerceAtLeast(1)
            lp.bottomMargin = px(20)
            card.layoutParams = lp
        }
        card.setPadding(px(32), px(28), px(32), px(28))
        // 圆角随比例（mutate 防共享缓存 drawable 被改）
        (card.background?.mutate() as? GradientDrawable)?.cornerRadius = px(16).toFloat()

        binding.cardChannelName.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(36).toFloat())
        binding.cardTechInfo.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(22).toFloat())
        (binding.cardTechInfo.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.marginStart = px(18)
            binding.cardTechInfo.layoutParams = lp
        }
        (binding.cardDivider.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.height = px(2)
            lp.topMargin = px(20)
            lp.bottomMargin = px(20)
            binding.cardDivider.layoutParams = lp
        }
        binding.cardStatus.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(24).toFloat())
        binding.cardEpgNow.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(24).toFloat())
        binding.cardEpgNext.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(24).toFloat())
        (binding.cardEpgNow.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.topMargin = px(12)
            binding.cardEpgNow.layoutParams = lp
        }
        (binding.cardEpgNext.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.topMargin = px(12)
            binding.cardEpgNext.layoutParams = lp
        }
        ensureCardSpinner(px(24), px(10))
    }

    /** 确保状态行行尾的缓冲转圈已创建并按比例定尺寸（挂在 card_status_row 末尾）。 */
    private fun ensureCardSpinner(sizePx: Int, gapPx: Int) {
        val spinner = cardSpinner ?: BufferSpinnerView(this).also {
            cardSpinner = it
            binding.cardStatusRow.addView(it)
        }
        spinner.layoutParams = LinearLayout.LayoutParams(sizePx, sizePx).apply {
            marginStart = gapPx
        }
        spinner.visibility = if (cardPhase != CardPhase.PLAYING) View.VISIBLE else View.GONE
    }

    /**
     * 信息卡状态行行尾的小转圈（自绘弧线旋转，灰白）。
     *
     * 不用系统 ProgressBar：电视 ROM 常设「动画时长缩放=0」，属性/补间动画会被冻结
     * （progress_bar 处已有先例换 [com.mytvb.core.ui.view.BiliLoadingView]）。
     * 自绘用 postOnAnimation + 墙钟驱动不受影响；隐藏/离屏即停调度，零后台开销。
     */
    private class BufferSpinnerView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            color = COLOR
        }
        private val arcRect = RectF()

        private val frameTick = object : Runnable {
            override fun run() {
                if (!isShown) return
                invalidate()
                postOnAnimation(this)
            }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            paint.strokeWidth = max(1f, minOf(w, h) * 0.14f)
            val inset = paint.strokeWidth / 2f + 1f
            arcRect.set(inset, inset, w - inset, h - inset)
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            startLoop()
        }

        override fun onDetachedFromWindow() {
            stopLoop()
            super.onDetachedFromWindow()
        }

        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            syncLoop()
        }

        override fun onWindowVisibilityChanged(visibility: Int) {
            super.onWindowVisibilityChanged(visibility)
            syncLoop()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (arcRect.isEmpty) return
            // 墙钟驱动：~333°/s（一圈 1.08s），帧率波动只影响平滑度不影响速度
            val angle = (android.os.SystemClock.elapsedRealtime() % CYCLE_MS) * (360f / CYCLE_MS)
            canvas.drawArc(arcRect, angle, SWEEP_DEGREES, false, paint)
        }

        private fun shouldAnimate(): Boolean = isAttachedToWindow && isShown

        private fun syncLoop() {
            if (shouldAnimate()) startLoop() else stopLoop()
        }

        private fun startLoop() {
            removeCallbacks(frameTick)
            postOnAnimation(frameTick)
        }

        private fun stopLoop() {
            removeCallbacks(frameTick)
        }

        companion object {
            private val COLOR = 0x99FFFFFF.toInt()
            private const val CYCLE_MS = 1080L
            private const val SWEEP_DEGREES = 290f
        }
    }

    /**
     * 信息卡 EPG 两行「HH:mm-HH:mm 标题」（当前/下一期，时间格式同 [updateControllerEpg]）；
     * 频道无匹配或单条缺数据时对应行隐藏，不占位。
     */
    private fun updateCardEpg(vod: Vod?) {
        val nowNext = vod?.let { EpgSource.getNowNext(it.name) }
        val now = nowNext?.current
        if (now != null) {
            binding.cardEpgNow.text =
                epgClock(now.startEpoch) + "-" + epgClock(now.endEpoch) + " " + now.title
            binding.cardEpgNow.visibility = View.VISIBLE
        } else {
            binding.cardEpgNow.visibility = View.GONE
        }
        val next = nowNext?.next
        if (next != null) {
            binding.cardEpgNext.text =
                epgClock(next.startEpoch) + "-" + epgClock(next.endEpoch) + " " + next.title
            binding.cardEpgNext.visibility = View.VISIBLE
        } else {
            binding.cardEpgNext.visibility = View.GONE
        }
    }

    /**
     * 信息卡技术小字「1920×1080 · H264」：原生播放器运行时取解码尺寸 + sampleMimeType
     * 编码（video/avc→H264、video/hevc→H265，兜底云端标注 vod.codec）；
     * WebView 路径（nativePlayer 为空且无云端标注）整段隐藏，不占位。
     */
    private fun updateCardTechInfo() {
        val text = buildString {
            nativePlayer?.videoSize?.takeIf { it.width > 0 && it.height > 0 }?.let { vs ->
                append(vs.width).append("×").append(vs.height)
            }
            val codec = when (nativePlayer?.videoFormat?.sampleMimeType) {
                androidx.media3.common.MimeTypes.VIDEO_H265 -> "H265"
                androidx.media3.common.MimeTypes.VIDEO_H264 -> "H264"
                else -> currentVod?.codec?.takeIf { it.isNotBlank() }
            }
            if (codec != null) {
                if (isNotEmpty()) append(" · ")
                append(codec)
            }
        }
        val view = binding.cardTechInfo
        if (text.isEmpty()) {
            view.visibility = View.GONE
        } else {
            view.text = text
            view.visibility = View.VISIBLE
        }
    }

    /**
     * EPG 键缺口增量补解析（云端频道节目单兜底）。
     *
     * 根因：[EpgSource.ensureLoaded] 只按**进页时**的频道名快照过滤 e.xml
     * （initData 里 provinces 先于云端刷新任务定格），后台云端源热更合并进来的频道
     * （首装会话首拉 / 刷新晚于快照）不在过滤集内，EPG 内存表永远不含其归一键；
     * 且内存表进程级存活、24h 缓存窗口内 ensureLoaded 直接复用不重解析——
     * 缺口频道整个会话都查不到节目单，切台信息卡 EPG 两行始终隐藏。
     *
     * 修法：对当前频道列表中缺口（normKey 不在内存表）的频道，用磁盘缓存
     * （cloud_epg.xml，与 EpgSource 缓存同名）做一次增量解析并合并进内存表。
     * [EpgSource.parse]/[EpgSource.loadedTable] 为同模块 internal（单测入口）。
     * 无缺口 / 无缓存 / 解析失败一律静默返回——频道确实无节目数据就保持隐藏，
     * 不硬造；合并成功且信息卡在 4s 窗口内可见时补刷一次。
     * 已知边界：与 ensureLoaded 首次解析并发时，后完成的一方会整体覆盖内存表，
     * 本函数的增量可能被冲掉（罕见；下次冷启动快照已含云端频道，自然修复）。
     */
    private fun ensureEpgForProvinces() {
        val missing = provinces.asSequence()
            .flatMap { it.vods.asSequence() }
            .map { it.name }
            .filter { EpgSource.normEpgKey(it) !in EpgSource.loadedTable.keys }
            .toSet()
        if (missing.isEmpty()) return
        CoroutineScope(Dispatchers.Main).launch {
            val parsed = withContext(Dispatchers.IO) {
                runCatching {
                    val cache = File(filesDir, "cloud_epg.xml")
                    if (!cache.isFile || cache.length() == 0L) {
                        return@runCatching emptyMap<String, List<Programme>>()
                    }
                    EpgSource.parse(cache.readText(), missing)
                }.onFailure {
                    AppLog.w(TAG, "EPG 缺口补解析异常: ${it.javaClass.simpleName}: ${it.message}")
                }.getOrDefault(emptyMap<String, List<Programme>>())
            }
            if (parsed.isEmpty()) return@launch
            EpgSource.loadedTable = EpgSource.loadedTable + parsed
            AppLog.i(TAG, "EPG 缺口补解析: +${parsed.size} 频道（云端合并兜底）")
            if (binding.marmotInfoCard.visibility == View.VISIBLE) {
                updateCardEpg(currentVod)
            }
        }
    }

    // ==================== 全黑遮罩（非 CCTV 整页劫持加载期间盖住官网网页） ====================

    /** 遮罩最常驻时长：超过后强制移除，防止视频迟迟不出导致黑屏卡死。 */
    private val videoCoverTimeoutMs = 60_000L

    /**
     * 显示全黑遮罩盖住 WebView，避免非 CCTV 整页劫持加载期间闪现官网网页。
     *
     * 关键：用 [android.view.View.post] 确保遮罩**真正布局并绘制上屏**后再执行 [afterShown]
     * （通常是加载官网网页），从而彻底盖住网页的加载/渲染过程，杜绝首帧闪现。
     *
     * 遮罩显示期间同时显示居中的加载进度转圈（[binding.progressBar]），给用户明确的加载提示。
     * 视频就绪（[hideVideoCover] 由轮询检测到播放触发）或超时后自动移除。
     *
     * @param deferAfterShown 是否把 [afterShown] 用 post 推迟到遮罩上屏后再执行，默认 true。
     *   置 false 时前置逻辑照旧执行完后同步调用 [afterShown]，不依赖遮罩可见性。
     *   原生直拉路径（startNativeLive）的起播体不依赖遮罩可见性，必须置 false：
     *   假档回落重播时旧播放器的首帧回调会在重播请求之后紧随掀盖（hideVideoCover），
     *   post 的 afterShown 会因「遮罩已掀开」判定不成立而被静默丢弃，重播丢失、假档流一直播。
     */
    private fun showVideoCover(
        pollWeb: Boolean = true,
        deferAfterShown: Boolean = true,
        afterShown: (() -> Unit)? = null,
    ) {
        mainHandler.removeCallbacks(hideVideoCoverRunnable)
        // 盖回遮罩（切台/刷新/自动重载）即停停滞监测，避免与新一轮起播轮询并发误判
        stopStallWatch()
        stopNativeStallWatch()
        // 滑动切台飞出屏的画面层归位（遮罩即将盖住全屏，归零藏在遮罩后无感；
        // 遥控换台等非滑动路径位移本为 0，无副作用）
        resetPlayerSurfaceTranslation()
        if (binding.videoCover.visibility != View.VISIBLE) {
            binding.videoCover.visibility = View.VISIBLE
        }
        // 显示加载进度转圈（位于遮罩之上）；加载过程文字已按需求移除，仅留小电视图标/转圈
        binding.progressBar.visibility = View.VISIBLE
        // 定时兜底：防止某些源视频迟迟不出导致遮罩一直黑屏
        mainHandler.postDelayed(hideVideoCoverRunnable, videoCoverTimeoutMs)
        if (!deferAfterShown) {
            // 原生直拉重播路径：起播体不依赖遮罩可见性，同步执行，避免 post 排队后
            // 被旧播放器紧随的首帧回调掀盖（hideVideoCover）以条件不成立遭静默丢弃
            afterShown?.invoke()
            if (pollWeb) startVideoCoverPolling()
            return
        }
        // 遮罩绘制上屏后再执行 afterShown（loadUrl），确保网页全程在遮罩背后渲染
        binding.videoCover.post {
            if (binding.videoCover.visibility == View.VISIBLE) {
                afterShown?.invoke()
                // 遮罩期间持续轮询，按 <video> 是否创建/播放判定"正在加载网页/正在加载视频/就绪移除"；
                // 原生直拉路径（pollWeb=false）无网页可探，掀盖由 ExoPlayer 首帧回调主导
                if (pollWeb) startVideoCoverPolling()
            } else {
                AppLog.w(TAG, "showVideoCover: 遮罩已被掀开（疑似被首帧回调 hideVideoCover 抢先），afterShown 被静默丢弃")
            }
        }
    }

    /** 移除遮罩（视频就绪或超时），并停止视频播放轮询。 */
    private fun hideVideoCover() {
        mainHandler.removeCallbacks(hideVideoCoverRunnable)
        mainHandler.removeCallbacks(videoCoverPollRunnable)
        if (binding.videoCover.visibility != View.GONE) {
            binding.videoCover.visibility = View.GONE
        }
        // 遮罩移除时隐藏加载进度转圈
        binding.progressBar.visibility = View.GONE
        // 信息卡状态联动：WebView 路径无 ExoPlayer 回调，掀盖即视为播放中
        // （60s 兜底超时掀盖也走这里，交由停滞监测继续兜底恢复）
        enterCardPlaying()
        // 掀盖后进入播放停滞监测（60s 兜底掀盖也启动：画面虽未确认但交由监测兜底恢复）；
        // 云端直链走 directStall，CCTV 原生直拉走 ExoPlayer BUFFERING 监测，WebView 路径走 JS 时间轴轮询
        if (directHlsActive) startDirectHlsStallWatch()
        else if (isNativeLiveActive()) startNativeStallWatch()
        else startStallWatch()
    }

    private val hideVideoCoverRunnable = Runnable { hideVideoCover() }

    // ==================== 掀盖后播放停滞监测（自动重载） ====================

    /** 停滞监测是否在跑（掀盖后启动，盖回/切台时停止）。 */
    private var stallWatchRunning = false
    /** 连续停滞累计时长（currentTime 不增长且非暂停）。 */
    private var stallAccumulatedMs = 0L
    /** 上次轮询到的 currentTime（增长即恢复正常，清零累计）。 */
    private var stallLastTime = 0.0
    /** 当前频道内已自动重载次数（换频道清零，超限放弃自动恢复只提示）。 */
    private var stallRecoveryCount = 0
    /** 停滞监测锁定的频道 URL（用于换台时重置恢复计数）。 */
    private var stallWatchChannelUrl = ""
    /** 本切台周期是否已用过「链尾绕回首线」兜底（换台/手选线路时重置，每周期只回一次防循环）。 */
    private var firstLineRetryUsedForChannel = false

    /**
     * 掀盖后启动停滞监测：低频轮询 `<video>`，时间轴连续 [STALL_RECOVER_THRESHOLD_MS]
     * 不增长（且非网页层暂停）视为卡死，自动重载当前频道（走完整遮罩流程）。
     * 背景：issue#106 外贸盒子直播中途卡顿，此前掀盖后无任何监测，用户只能手动刷新。
     */
    private fun startStallWatch() {
        stopStallWatch()
        stallWatchRunning = true
        stallAccumulatedMs = 0L
        stallLastTime = 0.0
        mainHandler.postDelayed(stallWatchRunnable, STALL_WATCH_INTERVAL_MS)
    }

    private fun stopStallWatch() {
        stallWatchRunning = false
        mainHandler.removeCallbacks(stallWatchRunnable)
    }

    private val stallWatchRunnable: Runnable = object : Runnable {
        override fun run() {
            if (!stallWatchRunning) return
            webEngine?.evaluateJavascriptWithResult(
                // 返回 "currentTime|paused"：-1=无 video（页面异常/重建中）
                "(function(){try{var v=document.querySelector('video');" +
                    "if(!v){return '-1';}" +
                    "return (v.currentTime||0)+'|'+(v.paused?1:0);}catch(e){return '-1';}})();"
            ) { result ->
                if (!stallWatchRunning) return@evaluateJavascriptWithResult
                val parts = result?.trim()?.removeSurrounding("\"")?.split("|")
                val time = parts?.getOrNull(0)?.toDoubleOrNull()
                val paused = parts?.getOrNull(1) == "1"
                when {
                    // 无 video（异常态）：按停滞累计
                    time == null || time < 0 -> accumulateStall()
                    // 网页层被暂停（用户行为）：不算卡顿
                    paused -> resetStall()
                    // 时间轴在增长：播放正常
                    time > stallLastTime -> resetStall()
                    else -> accumulateStall()
                }
                stallLastTime = if (time != null && time >= 0) time else stallLastTime
                if (stallWatchRunning) {
                    mainHandler.postDelayed(stallWatchRunnable, STALL_WATCH_INTERVAL_MS)
                }
            }
        }
    }

    private fun resetStall() {
        stallAccumulatedMs = 0L
    }

    private fun accumulateStall() {
        stallAccumulatedMs += STALL_WATCH_INTERVAL_MS
        if (stallAccumulatedMs < STALL_RECOVER_THRESHOLD_MS) return
        stallAccumulatedMs = 0L
        stallRecoveryCount++
        val name = currentVod?.name ?: "?"
        if (stallRecoveryCount > STALL_MAX_AUTO_RECOVERY) {
            AppLog.w(TAG, "stallWatch: 卡顿超自动重载上限 name=$name，停止监测等手动处理")
            stopStallWatch()
            hideLiveNameCardNow()
            AppToast.show(this@MarmotLiveActivity, R.string.marmot_stall_give_up)
            return
        }
        AppLog.w(TAG, "stallWatch: 直播停滞 ${STALL_RECOVER_THRESHOLD_MS}ms 自动重载 name=$name count=$stallRecoveryCount")
        AppToast.show(this@MarmotLiveActivity, R.string.marmot_stall_auto_recover)
        // 第二次起自动降一档再重载（issue#106 盒子 H5e 解密吃力：降码率提高存活率；
        // 正常用户零感知——不卡不降，全局默认档不变）
        if (stallRecoveryCount >= 2 && cctvQualityProvider.dropForRecovery()) {
            AppLog.i(TAG, "stallWatch: 自动降档至 ${cctvQualityProvider.current.label} 后重载")
        }
        // playCurrent 会盖回遮罩（停监测），掀盖成功后重新启动监测
        playCurrent()
    }

    /** 轮询检测页面 `<video>` 是否真正开始播放（持续播放），一旦确认即移除遮罩（每 500ms 一次）。 */
    private fun startVideoCoverPolling() {
        videoCoverPlayingCount = 0
        videoCoverLastTime = 0.0
        mainHandler.removeCallbacks(videoCoverPollRunnable)
        mainHandler.post(videoCoverPollRunnable)
    }

    /** 视频连续播放检测计数（每次启动轮询重置）。 */
    private var videoCoverPlayingCount = 0

    /** 上一次轮询到的 <video> currentTime，用于判断时间轴是否在增长（真正在播放），避免静止误判。 */
    private var videoCoverLastTime = 0.0

    private val videoCoverPollRunnable: Runnable = object : Runnable {
        override fun run() {
            // 遮罩已移除则停止轮询
            if (binding.videoCover.visibility == View.GONE) return
            webEngine?.evaluateJavascriptWithResult(
                // 返回 <video> 的 currentTime：-1=无 video；0=有 video 未播（含尚未
                // 拿到画面数据：readyState<2 或无 videoWidth 或 totalVideoFrames=0——
                // 时间轴会假推进但首帧从未解码上屏，只看 currentTime 会过早掀盖，
                // issue#106「先出声音过段时间才出画面」即此类；totalVideoFrames>0
                // 表示至少一帧视频真解出来，掀盖必见画面）；
                // >0=时间轴（判断是否增长）
                "(function(){try{var v=document.querySelector('video');" +
                    "if(!v){return '-1';}" +
                    "var q=v.getVideoPlaybackQuality?v.getVideoPlaybackQuality():null;" +
                    "if(v.readyState<2||(v.videoWidth||0)===0||!q||!(q.totalVideoFrames>0)){return '0';}" +
                    "return (v.currentTime||0)+'';" +
                    "}catch(e){return '-1';}})();"
            ) { result ->
                val timeStr = result?.trim()?.removeSurrounding("\"")
                val time = timeStr?.toDoubleOrNull() ?: -1.0
                when {
                    // 页面尚未创建 <video>，仍处于网页加载阶段
                    time < 0 -> {
                        videoCoverPlayingCount = 0
                        videoCoverLastTime = 0.0
                    }
                    // 已创建 <video> 但尚未真正播放（currentTime 未前进）
                    time == 0.0 || time <= videoCoverLastTime -> {
                        videoCoverPlayingCount = 0
                        videoCoverLastTime = time
                    }
                    // 时间轴在增长，确认真正在播放；连续多次才移除遮罩，避免骨架/静止 video 误判
                    else -> {
                        videoCoverLastTime = time
                        if (++videoCoverPlayingCount >= 2) {
                            AppLog.i(TAG, "视频时间轴持续增长，移除遮罩")
                            hideVideoCover()
                            return@evaluateJavascriptWithResult
                        }
                    }
                }
                if (binding.videoCover.visibility != View.GONE) {
                    mainHandler.postDelayed(videoCoverPollRunnable, 500)
                }
            }
        }
    }

    // ==================== 频道列表浮层（确认键弹出）====================

    /** 更新并持久化「是否从我的收藏播放」上下文，避免退出重进后上下键掉回原分组（issue#173）。 */
    private fun setPlayContextFavorites(enabled: Boolean) {
        if (playContextFavorites == enabled) return
        playContextFavorites = enabled
        CctvPlayerPrefs.setLastPlayContextFavorites(this, enabled)
    }

    /** 频道列表适配器（RecyclerView，对标截图样式）。 */
    private val channelAdapter = com.mytvb.ui.adapter.ChannelAdapter { vod ->
        if (vod.url.isNotEmpty()) {
            // 从「我的收藏」组选台：播放态上下键在收藏组内循环（issue#173）
            setPlayContextFavorites(isChannelMenuShowing && currentProvinceIndex == 0)
            currentVod = vod
            playCurrent()
            hideChannelMenu()
        }
    }
    /** 分组列表适配器（左排）。点击/确认或焦点自动切换展开右排，焦点留在左排。 */
    private val groupAdapter = com.mytvb.ui.adapter.GroupAdapter(
        onGroupClick = { index, live ->
            selectChannelGroup(index, live, showEmptyFavoriteToast = true)
        },
        onGroupAutoSelect = { index, live ->
            selectChannelGroup(index, live, showEmptyFavoriteToast = false)
        }
    )

    private fun selectChannelGroup(index: Int, live: Live, showEmptyFavoriteToast: Boolean) {
        currentProvinceIndex = index
        // 展开右排频道列表（不切焦点，焦点留在左排当前分组）
        if (showEmptyFavoriteToast && live.tag == "favorite" && live.vods.isEmpty()) {
            AppToast.show(this, R.string.marmot_favorite_empty)
        }
        channelAdapter.currentPlayingUrl = currentVod?.url
        // 快照副本：不能把 favoriteLive.vods 引用交给 ListAdapter（会被原地重建，见 toggleFavorite 根因注释）
        channelAdapter.submitList(live.vods.toList())
    }

    /** 初始化频道列表控件（双排：groupList + channelList）。 */
    private fun setupChannelMenu() {
        binding.groupList.layoutManager = androidx.recyclerview.widget.LinearLayoutManager(this)
        binding.groupList.itemAnimator = null
        binding.groupList.adapter = groupAdapter
        binding.channelList.layoutManager = androidx.recyclerview.widget.LinearLayoutManager(this)
        binding.channelList.adapter = channelAdapter
        // 互相关联：OnKeyListener 里跨列表切焦点用
        groupAdapter.channelRecyclerView = binding.channelList
        channelAdapter.groupRecyclerView = binding.groupList
        channelAdapter.groupAdapter = groupAdapter
        // OK 长按 / 右键 → 切换收藏（持久化 + 浮层实时刷新，issue#165）
        channelAdapter.onFavoriteToggle = { vod, pos -> toggleFavorite(vod, pos) }
        // 空白区点击关闭
        binding.menuBlankArea.setOnClickListener { hideChannelMenu() }
    }

    /** 左排显示列表：「我的收藏」置顶 + 各频道分组（四向切台仍走 provinces/tagIndex，不受影响）。 */
    private val displayGroups: List<Live>
        get() = ArrayList<Live>(provinces.size + 1).apply { add(favoriteLive); addAll(provinces) }

    /**
     * 重建「我的收藏」聚合（favoriteLive.vods 是单例 MutableList，clear+addAll 保持引用稳定）。
     * 注意：原地重建意味着绝不能把 favoriteLive.vods 的引用直接交给 ListAdapter
     * （右排提交点一律走 .toList() 快照，见 toggleFavorite 处根因注释）。
     */
    private fun rebuildFavoriteLive() {
        favoriteLive.vods.clear()
        favoriteLive.vods.addAll(provinces.flatMap { it.vods }.filter { it.favorite })
        // 收藏跨分组聚合，按统一规则混排：央视号 → 卫视行政区划 → 凤凰 → 其它
        ChannelSorter.sortFavorites(favoriteLive.vods)
    }

    /**
     * 收藏键（2026-11-30 稳定性问题 → 2026-12-01 补全本地台）：
     * 用「频道名」作稳定身份，**不能用 URL**——云端源每天换源、本地频道表每日从云端更新，
     * CCTV 直播地址会变（CDN 域名轮换），URL 一变收藏就全丢（用户反馈「重启就没了」）。
     * - 云端组：`cloud#频道名`（不带分组名，避免分组改名/重组后失配）
     * - 本地组：`local#频道名`（历史上存的是 URL，启动时在 initData 就地迁移）
     */
    private fun favoriteKey(vod: Vod): String {
        val live = provinces.getOrNull(vod.tagIndex)
        val owner = if (live != null && live.vods.any { it === vod }) {
            live
        } else {
            // tagIndex 失效（列表被云端刷新重建过）时按对象身份找所属分组，
            // 否则会把云端频道算成 local#，重启后云端收藏失配
            provinces.firstOrNull { l -> l.vods.any { it === vod } }
        }
        return if (owner != null && owner.tag.startsWith("cloud_")) {
            "cloud#${vod.name}"
        } else {
            "local#${vod.name}"
        }
    }

    /**
     * 收藏/取消收藏（OK 长按或右键，issue#165）。
     * 改 Vod.favorite → 持久化 URL 集合 → 当前项 payload 刷爱心 → 浏览「我的收藏」时右排实时增删。
     */
    private fun toggleFavorite(vod: Vod, pos: Int) {
        vod.favorite = !vod.favorite
        val fk = favoriteKey(vod)
        if (vod.favorite) favoriteUrls.add(fk) else favoriteUrls.remove(fk)
        CctvPlayerPrefs.setFavoriteChannelUrls(this, favoriteUrls)
        rebuildFavoriteLive()
        if (playContextFavorites && favoriteLive.vods.isEmpty()) {
            setPlayContextFavorites(false)
        }
        AppLog.i(TAG, "toggleFavorite: ${vod.name} -> ${vod.favorite}（共 ${favoriteUrls.size} 个收藏）")
        // 当前项只刷爱心（payload 部分刷新，full rebind 的 change 动画会丢焦点）
        channelAdapter.notifyItemChanged(pos, com.mytvb.ui.adapter.ChannelAdapter.PAYLOAD_FAVORITE)
        // 正在浏览「我的收藏」分组：收藏变化要实时增删列表项。必须传快照副本：
        // 根因（MuMu 实机 IndexOutOfBounds, tmpDetached）——浮层右排若直接引用
        // favoriteLive.vods，rebuildFavoriteLive() 的 clear+addAll 会原地篡改
        // AsyncListDiffer 已提交的列表（RecyclerView 毫不知情），随后 submitList 的
        // diff 基线读到的是篡改后的新内容 → 判定无变化、一个 notify 都不发，
        // 而 RecyclerView 还持着旧位置的 VH，下帧 layout 校验 position 失败即崩。
        // 副本使 diff 基线（旧快照）与新列表正确比出 remove，notify 与数据位移一致。
        if (isChannelMenuShowing && currentProvinceIndex == 0) {
            channelAdapter.submitList(favoriteLive.vods.toList()) {
                val rv = binding.channelList
                rv.post {
                    val target = pos.coerceIn(0, (channelAdapter.itemCount - 1).coerceAtLeast(0))
                    rv.layoutManager?.findViewByPosition(target)?.requestFocus()
                }
            }
        }
    }

    /** 显示频道列表浮层（双排）。 */
    private fun showChannelMenu() {
        if (provinces.isEmpty()) {
            AppToast.show(this, R.string.activity_channel_loading)
            return
        }
        isChannelMenuShowing = true
        binding.menuContainer.visibility = View.VISIBLE
        // 定位到当前播放上下文所在分组：
        // - 正在从「我的收藏」上下文播放且当前台仍在收藏内 → 定位左排 0（「我的收藏」）
        // - 否则定位当前台原属分组（左排「我的收藏」置顶占 0，原分组显示位 = tagIndex + 1）
        val cur = currentVod
        val favIdx = if (playContextFavorites && cur != null) {
            favoriteLive.vods.indexOfFirst { it.url == cur.url }
        } else -1
        currentProvinceIndex = when {
            favIdx >= 0 -> 0
            cur != null -> (cur.tagIndex + 1).coerceIn(0, displayGroups.lastIndex)
            else -> 1.coerceAtMost(displayGroups.lastIndex)
        }
        // 初始化左排分组列表（滚动定位当前分组，不抢焦点）
        groupAdapter.currentSelected = currentProvinceIndex
        groupAdapter.activeGroupPosition = currentProvinceIndex
        groupAdapter.submitList(displayGroups) {
            binding.groupList.scrollToPosition(currentProvinceIndex)
        }
        // 右排显示当前分组频道，焦点给当前播放频道（用户直接选频道）
        if (currentProvinceIndex < displayGroups.size) {
            val live = displayGroups[currentProvinceIndex]
            channelAdapter.currentPlayingUrl = cur?.url
            // 快照副本：不能把 favoriteLive.vods 引用交给 ListAdapter（会被原地重建，见 toggleFavorite 根因注释）
            channelAdapter.submitList(live.vods.toList()) {
                binding.channelList.post {
                    if (live.vods.isEmpty()) return@post
                    val idx = when {
                        currentProvinceIndex == 0 && favIdx >= 0 -> favIdx.coerceAtMost(live.vods.lastIndex)
                        cur != null && cur.tagIndex + 1 == currentProvinceIndex ->
                            cur.detailIndex.coerceIn(0, live.vods.lastIndex)
                        else -> 0
                    }
                    binding.channelList.scrollToPosition(idx)
                    // 焦点给右排当前播放频道
                    binding.channelList.layoutManager?.findViewByPosition(idx)?.requestFocus()
                }
            }
        }
    }

    /** 隐藏频道列表浮层。 */
    private fun hideChannelMenu() {
        isChannelMenuShowing = false
        binding.menuContainer.visibility = View.GONE
    }

    // ==================== 线路切换弹窗（ChoiceDialog） ====================

    /** 线路档 → 显示名（央视频 / 央视网 / 网络）：hd/net 对外统称「网络」（2026-12-30 三档化）。 */
    private fun lineLabel(line: String): String = when (line) {
        LineSelector.LINE_YSP -> getString(R.string.marmot_line_ysp)
        LineSelector.LINE_CCTV -> getString(R.string.marmot_line_cctv)
        else -> getString(R.string.marmot_line_net)
    }

    /**
     * 线路切换菜单：行 = 该频道实际拥有且当前设备可播的对外线路（[LineSelector.displayLines]，
     * ysp/cctv/net 三档，hd 折叠进 net，缺哪档不显示哪行），当前线路高亮按折叠口径
     * （[LineSelector.sameDisplayLine]，内部 line=hd 时「网络」行高亮）；选择后按
     * [LineSelector.applyRememberedLine] 同规则解析实际内部档（「网络」行 hd 优先）切
     * [Vod.line] 并重播当前频道。「网络」行的值恒为 "net"，手选记忆因此统一写 "net"。
     * 手选线路持久化到 [MarmotLinePrefs]（issue#206 方案A，按频道名记忆）：下次进入
     * 该频道（冷启动/换台回来）自动从记忆线路起播。只记手选——自动降级
     * （[fallbackToNextLine]/链尾绕回）不写记忆，防 hd 瞬时故障污染。
     */
    private fun showLineMenu() {
        val vod = currentVod ?: return
        val lines = LineSelector.displayLines(vod, deviceSupportsHevc)
        if (lines.size <= 1) {
            AppToast.show(this, R.string.marmot_line_single)
            return
        }
        AppLog.i(TAG, "showLineMenu: ${vod.name} 可选线路=$lines 当前=${vod.line}")
        ChoiceDialog.show(
            context = this,
            title = getString(R.string.live_line),
            options = lines.map { lineLabel(it) },
            selectedIndex = lines.indexOfFirst { LineSelector.sameDisplayLine(it, vod.line) }.coerceAtLeast(0)
        ) { index ->
            val line = lines.getOrNull(index) ?: return@show
            if (!LineSelector.sameDisplayLine(line, vod.line)) {
                // 手动选线 = 用户新意图：重置链尾绕回资格（本周期仍可兜底回一次）
                firstLineRetryUsedForChannel = false
                // 「网络」行按 hd 优先解析实际内部档（hd 可播落 hd，否则 net，都不可播
                // 落 defaultLine）；官方档行原值透传。记忆统一写菜单值 "net"（回填时
                // applyRememberedLine 对 "net"/旧 "hd" 同规则解析）
                vod.line = LineSelector.applyRememberedLine(vod, deviceSupportsHevc, line)
                    ?: LineSelector.defaultLine(vod, deviceSupportsHevc)
                // 逐频道记忆手选线路（issue#206 方案A）：只记手选，自动降级严禁写
                MarmotLinePrefs.put(this, vod.name, line)
                playCurrent()
            }
        }
    }

    // ==================== 自动画质（页面上报数据应用最高档；画质弹窗/手选档已于 2026-12-30 移除） ====================

    /**
     * 自动切换到最高画质（第一项），每个频道只执行一次（对标"默认最好画质"）。
     * 页面上报 videoQuality 后调用，执行第一项（通常"超清"/"1080P"）的 action。
     */
    private fun applyBestQualityOnce(rawData: String) {
        val url = currentVod?.url ?: return
        // 同一频道已应用过，跳过（切台后 URL 变化才会重新应用）
        if (url == lastQualityAppliedUrl) return
        // 只对非 CCTV 源（Marmot 方式）自动应用最高画质；CCTV 源 createLivePlayer 已按 br 初始化
        if (extractCctvChannelId(url) != null) return
        // Marmot 方式（页面上报的 videoQualityData + action 脚本）
        val provider = MarmotQualityProvider({ videoQualityData }) { action ->
            webEngine?.evaluateJavascript(action)
        }
        val items = provider.availableQualities()
        if (items.isEmpty()) return
        // 第一项通常是最高画质
        val best = items[0]
        provider.switchTo(best) {
            AppLog.i(TAG, "自动切换最高画质: ${best.name}")
            Log.i(TAG, "自动切换最高画质: ${best.name}")
            lastQualityAppliedUrl = url
        }
    }

    /** 点击空白处关闭浮层（线路弹窗是独立 Dialog 窗口，点击由弹窗自消费）。 */
    private fun setupMenuDismiss() {
        binding.marmotRoot.setOnClickListener {
            if (isChannelMenuShowing) hideChannelMenu()
        }
    }

    // ==================== 播放UI（顶栏返回+时钟、底部控制栏，呼出/自动隐藏对齐普通视频播放器） =====================

    private fun setupPlayerController() {
        // 返回按钮 = 单击退出直播（对齐普通视频播放器 button_back → onClose → 退出播放页）；
        // 遥控 BACK 键另走 [handleBackKey] 三层优先级（浮层 > 播放UI > 双击退出）。
        // 触摸点击带按压缩放反馈
        binding.buttonBack.touchPressFeedback = true
        binding.buttonBack.setOnClickListener { finish() }
        binding.buttonChannel.setOnClickListener {
            hideController()
            showChannelMenu()
        }
        binding.buttonLine.setOnClickListener {
            hideController()
            showLineMenu()
        }
        // 焦点进入按钮后取消自动隐藏，避免操作中途控制栏消失
        val cancelAutoHide = View.OnFocusChangeListener { _, hasFocus ->
            if (hasFocus) mainHandler.removeCallbacks(hideControllerRunnable)
        }
        binding.buttonBack.onFocusChangeListener = cancelAutoHide
        binding.buttonChannel.onFocusChangeListener = cancelAutoHide
        binding.buttonLine.onFocusChangeListener = cancelAutoHide
    }

    private fun showController() {
        isControllerShowing = true
        updateControllerTitle()
        binding.topBar.visibility = View.VISIBLE
        binding.alwaysClock.visibility = View.GONE
        binding.controller.visibility = View.VISIBLE
        mainHandler.removeCallbacks(hideControllerRunnable)
        mainHandler.postDelayed(hideControllerRunnable, CONTROLLER_HIDE_DELAY_MS)
        // 呼出即默认聚焦频道按钮（对齐普通播放器 requestFocus(button_play)）；
        // 聚焦成功会触发 onFocusChange 取消上面排的自动隐藏（焦点在按钮上不计时），
        // 触摸模式下按钮不可 touch 聚焦，requestFocus 失败则 5s 照常收起
        binding.buttonChannel.requestFocus()
    }

    private fun hideController() {
        isControllerShowing = false
        mainHandler.removeCallbacks(hideControllerRunnable)
        binding.topBar.visibility = View.GONE
        binding.alwaysClock.visibility = if (alwaysOnClockEnabled) View.VISIBLE else View.GONE
        binding.controller.visibility = View.GONE
        // 收起播放UI即打断退出连击：避免「关UI」那一下被算作双击退出的第一下
        exitTime = 0L
        // 收起后焦点回到播放区，避免落在已隐藏的按钮上
        if (!binding.marmotRoot.isFocused) {
            binding.marmotRoot.requestFocus()
        }
    }

    private fun toggleController() {
        if (isControllerShowing) hideController() else showController()
    }

    /** 控制栏标题 = 分组名 · 频道名（切台/重载后若控制栏仍显示则同步刷新）。 */
    private fun updateControllerTitle() {
        val vod = currentVod
        val groupName = provinces.getOrNull(vod?.tagIndex ?: -1)?.name
        binding.textChannelTitle.text = when {
            vod == null -> ""
            groupName != null -> "$groupName · ${vod.name}"
            else -> vod.name
        }
        updateControllerLogo(vod)
        updateControllerEpg(vod)
    }

    /** EPG 时段显示（HH:mm），固定北京时间——EPG 源是 +0800 国内频道表，不随设备时区漂移。 */
    private val epgTimeFormat: SimpleDateFormat by lazy {
        SimpleDateFormat("HH:mm", Locale.CHINA).apply {
            timeZone = TimeZone.getTimeZone("GMT+08:00")
        }
    }

    /** epoch 秒 → HH:mm（主线程专用，SimpleDateFormat 非线程安全）。 */
    private fun epgClock(epochSec: Long): String = epgTimeFormat.format(Date(epochSec * 1000))

    /**
     * 控制栏 EPG 行：「正在播 节目名 HH:mm-HH:mm ｜ 下一期 节目名 HH:mm」。
     * 未加载/无数据/频道名匹配失败一律 gone，不显示占位（纯展示，不抢焦点）。
     */
    private fun updateControllerEpg(vod: Vod?) {
        val view = binding.textChannelEpg
        val nowNext = vod?.let { EpgSource.getNowNext(it.name) }
        if (nowNext == null) {
            view.visibility = View.GONE
            return
        }
        val text = buildString {
            nowNext.current?.let { c ->
                append("正在播 ").append(c.title).append(" ")
                    .append(epgClock(c.startEpoch)).append("-").append(epgClock(c.endEpoch))
            }
            nowNext.next?.let { n ->
                if (isNotEmpty()) append(" ｜ ")
                append("下一期 ").append(n.title).append(" ").append(epgClock(n.startEpoch))
            }
        }
        if (text.isEmpty()) {
            view.visibility = View.GONE
            return
        }
        view.text = text
        view.visibility = View.VISIBLE
    }

    /**
     * 控制栏台标：vod.logo（云端标注）优先，否则回落本地 CctvChannelLogo 映射；
     * 无台标隐藏。防闪烁不需要自行比对 tag——loadStationLogo 内部按 URL tag + inFlight
     * 去重（同 URL 在飞直接 return，已完成走内存缓存同步回填），同一频道重复呼出不会重载。
     */
    private fun updateControllerLogo(vod: Vod?) {
        val view = binding.channelLogoBar
        val url = vod?.logo?.takeIf { it.isNotBlank() }
            ?: vod?.let { CctvChannelLogo.logoUrlFor(it.name) }
        if (url == null) {
            view.visibility = View.GONE
            return
        }
        view.visibility = View.VISIBLE
        ImageLoader.loadStationLogo(
            view, url, controllerLogoPlaceholder, controllerLogoPlaceholder,
            trimTransparent = true, decodeMaxSide = 320
        )
    }

    /** 焦点是否在底部控制栏按钮（频道/线路）上。 */
    private fun isBottomControllerButtonFocused(): Boolean =
        binding.buttonChannel.isFocused || binding.buttonLine.isFocused

    /** 触摸是否落在播放UI可交互元素（左上返回按钮、底部控制栏）范围内，命中则正常分发。 */
    private fun isTouchInPlayerUi(ev: MotionEvent): Boolean {
        if (!isControllerShowing) return false
        val rect = android.graphics.Rect()
        return listOf(binding.buttonBack, binding.controller).any { target ->
            if (target.visibility != View.VISIBLE || !target.getGlobalVisibleRect(rect)) {
                return@any false
            }
            // controller 顶部是渐变羽化 padding（视觉上仍属视频区），点击应照常 toggle 控制栏
            if (target === binding.controller) {
                rect.top += binding.controller.paddingTop
            }
            rect.contains(ev.rawX.toInt(), ev.rawY.toInt())
        }
    }

    // ==================== 按键交互 ====================

    /**
     * 上下切台（严格在当前选台列表内环形循环，延迟 1s 加载防抖，issue#173）。
     */
    private fun goNext(direction: String): Boolean {
        val next = neighborVod(direction) ?: return false
        currentVod = next
        showLiveName(next.name)
        // 延迟 1s 加载（参考 handler.sendMessageDelayed），避免快速连按多次加载
        mainHandler.removeCallbacks(switchChannelRunnable)
        mainHandler.postDelayed(switchChannelRunnable, 1000)
        return true
    }

    /**
     * direction("up"/"down") 方向上的相邻频道：严格在当前列表（我的收藏或当前分组）内环形循环，
     * 不跨分组；列表只有 1 个频道时返回 null（停在当前台）。
     */
    private fun neighborVod(direction: String): Vod? {
        if (direction != "up" && direction != "down") return null
        if (provinces.isEmpty()) return null
        val vod = currentVod ?: provinces.first().vods.firstOrNull()?.also { currentVod = it } ?: return null
        // 从「我的收藏」组选台播放：上下键严格在收藏列表内环形循环（不回到原属分组）
        if (playContextFavorites) {
            val favs = favoriteLive.vods
            val ci = favs.indexOfFirst { it.url == vod.url }
            if (ci >= 0) {
                if (favs.size <= 1) return null
                val ni = if (direction == "up") {
                    if (ci == 0) favs.lastIndex else ci - 1
                } else {
                    if (ci == favs.lastIndex) 0 else ci + 1
                }
                return favs[ni]
            }
            // 当前台已被移出收藏：退出收藏上下文，回落普通分组
            setPlayContextFavorites(false)
        }
        val tagIdx = vod.tagIndex.coerceIn(0, provinces.lastIndex)
        val group = provinces[tagIdx].vods
        if (group.size <= 1) return null
        val detailIdx = vod.detailIndex.coerceIn(0, group.lastIndex)
        return when (direction) {
            "up" -> {
                val ni = if (detailIdx == 0) group.lastIndex else detailIdx - 1
                group[ni]
            }
            "down" -> {
                val ni = if (detailIdx == group.lastIndex) 0 else detailIdx + 1
                group[ni]
            }
            else -> null
        }
    }

    /** 转发遥控按键到页面脚本（参考反编译版 `_messageCtrl.ctrl(action)`）。 */
    private fun forwardKeyToPage(action: String) {
        val js = "(function(){try{if(window._messageCtrl&&typeof window._messageCtrl.ctrl==='function'){window._messageCtrl.ctrl('$action');}}catch(e){}})();"
        webEngine?.evaluateJavascript(js)
    }

    // ==================== 触屏交互：单击 toggle + 垂直滑动切台（画面跟手滑出） ====================

    /** 触屏滑动切台：DOWN 落点（raw 坐标，与 isTouchInPlayerUi 同口径）。 */
    private var channelSwipeDownX = 0f
    private var channelSwipeDownY = 0f

    /** 本条触摸序列已判定为垂直滑动（主导轴判定后锁定，防斜滑中途改判）。 */
    private var channelSwipeVertical = false

    /** DOWN 落在播放UI按钮区，整条序列放行给按钮（不进手势/单击分支）。 */
    private var touchInPlayerUiSession = false

    // 注意：ViewConfiguration/resources 不得在字段初始化器直取（构造期 attach 前
    // 取 resources 即崩），一律 by lazy
    private val touchSlopPx by lazy { ViewConfiguration.get(this).scaledTouchSlop }

    /** 切台触发阈值：屏高 12%（红果垂直滑动切集同款公式）。 */
    private val channelSwipeThresholdPx by lazy {
        (resources.displayMetrics.heightPixels * 0.12f).toInt().coerceAtLeast(80)
    }

    /**
     * 触屏交互（对标普通视频播放器统一交互），同时拦截触摸阻止 WebView video 默认暂停：
     * - 单击：呼出/收起播放UI（延后到 UP 判定，避免滑一下就弹控制栏）
     * - 垂直滑动：旧画面 1:1 跟手移出（黑底跟随），松手过阈值飞出屏切台、没过弹回
     *   （上滑=下一个频道、下滑=上一个，与遥控器上下键同走 goNext）
     * 浮层显示时触摸交给浮层；落在播放UI按钮上时正常分发（按钮可点）。
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (isChannelMenuShowing) return super.dispatchTouchEvent(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                channelSwipeVertical = false
                channelSwipeDownX = ev.rawX
                channelSwipeDownY = ev.rawY
                touchInPlayerUiSession = isTouchInPlayerUi(ev)
                if (touchInPlayerUiSession) {
                    AppLog.i(TAG, "touch: 命中播放UI按钮区域")
                    return super.dispatchTouchEvent(ev)
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (touchInPlayerUiSession) return super.dispatchTouchEvent(ev)
                val dx = ev.rawX - channelSwipeDownX
                val dy = ev.rawY - channelSwipeDownY
                if (!channelSwipeVertical &&
                    abs(dy) > touchSlopPx && abs(dy) > abs(dx) * 1.2f
                ) {
                    channelSwipeVertical = true
                    // 画面开始跟手滑出，控制栏杵在原地很怪，顺手收掉
                    if (isControllerShowing) hideController()
                }
                if (channelSwipeVertical) {
                    translatePlayerSurface(dy)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val inUiSession = touchInPlayerUiSession
                val vertical = channelSwipeVertical
                val dx = ev.rawX - channelSwipeDownX
                val dy = ev.rawY - channelSwipeDownY
                channelSwipeVertical = false
                touchInPlayerUiSession = false
                if (inUiSession) return super.dispatchTouchEvent(ev)
                if (vertical) {
                    if (ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                        // 系统打断（来电/手势导航等）：画面弹回，不切台
                        animatePlayerSurfaceBack()
                        return true
                    }
                    if (abs(dy) >= channelSwipeThresholdPx) {
                        // 上滑=下一个频道、下滑=上一个（对齐红果垂直滑动切集方向语义）
                        val direction = if (dy < 0) "down" else "up"
                        AppLog.i(TAG, "touch: 滑动切台 direction=$direction dy=$dy")
                        if (goNext(direction)) {
                            // 画面飞出屏外停住（黑底）；1s 防抖后 playCurrent 的
                            // showVideoCover 遮罩上屏时归位（藏在遮罩后无感）
                            animatePlayerSurfaceOut(dy)
                        } else {
                            animatePlayerSurfaceBack()
                        }
                    } else {
                        animatePlayerSurfaceBack()
                    }
                } else if (abs(dx) < touchSlopPx && abs(dy) < touchSlopPx) {
                    AppLog.i(TAG, "touch: toggle 控制栏 showing=$isControllerShowing")
                    toggleController()
                }
                return true
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    /** 播放画面层（WebView 容器 + 原生 PlayerView）整体位移——跟手/飞出/弹回共用。 */
    private fun translatePlayerSurface(dy: Float) {
        // cancel 掉上一轮未跑完的弹回/飞出动画，避免动画持续回写覆盖跟手位移
        binding.webviewWrapper.animate().cancel()
        binding.nativePlayerView.animate().cancel()
        binding.webviewWrapper.translationY = dy
        binding.nativePlayerView.translationY = dy
    }

    /** 松手切台：画面沿滑动方向飞出屏（黑底跟随），停屏外等起播遮罩上屏后归位。 */
    private fun animatePlayerSurfaceOut(dy: Float) {
        val out = if (dy < 0) -resources.displayMetrics.heightPixels.toFloat()
        else resources.displayMetrics.heightPixels.toFloat()
        binding.webviewWrapper.animate().translationY(out).setDuration(200L).start()
        binding.nativePlayerView.animate().translationY(out).setDuration(200L).start()
    }

    /** 未过阈值/系统打断：画面弹回原位。 */
    private fun animatePlayerSurfaceBack() {
        binding.webviewWrapper.animate().translationY(0f).setDuration(200L).start()
        binding.nativePlayerView.animate().translationY(0f).setDuration(200L).start()
    }

    /** 画面层归位（取消动画+清位移）：起播遮罩上屏时调用，归位藏在遮罩后无感。 */
    private fun resetPlayerSurfaceTranslation() {
        binding.webviewWrapper.animate().cancel()
        binding.nativePlayerView.animate().cancel()
        translatePlayerSurface(0f)
    }

    /**
     * BACK 统一处理，优先级：频道/画质浮层 > 播放UI > 双击退出。
     *
     * 由 [onBackPressedDispatcher] 的 callback 调用（与普通视频播放器同构）：
     * BACK 不在 [dispatchKeyEvent] 里处理——按键 DOWN 走系统 dispatch、UP 走
     * OnBackInvoked 两条路各来一次，DOWN 处再处理会与 UP 形成「伪双击」秒退。
     */
    private fun handleBackKey() {
        AppLog.i(TAG, "handleBackKey ch=$isChannelMenuShowing ui=$isControllerShowing")
        when {
            isChannelMenuShowing -> hideChannelMenu()
            isControllerShowing -> hideController()
            else -> {
                // 退出二次确认（设置默认开）：关闭后单次 BACK 直接退出
                if (!ExitDoubleConfirm.enabled(appSettings) ||
                    System.currentTimeMillis() - exitTime <= exitInterval) {
                    finish()
                } else {
                    exitTime = System.currentTimeMillis()
                    AppToast.show(this, R.string.activity_exit_live_hint)
                }
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_UP) {
            // MENU 键 UP 同样消费：防止透传给 super/系统 fallback 导致部分电视（如 TCL）弹出电视自身菜单
            if (event.keyCode == KeyEvent.KEYCODE_MENU) {
                return true
            }
            // 无浮层 LEFT 打开频道列表后，吞掉对应的 UP，避免泄漏给新弹出的浮层
            if (consumeNextLeftUp && event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                consumeNextLeftUp = false
                return true
            }
            // 播放UI按钮的 OK 已在 ACTION_DOWN 消费（聚焦/激活），吞掉对应 UP
            // 防止 UP 落到刚获焦的按钮上触发默认 performClick（如聚焦即弹出画质菜单）
            if (consumeNextOkUp && (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER)) {
                consumeNextOkUp = false
                return true
            }
            return super.dispatchKeyEvent(event)
        }
        val keyCode = event.keyCode

        // —— 频道列表浮层（双排：FocusLockRecyclerView 在 focusSearch 层防溢出）——
        // BACK 不在此处理：统一走 OnBackPressedCallback → handleBackKey，避免
        // DOWN（本方法）与 UP（系统 OnBackInvoked）各触发一次形成「伪双击」秒退
        if (isChannelMenuShowing) {
            when (keyCode) {
                KeyEvent.KEYCODE_MENU -> {
                    if (event.repeatCount == 0) hideChannelMenu()
                    return true
                }
            }
            return super.dispatchKeyEvent(event)
        }

        // —— 播放UI显示时：方向键在 返回↔底部按钮行 间导航 ——
        if (isControllerShowing) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (isBottomControllerButtonFocused()) {
                        // 底部按钮行上移到右上角返回按钮
                        binding.buttonBack.requestFocus()
                    } else {
                        // 已在返回按钮或无焦点：收起播放UI回到切台模式
                        hideController()
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    // 进入底部按钮行（已在内则不重复聚焦；从返回按钮下来同样入行，默认聚焦频道）
                    if (!isBottomControllerButtonFocused()) binding.buttonChannel.requestFocus()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    // 左右按直觉移动、不循环；最左（频道）/最右（线路）边界原地不动。
                    // 返回按钮在左上角：LEFT 不动，RIGHT 进入按钮行
                    if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                        when {
                            binding.buttonLine.isFocused -> binding.buttonChannel.requestFocus()
                            binding.buttonChannel.isFocused -> Unit
                            binding.buttonBack.isFocused -> Unit
                            else -> binding.buttonChannel.requestFocus()
                        }
                    } else {
                        when {
                            binding.buttonBack.isFocused -> binding.buttonChannel.requestFocus()
                            binding.buttonChannel.isFocused -> binding.buttonLine.requestFocus()
                            binding.buttonLine.isFocused -> Unit
                            else -> binding.buttonChannel.requestFocus()
                        }
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    consumeNextOkUp = true
                    when {
                        binding.buttonBack.isFocused -> binding.buttonBack.performClick()
                        binding.buttonChannel.isFocused -> binding.buttonChannel.performClick()
                        binding.buttonLine.isFocused -> binding.buttonLine.performClick()
                        else -> {
                            val ok = binding.buttonChannel.requestFocus()
                            AppLog.i(TAG, "controller OK 聚焦频道按钮: requestFocus=$ok focused=${binding.buttonChannel.isFocused} rootFocused=${binding.marmotRoot.isFocused}")
                        }
                    }
                    return true
                }
                KeyEvent.KEYCODE_MENU -> {
                    if (event.repeatCount == 0) {
                        hideController()
                        showChannelMenu()
                    }
                    return true
                }
                else -> return super.dispatchKeyEvent(event)
            }
        }

        // —— 无浮层时 ——
        when (keyCode) {
            // 确认键 → 呼出播放UI并默认聚焦频道按钮（对齐普通播放器确定键行为）；
            // OK 的 UP 吞掉：防止 UP 落到刚聚焦的频道按钮上触发 performClick 秒开频道菜单
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                consumeNextOkUp = true
                showController()
                return true
            }
            // 菜单键 / 左键 → 直接打开频道列表（兼容无菜单键的遥控器，issue#173）
            KeyEvent.KEYCODE_MENU -> {
                if (event.repeatCount == 0) showChannelMenu()
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (event.repeatCount == 0) {
                    consumeNextLeftUp = true
                    showChannelMenu()
                }
                return true
            }
            // 右键 → 取消跨分组切台，消费掉防透传底层 WebView（issue#173）
            KeyEvent.KEYCODE_DPAD_RIGHT -> return true
            // 上下键 → 严格在当前选台列表内环形切台 + 转发页面脚本；单台列表不切台也消费按键
            KeyEvent.KEYCODE_DPAD_UP -> { forwardKeyToPage("up"); goNext("up"); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { forwardKeyToPage("down"); goNext("down"); return true }
        }
        return super.dispatchKeyEvent(event)
    }

    /** 把原生直播 player 挂进媒体会话（后台播放/媒体通知用）。幂等：player 未变只刷新频道名。 */
    private fun attachPlaybackSession() {
        val p = nativePlayer ?: return
        PlaybackSessionCoordinator.attach(
            context = this,
            player = p,
            info = PlaybackSessionInfo(
                title = currentVod?.name ?: getString(R.string.app_name),
                artist = "",
                isLive = true
            ),
            activityIntent = Intent(this, MarmotLiveActivity::class.java)
        )
    }

    override fun onPause() {
        super.onPause()
        // 公益广告会跳到主进程 PlayerActivity 并继续 tick，`:web` 侧后台不停表会双计
        mainHandler.removeCallbacks(teenModeTicker)
        // 原生直拉 + 后台播放：保持拉流出声（直播无续播语义，靠前台服务保活）。
        // WebView 路径（nativePlayer == null）受内核限制，仍按原逻辑暂停。
        if (PlaybackSessionCoordinator.startBackgroundIfAttached(this, nativePlayer)) {
            return
        }
        webEngine?.onPause()
        // 原生直拉：后台暂停拉流（直播无续播语义，回来重连）
        nativePlayer?.playWhenReady = false
    }

    override fun onResume() {
        super.onResume()
        // 恢复前台后重新挂起青少年模式观看计时（先移除防与 initView 首次 post 叠加）
        mainHandler.removeCallbacks(teenModeTicker)
        mainHandler.postDelayed(teenModeTicker, 15_000L)
        PlaybackService.stop(this)
        webEngine?.onResume()
        nativePlayer?.playWhenReady = true
        // 直播页存续即在看：无论原生直拉还是 WebView 播放都保持屏幕常亮
        // （对标 PlayerActivity/CctvPlayerActivity，缺失时手机按系统超时熄屏）
        ViewUtils.keepScreenOn(this, true)
        // 后台期间发生过渲染崩溃：回前台再重建（见 handleRenderProcessGone）
        if (webRebuildPending) {
            webRebuildPending = false
            rebuildWebEngineAfterCrash()
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(switchChannelRunnable)
        mainHandler.removeCallbacks(teenModeTicker)
        mainHandler.removeCallbacks(hideControllerRunnable)
        mainHandler.removeCallbacks(hideLiveNameRunnable)
        dismissStallSwitchLineDialog()
        com.mytvb.feature.cctv.h5e.CctvLivePrefetcher.cancel()
        PlaybackService.stop(this)
        PlaybackSessionCoordinator.detach(nativePlayer)
        stopNativeLivePlayer()
        // 这里不再调 CctvH5eDecryptor.releaseThreadContext()：wasm 上下文是 __thread、
        // 线性内存是 calloc，只有「在跑解密的线程上」调用才有效，onDestroy 在主线程调
        // 是空操作（原注释「wasm 线程上下文随 Loader 线程结束」是错的——线程退出不会
        // free __thread 指向的堆）。现在由两处覆盖：原生侧 pthread key 析构（加载线程
        // 真退出时自动放）+ 预取器每个任务结束后显式释放。
        // 签名链 WebView 挂在本 Activity 的 decorView 上，必须随页面销毁并清单例；
        // 否则下次进入直播页复用已 detach 的 WebView，签名链永远无响应（issue#160）
        com.mytvb.feature.cctv.cmg.CmgWebSigner.release()
        webEngine?.let { engine ->
            engine.removeJavascriptInterface(jsBridge.bridgeName)
            // loadUrl("about:blank") / stopLoading 已收进 WebEngine.destroy()，且顺序
            // 修正为先停加载再切空白页（反之空白导航会被停住、页面不卸载）。
            engine.destroy()
        }
        webEngine = null
        ViewUtils.keepScreenOn(this, false)
        super.onDestroy()
    }
}
