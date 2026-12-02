package com.jarvis.mobile

enum class PlanState { COMPLETED, FAILED, CANCELLED, NEEDS_INPUT, FOLLOW_UP }

data class PlanOutcome(val state: PlanState, val followUp: String? = null)
