package com.mytvb.feature.radio.data

import com.mytvb.core.common.log.AppLog
import com.mytvb.core.common.settings.AppSettingsDataStore
import com.mytvb.feature.radio.model.RadioStation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.koin.mp.KoinPlatform

/** 收藏持久化抽象，生产实现走 AppSettingsDataStore 的 StringSet。 */
interface RadioFavoriteStorage {
    suspend fun read(): Set<String>
    fun write(value: Set<String>)
}

/** 生产实现：key "radio_favorites"；读必须用挂起版 getStringSet（缓存未就绪时同步读会拿到空集）。 */
class DataStoreFavoriteStorage : RadioFavoriteStorage {
    private val appSettings: AppSettingsDataStore get() = KoinPlatform.getKoin().get()

    override suspend fun read(): Set<String> = appSettings.getStringSet(KEY_RADIO_FAVORITES)

    override fun write(value: Set<String>) {
        appSettings.putStringSetBlocking(KEY_RADIO_FAVORITES, value)
    }

    companion object {
        private const val KEY_RADIO_FAVORITES = "radio_favorites"
    }
}

class RadioFavoriteStore(
    private val storage: RadioFavoriteStorage,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    companion object {
        private const val TAG = "RadioFavoriteStore"

        /** 写磁盘走 IO 线程。 */
        val instance: RadioFavoriteStore by lazy { RadioFavoriteStore(DataStoreFavoriteStorage()) }
    }

    private val mutex = Mutex()
    private var loaded = false
    private val entries = ArrayList<Pair<Long, RadioStation>>()

    /** 全部收藏，最近收藏在前；首次读挂起等 DataStore 就绪并缓存到内存 */
    suspend fun all(): List<RadioStation> = mutex.withLock {
        ensureLoadedLocked()
        entries.map { it.second }
    }

    suspend fun isFavorite(id: String): Boolean = mutex.withLock {
        ensureLoadedLocked()
        entries.any { it.second.id == id }
    }

    suspend fun add(station: RadioStation) {
        mutex.withLock {
            ensureLoadedLocked()
            val updated = entries.filterNotTo(ArrayList(entries.size + 1)) { it.second.id == station.id }
            updated.add(0, clock() to station)
            updated.sortByDescending { it.first }
            persistLocked(updated)
            entries.clear()
            entries.addAll(updated)
        }
    }

    suspend fun remove(id: String) {
        mutex.withLock {
            ensureLoadedLocked()
            if (entries.none { it.second.id == id }) return
            val updated = entries.filterNotTo(ArrayList(entries.size)) { it.second.id == id }
            persistLocked(updated)
            entries.clear()
            entries.addAll(updated)
        }
    }

    /** 返回切换后的状态（true = 已收藏） */
    suspend fun toggle(station: RadioStation): Boolean = mutex.withLock {
        ensureLoadedLocked()
        val existed = entries.any { it.second.id == station.id }
        val updated = entries.filterNotTo(ArrayList(entries.size + 1)) { it.second.id == station.id }
        val nowFavorite = if (existed) {
            false
        } else {
            updated.add(0, clock() to station)
            updated.sortByDescending { it.first }
            true
        }
        persistLocked(updated)
        entries.clear()
        entries.addAll(updated)
        nowFavorite
    }

    private suspend fun ensureLoadedLocked() {
        if (loaded) return
        val rawSet = storage.read()
        val byId = LinkedHashMap<String, Pair<Long, RadioStation>>()
        for (raw in rawSet) {
            val parsed = RadioJson.favoriteFromJson(raw)
            if (parsed == null) {
                AppLog.w(TAG, "跳过损坏的收藏记录")
                continue
            }
            val existing = byId[parsed.second.id]
            if (existing == null || parsed.first > existing.first) {
                byId[parsed.second.id] = parsed
            }
        }
        entries.clear()
        entries.addAll(byId.values.sortedByDescending { it.first })
        loaded = true
    }

    private suspend fun persistLocked(target: List<Pair<Long, RadioStation>>) {
        val serialized = target.mapTo(LinkedHashSet(target.size)) { (addedAt, station) ->
            RadioJson.favoriteToJson(addedAt, station)
        }
        withContext(Dispatchers.IO + NonCancellable) {
            storage.write(serialized)
        }
    }
}
