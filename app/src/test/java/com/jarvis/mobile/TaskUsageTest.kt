package com.jarvis.mobile

import org.junit.Assert.*
import org.junit.Test

class TaskUsageTest {
    @Test fun `task budgets bound requests and report real token components`() {
        val task = UsageStats.newTask()
        repeat(8) { assertTrue(task.reserveModelCall()) }
        assertFalse(task.reserveModelCall())
        repeat(2) { assertTrue(task.reserveVisionCall()) }
        assertFalse(task.reserveVisionCall())
        task.record(100, 30, 20, 130)
        task.finish()
        assertEquals(8, task.usage.modelCalls)
        assertEquals(130L, task.usage.totalTokens)
        assertEquals(20L, task.usage.reasoningTokens)
        assertTrue(task.usage.finished)
        assertTrue(task.usage.budgetExceeded)
    }

    @Test fun `an old cancelled task cannot overwrite a new tasks accounting`() {
        val first = UsageStats.newTask()
        val second = UsageStats.newTask()
        first.record(200, 10, 0, 210)
        first.finish()
        assertEquals(second.usage.id, UsageStats.taskUsage.value?.id)
        assertEquals(0L, UsageStats.taskUsage.value?.totalTokens)
        second.record(10, 2, 0, 12)
        assertEquals(12L, UsageStats.taskUsage.value?.totalTokens)
    }
}
