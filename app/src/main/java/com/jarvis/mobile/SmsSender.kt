package com.jarvis.mobile

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.telephony.SmsManager
import android.util.Log
import androidx.core.content.ContextCompat

// Sending a text without touching the screen.
//
// Unlike WhatsApp — which has no API and can only be driven by tapping
// through its UI — SMS has a real one. No screen to read, no unlocking, no
// app to open, and nothing that can go wrong halfway through and leave a
// half-typed message in someone's chat. That makes it the one messaging
// path worth trusting when nobody is watching the phone, which is exactly
// what scheduled sending will need later.
object SmsSender {
    private const val TAG = "JarvisSms"

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) ==
            PackageManager.PERMISSION_GRANTED

    /** Sends `message` to `number`. Long messages are split into parts by
     * the framework rather than being silently truncated at 160 chars. */
    fun send(context: Context, number: String, message: String): ActionResult {
        if (!hasPermission(context)) {
            return ActionResult(false, "I don't have permission to send texts yet")
        }
        if (number.isBlank()) return ActionResult(false, "no number to send to")

        return try {
            val manager = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                context.getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            } ?: return ActionResult(false, "no SMS service on this phone")

            val parts = manager.divideMessage(message)
            if (parts.size > 1) {
                manager.sendMultipartTextMessage(number, null, parts, null, null)
            } else {
                manager.sendTextMessage(number, null, message, null, null)
            }
            Log.d(TAG, "sent ${parts.size} part(s) to $number")
            ActionResult(true, "text sent")
        } catch (e: Exception) {
            Log.e(TAG, "sending failed", e)
            ActionResult(false, "the text couldn't be sent")
        }
    }
}
