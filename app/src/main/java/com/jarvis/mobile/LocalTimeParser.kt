package com.jarvis.mobile

import java.util.Calendar
import java.util.Locale

/** Deliberately conservative: unsupported wording goes to the model, never a guessed time. */
object LocalTimeParser {
    private val numbers = mapOf(
        "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5,
        "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10,
        "eleven" to 11, "twelve" to 12,
    )

    fun resolve(phrase: String, now: Calendar = Calendar.getInstance()): TimeSpec? {
        var text = phrase.lowercase(Locale.ROOT).trim().replace(Regex("\\s+"), " ")
        text = text.replace(Regex("\\b([a-z]+)\\b")) { numbers[it.value]?.toString() ?: it.value }
        val duration = Regex("^(?:in |for )?(\\d+)\\s*(seconds?|secs?|minutes?|mins?|hours?|hrs?)$")
            .matchEntire(text)
        if (duration != null) {
            val multiplier = when {
                duration.groupValues[2].startsWith("h") -> 3600L
                duration.groupValues[2].startsWith("m") -> 60L
                else -> 1L
            }
            val amount = duration.groupValues[1].toLongOrNull() ?: return null
            if (amount !in 1..(Int.MAX_VALUE / multiplier)) return null
            val seconds = amount * multiplier
            return seconds.takeIf { it in 1..Int.MAX_VALUE.toLong() }
                ?.let { TimeSpec(WhenKind.DURATION, seconds = it.toInt()) }
        }

        var days = emptyList<Int>()
        val repeats = listOf(
            "every weekday" to (Calendar.MONDAY..Calendar.FRIDAY).toList(),
            "every weekend" to listOf(Calendar.SATURDAY, Calendar.SUNDAY),
            "every day" to (Calendar.SUNDAY..Calendar.SATURDAY).toList(),
            "daily" to (Calendar.SUNDAY..Calendar.SATURDAY).toList(),
        )
        for ((words, weekdays) in repeats) {
            if (text.startsWith("$words ")) {
                days = weekdays
                text = text.removePrefix(words).trim()
                break
            } else if (text.endsWith(" $words")) {
                days = weekdays
                text = text.removeSuffix(words).trim()
                break
            }
        }
        text = text.removePrefix("at ").trim()
        if (text == "noon" || text == "midnight") {
            return TimeSpec(WhenKind.CLOCK, hour = if (text == "noon") 12 else 0, daysOfWeek = days)
        }
        val clock = Regex("^(\\d{1,2})(?::(\\d{2}))?\\s*(a\\.?m\\.?|p\\.?m\\.?)?$")
            .matchEntire(text) ?: return null
        var hour = clock.groupValues[1].toInt()
        val minute = clock.groupValues[2].toIntOrNull() ?: 0
        val meridiem = clock.groupValues[3].replace(".", "")
        if (minute !in 0..59) return null
        if (meridiem.isNotEmpty()) {
            if (hour !in 1..12) return null
            hour = hour % 12 + if (meridiem == "pm") 12 else 0
        } else {
            if (hour !in 0..23) return null
            // A bare 1–12 means the next occurrence on the 12-hour clock.
            // A colon denotes an explicit 24-hour clock time.
            if (clock.groupValues[2].isEmpty() && hour in 1..12) {
                val morning = hour % 12
                val currentMinute = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
                hour = if (morning * 60 + minute > currentMinute || morning + 12 >= 24) morning
                else if ((morning + 12) * 60 + minute > currentMinute) morning + 12 else morning
            }
        }
        return TimeSpec(WhenKind.CLOCK, hour = hour, minute = minute, daysOfWeek = days)
    }
}
