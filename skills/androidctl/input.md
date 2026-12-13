# Edit text and send keys

## Choose an editing method

Use `fill REF TEXT` for whole-field Unicode replacement. For a partial edit,
prefer reading the complete current value, making the change locally and
writing the whole result back with `fill`. Do this only when the readback is
trustworthy. A password mask, label, hint, truncated preview or stale value
cannot safely supply the original text.

For insertion into a focused field, use `type` if the text maps to keys.
If insertion requires paste, follow [the clipboard procedure](clipboard.md#borrow-the-clipboard).
A control that accepts input only through a keyboard app cannot be filled with
`fill` on the work display. Explain this and ask the user before switching
to a main-screen session.

```sh
androidctl fill e21 "Central Station"
androidctl fill e23 "Time of departure" --submit
androidctl type e25 "Unit 4"
```

## Check a fill

Read `sent:` step by step, including the reason attached to the affected step.
Focus, fill and optional submission are separate. If only focus was sent, inspect
the new observation and identify the field again. A later refusal does not undo
earlier input. Use the [receipt rules](SKILL.md#decide-from-the-receipt).

- A readable ordinary value that already matches needs no write, even on a
  disabled field. Masked text cannot establish equality. An accepted password
  write can complete with unobservable verification.
- After a normal write, matching readback on the original object confirms the
  value. Different or missing readback leaves it uncertain. Check `actualValue`.
  Comparison normalizes only a `↵` immediately followed by a newline. Formatting
  and whitespace matter. After an accepted clear, text equal to a known hint
  counts as empty. Before writing, that equality alone proves nothing.
- Local verification can succeed even when the final observation fails.
  Readback and the final sample share the settle window. Even `--settle 0`
  allows a first check within the request budget. A larger cap may help with
  delayed updates.

## Submit deliberately

Add `--submit` only if submission is intended. After matching the value or
accepting a password write, AndroidCtl checks identity and focus again.
It prefers the field's advertised editor action. One Enter is possible only
for a known single-line field with complete action information and no editor
action. An editor action may insert a newline. Enter can submit more than once
or have no effect.

If the original field disappears after an accepted write, AndroidCtl can
verify a relocated value and submit through the new field's editor action.
Look for `verificationTarget` and `submitTarget`. The fill step still identifies
the original field. The new field must be the unique visible editable input
focus in the same package and window, enabled, non-password, with a usable
ref and the exact nonempty value. The starting sample must show a different
value there or establish its absence in that complete window. This comparison
cannot establish the field's state immediately before the write. This route
never sends Enter.

`ime REF` requests the already-focused field's exposed editor action.
A `next:` suggestion to use it means that submit step was not sent. Check the
current field and value. A ref recorded in a receipt may be historical.

## Select a range

```sh
androidctl select e21 0 5
```

Use nonnegative 32-bit UTF-16 offsets in the actual accessible text. An emoji
may occupy two units. Labels and newline decoration may count. Reversed
endpoints normalize. Selection can focus the field first. A matching interval
then needs no selection action. Otherwise AndroidCtl sends the advertised
action once and reads the original field back.

Read the focus step, `beforeSelection` and `afterSelection`. A match completes
the request. An unchanged old interval, lost identity or missing focus or
offsets after dispatch can leave `UNKNOWN`. Another known interval fails unless
dispatch was uncertain. Password text stays unreadable.

## Send keys

```sh
androidctl key ctrl+a e21
androidctl key shift+left e21
androidctl key enter
```

Use one key or chord. Key names include enter, tab, del, escape, left, right,
up, down, move-home, move-end, forward-del and the letters a, c, v, x, y, z.
Use distinct ctrl, alt and shift modifiers. Names and chords ignore case,
but a bare uppercase letter rejects. Use `key shift+a` for a capital A.

`type` preserves case and maps the whole string on Android's virtual keyboard
before dispatch. One unmappable character prevents sending any of it. A valid
mapping alone does not establish the resulting text.

With a ref, `key` and `type` require that original field already focused.
Ref keys and fill's Enter fallback check the intended package UID. Without a
ref, keys and typing use the current readable input-focus window and accept no
scope. Focus can still change. Check `data.keys` for progress, possibly held
keys and UP cleanup. An unconfirmed event can arrive later and cleanup cannot
undo earlier events.
