package com.jarvis.mobile

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

// Cross-component status feed so MainActivity can show a live "what's
// happening right now" loader while ListenerService/ActionExecutor run in
// the background — a plain in-memory singleton since both live in the same
// process; nothing here needs to survive process death.
object ExecutionStatus {
    private val _isRunning = MutableStateFlow(false)
    val isRunning = _isRunning.asStateFlow()

    private val _statusText = MutableStateFlow("")
    val statusText = _statusText.asStateFlow()

    fun planStarted(heard: String) {
        _isRunning.value = true
        _statusText.value = "Groq is planning: \"$heard\""
    }

    fun stepStarted(subtask: String, attempt: Int) {
        _statusText.value = if (attempt > 1) "Retrying (attempt $attempt): $subtask" else subtask
    }

    fun stepResult(result: ActionResult) {
        _statusText.value = if (result.ok) result.message else "Failed: ${result.message}"
    }

    fun planFinished(summary: String) {
        _statusText.value = summary
        _isRunning.value = false
    }
}
