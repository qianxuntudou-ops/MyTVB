package com.mytvb.feature.player

import androidx.media3.common.util.UnstableApi

import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.mytvb.R
import com.mytvb.core.common.log.AppLog
import com.mytvb.core.ui.base.DialogWindowFit
import com.mytvb.core.ui.base.ScaledTextView
import com.mytvb.core.ui.base.isPortraitScreen
import com.mytvb.core.ui.focus.FocusAutoSwitch
import com.mytvb.core.ui.focus.dispatchNavKeyWithSound
import com.mytvb.core.ui.video.resolveThemedTextColor
import com.mytvb.feature.player.VideoPlayerViewModel.PlayableEpisode

/** 合集面板分组大小：一页最多 50 个稿件卡片。 */
private const val SEASON_GROUP_SIZE = 50

/**
 * 合集选集弹窗。BACK 键由 AppCompat 的 OnBackPressedDispatcher 在窗口层
 * 直接消费（不经过 view 树与 onKeyDown），所以通过 [backPressedHandler]
 * 注册 callback 拦截：返回 false 表示已处理（回分层焦点），
 * 返回 true 走默认关闭流程。
 */
class SeasonEpisodeDialog(
    context: AppCompatActivity,
    backPressedHandler: () -> Boolean
) : AppCompatDialog(context, R.style.DialogTheme) {

    init {
        onBackPressedDispatcher.addCallback(
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    AppLog.i("SeasonPanel", "dispatcher handleOnBackPressed")
                    if (backPressedHandler()) {
                        // 默认行为：关闭弹窗（等价 onBackPressed → cancel）
                        this@SeasonEpisodeDialog.cancel()
                    }
                    // 否则已由 handler 处理（焦点回卡片/页签），弹窗保持打开
                }
            }
        )
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 方向键移动焦点成功时播导航音（页签/列表显式落焦与系统落焦都在 super 内发生）
        return window.dispatchNavKeyWithSound(event) { super.dispatchKeyEvent(event) }
    }
}

private fun isFocusInsideRecyclerView(focus: View?, recyclerView: RecyclerView?): Boolean {
    return hasAncestor(focus, recyclerView)
}

private fun hasAncestor(view: View?, ancestor: View?): Boolean {
    if (view == null || ancestor == null) return false
    var current: View? = view
    while (current != null) {
        if (current === ancestor) return true
        current = current.parent as? View
    }
    return false
}

private fun hasAncestorId(view: View?, id: Int): Boolean {
    var current: View? = view
    while (current != null) {
        if (current.id == id) return true
        current = current.parent as? View
    }
    return false
}

private fun findAncestorId(view: View?, id: Int): View? {
    var current: View? = view
    while (current != null) {
        if (current.id == id) return current
        current = current.parent as? View
    }
    return null
}

/**
 * 贴屏幕右侧的竖版合集面板（B 站风格，issue#190 3-4 重构）：
 * 一个稿件一张主卡片，多P稿件的分P以 2 列宫格挂在卡片下方；当前播放稿件
 * 默认展开、整块高亮，打开时焦点直接落在正在播放的那一 P。
 * 其余多P稿件收起，卡片上提示「选集 · 共 N P · OK 展开」。
 * 点击分P即 dismiss 并回调 [onPlayEpisode]（扁平全局下标）。
 */
