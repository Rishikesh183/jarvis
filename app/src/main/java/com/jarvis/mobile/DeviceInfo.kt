package com.jarvis.mobile

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Questions the phone can answer about itself, without a network call or a
// single token spent. "What time is it" going to an LLM would be slower,
// cost money, AND be wrong — the model has no clock. So these are matched
// locally first and only fall through to Groq if nothing here fits.
object DeviceInfo {

    // Word-bounded so "update" doesn't read as "date" and "discharge"
    // doesn't read as "charge".
    private val DATE_RE = Regex("\\b(date|day|today'?s date)\\b")
    private val TIME_RE = Regex("\\b(time|clock)\\b")
    private val BATTERY_RE = Regex("\\b(battery|charge|charging|power level)\\b")

    // "What's the time in Tokyo" is NOT a question about this phone's clock;
    // answering it from SimpleDateFormat would give local time with total
    // confidence. Deliberately narrow — "in the morning", "in 5 minutes"
    // and similar are still local questions, so they're excluded rather
    // than letting any "in" send the question off to the LLM.
    private val ELSEWHERE_RE = Regex(
        "\\bin\\s+(?!the\\b|a\\b|an\\b|my\\b|this\\b|\\d|minutes?\\b|hours?\\b|seconds?\\b|morning\\b|evening\\b|afternoon\\b)[a-z]{3,}"
    )

    /** An answer to `question` if it's something the device itself knows,
     * or null to let the LLM handle it. */
    fun answer(context: Context, question: String): String? {
        val q = question.lowercase()
        // Battery first: it can't be asked about anywhere else, so it needs
        // no elsewhere-guard and never collides with the other two.
        if (BATTERY_RE.containsMatchIn(q)) return batteryAnswer(context)
        // Date before time, so "what's the date and time" doesn't come back
        // as only the clock.
        if (DATE_RE.containsMatchIn(q)) return dateAnswer()
        if (TIME_RE.containsMatchIn(q) && !ELSEWHERE_RE.containsMatchIn(q)) return timeAnswer()
        return null
    }

    private fun timeAnswer(): String {
        // Spoken aloud, so 9:05 not 09:05 — "oh nine oh five" sounds odd.
        val fmt = SimpleDateFormat("h:mm a", Locale.getDefault())
        return "It's ${fmt.format(Date())}."
    }

    private fun dateAnswer(): String {
        val fmt = SimpleDateFormat("EEEE, d MMMM yyyy", Locale.getDefault())
        return "Today is ${fmt.format(Date())}."
    }

    private fun batteryAnswer(context: Context): String {
        val status = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return "I couldn't read the battery level."
        val level = status.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = status.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return "I couldn't read the battery level."
        val percent = level * 100 / scale
        val plugged = status.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        return if (plugged) "Battery is at $percent percent and charging."
        else "Battery is at $percent percent."
    }
}
