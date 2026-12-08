package com.mytvb.feature.player.comment

import com.mytvb.core.ui.video.resolveThemedTextColor

import android.graphics.drawable.GradientDrawable
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.mytvb.R
import com.mytvb.core.common.format.NumberUtils
import com.mytvb.core.common.log.AppLog
import com.mytvb.core.common.time.TimeUtils
import com.mytvb.core.ui.image.ImageLoader
import com.mytvb.databinding.ItemCommentBinding
import com.mytvb.databinding.ItemCommentSectionBinding

/**
 * 评论面板列表 Adapter（根评论与楼中楼共用）。语义对齐
 * blbl.cat3399.feature.video.comment.VideoCommentsAdapter：
 * stableIds 按 key、长评展开/收起（运行时判 ellipsis 后提示"展开"、展开后提示"收起"，触摸点文字收起、焦点模式无图无楼时整卡 OK 收起）、
 * 回复预览用户名高亮 + 大表情、图片缩略图、笔记图片异步补载、
 * 焦点 OK 与触摸点击分流（遥控 OK：带图=开图/无图有楼=进楼中楼；触摸：长按=进楼中楼（与
 * "长按查看全部"文案一致）、图片子 view 触摸开图）。
 *
 * 焦点交互按 MyBLBL 合集列表惯例：第一项按"上"回 [onTopEdge]
 * （根列表=排序 tab），最后一项按"下"消费防飞出；[onItemFocused]
 * 是触底加载的挂点之一（焦点滚动不产生 dy 的场景）。
 */
