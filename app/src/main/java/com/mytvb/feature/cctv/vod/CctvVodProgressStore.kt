package com.mytvb.feature.cctv.vod

import android.content.Context
import android.util.Xml
import com.mytvb.MyBLBLApplication
import org.xmlpull.v1.XmlPullParser
import java.io.File

/**
 * 央视点播的本地播放进度。
 *
 * 官方播放器不留观看进度（每集每次打开都从片头开始），所以自己存：按
 * 「专辑 id + 集号」记录毫秒位置，下次进同一集时续播。
 * 接近片尾视为看完，直接把记录清掉（避免下次进来停在片尾）。
 */
object CctvVodProgressStore {

    private const val PREF_NAME = "cctv_vod_progress"
    private const val KEY_PREFIX = "ep_"
    private const val KEY_LAST_PREFIX = "last_"

    /** 距片尾不足这个时长就算看完。 */
    private const val NEAR_END_MS = 30_000L

    /** 前 5 秒内不记（片头/误触没必要留进度）。 */
    private const val MIN_SAVE_MS = 5_000L

    /** 区分「磁盘 XML 完整解析但无此 key」与「文件缺失/解析失败（返回 null）」。 */
    private val KEY_ABSENT = Any()

    fun save(context: Context, albumId: String, episodeIndex: Int, positionMs: Long, durationMs: Long) {
        if (albumId.isBlank() || episodeIndex <= 0) return
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val key = keyOf(albumId, episodeIndex)
        // 「最近播放到哪集」独立于分集进度记录：临近片尾的进度会被清掉，
        // 但详情页仍要靠它定位上次观看的集。
        prefs.edit().putInt(lastKeyOf(albumId), episodeIndex).apply()
        when {
            durationMs > 0 && positionMs >= durationMs - NEAR_END_MS ->
                prefs.edit().remove(key).apply()
            positionMs < MIN_SAVE_MS ->
                prefs.edit().remove(key).apply()
            else ->
                prefs.edit().putLong(key, positionMs).apply()
        }
    }

    /** 返回该集的上次播放位置（毫秒），没有记录返回 0。 */
    fun load(context: Context, albumId: String, episodeIndex: Int): Long {
        if (albumId.isBlank() || episodeIndex <= 0) return 0L
        val key = keyOf(albumId, episodeIndex)
        // CctvVodPlayerActivity 在 :web 进程写本 SP，主进程直读磁盘 XML 绕过进程内 SP 缓存
        if (!MyBLBLApplication.isWebProcess()) {
            when (val value = readFromDisk(context, key)) {
                is Long -> return value
                KEY_ABSENT -> return 0L
                null -> Unit // 磁盘文件缺失或解析失败，回退 SP 实例
                else -> return 0L
            }
        }
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return prefs.getLong(key, 0L)
    }

    fun clear(context: Context, albumId: String, episodeIndex: Int) {
        if (albumId.isBlank() || episodeIndex <= 0) return
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().remove(keyOf(albumId, episodeIndex)).apply()
    }

    /** 该专辑最近一次播放的集号，没看过返回 0。 */
    fun loadLastEpisode(context: Context, albumId: String): Int {
        if (albumId.isBlank()) return 0
        val key = lastKeyOf(albumId)
        // CctvVodPlayerActivity 在 :web 进程写本 SP，主进程直读磁盘 XML 绕过进程内 SP 缓存
        if (!MyBLBLApplication.isWebProcess()) {
            when (val value = readFromDisk(context, key)) {
                is Int -> return value
                KEY_ABSENT -> return 0
                null -> Unit // 磁盘文件缺失或解析失败，回退 SP 实例
                else -> return 0
            }
        }
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return prefs.getInt(key, 0)
    }

    private fun prefsXmlFile(context: Context): File? {
        val appContext = context.applicationContext ?: context
        val dataDir = appContext.applicationInfo?.dataDir?.takeIf { it.isNotBlank() }?.let(::File)
            ?: appContext.filesDir?.parentFile
            ?: return null
        return File(File(dataDir, "shared_prefs"), "$PREF_NAME.xml")
    }

    /**
     * 直接解析 `shared_prefs/cctv_vod_progress.xml` 获取指定 key 的最新磁盘值。
     * 文件不存在或解析失败返回 null；文件完整但未找到该 key 返回 [KEY_ABSENT]。
     */
    private fun readFromDisk(context: Context, key: String): Any? {
        val file = prefsXmlFile(context) ?: return null
        if (!file.isFile) return null
        return try {
            file.inputStream().buffered().use { input ->
                val parser = Xml.newPullParser()
                parser.setInput(input, null)
                var inMap = false
                var sawMapEnd = false
                var event = parser.eventType
                while (event != XmlPullParser.END_DOCUMENT) {
                    when (event) {
                        XmlPullParser.START_TAG -> {
                            val depth = parser.depth
                            val tag = parser.name
                            if (depth == 1 && tag == "map") {
                                inMap = true
                            } else if (inMap && depth == 2 && parser.getAttributeValue(null, "name") == key) {
                                return@use parseXmlValue(parser, tag)
                            }
                        }
                        XmlPullParser.END_TAG -> {
                            if (parser.depth == 1 && parser.name == "map") {
                                sawMapEnd = true
                                inMap = false
                            }
                        }
                    }
                    event = parser.next()
                }
                if (sawMapEnd) KEY_ABSENT else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseXmlValue(parser: XmlPullParser, tag: String?): Any? = when (tag) {
        "string" -> parser.nextText()
        "int" -> parser.getAttributeValue(null, "value")?.toIntOrNull()
        "long" -> parser.getAttributeValue(null, "value")?.toLongOrNull()
        "boolean" -> when (parser.getAttributeValue(null, "value")) {
            "true" -> true
            "false" -> false
            else -> null
        }
        "set" -> {
            val set = LinkedHashSet<String>()
            val setDepth = parser.depth
            var ev = parser.next()
            while (ev != XmlPullParser.END_DOCUMENT &&
                !(ev == XmlPullParser.END_TAG && parser.depth == setDepth)
            ) {
                if (ev == XmlPullParser.START_TAG &&
                    parser.depth == setDepth + 1 &&
                    parser.name == "string"
                ) {
                    set.add(parser.nextText())
                }
                ev = parser.next()
            }
            if (ev == XmlPullParser.END_TAG && parser.depth == setDepth) set else null
        }
        else -> null
    }

    private fun keyOf(albumId: String, episodeIndex: Int): String =
        "$KEY_PREFIX${albumId}_$episodeIndex"

    private fun lastKeyOf(albumId: String): String = "$KEY_LAST_PREFIX$albumId"
}
