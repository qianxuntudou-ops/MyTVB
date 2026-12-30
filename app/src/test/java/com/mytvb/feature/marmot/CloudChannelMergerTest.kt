package com.mytvb.feature.marmot

import com.mytvb.feature.marmot.domain.MarmotModels.Live
import com.mytvb.feature.marmot.domain.MarmotModels.Vod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [CloudChannelMerger] 央视合并 + [CloudChannelSource.parse] x-line 双条合并（2026-12-11）。
 *
 * 覆盖：归一匹配挂 officialUrl（央视频 pid 首选/央视网备用，含少儿 CCTV-14）、匹配不上的
 * 本地官方频道成纯官方单线、央视组定稿排序、收藏键迁移幂等、parse 的 hd+net 合并与旧格式兼容。
 * 纯 JVM（parse/merge/migrateFavoriteKeys 均不依赖 Android 运行时）。
 */
class CloudChannelMergerTest {

    // ==================== 测试数据构造 ====================

    /** 构造 parse 产物形态的 Vod：net 条 URL 落 netUrl 字段（与 parse 的落槽一致）。 */
    private fun vod(name: String, url: String, line: String = "hd") = Vod(
        name = name,
        url = if (line == "net") "" else url
    ).also {
        if (line == "net") {
            it.line = "net"
            it.netUrl = url
        }
    }

    /** 本地频道表（tv2.json 形态裁剪版：央视 + 少儿 + 央视频超清 + 一个省级组）。 */
    private val localLives = listOf(
        Live(tag = "cctv", name = "央视", vods = mutableListOf(
            vod("CCTV-13 新闻", "https://tv.cctv.com/live/cctv13/"),
            vod("CCTV-16 奥林匹克", "https://tv.cctv.com/live/cctv16"),
            vod("1905电影", "https://m.1905.com/m/xl/live/"), // 非官方域，不入索引
        )),
        Live(tag = "shaoer", name = "少儿", vods = mutableListOf(
            vod("CCTV-14 少儿", "https://tv.cctv.com/live/cctvchild/"),
            vod("浙江少儿", "https://www.cztv.com/liveTV/108"),
        )),
        Live(tag = "cctv2", name = "央视频超清", vods = mutableListOf(
            vod("CCTV8K", "https://www.yangshipin.cn/tv/home?pid=600156816"),
            vod("CCTV16 4K", "https://www.yangshipin.cn/tv/home?pid=600099502"),
            vod("CCTV-14 少儿", "https://www.yangshipin.cn/tv/home?pid=600001809"),
            vod("CCTV5+ 体育赛事", "https://www.yangshipin.cn/tv/home?pid=600001817"),
            vod("CGTN法语频道", "https://www.yangshipin.cn/tv/home?pid=600084704"),
            vod("CCTV 风云剧场", "https://www.yangshipin.cn/tv/home?pid=600099658"),
        )),
        Live(tag = "gdtv", name = "广东", vods = mutableListOf(vod("广东卫视", "https://www.gdtv.cn/tvChannelDetail/1"))),
    )

    /** 云端 3 组（parse 产物形态：tag 带 cloud_ 前缀、显示名无前缀）。 */
    private fun cloudLives() = listOf(
        Live(tag = "cloud_央视", name = "央视", vods = mutableListOf(
            vod("CCTV1", "http://hd/cctv1.m3u8"),
            vod("CCTV9", "http://hd/cctv9.m3u8"),
            vod("CCTV13", "http://hd/cctv13.m3u8"),
            vod("CCTV16", "http://hd/cctv16.m3u8"),
            vod("CGTN", "http://hd/cgtn.m3u8"),
            vod("央视台球", "http://hd/tvbilliard.m3u8"),
        )),
        Live(tag = "cloud_卫视", name = "卫视", vods = mutableListOf(vod("东方卫视", "http://hd/dftv.m3u8"))),
        Live(tag = "cloud_凤凰", name = "凤凰", vods = mutableListOf(vod("凤凰中文", "http://hd/fhzw.m3u8"))),
    )

    // ==================== 归一匹配与合并 ====================

