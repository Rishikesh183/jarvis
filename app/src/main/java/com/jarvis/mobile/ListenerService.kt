package com.jarvis.mobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

class ListenerService : Service() {

    companion object {
        const val CHANNEL_ID = "jarvis_listening"
        const val NOTIFICATION_ID = 1
        const val ACTION_STOP = "com.jarvis.mobile.action.STOP"
        private const val TAG = "JarvisListener"
        private const val WAKE_PHRASE = "hey jarvis"
        private val CLOSE_PHRASES = listOf("bye jarvis", "goodbye jarvis")

        // "Stop" abandons the TASK but keeps the session — different from
        // "bye jarvis", which ends the session. Handled here, before the
        // planner ever sees it: sending "stop it" to Groq got it planned as
        // a task of its own, so the thing the user wanted stopped carried
        // right on running.
        private val STOP_PHRASES = listOf(
            "stop it", "stop that", "stop", "cancel that", "cancel it",
            "cancel", "abort", "forget it", "leave it", "never mind", "nevermind",
        )
        private const val SILENCE_TIMEOUT_MS = 60_000L
        private const val RESTART_DELAY_MS = 400L

        // How often to look again while Jarvis is still talking.
        private const val SPEAKING_RECHECK_MS = 250L

        // Nothing we wait on off-device gets to hang the mic forever.
        // SpeechRecognizer and the TTS engine both silently fail to fire
        // their callbacks sometimes; without a ceiling on the wait, the
        // listener stays paused and the app goes deaf until the service is
        // manually restarted — confirmed real failure.
        private const val CORRECTION_LISTEN_TIMEOUT_MS = 15_000L
        private const val WATCHDOG_INTERVAL_MS = 10_000L
        private const val RECOGNIZER_STALL_MS = 25_000L
    }

    private enum class Mode { WAKE_WORD, ACTIVE_SESSION }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private var mode = Mode.WAKE_WORD
    private var lastActivityAt = 0L
    private var awaitingCorrection = false
    private var lastRecognizerEventAt = 0L
    private val sessionMemory = SessionMemory()

