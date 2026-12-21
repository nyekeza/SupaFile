# Contributing to SupaFile

SupaFile is licensed under the GNU General Public License v3.0 (`GPL-3.0-only`).
Contributions are welcome. By opening a pull request you agree to the
[CLA](CLA.md).

## Before you start

- Read [SECURITY.md](SECURITY.md) before reporting a vulnerability. Do not open
  a public issue for a security problem.
- Check the existing issues so you are not duplicating work.
- Participation is covered by [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md). For
  install help and questions rather than bugs, see [SUPPORT.md](SUPPORT.md).

## Development setup

Requirements:

- JDK 17.
- Android SDK with `platforms;android-37.2` and `build-tools;36.0.0`.
- Android Studio or the Gradle wrapper from the command line.

```sh
./gradlew :app:assembleDebug
```

Install the debug build on a device or emulator with `minSdk` 29 or newer.

## Checks to run before opening a pull request

Run these two locally; CI runs the same tasks and a pull request that fails any
of them is not merged.

```sh
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
```

Android Lint is deliberately **not** in that list. `:app:lintDebug` does not
finish in a reasonable time on a phone or tablet — it stalls in the analysis
tasks and produces no report — so lint runs in CI only. The `Android CI`
workflow runs `:app:lintDebug` in the `lint` job after the change merges, and
uploads the HTML report as the `lint-reports` artifact with `if: always()`, so
the report is there even when the run fails. Read findings from the workflow run
rather than waiting on a local lint task.

`assembleRelease` is not run locally either. It belongs to CI for two reasons:
R8 minification and resource shrinking can break code that builds and tests fine
in debug, and the release build runs lint as part of itself (see below). It
produces an unsigned APK unless `release.properties` supplies signing details;
never commit that file.

## What gates a merge

One check: **`build`**. It compiles the app and runs the unit tests in about two
minutes, and a compile error or a failing test stops a pull request there.

`dependency-review` also runs on a pull request, but it only has something to
say when the diff touches a dependency, and it finishes in seconds.

Everything else runs after the merge, on `master`, where it is not in the way of
anyone waiting on a pull request:

- `lint` — Android lint, roughly 20–30 minutes.
- `release` — `:app:assembleRelease`, around four minutes. This is the only job
  that exercises R8 and resource shrinking, which can break code that builds and
  passes its tests in debug.
- `CodeQL` — static analysis of the Kotlin sources.
- `Dependency Submission` — the dependency graph for Dependabot alerts.

A broken release build therefore lands on `master` instead of blocking a pull
request. That is safe because `master` is never shipped: the release workflow
runs the unit tests, `lintRelease` and `assembleRelease` again before it
publishes anything, so a shrinker failure stops a release rather than reaching
users.

Do not reintroduce a single combined "verify" job, and do not move lint or the
release build back onto pull requests. Lint is the slowest task in the pipeline,
and running it per pull request made every revision of a draft wait half an
hour for a check that gates nothing.

## Lint on release builds

`app/build.gradle.kts` does not override `lint.checkReleaseBuilds`, so AGP keeps
its default of `true`: fatal-severity lint issues abort `:app:assembleRelease`.
That is intentional, and it is the reason the release build runs in CI — where
lint is allowed to run — instead of on a development machine. Do not reintroduce
a `checkReleaseBuilds = false` override to make a local build pass; if a fatal
issue blocks CI, fix it or record it in a `lint-baseline.xml`.

## Code style

- Kotlin, four-space indentation, no tabs. `.editorconfig` encodes this.
- Match the surrounding code rather than reformatting files you are not
  changing. A pull request that mixes a functional change with a whole-file
  reformat is hard to review and will be sent back.
- Keep user-facing strings in `app/src/main/res/values/strings.xml`; do not
  hardcode them in layouts or Kotlin.
- New behaviour needs a unit test under `app/src/test/java/com/supafile/app/`.

## Licensing of contributions

Contributions are made under GPL-3.0 and the [CLA](CLA.md). You retain
copyright in your work. Check the CLA box in the pull request template to
confirm you agree; the same terms cover later pull requests from you unless you
say otherwise.

Do not include code from projects whose license is incompatible with GPL-3.0. If
you want to include third-party code, mention its source and license in the pull
request.

## Commits and pull requests

- Write the subject in the imperative mood and keep it under about 72
  characters. Explain *why* in the body when the reason is not obvious.
- One logical change per pull request.
- `master` is protected: changes land through a pull request with a passing
  `Android CI` run. Force pushes and branch deletion are blocked.
- Squash merge is the default, so the pull request title becomes the commit
  subject.

## Releases

Releases are cut by the maintainer with one command, run from a clean `master`
that already contains everything being shipped:

```sh
tools/release.sh 1.4.2 "Sorting is faster on large folders."
```

The script bumps `versionCode` and `versionName`, moves anything under
`[Unreleased]` in `CHANGELOG.md` into a new dated section, scaffolds
`docs/release-notes/v1.4.2.md`, commits, and pushes the commit and the tag. The
tag push is what starts the release workflow, so nothing is published until it
lands. Fill in the generated notes before the run publishes, or afterwards with
`gh release edit v1.4.2 --notes-file docs/release-notes/v1.4.2.md`.

It refuses to run if the tree is dirty, the branch is not `master`, local
`master` differs from `origin/master`, the tag already exists, or the version
does not move forward.

The workflow signs the APK, verifies the signature, attests build provenance,
and publishes the release. A tag must match `versionName` exactly; the release
workflow fails before building if they disagree.

## Reporting bugs

Include the app version from **Settings**, your Android version and device
model, and the steps that reproduce the problem. A logcat excerpt around the
failure helps more than a description of it.
