# SupaFile

An Android file manager with document viewers, encrypted storage, archive handling and local file transfer. Built with Kotlin, Android Views, SQLite and Material components.

**[Download the latest release](https://github.com/nyekeza/SupaFile/releases/latest)** · [All releases](https://github.com/nyekeza/SupaFile/releases) · [Architecture reference](docs/ARCHITECTURE.md) · [Changelog](CHANGELOG.md)

## Download

1. Open the [latest release](https://github.com/nyekeza/SupaFile/releases/latest).
2. Under **Assets**, download the `.apk` file. Releases are named `SupaFile-v<version>.apk`; releases published before 1.1 used `SupaFile-release.apk`.
3. Allow installation from your browser or file manager when Android asks.
4. Open SupaFile and grant storage access when prompted.

Requires Android 10 (API 29) or newer.

Every release ships a `SHA256SUMS.txt` next to the APK. Verify the download before installing:

```sh
sha256sum -c SHA256SUMS.txt
```

The APK is signed with the project's release key, so updates must come from this repository — a build signed with another key cannot install over it. Each release also carries a signed build-provenance attestation linking the APK digest to the commit and workflow run that produced it:

```sh
gh attestation verify SupaFile-v1.1.0.apk --repo nyekeza/SupaFile
```

## Features

- **Browse and manage files** — search, sorting, multi-selection, Trash, archive creation and extraction.
- **View almost anything** — document, PDF, image and media viewers, with PDF tools and OCR.
- **SupaVault** — encrypted storage, storage analysis and installed-app management.
- **SupaBeam** — local file transfer between devices, plus remote storage connections.
- **Fits into Android** — file-picker and Share Sheet integration, so files can be sent to SupaFile or locked into SupaVault from other apps.

## Known limitations

- The SupaBeam browser portal serves over unencrypted HTTP on the local network. Use it only on a trusted network.
- OCR uses Google Play Services and may need an initial model download before it works.

## Build from source

Requirements: JDK 17, Android SDK platform 37.2 and build tools 36.0.0. Gradle 9.6.1 is downloaded by the wrapper.

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
./gradlew :app:assembleRelease
```

Install the debug build on a device or emulator running Android 10 (API 29) or newer.

The local release APK is unsigned unless `release.properties` supplies `storeFile`, `storePassword`, `keyAlias` and `keyPassword`. Release builds enable R8 and resource shrinking. Test the installed release before distribution.

## Project layout

```text
SupaFile/
├── .github/
│   ├── CODEOWNERS                     # Review ownership for workflows and build files
│   ├── dependabot.yml                 # Weekly Gradle and Actions updates
│   └── workflows/
│       ├── ci.yml                     # Debug build, unit tests, lint, release build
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
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | File-by-file reference for every Kotlin source file, resource and test |
| [CHANGELOG.md](CHANGELOG.md) | Notable changes per release |
| [CONTRIBUTING.md](CONTRIBUTING.md) | Development setup and the checks to run before a pull request |
| [SECURITY.md](SECURITY.md) | How to report a vulnerability privately |
| [docs/release-notes/](docs/release-notes/) | Release notes as published on GitHub |

## Continuous integration

`.github/workflows/ci.yml` runs on every push to `master`, every pull request, and weekly on a schedule. It builds the debug app, runs the unit tests and Android lint, and builds the release variant so R8 and resource-shrinking breakage surfaces on a pull request rather than on a tag. Test and lint reports are uploaded as workflow artifacts.

The Gradle dependency graph is submitted on every push by `.github/workflows/dependency-submission.yml`; without it Dependabot cannot raise alerts for vulnerable transitive dependencies. `.github/dependabot.yml` opens weekly grouped pull requests for Gradle dependencies, Gradle plugins and the pinned workflow actions.

`master` is protected: the `build` check must pass, force pushes and branch deletions are blocked, and conversations must be resolved before merging. Squash merging is the only enabled strategy and branches are deleted on merge.

## Releasing

1. Add repository secrets under **Settings → Secrets and variables → Actions**. The names must match exactly, because the workflow reads them under these names:
   - `KEYSTORE_BASE64` — base64-encoded signing keystore (`base64 -w 0 release.keystore` on Linux). The decoded file must be PKCS12 or JKS.
   - `KEYSTORE_PASSWORD` — keystore password.
   - `KEY_ALIAS` — signing key alias.
   - `KEY_PASSWORD` — key password.
2. Update `versionCode` and `versionName` in `app/build.gradle.kts`; increment `versionCode` for each update.
3. Push a tag matching `versionName`, or run **Signed Android release** manually for an APK artifact.

The tag must match `versionName`: `versionName = "1.1"` accepts the tag `v1.1` or `v1.1.0`, and any other tag fails the run before the build starts. Without that check a stray tag would label an APK with a version it does not contain.

A tag push publishes the release directly — the workflow attaches the APK and checksum and publishes it, so there is no draft to review and nothing to publish by hand. If a release for that tag already exists, the workflow replaces its assets in place instead of creating a second release. The APK is named after the version, so tag `v1.2.0` uploads `SupaFile-v1.2.0.apk`; a manual run off a tag takes the version from `versionName`. `SHA256SUMS.txt` names the same file, so `sha256sum -c` keeps working.

The workflow runs unit tests, builds, signs and verifies the APK, attests its provenance, and uploads the APK, checksum and R8 mapping. Retain each mapping separately for crash analysis; workflow artifacts expire.

Back up the signing key and passwords securely. Updates must use the same signing key; never commit signing material. Builds and release behavior should be verified on a device.

## License

SupaFile is proprietary and closed source. Copyright (c) 2026 SupaFile. All rights reserved. See [LICENSE](LICENSE) for the full terms.
