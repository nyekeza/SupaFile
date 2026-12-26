# Changelog

All notable changes to SupaFile are recorded here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

## [Unreleased]

## [1.5.0] - 2026-12-26

### Changed

- The SupaBeam share sheet got a redesigned connection card: a segmented
  QR Code / Manual switcher, a large centered QR code with a "Scan to Join"
  caption, monospace SSID and password boxes for manual entry, and a status
  pill that follows the other device joining. When SupaBeam is running on an
  existing network instead of its own hotspot, the card shows the address and
  uses "Scan to Open".
- Trash and Vault no longer show a sort button — the top-bar button is gone
  entirely. They always keep a fixed order (newest first in Trash, by name in
  the Vault), so there is no control left that could quietly undo it.

## [1.4.1] - 2026-12-21

### Changed

- Sorting is now remembered separately for Browse and Categories. Categories
  opens newest-first with date bands, and each screen keeps the order you choose
  for it — changing one no longer reorders the other.
- Trash is always newest-first and the Vault is always in name order. Their sort
  button now opens View Options directly instead of offering choices that would
  be undone anyway.
- The gallery opened from a category follows the Categories order rather than
  the Browse order.

## [1.4.0] - 2026-12-21

### Fixed

- Scanned PDFs could end up with no searchable text. The text recognition now
  reuses one recognizer and gives the first page more time, so scans are indexed
  reliably instead of timing out.
- Home's "time ago" labels agreed with the rest of the app only up to a day;
  they now all use the same wording.

### Changed

- Sorting is one consistent app-wide setting: change it anywhere and it applies
  to Browse, Categories, Trash, and the Vault. Old per-folder choices are
  cleared once on the first launch.
- Reversing a sort never drops folders below files.
- In Categories, "by size" ranks folders by their true total size, including
  everything inside them.
- View option changes appear on Browse and Trash right away when you return to
  them, instead of only where you changed them.
- The Vault opens in the view mode you last chose, instead of always starting as
  a grid.
- Trash gained a sort and view options button in the top bar.
- Date grouping is now its own setting under View Options, offered only in
  Categories, and no longer depends on the default sort.
- In Categories, the "Just Arrived" row no longer repeats a date that the
  section heading already shows.

### Removed

- Per-folder and per-category sort memory.
- The sort button on Installed Apps, which now always lists alphabetically.

## [1.3.0] - 2026-12-20

### Changed

- SupaFile is now open source, licensed under the GNU General Public License
  v3.0 (`GPL-3.0-only`). Contributions are covered by the project CLA.
- WebDAV servers over plain HTTP now connect on Android 10 and newer; previously
  the system's security settings quietly refused plain `http://` addresses.
- WebDAV listings now show file names correctly, including names with a `+`,
  and resolve folder addresses properly.
- Secure FTP (FTPS) now stops the connection if the server declines encryption,
  instead of silently continuing without it.
- SupaBeam download progress is now based on file size rather than file count,
  so a large file moves the bar proportionally. Batch downloads show the total
  size and finish with a "Queued" summary.
- Single-file downloads show a "Sending to browser…" banner with an
  indeterminate bar until the browser takes over, instead of a static bar.

### Added

- The clipboard and Drop Basket buttons are now a single contextual "pending
  items" button, so the bottom-right corner stays tidy. It shows the clipboard
  icon when only the clipboard has items, the basket icon when only the basket
  does, and a combined badge when both are in use (tap to choose one). A
  long-press still offers "paste here" for the clipboard and starts a SupaBeam
  send for the basket. With the button available on both Home and Browse, the
  Drop Basket banner card on Home is gone.
- The Drop Basket icon is now a filled shopping basket, replacing the old
  box-with-arrow glyph that read as "archive" or "download".
- Text recognition in documents now runs entirely on your phone using a model
  built into the app — no download, no internet needed, and it works on Huawei,
  Fire OS, and other devices without Google services.
- Releases now ship per-device APKs (for ARM phones) instead of one universal
  build, so your phone downloads only the parts it can run — keeping the
  download close to its previous size despite the bundled recognition model.
- Search remembers what you looked for last: your recent searches appear as
  chips above the type filters and disappear the moment you type. Anything you
  actually searched is remembered; a long-press drops a term, there is a Clear
  action, and a new "Save search history" switch in Settings turns the feature
  off and wipes what was stored.
- Home now shows a "Recently opened" row (up to 12 cards, most recent first)
  with real previews — photo thumbnails, video frames, PDF covers, and audio
  album art — plus a one-tap Clear action. It honours your hidden and
  locked-folder settings.
- More unit tests, covering WebDAV addresses and file-name decoding.

### Fixed

- The automated dependency check no longer fails when a cached build skips a
  step and leaves no report to submit.

## [1.2.0] - 2026-12-19

### Added

- Home-screen widgets: a storage card showing free space, and a SupaBeam card
  that starts a send or receive in one tap.
- Launcher shortcuts for SupaBeam and Duplicate Finder.
- A permissions page that explains what SupaFile needs and why. Storage access
  is required before you continue; everything else (notifications, nearby
  devices, installing apps) is asked for only when you first use that feature.

### Changed

- The welcome screen now explains that storage access is what lets SupaFile see
  your files, and continues only once you grant it.
- Creating a folder on a connected server now explains why it failed: the name
  already exists, the server refused the write, or your sign-in was rejected.
- Trash calls itself SupaTrash in its empty-state message.

## [1.1.0] - 2026-12-18

### Added

- A details view for items in Trash that don't have a built-in preview, limited
  to restore, erase, and properties.
- More unit tests, covering how Trash merges restored folders and handles
  restore paths.

### Changed

- Restoring a deleted folder now merges its contents into an existing folder
  instead of replacing it, and never follows shortcuts out of either location.
- Text fields in dialogs no longer misalign or collapse on some screens.
- The SupaBeam connection sheet, the radar banner, and the remote sheet now all
  agree on pending device approvals.

### Removed

- The "Make it smaller" action.

## [1.0.0] - 2026-12-17

First release.

### Added

- File browsing with search, sorting, multi-selection, Trash, and archive
  creation and extraction.
- Document, PDF, image, and media viewers, with PDF tools and text recognition.
- SupaVault encrypted storage, storage analysis, and installed-app management.
- SupaBeam local file transfer and remote storage connections.
- Android file-picker and Share Sheet integration.
- A release pipeline that tests, signs, verifies, and publishes each version.

### Known limitations

- The SupaBeam browser portal serves over unencrypted HTTP on the local network.
  Use it only on a network you trust.
- Text recognition in this first release used Google Play Services and could
  need an initial model download. (From 1.3.0 the model is built into the app.)

[1.0.0]: https://github.com/nyekeza/SupaFile/releases/tag/v1.0.0
