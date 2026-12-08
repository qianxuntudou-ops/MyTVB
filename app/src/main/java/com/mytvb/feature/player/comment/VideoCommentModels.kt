package com.mytvb.feature.player.comment

import com.mytvb.core.common.log.AppLog
import org.json.JSONArray
import org.json.JSONObject

internal const val VIDEO_COMMENT_TYPE_ARCHIVE = 1
internal const val VIDEO_COMMENT_SORT_NEW = 0
internal const val VIDEO_COMMENT_SORT_HOT = 1

// 网页版 wbi/main 的排序模式（老接口 sort 的对应迁移）
internal const val VIDEO_COMMENT_MODE_NEW = 2
internal const val VIDEO_COMMENT_MODE_HOT = 3

internal fun parseVideoCommentReplyList(
    arr: JSONArray,
    oid: Long,
    canOpenThread: Boolean,
    upMid: Long,
): List<VideoCommentItem> {
    if (arr.length() <= 0) return emptyList()
    val out = ArrayList<VideoCommentItem>(arr.length())
    for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        val item = parseVideoCommentReplyItem(obj, oid = oid, contextTag = null, canOpenThread = canOpenThread, upMid = upMid) ?: continue
        out.add(item)
    }
    return out
}

internal fun parseVideoCommentReplyItem(
    obj: JSONObject,
    oid: Long,
    contextTag: String?,
    canOpenThread: Boolean,
    upMid: Long,
): VideoCommentItem? {
    val rpid = obj.optLong("rpid", 0L).takeIf { it > 0L } ?: return null
    val member = obj.optJSONObject("member") ?: JSONObject()
    val mid =
        member.optString("mid", "").trim().toLongOrNull()
            ?: member.optLong("mid", 0L)
    val uname = member.optString("uname", "").trim()
    val avatar = member.optString("avatar", "").trim().takeIf { it.isNotBlank() }
    val userLevel =
        parseVideoCommentLevel(
            member.optJSONObject("level_info")?.opt("current_level"),
        )
    val isSeniorMember = parseVideoCommentSeniorMember(member.opt("is_senior_member"))
    // 大会员（vipStatus=1 且 vipType>0）→ 粉色用户名 + 头像"大"字角标；pendant → 头像框
    val vip = member.optJSONObject("vip")
    val isVip = vip != null && vip.optInt("vipStatus", 0) == 1 && vip.optInt("vipType", 0) > 0
    val pendantUrl =
        member.optJSONObject("pendant")
            ?.optString("image_enhance", "")
            ?.trim()
            ?.takeIf { it.isNotBlank() }
    // 粉丝勋章（粉丝牌）：佩戴粉丝团的用户头像左下挂团徽、名字旁挂团名牌。
    // fans_medal 的字段结构（有无团徽图 URL）打日志留证，便于后续补官方团徽角标。
    val fansMedal = parseVideoCommentFanMedal(member.optJSONObject("fans_medal"))
    val content = obj.optJSONObject("content") ?: JSONObject()
    val message = content.optString("message", "").trim()
    val emotes = parseVideoCommentEmoteMap(content.optJSONObject("emote"))
    val pictures = parseVideoCommentPictures(content.optJSONArray("pictures"))
    val noteCvid =
        obj.optString("note_cvid_str", "").trim().toLongOrNull()
            ?: obj.optLong("note_cvid", 0L)
    val ctime = obj.optLong("ctime", 0L).takeIf { it > 0L } ?: 0L
    // IP 属地（reply_control.location，形如 "IP属地：广东"）：仅登录态且 2022-07-25 后
    // 发布的评论下发；未登录/老评论为空 → 不显示，属预期降级
    val ipLocation = parseVideoCommentIpLocation(obj.optJSONObject("reply_control"))
    val like = obj.optLong("like", 0L).coerceAtLeast(0L)
    // 楼中楼回复数：rcount=当前可见数（官方"共N条回复"同款，不含已删/风控隐藏），
    // count=累计数会虚高（显示 3 条点进去只有 1 条）；老响应缺 rcount 时退回 count
    val replyCountRaw = obj.optInt("rcount", -1).takeIf { it >= 0 } ?: obj.optInt("count", 0)
    val replyCount = replyCountRaw.coerceAtLeast(0)
    if (AppLog.isEnabled) {
        val c = obj.optInt("count", -1)
        val r = obj.optInt("rcount", -1)
        if (c != r) {
            AppLog.d("ReplyCount", "rpid=$rpid count=$c rcount=$r -> use=$replyCount")
        }
    }
    val replyPreviews =
        if (canOpenThread && replyCount > 0) {
            val replies = obj.optJSONArray("replies") ?: JSONArray()
            parseVideoCommentReplyPreviewList(replies, upMid = upMid)
        } else {
            emptyList()
        }
    val isUp = upMid > 0L && mid == upMid
    // UP 主对该评论点过赞（官方"UP主觉得很赞"标签）；up_action.like 网页版 wbi/main
    // 下发 boolean、老接口下发 int 0/1，optInt/optBoolean 各只认一种，按实际类型取
    val upActionLike = obj.optJSONObject("up_action")?.opt("like")
    val isUpLiked = when (upActionLike) {
        is Boolean -> upActionLike
        is Number -> upActionLike.toInt() == 1
        else -> false
    }
    // 评论内全部视频链接（issue#183）：官方形态=content.jump_url 富文本——key 为跳转 url（含 BV/av），
    // value.title(+prefix/suffix) 为官方显示的中文视频标题（前端把正文里这段 url 渲染成标题文字）。
    // 兜底/补漏扫描 message 里的裸 BV/av 号文本（手打形态，无标题）；一条评论可含多个链接，去重保序
    val videoLinks = parseVideoCommentLinks(obj.optJSONObject("content"), message)

    return VideoCommentItem(
        key = rpid.toString(),
        rpid = rpid,
        oid = oid,
        type = VIDEO_COMMENT_TYPE_ARCHIVE,
        mid = mid,
        userName = uname,
        avatarUrl = avatar,
        userLevel = userLevel,
        isSeniorMember = isSeniorMember,
        message = message,
        emotes = emotes,
        pictures = pictures,
        noteCvid = noteCvid.takeIf { it > 0L } ?: 0L,
        ctimeSec = ctime,
        ipLocation = ipLocation,
        likeCount = like,
        replyCount = replyCount,
        replyPreviews = replyPreviews,
        contextTag = contextTag,
        canOpenThread = canOpenThread,
        isUp = isUp,
        isVip = isVip,
        avatarPendantUrl = pendantUrl,
        fanMedal = fansMedal,
        isUpLiked = isUpLiked,
        myLiked = obj.optInt("action", 0) == 1,
        videoLinks = videoLinks,
    )
}

