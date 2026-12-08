package com.mytvb.feature.player.comment

import com.mytvb.core.ui.video.resolveThemedTextColor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager

import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDialog
import androidx.activity.OnBackPressedCallback
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.mytvb.R
import com.mytvb.core.common.format.NumberUtils
import com.mytvb.core.common.log.AppLog
import com.mytvb.databinding.DialogCommentPanelBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import com.mytvb.core.ui.base.AppToast
import com.mytvb.core.ui.base.isPortraitScreen
import com.mytvb.network.api.BiliApi

/**
 * 视频评论面板：贴屏幕右侧的竖版弹窗（对齐合集选集弹窗形态）。
 * 根评论列表与楼中楼两个 RecyclerView 复用同一 Adapter 与 RecycledViewPool，
 * 排序 tab（热门/最新）焦点联动切换；BACK 分层返回：
 * 图片查看器 → 楼中楼回根列表（聚焦原评论）→ 关面板；
 * 详情页 initialThreadRpid 直达楼中楼时根列表层不存在，BACK/X 直接关面板回来源页。
 *
 * 加载语义对齐 blbl.cat3399.feature.video.comment.VideoCommentsPanelController
 * （token 竞态防护、endReached、fallbackTotalCount）；触底加载挂三处：
 * onScrolled(dy>0)、item 焦点变化、数据落地补拉（焦点滚动不产生 dy 的场景）。
 */
