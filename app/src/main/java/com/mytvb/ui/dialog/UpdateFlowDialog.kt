package com.mytvb.ui.dialog

import com.mytvb.core.ui.video.resolveThemedTextColor

import android.content.Context
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Toast
import androidx.appcompat.app.AppCompatDialog
import com.mytvb.BuildConfig
import com.mytvb.R
import com.mytvb.core.common.log.AppLog
import com.mytvb.core.common.update.ApkUpdater
import com.mytvb.core.common.update.UpdateStorage
import com.mytvb.core.ui.base.AppToast
import com.mytvb.core.ui.base.DialogWindowFit
import com.mytvb.core.ui.base.ScaledTextView
import com.mytvb.core.ui.base.UiScale
import com.mytvb.ui.widget.NonFocusableScrollView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 更新流程弹窗：发现新版本确认弹窗 + 下载进度弹窗。
 *
 * 从 SettingsFragment 提取的共享组件，设置页手动检查与启动后自动检查两处复用。
 * 下载协程挂在 [downloadScope]（object 级、随进程存活）上：进度弹窗可「转后台」
 * 关闭后继续下载，宿主页面销毁也不中断，App 进程退出才随之终止；下载完成
 * 自动拉起系统安装界面。转后台后可由 [resumeDownload] 召回进度弹窗。
 */
object UpdateFlowDialog {

    /** 宿主侧状态复位回调：下载被用户取消或失败后，检查条目状态应回到 Idle。 */
    fun interface Listener {
        fun onResetCheckState()
    }

    @Volatile
    var isConfirmShowing = false
        private set

    @Volatile
    var isDownloading = false
        private set

    /** 确认弹窗或下载弹窗任一进行中：启动自动检查据此避让，防止与手动检查双弹。 */
    val isBusy: Boolean
        get() = isConfirmShowing || isDownloading

    // —— 下载进度弹窗状态提升到 object 级 ——
    // 「后台更新」只 dismiss 弹窗、下载 job 继续跑：这些引用让设置页「检查更新」
    // 入口可通过 [resumeDownload] 找回进度 UI。下载收尾（finally）必须整体清空：
    // dialog 与其 view 树持有创建时的 Activity context，长期持有会钉住已销毁的宿主页面。
    // 进度/路径回调可能来自 IO 线程，字段一律 @Volatile 保证跨线程可见。
    @Volatile
    private var activeDialog: AppCompatDialog? = null
    @Volatile
    private var activeProgressBar: ProgressBar? = null
    @Volatile
    private var activeProgressText: ScaledTextView? = null
    @Volatile
    private var activePathText: ScaledTextView? = null
    @Volatile
    private var downloadJob: Job? = null
    @Volatile
    private var activeListener: Listener? = null

    /** 最近一次下载进度与落地路径：转后台期间回调持续更新，召回弹窗据此恢复。 */
    @Volatile
    private var latestProgress: ApkUpdater.Progress? = null
    @Volatile
    private var latestPathHint: String? = null

