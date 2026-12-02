package com.mytvb.ui.adapter

import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.mytvb.R
import com.mytvb.core.ui.focus.FocusAutoSwitch
import com.mytvb.feature.marmot.domain.MarmotModels.Live
import java.lang.ref.WeakReference

/**
 * 分组列表适配器（双排左侧，严格对标参考 GroupDualAdapter）。
 *
 * OnKey 逻辑（与参考完全一致）：
 * - 只在 ACTION_DOWN 处理，ACTION_UP 返回 false
 * - 上键 且在第一项 → 跳到最后（环形），return true
 * - 下键 且在最后项 → 跳到第一（环形），return true
 * - 右键 → 焦点切到右排第一项，return true
 * - 其他 → return false（交给系统，正常上下移动）
 */
class GroupAdapter(
    private val onGroupClick: (Int, Live) -> Unit,
    private val onGroupAutoSelect: ((Int, Live) -> Unit)? = null
) : ListAdapter<Live, GroupAdapter.VH>(DIFF) {

    var currentSelected: Int = 0
        set(value) {
            if (field == value) return
            // 只用 payload 局部刷新新旧两项的选中态，不触发全量重绑与默认变化动画
            val old = field
            field = value
            notifyItemChanged(old, PAYLOAD_SELECTION)
            notifyItemChanged(value, PAYLOAD_SELECTION)
        }

    /** 当前右侧频道列表已展开的分组位置，用于跳过重复自动切换。 */
    var activeGroupPosition: Int = 0
    private var autoSwitchToken: Int = 0
    private var pendingAutoSwitchHolder: WeakReference<VH>? = null

    var channelRecyclerView: RecyclerView? = null

    inner class VH(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val name: TextView = itemView.findViewById(R.id.group_name)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_marmot_group, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
        if (payloads.contains(PAYLOAD_SELECTION)) {
            holder.itemView.isSelected = (position == currentSelected)
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = getItem(position)
        holder.name.text = item.name
        holder.itemView.isSelected = (position == currentSelected)

        holder.itemView.setOnFocusChangeListener { v, hasFocus ->
            if (hasFocus) {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    currentSelected = pos
                    if (FocusAutoSwitch.enabled() && pos != activeGroupPosition) {
                        val token = ++autoSwitchToken
                        pendingAutoSwitchHolder = WeakReference(holder)
                        v.postDelayed({
                            if (token != autoSwitchToken) return@postDelayed
                            pendingAutoSwitchHolder = null
                            if (!v.isAttachedToWindow || !v.hasFocus()) return@postDelayed
                            val livePos = holder.bindingAdapterPosition
                            if (livePos == RecyclerView.NO_POSITION || livePos == activeGroupPosition) {
                                return@postDelayed
                            }
                            activeGroupPosition = livePos
                            val live = getItem(livePos)
                            (onGroupAutoSelect ?: onGroupClick).invoke(livePos, live)
                        }, FocusAutoSwitch.DWELL_DELAY_MS)
                    }
                }
            } else {
                if (pendingAutoSwitchHolder?.get() === holder) {
                    pendingAutoSwitchHolder = null
                    autoSwitchToken++
                }
            }
        }

        holder.itemView.setOnClickListener {
            pendingAutoSwitchHolder = null
            autoSwitchToken++
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) {
                activeGroupPosition = pos
                onGroupClick(pos, getItem(pos))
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
                // 右键 → 焦点切到右排第一项
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    channelRecyclerView?.post {
                        channelRecyclerView?.layoutManager?.findViewByPosition(0)?.requestFocus()
                    }
                    return@setOnKeyListener true
                }
            }
            // 正常上下移动：交给系统
            false
        }
    }

    override fun onViewRecycled(holder: VH) {
        super.onViewRecycled(holder)
        if (pendingAutoSwitchHolder?.get() === holder) {
            pendingAutoSwitchHolder = null
            autoSwitchToken++
        }
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        pendingAutoSwitchHolder = null
        autoSwitchToken++
    }

    private fun scrollToPositionAndFocus(itemView: View, pos: Int) {
        val rv = itemView.parent as? RecyclerView ?: return
        // 与 ChannelAdapter 同款（issue#165）：smoothScrollToPosition 异步长滚动会让 post 时
        // 目标 view 尚未 layout、焦点落空后被系统 focusSearch 漂移到列表中间，改瞬间落位。
        rv.scrollToPosition(pos)
        rv.post { rv.layoutManager?.findViewByPosition(pos)?.requestFocus() }
    }

    companion object {
        private const val PAYLOAD_SELECTION = "payload_selection"
        private val DIFF = object : DiffUtil.ItemCallback<Live>() {
            override fun areItemsTheSame(o: Live, n: Live) = o.tag == n.tag
            override fun areContentsTheSame(o: Live, n: Live) = o.name == n.name && o.tag == n.tag
        }
    }
}
