package com.mytvb.core.ui.base

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.mytvb.MyBLBLApplication
import com.mytvb.R
import com.mytvb.core.common.log.AppLog
import com.mytvb.core.common.settings.AppSettingsDataStore
import com.mytvb.core.ui.focus.dispatchNavKeyWithSound
import androidx.viewbinding.ViewBinding
import org.koin.android.ext.android.inject

abstract class BaseActivity<VB : ViewBinding> : AppCompatActivity() {

    protected lateinit var binding: VB
    private var initialFullscreenModeDeferred = false
    private var createdOrientation: Int = Configuration.ORIENTATION_UNDEFINED

    abstract fun getViewBinding(): VB

    protected val appSettings: AppSettingsDataStore by inject()

    /** 是否强制横屏（默认跟随设置「屏幕方向」；特殊页面可覆写为 true）。 */
    protected open fun shouldForceLandscape(): Boolean = false

    /** 横↔竖屏切换时是否重建 Activity 以重新加载 layout-port/layout（播放器等需无缝切布局的页面覆写为 false）。 */
    protected open fun recreateOnOrientationChange(): Boolean = true

    /** 竖屏形态下是否由根布局 insets listener 补顶部安全区 padding（显示状态栏时含状态栏高度；播放页等全屏视频宿主覆写为 false）。 */
    protected open fun applyPortraitCutoutInset(): Boolean = true

    override fun attachBaseContext(newBase: Context) {
        // 首个 Activity 此刻 Koin 尚未启动，refresh 只能发生在 onCreate，
        // 此处先用缓存档位把 density 钉住，保证首个 inflate 就走正确倍率
        UiScale.apply(newBase.resources, "attach")
        super.attachBaseContext(newBase)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        (application as? MyBLBLApplication)?.ensureUiRuntimeReady("${this::class.java.simpleName}.onCreate")
        // 设置缓存必须就绪后再读：ensureUiRuntimeReady 只启动**异步**读盘，而紧接着的
        // UiTextScale/UiScale/UiCardSize/applyTheme 全走 getCachedXxx——cache miss 时
        // 会静默返回默认值（主题默认 1=黑色），于是冷启动首个页面用错主题、字体档位，
        // 等异步读盘完成后打开的页面才正常（issue#144 验收实测：同一进程主页黑、
        // 随后打开的设置页白，正是读竞态而非写入丢失）。
        // initCacheBlocking 内部若已有异步 job 在跑则 join 它（不重复读盘），
        // 首次调用只等剩余读盘时间（本机 30~80ms），之后 AtomicBoolean 守卫零成本。
        appSettings.initCacheBlocking("${this::class.java.simpleName}.onCreate")
        UiOrientation.refresh(this, appSettings)
        UiOrientation.apply(this, forceLandscape = shouldForceLandscape())
        createdOrientation = resources.configuration.orientation
        // 必须在 super.onCreate 之前安装：AppCompat 检测到已有 Factory 会跳过自装
        UiTextScale.refresh(appSettings)
        UiScale.refresh(
            appSettings,
            resources.displayMetrics.widthPixels,
            resources.displayMetrics.heightPixels
        )
        UiScale.apply(resources, "onCreate")
        // 自绘卡片等走 applicationContext 的 Resources，recreate 后须同步钉到新档位
        application.resources?.let { UiScale.apply(it, "onCreate/appRes") }
        UiCardSize.refresh(appSettings)
        UiTextScaleFactory.install(layoutInflater)
        // `LayoutInflater.from(this)` 是 ContextThemeWrapper 缓存的那份 inflater
        // （RecyclerView item、Dialog 布局等走它），与 layoutInflater 是两个实例，
        // 需单独装密度守卫，避免系统重置密度后这些 inflate 的页面放大
        UiTextScaleFactory.installDensityGuard(LayoutInflater.from(this))
        applyTheme()
        super.onCreate(savedInstanceState)
        configureWindowChrome()
        if (deferInitialFullscreenMode()) {
            initialFullscreenModeDeferred = true
        } else {
            applyFullscreenMode()
        }
        binding = getViewBinding()
        setContentView(binding.root)
        installPortraitCutoutInsetIfNeeded()
        initView()
        initData()
        initObserver()
        if (initialFullscreenModeDeferred) {
            applyFullscreenModeAfterFirstDraw()
        }
    }

