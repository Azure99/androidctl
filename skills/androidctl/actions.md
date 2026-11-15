# Node Actions And Navigation

Use the [common loop](SKILL.md#the-common-loop) for ordinary tasks.
Actions normally wait for readiness, dispatch once and return an observation.
A result describes that command's condition; verify the required App outcome.
`--settle` caps ordinary post-action observation; see
[sampling](observations.md#post-action-sampling) for first-tree and failure boundaries.

## Ref Identity And Repair

Pass the printed ref: `e` followed by ASCII digits, such as `e15`, with one optional `@` prefix.
Refs address usable targets in the current collected sample, with fresh identity
and readiness checks before input. A missing or unusable target rejects.
A recently published ref can survive temporary absence when the same complete
window/source, role/name and row identity returns. Connection or lease end clears
that history. Treat refs as belonging to their original device/session.

Before any dispatch, AndroidCtl may collect once to repair a ref whose retained
entry facts still identify a clear match. It rejects conflicting names/rows or
ambiguity. Repair never follows known dispatch or UNKNOWN. Read any reported
candidate's business identity; a suggestion does not authorize new input.
When repair obtained usable roots and the action remains not sent, `freshRepair=true`
attaches this request's actual new sample with `timing=ref-repair`. The rejected
ref was not verified for that sample; inspect it before choosing new input.
The marker concerns that ref in this sample; other refs and later commands use their own checks.

## Selectors And Scope

Use either a REF or exact selector fields `--role`, `--name`, `--text`, `--id`.
Fields must match the same original node; `--text` matches its own text.
Values also accept one XML-entity decode. IDs accept a full ID or its `:id/`
suffix. `find` and `--contains` use broader reading matches.
Disabled or unavailable matches still count toward ambiguity; known invisible
nodes do not. `ref-unavailable` has no usable action ref.

If sampling gaps prevent selector uniqueness, the rejection reports the limit
and observed candidates. Narrow the scope or inspect the current sample.

The default operating window is active on main and focused on a work display.
To act elsewhere, repeat an explicit [scope](observations.md#window-scopes)
containing the original window; an earlier scoped snapshot is insufficient.
A `covered` scope rejection means the node is outside the current operating window;
inspect scope before choosing another input. For [node touch](#node-touch), it can
instead identify a higher window covering the touch point. Tree drawing-order
overlap is only a hint, not a precise hit test for arbitrary overlays.

`locate` waits for a unique directly actionable target without dispatching it:

```sh
androidctl locate --role button --name "Save" --action click
androidctl click e15
```

Locate does not lock the target. Rejected actions normally print a receipt;
only a refusal following a successful fresh ref-repair read includes its new tree.
Read the rejection's advice and any attached new tree first. To inspect a still-valid
sample, use `snapshot --cached [REF]`. Collect a fresh `snapshot` when state has changed,
the REF is outside the current sample, or no usable sample remains. Actions accept
`--timeout`, `--settle`, `--screenshot` and `--no-print`; image formatting and
marks belong to snapshot/screenshot.

## Scroll And Bounded Search

`scroll REF [DIRECTION]` defaults to `forward`. Scroll and scroll-until accept
`forward`, `backward`, `up`, `down`, `left`, `right`, `page-up`, `page-down`,
`page-left` and `page-right`. Prefer the container's printed directions.
Explicit `page-*` requires that exact advertised action. Physical directions
can select the corresponding page action or a supported generic route.
The receipt shows a differing platform route as requested direction → action.
No alternate route follows dispatch.
When a ready target has no current route, scroll rejects immediately and gives
usable directions; observe again or explicitly wait with `locate --action scroll-down`.

```sh
androidctl scroll e15 page-down
androidctl scroll-until e15 down --max-steps 10 --contains "Part of target" --timeout 15s
androidctl scroll-until e15 down --max-steps 3 --text "Exact target"
```

Scroll-until requires a container REF, direction and positive `--max-steps`.
Choose `--contains` or exact selector flags. Contains uses visible text,
description and state-description substrings, with wait's normalization and
hint exclusion. Search stays within the original container's strict descendants.
Both forms complete on at least one reliable visible match, including in a
partial sample. The found receipt shows the step count and match completeness
and unknown count. Matching refs remain in `data.predicate.refs` and the observation
body. Matches need not be unique or actionable. Later actions check their own admission.
An initial match completes with zero scrolls. Neither form clicks the match.

Without a reliable positive match, incomplete samples pause scrolling while
collection continues within the remaining budget, including before the first
scroll. A new match completes immediately,
and a complete negative sample permits another step. Losing/replacing the original
container stops the command. The final permitted step is checked for a match.
Unchanged content alone does not establish the end of a lazy list.

Read the actual stop reason: step limit, incomplete observation, deadline,
missing route, platform refusal or changed container. `completedSteps` counts positive platform
receipts, not business progress; `step` retains the current/last attempt.
A failure or UNKNOWN keeps earlier steps. A later match cannot turn an unknown
scroll into done. The command has one request budget, default 5s.

## Advertised Actions And Range

`expand`, `collapse`, `dismiss`, `click`, `long-click` and `focus` use their
corresponding node actions. `reveal REF` requests SHOW_ON_SCREEN once, including
for an enabled offscreen target. Such targets show `+reveal`. It never clicks.
If reveal is unavailable, a suggestion can name the nearest scrollable ancestor
in the current sample; a visible target can also suggest its advertised click.
Read the resulting observation; `target still offscreen` preserves a positive
platform receipt while reporting that the fresh target remained invisible.
A click rejected as not ready can name its nearest usable ancestor advertising
click. Inspect that ancestor before choosing another command; no input is
redirected automatically.

Invoke an additional advertised no-argument action with exactly one choice:

```sh
androidctl action e15 --action-label "Share"
androidctl action e15 --action-name action-7f090011
androidctl action e15 --action-id 16908348
androidctl range e16 0.5
```

Use the printed `action-label` or `action-name`. Labels must be complete,
nonempty and unique, with every label on that node completely read. Names must
identify one advertisement; duplicate names need an explicit signed Int32 ID.
Typed standard actions use their dedicated commands. App-specific actions may
reject a null argument Bundle.

`range REF VALUE` sends SET_PROGRESS with a finite Android Float inside the
reported comparable min/max. It requires a visible/enabled target advertising
that action. Units come from the App. There is no rounding, clamping or touch
fallback. Read `platformValue`, verification and `afterRange`: an exact local
match is done, a differing value is failed, and unavailable original-target
readback is UNKNOWN. This verifies the control value, not media/business state.

## Fill And Checked Values

`fill REF TEXT` replaces the whole field. `check REF` and `uncheck REF` verify
the original checked control. Already matching readable values need no input,
even on disabled controls. Password masks cannot establish equality; an accepted
password write can be done with unobservable verification.

Fill reports separate focus/fill and optional submit steps. A later not-sent
step does not erase earlier input; inspect each step and `dispatchStarted`.
Once focus or writing occurred, a rejection cannot repair/retry the whole command.
If fill becomes UNKNOWN after only focus was sent, read its attached observation
and select the target again from that new view.
With `--submit`, a matched ordinary value or accepted password write precedes
fresh focus/identity admission. Submit prefers the field's IME action; only a
known single-line field with complete actions lacking IME permits one Enter.
An IME action may insert a newline,
and Enter can trigger multiple submissions or none; verify business effects.

After an accepted ordinary write, fill checks the same original object. Matching
readback is done; differing or unavailable readback is UNKNOWN/exit 3. Read the
raw `actualValue` before another attempt. Comparison normalizes only `↵` followed
by a newline. After an accepted clear, text equal to a known hint counts as
empty; equality to a hint before writing does not by itself prove emptiness.
App formatting, labels and whitespace otherwise remain significant.

Local verification and final tree/image delivery are separate. A later snapshot
error preserves an already known value/step result. With `--submit`, an accepted
write whose original field becomes unobservable can submit through another field's
IME action. That field must be the unique visible, editable input focus in the
same window and package, have a usable REF, be enabled and non-password, and
exactly match a nonempty requested value. The sample held when fill started must
show a different readable value or establish absence in that complete window;
absence from an incomplete sample is insufficient. This compares samples and
does not prove the field was absent immediately before this write. The final
fresh identity, focus, value and IME checks must still pass. This route never
uses Enter.

The fill step keeps its original write target. A confirmed relocated value names
the new `verificationTarget`; submit's selection and `submitTarget=REF` identify
the actual submission target. A target that disappears after submission remains
a historical reference, not a promise that the REF is still usable. Without
these qualifications, fill remains UNKNOWN and can report the current matching
field. Follow a reported `next=ime REF` explicitly: that submit was not sent.
Fill's readback and final observation share the original settle window;
`--settle 0` can still attempt the required first local read within the request
budget. Focus confirmation also permits its first read within the request budget
after focus and before submit. Relocation reuses that observation; only a new
submit dispatch starts its own final observation within the remaining request
budget. A larger settle cap can
allow a delayed value but does not authorize refilling or extend the total budget.
For done with nonzero exit, also read the top-level cleanup reason.

Check/uncheck can click a qualified collection row once and verify its unique
checkable control. Read `selected` and `verificationTarget` if they differ from
the requested ref. The click can open details without changing the control;
failed/UNKNOWN does not undo it. Preserve `checkedModel`/state description.
A selected radio cannot be unchecked directly; select another option instead.

## Navigation

`apps [QUERY]` filters launchable names/packages by case-insensitive substring.
`open PACKAGE`, `open --package PACKAGE` and `open --url URL` cover common starts.
Typed requests use `--action`, `--data`, `--mime-type`, repeated `--category`,
`--component PACKAGE/ACTIVITY` and `--package`.
A launcher PACKAGE is used alone. URL supplies VIEW+BROWSABLE data and accepts
modifiers except action/data. A component must belong to a supplied package.

`--grant-read-uri-permission` explicitly requests a temporary read grant.
Grants can outlive the CLI/session and allow recipients to save content.

Resolution must yield a concrete handler; a chooser/unknown handler is not sent.
Platform launch acceptance stays UNKNOWN until a visible task's actual top
package and full UID confirm the target display, or a system-confirmed permission
prompt covers the target App's own foreground task there. The receipt names that
covering activity. This proves presence at that moment, not focus, URI consumption
or business completion. Before target-display
confirmation, a query failure or an observed landing elsewhere leaves UNKNOWN
with the sent prefix; do not relaunch
just to confirm it. For virtual task reuse, migration and `unexpectedTaskMove`,
follow [display task protection](displays.md#task-movement-and-destruction).

`back`, `home`, `recents` and bare `notifications` use their system routes;
recents toggles and notification dispatch does not prove the panel expanded.
Device-level `wake --timeout 5s` needs no lease and does not unlock or keep awake.
It confirms interactive and main display ON without changing the session target.

## Node Touch

`click REF --touch` explicitly touches the center of the original node's fresh
bounds intersected with its owning window in the current directory, without
a screenshot or CLICK advertisement. Identity, scope, visibility/enabled state,
positive intersection and current geometry must be usable. A higher window whose
bounds cover that center rejects with `covered`. Bounds do not guarantee a hit.
It does not pick ancestors or automatically follow an AX failure.
AndroidCtl's own package/UID rejects. Touch sends without a receiving UID after
the [live task protection check](images.md#input-recipient-and-prefix).

If an AX click reports `failed` and the app exits, check its effects before
rebuilding the target. If the change is confirmed absent and safe to repeat,
explicit `--touch` can avoid that app's AX click path.
