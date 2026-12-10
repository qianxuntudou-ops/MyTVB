package com.mytvb.feature.douyin.net

/**
 * 抖音 web 接口的业务模型。字段口径对照参考实现 margbug01/MyDouyin
 * internal/dy/client.go 的 Video/videos()（aweme JSON → 播放可用条目）。
 */

/**
 * bit_rate 的一档清晰度。label 按短边/长边匹配档名（4K/2K/1080P/720P/540P，对照
 * 参考实现 matchQualityClass client.go 1064-1072，阈值表在同文件 1056-1062），
 * 不达 540p 为空串；dash 档是纯画面无声。含 dash / H265 档，供后续清晰度切换。
 */
data class DouyinGear(
    val label: String,
    val sizeBytes: Long,
    val h265: Boolean,
    val dash: Boolean,
    /** 该档 url_list 首个含 `aweme/v1/play` 的地址（参考实现 playURL 的 find 口径），无则空串。 */
    val url: String
)

/**
 * 一条可播放的视频。playUrls 是含 `aweme/v1/play` 的直链且**首选在前**：首选按参考
 * 实现 playURL 选优（client.go 1080-1139，H.264 非 dash 非 adapt 档里 data_size 最小，
 * 无合格档回落 video.play_addr），其余候选保持 play_addr → bit_rate 的收集顺序去重。
 */
data class DouyinVideo(
    val awemeId: String,
    val desc: String,
    /** 作者 sec_uid（参考实现 AuthorID 口径，非数字 uid）。 */
    val authorId: String,
    val authorName: String,
    /** 封面：video.cover.url_list 首个地址。 */
    val coverUrl: String,
    val durationMs: Long,
    val likeCount: Long,
    val commentCount: Long,
    val playUrls: List<String>,
    /** bit_rate 档位清单（含 dash / H265 档），供后续清晰度切换。 */
    val gears: List<DouyinGear>,
    /** 广告只打标不丢（参考实现 videos client.go 1353 的 Ad: a.Ads）。 */
    val isAd: Boolean
)

/**
 * 推荐流一页。hasMore 取响应 has_more（1/0）。统计口径对照参考 TV 层 shortCards
 * （internal/core/mode_douyin.go 635-645）：rawCount 是原始 aweme_list 条数，其后是
 * 各类剔除条数（图文 / 直播 / 无可用地址），四者之和恒等于 rawCount。
 *
 * cursor 是下一页游标：关注流为响应 cursor（参考 socialFeed client.go 2634）、观看
 * 历史为响应 max_cursor（参考 History client.go 2700），推荐流不翻页恒 0。
 */
data class DouyinFeedPage(
    val items: List<DouyinVideo>,
    val hasMore: Boolean,
    val rawCount: Int,
    val albumSkipped: Int,
    val liveSkipped: Int,
    val noPlaySkipped: Int,
    val cursor: Long = 0
)

/**
 * 一条评论（参考实现 Comment/comment client.go 2035-2097 的最小字段；楼中楼 reply
 * 不做）。createTimeSec 是响应 create_time（秒级 unix 时间戳）；ipLabel 是 IP 归属地
 * （响应 ip_label，如 广东）。
 */
data class DouyinComment(
    val commentId: String,
    val text: String,
    /** 作者 sec_uid（参考 comment() 2079 的 AuthorID 口径，供打开作者主页）。 */
    val authorId: String,
    val authorName: String,
    /** 头像：user.avatar_thumb.url_list 首个地址（参考 addr.first 口径）。 */
    val avatar: String,
    val likes: Long,
    val createTimeSec: Long,
    val ipLabel: String
)

/**
 * 评论列表一页（参考实现 Comments client.go 2151-2174 的分页口径）：nextCursor 是
 * 响应 cursor（下次请求原样带回），hasMore 按参考 2170 的判定 has_more != 0 且
 * cursor 较本页请求前进。
 */
data class DouyinCommentPage(
    val items: List<DouyinComment>,
    val nextCursor: Long,
    val hasMore: Boolean
)

/**
 * 当前登录用户（参考实现 profile client.go 1853-1872 与 user() 1874-1881 的最小
 * 字段）。avatar 取 avatar_thumb.url_list 首个地址；uniqueId 是抖音号（参考 user()
 * 的 handle 口径，unique_id 缺时回落 short_id）。
 */
data class DouyinProfile(
    val secUid: String,
    val nickname: String,
    val signature: String,
    val avatar: String,
    val uniqueId: String,
    val uid: String,
    val followingCount: Long,
    val followerCount: Long,
    val awemeCount: Long,
    val totalFavorited: Long
)
