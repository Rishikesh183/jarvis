package com.jarvis.mobile

import android.util.Log
import kotlinx.coroutines.delay

private val OPEN_APP_RE = Regex("^open\\s+(.+)$", RegexOption.IGNORE_CASE)
private val SEARCH_RE = Regex("search for ['\"](.+?)['\"]", RegexOption.IGNORE_CASE)
private val TYPE_RE = Regex("type ['\"](.+?)['\"] into (.+)$", RegexOption.IGNORE_CASE)
// Checked before CLICK_RE, which would otherwise try to text-match the
// literal words "the first video" against the screen.
private val FIRST_RESULT_RE =
    Regex("^click the first (result|video|link|song|item|one|playlist|mix|album)$", RegexOption.IGNORE_CASE)
private val CLICK_RE = Regex("^click\\s+(.+)$", RegexOption.IGNORE_CASE)
private val BACK_RE = Regex("^(go back|back)$", RegexOption.IGNORE_CASE)
private val ENTER_RE = Regex("^(press enter|submit|search it|go)$", RegexOption.IGNORE_CASE)
private val SAY_RE = Regex("^say ['\"](.+?)['\"]$", RegexOption.IGNORE_CASE)
private val LOCK_RE = Regex("^lock( the)? phone$", RegexOption.IGNORE_CASE)
private val UNLOCK_RE = Regex("^unlock( the)? phone$", RegexOption.IGNORE_CASE)
// Quotes optional: the planner is reliable about the action word but not
// about quoting the question inside it.
private val ANSWER_RE = Regex("^answer\\s+['\"]?(.+?)['\"]?$", RegexOption.IGNORE_CASE)
private val READ_SCREEN_RE =
    Regex("^read (?:the )?screen\\s+['\"]?(.+?)['\"]?$", RegexOption.IGNORE_CASE)
private val TOGGLE_RE = Regex("^turn\\s+(on|off)\\s+(?:the\\s+)?(.+)$", RegexOption.IGNORE_CASE)
private val ALARM_RE = Regex(
    "^set (?:an )?alarm (?:for )?['\"](.+?)['\"](?:\\s+(?:labelled|labeled|called|for)\\s+['\"](.+?)['\"])?$",
    RegexOption.IGNORE_CASE,
)
private val TIMER_RE = Regex(
    "^set (?:a )?timer (?:for )?['\"](.+?)['\"](?:\\s+(?:labelled|labeled|called|for)\\s+['\"](.+?)['\"])?$",
    RegexOption.IGNORE_CASE,
)
private val EVENT_RE = Regex(
    "^add (?:a )?(?:calendar )?event ['\"](.+?)['\"] (?:at|on) ['\"](.+?)['\"]$",
    RegexOption.IGNORE_CASE,
)
private val SMS_RE = Regex(
    "^send (?:an? )?(?:sms|text|text message) ['\"](.+?)['\"] to ['\"](.+?)['\"]$",
    RegexOption.IGNORE_CASE,
)
private val DRAFT_MAIL_RE = Regex(
    "^draft (?:an? )?(?:email|mail) to ['\"](.+?)['\"]" +
        "(?:\\s+about ['\"](.+?)['\"])?(?:\\s+saying ['\"](.+?)['\"])?$",
    RegexOption.IGNORE_CASE,
)
private val READ_MAIL_RE = Regex(
    "^read (?:my |the )?(?:emails?|mails?|inbox)(?:\\s+from\\s+['\"]?(.+?)['\"]?)?$",
    RegexOption.IGNORE_CASE,
)
private val MEETING_RE = Regex(
    "^schedule (?:a )?meeting ['\"](.+?)['\"] at ['\"](.+?)['\"]" +
        "(?:\\s+with ['\"](.+?)['\"])?$",
    RegexOption.IGNORE_CASE,
)

private val LAPTOP_TASK_RE = Regex(
    "^run ['\"](.+?)['\"] on (?:my )?laptop$",
    RegexOption.IGNORE_CASE,
)
// Bare "open vs code", no path. Checked before LAPTOP_OPEN_RE, which
// demands a path and so had no way to express simply launching the editor
// — confirmed real failure: the planner fell back to "Run 'open vs code'
// on laptop" and hit the task allowlist.
private val LAPTOP_CODE_RE = Regex(
    "^open (?:vs ?code|visual studio code)(?: on (?:my )?laptop)?$",
    RegexOption.IGNORE_CASE,
)
// Deliberately loose. This gets asked in whatever words come to mind —
// "is it done", "how's codex getting on", "check codex in calc-demo" — and
// the old pattern only matched one exact phrasing, so the planner fell
// through to asking what a job id was.
private val LAPTOP_JOB_RE = Regex(
    "^(?:check|how(?:'s| is)?|what about|is)\\s+(?:the\\s+)?" +
        "(?:laptop\\s+)?(?:job|work|task)(?:\\s+status)?" +
        "(?:\\s+['\"](.+?)['\"])?$",
    RegexOption.IGNORE_CASE,
)
private val LAPTOP_JOBS_RE = Regex(
    "^list (?:the )?(?:laptop )?jobs$",
    RegexOption.IGNORE_CASE,
)
private val LAPTOP_PING_RE = Regex(
    "^(?:check|test) (?:the )?laptop(?: connection)?$",
    RegexOption.IGNORE_CASE,
)
private val LAPTOP_TASKS_RE = Regex(
    "^(?:list|what) (?:are the )?(?:laptop )?tasks(?: on (?:my )?laptop)?$",
    RegexOption.IGNORE_CASE,
)
private val LAPTOP_OPEN_RE = Regex(
    "^open ['\"](.+?)['\"] in (?:vs ?code|visual studio code)(?:\\s+at line (\\d+))?$",
    RegexOption.IGNORE_CASE,
)
private val LAPTOP_MKDIR_RE = Regex(
    "^create (?:a )?folder ['\"](.+?)['\"](?:\\s+in ['\"](.+?)['\"])? on (?:my )?laptop$",
    RegexOption.IGNORE_CASE,
)
private val LAPTOP_MKFILE_RE = Regex(
    "^create (?:a )?file ['\"](.+?)['\"](?:\\s+in ['\"](.+?)['\"])?" +
        "(?:\\s+(?:with|containing) ['\"](.+?)['\"])? on (?:my )?laptop$",
    RegexOption.IGNORE_CASE,
)
private val LAPTOP_LS_RE = Regex(
    "^list ['\"](.+?)['\"] on (?:my )?laptop$",
    RegexOption.IGNORE_CASE,
)
// The "in <folder>" part is optional but matters: without it an agent CLI
// runs wherever the laptop defaults to, so "write a script inside that
// folder" quietly produced files somewhere else entirely.
private val LAPTOP_CODEX_RE = Regex(
    "^ask codex ['\"](.+?)['\"](?:\\s+in ['\"](.+?)['\"])? on (?:my )?laptop$",
    RegexOption.IGNORE_CASE,
)
private val LAPTOP_CLAUDE_RE = Regex(
    "^ask claude ['\"](.+?)['\"](?:\\s+in ['\"](.+?)['\"])? on (?:my )?laptop$",
    RegexOption.IGNORE_CASE,
)
// One action for all of git, rather than an action per workflow. The
// planner already knows git; this just carries the command across.
private val LAPTOP_GH_RE = Regex(
    "^run gh ['\"](.+?)['\"](?:\\s+in ['\"](.+?)['\"])? on (?:my )?laptop$",
    RegexOption.IGNORE_CASE,
)
private val LAPTOP_GIT_RE = Regex(
    "^run git ['\"](.+?)['\"](?:\\s+in ['\"](.+?)['\"])? on (?:my )?laptop$",
    RegexOption.IGNORE_CASE,
)
private val LAPTOP_STATUS_RE = Regex(
    "^(?:check )?git status on (?:my )?laptop$",
    RegexOption.IGNORE_CASE,
)

private val SCHEDULE_RE = Regex(
    "^schedule ['\"](.+?)['\"] to ['\"](.+?)['\"]$",
    RegexOption.IGNORE_CASE,
)
private val LIST_TASKS_RE = Regex(
    "^list (?:my )?(?:scheduled )?(?:tasks|reminders|schedule)$",
    RegexOption.IGNORE_CASE,
)
private val CANCEL_TASK_RE = Regex(
    "^cancel (?:the )?(?:scheduled )?(?:task|reminder) ['\"](.+?)['\"]$",
    RegexOption.IGNORE_CASE,
)

// Ways of saying yes to "shall I send it?". Anything else is a no —
// sending a message to a real person is not a thing to do on a maybe.
private val CONFIRM_PHRASES = listOf(
    "yes", "yeah", "yep", "yup", "sure", "ok", "okay", "go ahead",
    "send it", "do it", "please do", "correct", "that's right",
)

private val NOTIFICATIONS_RE =
    Regex("^read (?:my |the )?notifications(?:\\s+from\\s+(.+))?$", RegexOption.IGNORE_CASE)

private val ORDINAL_WORDS = listOf("first", "second", "third", "fourth", "fifth")

// Ways of saying "drop it" in reply to a question we asked.
private val CANCEL_PHRASES = listOf(
    "cancel", "never mind", "nevermind", "leave it", "leave that", "forget it",
    "forget that", "stop", "no thanks", "not now", "skip it", "don't", "dont",
)

// If the answer to "which one?" is really a fresh instruction, these are
// what give it away. Checked only after a choice and a cancellation have
// both been ruled out.
private val COMMAND_VERBS = listOf(
    "open", "call", "play", "search", "send", "message", "write", "note",
    "lock", "unlock", "take", "record", "turn", "start", "show", "create",
)

/** Thrown when the user answers a mid-plan question with something that
 * isn't an answer — abandoning the task, or issuing a new one. Unwinds the
 * whole plan rather than letting the abandoned task carry on running, which
 * is what happened before: answering "leave that and open apple music" left
 * the contact search going and dropped the real command on the floor. */
