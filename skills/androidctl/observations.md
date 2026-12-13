# Read the screen

## Choose a sample

| Need | Command | What you get |
| --- | --- | --- |
| Current screen after a transition | `snapshot` | A fresh tree for the selected scope. |
| Another view of the same screen | `snapshot --cached` | The current sample, including its original capture identity. |
| A smaller subtree | `snapshot REF` | The current sample rooted at that ref. |
| Text anywhere in collected content | `find QUERY` | Deepest matches and ancestors, including offscreen matches. |
| A unique actionable control | [locate](actions.md#choose-a-target) | A check of the target for the requested action. |
| Visual evidence | [images](images.md) | An image you can inspect alongside the tree. |

`find` searches normalized substrings in names, editable values, details,
state descriptions and ID suffixes. It includes text folded into other nodes.
It normally reuses the current sample. A search after an unsettled or loading
action or with zero cached matches can collect once more in the same scope.
A cached or ref view leaves that refresh available. The `fresh` marker means
the tree was read again. Find never scrolls or searches unloaded content.

```sh
androidctl snapshot --cached --interactive
androidctl snapshot e15 --all
androidctl find "Departure" --context 1
androidctl --json snapshot --cached --raw
```

## Read long content

1. Read the tree first. For a large response, search the saved observation file
   for headings, relevant phrases and the end of the text. Check the
   [footer](reference.md#what-was-printed) if the host cut off the output.
   A full file covers the collected view, which can be shorter than the page.
2. On web pages, take a snapshot after opening. Look for actual article or
   page content. Use `find` to locate sections, including those offscreen.
   Follow the [reveal instructions](actions.md#choose-a-target) to bring a
   match into view. Use a [screenshot](images.md) to check visual details or
   readable text missing from the tree.
3. For unloaded sections, move one screen at a time using the relevant
   container. Keep a short phrase from the last paragraph and look for overlap
   after the move. Record new text in order and check for skipped sections.
   For an article pinned inside a native app's system WebView, avoid continuous
   scrolling and `scroll-until`. Check progress after each single move.
4. Stop at a reliable ending. Repeated text alone may indicate a stalled or
   loading view. If parts are missing, describe the gap instead of claiming
   to have read the entire page.

## Choose a window

The default needs exactly one operating window on the session display. Main
uses the active window, a work display the focused window. Both exclude the
input method. A system window can qualify.

For a known target you can choose one scope on a fresh read.

- `--in PACKAGE` needs one unambiguous window with verifiable ownership.
- `--window ID` selects one current window. If absent, the receipt names the
  requested ID. Its absence from the current list does not prove destruction.
- Repeat `--windows ID` for a collection, or use `--all-windows`. Windows share
  a collection budget. An absent member stays unavailable.

Cached reads, ref views and `find` cannot change scope. A directory entry alone
does not establish readable content. Inspect full, partial, unread, protected
or unavailable states. Management windows and roots with unknown ownership
can have directory metadata but no readable content. For errors apply the
[failed read rule](SKILL.md#handle-a-failed-screen-read).

## Narrow or expand the view

`snapshot`, `find` and `locate` support the following display options. These
change the view of the sample without changing selector matching or action
eligibility.

| Option | Use |
| --- | --- |
| `--all` | Include reported invisible or offscreen nodes. For find, remove the default limit of 20 matches. |
| `--interactive` | Keep action targets and their ancestor paths. |
| `--boxes` | Show geometry, including window bounds. |
| `--depth N` | Limit projection depth, starting at zero for roots. |
| `--max-chars N` | Limit rendered node lines without splitting a line. Metadata and omission records are separate. |
| `--context N` (find only) | Include adjacent sibling subtrees. |

An offscreen ref includes its offscreen subtree. A visible ref normally shows
visible descendants. Visibility needs a positive area inside the window and
accessibility visibility. A zero-area ancestor can still have visible children.
A visible node can be obscured, and a name can include invisible descendants.

Read the [basic line](SKILL.md#work-one-step-at-a-time) first. Strings use JSON
quoting. Distinguish `value=""`, `checked="mixed"` and unknown values.
`+NAME` marks an advertised action. A description such as
`+long-click="show tooltip"` still uses `long-click REF`. Additional actions
can have an `action-label` or `action-name`. See [custom actions](actions.md#controls-and-custom-actions).
Compact text can fold empty wrappers and omit redundant windows, routine
action advertisements and events other than toast text.

### Gaps and raw data

Follow omission records to expand a filtered view of the same sample.
Collection itself is bounded by 8,192 nodes, 8 MiB of tree data and a
three-second allowance within the request budget. Check `partial`, `missing`
and reported observation problems. A reliable positive match can be useful
in a partial sample. Absence, uniqueness and complete equality require more
evidence. A missing-record count does not count missing descendants.
`incompleteParents` and `offscreenIncompleteParents` count collected parents
with incomplete children.

For a discrepancy, preserve the image and current sample before another action
or fresh read. Use `snapshot --cached --raw` and match its capture to the one
in question. Raw saves the full received JSON including window, tree, image and
artifact metadata and recent event facts. It cannot recover uncollected nodes.
`find QUERY --raw` accepts the query. Omit projection options, find context and
subtree refs in raw mode. Cached events do not update. Toasts alone cannot
establish the state of a control.

## Interpret changes

Check capture identity, sample age, cache use and timing independently.
`timing=before-action` describes an earlier view. A missing comparison baseline
means change could not be determined. A transition warning means the page may
still be loading. The main screen's power state alone cannot tell you whether
a different target display is on.

`observedChange` separates window, selection and content comparisons. JSON
`data.change` can summarize these. Changes need not have been caused by your
action. If a selected window disappears, an action can return a default-scope
view while preserving the original window's absence and the action result.

Some launches, clicks, ref keys and submissions can use the remaining request
budget for the first usable tree when the previous window cannot be confirmed.
Ordinary post-action sampling uses the [settle cap](reference.md#time-budgets).
Two identical complete samples without an app window can end sampling. An
unavailable app root is different from a complete empty tree.

## Wait for a condition

Use one read-only condition. Choose a scope and `--timeout` as needed.

```sh
androidctl wait --contains "Departure time"
androidctl wait --role button --name "Save"
androidctl wait --gone --name "Loading"
androidctl wait --app com.example.maps
androidctl wait --screen-change
```

- `--contains` checks visible text, descriptions and state descriptions,
  excluding hints. It normalizes Unicode, case, spaces and hyphens.
  [Selectors](actions.md#choose-a-target) stay exact. One reliable visible
  match suffices, even if the sample is partial or the control is disabled.
  Read the ancestor paths and ref availability. JSON keeps all matched refs.
- `--gone` needs selector fields and a complete tree with no true or unknown
  matches. For a single window, two successful directories in a row omitting
  it also qualify with `basis=windowAbsent`.
- `--screen-change` needs the same session's current complete published tree
  with a matching scope policy. A directory change can count. A newer partial
  tree displaces the baseline. Image-only captures create no tree baseline.

A missed condition by the deadline is a failed wait. For gone, two consecutive
samples hitting the same collection limit can end it earlier. Check
`collectionCutoff` and any current page for the reason. A successful app or
screen-change wait can return status alone. Use the cached view for details.
