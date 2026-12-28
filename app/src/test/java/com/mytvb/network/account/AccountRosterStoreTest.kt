@file:Suppress("SpellCheckingInspection")

package com.mytvb.network.account

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountRosterStoreTest {

    /** 内存名册：loadRaw/saveRaw 用一个 var 存密文，模拟 SP；可注入假加密/解密 */
    private class MemoryRoster(
        initialRaw: String? = null,
        currentMid: () -> Long? = { null },
        encrypt: (String) -> String? = { "ENC[$it]" },
        decrypt: (String) -> String = { it.removePrefix("ENC[").removeSuffix("]") },
        private val clockStart: Long = 1_000_000L
    ) {
        var raw: String? = initialRaw
        var savedCount = 0
        private var tick = 0L

        fun nextTime(): Long = clockStart + (++tick)

        val store = AccountRosterStore(
            loadRaw = { raw },
            saveRaw = { value ->
                savedCount++
                raw = value
            },
            encrypt = encrypt,
            decrypt = decrypt,
            currentMid = currentMid,
            clock = { nextTime() }
        )
    }

    private fun account(mid: Long, name: String = "user$mid", savedAt: Long = 0L) = StoredAccount(
        mid = mid,
        uname = name,
        face = "https://cdn.example.com/$mid.jpg",
        vipStatus = 1,
        vipType = 2,
        level = 5,
        cookies = mapOf(
            "SESSDATA" to "sess-$mid",
            "bili_jct" to "jct-$mid",
            "DedeUserID" to mid.toString(),
            "DedeUserID__ckMd5" to "md5-$mid"
        ),
        appAccessToken = "access-$mid",
        appRefreshToken = "refresh-$mid",
        appTokenExpiresAt = savedAt + 10,
        savedAt = savedAt
    )

    @Test
    fun roundTrip_encode_decode_preserves_all_fields_and_ordering() {
        val memory = MemoryRoster()
        val a = account(mid = 111L, savedAt = memory.nextTime())
        val b = account(mid = 222L, savedAt = memory.nextTime())
        val storedA = memory.store.upsert(a)
        memory.store.upsert(b)
        assertTrue(memory.raw?.startsWith("ENC[") == true)

        // 用同一份密文重建（模拟冷启动加载）
        val restored = MemoryRoster(initialRaw = memory.raw)
        val list = restored.store.all()
        assertEquals(2, list.size)
        // savedAt 大的排前（b 后写入）
        assertEquals(222L, list[0].mid)
        assertEquals(111L, list[1].mid)
        val decoded = restored.store.findByMid(111L)
        assertNotNull(decoded)
        assertEquals(storedA, decoded)
        assertEquals("sess-111", decoded?.cookies?.get("SESSDATA"))
        assertEquals("refresh-111", decoded?.appRefreshToken)
    }

    @Test
    fun encryptFailure_keepsMemoryState_and_skipsDiskWrite() {
        val memory = MemoryRoster(encrypt = { null }) // Keystore 不可用
        val beforeSaveCount = memory.savedCount
        val written = memory.store.upsert(account(mid = 333L))

        // 内存态仍在（accounts 可读），但不落盘
        assertEquals(333L, written.mid)
        assertEquals(listOf(333L), memory.store.all().map { it.mid })
        assertNull(memory.raw)
        assertEquals(beforeSaveCount, memory.savedCount)
    }

    @Test
    fun decryptBlank_treatedAsEmptyRoster() {
        val memory = MemoryRoster(decrypt = { "" }) // 密钥被系统重置场景
        memory.raw = "ENC[corrupted]"
        assertTrue(memory.store.all().isEmpty())
        assertNull(memory.store.findByMid(1L))
    }

    @Test
    fun cap8_evictsOldestNonCurrent_andKeepsCurrent() {
        val currentMid = 900L
        val memory = MemoryRoster(currentMid = { currentMid })
        val midOrder = (1L..7L).toList()
        midOrder.forEach { mid -> memory.store.upsert(account(mid = mid)) }
        // 当前账号最后写入（savedAt 最新）
        memory.store.upsert(account(mid = currentMid))
        assertEquals(8, memory.store.all().size)

        // 第 9 个：应当淘汰 savedAt 最小且非当前（mid=1）
        memory.store.upsert(account(mid = 8L))
        val mids = memory.store.all().map { it.mid }
        assertEquals(8, mids.size)
        assertFalse(mids.contains(1L))
        assertTrue(mids.contains(currentMid))
        assertTrue(mids.contains(8L))

        // 当前账号反复 upsert 不淘汰自己：7 个旧账号占满后，当前最旧也不该被选为 victim
        repeat(AccountRosterStore.MAX_ACCOUNTS) { memory.store.upsert(account(mid = currentMid)) }
        val after = memory.store.all()
        assertTrue(after.any { it.mid == currentMid })
        assertTrue(after.size <= AccountRosterStore.MAX_ACCOUNTS)
    }

    @Test
    fun removeAccount_onlyRemovesNonCurrent() {
        val currentMid = 42L
        val memory = MemoryRoster(currentMid = { currentMid })
        memory.store.upsert(account(mid = currentMid))
        memory.store.upsert(account(mid = 43L))

        // 当前账号不可移除
        memory.store.removeAccount(currentMid)
        assertNotNull(memory.store.findByMid(currentMid))

        // 非当前可移除
        memory.store.removeAccount(43L)
        assertNull(memory.store.findByMid(43L))
        assertNotNull(memory.store.findByMid(currentMid))
    }

    @Test
    fun upsert_existingMid_replacesEntry_andRefreshesSavedAt() {
        val memory = MemoryRoster()
        memory.store.upsert(account(mid = 7L, savedAt = 100L))
        memory.store.upsert(account(mid = 8L, savedAt = 200L))
        memory.store.upsert(account(mid = 7L, name = "renamed"))

        val list = memory.store.all()
        assertEquals(2, list.size)
        assertEquals(7L, list[0].mid) // 刚 upsert 的置顶
        assertEquals("renamed", list[0].uname)
        assertTrue(list[0].savedAt > list[1].savedAt)
    }

    @Test
    fun onIdentityCookiesPersisted_updatesExistingEntryOnly() {
        val currentMid = 55L
        val memory = MemoryRoster(currentMid = { currentMid })
        memory.store.upsert(account(mid = 55L))
        memory.store.upsert(account(mid = 66L))

        val newCookies = mapOf(
            "SESSDATA" to "sess-rotated",
            "bili_jct" to "jct-rotated",
            "DedeUserID" to "55",
            "DedeUserID__ckMd5" to "md5-rotated"
        )
        memory.store.onIdentityCookiesPersisted(55L, newCookies)

        assertEquals(newCookies, memory.store.findByMid(55L)?.cookies)
        // 其他条目不受影响
        assertEquals("sess-66", memory.store.findByMid(66L)?.cookies?.get("SESSDATA"))

        // 不存在的 mid：不新建条目
        memory.store.onIdentityCookiesPersisted(77L, newCookies)
        assertNull(memory.store.findByMid(77L))
    }

    @Test
    fun onAppTokenPersisted_updatesExistingEntryOnly() {
        val memory = MemoryRoster(currentMid = { 55L })
        memory.store.upsert(account(mid = 55L))

        memory.store.onAppTokenPersisted(
            55L,
            AppTokenCredentials(accessToken = "new-access", refreshToken = null, expiresAt = 999L)
        )
        val updated = memory.store.findByMid(55L)
        assertEquals("new-access", updated?.appAccessToken)
        assertNull(updated?.appRefreshToken)
        assertEquals(999L, updated?.appTokenExpiresAt)

        // 不存在的 mid：不新建
        memory.store.onAppTokenPersisted(
            88L,
            AppTokenCredentials(accessToken = "x", refreshToken = null, expiresAt = 1L)
        )
        assertNull(memory.store.findByMid(88L))
    }

    @Test
    fun all_currentAccountFirst_thenOthersBySavedAtDesc() {
        val currentMid = 3L
        val memory = MemoryRoster(currentMid = { currentMid })
        listOf(1L, 2L, 3L, 4L).forEach { mid ->
            val savedAt = if (mid == 3L) 100L else mid * 10L
            memory.store.upsert(account(mid = mid, savedAt = savedAt))
        }
        // 重新 upsert mid=1 让它成为非当前里最新的
        memory.store.upsert(account(mid = 1L, name = "refreshed-1"))

        val mids = memory.store.all().map { it.mid }
        // 当前账号排最前，其余按 savedAt 倒序：1（刚刷新）> 4 > 2
        assertEquals(listOf(3L, 1L, 4L, 2L), mids)
    }
}
