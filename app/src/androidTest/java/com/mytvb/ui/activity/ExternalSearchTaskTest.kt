package com.mytvb.ui.activity

import android.app.ActivityManager
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.mytvb.R
import com.mytvb.feature.search.SearchNewFragment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** 在干净的测试设备上运行。必须由 Android 分发两次 SEARCH，不能直接调用 onNewIntent。 */
@RunWith(AndroidJUnit4::class)
class ExternalSearchTaskTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private fun request(query: String) = Intent(Intent.ACTION_SEARCH)
        .setPackage(context.packageName)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        .putExtra(SearchManager.QUERY, query)

    @Test
    fun searchColdStartThenChangeKeywordInTheSameTask() {
        val tasks = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        assumeTrue("请先从最近任务移除 MyTVB 再复测", tasks.appTasks.isEmpty())
        val first = request("地球脉动")
        val info = context.packageManager.resolveActivity(first, PackageManager.MATCH_DEFAULT_ONLY)
        assertEquals(ExternalSearchActivity::class.java.name, info?.activityInfo?.name)
        val search = context.getSystemService(Context.SEARCH_SERVICE) as SearchManager
        assertNotNull(search.getSearchableInfo(first.resolveActivity(context.packageManager)!!))

        context.startActivity(first)
        val home = awaitSearch("地球脉动")
        try {
            context.startActivity(request("海洋"))
            assertSame(home, awaitSearch("海洋"))
        } finally {
            instrumentation.runOnMainSync { home.finishAndRemoveTask() }
        }
    }

    private fun awaitSearch(query: String): MainActivity {
        val deadline = SystemClock.uptimeMillis() + 15_000L
        while (SystemClock.uptimeMillis() < deadline) {
            var found: MainActivity? = null
            instrumentation.runOnMainSync {
                val home = ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(Stage.RESUMED).filterIsInstance<MainActivity>().singleOrNull()
                val search = home?.supportFragmentManager?.fragments
                    ?.filterIsInstance<SearchNewFragment>()?.singleOrNull { it.isVisible }
                val input = search?.view?.findViewById<TextView>(R.id.edit_text)
                if (input?.text?.toString() == query) found = home
            }
            found?.let { return it }
            SystemClock.sleep(100L)
        }
        throw AssertionError("未进入预期的搜索页")
    }
}