@UnstableApi
fun showSeasonEpisodePanelDialog(
    activity: AppCompatActivity,
    title: String,
    episodes: List<PlayableEpisode>,
    selectedEpisodeIndex: Int,
    onPlayEpisode: (globalIndex: Int) -> Unit,
    onDismiss: () -> Unit
) {
    var seasonDialogRef: SeasonEpisodeDialog? = null
    var recyclerViewRef: RecyclerView? = null
    var focusTabAction: (() -> Unit)? = null
    // 宫格 BACK 的收起动作要等 panelAdapter 初始化后才能挂上
    var collapseFocusedGroup: ((View) -> Unit)? = null
    val dialog = SeasonEpisodeDialog(
        activity,
        backPressedHandler = {
            val focus = seasonDialogRef?.window?.currentFocus
            AppLog.i(
                "SeasonPanel",
                "backPressed focus=${focus?.javaClass?.simpleName}#${focus?.id}"
            )
            when {
                focus == null -> true
                // 分P格 BACK：收起本组宫格，焦点回卡片封面
                hasAncestorId(focus, R.id.pages_container) -> {
                    collapseFocusedGroup?.invoke(focus)
                    false
                }
                // 卡片行/列表内其它位置 → 回分组页签
                isFocusInsideRecyclerView(focus, recyclerViewRef) -> {
                    focusTabAction?.invoke()
                    false
                }
                else -> true
            }
        }
    ).also { seasonDialogRef = it }
    dialog.setCanceledOnTouchOutside(true)
    val seasonContent = LayoutInflater.from(activity).inflate(R.layout.dialog_choose_episode_season, null)
    if (activity.resources.isPortraitScreen()) {
        val dm = activity.resources.displayMetrics
        DialogWindowFit.overlay(
            dialog,
            seasonContent,
            widthPx = dm.widthPixels,
            heightPx = (dm.heightPixels * 0.72f).toInt(),
            fillHeight = false,
            gravity = Gravity.BOTTOM,
            tag = "seasonEpisode"
        )
    } else {
        DialogWindowFit.overlay(
            dialog,
            seasonContent,
            activity.resources.getDimensionPixelSize(R.dimen.px600),
            fillHeight = true,
            gravity = Gravity.END,
            tag = "seasonEpisode"
        )
    }

    val titleView = dialog.findViewById<TextView>(R.id.top_title)
    val recyclerView = dialog.findViewById<RecyclerView>(R.id.recyclerView)
    val tabBar = dialog.findViewById<LinearLayout>(R.id.tab_bar)
    if (recyclerView == null || tabBar == null) {
        dialog.dismiss()
        return
    }
    recyclerViewRef = recyclerView
    titleView?.text = title

    val allGroups = SeasonArchiveGrouping.build(episodes)
    val pages = allGroups.chunked(SEASON_GROUP_SIZE)
    if (pages.isEmpty()) {
        dialog.dismiss()
        return
    }
    var activeGroup = (SeasonArchiveGrouping.groupIndexOf(allGroups, selectedEpisodeIndex)
        .takeIf { it >= 0 } ?: 0) / SEASON_GROUP_SIZE
    activeGroup = activeGroup.coerceIn(0, pages.lastIndex)

    // 当前播放组默认展开；用户手动展开的其他组保留在本面板生命周期内
    val expandedKeys = linkedSetOf<String>()
    allGroups.getOrNull(SeasonArchiveGrouping.groupIndexOf(allGroups, selectedEpisodeIndex))
        ?.key
        ?.let { expandedKeys.add(it) }

    val tabViews = mutableListOf<TextView>()
    focusTabAction = {
        tabViews.getOrNull(activeGroup)?.requestFocus()
        Unit
    }

    lateinit var panelAdapter: PlayerSeasonEpisodePanelAdapter

    fun focusGroupDefault(localIndex: Int, retries: Int = 4) {
        if (localIndex !in 0 until panelAdapter.itemCount) return
        recyclerView.scrollToPosition(localIndex)
        fun attempt(remaining: Int) {
            recyclerView.post {
                val holder = recyclerView.findViewHolderForAdapterPosition(localIndex)
                    as? PlayerSeasonEpisodePanelAdapter.ArchiveGroupViewHolder
                if (holder != null) {
                    holder.focusDefault()
                } else if (remaining > 0) {
                    attempt(remaining - 1)
                }
            }
        }
        attempt(retries)
    }

    fun focusAdjacentGroup(fromPosition: Int, down: Boolean) {
        val target = fromPosition + if (down) 1 else -1
        if (target !in 0 until panelAdapter.itemCount) {
            if (!down) focusTabAction?.invoke()
            return
        }
        focusGroupDefault(target)
    }

    panelAdapter = PlayerSeasonEpisodePanelAdapter(
        onClick = { globalIndex ->
            dialog.dismiss()
            onPlayEpisode(globalIndex)
        },
        onGroupEdge = { fromPosition, down ->
            focusAdjacentGroup(fromPosition, down)
        }
    )
    recyclerView.layoutManager = LinearLayoutManager(activity)
    recyclerView.adapter = panelAdapter

    collapseFocusedGroup = { focusView ->
        val itemView = findAncestorId(focusView, R.id.group_root)
        val position = itemView?.let { recyclerView.getChildAdapterPosition(it) }
            ?.takeIf { it != RecyclerView.NO_POSITION }
        if (position != null) {
            panelAdapter.collapseGroupAt(position)
        } else {
            findAncestorId(focusView, R.id.card_row)?.requestFocus()
        }
    }

    fun selectSeasonGroup(index: Int, focusContent: Boolean) {
        activeGroup = index
        tabViews.forEachIndexed { i, tab -> tab.isSelected = i == index }
        val pageGroups = pages[index]
        panelAdapter.submitGroups(pageGroups, selectedEpisodeIndex, expandedKeys)
        val localSelected = pageGroups.indexOfFirst { group ->
            group.pages.any { it.globalIndex == selectedEpisodeIndex }
        }
        val target = if (localSelected >= 0) localSelected else 0
        recyclerView.scrollToPosition(target)
        if (focusContent) {
            focusGroupDefault(target)
        }
    }

    var autoSwitchToken = 0
    pages.forEachIndexed { index, pageGroups ->
        val start = index * SEASON_GROUP_SIZE + 1
        val end = index * SEASON_GROUP_SIZE + pageGroups.size
        val tab = buildSeasonTab(activity, "$start-$end")
        tab.setOnFocusChangeListener { v, hasFocus ->
            tab.setTextColor(
                resolveThemedTextColor(activity, android.R.attr.textColorPrimary, 0xFFEEEEEE.toInt())
            )
            if (hasFocus) {
                if (FocusAutoSwitch.enabled() && activeGroup != index) {
                    val token = ++autoSwitchToken
                    v.postDelayed({
                        if (token != autoSwitchToken) return@postDelayed
                        if (!v.isAttachedToWindow || !v.hasFocus()) return@postDelayed
                        if (activeGroup != index) selectSeasonGroup(index, focusContent = false)
                    }, FocusAutoSwitch.DWELL_DELAY_MS)
                }
            } else {
                autoSwitchToken++
            }
        }
        tab.setOnClickListener {
            autoSwitchToken++
            selectSeasonGroup(index, focusContent = false)
            tab.requestFocus()
        }
        tab.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (index > 0) tabViews[index - 1].requestFocus()
                    true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (index < tabViews.lastIndex) tabViews[index + 1].requestFocus()
                    true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    // 页签 ↓ 落当前选中组（展开的多P稿件直接落当前P）
                    val localSelected = panelAdapter.groupIndexOf(selectedEpisodeIndex)
                    focusGroupDefault(if (localSelected >= 0) localSelected else 0)
                    true
                }
                else -> false
            }
        }
        tabBar.addView(tab)
        tabViews.add(tab)
    }

    selectSeasonGroup(activeGroup, focusContent = false)

    fun requestInitialFocus() {
        val localSelected = panelAdapter.groupIndexOf(selectedEpisodeIndex)
        focusGroupDefault(if (localSelected >= 0) localSelected else 0)
    }

    dialog.window?.decorView?.viewTreeObserver?.addOnWindowFocusChangeListener(
        object : ViewTreeObserver.OnWindowFocusChangeListener {
            override fun onWindowFocusChanged(hasFocus: Boolean) {
                if (hasFocus) {
                    dialog.window?.decorView?.viewTreeObserver
                        ?.removeOnWindowFocusChangeListener(this)
                    requestInitialFocus()
                }
            }
        }
    )

    dialog.setOnDismissListener {
        onDismiss()
    }
    dialog.show()
    recyclerView.post {
        if (dialog.isShowing) {
            requestInitialFocus()
        }
    }
}

private fun buildSeasonTab(activity: AppCompatActivity, label: String): ScaledTextView {
    val res = activity.resources
    return ScaledTextView(activity).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_PX, res.getDimension(R.dimen.px24))
        setTextColor(resolveThemedTextColor(activity, android.R.attr.textColorPrimary, 0xFFEEEEEE.toInt()))
        setBackgroundResource(R.drawable.cell_background)
        setPadding(
            res.getDimensionPixelSize(R.dimen.px25),
            res.getDimensionPixelSize(R.dimen.px15),
            res.getDimensionPixelSize(R.dimen.px25),
            res.getDimensionPixelSize(R.dimen.px15)
        )
        isFocusable = true
        isClickable = true
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            marginEnd = res.getDimensionPixelSize(R.dimen.px15)
        }
    }
}
