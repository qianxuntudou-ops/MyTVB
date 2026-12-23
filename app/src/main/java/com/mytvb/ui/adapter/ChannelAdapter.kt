package com.mytvb.ui.adapter

import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.mytvb.R
import com.mytvb.core.ui.image.ImageLoader
import com.mytvb.feature.marmot.CctvChannelLogo
import com.mytvb.feature.marmot.domain.MarmotModels.Vod

/**
 * 频道列表适配器（双排右侧，严格对标参考 ChannelDualAdapter）。
 *
 * OnKey 逻辑（与参考完全一致）：
 * - 只在 ACTION_DOWN 处理，ACTION_UP 返回 false
 * - 上键在第一项 → 跳到最后（环形），return true
 * - 下键在最后项 → 跳到第一（环形），return true
 * - 左键 → 焦点切到左排当前选中分组，return true
 * - 右键 → 切换收藏，return true
 * - OK 短按 → 播放（click）；OK 长按 → 切换收藏（issue#165，标准 View 长按）
 * - 其他 → return false（交给系统，正常上下移动）
 */
class ChannelAdapter(
    private val onChannelClick: (Vod) -> Unit
) : ListAdapter<Vod, ChannelAdapter.VH>(DIFF) {

    var currentPlayingUrl: String? = null
        set(value) {
            field = value
            // 只刷新可见项（避免 notifyDataSetChanged 重建 View 丢焦点）
            notifyItemRangeChanged(0, itemCount)
        }

    /** 收藏切换回调（OK 长按 / 右键触发），由宿主改数据模型 + 持久化 + 刷新浮层。 */
    var onFavoriteToggle: ((Vod, Int) -> Unit)? = null

    var groupRecyclerView: RecyclerView? = null
    var groupAdapter: GroupAdapter? = null

    private val transparentPlaceholder = android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)

    inner class VH(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val name: TextView = itemView.findViewById(R.id.channel_name)
        val playingMark: TextView = itemView.findViewById(R.id.playing_mark)
        val favoriteIcon: ImageView = itemView.findViewById(R.id.favorite_icon)
        val channelLogo: ImageView = itemView.findViewById(R.id.channel_logo)
        val qualityBadge: TextView = itemView.findViewById(R.id.quality_badge)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_marmot_channel, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = getItem(position)
        holder.name.text = item.name
        // 台标：云端源标注的 vod.logo 优先，未标注回落本地 CctvChannelLogo 映射；
        // 两者都无则隐藏（文字顶格）；命中加载（ImageLoader LruCache 兜住焦点滚动重复 bind）。
        // 占位/失败图传透明 ColorDrawable——fanmingming 部分网络环境（DNS 解析境外节点）
        // 会超时，默认灰块占位在列表里成排出现太丑，失败就当没有台标。
        // trimTransparent：省台标源图 180x108 且留白大，固定 2:1 容器 fitCenter 下显小，
        // 裁掉透明边后字形满幅（央视标本就满幅，no-op）
        val logoUrl = item.logo?.takeIf { it.isNotBlank() } ?: CctvChannelLogo.logoUrlFor(item.name)
        if (logoUrl == null) {
            holder.channelLogo.visibility = View.GONE
        } else {
            holder.channelLogo.visibility = View.VISIBLE
            ImageLoader.loadStationLogo(holder.channelLogo, logoUrl, transparentPlaceholder, transparentPlaceholder, trimTransparent = true, decodeMaxSide = 320)
        }
        val isPlaying = item.url == currentPlayingUrl
        holder.playingMark.visibility = if (isPlaying) View.VISIBLE else View.GONE
        // 清晰度角标（issue#203⑤）：云端 tvg-name [1080]/官方单线名称 4K/8K 档，
        // 无标注/未识别不显示（不占位）
        val badge = qualityBadge(item.quality)
        holder.qualityBadge.visibility = if (badge != null) View.VISIBLE else View.GONE
        holder.qualityBadge.text = badge
        holder.favoriteIcon.visibility = if (item.favorite) View.VISIBLE else View.GONE
        holder.favoriteIcon.setImageResource(
            if (item.favorite) R.drawable.ic_marmot_favorite_filled
            else R.drawable.ic_marmot_favorite_border
        )

        holder.itemView.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) onChannelClick(getItem(pos))
        }

        // OK 长按 → 切换收藏（短按仍走上面的 click 播放；长按触发后系统不再派发 click）
        holder.itemView.setOnLongClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos == RecyclerView.NO_POSITION) {
                false
            } else {
                onFavoriteToggle?.invoke(getItem(pos), pos)
                true
            }
        }

        holder.itemView.setOnKeyListener { v, keyCode, event ->
            val pos = holder.bindingAdapterPosition
            // 严格对标参考：只 ACTION_DOWN 处理，否则返回 false
            if (event.action != KeyEvent.ACTION_DOWN || pos == RecyclerView.NO_POSITION) {
                return@setOnKeyListener false
            }
            when (keyCode) {
                // 上键在第一项 → 跳到最后（环形）
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (pos == 0) {
                        scrollToPositionAndFocus(holder.itemView, itemCount - 1)
                        return@setOnKeyListener true
                    }
                }
                // 下键在最后项 → 跳到第一（环形）
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (pos == itemCount - 1) {
                        scrollToPositionAndFocus(holder.itemView, 0)
                        return@setOnKeyListener true
                    }
                }
                // 左键 → 焦点切到左排当前选中分组
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    val groupPos = groupAdapter?.currentSelected ?: 0
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        groupRecyclerView?.post {
                            val rv = groupRecyclerView ?: return@post
                            val target = rv.layoutManager?.findViewByPosition(groupPos)
                            if (target != null) {
                                target.requestFocus()
                            } else {
                                rv.smoothScrollToPosition(groupPos)
                                rv.post { rv.layoutManager?.findViewByPosition(groupPos)?.requestFocus() }
                            }
                        }
                    }
                    return@setOnKeyListener true
                }
                // 右键 → 切换收藏
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    val newPos = holder.bindingAdapterPosition
                    if (newPos != RecyclerView.NO_POSITION) {
                        onFavoriteToggle?.invoke(getItem(newPos), newPos)
                    }
                    return@setOnKeyListener true
                }
            }
            // 正常上下移动：交给系统
            false
        }
    }

    override fun onBindViewHolder(holder: VH, position: Int, payloads: List<Any>) {
        // 收藏切换走 payload 部分刷新：只刷爱心，不重建整项（full rebind 的 change 动画
        // 会换 ViewHolder 挂焦点，长按/右键后焦点原地丢失）
        if (payloads.contains(PAYLOAD_FAVORITE)) {
            val item = getItem(position)
            holder.favoriteIcon.visibility = if (item.favorite) View.VISIBLE else View.GONE
            holder.favoriteIcon.setImageResource(
                if (item.favorite) R.drawable.ic_marmot_favorite_filled
                else R.drawable.ic_marmot_favorite_border
            )
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    private fun scrollToPositionAndFocus(itemView: View, pos: Int) {
        val rv = itemView.parent as? RecyclerView ?: return
        // 环形跳转必须瞬间落位：smoothScrollToPosition 是异步长滚动，post 执行时目标 view
        // 还没 layout（findViewByPosition=null）焦点落空，原焦点项随后被滚动带出屏幕回收，
        // 系统 focusSearch 在滚动中途的可见项里乱搜，焦点漂到列表中间（issue#165）。
        // scrollToPosition 单帧完成 layout，post 时目标 view 已就位，requestFocus 稳定命中
        // （同 showChannelMenu 打开浮层定位当前频道的形态）。
        rv.scrollToPosition(pos)
        rv.post { rv.layoutManager?.findViewByPosition(pos)?.requestFocus() }
    }

    companion object {
        /** 收藏态部分刷新 payload（notifyItemChanged 带 payload 走 onBindViewHolder(payloads)）。 */
        const val PAYLOAD_FAVORITE = "payload_favorite"

        /**
         * 清晰度档位原始标注 → 角标文案（issue#203⑤，纯函数供单测）。
         * 4K/8K 原样（比「超清」更精确）；数字高度按主流档位：2160→4K、≥1080→「超清」、
         * ≥720→「高清」、其余→「标清」；空/无法识别返回 null（不显示角标）。
         */
        fun qualityBadge(quality: String): String? {
            val v = quality.trim().uppercase()
            if (v.isEmpty()) return null
            if (v.endsWith("K")) return v
            val h = v.trimEnd('P', 'I').toIntOrNull() ?: return null
            return when {
                h >= 2160 -> "4K"
                h >= 1080 -> "超清"
                h >= 720 -> "高清"
                else -> "标清"
            }
        }

        private val DIFF = object : DiffUtil.ItemCallback<Vod>() {
            override fun areItemsTheSame(o: Vod, n: Vod) = o.url == n.url
            override fun areContentsTheSame(o: Vod, n: Vod) = o.name == n.name && o.url == n.url && o.favorite == n.favorite
        }
    }
}
