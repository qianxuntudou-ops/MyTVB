package com.mytvb

import android.app.Application
import android.content.ComponentCallbacks2
import android.os.SystemClock
import com.mytvb.core.common.cache.FileCacheManager
import com.mytvb.core.common.cache.GlobalCacheBudget
import com.mytvb.core.common.log.AppLog
import com.mytvb.core.common.media.VideoCodecSupport
import com.mytvb.core.common.settings.AppSettingsDataStore
import com.mytvb.core.common.update.ApkUpdater
import com.mytvb.core.lifecycle.AppBackgroundMonitor
import com.mytvb.core.ui.base.BaseListFragment
import com.mytvb.core.ui.image.ImageLoader
import com.mytvb.di.appModules
import com.mytvb.feature.home.RecommendFeedRepository
import com.mytvb.feature.player.PlayerInstancePool
import com.mytvb.feature.player.settings.PlayerSettingsStore
import com.mytvb.network.NetworkManager
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.koin.android.ext.koin.androidContext
import org.koin.android.ext.koin.androidLogger
import org.koin.core.context.startKoin
import org.koin.core.logger.Level
import org.koin.mp.KoinPlatform

class MyBLBLApplication : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val startupPrewarmScheduled = AtomicBoolean(false)
    private val uiRuntimeReady = AtomicBoolean(false)
    private val sessionRuntimeReady = AtomicBoolean(false)
    private val dataRuntimeReady = AtomicBoolean(false)
    private val firstPagePreloadScheduled = AtomicBoolean(false)
    private val uiRuntimeInitLock = Any()
    private val sessionRuntimeInitLock = Any()
    private val dataRuntimeInitLock = Any()
    
    companion object {
        private const val TAG = "AppStartup"
        private const val LEGACY_KEY_DANMAKU_LITE_ENGINE = "danmaku_lite_engine"

        lateinit var instance: MyBLBLApplication
            private set

        /** 当前是否运行在 CCTV WebView 独立进程（`:web`），供外部按进程隔离逻辑判断 */
        fun isWebProcess(): Boolean {
            return ::instance.isInitialized &&
                instance.currentProcessName()?.endsWith(":web") == true
        }
    }

    /**
     * Android P+ WebView 数据目录隔离（对标参考 `MyApplication.initPieWebView`）。
     * 非 主进程使用 WebView 时设置独立数据目录后缀，避免数据目录冲突崩溃。
     */
    private fun initPieWebViewDataDir() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            val processName = currentProcessName()
            val pkgName = packageName
            // 仅对非主进程设置后缀（主进程用默认目录）
            if (processName != null && processName != pkgName) {
                android.webkit.WebView.setDataDirectorySuffix(processName.substringAfterLast(":"))
                AppLog.i(TAG, "WebView 数据目录隔离: process=$processName")
            }
        }
    }

    // 进程名必须逐级兜底:部分设备 ActivityManager.runningAppProcesses 返回空,
    // :web 进程拿不到名字会被误判为主进程(误装投屏收端致端口冲突、
    // 两进程 WebView 数据目录相同直接崩溃),故三级取值。
    internal fun currentProcessName(): String? {
        return try {
            // 1) API 28+ 官方 API,最可靠
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                Application.getProcessName()
            } else {
                null
            }
                // 2) runningAppProcesses 按 pid 匹配(部分设备返回空列表)
                ?: getSystemService(android.app.ActivityManager::class.java)
                    ?.runningAppProcesses
                    ?.firstOrNull { it.pid == android.os.Process.myPid() }?.processName
                // 3) 兜底读内核 /proc/self/cmdline
                ?: readCmdlineProcessName()
        } catch (e: Throwable) { null }
    }

    /** 读 /proc/self/cmdline:取到第一个 \0 为止,去空白;读不到或为空返回 null。 */
    private fun readCmdlineProcessName(): String? = try {
        java.io.FileInputStream("/proc/self/cmdline").use { input ->
            val bytes = ByteArray(128)
            val n = input.read(bytes)
            if (n <= 0) null else {
                var end = n
                for (i in 0 until n) {
                    if (bytes[i] == 0.toByte()) { end = i; break }
                }
                String(bytes, 0, end).trim().takeIf { it.isNotEmpty() }
            }
        }
    } catch (e: Throwable) { null }
    
    override fun onCreate() {
        val startMs = SystemClock.elapsedRealtime()
        super.onCreate()
        instance = this
        // Android P+ WebView 数据目录隔离（对标参考 MyApplication.initPieWebView）：
        // 多进程使用 WebView 时数据目录冲突会导致 X5/系统 WebView 初始化崩溃。
        initPieWebViewDataDir()
        AppLog.init(this)
        // :web 进程装空壳回收器：页面与后台播放服务全退后自杀进程，释放 WebView/播放器残留内存
        if (isWebProcess()) {
            com.mytvb.core.common.app.WebProcessReaper.install(this)
        }
        // 全局提示浮层需要跟踪前台 Activity（挂 decorView，绕开系统 Toast 的宽度上限）
        com.mytvb.core.ui.base.AppToast.install(this)
        val processName = currentProcessName()
        val isMainProcess = processName == null || processName == packageName
        if (isMainProcess) {
            // 仅主进程启动投屏接收端，避免 :web 子进程重复绑定 TCP 9958 / SSDP 1900 导致端口冲突
            // 哔哩必连接收端：让手机 B 站 App 能把视频投到本机（开关默认开；socket 绑定在后台线程，
            // 不碰 Koin/网络初始化，不影响冷启动时序；开关关闭时零开销直接返回）
            runCatching { com.mytvb.feature.cast.NvaCastController.install(this) }
                .onFailure { AppLog.w(TAG, "NVA cast init failed", it) }
            // 仅主进程初始化 B 站播放进度本地缓存，:web 进程不读写该 SP
            // 播放进度本地缓存装载（文件小、毫秒级）：供续播插层与 UP 空间卡片进度使用
            com.mytvb.feature.player.progress.PlaybackProgressStore.init(this)
            // 起播零帧模拟桩 adb 广播（仅 debug 构建 / 主进程注册，release no-op）
            com.mytvb.feature.player.ZeroFrameSimStub.registerDebugReceiver(this)
            // 红果播放空 body 模拟桩 adb 广播（仅 debug 构建 / 主进程注册，release no-op）
            com.mytvb.feature.hongguo.net.HongguoEmptyBodySimStub.registerDebugReceiver(this)
        }
        // Toast 等使用 Application 级 Resources 的场景与 Activity 同倍率
        com.mytvb.core.ui.base.UiScale.apply(resources, "app")
        AppLog.i(TAG, "STARTUP T0 app.onCreate start")
        AppLog.i(TAG, "STARTUP T1 app.onCreate end minimal elapsed=${SystemClock.elapsedRealtime() - startMs}ms")
    }

    fun ensureUiRuntimeReady(reason: String) {
        if (uiRuntimeReady.get()) return
        synchronized(uiRuntimeInitLock) {
            if (uiRuntimeReady.get()) return
            val startMs = SystemClock.elapsedRealtime()
            AppLog.i(TAG, "STARTUP uiRuntimeInit start reason=$reason")
            // UI 首帧只需要 DI 和生命周期监听。设置缓存只启动异步读取，不再卡住 Main 首帧。
            trace("initKoin", startMs) { initKoin() }
            // 解码方式偏好数据源：core 层解码器 selector/能力预检经此实时读取"软解视频"开关
            // （读 AppSettings 内存缓存，settings 变更即刻反映，无需重建播放器池）。
            VideoCodecSupport.softwareDecoderPreferenceSource = {
                PlayerSettingsStore.isSoftwareDecoderEnabled()
            }
            trace("startSettingsCacheAsync", startMs) { startSettingsCacheAsync() }
            trace("initBackgroundMonitor", startMs) { AppBackgroundMonitor.init(this) }
            uiRuntimeReady.set(true)
            AppLog.i(TAG, "STARTUP uiRuntimeInit end reason=$reason elapsed=${SystemClock.elapsedRealtime() - startMs}ms")
        }
    }

    fun ensureSessionRuntimeReady(reason: String) {
        if (sessionRuntimeReady.get()) return
        ensureUiRuntimeReady("$reason/session")
        synchronized(sessionRuntimeInitLock) {
            if (sessionRuntimeReady.get()) return
            val startMs = SystemClock.elapsedRealtime()
            AppLog.i(TAG, "STARTUP sessionRuntimeInit start reason=$reason")
            // 登录态只需要设置缓存、Cookie 和持久化用户资料，不需要先构造 OkHttp/Retrofit。
            trace("initSettingsBlocking", startMs) { initSettingsBlocking(reason) }
            // 清理已下线的"弹幕引擎"设置（老包可能存"关"=功能优先引擎，该引擎已删除，
            // 播放器现已固定轻量引擎）。removeAsync 幂等，key 不存在时不会写盘。
            cleanupLegacyDanmakuEngineSetting()
            // 青少年模式：设置缓存就绪后刷新休息状态，让 restingFlow 反映持久化中的真实值
            com.mytvb.core.common.content.TeenModeTimer.initOnStartup()
            trace("initNetworkSession", startMs) { initNetworkSession() }
            // 多账号名册升级迁移：会话恢复后把已登录的当前账号快照进名册（旧版本升级上来
            // 的用户也能直接切换/管理多账号）。异步执行不阻塞启动，任何异常静默不外抛。
            appScope.launch {
                try {
                    if (NetworkManager.isLoggedIn()) {
                        com.mytvb.network.account.AccountSwitchers.default.snapshotCurrent()
                        AppLog.i(TAG, "account roster startup snapshot done")
                    }
                } catch (e: Throwable) {
                    AppLog.w(TAG, "account roster startup snapshot failed: ${e.message}")
                }
            }
            // 设置缓存已同步就绪：后台扫描缓存目录并按当前上限 trim 一次。
            // 既能收敛旧版 totalSize 计数 bug 遗留的超额，也避免后续 Fragment 首次访问时
            // 才支付扫描成本。init() 内部是 Thread.start() fire-and-forget，不阻塞启动。
            trace("initFileCache", startMs) { initFileCache() }
            // 上一次会话遗留的升级包（update/）已无跨会话用途，启动时后台删掉，
            // 避免几十 MB 的 APK 一直算在"清除缓存"的数字里。
            ApkUpdater.cleanupStaleDownload(this)
            trace("initImageSettings", startMs) { ImageLoader.prewarmSettings() }
            sessionRuntimeReady.set(true)
            AppLog.i(TAG, "STARTUP sessionRuntimeInit end reason=$reason elapsed=${SystemClock.elapsedRealtime() - startMs}ms")
            // 青少年模式：后台预加载公益广告分P列表（失败静默，下次 tick 触发时会再拉）
            CoroutineScope(Dispatchers.IO).launch {
                runCatching {
                    com.mytvb.core.common.content.PsasRepository.ensureLoaded()
                }
            }
        }
    }

    fun ensureDataRuntimeReady(reason: String) {
        if (dataRuntimeReady.get()) return
        ensureSessionRuntimeReady("$reason/data")
        synchronized(dataRuntimeInitLock) {
            if (dataRuntimeReady.get()) return
            val startMs = SystemClock.elapsedRealtime()
            AppLog.i(TAG, "STARTUP dataRuntimeInit start reason=$reason")
            // HTTP 客户端和 Retrofit 到 Main 壳可见后再准备，避免拉长 bg_splash。
            trace("initNetworkCore", startMs) { initNetworkCore() }
            dataRuntimeReady.set(true)
            AppLog.i(TAG, "STARTUP dataRuntimeInit end reason=$reason elapsed=${SystemClock.elapsedRealtime() - startMs}ms")
        }
    }

    fun ensureMainRuntimeReady(reason: String) {
        ensureDataRuntimeReady(reason)
    }

    private inline fun trace(name: String, appStartMs: Long, block: () -> Unit) {
        val stepStartMs = SystemClock.elapsedRealtime()
        block()
        AppLog.i(
            TAG,
            "$name end step=${SystemClock.elapsedRealtime() - stepStartMs}ms total=${SystemClock.elapsedRealtime() - appStartMs}ms"
        )
    }

    private fun startSettingsCacheAsync() {
        KoinPlatform.getKoin().get<AppSettingsDataStore>().initCache()
    }

    private fun initSettingsBlocking(reason: String) {
        KoinPlatform.getKoin().get<AppSettingsDataStore>().initCacheBlocking(reason)
    }

    private fun cleanupLegacyDanmakuEngineSetting() {
        KoinPlatform.getKoin().get<AppSettingsDataStore>()
            .removeBlocking(LEGACY_KEY_DANMAKU_LITE_ENGINE)
    }

    private fun initFileCache() {
        FileCacheManager.init()
        // 冷启动兜底：受管缓存目录（BBLLCache/播放器媒体缓存/红果解密流/电台台标持久缓存）
        // 注册进全局总账并延迟收敛一次——写入侧触发点只在下次写入时生效，存量的
        // 跨目录超限（如新增受管目录后的首次启动）靠这里压回上限内。
        GlobalCacheBudget.register(com.mytvb.feature.hongguo.HongguoMediaCache.dir(this))
        GlobalCacheBudget.register(com.mytvb.feature.player.cache.PlayerMediaCache.getCacheDir(this))
        GlobalCacheBudget.register(ImageLoader.stationLogoCacheDir(this))
        Thread {
            Thread.sleep(5_000L)
            GlobalCacheBudget.enforce()
        }.apply {
            isDaemon = true
            name = "cache-budget-boot"
        }.start()
    }
    
    private fun initKoin() {
        startKoin {
            androidLogger(if (BuildConfig.DEBUG) Level.ERROR else Level.NONE)
            androidContext(this@MyBLBLApplication)
            modules(appModules)
        }
    }
    
    private fun initNetworkSession() {
        NetworkManager.initSession(this, syncWebViewCookies = false)
    }

    private fun initNetworkCore() {
        NetworkManager.init(this, syncWebViewCookies = false)
    }

    fun scheduleStartupFirstPagePreload(delayMillis: Long = 0L) {
        if (!firstPagePreloadScheduled.compareAndSet(false, true)) {
            return
        }
        appScope.launch {
            if (delayMillis > 0) {
                delay(delayMillis)
            }
            val startMs = SystemClock.elapsedRealtime()
            AppLog.i(TAG, "STARTUP firstPagePreload schedule start delay=${delayMillis}ms")
            ensureDataRuntimeReady("firstPagePreload")
            // 推荐首页只依赖本地持久化的 cookies。CookieJar 在 NetworkManager.init 阶段
            // 已经从 SP 加载完毕（initSettings 同步阻塞保证 cache 就绪），此处直接发请求即可。
            // 不再做 WebView cookie 同步：webCookieManager 里的 cookie 全部来自 OkHttp
            // saveFromResponse 反向写入，跟我们的 SP 同源，冷启动期没有任何"新 cookie"
            // 可同步；而 WebView 冷加载在电视上 300~800ms，是纯负担。
            if (NetworkManager.isLoggedIn()) {
                KoinPlatform.getKoin().get<com.mytvb.event.AppEventHub>()
                    .dispatch(com.mytvb.event.AppEventHub.Event.UserSessionChanged)
            }
            // 等首屏接口响应的空闲期顺手把内容过滤的关键词自动机构建好（首启一次性 ~20ms）。
            // 单开子协程并行：不推迟下面的首屏请求发出。
            launch { com.mytvb.core.common.content.ContentFilter.prewarm() }
            runCatching {
                KoinPlatform.getKoin().get<RecommendFeedRepository>().preloadFirstPage()
            }.onFailure {
                firstPagePreloadScheduled.set(false)
                AppLog.w(TAG, "STARTUP firstPagePreload failed: ${it.message}")
            }
            AppLog.i(TAG, "STARTUP firstPagePreload schedule end elapsed=${SystemClock.elapsedRealtime() - startMs}ms")
        }
    }

    fun scheduleDeferredSessionPrewarm(delayMillis: Long = 300L) {
        if (!startupPrewarmScheduled.compareAndSet(false, true)) {
            return
        }
        appScope.launch {
            if (delayMillis > 0) {
                delay(delayMillis)
            }
            ensureDataRuntimeReady("sessionPrewarm")
            val startMs = SystemClock.elapsedRealtime()
            if (NetworkManager.isLoggedIn()) {
                AppLog.i(TAG, "STARTUP sessionPrewarm start")
                val success = NetworkManager.prewarmWebSession()
                AppLog.i(
                    TAG,
                    "STARTUP sessionPrewarm end success=$success elapsed=${SystemClock.elapsedRealtime() - startMs}ms"
                )
            } else {
                AppLog.i(TAG, "STARTUP sessionPrewarm skip loggedOut")
                startupPrewarmScheduled.set(false)
            }
        }
    }

    @Suppress("DEPRECATION") // API 34+ 弃用细粒度档位，但需兼容低版本 Android TV 的低内存回调
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // 低内存压力（前台 RUNNING_CRITICAL）或后台中度/完全回收（MODERATE+）时清掉跨页
        // 共享的 ViewHolder 池（每个缓存的视频卡 holder 都挂着封面 Bitmap）。选这两个
        // 阈值而非 UI_HIDDEN，避免刚切后台马上清池、回前台时列表闪重建
        if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE
        ) {
            BaseListFragment.clearSharedVideoPool()
        }
        when {
            level >= 80 -> { // TRIM_MEMORY_COMPLETE
                ImageLoader.clearMemory(this)
                if (!PlayerInstancePool.isAttached()) {
                    PlayerInstancePool.releaseNow("trimMemory_complete")
                }
            }
            level >= 60 -> { // TRIM_MEMORY_MODERATE
                ImageLoader.clearMemory(this)
            }
            level >= 10 -> { // TRIM_MEMORY_RUNNING_LOW
                if (!PlayerInstancePool.isAttached()) {
                    PlayerInstancePool.releaseNow("trimMemory_running_low")
                }
            }
        }
    }
}
