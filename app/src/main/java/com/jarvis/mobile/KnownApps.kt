package com.jarvis.mobile

// Mirrors jarvis/core/android_agent.py's KNOWN_APPS so both sides agree on
// what a spoken app name resolves to. Samsung-specific packages (dialer,
// contacts, camera, gallery) match the SM-A156E target phone.
val KNOWN_APPS = mapOf(
    "whatsapp" to "com.whatsapp",
    "gmail" to "com.google.android.gm",
    "mail" to "com.google.android.gm",
    "email" to "com.google.android.gm",
    "inbox" to "com.google.android.gm",
    "calendar" to "com.google.android.calendar",
    // "google meet", not "meet": resolveAppPackage matches on substring,
    // and a bare "meet" would hijack "schedule a meeting".
    "google meet" to "com.google.android.apps.tachyon",
    "chrome" to "com.android.chrome",
    "youtube" to "com.google.android.youtube",
    "instagram" to "com.instagram.android",
    "messages" to "com.google.android.apps.messaging",
    "phone" to "com.samsung.android.dialer",
    "dialer" to "com.samsung.android.dialer",
    "contacts" to "com.samsung.android.app.contacts",
    "camera" to "com.sec.android.app.camera",
    "gallery" to "com.sec.android.gallery3d",
    "settings" to "com.android.settings",
    "maps" to "com.google.android.apps.maps",
    "spotify" to "com.spotify.music",
    // Confirmed live via 'adb shell pm list packages' on the target phone.
    "notes" to "com.samsung.android.app.notes",
    "notepad" to "com.samsung.android.app.notes",
    "recorder" to "com.sec.android.app.voicenote",
    "voice recorder" to "com.sec.android.app.voicenote",
)

fun resolveAppPackage(spokenName: String): String? {
    val target = spokenName.lowercase()
    return KNOWN_APPS.entries.firstOrNull { (name, _) -> target.contains(name) }?.value
}

// Mirrors jarvis/core/android_agent.py's KNOWN_ACTIONS — per-app exact
// button labels. WhatsApp shows "Video call"/"Call" or "Voice call"/"Call"
// depending on version, so both are listed; tried in order.
val KNOWN_ACTIONS: Map<String, Map<String, List<String>>> = mapOf(
    "com.whatsapp" to mapOf(
        "video call" to listOf("Video call"),
        "call" to listOf("Voice call", "Call"),
        "send" to listOf("Send"),
        "search" to listOf("Search"),
        "new chat" to listOf("New chat"),
        "menu" to listOf("Menu"),
        "back" to listOf("Back"),
        "camera" to listOf("Camera"),
        "attach" to listOf("Attach"),
        "emoji" to listOf("Emojis, GIFs, Stickers"),
    ),
    // Samsung's dialer labels its call button by SIM slot, not a plain
    // "Call" — confirmed live on the target phone (SM-A156E): after
    // searching a contact and tapping their row, the expanded card's call
    // button reads "SIM card 1 call" (content-description). Dual-SIM
    // phones may also need "SIM card 2 call".
    "com.samsung.android.dialer" to mapOf(
        "call" to listOf("SIM card 1 call", "SIM card 2 call", "Call"),
        "search" to listOf("Search"),
        "message" to listOf("Message"),
        "video call" to listOf("Video call"),
        "details" to listOf("Details"),
    ),
    // NOT live-confirmed (unlike the entries above) — best-guess labels for
    // Samsung Camera's front-switch/shutter buttons. If these don't match
    // on first try, ActionExecutor's debug screen-dump (logged automatically
    // on failure) will show the real contentDescription to correct these.
    "com.sec.android.app.camera" to mapOf(
        "switch camera" to listOf("Switch camera", "Front camera", "Camera switch"),
        "capture" to listOf("Shutter", "Capture", "Take picture", "Photo capture button"),
        "video mode" to listOf("Video", "Video mode"),
        "record" to listOf("Record video", "Start recording", "Record"),
    ),
    // Not live-confirmed — YouTube's toolbar controls.
    "com.google.android.youtube" to mapOf(
        "search" to listOf("Search"),
        "play" to listOf("Play video", "Play"),
        "pause" to listOf("Pause video", "Pause"),
    ),
    // Gmail. NOT live-confirmed — best-guess labels, and Google revises
    // this UI often, so each action lists several. These only matter for
    // the parts that have no intent: composing and inviting go through
    // real intents instead, precisely because they're the steps where a
    // wrong tap sends something irreversible to another person.
    "com.google.android.gm" to mapOf(
        "compose" to listOf("Compose", "Compose email", "New message"),
        "send" to listOf("Send", "Send email"),
        "reply" to listOf("Reply", "Reply to message"),
        "reply all" to listOf("Reply all"),
        "forward" to listOf("Forward"),
        "search" to listOf("Search", "Search in mail", "Search mail"),
        "archive" to listOf("Archive"),
        "delete" to listOf("Delete", "Move to bin", "Move to trash"),
        "back" to listOf("Navigate up", "Back"),
        "refresh" to listOf("Refresh"),
    ),
    // "Create note" confirmed live (the notes-list screen's
    // FloatingActionButton contentDescription); other variants kept as
    // fallback in case of app-version differences.
    "com.samsung.android.app.notes" to mapOf(
        "new note" to listOf("Create note", "Create a new note", "New note", "Add"),
    ),
)

// Mirrors jarvis/core/android_agent.py's ACTION_SYNONYMS — fuzzy fallback
// when an action isn't in KNOWN_ACTIONS or the hardcoded label isn't found.
val ACTION_SYNONYMS: Map<String, List<String>> = mapOf(
    "call" to listOf("call", "phone", "dial", "voice call"),
    "video" to listOf("video call", "video", "facetime"),
    "message" to listOf("message", "chat", "text"),
    "search" to listOf("search", "find"),
    "send" to listOf("send", "submit", "post"),
    "back" to listOf("back", "up", "close"),
    "settings" to listOf("settings", "options", "preferences"),
    "switch camera" to listOf("switch camera", "front camera", "flip camera"),
    "capture" to listOf("capture", "shutter", "take picture", "take photo"),
    "record" to listOf("record", "start recording"),
    "video mode" to listOf("video mode", "video"),
    "new note" to listOf("new note", "create note", "add note", "add"),
    "compose" to listOf("compose", "new email", "new mail", "write email"),
    "reply" to listOf("reply", "respond"),
    "archive" to listOf("archive"),
)
