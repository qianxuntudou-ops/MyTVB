package com.mytvb.feature.hongguo

import android.content.Context
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.mytvb.R
import com.mytvb.core.common.log.VideoCardPerfLogger
import com.mytvb.core.ui.base.BaseVideoAdapter
import com.mytvb.core.ui.base.BaseVideoViewHolder
import com.mytvb.core.ui.base.adaptiveSpanCount
import com.mytvb.core.ui.focus.VideoCardFocusHelper
import com.mytvb.core.ui.image.ImageLoader
import com.mytvb.core.ui.video.VideoCardCoverRatio
import com.mytvb.core.ui.video.VideoCardViews
import com.mytvb.core.ui.video.VideoLightCardFactory
import com.mytvb.feature.hongguo.net.HongguoClient
import com.mytvb.feature.hongguo.net.HongguoCoverUrl
import com.mytvb.ui.adapter.VideoAdapter

/** 红果卡片统一 UI 模型：feed/搜索/历史/收藏/榜单各自映射成它，渲染全走 [HongguoDramaAdapter]。 */
data class DramaUi(
    val seriesId: String,
    val title: String,
    val cover: String,
    /** 副标题行（owner 位）：如「8.6 · 共80集 · 热度5216万」「看到3/80集」、榜单「玄幻 · 3D · 玄幻仙侠」。 */
    val subtitle: String = "",
    /** 封面观看进度（0-100），>0 时画进度条。 */
    val progressPercent: Int = 0,
    /** 榜单排名（>0 时左上纯数字徽章：前三名★+金银铜，第 4 起主题色）；无排名时左上显示 [statusTag]。 */
    val rank: Int = 0,
    /** 状态标签（爆剧/新剧…），rank=0 时占左上；rank>0 时仅「新剧」保留在右上（上新提示）。 */
    val statusTag: String = "",
    /** 封面底部左侧热度（如「965万」，压渐变白字）。 */
    val heatText: String = "",
    /** 封面底部右侧「共 N 集」。 */
    val episodeCount: Int = 0,
    /** 右上季数标签（如「第 1 季」，多季剧才有）。 */
    val seasonText: String = "",
    /** 评分原文（列表接口下发，详情 SSR 不下发）：详情弹窗头部评分用入口值兜底。 */
    val score: String = ""
)

/** 内容形态标签（官方右上角标口径）：1004=漫剧；AI 剧 content_type 值待日志实证后补；
 *  其余（1/7/空）=真人短剧。历史/收藏/预约无状态标时占右上。 */
fun formLabelOf(context: Context, contentType: String): String = when (contentType) {
    "1004" -> context.getString(R.string.hongguo_form_comic)
    else -> context.getString(R.string.hongguo_form_real)
}

/** [HongguoClient.Drama] → 卡片 UI 模型（各列表页与长按菜单弹窗共用）。
 *  副标题=评分/集数（热度与集数画在封面底部行，2026-11-14 官方对齐）；分类行由分类页覆写。 */
fun HongguoClient.Drama.toDramaUi(context: Context): DramaUi = DramaUi(
    seriesId = seriesId,
    title = title,
    cover = cover,
    subtitle = listOf(
        score.takeIf { it.isNotBlank() },
        if (episodeCount > 0) context.getString(R.string.hongguo_episode_count, episodeCount) else null
    ).filterNotNull().joinToString(" · "),
    // 底部行热度：官方 sub_title_list 现成值（normalizeDrama 解析）缺省退 play_cnt 换算
    heatText = heatText.ifEmpty { if (playCount > 0) context.getString(R.string.hongguo_heat_wan, playCount / 10000) else "" },
    episodeCount = episodeCount,
    statusTag = statusTag.ifEmpty { statusTags.firstOrNull().orEmpty() },
    // 季数标题前缀：官方 sub_title_list「第N季」优先，缺省 seasonIndex 生成
    // （官方对第 1 季也下发，不做 N≥2 过滤）
    seasonText = seasonText.ifEmpty {
        if (multiSeason && seasonIndex > 0) context.getString(R.string.hongguo_season_format, seasonIndex) else ""
    }
)