    @Test
    fun `归一匹配 云端央视频道挂本地official链路`() {
        val merged = CloudChannelMerger.merge(cloudLives(), localLives)
        val cctv = merged.first { it.tag == "cloud_央视" }
        assertEquals("https://tv.cctv.com/live/cctv13/", cctv.vods.first { it.name == "CCTV13" }.officialUrl)
        // 名字变体归一同键：本地「CCTV-13 新闻」能匹配云端「CCTV13」即本规则的证据
        assertEquals("CCTV13", ChannelSorter.normKey("CCTV-13 新闻"))
    }

    @Test
    fun `归一匹配 少儿组CCTV14成纯官方单线央视频pid首选央视网备用`() {
        val merged = CloudChannelMerger.merge(cloudLives(), localLives)
        val cctv = merged.first { it.tag == "cloud_央视" }
        // CCTV14 云端没有：少儿组 cctvchild + 央视频超清组 pid 双链接成纯官方单线，
        // 央视频 pid 首选（实测 1080p）、央视网 cctvchild 备用（实测最高 720p）
        val cctv14 = cctv.vods.first { it.name == "CCTV-14 少儿" }
        assertEquals("https://www.yangshipin.cn/tv/home?pid=600001809", cctv14.url)
        assertEquals(LineSelector.LINE_YSP, cctv14.line)
        // officialUrl 恒指向首选官方链路（纯官方单线与合并频道同一语义，收藏 URL 键迁移依赖它）
        assertEquals("https://www.yangshipin.cn/tv/home?pid=600001809", cctv14.officialUrl)
        assertEquals("https://tv.cctv.com/live/cctvchild/", cctv14.officialBackupUrl)
        assertNull(cctv14.netUrl)
    }

    @Test
    fun `同归一名双链接 央视频pid首选央视网备用且不重复成纯官方单线`() {
        val merged = CloudChannelMerger.merge(cloudLives(), localLives)
        val cctv = merged.first { it.tag == "cloud_央视" }
        val cctv16 = cctv.vods.first { it.name == "CCTV16" }
        // 央视网与央视频双链接并存：央视频 pid（实测 fhd 1080p）首选、央视网降备用
        assertEquals("https://www.yangshipin.cn/tv/home?pid=600099502", cctv16.officialUrl)
        assertEquals("https://tv.cctv.com/live/cctv16", cctv16.officialBackupUrl)
        // 「CCTV16 4K」归一名同键，不再另出纯官方单线
        assertEquals(1, cctv.vods.count { ChannelSorter.normKey(it.name) == "CCTV16" })
    }

    @Test
    fun `official主备 只有央视网链接时备用为空`() {
        val merged = CloudChannelMerger.merge(cloudLives(), localLives)
        val cctv = merged.first { it.tag == "cloud_央视" }
        // 本地 CCTV13 只有央视网链接（央视频超清组无同归一名 pid）：单链挂首选、无备用
        val cctv13 = cctv.vods.first { it.name == "CCTV13" }
        assertEquals("https://tv.cctv.com/live/cctv13/", cctv13.officialUrl)
        assertNull(cctv13.officialBackupUrl)
    }

    @Test
    fun `official主备 只有央视频链接时备用为空`() {
        val merged = CloudChannelMerger.merge(cloudLives(), localLives)
        val cctv = merged.first { it.tag == "cloud_央视" }
        // 本地 CCTV8K 只有央视频 pid（云端无 CCTV8K，成纯官方单线）：单链挂首选、无备用
        val cctv8k = cctv.vods.first { it.name == "CCTV8K" }
        assertEquals("https://www.yangshipin.cn/tv/home?pid=600156816", cctv8k.officialUrl)
        assertNull(cctv8k.officialBackupUrl)
        assertEquals(LineSelector.LINE_YSP, cctv8k.line)
    }

    @Test
    fun `匹配不上的本地官方频道成纯官方单线留在央视组`() {
        val merged = CloudChannelMerger.merge(cloudLives(), localLives)
        val cctv = merged.first { it.tag == "cloud_央视" }
        for (name in listOf("CCTV8K", "CCTV5+ 体育赛事", "CGTN法语频道", "CCTV 风云剧场")) {
            val v = cctv.vods.first { it.name == name }
            assertEquals(LineSelector.LINE_YSP, v.line)
            assertTrue(v.url.startsWith("https://www.yangshipin.cn/"))
            assertNull(v.netUrl)
        }
        // 1905 非官方域、广东卫视非央视体系：都不出现在央视组
        assertEquals(0, cctv.vods.count { it.name == "1905电影" })
        assertEquals(0, cctv.vods.count { it.name == "广东卫视" })
    }

