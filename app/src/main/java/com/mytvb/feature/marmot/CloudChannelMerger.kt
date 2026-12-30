package com.mytvb.feature.marmot

import com.mytvb.feature.marmot.domain.MarmotModels.Live
import com.mytvb.feature.marmot.domain.MarmotModels.Vod

/**
 * 央视合并（2026-12-11，已获批规划的数据层核心；2026-12-30 official 线路改央视频
 * 首选/央视网备用）。
 *
 * 目标结构：频道列表只渲染 3 组「央视/卫视/凤凰」（「网络源·」前缀取消），本地
 * 「央视」组（tv2.json）与「央视频超清」组整体并入云端央视组：
 * - 云端央视组频道按归一名（[ChannelSorter.normKey]）匹配上本地官方链路的 →
 *   挂 [Vod.officialUrl]（hd/net 云端线路之外多一条 official 本地线路；同归一名
 *   央视频 pid 链接与央视网链接并存时，央视频作首选、央视网作 [Vod.officialBackupUrl]
 *   备用——央视网链路实测最高 720p，央视频 fhd 为 1080p）；
 * - 匹配不上的本地官方频道（CCTV5+/CCTV4K/CCTV8K/CGTN 分语种/风云剧场等云端
 *   清单没有的）→ 作为纯官方单线频道（url=首选官方链接、line="official"、无 netUrl）
 *   留在央视组尾部；
 * - 卫视/凤凰组不并本地（official 仅央视组有）。
 *
 * 纯函数、不依赖 Android 运行时，initData（磁盘缓存）与 applyCloudUpdate（后台新鲜
 * 清单）共用同一实现，保证两条入口的组结构/键体系一致。
 */
object CloudChannelMerger {

    /** 本地官方链路判定：央视官网直播页（原生 vdn 直拉）或央视频网页频道（CMG 签名直拉）。 */
    private val OFFICIAL_URL_RE = Regex(
        "tv\\.cctv\\.com/live/|yangshipin\\.cn",
        RegexOption.IGNORE_CASE
    )

    /** 央视频网页频道的 pid 参数（判「央视频超清」组白名单用，与原 initData 规则一致）。 */
    private val PID_RE = Regex("pid=(\\d+)")

    /** tv.cctv.com/live/ 频道 id（与 MarmotLiveActivity.extractCctvChannelId 同款）。 */
    private val CCTV_LIVE_RE = Regex("""tv\.cctv\.com/live/([a-zA-Z0-9]+)""", RegexOption.IGNORE_CASE)

    /** 单归一名的官方链接对：[primary] 央视频 pid 首选，[backup] 央视网备用。 */
    private class OfficialLinks {
        var primary: String? = null
        var backup: String? = null
    }

    /** 本地官方链路索引：归一名 → (官方链接对, 本地显示名)。 */
    private class OfficialIndex(
        val links: MutableMap<String, OfficialLinks> = LinkedHashMap(),
        val names: MutableMap<String, String> = HashMap()
    )

