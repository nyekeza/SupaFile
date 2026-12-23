# Contributing to SupaFile

Thanks for considering contributing — it means a lot. SupaFile is a small,
independent project, and every thoughtful pull request makes it better.

SupaFile is licensed under the GNU General Public License v3.0
(`GPL-3.0-only`). By opening a pull request you agree to the [CLA](CLA.md).

## Before you start

- Read [SECURITY.md](SECURITY.md) before reporting a security problem, and never
  open a public issue for one.
- Check the existing issues so you are not duplicating work.
- Looking for help installing or using the app rather than working on it? See
  [SUPPORT.md](SUPPORT.md).
- Be kind. Participation is covered by [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md).

## Building the app

You'll need:

- JDK 17.
- The Android SDK, with `platforms;android-37.2` and `build-tools;36.0.0`.
- Android Studio, or just the Gradle wrapper from the command line.

To build and install the app on a phone or emulator:

```sh
./gradlew :app:assembleDebug
```

SupaFile runs on Android 10 and newer.

## Before you open a pull request

Run the build and the unit tests — CI runs the same two checks:

```sh
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
```

Lint and the release build run in CI, not locally: they are slow on a phone or
tablet, and the release build signs the APK which needs the maintainer's key.
A pull request that fails the two checks above will not be merged.

What happens after that: once your change lands, CI runs lint, the release
build, and the security checks in the background. If the release build breaks on
`master` it is caught there rather than on your pull request — the release
process runs all the checks again before anything is published, so a broken
build never reaches users.

## Code style

- Kotlin, four-space indentation, no tabs. `.editorconfig` encodes this.
- Match the surrounding code rather than reformatting files you are not
  changing. A pull request that mixes a functional change with a whole-file
  reformat is hard to review and will be sent back.
- Keep user-facing strings in `app/src/main/res/values/strings.xml`; do not
  hardcode them in layouts or Kotlin.
- New behaviour needs a unit test under `app/src/test/java/com/supafile/app/`.

## Licensing of contributions

Contributions are made under GPL-3.0 and the [CLA](CLA.md). You keep the
copyright in your work; you are just licensing it to the project. Tick the CLA
box in the pull request template to confirm, and the same terms cover later
pull requests from you unless you say otherwise.

Do not include code from projects whose license is incompatible with GPL-3.0.
If you want to include third-party code, mention its source and license in the
pull request.

## Commits and pull requests

- Write the subject in the imperative mood and keep it under about 72
  characters ("Add bulk rename", not "Added stuff"). Explain _why_ in the body
  when the reason is not obvious.
- One logical change per pull request.
- `master` is protected: changes land through a pull request with a passing
  CI run. Force pushes and branch deletion are blocked.
- Pull requests are squash-merged, so the pull request title becomes the commit
  subject.

## Releases

Releases are cut by the maintainer with a single command from a clean `master`:

```sh
tools/release.sh 1.4.2 "Sorting is faster on large folders."
```

The script updates the version, moves the unreleased changelog entries into a
new section, scaffolds the release notes, and publishes once everything checks
out. If you think a release is due, mention it in a pull request or an issue
rather than cutting one yourself.

## Reporting bugs

Include the app version from **Settings**, your Android version and device
model, and the steps that reproduce the problem. A log or crash excerpt helps
more than a description — if the app crashed, a report is saved to
`SupaFile/crashes/SupaFile-Crash-Report.txt` on your phone.
