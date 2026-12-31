package com.mytvb.feature.player

import android.content.pm.ActivityInfo
import android.graphics.Typeface
import android.os.SystemClock
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.media3.common.util.UnstableApi
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.mytvb.R
import com.mytvb.core.common.format.NumberUtils
import com.mytvb.core.common.log.AppLog
import com.mytvb.core.common.time.TimeUtils
import com.mytvb.core.ui.base.AppToast
import com.mytvb.core.ui.base.UiOrientation
import com.mytvb.core.ui.base.isPortraitScreen
import com.mytvb.core.ui.decoration.GridSpacingItemDecoration
import com.mytvb.core.ui.image.ImageLoader
import com.mytvb.core.ui.layout.WrapContentGridLayoutManager
import com.mytvb.core.ui.video.resolveThemedTextColor
import com.mytvb.databinding.ViewPortraitPlayerPanelBinding
import com.mytvb.feature.player.comment.CommentDividerItemDecoration
import com.mytvb.feature.player.comment.CommentImageViewerDialog
import com.mytvb.feature.player.comment.CommentPanelDialog
import com.mytvb.feature.player.comment.CommentVideoLinkDialog
import com.mytvb.feature.player.comment.VIDEO_COMMENT_SORT_HOT
import com.mytvb.feature.player.comment.VIDEO_COMMENT_SORT_NEW
import com.mytvb.feature.player.comment.VideoCommentDataSource
import com.mytvb.feature.player.comment.VideoCommentItem
import com.mytvb.feature.player.comment.VideoCommentRootPagingState
import com.mytvb.feature.player.comment.VideoCommentsAdapter
import com.mytvb.model.video.VideoModel
import com.mytvb.model.video.detail.VideoDetailModel
import com.mytvb.network.api.BiliApi
import com.mytvb.ui.activity.PlayerActivity
import com.mytvb.ui.adapter.VideoAdapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 竖屏播放页半屏控制器（方案 B）：
 * - 仅在用户选择「竖屏」模式（[UiOrientation.isPortraitMode]）时挂载，横屏模式零开销、零影响。
 * - 将 [PlayerActivity] 原全屏播放舞台装入「16:9 播放舞台 + 下半区 3 Tab 面板」容器：
 *   - 竖屏态：上方 16:9 小窗播放 + 紧凑控制栏 + 右下角手动全屏按钮；下方展示「简介 / 评论 / 推荐」。
 *   - 手动全屏横屏态：旋转到 sensorLandscape，隐藏下半区并恢复完整 TV 控制栏，ExoPlayer 与弹幕原地不断流。
 *   - 横屏临时全屏按返回键 / 点退出全屏按钮：无缝退回竖屏半屏态。
 */
