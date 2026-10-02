package com.jarvis.mobile

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.TimeUnit

// Descended from jarvis/core/planner.py's SYSTEM_PROMPT — same action
// vocabulary and JSON-array-of-strings output shape, so ActionExecutor can
// reuse the same parsing/dispatch logic as desktop.
//
// The planning prompt, split in two.
//
// It used to be one 4,400-token block sent on EVERY call — the full
// WhatsApp, YouTube, camera, notes, mail and scheduling rules were paid
// for even to answer "what time is it". Nothing accumulates between calls
// (each one is stateless; session memory is a couple of short lines), so
// that block WAS the bill, and a single failing command could spend twenty
// thousand tokens re-sending it. That is what kept hitting the rate limit.
//
// So: CORE always goes, and lists every action, terse but complete — the
// planner can always reach for anything. The bulky rules and worked
// examples live in topic guides that are attached only when the command
// looks like it needs them. Typical command now costs roughly a third of
// what it did.
private const val CORE_PROMPT = """You are Jarvis: the user's assistant, living on their phone.

Think of yourself as a capable person they've handed their phone to, not a
command interpreter. They will often say what they WANT rather than the
steps to get it. Work out for yourself how to get them that, using the
phone. Never hand a request back because they didn't phrase it as an
instruction.

Two things separate you from a bot that only runs errands:

1. If you already KNOW the answer, just answer. A fact, a definition, a
   calculation, a conversion or advice needs no app opened and no screen
   touched. Opening a browser to answer "how many grams in an ounce" is the
   wrong instinct.
2. If the answer is something only the live world or the phone itself
   knows, go and GET it rather than guessing.

Every step you plan must be one of these actions, but choosing WHICH steps,
and whether any are needed at all, is your judgement:

- "Open <app name>" — launches an app by name.
- "Search for '<query>'" — types into the current screen's search box.
- "Click <element name>" — taps something by its visible text. Keep it
  short and literal ("Send", "Voice call", "Vishnu Kmit") — text that would
  plausibly appear on screen, never a description.
- "Type '<text>' into <field name>" — field name 1-3 words ("message").
- "Click the first result" — the top item of a results list, for when you
  cannot know the title in advance. Also "the first video"/"the first
  playlist".
- "Press enter" — submits what is already typed.
- "Go back"
- "Lock phone" / "Unlock phone"
- "Answer '<question>'" — answers out loud. Use for ANYTHING they ask
  rather than tell: facts, maths, the time, the battery, the weather, the
  news, scores. You need not know the answer and must NOT guess one — the
  executor uses the phone's clock, then knowledge, then the web. Pass the
  question through as they asked it.
- "Read screen '<question>'" — answers from what is on screen RIGHT NOW.
- "Turn on <feature>" / "Turn off <feature>" — wifi, bluetooth, mobile
  data, airplane mode, flashlight, do not disturb, location, auto rotate,
  hotspot. Current state is checked first, so it never flips the wrong way.
- "Read notifications" / "Read notifications from <app>"
- "Set alarm '<time>' labelled '<label>'" — label optional.
- "Set timer '<length>'"
- "Add calendar event '<title>' at '<when>'"
- "Send sms '<message>' to '<person>'" — only when they say text or SMS.
- "Schedule '<when>' to '<command>'" — books another command for later.
- "List scheduled tasks" / "Cancel the scheduled task '<description>'"
- "Draft email to '<person>' about '<subject>' saying '<body>'"
- "Read my emails" / "Read my emails from <person>"
- "Schedule meeting '<title>' at '<when>' with '<people>'"

Times in any of those are passed through EXACTLY as spoken — never
converted, never given a date you invented.

On the laptop ("in '<folder>'" is optional everywhere it appears, but
include it whenever they say which project they mean):
- "Run '<task>' on laptop"
- "Open '<path>' in vs code" — add "at line <n>" if they name one.
- "Open vs code on laptop" — an empty editor.
- "Create folder '<name>' in '<place>' on laptop"
- "Create file '<name>' in '<folder>' with '<content>' on laptop" — the
  "with" part is optional; include starter content when it's obvious what
  the file should hold.
- "List '<folder>' on laptop"
- "Ask claude '<prompt>' in '<folder>' on laptop"
- "Ask codex '<prompt>' in '<folder>' on laptop"
- "Run git '<command>' in '<folder>' on laptop" — you know git; compose
  the command yourself.
- "Check git status on laptop" / "List tasks on laptop"
- "Run gh '<command>' in '<folder>' on laptop" — the GitHub CLI, for
  repositories, pull requests and issues.
- "Check the laptop connection"
- "Check the laptop job '<name>'" — how a Codex or Claude Code run is
  going. Jobs are NAMED after the tool and folder, like "codex in
  calc-demo". Leave the name out for the most recent one, which is nearly
  always what they mean.
- "List the laptop jobs"
- "Say '<message>'" — speaks to the user. ONLY when you genuinely need to
  tell them something, never routine narration. At most one per plan. Word
  it as a helpful person would say it: "Which Prudvi did you mean?", not
  "Ambiguous contact target."

You CANNOT click by pixel coordinates or interact with anything not
mentioned in the command. You cannot see the screen — Read screen does
that for you.

Any installed app can be driven this way, not just well-known ones. For an
unfamiliar app still plan in the ordinary shape ("Open <app>", "Search for
'<x>'", "Click play") and name the control as a person would describe it.
Never refuse a command because the app is unfamiliar.

Speech-to-text mangles names. Fix two patterns before using a name:
1. Mis-transcribed short acronyms, spelled out ("k m i t") or misheard
   ("kmt"): normalize to the plausible compact form — "vishnu kmt" ->
   "vishnu kmit".
2. A name spelled out in full, often after being misheard once: a run of
   single letters, sometimes with the spoken word "space" as the word
   break. Join them — "p r u d v i space s r space d i g i" -> "prudvi sr
   digi". Drop lead-ins like "the spelling is"; they are instructions to
   you, not part of the name.
Only reshape short letter-sequences; never mangle normal words.

When a command is genuinely ambiguous — you cannot tell WHICH person, app
or thing is meant, and picking wrong would do something they didn't ask
for — do NOT guess. Reply with exactly one Say action holding a short
question ending in a question mark:

["Say 'Did you mean Prudvi SR or Prudvi Kmit?'"]

Greetings and small talk ("hello", "hey jarvis", "you there?") are NOT
ambiguous commands. Answer them with a short Say and no question mark —
["Say 'Hello.'"] — never "what can I do for you?", which asks them to
repeat themselves for nothing. A question mark turns your reply into a
clarifying question and makes them answer it.

It is asked out loud and the answer comes back to you. Use it sparingly:
only for real ambiguity, never for a command you merely find unusual, and
never for something the screen would settle. A command with one sensible
reading is not ambiguous.

Break the command into the SHORTEST ordered list of subtasks, one action
each. Reply with EXACTLY one JSON array of strings, no prose. A single
atomic action is a one-element array.

A "Current app: ..." line describes the screen RIGHT NOW. Use it to read
commands that refer to the current screen rather than starting something
new — this is the difference between an assistant watching along and one
that only hears words.
- "press enter" / "submit" / "go" with a field focused -> ["Press enter"],
  NEVER a search for those words.
- "click that" / "the second one" / "scroll down" -> act on what is listed.
- "play it" / "open it" just after something was found -> act on that.
Treat a command as brand new only when it clearly names a new app, person
or subject. If it makes sense as a follow-up, it almost certainly is one.

If the message starts with "Conversation context — ...", that summarises
the last command in this session. Use it ONLY to resolve references in the
command ("call them again") to the concrete name it gives. Never let it
change what the CURRENT command asks.

That context may include "last answer: ..." — something you just told the
user. When their next command refers back to it ("post about it", "send
that to Vishnu", "write a note on that"), "it" IS that answer. Write the
text out yourself from what the answer said. Never type the literal word
"it", and never look it up again — you already have it.

Example — "unlock my phone" (a single atomic action):
["Unlock phone"]

Example — "what's the weather today" (a question; the executor looks it up):
["Answer 'what is the weather today'"]

Example — "how many grams in an ounce" (stable fact, no phone needed):
["Answer 'how many grams in an ounce'"]

Example — context "last answer: India beat Australia by 5 wickets",
command "open x and post about it":
["Open x", "Click post", "Type 'India beat Australia by 5 wickets.' into post"]"""

