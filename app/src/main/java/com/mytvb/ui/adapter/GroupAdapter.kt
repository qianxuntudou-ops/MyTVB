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
 * - 右键 → 右排数据切到当前高亮组后焦点进右排第一项，return true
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

    /** RIGHT 切组后等 channelAdapter 数据 commit 的一次性 observer（issue#203，见 focusFirstChannelItemAfterCommit）。 */
    private var rightFocusObserver: RecyclerView.AdapterDataObserver? = null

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
                // 右键 → 右排数据切到当前高亮组后，焦点切到右排第一项
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    cancelPendingRightFocus()
                    if (pos == activeGroupPosition) {
                        focusFirstChannelItem()
                    } else {
                        // 右排数据只跟 OK 点击/dwell 焦点自动切换（默认关）走，焦点直接
                        // RIGHT 进入会停在上一次展开的旧组列表（issue#203）：经
                        // onGroupAutoSelect（dwell 同款链路，宿主 selectChannelGroup
                        // 提交 channelAdapter 数据）保证右排=当前高亮组，不直接调 Activity
                        pendingAutoSwitchHolder = null
                        autoSwitchToken++
                        activeGroupPosition = pos
                        (onGroupAutoSelect ?: onGroupClick).invoke(pos, getItem(pos))
                        focusFirstChannelItemAfterCommit()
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
        cancelPendingRightFocus()
    }

    private fun scrollToPositionAndFocus(itemView: View, pos: Int) {
        val rv = itemView.parent as? RecyclerView ?: return
        // 与 ChannelAdapter 同款（issue#165）：smoothScrollToPosition 异步长滚动会让 post 时
        // 目标 view 尚未 layout、焦点落空后被系统 focusSearch 漂移到列表中间，改瞬间落位。
        rv.scrollToPosition(pos)
        rv.post { rv.layoutManager?.findViewByPosition(pos)?.requestFocus() }
    }

    /**
     * 焦点切右排第 0 项（数据未变的直接路径，issue#203）。
     * 列表滚在中部时第 0 项已被回收，直接 findViewByPosition(0) 返回 null、
     * requestFocus 无从执行而按键又已被消费 → 焦点原地不动。照 ChannelAdapter LEFT
     * 反向路径兜底：第 0 项在屏直接聚焦，否则 scrollToPosition 瞬间落位后再聚焦
     * （不用 smoothScrollToPosition，异步长滚动会让 post 时目标未 layout，issue#165）。
     */
    private fun focusFirstChannelItem() {
        val rv = channelRecyclerView ?: return
        rv.post {
            val cur = channelRecyclerView ?: return@post
            val target = cur.layoutManager?.findViewByPosition(0)
            if (target != null) {
                target.requestFocus()
            } else {
                cur.scrollToPosition(0)
                cur.post { cur.layoutManager?.findViewByPosition(0)?.requestFocus() }
            }
        }
    }

    /** 注销并清空 RIGHT 聚焦的 pending observer（settle 前再次 RIGHT 时防旧等待叠加）。 */
    private fun cancelPendingRightFocus() {
        rightFocusObserver?.let { channelRecyclerView?.adapter?.unregisterAdapterDataObserver(it) }
        rightFocusObserver = null
    }

    /**
     * RIGHT 切组后聚焦第 0 项：submitList 是异步 diff，commit 前聚焦会落在旧数据第 0 项上，
     * 随后 commit 对该位置输出 remove+insert（新旧首项 URL 不同，areItemsTheSame=false）
     * 把焦点 view 挤掉，焦点掉到列表空白处。注册一次性 DataObserver 等 commit dispatch
     * （此时 adapter 数据已是新组）再走 [focusFirstChannelItem]，聚焦必然落在新组首项。
     * 幂等：settle 后即注销，仅首个 dispatch 生效。
     */
    private fun focusFirstChannelItemAfterCommit() {
        val rv = channelRecyclerView ?: return
        val adapter = rv.adapter ?: return
        rightFocusObserver?.let { adapter.unregisterAdapterDataObserver(it) }
        val observer = object : RecyclerView.AdapterDataObserver() {
            private fun settle() {
                if (rightFocusObserver !== this) return
                rightFocusObserver = null
                adapter.unregisterAdapterDataObserver(this)
                focusFirstChannelItem()
            }

            override fun onChanged() = settle()
            override fun onItemRangeChanged(positionStart: Int, itemCount: Int) = settle()
            override fun onItemRangeChanged(positionStart: Int, itemCount: Int, payload: Any?) = settle()
            override fun onItemRangeInserted(positionStart: Int, itemCount: Int) = settle()
            override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) = settle()
            override fun onItemRangeMoved(fromPosition: Int, toPosition: Int, itemCount: Int) = settle()
        }
        rightFocusObserver = observer
        adapter.registerAdapterDataObserver(observer)
    }

    companion object {
        private const val PAYLOAD_SELECTION = "payload_selection"
        private val DIFF = object : DiffUtil.ItemCallback<Live>() {
            override fun areItemsTheSame(o: Live, n: Live) = o.tag == n.tag
            override fun areContentsTheSame(o: Live, n: Live) = o.name == n.name && o.tag == n.tag
        }
    }
}
