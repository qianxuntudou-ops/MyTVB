package com.mytvb.network.grpc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * gRPC 热门卡联合投稿 UP 名后缀剥离测试（issue#198）。
 *
 * 探针实证联合投稿卡 rightDesc1 形如「康哟喂 等联合创作」，stripUnionCreationSuffix
 * 命中则还原纯 UP 名（并点亮合作角标），不命中返回 null 交回原 ifBlank 链。
 */
class BiliGrpcUpNameTest {

    @Test
    fun `联合创作后缀剥离出纯 UP 名`() {
        assertEquals("康哟喂", stripUnionCreationSuffix("康哟喂 等联合创作"))
    }

    @Test
    fun `不含后缀的普通 UP 名返回 null`() {
        assertNull(stripUnionCreationSuffix("康哟喂"))
    }

    @Test
    fun `只有后缀没有 UP 名返回 null`() {
        assertNull(stripUnionCreationSuffix(" 等联合创作"))
    }

    @Test
    fun `空串返回 null`() {
        assertNull(stripUnionCreationSuffix(""))
    }
}
