package com.mytvb.feature.hongguo.net

import com.mytvb.NetProbeGuard
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 注册画像同源 A/B 探针矩阵（2026-12-23，A-min 影子验证；**记录性探针，只打印不硬断言**）：
 * 注册端切固定播放档案 [HongguoRegProfiles.fixedPlayback]（与播放 OFFICIAL30 生产形态
 * 完全同值）后，同一身份能否直接过 player/v1 取址。四个探针各验一个变量：
 * - P1 [probeRegisterProfileAB]：注册画像 dynamic（对照）vs fixedPlayback（实验），A/B 判据同
 *   HongguoPlaybackShapeProbeTest（body len>0 即放行）；
 * - P2 [probeChannelVariant]：fixed 档案 channel=vivo_8662_64（现行）vs 69310258a（注册 query
 *   旧渠道，2026-12-03 放行形态的渠道来源待排除）；
 * - P3 [probeShapeCompat]：fixed 号打 LEGACY13 与 OFFICIAL30 两形态（注册/播放画像同源后
 *   回退通道仍可用）；
 * - P4 [probeFixedSurvival]：fixed 号 loadOrRegister 语义（身份+时间戳落盘 `.tmp/
 *   hg-regprobe-identity.json`，30 分钟内复用）——重复手动触发观察固定档案号存活时长。
 *
 * 门控/判据/间隔惯例照 HongguoPlaybackShapeProbeTest：NetProbeGuard 门控（默认跳过，设
 * MYTVB_NET_PROBE=true 才跑）；两枪间隔 ≥25s 防限流续期（失败重发计入 IP 限流）；末行
 * 输出 `REG xx RESULT ...` 供日志 grep 汇总。结论供主会话决定是否切
 * [HongguoRegProfiles.active]（生产默认 dynamic，本探针不改任何生产状态）。
 */
class HgRegProfileProbeTest {

