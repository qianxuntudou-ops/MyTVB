package com.mytvb.feature.player

import android.graphics.Outline
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.Animation
import android.view.animation.AnimationUtils
import android.widget.TextView
import androidx.appcompat.widget.AppCompatImageView
import androidx.core.view.isVisible
import androidx.appcompat.app.AppCompatActivity
import com.mytvb.R
import com.mytvb.core.common.log.AppLog
import com.mytvb.core.ui.image.ImageLoader
import com.mytvb.feature.player.view.CountdownView

class VideoPlayerAutoPlayController(
    private val activity: AppCompatActivity,
    private val viewNext: View,
    private val imageNext: AppCompatImageView,
    private val textNext: TextView,
    private val countdownView: CountdownView,
    private val canExecutePendingAction: () -> Boolean,
    private val onExecutePendingSession: (String) -> Unit,
    private val onPendingActionCleared: (String) -> Unit = {}
) {
    companion object {
        /** 连播倒计时总时长：片尾提前弹卡的提前量与它对齐（剩余=倒计时长时弹，数完正好衔接切集） */
        const val AUTO_PLAY_COUNTDOWN_MS = 5000L

        // pending 清理原因（诊断日志 auto_next pending cleared reason= 用）：
        // BACK=返回键取消、ON_STOP=后台/销毁、OUT_OF_WINDOW=片尾进度出窗作废、
        // PICK_VIDEO=用户选了其它视频、UNKNOWN=未归类（切集/出错重建等）
        const val CLEAR_REASON_BACK = "BACK"
        const val CLEAR_REASON_ON_STOP = "ON_STOP"
        const val CLEAR_REASON_OUT_OF_WINDOW = "OUT_OF_WINDOW"
        const val CLEAR_REASON_PICK_VIDEO = "PICK_VIDEO"
        const val CLEAR_REASON_UNKNOWN = "UNKNOWN"

        private const val TAG = "AutoNext"
    }

    init {
        imageNext.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, 15f)
            }
        }
        imageNext.clipToOutline = true
    }

    private val handler = Handler(Looper.getMainLooper())
    // 倒计时控件只保存会话 id，不再持有会重新读取播放器状态的 lambda。
    private var pendingSessionId: String? = null
    // 待执行连播的 kind（诊断日志 auto_next execute kind= 用），随会话排队/清理同步置空
    private var pendingKind: ContinuationPlaybackIntent.Kind? = null

    // 片尾提前弹卡：倒计时数完但视频尚未 ENDED（暂停/缓冲拖慢媒体钟）时置位，
    // 转由 ENDED 事件经 consumeEndedPending() 补执行，两侧谁后到谁触发切集。
    private var countdownElapsed = false

    /** 连播倒计时是否进行中（BACK 链据此决定「取消连播+展示推荐页」分支） */
    val hasPendingAction: Boolean get() = pendingSessionId != null

    private val autoNextRunnable = Runnable {
        val sessionId = pendingSessionId ?: return@Runnable
        if (!canExecutePendingAction()) {
            countdownElapsed = true
            // 一次性事件：数完但播放器未 ENDED（暂停/缓冲拖慢媒体钟），挂起等 ENDED 补执行
            AppLog.i(TAG, "auto_next countdown elapsed, wait ENDED")
            return@Runnable
        }
        executePendingSession(sessionId)
    }

    fun queueNextSession(
        title: String,
        coverUrl: String,
        sessionId: String,
        kind: ContinuationPlaybackIntent.Kind? = null,
        delayMs: Long = AUTO_PLAY_COUNTDOWN_MS
    ) {
        // 同一目标已在倒计时（片尾提前弹卡后 ENDED 重新分发）：不重排不重数，
        // 让原倒计时数完时衔接切集，否则提前量会被清零退化成播完再数 5 秒。
        if (pendingSessionId == sessionId) {
            return
        }
        pendingSessionId = sessionId
        pendingKind = kind
        countdownElapsed = false
        showNextPreview(title, coverUrl, delayMs)
        handler.removeCallbacks(autoNextRunnable)
        handler.postDelayed(autoNextRunnable, delayMs)
    }

    /**
     * STATE_ENDED 到达时消费片尾提前倒计时：已数完挂起则立即切集（数完即衔接），
     * 未数完返回 false（原倒计时继续，数完时 ENDED 已成立自然执行）。
     */
    fun consumeEndedPending(): Boolean {
        val sessionId = pendingSessionId ?: return false
        if (!countdownElapsed) {
            return false
        }
        executePendingSession(sessionId)
        return true
    }

    private fun executePendingSession(sessionId: String) {
        // 只收卡不清 pending（reason 仅在清 pending 时才回调上报，此处传 UNKNOWN 不会被使用）
        hideNextPreview(clearPendingAction = false, reason = CLEAR_REASON_UNKNOWN)
        pendingSessionId = null
        countdownElapsed = false
        // 一次性事件：连播真正切换（倒计时到点或 ENDED 补执行）
        AppLog.i(TAG, "auto_next execute kind=${pendingKind?.name ?: "UNKNOWN"}")
        pendingKind = null
        onExecutePendingSession(sessionId)
    }

    fun cancelPendingAction(reason: String = CLEAR_REASON_UNKNOWN) {
        handler.removeCallbacks(autoNextRunnable)
        val hadPendingAction = pendingSessionId != null
        pendingSessionId = null
        countdownElapsed = false
        pendingKind = null
        if (hadPendingAction) {
            onPendingActionCleared(reason)
        }
    }

    fun hideNextPreview(reason: String = CLEAR_REASON_UNKNOWN) {
        hideNextPreview(clearPendingAction = true, reason = reason)
    }

    private fun showNextPreview(title: String, coverUrl: String, delayMs: Long) {
        textNext.text = title
        ImageLoader.loadVideoCover(imageNext, coverUrl)
        countdownView.startCountdown(delayMs)
        if (viewNext.isVisible) {
            return
        }
        viewNext.clearAnimation()
        viewNext.visibility = View.VISIBLE
        AnimationUtils.loadAnimation(activity, R.anim.slide_in_to_right).apply {
            viewNext.startAnimation(this)
        }
    }

    private fun hideNextPreview(clearPendingAction: Boolean, reason: String) {
        handler.removeCallbacks(autoNextRunnable)
        if (clearPendingAction) {
            val hadPendingAction = pendingSessionId != null
            pendingSessionId = null
            countdownElapsed = false
            pendingKind = null
            if (hadPendingAction) {
                onPendingActionCleared(reason)
            }
        }
        countdownView.stopCountdown()
        if (!viewNext.isVisible) {
            return
        }
        viewNext.clearAnimation()
        AnimationUtils.loadAnimation(activity, R.anim.slide_out_to_right).apply {
            setAnimationListener(object : Animation.AnimationListener {
                override fun onAnimationStart(animation: Animation?) = Unit

                override fun onAnimationEnd(animation: Animation?) {
                    viewNext.visibility = View.GONE
                }

                override fun onAnimationRepeat(animation: Animation?) = Unit
            })
            viewNext.startAnimation(this)
        }
    }
}
