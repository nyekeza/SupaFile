# Changelog

All notable changes to SupaFile are recorded here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and the project uses
[semantic versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Changed

- The sort button is gone from Trash and Vault. Those screens keep a fixed order,
  so the button only had View Options behind it; they now follow the view settings
  set elsewhere and no longer show a control of their own.

## [1.4.1] - 2026-12-21

### Changed

- Sort is now a per-screen concern instead of one app-wide setting. Browse (and
  an album opened from Categories) keeps the sort you pick there, and Categories
  keeps its own, opening newest-first with date bands. Changing one no longer
  reorders the other.
- Trash and Vault no longer offer a sort control. Trash is always newest-first
  and the Vault is always name order, so their sort button now opens View
  Options directly instead of a sheet whose choices would undo a fixed decision.
- The gallery opened from a category follows the Categories sort rather than the
  Browse sort.

## [1.4.0] - 2026-12-21

### Fixed

- Scanned PDFs could be indexed with no searchable text. The bundled text
  recognition model was created and closed per page, so every page reloaded it
  and the first page of a session timed out. One recognizer is now reused for
  the process, with a longer budget for the first load and a real warm-up.
- Home's relative timestamps disagreed with the rest of the app on the one-day
  case; both now share one formatter.

### Changed

- Sorting is a single app-wide setting instead of per-folder and per-category
  memory, so a change made in any sort sheet applies to Browse, Categories,
  Trash and the Vault. The old per-folder values are cleared once on first
  launch.
- Folder ordering is applied outside the direction flip, so reversing the sort
  never sinks folders below files.
- Sort by Size in Categories ranks folders by their real recursive size.
- View option changes reach Browse and Trash when they are shown again, instead
  of only repainting the screen the sheet was opened from.
- Vault falls back to the same view mode the setting stores, instead of always
  starting as a grid.
- Trash gained a sort and view options button in the top bar.
- Date grouping is its own setting under View Options, offered only in
  Categories, and no longer depends on the global sort default.
- In Categories, a Just Arrived row no longer repeats a relative date beneath a
  section heading that already states the day.

### Removed

- Per-folder and per-category sort memory.
- The sort button on Installed Apps, which now always lists alphabetically.

## [1.3.0] - 2026-12-20

### Changed

- SupaFile is now licensed under the GNU General Public License v3.0
  (`GPL-3.0-only`). Contributions are covered by the project CLA.
- WebDAV over plain HTTP now connects on Android 10+ through a network security
  config; previously the platform's cleartext block rejected `http://` servers.
- WebDAV listings resolve relative and absolute PROPFIND `href` values correctly
  and decode `+` literally in file names instead of turning it into a space.
- FTPS fails the session when the server rejects `AUTH TLS` instead of silently
  continuing in plaintext.
- SupaBeam download progress is now byte-weighted instead of file-counted, so a
  large file moves the bar in proportion to its size. Multi-file downloads
  report total size and end on a "Queued" summary.
- Single-file downloads show a "Sending to browser…" banner with an
  indeterminate bar until the browser takes over, instead of a static bar.

### Added

- The clipboard and Drop Basket Floating Action Buttons are now a single contextual
  "pending items" FAB, so the bottom-right stack stays at two buttons. It shows the
  clipboard icon when only the clipboard has items, the basket icon when only the
  basket does, and a combined icon/badge when both are populated (tap then offers
  one row per source with its own count). Long-press keeps "paste here" for the
  clipboard and starts a SupaBeam send of the batch for the basket. With the FAB
  available on both Home and Browse, the Drop Basket banner card on Home is gone.
- The Drop Basket icon is now a filled Material Symbols shopping basket, replacing
  the old box-with-arrow glyph that read as "archive" or "download".
- OCR now runs on a model bundled inside the APK instead of one downloaded through
  Google Play Services, so recognition works on Huawei, Fire OS and other devices
  without Google apps, with no first-run download and no online round trip.
- Releases now ship per-ABI APKs (`arm64-v8a`, `armeabi-v7a`) instead of
  one universal build. A phone downloads only the native libraries it can run,
  which keeps the download close to its previous size despite the bundled OCR model.
- Search now reminds you what you looked for last: your last five committed search
  terms appear as a "Recent searches" chip row pinned directly above the type
  chips, and disappear the moment you type. Queries are only remembered at a
  deliberate commit (opening a result, pressing the keyboard search key, or
  switching a type chip), so typing a word never leaves its prefixes behind.
  Individual terms can be dropped with a long-press, there is a Clear action, and
  a new "Save search history" switch in Settings turns the whole feature off and
  wipes what was stored.
- Home now shows a "Recently opened" row (up to 12 cards, most recent first)
  with real previews — photo thumbnails, video frames, PDF first pages and audio
  album art — plus a one-tap Clear action. It draws from the existing
  recent-files history, respects hidden/locked-folder settings, and filters to
  the active MIME type in the system file picker.
- Unit tests for WebDAV href resolution and URL path percent-decoding.

### Fixed

- The dependency submission workflow no longer fails when a restored Gradle
  configuration cache makes the build skip, which left no dependency graph to
  submit. The job now runs with `--no-configuration-cache`.

## [1.2.0] - 2026-12-19

### Added

- Home-screen widgets: a storage card showing free space and a SupaBeam card
  that opens send or receive in one tap.
- Launcher shortcuts for SupaBeam and Duplicate Finder.
- A permissions setup page that lists storage, notifications, nearby devices and
  install-unknown-apps, with storage access required before continuing and the
  rest asked for when their feature is first used.

### Changed

- The welcome screen explains that storage access is what lets SupaFile see
  files, and continues only once it is granted.
- Creating a folder on a remote connection now reports why it failed: the name
  already exists, the server refused the write, or the sign-in was rejected.
- Trash is named SupaTrash in its empty-state message.

## [1.1.0] - 2026-12-18

### Added

- Trash details viewer for files without a built-in preview, limited to restore,
  erase and properties.
- Unit tests covering Trash folder merging and restore path rules.

### Changed

- Restoring a deleted folder merges its contents into an existing destination
  instead of replacing files, and never follows symlinks out of either root.
- Material text fields in dialogs now receive the layout parameters
  `LinearLayout` requires, fixing misaligned and collapsed input rows.
- The SupaBeam sheet, radar banner and remote sheet read pending client
  authentication through one shared path.

### Removed

- The "Make it smaller" action, with its `ic_shrink` drawable and
  `dialog_shrink_size` layout.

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
