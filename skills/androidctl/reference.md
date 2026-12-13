# AndroidCtl command and result reference

Follow [the task workflow](SKILL.md) when choosing commands. Read an offline
topic by its filename stem, including `SKILL`. Use `androidctl --help` for
global options and `androidctl open --help` for a command's parameters.

## Command index

| Topic | Commands |
| --- | --- |
| [Connection](connection.md) | `pair`, `devices`, `device select`, `device address`, `device trust`, `device forget`, `use`, `status`, `daemon status`, `daemon stop` |
| [Displays](displays.md) | `session open`, `session close`, `session takeover` |
| [Observations](observations.md) | `snapshot`, `find`, `wait` |
| [Actions](actions.md) | `locate`, `click`, `long-click`, `focus`, `check`, `uncheck`, `expand`, `collapse`, `dismiss`, `action`, `range`, `reveal`, `scroll`, `scroll-until`, `apps`, `open`, `back`, `home`, `recents`, `wake` |
| [Input](input.md) | `fill`, `ime`, `key`, `type`, `select` |
| [Images](images.md) | `screenshot`, `tap`, `swipe`, `drag`, `pinch`, `timeline` |
| [Notifications](notifications.md) | `notifications`, `notifications list`, `notifications get` |
| [Clipboard](clipboard.md) | `clipboard get`, `clipboard set`, `clipboard clear` |
| [Jobs and files](jobs-files.md) | `shell`, `job get`, `job cancel`, `job output`, `push`, `pull` |
| [Local files](#local-files) | `help`, `skill`, `apk` |

## Global options

Use `--device`, `-s` or `--session`, `--workspace-root` and `--json` before
or after commands, including nested groups. The last explicit value wins.
See [selection order](connection.md#select-the-right-device) for defaults.
`androidctl --version` reports the installed release.

Use `--` at the command that takes a literal argument. For example,
`androidctl fill e15 -- --json` enters the literal text `--json`. A separator
at the root ends only root option parsing. A subcommand still parses its own
options.

## Local files

`help TOPIC` returns the installed Markdown, even with JSON output selected.
`skill --out NEW_DIRECTORY` exports the top-level Markdown files with per-file
hashes. `apk --out NEW_PATH` exports the bundled Android app and reports the
path, hash and version. A source installation may report `apkUnavailable`.
Both exports run offline and require a new target in an existing parent.
Inspect any partial output after failure. Follow the
[installation boundary](connection.md#pair-and-connect).

## Read a receipt

The first line states the command and main result. On failure, look for the
reason and code. An explicit `exit=N` identifies a process exit different from
the default for that result. Empty slots show `-`. The body can also include
the command's own content, such as a tree, app list, job output or help text.

| Slot | Fact | What it tells you |
| --- | --- | --- |
| `sent:` | Dispatch state | UI inputs and shell or transfer starts report `true`, `false` or `unknown`. Reads, session management and job queries or cancellation show `-`. |
| `sent:` | Input arguments | Input target, point, gesture, keys, cancellation, reveal or text length. |
| `sent:` | Dispatch route | `dispatchStarted`, mapped scroll route, touch channel or missing step results. |
| `sent:` | Fill steps | `focus`, `fill` and any `submit`, with each step's own outcome, reason and evidence. |
| `sent:` | Action callback | `callbackError` describes a platform callback problem. |
| `target:` | UI targets | `ref` identifies the selected or resolved control. `requestedRef` identifies a requested control when only the request is known. `submitTarget` identifies a different control used for submission. `display` identifies where an open landed. |
| `target:` | Display target | `target` identifies the display the command acts on. |
| `target:` | Implicit device and session | `device` and `session` identify where the command ran, with the selection source. |
| `target:` | Selected device | `device` names the device chosen by the selection command. |
| `target:` | Previous session | `previousSession` names the session the command closed, replaced or reused. |
| `target:` | Tasks at session close | `taskResults` identifies the tasks handled by `session close` and reports each outcome. |
| `target:` | Job ID | `job` identifies the started, queried or cancelled job. |
| `screen:` | Page change | `change` and notes on comparison, loading and settling. |
| `screen:` | No change observed | An indented line limits this finding to the observation window. |
| `screen:` | Observation and timing | `cached`, `fresh` and `timing` describe a printed or saved sample. Also check match counts, notices, loading and offscreen indications. |
| `screen:` | Value verification | Verification result, source, values and errors for the control. |
| `screen:` | Condition match | `match` summarizes the sampled predicate. |
| `screen:` | Sampling gaps | `observationWarning` identifies missing or incomplete records. |
| `files:` | Observation path | `snapshotPath` locates the saved observation. |
| `files:` | Image path | `imagePath` locates the saved image. |
| `files:` | Other written paths | Paths written by jobs, transfers and local exports. |
| `next:` | Focused editor | A possible `ime REF` action for the focused input. |
| `next:` | Adjust scope | Correct the requested window or package. |
| `next:` | Empty work display | Open an app first if no departure was reported. |
| `next:` | Missing observation | The CLI may suggest `snapshot` when no observation is available. See [when another read is allowed](SKILL.md#handle-a-failed-screen-read). |
| `next:` | Uncertain result | A suggested check on a read, job or action. Apply the [failed read](SKILL.md#handle-a-failed-screen-read) or [uncertain action](SKILL.md#uncertain-actions) rules first. |
| `next:` | Output queries | Commands for retrieving job output. |
| `next:` | Accepted syntax | Help for correcting command arguments. |
| `next:` | Task instructions | Guidance on [departures](SKILL.md#check-for-task-movement-first), [main-screen protection](displays.md#when-an-action-reaches-the-users-app) or [return errors](displays.md#read-return-evidence). |
| `next:` | Check local connection | Inspect daemon status after a local cleanup problem. |
| `next:` | User intervention | A failure requiring user action can say `Stop and tell the user.` Codes inside successful result data do not trigger this message. [User release](SKILL.md#if-the-session-ends) has its own instructions, even on a successful `status` or after a completed action. |
| Body | Focused text | Where the requested text was seen. |
| Body | Clipboard | Content, read or write result and readback. |
| Body | Notifications | Counts, omissions and delivered items. |
| Body | Text selection | Selection attempt, focus and before or after ranges. |
| Body | Launch | Intent, handlers, launch and landing evidence. |
| Body | Search progress | Steps, stop reason, cutoff and final check. |
| Body | Image properties | Dimensions, format, mapping, crop and marks. |
| Body | Delivery problems | Observation, window, image or cleanup errors. |
| Body | Error details | Additional messages, affected argument, subject or stage. |
| Body | Result details | Success notes and further lines of a failure reason. |
| Body | Device selection problem | Why device selection failed. |
| Body | Empty list | No paired devices or matching apps. |
| Body | Session cleanup | Confirmation of UI cleanup. |
| Body | Local cleanup failure | `localCloseError` describes unconfirmed connection cleanup. |
| Body | Device source only | `deviceSource` when the source is known without a device ID. |
| Body | Current session display | `target` in status describes the current session. |
| Body | taskAction | How an open started, reused or borrowed a task. |
| Body | taskMovement | Which tasks left the work display. |
| Body | taskResults outside session close | Task outcomes when recorded. An `open` receipt can show the task's location before the move. Check `taskAction`, [landing evidence](actions.md#open-an-app) and a fresh observation. |
| Body | workDisplays | Work display states and outstanding returns. |
| Body | finalHandlings | Final attempts and their results. |
| Body | taskVisibilityWarning | Earlier tasks whose visibility remains unconfirmed. |
| Body | mainProtection | Protection mode and return attempts. |
| Body | exposedTaskId | The task revealed by a departure. |
| Body | uiRefsInvalidated | Whether old UI references were invalidated. |
| Body | Task details | Return timing, evidence, warnings and protection limits. |
| Body | Task instructions after a stop | When user intervention takes priority, task instructions accompany the details here. |

### What was printed

For UI observations, `end:` counts the printed observation text or summary in
UTF-8, including line endings and any window text for screenshots. It excludes
extra receipt details and image bytes. Other commands, including clipboard
operations and structured notification reads, count the command body.

Use `fullObservationPrinted` to tell whether the entire observation printed.
`printedBytes` and `fullBytes` indicate sizes only. Even a fully printed
observation can accompany a failed read, marked `readSucceeded=false`.

Bodies above 64 KiB normally print a summary with the saved file path.
After input is sent, an earlier tree can be saved without being printed.
Text abbreviates inline `data:` payloads. Check the saved full body when
needed. Use `--no-print` to suppress the body. Where available, `--print`
requests the full view and conflicts with `--json`. Raw views default to
file delivery. See [files and delivery](images.md#files-and-delivery).

### Exit codes

| Exit | Default result | Meaning |
| ---: | --- | --- |
| 0 | `done` | The requested command condition completed. |
| 1 | `failed` | A known failure, unmet condition, cancellation or required delivery failure. |
| 2 | `not sent` | The requested input was not dispatched. Check [transfer rules](jobs-files.md#check-publication-and-cleanup-separately) for files. |
| 3 | `UNKNOWN` | Dispatch, receipt, verification, persistence or cleanup is uncertain. |
| 4 | `still running` | A job or daemon stop is still in progress. |

The exit describes the entire command. A delivery error can turn zero into
a nonzero exit while preserving the main result and any existing nonzero
exit. An observation gap alone need not change the action result. A failed
stdout write can leave no result line. With a nonzero exit, preserve any
known steps and treat missing results as [uncertain](SKILL.md#uncertain-actions).
Late callbacks do not revise a terminal result.

## Check UI release

To establish UI resource release after `UNKNOWN`, compare the original capture
with a successful fresh `snapshot` on the same device and session. Use no
ref or cache option. Confirm the same Worker UUID before the colon in both
capture IDs. JSON can show `snapshotCached=false`. A partial tree can establish
release without proving that the action had no effect. Without the original
capture or with a different Worker this check is inconclusive. Time alone
does not establish release. [Jobs](jobs-files.md#track-the-original-job) use
their original IDs instead.

## Read JSON

`--json` prints a structured result and paths. Read saved files for the tree
and image. The top level holds `command`, `result` and any reason, error and
explicit exit. Look under `data` for operation-specific fields. Missing facts
remain unknown.

- `requested`, `resolved`, `selected`, `dispatchStarted` and `platform` describe
  the route and evidence for dispatch. Error details can include the affected
  argument or subject, stage, code and message.
- `capture`, `snapshotCached` and `snapshotBeforeAction` describe the sample.
  Use `snapshotPath` and `imagePath` for delivered files.
- Long values can become a summary with a preview, original length and omitted
  count. For example, `containsSummary` can replace a long search echo without
  losing the step and matching-ref facts. Do not use a preview as a full value.

## Time budgets

Use nonnegative integers with `ms`, `s`, `m` or `h`. Only zero may omit the unit.

| Budget | Default | Range |
| --- | --- | --- |
| Ordinary UI `--timeout` | 5s | 1ms to 60s |
| Standalone screenshot `--timeout` | 15s | 1ms to 60s |
| Action `--settle` | 1500ms | 0 to 60s |
| Shell `--run`, `--wait` | 10s, 10s | Run 1ms to 10m, wait 0 to 60s |
| Background shell | 10m, 0 | Same limits |
| Transfer | 10m, 10s | Same limits |
| Job get `--wait` | 0 | 0 to 60s |

Connection, queueing, dispatch, verification and attachments share the request
budget. Settle caps observation without extending the request. Checked-value
verification uses the request budget. An attached image receives no extra
screenshot time. A wait limit does not cancel a job. Synchronous device or
file operations can keep resources busy beyond a response. Reported timings
can overlap, so their sum is unreliable.
