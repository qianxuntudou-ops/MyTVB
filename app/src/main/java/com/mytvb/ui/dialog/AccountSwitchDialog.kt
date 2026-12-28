package com.mytvb.ui.dialog

import android.content.Context
import android.graphics.Rect
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatDialog
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.mytvb.R
import com.mytvb.core.ui.base.AppToast
import com.mytvb.core.ui.base.DialogWindowFit
import com.mytvb.core.ui.focus.dispatchNavKeyWithSound
import com.mytvb.core.ui.image.ImageLoader
import com.mytvb.databinding.CellAccountSwitchBinding
import com.mytvb.databinding.DialogAccountSwitchBinding

/**
 * 账号切换弹窗（纯界面层）：只经 [setAccounts] 收数据、经回调上抛动作，
 * 不接触网络层、不做任何账号数据存取；切换/移除的实际执行与结果回填由持有者负责。
 *
 * 展示载体与 [UserInfoDialog] 同款：DialogWindowFit.overlay + wrapContentInScroll，
 * 宽度同用户卡（px620）。BACK 注册在弹窗自己的 onBackPressedDispatcher
 * （OwnerDetailDialog 同款）：管理模式退回普通模式，普通模式关闭。
 * 行卡样式见 bg_account_row / cell_account_switch；移除的二次确认走通用 [ConfirmDialog]。
 *
 * 两种模式下行卡都是「整行一个焦点目标」：
 * - 普通模式：聚焦非当前账号行按 OK = 切换到该账号；
 * - 管理模式：非当前账号行整行即移除项（焦点=整行红框，行尾「移除」只是提示标签），
 *   按 OK = 弹移除确认；当前账号行不可聚焦、不可点击。
 */
class AccountSwitchDialog(context: Context) : AppCompatDialog(context, R.style.DialogTheme) {

    companion object {
        /** 账号行列表最多可见行数，超出由 RecyclerView 内部滚动 */
        const val MAX_VISIBLE_ROWS = 8
        private const val FOCUS_RETRY_FRAMES = 20
    }

    private val binding = DialogAccountSwitchBinding.inflate(LayoutInflater.from(context))
    private val rowHeightPx = context.resources.getDimensionPixelSize(R.dimen.px120)
    private val rowGapPx = context.resources.getDimensionPixelSize(R.dimen.px12)

    /** 点非当前账号行（当前行 OK/点击不触发） */
    var onPick: ((mid: Long) -> Unit)? = null

    /** 点「添加其他账号」 */
    var onAddAccount: (() -> Unit)? = null

    /** 管理模式下二次确认后移除 */
    var onRemove: ((mid: Long) -> Unit)? = null

    private var accounts: List<AccountRowUiModel> = emptyList()
    private var manageMode = false
    private var switching = false

    private val adapter = AccountSwitchAdapter()