    override fun onResume() {
        super.onResume()
        // 栈下旧 Activity 恢复时同步屏幕方向偏好与密度档位（设置变更后返回时保持全栈一致）
        UiOrientation.apply(this, forceLandscape = shouldForceLandscape())
        UiScale.apply(resources, "onResume")
        if (!initialFullscreenModeDeferred) {
            applyFullscreenMode()
        }
    }

    /**
     * 声明 configChanges 的 Activity 在系统配置变化（系统栏显隐、方向/窗口尺寸切换）时
     * 不重建，但系统会用真实显示指标重置 DisplayMetrics，把钉住的 density 抹掉；
     * 在回调末尾补钉，否则此后新 inflate 的页面（如设置页）会整体放大数倍。
     * 若发生横↔竖屏跨越（非 180° 正反横屏翻转）且当前页允许重建，则 recreate 以切换 layout-port/layout。
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        UiScale.apply(resources, "config")
        application.resources?.let { UiScale.apply(it, "config/appRes") }
        if (recreateOnOrientationChange() &&
            newConfig.orientation != Configuration.ORIENTATION_UNDEFINED &&
            createdOrientation != Configuration.ORIENTATION_UNDEFINED &&
            newConfig.orientation != createdOrientation
        ) {
            createdOrientation = newConfig.orientation
            recreate()
            return
        }
        // 不重建的页面（如竖屏半屏播放器）横↔竖形态切换时重放系统栏显隐，
        // 半屏（显示状态栏）↔横屏全屏（沉浸）即时切换不残留
        if (!initialFullscreenModeDeferred) {
            applyFullscreenMode()
        }
    }

    private fun installPortraitCutoutInsetIfNeeded() {
        if (!applyPortraitCutoutInset()) return
        val root = binding.root
        val baseLeft = root.paddingLeft
        val baseTop = root.paddingTop
        val baseRight = root.paddingRight
        val baseBottom = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            // 窗口恒 edge-to-edge（见 applyFullscreenMode），decor fit 让位在 15+ 被强制
            // no-op、旧版本置 true 又会让 DecorView 提前消费 insets，故顶部让位统一在
            // view 层用物理像素补 padding：
            // - 显示状态栏：补 systemBars or displayCutout 的 top（or 合并取 max，天然含挖孔）
            // - 竖屏沉浸（状态栏隐藏）：仅补挖孔
            // - 横屏沉浸：不补
            // hide/show 状态栏时系统会重发 insets，此处自动重算，无需额外清理
            val topExtra = if (UiOrientation.shouldShowSystemBars(this@BaseActivity)) {
                insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                ).top
            } else if (UiOrientation.isPortraitScreen(resources)) {
                insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.displayCutout()).top
            } else {
                0
            }
            if (v.paddingTop != baseTop + topExtra) {
                v.setPadding(baseLeft, baseTop + topExtra, baseRight, baseBottom)
            }
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // scale 探针：decor/根布局若停在过渡动画中间态（scale<1）即"整页变小"的 view 层根因；
        // 失焦窗口也打——Activity/窗口过渡动画正是在失焦-复焦之间跑的
        val decor = window.decorView
        val root = if (this::binding.isInitialized) binding.root else null
        AppLog.d(
            "UiScale",
            "probe[scale] focus=$hasFocus decor=${decor.width}x${decor.height}@${decor.scaleX}/${decor.scaleY}" +
                (root?.let { " root=${it.width}x${it.height}@${it.scaleX}/${it.scaleY}" } ?: "")
        )
        if (hasFocus) {
            // 窗口重新获得焦点（含系统栏显隐、从播放页返回）后再补一次，缩短密度错误窗口
            UiScale.probe("winFocus", this)
            UiScale.apply(resources, "focus")
            if (!initialFullscreenModeDeferred) {
                applyFullscreenMode()
            }
        }
    }

    open fun initView() {}
    open fun initData() {}
    open fun initObserver() {}
    protected open fun deferInitialFullscreenMode(): Boolean = false

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 方向键移动焦点成功时播放导航音,逻辑在公共分发器 FocusNavSound.dispatchNavKeyWithSound
        return window.dispatchNavKeyWithSound(event) { super.dispatchKeyEvent(event) }
    }

    open fun applyTheme() {
        val themeIndex = appSettings.getCachedInt("theme", 1)
        setTheme(themeIndexToResId(themeIndex))
    }

    companion object {
        /**
         * 主题 index → Theme resId 映射。Application 阶段的预 inflate 也用它，避免
         * 用错 theme 导致 ?attr/xxx 解析不到。
         */
        fun themeIndexToResId(themeIndex: Int): Int {
            return when (themeIndex) {
                0 -> R.style.DarkTheme
                1 -> R.style.DarkTheme
                2 -> R.style.WhiteTheme
                3 -> R.style.ClassicsTheme
                4 -> R.style.PinkTheme
                5 -> R.style.BlueTheme
                6 -> R.style.PurpleTheme
                7 -> R.style.RedTheme
                8 -> R.style.OledBlackTheme
                else -> R.style.DarkTheme
            }
        }
    }

    private fun configureWindowChrome() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
    }

    private fun applyFullscreenModeAfterFirstDraw() {
        val root = binding.root
        root.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (root.viewTreeObserver.isAlive) {
                    root.viewTreeObserver.removeOnPreDrawListener(this)
                }
                root.post {
                    initialFullscreenModeDeferred = false
                    applyFullscreenMode()
                }
                return true
            }
        })
    }

    private fun applyFullscreenMode() {
        // 窗口恒 edge-to-edge：targetSdk 35 在 Android 15+ 强制 edge-to-edge，
        // setDecorFitsSystemWindows(true) 被系统禁用为 no-op，窗口级让位不再提供；
        // 旧版本置 true 则由 DecorView 提前消费 insets（root listener 收到 0），
        // 两版口径不一。故统一恒 false，顶部让位改由根布局 insets listener 补 padding
        // （见 installPortraitCutoutInsetIfNeeded）。
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // 竖屏模式下普通页面显示系统状态栏，仅全屏播放（横屏形态）保持沉浸；
        // 横屏模式恒沉浸，与历史行为一致。
        val immersive = !UiOrientation.shouldShowSystemBars(this)
        // 弹窗跟随宿主沉浸状态：宿主显示系统栏时，弹窗同样不 hide
        DialogWindowFit.followHostFullscreen = immersive
        if (immersive) {
            enterImmersiveFullscreen()
        } else {
            DialogWindowFit.followHostLightStatusBars = isLightTheme()
            showSystemBars()
        }
    }

    /**
     * 当前主题是否浅色：解析主题 backgroundColor 亮度判定，与弹窗遮罩
     * （[DialogWindowFit.resolveDimBackground]）同源，白主题下状态栏图标用深色。
     */
    private fun isLightTheme(): Boolean {
        val tv = android.util.TypedValue()
        if (!theme.resolveAttribute(R.attr.backgroundColor, tv, true)) return false
        val bg = tv.data and 0xFFFFFF
        val luminance =
            (0.299 * (bg shr 16 and 0xFF) + 0.587 * (bg shr 8 and 0xFF) + 0.114 * (bg and 0xFF)) / 255.0
        return luminance > 0.5
    }

    private fun enterImmersiveFullscreen() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun showSystemBars() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = isLightTheme()
        controller.show(WindowInsetsCompat.Type.systemBars())
    }
}
