package com.mytvb.feature.radio

import com.mytvb.feature.radio.data.YuntingSign
import org.junit.Assert.assertEquals
import org.junit.Test

class YuntingSignTest {

    private val fixedTimestamp = 1730000000000L

    @Test
    fun sign_withQueryParams_matchesPythonMd5() {
        // categoryId=0&provinceCode=110000&timestamp=1730000000000&key=f0fc4c668392f9f9a447e48584c214ee
        val query = linkedMapOf(
            "categoryId" to "0",
            "provinceCode" to "110000",
        )
        val actual = YuntingSign.sign(query, fixedTimestamp)
        assertEquals("A6DA5876E0A2B68437B170DD4524FBA5", actual)
    }

    @Test
    fun sign_withEmptyQuery_matchesPythonMd5WithoutLeadingAmpersand() {
        // timestamp=1730000000000&key=f0fc4c668392f9f9a447e48584c214ee
        val actual = YuntingSign.sign(emptyMap(), fixedTimestamp)
        assertEquals("E1C93DA6441F5B647075D84677FFCC24", actual)
    }

    @Test
    fun sign_unorderedQueryParams_matchesSortedOrder() {
        val ordered = linkedMapOf(
            "categoryId" to "0",
            "provinceCode" to "110000",
        )
        val reversed = linkedMapOf(
            "provinceCode" to "110000",
            "categoryId" to "0",
        )
        val signOrdered = YuntingSign.sign(ordered, fixedTimestamp)
        val signReversed = YuntingSign.sign(reversed, fixedTimestamp)
        assertEquals(signOrdered, signReversed)
        assertEquals("A6DA5876E0A2B68437B170DD4524FBA5", signReversed)
    }
}
