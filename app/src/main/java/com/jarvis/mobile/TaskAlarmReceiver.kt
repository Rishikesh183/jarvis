package com.jarvis.mobile

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat

// What Android wakes up when a scheduled task comes due.
//
// The receiver itself does almost nothing: a BroadcastReceiver gets roughly
// ten seconds before the system kills it, and planning a command plus
// driving the phone takes longer than that. So it hands straight off to a
// foreground service and gets out of the way.
class TaskAlarmReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "JarvisTaskAlarm"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val taskId = intent.getIntExtra(TaskScheduler.EXTRA_TASK_ID, -1)
        if (taskId < 0) return

        val task = TaskStore.find(context, taskId)
        if (task == null) {
            Log.w(TAG, "task $taskId fired but is no longer stored — ignoring")
            return
        }
        Log.d(TAG, "task $taskId due: \"${task.command}\"")

        // Repeating tasks re-arm themselves immediately, before the command
        // runs. If it were left until afterwards, a command that failed or
        // took too long would silently end the repetition.
        if (task.isRepeating) {
            val next = task.copy(triggerAtMillis = TaskScheduler.nextOccurrence(task))
            TaskStore.add(context, next)
            TaskScheduler.schedule(context, next)
        } else {
            TaskStore.remove(context, taskId)
        }

        ContextCompat.startForegroundService(
            context,
            Intent(context, TaskRunnerService::class.java)
                .putExtra(TaskRunnerService.EXTRA_COMMAND, task.command),
        )
    }
}

// Android clears every alarm on reboot. Without this, scheduling appears to
// work perfectly right up until the first time the phone is restarted, and
// then silently stops — the worst kind of failure, because nothing reports
// it and the user only finds out by the thing not happening.
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != "android.intent.action.QUICKBOOT_POWERON"
        ) return
        Log.d("JarvisBoot", "device booted — re-arming scheduled tasks")
        TaskScheduler.rescheduleAll(context)
    }
}