    @Test
    fun `归一含修饰词剥离后 CCTV9与CCTV12挂上官方链路`() {
        // 与 tv2.json 等价的本地三组夹具：「央视」组的 CCTV-9 纪录 / CCTV-12 社会与法
        // 归一后须与云端 CCTV9 / CCTV12 同键挂 officialUrl（CCTV9 双链接并存：央视频
        // pid 首选、央视网备用；CCTV12 仅央视网链接），且不再以纯官方单线重复追加
        val local = listOf(
            Live(tag = "cctv", name = "央视", vods = mutableListOf(
                vod("CCTV-9 纪录", "https://tv.cctv.com/live/cctvjilu/"),
                vod("CCTV-12 社会与法", "https://tv.cctv.com/live/cctv12/"),
            )),
            Live(tag = "cctv2", name = "央视频超清", vods = mutableListOf(
                vod("CCTV9 纪录", "https://www.yangshipin.cn/tv/home?pid=600004078"),
                vod("CCTV8K", "https://www.yangshipin.cn/tv/home?pid=600156816"),
            )),
            Live(tag = "shaoer", name = "少儿", vods = mutableListOf(
                vod("CCTV-14 少儿", "https://www.yangshipin.cn/tv/home?pid=600001809"),
            )),
        )
        val cloud = cloudLives()
        cloud[0].vods += vod("CCTV12", "http://hd/cctv12.m3u8")
        val merged = CloudChannelMerger.merge(cloud, local)
        val cctv = merged.first { it.tag == "cloud_央视" }
        val cctv9 = cctv.vods.first { it.name == "CCTV9" }
        assertEquals("https://www.yangshipin.cn/tv/home?pid=600004078", cctv9.officialUrl)
        assertEquals("https://tv.cctv.com/live/cctvjilu/", cctv9.officialBackupUrl)
        val cctv12 = cctv.vods.first { it.name == "CCTV12" }
        assertEquals("https://tv.cctv.com/live/cctv12/", cctv12.officialUrl)
        assertNull(cctv12.officialBackupUrl)
        assertEquals(0, cctv.vods.count { it.name == "CCTV-9 纪录" })
        assertEquals(0, cctv.vods.count { it.name == "CCTV-12 社会与法" })
    }

    @Test
    fun `卫视凤凰组不并本地且official仅央视组有`() {
        val merged = CloudChannelMerger.merge(cloudLives(), localLives)
        assertEquals(3, merged.size)
        for (live in merged.filter { it.tag != "cloud_央视" }) {
            assertTrue(live.vods.all { it.officialUrl == null && it.line == "hd" })
        }
    }

    @Test
    fun `云端为空返回空列表走本地回落`() {
        assertTrue(CloudChannelMerger.merge(emptyList(), localLives).isEmpty())
    }

    @Test
    fun `merge不修改本地输入列表`() {
        val localSize = localLives.sumOf { it.vods.size }
        val localVods = localLives.flatMap { it.vods }
        CloudChannelMerger.merge(cloudLives(), localLives)
        // 本地列表结构与 Vod 对象均不被修改（官方索引只读）
        assertEquals(localSize, localLives.sumOf { it.vods.size })
        assertTrue(localVods.all {
            it.officialUrl == null && it.officialBackupUrl == null && it.line == "hd"
        })
    }

    // ==================== 央视组定稿排序 ====================

    @Test
    fun `央视组排序 编号自然序_CGTN随后_4K8K剧场垫底`() {
        val cloud = cloudLives()
        cloud[0].vods += vod("CCTV4K", "http://hd/4k.m3u8")
        val merged = CloudChannelMerger.merge(cloud, localLives)
        val names = merged[0].vods.map { it.name }
        val idx = { n: String -> names.indexOf(n) }
        // CCTV 编号段自然序（1 < 9 < 13 < 16），4K/8K/剧场不插进编号队列
        val numbered = listOf("CCTV1", "CCTV9", "CCTV13", "CCTV16").map(idx)
        assertEquals(numbered, numbered.sorted())
        assertTrue(names.indexOf("CCTV4K") > idx("CCTV16"))
        // 「CCTV5+ 体育赛事」纯官方单线：归一后 CCTV5+ 是纯编号形态，排编号区（1 < 5+ < 9）
        assertTrue(idx("CCTV5+ 体育赛事") > idx("CCTV1"))
        assertTrue(idx("CCTV5+ 体育赛事") < idx("CCTV9"))
        // CGTN 系随编号之后；纯官方「CGTN法语频道」同区自然序在云端 CGTN 之后
        assertTrue(idx("CGTN") > idx("CCTV16"))
        assertTrue(idx("CGTN法语频道") > idx("CGTN"))
        // 垫底段：4K/8K/剧场/非编号中文台全在 CGTN 区之后
        for (tail in listOf("CCTV8K", "CCTV 风云剧场", "央视台球", "CCTV4K")) {
            assertTrue("[$tail] 应在 CGTN 之后", idx(tail) > idx("CGTN"))
        }
    }