private class PlanAborted(val newCommand: String?) : Exception()

// Apps where a search is looking up a person, so a misheard query is worth
// correcting against the real contact list.
private val PEOPLE_SEARCH_PACKAGES = setOf(
    "com.samsung.android.dialer",
    "com.samsung.android.app.contacts",
    "com.whatsapp",
    "com.google.android.apps.messaging",
)

/** "p r u d v i space s r" -> "prudvi sr". When a name is misheard, people
 * naturally spell it out, and speech-to-text renders that as a run of
 * single letters with the spoken word "space" as a literal word. Done
 * locally rather than via Groq: spelling shows up mostly in replies to our
 * own "say that again" prompts, which never go through the planner.
 *
 * Only fires when most tokens are single letters, so ordinary short words
 * ("call a friend") are left alone. */
fun despell(text: String): String {
    val tokens = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (tokens.size < 3) return text

    val spellingTokens = tokens.count { t ->
        (t.length == 1 && t[0].isLetter()) || t.equals("space", ignoreCase = true)
    }
    if (spellingTokens < tokens.size * 0.6) return text

    val words = mutableListOf<StringBuilder>(StringBuilder())
    for (token in tokens) {
        when {
            token.equals("space", ignoreCase = true) -> words.add(StringBuilder())
            token.length == 1 && token[0].isLetter() -> words.last().append(token.lowercase())
            // A whole word mixed into a spelling ("p r u d v i sr digi") —
            // keep it as its own word rather than dropping it.
            else -> {
                words.add(StringBuilder(token.lowercase()))
                words.add(StringBuilder())
            }
        }
    }
    return words.map { it.toString() }.filter { it.isNotBlank() }.joinToString(" ")
}

object ActionExecutor {
    private const val TAG = "JarvisExecutor"
    private const val MAX_ATTEMPTS = 3

    // How many times one command may stop, look at the screen and re-plan
    // the rest of itself. Two is enough to recover from a plan written
    // blind; more than that and it isn't recovering, it's wandering.
    private const val MAX_RECOVERIES = 2

    // Hard ceiling on steps per command, recovery included. A re-plan that
    // keeps proposing the step that just failed would otherwise loop for
    // ever, tapping the phone and spending tokens.
    private const val MAX_PLAN_STEPS = 24

    // Below this many labelled controls, the accessibility tree isn't worth
    // reasoning about and the screen is worth LOOKING at instead — custom-
    // drawn UIs, canvas-based apps, and system surfaces that expose almost
    // nothing.
    private const val MIN_READABLE_ELEMENTS = 4

    // Actions that MUST visibly change the screen to have worked. Toggles
    // are deliberately absent: they dive into settings and come straight
    // back, so the screen legitimately ends up looking identical — and
    // they verify themselves properly by reading the feature's real state.
    // Speaking, scheduling and answering don't touch the screen at all.
    private fun mustChangeScreen(subtask: String): Boolean =
        CLICK_RE.find(subtask) != null ||
            FIRST_RESULT_RE.find(subtask) != null ||
            OPEN_APP_RE.find(subtask) != null ||
            ENTER_RE.find(subtask) != null

    // Long enough for a screen transition to have started, short enough
    // not to be felt between steps.
    private const val SETTLE_MS = 700L

    /** Mirrors android_agent.py's _resolve_tap: try the current app's
     * KNOWN_ACTIONS exact label first, then ACTION_SYNONYMS fuzzy
     * expansion, then a raw text match (for contact names etc). */
    private suspend fun resolveTap(service: CommandAccessibilityService, target: String): ActionResult {
        val targetL = target.lowercase()
        val pkg = service.currentPackage()
        val context = service.applicationContext

        // Something we worked out for this app before — free and instant.
        LearnedActions.get(context, pkg, target)?.let { learned ->
            val result = service.tapExact(learned).takeIf { it.ok } ?: service.tapText(learned)
            if (result.ok) return result
            // The app moved or renamed it; drop the stale mapping and
            // re-derive below rather than failing on old knowledge.
            Log.d(TAG, "learned label '$learned' no longer works — forgetting it")
            LearnedActions.forget(context, pkg, target)
        }

        KNOWN_ACTIONS[pkg]?.forEach { (actionName, labels) ->
            if (actionName in targetL) {
                for (label in labels) {
                    val result = service.tapExact(label)
                    if (result.ok) return result
                }
            }
        }

        for (synonyms in ACTION_SYNONYMS.values) {
            if (synonyms.none { targetL.contains(it) }) continue
            for (synonym in synonyms) {
                val result = service.tapExact(synonym)
                if (result.ok) return result
            }
            for (synonym in synonyms) {
                val result = service.tapText(synonym)
                if (result.ok) return result
            }
        }

        val direct = service.tapText(target)
        if (direct.ok) return direct

        return resolveTapFromScreen(service, target)
    }

    /** Last resort, and the thing that makes unknown apps work at all: show
     * a model what's actually on screen and let it pick the control.
     *
     * Nothing here is app-specific — no stored function, no hardcoded
     * label. Whatever gets chosen is then remembered for that app, so this
     * costs one Groq call the first time and nothing afterwards. */
    private suspend fun resolveTapFromScreen(
        service: CommandAccessibilityService,
        target: String,
    ): ActionResult {
        val elements = service.interactiveElements()
        if (elements.isEmpty()) {
            // Nothing readable in the tree at all — a custom-drawn UI. Only
            // pixels are left, so hand it to the vision model.
            Log.d(TAG, "no readable elements — trying vision fallback for '$target'")
            return resolveTapFromPixels(service, target)
        }

        Log.d(TAG, "asking groq to pick for '$target' among: ${elements.map { it.label.take(30) }}")
        val index = GroqClient.chooseElement(target, elements.map { it.label })
            ?: return ActionResult(false, "no element found matching '$target'")

        val chosen = elements[index]
        // Read the package before tapping — the tap usually navigates, and
        // the mapping belongs to the app we chose it in, not the next one.
        val pkg = service.currentPackage()
        val result = service.click(chosen.node)
        if (!result.ok) return result

        LearnedActions.remember(service.applicationContext, pkg, target, chosen.label)
        return ActionResult(true, "clicked '${chosen.label}' (chosen from screen)")
    }

    /** Vision fallback: screenshot -> OmniParser -> tap by coordinate.
     *
     * Reached only when the accessibility tree is empty, which is the one
     * situation where none of the cheaper approaches can work at all. The
     * result isn't cached like the tree-based path — coordinates are only
     * valid for the exact layout they were found in, so a remembered
     * position would be wrong the moment anything moves. */
    private suspend fun resolveTapFromPixels(
        service: CommandAccessibilityService,
        target: String,
    ): ActionResult {
        if (!VlmFallback.isConfigured()) {
            return ActionResult(false, "no element found matching '$target'")
        }

        // Said out loud regardless of the narration toggle: this path is
        // slow (a round trip to a hosted vision model) and costs real
        // money, so it shouldn't happen invisibly.
        ExecutionStatus.stepStarted("Looking at the screen with the vision model", 1)
        TtsHelper.speak(service.applicationContext, "I can't read this screen, so I'm looking at it instead.")

        val png = service.captureScreenshotPng()
            ?: return ActionResult(false, "couldn't capture the screen for '$target'")

        val (w, h) = service.screenSize()
        val elements = VlmFallback.detectElements(png, w, h)
        if (elements.isEmpty()) {
            return ActionResult(false, "nothing recognisable on screen for '$target'")
        }

        val index = GroqClient.chooseElement(target, elements.map { it.label })
            ?: return ActionResult(false, "no visible control matches '$target'")

        val chosen = elements[index]
        Log.d(TAG, "vision fallback tapping '${chosen.label}' at (${chosen.x}, ${chosen.y})")
        val result = service.tapAt(chosen.x, chosen.y)
        return if (result.ok) ActionResult(true, "tapped '${chosen.label}' (seen on screen)") else result
    }

    /** True if the target names a UI action ("call", "send") rather than a
     * person/thing. Action words resolve exactly via KNOWN_ACTIONS, so
     * they should never trigger the "which one did you mean" dialogue —
     * only ambiguous names should. */
    private fun isActionWord(service: CommandAccessibilityService, target: String): Boolean {
        val t = target.lowercase().trim()
        if (KNOWN_ACTIONS[service.currentPackage()]?.keys?.any { it == t } == true) return true
        return ACTION_SYNONYMS.values.any { synonyms -> synonyms.any { it == t } }
    }

    /** Maps a spoken reply to one of the offered options — "the second one",
     * "number 2", "last", or just saying the name back. */
    private fun pickIndexFromReply(reply: String, labels: List<String>): Int? {
        val r = despell(reply).lowercase().trim()

        ORDINAL_WORDS.forEachIndexed { i, word ->
            if (Regex("\\b$word\\b").containsMatchIn(r)) return i.takeIf { it in labels.indices }
        }
        if (Regex("\\blast\\b").containsMatchIn(r)) return labels.lastIndex.takeIf { it >= 0 }
        Regex("\\b(\\d+)\\b").find(r)?.let { m ->
            val index = m.groupValues[1].toInt() - 1
            return index.takeIf { it in labels.indices }
        }

        val rNorm = normalize(r)
        if (rNorm.isEmpty()) return null
        labels.indexOfFirst { normalize(it).contains(rNorm) }.takeIf { it >= 0 }?.let { return it }

        // Only treat the reply as "they said the name back" when it's short
        // enough to actually be a name. A whole sentence that happens to
        // contain a contact's word ("open apple music" vs a contact named
        // Apple) must not count as picking that contact.
        if (rNorm.split(" ").size > 4) return null
        return labels.indexOfFirst { rNorm.contains(normalize(it)) }.takeIf { it >= 0 }
    }

