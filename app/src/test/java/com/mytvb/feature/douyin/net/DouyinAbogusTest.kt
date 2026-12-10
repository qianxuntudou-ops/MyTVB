package com.mytvb.feature.douyin.net

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * a_bogus 移植验证（三类，互相独立）：
 * 1) 固定向量——Python stdlib 参考实现（与 Go 源逐行对照）生成的 9 组输入/期望输出，
 *    rng 用回放源逐次核对 intN 的方法/入参/返回值与调用次数，钉死与 Go 源完全一致的
 *    随机调用序列（Go 实参从左到右求值）；
 * 2) 真实浏览器样本——抖音自家 bdms.js 产出的 3 组 a_bogus 解码对拍：确定性字段必须
 *    与我方按同 query/UA/时钟重建的一致（解码函数移植自参考仓 internal/sign/abogus_test.go）；
 * 3) 确定性——同输入同回放序列结果必同；换一个不同的 rng，只变噪声载体，
 *    签名长度与可解码的确定性字段不变。
 *
 * 数据文件在 app/src/test/resources/douyin/（medusa_vectors.json 同款 classLoader 读法）。
 */
class DouyinAbogusTest {

    // ---- 回放 rng：按 vectors.json 的 rng_calls 记录逐次返回，同时核对方法/入参/次数 ----

    private class ReplayRand(calls: JSONArray) : DouyinRand {
        private val methods = Array(calls.length()) { i -> calls.getJSONObject(i).getString("method") }
        private val args = IntArray(calls.length()) { i -> calls.getJSONObject(i).getJSONArray("args").getInt(0) }
        private val rets = IntArray(calls.length()) { i -> calls.getJSONObject(i).getInt("ret") }
        private var idx = 0

        override fun intN(n: Int): Int {
            assertTrue("rng 调用超出记录（#$idx）", idx < rets.size)
            assertEquals("rng #$idx method", "IntN", methods[idx])
            assertEquals("rng #$idx 入参", args[idx], n)
            return rets[idx++]
        }

        fun verifyAll(label: String) {
            assertEquals("$label: rng 调用次数", rets.size, idx)
        }
    }

    private fun loadVectors(): JSONObject {
        val text = javaClass.classLoader!!.getResource("douyin/abogus_vectors.json")!!.readText(Charsets.UTF_8)
        return JSONObject(text)
    }

    private fun signVector(v: JSONObject, rng: DouyinRand): String =
        DouyinAbogus(v.getString("ua"), v.getString("browser_info"), rng)
            .sign(v.getString("query"), v.getString("body"), v.getLong("now_ms"))

    /** 测试一：9 组固定向量，签名逐字节等于参考实现期望值。逐组独立执行，
     *  一组失败不影响其余组，最后一次性抛出全部失败。 */
    @Test
    fun fixedVectors() {
        val vectors = loadVectors().getJSONArray("vectors")
        assertEquals("向量组数", 9, vectors.length())
        val failures = mutableListOf<String>()
        for (i in 0 until vectors.length()) {
            val v = vectors.getJSONObject(i)
            val name = v.getString("name")
            try {
                val replay = ReplayRand(v.getJSONArray("rng_calls"))
                assertEquals(
                    "$name: 签名不一致",
                    v.getString("expected"),
                    signVector(v, replay),
                )
                replay.verifyAll(name)
            } catch (e: AssertionError) {
                failures.add("[$i] $name: ${e.message}")
            }
        }
        assertTrue(
            "固定向量失败 ${failures.size}/${vectors.length()} 组:\n" + failures.joinToString("\n"),
            failures.isEmpty(),
        )
    }

    // ---- 解码函数：移植自参考仓 internal/sign/abogus_test.go ----

    private class Decoded(val fields: ByteArray, val browserInfo: String, val nowMs: Long)

    /** unmaskPair：maskPair 的逆——四个字节各还原出一半载荷。 */
    private fun unmaskPair(c: ByteArray): Pair<Int, Int> = Pair(
        (c[0].toInt() and 0x55) or (c[1].toInt() and 0xAA),
        (c[2].toInt() and 0x55) or (c[3].toInt() and 0xAA),
    )

    private fun unb64(s: String, alphabet: String): ByteArray {
        val body = s.trimEnd('=')
        val out = ByteArrayOutputStream()
        val shifts = intArrayOf(16, 8, 0)
        var off = 0
        while (off < body.length) {
            val end = minOf(off + 4, body.length)
            val chunkLen = end - off
            var blk = 0
            for (i in off until end) {
                val idx = alphabet.indexOf(body[i])
                check(idx >= 0) { "非字母表字符: ${body[i]}" }
                blk = (blk shl 6) or idx
            }
            blk = blk shl (6 * (4 - chunkLen))
            // 与 Go 一致：只出 chunkLen-1 个字节
            for (j in 0 until chunkLen - 1) {
                out.write((blk shr shifts[j]) and 0xFF)
            }
            off += 4
        }
        return out.toByteArray()
    }

