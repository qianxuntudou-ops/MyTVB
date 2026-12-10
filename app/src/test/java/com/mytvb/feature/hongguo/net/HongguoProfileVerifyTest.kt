package com.mytvb.feature.hongguo.net

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 红果业务侧资料校验结论(HongguoProfileVerify)纯 JVM 验证:
 * - biz_user_id 有值 → ok;只有 user_id → not_provisioned;皆空/data 为空 → inconclusive;
 * - is_login 明确为 false / "false" / 0 → not_logged_in;字段缺失不判;
 * - "0" / "null" 字符串视为空 id。
 * 判定语义对齐 MyDouyin internal/hg/account.go 的 fetchProfile。纯函数,不打网络
 * (真 org.json 来自 build.gradle.kts 的 testImplementation("org.json:json:20240303"))。
 */
class HongguoProfileVerifyTest {

    @Test
    fun nullDataIsInconclusive() {
        val r = HongguoProfileVerify.classify(null)
        assertEquals(HongguoProfileVerify.REASON_INCONCLUSIVE, r.reason)
        assertNull(r.profile)
    }

    @Test
    fun bizUserIdGivesOkWithProfile() {
        val r = HongguoProfileVerify.classify(
            JSONObject("{\"biz_user_id\":\"123\",\"user_name\":\"张三\",\"avatar_url\":\"http://a\"}")
        )
        assertEquals(HongguoProfileVerify.REASON_OK, r.reason)
        assertEquals("123", r.profile!!.uid)
        assertEquals("张三", r.profile!!.name)
        assertEquals("http://a", r.profile!!.avatar)
    }

    @Test
    fun numericIdsAreTakenByOptString() {
        val r = HongguoProfileVerify.classify(JSONObject("{\"biz_user_id\":123,\"user_id\":456}"))
        assertEquals(HongguoProfileVerify.REASON_OK, r.reason)
        assertEquals("123", r.profile!!.uid)
    }

    @Test
    fun onlyUserIdIsNotProvisioned() {
        val r = HongguoProfileVerify.classify(JSONObject("{\"user_id\":\"456\",\"user_name\":\"x\"}"))
        assertEquals(HongguoProfileVerify.REASON_NOT_PROVISIONED, r.reason)
        assertNull(r.profile)
    }

    @Test
    fun noIdAtAllIsInconclusive() {
        val r = HongguoProfileVerify.classify(JSONObject("{\"user_name\":\"x\"}"))
        assertEquals(HongguoProfileVerify.REASON_INCONCLUSIVE, r.reason)
        assertNull(r.profile)
    }

    @Test
    fun zeroAndNullLiteralIdsCountAsEmpty() {
        val r = HongguoProfileVerify.classify(JSONObject("{\"biz_user_id\":\"0\",\"user_id\":\"null\"}"))
        assertEquals(HongguoProfileVerify.REASON_INCONCLUSIVE, r.reason)
        assertNull(r.profile)
    }

    @Test
    fun nullLiteralBizUserWithRealUserIdIsNotProvisioned() {
        val r = HongguoProfileVerify.classify(JSONObject("{\"biz_user_id\":\"null\",\"user_id\":\"7\"}"))
        assertEquals(HongguoProfileVerify.REASON_NOT_PROVISIONED, r.reason)
        assertNull(r.profile)
    }

    @Test
    fun isLoginExplicitFalseMapsToNotLoggedIn() {
        for (json in listOf(
            "{\"is_login\":false}",
            "{\"is_login\":\"false\"}",
            "{\"is_login\":0}",
            "{\"is_login\":\"0\"}"
        )) {
            val r = HongguoProfileVerify.classify(JSONObject(json))
            assertEquals("json=$json", HongguoProfileVerify.REASON_NOT_LOGGED_IN, r.reason)
            assertNull(r.profile)
        }
    }

    @Test
    fun isLoginTrueDoesNotBlockOk() {
        val r = HongguoProfileVerify.classify(
            JSONObject("{\"is_login\":true,\"biz_user_id\":\"1\",\"user_name\":\"a\"}")
        )
        assertEquals(HongguoProfileVerify.REASON_OK, r.reason)
    }

    @Test
    fun missingIsLoginDoesNotBlockOk() {
        val r = HongguoProfileVerify.classify(JSONObject("{\"biz_user_id\":\"1\"}"))
        assertEquals(HongguoProfileVerify.REASON_OK, r.reason)
    }

    @Test
    fun uidFallbackGivesNotProvisioned() {
        val r = HongguoProfileVerify.classify(JSONObject("{\"uid\":\"9\"}"))
        assertEquals(HongguoProfileVerify.REASON_NOT_PROVISIONED, r.reason)
        assertNull(r.profile)
    }

    @Test
    fun userNameMissingFallsBackToDefaultName() {
        val r = HongguoProfileVerify.classify(JSONObject("{\"biz_user_id\":\"1\"}"))
        assertEquals("红果用户", r.profile!!.name)
    }

    @Test
    fun avatarFallsBackToExpandAvatarUrl() {
        val r = HongguoProfileVerify.classify(
            JSONObject("{\"biz_user_id\":\"1\",\"expand_avatar_url\":\"http://e\"}")
        )
        assertEquals("http://e", r.profile!!.avatar)
    }

    @Test
    fun keyNamesJoinedByComma() {
        val names = HongguoProfileVerify.keyNames(JSONObject("{\"a\":1,\"b\":2}")).split(',')
        assertEquals(setOf("a", "b"), names.toSet())
    }

    @Test
    fun keyNamesOfNullIsEmpty() {
        assertEquals("", HongguoProfileVerify.keyNames(null))
    }
}