    /** A reply that isn't picking an option: either dropping the task, or
     * replacing it with a new one. */
    private fun abortFromReply(reply: String): PlanAborted? {
        val r = reply.lowercase().trim()
        if (CANCEL_PHRASES.any { it in r }) return PlanAborted(null)
        val looksLikeCommand = COMMAND_VERBS.any { Regex("\\b$it\\b").containsMatchIn(r) }
        return if (looksLikeCommand) PlanAborted(reply) else null
    }

    /** Speaks a numbered list and returns the index the user chose. */
    private suspend fun askToChoose(
        prompt: String,
        labels: List<String>,
        askUser: suspend (String) -> String?,
    ): Int? {
        val spokenList = labels.mapIndexed { i, label -> "${i + 1}, $label" }.joinToString("; ")
        ExecutionStatus.stepStarted("Asking which of ${labels.size} matches you meant", 1)
        val reply = askUser("$prompt $spokenList. Which one?") ?: return null

        val index = pickIndexFromReply(reply, labels)
        Log.d(TAG, "choice reply='$reply' -> ${index?.let { labels[it] } ?: "no match"}")
        if (index != null) return index

        // Not an answer at all — they've moved on. Abandon this plan rather
        // than pressing ahead with a task they just walked away from.
        abortFromReply(reply)?.let { abort ->
            Log.d(TAG, "abandoning plan: newCommand=${abort.newCommand}")
            throw abort
        }
        return null
    }

    /** Corrects a misheard name against the real contact list BEFORE it
     * gets typed into a search box — searching for "prithvi srdg" finds
     * nothing, whereas the user's actual contact is "Prudvi Sr Digi".
     * When several contacts are equally plausible, asks instead of
     * guessing. Falls through to the raw spoken text if contacts aren't
     * readable or nothing matches, so this can only help, never block. */
    private suspend fun resolveContactName(
        service: CommandAccessibilityService,
        spoken: String,
        askUser: suspend (String) -> String?,
    ): String {
        // Only in apps where searching means "find a person" — otherwise a
        // YouTube search for "python tutorials" could get snapped to some
        // vaguely similar contact name.
        if (service.currentPackage() !in PEOPLE_SEARCH_PACKAGES) return spoken

        val context = service.applicationContext
        if (!ContactsRepository.hasPermission(context)) return spoken

        ContactsRepository.bestMatch(context, spoken)?.let { confident ->
            if (!confident.equals(spoken, ignoreCase = true)) {
                Log.d(TAG, "contact match: '$spoken' -> '$confident'")
            }
            return confident
        }

        val matches = ContactsRepository.match(context, spoken)
        if (matches.size > 1) {
            Log.d(TAG, "ambiguous contact '$spoken' -> ${matches.map { it.name }}")
            val names = matches.map { it.name }
            val index = askToChoose("I found ${names.size} contacts.", names, askUser)
            if (index != null) return names[index]
        }
        return matches.firstOrNull()?.name ?: spoken
    }

    /** Reads the matches out loud and waits for the user to choose, instead
     * of guessing between several people with similar names. */
    private suspend fun askWhichOne(
        candidates: List<Candidate>,
        askUser: suspend (String) -> String?,
    ): Candidate? {
        val index = askToChoose(
            "I found ${candidates.size} matches.",
            candidates.map { it.label },
            askUser,
        )
        return index?.let { candidates[it] }
    }

    /** Recovers from being on the wrong screen before a search — e.g. the
     * user was already inside a chat when a new command needs the chat
     * LIST's search box, which doesn't exist inside an open chat. Backs
     * out a few times until a "search" element is actually on screen,
     * rather than assuming the plan's fixed step order matches reality. */
    private fun hasSearchEntry(service: CommandAccessibilityService): Boolean =
        service.findElement("search", excludeLabels = NON_TEXT_SEARCH_CONTROLS) != null

    private suspend fun ensureSearchable(service: CommandAccessibilityService): ActionResult {
        repeat(3) {
            if (hasSearchEntry(service)) return ActionResult(true, "on searchable screen")
            val back = service.pressBack()
            if (!back.ok) return back
            delay(700)
        }
        return if (hasSearchEntry(service)) ActionResult(true, "reached searchable screen")
        else ActionResult(false, "couldn't reach a searchable screen after backing out")
    }

    /** Groq-authored messages to the user (clarification, "can't do that",
     * confirming an ambiguous match) — always spoken regardless of the
     * verbose-narration toggle, since this is the assistant deliberately
     * talking, not routine step logging. */
    private suspend fun say(text: String): ActionResult {
        val context = CommandAccessibilityService.instance?.applicationContext
        if (context == null) {
            Log.e(TAG, "can't speak '$text' — accessibility service not connected")
            return ActionResult(false, "accessibility service not connected")
        }
        TtsHelper.speak(context, text)
        return ActionResult(true, "said: $text")
    }

    /** Human-readable narration for verbose mode — "Open whatsapp" ->
     * "Opening whatsapp", "Click <call synonym>" -> "Calling <name>", etc.
     * Falls back to the raw subtask text for anything unrecognized. */
    private fun narrationFor(subtask: String, service: CommandAccessibilityService): String {
        BACK_RE.find(subtask)?.let { return "Going back" }
        LOCK_RE.find(subtask)?.let { return "Locking the phone" }
        UNLOCK_RE.find(subtask)?.let { return "Unlocking the phone" }
        LAPTOP_CODE_RE.find(subtask)?.let { return "Opening VS Code" }
        LAPTOP_PING_RE.find(subtask)?.let { return "Checking your laptop" }
        LAPTOP_JOB_RE.find(subtask)?.let { return "Checking on that job" }
        LAPTOP_JOBS_RE.find(subtask)?.let { return "Listing the jobs" }
        LAPTOP_TASKS_RE.find(subtask)?.let { return "Checking what your laptop can run" }
        LAPTOP_OPEN_RE.find(subtask)?.let { return "Opening that on your laptop" }
        LAPTOP_TASK_RE.find(subtask)?.let { return "Running that on your laptop" }
        LAPTOP_MKDIR_RE.find(subtask)?.let { return "Creating that folder" }
        LAPTOP_MKFILE_RE.find(subtask)?.let { return "Creating that file" }
        LAPTOP_LS_RE.find(subtask)?.let { return "Looking in that folder" }
        LAPTOP_CODEX_RE.find(subtask)?.let { return "Asking Codex on your laptop" }
        LAPTOP_CLAUDE_RE.find(subtask)?.let { return "Asking Claude Code on your laptop" }
        LAPTOP_GH_RE.find(subtask)?.let { m -> return "Running gh ${m.groupValues[1].trim()}" }
        LAPTOP_GIT_RE.find(subtask)?.let { m -> return "Running git ${m.groupValues[1].trim()}" }
        LAPTOP_STATUS_RE.find(subtask)?.let { return "Checking git on your laptop" }
        MEETING_RE.find(subtask)?.let { return "Setting up the meeting" }
        DRAFT_MAIL_RE.find(subtask)?.let { return "Drafting that email" }
        READ_MAIL_RE.find(subtask)?.let { return "Checking your mail" }
        SCHEDULE_RE.find(subtask)?.let { return "Scheduling that" }
        LIST_TASKS_RE.find(subtask)?.let { return "Checking your schedule" }
        CANCEL_TASK_RE.find(subtask)?.let { return "Cancelling that" }
        ALARM_RE.find(subtask)?.let { return "Setting an alarm" }
        TIMER_RE.find(subtask)?.let { return "Setting a timer" }
        EVENT_RE.find(subtask)?.let { return "Adding a calendar event" }
        SMS_RE.find(subtask)?.let { return "Getting a text ready" }
        ANSWER_RE.find(subtask)?.let { return "Let me check" }
        READ_SCREEN_RE.find(subtask)?.let { return "Reading the screen" }
        NOTIFICATIONS_RE.find(subtask)?.let { return "Checking your notifications" }
        TOGGLE_RE.find(subtask)?.let { m ->
            return "Turning ${m.groupValues[1]} ${m.groupValues[2].trim()}"
        }
        OPEN_APP_RE.find(subtask)?.let { return "Opening ${it.groupValues[1]}" }
        SEARCH_RE.find(subtask)?.let { return "Searching for ${it.groupValues[1]}" }
        FIRST_RESULT_RE.find(subtask)?.let { return "Playing the first result" }
        TYPE_RE.find(subtask)?.let { return "Typing into ${it.groupValues[2].trim()}" }
        CLICK_RE.find(subtask)?.let { m ->
            val target = m.groupValues[1].trim()
            val targetL = target.lowercase()
            val pkg = service.currentPackage()
            KNOWN_ACTIONS[pkg]?.keys?.firstOrNull { it in targetL }?.let { action ->
                return when (action) {
                    "call" -> "Calling $target"
                    "video call" -> "Video calling $target"
                    "send" -> "Sending"
                    else -> "Clicking $target"
                }
            }
            return "Clicking $target"
        }
        return subtask
    }

    /** Says something and files it in session memory.
     *
     * Speaking without remembering is what made "open X and post about it"
     * impossible: the cricket news existed only for the two seconds it was
     * being read out. Anything Jarvis tells the user is a thing they can
     * refer back to, so it has to outlive the sentence. */
    private suspend fun speakAndRemember(
        context: android.content.Context,
        question: String,
        answer: String,
    ) {
        SessionMemory.active?.rememberAnswer(question, answer)
        TtsHelper.speak(context, answer)
    }

