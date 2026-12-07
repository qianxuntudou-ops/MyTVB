package com.mytvb.feature.hongguo.net

/**
 * 红果封面 URL 改写（照抄 HGTV 1.3.6 `F0.p` 的申请逻辑，MuMu/线上双向实测通过）。
 *
 * 背景：feed/搜索接口下发的封面是签名 URL
 * `https://p3-reading-sign.fqnovelpic.com/novel-pic/<md5>~tplv-<模板>.heic?lk3s=..&x-signature=..`：
 * - 模板段被 x-signature 锁定，改尺寸/格式一律 403（Tengine 拒，2026-11-10 实测）；
 * - 输出 .heic 在 Android API<28 解不了（minSdk 23）；
 * - x-expires 过期后旧 URL 失效（历史/收藏存量记录救不回）。
 *
 * 同一张图在公开图床 `p{3,6}-novel.byteimg.com/novel-pic/<md5>` 可免签名访问，
 * 模板段可自由改（HGTV 同款结论）。默认档 `~tplv-shrink:640:0.webp`：
 * 竖版海报源图 700×1000，640 宽基本吃满源图质量；webp 比同内容 JPEG 省 ~29%；
 * shrink 只缩不放（请求超原图宽返回原图字节，无放大失真），[width] 可按显示
 * 场景降档（列表小卡按 240/480/640 分档，见 HongguoDramaAdapter 的卡宽估算）。
 *
 * 幂等：已是公开域的 URL 只替换模板段为同值；非 novel-pic 形态原样返回。
 */
object HongguoCoverUrl {

    /** feed/搜索下发的签名图床域（-sign 后缀）。 */
    private val SIGN_HOST = Regex("^p\\d+-reading-sign\\.fqnovelpic\\.com$")

    /** 网页版公开图床域（免签名、模板可改）。 */
    private val PUBLIC_HOST = Regex("^p\\d+-novel\\.byteimg\\.com$")

    /** 模板段匹配（`~tplv-` 到 `?` 或 `/` 之前）。 */
    private val TPLV = Regex("~tplv-[^?/]+")

    /** 默认申请档：640 宽、高自适应、webp 输出（详情接口落库/播放页等大图口径）。 */
    const val DEFAULT_WIDTH = 640

    /**
     * 列表卡封面解码最长边上限：`[width]` 为 [rewrite] 实际使用的档位宽（240/480/640），
     * 与申请档同源才不会错档。640 档原图 640×914，最长边 914 超过 ImageLoader 对非
     * B 站图源的 720 解码兜底，会被按 2 的幂砍到 320×457，在大卡上放大发糊；
     * 取档位宽的 2 倍（竖版源图 700×1000，最长边约为档位宽 ×1.43）保证原尺寸解码。
     * 小档（240×343 / 480×686）最长边不到 720，返回 0 保持原行为与缓存键不变。
     */
    fun decodeMaxSide(width: Int): Int {
        return if (width >= DEFAULT_WIDTH) width * 2 else 0
    }

    fun rewrite(url: String, width: Int = DEFAULT_WIDTH): String {
        if (url.isEmpty()) return url
        val schemeEnd = url.indexOf("//")
        if (schemeEnd < 0) return url
        val afterScheme = url.substring(schemeEnd + 2)
        val host = afterScheme.substringBefore('/')
        return when {
            SIGN_HOST.matches(host) -> rewriteSignHost(afterScheme, url, width)
            PUBLIC_HOST.matches(host) -> rewritePublicHost(url, width)
            else -> url
        }
    }

    /** `~tplv-shrink:<w>:0.webp`：宽 <w>、高自适应、webp 输出（shrink 只缩不放）。 */
    private fun template(width: Int): String = "~tplv-shrink:$width:0.webp"

    /** 签名 URL：取 `novel-pic/<md5>` 路径整条改投公开域（签名 query 一并丢弃）。 */
    private fun rewriteSignHost(afterScheme: String, original: String, width: Int): String {
        if ('~' !in original) return original
        val path = afterScheme.substringAfter('/').substringBefore('~')
        if (path.isEmpty()) return original
        return "https://p3-novel.byteimg.com/$path${template(width)}"
    }

    /** 公开域 URL：保留 host+path，仅替换模板段（query 保留不动）。 */
    private fun rewritePublicHost(url: String, width: Int): String {
        val match = TPLV.find(url) ?: return url
        return url.substring(0, match.range.first) + template(width) + url.substring(match.range.last + 1)
    }
}
