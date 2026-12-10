package com.mytvb.feature.hongguo

import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.mytvb.R
import com.mytvb.core.ui.base.AppToast
import com.mytvb.core.ui.base.adaptiveSpanCount
import com.mytvb.core.ui.decoration.LinearSpacingItemDecoration
import com.mytvb.core.ui.image.ImageLoader
import com.mytvb.databinding.CellHongguoLaneBinding
import com.mytvb.databinding.FragmentHongguoMineBinding
import com.mytvb.feature.hongguo.net.HongguoSync
import com.mytvb.ui.activity.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 红果「我的」页（2026-11-12 二次重构：未登录=整页居中登录引导（大头像+权益文案+
 * 主钮，单一焦点单一 CTA）；已登录=hero 头部（大头像/昵称/红果号/同步与统计/
 * 退出+清除描边钮）+ 我的预约横滑 lane（HongguoDramaAdapter 竖版卡，
 * 点卡片开详情弹窗、「更多」进货架网格页）。收藏/历史有独立顶部 tab 不在此重复
 * （lane 视图保留作「红果页显示历史/收藏」开关关闭时的并入位）。
 * 红果账号与 B 站完全隔离（票据在 hongguo_session，登出只清红果票据保留设备身份）。
 */
class HongguoMinePage : Fragment(), HongguoPageFocus {

    /** 一条入口 lane：cell 视图 + 独立 adapter + 对应货架页数据源。 */
    private class Lane(
        val cell: CellHongguoLaneBinding,
        val adapter: HongguoDramaAdapter,
        val source: HongguoShelfPage.Source,
        /** 数量单位：true=「共 N 部」，false=「共 N 条」（历史）。 */
        val countInSeries: Boolean
    )

    private var _binding: FragmentHongguoMineBinding? = null
    private val binding get() = _binding!!
    private val repository by lazy { HongguoRepository.get(requireContext()) }
    private val lanes = mutableListOf<Lane>()
    private var loggedIn = false
    private var subscribeItems: List<HongguoSync.SubscribeItem> = emptyList()

