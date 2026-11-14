# AndroidCtl Reference

Start with [SKILL](SKILL.md). `androidctl help` lists installed topics;
`help TOPIC` reads the exact exported Markdown offline, even with --json.
Use filename stems, including SKILL. `COMMAND --help` lists accepted parameters.

## Commands And Topics

| Topic | Commands |
| --- | --- |
| [connection](connection.md) | pair, devices, device select/address/trust/forget, use, status, daemon status/stop |
| [displays](displays.md) | session open/close/takeover |
| [observations](observations.md) | snapshot, find, locate, wait |
| [actions](actions.md) | click, long-click, focus, check, uncheck, fill, expand, collapse, dismiss, action, range, reveal, scroll, scroll-until, apps, open, back, home, recents, wake |
| [input](input.md) | ime, key, type, select |
| [images](images.md) | screenshot, tap, swipe, drag, pinch, timeline |
| [notifications](notifications.md) | notifications, notifications list/get |
| [clipboard](clipboard.md) | clipboard get/set/clear |
| [jobs-files](jobs-files.md) | shell, job get/cancel/output, push, pull |
| reference | help, skill, apk |

## Global Options

--device, -s/--session, --workspace-root and --json work before/after commands,
including nested groups. The last explicit value wins. Workspace defaults fill
only fields absent from arguments/environment. Device-management positional
DEVICE remains separate from the default device.
Root `androidctl --help` explains these options; leaf help links back to it.

Each command's -- makes its following payload literal: `fill e15 -- --json`
types --json. `--session=--json` selects that literal name. A root -- stops only
root parsing; the selected command still parses its own options.

## Local Package Files

`apk --out NEW_PATH` exports the bundled matching APK with path/hash/version;
a source install may report apkUnavailable. `skill --out NEW_DIRECTORY` exports
all top-level Markdown files, reporting path/version and files with per-file
hashes. Both need an existing parent, refuse existing targets and run offline.
A failure after creation can leave partial output; inspect it before removal or
choosing another path. Skill export is not an atomic directory transaction.

## Results And Budgets

Result describes the main operation; process exit summarizes the whole command.
Known action/step facts remain even when delivery, interruption or cleanup fails.

| Exit | Default result | Meaning |
| ---: | --- | --- |
| 0 | done | The command's stated condition completed; business success still needs verification. |
| 1 | failed | Known failure/unmet condition/cancellation, or required delivery failure. |
| 2 | not sent | Requested input was not dispatched; composite earlier effects may remain. Transfer rules are stricter. |
| 3 | UNKNOWN | Dispatch, required receipt/verification or cleanup/persistence is uncertain. A known main result can remain done. |
| 4 | still running | Query/cancel the original shell/transfer ID, or recheck daemon stop. |