    /** Describes the current screen well enough to re-plan against.
     *
     * Reads the accessibility tree first because it's free and exact. When
     * the tree comes back nearly empty the screen isn't empty — it's just
     * unreadable this way, which is precisely when looking at the pixels
     * earns its cost. */
    private suspend fun screenContextForRecovery(
        service: CommandAccessibilityService,
    ): String {
        val elements = service.interactiveElements(limit = 25)
        val sb = StringBuilder("Current app: ${service.currentPackage()}\n")

        if (elements.size >= MIN_READABLE_ELEMENTS || !VlmFallback.isConfigured()) {
            if (elements.isNotEmpty()) {
                sb.append("Controls on screen: ")
                sb.append(elements.joinToString(", ") { "\"${it.label.take(40)}\"" })
                sb.append('\n')
            }
        } else {
            // Said out loud regardless of the narration toggle: this is slow
            // and costs real money, so it shouldn't happen invisibly.
            Log.d(TAG, "tree has only ${elements.size} controls — looking at the screen instead")
            ExecutionStatus.stepStarted("Looking at the screen with the vision model", 1)
            TtsHelper.speak(
                service.applicationContext,
                "I can't read this screen, so I'm looking at it instead."
            )
            val png = service.captureScreenshotPng()
            val (w, h) = service.screenSize()
            val seen = if (png != null) VlmFallback.detectElements(png, w, h) else emptyList()
            if (seen.isNotEmpty()) {
                sb.append("Controls visible on screen (seen by the vision model): ")
                sb.append(seen.joinToString(", ") { "\"${it.label.take(40)}\"" })
                sb.append('\n')
            }
        }

        val text = service.screenText(800)
        if (text.isNotBlank()) sb.append("Text on screen:\n").append(text)

        // Free context, and the most valuable kind: what has already been
        // ruled out here. Without it every recovery re-proposes the thing
        // that just failed.
        val notes = FailedActions.notesFor(service.applicationContext, service.currentPackage())
        if (notes.isNotBlank()) sb.append('\n').append(notes)

        return sb.toString()
    }

    /** Answers a question out loud, escalating only as far as it has to.
     *
     * Three tiers, and the order is the whole point of this being an
     * assistant rather than a search box:
     *  1. The phone already knows it (clock, date, battery) - free, instant
     *     and exact. An LLM asked the time would answer confidently and
     *     wrongly, having no clock.
     *  2. The model knows it (stable facts, maths, explanations) - no app
     *     opened, no screen touched.
     *  3. Nobody knows it without looking (weather, news, scores) - go to
     *     the web and read the answer off the results page. The model is
     *     told to refuse rather than guess at this tier, which is what
     *     triggers the escalation instead of a confident stale answer.
     */
    private suspend fun answerQuestion(
        service: CommandAccessibilityService,
        question: String,
    ): ActionResult {
        val context = service.applicationContext

        DeviceInfo.answer(context, question)?.let { local ->
            Log.d(TAG, "answered locally: $local")
            speakAndRemember(context, question, local)
            return ActionResult(true, "answered: $local")
        }

        GroqClient.answer(question)?.let { known ->
            speakAndRemember(context, question, known)
            return ActionResult(true, "answered: $known")
        }

        Log.d(TAG, "needs live data - looking up '$question' on the web")
        TtsHelper.speak(context, "Let me look that up.")
        val searched = service.openWebSearch(question)
        if (!searched.ok) return searched
        return answerFromScreen(service, question)
    }

    /** Reads what's on screen and answers `question` from it. */
    private suspend fun answerFromScreen(
        service: CommandAccessibilityService,
        question: String,
    ): ActionResult {
        val context = service.applicationContext
        val text = service.screenText()
        if (text.isBlank()) return ActionResult(false, "nothing readable on screen")
        Log.d(TAG, "reading screen (${text.length} chars) to answer '$question'")

        val answer = GroqClient.answerFromScreen(question, text)
            ?: return ActionResult(false, "couldn't work out an answer from the screen")
        speakAndRemember(context, question, answer)
        return ActionResult(true, "answered from screen: $answer")
    }

    /** Switches a phone feature on or off.
     *
     * Order matters here and isn't arbitrary:
     *  1. A direct API where one still exists (torch only).
     *  2. The feature's own Settings page. An ordinary window, an ordinary
     *     master Switch that reports isChecked honestly — so the state can
     *     be checked before touching it and verified after.
     *  3. The Quick Settings shade, read out of the SystemUI window rather
     *     than rootInActiveWindow, which points at the app underneath.
     *
     * The state check before acting isn't politeness. Both a tile and a
     * switch are TOGGLES: "turn on Bluetooth" when it's already on turns it
     * OFF, the exact opposite of the request.
     */
    private suspend fun setFeature(
        service: CommandAccessibilityService,
        featureName: String,
        on: Boolean,
    ): ActionResult {
        val context = service.applicationContext
        val feature = SystemToggles.resolve(featureName)
            ?: return ActionResult(false, "I don't know how to switch '$featureName'")
        val word = if (on) "on" else "off"

        if (SystemToggles.currentState(context, feature) == on) {
            TtsHelper.speak(context, "${feature.id.replaceFirstChar { it.uppercase() }} is already $word.")
            return ActionResult(true, "${feature.id} already $word")
        }

        if (feature.id == "torch") {
            return if (SystemToggles.setTorch(context, on)) ActionResult(true, "torch $word")
            else ActionResult(false, "couldn't switch the torch $word")
        }

        SystemToggles.settingsAction(feature)?.let { action ->
            val viaSettings = toggleViaSettingsPage(service, feature, action, on, word)
            if (viaSettings.ok) return viaSettings
            Log.d(TAG, "settings-page route failed (${viaSettings.message}) — trying quick settings")
        }

        return toggleViaQuickSettings(service, feature, on, word)
    }

    private suspend fun toggleViaSettingsPage(
        service: CommandAccessibilityService,
        feature: Feature,
        action: String,
        on: Boolean,
        word: String,
    ): ActionResult {
        val context = service.applicationContext
        val opened = service.openSettingsPage(action)
        if (!opened.ok) return opened
        delay(900)

        val master = service.findMasterSwitch()
            ?: return ActionResult(false, "no master switch on the ${feature.id} settings page")

        if (master.isChecked == on) {
            service.pressBack()
            return ActionResult(true, "${feature.id} already $word")
        }

        val clicked = service.click(master)
        if (!clicked.ok) return clicked
        delay(1200)
        service.pressBack()

        return when (SystemToggles.currentState(context, feature)) {
            on -> ActionResult(true, "${feature.id} turned $word")
            null -> ActionResult(true, "switched ${feature.id} $word")
            else -> ActionResult(false, "${feature.id} didn't switch $word")
        }
    }

    private suspend fun toggleViaQuickSettings(
        service: CommandAccessibilityService,
        feature: Feature,
        on: Boolean,
        word: String,
    ): ActionResult {
        val context = service.applicationContext
        if (!service.openQuickSettings()) {
            return ActionResult(false, "couldn't open quick settings")
        }
        delay(1500)

        val tile = service.findTile(feature.tileLabels)
        if (tile == null) {
            // Dump the SystemUI window specifically — dumping the active
            // window here just shows the app sitting behind the shade,
            // which is exactly the mistake this whole path had before.
            Log.d(TAG, "no ${feature.id} tile; dumping the SystemUI window")
            service.dumpTreeForDebug(service.systemUiRoot()).lines().forEach { Log.d(TAG, it) }
            service.pressBack()
            return ActionResult(false, "couldn't find a ${feature.id} tile in quick settings")
        }

        // Second state check, from the tile itself — covers features Android
        // gives us no reader for, where this is the only way to avoid
        // toggling the wrong direction.
        if (service.tileState(tile) == on) {
            service.pressBack()
            TtsHelper.speak(context, "${tile.label} is already $word.")
            return ActionResult(true, "${feature.id} already $word (per tile)")
        }

        val clicked = service.click(tile.node)
        delay(900)
        service.pressBack()
        if (!clicked.ok) return clicked

        return when (SystemToggles.currentState(context, feature)) {
            on -> ActionResult(true, "${feature.id} turned $word")
            null -> ActionResult(true, "tapped the ${tile.label} tile")
            else -> ActionResult(false, "${feature.id} didn't switch $word")
        }
    }

    /** Sets an alarm, timer or calendar event.
     *
     * The time phrase is resolved against the phone's real clock rather
     * than parsed here or guessed by the planner — "quarter past six
     * tomorrow" is a language problem, but "what date is tomorrow" is a
     * clock problem, and the model has no clock. */
    private suspend fun schedule(
        service: CommandAccessibilityService,
        kind: String,
        phrase: String,
        subject: String?,
    ): ActionResult {
        val context = service.applicationContext
        val spec = GroqClient.resolveTime(phrase)
        Log.d(TAG, "resolved '$phrase' -> $spec")

        if (spec.kind == WhenKind.UNKNOWN) {
            TtsHelper.speak(context, "Sorry, I couldn't work out what time you meant.")
            return ActionResult(false, "couldn't understand the time '$phrase'")
        }

        val result = when (kind) {
            "alarm" -> Scheduler.setAlarm(context, spec, subject)
            "timer" -> Scheduler.setTimer(context, spec, subject)
            "event" -> Scheduler.addEvent(context, subject.orEmpty(), spec)
            else -> ActionResult(false, "unknown schedule type")
        }

        // Said back with the resolved time, not the words they used: that's
        // the only way they can catch a misheard "seven" that became 7pm.
        if (result.ok) {
            TtsHelper.speak(
                context,
                when (kind) {
                    "alarm" -> "Alarm set for ${spec.spoken()}."
                    "timer" -> "Timer started for ${spec.spoken()}."
                    else -> "I've put ${subject.orEmpty()} in your calendar for ${spec.spoken()}."
                }
            )
        }
        return result
    }

    /** Turns a spoken name into an email address, asking if it's unclear. */
    private suspend fun resolveEmail(
        context: android.content.Context,
        spoken: String,
        askUser: suspend (String) -> String?,
    ): String? {
        // Already an address — they spelled it out or it came from a screen.
        if (spoken.contains("@")) return spoken.replace(" ", "")

        val matches = ContactsRepository.match(context, despell(spoken))
        val name = when {
            matches.isEmpty() -> return null
            matches.size == 1 -> matches.first().name
            else -> askToChoose("I found ${matches.size} contacts.", matches.map { it.name }, askUser)
                ?.let { matches[it].name } ?: return null
        }
        return ContactsRepository.emailFor(context, name)
    }

