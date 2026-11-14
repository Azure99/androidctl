### Window Scopes

Choose one scope: default operating window, `--in PACKAGE`, `--window ID`,
repeated `--windows ID`, or `--all-windows`. Main defaults to the uniquely active
non-IME window; virtual uses focused non-IME. Package selection must be provable.
Explicit window collections share one collection budget and can return a partial
forest. An absent requested member remains unavailable; no replacement is chosen.
Cached/REF/find reading cannot choose a new scope. Repeat scope on a later action
to authorize a target outside the current operating window.

Directory presence does not mean window content was read. Each content state
reports full, partial, notRead, protected or unavailable facts. No readable roots
is not a complete empty tree. AndroidCtl's management nodes and unknown-ownership
roots are protected; directory metadata can remain visible.

Collection is bounded by 8192 nodes, 8 MiB tree data and a 3s collection allowance
within the request budget. `partial`, `missing` and
snapshot problems describe actual gaps. Reliable local refs/positive values can
remain useful. Absence, complete-tree stability and ordinary selector uniqueness
need their own evidence. Selector rejections report gaps that prevent uniqueness.

## Recent Event Facts

Default lines show only toast text, including in oversized summaries. Raw retains
`windows.recentEvents` and omissions; cached reads add no later events. No printed
toast does not mean no events. Events grant no REF or proof of business state,
readiness or gone. Node, directory, image and action receipts take priority.
