# AndroidCtl

[![PyPI](https://img.shields.io/pypi/v/androidctl.svg)](https://pypi.org/project/androidctl/)
[![CI](https://github.com/Azure99/androidctl/actions/workflows/quality.yml/badge.svg)](https://github.com/Azure99/androidctl/actions/workflows/quality.yml)
[![License: GPL-3.0-or-later](https://img.shields.io/badge/license-GPL--3.0--or--later-blue.svg)](LICENSE)

**Give your AI agent a command line for Android apps.**

AndroidCtl lets an agent read the screen, use buttons and forms, take screenshots
and transfer files on a phone or emulator. It can work on your main screen or
use a separate display while you use the phone. It works with Claude Code, Codex,
OpenCode and other agents that can run shell commands.

One Python package includes the CLI, the matching Android app and an agent
[skill](skills/androidctl/SKILL.md). After pairing, the CLI connects over your
network. Daily use needs neither root nor an ADB connection.

## What you need

- Python 3.12 or newer on Windows, macOS or Linux.
- Android 14 or newer on arm64-v8a or x86_64, using the main Android user.
- [Shizuku](https://shizuku.rikka.app/) started with ADB or wireless debugging
  in shell mode.
- A route from the computer to the phone. For an emulator or a wired connection,
  see [ADB forwarding](skills/androidctl/connection.md#adb-route).

## Set up AndroidCtl

### 1. Install the CLI and phone app

```sh
pip install androidctl
androidctl apk --out androidctl.apk
```

Install the exported APK on the phone, either manually or with
`adb install androidctl.apk`. Keep the CLI and Android app on the same release.

Long-running background tasks require **Unrestricted** battery usage for
AndroidCtl. The default battery policy does not guarantee reliable background
operation. Keep Shizuku and Gateway running and the phone reachable from
the computer.

### 2. Add the skill to your agent

Choose your agent's skills directory. For Codex, run the following from a shell
that expands `~` to your home directory.

```sh
mkdir -p ~/.agents/skills
androidctl skill --out ~/.agents/skills/androidctl
```

For Claude Code use `~/.claude/skills/androidctl` as the destination.
OpenCode reads both locations. Create the parent directory first and choose
a new destination. You can also export to a local directory and ask the
agent to read its `SKILL.md` directly.

### 3. Pair over a trusted connection

**Pair only a computer you trust.** Locking the phone leaves the pairing
active. On supported phones, a paired computer can open a work display and
read or change data in your signed-in apps without unlocking the phone.

1. Start Shizuku. Open AndroidCtl, tap **Authorize Shizuku** and enable **Gateway**.
2. Look for **Listening** and **Executor attached**. Tap **Show new pairing code**.
3. Pair from the computer using the displayed address and code, including
   leading zeros. The first connection trusts the certificate presented by
   the phone. Replace the example values below with yours.

```sh
androidctl pair 192.168.1.20:18843 000042 --name phone
androidctl --device phone status
```

After restarting the phone, unlock it once, start Shizuku and turn on
**Gateway** again.

### 4. Enable browser pages if needed

For Chromium browser content, open **Browser support** in AndroidCtl and tap
**Accessibility settings**. Select **AndroidCtl browser support**, enable it and
return to AndroidCtl. If prompted, allow restricted settings from AndroidCtl's
**App info** menu first.

## Try it

Ask your agent for a result in your own words.

- “Find the opening hours in the museum app while I keep using my phone.”
- “Take a screenshot of the current page and save it in this folder.”
- “Copy the newest file from my phone's Downloads folder to this computer.”

You can also try a read-only session yourself on an unlocked phone. Use the
device name you chose when pairing. Each command uses the same session name.

```sh
androidctl --device phone -s tour session open --display main
androidctl --device phone -s tour snapshot
androidctl --device phone -s tour session close
```

The snapshot shows elements as compact lines such as `button e15 "Save" clickable`.
An agent can use the current reference to act on that button. Each command
reports its outcome and the location of any saved files.

## Choose where the agent works

A device serves one session at a time. Different devices can run in parallel.

- **Main screen** works well when you want to follow along, play media or take
  part in a step. The screen stays awake during the session.
- **Work display** lets the agent use apps while you do something else. It
  can borrow and change your open pages in background apps. AndroidCtl tries
  to return them to the main screen when the session ends. Both displays
  share app data, accounts, sound and the clipboard.

On supported phones with separate display power groups, an active work
session can continue with the main screen off or locked. Idle sessions
still expire after their configured timeout. If the displays share a power
group, keep the main screen on and unlocked.

Even with **Unrestricted** battery use, the first request to start a new
session after a long idle period may fail or get no reply. You may need to
wake the phone manually. Check Gateway and run `androidctl status` to see the
lock state and current session. Check what happened before repeating an action.

AndroidCtl keeps its own management windows private during ordinary screenshots,
recordings and screen sharing. It also withholds their accessibility content
and blocks node actions and app-directed keys targeting those windows.

## Stop a session or revoke access

Tap **Release current session** in AndroidCtl or **Stop** in the Gateway
notification. By default you can tap **Stop** from the lock screen without
unlocking. Both controls end the displayed session. The executor keeps
running to return apps. Shell jobs and file transfers already underway can
continue. The paired computer can still open new sessions.

The [skill](skills/androidctl/SKILL.md#if-the-session-ends) tells the agent
to report progress and end its run when it sees that you stopped the session.
Tell the agent to continue when you want to resume.

To block that computer's access, tap **Revoke** for its pairing. This also
requests that its jobs stop, which can take time. Turning off Gateway blocks
new connections while work already accepted can continue.

### If apps are still waiting to return

While returns are pending, AndroidCtl schedules retries for about 10 seconds,
1 minute and 5 minutes after session authorization ends. It can keep the
processor awake for up to about 5 minutes. Do not rely on timely completion
while the phone is unplugged.

If the last retry fails, AndroidCtl tries to close the agent's pages, make
your apps visible again and release the work display. Apps may appear in
front on the main screen. Check AndroidCtl and its notifications for results.
If visibility is still unconfirmed, opening AndroidCtl or requesting a new
session can trigger one shared recovery attempt. Waking the phone alone
does not trigger it. If a warning remains, check the affected apps.

## Explore the commands

| What you want to do | Guide |
| --- | --- |
| Connect a device or choose defaults | [Connection](skills/androidctl/connection.md) |
| Work on a separate display | [Sessions and displays](skills/androidctl/displays.md) |
| Read pages and find elements | [Observations](skills/androidctl/observations.md) |
| Open apps, navigate and operate controls | [Actions](skills/androidctl/actions.md) |
| Edit text or send keys | [Input](skills/androidctl/input.md) |
| Take screenshots and use coordinates | [Images](skills/androidctl/images.md) |
| Read notifications or use the clipboard | [Notifications](skills/androidctl/notifications.md) and [clipboard](skills/androidctl/clipboard.md) |
| Run device shell scripts or transfer files | [Jobs and files](skills/androidctl/jobs-files.md) |

Run `androidctl help` to list offline guides, `androidctl help actions` to read
one or `androidctl snapshot --help` for command options.

## Update or uninstall

- Finish active work. Run `androidctl daemon stop` before replacing the Python
  package, including a same-version reinstall.
- Tap **Stop idle executor** before upgrading, reinstalling or uninstalling
  the Android app. **App build** and **Executor build** identify the builds
  of the app and attached executor.
- After an update, export the matching APK and refresh the agent's skill.
  Move the old exported directory aside and run the skill export again.

## Development

See [Repository Guidelines](AGENTS.md#build-test-and-development-commands) for
environment setup and quality checks. [Release Operations](tools/release/README.md)
covers signing, candidate preparation and manual publishing.