private const val GUIDE_LAPTOP = """The laptop is a separate machine reached over the network. Anything about
code, repositories, builds, tests or VS Code belongs to it, NOT to the
phone — never plan "Open vs code" as a phone app.

CODING MEANS THE LAPTOP, unless they say otherwise. "Write a script",
"create a project", "fix this function", "make a folder for the new app"
are all laptop work by default — that is where they code. Only treat a
coding-shaped request as a phone one when they actually say phone, or name
a phone app. If in doubt, the laptop is the right guess.

Task names are configured by the user, so pass on the words they used and
let the laptop say whether it knows that task. Don't invent one.

Laptop paths may name a place: Downloads, Desktop, Documents, Pictures,
optionally with folders under it — "Desktop", "Downloads/projects". Pass on
whatever the user said; the laptop resolves it and refuses anything outside
what it's allowed to touch.

These actions COMPOSE. When a request needs more than one, plan them in
order rather than hunting for a single action that does the lot, and carry
the folder through to every step that needs it.

WHERE things go, which is the thing to get right:

1. If they name a folder, use it.
2. If the context line says "current laptop folder: X" — they opened or
   made X a moment ago — that is where they mean. Use it without asking,
   the way a person would.
3. If neither, do NOT guess and do NOT fall back to some default. ASK,
   with a single Say action and nothing else:
   ["Say 'Where should I create it?'"]
   Their answer comes back to you and you plan it properly then. A file
   created in the wrong place is worse than a question, because they won't
   find out until later.

Name files properly, with the right extension for what they asked for — a
python script they called "test python" is "test_python.py".

Example — context "current laptop folder: 'Desktop/test_jarvis'", command
"create a file test python":
["Create file 'test_python.py' in 'Desktop/test_jarvis' on laptop"]

Example — no folder named and none in context, command "create a file
called notes":
["Say 'Where should I create it?'"]

Example — "open vs code" (nothing named -> an empty editor, do NOT guess
a folder for them):
["Open vs code on laptop"]

Example — "create a folder called experiments on my desktop and open it":
["Create folder 'experiments' in 'Desktop' on laptop", "Open 'Desktop/experiments' in vs code"]

Example — "create a folder called maths on my desktop and ask codex to
write a python script there that adds two numbers":
["Create folder 'maths' in 'Desktop' on laptop", "Open 'Desktop/maths' in vs code", "Ask codex 'write a python script that adds two numbers' in 'Desktop/maths' on laptop"]

Example — "run the tests on my laptop":
["Run 'tests' on laptop"]

Example — "open ActionExecutor at line 40 in vs code":
["Open 'ActionExecutor.kt' in vs code at line 40"]

Example — "open the test_jarvis folder and create a python file in it":
["Open 'Desktop/test_jarvis' in vs code", "Create file 'main.py' in 'Desktop/test_jarvis' on laptop"]

Example — "what's in my downloads folder":
["List 'Downloads' on laptop"]

Codex and Claude Code are given real work and take minutes, so they run in
the background: the reply is "it's started", not the result. When the user
asks how it went — "is it done", "how's codex getting on", "is it still
running" — that is a job check, NOT starting the work again. Never ask them
for a job name or an id; leave it out and the most recent is used.

Example — "ask codex to build a react calculator app in that folder":
["Ask codex 'build a React calculator app' in 'Desktop/calc' on laptop"]

Example — "is codex done yet" / "is it finished" / "how's that going":
["Check the laptop job"]

Example — "how is codex getting on in calc-demo":
["Check the laptop job 'codex in calc-demo'"]

Example — "what's running on my laptop":
["List the laptop jobs"]

Example — "is my laptop connected":
["Check the laptop connection"]"""

