package com.mytvb.ui.activity

import android.app.SearchManager
import android.content.Intent

private const val MAX_QUERY_LENGTH = 128

/** 只接受桌面传入的一行关键词，避免空输入落到搜索页的默认热词。 */
internal fun Intent.externalSearchQuery(): String? {
    if (action != Intent.ACTION_SEARCH || flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) {
        return null
    }
    val text = try {
        getStringExtra(SearchManager.QUERY)
    } catch (_: RuntimeException) {
        // 外部 Bundle 可能无法反序列化。
        null
    } ?: return null
    if (text.length > MAX_QUERY_LENGTH) return null
    if (text.any { it.isISOControl() || it == '\u2028' || it == '\u2029' }) return null
    return text.trim().takeIf { it.isNotEmpty() }
}
