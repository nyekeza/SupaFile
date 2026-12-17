# Changelog

All notable changes to SupaFile are recorded here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and the project uses
[semantic versioning](https://semver.org/spec/v2.0.0.html).

## [1.0.0] - 2026-12-17

First release.

### Added

- File browsing with search, sorting, multi-selection, Trash, and archive
  creation and extraction.
- Document, PDF, image, and media viewers, with PDF tools and OCR.
- SupaVault encrypted storage, storage analysis, and installed-app management.
- SupaBeam local file transfer and remote storage connections.
- Android file-picker and Share Sheet integration.
- Signed release pipeline that runs unit tests, builds, signs, verifies, and
  stages a draft GitHub release with the APK, its checksum, and the R8 mapping.

### Known limitations

- The SupaBeam browser portal serves over unencrypted HTTP on the local network.
  Use it only on a trusted network.
- OCR uses Google Play Services and may need an initial model download.

[1.0.0]: https://github.com/nyekeza/SupaFile/releases/tag/v1.0.0
