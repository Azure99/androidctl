# Repository Guidelines

## Project Structure & Module Organization

AndroidCtl has one host package and one Android app:

- `androidctl/`: CLI, local daemon, protocol models, and host state. Source lives in `androidctl/src/androidctl`; tests live in `androidctl/tests`.
- `android/`: Kotlin Android agent app. Source is under `android/app/src/main`; JVM tests are under `android/app/src/test`.

Public agent instructions live in `skills/androidctl`; `contract/wire-contract.json` supplies the shared Kotlin/Python wire samples.

Release tooling lives in `tools/`; version lockstep is anchored by root `VERSION`.
See [Release Operations](tools/release/README.md) for signing, candidate preparation, and manual publishing. Candidate tasks are `release:android` and `release:pypi`; `android:build:release` only runs Gradle.

## Build, Test, and Development Commands

Python requires 3.12 or newer. Use the existing `.conda` environment; otherwise
create it with `conda create -p ./.conda python=3.12`. Install
[Task](https://taskfile.dev/docs/installation) to run the commands below.

Use JDK 21, the Gradle wrapper, Android SDK platform 36 and SDK build-tools. Set
the SDK location in `android/local.properties` or `ANDROID_HOME`. APK builds need
the NDK revision named by `androidctlNdkVersion` in
[`android/gradle.properties`](android/gradle.properties); install it with SDK
Manager under the SDK's `ndk/` directory. JVM tests and lint do not require the NDK.

Run from the repository root:

```sh
conda run -p ./.conda python -m pip install -c constraints-ci.txt -e ".[dev]"
```

Task uses the selected environment's `python`. Choose one quality gate as needed:
`conda run -p ./.conda task quality` covers host, CLI process, Android and release
tooling; `conda run -p ./.conda task ci` includes that gate and adds Linux/Darwin
type checks. Signed
candidate preparation is separate. Use `task --list` for individual targets and
their scope. Runtime dependencies are in `pyproject.toml`; `constraints-ci.txt`
pins the directly tested development tools. The [CI workflow](.github/workflows/quality.yml)
defines platform/version jobs and triggers.

## Coding Style & Naming Conventions

Python uses Ruff for linting and formatting with line length 88, and the mypy checks configured in `pyproject.toml`. Prefer typed functions and snake_case identifiers. Wire models expose camelCase aliases; construct them with snake_case fields.

Kotlin uses ktlint, detekt, and Android lint. Keep Android wire results aligned with Python protocol models and observable behavior tests.

Register each new reason code in `contract/reason-codes.json`; if the next action matches an existing code, reuse that code and distinguish the subject or argument instead.

## Testing Guidelines

Python tests use pytest and `test_*.py` names. Android tests use JVM classes named `*Test.kt`. Verify affected cross-language contracts when changing result shapes, observations, or RPC tokens. Use real process/device calls where practical; keep test coverage proportional to the affected behavior.

Run the narrow module test first, then the chosen quality gate before submitting
broad changes. For intentional shared-contract changes, review the generated
differences before replacing the fixture and validate both producers and consumers.
See [contract regeneration and validation](contract/README.md#regenerating-and-validating-the-contract)
for the complete commands and expected export result.

## Documentation Guidelines

`README.md` serves people evaluating, installing and trying AndroidCtl. Keep
setup, requirements and the capability overview there, and place detailed command
rules in the skill topics. Add README detail when it changes installation, first use
or a meaningful product choice.

`skills/androidctl/SKILL.md` contains the common task loop and the guidance needed
frequently to choose commands, interpret results and avoid unsafe repetition.
Keep it concise by removing duplication and moving specialized guidance to
topics. Judge additions by usefulness and reading cost.

Topic files explain caller actions, result interpretation and recovery. Keep
behavior limits that affect the caller's decisions in the public guidance.
Implementation details and internal rationale belong in the separate docs
repository. Update the relevant guidance when behavior changes instead of
accumulating overlapping explanations.

## Commit & Pull Request Guidelines

Use concise Conventional Commit style, for example `fix(files): preserve publication facts`. Use `type(scope): imperative summary` with a scope and keep commits focused.

Pull requests should include behavior changes, affected modules, test commands, and device/Shizuku assumptions. Include JSON result samples or screenshots when they help explain an actual behavior change.

## Security & Configuration Tips

Daemon configuration and credentials are private to the OS user under `%LOCALAPPDATA%/AndroidCtl` on Windows or `~/.local/state/androidctl` on macOS/Linux. Sessions and device execution state live in memory. Do not commit generated runtime state, screenshots, staged release artifacts, keystores, or device credentials. Android release signing requires environment variables such as `ANDROIDCTL_RELEASE_STORE_FILE`; keep them out of source control.
