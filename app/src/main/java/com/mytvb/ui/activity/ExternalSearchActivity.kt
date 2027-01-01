package com.mytvb.ui.activity

import android.app.Activity
import android.app.SearchManager
import android.content.Intent
import android.os.Bundle

/** 外部搜索入口只转交校验过的关键词。原有桌面图标和应用内详情入口不变。 */
class ExternalSearchActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) forward(intent) else finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        forward(intent)
    }

    private fun forward(request: Intent) {
        request.externalSearchQuery()?.let { query ->
            // 回到应用自己的任务。主页已存在时通过 onNewIntent 换词。
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
                    .putExtra(SearchManager.QUERY, query)
            )
        }
        finish()
    }
}
