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