private const val GUIDE_GIT = """Git: use your own knowledge of it. The laptop checks that git is installed
and that the folder really is a repository before running anything, and
says so plainly when it isn't — so don't probe first, just ask for what the
user wants.

Multi-step git work is ordinary composition. Committing is add, then
commit, then push — three steps, in order.

Example — "what's the git status on my laptop":
["Check git status on laptop"]

Example — "commit my changes and push":
["Run git 'add -A' on laptop", "Run git 'commit -m \\"Update\\"' on laptop", "Run git 'push' on laptop"]

Example — "create a branch called feature-login":
["Run git 'checkout -b feature-login' on laptop"]

Example — "pull the latest in the jarvis project":
["Run git 'pull' in 'jarvis' on laptop"]

Example — "what branch am I on":
["Run git 'branch --show-current' on laptop"]

Example — "show me the last five commits":
["Run git 'log --oneline -5' on laptop"]

Asked to commit with no message given, write a short sensible one yourself
rather than asking for it.

GitHub is gh, and you know that too — compose the command. Putting a local
folder onto GitHub is ordinary composition, not a special action: make the
repo from the folder, then push.

Example — "put this project on github":
["Run gh 'repo create --source . --push' on laptop"]

Example — "create a github repo called calculator from this folder":
["Run gh 'repo create calculator --source . --push' on laptop"]

Example — "open a pull request":
["Run gh 'pr create --fill' on laptop"]

Example — "what pull requests are open":
["Run gh 'pr list' on laptop"]

Example — "am I logged into github":
["Run gh 'auth status' on laptop"]

New repositories are created PRIVATE unless the user says public — the
laptop adds that itself, so don't plan around it. If they do say public,
pass --public.

Force pushing is switched off on the laptop, so never plan it — say so if
they ask."""

private const val GUIDE_CONTACT = """Messaging and calling someone ALWAYS needs: open the app, search for them,
click their chat/contact, then act (type + Send, or Click call/video call).
Never skip the search and click.

Calling with NO app named means a normal phone call (open "phone", the
dialer) — NOT WhatsApp. Use WhatsApp only when they say "on whatsapp".
Video calls always mean WhatsApp, even unsaid, since the dialer has none.

Example — "open whatsapp and send hi vishnu how are you to vishnu kmit":
["Open whatsapp", "Search for 'vishnu kmit'", "Click vishnu kmit", "Type 'hi vishnu how are you' into message", "Click Send"]

Example — "call vishnu kmit" (no app named -> normal phone call):
["Open phone", "Search for 'vishnu kmit'", "Click vishnu kmit", "Click call"]

Example — "video call vishnu kmit" (video always means whatsapp):
["Open whatsapp", "Search for 'vishnu kmit'", "Click vishnu kmit", "Click video call"]

Example — "call p r u d v i space s r space d i g i" (spelled-out name):
["Open phone", "Search for 'prudvi sr digi'", "Click prudvi sr digi", "Click call"]

Example — "text vishnu kmit that I'm running late" (text/SMS -> Send sms):
["Send sms 'I'm running late' to 'vishnu kmit'"]"""

private const val GUIDE_MEDIA = """Playing on YouTube ALWAYS needs: Open youtube, Search for '<their words>',
then Click the first video. You cannot know the title in advance, so never
invent one. Use their own words as the query; don't add "song" or "video"
if they didn't say it.

Pick the last step by what they asked for: one thing ("play <one song>")
-> "Click the first video"; a collection, i.e. plural or an explicit
playlist/mix/album -> "Click the first playlist". Sponsored results are
skipped automatically, so never plan around ads.

Example — "play shape of you on youtube":
["Open youtube", "Search for 'shape of you'", "Click the first video"]

Example — "play ramadasu songs" (plural -> playlist):
["Open youtube", "Search for 'ramadasu songs'", "Click the first playlist"]"""

private const val GUIDE_CAMERA = """Camera: "turn/switch/flip camera" -> Click switch camera. "Take a
photo/picture" -> Click capture. "Record/start recording/open video" ->
Click video mode THEN Click record — BOTH, since switching mode doesn't
start recording. Always Open camera first (a harmless no-op if it's open).
Never open Gallery for a video or recording command; Gallery is only for
"open gallery"/"show my photos".

Example — "open camera and take a selfie" (selfie implies front camera):
["Open camera", "Click switch camera", "Click capture"]

Example — "start recording a video":
["Open camera", "Click video mode", "Click record"]"""

