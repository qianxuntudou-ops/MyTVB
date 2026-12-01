package com.mytvb.feature.marmot

import com.mytvb.feature.marmot.domain.MarmotModels.Vod

/**
 * 频道排序（2026-12-01 用户要求「所有组都按这套排，收藏也是」）。
 *
 * 规则：
 * - **卫视/地方台**：按行政区划（北京→天津→…→港澳台），同省主台在前、4K/衍生台紧随——
 *   这是主流 IPTV 清单的通行排法（运营商机顶盒按自家频道号，各省不同、抄不了）。
 * - **带频道号的分组**（央视、央视频超清等）：自然序，CCTV2 排在 CCTV10 前面。
 * - **纯中文名分组**（凤凰中文/资讯/香港等）：保持上游顺序不动。
 *
 * 「我的收藏」由 provinces 按分组顺序 flatMap 而来，所以分组排序 + 组内排序做完，
 * 收藏里自然就是「央视一组、卫视一组」的有序排列，不需要单独再排。
 */
object ChannelSorter {

    private val DIGIT = Regex("\\d")
    private val NUMBER_OR_TEXT = Regex("\\d+|\\D+")
    private val CCTV_NUM = Regex("CCTV-?(\\d+)")

    /** 凤凰系固定顺序（上游/清单都是这个次序，中文名按字符排会乱）。 */
    private val FENGHUANG_ORDER = listOf("凤凰中文", "凤凰资讯", "凤凰香港", "凤凰卫视")

    /** 省级卫视行政区划顺序（与 MyTVB-live-sources 的筛选脚本 PROVINCE_ORDER 保持一致）。 */
    private val PROVINCE_ORDER = listOf(
        "北京", "天津", "河北", "山西", "内蒙古", "辽宁", "吉林", "黑龙江",
        "上海", "江苏", "浙江", "安徽", "福建", "江西", "山东", "河南",
        "湖北", "湖南", "广东", "广西", "海南", "重庆", "四川", "贵州",
        "云南", "西藏", "陕西", "甘肃", "青海", "宁夏", "新疆",
        "香港", "澳门", "台湾"
    )

    /** 台名看不出省份的归属（东南卫视=福建、深圳卫视=广东）。 */
    private val SATELLITE_ALIAS = mapOf(
        "东方卫视" to "上海", "东南卫视" to "福建",
        "深圳卫视" to "广东", "珠江卫视" to "广东", "大湾区卫视" to "广东", "南方卫视" to "广东",
        "厦门卫视" to "福建", "海峡卫视" to "福建",
        "延边卫视" to "吉林", "兵团卫视" to "新疆", "农林卫视" to "陕西", "黄河卫视" to "山西",
        "星空卫视" to "香港", "香港卫视" to "香港",
        "莲花卫视" to "澳门", "澳亚卫视" to "澳门", "澳门卫视" to "澳门",
        "人间卫视" to "台湾"
    )

    /** 原地排序分组内的频道。[groupName] 为分组显示名（含分组前缀，如「网络源·卫视」）。 */
    fun sort(vods: MutableList<Vod>, groupName: String) {
        if (vods.size < 2) return
        when {
            groupName.contains("卫视") ->
                vods.sortWith(Comparator { a, b -> compareSatellite(a.name, b.name) })
            // 有频道号的分组（CCTV1/CCTV-13/CGTN…）按自然序；纯中文名分组保持原序
            vods.any { DIGIT.containsMatchIn(it.name) } ->
                vods.sortWith(Comparator { a, b -> compareNatural(a.name, b.name) })
        }
    }

    private fun compareSatellite(a: String, b: String): Int {
        val ra = satelliteRank(a)
        val rb = satelliteRank(b)
        if (ra.first != rb.first) return ra.first.compareTo(rb.first)
        if (ra.second != rb.second) return ra.second.compareTo(rb.second)
        return compareNatural(a, b)
    }

    /**
     * 「我的收藏」全局排序（2026-12-01）：收藏是跨分组聚合的，按同一套规则混排——
     * 央视按频道号 → 卫视按行政区划 → 凤凰固定序（中文/资讯/香港）→ 其它。
     */
    fun sortFavorites(vods: MutableList<Vod>) {
        if (vods.size < 2) return
        vods.sortWith(Comparator { a, b ->
            val ka = favoriteRank(a.name)
            val kb = favoriteRank(b.name)
            when {
                ka.first != kb.first -> ka.first.compareTo(kb.first)
                ka.second != kb.second -> ka.second.compareTo(kb.second)
                else -> compareNatural(a.name, b.name)
            }
        })
    }

    /** (类别序, 类别内序号)：0 央视号 / 1 卫视行政区划 / 2 凤凰固定序 / 3 其它。 */
    private fun favoriteRank(name: String): Pair<Int, Int> {
        CCTV_NUM.find(name)?.let { m ->
            return 0 to (m.groupValues[1].toIntOrNull() ?: 999)
        }
        if (name.contains("卫视")) {
            val (idx, tier) = satelliteRank(name)
            return 1 to idx * 10 + tier
        }
        if (name.contains("凤凰")) {
            val i = FENGHUANG_ORDER.indexOfFirst { name.startsWith(it) }
            return 2 to (if (i >= 0) i else 9)
        }
        return 3 to 0
    }

    /** (行政区划序号, 是否本省主台)。主台 0、衍生/同省其它台 1；查不到省份的排最后。 */
    private fun satelliteRank(name: String): Pair<Int, Int> {
        val region = SATELLITE_ALIAS[name] ?: PROVINCE_ORDER.firstOrNull { name.startsWith(it) }
        val idx = region?.let { PROVINCE_ORDER.indexOf(it) }?.takeIf { it >= 0 } ?: PROVINCE_ORDER.size
        val tier = if (region != null && name == "${region}卫视") 0 else 1
        return idx to tier
    }

    /** 自然序：数字段按数值比、其它按字符串比（CCTV2 < CCTV10）。 */
    private fun compareNatural(a: String, b: String): Int {
        val ta = NUMBER_OR_TEXT.findAll(a).map { it.value }.toList()
        val tb = NUMBER_OR_TEXT.findAll(b).map { it.value }.toList()
        for (i in 0 until minOf(ta.size, tb.size)) {
            val x = ta[i]
            val y = tb[i]
            val nx = x.toIntOrNull()
            val ny = y.toIntOrNull()
            val c = if (nx != null && ny != null) nx.compareTo(ny) else x.compareTo(y)
            if (c != 0) return c
        }
        return ta.size.compareTo(tb.size)
    }
}
