package com.jarvis.mobile

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * A command Jarvis has promised to run later.
 *
 * `command` is stored as the user's own words, not as a plan. Planning at
 * fire time rather than at scheduling time means a task set up last week
 * still runs against today's phone — apps move, screens change, and a plan
 * frozen a week ago would be aimed at a layout that no longer exists.
 */
data class ScheduledTask(
    val id: Int,
    val command: String,
    val triggerAtMillis: Long,
    /** Calendar.DAY_OF_WEEK values; empty means run once and forget. */
    val daysOfWeek: List<Int> = emptyList(),
) {
    val isRepeating: Boolean get() = daysOfWeek.isNotEmpty()

    /** How it gets read back in "what have you got scheduled?". */
    fun spoken(): String {
        val time = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(triggerAtMillis))
        val day = when {
            isRepeating -> "every " + daysOfWeek.mapNotNull { DAY_NAMES[it] }.joinToString(", ")
            isToday(triggerAtMillis) -> "today"
            isTomorrow(triggerAtMillis) -> "tomorrow"
            else -> SimpleDateFormat("EEEE d MMMM", Locale.getDefault()).format(Date(triggerAtMillis))
        }
        return "$command, $day at $time"
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("command", command)
        put("trigger", triggerAtMillis)
        put("days", JSONArray(daysOfWeek))
    }

    companion object {
        val DAY_NAMES = mapOf(
            Calendar.MONDAY to "Monday", Calendar.TUESDAY to "Tuesday",
            Calendar.WEDNESDAY to "Wednesday", Calendar.THURSDAY to "Thursday",
            Calendar.FRIDAY to "Friday", Calendar.SATURDAY to "Saturday",
            Calendar.SUNDAY to "Sunday",
        )

        fun fromJson(json: JSONObject): ScheduledTask? = runCatching {
            val days = json.optJSONArray("days")
            ScheduledTask(
                id = json.getInt("id"),
                command = json.getString("command"),
                triggerAtMillis = json.getLong("trigger"),
                daysOfWeek = (0 until (days?.length() ?: 0)).map { days!!.getInt(it) },
            )
        }.getOrNull()

        private fun isToday(millis: Long) = sameDay(millis, System.currentTimeMillis())
        private fun isTomorrow(millis: Long) =
            sameDay(millis, System.currentTimeMillis() + 24 * 60 * 60 * 1000L)

        private fun sameDay(a: Long, b: Long): Boolean {
            val ca = Calendar.getInstance().apply { timeInMillis = a }
            val cb = Calendar.getInstance().apply { timeInMillis = b }
            return ca.get(Calendar.YEAR) == cb.get(Calendar.YEAR) &&
                ca.get(Calendar.DAY_OF_YEAR) == cb.get(Calendar.DAY_OF_YEAR)
        }
    }
}

// Where scheduled tasks live between now and when they fire.
//
// Persisted, unlike SessionMemory: a promise to do something at 8pm is
// worthless if it dies with the process. SharedPreferences rather than a
// database because the list is small and this keeps the app free of a
// schema and a migration story it doesn't need yet.
object TaskStore {
    private const val TAG = "JarvisTaskStore"
    private const val PREFS = "jarvis_scheduled_tasks"
    private const val KEY = "tasks"
    private const val KEY_NEXT_ID = "next_id"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun all(context: Context): List<ScheduledTask> {
        val raw = prefs(context).getString(KEY, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { ScheduledTask.fromJson(array.getJSONObject(it)) }
        }.getOrElse {
            Log.e(TAG, "couldn't read stored tasks", it)
            emptyList()
        }
    }

    /** Tasks still worth firing. A one-off whose time passed while the
     * phone was off is dropped rather than fired late — "text them at 8pm"
     * arriving at 7am the next morning is worse than not arriving. */
    fun pending(context: Context): List<ScheduledTask> {
        val now = System.currentTimeMillis()
        return all(context).filter { it.isRepeating || it.triggerAtMillis > now }
    }

    fun nextId(context: Context): Int {
        val p = prefs(context)
        val id = p.getInt(KEY_NEXT_ID, 1)
        p.edit().putInt(KEY_NEXT_ID, id + 1).apply()
        return id
    }

    fun save(context: Context, tasks: List<ScheduledTask>) {
        val array = JSONArray().apply { tasks.forEach { put(it.toJson()) } }
        prefs(context).edit().putString(KEY, array.toString()).apply()
    }