    /** Opens a pre-filled mail draft. Stops short of sending — see Mail. */
    private suspend fun draftEmail(
        service: CommandAccessibilityService,
        recipient: String,
        subject: String?,
        body: String?,
        askUser: suspend (String) -> String?,
    ): ActionResult {
        val context = service.applicationContext
        val address = resolveEmail(context, recipient, askUser)
        if (address == null) {
            TtsHelper.speak(context, "I couldn't find an email address for $recipient.")
            return ActionResult(false, "no email address for '$recipient'")
        }

        val result = Mail.draft(context, address, subject, body)
        if (result.ok) {
            TtsHelper.speak(
                context,
                "I've drafted that to $recipient. Have a read and send it when you're happy."
            )
        }
        return result
    }

    /** Reads the inbox out loud.
     *
     * Unlike composing, there's no intent for this — reading mail means
     * actually looking at Gmail. So: open it, let it settle, and answer
     * from what's on screen, which is the same machinery that reads a
     * search results page. */
    private suspend fun readEmails(
        service: CommandAccessibilityService,
        fromPerson: String?,
    ): ActionResult {
        val context = service.applicationContext
        val gmail = resolveAppPackage("gmail")
            ?: return ActionResult(false, "Gmail isn't installed")

        if (service.currentPackage() != gmail) {
            val opened = service.openApp(gmail)
            if (!opened.ok) return opened
            delay(2500)
        }

        if (!fromPerson.isNullOrBlank()) {
            val ensured = ensureSearchable(service)
            if (ensured.ok) {
                service.typeInto("search", fromPerson)
                service.submitTextInput()
                delay(2000)
            }
        }

        val question = if (fromPerson.isNullOrBlank()) {
            "What emails are in this inbox? Give me who each one is from and what it's about."
        } else {
            "What emails are here from $fromPerson, and what do they say?"
        }
        return answerFromScreen(service, question)
    }

    /** Sets up a meeting in the calendar, with people invited. */
    private suspend fun scheduleMeeting(
        service: CommandAccessibilityService,
        title: String,
        whenPhrase: String,
        attendees: String?,
        askUser: suspend (String) -> String?,
    ): ActionResult {
        val context = service.applicationContext
        val spec = GroqClient.resolveTime(whenPhrase)
        if (spec.kind == WhenKind.UNKNOWN) {
            TtsHelper.speak(context, "Sorry, I couldn't work out when you meant.")
            return ActionResult(false, "couldn't understand the time '$whenPhrase'")
        }

        // A name we can't find an address for is worth saying, not silently
        // dropping — an invitation nobody received looks identical to one
        // that was never sent.
        val wanted = attendees.orEmpty().split(",", " and ")
            .map { it.trim() }.filter { it.isNotBlank() }
        val addresses = mutableListOf<String>()
        val missing = mutableListOf<String>()
        for (person in wanted) {
            val address = resolveEmail(context, person, askUser)
            if (address != null) addresses.add(address) else missing.add(person)
        }

        val result = Scheduler.addMeeting(context, title, spec, addresses)
        if (result.ok) {
            val missingNote = if (missing.isEmpty()) ""
            else " I couldn't find an address for ${missing.joinToString(" or ")}, " +
                "so you'll need to add them."
            TtsHelper.speak(
                context,
                "I've set up $title for ${spec.spoken()}." +
                    " Add a Meet link if you want one, then save it.$missingNote"
            )
        }
        return result
    }

    /** The folder a laptop step should act in: the one named, or the one
     * already being worked in.
     *
     * "Open folder X" then "create a file" is one thought in two sentences.
     * Carrying the folder forward is what makes the second sentence mean
     * what the user obviously intends, instead of dropping the file into
     * whatever the laptop defaults to. */
    private fun laptopFolder(named: String?): String? =
        named?.takeIf { it.isNotBlank() } ?: SessionMemory.active?.lastLaptopFolder

    /** Runs something on the laptop and reports back.
     *
     * Output is spoken, so it gets summarised when it's long — a build log
     * read aloud line by line is useless. The summary reuses the existing
     * read-the-screen prompt rather than adding another one, since a
     * console dump and a screen dump are the same problem: find the answer
     * in a wall of text. */
    private suspend fun runOnLaptop(
        service: CommandAccessibilityService,
        op: String,
        params: Map<String, Any?>,
        whatItWas: String,
    ): ActionResult {
        val context = service.applicationContext
        if (!LaptopAgent.isConfigured(context)) {
            TtsHelper.speak(
                context,
                "No laptop is paired yet. Open the Jarvis app and add one — " +
                    "it'll find laptops on your wifi."
            )
            return ActionResult(false, "no laptop paired")
        }

        ExecutionStatus.stepStarted("Asking your laptop to $whatItWas", 1)
        val reply = LaptopAgent.call(context, op, params)
        Log.d(TAG, "laptop $op -> ok=${reply.ok} output=${reply.output.take(200)}")

        val spoken = when {
            reply.output.isBlank() -> if (reply.ok) "Done." else "That didn't work."
            reply.output.length <= 220 -> reply.output
            else -> GroqClient.answerFromScreen(
                "What happened when I tried to $whatItWas? Summarise it in a sentence or two.",
                reply.output,
            ) ?: reply.output.take(220)
        }
        TtsHelper.speak(context, spoken)
        return ActionResult(reply.ok, if (reply.ok) "laptop: $spoken" else reply.output)
    }

    /** Books a command to run later, under Jarvis's own alarm.
     *
     * Different from Set alarm: that hands a wake-up to the clock app and
     * forgets it. This keeps the command, wakes the phone at the right
     * moment, and runs it. */
    private suspend fun scheduleTask(
        service: CommandAccessibilityService,
        whenPhrase: String,
        command: String,
    ): ActionResult {
        val context = service.applicationContext
        val spec = GroqClient.resolveTime(whenPhrase)
        Log.d(TAG, "scheduling '$command' for '$whenPhrase' -> $spec")

        val triggerAt = when (spec.kind) {
            WhenKind.CLOCK -> Scheduler.nextOccurrenceOf(spec.hour, spec.minute)
            WhenKind.DATETIME -> spec.epochMillis
            WhenKind.DURATION -> System.currentTimeMillis() + spec.seconds * 1000L
            WhenKind.UNKNOWN -> {
                TtsHelper.speak(context, "Sorry, I couldn't work out when you meant.")
                return ActionResult(false, "couldn't understand the time '$whenPhrase'")
            }
        }
        if (triggerAt <= System.currentTimeMillis()) {
            TtsHelper.speak(context, "That time has already passed.")
            return ActionResult(false, "'$whenPhrase' resolved to a time in the past")
        }

        val task = ScheduledTask(
            id = TaskStore.nextId(context),
            command = command,
            triggerAtMillis = triggerAt,
            daysOfWeek = spec.daysOfWeek,
        )
        TaskStore.add(context, task)
        TaskScheduler.schedule(context, task)

        // Said plainly rather than buried: without the permission the alarm
        // still fires, but Android may hold it back under doze, and a user
        // who thinks a text went out at 8pm sharp deserves to know it might
        // not have.
        val caveat = if (TaskScheduler.canScheduleExact(context)) ""
        else " I can't set exact alarms yet, so it might run a few minutes late — " +
            "you can fix that under Alarms and reminders in the Jarvis app settings."

        TtsHelper.speak(context, "Right, I'll ${task.spoken()}.$caveat")
        return ActionResult(true, "scheduled: ${task.spoken()}")
    }

    private suspend fun listScheduledTasks(service: CommandAccessibilityService): ActionResult {
        val context = service.applicationContext
        val tasks = TaskStore.pending(context).sortedBy { it.triggerAtMillis }
        if (tasks.isEmpty()) {
            TtsHelper.speak(context, "You've nothing scheduled.")
            return ActionResult(true, "nothing scheduled")
        }
        val spoken = tasks.joinToString(". ") { it.spoken() }
        TtsHelper.speak(
            context,
            "You've got ${tasks.size} thing${if (tasks.size == 1) "" else "s"} scheduled. $spoken"
        )
        return ActionResult(true, "listed ${tasks.size} scheduled tasks")
    }

    private suspend fun cancelScheduledTask(
        service: CommandAccessibilityService,
        description: String,
        askUser: suspend (String) -> String?,
    ): ActionResult {
        val context = service.applicationContext
        val tasks = TaskStore.pending(context)
        if (tasks.isEmpty()) {
            TtsHelper.speak(context, "You've nothing scheduled to cancel.")
            return ActionResult(true, "nothing to cancel")
        }

        // Matched against the task's own wording, fuzzily — the user will
        // describe it from memory, not quote it back.
        val query = normalize(description)
        val scored = tasks
            .map { it to fuzzyScore(query, normalize(it.command)) }
            .sortedByDescending { it.second }
        val plausible = scored.filter { it.second >= FUZZY_MATCH_THRESHOLD }.map { it.first }

        val target = when {
            plausible.size == 1 -> plausible.first()
            plausible.size > 1 ->
                askToChoose("I've got ${plausible.size} that match.", plausible.map { it.spoken() }, askUser)
                    ?.let { plausible[it] }
            else -> null
        } ?: run {
            TtsHelper.speak(context, "I couldn't find a scheduled task matching that.")
            return ActionResult(false, "no scheduled task matching '$description'")
        }

        TaskScheduler.cancel(context, target)
        TtsHelper.speak(context, "Cancelled ${target.command}.")
        return ActionResult(true, "cancelled: ${target.spoken()}")
    }

