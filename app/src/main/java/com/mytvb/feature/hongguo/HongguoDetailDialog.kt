package com.mytvb.feature.hongguo

import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatDialog
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.mytvb.R
import com.mytvb.core.ui.base.AppToast
import com.mytvb.core.ui.base.DialogWindowFit
import com.mytvb.core.ui.decoration.GridSpacingItemDecoration
import com.mytvb.core.ui.focus.FocusAutoSwitch
import com.mytvb.core.ui.focus.dispatchNavKeyWithSound
import com.mytvb.core.ui.image.ImageLoader
import com.mytvb.databinding.DialogHongguoDetailBinding
import com.mytvb.feature.hongguo.net.HongguoCoverUrl
import com.mytvb.feature.hongguo.net.HongguoWeb
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import com.mytvb.core.common.log.AppLog
import kotlinx.coroutines.launch

/**
 * 红果详情弹窗（对照红果官方详情页）：左海报 + 右信息/双按钮（继续播放/收藏）
 * + 选集区（分页 chip 20集/页 + 8 列网格，正在看集主题色高亮）。
 * 焦点链：按钮行 ↓ 落分页/选集；选集与分页顶行 ↑ 回按钮行；BACK 关弹窗。
 *
 * [scoreHint] 由入口卡片带过来：详情接口不下发评分（实测无 score 字段，
 * 列表接口才有），入口有评分时用它兜底，否则评分行隐藏。
 *
 * [hint] 入口卡片数据（乐观渲染）：打开立即填标题/封面/评分/集数/季数，
 * 不等网络——原生通道 ~200ms 内到达后 load() 重填修正（相同值无感）。
 */