internal class VideoCommentsAdapter(
    private val expandedRpids: MutableSet<Long>,
    private val onClick: (VideoCommentItem) -> Unit,
    private val onTouchClick: (VideoCommentItem) -> Unit = {},
    private val onPictureClick: (VideoCommentItem, Int) -> Unit,
    private val onLongClick: (VideoCommentItem) -> Boolean = { false },
    private val onItemFocused: () -> Unit = {},
    private val onTopEdge: () -> Unit = {},
    // 触摸点击评论内视频链接（issue#183）→ 面板弹确认弹窗
    private val onVideoLinkClick: (VideoCommentItem) -> Unit = {},
    // 触摸点击点赞按钮（图标/数字）→ 点赞/取消（issue#183 验收反馈）
    private val onLikeClick: (VideoCommentItem) -> Unit = {},
    // true=楼中楼面板：主评论正文恒展开、不出"展开/收起"（点进详情就是要看全文）
    private val expandMessageFully: Boolean = false,
    // 第一项判定（按"上"回排序 tab 的触发条件）：面板=列表第 0 项；
    // 详情页复用 Vh 时列表位置恒>0，注入"主列表上一行是排序行"的判定
    private val isTopEdgeItem: (RecyclerView.ViewHolder) -> Boolean = { it.bindingAdapterPosition == 0 },
    // 最后一项判定（按"下"消费防飞出）：详情页复用 Vh 时 bindingAdapter 恒 null
    // （内层 holder 未被主列表 attach），同样注入主列表位置判定
    private val isBottomEdgeItem: (RecyclerView.ViewHolder) -> Boolean = { holder ->
        val count = holder.bindingAdapter?.itemCount ?: -1
        count > 0 && holder.bindingAdapterPosition == count - 1
    },
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    private val items = ArrayList<VideoCommentItem>()
    private val requestedNotePictures = HashSet<Long>()

    init {
        setHasStableIds(true)
    }

    fun invalidateSizing() {
        if (itemCount <= 0) return
        notifyItemRangeChanged(0, itemCount)
    }

    /** 按位置取条目（评论面板菜单键读焦点条目的 mid 弹用户卡用）。 */
    fun itemAt(position: Int): VideoCommentItem? = items.getOrNull(position)

    /** 按 rpid 取当前数据：点赞/弹窗即读取最新态（原地刷新后 bind 快照已过期）。 */
    fun itemByRpid(rpid: Long): VideoCommentItem? = items.firstOrNull { it.rpid == rpid }

    fun setItems(list: List<VideoCommentItem>) {
        items.clear()
        items.addAll(list)
        requestedNotePictures.clear()
        notifyDataSetChanged()
    }

    fun appendItems(list: List<VideoCommentItem>) {
        if (list.isEmpty()) return
        val start = items.size
        items.addAll(list)
        notifyItemRangeInserted(start, list.size)
    }

    fun updatePictures(rpid: Long, pictures: List<VideoCommentPicture>) {
        if (pictures.isEmpty()) return
        val idx = items.indexOfFirst { it.rpid == rpid }
        if (idx !in items.indices) return
        val current = items[idx]
        if (current.pictures == pictures) return
        items[idx] = current.copy(pictures = pictures)
        notifyItemChanged(idx)
    }

    /** 菜单键点赞/取消后回写本地状态：likeCount±1 + 已赞标记翻转（issue#179 验收反馈）。 */
    fun updateLikeState(rpid: Long, liked: Boolean) {
        val idx = items.indexOfFirst { it.rpid == rpid }
        if (idx !in items.indices) return
        val current = items[idx]
        if (current.myLiked == liked) return
        val updated = current.copy(
            myLiked = liked,
            likeCount = (current.likeCount + if (liked) 1L else -1L).coerceAtLeast(0L),
        )
        items[idx] = updated
        // 只原地刷新该条可见 holder 的点赞行，不打 notifyItemChanged：重绑会 detach/attach
        // 整条 item，肉眼表现为点赞图标闪一下消失（issue#183 验收反馈）；未可见项由复用时的 bind 兜底
        val holder = attachedList?.findViewHolderForAdapterPosition(idx) as? Vh ?: return
        holder.bindLikeState(updated)
    }

    private var attachedList: RecyclerView? = null

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        attachedList = recyclerView
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        if (attachedList === recyclerView) attachedList = null
    }

    override fun getItemCount(): Int = items.size

    override fun getItemId(position: Int): Long = items[position].key.hashCode().toLong()

    override fun getItemViewType(position: Int): Int =
        if (items[position].threadSectionTitle != null) TYPE_SECTION else TYPE_ITEM

    fun isSectionAt(position: Int): Boolean =
        items.getOrNull(position)?.threadSectionTitle != null

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        if (viewType == TYPE_SECTION) {
            val binding = ItemCommentSectionBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
            return SectionVh(binding.root, binding.tvSectionTitle)
        }
        val binding = ItemCommentBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return Vh(
            binding = binding,
            onTopEdge = onTopEdge,
            itemAtPosition = { items.getOrNull(it) },
            isTopEdgeItem = isTopEdgeItem,
            isBottomEdgeItem = isBottomEdgeItem,
        )
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val item = items[position]
        if (item.threadSectionTitle != null) {
            val sectionHolder = holder as? SectionVh ?: return
            sectionHolder.text.text = item.threadSectionTitle
            return
        }
        maybeRequestNotePictures(item)
        (holder as Vh).bind(
            item = item,
            isExpanded = expandMessageFully || expandedRpids.contains(item.rpid),
            expandFully = expandMessageFully,
            onToggleExpand = { rpid ->
                // toggle：remove 成功=原本展开→收起，否则补 add=展开
                if (!expandedRpids.remove(rpid)) expandedRpids.add(rpid)
                val pos =
                    holder.bindingAdapterPosition
                        .takeIf { it != RecyclerView.NO_POSITION }
                        ?: position
                notifyItemChanged(pos)
            },
            onClick = onClick,
            onTouchClick = onTouchClick,
            onPictureClick = onPictureClick,
            onLongClick = onLongClick,
            onItemFocused = onItemFocused,
            onVideoLinkClick = onVideoLinkClick,
            onLikeClick = onLikeClick,
        )
    }

    private fun maybeRequestNotePictures(item: VideoCommentItem) {
        if (item.pictures.isNotEmpty()) return
        if (item.noteCvid <= 0L) return
        if (!requestedNotePictures.add(item.rpid)) return
        CommentNoteImageRepository.load(item.noteCvid) { images ->
            updatePictures(
                item.rpid,
                images.map { img ->
                    VideoCommentPicture(url = img.url, width = img.width, height = img.height)
                },
            )
        }
    }

    private companion object {
        private const val TYPE_ITEM = 0
        private const val TYPE_SECTION = 1

        /** 评论头像挂件显示 px80 外框，解码上限 = 80×2（px，仅降采样保透明）。 */
        private const val COMMENT_PENDANT_DECODE_MAX_SIDE = 160

        /** 粉丝团徽显示 px24；取显示×4（96）避开 2 的幂降采样把 400px 原图砍到 25px 的坑。 */
        private const val FAN_MEDAL_DECODE_MAX_SIDE = 96
    }

    /** 楼中楼小节行（粗分隔线 + "相关回复共N条"），不可聚焦不可点击，焦点自动跳过。 */
    class SectionVh(root: View, val text: TextView) : RecyclerView.ViewHolder(root)

    class Vh(
        private val binding: ItemCommentBinding,
        private val onTopEdge: () -> Unit,
        /** 按 adapter 位置取当前数据（点赞监听不能捕获 bind 时的 item：原地刷新后它就过期了）。 */
        private val itemAtPosition: (Int) -> VideoCommentItem? = { null },
        /** 菜单键回调：详情页评论列表用它（无 Dialog 顶层分发）；评论面板由 Dialog 自行处理，默认空。 */
        private val onMenuKey: (VideoCommentItem) -> Unit = {},
        private val isTopEdgeItem: (RecyclerView.ViewHolder) -> Boolean = { it.bindingAdapterPosition == 0 },
        private val isBottomEdgeItem: (RecyclerView.ViewHolder) -> Boolean = { holder ->
            val count = holder.bindingAdapter?.itemCount ?: -1
            count > 0 && holder.bindingAdapterPosition == count - 1
        },
    ) : RecyclerView.ViewHolder(binding.root) {
        private var boundRpid: Long = 0L
        /** bind 时的 item 快照：外部列表（详情页）未提供位置反查时用它兜底。 */
        private var boundItem: VideoCommentItem? = null
        private var rootClickFromTouch = false

        init {
            // 焦点模式边缘导航（对齐合集列表惯例）：第一项按"上"交由面板回排序 tab，
            // 最后一项按"下"消费防焦点飞出，纵向列表内左右键消费。
            // 注意必须在 ACTION_DOWN 拦截：一次"上"键的 ACTION_UP 会派发给移入的新焦点，
            // 若在 UP 拦截，焦点从第二项移入第一项时就会被误判为"第一项按上"而弹去 tab。
            binding.clickView.setOnKeyListener { _, keyCode, event ->
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        if (event.action == KeyEvent.ACTION_DOWN && isTopEdgeItem(this)) {
                            onTopEdge()
                            true
                        } else {
                            false
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (event.action == KeyEvent.ACTION_DOWN) {
                            if (isBottomEdgeItem(this)) {
                                true
                            } else {
                                false
                            }
                        } else {
                            false
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> true
                    KeyEvent.KEYCODE_MENU -> {
                        if (event.action == KeyEvent.ACTION_DOWN) {
                            val pos = bindingAdapterPosition
                            val latest =
                                if (pos != RecyclerView.NO_POSITION) itemAtPosition(pos) else null
                            val target = latest ?: boundItem
                            if (target != null) {
                                onMenuKey(target)
                                true
                            } else {
                                false
                            }
                        } else {
                            true
                        }
                    }
                    else -> false
                }
            }
        }

        /** 点赞行渲染（bind 与点赞原地刷新共用）：常显图标，已赞时图标数字染品牌粉。 */
        fun bindLikeState(item: VideoCommentItem) {
            val ctx = itemView.context
            binding.ivLike.visibility = View.VISIBLE
            binding.tvLike.text = if (item.likeCount > 0L) NumberUtils.formatCount(ctx, item.likeCount) else ""
            binding.tvLike.visibility = if (item.likeCount > 0L) View.VISIBLE else View.GONE
            if (item.myLiked) {
                val likedColor = ContextCompat.getColor(ctx, R.color.biliPink)
                binding.ivLike.setColorFilter(likedColor)
                binding.tvLike.setTextColor(likedColor)
            } else {
                // 复用残留：清掉上一条已赞的粉 tint，回布局默认色（color selector：按下变粉、常态主文字色）
                binding.ivLike.clearColorFilter()
                val normalColors = ContextCompat.getColorStateList(ctx, R.color.comment_like_text_color)
                if (normalColors != null) {
                    binding.tvLike.setTextColor(normalColors)
                } else {
                    binding.tvLike.setTextColor(
                        resolveThemedTextColor(ctx, android.R.attr.textColorPrimary, 0xFFEEEEEE.toInt())
                    )
                }
            }
        }

        fun bind(
            item: VideoCommentItem,
            isExpanded: Boolean,
            expandFully: Boolean,
            onToggleExpand: (Long) -> Unit,
            onClick: (VideoCommentItem) -> Unit,
            onTouchClick: (VideoCommentItem) -> Unit,
            onPictureClick: (VideoCommentItem, Int) -> Unit,
            onLongClick: (VideoCommentItem) -> Boolean,
            onItemFocused: () -> Unit,
            onVideoLinkClick: (VideoCommentItem) -> Unit = {},
            onLikeClick: (VideoCommentItem) -> Unit = {},
        ) {
            boundRpid = item.rpid
            boundItem = item
            rootClickFromTouch = false
            val ctx = binding.root.context
            val previewUserColor = ContextCompat.getColor(ctx, R.color.biliBlue)

            binding.tvUser.text = item.userName.ifBlank { "-" }
            bindLevelTag(item.userLevel, item.isSeniorMember)
            binding.tvUpBadge.visibility = if (item.isUp) View.VISIBLE else View.GONE
            // 官方样式"刚刚 广东"：时间后接 IP 属地（同字号同色），无属地时只显示时间
            val timeText = TimeUtils.formatRelativeTime(ctx, item.ctimeSec)
            binding.tvTime.text =
                item.ipLocation?.let { "$timeText $it" } ?: timeText
            // 点赞行常显（issue#183 验收反馈：0 赞评论也要能点）：图标恒显、数字为 0 时留空
            bindLikeState(item)
            binding.viewLike.setOnClickListener {
                val pos = bindingAdapterPosition
                val latest = if (pos != RecyclerView.NO_POSITION) itemAtPosition(pos) else null
                (latest ?: item).let(onLikeClick)
            }
            binding.tvMessage.maxLines = if (isExpanded) Int.MAX_VALUE else 6
            val blankFallback = if (item.pictures.isNotEmpty() || item.noteCvid > 0L) "" else "-"
            // 正文里的视频链接 url 换成中文标题显示（issue#183，对齐官方渲染），再走向表情渲染
            val displayMessage = commentMessageWithLinkTitles(item.message, item.videoLinks)
            CommentEmoteSpannable.setText(binding.tvMessage, displayMessage, item.emotes, blankFallback = blankFallback)
            // 带视频链接的评论（issue#183）：整条正文染链接蓝（官方同款展示），触摸点击弹确认弹窗；
            // 遥控无指针，蓝字同时告知此条可按菜单键直接跳转
            if (item.videoLinks.isNotEmpty()) {
                binding.tvMessage.setTextColor(ContextCompat.getColor(ctx, R.color.biliBlue))
                binding.tvMessage.setOnClickListener {
                    val pos = bindingAdapterPosition
                    val latest = if (pos != RecyclerView.NO_POSITION) itemAtPosition(pos) else null
                    (latest ?: item).let(onVideoLinkClick)
                }
            } else {
                // 复用还原：上一条已赞/链接态的染色清回默认
                binding.tvMessage.setTextColor(
                    resolveThemedTextColor(ctx, android.R.attr.textColorPrimary, 0xFFEEEEEE.toInt())
                )
                binding.tvMessage.setOnClickListener(null)
                binding.tvMessage.isClickable = false
            }
            // 置顶（官方：粉描边胶囊，正文行首）、笔记（note_cvid>0：灰底标签）
            if (item.isTop) {
                CommentNoteTag.prependTop(binding.tvMessage)
            }
            if (item.noteCvid > 0L) {
                CommentNoteTag.prepend(binding.tvMessage)
            }
            // 官方楼中楼规范：@用户名 用蓝色链接色高亮
            highlightMentions(binding.tvMessage, previewUserColor)
            updateExpandHint(itemRpid = item.rpid, isExpanded = isExpanded, expandFully = expandFully)
            bindPictures(item, onPictureClick)

            run {
                val previews = item.replyPreviews.take(2)
                // 链接行在框内：无预览但可开楼中楼时，框内只留"查看全部回复"一行
                val showReplyLink = item.canOpenThread && item.replyCount > 0
                binding.rowReplyPreview.visibility =
                    if (previews.isNotEmpty() || showReplyLink) View.VISIBLE else View.GONE
                // 无预览时预览行必须 GONE（仅清文本会占一行高度，框会空出一块）
                binding.tvReplyPreview1.visibility =
                    if (previews.isNotEmpty()) View.VISIBLE else View.GONE
                if (previews.isNotEmpty()) {
                    bindReplyPreviewText(binding.tvReplyPreview1, previews[0], previewUserColor)
                    if (previews.size >= 2) {
                        bindReplyPreviewText(binding.tvReplyPreview2, previews[1], previewUserColor)
                        binding.tvReplyPreview2.visibility = View.VISIBLE
                    } else {
                        binding.tvReplyPreview2.text = ""
                        binding.tvReplyPreview2.visibility = View.GONE
                    }
                } else {
                    binding.tvReplyPreview2.text = ""
                    binding.tvReplyPreview2.visibility = View.GONE
                }
                // 无预览时"查看全部"行贴框顶（免掉为预览行留的 marginTop）
                binding.tvReply.layoutParams.let { lp ->
                    if (lp is androidx.appcompat.widget.LinearLayoutCompat.LayoutParams) {
                        lp.topMargin =
                            if (previews.isEmpty()) 0
                            else ctx.resources.getDimensionPixelSize(R.dimen.px10)
                        binding.tvReply.layoutParams = lp
                    }
                }
            }

            if (item.canOpenThread && item.replyCount > 0) {
                val rc = NumberUtils.formatCount(ctx, item.replyCount.toLong())
                // 统一"长按查看全部"文案（官方 TV 触摸/焦点双路径，长按语义对全部评论一致）
                binding.tvReply.text =
                    ctx.getString(R.string.player_comment_view_all_replies_long_press_format, rc)
                binding.tvReply.visibility = View.VISIBLE
            } else {
                binding.tvReply.text = ""
                binding.tvReply.visibility = View.GONE
            }

            // 大会员：粉色用户名 + 官方"大"字角标；普通用户名官方为蓝色链接色
            binding.tvUser.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (item.isVip) R.color.biliPink else R.color.biliBlue,
                )
            )
            binding.tvVipBadge.visibility = if (item.isVip) View.VISIBLE else View.GONE
            binding.tvUpLiked.visibility = if (item.isUpLiked) View.VISIBLE else View.GONE
            if (item.avatarPendantUrl != null) {
                binding.ivAvatarPendant.visibility = View.VISIBLE
                // 挂件原图 400~800px（ARGB_8888 全尺寸 0.6~2.5MB/张），显示只有 px80 外框：
                // decodeMaxSide = 80×2 = 160 仅解码侧降采样（装扮图不改 URL、不加 CDN 后缀，保透明走 8888）
                ImageLoader.loadOriginal(
                    binding.ivAvatarPendant,
                    item.avatarPendantUrl,
                    decodeMaxSide = COMMENT_PENDANT_DECODE_MAX_SIDE
                )
            } else {
                binding.ivAvatarPendant.visibility = View.GONE
                ImageLoader.clear(binding.ivAvatarPendant)
            }

            // 粉丝勋章团徽（头像左下角，官方位置）：有团徽图加载图，否则粉丝牌配色圆点
            val fanMedal = item.fanMedal
            if (fanMedal != null) {
                binding.ivFanMedal.visibility = View.VISIBLE
                if (fanMedal.iconUrl != null) {
                    // 团徽显示 px24：decodeMaxSide 传 96（显示×4）而非×2——decodeMaxSide 是 2 的幂
                    // 向下取整降采样，48 会把 400px 原图砍到 25px（比显示还小，触发改码降糊教训）；
                    // 96 使 400/800px 原图都稳定降到 100px（显示的 4 倍余量）
                    ImageLoader.loadOriginal(
                        binding.ivFanMedal,
                        fanMedal.iconUrl,
                        decodeMaxSide = FAN_MEDAL_DECODE_MAX_SIDE
                    )
                } else {
                    ImageLoader.clear(binding.ivFanMedal)
                    binding.ivFanMedal.background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(fanMedal.colorStart)
                        setStroke(
                            binding.root.resources.getDimensionPixelSize(R.dimen.px2),
                            fanMedal.colorBorder,
                        )
                    }
                }
            } else {
                binding.ivFanMedal.visibility = View.GONE
                ImageLoader.clear(binding.ivFanMedal)
            }

            ImageLoader.loadCircle(binding.ivAvatar, item.avatarUrl)

            binding.clickView.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) onItemFocused()
            }
            binding.clickView.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> rootClickFromTouch = true
                    MotionEvent.ACTION_CANCEL -> rootClickFromTouch = false
                }
                false
            }
            binding.clickView.setOnClickListener {
                val wasTouch = rootClickFromTouch
                rootClickFromTouch = false
                val ellipsized = !isExpanded && isMessageEllipsized(binding.tvMessage)
                when {
                    // 触摸：点未展开长评先展开全文；收起走 tv_expand 自己的点击
                    wasTouch && ellipsized -> onToggleExpand(item.rpid)
                    // 触摸点正文 = 进楼中楼等既有行为
                    wasTouch -> onTouchClick(item)
                    // 焦点 OK 主语义对齐评论面板：带图看图、有楼进楼中楼，
                    // 长评不再挡在前面先展开（详情页/面板统一，进楼即看全文）
                    item.pictures.isNotEmpty() || item.noteCvid > 0L -> onClick(item)
                    item.canOpenThread && item.replyCount > 0 -> onClick(item)
                    // 无图无楼时长评展开/收起（楼中楼面板 expandFully 恒展开，走 onClick）
                    !expandFully && (ellipsized || isExpanded) -> onToggleExpand(item.rpid)
                    // 无图无楼短评：toast
                    else -> onClick(item)
                }
            }
            // 收起文字按钮：触摸独立可点；TV 上不加 focusable，收起由整卡 OK 兜底（见上）
            binding.tvExpand.setOnClickListener { onToggleExpand(item.rpid) }
            binding.clickView.setOnLongClickListener {
                onLongClick(item)
            }
        }

        private fun bindLevelTag(level: Int?, isSeniorMember: Boolean) {
            binding.tvLevel.bind(level, isSeniorMember)
        }

        private fun updateExpandHint(itemRpid: Long, isExpanded: Boolean, expandFully: Boolean) {
            val ctx = binding.root.context
            if (expandFully) {
                // 楼中楼面板：正文恒展开，无展开/收起交互
                binding.tvExpand.visibility = View.GONE
                return
            }
            if (isExpanded) {
                // expandedRpids 只收点过"展开"（当时确实省略）的 rpid，收起按钮无条件显示
                binding.tvExpand.text = ctx.getString(R.string.player_comment_collapse)
                binding.tvExpand.visibility = View.VISIBLE
                return
            }
            binding.tvExpand.text = ctx.getString(R.string.player_comment_expand)
            binding.tvExpand.visibility = View.GONE

            // 只有运行时真的省略了才显示"展开"：post 等布局完成再判。
            binding.tvMessage.post {
                if (boundRpid != itemRpid) return@post
                val shouldShow = isMessageEllipsized(binding.tvMessage)
                binding.tvExpand.visibility = if (shouldShow) View.VISIBLE else View.GONE
            }
        }

        private fun isMessageEllipsized(view: TextView): Boolean {
            val layout = view.layout ?: return false
            val last = layout.lineCount - 1
            if (last < 0) return false
            return layout.getEllipsisCount(last) > 0
        }

        private val mentionPattern = Regex("@[\\w\\u4e00-\\u9fa5·]+")

        /** @用户名 蓝色链接色（官方楼中楼规范）；SpannableString 构造会复制已有 span，笔记/表情不受影响。 */
        private fun highlightMentions(view: TextView, color: Int) {
            val text = view.text
            if (text.isBlank() || !text.contains('@')) return
            val ss = SpannableString(text)
            var found = false
            for (m in mentionPattern.findAll(text)) {
                ss.setSpan(ForegroundColorSpan(color), m.range.first, m.range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                found = true
            }
            // 默认 buffer：SPANNABLE 会触发 ellipsize 失效（见 bindReplyPreviewRows 注释）
            if (found) view.text = ss
        }

        private fun bindPictures(
            item: VideoCommentItem,
            onPictureClick: (VideoCommentItem, Int) -> Unit,
        ) {
            val pictures = item.pictures.take(3).filter { it.url.isNotBlank() }
            if (pictures.isEmpty()) {
                binding.rowPictures.visibility = View.GONE
                bindPictureView(binding.ivPicture1, null, item, 0, onPictureClick)
                bindPictureView(binding.ivPicture2, null, item, 1, onPictureClick)
                bindPictureView(binding.ivPicture3, null, item, 2, onPictureClick)
                return
            }

            binding.rowPictures.visibility = View.VISIBLE
            bindPictureView(binding.ivPicture1, pictures.getOrNull(0), item, 0, onPictureClick)
            bindPictureView(binding.ivPicture2, pictures.getOrNull(1), item, 1, onPictureClick)
            bindPictureView(binding.ivPicture3, pictures.getOrNull(2), item, 2, onPictureClick)
        }

        private fun bindPictureView(
            view: android.widget.ImageView,
            picture: VideoCommentPicture?,
            item: VideoCommentItem,
            index: Int,
            onPictureClick: (VideoCommentItem, Int) -> Unit,
        ) {
            if (picture != null) {
                view.visibility = View.VISIBLE
                // GIF 走 GifDrawable 直接上屏、不吃 transform 圆角，统一用 outline 裁剪兜住全部图源
                ensureRoundedClip(view)
                ImageLoader.loadCommentPicture(view, picture.url)
                view.setOnClickListener { onPictureClick(item, index) }
            } else {
                view.visibility = View.GONE
                ImageLoader.clear(view)
                view.setOnClickListener(null)
            }
        }

        private fun ensureRoundedClip(view: android.widget.ImageView) {
            if (view.clipToOutline) return
            val radius = view.resources.getDimensionPixelSize(R.dimen.px10).toFloat()
            view.outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, v.width, v.height, radius)
                }
            }
            view.clipToOutline = true
            view.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> v.invalidateOutline() }
        }

        private fun bindReplyPreviewText(view: TextView, preview: VideoCommentReplyPreview, userColor: Int) {
            val ctx = view.context
            val u = preview.userName.ifBlank { "-" }
            val m = preview.message.ifBlank { "-" }
            // messagePart = 用户名(蓝色高亮) + UP徽章(UP主回复，官方同款) + "：" + 内容
            val messagePart = SpannableStringBuilder(u)
            messagePart.setSpan(ForegroundColorSpan(userColor), 0, u.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (preview.isUp) {
                val badgeStart = messagePart.length
                messagePart.append("\uFFFC")
                messagePart.setSpan(
                    CommentNoteTag.upBadgeSpan(view),
                    badgeStart,
                    badgeStart + 1,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
            val contentStart = messagePart.length + 1
            messagePart.append("：").append(m)
            // 含视频链接的回复：内容段染链接蓝（issue#183，官方预览行同款，与正文整条蓝一致）
            if (preview.hasVideoLink) {
                messagePart.setSpan(
                    ForegroundColorSpan(ContextCompat.getColor(ctx, R.color.biliBlue)),
                    contentStart,
                    messagePart.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
            // likePart = "｜ 👍N"（官方预览行行尾点赞，0 不显示）
            val likePart = buildPreviewLikePart(view, preview.likeCount)
            val ssb = SpannableStringBuilder(messagePart)
            if (likePart != null) ssb.append(likePart)
            view.setTag(R.id.tag_emote_text_key, messagePart)
            CommentEmoteSpannable.applyEmotes(view, ssb, start = 0, end = messagePart.length, emotes = preview.emotes)
            // 官方预览行规范：行内 @某人 与行首用户名同为蓝色链接色（同正文 highlightMentions）
            highlightMentions(view, userColor)
            // 走默认 buffer 对齐正文正常路径；实测 SPANNABLE 下（含 ImageSpan）TextView 的
            // maxLines/ellipsize 失效——layout 自然折行、高度被钳成 1 行、永无"…"
            view.text = ssb
            // 兜底：系统 ellipsize 未生效（layout 折成多行）或截到了点赞尾巴时，
            // 只对内容段手动省略，再接回点赞数——点赞恒显对齐官方
            view.post {
                if (view.getTag(R.id.tag_emote_text_key) != messagePart) return@post
                val layout = view.layout ?: return@post
                if (view.width <= 0) return@post
                val last = layout.lineCount - 1
                if (last < 0) return@post
                if (layout.lineCount <= 1 && layout.getEllipsisCount(last) <= 0) return@post
                val avail = (view.width - view.paddingLeft - view.paddingRight).toFloat()
                val likeW = likePart?.let { Layout.getDesiredWidth(it, view.paint) } ?: 0f
                val contentW = (avail - likeW).coerceAtLeast(0f)
                val finalSsb =
                    SpannableStringBuilder(
                        TextUtils.ellipsize(messagePart, view.paint, contentW, TextUtils.TruncateAt.END),
                    )
                if (likePart != null) finalSsb.append(likePart)
                view.text = finalSsb
            }
        }

        /** 预览行行尾点赞段：" ｜ [👍]N"，数字略小（官方样式）；0 赞不显示返回 null。
         *  分隔竖线比点赞数字更淡（官方同款弱分隔）。 */
        private fun buildPreviewLikePart(view: TextView, likeCount: Long): SpannableStringBuilder? {
            if (likeCount <= 0L) return null
            val ctx = view.context
            val res = view.resources
            val gray = resolveThemedTextColor(ctx, android.R.attr.textColorSecondary, 0xFFCCCCCC.toInt())
            val sepColor = 0x66CCCCCC.toInt()
            val icon = ContextCompat.getDrawable(ctx, R.drawable.ic_like)?.mutate() ?: return null
            icon.setTint(gray)
            val iconSize = res.getDimensionPixelSize(R.dimen.px22)
            icon.setBounds(0, 0, iconSize, iconSize)
            val ssb = SpannableStringBuilder(" ｜ ")
            ssb.setSpan(ForegroundColorSpan(sepColor), 0, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            val iconStart = ssb.length
            ssb.append("\uFFFC ")
            ssb.setSpan(CommentNoteTag.CenteredImageSpan(icon), iconStart, iconStart + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            val numStart = ssb.length
            ssb.append(NumberUtils.formatCount(ctx, likeCount))
            ssb.setSpan(AbsoluteSizeSpan(res.getDimensionPixelSize(R.dimen.px18)), numStart, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            ssb.setSpan(ForegroundColorSpan(gray), numStart, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            return ssb
        }
    }
}
