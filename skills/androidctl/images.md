# Images And Delivery

Complete screenshots default to JPEG quality 80, longest edge at most 1280 pixels
without enlargement. `--image-format png` selects an original-size PNG.
`snapshot --screenshot` collects nodes and a current image; standalone screenshot
collects an image and rootless window directory, without nodes. Tree and image
times are separate, even with matching file stems or one capture handle.

```sh
androidctl snapshot --screenshot
androidctl snapshot --screenshot --marks
androidctl screenshot --image-format png --image-out full.png
```

Open the actual delivered `imagePath` with the host image tool before a visual
decision. Text reports path/dimensions; JSON uses `data.imagePath` and
`data.image.width/height`. A complete image with unknown mapping remains readable.
Actions accept `--screenshot` for a plain default JPEG. Format, marks and explicit
image paths belong to snapshot/screenshot; `--image-out` implies an image request.
Cached/REF snapshots and find cannot request a new image.

## Marks

Use **`snapshot --screenshot --marks`** for boxes and complete REF labels on
visible public targets with usable identities/bounds. Standalone
`screenshot --marks` is rejected because it has no node tree. Marks alone do not
request an image. `data.image.marks` reports count,
omitted targets, tree source/partial and any no-target reason.

At most 40 targets are marked. Labels preserve the real REF; a box is not a hit
or readiness guarantee. Labels can overlap or cover content. Request a plain
image when needed; it captures new pixels rather than removing marks from the
old capture. Marks do not make tree and image simultaneous.

## Fresh Regions

After a complete image, capture a fresh native PNG using one form:

```sh
androidctl screenshot --region 100 200 400 500 --image i123456789
androidctl screenshot e15 --image-out detail.png
```

Rectangle edges use the most recent complete delivered image's pixels, with
right/bottom excluded. The nonempty rectangle must fit it; both axes map outward
to native pixels. REF regions instead refresh the original object's identity,
root and current bounds; they do not scroll, focus, repair or collect a new tree.
The refresh and image capture are separate moments. A hidden target or empty/out-of-frame
current bounds rejects as notReady; an explicit rectangle keeps its parameter/region errors.

A region captures **new pixels** using the complete image's coordinate dimensions;
it does not crop retained old pixels. It can be taken after an action or after
the complete image's 120s input age limit, but connection, target, native size and
rotation must still match. Otherwise take a new complete image explicitly.
Regions are plain native PNGs without marks, format choice or another tree.
Read the PNG; its path alone is insufficient.

Region IDs begin with `r`, report `mappingKnown=false` and cannot be input frames.
Crop-local pixels are not gesture coordinates. Regions replace the current
attachment capture but preserve the complete coordinate image's ID/age and the
existing node sample; they do not restore input qualification or create a tree
baseline. Use the retained complete ID, not a region ID, for later regions.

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
| Requested screenshot, region or explicit image-out | Each image needs its saved file; text cannot replace it. |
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

## Coordinate Input

Tap, swipe, drag, pinch and timeline need the session's latest complete image
with `mappingKnown=true`, at most 120s old and still qualified for input.
`--image ID` guards that current ID; it does not choose an old image. A mismatch
or expired image rejects with `code=stale, subject=image`. Read `data.image.id`
from JSON. A saved image alone is not a fresh input guard.

Coordinates use the complete delivered image's pixels. X/Y map independently
using actual source/delivered dimensions; native PNG is 1:1. Convert any viewer
resizing back to delivered pixels. Changed/unknown layout, possible input,
observed changes or sampling failures require a new qualified screenshot.
Main input normally needs an unlocked screen; virtual input needs main ON and
unlocked and target ON. An explicit main swipe can pass only a non-secure swipe
lock; credential unlocking belongs to the user.

```sh
androidctl tap 200 400 --image i123456789
androidctl swipe 200 700 200 200 --duration 400ms
androidctl drag 200 600 400 200 --hold 700ms --duration 400ms
androidctl pinch 200 400 400 400 100 400 500 400 --duration 400ms
androidctl timeline '[[[0,200,600],[700,200,600],[1100,200,200]]]'
```

Swipe accepts 50ms–5s, default 400ms; equal endpoints provide long press.
Drag holds then moves. Pinch uses two simultaneous start/end tracks.
Timeline is one continuous stream of one/two tracks, each with at least two
`[timeMs,x,y]` keys, strictly increasing integer times in 0..60000. The first
track starts at zero and lifetimes overlap/meet without an all-up gap.
Coordinates interpolate linearly; equal points hold. The complete plan must fit
the request's remaining work budget. No pointer is retained for another command.

## Input Recipient And Prefix

Image gestures and `click REF --touch` send on the target display without a
receiving UID condition. Before dispatch, a live-task query rejects visible
tasks identifying AndroidCtl through base/top, real/original Activity, base Intent
or top ActivityInfo; query failure also sends nothing. Settings launched by its
management task are blocked. This is not a receiver/hit guarantee.
REF keys and fill's Enter fallback retain their original-target UID condition.

An unconfirmed event stops normal input; necessary same-stream CANCEL/UP cleanup
cannot undo prior effects. Incomplete text receipts and JSON keep the executed
prefix, in-flight event and cleanup facts. Successful gesture text stays short;
JSON retains detailed progress. A response can precede actual cleanup, and no
later normal event starts after it. UI remains busy until the executor ends.
