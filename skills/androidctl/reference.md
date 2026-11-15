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

An explicit Result exit overrides defaults. Delivery errors change a computed
zero to nonzero while preserving an existing nonzero/cleanup exit. Ordinary
action-observation gaps alone do not change the main action result. A successfully
printed plain body can replace only its automatic file; [other artifacts](images.md#files-and-delivery-failures)
retain their requirements. Queued cleanup alone is not confirmed failure/release.

Do not repeat a known done action to repair delivery/cleanup. With no result line
and a nonzero exit, preserve earlier results and treat the missing portion as
UNKNOWN. Stdout failure may prevent any result line; retain the actual process
exit. Late callbacks do not revise a terminal UNKNOWN.

## UNKNOWN And Resource Release

Follow the [homepage UNKNOWN rules](SKILL.md#unknown). For snapshot-based UI
resource release, the original UNKNOWN capture and a new successful fresh
snapshot on the same device/session must share the worker UUID before the colon
in data.capture/source capture. The new snapshot must not use REF/--cached and
must be uncached (snapshotCached=false, omitted in this version's normal text).
A partial snapshot can establish resource release but not business absence.
Without the original capture, with a changed worker or a failed fresh snapshot,
this check is inconclusive. Elapsed time supplies no missing evidence.
Reliable business success permits continuing without this capture check.
Read-only wait can be queried again. Jobs use their own original-ID checks.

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
| `data.focus.data.sent`, `fill.data.sent`, `submit.data.sent` | Whether that fill step entered dispatch. A later step that was not sent does not negate earlier dispatch. |
| `data.segments[]`, `cancel` | Coordinate input has no `data.platform`. Each event reports `returned` or `error` in `segments[]`; after UNKNOWN, the CANCEL attempt reports `accepted` or `error` in `cancel`. |
| command/result/reason/error/exit | Fixed command path, primary outcome and explicit exit. |
| requested/resolved/selected/dispatchStarted/platform | Resolution, actual selected route and dispatch/receipt facts. |
| snapshotPath/imagePath and delivery errors | Successful files and missing artifacts; [images](images.md#files-and-delivery-failures). |
| capture/snapshotCached/snapshotBeforeAction | Sample identity and timing; [observations](observations.md). |
| context | Actual device/session selection sources; [connection](connection.md). |

Values are under data unless top-level in Result. Oversized readable values can
be replaced with a named Summary containing preview, original UTF-16 length and
omitted count; internal verification still uses the full value. A summary is

## Budgets

Durations use nonnegative integers with ms/s/m/h; only 0 may omit the unit.

| Budget | Default / accepted range |
| --- | --- |
| Standalone screenshot | `15s`; explicit timeout takes precedence. |
| Ordinary UI --timeout | 5s / 1ms–60s. |
| Action --settle | Cap 1500ms / 0–60s; check/uncheck verification uses the request budget. |
| Shell execution / initial wait | 10s / 10s. |
| Background shell execution / initial wait | 10m / 0. |
| Transfer execution / initial wait | 10m / 10s. |
| Shell/transfer --run | 1ms–10m. |
| Shell/transfer/job get --wait | 0–60s; job get defaults to 0. Expiry does not cancel. |

`locate` waits for the target's direct action readiness; check/uncheck can also use
a qualified suggested row.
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

Connection, queueing, dispatch, callback, verification, observation and attachments
share remaining request time. An action image gets no extra 15s; settle does not
extend timeout. Budgets do not hard-interrupt synchronous Binder/I/O; resources
can remain busy after a response. Saving already-received data has its own
reported deadline behavior; do not infer completion from time alone.
Measured localConnectMs/deviceConnectMs/uiConnectMs/preWaitMs/settleMs/deliveryMs
can overlap and exclude model/reading work; do not add them as total task time.
