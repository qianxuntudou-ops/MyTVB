package com.mytvb.feature.player

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MultiConnectionConnectionBudget.adjustLimit 的行为测试：调整后新 acquire 受新上限约束、
 * 同值重复调用不重建、resetForTest 恢复默认满额。每个用例结束后 resetForTest 隔离。
 */
class MultiConnectionConnectionBudgetTest {

    @After
    fun tearDown() {
        MultiConnectionConnectionBudget.resetForTest()
    }

    @Test
    fun adjustLimit_重建信号量且新上限生效() {
        val before = MultiConnectionConnectionBudget.semaphore
        MultiConnectionConnectionBudget.adjustLimit(4)
        assertNotEquals(before, MultiConnectionConnectionBudget.semaphore)
        assertEquals(4, MultiConnectionConnectionBudget.semaphore.drainPermits())
    }

    @Test
    fun adjustLimit_新上限约束acquire() {
        MultiConnectionConnectionBudget.adjustLimit(4)
        val budget = MultiConnectionConnectionBudget.semaphore
        assertTrue(budget.tryAcquire(4))
        assertFalse(budget.tryAcquire())
        budget.release(4)
    }

    @Test
    fun adjustLimit_同值重复调用不重建() {
        MultiConnectionConnectionBudget.adjustLimit(12)
        val afterFirst = MultiConnectionConnectionBudget.semaphore
        MultiConnectionConnectionBudget.adjustLimit(12)
        assertEquals(afterFirst, MultiConnectionConnectionBudget.semaphore)
        assertEquals(12, MultiConnectionConnectionBudget.semaphore.drainPermits())
    }

    @Test
    fun adjustLimit_越界值夹回2到16() {
        MultiConnectionConnectionBudget.adjustLimit(0)
        assertEquals(2, MultiConnectionConnectionBudget.semaphore.drainPermits())
        MultiConnectionConnectionBudget.resetForTest()

        MultiConnectionConnectionBudget.adjustLimit(99)
        assertEquals(16, MultiConnectionConnectionBudget.semaphore.drainPermits())
    }

    @Test
    fun resetForTest_恢复默认满额() {
        MultiConnectionConnectionBudget.adjustLimit(16)
        MultiConnectionConnectionBudget.resetForTest()
        assertEquals(MultiConnectionParams.DEFAULT_CONCURRENCY, MultiConnectionConnectionBudget.semaphore.drainPermits())
    }
}