internal data class VideoCommentFanMedal(
    val name: String,
    val level: Int,
    val colorStart: Int,
    val colorEnd: Int,
    val colorBorder: Int,
    val colorText: Int,
    val iconUrl: String?,
)

/**
 * 解析 IP 属地：接口下发 "IP属地：广东"，官方界面只显示"广东"，故剥掉前缀。
 * 中英文前缀（"IP属地："/"IP属地:"/"IP location: "）都容忍，剥不干净就原样显示。
 */
private fun parseVideoCommentIpLocation(obj: JSONObject?): String? {
    if (obj == null) return null
    val raw = obj.optString("location", "").trim()
    if (raw.isBlank()) return null
    val stripped =
        raw.removePrefix("IP属地：")
            .removePrefix("IP属地:")
            .trim()
            .removePrefix("IP location:")
            .removePrefix("IP Location:")
            .trim()
    return stripped.ifBlank { raw }
}

private fun parseVideoCommentFanMedal(obj: JSONObject?): VideoCommentFanMedal? {
    if (obj == null) return null
    if (!obj.optBoolean("show", false)) return null
    val name = obj.optString("medal_name", "").trim()
    if (name.isBlank()) return null
    val level = obj.optInt("level", 0).coerceAtLeast(0)
    val colorStart = obj.optLong("medal_color_start", 0L).toInt()
    val colorEnd = obj.optLong("medal_color_end", 0L).toInt()
    val colorBorder = obj.optLong("medal_color_border", 0L).toInt()
    val colorText = obj.optLong("medal_color", 0L).toInt()
    val iconUrl =
        sequenceOf("medal_icon", "icon", "medal_image")
            .map { obj.optString(it, "").trim() }
            .firstOrNull { it.startsWith("http") }
    return VideoCommentFanMedal(
        name = name,
        level = level,
        colorStart = colorStart,
        colorEnd = colorEnd,
        colorBorder = colorBorder,
        colorText = colorText,
        iconUrl = iconUrl,
    )
}

internal data class VideoCommentReplyPreview(
    val userName: String,
    val message: String,
    val emotes: Map<String, String> = emptyMap(),
    /** 点赞数（官方预览行行尾的 👍N；0 不显示） */
    val likeCount: Long = 0L,
    /** UP 主回复（官方预览行用户名后的粉底 UP 徽章） */
    val isUp: Boolean = false,
    /** 回复内含视频链接（message 已被替换成中文标题）：预览行内容段按官方染链接蓝 */
    val hasVideoLink: Boolean = false,
)

