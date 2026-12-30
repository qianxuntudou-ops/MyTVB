package com.mytvb.feature.marmot.domain

import com.google.gson.annotations.SerializedName
import java.io.Serializable

/**
 * TV 直播频道数据模型（对标参考 utao domain/live）。
 *
 * 频道表 JSON 结构（tv-web/js/cctv/tv2.json）：
 * { "data": [ { "tag": "cctv", "name": "央视", "vods": [ { "name": "CCTV-13", "url": "..." } ] } ] }
 */
object MarmotModels {

    /** 频道表外层包装：`{ data: [Live] }`。 */
    data class DataWrapper<T>(
        @SerializedName("data") val data: List<T>? = null
    )

    /**
     * 频道分组（一个省份/类别），对标参考 `Live`。
     * - [tag]：分组标识（如 cctv / favorite）
     * - [name]：分组显示名（如「央视」「收藏」）
     * - [vods]：该组下所有频道
     */
    data class Live(
        @SerializedName("tag") val tag: String = "",
        @SerializedName("name") val name: String = "",
        @SerializedName("index") val index: Int = 0,
        @SerializedName("vods") val vods: MutableList<Vod> = mutableListOf()
    ) : Serializable

    /**
     * 单个频道，对标参考 `Vod`。
     * - [tagIndex]/[detailIndex]/[key] 由 [com.mytvb.feature.marmot.MarmotLiveData.load] 加载时填充，用于四向切台导航。
     * - [favorite] 收藏标记（仅运行期使用，不参与序列化）。
     */
    data class Vod(
        @SerializedName("name") var name: String = "",
        @SerializedName("url") var url: String = ""
    ) : Serializable {
        @Transient var tagIndex: Int = 0
        @Transient var detailIndex: Int = 0
        @Transient var key: String = ""
        @Transient var favorite: Boolean = false
        /** 云端源编码标注（H264/HEVC，空=未知）：无 HEVC 硬解的设备据此选 H264 回退。 */
        @Transient var codec: String = ""
        /** 云端源上游声明的 UA（凤凰官方 FLV 需 iPhone，空=默认）。 */
        @Transient var ua: String = ""
        /** 是否 FLV 流（ProgressiveMediaSource 播放；否则按 HLS m3u8）。 */
        @Transient var flv: Boolean = false
        /** 云端源标注的台标 URL（EXTINF tvg-logo，空=回落本地 CctvChannelLogo 映射）。 */
        @Transient var logo: String? = null
        /** 清晰度档位原始标注（云端 tvg-name [1080]/[720]，或官方单线按名称打的 4K/8K；空=无标注）。 */
        @Transient var quality: String = ""

        // ---- 多线路（2026-12-11 央视合并）：hd/net 双线由 CloudChannelSource.parse 合并挂载，
        // official 由 CloudChannelMerger 按归一名匹配本地官方链路挂载；均为运行期数据，
        // 缓存/收藏持久化不含这些字段（下次 parse/merge 重建），故 @Transient 与既有惯例一致。

        /** net 线路 URL（云端公网域名源，EXTINF x-line="net"；空=无 net 线）。 */
        @Transient var netUrl: String? = null
        /** net 线路编码标注（与 [codec] 同源解析自 net 条 EXTINF）。 */
        @Transient var netCodec: String = ""
        /** net 线路上游声明的 UA（空=默认）。 */
        @Transient var netUa: String = ""
        /** net 线路是否 FLV 流。 */
        @Transient var netFlv: Boolean = false
        /** official 线路首选 URL（央视频 pid 链接优先，无则央视网 tv.cctv.com/live/；空=无官方线，仅央视组有）。 */
        @Transient var officialUrl: String? = null
        /** official 线路备用 URL（央视网 tv.cctv.com/live/ 链接；首选央视频链接，仅 official 线内部切换用；空=无备用）。 */
        @Transient var officialBackupUrl: String? = null
        /** 当前线路："ysp"（央视频）/"cctv"（央视网）/"hd"（第三方直链，默认，[url] 即 hd 档 URL）/"net"（第三方域名源）；hd/net 对外统称「网络」（手选记忆统一写 "net"），旧值 "official" 由 LineSelector.normalizeLegacyLine 映射。 */
        @Transient var line: String = "hd"
    }
}
