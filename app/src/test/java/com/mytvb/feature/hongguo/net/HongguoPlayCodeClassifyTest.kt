package com.mytvb.feature.hongguo.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 播放接口业务码分类（HongguoPlay.classifyBizCode）验证：限流 / 需登录 / 内容不可看
 * 三组映射出自 MyDouyin `internal/hg/playback_fallback.go` 的 classifyPlaybackCode。
 * 红线：**101000 必须返回 null**——保持 BIZ_101000 原样透传，上层重注册恢复链的判据。
 * 纯函数，不打网络。
 */
class HongguoPlayCodeClassifyTest {

    private val play = HongguoPlay()

    @Test
    fun rateLimitedCodesMapToRateLimited() {
        for (code in listOf(100, 101143, 101144)) {
            assertEquals("code=$code", HongguoPlay.RATE_LIMITED, play.classifyBizCode(code))
        }
    }

    @Test
    fun authRequiredCodesMapToAuthRequired() {
        for (code in listOf(4001, 101009, 101108, 101123)) {
            assertEquals("code=$code", HongguoPlay.AUTH_REQUIRED, play.classifyBizCode(code))
        }
    }

    @Test
    fun contentUnavailableCodesMapToContentUnavailable() {
        for (code in listOf(101001, 101104, 101109, 101115, 101121, 101137, 101145)) {
            assertEquals("code=$code", HongguoPlay.CONTENT_UNAVAILABLE, play.classifyBizCode(code))
        }
    }

    @Test
    fun deviceRejectedCode101000StaysUnmapped() {
        // 101000 绝不进分类：上层恢复链靠 BIZ_101000 触发重注册，改道即断恢复链
        assertNull(play.classifyBizCode(101000))
    }

    @Test
    fun unknownCodeReturnsNull() {
        assertNull(play.classifyBizCode(999))
        assertNull(play.classifyBizCode(0))
    }
}
