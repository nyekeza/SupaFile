# Contributing to SupaFile

SupaFile is free and open source software licensed under the
[GNU General Public License v3.0](LICENSE) (`GPL-3.0-only`). Contributions are
welcome. By opening a pull request you agree to the [CLA](CLA.md), which keeps
your copyright with you and grants the maintainer the right to relicense your
contribution so the project can also offer commercial licenses and paid builds.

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
workflow runs `:app:lintDebug` in the `verify` job, which runs on pull requests,
the weekly schedule and manual dispatch, and uploads the HTML report as the
`lint-reports` artifact with `if: always()`, so the report is there even when
the run fails. Read findings from the workflow run rather than waiting on a
local lint task.

The `verify` job does not run on a plain push to `master`, because a push there
is already a merged pull request that passed lint. The required `build` check
covers the push path with the debug build and the unit tests.

`assembleRelease` is not run locally either. It belongs to CI for two reasons:
R8 minification and resource shrinking can break code that builds and tests fine
in debug, and the release build runs lint as part of itself (see below). It
produces an unsigned APK unless `release.properties` supplies signing details;
never commit that file.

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

Your contribution is published to everyone under GPL-3.0, and you keep the
copyright in your work. The [CLA](CLA.md) additionally gives the maintainer
permission to relicense contributions, which is what allows commercial licenses
and paid convenience builds alongside the free GPL build. Check the CLA box in
the pull request template to confirm you agree; the same terms cover later pull
requests from you unless you say otherwise.

Do not copy code from projects whose license is incompatible with GPL-3.0. If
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

Releases are cut by the maintainer. The steps are in the
[Releasing](docs/DEVELOPING.md#releasing) section of `docs/DEVELOPING.md`. In short:

1. Bump `versionCode` and `versionName` in `app/build.gradle.kts`.
2. Add `docs/release-notes/<version>.md` and a `CHANGELOG.md` entry.
3. Push an annotated tag `v<versionName>` matching `versionName` exactly; the
   release workflow fails the build if the tag and `versionName` disagree.

The workflow signs the APK, verifies the signature, attests build provenance,
and publishes the release. Publishing requires approval on the `release`
environment.

## Reporting bugs

Include the app version from **Settings**, your Android version and device
model, and the steps that reproduce the problem. A logcat excerpt around the
failure helps more than a description of it.
