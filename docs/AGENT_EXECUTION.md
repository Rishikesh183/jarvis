# Mobile execution and call costs

Jarvis keeps the Android executor on the phone. There is no new server,
CopilotKit dependency, or Modal deployment in this change.

## Local execution

Complete, unambiguous commands are routed before model planning:

- `set an alarm for 7am`
- `wake me up at 6:30 every weekday`
- `set a timer for 20 minutes`
- `open whatsapp` (other exact known app names work too)
- `send a message to Alex saying Hello There on whatsapp`
- Back, Enter, phone lock/unlock, and listing scheduled tasks.

The alarm and timer examples need **zero model calls**, including time
interpretation. Native alarm/timer actions can run without accessibility.
Messaging still needs accessibility, the correct app state, and an
unambiguous recipient. Unsupported wording falls back to general planning.
Before sending a draft Jarvis typed in WhatsApp, it checks the conversation
header and composer against the requested recipient and text. A send whose
composer does not clear is marked uncertain and is not automatically retried;
composer clearance indicates submission, not message delivery.

General planning uses a smaller core prompt and topic guides selected from
the command, plus app identity for follow-ups. Unrelated visible labels and
old answers no longer load additional guides. The structured result contains
steps and resolved times, avoiding a second time-parsing request when the
planner has already resolved a complex time.

Routine requests use low reasoning effort; screen recovery uses medium.
Reasoning is excluded from the response payload, but still contributes to
provider-reported token usage. No live model benchmark has been performed.

## Unfamiliar apps

Accessibility snapshots contain temporary refs, roles, labels, and resource
IDs. Click/type operations validate the snapshot against the current tree
and reject stale or unknown refs. A successful reference action consumes
the refs. Recovery observes the new screen before selecting another ref.
View-ID reporting is enabled in the accessibility configuration.

Successful learned selectors are scoped to the app version and screen
structure. They require an unambiguous current match and are saved after
local action checks, rather than caching screen coordinates.

Failed actions go to task-level recovery with current screen evidence.
There is no separate model call to rephrase the same failed click.

## Visual fallback

For unresolved controls, screenshot OCR uses the bundled ML Kit Latin-script
model on-device. Unique text matches can be tapped without a hosted model.
OCR misses can fall back to configured OmniParser. Results for the same
screenshot are cached in memory; pixels and tree state are checked again
before coordinate taps. Screenshots retain display resolution so OCR and
tap coordinates agree. Screenshot capture needs Android 11 or newer.

The existing hosted vision provider remains optional. Custom icons, moving
screens, secure windows, or missing labels may still prevent completion.

## Accounting, cancellation, and restart

The usage panel distinguishes process totals from the latest task's model
requests, input/output/total/reasoning tokens, and hosted vision calls.
Reasoning tokens are part of output tokens, not an additional total.
Each task allows at most eight model requests and two hosted vision requests;
failed requests and authentication-key fallbacks consume the request budget.
These limits live in `TaskRun`.

HTTP requests are cancelled with their task. Saying the wake phrase and a
command in one utterance now works. Stop phrases match complete commands,
so dictating a message containing "stop" does not cancel the task.

The latest 20 task records are stored in private app preferences with their
last known step, outcome, and usage. After process death, unfinished records
become interrupted; completed effects are never automatically replayed.
This is an audit trail, not an exactly-once delivery guarantee.

Scheduled execution returns explicit outcomes. Only an actual timeout is
reported as a timeout, and its time limit includes planning.

## Verification

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

Unit tests exercise conservative local routing, invalid times, repeat days,
snapshot invalidation, prompt selection, request cancellation, per-task
budgets/isolation, and scheduled success/failure/timeout handling. They do
not contact Groq or Replicate or send real messages.

Device checks are still necessary: compare the latest-task usage for an
alarm, test a WhatsApp draft with a test contact, exercise an unfamiliar app,
and change screens while a model lookup is pending to check stale-ref
rejection. Grant accessibility again if Android requires it after the
service configuration change.
