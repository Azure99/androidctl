# Sessions and work displays

[Choose a session](SKILL.md#choose-a-session) first. Check the actual `target`
in the receipt. UI commands including screenshots, input and app launches use
that display. The app list, notification objects, clipboard, shell and files
are device-wide. On the work display, use `back` for navigation. Home, recents
and opening the notification panel require main.

## Keep or change a session

```sh
androidctl --device DEVICE -s trip session open --display virtual --idle 15m
androidctl --device DEVICE -s trip status
```

Without `--display`, `session open` follows the current lease or starts on main.
Opening the same kind reuses the display, refs, images and idle timeout, even
with `--replace` or another `--idle`. New leases accept whole seconds from 1s to
24h and default to 30m. `status` shows the remaining time without renewing it.

To change kind, close first or explicitly replace the target. Only
`session open --display main --replace` hands the top work task to the user
in front on main. It becomes a user task. The other tasks follow the
[normal close rules](#close-and-report). Use this handoff only when intended.

Respect an existing holder. Use `session takeover --display main` or
`session takeover --display virtual` only at the user's direction. Takeover
requires the same pairing and no foreground resources. It closes the previous
work display normally, even when switching to main.

A work display needs permission to create trusted displays and support for
secondary displays and multiple windows. A failed prerequisite check leaves
the old lease intact. Creation itself can fail after replacement has begun.
Check `status` before assuming which target remains.

## Power and locks

Locking the phone leaves the pairing in effect. Stay within the user's
instructions even when apps are accessible behind the lock. Input requires
the target display to be on. Check `status` for the lock state and
`powerGroupShared` on an existing work display.

- Main needs the screen on and unlocked. A main session prevents the screen
  from timing out. The power button can still lock it.
- With separate power groups, an active work session can continue while main
  is off or locked. The idle timeout still applies. On supported devices you
  can also try opening a work display while locked. Check that the intended
  app and page are accessible before entering anything.
- With a shared power group, keep main on and unlocked. Locking blocks work
  display creation, screen reads and input. An existing session can remain
  open. This configuration has been verified only on emulators.
- If the power group is unknown, follow any unlock request without assuming
  that switching displays will allow input.

If the lock or display state blocks a read or input, ask the user to wake
and unlock the phone. Check the session and page before continuing.
For [long-running background work](connection.md#pair-and-connect), AndroidCtl
requires **Unrestricted** battery use.

By default the user can tap **Stop** in the Gateway notification from the
lock screen. This [ends only the current session](SKILL.md#if-the-session-ends).
The pairing stays active and the executor keeps running.

## Borrowing a task

Apps on both displays share processes, accounts, data, sound and the clipboard.
Avoid starting audio on the work display. Follow the
[clipboard restoration procedure](clipboard.md#borrow-the-clipboard) for temporary use.

Opening a package can borrow the entire background task Android would normally
bring back from its icon. The usual launch request follows the move and can add
a page or change an existing one. Changes you make in a borrowed task affect
the user's own page. Check `taskAction` for what moved and
[launch evidence](actions.md#open-an-app) for where the request landed.

If no task matches, AndroidCtl launches normally. URL and typed Intent requests
also launch normally. An existing user task pulled in by a launch stays a user
task. A task created here belongs to the agent only while it has never left this
display. Check `handledAs` for current ownership and `origin` for how it arrived.
With task listening unavailable, an unknown origin is handled as a user task.
Pages the agent opened can then remain on main.

A task counts as being watched when Android reports it visible on the lit,
unlocked main screen or visibly above the lock screen. A task behind the lock,
an off screen and always-on display do not qualify. On an unlocked phone the
app no longer qualifies if the launcher was already in front before the move.

A package open checks again before borrowing and refuses a watched task
(`taskVisibleConflict`). A matching split-screen, picture-in-picture or freeform
task can require the user to put it in full screen. Read `taskNotBorrowable`
for the specific cause. AndroidCtl does not borrow a different task instead.
Background playback alone does not prevent borrowing.

If a task leaves unexpectedly, a read may show a different task underneath
(`exposedTaskId`), while a modification can be refused. Follow the
[departure rules](SKILL.md#check-for-task-movement-first).

## When an action reaches the user's app

While a work display exists, main-screen protection attempts to put a watched
task back if input, a shell job or an app redirect pulls it in. A task the user
just switched away from can still be treated as watched. Do not rely on this
protection as a security boundary. System and vendor dialogs can appear on
main, and the app can change pages or lose unsaved input.

Check `mainProtection.returned` in the command receipt. Activity between commands
can be reported in `status` and the next managed command. Managed commands
(app launches and UI operations) wait for an ongoing return. Each record's
`timing` describes the attempt, during or between commands. A later
`taskResults` entry can show a newer state.

- Stop working in the affected app. Tell the user which action reached it and
  what may have changed. Do not repeat that action or reopen the app to look.
- Check [each task's evidence](#read-return-evidence). If it confirms a return
  to main, report that to the user and mention the app may cover the launcher.
  The receipt omits stacking order. Only say the app is in front if a current
  read of main confirms it. If unresolved, report the error and known location.
- Repeated pulls in a short time can fail the next managed command with
  `mainProtectionLimit`. Stop, tell the user and avoid triggering that jump
  again. A running shell job can continue.

## Read return evidence

Read `destination`, `returnConfirmed`, `returnEvidence` and any `returnError`
together. A confirmed removal settles a task without putting it on main.
A missing task alone proves neither removal nor return.

| Receipt | Interpretation |
| --- | --- |
| `mainTop`, `mainBottom` | AndroidCtl positioned the task there at that time. |
| `onMain` | The location is known. Check confirmation separately, including whether hiding was cleared. |
| `mainStillHidden`, unknown or unconfirmed | Report what remains unresolved. |
| `observed` | AndroidCtl could observe evidence of restoration. |
| `callReturned` | Unhiding returned normally and the task was then seen on main. This counts as complete. Say that Android did not independently confirm that hiding was cleared. |
| `movedOutsideProduct` | AndroidCtl observed the task visible on main after an external move. |
| `removed` | Removal was confirmed. |

## Close and report

Normal close returns user tasks to the bottom of main, then removes agent tasks.
Tasks already on main keep their position. Tasks that become user tasks during
the wait for removal are returned within the same deadline. Review each
`taskResults` entry using [return evidence](#read-return-evidence).

Returning a task does not restore its original page. Name the user's pages you
used and what you changed. Closing removes pages the agent opened. If the user
is playing media in the same app on the main screen, this can stop playback.
Mention it to the user when it may apply.

If a task return is incomplete, ordinary close preserves the session and work
display. Keep the known effects and retry `session close` for outstanding work.
After task handling succeeds, release of UI resources can still be uncertain
with exit 3. Check `status` and `diagnostics.uiCleanup`. A close with no active
lease can retry pending UI cleanup. If unregistering UI automation is
unconfirmed, ask the user to use **Stop idle executor**.

## When authorization ends

Idle expiry, [user release](SKILL.md#if-the-session-ends) and pairing
revocation end session authorization. If cleanup is incomplete, AndroidCtl
retains the work display and schedules retries for about 10 seconds, 1 minute
and 5 minutes after authorization ends. Retries stop when returns complete.
AndroidCtl can keep the processor awake for up to about 5 minutes. A task move
can delay an attempt. Do not rely on timely completion while unplugged.
Use `status` to check `workDisplays`, per-task outcomes and approximate times.

A new session request triggers an immediate attempt without postponing final
handling. If a new session is refused because apps from an earlier session are
still being returned, tell the user, including the approximate wait from the
message, and do not keep retrying.

If the last attempt fails, final handling tries to remove agent tasks, clear
hiding and release the display. Apps and remaining agent pages can appear in
front on main. Read `finalHandlings` for per-batch outcomes. If visibility is
still unconfirmed, opening AndroidCtl or requesting a new session can trigger
one shared recovery attempt for that batch. Waking the phone alone and
running `status` do not trigger it. New sessions can then open even with a
`taskVisibilityWarning`. Tell the user which apps to check. There is no
further countdown.
