package com.jarvis.mobile

/** Only complete, unambiguous commands take this path. Everything else keeps the general planner. */
object LocalCommandPlanner {
    private fun quoted(value: String): String? = when {
        '\'' !in value -> "'$value'"
        '"' !in value -> "\"$value\""
        else -> null
    }

    fun plan(command: String): List<String>? {
        val text = command.trim().replace(Regex("^please\\s+", RegexOption.IGNORE_CASE), "")
        val operationText = text.removeSuffix(".")
        val alarm = Regex(
            "^(?:set (?:an? )?alarm (?:for |at )?|wake me (?:up )?at )(.+?)(?: (?:labelled|labeled|called) (.+))?$",
            RegexOption.IGNORE_CASE,
        ).matchEntire(operationText)
        if (alarm != null) {
            val phrase = alarm.groupValues[1].trim()
            val spec = LocalTimeParser.resolve(phrase) ?: return null
            if (spec.kind != WhenKind.CLOCK) return null
            val time = quoted(phrase) ?: return null
            val label = alarm.groupValues[2].takeIf { it.isNotBlank() }?.let { quoted(it) ?: return null }
            return listOf("Set alarm $time" + if (label != null) " labelled $label" else "")
        }
        Regex("^(?:set |start )(?:a )?timer (?:for )?(.+)$", RegexOption.IGNORE_CASE)
            .matchEntire(operationText)?.let {
                val phrase = it.groupValues[1]
                if (LocalTimeParser.resolve(phrase)?.kind != WhenKind.DURATION) return null
                return listOf("Set timer ${quoted(phrase) ?: return null}")
            }
        val atomic = mapOf(
            "go back" to "Go back", "press enter" to "Press enter",
            "lock phone" to "Lock phone", "lock my phone" to "Lock phone",
            "unlock phone" to "Unlock phone", "unlock my phone" to "Unlock phone",
            "read notifications" to "Read notifications",
            "list scheduled tasks" to "List scheduled tasks",
        )
        atomic[operationText.lowercase()]?.let { return listOf(it) }

        // Explicit recipient and dictated content only. Pronouns, generated prose,
        // ambiguous separators, and compound instructions stay with the model.
        Regex("^(?:open (?:the )?whatsapp and )?send (?:a )?(?:message )?to (.+?) (?:saying|that says) (.+?)(?: on whatsapp)?$", RegexOption.IGNORE_CASE)
            .matchEntire(text)?.takeIf { text.contains("whatsapp", true) }?.let { match ->
                val recipient = match.groupValues[1].trim()
                val message = match.groupValues[2].trim()
                if (recipient.lowercase() in setOf("him", "her", "them", "it")) return null
                val name = quoted(recipient) ?: return null
                val body = quoted(message) ?: return null
                return listOf("Open whatsapp", "Search for $name", "Click $recipient", "Type $body into message", "Click Send")
            }
        // Restrict direct launch to known names; "open X and do Y" must never
        // accidentally become a launch attempt for an app named "X and do Y".
        Regex("^open (?:the )?(.+)$", RegexOption.IGNORE_CASE).matchEntire(operationText)?.let {
            val name = it.groupValues[1].trim()
            if (KNOWN_APPS.keys.any { key -> key.equals(name, ignoreCase = true) }) return listOf("Open $name")
        }
        return null
    }
}