Follow the [UNKNOWN checklist](SKILL.md#unknown). For its snapshot-based UI
resource release check, obtain each capture from the corresponding JSON
`data.capture` or XML header's `source.capture`, for both the original UNKNOWN
and the new snapshot. Both must share the worker UUID before the colon.
For `--raw`, preserve its JSON result too; see the
[same-sample diagnostics](#xml-defaults-and-gaps).
The new snapshot must succeed on the same device/session without REF or
`--cached`. Check JSON's explicit `snapshotCached=false`, or its equivalent
omitted `source.snapshotCached` in this version's successful snapshot XML under
the [exact default rules](#xml-defaults-and-gaps). Missing fields in other inputs
do not establish false. A screenshot or unrelated old
capture is insufficient. A partial sample can establish UI resource release,
but cannot prove business absence or completion. Without the original capture,
with a changed worker or after a failed snapshot, the check is inconclusive;
waiting out the budget supplies no missing proof. Reliable business success
permits continuing without this capture check. Read-only wait can be queried again.
An explicit Result exit overrides defaults. Delivery errors change a computed
zero to nonzero while preserving an existing nonzero/cleanup exit. Ordinary
action-observation gaps alone do not change the main action result. A successfully
printed plain body can replace only its automatic file; [other artifacts](images.md#files-and-delivery-failures)
retain their requirements. Queued cleanup alone is not confirmed failure/release.

Text headings use the same fixed command path as JSON `command`.
Ordinary UI text results occupy one line with available action and verification
facts, full `snapshotPath` / `imagePath`, image dimensions and delivery errors or
warnings. String values use JSON quoting; embedded newlines stay escaped on that
line. Done results omit `dispatchStarted=true` and each fill step's `sent=true`;
explicit false and dispatch facts on non-done results remain visible. Missing
dispatch facts on non-done results show unknown.
A different existing ref or selected action expands Requested, Resolved, Selected
and Verification target lines;
refreshed names/bounds and ordinary selector resolution keep one line.
Observed change uses `changed` / `semantic observation unchanged`, or
`change=unknown` with its available reason; JSON retains comparison metadata.
Missing facts are not inferred. `--print` then echoes the saved body. App lists and
raw shell output retain their own lines.
Do not repeat a known done action to repair delivery/cleanup. With no result line
and a nonzero exit, preserve earlier results and treat the missing portion as
UNKNOWN. Stdout failure may prevent any result line; retain the actual process
exit. Late callbacks do not revise a terminal UNKNOWN.


### JSON Field Guide

Fields vary by operation; missing does not mean false. Observation-body strings
use JSON quoting. Normal text abbreviates known successful dispatch/progress; JSON
keeps complete available facts. Problems retain code/message/stage and optional
argument/subject. `arguments` identifies syntax or parameter errors independent
of current device state. `stale` and `changed` use subject to identify the affected ref,
image, selection or container.

| Field group | Read it for |
| --- | --- |
| `data.focus`, `fill`, `submit` | Fill reports separate focus/fill results and submit when requested. Failures before step results are recorded can omit them; text then shows `step results=unknown`. Fill and submit steps can contain `data.verification`, `actualValue`, `verificationError` and `verificationTarget`. Submit fields describe its pre-submit exact-value gate and do not overwrite fill facts. [Targets](#observations-and-targets) |
| `data.requested`, `resolved` | Original target/action and the resolved target. `resolved.method` is original for a published ref, selector for selector discovery, or signature for same-request recovery; resolution does not prove admission or dispatch. |
| `data.selected` | The single action's selected target/action. Selection alone does not prove dispatch. Global actions use target=null; key REF names its focus-admission target. Each fill step keeps its known selected and sent facts in its data. |
| `data.focus.data.sent`, `fill.data.sent`, `submit.data.sent` | Whether that fill step entered dispatch. A later step that was not sent does not negate earlier dispatch. |
| `data.dispatchStarted` | Whether any step entered dispatch. Missing device replies retain only known request facts and do not imply false dispatch. |
| `data.verificationTarget`, `verification` | The object checked by a value operation, and matches/differs/unobservable. Combined steps keep their own fields; naming an object does not prove successful verification. |
| `data.platform` | For semantic input receipts, `accepted` is the synchronous platform call's return value, `callback` is the platform action-completion callback value (null when unavailable), and `acceptedError` is an exception while obtaining acceptance. A positive receipt does not prove App business completion. |
| `data.segments[]`, `cancel` | Coordinate input has no `data.platform`. Each event reports `returned` or `error` in `segments[]`; after UNKNOWN, the CANCEL attempt reports `accepted` or `error` in `cancel`. |
| command/result/reason/error/exit | Fixed command path, primary outcome and explicit exit. |
| requested/resolved/selected/dispatchStarted/platform | Resolution, actual selected route and dispatch/receipt facts. |
| snapshotPath/imagePath and delivery errors | Successful files and missing artifacts; [images](images.md#files-and-delivery-failures). |
| capture/snapshotCached/snapshotBeforeAction | Sample identity and timing; [observations](observations.md). |
| context | Actual device/session selection sources; [connection](connection.md). |

`resolved.target` and each non-null `selected.target` contain
`{ref, role, name, windowId, bounds}`. Names keep the first 256 UTF-16 units,
then append `... (N chars omitted)` when longer. Read the original observation
for other node facts.
Values are under data unless top-level in Result. Oversized readable values can
be replaced with a named Summary containing preview, original UTF-16 length and
omitted count; internal verification still uses the full value. A summary is

Durations use nonnegative integers with `ms`, `s`, `m` or `h`; only `0` may
omit its unit. Each option retains its own range. Use `--run` for shell/transfer
execution limits and `--wait` for shell/transfer or `job get` waiting.

| Budget | Default / limit |
| --- | --- |
| Ordinary UI | `5s`; explicit `--timeout` accepts `1ms`–`60s`. |
| Standalone screenshot | `15s`; explicit timeout takes precedence. |
| Action settling | `--settle` accepts `0`–`60s`, default cap `1500ms`; check/uncheck verification keeps the request budget. [Fill rules](#observations-and-targets) |
| Shell execution / initial wait | 10s / 10s. |
| Background shell execution / initial wait | 10m / 0. |
| Transfer execution / initial wait | 10m / 10s. |
| Shell/transfer --run | 1ms–10m. |
| Shell/transfer/job get --wait | 0–60s; job get defaults to 0. Expiry does not cancel. |

Connection, queueing, dispatch, callback, verification, observation and attachment
delivery consume one remaining request budget, without restarting it at each step.
An action's screenshot does not receive an extra 15 seconds. Requests return when
complete. This budget is not a hard wall-clock CLI limit: local validation,
decoding and file saving continue after complete attachments arrive, without a
separate clock cutoff. Resources remain held until actual cleanup ends.
Network requests and waiting for an occupied history lock keep the original
deadline.

The device checks the request's cutoff before entering the worker. This does not
cancel an already started shell or file job; a later cancel request has its own
budget.

Measured JSON fields are `localConnectMs`, `deviceConnectMs`, `uiConnectMs`,
`preWaitMs`, `settleMs`, `deliveryMs`. Unmeasured/reused connections omit their
fields; cached reads do not replay old timing. `deliveryMs` covers fetching and
local processing through file saving, before output encoding. Stages can overlap;
they exclude subsequent reading/model work and cannot be added as total task time.

`observedChange` compares the existing observation signatures of complete before/final
endpoints in the same connection and actual scope. Missing or partial endpoints
report unknown. Unchanged endpoints do not prove that no effects occurred between them. If an explicitly
selected window was present before dispatch and is absent from the same
connection's current default-display inventory, `absentWindow` identifies it and
observation falls back to the default active scope. If that capture fails, the
absence fact and error remain, and the old tree and attachments are unavailable.
This does not prove the window
closed or was destroyed. It neither repeats input nor redirects verification/IME.

Refs resolve in the latest collected tree while node identity remains. For explicit
REF actions, the App retains the target's current collected facts at action entry,
before fresh action admission. Every successful fresh tree collection, including
a partial sample, replaces the device's current facts even when the body omits
that ref or delivery fails. These facts can differ from the last body received
by the caller. Reading a node for admission does not itself replace the collected
tree. `snapshot --cached`, `snapshot REF` and `find` do not collect new facts.
If the ref is absent or unusable at entry, the action rejects without repair.
If the entire first attempt is definitely not dispatched and rejects with staleRef,
selectionChanged or identityUnknown, the App may make one repair attempt within
the same request budget. Repair requires retained entry facts and a complete new
observation, then selects a clear best match using name/ID and supporting facts.
Conflicting nonempty names or row labels reject. This is a bounded selection aid,
not a guarantee of business identity. UNKNOWN or any known dispatch never triggers
repair. On a failed repair, error/reason can describe the repair failure while
resolved/selected/verificationTarget still describe the first unsent attempt;
these facts do not establish dispatch.
`ref-unavailable` nodes have no usable ref. Filters (`--role`, `--name`, `--text`, `--id`) combine on one original
node, with exact values and one XML-entity decode. Numeric entities decode only
legal XML characters; literal candidates remain available. IDs accept full names or the
suffix after `:id/`. A label maps to a parent only if it supplies that parent's
name. Disabled/unavailable matches still count toward ambiguity; known invisible
nodes do not. An earlier `--window` snapshot does not authorize a later action:
repeat the matching explicit window for non-active targets.

REF actions and selectors after discovery recheck the target's full identity
and readiness through its ancestors. Admission does not repeat the whole-page
uniqueness check. `observedChange` compares the published observation with the
observation returned after the action.

Actions wait for their target, with the current scroll-direction exception below,
then dispatch once and normally return an observation.
`locate` waits for the target's direct action readiness; check/uncheck can also use
a qualified suggested row.
A `notReady` reason explains the blocking condition checked for the target, or
distinguishes no selector match from incomplete uniqueness. Before any completed
check, it remains neutral.

`scroll` accepts `forward`, `backward`, `up`, `down`, `left` or `right`; omitted
direction defaults to `forward`.

Scroll selects the advertised requested action first, then the corresponding
`page-up`, `page-down`, `page-left` or `page-right` action. If no physical direction
or PAGE action is advertised, supported scrolling containers may map physical
directions to advertised backward/forward. Forward/backward keep their provider
meaning. The chosen action is reported in `selected.action`;
compare it with `requested.action` to see a substitution. Dispatch does not try
another route afterward.
The observation's `scroll` attribute retains the actual `page-*` names.
After the original identity and window are confirmed fresh, a visible, enabled
scroll target with none of the routes above for the requested direction immediately returns
`notReady`; it does not wait for that direction to appear later in the request.
This applies to REF actions and selectors after discovery. Observe again for
current directions, or use a selector with `locate --action scroll-<dir>` to wait
explicitly, then act on the ref returned at that time.

`expand`, `collapse` and `dismiss` request the corresponding exposed platform
action. Their names appear in `actions` and make the node a target, including when
it is also clickable. Use the same name with `locate --action`; `done` confirms
the platform receipt, so read the resulting observation to verify the App effect.
These actions do not fall back to coordinates or expose custom actions.
Noneditable, long-clickable nodes show `long-click` only when not clickable;
editable nodes retain their full reported `actions` field.
System actions without a before observation can stop sampling after two
consecutive complete, identical, non-loading samples. At that stop, `settle` is
`unsettled` and `observedChange` is `unknown`.
`samplingStopped` means sampling stopped before the observation deadline because
another sample was not expected to fit; the delivered fact is not a later recheck.

Fill/check/uncheck require the original ref and full identity before dispatch.
Check/uncheck also retain the verified control's ref and identity. After an ordinary
fill is dispatched, verification permits a name change on the same unique source while
window, role, full row identity and identity completeness must still match, and
the original field must remain reported visible in the post-write sample; if
reported invisible, ordinary fill is UNKNOWN/unobservable.
This write-time exception does not revive expired refs for later requests.
Losing the required identity ends UNKNOWN/unobservable even if another target
shows the wanted value. Temporary collection failure can use the remaining
ordinary observation window for fill; check/uncheck verification can use the
remaining request budget. Fill can verify a retained successful post-write sample
even when a later collection fails: matches/done or differs/failed can coexist
with the later top-level `snapshotError`.

Dispatched check/uncheck verification reads the verification target's retained ref in each
sample until that identity is lost. Its `actualValue`, `checkedModel` and
`stateDescription`, when reported, belong to the sample used for verification.
A matching no-op still uses the admission fresh read. Later collection failure
can make verification unobservable and remove an earlier actualValue.
If identity loss leaves a `rootUnavailable` tree in the default scope and ordinary
settle and request time remain, one final observation is attempted. The original
UNKNOWN and `verificationTarget` stay fixed; the delivered tree can show a later
window.

Already matching readable values require no input, even on disabled controls.
Password masks prove neither equality nor a no-op; affirmative writes can be done
with unobservable verification. Preserve the App's checked model/state description;
platform binary values do not imply a business tri-state. If the control has no
direct click action, check/uncheck can click its qualified collection row once and
verify the row's unique checkable. A row label can be the requested target; resolved
keeps that target, selected identifies the row click, and verificationTarget names
the control. The row and control need usable refs and the row membership must be
complete. A matching fresh control sends no input. The click may open details
without changing the value; failed/UNKNOWN cannot undo that effect, and no second
click or replacement target is attempted. An unchecked radio already
meets uncheck; change a selected radio by selecting another option.
For a complete unique target known to be a radio, `locate --action uncheck`
rejects selected, mixed or unknown checked state before waiting for readiness.
It reports `radioUncheck`/`not sent`/exit 2; locate does not make a later action atomic.

`fill` reports separate focus/fill results and submit when requested. Failures
before step results are recorded can omit them; text then shows `step results=unknown`.
An exact readable match without submit completes both steps without input.
Otherwise fill obtains focus when needed, then checks the original identity and
current value again before writing. Focus does not authorize rebinding to a
replacement. If focus was dispatched, later rejection cannot trigger a whole-command
repair/retry. An already-focused no-op is still not dispatched.

After an accepted ordinary non-password write, fill completes the finite ordinary
observation, then determines final verification from the last successful post-write
sample.
With a complete pre-action observation, ordinary observation can end early after
two consecutive complete samples share a signature that differs from the baseline
and the last sample is non-loading. Ordinary fill defers that early stop while
the original field has a readable differing value, within the same settle cap
and sampling budget. A larger `--settle` can allow a later exact value; stable
differences can take longer to report.
A differing final value is failed/exit 1 even if the App reaches the requested
value later. The required first post-write sample can exceed the settle cap
within the remaining request budget. `--settle 0` only attempts that first sample
when the remaining request budget permits; that sample may still differ.
Without a usable sample, fill is UNKNOWN/exit 3. No-op and password writes have no
required first-sample rule.

With `--submit`, an ordinary value must match or a password write must have a
positive receipt before submit preparation. After an ordinary dispatched fill
matches, submit checks its confirmed post-fill identity; already-matching and
password fields keep the original full-identity requirement. A business
reassignment expressed only by the field name can pass the write-time identity
check. After fresh original-identity and focus admission, a non-password field
must still be an exact match. A differs/unobservable value leaves submit not sent,
with its verification facts and no `error`, so it does not trigger ref repair.
Any earlier dispatch, including focus alone, makes the overall result failed/exit 1;
with no step dispatched it is not sent/exit 2.
Submit prefers the original editable, focused field's advertised IME action.
Only complete actions explicitly lacking IME and `isMultiLine=false` allow one
Enter down/up. Multiline or unknown line mode does not allow Enter, and an IME
attempt never falls through to Enter. No other field or button is selected.
Standalone `ime REF` requires the original field already focused and
requests its exposed IME action without an automatic focus step. A multiline IME
action may insert a newline; one Enter can cause two App submissions or none. Verify
business effects independently of the platform receipt.

Read each step's selected/sent and the fill and submit verification/actualValue. A later
not-sent step does not negate earlier dispatch. If submit was not sent, choose
recovery from the current value and reason rather than defaulting to refill or a
longer timeout. The command's dispatchStarted remains the authority for any input.
On normal completion, if a fill observation exists and submit was not sent,
the command preserves that tree, settle and observedChange. If submit's exact
value gate ran, its value comes from the later fresh read and need not appear in
that tree; fill keeps its earlier value. Other dispatched paths perform ordinary
observation, including after an actually dispatched submit; fill retains its
earlier facts. With no dispatch, the command keeps the existing tree.
Once fill has dispatched input and its overall result is recorded, a later
post-processing error preserves that result and its step facts. `actualValue` is the accessible text used
for exact comparison, with hint text treated as empty. It can include App formatting
or labels and does not expose the App's private model or saved value. Fill does not
strip labels, normalize formatting or automatically refill.
`key enter|tab|del|escape [REF]` requires a supplied ref already focused in the
input-focus window. Without a ref it is global and rejects scope. Platform input
and animation waits can exceed the budget, and effects can arrive after UNKNOWN;
they do not revise that result or authorize repetition. Key completion does not
verify animation completion or the App's business result.

`wait` accepts exactly one of `--contains`, `--app`, `--gone`, `--idle` or
`--screen-change`.
The positive text condition uses visible
text/descriptions/state descriptions, excluding hints and unknown fields, with
NFKC/whitespace/case/hyphen normalization also used by `find`. A reliable partial
match can succeed with that sample attached; only failed collection can attach
explicitly cached facts. An admitted wait whose sampling budget expires is failed,
even without a first observation.

`--gone` requires at least one exact selector field (`--role`, `--name`, `--id`,
`--text`). It succeeds only when a complete tree has zero true or unknown selector
matches; invisible nodes do not match. A missing explicit window is a collection
failure, not an empty tree. Selector fields are accepted only with `--gone`;
`--contains` is a normalized substring condition, while selector `--text` is exact.

`--idle` requires two consecutive complete trees with the same signature and no
recognized loading indicator. A partial tree, collection failure or loading sample
breaks that sequence. This describes tree stability; silent work or Canvas animation
may continue. `data.predicate` retains the last sampled judgment on expiry: gone
reports matches/unknown/complete, and idle reports sequence/complete/loading/stable.

`--screen-change` compares complete new samples with the same session's current
complete published capture. Downloading the capture is not required. Missing or
partial baselines and a different collection policy are rejected as not sent before
sampling; after reopening a session, take a new snapshot first. Collection policy
comes from the original sampling input: default active scope can cross Activity or
app, `--in PACKAGE` permits another window of that package, and `--window ID` fixes
the window. Use the same policy for the baseline and wait. An admitted wait that
only sees partial or unchanged samples, or collection failures, ends failed.
Its predicate keeps `baseline=published`, `baselineCapture`, `baselineSequence`,
`selectionScope`, the baseline's actual `scope` and the last sample's `sequence`,
`complete` and `currentScope`.
Without a new sample, only the admitted baseline facts are known. A changed tree
can precede business readiness; verify the result needed for the next action.

Read actual saved content before relying on it; expand the same file when the
host's display is truncated. If a decision depends on a new PNG, wait for the image
tool's result to reach the model before choosing the action. Independent operations
may be batched. Automatic files can contain private screen values.

Coordinates require API 34+ and the session's latest screenshot with verified
coordinate mapping (`data.image.mappingKnown=true`). `--image ID` requires that
ID to match the current image; it does not select an older image. A mismatch or
image older than 120 seconds is rejected as `staleImage`. Read `data.image.id`
from JSON output when using the guard. Text output reports the path and dimensions.

Input checks the current default display, window, lock and magnification state,
and normally requires an unlocked screen. An explicit `swipe` may pass a non-secure
swipe lock when keyguard is showing, keyguard is not secure and the device is not
credential-locked; `tap` cannot bypass that lock. Input, observed changes or uncertain
mapping require a new screenshot. A saved PNG is not a fresh input guard. Use
original pixels or convert the preview's actual scale. After disabling
magnification, finish active work before closing/reopening the session and taking
a fresh screenshot when needed.

Semantic click requests an App action, not a finger touch. XML `covered` is an
overlap hint. Separately, dispatch outside the active task window is rejected
with error code `covered` unless the action repeats that window's explicit
`--window` scope. An empty WebView may need an image. Swipes keep scheduled points
while the session/budget permits; slow platform injection can alter timing.
Attempted touch failure tries one CANCEL and remains UNKNOWN, because cancellation
does not erase earlier effects. Equal endpoints and `--duration` provide long press.
Swipe duration accepts `50ms`–`5s` and defaults to `400ms`.

