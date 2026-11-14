Pass the printed ref: `e` followed by ASCII digits, such as `e15`, with one optional `@` prefix.
Refs address usable targets in the current collected sample, with fresh identity
and readiness checks before input. A missing or unusable target rejects.
A recently published ref can survive temporary absence when the same complete
window/source, role/name and row identity returns. Connection or lease end clears
that history. Treat refs as belonging to their original device/session.

## Navigation

`apps [QUERY]` filters launchable names/packages by case-insensitive substring.
`open PACKAGE`, `open --package PACKAGE` and `open --url URL` cover common starts.
Typed requests use `--action`, `--data`, `--mime-type`, repeated `--category`,
`--component PACKAGE/ACTIVITY` and `--package`.
A launcher PACKAGE is used alone. URL supplies VIEW+BROWSABLE data and accepts
modifiers except action/data. A component must belong to a supplied package.

`--grant-read-uri-permission` explicitly requests a temporary read grant.
Grants can outlive the CLI/session and allow recipients to save content.

Resolution must yield a concrete handler; a chooser/unknown handler is not sent.
Platform launch acceptance stays UNKNOWN until a visible task's actual top
package and full UID confirm the target display, or a system-confirmed permission
prompt covers the target App's own foreground task there. The receipt names that
covering activity. This proves presence at that moment, not focus, URI consumption
or business completion. Before target-display
confirmation, a query failure or an observed landing elsewhere leaves UNKNOWN
with the sent prefix; do not relaunch
just to confirm it. For virtual task reuse, migration and `unexpectedTaskMove`,
follow [display task protection](displays.md#task-movement-and-destruction).

`back`, `home`, `recents` and bare `notifications` use their system routes;
recents toggles and notification dispatch does not prove the panel expanded.
Device-level `wake --timeout 5s` needs no lease and does not unlock or keep awake.
It confirms interactive and main display ON without changing the session target.

