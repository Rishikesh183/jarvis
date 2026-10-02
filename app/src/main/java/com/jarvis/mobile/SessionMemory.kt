package com.jarvis.mobile

// Mirrors jarvis/core/conversation_memory.py: in-RAM only, never written to
// disk. Scoped to one ListenerService instance — created fresh each process
// start, reset() on session end ("bye jarvis" / silence timeout) so nothing
// survives to the next wake. Lets a follow-up command use a pronoun ("call
// them again") instead of repeating the full name.
class SessionMemory {

    companion object {
        /** The session currently in progress, or null between sessions.
         *
         * ActionExecutor is a singleton with no handle on the session, but
         * it's the only place that knows what was actually said out loud —
         * so this is how an answer gets back into memory. Confirmed real
         * failure: Jarvis read out the cricket news, then "open X and post
         * about it" had nothing to post, because the answer existed only
         * in the moment it was spoken. */
        @Volatile
        var active: SessionMemory? = null
    }

    var lastContact: String? = null
        private set
    var lastApp: String? = null
        private set
    var lastActionVerb: String? = null
        private set
    var lastSearchQuery: String? = null
        private set

    /** The last thing Jarvis told the user, and what they'd asked. Kept so
     * a follow-up can refer back to it ("post about it", "note that down"). */
    var lastQuestion: String? = null
        private set
    var lastAnswer: String? = null
        private set

    /** The folder on the laptop most recently opened or created.
     *
     * Without this, "open folder X" then "create a file in it" has no idea
     * what "it" is, and the file lands wherever the laptop defaults to —
     * confirmed real failure. A working folder is exactly the sort of thing
     * a person carries between sentences and expects you to as well. */
    var lastLaptopFolder: String? = null
        private set
    var turns: Int = 0
        private set

    fun asContextLine(): String {
        if (turns == 0) return ""
        val parts = mutableListOf<String>()
        lastContact?.let { parts.add("last contact: $it") }
        lastApp?.let { parts.add("last app: $it") }
        lastActionVerb?.let { parts.add("last action: $it") }
        lastSearchQuery?.let { parts.add("last search: '$it'") }
        lastQuestion?.let { parts.add("last question: '$it'") }
        // Trimmed: this rides along on every planning call, and the gist is
        // what a follow-up needs, not the full text.
        lastAnswer?.let { parts.add("last answer: '${it.take(400)}'") }
        lastLaptopFolder?.let { parts.add("current laptop folder: '$it'") }
        return if (parts.isNotEmpty()) "Conversation context — " + parts.joinToString("; ") else ""
    }

    private val genericClickTargets = setOf(
        "send", "call", "search", "back", "menu", "camera", "attach",
        "emoji", "details", "video call", "new chat", "the first result",
        "the first link", "the first video",
    )
    private val actionVerbs = listOf("call", "video call", "message", "email", "text")

    /** Mirrors update_from_subtasks: rule-based scan of a plan's subtasks
     * for facts worth remembering, not another LLM call. */
    fun updateFromSubtasks(subtasks: List<String>) {
        turns++
        for (subtask in subtasks) {
            val sLower = subtask.lowercase()

            Regex("^open\\s+(\\w+)").find(sLower)?.let { lastApp = it.groupValues[1] }

            for (verb in actionVerbs) {
                if (sLower.startsWith("click $verb") || sLower.contains(" $verb ")) {
                    lastActionVerb = verb
                }
            }

            val contactMatch = Regex("^click\\s+(?!the\\s)(.+)", RegexOption.IGNORE_CASE).find(subtask)
            contactMatch?.let {
                val candidate = it.groupValues[1].trim()
                if (candidate.lowercase() !in genericClickTargets) lastContact = candidate
            }

            Regex("search for ['\"](.+?)['\"]", RegexOption.IGNORE_CASE).find(subtask)?.let {
                lastSearchQuery = it.groupValues[1]
                if (contactMatch == null) lastContact = it.groupValues[1]
            }
        }
    }

    /** Records the laptop folder now being worked in. */
    fun rememberLaptopFolder(path: String) {
        if (path.isNotBlank()) lastLaptopFolder = path
    }

    /** Records something Jarvis just said out loud. */
    fun rememberAnswer(question: String, answer: String) {
        lastQuestion = question
        lastAnswer = answer
    }

    fun reset() {
        lastLaptopFolder = null
        lastQuestion = null
        lastAnswer = null
        lastContact = null
        lastApp = null
        lastActionVerb = null
        lastSearchQuery = null
        turns = 0
    }
}
