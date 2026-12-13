# Screenshots and coordinates

For any visual decision, open the actual `imagePath` with the host's image
viewer. A black patch in a screenshot can indicate protected content.
Use the UI tree or leave that part to the user. AndroidCtl's own management
windows are protected from ordinary screenshots and screen sharing.

```sh
androidctl snapshot --screenshot
androidctl snapshot --screenshot --marks
androidctl screenshot --image-format png --image-out page.png
```

A complete image defaults to JPEG, quality 80, longest edge at most 1280 pixels
without enlargement. Choose PNG for original resolution. Check the delivered
dimensions. An image with unknown coordinate mapping can still be inspected.

- `snapshot --screenshot` collects nodes and an image. Their capture times
  can differ even with a common capture ID. Cached or ref snapshots and find
  cannot request a new image.
- Add `--marks` for boxes with actual ref labels on up to 40 visible targets.
  Read `data.image.marks` for omissions and tree quality. Boxes do not prove
  readiness. For text hidden by labels, request a new plain capture.
- Standalone `screenshot` gets an image and a window directory without a node
  tree, so cannot use marks. Marks alone do not request an image.
- UI actions that accept `--screenshot` attach a default JPEG within the
  command's remaining time.

## Get a closer view

```sh
androidctl screenshot --region 100 200 400 500 --image i123456789
androidctl screenshot e15 --image-out detail.png
```

A region is a fresh native PNG. It captures new pixels. Choose a nonempty
rectangle inside the last complete image in that image's pixels. Right and
bottom edges are exclusive. The mapping rounds outward to native pixels.
Alternatively use a ref to refresh the original object's identity and bounds.
This does not reveal the object, repair a ref or collect a new tree. Hidden or
out-of-frame targets can be refused.

Connection, target, native size and rotation must still match. A region can
follow an action or an expired input frame. It cannot have marks or a format
override. Region IDs start with `r` and have `mappingKnown=false`. Keep the
complete image ID for further regions. The region preserves its age and
the existing tree sample. It cannot restore eligibility for input.

## Use coordinates

Gestures require the session's latest complete image with `mappingKnown=true`,
still eligible for input and at most 120 seconds old. `--image ID` checks
the current ID, available in JSON `data.image.id`. It cannot select an older
frame. After possible input, a changed or uncertain layout, or a stale image,
obtain a new qualified image under the [read rules](SKILL.md#handle-a-failed-screen-read).

Use pixels of the delivered complete image. Undo any scaling by your viewer
on each axis. Do not use coordinates from the region PNG. Native PNG pixels
map one-to-one. Replace all example coordinates and IDs with observed ones.

```sh
androidctl tap 200 400 --image i123456789
androidctl swipe 200 700 200 200 --duration 400ms
androidctl drag 200 600 400 200 --hold 700ms --duration 400ms
androidctl pinch 200 400 400 400 100 400 500 400 --duration 400ms
androidctl timeline '[[[0,200,600],[700,200,600],[1100,200,200]]]'
```

Swipe accepts 50ms to 5s, default 400ms. Equal endpoints hold in place.
Drag holds before moving. Pinch moves two fingers from the first two points
to the last two. Timeline takes one or two tracks, each with at least two
`[timeMs,x,y]` keyframes. Use increasing integer times from 0 to 60000.
The first track starts at zero and lifetimes must overlap or meet. Coordinates
interpolate linearly. Equal points hold. The whole plan must fit the remaining
budget. No pointer carries over to another command.

## Who receives input

Gestures and [node touch](actions.md#touch-and-navigation) send to the display
without a receiving UID condition. A live task check blocks visible AndroidCtl
tasks, including settings opened in its management task. A failed check blocks
dispatch. Other overlays or changing content can still alter which control
receives the input.

An unconfirmed event stops further normal input. Check the executed prefix,
in-flight event and CANCEL or UP cleanup in the receipt or JSON. Cleanup can
outlast the response and cannot undo the prefix. The UI resource remains busy
until execution actually ends.

## Files and delivery

Automatic text and raw bodies go under `.androidctl/snapshots` and images
under `.androidctl/shots` in the [workspace](connection.md#select-the-right-device).
Text UI paths are JSON-quoted, relative to the CLI working directory where
possible. JSON uses absolute paths. Relative explicit paths resolve from the
working directory. Choose a new file in an existing parent. Format follows the
selected representation, regardless of suffix.

- Use `--out` on snapshot or find for the body. Use `--image-out` on snapshot
  or screenshot for an image. The latter implies an image request.
- A completely printed plain body can cover a failed automatic save, which
  then yields a warning. A summary, JSON result, suppressed body, raw body or
  explicit output path requires the corresponding body file. Every requested
  image needs its own file.
- Missing required delivery can fail a read or give an otherwise successful
  action, wait or locate a nonzero exit. Check each path, delivery error and
  the [receipt](SKILL.md#decide-from-the-receipt). A failed stdout write does
  not count as delivery. A save started within budget can finish later.

Automatic history shares a limit of 150 files and 20 MiB. Matching cache names
can be reclaimed even after editing or replacement. Copy lasting deliverables
elsewhere. For path or permission errors, repair the reported path or choose
another existing workspace without deleting unrelated files.
