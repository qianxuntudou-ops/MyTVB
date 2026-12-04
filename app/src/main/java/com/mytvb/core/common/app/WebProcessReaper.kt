package com.mytvb.core.common.app

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import com.mytvb.MyBLBLApplication
import com.mytvb.core.common.log.AppLog
import com.mytvb.feature.player.session.PlaybackService
import java.util.concurrent.atomic.AtomicInteger

/**
 * `:web` 进程空壳回收器：存活页面与运行中的后台播放服务全部退掉后，延迟自杀整个进程，
 * 释放 WebView（代码页 + 残留实例）与播放器占用的内存。
 *
 * 所有入口先判 [MyBLBLApplication.isWebProcess]，主进程零行为。
 * 计数用 created/destroyed 天然配对（一个 Activity 实例恰好 created 一次、destroyed 一次），
 * 回到前台不会重复计数；配置变更重建时旧实例 destroyed 不触发退出检查，
 * 新实例 created 会 +1 并取消待执行的退出，不会误杀；进程被系统直接杀掉时不走回调，
 * 进程已消亡，无需处理。
 */
object WebProcessReaper {

    private const val TAG = "WebProcessReaper"

    /** 延迟自杀窗口：给配置变更重建的新实例和刚停掉的服务留收尾时间，期间 created 即取消 */
    private const val EXIT_DELAY_MS = 1000L

    private val aliveCount = AtomicInteger(0)

    // 生命周期回调与 Service.onDestroy 都在主线程执行，以下字段只会在主线程读写，无需加锁
    private val handler = Handler(Looper.getMainLooper())
    private var exitScheduled = false

    /** 仅 `:web` 进程安装 Activity 存活计数监听；主进程不装，零开销。 */
    fun install(app: Application) {
        if (!MyBLBLApplication.isWebProcess()) return
        try {
            app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                    try {
                        aliveCount.incrementAndGet()
                        // 有新页面存活（含配置变更重建的新实例），取消待执行的杀进程
                        cancelScheduledExit()
                    } catch (t: Throwable) {
                        AppLog.w(TAG, "onActivityCreated failed", t)
                    }
                }

                override fun onActivityDestroyed(activity: Activity) {
                    try {
                        aliveCount.decrementAndGet()
                        // 配置变更重建：旧实例销毁不触发退出检查，等新实例 created +1
                        if (!activity.isChangingConfigurations) checkAndScheduleExit(activity)
                    } catch (t: Throwable) {
                        AppLog.w(TAG, "onActivityDestroyed failed", t)
                    }
                }

                override fun onActivityStarted(activity: Activity) {}
                override fun onActivityResumed(activity: Activity) {}
                override fun onActivityPaused(activity: Activity) {}
                override fun onActivityStopped(activity: Activity) {}
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            })
        } catch (t: Throwable) {
            AppLog.w(TAG, "install failed", t)
        }
    }

    /**
     * `:web` 进程内「存活页面为 0 且无运行中的播放服务」时，延迟 [EXIT_DELAY_MS] 自杀整个进程。
     * 由最后一个 Activity destroy 触发；播放服务 onDestroy 改走 [exitIfIdleNow]（同步，不延迟）。
     */
    fun checkAndScheduleExit(context: Context) {
        // 主进程零行为：空壳自杀只属于 :web 进程
        if (!MyBLBLApplication.isWebProcess()) return
        try {
            if (aliveCount.get() > 0) return
            // 播放服务仍在运行（companion.instance 非空）时不能杀，否则打断后台播放
            if (PlaybackService.hasRunningInstance()) return
            if (exitScheduled) return
            exitScheduled = true
            AppLog.i(TAG, "web process idle, exit in ${EXIT_DELAY_MS}ms")
            handler.postDelayed({
                // 到点双重校验（正常已被 onActivityCreated 取消，这里兜住条件变化）
                if (aliveCount.get() == 0 && !PlaybackService.hasRunningInstance()) {
                    Process.killProcess(Process.myPid())
                }
                exitScheduled = false
            }, EXIT_DELAY_MS)
        } catch (t: Throwable) {
            exitScheduled = false
            AppLog.w(TAG, "checkAndScheduleExit failed", t)
        }
    }

    /**
     * 同步退出入口：`:web` 进程且「存活页面为 0 且无运行中的播放服务」时立即自杀，不延迟。
     * 供播放服务 onDestroy 使用——服务销毁后进程随即进入缓存态可能被系统冻结，
     * 延迟退出可能永远跑不到；此时没有任何界面在退出动画中，直接退出是安全的。
     */
    fun exitIfIdleNow(context: Context) {
        // 主进程零行为：空壳自杀只属于 :web 进程
        if (!MyBLBLApplication.isWebProcess()) return
        try {
            if (aliveCount.get() == 0 && !PlaybackService.hasRunningInstance()) {
                AppLog.i(TAG, "web process idle, exit now")
                Process.killProcess(Process.myPid())
            }
        } catch (t: Throwable) {
            AppLog.w(TAG, "exitIfIdleNow failed", t)
        }
    }

    private fun cancelScheduledExit() {
        if (exitScheduled) {
            exitScheduled = false
            handler.removeCallbacksAndMessages(null)
        }
    }
}
