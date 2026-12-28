package com.mytvb.feature.player.progress

import android.content.Context
import android.content.SharedPreferences
import com.mytvb.network.NetworkManager
import java.util.concurrent.ConcurrentHashMap

/**
 * 播放进度本地双 key 存储：
 * - `"bvid#cid"` 精确键：播放器内按分 P 区分，续播读取优先；
 * - `"bvid"` 兜底键：UP 空间等拿不到 cid 的入口显示进度用。
 *
 * 键按登录账号隔离（[scopedKey]）：已登录加 `{mid}|` 前缀，未登录保持原样
 * （兼容存量游客数据）；已登录用户的存量无前缀进度不再读取（续播另有云端
 * 历史兜底），不做迁移。
 *
 * 写入/删除成对维护；超过 95% 视为看完在 save 路径直接双 key 清除，
 * 读取侧无需再特判"看完"。调用方集中在主线程（播放心跳 tick / 列表装配）。
 */
object PlaybackProgressStore {

    private const val PREFS_NAME = "video_progress"
    private const val MIN_PROGRESS_TO_SAVE_MS = 5_000L
    private const val MAX_PERCENT_TO_RESTORE = 0.95f
    // 每视频最多 2 个 key，4096 条可覆盖极长观看历史
    private const val MAX_CACHED_ENTRIES = 4096
    // bvid → 最后观看分P cid；与进度 key 同库不同前缀，避免和 "bvid" / "bvid#cid" 冲突
    private const val LAST_PAGE_KEY_PREFIX = "last_page:"

    /** 当前 mid 来源（可注入，JVM 单测用替身）；null/非正 = 未登录，键不加前缀 */
    internal var currentMidProvider: () -> Long? = { NetworkManager.currentMid() }

    private data class ProgressEntry(val positionMs: Long, val savedAtMs: Long)

    private var prefs: SharedPreferences? = null
    private val memoryCache = ConcurrentHashMap<String, ProgressEntry>()
    private val lastPageCache = ConcurrentHashMap<String, Long>()

    /**
     * 键的账号隔离统一入口：已登录（mid>0）返回 `{mid}|{rawKey}`，未登录原样返回。
     * 所有内存缓存与 SP 读写必须经它取键，保证读写两侧一致。
     */
    private fun scopedKey(rawKey: String): String {
        val mid = currentMidProvider()?.takeIf { it > 0L } ?: return rawKey
        return "$mid|$rawKey"
    }

