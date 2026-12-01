package com.mytvb.core.common.log

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Printer

/**
 * 统一的主线程慢消息监控单例。
 *
 * 允许多个 Activity 宿主（如 MainActivity 与 PlayerActivity）通过令牌栈安全共享
 * 主线程的 [Looper.setMessageLogging]，避免后启动/先销毁的宿主互相覆盖或误清。
 * 栈顶宿主决定当前生效的场景名与卡顿阈值，且响应 [AppLog.setEnabled] 实时开关。
 */
object MainThreadJankMonitor {

    private const val TAG = "MainThreadJank"
    private const val LOG_THROTTLE_MS = 200L
    private const val BYTES_PER_MB = 1024L * 1024L
    private const val GC_DROP_THRESHOLD_MB = 4L

    class Token internal constructor(
        internal val scene: String,
        internal val thresholdMs: Long
    )

    private val activeTokens = ArrayDeque<Token>()
    private var installed = false
    private var cachedMainHandler: Handler? = null

    private var msgStartMs = 0L
    private var msgText = ""
    private var lastLogMs = 0L
    private var lastSampleUsedMb = -1L

    private val printer = Printer { text ->
        if (text.startsWith(">")) {
            msgStartMs = SystemClock.uptimeMillis()
            msgText = text
        } else if (msgStartMs != 0L) {
            val now = SystemClock.uptimeMillis()
            val costMs = now - msgStartMs
            msgStartMs = 0L
            val top = activeTokens.lastOrNull() ?: return@Printer
            if (costMs >= top.thresholdMs && now - lastLogMs >= LOG_THROTTLE_MS) {
                lastLogMs = now
                val rt = Runtime.getRuntime()
                val totalMb = rt.totalMemory() / BYTES_PER_MB
                val usedMb = (rt.totalMemory() - rt.freeMemory()) / BYTES_PER_MB
                val gcNote = if (lastSampleUsedMb >= 0L && lastSampleUsedMb - usedMb >= GC_DROP_THRESHOLD_MB) {
                    " gc!Δused=-${lastSampleUsedMb - usedMb}MB"
                } else {
                    ""
                }
                lastSampleUsedMb = usedMb
                AppLog.w(
                    TAG,
                    "scene=${top.scene} main msg cost=${costMs}ms heap=${usedMb}/${totalMb}MB$gcNote ${msgText.take(140)}"
                )
            }
        }
    }

    fun attach(scene: String, thresholdMs: Long = 16L): Token {
        val token = Token(scene, thresholdMs)
        runOnMain {
            activeTokens.addLast(token)
            syncLocked()
        }
        return token
    }

    fun detach(token: Token?) {
        if (token == null) return
        runOnMain {
            activeTokens.remove(token)
            syncLocked()
        }
    }

    fun syncEnabled() {
        runOnMain {
            syncLocked()
        }
    }

    private fun syncLocked() {
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull() ?: return
        val shouldInstall = AppLog.isEnabled && activeTokens.isNotEmpty()
        if (shouldInstall && !installed) {
            resetTimingState()
            mainLooper.setMessageLogging(printer)
            installed = true
        } else if (!shouldInstall && installed) {
            mainLooper.setMessageLogging(null)
            installed = false
            resetTimingState()
        }
    }

    private fun resetTimingState() {
        msgStartMs = 0L
        msgText = ""
        lastLogMs = 0L
        lastSampleUsedMb = -1L
    }

    private inline fun runOnMain(crossinline action: () -> Unit) {
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull() ?: return
        if (Looper.myLooper() === mainLooper) {
            action()
        } else {
            val handler = cachedMainHandler ?: Handler(mainLooper).also { cachedMainHandler = it }
            handler.post { action() }
        }
    }
}
