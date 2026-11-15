# Notifications

```sh
androidctl notifications list
androidctl --json notifications get '0|example.package|7|null|10123' --timeout 5s
androidctl notifications get -- '-1|example.package|7|null|10123'
```

Copy the exact current key from list. A key beginning with `-`, including USER_ALL
keys beginning `-1|`, needs the command's `--`; put --timeout before that separator.
List returns current summaries in platform order. Get reads the current exact
object, including standard bigText/subText/textLines, sent reply text in
remoteInputHistory and action titles. These are read-only operations. Custom
notifications may have no standard text. Arbitrary extras, images, RemoteViews
and Binder tokens are not exported; action execution/reply is not provided.

Both require the current user to be user 0 and an open session. They do not need
an interactive or unlocked screen, Browser support, a node tree, a screenshot or
a virtual display. USER_ALL objects keep
userId -1. Calls read again, returning actual key/postTime. Missing an exact key
means this read did not return it. Counts, partial and omitted fields describe
delivery; an incomplete list cannot prove absence. Neither creates observation files.

The shared listener ends with a real lease end. An unregister failure appears in
status diagnostics.notificationCleanup without changing the earlier result/exit
or blocking later commands. It does not imply the notification read was undone.

Bare `notifications` requests panel expansion once; dispatch does not confirm
panel state. It accepts --timeout, --settle, --screenshot and --no-print.
Put list/get options after their subcommand; bare options before a subcommand fail.
