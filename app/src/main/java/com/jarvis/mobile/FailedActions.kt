package com.jarvis.mobile

import android.content.Context
import android.util.Log

// The other half of LearnedActions. That one remembers what worked; this
// one remembers what didn't.
//
// Without it, every recovery starts from the same blank slate and proposes
// the same thing that just failed — which is exactly what happened with
// Bluetooth: three attempts, each hunting the foreground app for a control
// that was never there. A failure is information, and throwing it away
// after every step means paying an LLM to rediscover it.
//
// Costs nothing to run: plain SharedPreferences, no tokens, and it makes
// recovery CHEAPER over time rather than more expensive.
object FailedActions {
    private const val TAG = "JarvisFailed"
    private const val PREFS = "jarvis_failed_actions"

    // Enough to be useful in a prompt, small enough that it can't grow into
    // a wall of stale text that crowds out the actual screen.
    private const val MAX_PER_APP = 8

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Records that `attempt` didn't work in this app. Deduplicated: the
     * same step failing twice is one fact, not two. */
    fun remember(context: Context, packageName: String, attempt: String, reason: String) {
        if (packageName.isBlank() || attempt.isBlank()) return
        val line = "\"$attempt\" — $reason"
        val existing = prefs(context).getStringSet(packageName, emptySet()).orEmpty()
        if (existing.any { it.startsWith("\"$attempt\"") }) return

        val updated = (existing + line).toList()
            .takeLast(MAX_PER_APP)
            .toSet()
        prefs(context).edit().putStringSet(packageName, updated).apply()
        Log.d(TAG, "noted failure in $packageName: $line")
    }

    /** What's known not to work here, ready to drop into a recovery
     * prompt, or empty when there's nothing to say. */
    fun notesFor(context: Context, packageName: String): String {
        if (packageName.isBlank()) return ""
        val failures = prefs(context).getStringSet(packageName, emptySet()).orEmpty()
        if (failures.isEmpty()) return ""
        return buildString {
            append("Things already tried in this app that did NOT work — ")
            append("do not propose these again:\n")
            failures.forEach { append("- ").append(it).append('\n') }
        }
    }

    /** Clears an app's failures. Worth doing when something finally works:
     * the app may have been updated, or we may simply have been wrong, and
     * stale "don't try this" notes are worse than none. */
    fun clear(context: Context, packageName: String) {
        if (packageName.isBlank()) return
        prefs(context).edit().remove(packageName).apply()
    }
}
