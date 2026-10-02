package com.jarvis.mobile

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.resume

// Thin wrapper so ListenerService can `speak(question)` and suspend until
// the phone has actually finished saying it, before listening for a reply.
object TtsHelper {
    private const val TAG = "JarvisTts"
    private const val SPEAK_TIMEOUT_MS = 20_000L
    private var tts: TextToSpeech? = null

    private suspend fun ensureReady(context: Context): TextToSpeech? = suspendCancellableCoroutine { cont ->
        if (tts != null) {
            cont.resume(tts)
            return@suspendCancellableCoroutine
        }
        var engine: TextToSpeech? = null
        engine = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                engine?.language = Locale.US
                engine?.let { installListener(it) }
                tts = engine
            } else {
                Log.e(TAG, "TTS init failed: status=$status")
            }
            if (cont.isActive) cont.resume(tts)
        }
    }

    // Every in-flight utterance, by id. A single shared listener writes
    // here rather than each call installing its own.
    private val pending = java.util.concurrent.ConcurrentHashMap<String, CancellableContinuation<Unit>>()

    /** True while something is being said out loud.
     *
     * The listener needs this. A phone that is talking and listening at the
     * same time hears itself: the recogniser picks up the tail of Jarvis's
     * own sentence, or returns no-match over and over while the speaker is
     * going, and each of those costs a restart cycle. That is what makes it
     * feel deaf for a few seconds after finishing a task — it has been
     * listening the whole time, to itself. */
    val isSpeaking: Boolean get() = pending.isNotEmpty()

    private fun finish(id: String?) {
        val cont = pending.remove(id ?: return) ?: return
        if (cont.isActive) cont.resume(Unit)
    }

    /** Installed once. Per-call listeners were the bug: speak() uses
     * QUEUE_FLUSH, so a second call cancels the first utterance AND
     * replaces the listener — the first caller's onDone then never fired
     * and its coroutine waited for ever. Overlapping speech is normal here
     * (narration, then an answer, then a question), so this has to handle
     * being interrupted, not just completing. */
    private fun installListener(engine: TextToSpeech) {
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) = finish(id)
            override fun onStop(id: String?, interrupted: Boolean) = finish(id)
            @Deprecated("required override")
            override fun onError(id: String?) = finish(id)
        })
    }

    /** Speaks `text`, returning when it has finished, been interrupted, or
     * hit the ceiling below. It never throws and never blocks for ever:
     * a stuck TTS engine used to take the whole command loop down with it. */
    suspend fun speak(context: Context, text: String) {
        val engine = ensureReady(context) ?: return
        val utteranceId = UUID.randomUUID().toString()
        // Belt and braces: even with onStop handled, a TTS engine that dies
        // mid-utterance reports nothing at all.
        withTimeoutOrNull(SPEAK_TIMEOUT_MS) {
            suspendCancellableCoroutine<Unit> { cont ->
                pending[utteranceId] = cont
                cont.invokeOnCancellation { pending.remove(utteranceId) }
                val result = engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
                if (result != TextToSpeech.SUCCESS) {
                    Log.e(TAG, "speak() rejected the utterance: $result")
                    finish(utteranceId)
                }
            }
        } ?: run {
            Log.w(TAG, "TTS timed out after ${SPEAK_TIMEOUT_MS}ms — carrying on")
            pending.remove(utteranceId)
        }
    }
}
