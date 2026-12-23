package com.mytvb.feature.hongguo.net

import com.mytvb.NetProbeGuard
import okhttp3.OkHttpClient
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * 30 键官方全序 + Cronet UA 的真网 A/B 探针（2026-12-23，放行后本形态已切生产默认）：
 * 同一注册身份先后以 [QueryShape.LEGACY13]（13 键回退通道）与 [QueryShape.OFFICIAL30]
 * （官方全序键 + Cronet UA）各发 1 次 `player/v1` 取址，判据 = body len>0 即放行。
 *
 * **记录性探针**：两个形态的结果都只打印不硬断言（服务端口径随时可能变，硬断言会把
 * 口径漂移误报成代码回归）；末行输出 `AB RESULT legacy13=len=X official30=len=Y`
 * 供日志 grep 汇总。设备画像两形态同源（PGT-AN10 档案），只验键序与 UA 形态两个变量。
 */
class HongguoPlaybackShapeProbeTest {

    @Before
    fun onlyRunWithNetProbeFlag() {
        NetProbeGuard.assumeEnabled()
    }

    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS)
        .build()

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

    @Test
    fun abProbeQueryShape() {
        val id = try {
            HongguoDeviceRegister.registerFresh()
        } catch (e: Exception) {
            println("HG-SHAPE register fail: ${e.message}")
            return
        }
        println("HG-SHAPE identity device=${id.deviceId}")
        Thread.sleep(800)
        // 同剧第 1 集（HongguoBatchSmokeTest 已验证 vid）
        val vid = "7705826165692304409"
        val legacy = try {
            shoot(QueryShape.LEGACY13, vid, id)
        } catch (e: Exception) {
            "EXC ${e.message}"
        }
        println("HG-SHAPE[legacy13] $legacy")
        Thread.sleep(1200)
        val official = try {
            shoot(QueryShape.OFFICIAL30, vid, id)
        } catch (e: Exception) {
            "EXC ${e.message}"
        }
        println("HG-SHAPE[official30] $official")
        val legacyLen = Regex("len=(\\d+)").find(legacy)?.groupValues?.get(1) ?: "-1"
        val officialLen = Regex("len=(\\d+)").find(official)?.groupValues?.get(1) ?: "-1"
        println("AB RESULT legacy13=len=$legacyLen official30=len=$officialLen")
    }
}