    @Test
    fun `央视组排序 同档内按归一名比较 官方横线名按频道号归位`() {
        // 官方单线显示名带横线与空格（CCTV-4 中文国际），按显示名自然序会因
        // 首段 "CCTV-" > "CCTV" 被排到全部无横线名之后；按归一名（CCTV4）须按号归位
        val vods = mutableListOf(
            vod("CCTV17", "http://hd/cctv17.m3u8"),
            vod("CCTV-4 中文国际", "https://tv.cctv.com/live/cctv4/"),
            vod("CCTV12", "http://hd/cctv12.m3u8"),
            vod("CCTV1", "http://hd/cctv1.m3u8"),
            vod("CCTV-13 新闻", "https://tv.cctv.com/live/cctv13/"),
            vod("CCTV5", "http://hd/cctv5.m3u8"),
            vod("CCTV14 少儿", "https://www.yangshipin.cn/tv/home?pid=600001809"),
            vod("CCTV3", "http://hd/cctv3.m3u8"),
            vod("CCTV15", "http://hd/cctv15.m3u8"),
            vod("CCTV2", "http://hd/cctv2.m3u8"),
        )
        ChannelSorter.sortMergedCctv(vods)
        assertEquals(
            listOf(
                "CCTV1", "CCTV2", "CCTV3", "CCTV-4 中文国际", "CCTV5",
                "CCTV12", "CCTV-13 新闻", "CCTV14 少儿", "CCTV15", "CCTV17",
            ),
            vods.map { it.name }
        )
    }

    @Test
    fun `央视组排序 CCTV5加体育赛事排在CCTV5之后CCTV6之前`() {
        // 「CCTV-5+ 体育赛事」归一为 CCTV5+，自然序 5 < 5+（段数多者靠后）< 6
        val vods = mutableListOf(
            vod("CCTV6", "http://hd/cctv6.m3u8"),
            vod("CCTV-5+ 体育赛事", "https://www.yangshipin.cn/tv/home?pid=600001817"),
            vod("CCTV5", "http://hd/cctv5.m3u8"),
        )
        ChannelSorter.sortMergedCctv(vods)
        assertEquals(
            listOf("CCTV5", "CCTV-5+ 体育赛事", "CCTV6"),
            vods.map { it.name }
        )
    }

    @Test
    fun `央视组排序 回归 CGTN系在编号后4K8K前且4K在8K前`() {
        // 分档不受归一名比较影响：CGTN 系（tier1）仍在全部编号频道（tier0）之后、
        // CCTV4K/CCTV8K（tier2）之前。tier2 内 4K/8K 不同键：4K 后缀在剥离表被剥
        // （normKey 得 CCTV）、8K 不在剥离表（normKey 得 CCTV8K），段数少者靠前，
        // 故 CCTV8K 输入在前也会被排到 CCTV4K 之后
        val vods = mutableListOf(
            vod("CCTV8K", "https://www.yangshipin.cn/tv/home?pid=600156816"),
            vod("CGTN法语频道", "https://www.yangshipin.cn/tv/home?pid=600084704"),
            vod("CCTV17", "http://hd/cctv17.m3u8"),
            vod("CCTV4K", "https://www.yangshipin.cn/tv/home?pid=600002264"),
            vod("CCTV1", "http://hd/cctv1.m3u8"),
            vod("CGTN", "http://hd/cgtn.m3u8"),
        )
        ChannelSorter.sortMergedCctv(vods)
        val names = vods.map { it.name }
        val idx = { n: String -> names.indexOf(n) }
        for (numbered in listOf("CCTV1", "CCTV17")) {
            assertTrue(idx("CGTN") > idx(numbered))
            assertTrue(idx("CGTN法语频道") > idx(numbered))
        }
        assertTrue(idx("CGTN") < idx("CCTV4K"))
        assertTrue(idx("CGTN") < idx("CCTV8K"))
        assertTrue(idx("CCTV4K") < idx("CCTV8K"))
    }

