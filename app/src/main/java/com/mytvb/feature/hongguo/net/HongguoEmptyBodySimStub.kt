package com.mytvb.feature.hongguo.net

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.mytvb.BuildConfig
import com.mytvb.core.common.log.AppLog

/**
 * 红果播放空 body 模拟桩（仅 debug 构建）：把 player/v1（preload 同构路共用拦截点）
 * 响应模拟成 HTTP 200 空 body，驱动「持续空 body → 全新身份换号」自愈链在无真实拉黑
 * 的环境下端到端验证（身份注册仍走真网，只有播放响应被替换）。参照起播零帧模拟桩
 * （ZeroFrameSimStub，8027c990）先例。
 *
 * 注入与解除（receiver 仅 debug 注册，RECEIVER_EXPORTED 收 adb shell 广播）：
 * - 开：`adb shell am broadcast -a debug.mytvb.sim_hongguo_empty_body`
 * - 关：`adb shell am broadcast -a debug.mytvb.sim_hongguo_empty_body_off`
 *   （或直接重启进程——flag 是内存态，进程死亡即清，无持久化残留）。
 *
 * release 构建：BuildConfig.DEBUG 为编译期常量，[isActive] 恒 false（请求路径零分支
 * 开销由第一次短路保证）、注册入口 no-op，产品路径零影响。
 */
object HongguoEmptyBodySimStub {

    private const val TAG = "Hongguo"

    /** debug 广播 action：开启空 body 模拟。 */
    const val ACTION_SIM_EMPTY_BODY_ON = "debug.mytvb.sim_hongguo_empty_body"

    /** debug 广播 action：关闭空 body 模拟（不重启进程时用）。 */
    const val ACTION_SIM_EMPTY_BODY_OFF = "debug.mytvb.sim_hongguo_empty_body_off"

    @Volatile
    private var enabled = false

    /** 桩是否生效（debug 构建且已注入）。 */
    fun isActive(): Boolean = BuildConfig.DEBUG && enabled

    fun activate(source: String) {
        if (!BuildConfig.DEBUG) return
        enabled = true
        AppLog.w(TAG, "empty_body_sim activated source=$source (player/v1 responses simulated as 200 empty body)")
    }

    /** 解除模拟。幂等；未生效时 no-op 不刷日志。 */
    fun clear(reason: String) {
        if (!BuildConfig.DEBUG || !enabled) return
        enabled = false
        AppLog.w(TAG, "empty_body_sim cleared reason=$reason")
    }

    /**
     * HongguoPlay.player/v1 拦截点：返回 true 表示本次请求不发网络、按「HTTP 200 空
     * body」进入既有熔断/拉黑链（熔断计数与真实空响应完全同路）。
     */
    fun shouldSimulateEmptyBody(path: String): Boolean {
        if (!isActive()) return false
        AppLog.w(TAG, "empty_body_sim intercept path=$path -> simulate 200 empty body")
        return true
    }

    /** debug-only 注册 adb 广播接收器（release 不注册，照 ZeroFrameSimStub 惯例）。
     *  Application.onCreate 主进程调用一次，随进程生命周期，无需注销。 */
    fun registerDebugReceiver(context: Context) {
        if (!BuildConfig.DEBUG) return
        ContextCompat.registerReceiver(
            context,
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    when (intent.action) {
                        ACTION_SIM_EMPTY_BODY_ON -> activate("broadcast")
                        ACTION_SIM_EMPTY_BODY_OFF -> clear("broadcast")
                    }
                }
            },
            IntentFilter(ACTION_SIM_EMPTY_BODY_ON).apply { addAction(ACTION_SIM_EMPTY_BODY_OFF) },
            ContextCompat.RECEIVER_EXPORTED
        )
        AppLog.i(TAG, "empty_body_sim debug receiver registered action=$ACTION_SIM_EMPTY_BODY_ON")
    }
}
