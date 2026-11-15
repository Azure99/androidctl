# Text Input

Use `fill REF TEXT` for whole-field Unicode replacement. For insertion at a
position/selection, use `type [REF] TEXT`.
Fill's focus/submit and value rules are in [actions](actions.md#fill-and-checked-values).

If `type` cannot map the text, use `fill` for whole-field replacement. Use the
clipboard combination only for insertion into existing text. Continue only when
this read's admission confirms an empty clipboard, or the complete contents are
one plain-text item. Otherwise, explain that overwriting may lose content that
cannot be restored to its original form, and ask the user before writing.
For plain-text clipboard insertion, read and keep the original clipboard, use
`clipboard set` to write the text, then `action REF --action-name paste` on the
focused field advertising paste. Read the actual field value, then use
`clipboard set` to write the original text back or `clipboard clear` if it was
empty. These are separate commands; the caller performs the restoration.

## IME Action

`ime REF` requests the already-focused original field's exposed IME action.
It does not focus another field. Read the receipt and verify the App effect;
an editor action can insert a newline rather than submit.

## AX Selection

```sh
androidctl select e15 0 5
```

Select uses nonnegative Int32 UTF-16 offsets in the original accessible text.
Reversed endpoints normalize; anchor direction is not promised. Labels and
newline decoration can be part of that text; an emoji may occupy two UTF-16 units.
It can focus the original node, then checks original identity and input focus.
An already-focused matching interval sends no SET_SELECTION. Otherwise one
advertised action is followed by observation and original-node readback, even
with settle 0 when request time remains.

A matching interval is done; an unchanged old interval is UNKNOWN. Another known
interval is failed unless dispatch was unknown. Missing identity/focus/endpoints
leaves UNKNOWN after dispatch. Read before/afterSelection and any focus prefix;
these do not prove future selection or business state. Password text stays unknown.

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