    /** Application 启动时同步装载（文件小、毫秒级），未 init 时读写均安全 no-op。 */
    fun init(context: Context) {
        if (prefs != null) return
        attach(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
    }

    internal fun attach(sharedPreferences: SharedPreferences) {
        prefs = sharedPreferences
        memoryCache.clear()
        lastPageCache.clear()
        // savedAtMs 只用于淘汰排序不落盘；装载顺序即写入顺序。
        // SP 键已含账号前缀（mid|bvid…），剥掉 last_page 前缀后原样作缓存键，
        // 与读侧 scopedKey 取键一致；存量无前缀键在已登录态自然读不到（不迁移）。
        var loadOrder = 0L
        sharedPreferences.all.forEach { (key, value) ->
            val stored = (value as? Long) ?: return@forEach
            if (key.startsWith(LAST_PAGE_KEY_PREFIX)) {
                lastPageCache[key.removePrefix(LAST_PAGE_KEY_PREFIX)] = stored
            } else {
                memoryCache[key] = ProgressEntry(stored, loadOrder++)
            }
        }
    }

    fun savePosition(bvid: String, cid: Long, positionMs: Long, durationMs: Long) {
        if (bvid.isBlank()) return
        // 「上次观看的分P」即使只看了几秒也要记：它是稿件级入口（首页卡片/详情页大封面）
        // 续播时定位 P 的唯一依据，不能挂在 5 秒进度门槛后面（issue#190 3-3）。
        rememberWatchedPage(bvid, cid)
        if (positionMs < MIN_PROGRESS_TO_SAVE_MS) return
        if (durationMs > 0 && positionMs.toFloat() / durationMs.toFloat() > MAX_PERCENT_TO_RESTORE) {
            // 视为看完：双 key 一起清除，卡片不再显示、续播归零
            clearPosition(bvid, cid)
            return
        }
        val now = System.currentTimeMillis()
        val exactKey = exactKey(bvid, cid)
        val fallbackKey = scopedKey(bvid)
        if (cid > 0) {
            memoryCache[exactKey] = ProgressEntry(positionMs, now)
            memoryCache[fallbackKey] = ProgressEntry(positionMs, now)
        } else {
            memoryCache[fallbackKey] = ProgressEntry(positionMs, now)
        }
        evictOldestIfNeeded()
        val editor = prefs?.edit() ?: return
        editor.putLong(fallbackKey, positionMs)
        if (cid > 0) editor.putLong(exactKey, positionMs)
        editor.apply()
    }

    /**
     * cid>0 时只查精确键，miss 即无进度返回 0；cid=0（UP 空间等拿不到 cid 的入口）用 bvid 兜底键。
     * 精确键 miss 不得回落兜底键：多P稿件所有分P共用 bvid，savePath 会把最后观看分P的进度
     * 写进兜底键，回落会把旧分P进度串给从未看过的分P（issue#112：切集起播跳到上一集位置）。
     */
    fun getPosition(bvid: String, cid: Long = 0L): Long {
        if (bvid.isBlank()) return 0L
        if (cid > 0) {
            return memoryCache[exactKey(bvid, cid)]?.positionMs ?: 0L
        }
        return memoryCache[scopedKey(bvid)]?.positionMs ?: 0L
    }

    /**
     * 该稿件最后观看的分P cid（多P稿件所有分P共用 bvid）。
     * 供稿件级入口（首页卡片、详情页顶部播放）在没带明确分P cid 时定位续播分P；
     * 明确点选某一 P 的入口不要调用它覆盖用户意图。
     */
    fun getLastWatchedCid(bvid: String): Long =
        if (bvid.isBlank()) 0L else lastPageCache[scopedKey(bvid)] ?: 0L

    /** 记录该稿件最后观看的分P（不要求达到进度落盘门槛）。 */
    fun rememberWatchedPage(bvid: String, cid: Long) {
        if (bvid.isBlank()) return
        rememberLastPage(bvid, cid)
    }

    private fun rememberLastPage(bvid: String, cid: Long) {
        if (cid <= 0L) return
        val pageKey = scopedKey(bvid)
        val previous = lastPageCache.put(pageKey, cid)
        if (previous == cid) return
        prefs?.edit()?.putLong(LAST_PAGE_KEY_PREFIX + pageKey, cid)?.apply()
    }

    fun clearPosition(bvid: String, cid: Long = 0L) {
        val fallbackKey = scopedKey(bvid)
        memoryCache.remove(fallbackKey)
        val editor = prefs?.edit() ?: run {
            return
        }
        editor.remove(fallbackKey)
        if (cid > 0) {
            val exactKey = exactKey(bvid, cid)
            memoryCache.remove(exactKey)
            editor.remove(exactKey)
        }
        editor.apply()
    }

    /** 超上限时按写入时间淘汰最旧条目（读不刷新时间戳，非严格 LRU）。 */
    private fun evictOldestIfNeeded() {
        val overflow = memoryCache.size - MAX_CACHED_ENTRIES
        if (overflow <= 0) return
        val evictKeys = memoryCache.entries
            .sortedBy { it.value.savedAtMs }
            .take(overflow)
            .map { it.key }
        val editor = prefs?.edit()
        evictKeys.forEach { key ->
            memoryCache.remove(key)
            editor?.remove(key)
        }
        editor?.apply()
    }

    /** 精确键 = 账号作用域后的 `"{mid}|{bvid}#{cid}"`（未登录无前缀） */
    private fun exactKey(bvid: String, cid: Long): String = scopedKey("$bvid#$cid")
}
