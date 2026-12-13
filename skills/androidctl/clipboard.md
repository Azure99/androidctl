# Clipboard

`clipboard get`, `clipboard set` and `clipboard clear` use user 0's default
clipboard and require the control session. They accept `--timeout` and global
options. Read the receipt directly. These commands publish no observation files.

## Borrow the clipboard

For a temporary paste, check the [editing alternatives](input.md#choose-an-editing-method)
first. The following steps are separate operations.

1. Read `clipboard get` and save the original. Continue if this read confirms
   empty or returns exactly one complete plain-text item. Otherwise explain
   what could be lost and agree with the user on how to proceed before
   overwriting anything.
2. Inspect the current field and its value. Ensure it has input focus and
   advertises paste. Write the temporary text and check the write result.
3. Paste into that field. Read the field back and **confirm its value actually
   changed** before restoring the clipboard. If you cannot confirm the change,
   stop and tell the user what remains uncertain, including the clipboard state.
4. Restore the saved plain text with `clipboard set` or use `clipboard clear`
   if the original was empty. Check the resulting readback. For other formats,
   follow the user's decision and report anything you could not restore.

```sh
androidctl clipboard get
androidctl clipboard set "Temporary text"
androidctl action e21 --action-name paste
androidctl snapshot
```

## Interpret the result

Get distinguishes content, empty and unavailable. A null value means empty
only when this read includes the required `emptyBasis` facts. Older reads cannot
resolve a new unavailable result. Android can display privacy UI or clear an
invalid URI clip while reading.

Items can contain text, HTML, URI and Intent representations. Get preserves
label and MIME order without opening URIs, invoking Intents or coercing items
to text. Spans, arbitrary extras, ownership and history cannot be reconstructed.
An oversized clip can yield a failed, incomplete result with omissions. There
is no continuation for omitted items.

Set replaces the clip with plain text. Clear requests removal. Neither saves
a backup. A matching readback is `done`, a different value is `failed`, and
an unobservable write is `UNKNOWN`. In-flight calls can hold the UI resource
beyond the timeout. Apply the [uncertainty rules](SKILL.md#uncertain-actions).
