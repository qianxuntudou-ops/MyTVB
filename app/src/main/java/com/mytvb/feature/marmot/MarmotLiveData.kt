package com.mytvb.feature.marmot

import com.mytvb.core.common.json.GsonHolder
import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.mytvb.core.common.log.AppLog
import com.mytvb.feature.marmot.domain.MarmotModels.DataWrapper
import com.mytvb.feature.marmot.domain.MarmotModels.Live
import com.mytvb.feature.marmot.domain.MarmotModels.Vod

/**
 * 频道数据管理与切台导航（对标参考 utao `UpdateService.initTvData` + `liveNext` + `FileUtil.readExt`）。
 *
 * - [load] 读取 APK 内置 tv-web 频道表（assets/tv2.json），构建 index/tag/url 三个导航 Map。
 * - [liveNext] 四向环形切台（up/down/left/right）。
 * - [readAssetText]/[openAssetStream] 读取 APK 内置 tv-web 资源（assets/tv-web，预置不变）。
 *
 * 【备用频道源（未启用）】：内置 tv2.json 供给全灭时的 Plan B 是
 * 备用直播源（涛涛TV 订阅存档，直链 m3u8 形态）——快照与逐步切换手册见
 * `docs/backup-live-source-README.md`；启用时在 [load] 的兜底链尾部接入解析合并
 * （模式参照 [mergeExtraChannels]），并在 `MarmotLiveActivity.playCurrent()` 补直链播放分支。
 *
 * 必须在 IO 线程调用 [load]。
 */
object MarmotLiveData {
    private const val TAG = "MarmotLiveData"
    private const val TV_JSON_PATH = "tv-web/js/cctv/tv2.json"
    private val gson = GsonHolder.DEFAULT

    /** key("tagIndex_detailIndex") → Vod */
    private val indexVodMap = HashMap<String, Vod>()
    /** tagIndex → 该分组最大 detailIndex */
    private val tagMaxMap = HashMap<Int, Int>()
    /** url → key */
    private val urlKeyMap = HashMap<String, String>()
    /** 全部分组 */
    private val lives = ArrayList<Live>()

    @Volatile
    private var loaded = false

    /**
     * 加载 tv.json 频道表并构建导航 Map。线程安全，重复调用只加载一次。
     * @return true 加载成功。
     */
    @Synchronized
    fun load(context: Context): Boolean {
        if (loaded) return true
        val assetsLen = runCatching {
            context.assets.open(TV_JSON_PATH).use { it.readBytes().size }
        }.getOrNull()
        AppLog.i(TAG, "load: assetsLen=$assetsLen")
        Log.i(TAG, "load: assetsLen=$assetsLen")

        val type = object : TypeToken<DataWrapper<Live>>() {}.type
        // tv-web 资源全部随 APK 内置、仅从 assets 读取（不再有云端热更新覆盖）。
        val list = parseTvTable(context, TV_JSON_PATH, type)
        if (list.isNullOrEmpty()) {
            AppLog.e(TAG, "频道表加载失败（assets 内置 tv2.json 不可用），assetsLen=$assetsLen")
            Log.e(TAG, "频道表加载失败（assets 内置 tv2.json 不可用）")
            return false
        }
        // 合并代码化补充频道（兜底：tv2.json 是 APK 预置表，
        // 央视频超清组 4K/8K/CGTN/剧场以代码表为准，按 URL 去重幂等）
        val mergedList = mergeExtraChannels(list)
        return try {
            indexVodMap.clear(); tagMaxMap.clear(); urlKeyMap.clear(); lives.clear()
            var i = 0
            for (life in mergedList) {
                var j = 0
                for (vod in life.vods) {
                    vod.tagIndex = i
                    vod.detailIndex = j
                    val key = "${i}_$j"
                    vod.key = key
                    indexVodMap[key] = vod
                    urlKeyMap[vod.url] = key
                    j++
                }
                tagMaxMap[i] = j - 1
                lives.add(life)
                i++
            }
            loaded = true
            AppLog.i(TAG, "已加载 ${lives.size} 个分组，${indexVodMap.size} 个频道")
            Log.i(TAG, "已加载 ${lives.size} 个分组，${indexVodMap.size} 个频道")
            true
        } catch (t: Throwable) {
            AppLog.e(TAG, "加载频道表失败: ${t.javaClass.simpleName}: ${t.message}", t)
            Log.e(TAG, "加载频道表失败", t)
            false
        }
    }

