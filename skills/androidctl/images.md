Snapshot/find also require their actual tree; screenshot requires its image.
Known action results survive attachment, render/save/print failures and local
interruptions, with received step facts and saved paths retained. Read delivery
errors and obtain only missing observations; do not resend the action.
Actual stdout failure is not successful delivery. Exit rules are in
[reference](reference.md#results-and-budgets).

AndroidCtl's management UI is hidden from screenshots/recordings/screen sharing.

## Input Recipient And Prefix

Image gestures and `click REF --touch` send on the target display without a
receiving UID condition. Before dispatch, a live-task query rejects visible
tasks identifying AndroidCtl through base/top, real/original Activity, base Intent
or top ActivityInfo; query failure also sends nothing. Settings launched by its
management task are blocked. This is not a receiver/hit guarantee.