/**
 * 红果剧卡片（复用全 App 统一 B 站卡片，2026-11-10 从自绘 cell_hongguo_drama 迁移）。
 *
 * 红果短剧封面是竖版海报（源图 700×1000），封面走 [VideoCardCoverRatio.POSTER_4_5]
 * （centerCrop 裁上下少许，与 CCTV 片库竖版同款）；16:9 横版会把海报主体裁没。
 * 文字层：标题单行（焦点长标题滚动由卡片工厂自带）+ 副标题行（无头像）。
 */
class HongguoDramaAdapter(
    /** position 供页面记录来源卡片（播放器返回后焦点恢复兜底）。 */
    private val onItemClick: (DramaUi, Int) -> Unit,
    /** 长按（遥控 OK 或触摸长按）弹出卡片菜单；null=宿主页面未接长按。 */
    private val onItemLongPress: ((DramaUi, Int) -> Unit)? = null,
    /** 固定卡宽（px）：网格页留空由 LayoutManager 均分；货架页横滑单行必须给定（卡根默认 MATCH_PARENT，横向列表会撑满整屏宽）。 */
    private val itemWidthPx: Int? = null
) : BaseVideoAdapter<DramaUi, HongguoDramaAdapter.ViewHolder>() {

    override fun itemKey(item: DramaUi): String = item.seriesId

    init {
        // 触底加载由页面滚动/焦点判定驱动，不用 BaseAdapter 的 footer cell
        setShowLoadMore(false)
    }

    /** 卡片顶行再往上时的落点（回红果 tab 栏）。 */
    fun bindTopEdgeUp(callback: () -> Boolean) {
        onTopEdgeUp = callback
    }

    /** 焦点落到卡片时的回调（TvListFocusController 记锚点/触发触底加载）。 */
    fun setOnItemFocusListeners(
        onFocused: (Int) -> Unit,
        onFocusedWithView: (View, Int) -> Unit
    ) {
        onItemFocused = onFocused
        onItemFocusedWithView = onFocusedWithView
    }

    override fun onCreateContentViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val views = VideoCardPerfLogger.measureInflate("HongguoDramaAdapter.light") {
            VideoLightCardFactory.create(
                parent = parent,
                source = "HongguoDramaAdapter.light",
                coverRatio = VideoCardCoverRatio.POSTER_4_5,
                // 竖版高卡渐变带按封面高 22%（纯黑基准调试定档）：刚好罩住热度/集数
                // 文字行+少许余量，三色 scrim 顶部全透明不压海报主体
                coverMetaGradientRatio = 0.22f
            )
        }
        itemWidthPx?.let { width ->
            views.root.layoutParams = ViewGroup.LayoutParams(
                width, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        return ViewHolder(views)
    }

    override fun onBindContentViewHolder(holder: ViewHolder, position: Int) {
        getItem(position)?.let(holder::bind)
    }

    inner class ViewHolder(
        private val views: VideoCardViews
    ) : BaseVideoViewHolder(views.root) {

        private var currentItem: DramaUi? = null

        /** 遥控 OK 长按检测（与 VideoAdapter.VideoViewHolder 同款：经 bindSidebarExit 尾部透传收非边缘键）。 */
        private val keyListener = View.OnKeyListener { _, keyCode, event ->
            if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_CENTER ||
                keyCode == android.view.KeyEvent.KEYCODE_ENTER
            ) {
                when (event.action) {
                    android.view.KeyEvent.ACTION_DOWN -> {
                        if (event.repeatCount == 0) startLongPress()
                    }
                    android.view.KeyEvent.ACTION_UP -> cancelLongPress()
                }
                false
            } else {
                false
            }
        }

        override fun showCardMenu() {
            cancelLongPress()
            val item = currentItem ?: return
            val position = bindingAdapterPosition
            onItemLongPress?.invoke(item, position)
        }

        init {
            views.imageView.clipToOutline = true
            views.imageView.outlineProvider =
                VideoAdapter.VideoViewHolder.coverOutlineProviderFor(views.imageView.resources)
            views.root.setOnClickListener {
                // 长按已触发时吞掉紧随的点击（VideoAdapter 同款）
                if (longPressTriggered) {
                    longPressTriggered = false
                    return@setOnClickListener
                }
                val position = bindingAdapterPosition
                if (position != RecyclerView.NO_POSITION) {
                    getItem(position)?.let { onItemClick(it, position) }
                }
            }
            @android.annotation.SuppressLint("ClickableViewAccessibility")
            views.root.setOnTouchListener { _, event ->
                when (event.action) {
                    android.view.MotionEvent.ACTION_DOWN -> startLongPress()
                    android.view.MotionEvent.ACTION_UP,
                    android.view.MotionEvent.ACTION_CANCEL -> cancelLongPress()
                }
                false
            }
            views.root.onFocusChangeListener = View.OnFocusChangeListener { view, hasFocus ->
                if (!hasFocus) return@OnFocusChangeListener
                val position = bindingAdapterPosition
                if (position == RecyclerView.NO_POSITION) return@OnFocusChangeListener
                onItemFocused?.invoke(position)
                onItemFocusedWithView?.invoke(view, position)
            }
            VideoCardFocusHelper.bindSidebarExit(
                view = views.root,
                onTopEdgeUp = { onTopEdgeUp?.invoke() == true },
                chainedListener = keyListener
            )
        }

        fun bind(item: DramaUi) {
            currentItem = item
            // 季数进标题前缀（[第N季]名字，2026-11-14 用户定案），右上角让位状态标；
            // 标题自带同款季数尾缀（「凡人百世书第九季」）时去尾防重复
            val displayTitle = if (item.seasonText.isNotEmpty()) {
                "[${item.seasonText}]${item.title.removeSuffix(item.seasonText)}"
            } else {
                item.title
            }
            // 标题区恒占两行高（onMeasure 按 titleLines 推导），短标题不塌行高、网格行高一致；
            // 超两行聚焦时走 VideoCardTextLayerView 首尾相接循环滚动
            views.textLayer.setTitle(displayTitle, lines = 2)
            views.textLayer.setOwner(
                ownerText = item.subtitle,
                showAvatar = false,
                show = true
            )
            views.textLayer.clearHistoryTrailing()
            if (item.progressPercent > 0) {
                views.progressBar.max = 100
                views.progressBar.progress = item.progressPercent.coerceAtMost(100)
                views.progressBar.visibility = View.VISIBLE
            } else {
                views.progressBar.visibility = View.GONE
            }
            val hasCoverMeta = item.rank > 0 || item.statusTag.isNotBlank() ||
                item.heatText.isNotBlank() || item.episodeCount > 0
            if (hasCoverMeta) {
                // 槽位口径（2026-11-14 官方截图对齐）：左上=榜单名次（金银铜/主题色），
                // 右上=状态标（爆剧蓝 #4C6DF7 / 新剧绿 #00AE83 官方单色近似），
                // 底部左火焰热度右集数。季数不再占角标（进标题前缀）。
                val ctx = views.root.context
                val accent = com.google.android.material.color.MaterialColors.getColor(
                    views.root, androidx.appcompat.R.attr.colorAccent
                )
                val gold = androidx.core.content.ContextCompat.getColor(ctx, R.color.hongguo_rank_gold)
                val silver = androidx.core.content.ContextCompat.getColor(ctx, R.color.hongguo_rank_silver)
                val bronze = androidx.core.content.ContextCompat.getColor(ctx, R.color.hongguo_rank_bronze)
                    val (leftText, leftColor, leftTextColor) = if (item.rank > 0) {
                        when (item.rank) {
                            1 -> Triple("★1", gold, androidx.core.content.ContextCompat.getColor(ctx, R.color.hongguo_badge_text_gold))
                            2 -> Triple("★2", silver, androidx.core.content.ContextCompat.getColor(ctx, R.color.hongguo_badge_text_silver))
                            3 -> Triple("★3", bronze, androidx.core.content.ContextCompat.getColor(ctx, R.color.hongguo_badge_text_bronze))
                            // 第 4 名起主题色实底白字（对齐主钮白字惯例；深字对比不足已废弃）
                            else -> Triple(item.rank.toString(), accent, android.graphics.Color.WHITE)
                        }
                    } else {
                    Triple("", 0x66000000.toInt(), android.graphics.Color.WHITE)
                }
                views.coverMetaOverlay.visibility = View.VISIBLE
                views.coverMetaOverlay.bind(
                    playCountText = item.heatText,
                    showPlayCount = item.heatText.isNotBlank(),
                    useHeatIcon = true,
                    showDanmakuCount = false,
                    showInteractionBadge = false,
                    showChargeBadge = false,
                    durationText = if (item.episodeCount > 0) ctx.getString(R.string.hongguo_episodes_short, item.episodeCount) else "",
                    rankBadgeText = leftText,
                    rankBadgeColor = leftColor,
                    rankBadgeTextColor = leftTextColor,
                    seasonBadgeText = "",
                    seasonBadgeColor = 0x66000000.toInt(),
                    statusBadgeText = item.statusTag,
                    statusBadgeColor = when (item.statusTag) {
                        // 官方渐变 #FF6868/#4C6DF7/#EFB662 的单色近似取主色蓝
                        "爆剧" -> 0xFF4C6DF7.toInt()
                        // 官方 tag_info bg_color 实值
                        "新剧" -> 0xFF00AE83.toInt()
                        // 官方白底红字（tag_info bg_color=null 自带 icon 体系）
                        "红果首发" -> 0xFFFFFFFF.toInt()
                        // 形态标签（AI剧/漫剧/真人剧）：半透明黑底白字，不与状态标抢视觉
                        // （formLabelOf 已本地化，匹配跟随 getString；服务端 tag 仍按中文字面匹配）
                        ctx.getString(R.string.hongguo_form_comic),
                        ctx.getString(R.string.hongguo_form_real),
                        ctx.getString(R.string.hongguo_form_ai) -> 0x99000000.toInt()
                        // 预约「预告」标：官方 tag_info bg_color 实值金
                        "预告" -> 0xFFD7A461.toInt()
                        else -> 0xFF6A5AE0.toInt()
                    },
                    statusBadgeTextColor = if (item.statusTag == "红果首发")
                        0xFFE53935.toInt() else android.graphics.Color.WHITE
                )
            } else {
                views.coverMetaOverlay.visibility = View.GONE
            }
            views.imageView.clearColorFilter()
            // 竖版剧海报用 series 通道：自带 px15 圆角 outline 裁剪（load 无圆角参数）
            // 红果图床非 hdslb 域，loadSeriesCover 不加质量后缀——显示尺寸档在 URL 侧收口
            // cardCoverWidthPx 返回值即档位宽（240/480/640），640 档需显式传解码上限：
            // 原图 640×914 最长边超 720 兜底会被降采样到 320×457，大卡上放大发糊
            val coverWidth = cardCoverWidthPx(views.imageView)
            ImageLoader.loadSeriesCover(
                imageView = views.imageView,
                url = HongguoCoverUrl.rewrite(item.cover, coverWidth),
                placeholder = R.drawable.default_video,
                error = R.drawable.default_video,
                priority = ImageLoader.Priority.VISIBLE_HIGH,
                decodeMaxSide = HongguoCoverUrl.decodeMaxSide(coverWidth)
            )
        }
    }

    /**
     * 按卡片实际显示宽选封面申请档（byteimg shrink 只缩不放，小卡大图纯占内存：
     * heap dump 实证首页 FlatVideoLightCardLayout 常驻 11 张 640×914 ≈2.2MB/张，
     * 而常规 6 列卡仅约 110×137px）。档位固定利于 LRU 缓存复用：
     * ≤220px→240（720 屏 6 列 / 1080p 12 列）、≤440px→480（特大卡片档）、其余 640。
     * 卡宽估算：横滑 lane 由 [itemWidthPx] 给定；网格页全部宿主同口径
     * adaptiveSpanCount(6,12)，按屏幕宽/列数推（bind 时 view 尚未 layout）。
     */
    private fun cardCoverWidthPx(view: View): Int {
        val shown = itemWidthPx
            ?: view.width.takeIf { it > 0 }
            ?: view.resources.displayMetrics.widthPixels /
                view.resources.adaptiveSpanCount(base = 6, wide = 12)
        return when {
            shown <= 220 -> 240
            shown <= 440 -> 480
            else -> HongguoCoverUrl.DEFAULT_WIDTH
        }
    }
}
