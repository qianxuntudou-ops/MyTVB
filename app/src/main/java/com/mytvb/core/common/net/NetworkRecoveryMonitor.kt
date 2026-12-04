package com.mytvb.core.common.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.SystemClock
import com.mytvb.core.common.log.AppLog

/**
 * 监听系统网络从"不可用/未验证"恢复为"已验证可用"的时刻。
 *
 * 电视盒子开机自启动场景下，app 常常先于 DHCP/DNS 就绪启动，首屏请求全部
 * UnknownHostException 失败；系统网络就绪后框架不会主动通知页面重试，用户只能
 * 手动重启。此监听只在 VALIDATED 状态从无到有的跳变时回调一次（带 3s 防抖），
 * 由调用方决定触发哪些重试。
 */
object NetworkRecoveryMonitor {

    private const val TAG = "NetworkRecovery"
    private const val MIN_DISPATCH_INTERVAL_MS = 3000L

    // recreate 的时序是「新实例 initView(start) 先于旧实例 onDestroy(stop)」。
    // 用同一把锁 + 「注册记录归属 owner」保证：注销的永远是 owner 自己注册的那个
    // callback，旧实例迟到的 stop 不会误拆新实例的注册。
    private val lock = Any()

    @Volatile
    private var started = false

    @Volatile
    private var hasValidatedNetwork = false

    @Volatile
    private var lastDispatchMs = 0L

    /** 当前注册的归属标识（调用方传自身，如 Activity 实例），与注册记录同锁读写。 */
    private var registeredOwner: Any? = null
    private var registeredCm: ConnectivityManager? = null
    private var registeredCallback: ConnectivityManager.NetworkCallback? = null

    fun start(context: Context, owner: Any, onRecovered: () -> Unit) {
        synchronized(lock) {
            if (started && registeredOwner === owner) {
                return
            }
            val cm = context.applicationContext
                .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm == null) {
                AppLog.w(TAG, "start: ConnectivityManager unavailable")
                return
            }
            // owner 变了（Activity recreate）：先注销上一个 owner 的 callback 再注册新的，
            // 否则旧 callback 持着已销毁页面的回调 lambda，旧实例永远无法释放。
            unregisterLocked()
            started = true
            registeredOwner = owner
            registeredCm = cm
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    AppLog.i(TAG, "onAvailable $network validated=$hasValidatedNetwork")
                }

                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities
                ) {
                    if (!networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                        return
                    }
                    if (hasValidatedNetwork) {
                        return
                    }
                    hasValidatedNetwork = true
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastDispatchMs < MIN_DISPATCH_INTERVAL_MS) {
                        return
                    }
                    lastDispatchMs = now
                    AppLog.i(TAG, "network recovered (validated), dispatching")
                    onRecovered()
                }

                override fun onLost(network: Network) {
                    AppLog.i(TAG, "onLost $network")
                    // 多网络场景下丢一个不代表全部失联，重查当前活动网络
                    val active = cm.activeNetwork
                    hasValidatedNetwork = active != null &&
                        cm.getNetworkCapabilities(active)
                            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
                }
            }
            registeredCallback = callback
            cm.registerNetworkCallback(request, callback)
            AppLog.i(TAG, "started")
        }
    }

    /**
     * 与 [start] 成对的注销入口：只注销 owner 自己名下的注册（owner 不匹配直接忽略）。
     * 持有回调 lambda 的页面销毁时必须调用，否则 callback 会把已销毁页面钉在内存里。
     */
    fun stop(owner: Any) {
        synchronized(lock) {
            if (registeredOwner !== owner) {
                return
            }
            unregisterLocked()
        }
    }

    /** 必须持锁调用：清空注册记录并复位 [started]，让下一次 start 能重新注册。 */
    private fun unregisterLocked() {
        val cm = registeredCm
        val callback = registeredCallback
        if (cm != null && callback != null) {
            runCatching { cm.unregisterNetworkCallback(callback) }
                .onFailure { AppLog.w(TAG, "unregisterNetworkCallback failed", it) }
        }
        registeredOwner = null
        registeredCm = null
        registeredCallback = null
        started = false
    }
}