    /** 把 a_bogus 拆开：50 字段 + browserInfo + 时间戳，附带校验和自检。 */
    private fun decode(v: String): Decoded {
        val p = unb64(v, DouyinAbogus.ALPHABET_S4)
        val (ha, hb) = unmaskPair(p)
        check(ha == 3 && hb == 82) { "header magic $ha $hb" }
        val plain = DouyinAbogus.rc4(byteArrayOf(DouyinAbogus.PAYLOAD_KEY.toByte()), p.copyOfRange(4, p.size))
        val ver = plain.copyOfRange(0, 8)
        val frame = plain.copyOfRange(8, plain.size)
        val un = ByteArrayOutputStream()
        var off = 0
        while (off + 4 <= frame.size) {
            for (i in 0 until 3) {
                un.write(
                    (frame[off + i].toInt() and 0xFF and DouyinAbogus.DATA_MASKS[i]) or
                        (frame[off + 3].toInt() and 0xFF and DouyinAbogus.NOISE_MASKS[i]),
                )
            }
            off += 4
        }
        val unBytes = un.toByteArray()
        val fields = ByteArray(128)
        for (i in DouyinAbogus.FIELD_ORDER.indices) {
            fields[DouyinAbogus.FIELD_ORDER[i]] = unBytes[i]
        }
        val infoLen = (fields[79].toInt() and 0xFF) or ((fields[80].toInt() and 0xFF) shl 8)
        val tailLen = (fields[84].toInt() and 0xFF) or ((fields[85].toInt() and 0xFF) shl 8)
        var sum = 0
        for (b in ver) sum = sum xor (b.toInt() and 0xFF)
        for (n in DouyinAbogus.FIELD_ORDER) sum = sum xor (fields[n].toInt() and 0xFF)
        // plain 长度非 3 的倍数时尾部残组不进 un，校验和字节越界（Go decode 同样仅界内可校验）
        if (50 + infoLen + tailLen < unBytes.size) {
            assertEquals("校验和", sum, unBytes[50 + infoLen + tailLen].toInt() and 0xFF)
        }
        var nowMs = 0L
        for (i in 0 until 6) nowMs = nowMs or ((fields[29 + i].toInt() and 0xFF).toLong() shl (8 * i))
        return Decoded(fields, String(unBytes, 50, infoLen, Charsets.US_ASCII), nowMs)
    }

    /**
     * 测试二：真实浏览器样本是权威基准——不依赖噪声的字段必须与同 query/UA/时钟
     * 重建的一致；再校验我方签名解码出的字段与重建值全等（对照 Go TestMatchesBrowser）。
     */
    @Test
    fun matchesBrowser() {
        val text = javaClass.classLoader!!
            .getResource("douyin/abogus_browser.json")!!.readText(Charsets.UTF_8)
        val samples = JSONObject(text).getJSONArray("samples")
        for (i in 0 until samples.length()) {
            val s = samples.getJSONObject(i)
            val query = s.getString("query")
            val body = s.getString("body")
            val bf = decode(s.getString("a_bogus"))
            assertEquals("sample $i: browser info 不一致", s.getString("browser_info"), bf.browserInfo)
            val sg = DouyinAbogus(s.getString("user_agent"), s.getString("browser_info"))
            val mine = sg.fields(query, body, bf.nowMs)
            for (n in DouyinAbogus.FIELD_ORDER) {
                // ink: now-1（L60..65），Go 测试同样跳过，由下方 sign 全字段对拍兜住
                if (n == 60 || n == 61 || n == 62 || n == 63 || n == 64 || n == 65) continue
                assertEquals("sample $i: L$n 不一致", bf.fields[n].toInt() and 0xFF, mine[n].toInt() and 0xFF)
            }
            val ours = decode(sg.sign(query, body, bf.nowMs))
            for (n in DouyinAbogus.FIELD_ORDER) {
                assertEquals("sample $i: 签名 L$n 不一致", ours.fields[n].toInt() and 0xFF, mine[n].toInt() and 0xFF)
            }
        }
    }

    /**
     * 测试三：同输入 + 同回放记录，sign 结果确定；换一个不同 rng（meta 记录的
     * seqrand：第 k 次调用 v=(k*131+7)&0xFFFFFFFF，IntN(n)→v%n），签名长度不变、
     * 可解码的确定性字段不变。选 realistic-long-query（now+3 低字节 3 位数 → tail
     * 3 位、plain 长 99 可整除 3），使 decode 的校验和检查落在界内真正生效。
     */
    @Test
    fun deterministicAcrossRngs() {
        val vectors = loadVectors().getJSONArray("vectors")
        val v = (0 until vectors.length())
            .map { vectors.getJSONObject(it) }
            .first { it.getString("name") == "realistic-long-query" }
        val replayA = ReplayRand(v.getJSONArray("rng_calls"))
        val a1 = signVector(v, replayA)
        val replayB = ReplayRand(v.getJSONArray("rng_calls"))
        val a2 = signVector(v, replayB)
        assertEquals("同输入同回放序列应得到相同签名", a1, a2)

        var k = 0L
        val seqRand = DouyinRand { n ->
            (((k++ * 131L + 7L) and 0xFFFFFFFFL) % n).toInt()
        }
        val a3 = signVector(v, seqRand)
        assertEquals("换 rng 后签名长度应不变", a1.length, a3.length)
        val d1 = decode(a1)
        val d3 = decode(a3)
        for (n in DouyinAbogus.FIELD_ORDER) {
            assertEquals("换 rng 后确定性字段 L$n 应不变", d1.fields[n].toInt() and 0xFF, d3.fields[n].toInt() and 0xFF)
        }
    }
}
