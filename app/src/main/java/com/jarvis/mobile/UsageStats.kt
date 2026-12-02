package com.jarvis.mobile

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.coroutines.coroutineContext

// What the assistant is costing, visible in the app rather than buried in
// logs. Two different numbers, from two different places:
//
//  - used: summed from each Groq response's own `usage` block, so it's the
//    real count rather than an estimate.
//  - remaining: Groq's rate-limit headers report what's left in the current
//    budget window. Only known after a call has been made, and absent
//    entirely if the headers aren't sent — hence nullable rather than
//    guessing a number.
//
// Vision calls are counted separately: OmniParser bills per prediction, not
// per token, so folding them into a token total would be misleading.
object UsageStats {
    private val _taskUsage = MutableStateFlow<TaskUsage?>(null)
    val taskUsage = _taskUsage.asStateFlow()

    fun newTask(): TaskRun = TaskRun().also { _taskUsage.value = it.usage }

    internal fun publish(task: TaskRun) {
        if (_taskUsage.value?.id == task.usage.id) _taskUsage.value = task.usage
    }

    suspend fun reserveModelCall(): Boolean = coroutineContext[TaskRun]?.reserveModelCall() ?: true
    suspend fun reserveVisionCall(): Boolean = coroutineContext[TaskRun]?.reserveVisionCall() ?: true
    private val _tokensUsed = MutableStateFlow(0L)
    val tokensUsed = _tokensUsed.asStateFlow()

    private val _tokensRemaining = MutableStateFlow<Long?>(null)
    val tokensRemaining = _tokensRemaining.asStateFlow()

    private val _vlmCalls = MutableStateFlow(0)
    val vlmCalls = _vlmCalls.asStateFlow()

    /** GPU seconds billed by Replicate, summed from each prediction's own
     * reported run time. This part is real; the dollar figure derived from
     * it is not — see estimatedVlmCostUsd. */
    private val _vlmSeconds = MutableStateFlow(0.0)
    val vlmSeconds = _vlmSeconds.asStateFlow()

    /** Set when Groq last answered 429. Worth surfacing rather than
     * swallowing: a rate-limited planner returns an empty plan, which is
     * indistinguishable from "I didn't understand you" unless we say so. */
    @Volatile
    var rateLimited: Boolean = false
        private set

    fun markRateLimited() { rateLimited = true }
    fun clearRateLimited() { rateLimited = false }

    suspend fun recordGroqCall(totalTokens: Long, input: Long = 0, output: Long = 0, reasoning: Long = 0) {
        if (totalTokens > 0) _tokensUsed.value += totalTokens
        coroutineContext[TaskRun]?.record(input, output, reasoning, totalTokens)
    }

    fun recordRemaining(remaining: Long?) {
        if (remaining != null) _tokensRemaining.value = remaining
    }

    fun recordVlmCall(predictSeconds: Double?) {
        _vlmCalls.value += 1
        recordVlmTime(predictSeconds)
    }

    fun recordVlmTime(predictSeconds: Double?) {
        if (predictSeconds != null && predictSeconds > 0) {
            _vlmSeconds.value += predictSeconds
        }
    }

    /** ESTIMATE, not a billed figure. Replicate charges per GPU-second and
     * its API returns run time but neither a price nor an account balance,
     * so this is run time multiplied by a rate configured in
     * local.properties. Wrong rate means a proportionally wrong number —
     * it's here to catch runaway spend, not to reconcile a bill. */
    fun estimatedVlmCostUsd(): Double = _vlmSeconds.value * BuildConfig.REPLICATE_USD_PER_SECOND

    fun budgetUsd(): Double = BuildConfig.REPLICATE_BUDGET_USD
}
