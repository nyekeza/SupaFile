# SupaFile

An Android file manager with document viewers, encrypted storage, archive handling and local file transfer.

**[Download the latest release](https://github.com/nyekeza/SupaFile/releases/latest)** · [All releases](https://github.com/nyekeza/SupaFile/releases) · [What's new](CHANGELOG.md)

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

## Reporting problems

Include the app version from **Settings**, your Android version and device model, and the steps that reproduce the problem. Security issues should go through [SECURITY.md](SECURITY.md), not a public issue.

## For developers

Building, testing and releasing are documented in [docs/DEVELOPING.md](docs/DEVELOPING.md). The source tree is described file by file in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md), and [CHANGELOG.md](CHANGELOG.md) lists what changed in each release.

## License

SupaFile is proprietary and closed source. Copyright (c) 2026 SupaFile. All rights reserved. See [LICENSE](LICENSE) for the full terms.