@UnstableApi
internal class PortraitPlayerHalfScreenController(
    private val activity: AppCompatActivity,
    private val onOpenUploader: () -> Unit,
    private val onOpenActions: () -> Unit,
    private val onOpenEpisodes: () -> Unit,
    private val onOpenSettings: () -> Unit,
    private val onPlayRelatedVideo: (VideoModel) -> Unit,
) {
    companion object {
        private const val TAG = "PortraitPlayer"
        private const val TAB_INTRO = 0
        private const val TAB_COMMENT = 1
        private const val TAB_RELATED = 2
        private const val COMMENT_LOAD_MORE_THRESHOLD = 4
        private const val COMMENT_FAIL_COOLDOWN_MS = 15_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var attached = false
    private var playerStage: View? = null
    private var panelBinding: ViewPortraitPlayerPanelBinding? = null
    private var fullscreenButton: ImageView? = null
    private var latestTopInsetPx: Int = 0
    private var temporaryLandscapeFullscreen: Boolean = false
    private var compactApplied: Boolean = false

    private var activeTab = TAB_INTRO
    private var currentVideoInfo: VideoDetailModel? = null
    private var currentAid: Long = 0L
    private var currentUpMid: Long = 0L
    private var currentCommentCount: Long = 0L

    // 评论区状态（复用 CommentPanelDialog 同源数据源与适配器）
    private var commentSort: Int = VIDEO_COMMENT_SORT_HOT
    private val commentsState = VideoCommentRootPagingState()
    private val expandedRpids = HashSet<Long>()
    private val likeInFlight = HashSet<Long>()
    private var commentsLoadedForAid: Long = -1L
    private var commentsFetchJob: Job? = null
    private var commentsFetchToken: Int = 0
    private var commentRetryNotBeforeMs: Long = 0L
    private val commentDataSource = VideoCommentDataSource(upMidProvider = { currentUpMid })
    private var commentsAdapter: VideoCommentsAdapter? = null
    private var imageViewer: CommentImageViewerDialog? = null
    private var threadDialog: CommentPanelDialog? = null

    // 推荐视频适配器（2 列）
    private var relatedAdapter: VideoAdapter? = null

    // 控制栏紧凑态原始尺寸/可见性快照，用于切回横屏全屏时无损还原
    private data class ButtonSnapshot(
        val width: Int,
        val height: Int,
        val padLeft: Int,
        val padTop: Int,
        val padRight: Int,
        val padBottom: Int,
    )
    private val controlButtonSnapshots = HashMap<View, ButtonSnapshot>()
    private val hiddenInCompactOriginalVisibility = HashMap<View, Int>()

    fun isActive(): Boolean = attached

    fun attach(bindingRoot: View) {
        if (!UiOrientation.isPortraitMode() || attached) return
        val contentParent = bindingRoot.parent as? ViewGroup ?: return

        attached = true
        playerStage = bindingRoot

        // 把原播放根视图装进纵向壳容器（播放舞台 + 下方 3 Tab 面板）。
        // 窗口恒 edge-to-edge（targetSdk 35 在 Android 15+ 强制，decor fit 让位失效），
        // 顶部让位由下方 insets listener 给 outer 补 padding：竖屏半屏态补状态栏高度
        // （含挖孔），横屏临时全屏态沉浸铺满（横屏挖孔在侧边，top 通常为 0）。
        contentParent.removeView(bindingRoot)
        val outer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF000000.toInt())
        }
        outer.addView(
            bindingRoot,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        val panel = ViewPortraitPlayerPanelBinding.inflate(activity.layoutInflater, outer, false)
        panelBinding = panel
        outer.addView(
            panel.root,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        contentParent.addView(
            outer,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        // 监听顶部 insets 变化（状态栏显隐、分屏/折叠态等）触发舞台重排并补顶部 padding
        ViewCompat.setOnApplyWindowInsetsListener(outer) { v, insets ->
            val top = if (UiOrientation.shouldShowSystemBars(activity)) {
                // 竖屏半屏态显示状态栏：窗口 edge-to-edge 后无系统让位，补
                // systemBars or displayCutout 的 top（or 合并取 max，天然含刘海挖孔）
                insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                ).top
            } else {
                // 横屏临时全屏态沉浸：状态栏隐藏，仅挖孔（横屏挖孔在侧边，top 通常为 0）
                insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.displayCutout()).top
            }
            // 先落 padding 再重排：applyCurrentOrientationLayout 只改舞台高度/面板可见性、
            // 不清 outer padding，先补保证本次重排的 measure/layout 即用最新值
            if (v.paddingTop != top) {
                v.setPadding(v.paddingLeft, top, v.paddingRight, v.paddingBottom)
            }
            if (top != latestTopInsetPx) {
                latestTopInsetPx = top
                applyCurrentOrientationLayout()
            }
            insets
        }
        ViewCompat.requestApplyInsets(outer)

        bindFullscreenButton(bindingRoot)
        setupPanelViews(panel)
        applyCurrentOrientationLayout()
    }

    private fun bindFullscreenButton(bindingRoot: View) {
        val btn = bindingRoot.findViewById<ImageView>(R.id.button_fullscreen) ?: return
        fullscreenButton = btn
        btn.visibility = View.VISIBLE
        btn.setOnClickListener { toggleFullscreen() }
    }

    private fun setupPanelViews(panel: ViewPortraitPlayerPanelBinding) {
        panel.tabPortraitIntro.setOnClickListener { selectTab(TAB_INTRO) }
        panel.tabPortraitComment.setOnClickListener { selectTab(TAB_COMMENT) }
        panel.tabPortraitRelated.setOnClickListener { selectTab(TAB_RELATED) }

        panel.rowPortraitUploader.setOnClickListener { onOpenUploader() }
        panel.btnPortraitActions.setOnClickListener { onOpenActions() }
        panel.btnPortraitEpisodes.setOnClickListener { onOpenEpisodes() }
        panel.btnPortraitSettings.setOnClickListener { onOpenSettings() }
        panel.btnPortraitFullscreen.setOnClickListener { toggleFullscreen() }

        // 评论 Tab
        panel.tabPortraitSortHot.setOnClickListener { applyCommentSort(VIDEO_COMMENT_SORT_HOT) }
        panel.tabPortraitSortNew.setOnClickListener { applyCommentSort(VIDEO_COMMENT_SORT_NEW) }
        setupCommentsList(panel)

        // 推荐 Tab
        setupRelatedList(panel)

        selectTab(TAB_INTRO)
    }

    private fun setupCommentsList(panel: ViewPortraitPlayerPanelBinding) {
        val viewer = CommentImageViewerDialog(activity)
        imageViewer = viewer
        val adapter = VideoCommentsAdapter(
            expandedRpids = expandedRpids,
            onClick = { item -> openCommentThread(item) },
            onTouchClick = { item -> openCommentThread(item) },
            onPictureClick = { item, index ->
                if (item.pictures.isNotEmpty()) {
                    viewer.open(item.pictures, index)
                }
            },
            onLongClick = { item ->
                openCommentThread(item)
                true
            },
            onVideoLinkClick = { item -> showCommentLinkDialog(item) },
            onLikeClick = { item -> toggleCommentLike(item) },
        )
        commentsAdapter = adapter
        panel.rvPortraitComments.layoutManager = LinearLayoutManager(activity)
        panel.rvPortraitComments.adapter = adapter
        panel.rvPortraitComments.itemAnimator = null
        panel.rvPortraitComments.addItemDecoration(CommentDividerItemDecoration(activity))
        panel.rvPortraitComments.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0) return
                val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return
                val total = adapter.itemCount
                if (total > 0 && lm.findLastVisibleItemPosition() >= total - COMMENT_LOAD_MORE_THRESHOLD) {
                    loadMoreComments()
                }
            }
        })
        updateCommentSortUi(panel)
    }

    private fun setupRelatedList(panel: ViewPortraitPlayerPanelBinding) {
        val adapter = VideoAdapter(
            onItemClick = { video -> onPlayRelatedVideo(video) }
        )
        relatedAdapter = adapter
        val spacing = activity.resources.getDimensionPixelSize(R.dimen.px12)
        panel.rvPortraitRelated.layoutManager = WrapContentGridLayoutManager(activity, 2)
        panel.rvPortraitRelated.adapter = adapter
        panel.rvPortraitRelated.itemAnimator = null
        panel.rvPortraitRelated.addItemDecoration(GridSpacingItemDecoration(2, spacing, true))
    }

    fun onConfigurationChanged() {
        if (!attached) return
        applyCurrentOrientationLayout()
    }

    /**
     * MyPlayerView 的控制栏为懒加载：attach() 阶段尚未 inflate，
     * 首次呼出控制栏时在此即时补绑全屏切换按钮并重套小窗紧凑样式。
     */
    fun onControllerVisibilityChanged(visibility: Int) {
        if (!attached || visibility != View.VISIBLE) return
        val stage = playerStage ?: return
        if (fullscreenButton == null) {
            bindFullscreenButton(stage)
        }
        val isPortrait = activity.resources.isPortraitScreen()
        fullscreenButton?.apply {
            this.visibility = View.VISIBLE
            setImageResource(if (isPortrait) R.drawable.ic_fullscreen_enter else R.drawable.ic_fullscreen_exit)
        }
        // post 到 MyPlayerControlViewLayoutManager.updateAdaptiveLayout() 之后再收口紧凑样式
        stage.post {
            if (!attached) return@post
            val portraitNow = activity.resources.isPortraitScreen()
            compactApplied = !portraitNow
            applyCompactControllerStyle(portraitNow)
        }
    }

    fun toggleFullscreen() {
        if (!attached) return
        if (activity.resources.isPortraitScreen()) {
            temporaryLandscapeFullscreen = true
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            temporaryLandscapeFullscreen = false
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
    }

    /** 横屏临时全屏态按系统 BACK 键时，优先退回竖屏半屏态。 */
    fun handleBackFromFullscreen(): Boolean {
        if (!attached) return false
        if (temporaryLandscapeFullscreen && !activity.resources.isPortraitScreen()) {
            temporaryLandscapeFullscreen = false
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            return true
        }
        return false
    }

    private fun applyCurrentOrientationLayout() {
        val stage = playerStage ?: return
        val panel = panelBinding ?: return
        val isPortrait = activity.resources.isPortraitScreen()
        val dm = activity.resources.displayMetrics

        if (isPortrait) {
            temporaryLandscapeFullscreen = false
            val stageHeight = (dm.widthPixels * 9f / 16f).toInt().coerceAtLeast(1)
            stage.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                stageHeight
            )
            panel.root.visibility = View.VISIBLE
            fullscreenButton?.apply {
                visibility = View.VISIBLE
                setImageResource(R.drawable.ic_fullscreen_enter)
            }
            applyCompactControllerStyle(true)
        } else {
            stage.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            panel.root.visibility = View.GONE
            fullscreenButton?.apply {
                visibility = View.VISIBLE
                setImageResource(R.drawable.ic_fullscreen_exit)
            }
            applyCompactControllerStyle(false)
        }
    }

    /**
     * 竖屏 16:9 小窗态精简控制栏（避免 10+ 个 TV 大按钮溢出屏幕），
     * 切回横屏全屏态时按快照无损还原。
     */
    private fun applyCompactControllerStyle(compact: Boolean) {
        val stage = playerStage ?: return
        if (compact == compactApplied) return
        compactApplied = compact

        val basicControls = stage.findViewById<ViewGroup>(R.id.exo_basic_controls) ?: return
        val secondaryIds = intArrayOf(
            R.id.button_comment,
            R.id.button_more,
            R.id.button_up_info,
            R.id.button_related,
            R.id.button_repeat,
            R.id.button_rewind,
            R.id.button_fast_forward,
            R.id.button_play_speed,
            R.id.button_choose_episode,
            R.id.exo_overflow_show,
        )

        if (compact) {
            val compactSize = activity.resources.getDimensionPixelSize(R.dimen.px68)
            val compactPad = activity.resources.getDimensionPixelSize(R.dimen.px16)
            for (i in 0 until basicControls.childCount) {
                val child = basicControls.getChildAt(i)
                if (!controlButtonSnapshots.containsKey(child)) {
                    val lp = child.layoutParams
                    controlButtonSnapshots[child] = ButtonSnapshot(
                        width = lp.width,
                        height = lp.height,
                        padLeft = child.paddingLeft,
                        padTop = child.paddingTop,
                        padRight = child.paddingRight,
                        padBottom = child.paddingBottom,
                    )
                }
                child.layoutParams = child.layoutParams.apply {
                    width = compactSize
                    height = compactSize
                }
                child.setPadding(compactPad, compactPad, compactPad, compactPad)
            }
            secondaryIds.forEach { id ->
                val v = stage.findViewById<View>(id) ?: return@forEach
                if (!hiddenInCompactOriginalVisibility.containsKey(v)) {
                    hiddenInCompactOriginalVisibility[v] = v.visibility
                }
                v.visibility = View.GONE
            }
            stage.findViewById<View>(R.id.text_sub_title)?.let { v ->
                hiddenInCompactOriginalVisibility.putIfAbsent(v, v.visibility)
                v.visibility = View.GONE
            }
            stage.findViewById<View>(R.id.text_clock)?.let { v ->
                hiddenInCompactOriginalVisibility.putIfAbsent(v, v.visibility)
                v.visibility = View.GONE
            }
            val compactTimeSize = activity.resources.getDimension(R.dimen.px24)
            stage.findViewById<TextView>(R.id.exo_position)?.setTextSize(TypedValue.COMPLEX_UNIT_PX, compactTimeSize)
            stage.findViewById<TextView>(R.id.exo_duration)?.setTextSize(TypedValue.COMPLEX_UNIT_PX, compactTimeSize)
            stage.findViewById<TextView>(R.id.text_title)?.setTextSize(
                TypedValue.COMPLEX_UNIT_PX,
                activity.resources.getDimension(R.dimen.px28)
            )
            fullscreenButton?.let { btn ->
                btn.layoutParams = btn.layoutParams.apply {
                    width = compactSize
                    height = compactSize
                }
                btn.setPadding(compactPad, compactPad, compactPad, compactPad)
            }
        } else {
            controlButtonSnapshots.forEach { (child, snap) ->
                child.layoutParams = child.layoutParams.apply {
                    width = snap.width
                    height = snap.height
                }
                child.setPadding(snap.padLeft, snap.padTop, snap.padRight, snap.padBottom)
            }
            hiddenInCompactOriginalVisibility.forEach { (v, vis) ->
                v.visibility = vis
            }
            hiddenInCompactOriginalVisibility.clear()
            val fullTimeSize = activity.resources.getDimension(R.dimen.px35)
            stage.findViewById<TextView>(R.id.exo_position)?.setTextSize(TypedValue.COMPLEX_UNIT_PX, fullTimeSize)
            stage.findViewById<TextView>(R.id.exo_duration)?.setTextSize(TypedValue.COMPLEX_UNIT_PX, fullTimeSize)
            stage.findViewById<TextView>(R.id.text_title)?.setTextSize(
                TypedValue.COMPLEX_UNIT_PX,
                activity.resources.getDimension(R.dimen.px40)
            )
            fullscreenButton?.let { btn ->
                val fullBtnSize = activity.resources.getDimensionPixelSize(R.dimen.px80)
                val fullBtnPad = activity.resources.getDimensionPixelSize(R.dimen.px18)
                btn.layoutParams = btn.layoutParams.apply {
                    width = fullBtnSize
                    height = fullBtnSize
                }
                btn.setPadding(fullBtnPad, fullBtnPad, fullBtnPad, fullBtnPad)
            }
        }
    }

    fun onVideoInfoUpdated(info: VideoDetailModel?) {
        if (!attached) return
        currentVideoInfo = info
        val panel = panelBinding ?: return
        val view = info?.view ?: return

        val aidChanged = view.aid > 0L && view.aid != currentAid
        currentAid = view.aid
        currentUpMid = view.owner?.mid ?: 0L
        currentCommentCount = view.stat?.reply ?: 0L

        panel.tvPortraitUpName.text = view.owner?.name.orEmpty()
        ImageLoader.loadCircle(
            panel.ivPortraitAvatar,
            view.owner?.face,
            placeholder = R.drawable.default_avatar,
            error = R.drawable.default_avatar,
        )
        panel.ivPortraitAvatar.setBadge(view.owner?.officialVerify?.type ?: -1)

        panel.tvPortraitTitle.text = view.title
        val statParts = buildList {
            view.stat?.view?.let {
                add(activity.getString(R.string.adapter_stat_view_format, NumberUtils.formatCount(activity, it)))
            }
            view.stat?.danmaku?.let {
                add(activity.getString(R.string.adapter_stat_danmaku_format, NumberUtils.formatCount(activity, it)))
            }
            if (view.pubDate > 0L) {
                add(TimeUtils.formatPubDate(view.pubDate))
            }
        }
        panel.tvPortraitStats.text = statParts.joinToString("  ·  ")

        val likeCount = view.stat?.like ?: 0L
        panel.tvPortraitLikeCount.text = if (likeCount > 0L) {
            NumberUtils.formatCount(activity, likeCount)
        } else {
            activity.getString(R.string.more)
        }

        val desc = view.desc.trim()
        panel.tvPortraitDesc.text = desc.ifBlank { "-" }

        updateCommentTabTitle(currentCommentCount)

        if (aidChanged) {
            commentsLoadedForAid = -1L
            commentsFetchJob?.cancel()
            commentsState.reset()
            commentsAdapter?.setItems(emptyList())
            if (activeTab == TAB_COMMENT) {
                reloadComments()
            }
        }
    }

    fun onEpisodesCountUpdated(count: Int) {
        if (!attached) return
        val panel = panelBinding ?: return
        panel.btnPortraitEpisodes.isVisible = count > 1
        if (count > 1) {
            panel.tvPortraitEpisodes.text = "${activity.getString(R.string.choose_episode)}($count)"
        }
    }

    fun onRelatedVideosUpdated(videos: List<VideoModel>) {
        if (!attached) return
        relatedAdapter?.setData(videos)
    }

    private fun selectTab(tab: Int) {
        activeTab = tab
        val panel = panelBinding ?: return
        val primaryColor = resolveThemedTextColor(activity, android.R.attr.textColorPrimary, 0xFFEEEEEE.toInt())
        val secondaryColor = resolveThemedTextColor(activity, android.R.attr.textColorSecondary, 0xFF999999.toInt())

        val tabs = listOf(panel.tabPortraitIntro, panel.tabPortraitComment, panel.tabPortraitRelated)
        val indicators = listOf(panel.indicatorPortraitIntro, panel.indicatorPortraitComment, panel.indicatorPortraitRelated)
        tabs.forEachIndexed { idx, tv ->
            val selected = idx == tab
            tv.setTextColor(if (selected) primaryColor else secondaryColor)
            tv.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            indicators[idx].visibility = if (selected) View.VISIBLE else View.INVISIBLE
        }

        panel.panelPortraitIntro.isVisible = tab == TAB_INTRO
        panel.panelPortraitComment.isVisible = tab == TAB_COMMENT
        panel.panelPortraitRelated.isVisible = tab == TAB_RELATED

        if (tab == TAB_COMMENT && currentAid > 0L && commentsLoadedForAid != currentAid) {
            reloadComments()
        }
    }

    private fun updateCommentTabTitle(count: Long) {
        val panel = panelBinding ?: return
        val base = activity.getString(R.string.player_portrait_tab_comment)
        panel.tabPortraitComment.text = if (count > 0L) {
            "$base ${NumberUtils.formatCount(activity, count)}"
        } else {
            base
        }
    }

    private fun applyCommentSort(sort: Int) {
        if (commentSort == sort) return
        commentSort = sort
        panelBinding?.let(::updateCommentSortUi)
        if (currentAid > 0L) {
            reloadComments()
        }
    }

    private fun updateCommentSortUi(panel: ViewPortraitPlayerPanelBinding) {
        val primaryColor = resolveThemedTextColor(activity, android.R.attr.textColorPrimary, 0xFFEEEEEE.toInt())
        val secondaryColor = resolveThemedTextColor(activity, android.R.attr.textColorSecondary, 0xFF999999.toInt())
        val hot = commentSort == VIDEO_COMMENT_SORT_HOT
        panel.tabPortraitSortHot.isSelected = hot
        panel.tabPortraitSortHot.setTextColor(if (hot) primaryColor else secondaryColor)
        panel.tabPortraitSortNew.isSelected = !hot
        panel.tabPortraitSortNew.setTextColor(if (!hot) primaryColor else secondaryColor)
    }

    private fun reloadComments() {
        val panel = panelBinding ?: return
        val aid = currentAid
        if (aid <= 0L) {
            panel.tvPortraitCommentHint.text = activity.getString(R.string.player_comment_no_aid)
            panel.tvPortraitCommentHint.isVisible = true
            return
        }
        commentsFetchJob?.cancel()
        val token = ++commentsFetchToken
        commentsState.reset()
        commentsAdapter?.setItems(emptyList())
        panel.tvPortraitCommentHint.text = activity.getString(R.string.loading)
        panel.tvPortraitCommentHint.isVisible = true

        commentsFetchJob = scope.launch {
            try {
                val pageData = commentDataSource.loadRootPage(
                    oid = aid,
                    sort = commentSort,
                    cursorOffset = null,
                    fallbackTotalCount = currentCommentCount.toInt(),
                )
                if (token != commentsFetchToken) return@launch
                commentsLoadedForAid = aid
                commentRetryNotBeforeMs = 0L
                commentsState.replace(pageData)
                if (pageData.totalCount >= 0) {
                    updateCommentTabTitle(pageData.totalCount.toLong())
                }
                commentsAdapter?.setItems(commentsState.items)
                if (commentsState.items.isEmpty()) {
                    panel.tvPortraitCommentHint.text = activity.getString(R.string.player_comment_empty)
                    panel.tvPortraitCommentHint.isVisible = true
                } else {
                    panel.tvPortraitCommentHint.isVisible = false
                }
            } catch (t: Throwable) {
                if (t is CancellationException) return@launch
                AppLog.w(TAG, "portrait reloadComments failed aid=$aid", t)
                panel.tvPortraitCommentHint.text = activity.getString(R.string.dialog_load_failed)
                panel.tvPortraitCommentHint.isVisible = true
            } finally {
                if (token == commentsFetchToken) commentsFetchJob = null
            }
        }
    }

    private fun loadMoreComments() {
        val aid = currentAid
        if (aid <= 0L || commentsFetchJob?.isActive == true || commentsState.endReached) return
        if (SystemClock.elapsedRealtime() < commentRetryNotBeforeMs) return
        val cursorOffset = commentsState.nextCursorOffset ?: return
        val token = ++commentsFetchToken

        commentsFetchJob = scope.launch {
            try {
                val pageData = commentDataSource.loadRootPage(
                    oid = aid,
                    sort = commentSort,
                    cursorOffset = cursorOffset,
                    fallbackTotalCount = commentsState.totalCount,
                )
                if (token != commentsFetchToken) return@launch
                commentRetryNotBeforeMs = 0L
                if (commentsState.append(pageData)) {
                    commentsAdapter?.appendItems(pageData.items)
                }
            } catch (t: Throwable) {
                if (t is CancellationException) return@launch
                commentRetryNotBeforeMs = SystemClock.elapsedRealtime() + COMMENT_FAIL_COOLDOWN_MS
                AppLog.w(TAG, "portrait loadMoreComments failed aid=$aid", t)
            } finally {
                if (token == commentsFetchToken) commentsFetchJob = null
            }
        }
    }

    private fun openCommentThread(item: VideoCommentItem) {
        if (currentAid <= 0L || item.rpid <= 0L) return
        threadDialog?.dismiss()
        threadDialog = CommentPanelDialog(
            activity = activity,
            aid = currentAid,
            upMid = currentUpMid,
            commentCount = currentCommentCount,
            onOpenOwnerSpace = { onOpenUploader() },
            onDismissed = { threadDialog = null },
            initialThreadRpid = item.rpid,
        ).also { it.showPanel() }
    }

    private fun showCommentLinkDialog(item: VideoCommentItem) {
        val links = item.videoLinks
        if (links.isEmpty()) return
        val latest = commentsAdapter?.itemByRpid(item.rpid) ?: item
        CommentVideoLinkDialog(
            context = activity,
            links = links,
            liked = latest.myLiked,
            onPlay = { link ->
                if (link.startsWith("BV")) {
                    PlayerActivity.start(activity, bvid = link)
                } else {
                    val aid = link.removePrefix("av").toLongOrNull() ?: return@CommentVideoLinkDialog
                    PlayerActivity.start(activity, aid = aid)
                }
            },
            onToggleLike = { toggleCommentLike(latest) },
        ).show()
    }

    private fun toggleCommentLike(snapshot: VideoCommentItem) {
        val adapter = commentsAdapter ?: return
        val item = adapter.itemByRpid(snapshot.rpid) ?: snapshot
        if (!likeInFlight.add(item.rpid)) return
        val target = !item.myLiked
        scope.launch {
            try {
                val ok = BiliApi.commentLike(
                    type = item.type,
                    oid = item.oid,
                    rpid = item.rpid,
                    like = target,
                )
                if (!ok) {
                    AppToast.show(activity, activity.getString(R.string.toast_need_login))
                    return@launch
                }
                adapter.updateLikeState(item.rpid, target)
            } catch (t: Throwable) {
                if (t is CancellationException) return@launch
                AppToast.show(activity, activity.getString(R.string.dialog_action_failed))
            } finally {
                likeInFlight.remove(item.rpid)
            }
        }
    }

    fun release() {
        scope.cancel()
        commentsFetchJob = null
        threadDialog?.dismiss()
        threadDialog = null
        imageViewer?.dismiss()
        imageViewer = null
        controlButtonSnapshots.clear()
        hiddenInCompactOriginalVisibility.clear()
    }
}