    /**
     * 云端 3 组 + 本地频道表（tv2.json 全量，含已并入「央视频超清」的补充频道）→ 3 组。
     *
     * 云端拉取失败（[cloudLives] 为空）时返回空列表，由调用方回落纯本地列表（现网行为）。
     * 云端 Vod 是 parse 每次新建的对象，直接挂 officialUrl 无外部副作用；本地 Vod 只读。
     */
    fun merge(cloudLives: List<Live>, localLives: List<Live>): List<Live> {
        if (cloudLives.isEmpty()) return emptyList()
        val official = localOfficialIndex(localLives)
        val out = ArrayList<Live>(cloudLives.size)
        val usedNorms = HashSet<String>()
        for (live in cloudLives) {
            val isCctv = live.tag == "cloud_央视" || live.name == "央视"
            val vods = ArrayList<Vod>(live.vods.size + 4)
            for (vod in live.vods) {
                val norm = ChannelSorter.normKey(vod.name)
                if (isCctv) {
                    official.links[norm]?.let { links ->
                        vod.officialUrl = links.primary
                        vod.officialBackupUrl = links.backup
                    }
                }
                usedNorms += norm
                vods += vod
            }
            // 匹配不上任何云端频道的本地官方频道：纯官方单线留在央视组尾部
            // （url=officialUrl=首选官方链接，officialUrl 恒指向首选链路，收藏 URL 键
            // 迁移与下一步线路切换都按 officialUrl 统一取，不特判单线形态）
            if (isCctv) {
                for ((norm, links) in official.links) {
                    if (norm in usedNorms) continue
                    val primary = links.primary ?: continue // putOfficial 保证非空，防御
                    usedNorms += norm
                    vods += Vod(name = official.names[norm] ?: norm, url = primary).also {
                        it.officialUrl = primary
                        it.officialBackupUrl = links.backup
                        it.line = LineSelector.LINE_YSP
                        // 纯官方单线无云端 tvg-name 标注，按显示名 4K/8K 字样与首选链路
                        // 形态打档位（央视官网 720 高清、央视频不打档），供列表角标（issue#203⑤）
                        it.quality = officialQuality(official.names[norm] ?: norm, primary)
                    }
                }
            }
            // 央视组按定稿排序（CCTV 编号自然序 → CGTN 系 → 4K/8K/剧场垫底）；
            // 卫视/凤凰组 parse 内已按通用规则排过，保持
            if (isCctv) ChannelSorter.sortMergedCctv(vods)
            out += Live(tag = live.tag, name = live.name, vods = vods)
        }
        return out
    }

    /**
     * 本地官方链路索引：归一名 → 官方链接对（央视频 pid 链接首选、央视网链接备用；
     * 央视网链路实测最高 720p，央视频 fhd 为 1080p，两种并存时央视频坐首选位）。
     *
     * 白名单与原 initData 一致：
     * - 「央视」组 + 「少儿」组：仅 tv.cctv.com/live/ 直播页链接（1905 等第三方不算）；
     * - 「央视频超清」/「央视源2」组：仅 yangshipin pid 频道。
     * （注意：KDoc 里不要写 live 斜杠星通配样式——Kotlin 块注释可嵌套，会吞掉结束符）
     */
    private fun localOfficialIndex(localLives: List<Live>): OfficialIndex {
        val idx = OfficialIndex()
        for (live in localLives) {
            when {
                live.name == "央视" || live.name == "少儿" || live.tag == "shaoer" -> {
                    // 少儿组里的 CCTV-14（cctvchild）属央视体系，其余省级少儿不算
                    for (vod in live.vods) {
                        CCTV_LIVE_RE.find(vod.url) ?: continue
                        putOfficial(idx, vod.name, vod.url)
                    }
                }
                live.name == "央视频超清" || live.name == "央视源2" -> {
                    for (vod in live.vods) {
                        PID_RE.find(vod.url) ?: continue
                        putOfficial(idx, vod.name, vod.url)
                    }
                }
            }
        }
        return idx
    }

    private fun putOfficial(idx: OfficialIndex, name: String, url: String) {
        if (!OFFICIAL_URL_RE.containsMatchIn(url)) return
        val norm = ChannelSorter.normKey(name)
        if (norm.isEmpty()) return
        val slot = idx.links.getOrPut(norm) { OfficialLinks() }
        if (norm !in idx.names) idx.names[norm] = name
        val isYsp = url.contains("yangshipin.cn", ignoreCase = true)
        val primaryIsYsp = slot.primary?.contains("yangshipin.cn", ignoreCase = true) == true
        when {
            // 央视频 pid 抢首选位；先遍历到的央视网链接（暂坐首选）让位降级为备用
            isYsp && !primaryIsYsp -> {
                if (slot.primary != null) slot.backup = slot.primary
                slot.primary = url
            }
            // 央视网链接且央视频已坐首选 → 进备用位
            !isYsp && primaryIsYsp && slot.backup == null -> slot.backup = url
            // 央视网链接且首选位还空着 → 暂坐首选（只有央视网的归一名 officialUrl 即它）
            !isYsp && slot.primary == null -> slot.primary = url
            // 同类链接已在位：首见优先，后到丢弃（如 CCTV16 的两条央视频 pid）
            else -> {}
        }
    }

