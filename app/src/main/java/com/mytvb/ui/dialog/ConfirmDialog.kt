package com.mytvb.ui.dialog

import com.mytvb.core.ui.video.resolveThemedTextColor

import android.content.Context
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatDialog
import androidx.core.content.ContextCompat
import com.mytvb.R
import com.mytvb.core.common.log.AppLog
import com.mytvb.core.ui.base.DialogWindowFit
import com.mytvb.core.ui.base.ScaledTextView
import com.mytvb.core.ui.base.UiScale

/**
 * 通用确认弹窗：标题 + 分隔线 + 正文 + 右下角「取消 / 确认」两钮。
 *
 * 结构与视觉沿用更新确认弹窗（[UpdateFlowDialog.showConfirmDialog]）：dialog_background 壳、
 * 标题 px36 粗体、正文 px30、按钮 px32；按钮常态带中性描边（bg_hongguo_btn_detail，
 * 与用户卡底部按钮同款）。默认焦点落「取消」（破坏性操作的安全侧）。
 * [destructive] = true 时确认按钮改红色语义（红字 + bg_dialog_button_destructive 红描边）。
 * 二次确认统一走这里；[com.mytvb.core.ui.base.ChoiceDialog] 是「在若干选项里选一个」的
 * 列表弹窗，带「当前选中」标记，不适合做确认。
 */
object ConfirmDialog {

    fun show(
        context: Context,
        title: CharSequence,
        confirmText: CharSequence,
        message: CharSequence? = null,
        cancelText: CharSequence = context.getString(R.string.cancel),
        widthPx: Int = context.resources.getDimensionPixelSize(R.dimen.px800),
        destructive: Boolean = false,
        onConfirm: () -> Unit,
    ) {
        // 弹窗密度守卫（同 UpdateFlowDialog）：上一个弹窗引发的系统栏显隐会在 Activity
        // 失焦窗口内重置 DisplayMetrics，取 px 值之前必须补钉，否则字号/间距按系统原始 density 放大
        UiScale.ensureApplied(context.resources)

        val resources = context.resources
        val px40 = resources.getDimensionPixelSize(R.dimen.px40)
        val px35 = resources.getDimensionPixelSize(R.dimen.px35)
        val px20 = resources.getDimensionPixelSize(R.dimen.px20)
        val px18 = resources.getDimensionPixelSize(R.dimen.px18)
        val px16 = resources.getDimensionPixelSize(R.dimen.px16)
        val px14 = resources.getDimensionPixelSize(R.dimen.px14)
        val px10 = resources.getDimensionPixelSize(R.dimen.px10)
        val textColor = resolveThemedTextColor(context, android.R.attr.textColorPrimary, 0xFFEEEEEE.toInt())
        val destructiveTextColor = ContextCompat.getColor(context, R.color.red)

        val dialog = AppCompatDialog(context, R.style.DialogTheme)
        dialog.setCanceledOnTouchOutside(true)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.dialog_background)
            isClickable = true
            isFocusable = false
            isFocusableInTouchMode = false
            setOnClickListener { dialog.dismiss() }
        }

        root.addView(ScaledTextView(context).apply {
            text = title
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.px36))
            setTypeface(null, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(px40, px35, px40, px20) }
        })

        root.addView(View(context).apply {
            setBackgroundColor(0x1FFFFFFF)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                resources.getDimensionPixelSize(R.dimen.px2)
            ).apply { setMargins(px18, 0, px18, 0) }
        })

        if (!message.isNullOrBlank()) {
            root.addView(ScaledTextView(context).apply {
                text = message
                setTextColor(textColor)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.px30))
                setLineSpacing(resources.getDimension(R.dimen.px6), 1f)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(px40, px20, px40, 0) }
            })
        }

        val actionContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(px18, px20, px18, px18) }
        }

        var cancelButton: ScaledTextView? = null
        val actions = listOf<() -> Unit>(
            { dialog.dismiss() },
            {
                dialog.dismiss()
                onConfirm()
            }
        )
        listOf(cancelText, confirmText).forEachIndexed { index, text ->
            val isDestructiveConfirm = destructive && index == 1
            val button = ScaledTextView(context).apply {
                this.text = text
                setTextColor(if (isDestructiveConfirm) destructiveTextColor else textColor)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.px32))
                setPadding(px16, px14, px16, px14)
                isClickable = true
                isFocusable = true
                setOnClickListener { actions[index]() }
                setBackgroundResource(
                    if (isDestructiveConfirm) R.drawable.bg_dialog_button_destructive
                    else R.drawable.bg_hongguo_btn_detail
                )
            }
            if (index == 0) cancelButton = button
            actionContainer.addView(
                button,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(px10, 0, px10, 0) }
            )
        }
        root.addView(actionContainer)

        DialogWindowFit.overlay(
            dialog,
            DialogWindowFit.wrapContentInScroll(context, root),
            widthPx,
            cancelOnOutside = false,
            tag = "confirm"
        )
        // 宿主 Activity 恰在销毁等极端场景 show 会抛 BadToken，吞掉，别让确认流程把页面带崩
        try {
            dialog.show()
        } catch (t: Throwable) {
            AppLog.w("ConfirmDialog", "show dialog failed: ${t.message}")
            return
        }
        // TV 弹窗惯例显式落焦点：默认在「取消」安全侧。show 后立即调会被 ViewRootImpl 的
        // 初始焦点分配覆盖，必须等首次布局完成；触屏打开处于 touch mode 时 requestFocus
        // 不生效，requestFocusFromTouch 兜底
        root.post {
            val target = cancelButton ?: return@post
            if (!target.requestFocus()) target.requestFocusFromTouch()
        }
    }
}