internal class CommentPanelDialog(
    private val activity: AppCompatActivity,
    private val aid: Long,
    private val upMid: Long,
    private val commentCount: Long,
    /** 焦点在评论条目上按菜单键：打开该用户的主页弹窗（调用方负责先关本面板）。 */
    private val onOpenOwnerSpace: (VideoCommentItem) -> Unit,
    private val onDismissed: () -> Unit,
    /** >0：showPanel 后直达该根评论的楼中楼（详情页评论 tab 点评论条进入）。
     *  直达模式下用户没经过根列表，BACK/X 直接关面板回来源页，不插入根列表一层。 */
    private val initialThreadRpid: Long = 0L,
) : AppCompatDialog(activity, R.style.DialogTheme) {

    companion object {
        private const val TAG = "CommentPanelDialog"
        private const val LOAD_MORE_THRESHOLD = 4

        /** 翻页失败（503/-509/412 频控等）后的冷却时长：冷却期内不重发，到点自动重试一次。
         *  无冷却时用户再按下方向键会立即重发，频控越打越紧，表现为"永远加载不出来"。 */
        private const val LOAD_FAIL_COOLDOWN_MS = 15_000L

        /** B 站评论接口的频控/风控码：临时性限制，冷却重试可恢复。 */
        private val RATE_LIMIT_CODES = setOf(503, -509, 412, -352)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val binding = DialogCommentPanelBinding.inflate(activity.layoutInflater)
    private val dataSource = VideoCommentDataSource(upMidProvider = { upMid })
    private val imageViewer = CommentImageViewerDialog(activity)

    private var commentSort: Int = VIDEO_COMMENT_SORT_HOT
    private var commentsFetchJob: Job? = null
    private var commentsFetchToken: Int = 0
    private val commentsState = VideoCommentRootPagingState()
    private val expandedRpids = HashSet<Long>()

    private var threadFetchJob: Job? = null
    private var threadFetchToken: Int = 0
    private val threadState = VideoCommentThreadPagingState()

    /** 翻页失败冷却（SystemClock.elapsedRealtime 口径）：0=无冷却。到点自动重试一次。 */
    private var rootLoadRetryNotBefore = 0L
    private var threadLoadRetryNotBefore = 0L
    private val retryHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var rootRetryRunnable: Runnable? = null
    private var threadRetryRunnable: Runnable? = null

    /** 当前楼中楼是 initialThreadRpid 直达进入（未经过根列表）——BACK/X 直接关面板。 */
    private var threadEnteredDirectly = false

    private val commentsAdapter: VideoCommentsAdapter
    private val threadAdapter: VideoCommentsAdapter

    init {
        setContentView(binding.root)
        setCanceledOnTouchOutside(true)

        // BACK 分层返回（对齐合集选集弹窗惯例）：
        // 图片查看器 → 楼中楼回根列表（聚焦原评论）→ 根列表回排序 tab → 关面板
        onBackPressedDispatcher.addCallback(
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    handleBackNavigation()
                }
            }
        )

        setOnDismissListener {
            scope.cancel()
            rootRetryRunnable?.let { retryHandler.removeCallbacks(it) }
            threadRetryRunnable?.let { retryHandler.removeCallbacks(it) }
            if (imageViewer.isViewing) imageViewer.dismiss()
            onDismissed()
        }

        // 楼中楼的 X 与 BACK 同语义：直达模式关整个面板回来源页，普通模式只退评论详情回根列表
        binding.buttonClose.setOnClickListener {
            when {
                imageViewer.isViewing -> imageViewer.dismiss()
                threadEnteredDirectly -> this@CommentPanelDialog.cancel()
                else -> {
                    showRoot()
                    focusRoot(threadState.consumeReturnFocusRpid())
                }
            }
        }

        val pool = RecyclerView.RecycledViewPool()
        binding.recyclerComments.setRecycledViewPool(pool)
        binding.recyclerCommentThread.setRecycledViewPool(pool)
        binding.recyclerComments.setHasFixedSize(true)
        binding.recyclerCommentThread.setHasFixedSize(true)
        binding.recyclerComments.itemAnimator = null
        binding.recyclerCommentThread.itemAnimator = null
        val dividerDecoration = CommentDividerItemDecoration(activity)
        binding.recyclerComments.addItemDecoration(dividerDecoration)
        // 楼中楼回复之间保留细分割线（官方），但小节行（粗线）与其上下项之间不叠线
        binding.recyclerCommentThread.addItemDecoration(
            CommentDividerItemDecoration(
                activity,
                sectionTopLine = true,
                skipAfter = { adapter, position ->
                    val a = adapter as? VideoCommentsAdapter
                    a != null && (a.isSectionAt(position) || a.isSectionAt(position + 1))
                },
            )
        )

        commentsAdapter = VideoCommentsAdapter(
            expandedRpids = expandedRpids,
            onClick = { item -> onRootCommentClick(item) },
            onTouchClick = { item -> onRootCommentTouchClick(item) },
            onPictureClick = { item, index -> openItemPictures(item, index) },
            onLongClick = { item -> onRootCommentLongClick(item) },
            onItemFocused = { maybeLoadMoreCommentsFromLayout() },
            onTopEdge = { focusSelectedSortChip() },
            onVideoLinkClick = { item -> showVideoLinkConfirm(item) },
            onLikeClick = { item -> toggleLike(item) },
        )
        binding.recyclerComments.adapter = commentsAdapter
        binding.recyclerComments.layoutManager = LinearLayoutManager(activity)
        binding.recyclerComments.addOnScrollListener(
            object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    if (dy <= 0) return
                    if (isThreadVisible()) return
                    maybeLoadMoreCommentsFromLayout()
                }
            }
        )

        threadAdapter = VideoCommentsAdapter(
            expandedRpids = expandedRpids,
            // 楼中楼面板主评论默认全文展开，不出"展开/收起"
            expandMessageFully = true,
            onClick = { item -> onThreadCommentClick(item) },
            onPictureClick = { item, index -> openItemPictures(item, index) },
            onItemFocused = { maybeLoadMoreThreadFromLayout() },
            // 主评论按"上"把焦点交给关闭按钮（对齐根列表第一项按上回排序 tab 的惯例）
            onTopEdge = { binding.buttonClose.requestFocus() },
            onVideoLinkClick = { item -> showVideoLinkConfirm(item) },
            onLikeClick = { item -> toggleLike(item) },
        )
        binding.recyclerCommentThread.adapter = threadAdapter
        binding.recyclerCommentThread.layoutManager = LinearLayoutManager(activity)
        binding.recyclerCommentThread.addOnScrollListener(
            object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    if (dy <= 0) return
                    if (!isThreadVisible()) return
                    maybeLoadMoreThreadFromLayout()
                }
            }
        )

        // 排序 tab：焦点只高亮不切换，OK(点击)激活后才切换列表
        binding.tabSortHot.setOnClickListener { applySort(VIDEO_COMMENT_SORT_HOT) }
        binding.tabSortNew.setOnClickListener { applySort(VIDEO_COMMENT_SORT_NEW) }
        updateSortUi()
        updateTitle(commentCount)
    }

    fun showPanel() {
        if (aid <= 0L) {
            binding.tvHint.text = activity.getString(R.string.player_comment_no_aid)
            binding.tvHint.visibility = View.VISIBLE
        }
        val isPortrait = activity.resources.isPortraitScreen()
        if (isPortrait) {
            window?.setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            window?.setDimAmount(0.45f)
        } else {
            window?.setGravity(Gravity.END or Gravity.CENTER_VERTICAL)
            // 右侧抽屉动画：开=右缘快速滑入，关=往右快速飞出
            window?.setWindowAnimations(R.style.CommentPanelWindowAnimation)
            // 去掉 DialogTheme 的全屏半透明蒙版（issue#150 需求2 用户反馈）：分屏/全屏
            // 都要看得清背后视频，只保留右缘面板本体（仅本面板，不动全局 Dialog 主题）
            window?.setDimAmount(0f)
        }
        show()
        val dm = activity.resources.displayMetrics
        if (isPortrait) {
            window?.setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                (dm.heightPixels * 0.72f).toInt()
            )
        } else {
            // 宽度钳 92% 屏宽，高度贴满全屏（上下不留空隙）。
            // px640（issue#179）：1080p 电视上占 33.3%，视频区 1280px 恰好 16:9 满宽
            val width = minOf(
                activity.resources.getDimensionPixelSize(R.dimen.px640),
                (dm.widthPixels * 0.92f).toInt()
            )
            window?.setLayout(width, WindowManager.LayoutParams.MATCH_PARENT)
        }
        if (aid > 0L) {
            reloadComments()
        }
        // 直达楼中楼：面板根列表照常后台加载，焦点交给楼中楼列表；
        // 直达模式用户没经过根列表，BACK/X 直接关面板回来源页
        if (initialThreadRpid > 0L) {
            openThread(initialThreadRpid, direct = true)
        }

        // 初始焦点：优先列表首项，空列表/加载失败落排序 tab；窗口焦点监听 + post 双兜底
        fun requestInitialFocus() {
            if (initialThreadRpid > 0L) {
                // 直达模式：楼中楼首项；未落地时交给 reloadThread 完成后的 focusThread
                val threadChild = binding.recyclerCommentThread.getChildAt(0)
                if (threadChild != null) {
                    threadChild.requestFocus()
                }
                return
            }
            val child = binding.recyclerComments.getChildAt(0)
            when {
                child != null -> child.requestFocus()
                commentsState.items.isEmpty() -> focusSelectedSortChip()
                else -> binding.recyclerComments.requestFocus()
            }
        }
        window?.decorView?.viewTreeObserver?.addOnWindowFocusChangeListener(
            object : ViewTreeObserver.OnWindowFocusChangeListener {
                override fun onWindowFocusChanged(hasFocus: Boolean) {
                    if (hasFocus) {
                        window?.decorView?.viewTreeObserver
                            ?.removeOnWindowFocusChangeListener(this)
                        requestInitialFocus()
                    }
                }
            }
        )
        binding.recyclerComments.post {
            if (isShowing) requestInitialFocus()
        }
    }

    private fun isThreadVisible(): Boolean = binding.recyclerCommentThread.visibility == View.VISIBLE

    private fun handleBackNavigation() {
        when {
            imageViewer.isViewing -> imageViewer.dismiss()
            // 直达楼中楼：用户没经过根列表，BACK 直接关面板回来源页
            isThreadVisible() && threadEnteredDirectly -> this@CommentPanelDialog.cancel()
            isThreadVisible() -> {
                showRoot()
                focusRoot(threadState.consumeReturnFocusRpid())
            }
            isFocusInsideCommentList() -> focusSelectedSortChip()
            else -> this@CommentPanelDialog.cancel()
        }
    }

    /** 焦点是否在任一评论列表（根列表/楼中楼）内。 */
    private fun isFocusInsideCommentList(): Boolean {
        var v: View? = window?.currentFocus ?: return false
        while (v != null) {
            if (v === binding.recyclerComments || v === binding.recyclerCommentThread) return true
            v = v.parent as? View
        }
        return false
    }

    private fun showRoot() {
        binding.recyclerComments.visibility = View.VISIBLE
        binding.recyclerCommentThread.visibility = View.GONE
        binding.sortRow.visibility = View.VISIBLE
        binding.buttonClose.visibility = View.GONE
        binding.topTitle.text = activity.getString(R.string.player_comment_title)
        threadState.clearRoot()
        // 已回到根列表：后续进楼中楼都是普通路径，BACK 恢复回根列表
        threadEnteredDirectly = false
        commentsAdapter.invalidateSizing()
    }

    private fun openThread(rootRpid: Long, direct: Boolean = false) {
        val safeRoot = rootRpid.takeIf { it > 0L } ?: return
        threadState.open(safeRoot)
        threadEnteredDirectly = direct
        binding.recyclerComments.visibility = View.GONE
        binding.recyclerCommentThread.visibility = View.VISIBLE
        binding.sortRow.visibility = View.GONE
        binding.buttonClose.visibility = View.VISIBLE
        binding.topTitle.text = activity.getString(R.string.player_comment_thread_title)
        threadAdapter.invalidateSizing()
        reloadThread()
        focusThread()
    }

    private fun focusRoot(targetRpid: Long? = null) {
        val safeRpid = targetRpid?.takeIf { it > 0L }
        binding.recyclerComments.post {
            if (!isShowing) return@post
            if (safeRpid != null && focusCommentInRootList(rpid = safeRpid)) {
                return@post
            }
            val child = binding.recyclerComments.getChildAt(0)
            if (child != null) {
                child.requestFocus()
                return@post
            }
            if (commentsState.items.isEmpty()) {
                focusSelectedSortChip()
            } else {
                binding.recyclerComments.requestFocus()
            }
        }
    }

    private fun focusThread() {
        binding.recyclerCommentThread.post {
            if (!isShowing) return@post
            val child = binding.recyclerCommentThread.getChildAt(0)
            (child ?: binding.recyclerCommentThread).requestFocus()
        }
    }

    private fun focusSelectedSortChip() {
        val target =
            when (commentSort) {
                VIDEO_COMMENT_SORT_NEW -> binding.tabSortNew
                else -> binding.tabSortHot
            }
        target.requestFocus()
    }

    private fun focusCommentInRootList(rpid: Long): Boolean {
        val targetPos = commentsState.items.indexOfFirst { it.rpid == rpid }
        if (targetPos !in commentsState.items.indices) return false

        val direct = binding.recyclerComments.findViewHolderForAdapterPosition(targetPos)?.itemView
        if (direct != null) {
            direct.requestFocus()
            return true
        }

        binding.recyclerComments.scrollToPosition(targetPos)
        binding.recyclerComments.post {
            binding.recyclerComments.findViewHolderForAdapterPosition(targetPos)?.itemView?.requestFocus()
        }
        return true
    }

    // ---------- 点击分流（对齐 blbl：焦点 OK 与触摸行为不同） ----------

    private fun onRootCommentClick(item: VideoCommentItem) {
        if (isThreadVisible()) return

        val hasPictures = item.pictures.isNotEmpty() || item.noteCvid > 0L
        if (hasPictures) {
            openItemPictures(item, startIndex = 0)
            return
        }

        if (item.replyCount <= 0) {
            AppToast.show(activity, activity.getString(R.string.player_comment_thread_empty))
            return
        }
        openThread(rootRpid = item.rpid)
    }

    private fun onRootCommentTouchClick(item: VideoCommentItem) {
        // 触摸单击正文不再进楼中楼：链接文案统一为"长按查看全部"，进楼统一走长按
        // （onRootCommentLongClick），单击保留展开/收起等既有分流
    }

    private fun onRootCommentLongClick(item: VideoCommentItem): Boolean {
        if (isThreadVisible()) return false
        // 长按进楼中楼：与"长按查看全部 N 条回复"文案一致，不再区分是否带图
        if (item.replyCount <= 0) return false
        openThread(rootRpid = item.rpid)
        return true
    }

    private fun onThreadCommentClick(item: VideoCommentItem) {
        if (!isThreadVisible()) return
        val hasPictures = item.pictures.isNotEmpty() || item.noteCvid > 0L
        if (!hasPictures) return
        openItemPictures(item, startIndex = 0)
    }

    /** 菜单键点赞的进行中条目（rpid），防连按重复发请求。 */
    private val likeInFlight = mutableSetOf<Long>()

    /**
     * 菜单键=聚焦条目点赞/取消赞（issue#179 验收反馈）。
     * 原分支为「打开评论用户主页」，已按用户反馈下线，取焦点条目的逻辑保留在 [focusedCommentItem]。
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_MENU) {
            val item = focusedCommentItem()
            // 带视频链接的评论（issue#183）：菜单键与触摸一致，都弹链接列表弹窗
            if (!item?.videoLinks.isNullOrEmpty()) {
                showVideoLinkConfirm(item)
                return true
            }
            toggleLikeOnFocused()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    /** 触摸点击链接文字（issue#183）：确认弹窗 → 播放页；遥控菜单键直接跳转不经此弹窗。 */
    private fun showVideoLinkConfirm(item: VideoCommentItem) {
        // 弹窗的点赞文案/动作都取当前最新态，保证与列表里的点赞显示一致
        val adapter = if (isThreadVisible()) threadAdapter else commentsAdapter
        val latest = adapter.itemByRpid(item.rpid) ?: item
        CommentVideoLinkDialog(
            context = activity,
            links = latest.videoLinks,
            liked = latest.myLiked,
            onPlay = { link -> playCommentLink(link) },
            onToggleLike = { toggleLike(latest) },
        ).show()
    }

    /**
     * 跳转播放评论内链接（issue#183）：必须先关面板——面板是 Dialog 不随 Activity 切换消失，
     * PlayerActivity 是 singleTop 复用，不关会把新视频盖在面板下（实测「卡死」）；
     * dismiss 走 onDismissed → exitCommentSplitscreen + 焦点恢复后再启动。
     */
    private fun playCommentLink(link: String) {
        dismiss()
        if (link.startsWith("BV")) {
            com.mytvb.ui.activity.PlayerActivity.start(activity, bvid = link)
        } else {
            val aid = link.removePrefix("av").toLongOrNull() ?: return
            com.mytvb.ui.activity.PlayerActivity.start(activity, aid = aid)
        }
    }

    /** 菜单键打开评论内视频链接（issue#183）：取该评论第一个链接。 */
    private fun openLinkedVideo(item: VideoCommentItem) {
        val link = item.videoLinks.firstOrNull()?.id ?: return
        playCommentLink(link)
    }

    private fun toggleLikeOnFocused() {
        val item = focusedCommentItem() ?: return
        toggleLike(item)
    }

    /** 点赞/取消（菜单键与点赞按钮共用，issue#183）：成功后回写当前列表态。 */
    private fun toggleLike(snapshot: VideoCommentItem) {
        if (snapshot.threadSectionTitle != null) return
        // 用当前列表里的最新态算目标动作：菜单键/弹窗拿到的 item 可能是旧 bind 快照，
        // 直接用会把「取消点赞」算成「点赞」（issue#183 验收反馈：状态对不上）
        val adapterCurrent = if (isThreadVisible()) threadAdapter else commentsAdapter
        val item = adapterCurrent.itemByRpid(snapshot.rpid) ?: snapshot
        if (!likeInFlight.add(item.rpid)) return
        val target = !item.myLiked
        scope.launch {
            val activity: AppCompatActivity? = activity
            try {
                val ok = BiliApi.commentLike(
                    type = item.type,
                    oid = item.oid,
                    rpid = item.rpid,
                    like = target,
                )
                if (!ok) {
                    if (activity != null) {
                        AppToast.show(activity, activity.getString(R.string.toast_need_login))
                    }
                    return@launch
                }
                // 回写当前可见列表；根评论在根列表/楼中楼各有一份副本，两处都更新
                val adapter = if (isThreadVisible()) threadAdapter else commentsAdapter
                adapter.updateLikeState(item.rpid, target)
                if (item.isThreadRoot) {
                    (if (isThreadVisible()) commentsAdapter else threadAdapter)
                        .updateLikeState(item.rpid, target)
                }
                // 操作结果提示（issue#183 验收反馈）：走 AppToast 跨窗口浮层——
                // 面板是右侧 Dialog，挂 decorView 会相对面板居中偏右，系统子窗口按屏幕居中
                AppToast.showOnWindow(
                    binding.root,
                    activity ?: return@launch,
                    if (target) R.string.comment_liked_toast else R.string.comment_unliked_toast,
                )
            } catch (t: Throwable) {
                if (t is CancellationException) return@launch
                AppLog.w(TAG, "commentLike rpid=${item.rpid} fail", t)
                if (activity != null) {
                    AppToast.show(activity, activity.getString(R.string.toast_dislike_video_failed))
                }
            } finally {
                likeInFlight.remove(item.rpid)
            }
        }
    }


    private fun focusedCommentItem(): VideoCommentItem? {
        val recycler = if (isThreadVisible()) binding.recyclerCommentThread else binding.recyclerComments
        val focused = recycler.findFocus() ?: return null
        val position = recycler.getChildAdapterPosition(focused)
        if (position == RecyclerView.NO_POSITION) return null
        val adapter = recycler.adapter as? VideoCommentsAdapter ?: return null
        return adapter.itemAt(position)
    }

    private fun openItemPictures(item: VideoCommentItem, startIndex: Int) {
        if (item.pictures.isNotEmpty()) {
            imageViewer.open(pictures = item.pictures, startIndex = startIndex)
            return
        }
        AppToast.show(activity, activity.getString(R.string.player_comment_note_image_loading))
        CommentNoteImageRepository.load(item.noteCvid) { images ->
            if (!isShowing) return@load
            if (images.isEmpty()) return@load
            imageViewer.open(
                pictures = images.map { VideoCommentPicture(url = it.url, width = it.width, height = it.height) },
                startIndex = startIndex,
            )
        }
    }

    // ---------- 排序 ----------

    private fun applySort(sort: Int) {
        if (commentSort == sort) return
        commentSort = sort
        updateSortUi()
        if (!isThreadVisible()) {
            reloadComments()
        }
    }

    private fun updateSortUi() {
        val selected = resolveThemedTextColor(activity, android.R.attr.textColorPrimary, 0xFFEEEEEE.toInt())
        val unselected = resolveThemedTextColor(activity, android.R.attr.textColorSecondary, 0xFFCCCCCC.toInt())

        val hotSelected = commentSort == VIDEO_COMMENT_SORT_HOT
        binding.tabSortHot.isSelected = hotSelected
        binding.tabSortNew.isSelected = !hotSelected
        binding.tabSortHot.setTextColor(if (hotSelected) selected else unselected)
        binding.tabSortNew.setTextColor(if (hotSelected) unselected else selected)
    }

    private fun updateTitle(totalCount: Long) {
        binding.topTitle.text =
            if (totalCount > 0L) {
                activity.getString(
                    R.string.player_comment_title_with_count_format,
                    NumberUtils.formatCount(activity, totalCount)
                )
            } else {
                activity.getString(R.string.player_comment_title)
            }
    }

    // ---------- 根评论加载 ----------

    private fun reloadComments() {
        if (aid <= 0L) return

        commentsFetchJob?.cancel()
        commentsFetchJob = null
        val token = ++commentsFetchToken
        commentsState.beginReload()
        commentsAdapter.setItems(emptyList())

        binding.tvHint.text = activity.getString(R.string.player_comment_loading)
        binding.tvHint.visibility = View.VISIBLE

        commentsFetchJob =
            scope.launch {
                try {
                    val pageData = dataSource.loadRootPage(oid = aid, sort = commentSort, cursorOffset = null)
                    if (token != commentsFetchToken) return@launch

                    rootLoadRetryNotBefore = 0L
                    commentsState.replace(pageData)
                    // 直达模式下根列表在后台加载，加载完不能覆盖楼中楼的「评论详情」标题
                    if (!isThreadVisible()) {
                        updateTitle(pageData.totalCount.coerceAtLeast(0).toLong())
                    }

                    commentsAdapter.setItems(commentsState.items)
                    if (commentsState.items.isEmpty()) {
                        binding.tvHint.text = activity.getString(R.string.player_comment_empty)
                        binding.tvHint.visibility = View.VISIBLE
                    } else {
                        binding.tvHint.visibility = View.GONE
                    }
                    checkCommentsFillScreen()
                } catch (t: Throwable) {
                    if (t is CancellationException) return@launch
                    AppLog.w(TAG, "reloadComments failed aid=$aid sort=$commentSort", t)
                    showCommentLoadError(t)
                } finally {
                    if (token == commentsFetchToken) commentsFetchJob = null
                }
            }
    }

    private fun loadMoreComments() {
        if (commentsFetchJob?.isActive == true || commentsState.endReached) return
        // 频控冷却期内不重发（失败后立刻按键重试会把 503 风控越打越紧）
        if (SystemClock.elapsedRealtime() < rootLoadRetryNotBefore) return
        val cursorOffset = commentsState.nextCursorOffset ?: return
        val token = ++commentsFetchToken

        commentsFetchJob =
            scope.launch {
                try {
                    val pageData = dataSource.loadRootPage(
                        oid = aid,
                        sort = commentSort,
                        cursorOffset = cursorOffset,
                        fallbackTotalCount = commentsState.totalCount,
                    )
                    if (token != commentsFetchToken) return@launch

                    rootLoadRetryNotBefore = 0L
                    if (!commentsState.append(pageData)) {
                        return@launch
                    }
                    commentsAdapter.appendItems(pageData.items)
                    checkCommentsFillScreen()
                } catch (t: Throwable) {
                    if (t is CancellationException) return@launch
                    AppLog.w(TAG, "loadMoreComments failed aid=$aid sort=$commentSort cursor=$cursorOffset", t)
                    scheduleRootRetry()
                    showCommentLoadError(t)
                } finally {
                    if (token == commentsFetchToken) commentsFetchJob = null
                }
            }
    }

    /** 根列表翻页失败：进冷却并到点自动重试一次（成功则解除冷却）。 */
    private fun scheduleRootRetry() {
        rootLoadRetryNotBefore = SystemClock.elapsedRealtime() + LOAD_FAIL_COOLDOWN_MS
        rootRetryRunnable?.let { retryHandler.removeCallbacks(it) }
        val runnable = Runnable {
            rootRetryRunnable = null
            if (rootLoadRetryNotBefore != 0L && !commentsState.endReached) loadMoreComments()
        }
        rootRetryRunnable = runnable
        retryHandler.postDelayed(runnable, LOAD_FAIL_COOLDOWN_MS)
    }

    private fun maybeLoadMoreCommentsFromLayout() {
        if (isThreadVisible()) return
        if (commentsFetchJob?.isActive == true || commentsState.endReached) return
        val lm = binding.recyclerComments.layoutManager as? LinearLayoutManager ?: return
        val lastVisible = lm.findLastVisibleItemPosition()
        val total = commentsAdapter.itemCount
        if (total <= 0 || lastVisible < 0) return
        if (total - lastVisible - 1 <= LOAD_MORE_THRESHOLD) {
            loadMoreComments()
        }
    }

    /** 首屏数据不足一屏时继续补拉（onScrolled 不触发的场景）。 */
    private fun checkCommentsFillScreen() {
        binding.recyclerComments.post { maybeLoadMoreCommentsFromLayout() }
    }

    // ---------- 楼中楼加载 ----------

    /** 楼中楼展示列表：主评论后插"相关回复共N条"小节行（对齐官方评论详情页结构）。 */
    private fun buildThreadDisplayItems(): List<VideoCommentItem> {
        val source = threadState.items
        if (source.isEmpty() || threadState.totalCount == 0) return source
        val title =
            if (threadState.totalCount > 0) {
                activity.getString(R.string.player_comment_thread_section_format, threadState.totalCount)
            } else {
                activity.getString(R.string.player_comment_thread_section)
            }
        val section = VideoCommentItem(
            key = "thread_section",
            rpid = 0L,
            oid = aid,
            type = 0,
            mid = 0L,
            userName = "",
            avatarUrl = null,
            message = "",
            ctimeSec = 0L,
            likeCount = 0L,
            replyCount = 0,
            threadSectionTitle = title,
        )
        val hasRoot = source.firstOrNull()?.key?.startsWith("thread_root:") == true
        return if (hasRoot) {
            source.toMutableList().apply { add(1, section) }
        } else {
            listOf(section) + source
        }
    }

    private fun reloadThread() {
        if (aid <= 0L) return
        val root = threadState.rootRpid.takeIf { it > 0L } ?: return

        threadFetchJob?.cancel()
        threadFetchJob = null
        val token = ++threadFetchToken
        threadState.beginReload()

        binding.tvHint.text = activity.getString(R.string.player_comment_loading)
        binding.tvHint.visibility = View.VISIBLE
        threadAdapter.setItems(emptyList())

        threadFetchJob =
            scope.launch {
                try {
                    val pageData = dataSource.loadThreadPage(oid = aid, rootRpid = root, page = 1)
                    if (token != threadFetchToken) return@launch
                    if (threadState.rootRpid != root) return@launch

                    threadLoadRetryNotBefore = 0L
                    threadState.replace(pageData)
                    threadAdapter.setItems(buildThreadDisplayItems())

                    if (threadState.items.isEmpty()) {
                        binding.tvHint.text = activity.getString(R.string.player_comment_thread_empty)
                        binding.tvHint.visibility = View.VISIBLE
                    } else {
                        binding.tvHint.visibility = View.GONE
                    }
                    checkThreadFillScreen()
                } catch (t: Throwable) {
                    if (t is CancellationException) return@launch
                    AppLog.w(TAG, "reloadThread failed aid=$aid root=$root", t)
                    showCommentLoadError(t)
                } finally {
                    if (token == threadFetchToken) threadFetchJob = null
                }
            }
    }

    private fun loadMoreThread() {
        if (aid <= 0L) return
        val root = threadState.rootRpid.takeIf { it > 0L } ?: return
        if (threadFetchJob?.isActive == true || threadState.endReached) return
        // 频控冷却期内不重发（同根列表）
        if (SystemClock.elapsedRealtime() < threadLoadRetryNotBefore) return

        val nextPage = threadState.page + 1
        val token = ++threadFetchToken

        threadFetchJob =
            scope.launch {
                try {
                    val pageData = dataSource.loadThreadPage(
                        oid = aid,
                        rootRpid = root,
                        page = nextPage,
                        fallbackTotalCount = threadState.totalCount,
                    )
                    if (token != threadFetchToken) return@launch
                    if (threadState.rootRpid != root) return@launch

                    threadLoadRetryNotBefore = 0L
                    if (!threadState.append(nextPage = nextPage, replies = pageData.replies)) {
                        return@launch
                    }
                    threadAdapter.appendItems(pageData.replies)
                    checkThreadFillScreen()
                } catch (t: Throwable) {
                    if (t is CancellationException) return@launch
                    AppLog.w(TAG, "loadMoreThread failed aid=$aid root=$root page=$nextPage", t)
                    scheduleThreadRetry()
                    showCommentLoadError(t)
                } finally {
                    if (token == threadFetchToken) threadFetchJob = null
                }
            }
    }

    /** 楼中楼翻页失败：进冷却并到点自动重试一次（同 [scheduleRootRetry]）。 */
    private fun scheduleThreadRetry() {
        threadLoadRetryNotBefore = SystemClock.elapsedRealtime() + LOAD_FAIL_COOLDOWN_MS
        threadRetryRunnable?.let { retryHandler.removeCallbacks(it) }
        val runnable = Runnable {
            threadRetryRunnable = null
            if (threadLoadRetryNotBefore != 0L && !threadState.endReached) loadMoreThread()
        }
        threadRetryRunnable = runnable
        retryHandler.postDelayed(runnable, LOAD_FAIL_COOLDOWN_MS)
    }

    private fun maybeLoadMoreThreadFromLayout() {
        if (!isThreadVisible()) return
        if (threadFetchJob?.isActive == true || threadState.endReached) return
        val lm = binding.recyclerCommentThread.layoutManager as? LinearLayoutManager ?: return
        val lastVisible = lm.findLastVisibleItemPosition()
        val total = threadAdapter.itemCount
        if (total <= 0 || lastVisible < 0) return
        if (total - lastVisible - 1 <= LOAD_MORE_THRESHOLD) {
            loadMoreThread()
        }
    }

    private fun checkThreadFillScreen() {
        binding.recyclerCommentThread.post { maybeLoadMoreThreadFromLayout() }
    }

    // ---------- 错误 ----------

    private fun showCommentLoadError(t: Throwable) {
        // 503/-509/412 是 B 站评论接口频控码：请求过快被临时限制，冷却后重试可恢复
        val rateLimited = (t as? com.mytvb.network.BiliClient.ApiException)?.code in RATE_LIMIT_CODES
        val message = if (rateLimited) {
            activity.getString(R.string.player_comment_rate_limited)
        } else {
            t.message ?: activity.getString(R.string.player_comment_load_failed)
        }
        AppToast.show(activity, message)
        val rootEmpty = commentsState.items.isEmpty() && !isThreadVisible()
        val threadEmpty = isThreadVisible() && threadState.items.isEmpty()
        if (rootEmpty || threadEmpty) {
            binding.tvHint.text = activity.getString(R.string.player_comment_load_failed)
            binding.tvHint.visibility = View.VISIBLE
        }
    }
}