    /** 下载专用应用级 scope：脱离宿主页面生命周期，转后台/离开设置页都不中断下载。 */
    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun showConfirmDialog(
        context: Context,
        releaseInfo: ApkUpdater.ReleaseInfo,
        cancelTextRes: Int = R.string.cancel,
        onDismissedWithoutDownload: (() -> Unit)? = null,
        listener: Listener? = null,
    ) {
        if (isBusy) return
        isConfirmShowing = true

        // 弹窗密度守卫：上个弹窗（如确认弹窗→下载弹窗连续流程）引发的系统栏显隐
        // 会在 Activity 失焦窗口内重置 DisplayMetrics，onWindowFocusChanged 补钉
        // 不跑；此处必须在取 px 值之前补回，否则字号/间距按系统原始 density 放大
        UiScale.ensureApplied(context.resources)

        val resources = context.resources
        val px40 = resources.getDimensionPixelSize(R.dimen.px40)
        val px35 = resources.getDimensionPixelSize(R.dimen.px35)
        val px20 = resources.getDimensionPixelSize(R.dimen.px20)
        val px18 = resources.getDimensionPixelSize(R.dimen.px18)
        val px16 = resources.getDimensionPixelSize(R.dimen.px16)
        val px14 = resources.getDimensionPixelSize(R.dimen.px14)
        val px10 = resources.getDimensionPixelSize(R.dimen.px10)
        val textColor = resolveThemedTextColor(context, android.R.attr.textColorPrimary, 0xFFEEEEEE.toInt())

        val dialog = AppCompatDialog(context, R.style.DialogTheme)
        dialog.setCanceledOnTouchOutside(true)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.dialog_background)
            isClickable = true
            isFocusable = false
            isFocusableInTouchMode = false
            setOnClickListener { dialog.dismiss() }
        }

        root.addView(ScaledTextView(context).apply {
            text = context.getString(R.string.update_found_new)
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.px36))
            setTypeface(null, android.graphics.Typeface.BOLD)
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.setMargins(px40, px35, px40, px20)
            layoutParams = lp
        })

        root.addView(View(context).apply {
            setBackgroundColor(0x1FFFFFFF)
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, resources.getDimensionPixelSize(R.dimen.px2))
            lp.setMargins(px18, 0, px18, 0)
            layoutParams = lp
        })

        // 更新日志可能很长：正文钳到 55% 屏高转为滚动，避免整个弹窗高度超屏把按钮顶出屏幕。
        // weight=1：部分系统（如华为 Android 10 电视）window WRAP_CONTENT 时会把超限内容的
        // 尾部（按钮行）直接裁掉——weight 让正文吃剩余空间，标题与按钮行永远优先保留
        val notesScroll = NonFocusableScrollView(context).apply {
            maxHeight = (resources.displayMetrics.heightPixels * 0.55f).toInt()
            // 滚动条常驻且加粗（内容不满 maxHeight 不显示，不会误显示），
            // 上下渐隐边缘提示还有未滚到的内容
            persistentScrollBar = true
            // ScrollView 构造默认 focusable，不关掉会抢走弹窗初始焦点，按钮永远落不上
            isFocusable = false
            scrollBarWidth = resources.getDimensionPixelSize(R.dimen.px8)
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(resources.getDimensionPixelSize(R.dimen.px30))
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.setMargins(px40, px20, px40, 0)
            lp.weight = 1f
            layoutParams = lp
        }
        // 滚动条位置诊断：滚动过程记录 thumb 几何（ScrollBarDebug）
        notesScroll.scrollDebugTag = "otaNotes"
        notesScroll.addView(ScaledTextView(context).apply {
            val notes = if (releaseInfo.releaseNotes.isNotBlank()) {
                context.getString(R.string.update_release_notes_format, formatReleaseNotes(releaseInfo.releaseNotes))
            } else ""
            text = context.getString(
                R.string.update_confirm_message_format,
                BuildConfig.VERSION_NAME,
                releaseInfo.versionName,
                notes
            )
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.px30))
            setLineSpacing(resources.getDimension(R.dimen.px6), 1f)
        })
        root.addView(notesScroll)

        val actionContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.setMargins(px18, px20, px18, px18)
            layoutParams = lp
        }

        var cancelButton: ScaledTextView? = null
        // 保存位置切换（issue#129）：部分电视 /data 被厂商加密/余量不足写不进安装包，
        // 需要能改下到 U 盘。仅检测到可写 U 盘时才出现，没有 U 盘的机器界面与旧版一致。
        // OK 键在「内部存储 / U盘」间切换并立即落设置（与设置页同名字段同源）。
        val usbTargets = UpdateStorage.listUsbTargets(context)
        AppLog.i(
            "UpdateFlowDialog",
            "confirm dialog: choiceBefore=${UpdateStorage.currentChoice(context)} " +
                "writableUsb=${usbTargets.size} [" +
                usbTargets.joinToString { "dir=${it.dir.absolutePath} vol=${it.volumeId}" } + "]"
        )
        if (usbTargets.isNotEmpty()) {
            var locationChoice = UpdateStorage.currentChoice(context)
            val locationButton = ScaledTextView(context).apply {
                setTextColor(textColor)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.px30))
                setPadding(px16, px14, px16, px14)
                isClickable = true
                isFocusable = true
                setBackgroundResource(R.drawable.bg_dialog_button)
            }
            fun refreshLocationLabel() {
                locationButton.text = context.getString(
                    if (locationChoice == UpdateStorage.CHOICE_USB) {
                        R.string.update_storage_label_usb
                    } else {
                        R.string.update_storage_label_internal
                    }
                )
            }
            refreshLocationLabel()
            locationButton.setOnClickListener {
                locationChoice = if (locationChoice == UpdateStorage.CHOICE_USB) {
                    UpdateStorage.CHOICE_INTERNAL
                } else {
                    UpdateStorage.CHOICE_USB
                }
                UpdateStorage.saveChoice(context.applicationContext, locationChoice)
                refreshLocationLabel()
                AppLog.i("UpdateFlowDialog", "confirm dialog: location switched to $locationChoice")
            }
            actionContainer.addView(locationButton, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
            // 按钮组推到右侧，位置项独立在左
            actionContainer.addView(View(context), LinearLayout.LayoutParams(0, 1).apply { weight = 1f })
        }
        // 以任何非下载途径关闭（稍后/点卡片空白/BACK）都视为「本次不更新」：
        // 自动检查场景据此记录忽略版本，下次启动不再弹同一版本
        var launchDownload = false
        dialog.setOnDismissListener {
            isConfirmShowing = false
            if (!launchDownload) onDismissedWithoutDownload?.invoke()
        }
        listOf(context.getString(cancelTextRes) to { dialog.dismiss() }, context.getString(R.string.update_download_action) to {
            launchDownload = true
            dialog.dismiss()
            startDownloadApk(context, releaseInfo, listener)
        }).forEach { (text, action) ->
            val button = ScaledTextView(context).apply {
                this.text = text
                setTextColor(textColor)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.px32))
                setPadding(px16, px14, px16, px14)
                isClickable = true
                isFocusable = true
                setOnClickListener { action() }
                setBackgroundResource(R.drawable.bg_dialog_button)
            }
            if (text == context.getString(cancelTextRes)) cancelButton = button
            actionContainer.addView(button, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                setMargins(px10, 0, px10, 0)
            })
        }

        root.addView(actionContainer)
        DialogWindowFit.overlay(
            dialog,
            DialogWindowFit.wrapContentInScroll(context, root),
            // 更新日志单行动辄 20+ 字，px800 档正文区仅约 24 字宽必然折行破碎，
            // 用使用技巧弹窗同款 px1100
            resources.getDimensionPixelSize(R.dimen.px1100),
            cancelOnOutside = false,
            tag = "riskControl"
        )
        // 焦点在按钮上时 DPAD 上/下不会路由进 ScrollView，由弹窗层转发驱动正文滚动；
        // 左右/确认/返回不拦，按钮焦点切换与关闭行为不受影响
        dialog.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            val step = resources.getDimensionPixelSize(R.dimen.px120)
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    notesScroll.smoothScrollBy(0, -step)
                    true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    notesScroll.smoothScrollBy(0, step)
                    true
                }
                else -> false
            }
        }
        // Activity 恰在此时销毁等极端场景 show 会抛 BadToken，需复位守卫，别让自动检查从此哑掉
        if (!showSafely(dialog)) {
            isConfirmShowing = false
            return
        }
        // TV 弹窗惯例显式落焦点（其余弹窗均有）：默认在「取消/稍后」安全侧，防误触直接开下载；
        // 遥控器左右在两按钮间切换，上下滚正文。show 后立即调会被 ViewRootImpl 的
        // 初始焦点分配覆盖，必须等首次布局完成
        root.post {
            cancelButton?.requestFocus()
            // 布局稳定后的滚动区几何快照：内层正文区 + 外层 wrap 滚动容器是否可滚
            val notesChild = notesScroll.getChildAt(0)
            val outerScroll = root.parent as? com.mytvb.ui.widget.NonFocusableScrollView
            outerScroll?.scrollDebugTag = "otaOuter"
            com.mytvb.core.common.log.AppLog.i(
                "ScrollBarDebug",
                "[otaNotes] settled notesH=${notesScroll.height} childH=${notesChild?.height} " +
                    "maxHeight=${notesScroll.maxHeight} scrollable=${notesScroll.height < (notesChild?.height ?: 0)} | " +
                    "outerH=${outerScroll?.height} outerChildH=${root.height} outerScrollable=${((outerScroll?.height ?: 0) < root.height)}"
            )
        }
    }

    /**
     * 把更新日志格式化为「1. xxx。」带编号、带句号的展示形态。
     *
     * 数据源两种形态都可能出现：version.json 的裸文本行（\n 分隔）与
     * GitHub Release 正文的 "- " markdown 行（api.github.com 兜底链路），
     * 均无编号无句号；此处剥掉行首已有的列表符/编号统一重新编号，结尾
     * 无终止标点的补句号。编号后必须跟空格才视为编号（避免误剥
     * 「1.5倍速」这类数字开头正文）。
     */
    private fun formatReleaseNotes(raw: String): String {
        return raw.lines()
            .map { line ->
                line.trim().replace(Regex("^(?:[-*•]\\s+|\\d{1,2}[.、)]\\s+)"), "")
            }
            .filter { it.isNotBlank() }
            .mapIndexed { index, body ->
                val punctuated = if (body.last() in "。！？.!?") body else "$body。"
                "${index + 1}. $punctuated"
            }
            .joinToString("\n")
    }

    /** 宿主 Activity 已销毁等极端场景 show 抛 BadToken，吞掉并返回 false 由调用方复位守卫 */
    private fun showSafely(dialog: AppCompatDialog): Boolean {
        return try {
            dialog.show()
            true
        } catch (t: Throwable) {
            AppLog.w("UpdateFlowDialog", "show dialog failed: ${t.message}")
            false
        }
    }

    /** 下载进度弹窗的各部件引用：构建与召回共用同一份结构，按钮行为由构建函数内闭包固定。 */
    private class DownloadDialogUi(
        val dialog: AppCompatDialog,
        val root: LinearLayout,
        val progressBar: ProgressBar,
        val progressText: ScaledTextView,
        val pathText: ScaledTextView,
        val backgroundButton: ScaledTextView,
    )

    /**
     * 构建下载进度弹窗（不含 show）：[startDownloadApk] 与 [resumeDownload] 共用，
     * 保证召回弹窗与原弹窗结构、视觉、按钮行为完全一致。
     */
    private fun buildDownloadProgressDialog(context: Context): DownloadDialogUi {
        // 按钮回调里的 Toast 走 applicationContext：弹窗可转后台跨页面存活，
        // 不持有宿主 Activity
        val appContext = context.applicationContext

        val resources = context.resources
        val px40 = resources.getDimensionPixelSize(R.dimen.px40)
        val px35 = resources.getDimensionPixelSize(R.dimen.px35)
        val px20 = resources.getDimensionPixelSize(R.dimen.px20)
        val px18 = resources.getDimensionPixelSize(R.dimen.px18)
        val px16 = resources.getDimensionPixelSize(R.dimen.px16)
        val px14 = resources.getDimensionPixelSize(R.dimen.px14)
        val px10 = resources.getDimensionPixelSize(R.dimen.px10)
        val textColor = resolveThemedTextColor(context, android.R.attr.textColorPrimary, 0xFFEEEEEE.toInt())

        val dialog = AppCompatDialog(context, R.style.DialogTheme)
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.dialog_background)
        }

        val titleView = ScaledTextView(context).apply {
            text = context.getString(R.string.update_downloading_title)
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.px36))
            setTypeface(null, android.graphics.Typeface.BOLD)
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.setMargins(px40, px35, px40, px20)
            layoutParams = lp
        }
        root.addView(titleView)

        root.addView(View(context).apply {
            setBackgroundColor(0x1FFFFFFF)
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, resources.getDimensionPixelSize(R.dimen.px2))
            lp.setMargins(px18, 0, px18, 0)
            layoutParams = lp
        })

        val progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, resources.getDimensionPixelSize(R.dimen.px20))
            lp.setMargins(px40, px20, px40, 0)
            layoutParams = lp
        }
        root.addView(progressBar)

        val progressText = ScaledTextView(context).apply {
            text = context.getString(R.string.connecting)
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.px26))
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.setMargins(px40, px14, px40, 0)
            layoutParams = lp
        }
        root.addView(progressText)

        // 落地路径（issue#129）：选 U 盘时用户需要知道包写到哪，出问题也能自己找回来
        val pathText = ScaledTextView(context).apply {
            text = ""
            visibility = View.GONE
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.px22))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.setMargins(px40, px10, px40, 0)
            layoutParams = lp
        }
        root.addView(pathText)

        val actionContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.setMargins(px18, px20, px18, px18)
            layoutParams = lp
        }

        // 转后台：只关进度弹窗，不动下载 job、不复位 isDownloading（继续避让
        // 自动检查/重复下载）；完成/失败/取消由下载 job 收尾统一复位
        val backgroundButton = ScaledTextView(context).apply {
            text = context.getString(R.string.update_download_background)
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.px32))
            setPadding(px16, px14, px16, px14)
            isClickable = true
            isFocusable = true
            setBackgroundResource(R.drawable.bg_dialog_button)
            setOnClickListener {
                dialog.dismiss()
                AppToast.show(appContext, appContext.getString(R.string.update_background_toast), Toast.LENGTH_LONG)
            }
        }

        val cancelButton = ScaledTextView(context).apply {
            text = context.getString(R.string.cancel)
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.px32))
            setPadding(px16, px14, px16, px14)
            isClickable = true
            isFocusable = true
            setBackgroundResource(R.drawable.bg_dialog_button)
            setOnClickListener {
                // job 与 listener 读 object 级引用：原弹窗与召回弹窗取消的是同一个下载
                downloadJob?.cancel()
                dialog.dismiss()
                activeListener?.onResetCheckState()
            }
        }

        listOf(backgroundButton, cancelButton).forEach { button ->
            actionContainer.addView(button, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                setMargins(px10, 0, px10, 0)
            })
        }
        root.addView(actionContainer)

        DialogWindowFit.overlay(
            dialog,
            DialogWindowFit.wrapContentInScroll(context, root),
            resources.getDimensionPixelSize(R.dimen.px800),
            tag = "apkDownload"
        )
        return DownloadDialogUi(dialog, root, progressBar, progressText, pathText, backgroundButton)
    }

    /**
     * 下载进度回调统一收口：无条件记录最新进度，再刷到当前活跃 UI。
     * 转后台后回调照常到达，弹窗不在显示时只记录不刷 UI——召回时靠这份记录
     * 恢复到当前最新进度（替代原先「弹窗不在显示直接丢弃进度」的语义）。
     */
    private fun onDownloadProgress(appContext: Context, progress: ApkUpdater.Progress) {
        // 无条件记录：这是召回弹窗能恢复到最新进度的唯一数据来源
        latestProgress = progress
        val dialog = activeDialog ?: return
        val progressBar = activeProgressBar ?: return
        val progressText = activeProgressText ?: return
        // 回调可能来自 IO 线程：post 切主线程；捕获局部引用，迟到投递不误刷新弹窗
        progressText.post {
            if (!dialog.isShowing) return@post
            applyProgressToUi(appContext, progressBar, progressText, progress)
        }
    }

    /** 落地路径解析完成（IO 线程到达）：无条件记录，刷到当前活跃弹窗；召回弹窗据此恢复路径行。 */
    private fun onPathResolved(appContext: Context, apkPath: String) {
        latestPathHint = apkPath
        val pathText = activePathText ?: return
        pathText.post {
            pathText.text = appContext.getString(R.string.update_saving_to_format, apkPath)
            pathText.visibility = View.VISIBLE
        }
    }

    /** 把一条进度刷到指定进度条/文本：实时回调与召回恢复共用同一份渲染逻辑，避免两份拷贝。 */
    private fun applyProgressToUi(
        appContext: Context,
        progressBar: ProgressBar,
        progressText: ScaledTextView,
        progress: ApkUpdater.Progress,
    ) {
        when (progress) {
            is ApkUpdater.Progress.Connecting -> {
                progressText.text = appContext.getString(R.string.connecting)
                progressBar.isIndeterminate = true
            }
            is ApkUpdater.Progress.Downloading -> {
                progressBar.isIndeterminate = false
                progress.percent?.let { progressBar.progress = it }
                progressText.text = progress.hint
            }
            is ApkUpdater.Progress.Done -> {}
            is ApkUpdater.Progress.Retrying -> {
                progressText.text = appContext.getString(R.string.retrying_format, progress.attempt, progress.maxAttempts)
                progressBar.isIndeterminate = true
            }
        }
    }

    /** dismiss 当前活跃进度弹窗（可能已被「后台更新」关过，重复 dismiss 无害）。 */
    private fun dismissActiveDialog() {
        activeDialog?.dismiss()
    }

    /**
     * 下载收尾统一清 object 级弹窗/view/job/listener/进度引用。
     * dialog 与其 view 树持有创建时的 Activity context，转后台的下载可存活很久，
     * 不清空会把已销毁的宿主 Activity 钉在内存里造成泄漏。
     */
    private fun clearActiveDownloadUi() {
        activeDialog = null
        activeProgressBar = null
        activeProgressText = null
        activePathText = null
        downloadJob = null
        activeListener = null
        latestProgress = null
        latestPathHint = null
    }

    /**
     * 召回转后台的下载进度弹窗：下载进行中且活跃弹窗未在显示时，重建与
     * [startDownloadApk] 完全同构的进度弹窗，应用已记录的最新进度后 show。
     * 已在显示或非下载中返回 false，调用方继续走原流程。
     */
    fun resumeDownload(context: Context): Boolean {
        if (!isDownloading) return false
        activeDialog?.let { if (it.isShowing) return false }

        // 密度守卫：与 startDownloadApk 同因，取 px 值之前必须补回
        UiScale.ensureApplied(context.resources)
        val appContext = context.applicationContext

        val ui = buildDownloadProgressDialog(context)
        activeDialog = ui.dialog
        activeProgressBar = ui.progressBar
        activeProgressText = ui.progressText
        activePathText = ui.pathText

        // 先应用已记录的最新进度/路径再 show：召回瞬间直接呈现当前状态，
        // 不闪回 0%「连接中」；此时还没有新回调到达，等下一个回调起继续实时刷新
        latestProgress?.let { applyProgressToUi(appContext, ui.progressBar, ui.progressText, it) }
        latestPathHint?.let { path ->
            ui.pathText.text = appContext.getString(R.string.update_saving_to_format, path)
            ui.pathText.visibility = View.VISIBLE
        }

        if (!showSafely(ui.dialog)) {
            // 宿主已销毁等 BadToken 场景：清掉刚建的引用，下载继续跑，下次入口可再试
            clearActiveDownloadUi()
            return false
        }
        // 默认聚焦「后台下载」安全侧（非破坏性操作），与原弹窗同款 post 等待首次布局
        ui.root.post { ui.backgroundButton.requestFocus() }
        return true
    }

    fun startDownloadApk(
        context: Context,
        releaseInfo: ApkUpdater.ReleaseInfo,
        listener: Listener? = null,
    ) {
        if (isDownloading) {
            AppToast.show(context, context.getString(R.string.update_in_progress_toast), Toast.LENGTH_SHORT)
            return
        }

        // 下载可能转后台跨页面存活：网络/安装/Toast 一律走 applicationContext，
        // 避免持有已销毁的宿主 Activity
        val appContext = context.applicationContext

        // 目标目录（内部缓存/U 盘）在 IO 线程解析：U 盘可用性要实测写入探针，
        // 主线程上做会卡一帧；同版本已下载包的复用判断也随之挪进下载协程
        isDownloading = true

        // 新下载先清上一轮残留进度，listener 存字段供召回弹窗的取消按钮/失败收尾用
        latestProgress = null
        latestPathHint = null
        activeListener = listener

        // 密度守卫须在取 px 值之前：确认弹窗 dismiss 后 Activity 尚未重获焦点，
        // 期间系统重置的 DisplayMetrics 无人补钉，取值会按原始 density 放大数倍
        UiScale.ensureApplied(context.resources)

        val ui = buildDownloadProgressDialog(context)
        activeDialog = ui.dialog
        activeProgressBar = ui.progressBar
        activeProgressText = ui.progressText
        activePathText = ui.pathText

        if (!showSafely(ui.dialog)) {
            // 引用刚建即弃：一并清空，别留空壳引用占着 Activity context
            clearActiveDownloadUi()
            isDownloading = false
            return
        }
        // 默认聚焦「后台下载」安全侧（非破坏性操作），与确认弹窗同款 post 等待首次布局
        ui.root.post { ui.backgroundButton.requestFocus() }

        // isDownloading 的复位统一放 finally：进度弹窗转后台关闭后 dismiss 不再
        // 触发任何复位，完成/失败/取消三条路径都收口到这里
        downloadJob = downloadScope.launch {
            try {
                val apkFile = withContext(Dispatchers.IO) {
                    // 目标目录在这里解析：U 盘可用性靠写入探针实测，不能在主线程做。
                    // 用户选了 U 盘但此刻没插/只读 → resolveDir 静默回退内部缓存，这里补一句提示
                    val targetDir = UpdateStorage.resolveDir(appContext)
                    val fellBack = UpdateStorage.currentChoice(appContext) == UpdateStorage.CHOICE_USB &&
                        UpdateStorage.isInternalDir(appContext, targetDir)
                    AppLog.i(
                        "UpdateFlowDialog",
                        "download target choice=${UpdateStorage.currentChoice(appContext)} " +
                            "dir=${targetDir.absolutePath} fellBackToInternal=$fellBack " +
                            "free=${UpdateStorage.usableSpace(targetDir)}B"
                    )
                    if (fellBack) {
                        AppToast.show(
                            appContext,
                            appContext.getString(R.string.update_usb_unavailable_fallback),
                            Toast.LENGTH_LONG
                        )
                    }
                    onPathResolved(appContext, File(targetDir, "update.apk").absolutePath)
                    // 同一会话内已有同版本完整包（如下载完但安装界面被关掉没装）：
                    // 直接复用弹安装界面，不重新下载
                    ApkUpdater.findDownloadedApk(appContext, releaseInfo.versionName, targetDir)
                        ?: ApkUpdater.downloadApk(appContext, releaseInfo.apkUrl, targetDir) { progress ->
                            onDownloadProgress(appContext, progress)
                        }
                }
                dismissActiveDialog()
                val submitted = ApkUpdater.installApk(appContext, apkFile)
                if (!submitted) {
                    // Session 提交失败（个别 ROM 的 PackageInstaller 缺陷）：包已在盘上，
                    // 告知路径让用户用文件管理器手动安装，不当作下载失败
                    AppToast.show(
                        appContext,
                        appContext.getString(R.string.update_install_saved_to_format, apkFile.absolutePath),
                        Toast.LENGTH_LONG
                    )
                }
            } catch (e: Exception) {
                if (e is CancellationException) return@launch
                dismissActiveDialog()
                AppLog.e("UpdateFlowDialog", "download apk failed", e)
                val raw = e.message.orEmpty()
                val hint = when {
                    e is java.net.SocketTimeoutException -> appContext.getString(R.string.net_timeout_toast)
                    e is java.net.UnknownHostException -> appContext.getString(R.string.net_unavailable_toast)
                    // U 盘写满/只读：ENOSPC、Read-only file system、Permission denied
                    raw.contains("ENOSPC", true) || raw.contains("No space", true) ||
                        raw.contains("Read-only", true) || raw.contains("Permission denied", true) ->
                        appContext.getString(R.string.update_error_storage_write)
                    e is java.io.IOException -> appContext.getString(R.string.net_error_toast)
                    else -> appContext.getString(R.string.download_failed_toast)
                }
                AppToast.show(appContext, hint, Toast.LENGTH_LONG)
                activeListener?.onResetCheckState()
            } finally {
                isDownloading = false
                // object 级弹窗引用持有 Activity context：无论完成/失败/取消，
                // 下载收尾必须整体清空，否则长时间后台下载会钉住已销毁的宿主页面
                clearActiveDownloadUi()
            }
        }
    }
}
