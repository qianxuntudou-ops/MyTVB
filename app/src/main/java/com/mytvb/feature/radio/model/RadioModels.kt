package com.mytvb.feature.radio.model

/** 电台分类：中央广播 / 地方台 / 网络台 / 内容分类。 */
enum class RadioCategory { NATIONAL, LOCAL, ONLINE, GENRE }

/** 云听地区（省 / 国家级 / 其它）。 */
data class RadioProvince(val code: String, val name: String)

/** 蜻蜓内容分类（音乐台 / 资讯台等）。 */
data class RadioGenre(val id: String, val name: String)

/** 一条播放线路。 */
data class RadioSource(
    val url: String,
    val format: String,           // "HLS" / "MP3" / "AAC" / "STREAM"
    val provider: String,         // "云听" / "央广网" / "蜻蜓"
    val label: String = "",       // 码率描述："高" / "低" / ""，副行展示用
    val signed: Boolean = false,  // 带 key/time 参数会过期，播放前需续签重取
    val slot: String = "",        // 线路槽位标识，用于匹配云端音质排名
)

/** 电台。 */
data class RadioStation(
    val id: String,               // 来源前缀 + 源 id：yt_<contentId> / qt_<channelId>
    val name: String,
    val category: RadioCategory,
    val logo: String = "",        // 台标 url，空 = 无
    val program: String = "",     // 正在播节目，空 = 无
    val provinceCode: String = "",
    val provinceName: String = "",
    val sources: List<RadioSource> = emptyList(),
    val genreId: String = "",
)

/** 央广网下发的频率。 */
data class CnrChannel(val name: String, val url: String, val slot: String = "")
