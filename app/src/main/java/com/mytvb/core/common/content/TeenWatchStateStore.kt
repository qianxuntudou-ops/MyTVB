@file:Suppress("SpellCheckingInspection")

package com.mytvb.core.common.content

import android.content.Context
import android.util.AtomicFile
import com.mytvb.core.common.settings.AppSettingsDataStore
import org.koin.mp.KoinPlatform
import java.io.FileNotFoundException
import java.io.File
import java.nio.ByteBuffer

/**
 * 青少年模式观看计时状态的跨进程持久化存储（独立小文件）。
 *
 * 为什么独立于 app_settings：app_settings 是单进程 DataStore，主进程与 `:web` 进程
 * （CCTV 直播页 MarmotLiveActivity）都会写，整文件写会互相覆盖；改为各进程每次
 * 读写都直接走本文件，天然同步、无进程间消息。
 *
 * 文件格式（filesDir/teen_watch_state，12 字节定长，依次三个 Long）：
 * - normal_ms：累计观看毫秒（达到观看上限的依据）
 * - psas_ms：公益广告累计毫秒（达到广告间隔的依据）
 * - rest_start_ms：休息开始墙钟戳，0 = 不在休息
 *
 * 不做任何进程内缓存：每个「读 → 改 → 写」序列由调用方在同一次同步调用里完成
 * （先读最新值，修改后立即写回），避免用陈旧值覆盖另一进程刚写入的进度。
 */
object TeenWatchStateStore {

    /** 三个状态值，与文件中的三个 Long 一一对应。 */
    data class State(
        val normalMs: Long,
        val psasMs: Long,
        val restStartMs: Long,
    )

    private const val FILE_NAME = "teen_watch_state"
    private const val BYTES = 12

    // 旧版存在 app_settings 的 key，仅用于首次迁移读初值（不删旧 key）
    private const val LEGACY_KEY_ACCUMULATED_MS = "teen_accumulated_ms"
    private const val LEGACY_KEY_REST_START_MS = "teen_rest_start_ms"
    private const val LEGACY_KEY_PSAS_ACCUMULATED_MS = "teen_psas_accumulated_ms"

    private val appSettings: AppSettingsDataStore get() = KoinPlatform.getKoin().get()

    /** 读当前状态；文件不存在时从 app_settings 旧 key 迁移初值；解析失败或 IO 异常返回全 0 且不抛。读写都在调用线程同步完成。 */
    fun read(context: Context): State {
        return try {
            val bytes = AtomicFile(File(context.filesDir, FILE_NAME)).readFully()
            if (bytes.size != BYTES) {
                // 长度不符视为文件损坏，返回全 0，避免脏数据误触发休息
                State(0L, 0L, 0L)
            } else {
                val buf = ByteBuffer.wrap(bytes)
                State(buf.long, buf.long, buf.long)
            }
        } catch (e: FileNotFoundException) {
            // 首次（文件不存在）：从 app_settings 旧 key 只读出初值并写入文件（迁移只读 DataStore、不删旧 key）
            migrateFromLegacy(context)
        } catch (e: Exception) {
            // 解析失败或 IO 异常：返回全 0 且不抛，青少年计时异常不应影响播放
            State(0L, 0L, 0L)
        }
    }

    /** 写当前状态，AtomicFile 保证原子写（先写 .new 再改名，断电不留半个文件）；失败吞掉不抛。 */
    fun write(context: Context, state: State) {
        val atomic = AtomicFile(File(context.filesDir, FILE_NAME))
        try {
            val buf = ByteBuffer.allocate(BYTES)
            buf.putLong(state.normalMs)
            buf.putLong(state.psasMs)
            buf.putLong(state.restStartMs)
            val out = atomic.startWrite()
            try {
                out.write(buf.array())
                atomic.finishWrite(out)
            } catch (e: Exception) {
                atomic.failWrite(out)
            }
        } catch (e: Exception) {
            // 写失败静默：调用方（播放 tick 等）不应因磁盘异常中断
        }
    }

    /** 首次迁移：从 app_settings 旧 key 读出初值落盘并返回（旧 key 保留不删，其他读方仍可用）。 */
    private fun migrateFromLegacy(context: Context): State {
        val state = State(
            normalMs = appSettings.getCachedInt(LEGACY_KEY_ACCUMULATED_MS, 0).toLong(),
            psasMs = appSettings.getCachedInt(LEGACY_KEY_PSAS_ACCUMULATED_MS, 0).toLong(),
            restStartMs = appSettings.getCachedLong(LEGACY_KEY_REST_START_MS, 0L),
        )
        write(context, state)
        return state
    }
}