    /**
     * 从 assets 读取+解析+校验频道表。
     *
     * 把「读取+解析+校验」合并为一个原子单元，任一环节失败即返回 null，
     * 由 [load] 判定加载失败（tv2.json 为 APK 内置资源，不存在运行时覆盖）。
     *
     * @return 解析成功且非空返回分组列表；否则 null。
     */
    private fun parseTvTable(
        context: Context,
        path: String,
        type: java.lang.reflect.Type
    ): List<Live>? {
        val json = readAssets(context, path)
        if (json.isNullOrBlank()) {
            AppLog.w(TAG, "parseTvTable(assets): 内容为空或读取失败")
            return null
        }
        return try {
            val wrapper: DataWrapper<Live> = gson.fromJson(json, type)
            val list = wrapper.data
            if (list.isNullOrEmpty()) {
                // data 为空但未抛异常：典型是 Gson 反射不到字段（R8 keep 缺失），JSON 本身可能合法。
                // 打印 json 前缀以便区分「文件损坏」与「反射置 null」。
                AppLog.w(TAG, "parseTvTable(assets): data 为空（json 长度=${json.length} 前 80 字符=${json.take(80)}）")
                null
            } else {
                AppLog.i(TAG, "parseTvTable(assets): 解析成功 ${list.size} 个分组")
                list
            }
        } catch (t: Throwable) {
            AppLog.w(TAG, "parseTvTable(assets): 解析失败 ${t.javaClass.simpleName}: ${t.message}（json 前 80 字符=${json.take(80)}）", t)
            Log.w(TAG, "频道表解析失败(assets): ${t.message}")
            null
        }
    }

    /** 读 assets/<path>，不存在/读异常返回 null。 */
    private fun readAssets(context: Context, path: String): String? {
        return try {
            context.assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (t: Throwable) { null }
    }

    /** 全部分组（含 vods）。加载前调用返回空列表。 */
    fun getLives(): List<Live> = lives

    /**
     * 合并 [CctvExtraChannels] 补充频道到「央视频超清」组（组不存在则新建追加到表尾，
     * 排在少儿组之后；存在则按 URL 去重后并入）。幂等：tv2.json 已含这些频道时不重复加。
     */
    private fun mergeExtraChannels(list: List<Live>): MutableList<Live> {
        if (CctvExtraChannels.EXTRA_CHANNELS.isEmpty()) return toMutableList(list)
        val existingUrls = list.flatMap { it.vods }.map { it.url }.toHashSet()
        val toAdd = CctvExtraChannels.EXTRA_CHANNELS.filter { it.url !in existingUrls }
        if (toAdd.isEmpty()) return toMutableList(list)
        val out: MutableList<Live> = toMutableList(list)
        val group = out.firstOrNull { it.name == CctvExtraChannels.GROUP_NAME || it.name == "央视源2" }
        if (group != null) {
            // 组名不改（Live.name 为 val）：旧数据名「央视源2」由 MarmotLiveActivity 显示层统一为「央视频超清」
            group.vods.addAll(toAdd)
        } else {
            out.add(
                Live(tag = "ysp", name = CctvExtraChannels.GROUP_NAME, index = out.size,
                    vods = toAdd.toMutableList())
            )
        }
        AppLog.i(TAG, "mergeExtraChannels: 合并补充频道 ${toAdd.size} 条（代码化兜底）")
        return out
    }

    private fun toMutableList(list: List<Live>): MutableList<Live> =
        (list as? MutableList<Live>) ?: ArrayList(list)

    /** 按 key 取频道。 */
    fun getByKey(key: String): Vod? = indexVodMap[key]

    /** 按 url 取频道。 */
    fun getByUrl(url: String): Vod? = urlKeyMap[url]?.let { indexVodMap[it] }

    /**
     * 计算下一频道 key（对应参考 `UpdateService.liveNext`）。
     * @param tagIndexNow 当前分组索引
     * @param detailIndexNow 当前频道索引
     * @param direction up/down/left/right
     */
    fun liveNext(tagIndexNow: Int, detailIndexNow: Int, direction: String): String {
        return when (direction) {
            "up" -> {
                if (detailIndexNow == 0) "${tagIndexNow}_${tagMaxMap[tagIndexNow] ?: 0}"
                else "${tagIndexNow}_${detailIndexNow - 1}"
            }
            "down" -> {
                val max = tagMaxMap[tagIndexNow] ?: 0
                if (detailIndexNow == max) "${tagIndexNow}_0"
                else "${tagIndexNow}_${detailIndexNow + 1}"
            }
            "left" -> {
                if (tagIndexNow == 0) "${(tagMaxMap.size - 1)}_0"
                else "${tagIndexNow - 1}_0"
            }
            "right" -> {
                if (tagIndexNow == tagMaxMap.size - 1) "0_0"
                else "${tagIndexNow + 1}_0"
            }
            else -> "0_0"
        }
    }

    /** 读取内置 tv-web 文本资源（assets/tv-web）；不存在/读失败返回空串。 */
    fun readAssetText(context: Context, path: String): String =
        readAssets(context, path) ?: ""

    /** 打开内置 tv-web 二进制资源流（assets/tv-web），用于 shouldInterceptRequest。 */
    fun openAssetStream(context: Context, path: String): java.io.InputStream? = try {
        context.assets.open(path)
    } catch (t: Throwable) { null }
}
