package com.jarvis.mobile

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log

// Composing mail through Android's own mailto intent rather than driving
// Gmail's UI.
//
// The accessibility route for this is five fragile steps — find the compose
// button, the To field, the Subject field, the body, then Send — on a
// screen whose layout Google changes freely, where a mistake means a
// half-written email sent to the wrong person. ACTION_SENDTO hands the
// whole thing over pre-filled in one step, to whichever mail app the phone
// actually uses.
//
// It stops short of sending, deliberately. The draft appears filled in and
// the user taps send: no OAuth, no Gmail API, no credential handling, and
// no chance of this posting something in their name that they never read.
object Mail {
    private const val TAG = "JarvisMail"

    fun draft(
        context: Context,
        to: String,
        subject: String?,
        body: String?,
    ): ActionResult {
        val intent = Intent(Intent.ACTION_SENDTO).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            // mailto: rather than a plain ACTION_SEND with a mime type —
            // it's what restricts the chooser to mail apps instead of
            // offering to share the text with WhatsApp.
            data = Uri.parse("mailto:" + Uri.encode(to))
            if (!subject.isNullOrBlank()) putExtra(Intent.EXTRA_SUBJECT, subject)
            if (!body.isNullOrBlank()) putExtra(Intent.EXTRA_TEXT, body)
        }
        return runCatching {
            context.startActivity(intent)
            ActionResult(true, "draft ready for $to")
        }.getOrElse {
            Log.e(TAG, "no mail app handled the draft", it)
            ActionResult(false, "no mail app on this phone could open that")
        }
    }
}