    /** Sends a text message, after reading it back and waiting for a yes.
     *
     * The confirmation is not optional and not a setting. This sends to a
     * real person's phone with no UI in the way and no undo, off the back
     * of a speech-to-text transcript that mangles names for a living —
     * "send sms to mum" landing on the wrong contact is a one-way mistake.
     * Silence, a no, or anything ambiguous means don't send. */
    private suspend fun sendSms(
        service: CommandAccessibilityService,
        message: String,
        recipient: String,
        askUser: suspend (String) -> String?,
    ): ActionResult {
        val context = service.applicationContext

        if (!SmsSender.hasPermission(context)) {
            TtsHelper.speak(
                context,
                "I need permission to send texts. You can turn it on in the Jarvis app."
            )
            return ActionResult(false, "SEND_SMS not granted")
        }

        // Snap the spoken name to a real contact before going anywhere near
        // a number.
        val matches = ContactsRepository.match(context, despell(recipient))
        val name = when {
            matches.isEmpty() -> null
            matches.size == 1 -> matches.first().name
            else -> askToChoose("I found ${matches.size} contacts.", matches.map { it.name }, askUser)
                ?.let { matches[it].name }
        } ?: run {
            TtsHelper.speak(context, "I couldn't find $recipient in your contacts.")
            return ActionResult(false, "no contact matching '$recipient'")
        }

        val number = ContactsRepository.phoneFor(context, name)
            ?: return ActionResult(false, "no phone number saved for $name")

        val reply = askUser("I'll text $name: $message. Shall I send it?")
        val said = reply?.lowercase()?.trim().orEmpty()
        if (said.isBlank() || CONFIRM_PHRASES.none { said == it || said.startsWith(it) }) {
            Log.d(TAG, "send not confirmed (heard '$said') — not sending")
            TtsHelper.speak(context, "Okay, I won't send it.")
            return ActionResult(true, "not sent — you didn't confirm")
        }

        val result = SmsSender.send(context, number, message)
        if (result.ok) TtsHelper.speak(context, "Sent.")
        return result
    }

    /** Reads out what's waiting in the notification shade. */
    private suspend fun readNotifications(
        service: CommandAccessibilityService,
        appName: String?,
    ): ActionResult {
        val context = service.applicationContext

        if (!JarvisNotificationListener.isEnabled(context)) {
            TtsHelper.speak(
                context,
                "I need notification access before I can read those. " +
                    "It's in settings, under notification access."
            )
            return ActionResult(false, "notification access not granted")
        }
        val listener = JarvisNotificationListener.instance
            ?: return ActionResult(false, "notification listener not connected yet")

        val pkg = appName?.let {
            resolveAppPackage(it) ?: AppSearch.findPackage(context, it)
        }
        if (appName != null && pkg == null) {
            return ActionResult(false, "no app matching '$appName' found on this device")
        }

        val items = listener.unread(context, pkg)
        Log.d(TAG, "unread notifications: ${items.size} (filter=${pkg ?: "none"})")
        if (items.isEmpty()) {
            val where = if (appName != null) " from $appName" else ""
            TtsHelper.speak(context, "Nothing new$where.")
            return ActionResult(true, "no unread notifications")
        }

        // Capped: reading thirty notifications aloud helps nobody, and the
        // whole list would otherwise go into a prompt.
        val rendered = items.take(12).joinToString("\n") { item ->
            "${item.appLabel}: ${item.title} - ${item.body}".trim()
        }
        val summary = GroqClient.summarizeNotifications(rendered)
            // Reading them raw beats failing: the information is already in
            // hand, only the polish is missing.
            ?: items.take(5).joinToString(". ") { "${it.appLabel}, ${it.title}" }

        speakAndRemember(context, "my notifications", summary)
        return ActionResult(true, "read ${items.size} notifications")
    }

    /** Executes one subtask string (desktop planner.py's action vocabulary,
     * plus "Say '<message>'" for the assistant to talk to the user) against
     * the accessibility service. askUser lets a step hold a short spoken
     * exchange mid-plan (e.g. "which of these three people did you mean?")
     * rather than guessing. Returns false to stop the plan. */
    suspend fun execute(
        subtask: String,
        askUser: suspend (String) -> String? = { null },
    ): ActionResult {
        SAY_RE.find(subtask)?.let { return say(it.groupValues[1]) }

        val service = CommandAccessibilityService.instance
            ?: return ActionResult(false, "accessibility service not connected")

        BACK_RE.find(subtask)?.let { return service.pressBack() }
        ENTER_RE.find(subtask)?.let { return service.submitTextInput() }

        LAPTOP_CODE_RE.find(subtask)?.let {
            return runOnLaptop(service, "open_folder", emptyMap(), "open VS Code")
        }
        LAPTOP_TASKS_RE.find(subtask)?.let {
            return runOnLaptop(service, "list_tasks", emptyMap(), "list what it can run")
        }
        LAPTOP_PING_RE.find(subtask)?.let {
            return runOnLaptop(service, "ping", emptyMap(), "check the connection")
        }
        LAPTOP_JOB_RE.find(subtask)?.let { m ->
            val which = m.groupValues[1].trim().takeIf { it.isNotBlank() }
            return runOnLaptop(
                service, "job_status", mapOf("name" to which), "check on that job",
            )
        }
        LAPTOP_JOBS_RE.find(subtask)?.let {
            return runOnLaptop(service, "list_jobs", emptyMap(), "list the jobs")
        }
        LAPTOP_OPEN_RE.find(subtask)?.let { m ->
            val line = m.groupValues[2].toIntOrNull()
            val path = m.groupValues[1].trim()
            val result = runOnLaptop(
                service,
                if (line != null) "open_file" else "open_folder",
                mapOf("path" to path, "line" to line),
                "open $path in VS Code",
            )
            if (result.ok && line == null) {
                SessionMemory.active?.rememberLaptopFolder(path)
            }
            return result
        }
        LAPTOP_TASK_RE.find(subtask)?.let { m ->
            val task = m.groupValues[1].trim()
            return runOnLaptop(service, "task", mapOf("name" to task), "run $task")
        }
        LAPTOP_MKDIR_RE.find(subtask)?.let { m ->
            val name = m.groupValues[1].trim()
            val parent = laptopFolder(m.groupValues[2].trim())
            val result = runOnLaptop(
                service, "create_folder", mapOf("name" to name, "parent" to parent),
                "create a folder called $name",
            )
            // A folder just made is almost certainly the one they want to
            // work in next.
            if (result.ok) {
                SessionMemory.active?.rememberLaptopFolder(
                    if (parent.isNullOrBlank()) name else "$parent/$name"
                )
            }
            return result
        }
        LAPTOP_MKFILE_RE.find(subtask)?.let { m ->
            val name = m.groupValues[1].trim()
            val parent = laptopFolder(m.groupValues[2].trim())
            return runOnLaptop(
                service, "create_file",
                mapOf(
                    "name" to name,
                    "parent" to parent,
                    "content" to m.groupValues[3].trim().takeIf { it.isNotBlank() },
                ),
                "create a file called $name",
            )
        }
        LAPTOP_LS_RE.find(subtask)?.let { m ->
            return runOnLaptop(
                service, "list_folder", mapOf("path" to m.groupValues[1].trim()),
                "list ${m.groupValues[1].trim()}",
            )
        }
        LAPTOP_CODEX_RE.find(subtask)?.let { m ->
            val where = laptopFolder(m.groupValues[2].trim())
            return runOnLaptop(
                service, "codex",
                mapOf("prompt" to m.groupValues[1].trim(), "cwd" to where),
                "ask Codex that",
            )
        }
        LAPTOP_CLAUDE_RE.find(subtask)?.let { m ->
            val where = laptopFolder(m.groupValues[2].trim())
            return runOnLaptop(
                service, "claude",
                mapOf("prompt" to m.groupValues[1].trim(), "cwd" to where),
                "ask Claude Code that",
            )
        }
        LAPTOP_STATUS_RE.find(subtask)?.let {
            return runOnLaptop(service, "git_status", emptyMap(), "check git status")
        }
        LAPTOP_GH_RE.find(subtask)?.let { m ->
            val args = m.groupValues[1].trim()
            val where = laptopFolder(m.groupValues[2].trim())
            return runOnLaptop(
                service, "gh", mapOf("args" to args, "cwd" to where), "run gh $args",
            )
        }
        LAPTOP_GIT_RE.find(subtask)?.let { m ->
            val args = m.groupValues[1].trim()
            val where = laptopFolder(m.groupValues[2].trim())
            return runOnLaptop(
                service, "git", mapOf("args" to args, "cwd" to where), "run git $args",
            )
        }

        // Before SCHEDULE_RE: "Schedule meeting ... at ..." would otherwise
        // never reach the meeting handler.
        MEETING_RE.find(subtask)?.let { m ->
            return scheduleMeeting(
                service, m.groupValues[1].trim(), m.groupValues[2].trim(),
                m.groupValues[3].trim().takeIf { it.isNotBlank() }, askUser,
            )
        }
        DRAFT_MAIL_RE.find(subtask)?.let { m ->
            return draftEmail(
                service, m.groupValues[1].trim(),
                m.groupValues[2].trim().takeIf { it.isNotBlank() },
                m.groupValues[3].trim().takeIf { it.isNotBlank() },
                askUser,
            )
        }
        // Before NOTIFICATIONS_RE, which would otherwise swallow
        // "read my mail" as a notification request.
        READ_MAIL_RE.find(subtask)?.let { m ->
            return readEmails(service, m.groupValues[1].trim().takeIf { it.isNotBlank() })
        }

        SCHEDULE_RE.find(subtask)?.let { m ->
            return scheduleTask(service, m.groupValues[1].trim(), m.groupValues[2].trim())
        }
        LIST_TASKS_RE.find(subtask)?.let { return listScheduledTasks(service) }
        CANCEL_TASK_RE.find(subtask)?.let { m ->
            return cancelScheduledTask(service, m.groupValues[1].trim(), askUser)
        }

        ALARM_RE.find(subtask)?.let { m ->
            return schedule(service, "alarm", m.groupValues[1].trim(),
                m.groupValues[2].trim().takeIf { it.isNotBlank() })
        }
        TIMER_RE.find(subtask)?.let { m ->
            return schedule(service, "timer", m.groupValues[1].trim(),
                m.groupValues[2].trim().takeIf { it.isNotBlank() })
        }
        EVENT_RE.find(subtask)?.let { m ->
            return schedule(service, "event", m.groupValues[2].trim(), m.groupValues[1].trim())
        }
        SMS_RE.find(subtask)?.let { m ->
            return sendSms(service, m.groupValues[1].trim(), m.groupValues[2].trim(), askUser)
        }

        // Checked before the app/click actions: "Read notifications" would
        // otherwise be hunting for a button labelled "notifications".
        NOTIFICATIONS_RE.find(subtask)?.let { m ->
            return readNotifications(service, m.groupValues[1].trim().takeIf { it.isNotBlank() })
        }
        READ_SCREEN_RE.find(subtask)?.let { m ->
            return answerFromScreen(service, m.groupValues[1].trim())
        }
        ANSWER_RE.find(subtask)?.let { m ->
            return answerQuestion(service, m.groupValues[1].trim())
        }
        TOGGLE_RE.find(subtask)?.let { m ->
            return setFeature(service, m.groupValues[2].trim(), on = m.groupValues[1].equals("on", true))
        }

        LOCK_RE.find(subtask)?.let { return service.lockDevice() }
        UNLOCK_RE.find(subtask)?.let { return service.unlockDevice(BuildConfig.UNLOCK_PIN) }

        OPEN_APP_RE.find(subtask)?.let { m ->
            val spoken = m.groupValues[1]
            // KNOWN_APPS first (fast, exact, has the per-app action labels
            // already tuned) — anything else falls through to a live search
            // across every installed app, so "open X" isn't limited to the
            // hand-picked list.
            val pkg = resolveAppPackage(spoken)
                ?: AppSearch.findPackage(service.applicationContext, spoken)
                ?: return ActionResult(false, "no app matching '$spoken' found on this device")
            return service.openApp(pkg)
        }

        SEARCH_RE.find(subtask)?.let { m ->
            val ensured = ensureSearchable(service)
            if (!ensured.ok) return ensured
            val query = resolveContactName(service, m.groupValues[1], askUser)
            val typed = service.typeInto("search", query)
            if (!typed.ok) return typed

            // Contact lists filter as you type, but YouTube (and most
            // content apps) show nothing until the search is submitted.
            // Harmless where it isn't needed, so always try it.
            val submitted = service.submitTextInput()
            Log.d(TAG, "submit after search: ok=${submitted.ok} msg=${submitted.message}")
            delay(1200)
            return typed
        }

        TYPE_RE.find(subtask)?.let { m ->
            return service.typeInto(m.groupValues[2].trim(), m.groupValues[1])
        }

        FIRST_RESULT_RE.find(subtask)?.let { m ->
            // "the first playlist" vs "the first video" — ads are skipped
            // either way; "result"/"one" means take whatever is on top.
            val prefer = when (m.groupValues[1].lowercase()) {
                "playlist", "mix", "album" -> ResultKind.PLAYLIST
                "result", "item", "one" -> null
                else -> ResultKind.VIDEO
            }
            return service.clickFirstResult(prefer)
        }

        CLICK_RE.find(subtask)?.let { m ->
            val target = m.groupValues[1].trim()
            // Screen-state guard, same idea as ensureSearchable: a static
            // plan can call for "Click new note" even when a prior step (or
            // a leftover app state) already left us inside the note editor,
            // where no such button exists — confirmed real failure. Detect
            // "already past this click" via the editor's "Title" field
            // rather than blindly retrying a click that can't succeed.
            if (target.lowercase().let { "new note" in it || "create note" in it || "add note" in it } &&
                service.currentPackage() == "com.samsung.android.app.notes" &&
                service.findElement("Title") != null
            ) {
                return ActionResult(true, "note editor already open, skipped")
            }

            // Several people can match one spoken name (a search for
            // "prudvi" legitimately returns "Prudvi Sr Digi" AND "Prudvi
            // Kmit"). Silently taking findElement's best guess is how you
            // call the wrong person, so ask instead — but only for names,
            // never for action buttons, which resolve exactly.
            if (!isActionWord(service, target)) {
                val candidates = service.findCandidates(target)
                if (candidates.size > 1) {
                    Log.d(TAG, "ambiguous '$target' -> ${candidates.map { it.label }}")
                    val chosen = askWhichOne(candidates, askUser)
                    if (chosen != null) {
                        val result = service.click(chosen.node)
                        return if (result.ok) ActionResult(true, "clicked '${chosen.label}'") else result
                    }
                    // Nothing usable came back — fall through and take the
                    // best guess rather than failing the whole plan.
                    Log.d(TAG, "no usable choice heard, falling back to best match")
                }
            }
            return resolveTap(service, target)
        }

        return ActionResult(false, "no handler for subtask: '$subtask'")
    }

