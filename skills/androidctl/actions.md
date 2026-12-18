# Open apps and act on elements

## Open an app

Always launch apps through `open`. Do not bypass it with shell launches.
Use `apps` with an optional case-insensitive name or package substring to
identify the intended package.

```sh
androidctl apps Maps
androidctl open com.example.maps
androidctl open --url https://example.org
androidctl open --action android.intent.action.VIEW --data https://example.org
```

A positional package requests its launcher and must stand alone. Using
`--package` by itself has the same effect. For a typed Intent, use
`--action`, `--data`, `--mime-type`, repeated `--category`,
`--component PACKAGE/ACTIVITY` and `--package` as needed. A component must belong
to the specified package. A URL supplies VIEW, BROWSABLE and the data, so omit
action and data options. Use `--package` with a URL to choose the browser.
Only grant temporary read access with `--grant-read-uri-permission` when
intended. Recipients can save content and the grant can outlive the session.

The request needs a concrete handler. A chooser or unknown handler prevents
dispatch. Check `display` and the launch details. Confirmation requires the
intended package and full UID on that display, possibly under a confirmed
system permission prompt. It proves presence at that moment. Check focus,
the actual page and whether the app handled the URI separately. A move alone
does not establish launch success. For work displays, check
[which task was borrowed](displays.md#borrowing-a-task).

### Send Intent extras

Only if the app requires extra Intent parameters and shell use is authorized,
first run `open PACKAGE`. Confirm the app reached the session display and
check its task report. Then send the supplemental Intent to that app with
the session's actual `displayId`. Shell does not add this number for you.
Replace the display, activity and extra below with the app's actual values.

```sh
androidctl open com.example.reader
androidctl shell -- 'am start -W --display DISPLAY_ID -n com.example.reader/.ArticleActivity --es article ARTICLE_ID'
androidctl snapshot
```

Verify the app and requested content on the session display. A successful
shell exit alone cannot establish where the Intent landed.

## Choose a target

Use a current ref like `e15` (one optional `@` prefix), or exact selectors
where supported. Ref identity and readiness are checked again before input.

- **Text or label**. If marked `+reveal`, run `reveal REF` first and check the
  resulting view. If clicking text has no effect and you can safely act
  under the [receipt rules](SKILL.md#decide-from-the-receipt), click its
  clickable parent or nearest appropriate clickable ancestor. Verify which
  item it controls.
- **Offscreen item**. `reveal` asks the app to show the target once. It never
  clicks. A positive receipt with `target still offscreen` means it remained
  invisible. If needed, use the scrollable ancestor named in the suggestion.
- **Selector**. Combine `--role`, `--name`, `--text` and `--id` on the same
  node. Text is that node's own text. Values can also match after one XML
  entity decode. IDs accept a full ID or its suffix after `:id/`. Disabled
  and unavailable matches can make a selection ambiguous. Known invisible
  nodes are excluded. Inspect reported candidates and sampling gaps.
- **Different window**. Repeat the [explicit scope](observations.md#choose-a-window)
  on the action. A previous scoped observation alone does not authorize it.
  A `covered` rejection can mean the target lies outside the operating window.

```sh
androidctl locate --role button --name "Save" --action click
androidctl click e15
androidctl reveal e27
```

`locate` waits for a unique actionable target without dispatching or reserving
it. Use the returned ref only if it still identifies the intended item.
`ref-unavailable` has no actionable ref.

### When a ref no longer works

Use refs on their original device and session. A recently published ref can
survive temporary absence if window, source, role, name and row still match.
Connection or lease end clears this history.

Before any dispatch, AndroidCtl can collect a new sample once to repair a ref.
Conflicting names, rows or ambiguous identity block repair. A refusal with
`freshRepair=true` and `timing=ref-repair` includes the new tree. The rejected
ref was not verified there. Inspect the actual target before choosing new
input. Other refusals can have only a receipt. See
[choosing a sample](observations.md#choose-a-sample).

## Scroll and search

Use the container's advertised directions. `scroll` defaults to `forward`.
Both scroll commands accept `forward`, `backward`, `up`, `down`, `left`,
`right`, `page-up`, `page-down`, `page-left` and `page-right`. Page directions
require that exact action. Physical directions can map to page or generic
actions. Check the actual route in the receipt. A ready target without a route
rejects immediately. To wait for a route, use a selector with the desired
action, for example `locate --name Menu --action scroll-down`.

```sh
androidctl scroll e23 down
androidctl scroll-until e23 down --max-steps 6 --contains "Opening hours" --timeout 15s
androidctl scroll-until e23 down --max-steps 3 --text "Contact"
```

For ordinary lists, `scroll-until` needs the container ref, direction,
positive `--max-steps` and either `--contains` or exact selector fields.
It uses the [visible match rules](observations.md#wait-for-a-condition) within
the original container's strict descendants. See the
[reading recipe](observations.md#read-long-content) for articles and web pages.

A reliable visible match completes the search without clicking, even in a
partial sample or before the first scroll. The matches may be incomplete,
ambiguous or unavailable for input. Read their refs in the observation or JSON
`data.predicate.refs`. With no match, an incomplete sample pauses further
scrolling. A complete negative sample permits another step within the budget.

Check the reason for stopping, including step limit, deadline, incomplete
observation, changed container or unavailable route. The final allowed step
includes a match check. `completedSteps` counts positive receipts, while
`step` identifies the last attempt. Earlier steps can take effect before a
failure. A later match cannot resolve an uncertain scroll.

## Controls and custom actions

Use `click`, `long-click`, `focus`, `expand`, `collapse` or `dismiss` for their
advertised actions. For text fields, see [input](input.md).

Use `check` or `uncheck` for checked states. A readable match needs no input.
For a collection row AndroidCtl may click the row once and verify its unique
checkable child. Inspect `selected`, `verificationTarget`, `checkedModel` and
the state description. A row click can open details even when the check failed.
To clear a selected radio option, choose another option.

```sh
androidctl action e15 --action-label "Share"
androidctl action e15 --action-name action-7f090011
androidctl action e15 --action-id 16908348
androidctl range e16 0.5
```

For a no-argument action, use exactly one printed label, name or signed
32-bit ID. A label must be nonempty and unique with all labels fully read.
A name must identify one action. Use an ID for duplicate names. Use the
dedicated command for standard actions with typed arguments. App actions
can reject an empty argument bundle.

`range` needs a visible, enabled target advertising SET_PROGRESS. Use a finite
Android Float in the control's reported range and units. Inspect
`platformValue` and `afterRange`. A differing value fails verification and an
unreadable original target leaves it uncertain.

## Touch and navigation

`click REF --touch` explicitly touches the center of the fresh node bounds
intersected with its window. It requires usable identity, geometry, scope and
a visible enabled target. It needs neither a CLICK advertisement nor an image.
A higher window covering the center gives `covered`. Bounds cannot guarantee
a hit. See [input recipients](images.md#who-receives-input).

`back` and `home` request system navigation. `recents` toggles the overview.
`wake` wakes the main screen, even during a work display session. It requires
no session and leaves your target unchanged. Success confirms the main screen
is on and interactive. It does not unlock the phone or keep the screen on.
