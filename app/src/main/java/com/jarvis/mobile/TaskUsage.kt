package com.jarvis.mobile

import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

data class TaskUsage(
    val id: String,
    val modelCalls: Int = 0,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val reasoningTokens: Long = 0,
    val totalTokens: Long = 0,
    val visionCalls: Int = 0,
    val finished: Boolean = false,
    val budgetExceeded: Boolean = false,
) {
    fun describe(): String = "${if (finished) "Last task" else "This task"}: $modelCalls model calls, " +
        "$totalTokens tokens ($inputTokens in, $outputTokens out; $reasoningTokens reasoning), $visionCalls vision calls" +
        if (budgetExceeded) " — call limit reached" else ""
}

data class PendingSelector(val packageName: String, val goal: String, val control: ScreenControl, val screen: String)

/** Follows the coroutine across IO/main dispatchers; overlapping tasks never share accounting. */
class TaskRun : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TaskRun>
    var usage = TaskUsage(UUID.randomUUID().toString())
        private set
    val resolvedTimes = mutableMapOf<String, TimeSpec>()
    var pendingSelector: PendingSelector? = null
    var messageRecipient: String? = null
    var messageDraft: MessageDraft? = null

    @Synchronized fun reserveModelCall(): Boolean {
        if (usage.modelCalls >= 8) return exhausted()
        usage = usage.copy(modelCalls = usage.modelCalls + 1)
        UsageStats.publish(this)
        return true
    }
    @Synchronized fun reserveVisionCall(): Boolean {
        if (usage.visionCalls >= 2) return exhausted()
        usage = usage.copy(visionCalls = usage.visionCalls + 1)
        UsageStats.publish(this)
        return true
    }
    private fun exhausted(): Boolean {
        usage = usage.copy(budgetExceeded = true)
        UsageStats.publish(this)
        return false
    }
    @Synchronized fun record(input: Long, output: Long, reasoning: Long, total: Long) {
        usage = usage.copy(
            inputTokens = usage.inputTokens + input,
            outputTokens = usage.outputTokens + output,
            reasoningTokens = usage.reasoningTokens + reasoning,
            totalTokens = usage.totalTokens + total,
        )
        UsageStats.publish(this)
    }
    @Synchronized fun finish() {
        usage = usage.copy(finished = true)
        UsageStats.publish(this)
    }
}
