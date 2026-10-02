package com.jarvis.mobile

import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** What a spoken time phrase turned out to mean. */
enum class WhenKind { CLOCK, DATETIME, DURATION, UNKNOWN }

/**
 * A resolved time. Three shapes because the Android APIs want three
 * different things: an alarm wants hour+minute, a timer wants a length in
 * seconds, a calendar event wants an absolute instant.
 */
data class TimeSpec(
    val kind: WhenKind,
    val hour: Int = -1,
    val minute: Int = 0,
    val seconds: Int = 0,
    val epochMillis: Long = 0L,
    /** Calendar.DAY_OF_WEEK values for a repeating alarm; empty for one-off. */
    val daysOfWeek: List<Int> = emptyList(),
) {
    /** How it should be said back to the user, for confirmation. */
    fun spoken(): String = when (kind) {
        WhenKind.CLOCK -> {
            val cal = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, hour)
                set(Calendar.MINUTE, minute)
            }
            val time = SimpleDateFormat("h:mm a", Locale.getDefault()).format(cal.time)
            if (daysOfWeek.isEmpty()) time else "$time, ${dayNames()}"
        }
        WhenKind.DATETIME ->
            SimpleDateFormat("EEEE d MMMM 'at' h:mm a", Locale.getDefault()).format(Date(epochMillis))
        WhenKind.DURATION -> when {
            seconds % 3600 == 0 && seconds >= 3600 -> "${seconds / 3600} hours"
            seconds >= 60 -> "${seconds / 60} minutes"
            else -> "$seconds seconds"
        }
        WhenKind.UNKNOWN -> "an unknown time"
    }

    private fun dayNames(): String {
        val names = mapOf(
            Calendar.MONDAY to "Monday", Calendar.TUESDAY to "Tuesday",
            Calendar.WEDNESDAY to "Wednesday", Calendar.THURSDAY to "Thursday",
            Calendar.FRIDAY to "Friday", Calendar.SATURDAY to "Saturday",
            Calendar.SUNDAY to "Sunday",
        )
        return daysOfWeek.mapNotNull { names[it] }.joinToString(", ")
    }
}

// Scheduling through Android's own APIs rather than by driving the clock
// app's UI.
//
// This is deliberate and it's the whole reason this phase works reliably:
// ACTION_SET_ALARM hands the request to whichever clock app the phone
// actually uses and it is set, full stop — no screen to read, no button
// labels to guess, nothing to unlock, and it survives reboot because the
// clock app owns it, not us. Driving the same thing through accessibility
// would mean finding a time picker, and time pickers are among the worst
// surfaces to automate.
object Scheduler {
    private const val TAG = "JarvisScheduler"

    /** Sets a real alarm in the phone's clock app.
     *
     * EXTRA_SKIP_UI asks the clock app to set it without showing its own
     * screen. Most honour it; if one doesn't, the user sees the alarm
     * editor pre-filled, which is a reasonable outcome rather than a
     * failure. */
    fun setAlarm(context: Context, spec: TimeSpec, label: String?): ActionResult {
        if (spec.kind != WhenKind.CLOCK && spec.kind != WhenKind.DATETIME) {
            return ActionResult(false, "that doesn't look like a time of day")
        }

        val (hour, minute) = if (spec.kind == WhenKind.CLOCK) {
            spec.hour to spec.minute
        } else {
            val cal = Calendar.getInstance().apply { timeInMillis = spec.epochMillis }
            cal.get(Calendar.HOUR_OF_DAY) to cal.get(Calendar.MINUTE)
        }
        if (hour !in 0..23 || minute !in 0..59) {
            return ActionResult(false, "that time doesn't make sense")
        }

        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            if (!label.isNullOrBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, label)
            if (spec.daysOfWeek.isNotEmpty()) {
                putExtra(AlarmClock.EXTRA_DAYS, ArrayList(spec.daysOfWeek))
            }
        }
        return launch(context, intent, "alarm set for ${spec.spoken()}")
    }

    fun setTimer(context: Context, spec: TimeSpec, label: String?): ActionResult {
        if (spec.kind != WhenKind.DURATION || spec.seconds <= 0) {
            return ActionResult(false, "that doesn't look like a length of time")
        }
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(AlarmClock.EXTRA_LENGTH, spec.seconds)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            if (!label.isNullOrBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, label)
        }
        return launch(context, intent, "timer set for ${spec.spoken()}")
    }

    /** Opens the calendar's new-event screen, pre-filled.
     *
     * Not written straight into the calendar provider on purpose: that
     * needs WRITE_CALENDAR, a permission worth avoiding for something the
     * user is standing right there for. The editor appears filled in and
     * they hit save — one tap, no permission, and no chance of this quietly
     * writing to the wrong calendar. */
    fun addEvent(context: Context, title: String, spec: TimeSpec): ActionResult {
        val begin = when (spec.kind) {
            WhenKind.DATETIME -> spec.epochMillis
            WhenKind.CLOCK -> nextOccurrenceOf(spec.hour, spec.minute)
            else -> return ActionResult(false, "that doesn't look like a date or time")
        }
        val intent = Intent(Intent.ACTION_INSERT).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            data = CalendarContract.Events.CONTENT_URI
            putExtra(CalendarContract.Events.TITLE, title)
            putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, begin)
            // An hour is the conventional default for an event with no
            // stated end.
            putExtra(CalendarContract.EXTRA_EVENT_END_TIME, begin + 60 * 60 * 1000L)
        }
        return launch(context, intent, "calendar event ready for you to save")
    }

    /** A calendar event with people invited.
     *
     * Same editor-prefill approach as addEvent, and for the same reason:
     * this one would otherwise send invitations to real people's inboxes
     * off the back of a speech transcript. The user sees who's invited
     * before anything leaves the phone.
     *
     * A Google Meet link can't be attached through the intent — the
     * calendar app adds that itself when asked, so the user taps it if they
     * want one. Worth saying out loud rather than silently producing a
     * meeting with no way to join it. */
    fun addMeeting(
        context: Context,
        title: String,
        spec: TimeSpec,
        attendeeEmails: List<String>,
    ): ActionResult {
        val begin = when (spec.kind) {
            WhenKind.DATETIME -> spec.epochMillis
            WhenKind.CLOCK -> nextOccurrenceOf(spec.hour, spec.minute)
            else -> return ActionResult(false, "that doesn't look like a date or time")
        }
        val intent = Intent(Intent.ACTION_INSERT).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            data = CalendarContract.Events.CONTENT_URI
            putExtra(CalendarContract.Events.TITLE, title)
            putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, begin)
            putExtra(CalendarContract.EXTRA_EVENT_END_TIME, begin + 60 * 60 * 1000L)
            if (attendeeEmails.isNotEmpty()) {
                putExtra(Intent.EXTRA_EMAIL, attendeeEmails.joinToString(","))
            }
        }
        return launch(context, intent, "meeting ready for you to save")
    }

    /** The next time today/tomorrow that clock time comes round. */
    fun nextOccurrenceOf(hour: Int, minute: Int): Long {
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (cal.timeInMillis <= System.currentTimeMillis()) {
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }
        return cal.timeInMillis
    }

    private fun launch(context: Context, intent: Intent, successMessage: String): ActionResult =
        runCatching {
            context.startActivity(intent)
            ActionResult(true, successMessage)
        }.getOrElse {
            Log.e(TAG, "no app handled ${intent.action}", it)
            ActionResult(false, "no app on this phone can handle that")
        }
}
