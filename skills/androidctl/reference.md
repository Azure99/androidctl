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
| command/result/reason/error/exit | Fixed command path, primary outcome and explicit exit. |
| requested/resolved/selected/dispatchStarted/platform | Resolution, actual selected route and dispatch/receipt facts. |
| snapshotPath/imagePath and delivery errors | Successful files and missing artifacts; [images](images.md#files-and-delivery-failures). |
| capture/snapshotCached/snapshotBeforeAction | Sample identity and timing; [observations](observations.md). |
| context | Actual device/session selection sources; [connection](connection.md). |

Values are under data unless top-level in Result. Oversized readable values can
be replaced with a named Summary containing preview, original UTF-16 length and
omitted count; internal verification still uses the full value. A summary is
not a complete string. Scroll-until can summarize a long contains echo as
`data.containsSummary` while preserving all matching refs and step facts.
Read available body facts for full content.

## Budgets

Durations use nonnegative integers with ms/s/m/h; only 0 may omit the unit.

| Budget | Default / accepted range |
| --- | --- |
| Ordinary UI --timeout | 5s / 1ms–60s. |
| Standalone screenshot --timeout | 15s / 1ms–60s. |
| Action --settle | Cap 1500ms / 0–60s; check/uncheck verification uses the request budget. |
| Shell execution / initial wait | 10s / 10s. |
| Background shell execution / initial wait | 10m / 0. |
| Transfer execution / initial wait | 10m / 10s. |
| Shell/transfer --run | 1ms–10m. |
| Shell/transfer/job get --wait | 0–60s; job get defaults to 0. Expiry does not cancel. |

Connection, queueing, dispatch, callback, verification, observation and attachments
share remaining request time. An action image gets no extra 15s; settle does not
extend timeout. Budgets do not hard-interrupt synchronous Binder/I/O; resources
can remain busy after a response. Saving already-received data has its own
reported deadline behavior; do not infer completion from time alone.
Measured localConnectMs/deviceConnectMs/uiConnectMs/preWaitMs/settleMs/deliveryMs
can overlap and exclude model/reading work; do not add them as total task time.
