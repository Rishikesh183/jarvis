package com.jarvis.mobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Runs one scheduled command, then stops.
 *
 * Separate from ListenerService on purpose. ListenerService is a microphone
 * foreground service, and Android 14 blocks starting one of those from the
 * background — which is exactly the situation here. This is a "short
 * service": a few minutes of background work with a notification, no
 * special permission, no microphone.
 *
 * Nobody is expected to be watching, so the command runs with no ability to
 * ask questions: a mid-plan "which Prudvi did you mean?" at 8pm would hang
 * until it timed out and then guess. It's better for a task that needs a
 * human to fail and say so.
 */
class TaskRunnerService : Service() {

    companion object {
        const val EXTRA_COMMAND = "com.jarvis.mobile.extra.COMMAND"
        private const val TAG = "JarvisTaskRunner"
        private const val CHANNEL_ID = "jarvis_scheduled"
        private const val NOTIFICATION_ID = 42

        // A short service is killed by the system at around three minutes,
        // so the work is capped below that and reports honestly rather than
        // being cut off mid-sentence.
        private const val RUN_TIMEOUT_MS = 150_000L
    }

    private val job = Job()
    private val scope = CoroutineScope(Dispatchers.Main + job)
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForegroundCompat("Running a scheduled task")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val command = intent?.getStringExtra(EXTRA_COMMAND)
        if (command.isNullOrBlank()) {
            stopSelf()
            return START_NOT_STICKY
        }
        Log.d(TAG, "running scheduled command: \"$command\"")
        updateNotification(command)

        // The phone is probably asleep. Without this the CPU can drop back
        // to doze mid-command and the work stalls half-finished.
        wakeLock = getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvis:scheduled-task")
            ?.apply { acquire(RUN_TIMEOUT_MS) }

        scope.launch {
            try {
                runScheduled(command)
            } catch (e: Exception) {
                Log.e(TAG, "scheduled command failed", e)
            } finally {
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun runScheduled(command: String) {
        ExecutionStatus.planStarted(command)
        val screen = CommandAccessibilityService.instance?.screenSummary().orEmpty()
        val subtasks = GroqClient.plan(command, screen)
        Log.d(TAG, "scheduled plan: $subtasks")

        if (subtasks.isEmpty()) {
            val why = if (UsageStats.rateLimited) "I hit my Groq rate limit"
            else "I couldn't work out how to do it"
            ExecutionStatus.planFinished("Scheduled task failed")
            announce("Your scheduled task didn't run — $why.", command)
            return
        }

        // No askForCorrection: there is nobody there to answer.
        val ran = withTimeoutOrNull(RUN_TIMEOUT_MS) {
            ActionExecutor.executePlan(subtasks, command) { null }
        }
        if (ran == null) {
            Log.w(TAG, "scheduled command timed out")
            announce("Your scheduled task took too long and I stopped it.", command)
        }
    }

    /** Says it out loud AND leaves a notification. Spoken alone is no good
     * — a scheduled task often fires while the phone is in another room or
     * face down on a desk, and a sentence nobody heard is the same as not
     * reporting at all. */
    private suspend fun announce(message: String, command: String) {
        TtsHelper.speak(this, message)
        notify("Scheduled task", "$message ($command)")
    }

    private fun notify(title: String, text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(
            NOTIFICATION_ID + 1,
            NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setSmallIcon(android.R.drawable.ic_popup_reminder)
                .setAutoCancel(true)
                .build(),
        )
    }

    private fun startForegroundCompat(text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(command: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(command))
    }

    private fun buildNotification(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Jarvis")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setOngoing(true)
            .build()

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Jarvis scheduled tasks",
                    NotificationManager.IMPORTANCE_DEFAULT,
                )
            )
        }
    }

    override fun onDestroy() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        job.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
