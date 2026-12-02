package com.jarvis.mobile

import kotlinx.coroutines.withTimeoutOrNull

/** Null means an actual timeout; normal task outcomes are always explicit. */
internal suspend fun executeScheduled(
    timeoutMillis: Long,
    plan: suspend () -> List<String>,
    execute: suspend (List<String>) -> PlanOutcome,
): PlanOutcome? = withTimeoutOrNull(timeoutMillis) {
    val steps = plan()
    if (steps.isEmpty()) PlanOutcome(PlanState.FAILED) else execute(steps)
}