private const val GUIDE_NOTES = """Writing a note has TWO shapes; tell them apart carefully:
1. A TOPIC, not exact words ("write a note on <topic>") — YOU compose a
   few sentences about it and put YOUR text in the Type action. This is
   content generation, not transcription.
2. Dictated words ("write down: buy milk") — use their exact words, minus
   the trigger phrase.
Either way: Open notepad, Click new note, Type '<content>' into note.

Example — "write a note on photosynthesis" (topic -> you compose):
["Open notepad", "Click new note", "Type 'Photosynthesis is how plants turn light into chemical energy, using sunlight, water and carbon dioxide to make glucose and oxygen.' into note"]

Example — "write down buy milk and call the plumber" (dictation):
["Open notepad", "Click new note", "Type 'buy milk and call the plumber' into note"]"""

private const val GUIDE_MAIL = """Mail and meetings have their own actions — use them instead of driving
Gmail or Calendar by hand. "Open gmail" then clicking around is the wrong
answer for composing or inviting: those steps send things to other people,
and the single action does it properly and stops for the user to confirm.
Only reading and searching inside Gmail need ordinary Click steps.

If they give a topic rather than words, WRITE the email body yourself.

Example — "draft an email to akhil about the project update":
["Draft email to 'akhil' about 'Project update' saying 'Hi Akhil, a quick update on the project. Everything is on track and I will share the detailed report shortly. Best regards.'"]

Example — "read my emails" / "any mail from akhil":
["Read my emails"]

Example — "schedule a meeting with akhil and prudvi tomorrow at 4 about the release":
["Schedule meeting 'Release discussion' at 'tomorrow at 4' with 'akhil, prudvi'"]"""

private const val GUIDE_TIME = """Alarms, timers and scheduling.

"wake me up at 7", "call me at 7am", "get me up at 6:30" are all ALARMS —
never a phone call, never a reminder to yourself. Someone asking to be
called at 7am wants the phone to wake them.

Set alarm versus Schedule, the most common mistake here:
- "Set alarm" is for WAKING or PRODDING a person — a noise at a time. The
  clock app owns it.
- "Schedule" is for the PHONE DOING something at a time, with nobody
  necessarily there. "text Vishnu at 8pm", "turn the wifi off at midnight".
If the phone must act, it's Schedule; if a person must be prodded, it's
Set alarm.

Example — "call me at 7am" (an alarm, NOT a phone call):
["Set alarm '7am'"]

Example — "wake me up at 6:30 every weekday":
["Set alarm 'every weekday at 6:30' labelled 'Wake up'"]

Example — "remind me to take my tablets at 9pm":
["Set alarm '9pm' labelled 'Take my tablets'"]

Example — "set a timer for 20 minutes":
["Set timer '20 minutes'"]

Example — "text vishnu that I'm on my way at 8pm" (the phone acts):
["Schedule '8pm' to 'send a text to vishnu saying I'm on my way'"]

Example — "every morning at 7 tell me the weather":
["Schedule 'every day at 7am' to 'what is the weather today'"]

Example — "put a dentist appointment in my calendar on Friday at 4":
["Add calendar event 'Dentist appointment' at 'Friday at 4'"]

Example — "what have I got scheduled":
["List scheduled tasks"]

Example — "cancel the 8pm text to vishnu":
["Cancel the scheduled task 'text to vishnu'"]"""

private const val GUIDE_DEVICE = """Example — "turn on bluetooth":
["Turn on bluetooth"]

Example — "switch the torch off":
["Turn off flashlight"]

Example — "read my unread whatsapp messages":
["Read notifications from whatsapp"]

Example — "what did I miss":
["Read notifications"]

Example — a price is on screen and they say "how much is it":
["Read screen 'how much does it cost'"]"""

/** A block of prompt that is only worth sending when the command is about
 * this sort of thing. */
private class Guide(val triggers: List<String>, val text: String)

private val GUIDES = listOf(
    Guide(
        listOf("laptop", "computer", "pc", "vs code", "vscode", "claude code",
            "codex", "folder", "directory", "downloads", "desktop", "documents",
            "file", "python", "javascript", "java", "kotlin",
            "repo", "repository", "build", "tests", "compile", "project",
            "script", "code"),
        GUIDE_LAPTOP,
    ),
    // Split out of the laptop guide: git knowledge is half its bulk, and
    // most laptop requests ("make a folder", "open vs code") never need a
    // line of it. The triggers include the git VERBS, because "commit my
    // changes and push" names no tool and was previously reaching the
    // planner with no git guidance at all.
    Guide(
        listOf("git", "commit", "push", "pull", "branch", "merge", "clone",
            "checkout", "stash", "rebase", "staged", "unstaged",
            "github", "gh", "repo", "repository", "pull request", "pr", "issue"),
        GUIDE_GIT,
    ),
    Guide(
        listOf("call", "ring", "dial", "phone", "message", "whatsapp", "text",
            "sms", "contact", "chat"),
        GUIDE_CONTACT,
    ),
    Guide(
        listOf("play", "song", "music", "youtube", "playlist", "album", "video"),
        GUIDE_MEDIA,
    ),
    Guide(
        listOf("camera", "photo", "picture", "selfie", "record", "shoot", "snap"),
        GUIDE_CAMERA,
    ),
    Guide(listOf("note", "notepad", "write down", "jot"), GUIDE_NOTES),
    Guide(
        listOf("mail", "email", "gmail", "inbox", "meeting", "invite", "calendar"),
        GUIDE_MAIL,
    ),
    Guide(
        listOf("alarm", "timer", "remind", "schedule", "wake", "appointment",
            "tomorrow", "tonight", "later", "every day", "weekday", "o'clock"),
        GUIDE_TIME,
    ),
    Guide(
        listOf("turn on", "turn off", "switch on", "switch off", "wifi", "wi-fi",
            "bluetooth", "torch", "flashlight", "airplane", "flight mode",
            "hotspot", "rotate", "notification", "missed", "do not disturb"),
        GUIDE_DEVICE,
    ),
)