internal data class VideoCommentPicture(
    val url: String,
    val width: Int? = null,
    val height: Int? = null,
) {
    val dimensionRatio: String?
        get() = imageDimensionRatio(width = width, height = height)
}

internal fun imageDimensionRatio(width: Int?, height: Int?): String? {
    val safeWidth = width?.takeIf { it > 0 } ?: return null
    val safeHeight = height?.takeIf { it > 0 } ?: return null
    return "$safeWidth:$safeHeight"
}

internal data class VideoCommentItem(
    val key: String,
    val rpid: Long,
    val oid: Long,
    val type: Int,
    val mid: Long,
    val userName: String,
    val avatarUrl: String?,
    val userLevel: Int? = null,
    val isSeniorMember: Boolean = false,
    val message: String,
    val emotes: Map<String, String> = emptyMap(),
    val pictures: List<VideoCommentPicture> = emptyList(),
    val noteCvid: Long = 0L,
    val ctimeSec: Long,
    /** IP 属地（已剥离"IP属地："前缀，如"广东"）；未登录/老评论/接口不下发时为空 */
    val ipLocation: String? = null,
    val likeCount: Long,
    val replyCount: Int,
    val replyPreviews: List<VideoCommentReplyPreview> = emptyList(),
    val contextTag: String? = null,
    val canOpenThread: Boolean = false,
    val isThreadRoot: Boolean = false,
    val isUp: Boolean = false,
    val isVip: Boolean = false,
    val avatarPendantUrl: String? = null,
    val fanMedal: VideoCommentFanMedal? = null,
    val isUpLiked: Boolean = false,
    val isTop: Boolean = false,
    /** 我已赞（reply.action=1，菜单键点赞/取消的现态依据） */
    val myLiked: Boolean = false,
    /** 评论内全部视频链接（issue#183）：去重保序；菜单键跳第一个 */
    val videoLinks: List<VideoCommentLink> = emptyList(),
    /** 非空时该项渲染为楼中楼小节行（"相关回复共N条"），不参与点击/焦点。 */
    val threadSectionTitle: String? = null,
)

private fun parseVideoCommentReplyPreviewList(arr: JSONArray, upMid: Long, limit: Int = 2): List<VideoCommentReplyPreview> {
    if (arr.length() <= 0) return emptyList()
    val max = minOf(limit.coerceAtLeast(0), arr.length())
    if (max <= 0) return emptyList()
    val out = ArrayList<VideoCommentReplyPreview>(max)
    for (i in 0 until max) {
        val obj = arr.optJSONObject(i) ?: continue
        val member = obj.optJSONObject("member") ?: JSONObject()
        val uname = member.optString("uname", "").trim()
        val content = obj.optJSONObject("content") ?: JSONObject()
        val rawMessage = content.optString("message", "").trim()
        // 预览行里的视频链接也显示中文标题（issue#183 验收反馈：楼中楼预览原样显示 url）
        val links = parseVideoCommentLinks(content, rawMessage)
        val message = commentMessageWithLinkTitles(rawMessage, links)
        val emotes = parseVideoCommentEmoteMap(content.optJSONObject("emote"))
        if (uname.isBlank() && message.isBlank()) continue
        val like = obj.optLong("like", 0L).coerceAtLeast(0L)
        val mid =
            member.optString("mid", "").trim().toLongOrNull()
                ?: member.optLong("mid", 0L)
        out.add(
            VideoCommentReplyPreview(
                userName = uname,
                message = message,
                emotes = emotes,
                likeCount = like,
                isUp = upMid > 0L && mid == upMid,
                hasVideoLink = links.isNotEmpty(),
            )
        )
    }
    return out
}

private fun parseVideoCommentEmoteMap(obj: JSONObject?): Map<String, String> {
    if (obj == null || obj.length() <= 0) return emptyMap()
    val out = HashMap<String, String>(obj.length().coerceAtLeast(0))
    val keys = obj.keys()
    while (keys.hasNext()) {
        val key = keys.next().trim()
        if (key.isBlank()) continue
        val value = obj.optJSONObject(key) ?: continue
        val url = value.optString("url", "").trim()
        if (!url.startsWith("http")) continue
        out[key] = url
    }
    return out
}

