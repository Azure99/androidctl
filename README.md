# AndroidCtl

[![PyPI](https://img.shields.io/pypi/v/androidctl.svg)](https://pypi.org/project/androidctl/)
[![CI](https://github.com/Azure99/androidctl/actions/workflows/quality.yml/badge.svg)](https://github.com/Azure99/androidctl/actions/workflows/quality.yml)
[![License: GPL-3.0-or-later](https://img.shields.io/badge/license-GPL--3.0--or--later-blue.svg)](LICENSE)

**A Playwright-like CLI for Android automation, built for AI agents.**

AndroidCtl lets your agent operate apps on an Android phone or emulator. The agent
reads the screen as compact lines, acts on its elements, waits for results and takes
screenshots; it can also run shell scripts and transfer files.

Works with Claude Code, Codex, OpenCode and any other agent that can run shell
commands.

- **No root, no ADB for daily use.** The Android app runs through Shizuku and
  accepts connections over your network after a one-time pairing.
- **Built for agents.** Snapshots carry opaque refs such as `e583271406`. Commands
  report `done`, `failed`, `not sent` or `UNKNOWN`. Uncertain actions are never
  resent automatically.
- **Light on context.** Compact observations keep screen reading concise, with
  full output available in saved files.
- **Everything in one package.** `pip install androidctl` includes the CLI, the
  matching Android app and the agent skill.

## Requirements

- Python 3.12 or newer on Windows, macOS or Linux.
- Android 14 or newer on arm64-v8a or x86_64, main user.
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
Keep the CLI and Android app on the same version.

### 2. Install The Skill

Export the skill into the directory your agent loads skills from:

```sh
mkdir -p ~/.claude/skills
androidctl skill --out ~/.claude/skills/androidctl
```

That is the location for Claude Code. For Codex, use `~/.agents/skills` instead;
OpenCode reads both. The export includes the [SKILL.md](skills/androidctl/SKILL.md)
workflow and topic files.
Use `androidctl help` to list topics and `androidctl help TOPIC` to read them offline.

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

The Gateway notification shows the current control session and running status.
Turning Gateway off removes the notification, but work already started may continue.

### 4. Browser Pages (Optional)

For Chromium browser page access, open **Browser support** in AndroidCtl and tap
**Accessibility settings**. Select **AndroidCtl browser support** and enable it,
then return to AndroidCtl. If **Restricted settings** blocks it, open AndroidCtl's
**App info** menu and allow restricted settings before enabling the service.

## Ask Your Agent

With the skill installed, ask for the result you want:

- "Open Settings on my phone and turn on dark mode."
- "Go through the sign-up flow in the Example app and take a screenshot of each
  screen."
- "Copy the newest file in /sdcard/Download on my phone to this folder."

If your agent does not support skills, start with: "Use androidctl to control my
phone. First run `androidctl skill --out androidctl-skill` and read its SKILL.md."

A device serves one session at a time. Agents on different devices can run in
parallel; see [connection and session setup](skills/androidctl/connection.md).

## What Your Agent Runs

```sh
androidctl session open
androidctl snapshot
androidctl find "Destination"
androidctl click REF
androidctl wait --role text --name "Expected page heading"
androidctl session close
```

Choose each step from the previous result, and replace names and REF with the
current targets. Commands use the selected device and session. With no other
selection configured, a sole paired device is selected automatically and the
session name is `default`. The skill uses explicit `--device` and `-s` to keep
tasks distinct.

| The agent can | Commands | Topic |
| --- | --- | --- |
| Read the screen | `snapshot`, `find`, `locate`, `wait` | [observations](skills/androidctl/observations.md) |
| Act on elements and navigate | `click`, `fill`, `check`, `scroll`, `scroll-until`, `open`, `back` | [actions](skills/androidctl/actions.md) |
| Enter text and keys | `type`, `key`, `ime`, `select` | [input](skills/androidctl/input.md) |
| Use screenshots and coordinates | `screenshot`, `tap`, `swipe`, `drag`, `pinch` | [images](skills/androidctl/images.md) |
| Read notifications | `notifications list/get` | [notifications](skills/androidctl/notifications.md) |
| Read and write the clipboard | `clipboard get/set/clear` | [clipboard](skills/androidctl/clipboard.md) |
| Work on a separate display | `session open --display virtual` | [displays](skills/androidctl/displays.md) |
| Run scripts and move files | `shell`, `push`, `pull`, `job` | [jobs-files](skills/androidctl/jobs-files.md) |

A separate display requires device support and the main screen to be on and
unlocked; see [displays](skills/androidctl/displays.md).

AndroidCtl protects its management windows from ordinary screenshots, recordings
and screen sharing. Its UI interface withholds their accessibility content and
rejects node actions and App-directed keys targeting them.

Run `androidctl COMMAND --help` for command parameters.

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