    fun add(context: Context, task: ScheduledTask) {
        save(context, all(context).filter { it.id != task.id } + task)
    }

    fun remove(context: Context, id: Int) {
        save(context, all(context).filter { it.id != id })
    }

    fun find(context: Context, id: Int): ScheduledTask? = all(context).firstOrNull { it.id == id }
}

// Getting Android to wake us at the right moment.
//
// AlarmManager, not WorkManager: WorkManager is deferrable by design and
// doze can push it minutes late, which is fine for a sync and useless for
// "text them at 8pm". setAlarmClock is the most reliable tier available —
// exempt from doze, and the system treats it as a real user-facing alarm.
object TaskScheduler {
    private const val TAG = "JarvisTaskScheduler"
    const val EXTRA_TASK_ID = "com.jarvis.mobile.extra.TASK_ID"

    private fun alarmManager(context: Context) = context.getSystemService(AlarmManager::class.java)

    /** Android 12+ makes exact alarms an opt-in the user grants under
     * "Alarms & reminders", and apps targeting 33+ don't get it by
     * default. Worth checking rather than assuming: without it the alarm
     * still fires, just not necessarily on time. */
    fun canScheduleExact(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return alarmManager(context)?.canScheduleExactAlarms() == true
    }

    private fun pendingIntent(context: Context, task: ScheduledTask): PendingIntent {
        val intent = Intent(context, TaskAlarmReceiver::class.java).apply {
            putExtra(EXTRA_TASK_ID, task.id)
        }
        return PendingIntent.getBroadcast(
            context,
            task.id,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun schedule(context: Context, task: ScheduledTask) {
        val manager = alarmManager(context) ?: return
        val operation = pendingIntent(context, task)

        if (canScheduleExact(context)) {
            // setAlarmClock rather than setExact: it survives doze, and the
            // system shows it as a pending alarm, so a scheduled task is
            // visible to the user rather than lurking invisibly.
            val showIntent = PendingIntent.getActivity(
                context,
                task.id,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            manager.setAlarmClock(
                AlarmManager.AlarmClockInfo(task.triggerAtMillis, showIntent),
                operation,
            )
            Log.d(TAG, "exact alarm set for task ${task.id} at ${Date(task.triggerAtMillis)}")
        } else {
            // Best available without the permission. Honest about what it
            // is: this one CAN drift by minutes under doze.
            manager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP, task.triggerAtMillis, operation
            )
            Log.w(TAG, "inexact alarm for task ${task.id} — exact alarms not permitted")
        }
    }

    fun cancel(context: Context, task: ScheduledTask) {
        alarmManager(context)?.cancel(pendingIntent(context, task))
        TaskStore.remove(context, task.id)
        Log.d(TAG, "cancelled task ${task.id}")
    }

    /** Re-arms everything after a reboot, and tidies up anything that
     * expired while the phone was off. Android clears every alarm on
     * restart — without this, scheduling works perfectly right up until the
     * first time the phone is turned off and on again. */
    fun rescheduleAll(context: Context) {
        val pending = TaskStore.pending(context)
        TaskStore.save(context, pending)
        pending.forEach { task ->
            val task2 = if (task.isRepeating && task.triggerAtMillis <= System.currentTimeMillis()) {
                task.copy(triggerAtMillis = nextOccurrence(task))
            } else task
            TaskStore.add(context, task2)
            schedule(context, task2)
        }
        Log.d(TAG, "rescheduled ${pending.size} tasks after boot")
    }

    /** The next time a repeating task should run, at the same clock time on
     * the next matching weekday. */
    fun nextOccurrence(task: ScheduledTask): Long {
        val previous = Calendar.getInstance().apply { timeInMillis = task.triggerAtMillis }
        val next = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, previous.get(Calendar.HOUR_OF_DAY))
            set(Calendar.MINUTE, previous.get(Calendar.MINUTE))
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        // Step forward a day at a time until both the weekday matches and
        // the moment is in the future. Bounded at 8 so a task with no valid
        // day can't spin.
        repeat(8) {
            if (next.timeInMillis > System.currentTimeMillis() &&
                next.get(Calendar.DAY_OF_WEEK) in task.daysOfWeek
            ) {
                return next.timeInMillis
            }
            next.add(Calendar.DAY_OF_YEAR, 1)
        }
        return next.timeInMillis
    }
}
