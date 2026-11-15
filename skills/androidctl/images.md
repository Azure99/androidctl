## Files And Delivery Failures

The artifact root is `--workspace-root`, then `ANDROIDCTL_WORKSPACE_ROOT`, then
CLI cwd. It must already exist; no parent search occurs. Automatic bodies use
`.androidctl/snapshots` as `.txt` or raw `.json`; images use `.androidctl/shots`.
Text UI paths are JSON-quoted and relative to CLI cwd when possible; JSON paths
and actual file I/O remain absolute. Relative explicit paths resolve from cwd.

Bodies exclude the result line; [printing and raw options](observations.md#observations-and-targets)
control their representation. A summary never replaces a missing body file.
Snapshot/find accept
`--out` for a new body file; snapshot/screenshot accept `--image-out` for a new
image file. Both require an existing parent. The selected representation/MIME,
not the suffix, determines contents. Explicit --print on snapshot/find/locate/
screenshot conflicts with global JSON.

Judge delivery per artifact:

| Artifact | Required delivery |
| --- | --- |
| Plain body successfully printed, with automatic saving | Any automatic save failure is a warning; result/exit stay unchanged. |
| Default summary for an oversized body | The full body file must be saved. Snapshot/find fail without it; known action, wait and locate results remain with exit 1. |
| JSON, no-print, raw body, or explicit --out | The body file must be saved; printing does not replace an explicit/raw file. |
| Successful non-node wait or ordinary rejected action | No page body/file is required. |
| Refused action with `freshRepair=true` | Its new tree follows normal observation delivery; delivery errors preserve not sent/exit 2. |

Snapshot/find also require their actual tree; screenshot requires its image.
Known action results survive attachment, render/save/print failures and local
interruptions, with received step facts and saved paths retained. Read delivery
errors and obtain only missing observations; do not resend the action.
Actual stdout failure is not successful delivery. Exit rules are in
[reference](reference.md#results-and-budgets).

Automatic history shares 150 files/20 MiB and can reclaim matching tool filenames,
including edited/replaced ones and explicit files with matching cache names.
Copy lasting deliverables elsewhere. Existing broad cache-directory permissions
are tightened once; successful repair is ordinary success. On a path/permission
failure use a suitable existing workspace or repair the reported path; preserve
unrelated objects. Each save starts only within request time, though an in-flight
write can finish later. Failed write/close and attempted cleanup are reported.
AndroidCtl's management UI is hidden from screenshots/recordings/screen sharing.

## Input Recipient And Prefix

Image gestures and `click REF --touch` send on the target display without a
receiving UID condition. Before dispatch, a live-task query rejects visible
tasks identifying AndroidCtl through base/top, real/original Activity, base Intent
or top ActivityInfo; query failure also sends nothing. Settings launched by its
management task are blocked. This is not a receiver/hit guarantee.
REF keys and fill's Enter fallback retain their original-target UID condition.