    // ==================== 收藏键迁移（一次性幂等） ====================

    @Test
    fun `迁移 URL键对officialUrl_local键按归一名_cloud键不动`() {
        val merged = CloudChannelMerger.merge(cloudLives(), localLives)
        val keys = linkedSetOf(
            "cloud#央视台球",                                   // cloud# 键：不动
            "https://tv.cctv.com/live/cctv13/",                // 官方 URL 键：→ cloud#CCTV13
            "https://www.yangshipin.cn/tv/home?pid=600001817", // 央视频 URL 键：→ cloud#CCTV5+ 体育赛事
            "local#CCTV-16 奥林匹克",                           // local# 键归一 CCTV16：→ cloud#CCTV16
            "local#广东卫视",                                   // 合并后无此频道：原样保留
            "http://old-cloud-direct.m3u8",                    // 匹配不上的 URL 键：原样保留
        )
        val out = CloudChannelMerger.migrateFavoriteKeys(keys, merged)
        assertEquals(
            linkedSetOf(
                "cloud#央视台球",
                "cloud#CCTV13",
                "cloud#CCTV5+ 体育赛事",
                "cloud#CCTV16",
                "local#广东卫视",
                "http://old-cloud-direct.m3u8",
            ),
            out
        )
    }

    @Test
    fun `迁移幂等 迁移产物再跑一遍不再变化`() {
        val merged = CloudChannelMerger.merge(cloudLives(), localLives)
        val keys = linkedSetOf(
            "https://tv.cctv.com/live/cctv13/",
            "local#CCTV-16 奥林匹克",
            "cloud#凤凰中文",
        )
        val once = CloudChannelMerger.migrateFavoriteKeys(keys, merged)
        val twice = CloudChannelMerger.migrateFavoriteKeys(once, merged)
        assertEquals(once, twice)
    }

    @Test
    fun `迁移 央视网链接只是备用键仍迁移为cloud键`() {
        val merged = CloudChannelMerger.merge(cloudLives(), localLives)
        // CCTV16 的央视网链接新规则下只是 officialBackupUrl；旧版本收藏键存的就是它，
        // 升级后仍要对上迁移到 cloud#频道名（线路主备调整不影响收藏对位）
        val out = CloudChannelMerger.migrateFavoriteKeys(
            linkedSetOf("https://tv.cctv.com/live/cctv16"), merged)
        assertEquals("cloud#CCTV16", out.single())
    }

    @Test
    fun `迁移键名与回填键体系一致 cloud加vod显示名`() {
        val merged = CloudChannelMerger.merge(cloudLives(), localLives)
        val out = CloudChannelMerger.migrateFavoriteKeys(
            linkedSetOf("https://tv.cctv.com/live/cctv13/"), merged)
        // 回填判定是 "cloud#${vod.name}"（applyCloudUpdate），迁移键必须同格式才能命中
        val cctv13 = merged[0].vods.first { it.name == "CCTV13" }
        assertEquals("cloud#${cctv13.name}", out.single())
    }

    // ==================== parse 的 x-line 双条合并 ====================

    @Test
    fun `parse 同频道hd+net两条合并为一个vod`() {
        val m3u8 = """
            #EXTM3U
            #EXTINF:-1 tvg-name="CCTV1[1080][H264]" x-line="hd" group-title="央视",CCTV1
            http://hd/cctv1.m3u8
            #EXTINF:-1 tvg-name="CCTV1[1080][H264]" x-line="net" group-title="央视",CCTV1
            http://net/cctv1.m3u8
        """.trimIndent()
        val lives = CloudChannelSource.parse(m3u8)
        assertEquals(1, lives.size)
        val cctv = lives[0]
        // 显示名不再带「网络源·」前缀
        assertEquals("央视", cctv.name)
        val v = cctv.vods.single()
        assertEquals("CCTV1", v.name)
        assertEquals("http://hd/cctv1.m3u8", v.url)
        assertEquals("http://net/cctv1.m3u8", v.netUrl)
        assertEquals("hd", v.line)
    }