class HongguoDetailDialog(
    context: Context,
    private val seriesId: String,
    private val repository: HongguoRepository,
    private val scoreHint: String = "",
    private val hint: DramaUi? = null
) : AppCompatDialog(context, R.style.DialogTheme) {

    // Dialog.getContext()（ContextThemeWrapper→DialogTheme 恒黑）会遮蔽构造参数 context，
    // 主题化 attr 必须用宿主 Activity context 解析
    private val hostContext = context

    private lateinit var binding: DialogHongguoDetailBinding
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var detail: HongguoWeb.SeriesDetail? = null
    private var lastEpisodeIndex = 1
    /** 有本地观看记录：按钮文案「继续播放」/「开始观看」分流（没看过不该说"继续"）。 */
    private var hasWatched = false
    private var pageStart = 0   // 当前页首集序（0-based）
    /** 「焦点自动切换」分页 chip 防抖 token：新获焦/失焦/点击/弹窗关闭时递增作废挂起。 */
    private var pageChipAutoSwitchToken = 0
    private val episodeAdapter = EpisodeAdapter()
    private val pageChipAdapter = PageChipAdapter()

    override fun show() {
        super.show()
        // 提示浮层默认挂 Activity decor，会被 z 序更高的弹窗窗口压住
        (window?.decorView as? ViewGroup)?.let { AppToast.attachHost(it) }
    }

    override fun dismiss() {
        (window?.decorView as? ViewGroup)?.let { AppToast.detachHost(it) }
        super.dismiss()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        binding = DialogHongguoDetailBinding.inflate(LayoutInflater.from(hostContext))
        DialogWindowFit.overlay(
            dialog = this,
            content = binding.root,
            widthPx = context.resources.getDimensionPixelSize(R.dimen.px1400),
            heightPx = context.resources.getDimensionPixelSize(R.dimen.px900),
            tag = "hongguo_detail"
        )
        binding.imageCover.clipToOutline = true
        binding.imageCover.outlineProvider =
            com.mytvb.ui.adapter.VideoAdapter.VideoViewHolder.coverOutlineProviderFor(binding.imageCover.resources)
        binding.recyclerEpisodes.layoutManager = GridLayoutManager(context, EPISODE_COLUMNS)
        binding.recyclerEpisodes.adapter = episodeAdapter
        binding.recyclerEpisodes.itemAnimator = null
        binding.recyclerEpisodes.addItemDecoration(
            GridSpacingItemDecoration(
                EPISODE_COLUMNS,
                context.resources.getDimensionPixelSize(R.dimen.px16),
                false
            )
        )
        binding.recyclerPageChips.layoutManager =
            LinearLayoutManager(context, RecyclerView.HORIZONTAL, false)
        binding.recyclerPageChips.adapter = pageChipAdapter
        // 换页只用 notifyItemChanged 重绑 chip；itemAnimator 的 change 动画会另建
        // holder，刚点过的 chip 焦点会跟着丢
        binding.recyclerPageChips.itemAnimator = null
        binding.buttonPlay.setOnClickListener { playEpisode(lastEpisodeIndex) }
        // 播放按钮 ↓：落进度所在分页 chip（无分页行时直接落进度集），
        // 不再依赖几何对齐落到相邻页 chip（issue#190 7）
        binding.buttonPlay.setOnKeyListener { _, keyCode, event ->
            if (event.action == android.view.KeyEvent.ACTION_DOWN &&
                keyCode == android.view.KeyEvent.KEYCODE_DPAD_DOWN
            ) {
                focusProgressPageChip()
            } else {
                false
            }
        }
        binding.buttonFavorite.setOnClickListener { toggleFavorite() }
        // 弹窗关闭：取消协程并作废挂起的自动切页任务（原实现 scope 不 cancel 会泄漏）
        setOnDismissListener {
            pageChipAutoSwitchToken++
            scope.cancel()
        }
        // 播放期间弹窗保持打开（对齐红果官方详情页语义：退出播放回详情），
        // 播放器 finish 后本窗口重获焦点时刷新观看进度（正在看/按钮文案/角标/选集页）
        binding.root.viewTreeObserver.addOnWindowFocusChangeListener { hasFocus ->
            if (hasFocus) refreshProgress()
        }
        // 内容就绪前先把焦点钉在「继续播放」（不等网络，load 回调里还会再钉一次）
        requestInitialFocus()
        applyHint()
        load()
    }

    /**
     * 乐观渲染：入口卡片已有的字段先填，消除「弹窗先空白等网络」的观感
     * （网络回来 load() 全量重填，相同值 setText 无闪烁）。
     */
    private fun applyHint() {
        val h = hint ?: return
        binding.textTitle.text = h.title
        val score = h.score.ifBlank { scoreHint }.trim()
        val scoreValid = score.isNotBlank() && (score.toFloatOrNull() ?: 0f) > 0f
        binding.textScore.text = context.getString(R.string.hongguo_score_format, score)
        binding.textScore.visibility = if (scoreValid) View.VISIBLE else View.GONE
        if (h.episodeCount > 0) {
            binding.textMeta.text = listOf(
                h.seasonText.takeIf { it.isNotBlank() },
                context.getString(R.string.hongguo_episode_count, h.episodeCount)
            ).filterNotNull().joinToString(" · ")
            // 集数已知时高度先收缩到位，避免详情到达后弹窗跳变
            val pages = (h.episodeCount + PAGE_SIZE - 1) / PAGE_SIZE
            applyAdaptiveHeight(h.episodeCount, pages)
        }
        if (h.cover.isNotBlank()) {
            // 红果封面是照片类 webp（列表卡同批图已走 RGB_565），480×686 的 ARGB_8888 单张 1.3MB 是图片缓存里最大的图，改 565 减半
            ImageLoader.load(
                imageView = binding.imageCover,
                // 左海报固定 px240 宽，480 档已 2 倍余量（shrink 只缩不放）
                url = HongguoCoverUrl.rewrite(h.cover, 480),
                placeholder = R.drawable.default_video,
                error = R.drawable.default_video,
                rgb565 = true
            )
        }
    }

    /**
     * 触摸打开弹窗后（touch mode）整棵 view 树没有 focused view：系统只对 TAB 做焦点搜索，
     * 方向键不会自己去拉焦点，表现为「鼠标点开后按遥控焦点出不来」。
     * touch mode 下普通 requestFocus() 会因未设 focusableInTouchMode 被拒（项目铁律不允许设），
     * 这里用 requestFocusFromTouch()：先退出 touch mode 再聚焦，首键只用于唤醒焦点。
     */
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (::binding.isInitialized &&
            event.action == android.view.KeyEvent.ACTION_DOWN &&
            isDirectionKey(event.keyCode) &&
            binding.root.findFocus() == null &&
            binding.buttonPlay.requestFocusFromTouch()
        ) {
            return true
        }
        // 方向键默认焦点导航移动成功时播导航音（公共分发器）
        return window.dispatchNavKeyWithSound(event) { super.dispatchKeyEvent(event) }
    }

    private fun isDirectionKey(keyCode: Int): Boolean = when (keyCode) {
        android.view.KeyEvent.KEYCODE_DPAD_UP,
        android.view.KeyEvent.KEYCODE_DPAD_DOWN,
        android.view.KeyEvent.KEYCODE_DPAD_LEFT,
        android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> true
        else -> false
    }

    /** 将播集地址预热（P0）：续看集或第 1 集——与 [playEpisode] 的选集口径一致，
     *  用户点播放按钮时命中同 key 缓存。未开播已在 load() 上游 return，无需判断。 */
    private fun warmupPlayableEpisode() {
        val d = detail ?: return
        val index = if (hasWatched) lastEpisodeIndex else 1
        val vid = d.episodes.getOrNull(index - 1)?.videoId ?: return
        repository.warmupPlayUrl(vid)
    }

    private fun load() {        scope.launch {
            try {
                val d = repository.detail(seriesId)
                detail = d
                if (d.episodes.isEmpty()) {
                    // 未开播预约剧（官方详情页同款「即将上线」形态）：剧卡+简介+
                    // 预约文案，无选集区；收藏保留可用
                    bindNotYetOnline(d)
                    return@launch
                }
                refreshProgress()
                // P0 将播集地址预热：用户停留在详情的窗口期把 V5 取址做完，点播放即缓存命中
                // （对齐 HGTV 秒开差距分析；hasWatched/lastEpisodeIndex 由 refreshProgress 就绪）
                warmupPlayableEpisode()
                binding.textTitle.text = d.drama.title
                // 评分单独强调（强调色）；无评分数据时整格隐藏，标签行不再带评分前缀
                val score = d.drama.score.ifBlank { scoreHint }.trim()
                val scoreValid = score.isNotBlank() && (score.toFloatOrNull() ?: 0f) > 0f
                binding.textScore.text = context.getString(R.string.hongguo_score_format, score)
                binding.textScore.visibility = if (scoreValid) View.VISIBLE else View.GONE
                binding.textTags.text = d.drama.tags.take(4).joinToString(" · ")
                binding.textIntro.text = d.drama.intro
                binding.textMeta.text = listOf(
                    d.drama.seasonIndex.takeIf { it > 0 }?.let { context.getString(R.string.hongguo_season_format, it) },
                    context.getString(R.string.hongguo_episode_count, d.episodes.size)
                ).filterNotNull().joinToString(" · ")
                ImageLoader.load(
                    imageView = binding.imageCover,
                    // 左海报固定 px240 宽，480 档已 2 倍余量（shrink 只缩不放）
                    url = HongguoCoverUrl.rewrite(d.drama.cover, 480),
                    placeholder = R.drawable.default_video,
                    error = R.drawable.default_video,
                    rgb565 = true
                )
                refreshButtons()
                refreshWatchingText()
                val ranges = pageRanges()
                // 不足一页的短剧不显示分页行（否则孤零零一个 chip 占一行）
                binding.recyclerPageChips.visibility =
                    if (ranges.size > 1) View.VISIBLE else View.GONE
                pageChipAdapter.submit(ranges)
                showPage(pageForEpisode(lastEpisodeIndex))
                applyAdaptiveHeight(d.episodes.size, ranges.size)
                requestInitialFocus()
                // 云端单剧进度（官方进播放页必拉）：登录态换设备续播，异步拉不挡首帧，
                // 云端比本地新才落库并重算「正在看」/按钮文案/选集页
                scope.launch {
                    if (repository.refreshProgressFromCloud(seriesId)) refreshProgress()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (hint != null) {
                    // 有乐观渲染数据（入口卡片）：详情获取失败保留剧名/封面，按钮置灰
                    // 提示即将上线（不关弹窗）。未开播剧正常路径已走 bindNotYetOnline，
                    // 落到这里是接口异常（2026-11-28 起 SSR 回退已删，video_detail 直抛）。
                    binding.buttonPlay.isEnabled = false
                    binding.textButtonPlay.text = hint.subtitle.ifBlank { context.getString(R.string.hongguo_coming_soon_btn) }
                    binding.buttonFavorite.isEnabled = false
                    AppToast.show(context, context.getString(R.string.hongguo_not_aired))
                } else {
                    AppToast.show(context, e.message ?: context.getString(R.string.hongguo_detail_load_failed))
                    dismiss()
                }
            }
        }
    }

    /** 未开播（预约剧）形态：官方同款「即将上线」页面，无选集区、播放置灰。 */
    private fun bindNotYetOnline(d: HongguoWeb.SeriesDetail) {
        binding.textTitle.text = d.drama.title.ifBlank { hint?.title.orEmpty() }
        val score = d.drama.score.ifBlank { scoreHint }.trim()
        val scoreValid = score.isNotBlank() && (score.toFloatOrNull() ?: 0f) > 0f
        binding.textScore.text = context.getString(R.string.hongguo_score_format, score)
        binding.textScore.visibility = if (scoreValid) View.VISIBLE else View.GONE
        binding.textTags.text = d.drama.tags.take(4).joinToString(" · ")
        binding.textIntro.text = d.drama.intro
        binding.textMeta.text = listOf(
            d.drama.seasonIndex.takeIf { it > 0 }?.let { context.getString(R.string.hongguo_season_format, it) },
            context.getString(R.string.hongguo_coming_soon_tag)
        ).filterNotNull().joinToString(" · ")
        ImageLoader.load(
            imageView = binding.imageCover,
            // 左海报固定 px240 宽，480 档已 2 倍余量（shrink 只缩不放）
            url = HongguoCoverUrl.rewrite(d.drama.cover.ifBlank { hint?.cover.orEmpty() }, 480),
            placeholder = R.drawable.default_video,
            error = R.drawable.default_video,
            rgb565 = true
        )
        binding.recyclerPageChips.visibility = View.GONE
        binding.buttonPlay.isEnabled = false
        binding.textButtonPlay.text = hint?.subtitle?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.hongguo_subscribe_pending)
        refreshFavoriteState()
        requestInitialFocus()
    }

    /**
     * 观看进度刷新（load 首算 + 播放返回窗口重获焦点共用）：
     * 重算 hasWatched/lastEpisodeIndex → 按钮文案/「正在看」/角标/选集页联动。
     * 同页只重绑网格（itemAnimator=null 下 notifyDataSetChanged 复用 holder 不丢焦点），
     * 跨页（连播推进跨过分页边界）才整体换页。
     */
    private fun refreshProgress() {
        val d = detail ?: return
        if (d.episodes.isEmpty()) return   // 未开播无进度语义（防焦点回调覆盖未上线文案）
        val rec = repository.progressOf(seriesId)
        hasWatched = rec != null
        // WatchRecord.episodeIndex 是 0-based「最后在看的集」：+1 = 1-based 当前集。
        // 看完推进只由播放器 ENDED→playNext 换集驱动（没看完退出 = 继续当前集+断点续播）
        lastEpisodeIndex = rec
            ?.let { (it.episodeIndex + 1).coerceAtMost(d.episodes.size.coerceAtLeast(1)) }
            ?: 1
        refreshButtons()
        refreshWatchingText()
        if (episodeAdapter.itemCount > 0) {
            val target = pageForEpisode(lastEpisodeIndex)
            if (target == pageStart) {
                episodeAdapter.notifyDataSetChanged()
            } else {
                showPage(target)
            }
        }
    }

    /**
     * 初始焦点给「继续播放」。详情数据回来得早时（缓存命中）弹窗窗口可能还没 attach，
     * 一次性 requestFocus 会静默失败、焦点掉到选集格/chip 上——按帧重试到成功为止
     * （touch 打开时 requestFocus 在 touch mode 下本就无效，重试自然放弃，无副作用）。
     */
    private fun requestInitialFocus() {
        val target = binding.buttonPlay
        if (target.hasFocus()) return
        target.requestFocus()
        if (target.hasFocus()) return
        var tries = 0
        val retry = object : Runnable {
            override fun run() {
                if (!isShowing || target.hasFocus()) return
                target.requestFocus()
                if (!target.hasFocus() && ++tries < INITIAL_FOCUS_RETRIES) target.post(this)
            }
        }
        target.post(retry)
    }

    // ---- 按钮行 ----

    private fun watchRecord(d: HongguoWeb.SeriesDetail) = HongguoRepository.WatchRecord(
        d.drama.seriesId, d.drama.title, d.drama.cover,
        lastEpisodeIndex - 1, d.episodes.size, 0L, 0L, System.currentTimeMillis()
    )

    private fun refreshButtons() {
        val d = detail ?: return
        binding.textButtonPlay.text =
            if (hasWatched) context.getString(R.string.hongguo_continue_episode, lastEpisodeIndex)
            else context.getString(R.string.hongguo_start_watching)
        refreshFavoriteState()
    }

    /** 收藏按钮态（已开播/未开播两种形态共用）。 */
    private fun refreshFavoriteState() {
        val favorite = repository.isFavorite(seriesId)
        binding.buttonFavorite.text =
            if (favorite) R.string.hongguo_unfavorite.asText() else R.string.hongguo_favorite.asText()
        // 按钮选中态 = 已收藏（bg_hongguo_btn_detail 的 tabBarHighlight 底，同选集格），
        // 文案之外再给一层可扫视的状态反馈
        binding.buttonFavorite.isSelected = favorite
    }

    private fun toggleFavorite() {
        val d = detail ?: return
        val added = repository.toggleFavorite(watchRecord(d))
        binding.buttonFavorite.text =
            if (added) R.string.hongguo_unfavorite.asText() else R.string.hongguo_favorite.asText()
        binding.buttonFavorite.isSelected = added
    }

    private fun playEpisode(index: Int) {
        val d = detail ?: return
        if (d.episodes.isEmpty()) return   // 未开播：按钮已置灰，双保险
        val episode = d.episodes.getOrNull(index - 1) ?: return
        val resumeMs = repository.progressOf(d.drama.seriesId)
            // 0-based 存档 +1 对齐 1-based 入参：正在看的集且未播完才续位
            ?.takeIf { it.episodeIndex + 1 == index }?.positionMs ?: 0L
        HongguoPlayerActivity.start(
            context, d.drama.seriesId, d.drama.title,
            episode.videoId, index, d.episodes.size, resumeMs,
            cover = d.drama.cover
        )
        // 弹窗保持打开：退出播放回详情（窗口重获焦点时 refreshProgress 刷新进度）
    }

    // ---- 选集分页 ----

    private fun pageRanges(): List<Pair<Int, Int>> {
        val d = detail ?: return emptyList()
        val total = d.episodes.size
        val out = ArrayList<Pair<Int, Int>>()
        var start = 0
        while (start < total) {
            out.add(start to minOf(start + PAGE_SIZE, total))
            start += PAGE_SIZE
        }
        return out
    }

    private fun pageForEpisode(episodeIndex: Int): Int =
        ((episodeIndex - 1).coerceAtLeast(0)) / PAGE_SIZE * PAGE_SIZE

    /**
     * 弹窗高度随集数收缩：短剧（几集/一页）不再留一大片空选集区。
     * 逐项按布局口径累加（padding + 头部 + 按钮行 + 选集标题 + 分页行 + 网格行），
     * 上限仍是设计值 px900；高度只改卡片 LayoutParams，窗口本身 fill 不受影响。
     */
    private fun applyAdaptiveHeight(total: Int, pages: Int) {
        val r = context.resources
        fun px(id: Int) = r.getDimensionPixelSize(id)
        val rows = (minOf(PAGE_SIZE, total) + EPISODE_COLUMNS - 1) / EPISODE_COLUMNS
        var h = px(R.dimen.px30) + px(R.dimen.px320) + px(R.dimen.px24) + px(R.dimen.px76) +
            px(R.dimen.px28) + px(R.dimen.px40) + px(R.dimen.px8) + px(R.dimen.px30)
        if (pages > 1) h += px(R.dimen.px16) + px(R.dimen.px60)
        h += rows * px(R.dimen.px68) + (rows - 1).coerceAtLeast(0) * px(R.dimen.px16)
        val lp = binding.root.layoutParams as? FrameLayout.LayoutParams ?: return
        val target = minOf(h, px(R.dimen.px900))
        if (lp.height == target) return
        lp.height = target
        binding.root.layoutParams = lp
    }

    /** 切页：更新网格窗口 + 页范围文案；当前页 chip 高亮。 */
    private fun showPage(newStart: Int) {
        val oldStart = pageStart
        pageStart = newStart
        // 仅用 payload 局部刷新换页涉及的两个 chip 的 isSelected 态：配合 itemAnimator=null
        // 不重建 ViewHolder、不触发重排重绑，点选/焦点自动切页时当前 chip 焦点不丢
        val oldIdx = pageChipAdapter.indexOfPage(oldStart)
        val newIdx = pageChipAdapter.indexOfPage(newStart)
        if (oldIdx >= 0 && newIdx >= 0) {
            if (oldIdx != newIdx) pageChipAdapter.notifyItemChanged(oldIdx, PAYLOAD_SELECTION)
            pageChipAdapter.notifyItemChanged(newIdx, PAYLOAD_SELECTION)
        } else {
            pageChipAdapter.notifyDataSetChanged()
        }
        val d = detail ?: return
        val end = minOf(pageStart + PAGE_SIZE, d.episodes.size)
        binding.textPageRange.text = context.getString(R.string.hongguo_episode_page_range, pageStart + 1, end, d.episodes.size)
        episodeAdapter.notifyDataSetChanged()
        binding.recyclerEpisodes.scrollToPosition(0)
    }

    /** 选集区 ↑ 的落点：有分页行回当前页 chip，否则回按钮行（短剧单页形态）。 */
    private fun focusAboveEpisodes() {
        val rv = binding.recyclerPageChips
        val idx = pageChipAdapter.indexOfPage(pageStart)
        if (rv.visibility != View.VISIBLE || idx < 0) {
            binding.buttonPlay.requestFocus()
            return
        }
        val holder = rv.findViewHolderForAdapterPosition(idx)
        if (holder != null) {
            holder.itemView.requestFocus()
        } else {
            rv.scrollToPosition(idx)
            rv.post { rv.findViewHolderForAdapterPosition(idx)?.itemView?.requestFocus() }
        }
    }

    /** 播放按钮 ↓ 的落点：进度所在分页 chip（单页形态直接落进度集/第1集）。 */
    private fun focusProgressPageChip(): Boolean {
        val rv = binding.recyclerPageChips
        val idx = pageChipAdapter.indexOfPage(pageStart)
        if (rv.visibility != View.VISIBLE || idx < 0) {
            return focusEpisodeCell(if (hasWatched) lastEpisodeIndex - 1 else 0)
        }
        rv.findViewHolderForAdapterPosition(idx)?.itemView?.let { target ->
            if (target.requestFocus()) return true
        }
        rv.scrollToPosition(idx)
        rv.post { rv.findViewHolderForAdapterPosition(idx)?.itemView?.requestFocus() }
        return true
    }

    /** 聚焦当前页选集网格的第 [localIndex] 格（越界钳到 0；列表未布局时滚动后补聚焦）。 */
    private fun focusEpisodeCell(localIndex: Int): Boolean {
        val rv = binding.recyclerEpisodes
        val count = episodeAdapter.itemCount
        if (count <= 0) return false
        val index = localIndex.coerceIn(0, count - 1)
        rv.findViewHolderForAdapterPosition(index)?.itemView?.let { target ->
            if (target.requestFocus()) return true
        }
        rv.scrollToPosition(index)
        rv.post { rv.findViewHolderForAdapterPosition(index)?.itemView?.requestFocus() }
        return true
    }

    private fun refreshWatchingText() {
        val d = detail ?: return
        // 没看过不显示「正在看」（lastEpisodeIndex 兜底 1 不是真实进度）
        binding.textWatching.text =
            if (hasWatched) context.getString(R.string.hongguo_watching_progress, lastEpisodeIndex, d.episodes.size) else ""
    }

    private fun Int.asText(): String = context.getString(this)

    // ---- 选集网格 ----

    inner class EpisodeAdapter : RecyclerView.Adapter<EpisodeHolder>() {

        override fun getItemCount(): Int {
            val d = detail ?: return 0
            return minOf(PAGE_SIZE, d.episodes.size - pageStart).coerceAtLeast(0)
        }

        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): EpisodeHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.cell_hongguo_episode, parent, false)
            return EpisodeHolder(view)
        }

        override fun onBindViewHolder(holder: EpisodeHolder, position: Int) {
            val d = detail ?: return
            val episode = d.episodes.getOrNull(pageStart + position) ?: return
            val watching = hasWatched && episode.index == lastEpisodeIndex
            holder.cell.text = "${episode.index}"
            // 选中态挂在格子根上（四态背景 selector 在根），右上角同挂「上次观看」角标。
            // 数字保持与其他格子一致的居中：角标已缩到 px14 字（左缘 ≈100dip），
            // 两位数居中右缘 ≤91dip，水平错开互不压；之前用 paddingTop 下沉数字
            // 会把字挤到格子底边被裁（issue：数字太靠下被挡）
            holder.root.isSelected = watching
            holder.lastWatched.visibility = if (watching) View.VISIBLE else View.GONE
            holder.root.setOnClickListener { playEpisode(episode.index) }
            // 顶行 ↑ 先回分页 chip（存在时），再往上才是按钮行——防框架导航逃逸
            holder.root.setOnKeyListener { _, keyCode, event ->
                if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_UP &&
                    event.action == android.view.KeyEvent.ACTION_DOWN &&
                    position < EPISODE_COLUMNS
                ) {
                    focusAboveEpisodes()
                    true
                } else {
                    false
                }
            }
        }
    }

    class EpisodeHolder(view: View) : RecyclerView.ViewHolder(view) {
        val root: View = view
        val cell: android.widget.TextView = view.findViewById(R.id.text_hongguo_episode)
        val lastWatched: android.widget.TextView = view.findViewById(R.id.text_last_watched)
    }

    // ---- 分页 chip ----

    inner class PageChipAdapter : RecyclerView.Adapter<PageChipHolder>() {
        private var ranges: List<Pair<Int, Int>> = emptyList()

        fun submit(ranges: List<Pair<Int, Int>>) {
            this.ranges = ranges
            notifyDataSetChanged()
        }

        /** 某页起始集序（0-based）对应的 chip 下标，未命中返回 -1。 */
        fun indexOfPage(start: Int): Int = ranges.indexOfFirst { it.first == start }

        override fun getItemCount(): Int = ranges.size

        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): PageChipHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.cell_hongguo_page_chip, parent, false) as android.widget.TextView
            return PageChipHolder(view)
        }

        override fun onBindViewHolder(
            holder: PageChipHolder,
            position: Int,
            payloads: MutableList<Any>
        ) {
            if (payloads.isNotEmpty() && payloads.all { it == PAYLOAD_SELECTION }) {
                val range = ranges.getOrNull(position) ?: return
                holder.chip.isSelected = pageStart == range.first
                return
            }
            super.onBindViewHolder(holder, position, payloads)
        }

        override fun onBindViewHolder(holder: PageChipHolder, position: Int) {
            val range = ranges.getOrNull(position) ?: return
            val current = pageStart == range.first
            holder.chip.text = "${range.first + 1}-${range.second}"
            holder.chip.isSelected = current
            // 文字色走 cell_hongguo_page_chip 的按态 CSL（常态主题字色/聚焦选中白字），
            // 硬编码白字在白主题浅灰底上不可读（2026-11-28 用户反馈）
            holder.chip.setOnClickListener {
                pageChipAutoSwitchToken++
                showPage(range.first)
            }
            // 「焦点自动切换」（issue#172）：焦点停留在分页 chip 满 DWELL_DELAY_MS 自动切页；
            // 失焦/快速划过时递增 token 取消挂起，触发前二次校验 hasFocus + isAttachedToWindow
            holder.chip.setOnFocusChangeListener { v, hasFocus ->
                if (!hasFocus) {
                    pageChipAutoSwitchToken++
                    return@setOnFocusChangeListener
                }
                if (!FocusAutoSwitch.enabled()) return@setOnFocusChangeListener
                val targetStart = range.first
                if (targetStart == pageStart) {
                    pageChipAutoSwitchToken++
                    return@setOnFocusChangeListener
                }
                val token = ++pageChipAutoSwitchToken
                v.postDelayed({
                    if (token != pageChipAutoSwitchToken) return@postDelayed
                    if (!isShowing || !v.isAttachedToWindow || !v.hasFocus()) return@postDelayed
                    val boundPos = holder.bindingAdapterPosition
                    if (ranges.getOrNull(boundPos)?.first != targetStart) return@postDelayed
                    if (targetStart != pageStart) {
                        showPage(targetStart)
                    }
                }, FocusAutoSwitch.DWELL_DELAY_MS)
            }
            // 顶行 ↑ 回按钮行；↓ 落该页目标集——进度页落正在看的集，其余页落首集
            holder.chip.setOnKeyListener { _, keyCode, event ->
                if (event.action != android.view.KeyEvent.ACTION_DOWN) {
                    return@setOnKeyListener false
                }
                when (keyCode) {
                    android.view.KeyEvent.KEYCODE_DPAD_UP -> {
                        binding.buttonPlay.requestFocus()
                        true
                    }
                    android.view.KeyEvent.KEYCODE_DPAD_DOWN -> {
                        val progressLocal = lastEpisodeIndex - 1 - range.first
                        val local = if (range.first == pageStart && hasWatched &&
                            progressLocal in 0 until episodeAdapter.itemCount
                        ) {
                            progressLocal
                        } else {
                            0
                        }
                        focusEpisodeCell(local)
                    }
                    else -> false
                }
            }
        }
    }

    class PageChipHolder(val chip: android.widget.TextView) : RecyclerView.ViewHolder(chip)

    companion object {
        private const val EPISODE_COLUMNS = 8
        private const val PAGE_SIZE = 20
        private const val PAYLOAD_SELECTION = "selection"

        /** 初始聚焦按帧重试上限（约 0.3s），覆盖窗口 attach 前的失败窗口。 */
        private const val INITIAL_FOCUS_RETRIES = 20

        fun show(
            context: Context,
            repository: HongguoRepository,
            seriesId: String,
            scoreHint: String = "",
            hint: DramaUi? = null
        ) {
            HongguoDetailDialog(context, seriesId, repository, scoreHint, hint).show()
        }
    }
}
