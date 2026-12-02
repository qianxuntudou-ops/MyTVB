package com.mytvb.feature.radio.data

import java.security.MessageDigest

object YuntingSign {
    const val KEY = "f0fc4c668392f9f9a447e48584c214ee"

    /**
     * 按云听实测拼法生成 sign；[query] 为该请求全部 query 参数（不含 timestamp/key）。
     *
     * 拼法（实测对照 www.radio.cn/pc-portal/js/api.js）：
     * - 有参数：按 key 字典序拼成 `k=v` 用 `&` 连接，再拼 `&timestamp=<ms>&key=<KEY>`
     * - 无参数：`timestamp=<ms>&key=<KEY>`（无前导 `&`）
     * 取 MD5 大写十六进制字符串。
     */
    fun sign(query: Map<String, String>, timestamp: Long): String {
        val payload = buildString {
            if (query.isNotEmpty()) {
                val sortedKeys = query.keys.sorted()
                sortedKeys.forEachIndexed { index, key ->
                    if (index > 0) append('&')
                    append(key).append('=').append(query.getValue(key))
                }
                append('&')
            }
            append("timestamp=").append(timestamp).append("&key=").append(KEY)
        }
        return md5UpperHex(payload)
    }

    fun now(): Long = System.currentTimeMillis()

    private fun md5UpperHex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        val hexDigits = "0123456789ABCDEF"
        val chars = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val value = digest[i].toInt() and 0xFF
            chars[i * 2] = hexDigits[value ushr 4]
            chars[i * 2 + 1] = hexDigits[value and 0x0F]
        }
        return String(chars)
    }
}
