# Shell jobs and file transfers

## Run a script

Use the device shell only within the user's authorization. For app launches
follow [the open procedure](actions.md#open-an-app). Shell jobs have no attached
UI observation.

```sh
androidctl shell --run 10s --wait 10s -- 'printf "ready\n"'
androidctl shell --script-file task.sh --background
```

Supply one non-interactive script after `--` or one UTF-8 script file.
Use LF line endings without a byte order mark. Files cannot contain NUL or
CRLF and must fit in 64 KiB. A BOM or standalone CR is sent unchanged.
The encoded request must fit in 96 KiB. For a larger script, shorten it or
transfer a task-owned file first and verify publication before using it.

A background job frees its foreground session resource after permission to
execute. A live helper still occupies one of four slots. Read-only snapshots
in the same session remain possible. Shell descendants using `&`, `nohup`
or `setsid` are supervised. Work passed to apps or system services is outside
that supervision. Closing the session does not cancel started jobs.

## Track the original job

```sh
androidctl job get JOB_ID --wait 5s
androidctl job cancel JOB_ID
androidctl job output JOB_ID --stream stdout --out stdout.bin
```

Keep the original job ID and device. A query that did not reach the device
leaves the last known state unchanged. Once the Worker is replaced, its old
device jobs cannot be retrieved. A replacement does not establish that every
descendant exited or that temporary files disappeared. See
[session recovery](connection.md#recover-a-session).

- A nonzero script exit or signal gives `failed`. Check `execution.exitCode`
  or `execution.signal`. A value of -1 means there is no confirmed normal exit.
  Read the CLI exit code separately.
- Cancellation requests TERM and then KILL. Inspect `helperAlive`, `cleanup`,
  `cleanupError` and `signalErrors`. A cancel request or a stopped helper
  alone cannot establish complete cleanup.
- If an uncertain start returned no ID, inspect `status` for unfinished jobs
  in the original session. A sole ID is insufficient by itself. Check whether
  the same Worker was running and whether other jobs or starts could explain
  it. If association remains uncertain, report that and do not resend.

Each stream retains up to 128 KiB. Up to eight cached outputs remain available
for 120 seconds. Inspect truncation, binary and missing-newline indicators.
Previews escape control characters. Export writes retained bytes to a new file
in an existing directory. Size and hash cover those bytes. The export has its
own result. Output expiry does not change script execution history.

## Move a file

```sh
androidctl push local.bin /sdcard/Download/task.bin --wait 10s
androidctl pull /sdcard/Download/task.bin local-copy.bin --wait 10s
androidctl job get TRANSFER_ID --wait 5s
```

Choose one ordinary file. Request overwrite with `--replace` only when
intended. Preserve the source and verified deliverables until publication and
cleanup are clear. Use the [time budgets](reference.md#time-budgets) to choose
execution and initial wait limits.

A started transfer can finish by original ID after session release. Queued
work can be denied. Without active I/O an unattended transfer can expire after
about 120 seconds without an owner query or step. A kernel call can outlast
that limit. Host transfer IDs starting with `t` use local daemon facts. A
daemon restart loses those facts.

### Check publication and cleanup separately

1. Check the original ID, size, hash and publication facts. They describe
   this transfer only. Extra source bytes can cause `sourceChanged` before
   publication. For `publishUnsupported` choose a destination supporting the
   required publication operation.
2. A lost begin reply can fail with temporary work still on the device.
   A lost finish reply can leave publication uncertain. A matching cleanup
   receipt for the same ID, size and hash can confirm a push. A pull that
   never published its host file reports that fact. A later unrelated
   rejection cannot prove a previous transfer failed to publish.
3. Check `stopRequested`, `resourcesActive` and `cleanupError`. Confirmed
   publication can coexist with exit 3. A transfer can be `not sent` only
   with no transferred or device-created effects, an unchanged destination
   and any host temporary file absent or removed.
4. An unconfirmed local close can keep the destination occupied and block
   forgetting the device. Cancel does not retry that cleanup. Once other work
   ends, [stopping the daemon](connection.md#host-daemon) can release local
   resources without resolving remote cleanup.

Keep temporary files private. Avoid concurrent writers, especially on Android
shared storage where another creator can race a no-overwrite request. The
publication checks cannot protect files against active interference by
privileged processes, the same user or others with directory access.
