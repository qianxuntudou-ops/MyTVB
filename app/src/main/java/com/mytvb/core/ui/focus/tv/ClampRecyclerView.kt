package com.mytvb.core.ui.focus.tv

import android.content.Context
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.View
import android.view.ViewParent
import android.view.ViewTreeObserver
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.mytvb.core.common.log.AppLog
import com.mytvb.core.ui.focus.isDescendantOf

/**
 * 列表底部 DOWN 焦点逃逸钳制（issue#159）：直播推荐页/分区页无 TvListFocusController
 * 吞键兜底，连发 DOWN 到底时焦点逃出列表落到左侧栏。两条逃逸链两道闸：
 *
 * 1. [focusSearch]：焦点在列表内时，DOWN 的候选越出本列表子树（末行几何上贴住
 *    侧栏按钮零距离）钳成 null（ViewRootImpl 收到 null 不动焦点 → 边缘停住）。
 * 2. [dispatchKeyEvent]：连发中途恰逢数据落地，末行 holder 被回收 → 焦点真空
 *    （FocusTrace 记录 old=null）→ 下一个 DOWN 走 ViewRootImpl root 盲找
 *    （focused=null 时不经过任何 view 的 focusSearch，第 1 道闸拦不住）→ 命中侧栏。
 *    这里在树分发层拦「子树无焦点的 DOWN/UP」：恢复到列表内首个完整可见项并消费
 *    本次按键，盲找不发生。
 *
 * UP 到页签行（onTopEdgeUp 语义）、LEFT 回侧栏、RIGHT 横向候选均为合法路径：
 * focusSearch 只钳 DOWN；dispatchKeyEvent 的真空恢复在列表内重落焦点，不改变方向语义。
 */
class ClampRecyclerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.recyclerview.R.attr.recyclerViewStyle
) : RecyclerView(context, attrs, defStyleAttr) {

    /** 焦点项被回收（滚动回收/数据替换）：同步抢焦第一道，抢不中靠真空盲找拉回兜底。 */
    private var keepFocusAnchorPos = NO_POSITION

    private val keepFocusChildListener = object : OnChildAttachStateChangeListener {
        override fun onChildViewAttachedToWindow(view: View) {}

        override fun onChildViewDetachedFromWindow(view: View) {
            if (!view.hasFocus()) return
            keepFocusAnchorPos = getChildAdapterPosition(view)
            // 关键窗口：焦点还在被回收的 view 上（clearFocus 尚未扩散），同步转移到
            // 列表内另一可见项 → 真空不产生 → ViewRootImpl 盲找不发生。
            // post 恢复实测晚于盲找（同一按键事件的同步链内 4ms 即发生），必须同步。
            val lm = layoutManager as? LinearLayoutManager
            val fallback = lm?.findFirstCompletelyVisibleItemPosition() ?: NO_POSITION
            val target = (if (fallback != NO_POSITION) findViewHolderForAdapterPosition(fallback) else null)
                ?.itemView
            if (target != null && target !== view && !target.hasFocus()) {
                keepFocusAnchorPos = NO_POSITION
                AppLog.i(TAG, "keepFocus: focus stolen to visible item pos=$fallback")
                target.requestFocus()
            }
            // 抢焦没成（全量回收潮/无可见候选）：keepFocusAnchorPos 留置，
            // 交给真空盲找拉回监听（focusGrabListener）兜底
        }
    }

    /**
     * 真空盲找拉回（issue#159 连发逃逸的主链）：焦点 view 被回收 → 焦点真空 →
     * ViewRootImpl 在同一按键事件同步链内 root 盲找（不走任何 view 的 focusSearch，
     * focusSearch 钳制与 dispatchKeyEvent 兜底均拦不到）→ 命中左侧栏。
     * 特征组合判据：本列表刚有焦点项被回收（keepFocusAnchorPos 置位）+ 新焦点在
     * 列表外 → 立即拉回列表内可见项。正常 LEFT 回侧栏不经过「回收焦点项」状态机，
     * 不会误拉。
     */
    private val focusGrabListener = ViewTreeObserver.OnGlobalFocusChangeListener { old, new ->
        if (keepFocusAnchorPos != NO_POSITION && new != null && !new.isDescendantOf(this)) {
            keepFocusAnchorPos = NO_POSITION
            AppLog.i(TAG, "vacuum blind-search leaked out (old=$old new=$new), pulling back")
            post {
                // 无条件拉回：判据已确认是真空盲找泄漏（焦点被回收清除后落入列表外），
                // 不能因「焦点已在列表外移动」而放弃——连发期间盲找后的按键会在列表外
                // 正常导航，取消拉回等于把用户留在侧栏。
                // 回收潮中指定位置的 holder 可能已不存在，双段：先滚顶，layout 落定后聚焦首项。
                if (!isAttachedToWindow) return@post
                scrollToPosition(0)
                post {
                    if (!isAttachedToWindow) return@post
                    val fallback = (layoutManager as? LinearLayoutManager)
                        ?.findFirstCompletelyVisibleItemPosition() ?: NO_POSITION
                    val target = findViewHolderForAdapterPosition(0)?.itemView
                        ?: (if (fallback != NO_POSITION) findViewHolderForAdapterPosition(fallback) else null)
                            ?.itemView
                    if (target != null && target.requestFocus()) {
                        AppLog.i(TAG, "vacuum: pulled focus back into list")
                    }
                }
            }
        }
    }

    private fun restoreKeptFocus() {
        val anchor = keepFocusAnchorPos
        keepFocusAnchorPos = NO_POSITION
        if (anchor == NO_POSITION || findFocus() != null) return
        val lm = layoutManager as? LinearLayoutManager
        val fallback = lm?.findFirstCompletelyVisibleItemPosition() ?: NO_POSITION
        val target = findViewHolderForAdapterPosition(anchor)?.itemView
            ?: (if (fallback != NO_POSITION) findViewHolderForAdapterPosition(fallback)?.itemView else null)
        if (target != null && target.requestFocus()) {
            AppLog.i(TAG, "keepFocus: restored to pos=$anchor")
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        addOnChildAttachStateChangeListener(keepFocusChildListener)
        viewTreeObserver.addOnGlobalFocusChangeListener(focusGrabListener)
        // adapter 在 initView 先 set，attach 时已就绪；直播页不中途换 adapter
    }

    override fun onDetachedFromWindow() {
        removeOnChildAttachStateChangeListener(keepFocusChildListener)
        viewTreeObserver.removeOnGlobalFocusChangeListener(focusGrabListener)
        super.onDetachedFromWindow()
    }

    override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
        AppLog.d(TAG) { "dispatchKeyEvent code=${event?.keyCode} action=${event?.action} hasFocus=${findFocus() != null}" }
        if (event != null &&
            event.action == KeyEvent.ACTION_DOWN &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN || event.keyCode == KeyEvent.KEYCODE_DPAD_UP) &&
            findFocus() == null
        ) {
            val lm = layoutManager as? LinearLayoutManager
            val pos = lm?.findFirstCompletelyVisibleItemPosition() ?: NO_POSITION
            val target = (if (pos != NO_POSITION) findViewHolderForAdapterPosition(pos) else null)?.itemView
                ?: findViewHolderForAdapterPosition(0)?.itemView
            if (target != null && target.requestFocus()) {
                AppLog.i(TAG, "vacuum DOWN/UP: focus restored in-list, consumed")
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun focusSearch(focused: View?, direction: Int): View? {
        val next = super.focusSearch(focused, direction)
        if (direction != View.FOCUS_DOWN || next == null || next === this) {
            return next
        }
        // 焦点不在本列表内时本层不会被递归到，防御性放行
        if (focused != null && !focused.isDescendantOf(this)) {
            return next
        }
        var p: ViewParent? = next.parent
        while (p != null) {
            if (p === this) return next
            p = p.parent
        }
        // 候选在列表外：钳掉，焦点停在当前 view
        return null
    }

    companion object {
        private const val TAG = "ClampRV"
    }
}