/** 评论列表分隔线：每条评论底部一条细线（最后一项不画），撑满弹窗宽度。
 *  楼中楼面板（[sectionTopLine]=true）另在小节行顶部画撑满粗线——布局里的线 View
 *  会被列表 padding 缩进（负 margin + clipChildren 也不可靠），Decoration 画必贴边。 */
internal class CommentDividerItemDecoration(
    context: Context,
    // 返回 true 表示该 position 与下一项之间不画线（楼中楼小节行粗线区域不叠细线）
    private val skipAfter: (RecyclerView.Adapter<*>, Int) -> Boolean = { _, _ -> false },
    private val sectionTopLine: Boolean = false,
) : RecyclerView.ItemDecoration() {

    private val paint = Paint().apply { color = 0xFF6B6B6B.toInt() }
    private val heightPx = context.resources.getDimensionPixelSize(R.dimen.px1)
    private val sectionPaint = Paint().apply { color = 0x66666666.toInt() }
    private val sectionLineHeightPx = context.resources.getDimensionPixelSize(R.dimen.px8)
    private val sectionLineTopOffsetPx = context.resources.getDimensionPixelSize(R.dimen.px20)

    override fun onDraw(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
        if (parent.layoutManager !is LinearLayoutManager) return
        val adapter = parent.adapter ?: return
        // 撑满弹窗：无视 RecyclerView 自身的 paddingStart/End（那是卡片内容边距，clipToPadding=false）
        val left = 0f
        val right = parent.width.toFloat()
        val sectionAdapter = adapter as? VideoCommentsAdapter
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i)
            val position = parent.getChildAdapterPosition(child)
            if (position == RecyclerView.NO_POSITION) continue
            if (sectionTopLine && sectionAdapter?.isSectionAt(position) == true) {
                val lineTop = (child.top + sectionLineTopOffsetPx).toFloat()
                c.drawRect(left, lineTop, right, lineTop + sectionLineHeightPx, sectionPaint)
            }
            if (position == adapter.itemCount - 1) continue
            if (skipAfter(adapter, position)) continue
            val top = child.bottom.toFloat()
            c.drawRect(left, top, right, top + heightPx, paint)
        }
    }
}
