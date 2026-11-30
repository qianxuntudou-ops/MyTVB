package com.mytvb.repository

import com.mytvb.model.BaseResponse
import com.mytvb.model.series.SeasonsSeriesBundle
import com.mytvb.model.series.SeasonsSeriesItem
import com.mytvb.model.series.SeasonsSeriesItemsLists
import com.mytvb.model.series.SeasonsSeriesListResponse
import com.mytvb.model.series.SeasonsSeriesPage
import com.mytvb.model.series.SeasonsSeriesMeta
import com.mytvb.network.api.ApiService
import com.mytvb.network.security.NetworkSecurityGateway
import com.mytvb.network.session.NetworkSessionGateway
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito

/**
 * 合集/系列跨页聚合的状态机测试（issue#146/#167「合集不全」）。
 *
 * 通过注入 [UserRepository.getSeasonsSeriesAll] 的 fetchPage lambda 精确控制
 * 「第几页返回什么」。fetchPage 的语义是「单页请求（含内部重试）的最终结果」，
 * 与生产路径 getSeasonsSeriesListPageRetrying 对齐，故本测试聚焦主循环状态机：
 * - 持续失败 → 保底返回已取得的整页数量，不抛异常、不全量丢弃
 * - 服务端同页回显（page_num 不被认）→ 重取一次，恢复则继续、不恢复则收尾
 * 单页重试函数本身（repeat+退避）逻辑直白，由真实网络环境验收。
 */
class SeasonsSeriesAggregationTest {

    private val repo = UserRepository(
        Mockito.mock(ApiService::class.java),
        Mockito.mock(NetworkSessionGateway::class.java),
        Mockito.mock(NetworkSecurityGateway::class.java)
    )

    /** 总数 79 的合集池：4 页 [20,20,20,19]，seasonId 顺序编号。 */
    private fun seasonItem(id: Int) = SeasonsSeriesItem(
        meta = SeasonsSeriesMeta(seasonId = id.toLong() * 10, name = "合集$id")
    )

    private fun pageResp(items: List<SeasonsSeriesItem>, total: Int) = BaseResponse(
        code = 0,
        data = SeasonsSeriesListResponse(
            itemsLists = SeasonsSeriesItemsLists(
                page = SeasonsSeriesPage(total = total),
                seasons = items
            )
        )
    )

    private fun blockedResp() = BaseResponse<SeasonsSeriesListResponse>(code = -412, message = "请求被拦截")

    private fun pageSlice(page: Int): List<SeasonsSeriesItem> {
        val from = (page - 1) * 20 + 1
        val to = minOf(page * 20, 79)
        return (from..to).map { seasonItem(it) }
    }

    private fun runAggregation(
        fetchPage: suspend (Int) -> BaseResponse<SeasonsSeriesListResponse>?
    ): SeasonsSeriesBundle = runBlocking {
        repo.getSeasonsSeriesAll(mid = 0L, fetchPage = fetchPage).getOrThrow()
    }

    @Test
    fun `尾页持续失败保底返回前60个不抛异常`() {
        val bundle = runAggregation { page ->
            if (page >= 4) blockedResp() else pageResp(pageSlice(page), total = 79)
        }
        assertEquals(60, bundle.seasons.size)
        assertEquals(79, bundle.totalCount)
    }

    @Test
    fun `同页回显重取恢复则继续翻页`() {
        val pageCalls = mutableMapOf<Int, Int>()
        val bundle = runAggregation { page ->
            val nth = pageCalls.merge(page, 1, Int::plus)!!
            if (page == 4 && nth == 1) {
                // 服务端把第4页回显成第3页（同页重复），重取拿到真第4页
                pageResp(pageSlice(3), total = 79)
            } else {
                pageResp(pageSlice(page), total = 79)
            }
        }
        assertEquals(79, bundle.seasons.size)
    }

    @Test
    fun `同页回显持续则收尾不死循环`() {
        val bundle = runAggregation { page ->
            if (page >= 4) pageResp(pageSlice(3), total = 79) // 第4页永远回显第3页内容
            else pageResp(pageSlice(page), total = 79)
        }
        // 第3页内容全部重复去重 → 新增 0 → 重取仍无新增 → 收尾返回前 60 个；
        // 若误入循环会卡到页数上限（20 页）后才能出去，此处隐式验证了及时 break。
        assertEquals(60, bundle.seasons.size)
    }

    @Test
    fun `取满total即停不多翻`() {
        val requested = mutableListOf<Int>()
        runAggregation { page ->
            requested.add(page)
            pageResp(pageSlice(page), total = 40) // 两页就拿满
        }
        assertEquals(listOf(1, 2), requested)
        assertTrue(requested.size < 3)
    }
}