    // The plan currently running, so "stop" can actually stop it. Without a
    // handle on it, cancelling only ever stopped us LISTENING to the plan's
    // outcome while the plan itself kept tapping away at the phone.
    private var planJob: Job? = null
    private val serviceJob = Job()
    private val serviceScope = CoroutineScope(Dispatchers.Main + serviceJob)

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "onCreate")
        createChannel()
        // Published so ActionExecutor can write back what it said aloud.
        SessionMemory.active = sessionMemory
        startForeground(NOTIFICATION_ID, buildNotification())
        startListeningLoop()
        mainHandler.postDelayed(watchdog, WATCHDOG_INTERVAL_MS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "onStartCommand action=${intent?.action}")
        if (intent?.action == ACTION_STOP) {
            Log.d(TAG, "stopping service")
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        Log.d(TAG, "onDestroy")
        if (SessionMemory.active === sessionMemory) SessionMemory.active = null
        serviceJob.cancel()
        mainHandler.removeCallbacksAndMessages(null)
        speechRecognizer?.destroy()
        speechRecognizer = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startListeningLoop() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Log.e(TAG, "SpeechRecognizer not available on this device")
            return
        }
        val recognizer = SpeechRecognizer.createSpeechRecognizer(this)
        speechRecognizer = recognizer
        lastRecognizerEventAt = System.currentTimeMillis()
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                lastRecognizerEventAt = System.currentTimeMillis()
                Log.d(TAG, "ready for speech")
            }

            override fun onResults(results: Bundle?) {
                lastRecognizerEventAt = System.currentTimeMillis()
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val heard = matches?.firstOrNull().orEmpty()
                if (heard.isNotBlank()) {
                    Log.d(TAG, "heard: \"$heard\"")
                    handleHeard(heard)
                }
                restartListening()
            }

            override fun onError(error: Int) {
                lastRecognizerEventAt = System.currentTimeMillis()
                Log.d(TAG, "recognizer error=$error")
                restartListening()
            }

            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                lastRecognizerEventAt = System.currentTimeMillis()
                Log.d(TAG, "end of speech")
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        recognizer.startListening(buildRecognizerIntent())
    }

    /** Last-resort recovery: SpeechRecognizer can stop delivering callbacks
     * entirely (mic grabbed by another app, engine crash) with no error
     * raised, which leaves the app silently deaf. If nothing has been heard
     * from it for a while and we aren't deliberately paused, tear it down
     * and build a fresh one instead of waiting forever. */
    private val watchdog = object : Runnable {
        override fun run() {
            val idleFor = System.currentTimeMillis() - lastRecognizerEventAt
            if (!awaitingCorrection && speechRecognizer != null && idleFor > RECOGNIZER_STALL_MS) {
                Log.w(TAG, "recognizer stalled for ${idleFor}ms — recreating it")
                runCatching { speechRecognizer?.destroy() }
                speechRecognizer = null
                startListeningLoop()
            }
            mainHandler.postDelayed(this, WATCHDOG_INTERVAL_MS)
        }
    }

    /** Plans and runs one spoken command. If the user answers a mid-plan
     * question with a different instruction instead ("leave that, open
     * apple music"), that instruction comes back and is run in turn —
     * chained a couple of deep, since a person can change their mind twice
     * but a longer chain means something has gone wrong. */
    private fun runCommand(command: String, depth: Int = 0) {
        Log.d(TAG, "sending to groq for planning: \"$command\"")
        // A brand-new command replaces whatever was running; a follow-up
        // (depth > 0) was launched BY that plan, so cancelling here would
        // have it kill its own parent.
        if (depth == 0) planJob?.cancel()
        ExecutionStatus.planStarted(command)
        planJob = serviceScope.launch(UsageStats.newTask()) {
            val task = coroutineContext[TaskRun]!!
            var taskState = "interrupted"
            TaskJournal.start(this@ListenerService, task.usage.id, command)
            try {
                val screen = CommandAccessibilityService.instance?.screenSummary().orEmpty()
                val context = listOf(sessionMemory.asContextLine(), screen)
                    .filter { it.isNotBlank() }
                    .joinToString("\n")
                val subtasks = GroqClient.plan(command, context)
                Log.d(TAG, "plan: $subtasks")
                if (subtasks.isEmpty()) {
                    taskState = "failed"
                    // A rate-limited planner returns an empty plan, which looks
                    // exactly like "I didn't understand" unless we check. Say
                    // which it was — the user can wait out a quota, but not a
                    // problem they've been told is their own diction.
                    val limited = UsageStats.rateLimited
                    ExecutionStatus.planFinished(
                        if (limited) "Groq rate limit reached" else "Groq couldn't plan that command"
                    )
                    TtsHelper.speak(
                        this@ListenerService,
                        if (limited) "I've hit my Groq rate limit. Give it a minute and try again."
                        else "Sorry, I didn't get that."
                    )
                    return@launch
                }
                sessionMemory.updateFromSubtasks(subtasks)
                // The original command travels with the plan: when a step
                // fails, recovery needs to know what the user actually wanted,
                // not just which subtask broke.
                val outcome = ActionExecutor.executePlan(subtasks, command, ::askForCorrection)
                taskState = outcome.state.name.lowercase()
                val followUp = outcome.followUp
                if (followUp != null && depth < 2) {
                    Log.d(TAG, "running follow-up command: \"$followUp\"")
                    lastActivityAt = System.currentTimeMillis()
                    runCommand(followUp, depth + 1)
                    return@launch
                }
                // Explicitly re-arm rather than trusting the recogniser to have
                // kept cycling through all of that. A long task involves several
                // spoken lines and a lot of main-thread tree walking, and the
                // restart posted before it began may long since have been
                // swallowed by an error.
                Log.d(TAG, "command finished — re-arming the listener")
                lastActivityAt = System.currentTimeMillis()
                restartListening()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                taskState = "failed"
                Log.e(TAG, "command failed", e)
                ExecutionStatus.planFinished("Task failed")
                TtsHelper.speak(this@ListenerService, "I couldn't finish that task. Please try again.")
            } finally {
                task.finish()
                TaskJournal.finish(this@ListenerService, task.usage, taskState)
                lastActivityAt = System.currentTimeMillis()
                restartListening()
            }
        }
    }

    private fun handleHeard(heard: String) {
        val normalized = heard.lowercase().trim().trimEnd('.', '!', '?')
        when (mode) {
            Mode.WAKE_WORD -> {
                if (normalized.contains(WAKE_PHRASE)) {
                    Log.d(TAG, "WAKE WORD DETECTED — command session started")
                    mode = Mode.ACTIVE_SESSION
                    lastActivityAt = System.currentTimeMillis()
                    updateNotification("Session active — listening for a command")
                    val command = heard.substring(normalized.indexOf(WAKE_PHRASE) + WAKE_PHRASE.length).trim().trimStart(',', ' ')
                    if (command.isNotBlank()) handleHeard(command)
                }
            }
            Mode.ACTIVE_SESSION -> {
                lastActivityAt = System.currentTimeMillis()
                if (CLOSE_PHRASES.any { normalized == it }) {
                    Log.d(TAG, "close phrase detected, ending command session")
                    endSession()
                    return
                }
                // Checked before planning: "stop" is about the task in
                // flight, never a new task to plan.
                if (STOP_PHRASES.any { normalized == it || normalized == "$it please" }) {
                    Log.d(TAG, "stop phrase detected, abandoning the running task")
                    abortCurrentTask()
                    return
                }
                runCommand(heard)
            }
        }
    }

    /** Drops the running task and gets back to listening, without ending
     * the session — the user said stop, not goodbye.
     *
     * awaitingCorrection is forced false because it gates restartListening:
     * if a plan was cancelled while it sat waiting for an answer, that flag
     * would stay true and the app would go quietly deaf. */
    private fun abortCurrentTask() {
        planJob?.cancel()
        planJob = null
        awaitingCorrection = false
        ExecutionStatus.planFinished("Stopped")
        serviceScope.launch { TtsHelper.speak(this@ListenerService, "Okay, stopped.") }
        updateNotification("Session active — listening for a command")
        restartListening()
    }

    private fun endSession() {
        mode = Mode.WAKE_WORD
        sessionMemory.reset()
        updateNotification("Listening for wake word")
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    /** Called by ActionExecutor when it can't find something on screen
     * after retries — speaks the question via TTS, pauses the main
     * wake/command listener, does one focused listen for the reply, then
     * resumes. Returns the heard correction, or null if nothing usable
     * came back. */
    private suspend fun askForCorrection(question: String): String? {
        Log.d(TAG, "asking for correction: $question")
        awaitingCorrection = true
        speechRecognizer?.cancel()
        mainHandler.removeCallbacks(restartRunnable)
        return try {
            // Both waits are capped: a TTS engine that never reports "done"
            // or a recognizer that never calls back would otherwise leave
            // awaitingCorrection stuck true forever, silently killing the
            // wake word until the service is restarted by hand.
            withTimeoutOrNull(CORRECTION_LISTEN_TIMEOUT_MS) {
                TtsHelper.speak(this@ListenerService, question)
            }
            val correction = withTimeoutOrNull(CORRECTION_LISTEN_TIMEOUT_MS) { captureOneUtterance() }
            Log.d(TAG, "correction heard: $correction")
            correction
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "askForCorrection failed", e)
            null
        } finally {
            // Always hand the mic back, whatever went wrong above.
            awaitingCorrection = false
            restartListening()
        }
    }

    private suspend fun captureOneUtterance(): String? = suspendCancellableCoroutine { cont ->
        val temp = SpeechRecognizer.createSpeechRecognizer(this)
        var resumed = false
        fun finish(text: String?) {
            if (resumed) return
            resumed = true
            temp.destroy()
            if (cont.isActive) cont.resume(text)
        }
        temp.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                finish(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull())
            }
            override fun onError(error: Int) = finish(null)
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        temp.startListening(buildRecognizerIntent())
        cont.invokeOnCancellation { temp.destroy() }
    }

    // Re-checks rather than starting the mic; see restartListening.
    private val speakingWaitRunnable = Runnable { restartListening() }

    private val restartRunnable = Runnable {
        runCatching { speechRecognizer?.startListening(buildRecognizerIntent()) }
            .onFailure { Log.e(TAG, "startListening failed", it) }
    }

    private fun restartListening() {
        if (awaitingCorrection) return

        // Don't open the mic while we're mid-sentence. Starting it here
        // means the recogniser spends the whole utterance hearing Jarvis,
        // erroring, and restarting — and the user's next command lands in
        // the middle of that churn and gets missed.
        if (TtsHelper.isSpeaking) {
            mainHandler.removeCallbacks(speakingWaitRunnable)
            mainHandler.postDelayed(speakingWaitRunnable, SPEAKING_RECHECK_MS)
            return
        }
        mainHandler.removeCallbacks(speakingWaitRunnable)
        if (mode == Mode.ACTIVE_SESSION &&
            System.currentTimeMillis() - lastActivityAt > SILENCE_TIMEOUT_MS
        ) {
            Log.d(TAG, "silence timeout, ending command session")
            endSession()
        }
        // Named runnable so the correction flow can cancel just this,
        // without also wiping the watchdog off the same handler.
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.postDelayed(restartRunnable, RESTART_DELAY_MS)
    }

    private fun buildRecognizerIntent(): Intent {
        return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Jarvis wake-word listening",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String = "Listening for wake word"): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Jarvis")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
    }
}
