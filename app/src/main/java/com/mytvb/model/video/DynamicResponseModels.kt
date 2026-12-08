package com.mytvb.model.video

import com.google.gson.annotations.SerializedName

data class UserDynamicResponse(
    @SerializedName("archives")
    private val archivesData: List<VideoModel>? = null,
    @SerializedName("list")
    private val listData: UserDynamicList? = null,
    @SerializedName("page")
    private val page: UserDynamicPage? = null,
    @SerializedName("has_more")
    private val hasMoreData: Boolean? = null
){
    val archives: List<VideoModel>
        get() = archivesData ?: listData?.vlist.orEmpty()

    val hasMore: Boolean
        get() = hasMoreData ?: page?.let { it.pageSize > 0 && it.pageNumber * it.pageSize < it.totalCount } ?: false

    val totalCount: Int
        get() = page?.totalCount ?: archives.size
}

data class UserDynamicList(
    @SerializedName("vlist")
    val vlist: List<VideoModel> = emptyList()
)

// 兼容两个同构接口的分页字段：x/space/arc/list 用 count/pn/ps，x/series/archives 用 total/num/size
data class UserDynamicPage(
    @SerializedName(value = "count", alternate = ["total"])
    val totalCount: Int = 0,
    @SerializedName(value = "pn", alternate = ["num"])
    val pageNumber: Int = 1,
    @SerializedName(value = "ps", alternate = ["size"])
    val pageSize: Int = 0
)

// ---------- 网页版 v1 动态流（x/polymer/web-dynamic/v1/feed/all & v1/feed/space） ----------
// 2026-12-03：从旧版 desktop/v1 迁到网页版 v1（带 features=...,listOnlyfans,...）修复充电专属视频
// 不显示（issue#172）。实测 v1 响应中 feed/all 与 feed/space 同构（modules 为对象而非数组），
// 且 archive.badge.text 原生区分「投稿视频」「动态视频」「充电专属」「合作视频」，basic.is_only_fans
// 与 module_author.pub_action 同步提供充电/联合投稿标识，不再需要额外拉投稿列表反推。

data class DynamicFeedResponse(
    @SerializedName("items")
    val items: List<DynamicFeedItem> = emptyList(),
    @SerializedName("has_more")
    val hasMore: Boolean = false,
    /** 翻页游标（数字字符串；末页服务端可返回空串 ""，必须用 String 防反序列化崩溃）。 */
    @SerializedName("offset")
    val offset: String = ""
)

data class DynamicFeedItem(
    /** 动态类型（DYNAMIC_TYPE_AV=视频动态；DRAW/WORD/FORWARD 等无稿件由映射层过滤），仅日志用 */
    val type: String = "",
    val basic: DynamicFeedBasic? = null,
    val modules: DynamicFeedModules? = null
)

data class DynamicFeedBasic(
    @SerializedName("is_only_fans")
    val isOnlyFans: Boolean = false
)

data class DynamicFeedModules(
    @SerializedName("module_author")
    val moduleAuthor: DynamicFeedAuthor? = null,
    @SerializedName("module_dynamic")
    val moduleDynamic: DynamicFeedModuleDynamic? = null
)

data class DynamicFeedAuthor(
    val mid: Long = 0,
    val name: String = "",
    val face: String = "",
    /** 发布时间戳（秒）；v1/feed/space 实测为字符串形态，v1/feed/all 可为数字，统一用 String 兼容 */
    @SerializedName("pub_ts")
    val pubTs: String = "",
    @SerializedName("pub_action")
    val pubAction: String = ""
)

data class DynamicFeedModuleDynamic(
    @SerializedName("major")
    val major: DynamicFeedMajor? = null
)

data class DynamicFeedMajor(
    @SerializedName("archive")
    val archive: DynamicFeedArchive? = null
)

data class DynamicFeedArchive(
    /** B 站下发为字符串形态的数字，用 String 接再转 Long 避免空串抛异常 */
    val aid: String = "",
    val bvid: String = "",
    val title: String = "",
    val cover: String = "",
    /** "00:46"/"01:02:03" 文本时长，映射层解析成秒 */
    @SerializedName("duration_text")
    val durationText: String = "",
    val badge: DynamicFeedBadge? = null,
    /** 播放/弹幕数为「13.3万」格式化文本，映射层还原成近似数值（展示层再缩写回同形态） */
    val stat: DynamicFeedStat? = null
)

