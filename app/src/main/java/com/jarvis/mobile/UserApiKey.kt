package com.jarvis.mobile

// Deliberately in-memory ONLY — no SharedPreferences, no file, nothing on
// disk. The key is typed on-device and used straight from the phone's own
// process (same client-side exposure as the built-in keys), so there's no
// extra risk in holding it in RAM — but writing it to persistent storage
// would outlive the toggle being off, which is the one thing avoided here.
// Cleared the moment the "use custom key" toggle goes off, and never
// survives a process restart either way.
object UserApiKey {
    var customKey: String? = null
        private set

    fun set(key: String) {
        customKey = key.trim().takeIf { it.isNotBlank() }
    }

    fun clear() {
        customKey = null
    }
}
