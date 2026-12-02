package com.jarvis.mobile

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

data class ActionResult(val ok: Boolean, val message: String, val mayHaveCompleted: Boolean = false)

/** One possible on-screen match for a spoken name — see findCandidates. */
data class Candidate(val label: String, val node: AccessibilityNodeInfo)

/** What a search result actually is, so "play the first video" doesn't tap
 * an ad or a playlist. Inferred from the row's accessibility label, which
 * is the only type information available without understanding the app. */
enum class ResultKind { VIDEO, PLAYLIST, AD, UNKNOWN }

private val DURATION_REGEX = Regex("\\b\\d{1,2}:\\d{2}\\b")
private val VIDEO_COUNT_REGEX = Regex("\\b\\d+\\s+videos?\\b")
private val AD_REGEX = Regex("\\b(sponsored|advertisement|promoted|ad)\\b")

// Call-to-action wording that only appears on promoted results — a real
// video row never offers to install or take you to a website.
private val AD_CTA_REGEX =
    Regex("\\b(install now|install|learn more|visit site|shop now|sign up|download now|order now)\\b")

/** Best-effort classification of a search result row.
 *
 * Must be given the row's WHOLE subtree text, not just the clickable
 * container's own label — confirmed real failure: YouTube renders the
 * "Sponsored" badge as a child view, so the container's contentDescription
 * alone looks exactly like an ordinary video and an ad got played. Video
 * ads also carry a duration, so duration can't be used to rule them out;
 * only the badge/CTA wording distinguishes them. */
internal fun classifyResult(subtreeText: String): ResultKind {
    val l = subtreeText.lowercase()
    if (AD_REGEX.containsMatchIn(l) || AD_CTA_REGEX.containsMatchIn(l)) return ResultKind.AD
    if ("playlist" in l || "album" in l || VIDEO_COUNT_REGEX.containsMatchIn(l)) return ResultKind.PLAYLIST
    if (Regex("\\bmix\\b").containsMatchIn(l)) return ResultKind.PLAYLIST
    if (DURATION_REGEX.containsMatchIn(l)) return ResultKind.VIDEO
    return ResultKind.UNKNOWN
}

private val IMAGE_CLASSES = setOf(
    "android.widget.ImageView", "android.widget.ImageButton"
)
private val INPUT_CLASSES = setOf(
    "android.widget.EditText", "android.widget.AutoCompleteTextView"
)
private val PUNCT_REGEX = Regex("[^\\w\\s]")

// Controls that also answer to "search" but can't be typed into. Confirmed
// real failure: on YouTube's results screen the plain "Search" magnifier is
// gone, so a search for a matching element landed on "Search with your
// voice", which opened the voice overlay — and then there was no text field
// to type into at all.
internal val NON_TEXT_SEARCH_CONTROLS =
    listOf("voice", "microphone", "mic", "speak", "camera", "lens", "scan")

// Where the numeric PIN keypad sits, as fractions of the screen. Used to
// tap it without being able to see it — the secure keyguard is hidden from
// accessibility, so position is the only handle we have. Defaults suit a
// standard One UI bouncer; adjust if taps land off-target, and check the
// logged coordinates against where the keys actually are.
private const val PIN_PAD_LEFT = 0.25f      // centre of the left column
private const val PIN_PAD_COL_STEP = 0.25f  // gap between column centres
private const val PIN_PAD_TOP = 0.52f       // centre of the "1 2 3" row
private const val PIN_PAD_ROW_STEP = 0.12f  // gap between row centres

// Below this (0-100 scale), a fuzzy match is noise rather than a real
// match — mirrors android_tree.py's FUZZY_MATCH_THRESHOLD (70, rapidfuzz's
// WRatio scale); using the same number here since both aim for "obviously
// the same word, minor STT noise" rather than genuinely different text.
internal const val FUZZY_MATCH_THRESHOLD = 70

internal fun levenshtein(a: String, b: String): Int {
    if (a == b) return 0
    if (a.isEmpty()) return b.length
    if (b.isEmpty()) return a.length
    val prev = IntArray(b.length + 1) { it }
    val curr = IntArray(b.length + 1)
    for (i in 1..a.length) {
        curr[0] = i
        for (j in 1..b.length) {
            curr[j] = if (a[i - 1] == b[j - 1]) prev[j - 1]
            else 1 + minOf(prev[j], curr[j - 1], prev[j - 1])
        }
        for (j in 0..b.length) prev[j] = curr[j]
    }
    return prev[b.length]
}

/** 0-100 similarity: how much of the longer string's length is unchanged
 * edit distance, sliding the shorter query over windows of the longer
 * label so a short name still scores well against a long sentence
 * containing it with noise (roughly what rapidfuzz's partial-ratio does). */
internal fun fuzzyScore(query: String, label: String): Int {
    if (query.isEmpty() || label.isEmpty()) return 0
    if (label.length <= query.length) {
        val dist = levenshtein(query, label)
        return (100 * (1.0 - dist.toDouble() / query.length)).toInt().coerceAtLeast(0)
    }
    var best = 0
    val step = maxOf(1, query.length / 2)
    var i = 0
    while (i + query.length <= label.length) {
        val window = label.substring(i, i + query.length)
        val dist = levenshtein(query, window)
        val score = (100 * (1.0 - dist.toDouble() / query.length)).toInt().coerceAtLeast(0)
        if (score > best) best = score
        i += step
    }
    return best
}

// Mirrors jarvis/core/android_tree.py's _normalize — strips punctuation and
// collapses whitespace so "K.VISHAL SR DIGI" and "k vishal sr digi" compare
// equal (voice/typed input rarely matches on-screen punctuation exactly).
fun normalize(text: String): String =
    Regex("\\s+").replace(PUNCT_REGEX.replace(text.lowercase(), " "), " ").trim()

private data class RawNode(
    val node: AccessibilityNodeInfo,
    val text: String,
    val className: String,
    val matchedViaText: Boolean,
)

class CommandAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "JarvisAccessibility"
        var instance: CommandAccessibilityService? = null
            private set
    }

    private val snapshots = SnapshotRegistry<AccessibilityNodeInfo>()

    private fun controlLabel(node: AccessibilityNodeInfo): String =
        (node.contentDescription?.toString()?.takeIf { it.isNotBlank() }
            ?: node.hintText?.toString()?.takeIf { it.isNotBlank() }
            ?: if (node.isEditable) "text input" else node.text?.toString().orEmpty()).trim()

    private fun screenNodes(): List<AccessibilityNodeInfo> {
        val root = rootInActiveWindow ?: return emptyList()
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (nodes.size >= 600 || depth > 40) return
            if (node.isVisibleToUser) nodes.add(node)
            for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it, depth + 1) }
        }
        walk(root, 0)
        return nodes
    }

    private fun fingerprint(nodes: List<AccessibilityNodeInfo>): String {
        val state = buildString {
            append(resources.configuration.orientation)
            nodes.forEach { node ->
                val bounds = Rect().also { node.getBoundsInScreen(it) }
                append('|').append(node.windowId).append(node.packageName).append(node.viewIdResourceName)
                append(node.className).append(bounds.toShortString()).append(node.isEnabled)
                append(node.isChecked).append(node.isSelected).append(node.isFocused)
                if (!node.isPassword) append(node.text).append(node.contentDescription).append(node.hintText)
            }
        }
        return java.security.MessageDigest.getInstance("SHA-256").digest(state.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    fun captureSnapshot(): ScreenSnapshot {
        val nodes = screenNodes()
        val targets = nodes.filter { node ->
            node.isEnabled && !node.isPassword && (node.isClickable || node.isEditable ||
                ((node.text?.isNotBlank() == true || node.contentDescription?.isNotBlank() == true) && node.parent?.isClickable == true))
        }.take(40)
        val refs = targets.mapIndexed { index, node -> "n${index + 1}" to node }.toMap()
        val id = snapshots.register(fingerprint(nodes), refs)
        return ScreenSnapshot(id, currentPackage(), refs.map { (ref, node) ->
            ScreenControl(ref, controlLabel(node), node.className?.toString()?.substringAfterLast('.').orEmpty(),
                node.viewIdResourceName.orEmpty(), node.isEditable)
        })
    }

    /** A cache key for the screen's control structure, excluding typed values and message contents. */
    fun actionContextKey(): String {
        val structure = screenNodes().filter { it.isClickable || it.isEditable }.take(80).joinToString("|") {
            "${it.className}:${it.viewIdResourceName}:${it.isEditable}:${it.contentDescription}:${it.hintText}"
        }
        return java.security.MessageDigest.getInstance("SHA-256").digest(structure.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    fun clickLearned(selector: LearnedSelector): ActionResult {
        val snapshot = captureSnapshot()
        val matches = snapshot.controls.filter { control ->
            control.role == selector.role && if (selector.resourceId.isNotBlank()) {
                control.resourceId == selector.resourceId && control.label == selector.label
            } else control.label == selector.label
        }
        val control = matches.singleOrNull() ?: return ActionResult(false, "remembered control is missing or ambiguous")
        return clickSnapshot(snapshot.id, control.ref)
    }

    fun clickSnapshot(id: Long, ref: String): ActionResult {
        val node = snapshots.resolve(id, ref, fingerprint(screenNodes()))
            ?: return ActionResult(false, "stale or unknown screen reference — inspect a fresh snapshot")
        if (!node.refresh() || !node.isVisibleToUser || !node.isEnabled) {
            return ActionResult(false, "control is no longer available")
        }
        snapshots.invalidate()
        return click(node)
    }

    fun snapshotControlName(id: Long, ref: String): String? =
        snapshots.resolve(id, ref, fingerprint(screenNodes()))?.let {
            controlLabel(it) + " " + it.viewIdResourceName.orEmpty()
        }

    fun whatsappRecipient(): String? =
        findByResourceId("com.whatsapp:id/conversation_contact_name")?.text?.toString()

    fun whatsappDraft(): String? =
        (findByResourceId("com.whatsapp:id/entry") ?: findEditText("message"))?.let { it.text?.toString().orEmpty() }

    suspend fun typeSnapshot(id: Long, ref: String, text: String): ActionResult {
        val node = snapshots.resolve(id, ref, fingerprint(screenNodes()))
            ?: return ActionResult(false, "stale or unknown screen reference — inspect a fresh snapshot")
        if (!node.refresh() || !node.isEditable || !node.isEnabled || node.isPassword || !node.isVisibleToUser) {
            return ActionResult(false, "reference is not an available text field")
        }
        snapshots.invalidate()
        val ok = setText(node, text)
        delay(500)
        return ActionResult(ok, if (ok) "typed into selected field" else "selected field rejected text")
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.d(TAG, "accessibility service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {
        Log.d(TAG, "accessibility service interrupted")
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun currentPackage(): String = rootInActiveWindow?.packageName?.toString() ?: ""

    /** Full tree dump for debugging — unlike dumpNodes/findElement, this
     * includes nodes with NO text/contentDescription at all (bare icon
     * buttons), since those are otherwise completely invisible to our
     * text-based matching and the only way to find them is to see the
     * whole structure: className, resource id, clickable, bounds. */
    fun dumpFullTreeForDebug(): String {
        val root = rootInActiveWindow ?: return "(no active window)"
        val lines = mutableListOf<String>()
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            val indent = "  ".repeat(depth)
            val text = node.text?.toString().orEmpty()
            val desc = node.contentDescription?.toString().orEmpty()
            val cls = node.className?.toString()?.substringAfterLast('.').orEmpty()
            val id = node.viewIdResourceName?.substringAfterLast('/').orEmpty()
            val bounds = android.graphics.Rect().also { node.getBoundsInScreen(it) }
            lines.add(
                "$indent$cls id=$id text=\"$text\" desc=\"$desc\" " +
                    "clickable=${node.isClickable} bounds=$bounds"
            )
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { walk(it, depth + 1) }
            }
        }
        walk(root, 0)
        return lines.joinToString("\n")
    }

    private fun dumpNodes(excludeInputs: Boolean): List<RawNode> {
        val root = rootInActiveWindow ?: return emptyList()
        val out = mutableListOf<RawNode>()
        fun walk(node: AccessibilityNodeInfo) {
            val className = node.className?.toString() ?: ""
            if (!(excludeInputs && className in INPUT_CLASSES)) {
                val text = node.text?.toString()
                val desc = node.contentDescription?.toString()
                if (!text.isNullOrBlank()) {
                    out.add(RawNode(node, text, className, matchedViaText = true))
                } else if (!desc.isNullOrBlank()) {
                    // Samsung/TalkBack often appends a role after a comma
                    // ("SIM card 1 call, Button", "Video call, Button") —
                    // confirmed real case: this broke exact-label matching
                    // against KNOWN_ACTIONS's plain "SIM card 1 call" and
                    // fell through to fuzzy matching, which then picked the
                    // wrong same-length button ("Video call" instead of the
                    // real call button). Strip the role suffix before it's
                    // ever used for matching.
                    val label = desc.substringBefore(",").trim().ifBlank { desc }
                    out.add(RawNode(node, label, className, matchedViaText = false))
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { walk(it) }
            }
        }
        walk(root)
        return out
    }

    /** Mirrors android_tree.py's find_element: exact substring match on
     * normalized text first (fast, correct whenever labels agree); if
     * nothing matches, falls back to fuzzy scoring against every visible
     * element (handles speech-to-text mismatches like "vishnu kmt" vs the
     * real "Vishnu Kmit") — same two-stage shape as desktop's rapidfuzz
     * fallback, just an edit-distance ratio instead of WRatio since there's
     * no fuzzy-match library on Android. */
    fun findElement(
        nameContains: String,
        excludeInputs: Boolean = true,
        excludeLabels: List<String> = emptyList(),
    ): AccessibilityNodeInfo? {
        val queryNorm = normalize(nameContains)
        val all = dumpNodes(excludeInputs).filter { raw ->
            val label = raw.text.lowercase()
            excludeLabels.none { it in label }
        }

        val exact = all.filter { normalize(it.text).contains(queryNorm) }
        if (exact.isNotEmpty()) return rankCandidates(exact, queryNorm)

        if (all.isEmpty()) return null
        val scored = all.map { it to fuzzyScore(queryNorm, normalize(it.text)) }
            .filter { it.second >= FUZZY_MATCH_THRESHOLD }
        if (scored.isEmpty()) return null
        val bestScore = scored.maxOf { it.second }
        val fuzzyCandidates = scored.filter { it.second == bestScore }.map { it.first }
        return rankCandidates(fuzzyCandidates, queryNorm)
    }

    private fun rankCandidates(candidates: List<RawNode>, queryNorm: String): AccessibilityNodeInfo {
        val sorted = candidates.sortedBy { kotlin.math.abs(normalize(it.text).length - queryNorm.length) }
        sorted.firstOrNull { it.matchedViaText && it.className !in IMAGE_CLASSES }?.let { return it.node }
        sorted.firstOrNull { it.className !in IMAGE_CLASSES }?.let { return it.node }
        return sorted.first().node
    }

    /** Mirrors find_element_exact: normalized text/description EQUALS label. */
    fun findElementExact(label: String, excludeInputs: Boolean = true): AccessibilityNodeInfo? {
        val labelNorm = normalize(label)
        return dumpNodes(excludeInputs).firstOrNull { normalize(it.text) == labelNorm }?.node
    }

    /** Every DISTINCT on-screen row loosely matching a name, rather than
     * findElement's single best guess. A contact search legitimately
     * returns several people ("Prudvi Sr Digi" and "Prudvi Kmit"), and
     * silently picking one is how you call the wrong person — this lets
     * the caller read the options out and ask which was meant.
     *
     * Dedupes by normalized label because a name typically appears many
     * times on one screen (the contact row plus every recent-calls entry
     * for that same person), and skips long blobs, which are message/note
     * previews containing the name rather than a row for that person. */
    fun findCandidates(nameContains: String, limit: Int = 4): List<Candidate> {
        val queryNorm = normalize(nameContains)
        if (queryNorm.isEmpty()) return emptyList()

        val seen = mutableSetOf<String>()
        val out = mutableListOf<Candidate>()
        for (raw in dumpNodes(excludeInputs = true)) {
            if (raw.className in IMAGE_CLASSES) continue
            val label = raw.text.trim()
            if (label.length > 60) continue
            val labelNorm = normalize(label)
            if (!labelNorm.contains(queryNorm)) continue
            if (!seen.add(labelNorm)) continue
            out.add(Candidate(label, raw.node))
            if (out.size >= limit) break
        }
        return out
    }

    /** Walks the FULL tree (not dumpNodes, which drops any node with no
     * text/description at all) for every EditText/AutoCompleteTextView —
     * an empty input field (the normal state of a blank note body, an
     * unfilled search box before typing, etc.) has blank text by
     * definition, so dumpNodes-based lookups can never see it. Confirmed
     * real failure: typing into a fresh Samsung Notes body failed with
     * "no text input found" even though the field was clearly on screen,
     * because dumpNodes silently excluded it before the className filter
     * ever ran. */
    private fun allInputNodes(): List<AccessibilityNodeInfo> {
        val root = rootInActiveWindow ?: return emptyList()
        val out = mutableListOf<AccessibilityNodeInfo>()
        fun walk(node: AccessibilityNodeInfo) {
            if (node.isVisibleToUser && node.isEnabled && !node.isPassword &&
                (node.isEditable || node.className?.toString() in INPUT_CLASSES)) out.add(node)
            for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it) }
        }
        walk(root)
        return out
    }

    private fun findEditText(fieldHint: String): AccessibilityNodeInfo? {
        val hint = fieldHint.lowercase()
        return allInputNodes().filter { node ->
            val text = node.text?.toString().orEmpty()
            val desc = node.contentDescription?.toString().orEmpty()
            text.lowercase().contains(hint) || desc.lowercase().contains(hint) ||
                node.hintText?.toString()?.lowercase()?.contains(hint) == true ||
                (node.viewIdResourceName?.lowercase()?.contains(hint) == true)
        }.singleOrNull()
    }

    private fun clickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo {
        var current: AccessibilityNodeInfo? = node
        while (current != null) {
            if (current.isClickable) return current
            current = current.parent
        }
        return node
    }

    fun click(node: AccessibilityNodeInfo): ActionResult {
        val target = clickableAncestor(node)
        val ok = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        return ActionResult(ok, if (ok) "clicked" else "click action failed")
    }

    fun tapText(textContains: String): ActionResult {
        val el = findElement(textContains) ?: return ActionResult(false, "no element found matching '$textContains'")
        return click(el)
    }

    fun tapExact(label: String): ActionResult {
        val el = findElementExact(label) ?: return ActionResult(false, "no element found with exact label '$label'")
        return click(el)
    }

    private fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    /** Mirrors type_into: many apps (confirmed on WhatsApp, per desktop
     * notes) render a search bar as a plain TextView with placeholder text
     * until tapped — no EditText exists until then. Look for an already-
     * editable match first; if none, tap whatever matches by name and
     * retry. */
    suspend fun typeInto(fieldHint: String, text: String): ActionResult {
        findEditText(fieldHint)?.let { el ->
            val ok = setText(el, text)
            delay(500)
            return if (ok) ActionResult(true, "typed into field matching '$fieldHint'")
            else ActionResult(false, "typeInto failed for '$fieldHint'")
        }

        // Exactly one text field on screen and we've been asked to type —
        // it's that one, whatever it's labelled. Covers re-searching from a
        // results screen, where the box already holds the previous query
        // (so the hint doesn't match its text) but is right there ready.
        allInputNodes().singleOrNull()?.let { onlyField ->
            val ok = setText(onlyField, text)
            delay(500)
            if (ok) return ActionResult(true, "typed into the only text field on screen")
        }

        // Tapping a mic/camera-search control here would open an overlay
        // with no text field, stranding the whole plan.
        val tapTarget = findElement(fieldHint, excludeLabels = NON_TEXT_SEARCH_CONTROLS)
        if (tapTarget != null) {
            val tapResult = click(tapTarget)
            if (tapResult.ok) {
                delay(1000)
                val el = findEditText(fieldHint) ?: allInputNodes().singleOrNull()
                if (el != null) {
                    val ok = setText(el, text)
                    return if (ok) ActionResult(true, "typed into field matching '$fieldHint' (after tap)")
                    else ActionResult(false, "typeInto failed after tap for '$fieldHint'")
                }
            }
        }

        // Ambiguous fields go to snapshot-based selection in ActionExecutor;
        // never silently type into the first of several fields.
        return ActionResult(false, "no unambiguous text input found matching '$fieldHint'")
    }

    fun pressBack(): ActionResult {
        val ok = performGlobalAction(GLOBAL_ACTION_BACK)
        return ActionResult(ok, if (ok) "pressed back" else "back action failed")
    }

    /** Taps a screen position. Needed for the vision fallback, which
     * locates things by bounding box rather than by node — there is no
     * AccessibilityNodeInfo to call performAction on. */
    suspend fun tapAt(x: Float, y: Float): ActionResult {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        val ok = suspendCancellableCoroutine { cont ->
            val dispatched = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }
                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                null,
            )
            if (!dispatched && cont.isActive) cont.resume(false)
        }
        return ActionResult(ok, if (ok) "tapped at ($x, $y)" else "tap gesture failed")
    }

    fun screenSize(): Pair<Int, Int> {
        val metrics = applicationContext.resources.displayMetrics
        return metrics.widthPixels to metrics.heightPixels
    }

    /** Presses the keyboard's search/go key on a text field. ACTION_SET_TEXT
     * fills a field but never submits it — fine for WhatsApp/dialer, whose
     * lists filter as you type, but YouTube shows nothing until the search
     * is actually submitted. */
    fun submitTextInput(): ActionResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return ActionResult(false, "IME enter needs Android 11+")
        }
        val inputs = allInputNodes()
        val field = inputs.firstOrNull { it.isFocused } ?: inputs.firstOrNull()
            ?: return ActionResult(false, "no text field to submit")
        val ok = field.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        return ActionResult(ok, if (ok) "submitted search" else "IME enter failed")
    }

    /** Taps the first real result below the header — the mobile equivalent
     * of desktop planner.py's "Click the first result/video/link". A search
     * result can't be matched by text (we don't know the video's title in
     * advance), so this picks positionally instead: the topmost clickable
     * item that carries a substantial label, skipping the toolbar and
     * search bar that sit above the results.
     *
     * Position alone isn't enough though — the top slot is frequently a
     * sponsored result or a playlist rather than the video the user asked
     * for. Results are classified from their label (see classifyResult) so
     * ads are always skipped and `prefer` can steer between a single video
     * and a playlist. */
    fun clickFirstResult(prefer: ResultKind? = ResultKind.VIDEO, minTopPx: Int = 250): ActionResult {
        val root = rootInActiveWindow ?: return ActionResult(false, "no active window")

        data class Result(val top: Int, val kind: ResultKind, val label: String, val node: AccessibilityNodeInfo)
        val items = mutableListOf<Result>()

        fun walk(node: AccessibilityNodeInfo) {
            val text = node.text?.toString().orEmpty()
            val desc = node.contentDescription?.toString().orEmpty()
            val ownLabel = (if (text.isNotBlank()) text else desc).trim()
            // Short labels are chrome ("Filters", "Home"); real result rows
            // carry a title, and usually channel/duration too.
            if (node.isClickable && ownLabel.length >= 8) {
                val bounds = android.graphics.Rect().also { node.getBoundsInScreen(it) }
                if (bounds.top >= minTopPx && bounds.height() > 0) {
                    // Classify on the whole row, since the "Sponsored" badge
                    // lives in a child view rather than the row's own label.
                    val full = subtreeText(node)
                    items.add(Result(bounds.top, classifyResult(full), ownLabel, node))
                }
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it) }
        }
        walk(root)

        val byPosition = items.sortedBy { it.top }
        byPosition.take(6).forEach {
            Log.d(TAG, "result: ${it.kind} | ${it.label.take(70)}")
        }

        // Never an ad, whatever else happens.
        val usable = byPosition.filter { it.kind != ResultKind.AD }
        if (usable.isEmpty()) return ActionResult(false, "no non-ad result items found on screen")

        // Look a few rows down for the kind actually wanted rather than
        // settling for whatever sits on top — the first slot is regularly
        // a promo or a playlist when a plain video was asked for.
        val preferred = prefer?.let { wanted -> usable.firstOrNull { it.kind == wanted } }
        // A row we couldn't classify is a weaker choice than a confirmed
        // video, but better than nothing if that's all there is.
        val chosen = preferred
            ?: usable.firstOrNull { it.kind != ResultKind.UNKNOWN }
            ?: usable.first()

        Log.d(TAG, "clicking ${chosen.kind}: ${chosen.label.take(70)}")
        val result = click(chosen.node)
        if (!result.ok) return result
        return ActionResult(
            true,
            if (preferred == null && prefer != null) {
                "clicked first ${chosen.kind} (no $prefer on screen)"
            } else {
                "clicked first ${chosen.kind}"
            },
        )
    }

    /** Mirrors open_app: idempotent (skip relaunch if already foreground,
     * since that can reset in-progress app state), then verifies the
     * foreground package actually changed. */
    suspend fun openApp(packageName: String): ActionResult {
        if (currentPackage() == packageName) {
            return ActionResult(true, "$packageName already open, skipped re-launch")
        }
        val launchIntent = applicationContext.packageManager.getLaunchIntentForPackage(packageName)
            ?: return ActionResult(false, "'$packageName' not installed on this device")
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        applicationContext.startActivity(launchIntent)
        delay(3000)

        val actual = currentPackage()
        return if (actual == packageName) ActionResult(true, "opened $packageName")
        else ActionResult(false, "'$packageName' did not open — foreground app is '$actual'")
    }

    /** Mirrors android_tree.py's is_locked: detected by 'keyguard_'-prefixed
     * resource IDs or the literal text 'Device locked' — confirmed live on
     * Samsung One UI; other OEM lock screens may need updating. Walks the
     * FULL tree (not dumpNodes) since keyguard elements often have no
     * text/description, only a resource id. */
    fun isLocked(): Boolean {
        // Ask the system directly. The tree-scraping below was never a good
        // way to answer this — a secure lock screen deliberately exposes
        // nothing to accessibility, so "no keyguard nodes visible" was being
        // read as "unlocked" when it actually meant "can't see anything",
        // which is why unlock kept reporting the phone was already open.
        applicationContext.getSystemService(android.app.KeyguardManager::class.java)?.let {
            return it.isKeyguardLocked
        }

        val root = rootInActiveWindow ?: return false
        var found = false
        fun walk(node: AccessibilityNodeInfo) {
            if (found) return
            val resource = node.viewIdResourceName?.lowercase().orEmpty()
            val text = node.text?.toString().orEmpty()
            if ("keyguard" in resource || "bouncer" in resource || text == "Device locked") {
                found = true
                return
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { walk(it) }
            }
        }
        walk(root)
        return found
    }

    /** Captures the screen as a PNG. Accessibility services can do this
     * directly (API 30+) with no MediaProjection consent dialog, which is
     * what makes a vision fallback usable hands-free.
     *
     * Only needed when the accessibility tree is uninformative — apps that
     * draw their own UI expose nothing to read, so pixels are the only
     * remaining option. */
    suspend fun captureScreenshotPng(): ByteArray? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            Log.d(TAG, "screenshot needs Android 11+")
            return null
        }
        val bitmap = captureScreenshotBitmap11() ?: return null
        return try {
            java.io.ByteArrayOutputStream().use { out ->
                // Keep screenshot and display coordinates identical for local OCR
                // and hosted grounding; downscaling used to halve OCR tap positions.
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private var lastScreenshotAt = 0L

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private suspend fun captureScreenshotBitmap11(): android.graphics.Bitmap? {
        val wait = 350L - (android.os.SystemClock.elapsedRealtime() - lastScreenshotAt)
        if (wait > 0) delay(wait)
        lastScreenshotAt = android.os.SystemClock.elapsedRealtime()
        return suspendCancellableCoroutine { cont ->
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY, applicationContext.mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val hardware = android.graphics.Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                        val software = try {
                            hardware?.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                        } finally {
                            hardware?.recycle()
                            result.hardwareBuffer.close()
                        }
                        if (cont.isActive) cont.resume(software) else software?.recycle()
                    }
                    override fun onFailure(errorCode: Int) {
                        Log.w(TAG, "screenshot unavailable: $errorCode")
                        if (cont.isActive) cont.resume(null)
                    }
                },
            )
        }
    }

    /** A short description of what's on screen right now, for the planner.
     *
     * Without this the planner only ever sees the words spoken, so a
     * follow-up that refers to the current screen ("press enter", "click
     * that", "scroll down") gets treated as a brand new goal — confirmed
     * real failure: "press enter" after a search became a search FOR the
     * words "press enter". Kept deliberately short; it rides along on every
     * planning call. */
    fun screenSummary(maxLabels: Int = 10): String {
        val pkg = currentPackage()
        if (pkg.isBlank()) return ""
        val labels = interactiveElements(limit = maxLabels)
            .joinToString(", ") { it.label.take(28) }
        val typing = allInputNodes().any { it.isFocused }
        return buildString {
            append("Current app: $pkg")
            if (typing) append("; a text field is focused")
            if (labels.isNotBlank()) append("; on screen: $labels")
        }
    }

    /** Every tappable thing on screen, numbered top-to-bottom — the input
     * for asking a model "which of these should I tap?" when none of our
     * own matching worked.
     *
     * This is what lets an app we've never written a line of code for still
     * be driven: instead of needing to know that Apple Music calls its
     * button "Play" and Spotify calls it something else, we hand over the
     * actual list and let the choice be made against what's really there.
     *
     * Includes labelled nodes that aren't themselves clickable, since their
     * clickable ancestor is what click() ends up tapping anyway — the
     * label usually sits on a child TextView, not the touch target. */
    fun interactiveElements(limit: Int = 30): List<Candidate> {
        val root = rootInActiveWindow ?: return emptyList()
        data class Entry(val top: Int, val left: Int, val label: String, val node: AccessibilityNodeInfo)
        val found = mutableListOf<Entry>()

        fun hasClickableAncestor(node: AccessibilityNodeInfo): Boolean {
            var current: AccessibilityNodeInfo? = node
            var hops = 0
            while (current != null && hops < 6) {
                if (current.isClickable) return true
                current = current.parent
                hops++
            }
            return false
        }

        fun walk(node: AccessibilityNodeInfo) {
            val text = node.text?.toString().orEmpty()
            val desc = node.contentDescription?.toString().orEmpty()
            val label = (if (text.isNotBlank()) text else desc).trim()
            if (label.isNotBlank() && label.length <= 80 && hasClickableAncestor(node)) {
                val bounds = android.graphics.Rect().also { node.getBoundsInScreen(it) }
                if (bounds.height() > 0 && bounds.width() > 0) {
                    found.add(Entry(bounds.top, bounds.left, label, node))
                }
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it) }
        }
        walk(root)

        val seen = mutableSetOf<String>()
        return found
            .sortedWith(compareBy({ it.top }, { it.left }))
            .filter { seen.add(normalize(it.label)) }
            .take(limit)
            .map { Candidate(it.label, it.node) }
    }

    /** All text and descriptions inside a node, flattened. A result row's
     * meaning is spread across its children (title, channel, duration, and
     * crucially the "Sponsored" badge), so judging the row requires reading
     * the whole thing, not just the container's own label. Bounded in depth
     * and length since this runs over every candidate row on screen. */
    private fun subtreeText(node: AccessibilityNodeInfo, maxChars: Int = 400): String {
        val sb = StringBuilder()
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (sb.length >= maxChars || depth > 6) return
            n.text?.toString()?.takeIf { it.isNotBlank() }?.let { sb.append(it).append(' ') }
            n.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { sb.append(it).append(' ') }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1) }
        }
        walk(node, 0)
        return sb.toString().trim()
    }

    private fun findByResourceId(resourceId: String): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        var result: AccessibilityNodeInfo? = null
        fun walk(node: AccessibilityNodeInfo) {
            if (result != null) return
            if (node.viewIdResourceName == resourceId) {
                result = node
                return
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { walk(it) }
            }
        }
        walk(root)
        return result
    }

    private suspend fun swipeUp() {
        val metrics = applicationContext.resources.displayMetrics
        val width = metrics.widthPixels.toFloat()
        val height = metrics.heightPixels.toFloat()
        val path = Path().apply {
            moveTo(width / 2f, height * 0.8f)
            lineTo(width / 2f, height * 0.2f)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 300))
            .build()
        suspendCancellableCoroutine<Unit> { cont ->
            val callback = object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(Unit)
                }
                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(Unit)
                }
            }
            dispatchGesture(gesture, callback, null)
        }
    }

    /** Mirrors lock(): turning the screen off re-engages the lock screen.
     * Desktop does this via ADB's screen_off(); an accessibility service
     * has a direct equivalent (GLOBAL_ACTION_LOCK_SCREEN, API 28+) so no
     * screen-off detour needed here. */
    fun lockDevice(): ActionResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return ActionResult(false, "device Android version too old for lock action (needs API 28+)")
        }
        val ok = performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        return ActionResult(ok, if (ok) "locked" else "lock action failed")
    }

    /** No AccessibilityService GLOBAL_ACTION for waking the screen exists —
     * a brief wake lock is the standard way to do this from a service. */
    private fun wakeScreen() {
        val pm = applicationContext.getSystemService(PowerManager::class.java)
        @Suppress("DEPRECATION")
        val wakeLock = pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
            "JarvisMobile:unlockWake"
        )
        wakeLock.acquire(3000)
    }

    /** Preferred: the keypad buttons are readable in the tree, so tap the
     * real nodes. Returns null when they aren't there at all, which is the
     * usual case on a secure keyguard — Android hides that window from
     * accessibility services precisely so an app can't watch PIN entry. */
    private suspend fun enterPinByNodes(pin: String): ActionResult? {
        if (findByResourceId("com.android.systemui:id/key${pin.first()}") == null) return null
        Log.d(TAG, "entering PIN via keypad nodes")
        for (digit in pin) {
            val key = findByResourceId("com.android.systemui:id/key$digit")
                ?: return ActionResult(false, "keypad button for '$digit' vanished mid-entry")
            val result = click(key)
            if (!result.ok) return result
            delay(180)
        }
        return ActionResult(true, "entered PIN via keypad nodes")
    }

    /** Taps the keypad by position instead of by node — no reading of the
     * screen required, which is the point: the secure keyguard can be
     * interacted with even when it can't be inspected.
     *
     * The standard numeric bouncer is a 3x4 grid: 1-9 in three rows, then 0
     * centred underneath. Positions are fractions of the screen so they
     * scale across devices, but the exact band the grid occupies varies by
     * OEM skin — tune PIN_PAD_* if taps land off-target. */
    private suspend fun enterPinByCoordinates(pin: String): ActionResult? {
        val (width, height) = screenSize()
        if (width <= 0 || height <= 0) return null

        Log.d(TAG, "entering PIN by computed coordinates (${width}x$height)")
        for (digit in pin) {
            val d = digit - '0'
            // 1-9 sit in a 3x3 grid; 0 hangs below the middle column.
            val column = if (d == 0) 1 else (d - 1) % 3
            val row = if (d == 0) 3 else (d - 1) / 3

            val x = width * (PIN_PAD_LEFT + column * PIN_PAD_COL_STEP)
            val y = height * (PIN_PAD_TOP + row * PIN_PAD_ROW_STEP)
            Log.d(TAG, "tapping '$digit' at ($x, $y)")

            val result = tapAt(x, y)
            if (!result.ok) return result
            delay(220)
        }
        return ActionResult(true, "entered PIN by computed coordinates")
    }

    /** Last resort: photograph the keypad and let the vision model find the
     * digits. Slower and costs a call, so it only runs if the geometric
     * guess couldn't be attempted at all. */
    private suspend fun enterPinByVision(pin: String): ActionResult? {
        if (!VlmFallback.isConfigured()) return null
        val png = captureScreenshotPng() ?: return null

        val (width, height) = screenSize()
        val elements = VlmFallback.detectElements(png, width, height)
        if (elements.isEmpty()) return null

        Log.d(TAG, "entering PIN via vision (${elements.size} elements seen)")
        for (digit in pin) {
            // The label for a keypad key is just the digit itself.
            val key = elements.firstOrNull { it.label.trim() == digit.toString() }
                ?: return ActionResult(false, "vision couldn't find the '$digit' key")
            val result = tapAt(key.x, key.y)
            if (!result.ok) return result
            delay(220)
        }
        return ActionResult(true, "entered PIN via vision")
    }

    /** Mirrors unlock(): wake the screen, swipe up to reveal the PIN pad,
     * then tap each digit's actual keypad button by resource id
     * (com.android.systemui:id/key0..key9) — NOT typed/pasted. Real bug
     * this avoids (confirmed on desktop): sending text via an IME/paste
     * path hangs indefinitely on a keyguard's numeric bouncer, which has
     * no text-selection/paste affordance. Tapping the on-screen buttons is
     * what a human does and reliably works. */
    suspend fun unlockDevice(pin: String): ActionResult {
        wakeScreen()

        // Retry the lock check instead of trusting one snapshot — the
        // keyguard UI takes longer than a fixed short delay to actually
        // render after the screen wakes, and checking too early reads
        // "unlocked" off a tree that just hasn't drawn the lock screen yet.
        var locked = false
        for (i in 1..6) {
            delay(400)
            if (isLocked()) {
                locked = true
                break
            }
        }
        if (!locked) {
            Log.d(TAG, "--- screen dump: isLocked() never true after wake ---")
            dumpFullTreeForDebug().lines().forEach { Log.d(TAG, it) }
            Log.d(TAG, "--- end screen dump ---")
            return ActionResult(true, "phone was already unlocked")
        }

        swipeUp()
        delay(1000)

        if (!isLocked()) return ActionResult(true, "unlocked (no PIN required — swipe-only lock)")

        if (pin.any { !it.isDigit() }) {
            return ActionResult(false, "unlock PIN must be digits only")
        }

        // Three ways to hit the keypad, cheapest and most precise first.
        // Only ONE full attempt is made per command — see unlockDevice's
        // caller — because wrong PIN entries count towards the phone's own
        // lockout, so a miscalibrated tap must not be retried in a loop.
        val entered = enterPinByNodes(pin)
            ?: enterPinByCoordinates(pin)
            ?: enterPinByVision(pin)
            ?: return ActionResult(false, "couldn't find the PIN keypad by any method")
        if (!entered.ok) return entered
        delay(800)

        return if (isLocked()) ActionResult(false, "PIN entered but phone still shows locked — wrong PIN?")
        else ActionResult(true, "unlocked with PIN")
    }

    // ---- Panels, tiles, and reading the screen ----------------------------

    /** Pulls down the Quick Settings panel. This is the only route a normal
     * app has left to Wi-Fi / Bluetooth / mobile data: their programmatic
     * setters were all removed or restricted to system apps, so the tile
     * gets tapped exactly as a person would tap it. */
    fun openQuickSettings(): Boolean = performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)

    /** Pulls down the notification shade. */
    fun openNotificationShade(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)

    /** A Quick Settings tile, with its label AND the raw, unsplit
     * contentDescription.
     *
     * The raw string matters: tiles encode their state in it ("Wi-Fi,
     * Turned on, button"), and dumpNodes deliberately cuts at the first
     * comma to strip Samsung's role suffix — which would throw away the
     * one piece of information needed to avoid toggling something the
     * wrong way. */
    data class Tile(val node: AccessibilityNodeInfo, val label: String, val rawDescription: String)

    /** The window the system UI owns — the notification shade and the Quick
     * Settings panel live here, NOT in rootInActiveWindow.
     *
     * Confirmed real failure: after pulling down Quick Settings, every tree
     * dump still showed our own app, so "Bluetooth" was never found and the
     * tile was never tapped. The shade is an overlay owned by SystemUI, and
     * rootInActiveWindow keeps pointing at the app underneath it. Reading
     * the whole window list is the only way to see it (which is what
     * flagRetrieveInteractiveWindows in the service config is for). */
    fun systemUiRoot(): AccessibilityNodeInfo? {
        val fromWindows = runCatching {
            windows.mapNotNull { it.root }
                .firstOrNull { it.packageName?.toString() == "com.android.systemui" }
        }.getOrNull()
        if (fromWindows != null) return fromWindows
        // Some builds expose the shade as the active window after all.
        return rootInActiveWindow?.takeIf { it.packageName?.toString() == "com.android.systemui" }
    }

    fun findTile(labels: List<String>): Tile? {
        val root = systemUiRoot() ?: rootInActiveWindow ?: return null
        val wanted = labels.map { normalize(it) }
        var best: Tile? = null

        fun walk(node: AccessibilityNodeInfo) {
            val desc = node.contentDescription?.toString().orEmpty()
            val text = node.text?.toString().orEmpty()
            val raw = if (desc.isNotBlank()) desc else text
            if (raw.isNotBlank()) {
                // Compare against the part before the first comma — the
                // tile's actual name, without state or role noise.
                val name = normalize(raw.substringBefore(",").trim())
                if (best == null && wanted.any { it == name || (it.isNotBlank() && name.startsWith(it)) }) {
                    best = Tile(node, raw.substringBefore(",").trim(), raw)
                }
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it) }
        }
        walk(root)
        return best
    }

    /** True/false/unknown, read out of a tile's own description. Unknown is
     * a real answer here, not a failure — tapping a tile is a toggle, so a
     * caller that can't tell the state must not assume one. */
    fun tileState(tile: Tile): Boolean? {
        val d = tile.rawDescription.lowercase()
        return when {
            "turned on" in d || "switched on" in d || Regex(",\\s*on\\b").containsMatchIn(d) -> true
            "turned off" in d || "switched off" in d || Regex(",\\s*off\\b").containsMatchIn(d) -> false
            // Some tiles expose it as a checkbox/switch state instead of words.
            tile.node.isCheckable -> tile.node.isChecked
            else -> null
        }
    }

    /** Dumps a specific window's tree — the plain debug dump only ever
     * shows rootInActiveWindow, which is useless for the shade. */
    fun dumpTreeForDebug(root: AccessibilityNodeInfo?): String {
        if (root == null) return "(no window)"
        val sb = StringBuilder()
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            val bounds = android.graphics.Rect().also { node.getBoundsInScreen(it) }
            sb.append("  ".repeat(depth))
                .append(node.className?.toString()?.substringAfterLast('.') ?: "?")
                .append(" text=\"").append(node.text?.toString().orEmpty()).append("\"")
                .append(" desc=\"").append(node.contentDescription?.toString().orEmpty()).append("\"")
                .append(" clickable=").append(node.isClickable)
                .append(" checkable=").append(node.isCheckable)
                .append(" checked=").append(node.isChecked)
                .append(" bounds=").append(bounds)
                .append('\n')
            for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it, depth + 1) }
        }
        walk(root, 0)
        return sb.toString()
    }

    /** Opens a Settings page by intent action, e.g. Bluetooth settings.
     *
     * Preferred over the Quick Settings shade for switching features: a
     * Settings page is an ordinary app window with an ordinary master
     * Switch, so it can be read, its state checked, and the result
     * verified. The shade is a SystemUI overlay whose tiles report state
     * only in prose, if at all. */
    suspend fun openSettingsPage(action: String): ActionResult {
        val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val started = runCatching { startActivity(intent); true }.getOrElse { false }
        if (!started) return ActionResult(false, "couldn't open $action")
        repeat(10) {
            delay(400)
            if (currentPackage().contains("settings")) return ActionResult(true, "settings page open")
        }
        return ActionResult(true, "opened $action (package didn't confirm)")
    }

    /** The master on/off Switch on a Settings page: the top-most checkable
     * node on screen. Returns it with its current state, which is real here
     * — Settings switches expose isChecked properly, so a toggle can be
     * skipped when it would move the wrong way. */
    fun findMasterSwitch(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        var best: AccessibilityNodeInfo? = null
        var bestTop = Int.MAX_VALUE

        fun walk(node: AccessibilityNodeInfo) {
            if (node.isCheckable && node.isVisibleToUser) {
                val bounds = android.graphics.Rect().also { node.getBoundsInScreen(it) }
                if (bounds.height() > 0 && bounds.top < bestTop) {
                    bestTop = bounds.top
                    best = node
                }
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it) }
        }
        walk(root)
        return best
    }

    /** Opens web search results for `query` directly.
     *
     * Deliberately NOT "open Chrome, find the search box, type, submit":
     * that chain has four ways to fail and depends on which browser is
     * default and what its UI looks like this month. A web-search intent
     * hands the query to whatever app already handles search and lands on
     * the results page in one step. */
    suspend fun openWebSearch(query: String): ActionResult {
        val intent = Intent(Intent.ACTION_WEB_SEARCH).apply {
            putExtra(android.app.SearchManager.QUERY, query)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val started = runCatching { startActivity(intent); true }.getOrElse { false }
        if (!started) {
            // No app claimed ACTION_WEB_SEARCH — fall back to opening the
            // results URL, which any browser will take.
            val url = "https://www.google.com/search?q=" +
                java.net.URLEncoder.encode(query, "UTF-8")
            val viewIntent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { startActivity(viewIntent) }
                .onFailure { return ActionResult(false, "couldn't open a browser to search") }
        }
        // Results arrive asynchronously; poll rather than sleeping a fixed
        // guess, so a fast page isn't waited on and a slow one isn't read
        // half-loaded.
        repeat(12) {
            delay(500)
            if (screenText(1200).length > 200) return ActionResult(true, "search results on screen")
        }
        return ActionResult(true, "searched, but the page may still be loading")
    }

    /** A cheap fingerprint of what's on screen: which app, plus the first
     * handful of labels.
     *
     * Exists because performAction's return value is not an outcome. It
     * reports that a click was DELIVERED, not that it did anything —
     * confirmed real failure: tapping "Bluetooth" returned true while
     * nothing happened, and the step was recorded as a success. Comparing
     * this before and after is the difference between an agent that closes
     * its loop and one that just guesses in sequence.
     *
     * Biased towards noticing change. The two mistakes are not equal: a
     * false "it changed" merely skips a check, while a false "it didn't"
     * marks real work as failed and sends the agent off recovering from
     * nothing. Reading only the top few labels would do exactly that —
     * sending a WhatsApp message leaves the toolbar identical and only
     * alters content further down — so this takes a wide sample of labels
     * plus the overall text length. */
    fun screenSignature(): String {
        return fingerprint(screenNodes())
    }

    /** Everything readable on screen, flattened in reading order.
     *
     * This is what turns "open Google, search the weather" into an actual
     * spoken answer: the results page is just text, and text is something
     * the assistant can read back. Bounded because it rides along in a
     * prompt. */
    fun screenText(maxChars: Int = 3000): String {
        val root = rootInActiveWindow ?: return ""
        val sb = StringBuilder()
        val seen = mutableSetOf<String>()

        fun walk(node: AccessibilityNodeInfo) {
            if (sb.length >= maxChars) return
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            // Prefer text over description; a node carrying both usually
            // says the same thing twice.
            val value = if (text.isNotBlank()) text else desc
            if (value.isNotBlank() && value.length <= 300 && seen.add(normalize(value))) {
                sb.append(value).append('\n')
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it) }
        }
        walk(root)
        return sb.toString().trim().take(maxChars)
    }
}