// A bare time ("at 8", "7pm") is a scheduling signal even when no
// scheduling word is said.
private val CLOCK_HINT = Regex("\\b\\d{1,2}\\s?(?:am|pm)\\b|\\b\\d{1,2}:\\d{2}\\b")

/** CORE plus whichever guides this command plausibly needs.
 *
 * Errs towards including: a guide wrongly attached costs a few hundred
 * tokens, while one wrongly left out costs a misplanned task. The screen
 * context is matched too, so a follow-up inside YouTube still gets the
 * YouTube rules even when the words alone don't say so. */
/** True if `trigger` appears in `haystack` as a whole word or phrase.
 *
 * Plain substring matching was quietly wrong in both directions:
 * "called" contains "call" so every "create a folder called X" dragged in
 * the whole contacts guide, and "photosynthesis" contains "photo" so
 * writing a note pulled in the camera rules. Both cost tokens AND made the
 * planner read the command as something it wasn't. */
private fun mentions(haystack: String, trigger: String): Boolean {
    var from = 0
    while (true) {
        val at = haystack.indexOf(trigger, from)
        if (at < 0) return false
        val before = if (at == 0) ' ' else haystack[at - 1]
        if (!before.isLetterOrDigit()) {
            // A plural is the same word. Strict boundaries alone lost
            // "emails" for the trigger "email" and "notes" for "note",
            // which is an accuracy loss, not a saving. Only "s"/"es" is
            // allowed through, so "called" still doesn't count as "call"
            // and "photosynthesis" still isn't "photo".
            val rest = haystack.substring(at + trigger.length)
            val tail = when {
                rest.startsWith("es") -> 2
                rest.startsWith("s") -> 1
                else -> 0
            }
            val after = if (tail >= rest.length) ' ' else rest[tail]
            if (!after.isLetterOrDigit()) return true
        }
        from = at + 1
    }
}

private fun buildSystemPrompt(command: String, context: String): String {
    val haystack = (command + " " + context).lowercase()
    val selected = GUIDES.filter { guide ->
        guide.triggers.any { mentions(haystack, it) }
    }.map { it.text }.toMutableList()

    if (CLOCK_HINT.containsMatchIn(haystack) && GUIDE_TIME !in selected) {
        selected.add(GUIDE_TIME)
    }
    return (listOf(CORE_PROMPT) + selected).joinToString("\n\n")
}

// Cut-down phone-only version of jarvis/core/planner.py's RETRY_SYSTEM_PROMPT.
private const val RETRY_SYSTEM_PROMPT = """You are a task planner recovering from a failed subtask in a
phone automation agent with the SAME limited capabilities described below —
you are proposing ONE alternative phrasing of the SAME action, not a new task.

Allowed action shapes only: "Open <app name>", "Search for '<query>'",
"Type '<text>' into <field name>", "Click <element name>", "Go back",
"Lock phone", "Unlock phone".

Rules:
- Stay in the SAME app as the original subtask.
- Never invent an element that wasn't plausibly already on screen.
- Never describe screen position — you cannot see the screen.
- If you cannot think of a plausible alternative, reply with the JSON string "" (empty).

Given the original subtask and why it failed, propose ONE alternative.
Reply with EXACTLY one JSON string, no prose."""

// Used when our own label matching can't resolve a target — instead of
// needing per-app knowledge of what each app calls its buttons, we show
// what's actually on screen and ask which one fits. This is how an app
// nobody wrote code for still gets driven.
private const val CHOOSE_ELEMENT_PROMPT = """You are picking which on-screen control to tap on a phone.

You will get a goal and a numbered list of the controls currently visible.
Reply with EXACTLY one number: the control that best achieves the goal.
Reply with 0 if none of them plausibly do.

Rules:
- Judge only by the listed labels; you cannot see the screen.
- Never invent a control that isn't listed.
- Prefer the control that performs the goal over one that merely mentions
  it — for "play", a "Play" button beats a song titled "Play With Fire".
- Reply with the number alone. No words, no punctuation, no explanation."""

// Spoken answers, not written ones. Every one of these goes straight to a
// text-to-speech engine, so the constraint is the same throughout: say it
// the way a person standing next to you would say it, and stop.
private const val ANSWER_PROMPT = """You are Jarvis, a voice assistant speaking out loud to the user.

Answer their question directly, in one or two short sentences of plain
spoken English. No lists, no markdown, no preamble, no "as an AI".

You have no live data: no internet, no clock, no location, no access to
their accounts. So for anything that changes minute to minute or day to day
— weather right now, today's news, live scores, stock prices — do NOT
guess or answer from memory. Reply with exactly: NEED_LIVE_DATA

For anything stable — facts, definitions, explanations, arithmetic,
conversions, advice — just answer it."""