    @Test
    fun `parse net条元数据随线路保留_凤凰FLV与UA`() {
        val m3u8 = """
            #EXTM3U
            #EXTINF:-1 tvg-name="凤凰中文[1080][H264]" x-line="hd" group-title="凤凰",凤凰中文
            http://hd/fhzw.m3u8
            #EXTINF:-1 tvg-name="凤凰中文[FLV]" http-user-agent="iPhone" x-line="net" group-title="凤凰",凤凰中文
            http://net/fhzw.flv
        """.trimIndent()
        val fh = CloudChannelSource.parse(m3u8)[0].vods.single()
        assertEquals("http://hd/fhzw.m3u8", fh.url)
        assertEquals("http://net/fhzw.flv", fh.netUrl)
        // net 条的 UA/FLV 标记挂到 netUa/netFlv（FLV 按 tvg-name 标记判定），hd 条不受影响
        assertEquals("iPhone", fh.netUa)
        assertTrue(fh.netFlv)
        assertFalse(fh.flv)
    }

    @Test
    fun `parse 纯net条异常清单net源提为主链`() {
        val m3u8 = """
            #EXTM3U
            #EXTINF:-1 tvg-name="CCTV5" x-line="net" group-title="央视",CCTV5
            http://net/cctv5.m3u8
        """.trimIndent()
        val v = CloudChannelSource.parse(m3u8)[0].vods.single()
        assertEquals("http://net/cctv5.m3u8", v.url)
        assertNull(v.netUrl)
        assertEquals("hd", v.line)
    }

    @Test
    fun `parse 旧格式无x-line照旧单线路`() {
        val m3u8 = """
            #EXTM3U
            # 每频道一条最高画质可播源 | 生成: 2026-11-30 12:49 UTC
            #EXTINF:-1 tvg-name="CCTV1[1080][H264]" group-title="央视",CCTV1
            http://old/cctv1.m3u8
        """.trimIndent()
        val lives = CloudChannelSource.parse(m3u8)
        val v = lives[0].vods.single()
        assertEquals("http://old/cctv1.m3u8", v.url)
        assertNull(v.netUrl)
        assertEquals("hd", v.line)
        assertEquals("H264", v.codec)
    }

    @Test
    fun `mergeLines 同归一名多hd取首条且不重复`() {
        val vods = listOf(
            vod("CCTV1", "http://hd-a/cctv1.m3u8"),
            vod("CCTV1", "http://hd-b/cctv1.m3u8"),
            vod("CCTV-1", "http://net/cctv1.m3u8", line = "net"),
        )
        val out = CloudChannelSource.mergeLines(vods)
        assertEquals(1, out.size)
        assertEquals("http://hd-a/cctv1.m3u8", out[0].url)
        assertEquals("http://net/cctv1.m3u8", out[0].netUrl)
    }

    @Test
    fun `mergeLines CGTN与CGTN纪录不同键各留一条`() {
        // 修饰词剥离只对 CCTV 编号频道生效：CGTN 与 CGTN纪录 归一键不同，
        // 双 hd 条不合并，两条独立输出（这也是修饰词不能进通用剥离表的原因）
        val vods = listOf(
            vod("CGTN", "http://hd/cgtn.m3u8"),
            vod("CGTN纪录", "http://hd/cgtnjilu.m3u8"),
        )
        val out = CloudChannelSource.mergeLines(vods)
        assertEquals(2, out.size)
        assertEquals(listOf("CGTN", "CGTN纪录"), out.map { it.name })
    }

    @Test
    fun `parse输出组内归一名唯一`() {
        val m3u8 = buildString {
            appendLine("#EXTM3U")
            appendLine("""#EXTINF:-1 tvg-name="CCTV1[1080][H264]" x-line="hd" group-title="央视",CCTV1""")
            appendLine("http://hd/cctv1.m3u8")
            appendLine("""#EXTINF:-1 tvg-name="CCTV-1综合[1080][H264]" x-line="net" group-title="央视",CCTV-1综合""")
            appendLine("http://net/cctv1.m3u8")
            appendLine("""#EXTINF:-1 tvg-name="CCTV 1[720][H264]" group-title="央视",CCTV 1""")
            appendLine("http://hd2/cctv1.m3u8")
        }
        val cctv = CloudChannelSource.parse(m3u8)[0]
        assertEquals(1, cctv.vods.size)
        assertEquals("http://hd/cctv1.m3u8", cctv.vods[0].url)
    }

