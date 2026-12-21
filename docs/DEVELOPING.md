# Developing SupaFile

This document covers everything needed to build, test and release SupaFile. If you
just want to install the app, see the [README](../README.md).

## Build from source

Requirements: JDK 17, Android SDK platform 37.2 and build tools 36.0.0. Gradle 9.6.1 is downloaded by the wrapper.

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest
```

Install the debug build on a device or emulator running Android 10 (API 29) or newer.

That is the whole local build. Android Lint and the release build run in CI, not on
a development machine:

- `:app:lintDebug` does not finish in a reasonable time on a phone or tablet. It
  stalls in the `lintAnalyze*` tasks and writes no report, so a local run tells you
  nothing. The `Android CI` workflow runs it and uploads the HTML report as the
  `lint-reports` artifact with `if: always()`, so findings are read from the
  workflow run.
- `:app:assembleRelease` belongs to CI because R8 and resource shrinking can break
  code that builds and tests fine in debug, and because the release build runs lint
  as part of itself. It produces an unsigned APK unless `release.properties`
  supplies `storeFile`, `storePassword`, `keyAlias` and `keyPassword`; never commit
  that file.

Push a branch and let `Android CI` verify both. Lint and the release build run
after the merge, so they report on `master` rather than on the pull request. Do
not reintroduce a `lint.checkReleaseBuilds = false` override to make a local
build pass.

## Project layout

```text
SupaFile/
├── .github/
│   ├── CODEOWNERS                     # Review ownership for workflows and build files
│   ├── dependabot.yml                 # Weekly Gradle and Actions updates
│   └── workflows/
│       ├── ci.yml                     # Debug build, unit tests, lint, release build
│       ├── codeql.yml                 # CodeQL static analysis of the Kotlin sources
│       ├── dependency-review.yml      # Blocks a PR that adds a vulnerable dependency
│       ├── release.yml                # Signed, attested APK and published release
│       └── dependency-submission.yml  # Dependency graph for Dependabot alerts
├── app/
│   ├── build.gradle.kts               # Android build, dependencies and release settings
│   ├── proguard-rules.pro             # Release shrinking rules
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml    # Android components and permissions
│       │   ├── java/com/supafile/app/ # engine/, model/, ui/, util/
│       │   └── res/                   # Layouts, drawables, strings and themes
│       └── test/                      # JVM unit tests
├── docs/
│   ├── ARCHITECTURE.md                # File-by-file source reference
│   └── release-notes/                 # Per-release notes
├── gradle/                            # Version catalog and Gradle wrapper
├── tools/                             # Maintenance scripts
├── build.gradle.kts                   # Root plugins and build configuration
├── settings.gradle.kts                # Repositories and modules
└── CHANGELOG.md
```

## Documentation

| Document | Contents |
|---|---|
| [docs/ARCHITECTURE.md](ARCHITECTURE.md) | File-by-file reference for every Kotlin source file, resource and test |
| [CHANGELOG.md](../CHANGELOG.md) | Notable changes per release |
| [CONTRIBUTING.md](../CONTRIBUTING.md) | Development setup and the checks to run before a pull request |
| [SECURITY.md](../SECURITY.md) | How to report a vulnerability privately |
| [SUPPORT.md](../SUPPORT.md) | Install help, questions and what is not supported |
| [CODE_OF_CONDUCT.md](../CODE_OF_CONDUCT.md) | Community standards and enforcement |
| [docs/screenshots/](screenshots/) | App captures used by the README and the social preview |
| [docs/release-notes/](release-notes/) | Release notes as published on GitHub |

## Continuous integration

The rule is that a pull request answers one question as fast as possible — does
this compile and do the tests pass — and everything else runs after the merge,
where nobody is waiting on it.

On a pull request:

- `build` — the required status check. `:app:assembleDebug` and
  `:app:testDebugUnitTest`, about two minutes.
- `dependency-review` — fails the pull request if the diff adds a dependency
  with a high or critical advisory. Only meaningful when dependency files change.

On a push to `master`, these run in parallel:

- `build` — the same compile and unit tests as on a pull request.
- `lint` — Android lint, roughly 20–30 minutes. Uploads the HTML report as the
  `lint-reports` artifact with `if: always()`.
- `release` — `:app:assembleRelease`, which is the only job that exercises R8
  minification and resource shrinking.
- `CodeQL` — static analysis of the Kotlin sources (`build-mode: manual`, because
  autobuild does not work reliably for Android Gradle projects). Findings appear
  under **Security → Code scanning**.
- `Dependency Submission` — submits the Gradle dependency graph, without which
  Dependabot cannot raise alerts for vulnerable transitive dependencies.

Lint and CodeQL also run on the weekly schedule, which catches drift in the
tooling and in published advisories without needing a commit.

A broken release build or a lint finding therefore lands on `master` rather than
blocking a pull request. Nothing is lost by that: `master` is never shipped, and
`.github/workflows/release.yml` runs the unit tests, `lintRelease` and
`assembleRelease` again on the tagged commit before it publishes.

`.github/dependabot.yml` opens weekly grouped pull requests for Gradle
dependencies, Gradle plugins and the pinned workflow actions.

`master` is protected: the `build` check must pass, force pushes and branch
deletions are blocked, and conversations must be resolved before merging. Squash
merging is the only enabled strategy and branches are deleted on merge.

## Releasing

A release is one command, run from a clean `master` that already contains
everything being shipped:

```sh
tools/release.sh 1.4.2 "Sorting is faster on large folders."
```

The script:

1. Bumps `versionCode` and `versionName` in `app/build.gradle.kts`.
2. Moves anything under `[Unreleased]` in `CHANGELOG.md` into a new dated
   section for the version.
3. Writes `docs/release-notes/v1.4.2.md` from a template, seeded with the summary
   you passed. The workflow publishes this file verbatim, so fill in the TODO
   markers before the run publishes, or afterwards with
   `gh release edit v1.4.2 --notes-file docs/release-notes/v1.4.2.md`.
4. Commits, tags `v1.4.2`, and pushes both. The tag push is what starts the
   release workflow.

It refuses to proceed if the working tree is dirty, the current branch is not
`master`, local `master` and `origin/master` differ, the tag already exists, or
the version is not newer than the current one. That is deliberately strict: a
release that skips a step is worse than one that asks you to fix the tree first.

### Signing secrets

Set these once. The names must match exactly, because the workflow reads them
under these names:

- `KEYSTORE_BASE64` — base64-encoded signing keystore (`base64 -w 0 release.keystore` on Linux). The decoded file must be PKCS12 or JKS.
- `KEYSTORE_PASSWORD` — keystore password.
- `KEYSTORE_ALIAS` — signing key alias. (Not `KEY_ALIAS`: the workflow reads `secrets.KEYSTORE_ALIAS` and only names the variable `KEY_ALIAS` inside the step.)
- `KEY_PASSWORD` — key password.

### By hand

The script only automates the sequence; each step can still be done manually. Bump `versionCode` and `versionName` in `app/build.gradle.kts`, add the `CHANGELOG.md` section and `docs/release-notes/v<version>.md`, then push an annotated tag matching `versionName`. Running **Signed Android release** from the Actions tab produces an APK artifact without publishing a release.

The tag must match `versionName`: `versionName = "1.1"` accepts the tag `v1.1` or `v1.1.0`, and any other tag fails the run before the build starts. Without that check a stray tag would label an APK with a version it does not contain.

A tag push publishes the release directly — the workflow attaches the APKs and checksum and publishes it, so there is no draft to review and nothing to publish by hand. If a release for that tag already exists, the workflow replaces its assets in place instead of creating a second release.

Since 1.3.0 the workflow builds with `-PabiSplits` and publishes one APK per ABI, `<version>-arm64-v8a` and `<version>-armeabi-v7a` (tag `v1.3.0` uploads `SupaFile-v1.3.0-arm64-v8a.apk` and `SupaFile-v1.3.0-armeabi-v7a.apk`). Only ARM ABIs are built: `defaultConfig.ndk.abiFilters` drops x86 and x86_64 for every build type, because the bundled OCR model is roughly 11 MB of native code per ABI and no shipping device runs x86. `SHA256SUMS.txt` covers every APK, so `sha256sum -c` keeps working. A manual run off a tag takes the version from `versionName`.

The workflow runs unit tests, builds, signs and verifies every APK, attests their provenance, and uploads the APKs, checksum and R8 mapping. Retain each mapping separately for crash analysis; workflow artifacts expire.

The workflow runs on the `release` environment, which records each release in the deployment history and is where environment-scoped secrets or a required-reviewer rule would be added. Neither exists today: the four signing secrets above are repository-level, and the environment has no protection rules, so a tag push builds and publishes without an approval prompt. Adding required reviewers to that environment would pause every release before the build starts.

Back up the signing key and passwords securely. Updates must use the same signing key; never commit signing material. Builds and release behavior should be verified on a device.
