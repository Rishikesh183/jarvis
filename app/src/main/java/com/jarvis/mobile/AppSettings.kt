package com.jarvis.mobile

import android.content.Context

// Tiny SharedPreferences-backed flag — whether ActionExecutor narrates
// routine steps out loud ("Opening whatsapp", "Calling vishal vardhan
// kmit"). Doesn't gate Groq's explicit "Say" action or the ask-for-
// correction flow — those speak regardless, since they're the assistant
// deliberately talking to the user, not routine status narration.
object AppSettings {
    private const val PREFS = "jarvis_settings"
    private const val KEY_VERBOSE_TTS = "verbose_tts"

    fun isVerboseTtsEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_VERBOSE_TTS, false)

    fun setVerboseTtsEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_VERBOSE_TTS, enabled).apply()
    }
}
