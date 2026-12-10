package com.mytvb.core.common.log

import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * 主线程卡死自动取证（ANR Watchdog）。
 *
 * 背景（issue #194）：车机熄火待机后重新点亮，app 弹「无响应」ANR 弹窗。ANR 现场
 * 只有系统 /data/anr 下的 trace（无 root 拿不到），而跑在本进程里的局域网日志页在
 * 主线程卡死时同样无法响应——普通用户没有任何取证手段。此哨兵在主线程失去响应
 * 超过阈值时，由后台线程自动把全线程堆栈与内存日志落盘到 crash_logs/（与崩溃日志
 * 同前缀，局域网日志页无需改动即可看到），用户重启 app 后即可导出发回。
 *
 * 机制：
 * - 哨兵线程启动后往主线程 post 一个自续心跳（每 PING_INTERVAL_MS 执行一次，刷新
 *   [lastHeartbeatMs]）；哨兵每个周期检查「当前时刻 - 最近心跳时刻」。
 * - 静默超过 [FREEZE_THRESHOLD_MS] 先记嫌疑，再等 [RECHECK_DELAY_MS] 复查一次仍未
 *   恢复才取证（防主线程单条长消息的瞬时误判，正常长任务不会连撑 10s）。
 * - 一次卡死只取证一份；主线程恢复心跳后复位，可再次取证。
 * - 时间基准统一用 uptimeMillis：车机熄火系统 suspend 期间它与主线程一同停走，
 *   唤醒后差值不会虚高（elapsedRealtime 含 deep sleep，suspend 后会产生巨大差值
 *   造成误报）。
 * - 覆盖盲区：广播/Service 超时类 ANR 主线程是活的，心跳正常不会触发；那种场景
 *   app 内日志页可用，走原有导出路径。
 *
 * 开关跟随 [AppLog.isEnabled]（与 [MainThreadJankMonitor] 同款联动），debug 包默认
 * 开、release 包默认关，用户在设置开启日志后生效。哨兵线程为 daemon，1Hz 空转开销
 * 可忽略。
 */
object MainThreadFreezeGuard {

    private const val TAG = "FreezeGuard"

    /** 主线程自续心跳周期。 */
    private const val PING_INTERVAL_MS = 1000L

    /** 主线程静默超此时长记为卡死嫌疑（输入 ANR 5s 弹窗先出，取证稍后跟上）。 */
    private const val FREEZE_THRESHOLD_MS = 8000L

    /** 嫌疑后的复查间隔：复查仍静默才取证。 */
    private const val RECHECK_DELAY_MS = 2000L

    @Volatile
    private var running = false
    private var sentinelThread: Thread? = null

    /** 主线程心跳写、哨兵线程读：最近一次主线程心跳时刻（uptimeMillis）。 */
    @Volatile
    private var lastHeartbeatMs: Long = 0

    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    private val heartbeat = object : Runnable {
        override fun run() {
            lastHeartbeatMs = SystemClock.uptimeMillis()
            mainHandler.postDelayed(this, PING_INTERVAL_MS)
        }
    }

    /** AppLog 开关变化时调用：按 [AppLog.isEnabled] 启停哨兵（幂等）。 */
    fun syncEnabled() {
        val shouldRun = AppLog.isEnabled
        if (shouldRun == running) return
        if (shouldRun) {
            start()
        } else {
            stop()
        }
    }

    private fun start() {
        running = true
        lastHeartbeatMs = SystemClock.uptimeMillis()
        mainHandler.removeCallbacks(heartbeat)
        mainHandler.post(heartbeat)
        val thread = Thread({ sentinelLoop() }, "MainThreadFreezeGuard")
        thread.isDaemon = true
        thread.start()
        sentinelThread = thread
        AppLog.i(TAG, "started: sentinel armed, threshold=${FREEZE_THRESHOLD_MS}ms recheck=${RECHECK_DELAY_MS}ms")
    }

    private fun stop() {
        running = false
        mainHandler.removeCallbacks(heartbeat)
        sentinelThread?.interrupt()
        sentinelThread = null
        AppLog.i(TAG, "stopped")
    }

