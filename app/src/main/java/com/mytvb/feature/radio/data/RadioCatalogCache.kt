package com.mytvb.feature.radio.data

import android.content.Context
import com.mytvb.core.common.log.AppLog
import org.koin.mp.KoinPlatform
import java.io.File

class RadioCatalogCache(private val dir: File) {

    companion object {
        private const val TAG = "RadioCatalogCache"

        val instance: RadioCatalogCache by lazy {
            val appContext = KoinPlatform.getKoin().get<Context>()
            RadioCatalogCache(File(appContext.filesDir, "radio_catalog"))
        }
    }

    /** 文件不存在 / 损坏 / 解析失败 → null */
    fun read(key: String): CachedCatalog? {
        val file = File(dir, "$key.json")
        if (!file.isFile) return null
        return try {
            RadioJson.catalogFromJson(file.readText(Charsets.UTF_8))
        } catch (e: Exception) {
            AppLog.w(TAG, "读取缓存失败: key=$key", e)
            null
        }
    }

    /** 写临时文件后 rename 覆盖（原子）；写失败只打 AppLog.w 不抛 */
    fun write(key: String, entry: CachedCatalog) {
        var tmp: File? = null
        try {
            if (!dir.exists()) {
                dir.mkdirs()
            }
            val target = File(dir, "$key.json")
            val tmpFile = File(dir, "$key.json.tmp.${System.nanoTime()}").also { tmp = it }
            tmpFile.writeText(RadioJson.catalogToJson(entry), Charsets.UTF_8)
            if (!tmpFile.renameTo(target)) {
                // Windows JVM 下目标文件已存在时 File.renameTo 返回 false，删旧后重试
                if (target.exists()) {
                    target.delete()
                }
                if (!tmpFile.renameTo(target)) {
                    tmpFile.delete()
                    AppLog.w(TAG, "写入缓存覆盖失败: key=$key")
                }
            }
        } catch (e: Exception) {
            tmp?.delete()
            AppLog.w(TAG, "写入缓存失败: key=$key", e)
        }
    }
}
