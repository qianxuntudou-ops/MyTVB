package com.mytvb.ui.activity

import android.app.SearchManager
import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

class ExternalSearchTest {
    private fun intent(
        query: String?,
        action: String = Intent.ACTION_SEARCH,
        flags: Int = 0
    ): Intent = mock(Intent::class.java).also {
        `when`(it.action).thenReturn(action)
        `when`(it.flags).thenReturn(flags)
        `when`(it.getStringExtra(SearchManager.QUERY)).thenReturn(query)
    }

    @Test
    fun keepsChineseAndSeasonNumber() {
        val launch = intent("  地球脉动 第 2 季  ", flags = Intent.FLAG_ACTIVITY_NEW_TASK)
        assertEquals("地球脉动 第 2 季", launch.externalSearchQuery())
    }

    @Test
    fun launcherAndRecentsDoNotReplaySearch() {
        assertNull(intent("星空", action = Intent.ACTION_MAIN).externalSearchQuery())
        assertNull(intent("星空", flags = Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY).externalSearchQuery())
    }

    @Test
    fun rejectsEmptyMultilineAndOversizedQueries() {
        for (query in listOf(null, "", " 　", "a\nb", "a\u0000b", "a\u2028b", "a\u2029b", "字".repeat(129))) {
            assertNull(intent(query).externalSearchQuery())
        }
        val limit = "字".repeat(128)
        assertEquals(limit, intent(limit).externalSearchQuery())
    }

    @Test
    fun malformedExtrasCannotCrashLauncher() {
        val broken = intent(null)
        `when`(broken.getStringExtra(SearchManager.QUERY)).thenThrow(IllegalArgumentException())
        assertNull(broken.externalSearchQuery())
    }
}