    private fun sentinelLoop() {
        val triage = FreezeTriageState(freezeThresholdMs = FREEZE_THRESHOLD_MS, recheckDelayMs = RECHECK_DELAY_MS)
        while (running) {
            try {
                Thread.sleep(PING_INTERVAL_MS)
            } catch (_: InterruptedException) {
                return
            }
            val nowMs = SystemClock.uptimeMillis()
            when (triage.onTick(nowMs = nowMs, lastHeartbeatMs = lastHeartbeatMs)) {
                FreezeTriageState.TriageResult.CONFIRMED -> {
                    val silentMs = nowMs - lastHeartbeatMs
                    AppLog.w(TAG, "main thread freeze confirmed: silent=${silentMs}ms, dumping report")
                    runCatching { dumpFreezeReport(silentMs) }
                        .onFailure { AppLog.e(TAG, "freeze report dump failed", it) }
                }
                else -> Unit
            }
        }
    }

    /**
     * 取证内容 = 卡死描述 + 全线程堆栈（主线程排最前，它的栈就是卡点证据）。
     * 设备头、内存日志（含 MainThreadJankMonitor 慢帧记录）与 logcat 尾部由
     * [AppLog.writeFreezeReport] 统一拼接落盘。
     */
    private fun dumpFreezeReport(silentMs: Long) {
        val timeFormat = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.getDefault())
        val detectedAt = timeFormat.format(System.currentTimeMillis())
        val lastBeatAt = timeFormat.format(System.currentTimeMillis() - silentMs)
        val header = buildString {
            append("=== FREEZE (main thread unresponsive) ===\n")
            append("DetectedAt: $detectedAt\n")
            append("SilentMs: $silentMs (uptimeMillis since last main-thread heartbeat)\n")
            append("LastHeartbeatAt: $lastBeatAt\n")
            append("\n=== ALL THREAD STACKS ===\n")
            append(formatAllThreadStacks())
        }
        AppLog.writeFreezeReport(header)
    }

    /** 仿 SIGQUIT 风格的全线程堆栈文本；main 线程置顶，卡死时第一个看它。 */
    internal fun formatAllThreadStacks(): String {
        val traces = Thread.getAllStackTraces()
        val sb = StringBuilder()
        val ordered = traces.entries.sortedWith(
            compareByDescending { (thread, _) -> if (thread.name == "main") 1 else 0 }
        )
        for ((thread, stack) in ordered) {
            sb.append('"').append(thread.name).append('"')
            sb.append(" state=").append(thread.state)
            sb.append(if (thread.isDaemon) " daemon" else "")
            sb.append('\n')
            for (element in stack) {
                sb.append("    at ").append(element).append('\n')
            }
            sb.append('\n')
        }
        return sb.toString()
    }
}

/**
 * 卡死判定状态机（纯逻辑，JVM 可单测）：
 * 心跳静默超阈值记嫌疑 → 复查仍静默确认（一次卡死只确认一次）→ 心跳恢复即复位。
 */
internal class FreezeTriageState(
    private val freezeThresholdMs: Long,
    private val recheckDelayMs: Long,
) {
    enum class TriageResult { HEALTHY, SUSPECTED, STILL_FROZEN, CONFIRMED }

    private var suspectSinceMs = -1L

    /** 本次卡死已取证的时刻，-1 = 未取证；主线程恢复后复位。 */
    private var confirmedAtMs = -1L

    fun onTick(nowMs: Long, lastHeartbeatMs: Long): TriageResult {
        val silentMs = nowMs - lastHeartbeatMs
        return when {
            silentMs < freezeThresholdMs -> {
                suspectSinceMs = -1
                if (confirmedAtMs >= 0) {
                    confirmedAtMs = -1
                }
                TriageResult.HEALTHY
            }
            confirmedAtMs >= 0 -> TriageResult.STILL_FROZEN
            suspectSinceMs < 0 -> {
                suspectSinceMs = nowMs
                TriageResult.SUSPECTED
            }
            nowMs - suspectSinceMs >= recheckDelayMs -> {
                confirmedAtMs = nowMs
                TriageResult.CONFIRMED
            }
            else -> TriageResult.SUSPECTED
        }
    }
}