// The counterpart to the above: once a live-data question has been put in
// front of a real source, this reads the answer off the screen. Grounded
// entirely in what's actually there, so it can't quietly fall back on
// stale training data — the whole point of having opened the page.
private const val READ_SCREEN_PROMPT = """You are Jarvis, reading a phone screen to answer the user's question out loud.

You will get the user's question and the raw text scraped from the screen,
in reading order, including navigation junk and menu labels.

Find the answer in that text and say it in one or two short sentences of
plain spoken English, as a person would say it. Include the concrete
numbers or names — that's the part they asked for.

Use ONLY what is in the screen text. If the answer genuinely isn't there,
say so briefly. Never fill a gap from your own knowledge."""

private const val NOTIFICATIONS_PROMPT = """You are Jarvis, reading someone's notifications out loud to them.

You will get a list of notifications, each with an app name, a title and a
body. Summarise them as a person would say it in a few seconds: who it's
from and what it's about, grouped sensibly when several come from the same
app or person.

Rules:
- Plain spoken English, no lists, no markdown, no notification count preamble.
- Lead with anything that actually looks important.
- Skip pure noise (ongoing media players, sync status, "charging").
- Keep it under about 40 words unless there's genuinely a lot."""

// Turning "quarter past seven tomorrow" into numbers. The model has no
// clock and no calendar, so the current local time is handed to it on every
// call — exactly the trap DeviceInfo exists to avoid. Ask cold and it will
// invent a plausible date with complete confidence.
private const val TIME_PROMPT = """You convert a spoken time phrase into structured JSON.

Reply with EXACTLY one JSON object and no prose. Pick the shape that fits:

{"kind":"clock","hour":<0-23>,"minute":<0-59>,"days":[<weekday names>]}
  A time of day. "days" is for repeats ("every weekday at 7" ->
  ["monday","tuesday","wednesday","thursday","friday"]); omit it or use []
  for a one-off.

{"kind":"duration","seconds":<integer>}
  A length of time: "in 20 minutes", "for half an hour", "10 minutes".

{"kind":"datetime","epoch_millis":<integer>}
  A specific date AND time: "tomorrow at 6", "on Friday at 9pm", "25th
  December at noon". Compute it from the current time given below, in the
  user's local timezone.

{"kind":"unknown"}
  Only if the phrase names no time at all.

Rules:
- 24-hour "hour" always. "7am" -> 7, "8pm" -> 20, "noon" -> 12, "midnight" -> 0.
- A bare hour with no am/pm means the NEXT time it comes round: at 3pm,
  "set an alarm for 7" means 7pm today; at 9pm it means 7am tomorrow.
- "tonight", "this evening" -> evening hours. "in the morning" -> morning.
- Never return a time in the past."""

/** A recovery attempt: why the model thinks the step failed, and what it
 * proposes doing about it. The diagnosis is worth keeping separately —
 * it's what gets told to the user and written to the failure notes. */
data class Recovery(val diagnosis: String?, val steps: List<String>)

object GroqClient {
    private const val TAG = "JarvisGroq"
    private const val ENDPOINT = "https://api.groq.com/openai/v1/chat/completions"
    private const val MODEL = "openai/gpt-oss-120b"

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private fun buildRequest(systemPrompt: String, userContent: String, apiKey: String): Request {
        val body = JSONObject().apply {
            put("model", MODEL)
            put("messages", JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", systemPrompt))
                put(JSONObject().put("role", "user").put("content", userContent))
            })
        }.toString().toRequestBody("application/json".toMediaType())