data class DynamicFeedBadge(
    val text: String = ""
)

data class DynamicFeedStat(
    val play: String = "",
    val danmaku: String = ""
)

private const val BADGE_CHARGING_EXCLUSIVE = "充电专属"
private const val BADGE_COOP_VIDEO = "合作视频"
private const val PUB_ACTION_COOP = "与他人联合创作"

/**
 * 网页版 v1 视频类动态 → 卡片模型；非视频动态（图文/转发/文字/番剧）返回 null 由调用方过滤。
 *
 * 判据不绑定 type 字面量：只要 modules.module_dynamic.major.archive 存在且带 bvid 即视为视频动态。
 * 2026-12-03 真网样本实测（食贫道 BV1uQ1JzuERH / 真栗 BV1MZkvzzESB / 亿点点不一样 BV1ffpY6nEZR）：
 * - 充电专属：basic.is_only_fans=true 且 archive.badge.text="充电专属"；
 * - 联合投稿：archive.badge.text="合作视频" 且 module_author.pub_action="与他人联合创作"；
 * - 动态视频：archive.badge.text="动态视频"（普通投稿为"投稿视频"）。
 */
fun DynamicFeedItem.toVideoModel(): VideoModel? {
    val archive = modules?.moduleDynamic?.major?.archive ?: return null
    if (archive.bvid.isBlank()) return null
    val author = modules.moduleAuthor
    val badgeText = archive.badge?.text.orEmpty().trim()
    val isCharging = basic?.isOnlyFans == true || badgeText == BADGE_CHARGING_EXCLUSIVE
    val isCoop = badgeText == BADGE_COOP_VIDEO || author?.pubAction == PUB_ACTION_COOP
    // 角标文本透传（卡片右上官方深玫红圆角标同款文案）：「投稿视频/充电专属」不进文本标
    // （充电走 isCharging 布尔标带闪电渲染），「合作视频/动态视频」透传；badge 缺失时按 pub_action 兜底
    val dynamicBadge = when {
        badgeText == BADGE_COOP_VIDEO -> BADGE_COOP_VIDEO
        badgeText == DynamicVideoClassifier.BADGE_TEXT_DYNAMIC_VIDEO -> DynamicVideoClassifier.BADGE_TEXT_DYNAMIC_VIDEO
        isCoop -> BADGE_COOP_VIDEO
        else -> ""
    }
    return VideoModel(
        aid = archive.aid.trim().toLongOrNull() ?: 0L,
        bvid = archive.bvid,
        title = archive.title,
        pic = archive.cover,
        duration = archive.durationText.parseDurationTextSeconds(),
        pubDate = author?.pubTs?.trim()?.toLongOrNull() ?: 0L,
        owner = author?.takeIf { it.mid > 0L || it.name.isNotBlank() }?.let {
            Owner(mid = it.mid, name = it.name, face = it.face)
        },
        stat = archive.stat?.let {
            Stat(
                view = it.play.parseFormattedCount(),
                danmaku = it.danmaku.parseFormattedCount()
            )
        },
        dynamicBadgeText = dynamicBadge,
        rights = if (isCoop) VideoRights(isCooperation = 1) else null,
        isUpowerExclusive = isCharging,
        elecArcBadge = if (isCharging) BADGE_CHARGING_EXCLUSIVE else ""
    )
}


/** "00:46"→46、"01:02:03"→3723；解析失败返回 0（时长显示层对 0 有兜底）。 */
private fun String.parseDurationTextSeconds(): Long {
    val parts = split(':').map { it.trim().toLongOrNull() ?: 0L }
    if (parts.any { it < 0L } || parts.size > 3) return 0L
    var seconds = 0L
    for (part in parts) {
        seconds = seconds * 60 + part
    }
    return seconds
}

/** "369"→369、"1.5万"→15000、"1.2亿"→120000000；解析失败返回 0（显示层对 0 有兜底）。 */
private fun String.parseFormattedCount(): Long {
    val text = trim()
    if (text.isEmpty()) return 0L
    val unitMultiplier = when (text.last()) {
        '万' -> 10_000L
        '亿' -> 100_000_000L
        else -> 1L
    }
    val numeric = if (unitMultiplier > 1L) text.dropLast(1) else text
    val value = numeric.toDoubleOrNull() ?: return 0L
    return (value * unitMultiplier).toLong()
}
