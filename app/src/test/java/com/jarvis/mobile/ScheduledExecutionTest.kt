package com.jarvis.mobile

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import org.junit.Assert.*
import org.junit.Test

class ScheduledExecutionTest {
    @Test fun `success with no followup is not a timeout`() = runBlocking {
        val outcome = executeScheduled(1000, { listOf("Set alarm '7am'") }) {
            PlanOutcome(PlanState.COMPLETED)
        }
        assertEquals(PlanState.COMPLETED, outcome?.state)
        assertNull(outcome?.followUp)
    }

    @Test fun `failed planning never runs the executor`() = runBlocking {
        val outcome = executeScheduled(1000, { emptyList() }) {
            fail("executor must not run after empty planning")
            PlanOutcome(PlanState.COMPLETED)
        }
        assertEquals(PlanState.FAILED, outcome?.state)
    }

    @Test fun `planning itself is included in the timeout`() = runBlocking {
        val outcome = executeScheduled(30, { suspendCancellableCoroutine<List<String>> { } }) {
            fail("executor must not run after a planning timeout")
            PlanOutcome(PlanState.COMPLETED)
        }
        assertNull(outcome)
    }
}