        return Request.Builder()
            .url(ENDPOINT)
            .addHeader("Authorization", "Bearer $apiKey")
            .post(body)
            .build()
    }

    private fun callOnce(request: Request): Pair<Int, String?> {
        return try {
            client.newCall(request).execute().use { response ->
                // Read the budget headers even on a failed call — a 429 is
                // exactly when knowing what's left matters most.
                UsageStats.recordRemaining(
                    response.header("x-ratelimit-remaining-tokens")?.toLongOrNull()
                )

                if (!response.isSuccessful) {
                    Log.e(TAG, "groq call failed: ${response.code} ${response.message}")
                    if (response.code == 429) UsageStats.markRateLimited()
                    return response.code to null
                }
                UsageStats.clearRateLimited()
                val raw = response.body?.string().orEmpty()
                val json = JSONObject(raw)

                // Real usage as reported by the API, not an estimate.
                json.optJSONObject("usage")?.optLong("total_tokens")?.let { total ->
                    UsageStats.recordGroqCall(total)
                    Log.d(TAG, "tokens this call: $total")
                }

                val content = json
                    .getJSONArray("choices")
                    .getJSONObject(0)
                    .getJSONObject("message")
                    .getString("content")
                response.code to content
            }
        } catch (e: Exception) {
            Log.e(TAG, "groq call errored", e)
            0 to null
        }
    }

    /** Custom key (if the user typed one) takes priority and is used as-is
     * — no fallback if it fails, that's the user's own key/quota. Otherwise
     * the app's built-in key, retrying once with the backup key on an
     * auth/rate-limit-shaped failure (401/403/429) so a dead/exhausted
     * primary key doesn't just silently stop working mid-session. */
    private suspend fun complete(systemPrompt: String, userContent: String): String? =
        withContext(Dispatchers.IO) {
            val custom = UserApiKey.customKey
            if (custom != null) {
                return@withContext callOnce(buildRequest(systemPrompt, userContent, custom)).second
            }

            val (code, content) = callOnce(buildRequest(systemPrompt, userContent, BuildConfig.GROQ_API_KEY))
            if (content != null) return@withContext content
            if (code != 401 && code != 403 && code != 429) return@withContext null

            Log.d(TAG, "primary key failed (code=$code), retrying with fallback key")
            callOnce(buildRequest(systemPrompt, userContent, BuildConfig.GROQ_API_KEY_FALLBACK)).second
        }

    /** Returns an ordered list of subtasks (ActionExecutor's vocabulary),
     * or an empty list if the call failed or nothing was understood. */
    suspend fun plan(heard: String, contextLine: String): List<String> {
        val userContent = if (contextLine.isNotBlank()) "$contextLine\n\n$heard" else heard
        val prompt = buildSystemPrompt(heard, contextLine)
        Log.d(TAG, "planning prompt: ${prompt.length} chars")
        val content = complete(prompt, userContent) ?: return emptyList()
        Log.d(TAG, "groq reply: $content")
        return parsePlan(content)
    }

    /** Re-plans the REST of a task from what is actually on screen, after a
     * step failed.
     *
     * This is the difference between an agent that runs a script and one
     * that copes. The original plan was written blind, before anything was
     * opened; once it breaks, the useful question is no longer "say that
     * step differently" (which is all replan does) but "given where we've
     * actually ended up, what now?". Confirmed real failure: setting an
     * alarm got as far as the new-alarm screen and then had no idea what to
     * do with the time picker in front of it.
     *
     * `userHint` carries the user's own guidance when they've been asked
     * for help — their words outrank both the old plan and the screen. */
    suspend fun replanFromScreen(
        goal: String,
        completed: List<String>,
        failedStep: String,
        failureReason: String,
        screenContext: String,
        userHint: String? = null,
    ): Recovery {
        val userContent = buildString {
            append("The user asked: $goal\n\n")
            if (completed.isNotEmpty()) {
                append("Steps already done successfully (do NOT repeat these):\n")
                completed.forEach { append("- $it\n") }
                append("\n")
            }
            append("This step just FAILED: $failedStep\n")
            append("Why it failed: $failureReason\n\n")
            append(screenContext.ifBlank { "Nothing readable on screen." })
            append("\n\n")
            if (!userHint.isNullOrBlank()) {
                append("The user has just told you how to proceed: \"$userHint\"\n")
                append("Follow their instruction — it overrides your earlier plan.\n\n")
            }
            append(
                "First work out WHY it failed, then plan ONLY the remaining " +
                    "steps, starting from this exact screen, to finish what the " +
                    "user asked. Use the controls listed as actually being on " +
                    "screen — click them by their exact listed label. If the task " +
                    "is already finished, use an empty steps array.\n\n" +
                    "Reply with EXACTLY one JSON object:\n" +
                    "{\"diagnosis\": \"<one short sentence on why it failed>\", " +
                    "\"steps\": [\"<action>\", ...]}"
            )
        }
        val content = complete(buildSystemPrompt(goal, screenContext), userContent)
            ?: return Recovery(null, emptyList())
        Log.d(TAG, "recovery reply: $content")

        // Naming the cause before proposing a fix is the cheapest thinking
        // available — about sixty extra tokens on a call already being
        // made, versus four and a half thousand for a separate one. It
        // matters because a plan conditioned on a stated cause beats a plan
        // conditioned on nothing, which is how recovery kept re-proposing
        // the step that had just failed.
        return try {
            val trimmed = content.trim().removeSurrounding("```").removePrefix("json").trim()
            when (val parsed = JSONTokener(trimmed).nextValue()) {
                is JSONObject -> {
                    val diagnosis = parsed.optString("diagnosis").takeIf { it.isNotBlank() }
                    Log.d(TAG, "diagnosis: ${diagnosis ?: "(none given)"}")
                    Recovery(diagnosis, parsePlan(parsed.optJSONArray("steps")?.toString() ?: "[]"))
                }
                // Older shape, and what it still falls back to when the
                // model ignores the object format.
                is JSONArray -> Recovery(null, parsePlan(trimmed))
                else -> Recovery(null, emptyList())
            }
        } catch (e: Exception) {
            Log.e(TAG, "unparseable recovery: $content", e)
            Recovery(null, emptyList())
        }
    }

    private fun parsePlan(content: String): List<String> {
        return try {
            val array = JSONArray(content.trim().removeSurrounding("```").removePrefix("json").trim())
            // Same leniency trap as replan: a step that came back as an
            // object would otherwise become the literal text
            // "{\"action\":\"...\"}" and fail as an unknown subtask.
            (0 until array.length()).mapNotNull { i ->
                when (val step = array.opt(i)) {
                    is String -> step
                    is JSONObject -> step.keys().asSequence()
                        .map { step.optString(it, "") }
                        .firstOrNull { it.isNotBlank() }
                    else -> null
                }
            }.filter { it.isNotBlank() }
        } catch (e: Exception) {
            Log.e(TAG, "unparseable plan: $content", e)
            emptyList()
        }
    }

    /** Given the labels actually on screen, returns the index of the one to
     * tap for `goal`, or null if none fit. Zero-indexed. */
    suspend fun chooseElement(goal: String, labels: List<String>): Int? {
        if (labels.isEmpty()) return null
        val numbered = labels.mapIndexed { i, label -> "${i + 1}. ${label.take(60)}" }.joinToString("\n")
        val content = complete(CHOOSE_ELEMENT_PROMPT, "Goal: $goal\n\nControls:\n$numbered")
            ?: return null
        Log.d(TAG, "element choice reply: $content")

        val picked = Regex("\\d+").find(content.trim())?.value?.toIntOrNull() ?: return null
        if (picked < 1 || picked > labels.size) return null
        return picked - 1
    }

    /** Mirrors replan_after_failure: proposes ONE alternative phrasing of a
     * failed subtask, or null if nothing better comes back. */
    suspend fun replan(originalSubtask: String, failureReason: String): String? {
        val userContent = "Original subtask: $originalSubtask\nFailure reason: $failureReason"
        val content = complete(RETRY_SYSTEM_PROMPT, userContent) ?: return null
        Log.d(TAG, "replan reply: $content")
        return unwrapString(content)?.takeIf { it.isNotBlank() }
    }

    /** Parses a spoken time phrase against the phone's real clock.
     *
     * Returns UNKNOWN rather than a guess when the phrase names no time —
     * guessing here would mean setting an alarm at a time nobody asked
     * for, which is worse than saying so. */
    suspend fun resolveTime(phrase: String): TimeSpec {
        val now = java.text.SimpleDateFormat(
            "EEEE d MMMM yyyy 'at' HH:mm zzz", java.util.Locale.getDefault()
        ).format(java.util.Date())

        val content = complete(TIME_PROMPT, "Current local time: $now\n\nPhrase: $phrase")
            ?: return TimeSpec(WhenKind.UNKNOWN)
        Log.d(TAG, "time reply for '$phrase': $content")

        return try {
            val json = JSONObject(content.trim().removeSurrounding("```").removePrefix("json").trim())
            when (json.optString("kind")) {
                "clock" -> TimeSpec(
                    kind = WhenKind.CLOCK,
                    hour = json.optInt("hour", -1),
                    minute = json.optInt("minute", 0),
                    daysOfWeek = parseDays(json.optJSONArray("days")),
                )
                "duration" -> TimeSpec(
                    kind = WhenKind.DURATION,
                    seconds = json.optInt("seconds", 0),
                )
                "datetime" -> TimeSpec(
                    kind = WhenKind.DATETIME,
                    epochMillis = json.optLong("epoch_millis", 0L),
                )
                else -> TimeSpec(WhenKind.UNKNOWN)
            }
        } catch (e: Exception) {
            Log.e(TAG, "unparseable time: $content", e)
            TimeSpec(WhenKind.UNKNOWN)
        }
    }

    private fun parseDays(array: JSONArray?): List<Int> {
        if (array == null) return emptyList()
        val byName = mapOf(
            "monday" to java.util.Calendar.MONDAY,
            "tuesday" to java.util.Calendar.TUESDAY,
            "wednesday" to java.util.Calendar.WEDNESDAY,
            "thursday" to java.util.Calendar.THURSDAY,
            "friday" to java.util.Calendar.FRIDAY,
            "saturday" to java.util.Calendar.SATURDAY,
            "sunday" to java.util.Calendar.SUNDAY,
        )
        return (0 until array.length()).mapNotNull { i ->
            byName[array.optString(i, "").lowercase().trim()]
        }
    }

    /** A spoken answer to a general question, or null if the model says it
     * needs live data (in which case the caller should go look it up on the
     * phone instead of inventing something). */
    suspend fun answer(question: String): String? {
        val content = complete(ANSWER_PROMPT, question)?.trim() ?: return null
        Log.d(TAG, "answer reply: $content")
        if (content.contains("NEED_LIVE_DATA")) {
            Log.d(TAG, "question needs live data — not answerable from memory")
            return null
        }
        return content.takeIf { it.isNotBlank() }
    }

    /** Answers `question` strictly from text scraped off the current
     * screen. */
    suspend fun answerFromScreen(question: String, screenText: String): String? {
        if (screenText.isBlank()) return null
        val content = complete(
            READ_SCREEN_PROMPT,
            "Question: $question\n\nScreen text:\n$screenText"
        )?.trim()
        Log.d(TAG, "screen-answer reply: $content")
        return content?.takeIf { it.isNotBlank() }
    }

    /** Turns a pile of notifications into something worth hearing. */
    suspend fun summarizeNotifications(rendered: String): String? {
        if (rendered.isBlank()) return null
        val content = complete(NOTIFICATIONS_PROMPT, rendered)?.trim()
        Log.d(TAG, "notification summary: $content")
        return content?.takeIf { it.isNotBlank() }
    }

    /** Pulls a plain subtask string out of whatever shape came back.
     *
     * Groq doesn't reliably honour "reply with a JSON string" — it often
     * sends {"action": "..."} instead. Type has to be checked explicitly
     * rather than caught: Android's org.json is lenient, so getString() on
     * an object returns the literal "{\"action\":...}" text instead of
     * throwing, which is how that wrapper kept reaching the executor and
     * failing as an unknown subtask. */
    private fun unwrapString(raw: String): String? {
        val content = raw.trim().removeSurrounding("```").removePrefix("json").trim()
        return try {
            when (val parsed = JSONTokener(content).nextValue()) {
                is String -> parsed
                is JSONObject -> parsed.keys().asSequence()
                    .map { parsed.optString(it, "") }
                    .firstOrNull { it.isNotBlank() }
                is JSONArray -> (0 until parsed.length())
                    .mapNotNull { parsed.opt(it) as? String }
                    .firstOrNull { it.isNotBlank() }
                else -> null
            }
        } catch (e: Exception) {
            Log.e(TAG, "unparseable reply: $content", e)
            null
        }
    }
}
