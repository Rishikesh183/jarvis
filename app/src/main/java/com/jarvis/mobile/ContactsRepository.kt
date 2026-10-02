package com.jarvis.mobile

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import android.util.Log
import androidx.core.content.ContextCompat

/** A real contact name, and how well it matched what was heard. */
data class ContactMatch(val name: String, val score: Int)

// Knowing the user's actual contact names lets us fix a misheard name
// BEFORE searching for it, instead of typing "prithvi srdg" into the
// dialer, getting nothing, and only then asking the user to repeat
// themselves. Speech-to-text mangles personal names constantly — they're
// exactly the words a general-purpose recognizer has no vocabulary for —
// so matching against the real list is far more reliable than hoping the
// transcript came out clean.
//
// Loaded once and cached in memory: the list is small, and re-querying the
// provider on every command would add latency to every single call.
object ContactsRepository {
    private const val TAG = "JarvisContacts"
    private const val CONFIDENT_MATCH = 80

    private var cached: List<String>? = null

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED

    /** Drops the cache so newly added contacts are picked up. */
    fun invalidate() {
        cached = null
    }

    fun names(context: Context): List<String> {
        cached?.let { return it }
        if (!hasPermission(context)) {
            Log.d(TAG, "READ_CONTACTS not granted — name correction unavailable")
            return emptyList()
        }

        val names = mutableSetOf<String>()
        try {
            context.contentResolver.query(
                ContactsContract.Contacts.CONTENT_URI,
                arrayOf(ContactsContract.Contacts.DISPLAY_NAME),
                null, null, null,
            )?.use { cursor ->
                val column = cursor.getColumnIndex(ContactsContract.Contacts.DISPLAY_NAME)
                if (column < 0) return@use
                while (cursor.moveToNext()) {
                    cursor.getString(column)?.trim()?.takeIf { it.isNotBlank() }?.let { names.add(it) }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "failed to read contacts", e)
            return emptyList()
        }

        val result = names.toList()
        Log.d(TAG, "loaded ${result.size} contact names")
        cached = result
        return result
    }

    /** The phone number stored against an exact contact name, or null.
     *
     * Queried on demand rather than cached with the names: numbers are the
     * sensitive half of the contact list and there's no reason to hold
     * every one of them in memory for a feature used occasionally. */
    fun phoneFor(context: Context, exactName: String): String? {
        if (!hasPermission(context)) return null
        return try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} = ?",
                arrayOf(exactName),
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)?.trim()?.takeIf { it.isNotBlank() }
                } else null
            }
        } catch (e: Exception) {
            Log.e(TAG, "failed to read a phone number", e)
            null
        }
    }

    /** The email address stored against an exact contact name, or null.
     * Same on-demand treatment as phone numbers. */
    fun emailFor(context: Context, exactName: String): String? {
        if (!hasPermission(context)) return null
        return try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Email.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Email.ADDRESS),
                "${ContactsContract.CommonDataKinds.Email.DISPLAY_NAME} = ?",
                arrayOf(exactName),
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)?.trim()?.takeIf { it.isNotBlank() }
                } else null
            }
        } catch (e: Exception) {
            Log.e(TAG, "failed to read an email address", e)
            null
        }
    }

    /** Contacts ranked by how closely they match what was heard. */
    fun match(context: Context, spoken: String, limit: Int = 4): List<ContactMatch> {
        val query = normalize(spoken)
        if (query.isEmpty()) return emptyList()

        return names(context)
            .map { ContactMatch(it, fuzzyScore(query, normalize(it))) }
            .filter { it.score >= FUZZY_MATCH_THRESHOLD }
            .sortedByDescending { it.score }
            .take(limit)
    }

    /** The single obvious match, or null when it's ambiguous (several
     * contacts scored similarly) or nothing was close enough. Callers
     * should ask the user rather than guessing when this returns null but
     * match() had several hits. */
    fun bestMatch(context: Context, spoken: String): String? {
        val matches = match(context, spoken)
        val best = matches.firstOrNull() ?: return null
        if (best.score < CONFIDENT_MATCH) return null
        val runnerUp = matches.getOrNull(1)
        // Two contacts scoring nearly the same means we genuinely can't
        // tell them apart from the audio — don't silently pick one.
        if (runnerUp != null && best.score - runnerUp.score < 10) return null
        return best.name
    }
}
