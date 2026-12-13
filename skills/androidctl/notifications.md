# Read notifications

## Look for a new notification

1. Use `notifications list` to identify the app's current entries. When looking
   for a change, record the relevant keys and post times before it is expected.
2. Poll the list at reasonable intervals within the task's time limit. Look for
   a new key or an update to an existing notification. Stop when you find it
   or the allotted time expires.
3. Use `notifications get` with the exact key. Check the returned key, app,
   `postTime` and content. The object can change or disappear between calls.
   Report only what the reads establish.

```sh
androidctl notifications list
androidctl notifications get '0|example.package|7|null|10123'
androidctl notifications get --timeout 5s -- '-1|example.package|7|null|10123'
```

Put options after the subcommand. For a key starting with a hyphen, including
a USER_ALL key starting with `-1|`, use `--` before the key.

## What the reads contain

Both reads need an open session with user 0. They work without an interactive
screen or browser service and create no observation files. List returns
summaries in platform order. Check counts, partial results and omissions before
inferring absence. USER_ALL entries keep user ID -1.

Get can include standard expanded text, lines, sent reply history and action
titles. Custom notifications may have no standard text. Images, RemoteViews
and arbitrary extras are unavailable. Neither read invokes actions or replies.
An unsuccessful listener cleanup appears in `diagnostics.notificationCleanup`
without changing the read result or blocking new commands.

Bare `notifications` requests panel expansion on main. Dispatch alone cannot
confirm that the panel opened.
