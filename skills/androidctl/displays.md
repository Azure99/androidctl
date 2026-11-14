# Main And Work Displays

Use one unique named session per task and open its target explicitly:

```sh
androidctl --device DEVICE -s task session open --display main
androidctl --device DEVICE -s task session open --display virtual --replace
androidctl --device DEVICE -s task status
androidctl --device DEVICE -s task session close
```

Without --display, open follows an existing lease's display or starts a new main
session. Replacement and takeover require --display; replacement can end the old screen.
Same pairing/name follows one lease across hosts/workspaces. UI, apps,
notifications, clipboard, shell/file starts need a current lease; status, pairing,
wake and existing job/transfer completion have their own admission.

Same-kind open reuses refs, images, tasks and original idle timeout, even with
--replace or a different --idle. To change kind, close first or use --replace.
Idle accepts whole seconds from 1s to 24h, default 30m. Status reports remaining
idle seconds without renewing. After an actual expiry, sessionRequired says it
expired and status reports callerSession=expired (JSON callerState); explicitly
reopen. An open/takeover
receipt includes a nonempty previousSession when an earlier holder is reported.
For an expired virtual session the error also says to use
--display virtual to continue there. An omitted-display open starts main and
prints the same reminder. Takeover changes owner/name
within the same pairing only when foreground resources are empty, and requires
user instruction.

## Work-display Requirements

Virtual creation needs actual shell permissions, secondary-display/multi-window
support and main ON/unlocked. Static rejection preserves the old lease; actual
creation can fail after replacement starts without restoring it. Input needs main
ON/unlocked and target ON. There is no automatic keep-awake or recreation.

Snapshot, refs, waits, screenshots, ordinary input and open follow the lease's
actual display. Main uses its active non-IME window; virtual uses focused
non-IME, including a system window. Specify a window if scope is unknown.
Virtual home/recents/bare notifications are unsupported. Device wake preserves
the target but does not unlock or keep awake. Clipboard, structured notification
reads, apps, shell and files retain device scope.

A work display shares App processes, data, accounts and playback with main.
Separate tasks do not isolate shared state. Removing it destroys its contents,
including unsaved UI. The [homepage](SKILL.md#start-a-task) covers the essential
choices; the following task details help diagnose blocks and decide return/discard.

## Task Movement And Destruction

Before virtual open, a complete live-task query blocks an App already owning a
user0 task on another display, even if invisible. Use `open --move-existing` only
when the user explicitly asks to move that App. Query failure blocks launching;
the list covers attached live tasks, not every recent task or middle Activity.
Authorized moves can complete normally and list moved tasks.

Main and virtual launches confirm visible actual top package/full UID on the
target display, or a system-confirmed permission prompt covering the target App's
own foreground task. An unconfirmed landing stays UNKNOWN with platform facts;
a query failure or confirmed other-display landing stops immediately. If this
open newly brings an unauthorized foreign task into virtual, unexpectedTaskMove
takes priority: the action happened, do not repeat it, and tell the user which
App moved. Already-present foreign tasks are handled before destruction.
After a confirmed virtual landing, the final check retains incoming-task and
other-display detection; a new top-level dialog does not undo confirmation.
A failed final task query reports its diagnostic without erasing that fact.

Before caller-requested destruction, these commands inspect tasks **before**
ending the lease:

- `session close` when the target is virtual.
- `session open --display main --replace` replacing virtual.
- `session takeover --display KIND` when the old target is virtual.

By default, these commands return moved and identified foreign tasks to main,
confirm the original task IDs there, then destroy the old display. On takeover,
these tasks belong to the session being taken over. Same-kind
open --replace reuses the display. Receipts group explicitly moved and
identified foreign tasks in `rescueTasks`, with `source=moved|foreign`.
Other tasks, including tasks of other system users, appear in `disposableTasks`.
These groups describe the pre-release task snapshot; `destroyed` reports actual
cleanup confirmation. All three commands accept this option:

| Option | Actual behavior |
| --- | --- |
| `--discard-tasks` | Destroys the old display together with its tasks without returning them, including when task inspection failed. |

Returning tasks brings the App to main's front and may deliver
another Intent/add a page. Multiple tasks of one App cannot be selected
individually, and returning one may bring a different task of that App to main;
unexported entries may not return. Any return failure reports failed,
lists returned/unreturned tasks. The display/lease is preserved if it is still
current; device-side release or revocation can end it during task processing.
Discard remaining tasks only when intended. Query failure otherwise preserves the lease/display;
return cannot bypass it. Disposable tasks still die after successful return.

Checks occur at open and before caller destruction, not after every action, and
cannot prevent later App-driven movement. Idle expiry, worker exit/restart and
device-side release, revocation or executor Stop still destroy virtual directly,
without task protection/return. Host daemon stop/device forget do not end its lease.
Failed release receipts give remaining idle seconds when the original lease is
still current. Snapshot renews the lease; status does not. Expiry records work-display
tasks before destruction and attaches that record to later sessionRequired errors.
Its `rescueTasks` group records tasks that were not returned.
The record can be pending or unavailable and is lost when the worker exits.

## Closing And Cleanup

JSON keeps full task details. Partial/inspection-failed dispositions
retain their full details in text.

Once destruction is admitted, close ends the lease even if cleanup is uncertain.
Actual cleanupError or deadline retains that fact and exits 3. Query status and
retry session close for remaining display/callback release; it creates no lease.
Unconfirmed UiAutomation unregister requires the user's ordinary **Stop idle
executor** on the device; do not try another registration to prove release.

Cleanup from expiry finishes before subsequent UI work. Actual cleanup failure
blocks new UI/virtual work and is reported as diagnostics.uiCleanup. With no lease,
an explicit main open can publish metadata for shell/files without UiAutomation;
new business still needs that open. A released lease does not kill started jobs.
Status/management report actual target kind/displayId or null; no lease does not
prove no old resources remain.