    init {
        supportRequestWindowFeature(Window.FEATURE_NO_TITLE)
        setCanceledOnTouchOutside(true)
        DialogWindowFit.overlay(
            this,
            DialogWindowFit.wrapContentInScroll(context, binding.root),
            context.resources.getDimensionPixelSize(R.dimen.px620),
            tag = "accountSwitch"
        )
        binding.recyclerView.layoutManager = LinearLayoutManager(context)
        binding.recyclerView.adapter = adapter
        // 行距 px12（首行不留，行卡自身的上下内衬由 RecyclerView padding 给出）
        binding.recyclerView.addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(
                outRect: Rect,
                view: View,
                parent: RecyclerView,
                state: RecyclerView.State
            ) {
                if (parent.getChildAdapterPosition(view) > 0) outRect.top = rowGapPx
            }
        })

        binding.buttonManage.setOnClickListener {
            if (switching) return@setOnClickListener
            setManageMode(!manageMode)
        }
        binding.buttonAddAccount.setOnClickListener {
            if (switching) return@setOnClickListener
            onAddAccount?.invoke()
        }
        // BACK：管理模式先退回普通模式，再按一次才关闭。必须注册到弹窗自己的
        // onBackPressedDispatcher（OwnerDetailDialog 同款）：项目开了 enableOnBackInvokedCallback，
        // 靠 View.OnKeyListener / dispatchKeyEvent 拦 BACK 都是死代码——前者只在被挂的 View
        // 自己持有焦点时才触发（焦点在账号行上时到不了根布局，首版因此管理模式按 BACK 直接关窗），
        // 后者的 UP 走系统 OnBackInvoked 通道绕开
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (manageMode && !switching) setManageMode(false) else cancel()
            }
        })
        setOnShowListener {
            if (switching) {
                binding.viewMask.requestFocusFromTouch()
            } else {
                requestListFocus()
            }
        }
    }

    /** 注入账号行数据（纯 UI 渲染；持有者在数据变化与切换失败后调用） */
    fun setAccounts(list: List<AccountRowUiModel>) {
        accounts = list.toList()
        val hasOther = accounts.any { !it.isCurrent }
        // 管理入口/管理模式只在存在非当前账号时有意义
        binding.buttonManage.visibility = if (hasOther) View.VISIBLE else View.GONE
        if (manageMode && !hasOther) {
            manageMode = false
        }
        binding.buttonManage.setText(
            if (manageMode) R.string.account_switch_done else R.string.account_switch_manage
        )
        val rowCount = accounts.size
        binding.recyclerView.visibility = if (rowCount == 0) View.GONE else View.VISIBLE
        // 定高行：可见高度 = 上下内衬 + min(行数, 上限) × 行高 + 行距，超出走 RecyclerView 内部滚动。
        // 上下内衬必须算进高度：只算行高会让最后一行底部被裁掉一段
        val visibleRows = minOf(rowCount, MAX_VISIBLE_ROWS)
        binding.recyclerView.layoutParams.height =
            binding.recyclerView.paddingTop + binding.recyclerView.paddingBottom +
                visibleRows * rowHeightPx + (visibleRows - 1).coerceAtLeast(0) * rowGapPx
        adapter.notifyDataSetChanged()
        // 管理模式下数据变了（移除了一个）：原聚焦的行已不在，焦点落到首个非当前行
        if (manageMode && isShowing) {
            focusRowAfterLayout(firstNonCurrentPosition())
        }
    }

    /** 显示「正在切换…」遮罩：压住全部内容，期间禁止一切重复点击/按键 */
    fun showSwitching(accountName: String) {
        switching = true
        binding.textSwitching.text = if (accountName.isBlank()) {
            context.getString(R.string.account_switch_switching)
        } else {
            context.getString(R.string.account_switch_switching_name, accountName)
        }
        binding.viewMask.visibility = View.VISIBLE
        // 双保险：遮罩自身聚焦 + 根容器阻断后代获焦，焦点无处可去即按键无处生效
        binding.root.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        binding.viewMask.requestFocusFromTouch()
    }

    /**
     * 切换结果回填：成功=解除遮罩并关弹窗 + Toast message（空文案回落默认成功语）；
     * 失败=解除遮罩 + Toast message（空文案回落默认失败语），弹窗保持打开，
     * 持有者会随后重新 [setAccounts]。
     */
    fun onSwitchResult(success: Boolean, message: String?) {
        setSwitching(false)
        val text = message?.takeIf { it.isNotBlank() } ?: context.getString(
            if (success) R.string.account_switch_success_default else R.string.account_switch_failed_default
        )
        if (success) {
            dismiss()
        } else {
            // 失败后焦点回列表，遥控可立即重试
            requestListFocus()
        }
        AppToast.show(context, text)
    }

    private fun setSwitching(value: Boolean) {
        switching = value
        binding.viewMask.visibility = if (value) View.VISIBLE else View.GONE
        binding.root.descendantFocusability =
            if (value) ViewGroup.FOCUS_BLOCK_DESCENDANTS else ViewGroup.FOCUS_BEFORE_DESCENDANTS
    }

    private fun setManageMode(enabled: Boolean) {
        if (manageMode == enabled) return
        manageMode = enabled
        binding.buttonManage.setText(
            if (enabled) R.string.account_switch_done else R.string.account_switch_manage
        )
        adapter.notifyDataSetChanged()
        // 两种模式下焦点都落首个非当前账号行（管理模式该行整行即移除项）
        requestListFocus()
    }

    private fun firstNonCurrentPosition(): Int = accounts.indexOfFirst { !it.isCurrent }

    /** 默认焦点：第一个非当前账号行；没有则落「添加其他账号」 */
    private fun requestListFocus() {
        val position = firstNonCurrentPosition()
        if (position >= 0) {
            binding.recyclerView.scrollToPosition(position)
            focusRowAfterLayout(position)
        } else {
            focusView(binding.buttonAddAccount)
        }
    }

    /**
     * 布局后逐帧重试落焦（ChoiceDialog 同款）：弹窗复显/滚动未完成时目标行可能
     * 尚未绑定，焦点会悬空；没落上再等一帧，最多 20 帧，全部失败自然放弃。
     * 触屏打开处于 touch mode 时 requestFocus 不生效，须 requestFocusFromTouch 兜底。
     */
    private fun focusRowAfterLayout(position: Int, attemptsLeft: Int = FOCUS_RETRY_FRAMES) {
        if (attemptsLeft <= 0) return
        binding.recyclerView.post {
            val target = binding.recyclerView.findViewHolderForAdapterPosition(position)?.itemView
            if (target != null && target.isFocusable && focusView(target)) return@post
            focusRowAfterLayout(position, attemptsLeft - 1)
        }
    }

    private fun focusView(view: View): Boolean =
        view.requestFocus() || view.requestFocusFromTouch()

    override fun dismiss() {
        if (switching) {
            setSwitching(false)
        }
        super.dismiss()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 方向键移动焦点成功时播导航音（公共分发器，super 返回值原样透传）
        return window.dispatchNavKeyWithSound(event) { super.dispatchKeyEvent(event) }
    }

    private inner class AccountSwitchAdapter : RecyclerView.Adapter<AccountSwitchAdapter.AccountRowViewHolder>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AccountRowViewHolder {
            val itemBinding = CellAccountSwitchBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
            return AccountRowViewHolder(itemBinding)
        }

        override fun onBindViewHolder(holder: AccountRowViewHolder, position: Int) {
            accounts.getOrNull(position)?.let { holder.bind(it) }
        }

        override fun getItemCount(): Int = accounts.size

        inner class AccountRowViewHolder(
            val binding: CellAccountSwitchBinding
        ) : RecyclerView.ViewHolder(binding.root) {

            fun bind(item: AccountRowUiModel) {
                ImageLoader.loadCircle(
                    imageView = binding.imageAvatar,
                    url = item.faceUrl,
                    placeholder = R.drawable.default_avatar,
                    error = R.drawable.default_avatar
                )
                // 昵称为空显示 UID {mid}（与 UID 小字行同格式，规格如此）
                binding.textUname.text = item.uname.ifBlank {
                    context.getString(R.string.account_switch_uid_format, item.mid.toString())
                }
                binding.textUid.text =
                    context.getString(R.string.account_switch_uid_format, item.mid.toString())
                binding.textBadge.visibility = if (item.isCurrent) View.VISIBLE else View.GONE
                // 行尾：当前=始终实心对勾；非当前=普通态箭头、管理模式「移除」提示标签（不可聚焦）
                binding.iconCheck.visibility = if (item.isCurrent) View.VISIBLE else View.GONE
                binding.imageArrow.visibility =
                    if (!item.isCurrent && !manageMode) View.VISIBLE else View.GONE
                binding.buttonRemove.visibility =
                    if (!item.isCurrent && manageMode) View.VISIBLE else View.GONE
                // 管理模式下非当前账号行整行即移除项：焦点=整行红框（bg_account_row_removable）
                val removable = !item.isCurrent && manageMode
                binding.root.setBackgroundResource(
                    if (removable) R.drawable.bg_account_row_removable else R.drawable.bg_account_row
                )
                binding.root.setOnClickListener {
                    if (switching) return@setOnClickListener
                    val pos = bindingAdapterPosition
                    if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                    val current = accounts.getOrNull(pos) ?: return@setOnClickListener
                    // 当前账号行可聚焦但不可操作（切换、移除都不触发）
                    if (current.isCurrent) return@setOnClickListener
                    // 按点击时的实际模式分派：管理模式=移除确认，普通模式=切换
                    if (manageMode) confirmRemove(current) else onPick?.invoke(current.mid)
                }
                // 必须在 setOnClickListener 之后设：它会把不可点击的 View 强制改回可点击
                // （此前管理模式下行本体被改回可点击，点整行触发了切换）
                val operable = !item.isCurrent || !manageMode
                binding.root.isFocusable = operable
                binding.root.isClickable = operable
            }
        }
    }

    /** 移除=破坏性操作：通用确认弹窗二次确认（标题 + 正文 + 右下角 取消/移除，默认焦点在取消） */
    private fun confirmRemove(item: AccountRowUiModel) {
        val name = item.uname.ifBlank { context.getString(R.string.account_switch_uid_format, item.mid.toString()) }
        ConfirmDialog.show(
            context = context,
            title = context.getString(R.string.account_switch_remove_title),
            confirmText = context.getString(R.string.account_switch_remove),
            message = context.getString(R.string.account_switch_remove_confirm_msg, name),
            destructive = true
        ) {
            onRemove?.invoke(item.mid)
        }
    }
}
