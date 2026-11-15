# AndroidCtl

[![PyPI](https://img.shields.io/pypi/v/androidctl.svg)](https://pypi.org/project/androidctl/)
[![CI](https://github.com/Azure99/androidctl/actions/workflows/quality.yml/badge.svg)](https://github.com/Azure99/androidctl/actions/workflows/quality.yml)
[![License: GPL-3.0-or-later](https://img.shields.io/badge/license-GPL--3.0--or--later-blue.svg)](LICENSE)

**A Playwright-like CLI for Android automation, built for AI agents.**

AndroidCtl lets your agent operate apps on an Android phone or emulator. The agent
reads the screen as compact lines, acts on its elements, waits for results and takes
screenshots; it can also run shell scripts and transfer files.

Several steps can run sequentially in the same host call; stop the remaining
commands if any command exits nonzero.

Global options work before or after commands, including nested commands:
`androidctl session -s task open --device DEVICE --json`. The last explicit
value wins; command defaults keep the inherited selection.

Works with Claude Code, Codex, OpenCode and any other agent that can run shell
commands.

- **No root, no ADB for daily use.** The Android app runs through Shizuku and
  accepts connections over your network after a one-time pairing.
- **Built for agents.** Snapshots carry opaque refs such as `e583271406`. Commands
  report `done`, `failed`, `not sent` or `UNKNOWN`. Uncertain actions are never
  resent automatically.
- **Light on context.** Snapshots and screenshots are saved as files. Observation
  text normally prints with the result; above 64 KiB it prints a summary and saved
  path so the agent can search the full file.
- **Everything in one package.** `pip install androidctl` includes the CLI, the
  matching Android app and the agent skill.

## Requirements

- Python 3.12 or newer on Windows, macOS or Linux.
- Android 14 or newer on arm64-v8a or x86_64, main user. An optional trusted
  [work display](skills/androidctl/displays.md) requires platform permission support
  and an on, unlocked main screen.
  Device-level `wake` can wake the screen during a virtual session; it does not
  unlock it.
- [Shizuku](https://shizuku.rikka.app/) started through ADB or wireless debugging.
  Root mode is not supported.
- A network route from the computer to the phone.

## Setup

### 1. Install

```sh
pip install androidctl
androidctl apk --out androidctl.apk
```

Install `androidctl.apk` on the phone, for example with `adb install androidctl.apk`.
It always matches the installed CLI; the two versions must be the same.

### 2. Install The Skill

Export the skill into the directory your agent loads skills from:

```sh
mkdir -p ~/.claude/skills
androidctl skill --out ~/.claude/skills/androidctl
```

That is the location for Claude Code. For Codex, use `~/.agents/skills` instead;
OpenCode reads both. The export contains `SKILL.md`, the agent's workflow, and
`reference.md`, the topic index, plus the detailed Markdown topics.
Run `androidctl help` to list the installed topics or `androidctl help actions`
to read one without exporting the skill.

### 3. Pair

Start Shizuku, open AndroidCtl, tap **Authorize Shizuku** and turn on **Gateway**.
When it shows **Listening** and **Executor attached**, tap **Show new pairing code**.
Give your agent the address and code, or pair yourself:

```sh
androidctl pair 192.168.1.20:18843 000042 --name phone
```

The first pairing trusts the certificate the phone presents, so pair on a network
you trust. For an emulator or a phone without a network route, use an
[ADB route](skills/androidctl/connection.md#device-setup-and-adb-route). After the
phone restarts, start Shizuku and turn on **Gateway** again.

While Gateway is on, its notification reports the observed control lease and
UI/Shell/File resource counts, including when the management page is in the
background. Unavailable status is shown explicitly. Turning Gateway off removes
the notification; the worker, lease and jobs may continue.

For Chromium browser page access, open **Browser support** in AndroidCtl and tap
**Accessibility settings**. Select **AndroidCtl browser support** and enable it,
then return to AndroidCtl. The app shows whether the service is enabled in Android
settings; this does not establish that a page was fully collected. If Android
blocks a sideloaded app's service as a restricted setting,
open AndroidCtl's App info menu and allow restricted settings before enabling it.
Gateway does not change this system service setting.

Read current notification objects with `notifications list/get`, or expand the
notification panel with bare `notifications`.
See [notification commands](skills/androidctl/notifications.md).

Use `androidctl select REF START END` for AX-text UTF-16 selection and
`androidctl type REF "TEXT"` for key input. REF key input requires an already
focused field. Check the field and saved business state independently; do not
repeat uncertain input. See [text input](skills/androidctl/input.md) for
verification limits in Compose and decorated multiline web fields.

Use `clipboard get/set/clear` for
[clipboard structure and explicit writes](skills/androidctl/clipboard.md), without
a UI capture.

AndroidCtl's management screen and dialogs are hidden from ordinary screenshots,
screen recordings and screen sharing, including captures by other tools.
AndroidCtl also withholds its own management UI's accessibility content and
rejects node actions and App-directed keys into those windows.
Use repeated `snapshot --windows ID` or `snapshot --all-windows` to read a window
collection within the same collection budget; unread roots remain explicit gaps.

## Ask Your Agent

With the skill installed, ask for the result you want:

- "Open Settings on my phone and turn on dark mode."
- "Go through the sign-up flow in the Example app and take a screenshot of each
  screen."
- "Copy the newest file in /sdcard/Download on my phone to this folder."

If your agent does not support skills, start with: "Use androidctl to control my
phone. First run `androidctl skill --out androidctl-skill` and read its SKILL.md."

To run several agents, start each one with its own session and device:

```sh
ANDROIDCTL_DEVICE=phone ANDROIDCTL_SESSION=checkout claude
```

A phone serves one session at a time, so agents on different phones run in
parallel and agents sharing a phone take turns.

## What Your Agent Runs

```sh
androidctl --device DEVICE -s task session open --display main
androidctl --device DEVICE -s task snapshot
androidctl --device DEVICE -s task find "Destination"
androidctl --device DEVICE -s task click REF
androidctl --device DEVICE -s task wait --role text --name "Expected page heading"
androidctl --device DEVICE -s task session close
```

Choose each next command after reading the previous result and observation.
Replace DEVICE, names and REF with the actual paired device and current observed
targets. Use `fill FIELD_REF "New value"` for whole-field replacement, then check
the actual value and business outcome; add `--submit` only when intended.
`find QUERY` searches all collected nodes, including offscreen text, without
scrolling; reveal an offscreen ref before input. After navigation, wait for a
marker specific to the expected page body and inspect its match. Package/window
scope does not restrict waits to the body, and address-bar text can match too.

Use `snapshot --out before.txt` to save the printed observation body at a new path.
Read that same file if the host tool truncates output; `snapshot --cached` can
read the current sample with different reading options. `--raw` keeps the full
received JSON facts. See [observation rules](skills/androidctl/observations.md).
Screenshots default to JPEG previews; `screenshot --image-format png` requests
original detail. `screenshot REF` or `screenshot --region LEFT TOP RIGHT BOTTOM` freshly captures
native PNG detail using the latest complete image as its coordinate reference. Read the complete image before coordinate input; regions are read-only and
their local pixels are not input coordinates. See [images and delivery](skills/androidctl/images.md).

The [reference](skills/androidctl/reference.md) links node actions, text input,
notification operations and jobs/files. Run
`androidctl help TOPIC` for the installed topic and `androidctl COMMAND --help`
for parameters. The [SKILL](skills/androidctl/SKILL.md) supplies the task loop.

## Upgrading

- Finish active work, then run `androidctl daemon stop` before replacing the
  Python package, even with the same version.
- Finish device work before installing a new app version. Before reinstalling the
  same version, tap **Stop idle executor**.
- Delete the exported skill directory and run `androidctl skill --out` again so
  the instructions match the new version.

## Development

See [Repository Guidelines](AGENTS.md#build-test-and-development-commands) for
environment setup and quality checks, and [Release Operations](tools/release/README.md)
for signing, local candidates and manual publishing.
