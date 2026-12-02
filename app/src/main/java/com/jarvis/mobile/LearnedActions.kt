package com.jarvis.mobile

import android.content.Context
import android.util.Log
import org.json.JSONObject

data class LearnedSelector(val label: String, val resourceId: String, val role: String)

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
    private const val PREFS = "jarvis_learned_selectors_v2"

    private fun key(context: Context, packageName: String, goal: String, screen: String): String {
        val version = runCatching {
            val info = context.packageManager.getPackageInfo(packageName, 0)
            if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        }.getOrDefault(-1)
        return "$packageName|$version|$screen|${normalize(goal)}"
    }

    fun get(context: Context, packageName: String, goal: String, screen: String): LearnedSelector? {
        if (packageName.isBlank()) return null
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(key(context, packageName, goal, screen), null) ?: return null
        return runCatching {
            val value = JSONObject(raw)
            LearnedSelector(value.getString("label"), value.getString("resourceId"), value.getString("role"))
        }.getOrNull()
    }

    fun remember(context: Context, packageName: String, goal: String, control: ScreenControl, screen: String) {
        if (packageName.isBlank() || (control.label.isBlank() && control.resourceId.isBlank())) return
        Log.d(TAG, "remembered a control selector in $packageName")
        val value = JSONObject().put("label", control.label).put("resourceId", control.resourceId).put("role", control.role)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(key(context, packageName, goal, screen), value.toString()).apply()
    }

    /** Forgets one mapping — used when a remembered label stops working,
     * e.g. after an app update renames or moves the control. */
    fun forget(context: Context, packageName: String, goal: String, screen: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(key(context, packageName, goal, screen)).apply()
    }
}