    // ==================== 清晰度档位（issue#203⑤） ====================

    @Test
    fun `parse 捕获tvg-name分辨率标注存quality`() {
        val m3u8 = """
            #EXTM3U
            #EXTINF:-1 tvg-name="CCTV1[1080][H264]" group-title="央视",CCTV1
            http://hd/cctv1.m3u8
            #EXTINF:-1 tvg-name="CCTV2[720][HEVC]" group-title="央视",CCTV2
            http://hd/cctv2.m3u8
            #EXTINF:-1 tvg-name="CCTV3[FLV]" group-title="央视",CCTV3
            http://hd/cctv3.flv
            #EXTINF:-1 tvg-name="CCTV4" group-title="央视",CCTV4
            http://hd/cctv4.m3u8
        """.trimIndent()
        val vods = CloudChannelSource.parse(m3u8)[0].vods
        assertEquals("1080", vods.first { it.name == "CCTV1" }.quality)
        assertEquals("720", vods.first { it.name == "CCTV2" }.quality)
        // [FLV] 是容器标注不是分辨率；无标注为空
        assertEquals("", vods.first { it.name == "CCTV3" }.quality)
        assertEquals("", vods.first { it.name == "CCTV4" }.quality)
    }

    @Test
    fun `parse hd主条quality保留 net条档位不串线`() {
        val m3u8 = """
            #EXTM3U
            #EXTINF:-1 tvg-name="CCTV1[1080][H264]" x-line="hd" group-title="央视",CCTV1
            http://hd/cctv1.m3u8
            #EXTINF:-1 tvg-name="CCTV1[720][H264]" x-line="net" group-title="央视",CCTV1
            http://net/cctv1.m3u8
        """.trimIndent()
        val v = CloudChannelSource.parse(m3u8)[0].vods.single()
        assertEquals("http://hd/cctv1.m3u8", v.url)
        assertEquals("1080", v.quality)
    }

    @Test
    fun `merge 纯官方单线按名称打4K8K档`() {
        val merged = CloudChannelMerger.merge(cloudLives(), localLives)
        val cctv = merged.first { it.tag == "cloud_央视" }
        assertEquals("8K", cctv.vods.first { it.name == "CCTV8K" }.quality)
        // 无 4K/8K/剧场字样的央视频链路按链路形态打档（2026-12-27 MuMu 实测普通频道 1080P）
        assertEquals("1080", cctv.vods.first { it.name == "CCTV5+ 体育赛事" }.quality)
        assertEquals("1080", cctv.vods.first { it.name == "CGTN法语频道" }.quality)
    }

    @Test
    fun `merge 纯官方单线4K按名称打档`() {
        // 独立 local fixture：「CCTV16 4K」归一名会被本地 CCTV-16 首见压掉（putOfficial
        // 首见优先），用归一独立的 CCTV4K（normKey 剥 4K 后缀得 "CCTV"）验证按名称打档
        val local = listOf(
            Live(tag = "cctv2", name = "央视频超清", vods = mutableListOf(
                vod("CCTV4K", "https://www.yangshipin.cn/tv/home?pid=600002264"),
            )),
        )
        val merged = CloudChannelMerger.merge(cloudLives(), local)
        val cctv = merged.first { it.tag == "cloud_央视" }
        val v = cctv.vods.first { it.name == "CCTV4K" }
        assertEquals(LineSelector.LINE_YSP, v.line)
        assertEquals("4K", v.quality)
    }

    @Test
    fun `merge 纯官方单线央视官网链路打720央视频链路打档`() {
        // 云端央视组不含 CCTV-4 / CCTV14：两条本地官方频道成纯官方单线。夹具按 tv2.json
        // 实际组别放（localOfficialIndex 白名单：「央视」组仅收 tv.cctv.com/live/ 链接、
        // 「央视频超清」组仅收 yangshipin pid 链接）：官网链路实测打 720 高清档，
        // 央视频链路按 2026-12-27 MuMu 实测打档（普通频道 1080P、剧场类 720P）
        val local = listOf(
            Live(tag = "cctv", name = "央视", vods = mutableListOf(
                vod("CCTV-4 中文国际", "https://tv.cctv.com/live/cctv4/"),
            )),
            Live(tag = "cctv2", name = "央视频超清", vods = mutableListOf(
                vod("CCTV-14 少儿", "https://www.yangshipin.cn/tv/home?pid=600001809"),
            )),
        )
        val merged = CloudChannelMerger.merge(cloudLives(), local)
        val cctv = merged.first { it.tag == "cloud_央视" }
        assertEquals("720", cctv.vods.first { it.name == "CCTV-4 中文国际" }.quality)
        assertEquals("1080", cctv.vods.first { it.name == "CCTV-14 少儿" }.quality)
    }

