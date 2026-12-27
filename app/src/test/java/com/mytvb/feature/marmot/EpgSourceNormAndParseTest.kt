package com.mytvb.feature.marmot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.io.Reader
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

/**
 * [EpgSource] 频道名归一化 + 迷你 XMLTV 解析 + getNowNext 判定。
 *
 * JVM 单测没有 XmlPullParser 实现类（android.jar 只有 API 桩），故用 [MiniPullParser]
 * 注入 [EpgSource.newParser]（扫描器只依赖 next/getName/getAttributeValue/getText/setInput）。
 * 时间一律用固定 epoch 注入（[epoch] 以 GMT+8 GregorianCalendar 为参照，交叉验证
 * daysFromCivil 纯整数算法），不依赖真实时钟。
 */
class EpgSourceNormAndParseTest {

    /** 迷你 XMLTV：2 个 channel（CCTV1 带 2 个 display-name）/ 4 条 programme（含节目间隙）。 */
    private val miniXml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <tv>
          <channel id="CCTV1">
            <display-name>CCTV-1综合</display-name>
            <display-name>CCTV1</display-name>
          </channel>
          <channel id="湖南卫视">
            <display-name>湖南卫视</display-name>
          </channel>
          <programme start="20261210060000 +0800" stop="20261210070000 +0800" channel="CCTV1">
            <title lang="zh">朝闻天下</title>
          </programme>
          <programme start="20261210070000 +0800" stop="20261210080000 +0800" channel="CCTV1">
            <title lang="zh">新闻联播</title>
          </programme>
          <programme start="20261210090000 +0800" stop="20261210100000 +0800" channel="CCTV1">
            <title lang="zh">黄金档</title>
          </programme>
          <programme start="20261210000000 +0800" stop="20261210235900 +0800" channel="湖南卫视">
            <title lang="zh">全天剧场</title>
          </programme>
        </tv>
    """.trimIndent()

    @Before
    fun setUp() {
        // JVM 单测无 XmlPullParser 实现类，注入自写假 parser（行为对齐：首次 next 返回 START_DOCUMENT）
        EpgSource.newParser = { MiniPullParser(miniXml) }
        EpgSource.loadedTable = emptyMap()
    }

    /** 指定时区的本地时间 → epoch 秒（作 daysFromCivil 纯整数算法的参照真值）。 */
    private fun epochAt(zone: String, year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int = 0): Long {
        val cal = GregorianCalendar(TimeZone.getTimeZone(zone), Locale.US)
        cal.clear()
        cal.set(year, month - 1, day, hour, minute, second)
        return cal.timeInMillis / 1000
    }

    /** GMT+8 本地时间 → epoch 秒（EPG 主源偏移）。 */
    private fun epoch(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int = 0) =
        epochAt("GMT+08:00", year, month, day, hour, minute, second)

    private fun d10(hour: Int, minute: Int) = epoch(2026, 12, 10, hour, minute)

    // ==================== 频道名归一化 ====================

    @Test
    fun `归一化 需求给定的全部用例`() {
        assertEquals("CCTV1", EpgSource.normEpgKey("CCTV-1综合"))
        // 5+ 的加号不能丢：先剥「体育赛事」得 CCTV5+，不得误剥成别的
        assertEquals("CCTV5+", EpgSource.normEpgKey("CCTV-5+体育赛事"))
        assertEquals("CCTV1", EpgSource.normEpgKey("CCTV 1"))
        assertEquals("CCTV13", EpgSource.normEpgKey("CCTV13新闻"))
        assertEquals("湖南卫视", EpgSource.normEpgKey("湖南卫视"))
        assertEquals("湖南卫视", EpgSource.normEpgKey("湖南卫视 50 FPS"))
        assertEquals("东方卫视", EpgSource.normEpgKey("东方卫视"))
    }

    @Test
    fun `归一化 大小写连字符变体归同键`() {
        assertEquals("CCTV1", EpgSource.normEpgKey("cctv-1"))
        assertEquals("CCTV5+", EpgSource.normEpgKey("CCTV-5+ 体育赛事"))
        assertEquals(EpgSource.normEpgKey("CCTV-5+体育赛事"), EpgSource.normEpgKey("CCTV5+ HD"))
        // 纯编号 CCTV5 不含任何后缀，不受剥离影响
        assertEquals("CCTV5", EpgSource.normEpgKey("CCTV5"))
        // 裸"高清"不做整名剥空
        assertEquals("高清", EpgSource.normEpgKey("高清"))
    }

    @Test
    fun `归一化 CCTV编号后的修饰词剥到纯编号`() {
        // tv2.json「央视」组显示名（2026-12-27 修复 CCTV-9~12 官方链路匹配不上云端）
        assertEquals("CCTV9", EpgSource.normEpgKey("CCTV-9 纪录"))
        assertEquals("CCTV10", EpgSource.normEpgKey("CCTV-10 科教"))
        assertEquals("CCTV11", EpgSource.normEpgKey("CCTV-11 戏曲"))
        assertEquals("CCTV12", EpgSource.normEpgKey("CCTV-12 社会与法"))
        assertEquals("CCTV9", EpgSource.normEpgKey("CCTV9 纪录"))
        // 不误伤：非 CCTV 编号形态的含这些词的名字原样保留（CGTN 与 CGTN纪录须不同键）
        assertEquals("CGTN纪录", EpgSource.normEpgKey("CGTN纪录"))
        assertEquals("CGTN外语纪录频道", EpgSource.normEpgKey("CGTN外语纪录频道"))
        assertEquals("浙江之江纪录", EpgSource.normEpgKey("浙江之江纪录"))
        assertEquals("广东岭南戏曲", EpgSource.normEpgKey("广东岭南戏曲"))
        assertEquals("北京纪实科教", EpgSource.normEpgKey("北京纪实科教"))
        assertEquals("山西社会与法治", EpgSource.normEpgKey("山西社会与法治"))
    }

    // ==================== XMLTV 时间解析 ====================

    @Test
    fun `xmltv时间 带加八偏移与参照历法一致`() {
        assertEquals(d10(6, 0), EpgSource.parseXmltvTime("20261210060000 +0800"))
        assertEquals(d10(7, 30, ), EpgSource.parseXmltvTime("20261210073000 +0800"))
        // 西五区：同一钟面在 GMT-5 参照历法下即真实时刻
        assertEquals(
            epochAt("GMT-05:00", 2026, 12, 10, 7, 30),
            EpgSource.parseXmltvTime("20261210073000 -0500")
        )
    }

    @Test
    fun `xmltv时间 畸形输入返回哨兵值`() {
        assertEquals(Long.MIN_VALUE, EpgSource.parseXmltvTime(null))
        assertEquals(Long.MIN_VALUE, EpgSource.parseXmltvTime(""))
        assertEquals(Long.MIN_VALUE, EpgSource.parseXmltvTime("garbage"))
        assertEquals(Long.MIN_VALUE, EpgSource.parseXmltvTime("20261210073 +0800"))
    }

    // ==================== 解析 + getNowNext 判定 ====================

    @Test
    fun `解析 两个频道按归一名入表且节目数正确`() {
        val table = EpgSource.parse(miniXml, listOf("CCTV-1 综合", "湖南卫视 50 FPS", "不存在的台"))
        assertEquals(setOf("CCTV1", "湖南卫视"), table.keys)
        assertEquals(3, table["CCTV1"]?.size)
        assertEquals(1, table["湖南卫视"]?.size)
        // 按 start 升序
        val cctv = table["CCTV1"]!!
        assertEquals(d10(6, 0), cctv[0].startEpoch)
        assertEquals(d10(7, 0), cctv[0].endEpoch)
        assertEquals("朝闻天下", cctv[0].title)
    }

    @Test
    fun `当前节目 正播中给当前与下一期`() {
        EpgSource.loadedTable = EpgSource.parse(miniXml, listOf("CCTV-1 综合"))
        val nn = EpgSource.getNowNext("CCTV-1 综合", d10(7, 30))!!
        assertEquals("新闻联播", nn.current?.title)
        assertEquals(d10(7, 0), nn.current?.startEpoch)
        assertEquals(d10(8, 0), nn.current?.endEpoch)
        assertEquals("黄金档", nn.next?.title)
        assertEquals(d10(9, 0), nn.next?.startEpoch)
    }

    @Test
    fun `节目间隙 current为null只给下一期`() {
        EpgSource.loadedTable = EpgSource.parse(miniXml, listOf("CCTV-1 综合"))
        // 08:00-09:00 无节目区间
        val nn = EpgSource.getNowNext("CCTV1", d10(8, 30))!!
        assertNull(nn.current)
        assertEquals("黄金档", nn.next?.title)
    }

    @Test
    fun `当日之前 current为null下一期为首条`() {
        EpgSource.loadedTable = EpgSource.parse(miniXml, listOf("CCTV-1 综合"))
        val nn = EpgSource.getNowNext("CCTV1", d10(5, 0))!!
        assertNull(nn.current)
        assertEquals("朝闻天下", nn.next?.title)
    }

    @Test
    fun `全部播完返回null`() {
        EpgSource.loadedTable = EpgSource.parse(miniXml, listOf("CCTV-1 综合"))
        assertNull(EpgSource.getNowNext("CCTV1", d10(23, 0)))
    }

    @Test
    fun `单条节目无下一期且跨午夜区间正常判定`() {
        EpgSource.loadedTable = EpgSource.parse(miniXml, listOf("湖南卫视"))
        val nn = EpgSource.getNowNext("湖南卫视 50 FPS", d10(12, 0))!!
        assertEquals("全天剧场", nn.current?.title)
        assertNull(nn.next)
    }

    @Test
    fun `未匹配频道与空表返回null`() {
        EpgSource.loadedTable = EpgSource.parse(miniXml, listOf("CCTV-1 综合"))
        assertNull(EpgSource.getNowNext("广东卫视", d10(7, 30)))
        EpgSource.loadedTable = emptyMap()
        assertNull(EpgSource.getNowNext("CCTV1", d10(7, 30)))
    }
}

// ==================== 假 XmlPullParser（自 token 化迷你 XML，文件顶层供嵌套类访问） ====================

private data class Tok(
    val type: Int,
    val name: String?,
    val attrs: Map<String, String>?,
    val text: String?,
)

private val ATTR_RE = Regex("([^=\\s>]+)\\s*=\\s*\"([^\"]*)\"")
private val TAG_RE = Regex(
    "<!--.*?-->|<\\?[^>]*\\?>|</([^>\\s]+)>|<([^>\\s/]+)((?:\\s+[^=\\s>]+\\s*=\\s*\"[^\"]*\")*)\\s*(/?)>"
)

private fun tokenize(xml: String): List<Tok> {
    val toks = ArrayList<Tok>()
    toks.add(Tok(XmlPullParser.START_DOCUMENT, null, null, null)) // 对齐 kxml：首次 next 返回文档起始
    var idx = 0
    for (m in TAG_RE.findAll(xml)) {
        val gap = xml.substring(idx, m.range.first)
        if (gap.isNotBlank()) toks.add(Tok(XmlPullParser.TEXT, null, null, gap))
        idx = m.range.last + 1
        val name: String
        val attrs: Map<String, String>
        var isEnd = false
        var selfClose = false
        when {
            m.groupValues[1].isNotEmpty() -> { // 结束标签
                name = m.groupValues[1]
                attrs = emptyMap()
                isEnd = true
            }
            m.groupValues[2].isNotEmpty() -> { // 开始标签
                name = m.groupValues[2]
                attrs = ATTR_RE.findAll(m.groupValues[3]).associate { it.groupValues[1] to it.groupValues[2] }
                selfClose = m.groupValues[4] == "/"
            }
            else -> continue // 注释 / 声明，跳过
        }
        if (isEnd) {
            toks.add(Tok(XmlPullParser.END_TAG, name, null, null))
        } else {
            toks.add(Tok(XmlPullParser.START_TAG, name, attrs, null))
            if (selfClose) toks.add(Tok(XmlPullParser.END_TAG, name, null, null))
        }
    }
    val tail = xml.substring(idx)
    if (tail.isNotBlank()) toks.add(Tok(XmlPullParser.TEXT, null, null, tail))
    return toks
}

/** EpgSource 扫描器只用 next/getName/getAttributeValue/getText/setInput，其余给良性默认。 */
private class MiniPullParser(xml: String) : XmlPullParser {
    private val toks = tokenize(xml)
    private var pos = -1
    private var cur: Tok? = null

    override fun next(): Int {
        pos++
        cur = toks.getOrNull(pos)
        return cur?.type ?: XmlPullParser.END_DOCUMENT
    }

    override fun getName(): String? = cur?.name
    override fun getText(): String? = cur?.text
    override fun getAttributeValue(namespace: String?, name: String): String? = cur?.attrs?.get(name)
    override fun setInput(reader: Reader?) { /* 构造时已喂入 */ }

    override fun getEventType(): Int = cur?.type ?: XmlPullParser.START_DOCUMENT
    override fun getAttributeCount(): Int = cur?.attrs?.size ?: 0
    override fun getAttributeName(index: Int): String? = cur?.attrs?.keys?.elementAtOrNull(index)
    override fun getAttributeValue(index: Int): String? = cur?.attrs?.values?.elementAtOrNull(index)
    override fun nextToken(): Int = next()
    override fun getDepth(): Int = 0
    override fun getLineNumber(): Int = 0
    override fun getColumnNumber(): Int = 0
    override fun isWhitespace(): Boolean = false
    override fun getPrefix(): String? = null
    override fun getNamespace(prefix: String?): String? = null
    override fun getNamespaceCount(depth: Int): Int = 0
    override fun getNamespacePrefix(position: Int): String? = null
    override fun getNamespaceUri(position: Int): String? = null
    override fun getPositionDescription(): String? = null
    override fun isAttributeDefault(index: Int): Boolean = false
    override fun getAttributeNamespace(index: Int): String? = null
    override fun getAttributePrefix(index: Int): String? = null
    override fun getAttributeType(index: Int): String? = null
    override fun require(type: Int, namespace: String?, name: String?) {}
    override fun nextTag(): Int = next()
    override fun nextText(): String? = getText()
    override fun defineEntityReplacementText(entityName: String?, entityValue: String?) {}
    override fun getFeature(name: String?): Boolean = false
    override fun setFeature(name: String?, state: Boolean) {}
    override fun getProperty(name: String?): Any? = null
    override fun setProperty(name: String?, value: Any?) {}
    override fun setInput(inputStream: InputStream?, inputEncoding: String?) {}
    override fun getInputEncoding(): String? = null
    override fun getTextCharacters(holderForStartAndLength: IntArray?): CharArray? = null
    override fun isEmptyElementTag(): Boolean = false
    override fun getNamespace(): String? = null
}
