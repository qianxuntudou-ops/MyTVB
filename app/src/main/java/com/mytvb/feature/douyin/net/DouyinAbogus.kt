package com.mytvb.feature.douyin.net

import com.mytvb.feature.hongguo.net.HongguoCrypto
import java.io.ByteArrayOutputStream
import java.security.SecureRandom

/**
 * 抖音 web API 的 a_bogus 请求签名。
 *
 * 算法逐行移植自 margbug01/MyDouyin 的 internal/sign/abogus.go（Apache-2.0；上游为
 * Evil0ctal/Douyin_TikTok_Download_API 的 bdms.js 1.0.1.19-fix.01）。SM3 不重写，复用
 * [HongguoCrypto.sm3]（同为 GB/T 32905-2016，已用国标向量钉死）。单测
 * DouyinAbogusTest 用固定向量 + 回放 rng 钉死随机调用序列。
 *
 * 步骤：query/body 各做两次 SM3（加盐 "dhzx"），UA 经 rc4 + S3 自定义 base64 后再做一次
 * SM3；三摘要各取 2 字节 + 1 个"金丝雀"字节（摘要中首个非哨兵值字节），连同时间戳、
 * 两周计数、pageID/aid、browserInfo 长度等凑成 50 个标量字段（按 L 编号索引）。明文 =
 * 50 字段 + browserInfo（jsBytes 编码）+ "(now+3)&0xFF 的十进制," + 全体异或校验和；
 * 版本头两对字节与明文按 3 字节扩 4 字节混入随机噪声后，经变体 rc4（密钥 0xD3）加密，
 * 套上第 3 对头字节，用 S4 自定义字母表 base64（字面 '=' 补位）输出。
 *
 * 数值口径（对照 Go 源逐处核对）：整数除法向零截断，Kotlin `/` 同语义；byte 参与运算
 * 一律 and 0xFF；rc4 密钥字节必须按无符号（零扩展）进 key schedule；rng 只用 intN(n)
 * 一个原语，调用次序/次数必须与 Go 实参从左到右求值一致——尤其 maskPair 即使 noise
 * 未被使用也必须抽取。
 */
internal fun interface DouyinRand {
    fun intN(n: Int): Int
}

