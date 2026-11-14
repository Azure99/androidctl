# Connection And Sessions

## Selection And Defaults

Device selection is --device, ANDROIDCTL_DEVICE, workspace config, user-wide
selection, then the sole paired device. Session selection is -s/--session,
ANDROIDCTL_SESSION, workspace config, then default. Fields resolve independently;
invalid configured devices do not fall back. Keep the returned UUID throughout
a task. One command keeps its selected UUID/session across later RPCs.

The existing root chosen by --workspace-root, ANDROIDCTL_WORKSPACE_ROOT or cwd
contains .androidctl/config.json; no parent search occurs.

```sh
androidctl --device DEVICE_UUID -s task use
androidctl use
androidctl use --clear
androidctl devices
```

Use saves only explicit device/session arguments; environment values are not
saved. Bare use reads config offline; clear also removes malformed config.
A forgotten device can leave a stale workspace default; clear or replace it.
Shared-workspace defaults do not isolate agents; use explicit device/session
when others share the directory. JSON data.context records actual selection
sources and confirmed device identity; requested session differs from status's
actual holder.

Device management requires its own positional full UUID or unique alias:

```sh
androidctl device select DEVICE
androidctl device address DEVICE HOST:PORT
androidctl device trust DEVICE certificate.pem
androidctl device forget DEVICE
```

Global --device does not supply that positional target. Devices lists broken
records and selection errors; forget also accepts a broken record's reported path.
Forget removes local records/job facts offline, refuses local active work, and
does not revoke device credentials or stop remote work. Preserve pairing/recovery
materials during uncertainty. Address changes routing, not trust. IPv6 endpoints
use [ADDRESS]:PORT; link-local zones use the host's outgoing interface.

## Device Setup And Pairing

Supported hosts are Python 3.12+ on Windows/macOS/Linux. Device support is Android
14+ (API34+), arm64-v8a/x86_64, shell-UID Shizuku and user0; root Shizuku,
32-bit userspace and work profiles/other users are unsupported.

Export the matching APK with `androidctl apk --out NEW_PATH`, install it, start
Shizuku as shell UID2000 through ADB/wireless debugging, authorize AndroidCtl and
enable Gateway. Check Listening and Executor attached, then Show new pairing code.
Displayed addresses are candidates, not connectivity tests.

```sh
androidctl pair 192.168.1.20:18843 000042 --name phone
```

Codes retain leading zeros, expire after 600s/five wrong attempts or one
registration, and need a user-opened window. Close/Back/Escape cancels that window.
First contact uses TOFU; verify the route against active intermediaries.
Later connections pin the certificate. There is no automatic NAT traversal.
A lost registration reply stays UNKNOWN; another explicit pair checks the saved
candidate credential before registration. Preserve that record rather than
assuming failure. A failed replacement preserves the old active pairing.

For Chromium page access, use AndroidCtl's Browser support → Accessibility
settings, enable AndroidCtl browser support, then return. For sideload restrictions,
allow restricted settings in App info first. Enabled does not prove complete
page collection. Other Apps work without this service; Gateway does not control it.

### Device Setup And ADB Route

For an explicit route, choose an identified device and unused host port:

```sh
adb devices -l
adb forward --list
adb -s SERIAL forward --no-rebind tcp:18879 tcp:18843
androidctl pair 127.0.0.1:18879 000042 --name phone
```

For an existing pairing use device address instead. Restore that serial/route
after disconnect; AndroidCtl does not maintain mappings or fall back to LAN.
Remove only your mapping with `adb -s SERIAL forward --remove tcp:18879`.
After reboot the user restarts Shizuku and enables Gateway.

## Sessions, Status And Recovery

One device has one owner. Open explicitly before business; use unique names.
Open without --display follows an existing lease or starts main for a new one.
Same-kind open reuses the lease, while close/replace/takeover follow the
[display lifecycle and task safeguards](displays.md). Busy/connectionBusy requires
respecting the current holder. Same-session calls may wait within their budget.
`connectionBusy` can report the holder and original request's remaining RPC budget;
that estimate does not guarantee when the connection will be released.
For busy with subject=automation, another tool holds UiAutomation registration:
wait for that tool to exit or ask the user to stop it; takeover has no effect.

Status distinguishes actual owner, callerSession (JSON callerState)
active/released/expired/none,
target/idle, resources, helpers, capabilities and nonempty diagnostics. JSON keeps
internal details omitted from normal text. No lease or zero UI count does not
prove business completion or old helper exit. A new worker loses refs/images/device
jobs; host transfer facts can survive only while the daemon remains.
Connection errors retain local.* versus device.* stage and completed checks;
protocolMismatch requires a matching Host/App.
For certificateClock/certificateExpired, check host/device clocks and validity.
For tlsIdentity, verify the address and expected device/certificate, including
a Welcome naming another device; accept a changed pin only through explicit trust.

After an unexpected exit, a worker can reconnect automatically; while binding,
retry in a few seconds. If recovery fails, ask the user to use Refresh status.
Worker restart loses old sessions, work displays, tasks and refs; explicitly open
a new session. The invalidation notice is sent once across the device, so another
session can consume it first; a successful open or takeover also clears it.
No action is replayed. Gateway OFF
stops new admission but can leave worker, lease and admitted work alive.
Stop idle executor refuses live work; refresh after it ends to attach a new worker.
Force executor exit is a separate local confirmation of the captured worker ID;
its death does not prove helper descendants/temp files are gone. There is no
remote force command. Refresh never recovers old refs/jobs or replays actions.

With Gateway enabled, Renew certificate keeps its key/pairings but invalidates
old pins. Export via a trusted channel, then device trust on each host.
If cleanup blocks renewal, finish it, Refresh status and explicitly renew again.
Revocation rejects new work but does not prove all previously admitted work ended.

Finish active work and run daemon stop before replacing the host package,
including same-version reinstall. A new App version's first attachment replaces
the worker; before same-version reinstall use Stop idle executor.
daemonVersion rejects a differently versioned running daemon, even for stop.
Use a matching old CLI to stop it after work ends, or wait for its idle exit
(about five continuous minutes without local work/connections). A daemon stop
reply alone need not confirm shutdown; follow its result. It never ends the
device lease. Unused connections can close independently of that lease.
