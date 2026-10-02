package com.jarvis.mobile

import android.content.Context
import android.util.Log

// KNOWN_ACTIONS, but written by use instead of by hand. When screen-aware
// resolution figures out that "play" means tapping "Shuffle All" in some
// music app, that mapping is remembered — so the next "play" in that app is
// instant and free, with no Groq call at all.
//
// This is what stops the hardcoded action list from having to grow for
// every app ever installed: the first command in an unknown app teaches the
// app to itself.
//
// Persisted (unlike SessionMemory) because its whole value is surviving to
// the next session — there's nothing sensitive in it, just public UI labels.
object LearnedActions {
    private const val TAG = "JarvisLearned"
    private const val PREFS = "jarvis_learned_actions"

    private fun key(packageName: String, goal: String) = "$packageName|${normalize(goal)}"

    fun get(context: Context, packageName: String, goal: String): String? {
        if (packageName.isBlank()) return null
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(key(packageName, goal), null)
    }

    fun remember(context: Context, packageName: String, goal: String, label: String) {
        if (packageName.isBlank() || label.isBlank()) return
        Log.d(TAG, "learned: '$goal' in $packageName -> '$label'")
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(key(packageName, goal), label).apply()
    }

    /** Forgets one mapping — used when a remembered label stops working,
     * e.g. after an app update renames or moves the control. */
    fun forget(context: Context, packageName: String, goal: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(key(packageName, goal)).apply()
    }
}
