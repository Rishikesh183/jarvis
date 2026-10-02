package com.jarvis.mobile

import android.content.Context
import android.content.Intent
import android.util.Log

// Fallback for apps not in KNOWN_APPS: query every launcher-visible app on
// the device and fuzzy-match the spoken name against real installed app
// labels. Launcher-category apps are exempt from Android 11+ package-
// visibility restrictions (no <queries> declaration needed for these,
// unlike KNOWN_APPS's entries) — this is what lets "open X" work for ANY
// installed app, not just the hand-picked ones.
object AppSearch {
    private const val TAG = "JarvisAppSearch"

    fun findPackage(context: Context, spokenName: String): String? {
        val query = spokenName.trim().lowercase()
        if (query.isEmpty()) return null

        val pm = context.packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launcherIntent, 0)

        val candidates = apps.mapNotNull { resolveInfo ->
            val label = resolveInfo.loadLabel(pm)?.toString()?.trim()
            val pkg = resolveInfo.activityInfo?.packageName
            if (label.isNullOrBlank() || pkg.isNullOrBlank()) null
            else label.lowercase() to pkg
        }

        // An empty list here means package visibility is blocking the query
        // (manifest <queries> issue), not that the app is missing — worth
        // being able to tell those apart from a log.
        Log.d(TAG, "searching ${candidates.size} installed apps for '$query'")

        // Exact label match first (e.g. spoken "notes" == app labeled "Notes").
        candidates.firstOrNull { it.first == query }?.let { return it.second }

        // Either name contains the other — handles "whatsapp" matching
        // "WhatsApp Business" and "photos" matching "Google Photos". Among
        // matches, prefer the closest length (shortest gap to the query) so
        // a near-exact match wins over a loosely related one.
        return candidates
            .filter { it.first.contains(query) || query.contains(it.first) }
            .minByOrNull { kotlin.math.abs(it.first.length - query.length) }
            ?.second
    }
}
