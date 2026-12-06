# Shared Wire Samples

`wire-contract.json` contains full node inputs, their reviewed sparse projection,
and complete responses from the Kotlin producers described below.

`reason-codes.json` registers each reason code with a next-action category.
Categories are `done`, `adjust`, `observe`, `alternative`,
`retry`, `prepare`, `openApp`, `user`, `verify`, `report` and `internal`.
`openApp` prompts the caller to open an app only when no task has left the
work display. `internal` also covers management-only and diagnostic uses.
The registration test compares literal and
explicitly handled dynamic source producers with the table in both directions. It checks registration, rather than
runtime coverage or whether two next steps mean the same thing. Review must
decide that semantic question: reuse an existing code when the next command is
the same, using `subject` or `argument` to distinguish the affected object.
When user intervention is needed, the command after that intervention must also
be the same.

Raw checked values and window types use the names published by `NodeFacts`.
The projector publishes `nameConsumed` and `selectionTarget` after resolving
name sources; the source reference remains internal to projection.
The same fixture carries the allowed role and action vocabulary; Python compares
it with its offline selector choices. Kotlin also checks actual node classification.
`entityForms` shares the literal and once-decoded XML entity candidates used by
device selectors and host find; candidate order is not significant.
`refAvailable` and `refReason` are published input facts here; their production
and stability across snapshots are checked separately.

`nodeEncoding` records the node defaults, the device's complete action-name map,
and encoded cases for unknown fields, empty text, duplicate/custom actions and
null/empty labels. Both production tables must match this contract. The device's
single `NodeEncoding.node` function serves raw collection accounting, final fit,
content signatures and tree publication; internal facts and Fresh checks remain
complete. Python reads sparse facts directly in its view layer. Raw output and
diff baselines retain the received sparse objects.
`nodeTargets` carries small device-produced sparse nodes and their actual public
target classification. Python checks the same facts in default, interactive and
all-node reading, including ordinary context-click and unlabeled custom actions.

The Kotlin JVM test compares the current projector and producer with the reviewed
fixture, preserving JSON types, numeric values and array order while ignoring
object key order. Python applies the same rules to projected facts, including
the distinction between booleans and numbers, and replays responses through `Result`,
`UiClient.blob`, and the line renderer. The image payload and metadata are synthetic
inputs for raw transfer testing; they do not establish PNG or screenshot correctness.

The `captures`, `compoundResults`, `actionResults`, `nodeTargets`, `waitResults`, and `fileFailures`
sections match samples by unique `name`, with exactly the same names required on
both sides. Their outer array order does not determine coverage; arrays within
each sample retain their semantic order. `entityForms` instead matches unique
`input` values and compares each collection of forms as a set.
Captures retain explicit encoding/content expectations and checks on their actual
chunks and decoded content. Python renders compound focus/fill and optional submit
steps with their known and unknown outcomes. These samples do not simulate platform
dispatch or platform sampling. Wait responses use the production `UiWait` result
owner with real `UiDelivery` published-baseline admission and supplied trees.
The scroll failure uses `UiRun.failure` after the real route and budget checks.

Task lifecycle samples in `actionResults` exercise `WorkTaskController` with a
fixture platform. They cover borrowing, observed and call-returned completion,
a return that remains hidden, main-screen protection, and departure from the work
display. Python preserves each task's `origin`, `handledAs`, destination and
confirmation evidence in the default output. `callReturned` is a completed return
based on a successful unhide call followed by an observation on main; the output
states that the system does not provide independent hidden-state confirmation.
Failed returns keep their `returnError` and omit successful confirmation evidence.

The same producers cover the retained task-return schedule, the dedicated
`taskReturnPending` session refusal, final task outcomes after releasing the work
display, and a successful new session carrying an unresolved visibility warning.
Python renders approximate retry and final-handling times using the sampled
device elapsed/epoch clock pair, and preserves the producer's visibility warning.
Retained work-display status includes `initialAttemptCompleted`. It remains false
while the initial return operation is queued or running, and becomes true after
the controller publishes that operation's result. A caller timing out while
waiting does not complete the operation. The App and Python show the current
return work without retry or final-handling promises until this fact is true;
unfinished tasks then use the existing retry schedule. Both phases have producer
samples in the shared fixture.
Active work-display rows omit `state`; rows whose authorization ended carry
`authorizationEnded: true` and `state`. The `finalHandlings` array is always present:
it is empty before final handling records are created and contains those records afterward.
Final-handling task rows preserve `handledAsBeforeFinalHandling` beside
`displayIdBeforeFinalHandling` to describe the role selected for that action.
Current `handledAs` still reflects user protection after a task reaches main;
visibility on main does not establish that an Agent page was closed.
Task rows include `appName` when available. When task listener registration fails
and task origin cannot be established, the sample reports an `unknown` origin
handled as a user task and returned to main. Work-display session-open samples
report the completed listener registration through `mainProtection`: successful
registration uses `eventDriven`, while `commandOnly` carries the command-duration
protection limit in `message`. Python preserves this object and prints the limit.
A separate package-start sample covers the new-task action. JVM launch tests
verify `FLAG_ACTIVITY_MULTIPLE_TASK` directly when the narrow launch conditions apply.

The fixture also records `OutputStore` metadata and bounded chunks for both shell
streams, consumed by Python's `JobClient.output`, plus `fileFailures` results
rendered with their original job identity, error and exit status. `shellCleanupFailure`
comes from `ShellProtocol`; Python verifies its explicit public exit while preserving
the execution and cleanup facts. Actual file I/O,
publication and helper cleanup are checked separately on a device.

`limits` records the shared wire limits, the pairing name limit in UTF-16 units,
and the helper frame payload size. `queryMethods` records the Gateway's actual
query pool, including `pair.register` in addition to the host pool. Kotlin checks
each section against the reviewed fixture in the normal test run; Python compares
the fixture with its own limits and pool. Native output and frame limits retain
two direct source checks because C does not participate in the JVM exporter.

## Regenerating and Validating the Contract

After an intentional contract change, run this from the repository root on
Windows, Linux or macOS:

```sh
conda run -p ./.conda task android:contract:export
```

The candidate is written to `android/app/build/wire-contract.candidate.json`;
the exporter writes only to the explicitly supplied path. Export ends with an
intentional test failure saying the candidate was exported and the reviewed
contract was not validated. Check that message and the generated file, review
the projection and response differences, then replace `contract/wire-contract.json`.

With `ANDROIDCTL_CONTRACT_OUTPUT` unset, validate both producers and consumers.
On Windows:

```powershell
& .\android\gradlew.bat -p .\android :app:testDebugUnitTest --tests 'com.rainng.androidctl.WireContractTest' --rerun-tasks
conda run -p ./.conda python -m pytest androidctl/tests/test_wire_contract.py
```

On POSIX shells:

```sh
./android/gradlew -p ./android :app:testDebugUnitTest --tests 'com.rainng.androidctl.WireContractTest' --rerun-tasks
conda run -p ./.conda python -m pytest androidctl/tests/test_wire_contract.py
```