internal class DouyinAbogus(
    userAgent: String,
    browserInfo: String = DouyinAbogus.DEFAULT_BROWSER_INFO,
    private val rng: DouyinRand = DouyinAbogus.secureRand(),
) {
    private val userAgent: String = userAgent
    private val browserInfo: String = browserInfo

    /**
     * 对 query（不含 a_bogus 本身）与请求体（GET 传空串）返回 a_bogus。
     * 对照 Go Signer.Sign 的 sync.Mutex：@Synchronized 整段串行化，保证并发安全。
     */
    @Synchronized
    fun sign(query: String, body: String, nowMillis: Long = System.currentTimeMillis()): String {
        val f = fields(query, body, nowMillis)

        // 版本头：低位字节是自由抽取，高位字节报告"tripwires 完好"
        val version = maskPair(1, 0, -1, -1) +
            maskPair(1, 0, probeNoise(), (rng.intN(255) and 0x4D) or 0xB2)
        var checksum = 0
        for (b in version) checksum = checksum xor (b.toInt() and 0xFF)
        val plain = ByteArrayOutputStream(128)
        for (n in FIELD_ORDER) {
            checksum = checksum xor (f[n].toInt() and 0xFF)
            plain.write(f[n].toInt() and 0xFF)
        }
        plain.write(jsBytes(browserInfo))
        // itoa 只收 0..255，Int.toString() 与 Go itoa 逐字节一致
        plain.write(jsBytes((((nowMillis + 3) and 0xFF).toInt()).toString() + ","))
        plain.write(checksum and 0xFF)

        // 头部噪声：第二字节报告浏览器族"Chrome"（0..39 档）
        val header = maskPair(3, 82, -1, rng.intN(40))
        val frame = expandNoise(plain.toByteArray())
        val sealed = rc4(byteArrayOf(PAYLOAD_KEY.toByte()), version + frame)
        return b64(header + sealed, ALPHABET_S4)
    }

    /**
     * 50 个标量字段，按 L 编号索引（L24..L85）。Go 返回 map[int]byte，这里用
     * ByteArray(128) 等价索引；未显式置零的槽位缺省 0（对应 Go map 的 36/39 等 0 值项）。
     * internal 供浏览器样本对拍单测直接调用（对照 Go 测试调 sg.fields）。
     */
    internal fun fields(query: String, body: String, now: Long): ByteArray {
        val qd = digestTwice(query)
        val bd = digestTwice(body)
        val ud = HongguoCrypto.sm3(
            b64(rc4(byteArrayOf(0, 1, 14), jsBytes(userAgent.trim())), ALPHABET_S3)
                .toByteArray(Charsets.UTF_8),
        )
        val f = ByteArray(128)
        f[24] = 41
        f[26] = ((now - FORTNIGHT_EPOCH) / 1_209_600_000L).toByte() // 两周计数
        f[27] = 6
        f[28] = 3
        f[35] = 1
        f[36] = 0
        f[38] = 0x21
        f[39] = 0
        f[66] = 3
        val infoLen = jsBytes(browserInfo).size
        f[79] = infoLen.toByte()
        f[80] = (infoLen shr 8).toByte()
        val tail = jsBytes((((now + 3) and 0xFF).toInt()).toString() + ",")
        f[84] = tail.size.toByte()
        f[85] = (tail.size shr 8).toByte()
        le(f, 29, now, 6)
        le(f, 44, 14L, 4)
        le(f, 40, 0L, 4)
        le(f, 60, now - 1, 6)
        le(f, 67, PAGE_ID.toLong(), 4)
        le(f, 71, AID.toLong(), 4)
        // canary 元组 (offset, sentinel, fallback)：Go 传入时 sentinel=canary[1], offset=canary[0]
        chain(f, qd, 48, 49, 51, 9, 18, 11, 3, 12)
        chain(f, bd, 52, 53, 55, 10, 19, 8, 4, 9)
        chain(f, ud, 56, 57, 59, 11, 21, 12, 5, 13)
        return f
    }

    private fun le(f: ByteArray, first: Int, v: Long, n: Int) {
        for (i in 0 until n) {
            f[first + i] = (v shr (8 * i)).toByte()
        }
    }

    /**
     * slots=(s0,s1,s2)：摘要第 i0/i1 字节入 s0/s1，s2 放金丝雀。Go 的 canary 元组是
     * (offset, sentinel, fallback)，canaryOf 取 (canary[1], canary[0], canary[2]) =
     * (sentinel, offset, fallback)——注意两者顺序相反。
     */
    private fun chain(f: ByteArray, d: ByteArray, s0: Int, s1: Int, s2: Int,
                      i0: Int, i1: Int, sentinel: Int, offset: Int, fallback: Int) {
        f[s0] = d[i0]
        f[s1] = d[i1]
        f[s2] = canaryOf(d, sentinel, offset, fallback)
    }

    /** 金丝雀：摘要中从 offset 起首个不等于 sentinel 的字节；全命中时取 fallback。 */
    private fun canaryOf(d: ByteArray, sentinel: Int, offset: Int, fallback: Int): Byte {
        for (i in offset until d.size) {
            if (d[i].toInt() and 0xFF != sentinel) return d[i]
        }
        return fallback.toByte()
    }

    private fun digestTwice(text: String): ByteArray {
        val d = HongguoCrypto.sm3((text + SALT).toByteArray(Charsets.UTF_8))
        return HongguoCrypto.sm3(d)
    }

    /** 返回 Int（0..241）：Go 源 L68 `int(probeNoise(...))` 是 byte→int 零扩展，
     *  若此处返回 Byte 再 toInt() 会符号扩展成负数，被 maskPair 误判为 -1 随机哨兵。 */
    private fun probeNoise(): Int {
        var v = rng.intN(240)
        if (v > 109) {
            v += v % 2 + 1
        }
        return v
    }

    /**
     * 两个载荷字节摊到四个字节，各占一半位，另一半混噪声。low/high < 0 表示该半
     * 由 noise 抽取；Go 语义：无论是否用到，IntN(65535) 都必须先抽（调用序钉死）。
     */
    private fun maskPair(a: Int, b: Int, low: Int, high: Int): ByteArray {
        val noise = rng.intN(65535)
        val l = (if (low < 0) noise and 0xFF else low) and 0xFF
        val h = (if (high < 0) (noise ushr 8) and 0xFF else high) and 0xFF
        return byteArrayOf(
            ((l and 0xAA) or (a and 0x55)).toByte(),
            ((l and 0x55) or (a and 0xAA)).toByte(),
            ((h and 0xAA) or (b and 0x55)).toByte(),
            ((h and 0x55) or (b and 0xAA)).toByte(),
        )
    }

    /** 每 3 个明文字节配 1 个噪声字节扩成 4 个载体字节；尾部残组原样透传（不做混叠）。 */
    private fun expandNoise(body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var off = 0
        while (off < body.size) {
            val remain = body.size - off
            if (remain < 3) {
                out.write(body[off].toInt() and 0xFF)
                if (remain > 1 && body[off + 1] != 0.toByte()) {
                    out.write(body[off + 1].toInt() and 0xFF)
                }
            } else {
                val noise = rng.intN(1000)
                for (i in 0 until 3) {
                    out.write(
                        (noise and NOISE_MASKS[i]) or (body[off + i].toInt() and 0xFF and DATA_MASKS[i]),
                    )
                }
                out.write(
                    (body[off].toInt() and 0xFF and NOISE_MASKS[0]) or
                        (body[off + 1].toInt() and 0xFF and NOISE_MASKS[1]) or
                        (body[off + 2].toInt() and 0xFF and NOISE_MASKS[2]),
                )
            }
            off += 3
        }
        return out.toByteArray()
    }

    /**
     * jsBytes：按 UTF-16 码元编码（对照 Go utf16.Encode([]rune(s))）。JVM String 本就是
     * UTF-16 码元序列，逐 Char 遍历即等价：<0x100 出 1 字节，>=0x100 出 2 字节大端；
     * emoji 的代理对每个码元各出 2 字节。不能用 toByteArray()（那是 UTF-8）。
     */
    private fun jsBytes(s: String): ByteArray {
        val out = ByteArrayOutputStream(s.length)
        for (u in s) {
            val c = u.code
            if (c and 0xFF00 != 0) {
                out.write((c shr 8) and 0xFF)
            }
            out.write(c and 0xFF)
        }
        return out.toByteArray()
    }

    /** 自定义字母表 base64：余组只出 2/3 个字符并以字面 '=' 补位（非标准 no-padding 变体）。 */
    private fun b64(data: ByteArray, alphabet: String): String {
        val out = StringBuilder()
        val shifts = intArrayOf(18, 12, 6, 0)
        var off = 0
        while (off < data.size) {
            val chunkLen = minOf(3, data.size - off)
            val b0 = data[off].toInt() and 0xFF
            val b1 = if (chunkLen > 1) data[off + 1].toInt() and 0xFF else 0
            val b2 = if (chunkLen > 2) data[off + 2].toInt() and 0xFF else 0
            val v = b0 shl 16 or (b1 shl 8) or b2
            for (i in 0 until 4) {
                if (i <= chunkLen) {
                    out.append(alphabet[(v shr shifts[i]) and 0x3F])
                }
            }
            off += 3
        }
        while (out.length % 4 != 0) {
            out.append('=')
        }
        return out.toString()
    }

    companion object {
        /** inner/outer/avail/screen 尺寸 + platform，载荷里唯一可读的部分。 */
        const val DEFAULT_BROWSER_INFO: String = "1920|947|1920|1032|1920|1032|1920|1080|Win32"

        /** 单例 SecureRandom 包成 DouyinRand；Random/SecureRandom 自身线程安全。 */
        fun secureRand(): DouyinRand {
            val random = SecureRandom()
            return DouyinRand { n -> random.nextInt(n) }
        }

        private const val SALT = "dhzx"
        private const val PAGE_ID = 6241
        private const val AID = 6383

        /** 2024-07-24T16:00:00Z 的毫秒值；L26 从它起按两周计数。 */
        private const val FORTNIGHT_EPOCH = 1_721_836_800_000L
        private const val ALPHABET_S3 = "ckdp1h4ZKsUB80/Mfvw36XIgR25+WQAlEi7NLboqYTOPuzmFjJnryx9HVGDaStCe"

        // 以下成员供单测的解码对拍使用（对照 Go 包内可见性）
        internal const val ALPHABET_S4 = "Dkdpgh2ZmsQB80/MfvV36XI1R45-WUAlEixNLwoqYTOPuzKFjJnry79HbGcaStCe"
        internal const val PAYLOAD_KEY = 0xD3
        internal val NOISE_MASKS = intArrayOf(0x91, 0x42, 0x2C)
        internal val DATA_MASKS = intArrayOf(0x6E, 0xBD, 0xD3)

        /** 50 个标量字段的固定排列（L 编号）。 */
        internal val FIELD_ORDER = intArrayOf(
            34, 44, 56, 61, 73, 29, 70, 45, 35, 49, 38, 66, 51, 68, 28, 48, 64, 47, 30, 71,
            26, 55, 31, 69, 59, 40, 62, 63, 27, 72, 41, 74, 57, 52, 42, 39, 33, 67, 53, 43,
            65, 46, 36, 24, 60, 32, 79, 80, 84, 85,
        )

        /**
         * rc4 的 SDK 变体：S-box 降序播种 + 乘法 key schedule。
         * 密钥字节必须 and 0xFF 零扩展（Go int(byte) 无符号，Kotlin Byte.toInt() 符号扩展）。
         */
        internal fun rc4(key: ByteArray, data: ByteArray): ByteArray {
            val box = IntArray(256)
            for (i in 0 until 256) {
                box[255 - i] = i
            }
            var j = 0
            for (i in 0 until 256) {
                j = (j * box[i] + j + (key[i % key.size].toInt() and 0xFF)) % 256
                val tmp = box[i]; box[i] = box[j]; box[j] = tmp
            }
            val out = ByteArray(data.size)
            var i = 0
            j = 0
            for (n in data.indices) {
                i = (i + 1) % 256
                j = (j + box[i]) % 256
                val tmp = box[i]; box[i] = box[j]; box[j] = tmp
                out[n] = ((data[n].toInt() and 0xFF) xor box[(box[i] + box[j]) % 256]).toByte()
            }
            return out
        }
    }
}