    /**
     * 纯官方单线频道的清晰度档位（issue#203⑤ 角标）：
     * - 名字含 8K → "8K"、含 4K → "4K"（比「超清」更精确）；
     * - 央视官网直播链路（tv.cctv.com/live/…）→ "720"（角标「高清」）。2026-12-27 本机
     *   实测五频道（cctv1/cctv4/cctv13/cctvjilu/cctvchild）master 变体表一致：标 1080P
     *   的 3200k 档实为 640x360 假档，真实最高为 1800k 的 1280x720，按保守档打 720
     *   不虚标 1080；
     * - 名字含「剧场」（央视频链路的 CCTV 风云/第一/怀旧剧场）→ "720"（角标「高清」）；
     * - 央视频网页链路（yangshipin.cn/tv/home?pid=…）→ "1080"（角标「超清」）。
     *   2026-12-27 MuMu 九频道实测：央视频普通频道（CCTV14 少儿、CGTN 法/俄/西/阿语、
     *   CGTN 外语纪录频道）解码 1920x1080 画质校验通过打 1080；剧场类三频道请求 1080P
     *   档实际解码 1280x720，按实测打 720，故「剧场」支排在央视频支之前。
     */
    internal fun officialQuality(name: String, url: String): String = when {
        name.contains("8K", ignoreCase = true) -> "8K"
        name.contains("4K", ignoreCase = true) -> "4K"
        CCTV_LIVE_RE.containsMatchIn(url) -> "720"
        name.contains("剧场") -> "720"
        url.contains("yangshipin.cn", ignoreCase = true) -> "1080"
        else -> ""
    }

    /**
     * 收藏键一次性迁移（幂等，2026-12-11 央视合并配套）：
     * - 本地官方 URL 键（tv.cctv.com/live/ 或 yangshipin.cn/ 下的历史链接）：能对上
     *   合并频道 [Vod.officialUrl] 或 [Vod.officialBackupUrl] 的 → `cloud#合并频道名`
     *   （回填键体系；旧版本的央视网键在新规则下只是备用链接，同样要对上）；
     * - `local#名字` 键（历史 URL 键迁移产物）：归一名匹配上云端合并频道的 →
     *   `cloud#合并频道名`（本地央视/央视频超清组并入后 local# 键必失配，不迁必丢）；
     * - 已是 cloud# 键、匹配不上的键：原样保留（幂等的另一半：迁移产物只含 cloud#
     *   形态与未命中原键，下次启动不会再命中任何迁移分支）。
     *
     * @param keys 现有收藏键集合（磁盘真值）
     * @param mergedLives merge() 产物（provinces 里的云端 3 组）
     * @return 迁移后的键集合（有序，与输入相对顺序一致）；无变化时内容与输入相等
     */
    fun migrateFavoriteKeys(keys: Set<String>, mergedLives: List<Live>): LinkedHashSet<String> {
        // officialUrl → 合并频道（URL 键精确对位）
        val byOfficial = HashMap<String, Vod>()
        // 归一名 → 合并频道（local#名字 键按归一对位）
        val byNorm = HashMap<String, Vod>()
        for (live in mergedLives) {
            for (vod in live.vods) {
                vod.officialUrl?.let { byOfficial[it] = vod }
                vod.officialBackupUrl?.let { byOfficial[it] = vod }
                val norm = ChannelSorter.normKey(vod.name)
                if (norm.isNotEmpty() && norm !in byNorm) byNorm[norm] = vod
            }
        }
        val out = LinkedHashSet<String>(keys.size)
        for (key in keys) {
            val migrated = when {
                key.startsWith("http") -> byOfficial[key]?.let { "cloud#${it.name}" }
                key.startsWith("local#") ->
                    byNorm[ChannelSorter.normKey(key.removePrefix("local#"))]?.let { "cloud#${it.name}" }
                else -> null
            }
            if (migrated != null) out += migrated else out += key
        }
        return out
    }
}
