# Text Input

Use `fill REF TEXT` for whole-field Unicode replacement. For insertion at a
position/selection, use `type [REF] TEXT`.
Fill's focus/submit and value rules are in [actions](actions.md#fill-and-checked-values).

## IME Action

`ime REF` requests the already-focused original field's exposed IME action.
It does not focus another field. Read the receipt and verify the App effect;
an editor action can insert a newline rather than submit.

## Explicit Keys

```sh
androidctl key ctrl+a e15
androidctl key shift+left e15
androidctl type e15 "Mapped text"
```

Keys are enter/tab/del/escape, left/right/up/down, move-home/move-end, forward-del,
or a/c/v/x/y/z, with distinct ctrl/alt/shift modifiers. Names/modifiers ignore
case: ENTER and CTRL+A work. A bare uppercase letter rejects; use `key a` or
`key shift+a`. Type preserves TEXT case. One chord is one command; move-home is
an editor key distinct from device home.

Type maps the whole TEXT with Android's virtual keyboard before sending events.
An unmappable string is wholly not sent, including any mappable prefix.
Mapping does not prove the App will produce that text; no alternate channel is
selected. For an unmappable whole-field replacement, use `fill`; for insertion
into existing text, use the clipboard combination above.
Key/type with REF requires that original field already focused;
without REF it uses the current readable input-focus window and accepts no scope.
REF keys and fill's Enter fallback retain the original package's expected UID.
Global key/type and back check the readable external focus window but cannot
atomically isolate it from a later focus change.

`data.keys` retains actual progress, possible-down keys and separate UP cleanup.
Unconfirmed input can arrive after UNKNOWN. Cleanup uses the same display/UID
condition and cannot undo the prefix. No new normal event starts after response;
UI ownership lasts through real cleanup. Key completion does not verify business
state. Image gestures/node touch use the separate [task check](images.md#input-recipient-and-prefix).
