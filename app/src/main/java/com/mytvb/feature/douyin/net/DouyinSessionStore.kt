package com.mytvb.feature.douyin.net

import android.content.Context
import android.content.SharedPreferences

/**
 * 抖音 web 会话令牌的字符串存取（ttwid / msToken / verifyFp / loginCookie，键名见
 * [DouyinClient] companion）。实现方自行负责持久化时机与线程安全。
 */
interface DouyinSessionStore {
    fun get(key: String): String?

    fun put(key: String, value: String)
}

/** 进程内内存实现；探针测试与无持久化场景用。 */
class InMemoryDouyinSessionStore : DouyinSessionStore {

    private val map = HashMap<String, String>()

    @Synchronized
    override fun get(key: String): String? = map[key]

    @Synchronized
    override fun put(key: String, value: String) {
        map[key] = value
    }
}

/**
 * Android SharedPreferences 持久化实现：独立文件 `douyin_session`，不与 B 站、红果
 * 共享。put 即写盘（apply 异步落盘，进程存活期内立即可读），SharedPreferences 自身
 * 线程安全。
 */
class PrefsDouyinSessionStore(context: Context) : DouyinSessionStore {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    override fun get(key: String): String? = prefs.getString(key, null)

    override fun put(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    private companion object {
        /** 独立 prefs 文件名，与 app 内其它模块（B 站、红果）隔离。 */
        const val FILE_NAME = "douyin_session"
    }
}
