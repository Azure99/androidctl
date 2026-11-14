# Jobs And Files

## Shell And Output

```sh
androidctl shell --run 10s --wait 10s -- 'printf "ready\n"'
androidctl shell --script-file task.sh --background
androidctl job get JOB_ID --wait 5s
androidctl job cancel JOB_ID
androidctl job output JOB_ID --stream stdout --out stdout.bin
```

Shell takes one non-interactive script after -- or from --script-file, never
both. Files must be UTF-8 without NUL, at most 64 KiB. CRLF rejects with an LF
conversion hint; BOM/standalone CR are sent unchanged. Prefer UTF-8 without BOM
and LF. The complete encoded request also has a 96-KiB device budget; if too large,
shorten the script or push a task-owned file and run it after successful transfer.
No UI observation is attached to shell output.

Descendants using &, nohup or setsid are supervised; work delegated to Apps or
system services is outside that supervision. --background releases this shell's
foreground session resource after permission to execute, while a live helper
still occupies one of four slots. Same-session read-only snapshots remain usable.
Session closure does not cancel already-started jobs.

A normal nonzero script exit or signal gives failed/CLI exit1, preserving actual
execution.exitCode or execution.signal. ExitCode=-1 is not a CLI exit or, alone,
UNKNOWN; it means no confirmed normal exit. Cleanup can be pending or uncertain
alongside known execution. Query the original ID and read helperAlive, cleanup,
cleanupError and signalErrors. Cancellation attempts TERM then KILL; neither a
cancel request nor helperAlive=false resolves all cleanup uncertainty.

Output retains at most 128 KiB per stream, up to eight cached outputs for 120s.
Truncation/binary data/missing final newlines are reported. Previews escape
controls; job output exports original retained bytes to a new file in an existing
parent. Size/hash cover retained bytes, not discarded data. Output expiry does
not change the original execution result. An export has its own result/exit:
successful export is done even if the script failed; unavailable output after
the job is known is failed, retaining original facts.

### Shell Without An Initial Job ID

After shell UNKNOWN without an ID, inspect status on the original device/session:
jobs= (JSON helpers.active) lists unfinished jobs. A sole ID is not enough to
associate it. Same worker, no prior jobs/outstanding starts and only this request
possibly creating it are sufficient evidence examples, not mandatory preflight.
Multiple candidates, an ended job or uncertain association leaves UNKNOWN;
do not resend. A later query does not rewrite the lost reply.

## Transfers And Publication

```sh
androidctl push local.bin /sdcard/Download/task.bin --wait 10s
androidctl pull /sdcard/Download/task.bin local-copy.bin --wait 10s
androidctl job get TRANSFER_ID --wait 5s
androidctl job cancel TRANSFER_ID
```

Push/pull transfer one ordinary file. Refuse overwrite unless --replace is
explicit. Source size/hash and publication facts describe this transfer, not
later edits. Extra source bytes fail with sourceChanged before publication.
Use a filesystem/destination with the required publication operations; an
unsupported no-overwrite primitive reports publishUnsupported.

A begun transfer may finish by original ID after session release; queued work
may not begin afterward. Without active I/O it expires after about 120s without
an owner query/step. Blocked kernel I/O is not forcibly interrupted. Local t-job
queries read host facts without contacting the device; daemon restart loses them.

Read execution/publication and cleanup independently. A lost begin reply is
failed and may leave temporary device work; it is not resent. Lost finish may
leave UNKNOWN. Push can become confirmed only from an existing cleanup receipt
matching the original ID/size/hash, without publishing again. Pull that never
published its host target reports target not published. Preserve the original
reason and job identity; a later unrelated rejection cannot prove non-publication.

StopRequested is not completion. ResourcesActive stays true until local I/O and
cleanup end; cleanupError reports failures/unconfirmed remote cleanup. Known
publication can remain done with exit3 after cleanup/internal failure.
Not sent requires no transferred/device-created effects, unchanged destination
and absent/removed host temporary file. It cannot be inferred from one false flag.

An unconfirmed local close keeps destination/resource occupancy and can block
device forget. Job cancel does not retry that cleanup. Once other work ends,
daemon stop can end host resources, losing in-memory job facts without confirming
remote cleanup or permitting replay. There are no structured install/uninstall/
recovery commands.

## Publication Boundaries

No-overwrite checks ordinary concurrent destination conflicts. Android shared
storage concurrent creation of the same destination is outside that guarantee.
Temporary files must remain private; active interference by the same user,
privileged processes, directory-authorized principals, shared-storage Apps or an
App-specific directory owner is outside the guarantee. Preserve source and
verified deliverables until uncertain publication/cleanup is resolved.