    /** Runs one subtask with up to MAX_ATTEMPTS tries — on failure, asks
     * Groq for an alternative phrasing of the SAME action (mirrors desktop's
     * replan_after_failure) rather than giving up on the first bad guess.
     * Each attempt's text/result is pushed to ExecutionStatus for the UI.
     * If every attempt at a "Click <name>" still fails — usually a speech-
     * to-text mangled name (short acronyms are the common case: "kmt" or
     * "k m i t" instead of "kmit") — falls back to asking the user out
     * loud for the correct name via askForCorrection, then retries the
     * search+click with whatever they say. */
    private suspend fun executeWithRetry(
        subtask: String,
        askForCorrection: suspend (String) -> String?,
    ): ActionResult {
        var current = subtask
        var lastResult = ActionResult(false, "not attempted")

        // Steps that must run exactly once, for two different reasons:
        //
        //  - Unlock: every failed PIN entry counts towards the phone's own
        //    lockout, so retrying a miscalibrated tap three times could lock
        //    the device out entirely — far worse than the command failing.
        //  - The speaking actions: a retry means saying it all over again,
        //    and the replan prompt doesn't know these actions exist, so it
        //    would "fix" them into a click on something. Better to fail
        //    quietly once than to talk over ourselves or act at random.
        //  - Feature toggles: the retry rephrases "Turn on bluetooth" into
        //    "Click Bluetooth", which then hunts the FOREGROUND app for a
        //    control that only ever existed in the settings page or shade
        //    we just closed. Confirmed real failure — three attempts, each
        //    one searching Jarvis's own UI for a Bluetooth button.
        val singleAttempt = UNLOCK_RE.find(subtask) != null ||
            ANSWER_RE.find(subtask) != null ||
            READ_SCREEN_RE.find(subtask) != null ||
            NOTIFICATIONS_RE.find(subtask) != null ||
            TOGGLE_RE.find(subtask) != null ||
            //  - Scheduling: a retry would set a SECOND alarm, or send the
            //    same text twice. These either work or don't; repeating
            //    them creates real mess in the user's clock and someone
            //    else's inbox.
            ALARM_RE.find(subtask) != null ||
            TIMER_RE.find(subtask) != null ||
            EVENT_RE.find(subtask) != null ||
            SMS_RE.find(subtask) != null ||
            SCHEDULE_RE.find(subtask) != null ||
            LIST_TASKS_RE.find(subtask) != null ||
            CANCEL_TASK_RE.find(subtask) != null ||
            //  - Mail and meetings: a retry means a second draft window or
            //    a duplicate calendar event.
            DRAFT_MAIL_RE.find(subtask) != null ||
            READ_MAIL_RE.find(subtask) != null ||
            MEETING_RE.find(subtask) != null ||
            //  - Laptop work: a retry re-runs a build or re-asks Claude
            //    Code, which costs minutes and possibly money, and the
            //    screen-change check means nothing for a command that runs
            //    on another machine entirely.
            LAPTOP_TASK_RE.find(subtask) != null ||
            LAPTOP_CODE_RE.find(subtask) != null ||
            LAPTOP_TASKS_RE.find(subtask) != null ||
            LAPTOP_PING_RE.find(subtask) != null ||
            LAPTOP_JOB_RE.find(subtask) != null ||
            LAPTOP_JOBS_RE.find(subtask) != null ||
            LAPTOP_OPEN_RE.find(subtask) != null ||
            LAPTOP_CLAUDE_RE.find(subtask) != null ||
            LAPTOP_MKDIR_RE.find(subtask) != null ||
            LAPTOP_MKFILE_RE.find(subtask) != null ||
            LAPTOP_LS_RE.find(subtask) != null ||
            LAPTOP_CODEX_RE.find(subtask) != null ||
            LAPTOP_STATUS_RE.find(subtask) != null ||
            LAPTOP_GIT_RE.find(subtask) != null ||
            LAPTOP_GH_RE.find(subtask) != null
        if (singleAttempt) {
            ExecutionStatus.stepStarted(subtask, 1)
            val result = execute(subtask, askForCorrection)
            Log.d(TAG, "single-attempt step: ok=${result.ok} msg=${result.message}")
            ExecutionStatus.stepResult(result)
            return result
        }

        CommandAccessibilityService.instance?.let { service ->
            val context = service.applicationContext
            if (AppSettings.isVerboseTtsEnabled(context) && SAY_RE.find(subtask) == null) {
                TtsHelper.speak(context, narrationFor(subtask, service))
            }
            // The pre-click tree dump used to run on EVERY click, whatever
            // happened. It walks the entire node tree and writes a hundred-
            // odd log lines, on the main thread, before each tap — which is
            // exactly the main thread the microphone restart is posted to.
            // It was added to catch a click that "succeeds" onto the wrong
            // element; the screen-signature check now catches that class of
            // bug for free, and the failure dump below still fires when
            // something actually goes wrong.
        }

        for (attempt in 1..MAX_ATTEMPTS) {
            ExecutionStatus.stepStarted(current, attempt)
            Log.d(TAG, "executing (attempt $attempt): '$current'")

            val service = CommandAccessibilityService.instance
            val before = if (service != null && mustChangeScreen(current)) {
                service.screenSignature()
            } else null

            lastResult = execute(current, askForCorrection)
            Log.d(TAG, "result: ok=${lastResult.ok} msg=${lastResult.message}")

            // A reported success that left the screen exactly as it was is
            // not a success. Costs nothing — no model call, just a second
            // look — and catches the whole class of "the tap landed
            // somewhere harmless" bug that accessibility can't otherwise
            // detect.
            if (lastResult.ok && before != null && service != null) {
                delay(SETTLE_MS)
                val after = service.screenSignature()
                if (after == before) {
                    Log.d(TAG, "screen unchanged after '$current' — treating as a no-op")
                    lastResult = ActionResult(
                        false,
                        "that didn't change anything on screen, so it probably missed",
                    )
                }
            }

            ExecutionStatus.stepResult(lastResult)
            if (lastResult.ok) {
                // It worked, so whatever we'd noted about this app may well
                // be stale — an app update moves things, and old "don't try
                // this" notes are worse than none.
                service?.let { FailedActions.clear(it.applicationContext, it.currentPackage()) }
                return lastResult
            }

            // Remember the miss so recovery doesn't propose it again.
            service?.let {
                FailedActions.remember(
                    it.applicationContext, it.currentPackage(), current, lastResult.message
                )
            }
            if (attempt == MAX_ATTEMPTS) break

            val alt = GroqClient.replan(current, lastResult.message)
            if (alt.isNullOrBlank()) {
                Log.d(TAG, "groq had no alternative — stopping retries")
                break
            }
            current = alt
        }

        CommandAccessibilityService.instance?.let { service ->
            Log.d(TAG, "--- screen dump after failed '$subtask' (pkg=${service.currentPackage()}) ---")
            service.dumpFullTreeForDebug().lines().forEach { Log.d(TAG, it) }
            Log.d(TAG, "--- end screen dump ---")
        }

        CLICK_RE.find(subtask)?.let { m ->
            val target = m.groupValues[1].trim()
            val service = CommandAccessibilityService.instance ?: return lastResult
            ExecutionStatus.stepStarted("Couldn't find '$target' — asking you to confirm", 1)
            val heard = askForCorrection(
                "I couldn't find $target. Say the name again, or spell it out for me."
            )
            if (heard.isNullOrBlank()) return lastResult

            // People usually spell the name out when we mishear it, so run
            // the reply through despell, then snap it to a real contact —
            // a spelled name is often still slightly off from how it's
            // actually saved ("prudvi sr digi" vs "Prudvi SR DIGI").
            val despelled = despell(heard)
            val correction = resolveContactName(service, despelled, askForCorrection)
            Log.d(TAG, "retrying with corrected name: heard='$heard' -> '$correction'")

            val ensured = ensureSearchable(service)
            if (!ensured.ok) return ensured
            val searchResult = service.typeInto("search", correction)
            if (!searchResult.ok) return searchResult
            delay(700)

            // The corrected search can itself return several people — ask
            // rather than guessing again after we already got it wrong once.
            val candidates = service.findCandidates(correction)
            val retryResult = if (candidates.size > 1) {
                val chosen = askWhichOne(candidates, askForCorrection)
                if (chosen != null) service.click(chosen.node) else resolveTap(service, correction)
            } else {
                resolveTap(service, correction)
            }
            ExecutionStatus.stepResult(retryResult)
            return retryResult
        }

        return lastResult
    }

