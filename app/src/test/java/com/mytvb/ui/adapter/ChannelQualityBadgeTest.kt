package com.mytvb.ui.adapter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [ChannelAdapter.qualityBadge] 清晰度档位 → 角标文案纯函数（issue#203⑤）。
 * 输入来自 CloudChannelSource.parse 的 tvg-name 分辨率标注与 CloudChannelMerger
 * 纯官方单线的名称打档（原始形态：1080/720/4K/8K）。
 */
class ChannelQualityBadgeTest {

    @Test
    fun `4K8K档原样显示`() {
        assertEquals("4K", ChannelAdapter.qualityBadge("4K"))
        assertEquals("8K", ChannelAdapter.qualityBadge("8K"))
        assertEquals("4K", ChannelAdapter.qualityBadge("4k"))
        // 2160 高度即 4K
        assertEquals("4K", ChannelAdapter.qualityBadge("2160"))
    }

    @Test
    fun `数字高度按主流档位`() {
        assertEquals("超清", ChannelAdapter.qualityBadge("1080"))
        assertEquals("超清", ChannelAdapter.qualityBadge("1080P"))
        assertEquals("超清", ChannelAdapter.qualityBadge("1080i"))
        // 720 来自纯官方单线的央视官网链路打档（officialQuality），显示「高清」
        assertEquals("高清", ChannelAdapter.qualityBadge("720"))
        assertEquals("标清", ChannelAdapter.qualityBadge("480"))
    }

    @Test
    fun `空或未识别返回null不显示角标`() {
        assertNull(ChannelAdapter.qualityBadge(""))
        assertNull(ChannelAdapter.qualityBadge("   "))
        assertNull(ChannelAdapter.qualityBadge("ABC"))
    }
}
