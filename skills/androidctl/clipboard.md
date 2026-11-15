# Clipboard

```sh
androidctl clipboard get
androidctl clipboard set "Plain text"
androidctl clipboard clear
```

These use user0's default clipboard and the control lease, without a tree,
screenshot or virtual display. They accept --timeout and global options,
and publish no observation/history file.

Get reports content, empty or unavailable. Structure retains label/MIME order
and each item's text, HTML, URI and Intent representation. It does not open URIs,
execute Intents or coerce to text. Spans, arbitrary extras, owner and history are
not preserved; Intent-URI is not a full Bundle export. Oversized data reports
failed/complete=false with delivered items and omissions; there is no later
retrieval command for omitted content.

Null counts as empty only with this read's accepted emptyBasis permission/device/
unlocked/AppOps facts. Unavailable is not empty; an earlier read/write does not
authorize another null. The read and admission sample are separate moments.
Android may show privacy UI or clear an invalid URI clip while reading.

Set explicitly replaces with plain text; clear requests clearing. Neither first
reads the original. Readback independently determines matching/done,
differing/failed or unobservable/UNKNOWN; void return does not prove effect.
Writes may have happened after UNKNOWN, so do not repeat automatically.
They request SystemUI copy-overlay suppression but cannot suppress privacy toasts.
In-flight calls can outlast the budget while retaining the UI resource.