    /** Runs an ordered plan, stopping at the first subtask that still fails
     * after retries (later subtasks usually assume earlier ones succeeded,
     * e.g. "Click Alex" assumes the search actually found Alex).
     *
     * Returns a command the user gave instead of answering a mid-plan
     * question, for the caller to run next — null when there is none. */
    suspend fun executePlan(
        subtasks: List<String>,
        goal: String,
        askForCorrection: suspend (String) -> String?,
    ): String? {
        // A plan that is only a question isn't a plan — it's the planner
        // saying it hasn't enough to go on. Asking and then acting on the
        // answer is what makes that a clarifying question rather than a
        // dead end.
        if (subtasks.size == 1) {
            SAY_RE.find(subtasks.first())?.let { m ->
                val question = m.groupValues[1].trim()
                if (question.endsWith("?")) {
                    Log.d(TAG, "planner asked for clarification: $question")
                    ExecutionStatus.stepStarted(question, 1)
                    val reply = askForCorrection(question)
                    if (reply.isNullOrBlank()) {
                        ExecutionStatus.planFinished("No answer")
                        return null
                    }
                    ExecutionStatus.planFinished("Heard: $reply")
                    // Usually both halves go back, because an answer like
                    // "the second one" or "Prudvi SR" means nothing without
                    // the original ask. But when the reply is itself a full
                    // command, gluing them together only muddies it —
                    // confirmed real failure: a greeting ("what can I do for
                    // you?") was treated as a clarifying question, and the
                    // real command came back welded to the word "hello".
                    val replyIsCommand = COMMAND_VERBS.any {
                        Regex("\\b$it\\b").containsMatchIn(reply.lowercase())
                    }
                    return if (replyIsCommand) reply else "$goal — to clarify: $reply"
                }
            }
        }

        val queue = ArrayDeque(subtasks)
        val done = mutableListOf<String>()
        var recoveries = 0
        var stepsRun = 0
        var lastDiagnosis: String? = null

        try {
            while (queue.isNotEmpty()) {
                if (stepsRun++ >= MAX_PLAN_STEPS) {
                    Log.w(TAG, "hit the step ceiling — abandoning '$goal'")
                    return giveUp("this is going in circles")
                }

                val subtask = queue.removeFirst()
                val result = executeWithRetry(subtask, askForCorrection)
                if (result.ok) {
                    done.add(subtask)
                    // Settle time for screen transitions after a click
                    // (open/typeInto already wait internally) — a click that
                    // opens a chat or a call screen needs a moment before
                    // the tree reflects it.
                    delay(700)
                    continue
                }

                val service = CommandAccessibilityService.instance
                    ?: return giveUp("I lost access to the screen")

                // Tier 1: stop, look at where we've actually ended up, and
                // re-plan the rest from there. The original plan was written
                // before anything was open, so once it breaks, the screen in
                // front of us is better information than the plan is.
                if (recoveries < MAX_RECOVERIES) {
                    recoveries++
                    Log.d(TAG, "step failed ('${result.message}') — re-planning from the screen")
                    ExecutionStatus.stepStarted("Working out what to do from here", 1)
                    val next = GroqClient.replanFromScreen(
                        goal = goal,
                        completed = done,
                        failedStep = subtask,
                        failureReason = result.message,
                        screenContext = screenContextForRecovery(service),
                    )
                    // The diagnosis is worth more than the plan sometimes:
                    // it goes into the app's failure notes, so the next
                    // recovery starts from a stated cause instead of a
                    // blank slate.
                    next.diagnosis?.let { why ->
                        ExecutionStatus.stepStarted("Working out what went wrong: $why", 1)
                        FailedActions.remember(
                            service.applicationContext, service.currentPackage(), subtask, why
                        )
                        lastDiagnosis = why
                    }
                    if (next.steps.isNotEmpty()) {
                        Log.d(TAG, "recovery plan: ${next.steps}")
                        queue.clear()
                        queue.addAll(next.steps)
                        continue
                    }
                    Log.d(TAG, "recovery produced no steps")
                }

                // Tier 2: ask. The user is standing right there and can see
                // the screen — treating them as a resource rather than
                // failing at them is most of what makes this feel like help.
                // Telling the user WHAT went wrong, not just that
                // something did, is the difference between a request for
                // help they can answer and one they can't.
                val hint = askForCorrection(
                    buildString {
                        append("I'm stuck trying to ")
                        append(subtask.replaceFirstChar { it.lowercase() })
                        append(". ")
                        lastDiagnosis?.let { append(it.replaceFirstChar { c -> c.uppercase() }).append(". ") }
                        append("How should I do it?")
                    }
                )
                if (!hint.isNullOrBlank()) {
                    val h = hint.lowercase().trim()
                    if (CANCEL_PHRASES.any { it in h }) {
                        ExecutionStatus.planFinished("Cancelled")
                        return null
                    }
                    val guided = GroqClient.replanFromScreen(
                        goal = goal,
                        completed = done,
                        failedStep = subtask,
                        failureReason = result.message,
                        screenContext = screenContextForRecovery(service),
                        userHint = hint,
                    )
                    if (guided.steps.isNotEmpty()) {
                        Log.d(TAG, "plan from user guidance '$hint': ${guided.steps}")
                        queue.clear()
                        queue.addAll(guided.steps)
                        // Their guidance buys a fresh recovery budget: it's
                        // new information, not another blind guess.
                        recoveries = 0
                        continue
                    }
                }
                return giveUp(null)
            }
        } catch (abort: PlanAborted) {
            ExecutionStatus.planFinished(
                if (abort.newCommand != null) "Switching to: ${abort.newCommand}" else "Cancelled"
            )
            return abort.newCommand
        }
        ExecutionStatus.planFinished("Done")
        return null
    }

    /** Ends a plan out loud. Failing silently is the single most
     * un-assistant-like thing this can do: the user is left waiting on a
     * reply that never comes, with no idea it was even heard. */
    private suspend fun giveUp(reason: String?): String? {
        ExecutionStatus.planFinished("Failed${if (reason != null) ": $reason" else ""}")
        CommandAccessibilityService.instance?.applicationContext?.let {
            TtsHelper.speak(
                it,
                if (reason != null) "Sorry, I couldn't finish that — $reason."
                else "Sorry, I couldn't finish that one."
            )
        }
        return null
    }
}