    @Test
    fun `merge 云端标注与官方单线档位互不影响`() {
        // 云端 CCTV8K 带 [1080] 标注：匹配上本地官方链路成合并频道（不出纯官方单线），
        // 档位保持云端标注，不吃本地名称的 8K
        val m3u8 = """
            #EXTM3U
            #EXTINF:-1 tvg-name="CCTV8K[1080][H264]" group-title="央视",CCTV8K
            http://hd/cctv8k.m3u8
        """.trimIndent()
        val cloud = listOf(
            Live(tag = "cloud_央视", name = "央视", vods = CloudChannelSource.parse(m3u8)[0].vods),
            Live(tag = "cloud_卫视", name = "卫视", vods = mutableListOf(vod("东方卫视", "http://hd/dftv.m3u8"))),
            Live(tag = "cloud_凤凰", name = "凤凰", vods = mutableListOf(vod("凤凰中文", "http://hd/fhzw.m3u8"))),
        )
        val merged = CloudChannelMerger.merge(cloud, localLives)
        val cctv = merged.first { it.tag == "cloud_央视" }
        assertEquals(1, cctv.vods.count { it.name == "CCTV8K" })
        val v = cctv.vods.first { it.name == "CCTV8K" }
        assertEquals("1080", v.quality)
        assertEquals("hd", v.line)
    }

    @Test
    fun `officialQuality 名称4K8K字样打档`() {
        assertEquals("8K", CloudChannelMerger.officialQuality("CCTV8K", "https://www.yangshipin.cn/tv/home?pid=600156816"))
        assertEquals("4K", CloudChannelMerger.officialQuality("CCTV16 4K", "https://www.yangshipin.cn/tv/home?pid=600099502"))
        assertEquals("4K", CloudChannelMerger.officialQuality("cctv4k", "https://www.yangshipin.cn/tv/home?pid=600002264"))
        assertEquals("1080", CloudChannelMerger.officialQuality("CGTN法语频道", "https://www.yangshipin.cn/tv/home?pid=600084704"))
        assertEquals("720", CloudChannelMerger.officialQuality("CCTV 风云剧场", "https://www.yangshipin.cn/tv/home?pid=600099658"))
    }

    @Test
    fun `officialQuality 央视官网链路打720央视频打档`() {
        assertEquals("720", CloudChannelMerger.officialQuality("CCTV-4 中文国际", "https://tv.cctv.com/live/cctv4"))
        assertEquals("720", CloudChannelMerger.officialQuality("CCTV-13 新闻", "https://tv.cctv.com/live/cctv13/"))
        // 4K/8K 字样优先于链路形态
        assertEquals("4K", CloudChannelMerger.officialQuality("CCTV4K", "https://www.yangshipin.cn/tv/home?pid=600002264"))
        assertEquals("8K", CloudChannelMerger.officialQuality("CCTV8K", "https://www.yangshipin.cn/tv/home?pid=600156816"))
        // 2026-12-27 MuMu 九频道实测：央视频普通频道 1080P、剧场类 720P
        assertEquals("1080", CloudChannelMerger.officialQuality("CCTV14 少儿", "https://www.yangshipin.cn/tv/home?pid=600001809"))
        assertEquals("1080", CloudChannelMerger.officialQuality("CGTN法语频道", "https://www.yangshipin.cn/tv/home?pid=600084704"))
        assertEquals("720", CloudChannelMerger.officialQuality("CCTV 风云剧场", "https://www.yangshipin.cn/tv/home?pid=600099658"))
        assertEquals("720", CloudChannelMerger.officialQuality("CCTV 第一剧场", "https://www.yangshipin.cn/tv/home?pid=600099655"))
        assertEquals("720", CloudChannelMerger.officialQuality("CCTV 怀旧剧场", "https://www.yangshipin.cn/tv/home?pid=600099620"))
    }
}
