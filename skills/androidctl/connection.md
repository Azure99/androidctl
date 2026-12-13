# Connect to a device

## Pair and connect

Use Python 3.12 or newer on Windows, macOS or Linux. The phone or emulator needs
Android 14 or newer, arm64-v8a or x86_64, user 0 and Shizuku running as the shell
user via ADB or wireless debugging.

**Do not install or uninstall the AndroidCtl APK yourself.** If setup or
`protocolMismatch` calls for the matching APK, including a message that suggests
`androidctl apk --out NEW_PATH`, tell the user which release is needed.
The phone's management app calls the device process the **Executor**.
CLI messages that say **Worker** refer to this same process.

For long-running background work, the user must set AndroidCtl's battery
usage to **Unrestricted**. Reliability under the default policy is not
guaranteed. Keep Shizuku and Gateway running and the phone reachable.

Ask the user to start Shizuku, authorize AndroidCtl and enable **Gateway**.
Once **Listening** and **Executor attached** appear, the user can tap
**Show new pairing code**. Use the actual address and code, preserving leading
zeros. Address listings are candidates. First contact trusts the presented
certificate, so verify the route and use a trusted network. Later connections
pin the certificate. Pair only a trusted computer. On supported phones it can
[operate apps while the phone is locked](displays.md#power-and-locks).

```sh
androidctl pair 192.168.1.20:18843 000042 --name phone
androidctl devices
```

A pairing window ends on registration, after 600 seconds or five incorrect
attempts, or when closed. If registration's reply is lost, keep the uncertain
record. Another explicit `pair` checks the saved candidate credential first.
A failed replacement keeps the existing active pairing.

For Chromium page content, ask the user to enable **AndroidCtl browser support**
under **Browser support** → **Accessibility settings**. Sideloaded apps may need
**Allow restricted settings** in App info first. Enablement alone cannot establish
that all page content was collected.

### ADB route

Where ADB is authorized, identify the device and choose an unused local port.
For an existing pairing, update its address instead of pairing again.

```sh
adb devices -l
adb forward --list
adb -s SERIAL forward --no-rebind tcp:18879 tcp:18843
androidctl pair 127.0.0.1:18879 000042 --name phone
```

Restore the same route after disconnect. Remove only your mapping with
`adb -s SERIAL forward --remove tcp:18879`. AndroidCtl does not maintain these
routes or switch automatically to the LAN.

## Select the right device

Device and session resolve independently. An invalid configured device blocks
selection, even if another device is available.

| Setting | First available source wins |
| --- | --- |
| Device | `--device`, `ANDROIDCTL_DEVICE`, workspace config, user-wide selection, sole paired device |
| Session | `-s` or `--session`, `ANDROIDCTL_SESSION`, workspace config, `default` |
| Workspace | `--workspace-root`, `ANDROIDCTL_WORKSPACE_ROOT`, CLI working directory |

The workspace must exist. Its config is `.androidctl/config.json`. There is no
parent search. Bare `use` reads it offline. Setting defaults saves only explicit
arguments. Clear a stale or malformed file with `use --clear`. Check
`data.context` in JSON for actual selection sources and confirmed device identity.

```sh
androidctl use
androidctl --device DEVICE -s trip use
androidctl use --clear
```

Device management takes a positional full UUID or unique alias, independently
of global selection. Choose the appropriate operation.

```sh
androidctl device select DEVICE
androidctl device address DEVICE 127.0.0.1:18879
androidctl device trust DEVICE certificate.pem
androidctl device forget DEVICE
```

- `device select` sets the user-wide choice. `device address` changes routing
  without changing trust. Enclose IPv6 addresses in brackets before the port.
  Use the outgoing interface for a link-local zone.
- For `certificateClock` or `certificateExpired`, check clocks and certificate
  validity. For `tlsIdentity`, verify the intended device, address and
  certificate before changing a pin. **Renew certificate** preserves the key
  and pairings. Ask the user to **Export certificate** and deliver it through
  a trusted channel before using `device trust` on each host.
- `device forget` removes local records and job facts offline. It can also take
  a broken record path from `devices`. It refuses local active work. It neither
  revokes credentials on the device nor ends a remote session. Keep recovery
  material until uncertain work has been resolved.

## Recover a session

Read `status` with your original device and session name. Check
[`callerSession`](SKILL.md#if-the-session-ends) before reopening. Check the
actual holder, target, resources, helpers, capabilities and diagnostics.
Preserve the reported connection stage and completed checks.

- Even with **Unrestricted** battery use, the first request to start a new
  session after a long idle period can fail or get no reply. Ask the user to
  wake the phone and check Gateway if needed. Check `status` and establish
  what happened before repeating any action.
- On `busy` or `connectionBusy`, check the holder. A remaining request budget
  is only an estimate. With `subject=automation`, wait for the other automation
  tool to exit or ask the user to stop it. Taking over a session cannot fix this.
- After a phone reboot, ask the user to unlock it once, start Shizuku and enable
  Gateway. Avoid a loop of connection attempts.
- After an app update the first connection may fail. AndroidCtl automatically
  retries the connection, which can take about 40 seconds. It does not replay
  that command. Check `status` and the current screen. Establish that the
  command had no effect before considering another attempt under the
  [receipt rules](SKILL.md#decide-from-the-receipt).
- If the executor exits, tell the user which work was interrupted and what
  remains unknown before resuming. Automatic reconnection can take a few
  seconds. Ask the user to tap **Refresh status** if needed. A replacement
  loses the old session, display control, refs and images. For pending jobs,
  see [job recovery](jobs-files.md#track-the-original-job). Another caller may
  have received the invalidation notice. Check for remaining tasks and reassess
  the user's instructions before starting a new session.
- Turning Gateway off blocks new connections. Already admitted work can
  continue. A released lease or zero active UI count alone cannot establish
  the outcome of a request.

## Host daemon

`daemon status` checks the local process. `daemon stop` can end local resources
and discard transfer state, leaving the device lease intact. Wait for local
work to finish and check the stop result. A `daemonVersion` mismatch also
blocks stop. Ask the user to stop it with the matching CLI or wait for idle
exit after about five continuous minutes without local work or connections.
