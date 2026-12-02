package com.mytvb.feature.radio.data

import com.mytvb.feature.radio.model.RadioCategory
import com.mytvb.feature.radio.model.RadioProvince
import com.mytvb.feature.radio.model.RadioSource
import com.mytvb.feature.radio.model.RadioStation
import org.json.JSONArray
import org.json.JSONObject

/** 一份目录缓存：fetchedAt 为拉取时刻（毫秒）；provinces 与 stations 二者只填其一。 */
data class CachedCatalog(
    val fetchedAt: Long,
    val provinces: List<RadioProvince> = emptyList(),
    val stations: List<RadioStation> = emptyList(),
)

/** 收音机数据模型纯函数 JSON 编解码，不依赖 Android 类。 */
object RadioJson {

    fun provinceToJson(p: RadioProvince): JSONObject = JSONObject().apply {
        put("code", p.code)
        put("name", p.name)
    }

    fun provinceFromJson(o: JSONObject): RadioProvince = RadioProvince(
        code = o.getString("code"),
        name = o.getString("name"),
    )

    fun sourceToJson(s: RadioSource): JSONObject = JSONObject().apply {
        put("url", s.url)
        put("format", s.format)
        put("provider", s.provider)
        put("label", s.label)
        put("signed", s.signed)
        put("slot", s.slot)
    }

    fun sourceFromJson(o: JSONObject): RadioSource = RadioSource(
        url = o.getString("url"),
        format = o.getString("format"),
        provider = o.getString("provider"),
        label = str(o, "label"),
        signed = o.optBoolean("signed", false),
        slot = str(o, "slot"),
    )

    fun stationToJson(s: RadioStation): JSONObject = JSONObject().apply {
        put("id", s.id)
        put("name", s.name)
        put("category", s.category.name)
        put("logo", s.logo)
        put("program", s.program)
        put("provinceCode", s.provinceCode)
        put("provinceName", s.provinceName)
        put("genreId", s.genreId)
        val arr = JSONArray()
        for (source in s.sources) {
            arr.put(sourceToJson(source))
        }
        put("sources", arr)
    }

    fun stationFromJson(o: JSONObject): RadioStation {
        val sources = ArrayList<RadioSource>()
        if (o.has("sources") && !o.isNull("sources")) {
            val arr = o.getJSONArray("sources")
            for (i in 0 until arr.length()) {
                sources.add(sourceFromJson(arr.getJSONObject(i)))
            }
        }
        return RadioStation(
            id = o.getString("id"),
            name = o.getString("name"),
            category = parseCategory(str(o, "category")),
            logo = str(o, "logo"),
            program = str(o, "program"),
            provinceCode = str(o, "provinceCode"),
            provinceName = str(o, "provinceName"),
            sources = sources,
            genreId = str(o, "genreId"),
        )
    }

    /** 缓存文件格式：{"fetchedAt":<ms>,"provinces":[...],"stations":[...]} */
    fun catalogToJson(c: CachedCatalog): String = JSONObject().apply {
        put("fetchedAt", c.fetchedAt)
        val provArr = JSONArray()
        for (p in c.provinces) {
            provArr.put(provinceToJson(p))
        }
        put("provinces", provArr)
        val stationArr = JSONArray()
        for (s in c.stations) {
            stationArr.put(stationToJson(s))
        }
        put("stations", stationArr)
    }.toString()

    /** 解析失败（缺字段/类型错/非 JSON）返回 null，不抛 */
    fun catalogFromJson(text: String): CachedCatalog? {
        return try {
            val o = JSONObject(text)
            if (!o.has("fetchedAt") || o.opt("fetchedAt") !is Number) return null
            if (!o.has("provinces") && !o.has("stations")) return null
            val fetchedAt = o.getLong("fetchedAt")

            val provinces = ArrayList<RadioProvince>()
            if (o.has("provinces") && !o.isNull("provinces")) {
                val arr = o.getJSONArray("provinces")
                for (i in 0 until arr.length()) {
                    provinces.add(provinceFromJson(arr.getJSONObject(i)))
                }
            }

            val stations = ArrayList<RadioStation>()
            if (o.has("stations") && !o.isNull("stations")) {
                val arr = o.getJSONArray("stations")
                for (i in 0 until arr.length()) {
                    stations.add(stationFromJson(arr.getJSONObject(i)))
                }
            }

            CachedCatalog(
                fetchedAt = fetchedAt,
                provinces = provinces,
                stations = stations,
            )
        } catch (_: Exception) {
            null
        }
    }

    /** 收藏条目格式：{"addedAt":<ms>,"station":{...}} */
    fun favoriteToJson(addedAt: Long, s: RadioStation): String = JSONObject().apply {
        put("addedAt", addedAt)
        put("station", stationToJson(s))
    }.toString()

    /** 解析失败返回 null，不抛 */
    fun favoriteFromJson(text: String): Pair<Long, RadioStation>? {
        return try {
            val o = JSONObject(text)
            if (!o.has("addedAt") || o.opt("addedAt") !is Number) return null
            val addedAt = o.getLong("addedAt")
            val station = stationFromJson(o.getJSONObject("station"))
            addedAt to station
        } catch (_: Exception) {
            null
        }
    }

    private fun str(o: JSONObject, key: String): String =
        if (o.isNull(key)) "" else o.optString(key)

    private fun parseCategory(raw: String): RadioCategory {
        return try {
            RadioCategory.valueOf(raw)
        } catch (_: IllegalArgumentException) {
            RadioCategory.LOCAL
        }
    }
}