    @Before
    fun onlyRunWithNetProbeFlag() {
        NetProbeGuard.assumeEnabled()
    }

    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS)
        .build()

    /** 同剧第 1 集（HongguoBatchSmokeTest 已验证 vid，HongguoPlaybackShapeProbeTest 同款）。 */
    private val vid = "7705826165692304409"

    /** 两枪间隔：≥25s 防限流续期（HongguoPlaybackShapeProbeTest 先例语义）。 */
    private fun pause() = Thread.sleep(25_000)

    private fun lenOf(shot: String): String =
        Regex("len=(\\d+)").find(shot)?.groupValues?.get(1) ?: "-1"

    /** 独立发一次 player/v1（不走生产的空 body 熔断链路），返回 `http=<code> len=<n>`。 */
    private fun shoot(shape: QueryShape, vid: String, id: HongguoDeviceRegister.Identity): String {
        val play = HongguoPlay()
        val gz = play.gzipDeflate(play.modelBody(listOf(vid), 1, HongguoPlay.DR_PLAYER))
        val req = play.buildPlayRequest(
            HongguoNetProfiles.playHost() + HongguoPlay.PLAYER_PATH,
            play.playQuery(id, shape), gz, HongguoPlaybackV5.uaFor(shape),
        )
        http.newCall(req).execute().use { resp ->
            val bytes = resp.body?.bytes() ?: ByteArray(0)
            return "http=${resp.code} len=${bytes.size}"
        }
    }

    private fun register(tag: String, profile: RegProfile): HongguoDeviceRegister.Identity? = try {
        HongguoDeviceRegister.registerFresh(profile = profile).also {
            println("HG-REGPROBE[$tag] registered device=${it.deviceId} iid=${it.installId}")
        }
    } catch (e: Exception) {
        println("HG-REGPROBE[$tag] register FAIL ${e.javaClass.simpleName}: ${e.message}")
        null
    }

    /**
     * P1：注册画像 A/B——`registerFresh()`（对照 dyn=active/dynamic）与
     * `registerFresh(profile=fixedPlayback)`（实验 fix）各注册一号，各打 1 枪 OFFICIAL30
     * player/v1。注册端画像切固定播放档案是否当场可用，看 fix 与 dyn 的 len 是否同为 >0。
     */
    @Test
    fun probeRegisterProfileAB() {
        val dyn = register("P1", HongguoRegProfiles.dynamic) ?: return
        pause()
        val fix = register("P1", HongguoRegProfiles.fixedPlayback) ?: return
        pause()
        val dynShot = try {
            shoot(QueryShape.OFFICIAL30, vid, dyn)
        } catch (e: Exception) {
            "EXC ${e.message}"
        }
        println("HG-REGPROBE[P1] dyn=$dynShot")
        pause()
        val fixShot = try {
            shoot(QueryShape.OFFICIAL30, vid, fix)
        } catch (e: Exception) {
            "EXC ${e.message}"
        }
        println("HG-REGPROBE[P1] fix=$fixShot")
        println("REG AB RESULT dyn=len=${lenOf(dynShot)} fix=len=${lenOf(fixShot)}")
    }

    /**
     * P2：fixed 档案注册渠道变体——`vivo_8662_64`（播放现行渠道）与 `69310258a`（HongguoEnv
     * 旧渠道）各注册一号、各 1 枪 OFFICIAL30。隔离「渠道来源」这个注册画像变量。
     */
    @Test
    fun probeChannelVariant() {
        val vivo = HongguoRegProfiles.fixedPlayback
        val legacy = vivo.copy(channel = "69310258a") // = HongguoEnv.CHANNEL（旧注册渠道）
        val idVivo = register("P2", vivo) ?: return
        pause()
        val idLegacy = register("P2", legacy) ?: return
        pause()
        val vivoShot = try {
            shoot(QueryShape.OFFICIAL30, vid, idVivo)
        } catch (e: Exception) {
            "EXC ${e.message}"
        }
        println("HG-REGPROBE[P2] vivo=$vivoShot")
        pause()
        val legacyShot = try {
            shoot(QueryShape.OFFICIAL30, vid, idLegacy)
        } catch (e: Exception) {
            "EXC ${e.message}"
        }
        println("HG-REGPROBE[P2] legacy=$legacyShot")
        println("REG CH RESULT vivo=len=${lenOf(vivoShot)} legacy=len=${lenOf(legacyShot)}")
    }

    /**
     * P3：fixed 号 query 形态兼容性——同一固定档案注册身份先后打 LEGACY13（13 键回退通道）
     * 与 OFFICIAL30（生产默认）各 1 枪，判据同 HongguoPlaybackShapeProbeTest。
     */
    @Test
    fun probeShapeCompat() {
        val id = register("P3", HongguoRegProfiles.fixedPlayback) ?: return
        pause()
        val legacyShot = try {
            shoot(QueryShape.LEGACY13, vid, id)
        } catch (e: Exception) {
            "EXC ${e.message}"
        }
        println("HG-REGPROBE[P3] legacy=$legacyShot")
        pause()
        val officialShot = try {
            shoot(QueryShape.OFFICIAL30, vid, id)
        } catch (e: Exception) {
            "EXC ${e.message}"
        }
        println("HG-REGPROBE[P3] official=$officialShot")
        println("REG SHAPE RESULT legacy=len=${lenOf(legacyShot)} official=len=${lenOf(officialShot)}")
    }

    /**
     * P4：fixed 号 loadOrRegister 语义——身份+时间戳落盘 `.tmp/hg-regprobe-identity.json`
     * （存在且 <30min 直接复用，否则重新注册并覆盖落盘），打 1 枪打印存活判定。
     * 设计目的：重复手动触发，观察同一固定档案号的存活时长（号活性衰减曲线）。
     */
    @Test
    fun probeFixedSurvival() {
        val dir = File(System.getProperty("user.dir")!!, ".tmp").apply { mkdirs() }
        val store = File(dir, "hg-regprobe-identity.json")
        val now = System.currentTimeMillis()
        val windowMs = 30L * 60_000L

        var id: HongguoDeviceRegister.Identity? = null
        var createdAt = 0L
        if (store.exists()) {
            runCatching {
                val o = JSONObject(store.readText())
                createdAt = o.optLong("createdAt", 0L)
                val did = o.optString("deviceId")
                if (now - createdAt < windowMs && did.isNotEmpty()) {
                    val cookies = mutableMapOf<String, String>()
                    o.optJSONObject("cookies")?.let { c ->
                        c.keys().forEach { k -> cookies[k] = c.optString(k) }
                    }
                    id = HongguoDeviceRegister.Identity(
                        deviceId = did,
                        installId = o.optString("installId"),
                        cdid = o.optString("cdid"),
                        openUdid = o.optString("openUdid"),
                        cookies = cookies,
                        klinkEgdi = o.optString("klinkEgdi"),
                        deviceToken = o.optString("deviceToken"),
                        clientUdid = o.optString("clientUdid"),
                    )
                }
            }.onFailure { println("HG-REGPROBE[P4] identity file unreadable: ${it.message}") }
        }

        val fresh: Boolean
        val identity: HongguoDeviceRegister.Identity
        if (id != null) {
            fresh = false
            identity = id!!
        } else {
            fresh = true
            identity = register("P4", HongguoRegProfiles.fixedPlayback) ?: return
            createdAt = now
            val json = JSONObject()
                .put("createdAt", createdAt)
                .put("deviceId", identity.deviceId)
                .put("installId", identity.installId)
                .put("cdid", identity.cdid)
                .put("openUdid", identity.openUdid)
                .put("klinkEgdi", identity.klinkEgdi)
                .put("deviceToken", identity.deviceToken)
                .put("clientUdid", identity.clientUdid)
                .put("cookies", JSONObject(identity.cookies))
            runCatching { store.writeText(json.toString()) }
                .onFailure { println("HG-REGPROBE[P4] identity file write fail: ${it.message}") }
        }
        println(
            "HG-REGPROBE[P4] identity device=${identity.deviceId} " +
                "source=${if (fresh) "fresh" else "reused"} age=min=${(now - createdAt) / 60_000L}"
        )
        pause()
        val shot = try {
            shoot(QueryShape.OFFICIAL30, vid, identity)
        } catch (e: Exception) {
            "EXC ${e.message}"
        }
        println("HG-REGPROBE[P4] $shot")
        val len = lenOf(shot).toLongOrNull() ?: -1L
        println("REG SURVIVAL age=min=${(now - createdAt) / 60_000L} len=$len alive=${if (len > 0) "Y" else "N"}")
    }
}