    /** 未登录引导的权益说明原文案（expired 时临时换成「登录已过期」，恢复用）。 */
    private var guestHintOriginal: CharSequence? = null

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentHongguoMineBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.buttonLogin.setOnClickListener { showLoginDialog() }
        binding.buttonLogout.setOnClickListener {
            repository.logout()
            refreshLoginState()
            AppToast.show(requireContext(), getString(R.string.hongguo_logged_out))
        }
        binding.buttonClear.setOnClickListener {
            repository.clearLocal()
            refreshLoginState()
            AppToast.show(requireContext(), getString(R.string.hongguo_local_cleared))
        }
        // 账号区行首按钮 LEFT 逃逸：居中/右上布局的左侧同一水平 beam 内无可聚焦 view，
        // FocusFinder 几何搜索找不到目标会原地不动（用户实测 LEFT 失灵、UP/DOWN 反而能走），
        // 显式接侧栏当前 tab（内容区左缘→侧栏，全 App 惯例同款）。
        // 只挂行首（登录钮/退出钮）：清除钮左侧同排有退出钮，也挂逃逸会跳过它直奔
        // 侧栏（2026-12-10 用户反馈「清除本机红果数据按 LEFT 焦点跑到红果入口」）
        val leftToSidebar = View.OnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                (activity as? MainActivity)?.focusSidebarCurrentTab() == true
            } else false
        }
        binding.buttonLogin.setOnKeyListener(leftToSidebar)
        binding.buttonLogout.setOnKeyListener(leftToSidebar)
        setupLanes()
        refreshLoginState()
        // 登录态变化（登录成功 / 登出 / 服务端判定过期）时即时刷新——本页是 ViewPager2 子页，
        // 用户停在页上时不会走 onResume，只能靠事件
        viewLifecycleOwner.lifecycleScope.launch {
            repository.loginEvents.collect { if (_binding != null) refreshLoginState() }
        }
        // ScrollView 根与 lane RV 自身不可聚焦：ScrollView 构造器 initScrollView 会
        // setFocusable(true)（XML 覆盖不了，必须代码设），DOWN 放行后它们以全页
        // 几何赢过一切子项——首次 DOWN 焦点"消失"（落在无高亮的容器上）的根因
        binding.root.isFocusable = false
    }

    /** 侧栏 RIGHT / 顶部 tab DOWN 的落点：未登录→登录按钮，已登录→第一可见 lane 首卡（空 lane 落「更多」钮）。 */
    override fun focusFirstCard(): Boolean {
        if (!isAdded || view == null) return false
        // 未登录判定看两态容器 empty_guest：buttonLogin 自身 visibility 恒 VISIBLE
        // （隐藏靠父容器 GONE），View.isVisible/isShown 判不了祖先，且 View.requestFocus
        // 的 canTakeFocus 同样只查自身位——焦点会「成功」落进 GONE 区域（屏幕无高亮，
        // 侧栏 RIGHT 后焦点凭空消失的根因），必须用容器可见性分流
        if (binding.emptyGuest.isVisible) return binding.buttonLogin.requestFocus()
        binding.root.isFocusable = false
        val lane = lanes.firstOrNull { it.cell.root.isVisible }
        if (lane == null) {
            // lane 全空：落账号区按钮，别返回 false 放行（放行=框架几何乱跳）
            return binding.buttonLogout.requestFocus() || binding.buttonClear.requestFocus()
        }
        lane.cell.rvLane.isFocusable = false
        val vh = lane.cell.rvLane.findViewHolderForAdapterPosition(0)
        if (vh?.itemView?.requestFocus() == true ||
            lane.cell.rvLane.getChildAt(0)?.requestFocus() == true
        ) return true
        // 首卡不可落（空 lane，2026-12-10 起无「更多」钮可兜底）：落账号行，勿返回
        // false 放行（放行=框架几何乱跳）
        return binding.buttonLogout.requestFocus() || binding.buttonClear.requestFocus()
    }

    /**
     * 菜单键/重选一级 tab 刷新：重读登录态+本地统计+预约 lane（refreshLoginState
     * 幂等，内部含 bootVerify/fetchSubscribe 各自防重入）。本页是 ScrollView 布局，
     * 触摸下拉这路不适用（wrapRecyclerView 只包 RecyclerView），只有两入口。
     */
    override fun refresh() {
        if (_binding == null) return
        refreshLoginState()
    }

    private fun showLoginDialog() {
        // 登录成功立即同步云端（历史/收藏落本地，预约 lane 由 refreshLoginState 重拉），
        // 修复此前「登录后要重启才见云数据」——已加载的 tab 不会自己刷新，落库后读本地即见
        HongguoLoginDialog.show(requireContext(), repository) {
            repository.syncAfterLogin()
            // 登录提交不随弹窗取消:关窗后才完成时,本页视图可能已销毁
            if (_binding != null) refreshLoginState()
        }
    }

    private fun setupLanes() {
        lanes.clear()
        fun newAdapter(isHistory: Boolean = false) = HongguoDramaAdapter(
            onItemClick = { item, _ ->
                // 预约 lane 传 hint：未开播剧详情 404 时保留剧名/封面+「即将上线」
                HongguoDetailDialog.show(requireContext(), repository, item.seriesId, item.score, item)
            },
            onItemLongPress = { item, position ->
                HongguoCardMenuDialog.show(
                    context = requireContext(),
                    repository = repository,
                    item = item,
                    showDeleteHistory = isHistory,
                    onHistoryDeleted = if (isHistory) {
                        { onHistoryLaneItemDeleted(item.seriesId, position) }
                    } else {
                        null
                    }
                )
            },
            // 横向单行卡根默认 MATCH_PARENT 会撑满整屏宽，必须给定实际像素（Fragment 属性初始化无 resources，走方法内）
            itemWidthPx = standardCardWidthPx()
        )
        lanes += Lane(binding.laneSubscribe, newAdapter(), HongguoShelfPage.Source.SUBSCRIBE, true)
        lanes += Lane(binding.laneFavorite, newAdapter(), HongguoShelfPage.Source.FAVORITE, true)
        lanes += Lane(binding.laneHistory, newAdapter(isHistory = true), HongguoShelfPage.Source.HISTORY, false)
        lanes[0].cell.textLaneTitle.setText(R.string.hongguo_my_subscribe)
        lanes[1].cell.textLaneTitle.setText(R.string.hongguo_tab_favorite)
        lanes[2].cell.textLaneTitle.setText(R.string.history)
        val laneSpacing = resources.getDimensionPixelSize(R.dimen.px16)
        lanes.forEach { lane ->
            lane.cell.rvLane.layoutManager =
                LinearLayoutManager(requireContext(), RecyclerView.HORIZONTAL, false)
            lane.cell.rvLane.adapter = lane.adapter
            lane.cell.rvLane.itemAnimator = null
            lane.cell.rvLane.addItemDecoration(
                LinearSpacingItemDecoration(laneSpacing, orientation = LinearSpacingItemDecoration.HORIZONTAL)
            )
        }
    }

    /**
     * 与 feed/货架网格标准卡同宽（dip，随分辨率档与用户列数偏好自适应）：
     * 屏宽扣 feed 网格 RV 左右 padding(px20×2) 与列间距(px16×(span-1)) 后按列均分。
     */
    private fun standardCardWidthPx(): Int {
        val span = resources.adaptiveSpanCount(base = 6, wide = 12)
        val spacing = resources.getDimensionPixelSize(R.dimen.px16)
        val gridPadding = resources.getDimensionPixelSize(R.dimen.px20) * 2
        return (resources.displayMetrics.widthPixels - gridPadding - spacing * (span - 1)) / span
    }

    private fun refreshLoginState() {
        // 服务端已判定登录态过期：按未登录显示并提示重登（票据保留，重新登录即覆盖）
        val expired = repository.account.isSessionExpired()
        val profile = if (expired) null else repository.account.storedProfile()
        loggedIn = profile != null
        val stats = getString(
            R.string.hongguo_mine_stats,
            repository.favorites().size,
            repository.history().size
        )
        // 两态整页切换：未登录只留居中登录引导（账号行隐藏）；已登录=hero 头部+lane
        binding.rowAccount.isVisible = loggedIn
        binding.emptyGuest.isVisible = !loggedIn
        if (profile != null) {
            binding.textNickname.text = profile.name.ifEmpty { getString(R.string.hongguo_default_nickname) }
            binding.textUid.text = getString(R.string.hongguo_uid_label, profile.uid)
            binding.textStats.text = getString(R.string.hongguo_cloud_sync_on) + " · " + stats
            binding.dotSync.isVisible = true
            binding.groupAccountActions.isVisible = true
            // 启动登录态校验+token 滚动（HGTV H0/g.c() scene=boot 同款）
            lifecycleScope.launch {
                runCatching { withContext(Dispatchers.IO) { repository.sync.bootVerify() } }
                    .onFailure {
                        // 仅登录态过期才刷新（此时 Sync 已打标记）；其它失败保持静默，否则会自我循环
                        if (it is HongguoSync.SyncException &&
                            it.code == "SESSION_EXPIRED" && _binding != null
                        ) refreshLoginState()
                    }
            }
            applyAvatar(profile.avatar.takeIf { it.startsWith("http") })
            fetchSubscribe()
        } else {
            subscribeItems = emptyList()
            // 过期提示复用引导页权益说明位（text_guest_hint）
            if (guestHintOriginal == null) guestHintOriginal = binding.textGuestHint.text
            binding.textGuestHint.text =
                if (expired) getString(R.string.login_expired) else guestHintOriginal ?: binding.textGuestHint.text
        }
        refreshLanes()
    }

    /** 默认图标=圆形衬底+主题色染色；网络头像=清衬底圆裁直显（对齐 B 站头像圆形惯例）。 */
    private fun applyAvatar(url: String?) {
        if (url != null) {
            binding.imageAvatar.background = null
            binding.imageAvatar.setPadding(0, 0, 0, 0)
            binding.imageAvatar.imageTintList = null
            ImageLoader.loadCircle(
                imageView = binding.imageAvatar,
                url = url,
                placeholder = R.drawable.ic_hongguo,
                error = R.drawable.ic_hongguo
            )
        } else {
            binding.imageAvatar.setBackgroundResource(R.drawable.bg_hongguo_avatar)
            val pad = resources.getDimensionPixelSize(R.dimen.px16)
            binding.imageAvatar.setPadding(pad, pad, pad, pad)
            binding.imageAvatar.setImageResource(R.drawable.ic_hongguo)
            binding.imageAvatar.imageTintList = android.content.res.ColorStateList.valueOf(
                com.google.android.material.color.MaterialColors.getColor(
                    binding.imageAvatar, androidx.appcompat.R.attr.colorAccent
                )
            )
        }
    }

    /**
     * 正文 lane 填充：已登录三条恒显示（空 lane=灰字暂无行，App 空态语言）；
     * 未登录云端类隐藏、本机类仅有本机数据时显示，全部为空时显示居中空态。
     */
    private fun refreshLanes() {
        bindLane(
            lanes[0], loggedIn, subscribeItems.map { it.toDramaUi() },
            emptyText = getString(R.string.hongguo_subscribe_empty_guide)
        )
        // 收藏/历史已有独立顶部 tab（六 tab），我的页不重复铺；lane 视图保留作
        // 「红果页显示历史/收藏」开关（三定案②，待第三波设置项）关闭=四 tab 模式的并入位
        bindLane(lanes[1], false, emptyList())
        bindLane(lanes[2], false, emptyList())
        // 卡片 UP 不拦截（isAtTopEdge 只认竖版列表，横向 lane 全 App 统一走框架几何导航：
        // 卡→账号行/顶部 tab，与首页横滑 lane 行为一致）
    }

    private fun bindLane(
        lane: Lane,
        visible: Boolean,
        items: List<DramaUi>,
        /** 空态文案（默认通用「暂无内容」；预约 lane 传引导语）。 */
        emptyText: CharSequence = getString(R.string.hongguo_empty)
    ) {
        lane.cell.root.isVisible = visible
        lane.adapter.clear()
        if (!visible) return
        val empty = items.isEmpty()
        lane.cell.textLaneCount.isVisible = !empty
        lane.cell.textLaneEmpty.isVisible = empty
        lane.cell.textLaneEmpty.text = emptyText
        lane.cell.rvLane.isVisible = !empty
        if (empty) return
        lane.cell.textLaneCount.text = getString(
            if (lane.countInSeries) R.string.hongguo_lane_count_series else R.string.hongguo_shelf_count,
            items.size
        )
        lane.adapter.addData(items)
    }

    /** 历史 lane 长按删除记录后立刻移除该条目，更新数量/空态与顶部统计并保持焦点不丢失。 */
    private fun onHistoryLaneItemDeleted(seriesId: String, deletedPosition: Int) {
        val b = _binding ?: return
        if (!isAdded) return
        val lane = lanes.firstOrNull { it.source == HongguoShelfPage.Source.HISTORY } ?: return
        val remaining = lane.adapter.getItemsSnapshot().filterNot { it.seriesId == seriesId }
        if (remaining.size == lane.adapter.contentCount()) return
        if (loggedIn) {
            val stats = getString(
                R.string.hongguo_mine_stats,
                repository.favorites().size,
                repository.history().size
            )
            b.textStats.text = getString(R.string.hongguo_cloud_sync_on) + " · " + stats
        }
        lane.adapter.setDataDeduplicated(remaining) {
            if (_binding == null || !isAdded) return@setDataDeduplicated
            val count = lane.adapter.contentCount()
            val empty = count == 0
            lane.cell.textLaneCount.isVisible = !empty
            lane.cell.textLaneEmpty.isVisible = empty
            lane.cell.rvLane.isVisible = !empty
            if (!empty) {
                lane.cell.textLaneCount.text = getString(
                    if (lane.countInSeries) R.string.hongguo_lane_count_series else R.string.hongguo_shelf_count,
                    count
                )
            }
            if (!lane.cell.rvLane.isInTouchMode) {
                if (empty) {
                    // 删完记录 lane 空了：落账号行（原「更多」钮已删）
                    binding.buttonLogout.requestFocus() || binding.buttonClear.requestFocus()
                } else {
                    val targetPos = (if (deletedPosition >= 0) deletedPosition else 0)
                        .coerceIn(0, count - 1)
                    lane.cell.rvLane.post {
                        if (_binding == null || !isAdded) return@post
                        lane.cell.rvLane.findViewHolderForAdapterPosition(targetPos)
                            ?.itemView?.requestFocus()
                    }
                }
            }
        }
    }

    /** 我的预约 lane（登录态，云端异步拉取；只刷新本 lane，避免整场刷新闪动 lane 卡焦点）。 */
    private fun fetchSubscribe() {
        lifecycleScope.launch {
            subscribeItems = try {
                withContext(Dispatchers.IO) { repository.subscribeAll() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (_binding == null) return@launch
                emptyList()
            }
            if (_binding == null || !loggedIn) return@launch
            bindLane(
                lanes[0], true, subscribeItems.map { it.toDramaUi() },
                emptyText = getString(R.string.hongguo_subscribe_empty_guide)
            )
        }
    }

    // ---- 卡片数据映射（与 HongguoShelfPage 同口径） ----

    private fun HongguoSync.SubscribeItem.toDramaUi(): DramaUi = DramaUi(
        seriesId = seriesId,
        title = title,
        cover = cover,
        // 官方同款：已上线卡下行=分类标签（「玄幻 · 玄幻仙侠」，接口自带不补请求）；
        // 待上线卡=官方上线文案（「11月15日上线」）优先，退本地时间拼装/待定
        subtitle = if (isOnline) {
            tags.joinToString(" · ").ifEmpty { getString(R.string.hongguo_subscribe_online) }
        } else {
            onlineText.ifEmpty {
                if (onlineTimeSec > 0)
                    getString(R.string.hongguo_subscribe_online_at, formatOnlineTime(onlineTimeSec))
                else
                    getString(R.string.hongguo_subscribe_pending)
            }
        },
        // 封面右下「共 N 集」（与 HongguoShelfPage 同口径）
        episodeCount = episodeCount,
        statusTag = statusTag.ifEmpty { if (contentType.isNotEmpty()) formLabelOf(requireContext(), contentType) else "" }
    )

    private fun formatOnlineTime(sec: Long): String {
        val fmt = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA)
        return fmt.format(java.util.Date(sec * 1000))
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        fun newInstance(): HongguoMinePage = HongguoMinePage()
    }
}
