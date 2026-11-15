# Reading Observations

## Observations And Targets

`snapshot` collects a new sample. `snapshot --cached [REF]` and `snapshot REF`
read the current sample; they do not refresh the page. A visible REF normally
shows visible descendants; an offscreen REF includes its offscreen subtree.
`--all` includes offscreen descendants for either. `find` normally reuses the sample.
After an unsettled or still-loading action, the next find collects once in the
same scope, unless a newer sample has already replaced it. Explicit cached/REF
reads leave that refresh available. Cached reads retain sample identity; age is in JSON.
Zero cached matches also trigger one fresh collection in the same scope and
request budget. The text marker `fresh` means a new tree was actually read.

```sh
androidctl snapshot
androidctl snapshot --cached --interactive
androidctl snapshot e15
androidctl find "Destination" --context 1
androidctl --json snapshot --cached --raw
```

Find searches collected name, editable value, detail, state description and ID
suffix by normalized substring, including offscreen and consumed text. It returns
the deepest matches with ancestors. The default shows 20. `matches`,
`offscreenMatches` and shown counts are reading facts,
not a count of distinct actionable targets. Find never scrolls or searches
uncollected lazy content; use [scroll-until](actions.md#scroll-and-bounded-search).

Visible nodes must be reported visible by accessibility and have positive area
inside their owning window. A zero-area ancestor does not hide visible children.
This does not establish pixel visibility or occlusion.
`--all` includes reported invisible nodes as `offscreen=true` and removes find's
20-match limit. Node attributes and action details use the same rules in both
views. Window rows can retain more metadata in the all view. It does not collect
more or establish occlusion. Use actual screenshots for visual questions.
Names can include collected invisible descendants. A node's `clickable` or
advertised action does not establish current readiness.

Text saves the full observation body. Above 64 KiB (65,536 UTF-8 bytes), it prints
a summary with capture, sampling gaps, full UTF-8 byte/line counts and file path.
Its suggestions narrow the current page, find or REF view; the saved body is full.
Explicit `--print` prints the full body;
use it only when needed. Global `--json` instead prints the
Result and file paths; it does not put the tree on stdout. `--raw` saves the
full received processed sparse `{windows, tree, image, artifacts}` object,
without printing it. Raw cannot combine with `--all`, `--depth`, `--max-chars`,
`--interactive`, `--boxes`, or find's `--context`; `snapshot REF --raw` also rejects.
Find's query text remains accepted. Use `snapshot --cached --raw`
for all current facts, or omit raw for a projected view. `--raw --print` prints
the whole JSON. It is not an additional system dump.
See [files and delivery](images.md#files-and-delivery-failures).

## Reading Options And Lines

Snapshot, find and locate accept `--all`, `--boxes`, `--depth N`, `--interactive`
and `--max-chars N`. Find also accepts `--context N` for adjacent sibling subtrees.
Depth starts at zero; interactive retains action targets and their ancestors.
These options change reading, not selectors or executable refs. Actions/wait use
the default view and accept `--no-print`; re-read with snapshot --cached to change it.

Max-chars limits complete rendered node lines, never splitting a string/line;
metadata and omission records are outside it. Omission records give counts,
reasons and same-sample continuation commands. They differ from collection gaps
and host-tool truncation. Expand the same saved file for host truncation;
collect again only for missing device facts or a changed state.

The [common loop](SKILL.md#the-common-loop) shows the basic node line.
Strings are JSON-quoted; attributes use `field=JSON`, and a bare field is true.
`value=""`, `checked="mixed"` and unreadable facts remain distinct. Empty wrappers
can fold; find keeps meaningful, clickable and nearby scroll ancestors and context.

Standard advertisements use `+NAME`, or `+NAME="description"` when labeled;
`+long-click="show tooltip"` still uses `long-click REF`. Custom advertisements
outside the platform standard IDs show `action-label="Share"` when fully callable
by that label; otherwise they show a short `action-name`.
Use the corresponding option of `action REF`.
Default text omits ordinary focus/selection/navigation advertisements, redundant
click and unlabeled web context-click. Unnamed platform-standard actions are
omitted; copy/paste/cut and dedicated fill/set-progress advertisements remain.
Raw exposes the received facts, including fields omitted from the text view.

The short `androidctl key=value` source line retains full capture identity and
cache/before-action markers. A short `observation {JSON}` line reports sampling
gaps. Events show only toast text. Window geometry requires `--boxes`.
Single-window directories omit the redundant window row by
default. Other defaults are compact; absence is not a general false/empty rule.
Raw preserves received fields and their gaps.
The screen line marks known main lock/non-interaction and target-display OFF
states; unknown values add no marker. Main non-interaction does not mean a work
display is OFF.

### Window Scopes

Choose one scope: default operating window, `--in PACKAGE`, `--window ID`,
repeated `--windows ID`, or `--all-windows`. Main defaults to the uniquely active
non-IME window; virtual uses focused non-IME. Package selection must be provable.
Explicit window collections share one collection budget and can return a partial
forest. An absent requested member remains unavailable; no replacement is chosen.
Cached/REF/find reading cannot choose a new scope. Repeat scope on a later action
to authorize a target outside the current operating window.

Directory presence does not mean window content was read. Each content state
reports full, partial, notRead, protected or unavailable facts. No readable roots
is not a complete empty tree. AndroidCtl's management nodes and unknown-ownership
roots are protected; directory metadata can remain visible.

Collection is bounded by 8192 nodes, 8 MiB tree data and a 3s collection allowance
within the request budget. `partial`, `missing` and
snapshot problems describe actual gaps. Reliable local refs/positive values can
remain useful. Absence, complete-tree stability and ordinary selector uniqueness
need their own evidence. Selector rejections report gaps that prevent uniqueness.

### Line Defaults And Gaps

Raw keeps the original missing list; compact lines keep relevant displayed-node
gaps and summarize the rest. An empty missing list does not establish a complete
page. `missingRecords` counts records in that list, not missing descendants.
`incompleteParents` and `offscreenIncompleteParents` count collected parents
marked with incomplete children. Node lines retain those child gaps in REF views.
Optional role/tooltip/heading/URL facts can help reading but do not replace
identity or prove business state. Unknown counts and unreadable values remain
unknown, including collection dimensions reported as -1.

For a gap or image/tree discrepancy, preserve the current sample before another
fresh action/snapshot replaces it. Use `--json snapshot --cached --raw`, check its
`data.capture` against the original capture, then inspect relevant nodes/ancestors. Keep the original
image too. Later raw or images cannot recover an old sample's missing facts.

## Post-action Sampling

`page may still be transitioning` flags unsettled/loading observations;
`no comparison baseline` means change could not be compared, without claiming
that the page is still changing.
Cache, before-action timing, missing observation and sample age remain independent.

`observedChange` separates window, selection and content judgments. Local value
verification can succeed while page change remains unknown. A partial tree can
establish a directory/window change but cannot prove complete content equality.
Unchanged observations do not prove nothing happened between them; changes do
not prove causality or business readiness. JSON keeps an optional `data.change`
matching the receipt's `change=` state word, alongside the actual baseline and
sample times; `data.change` is omitted when no state can be derived.
If a selected single window disappears, an action may deliver a
default-scope observation while preserving its absence and original action facts.

For open, click, long-click, explicit action, a key with REF and fill with submit,
the first usable tree can use the request budget unless the sampled inventory
establishes the same window identity as before dispatch. Unchanged windows use the
ordinary observation deadline for collection and retries. Two identical complete samples
without an App window can end sampling; unavailable App roots are not empty trees.
Back/home/recents and keys without REF keep their ordinary observation cap.

## Waiting

Wait is read-only and accepts one condition, with shared scope/timeout:

```sh
androidctl wait --contains "Ready"
androidctl wait --role button --name "Save"
androidctl wait --gone --name "Loading"
androidctl wait --app example.package
androidctl wait --screen-change
```

Contains matches visible text/descriptions/state descriptions, excluding hints
and unknown fields, with NFKC/case/whitespace/hyphen normalization. Selector
fields remain exact. Positive waits can succeed on reliable matches in a partial
sample and need neither uniqueness nor action readiness. Offscreen nodes cannot
confirm arrival. Node waits return their actual matches and ancestor paths.
`data.predicate.refs` can include unavailable refs; consult the body's ref status.
Unknown visible text facts can leave a negative text check incomplete.

Gone requires selector fields and a complete tree with zero true or unknown
matches. With a single --window, two consecutive successful directories omitting
that window also satisfy it with `basis=windowAbsent`; this proves observation
absence, not destruction.

Screen-change requires the same session's current complete published tree and
matching normalized scope policy. Reopening needs a fresh snapshot; a newer
partial tree cannot reuse an older complete baseline. Directory changes can
satisfy it even when content is unreadable. Image-only screenshots preserve an
existing matching tree baseline but create none themselves.

Unmet gone waits stop after two consecutive samples hit the same node/byte
or three-second collection limit; `collectionCutoff` distinguishes a collection
limit from a request or settle cutoff. Other conditions continue within the
request budget. Node-match receipts show up to 20 refs and the total; JSON retains
all refs.
Successful non-node waits print status without a body/file; read snapshot --cached
if needed. Failed waits return the current page with cache/gap facts. An admitted
wait whose budget expires is failed, even if no first observation was obtained.

## Recent Event Facts

Default lines show only toast text, including in oversized summaries. Raw retains
`windows.recentEvents` and omissions; cached reads add no later events. No printed
toast does not mean no events. Events grant no REF or proof of business state,
readiness or gone. Node, directory, image and action receipts take priority.