private fun parseVideoCommentPictures(arr: JSONArray?): List<VideoCommentPicture> {
    if (arr == null || arr.length() <= 0) return emptyList()
    val out = ArrayList<VideoCommentPicture>(arr.length().coerceAtMost(6))
    for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        val rawUrl = obj.optString("img_src", "").trim()
        val url =
            when {
                rawUrl.startsWith("http") -> rawUrl
                rawUrl.startsWith("//") -> "https:$rawUrl"
                else -> continue
            }
        out.add(
            VideoCommentPicture(
                url = url,
                width = obj.optInt("img_width", 0).takeIf { it > 0 },
                height = obj.optInt("img_height", 0).takeIf { it > 0 },
            ),
        )
        if (out.size >= 6) break
    }
    return out
}

private fun parseVideoCommentLevel(value: Any?): Int? {
    val level =
        when (value) {
            is Number -> value.toInt()
            is String -> value.trim().toIntOrNull()
            else -> null
        }
    return level?.takeIf { it in VIDEO_COMMENT_LEVEL_RANGE }
}

private fun parseVideoCommentSeniorMember(value: Any?): Boolean =
    when (value) {
        is Boolean -> value
        is Number -> value.toInt() != 0
        is String -> {
            val normalized = value.trim()
            when {
                normalized.equals("true", ignoreCase = true) -> true
                normalized.equals("false", ignoreCase = true) -> false
                else -> normalized.toIntOrNull()?.let { it != 0 } ?: false
            }
        }
        else -> false
    }

/** Lv.N 标签背景配色（0-6 级，B 站惯例）。 */
private val VIDEO_COMMENT_LEVEL_RANGE = 0..6

/** 评论内视频链接（issue#183）。id=BV 号原样或 "av<数字>"；title=jump_url 带的中文视频标题（裸号评论为空）；
 *  rawUrl=jump_url 原始 url（正文文本替换用）。 */
internal data class VideoCommentLink(
    val id: String,
    val title: String? = null,
    val rawUrl: String? = null,
)

/** 解析一条评论内容的全部视频链接（issue#183）：jump_url 带 title 优先，裸 BV/av 文本兜底。 */
internal fun parseVideoCommentLinks(content: JSONObject?, message: String): List<VideoCommentLink> = buildList {
    val jump = content?.optJSONObject("jump_url")
    if (jump != null && jump.length() > 0) {
        for (key in jump.keys()) {
            val value = jump.optJSONObject(key)
            val title = listOf(
                value?.optString("prefix", "").orEmpty(),
                value?.optString("title", "").orEmpty(),
                value?.optString("suffix", "").orEmpty(),
            ).joinToString("").trim().ifBlank { null }
            val id = BVID_PATTERN.find(key)?.value
                ?: AV_NUM_PATTERN.find(key)?.groupValues?.get(1)?.let { "av$it" }
                ?: continue
            add(VideoCommentLink(id = id, title = title, rawUrl = key))
        }
    }
    BVID_PATTERN.findAll(message).forEach { add(VideoCommentLink(it.value, null, null)) }
    AV_NUM_PATTERN.findAll(message).forEach {
        add(VideoCommentLink("av${it.groupValues[1]}", null, null))
    }
}.distinctBy { it.id }

/**
 * 正文链接文本替换为中文标题（issue#183，对齐官方渲染）：官方把 message 里的 url 显示成
 * jump_url.title。先按 rawUrl 精确替换，再按 id 兜底替换含该 id 的 url/裸号片段；
 * 无标题的链接保持原文。
 */
internal fun commentMessageWithLinkTitles(message: String, links: List<VideoCommentLink>): String {
    if (message.isEmpty() || links.isEmpty()) return message
    var out = message
    for (link in links) {
        val title = link.title?.takeIf { it.isNotBlank() } ?: continue
        val raw = link.rawUrl?.takeIf { it.isNotBlank() }
        if (raw != null) out = out.replace(raw, title)
        // 兜底：同 id 的其它 url 形态（b23.tv/官网链接/裸号）
        val pattern = Regex("""https?://[!-~]*${Regex.escape(link.id)}[!-~]*|${Regex.escape(link.id)}""")
        out = pattern.replace(out) { title }
    }
    return out
}

/** 评论内视频链接识别（issue#183）：BV 号=BV+9~10 位字母数字（新旧两种长度并存，官方链接评论 url/裸文本均匹配）；av 号取 2~12 位数字。 */
private val BVID_PATTERN = Regex("BV[0-9A-Za-z]{9,10}")
private val AV_NUM_PATTERN = Regex("""(?<!\w)av(\d{2,12})""", RegexOption.IGNORE_CASE)
