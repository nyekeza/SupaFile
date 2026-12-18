# SupaFile

SupaFile is an Android file manager with document viewers, encrypted storage, archives and local file transfer. It uses Kotlin, Android Views, XML layouts, SQLite and Material components.

## Features

- File browsing, search, sorting, Trash, archive creation and extraction.
- Document, PDF, image and media viewers; PDF tools and OCR.
- SupaVault encrypted storage, storage analysis and installed-app management.
- SupaBeam local transfers, remote storage connections and Android file-picker integration.

SupaBeam's browser portal uses unencrypted HTTP on the local network. Use a trusted network. OCR uses Google Play Services and may require an initial model download.

## Project structure

```text
SupaFile/
├── .github/
│   ├── CODEOWNERS                 # Review ownership for workflows and build files
│   ├── dependabot.yml             # Weekly Gradle and Actions updates
│   └── workflows/
│       ├── ci.yml                 # Debug build, unit tests, lint, release build
│       ├── release.yml            # Signed, attested APK and published release
│       └── dependency-submission.yml # Dependency graph for Dependabot alerts
├── app/
│   ├── build.gradle.kts           # Android build, dependencies and release settings
│   ├── proguard-rules.pro         # Release shrinking rules
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml # Android components and permissions
│       │   ├── java/com/supafile/app/
│       │   │   ├── engine/         # File, archive, vault, document and network logic
│       │   │   ├── model/          # File and analyzer models
│       │   │   ├── ui/             # Screens, viewers, adapters and controllers
│       │   │   └── util/           # Preferences, permissions, executors and helpers
│       │   └── res/               # Layouts, drawables, strings and themes
│       └── test/                  # JVM unit tests
├── tools/                         # Cleanup utility for obsolete root-level duplicates
├── gradle/                        # Version catalog and Gradle wrapper
├── gradlew / gradlew.bat          # Gradle wrapper launchers
├── build.gradle.kts               # Root plugins and build configuration
├── settings.gradle.kts            # Repositories and modules
├── gradle.properties              # Gradle and Android settings
└── README.md
```

The app module's `app/src/main` directory is the source of truth. Root-level duplicate `.kt` and resource `.xml` files are not used by the Android build.

## File-by-File Reference

### App Entry (`com.supafile.app`)
- **`SupaFileApp.kt`** — `Application` class; applies persisted night mode before first Activity creation, installs crash reporting, and pre-warms the SQLite index and Home snapshot in the background.
- **`MainActivity.kt`** — Single-activity host for browsing, Home, Vault, Trash, Analyzer, Apps, and Settings; also handles incoming Share Sheet (`SupaBeam` / `Lock in SupaVault`) intents and multi-selection state.

### Data Models (`com.supafile.app.model`)
- **`FileItem.kt`** — Core immutable representation of a file or directory on disk, plus `Category`, `SortMode`, and `ViewMode` enums.
- **`FileUtils.kt`** — Pure-Kotlin path, size-formatting, MIME lookup, internal/removable volume discovery, and unique-filename helpers.
- **`SmartModels.kt`** — Data classes for Storage Analyzer results, SHA-256 `DuplicateGroup`s, leftover app directories, and cleanable temp items.

### Engines (`com.supafile.app.engine`)

- **`ArchiveFormat.kt`** — Detects archive formats and maps supported extensions.
- **`BoundedRead.kt`** — Utilities for limiting in-memory reads.
- **`NativeArchiveWriter.kt`** — Creates supported archives using libarchive.
- **`SafeFileReplace.kt`** — Stages file replacement with backup and recovery handling.
- **`SupaBeamLinkPolicy.kt`** — Classifies local network interfaces for SupaBeam.

#### Indexing, File Operations & Productivity
- **`Repo.kt`** — Central facade over `FileIndex`, coordinating incremental directory indexing, category queries, and cache invalidation.
- **`FileIndex.kt`** — SQLite WAL database (`supafile_index.db`) managing the `files` metadata table, SHA-256 hash cache, and `doc_fts` full-text search tables.
- **`Excluder.kt`** — Filters out Android sandbox clutter, hidden cache trees, temp fragments, and biometric-locked folders during scans.
- **`FileOps.kt`** — Local copy, move (with recursive folder merge), soft-delete Trash, restore, Undo log, `.zip` creation, and Android share/open dispatch.
- **`FileTaskService.kt`** — `dataSync` foreground service keeping long copy, move, archive, and remote jobs alive with system progress notifications.
- **`Guards.kt`** — Debounced `FileObserver` directory watcher (`DirWatcher`) so rapid filesystem changes trigger one clean UI refresh.
- **`ReadingHub.kt`** — Persists page/scroll/playback resume positions ("Continue reading"), Quick Access pins, and the 7-day "Just Arrived" incoming feed.
- **`DropBasket.kt`** — Persistent staging shelf for collecting files across different folders or apps before acting on them together.
- **`StorageAnalyzerEngine.kt`** — Computes storage breakdowns, largest files, recursive folder sizes, two-stage (size + SHA-256) duplicates, and safe junk cleanup.
- **`SupaFileDocumentsProvider.kt`** — Android SAF `DocumentsProvider` offering read-only SAF access with path checks and restricted-folder filtering.

#### Document Search, PDF Toolkit & OCR
- **`DocSearch.kt`** — Offline document content search engine coordinating `doc_fts` indexing, instant single-file indexing on save, and snippet generation.
- **`PdfTextExtractor.kt`** — Zero-dependency PDF stream parser supporting Flate compression, PNG predictors, `/ObjStm`, `/ToUnicode` CMaps, and `BT..ET` operators.
- **`PdfOcrEngine.kt`** — On-device ML Kit OCR wrapper (with `ModuleInstall` provisioning for sideloaded APKs) producing normalized `[0..1]` text runs and search highlight boxes.
- **`DocumentTools.kt`** — Creates/combines PDFs with `/DCTDecode` JPEGs and front-loaded `3 Tr` searchable text layers, runs 8-DOF perspective quad warping and auto-edge detection, whitens photographed paper, signs/extracts PDFs, and converts images to `.jpg`.
- **`OfficeDocParser.kt`** — Extracts structured prose, tables, and slides from `.docx`, `.xlsx`, `.pptx`, `.odt`, `.ods`, `.odp`, `.epub`, `.rtf`, legacy binary Office, and plain text.
- **`SmartFileNamer.kt`** — Generates human-readable rename suggestions from document headings/text when renaming cryptic files like `DOC-20261206-WA0019.pdf`.

#### SupaVault & Archives
- **`VaultManager.kt`** — Hardware-backed `AES-256-GCM` chunked file encryption (`SV2` format), virtual Vault folders, encrypted thumbnails, and zero-disk `MediaDataSource` streaming.
- **`VaultBackup.kt`** — Streaming password-based `.supavault` archive exporter and restorer (`PBKDF2-HMAC-SHA256` + `AES-256-GCM`) for moving a Vault to a new phone.
- **`Archives.kt`** — Unified entry point for listing, password-checking, and extracting `.zip`, `.tar.*`, `.7z`, `.rar`, `.xz`, `.zst`, and `.iso` archives with zip-slip protection.
- **`LibArchiveBridge.kt`** — JNI wrapper around `me.zhanghai.android.libarchive` for non-ZIP multi-format archives and compressed streams.
- **`ZipDecrypt.kt`** — Streaming ZIP Central Directory parser and decryptor supporting ZIP64, UTF-8 extra fields, PKWARE ZipCrypto, and WinZip `AE-1`/`AE-2` AES.
- **`ZipEncrypt.kt`** — Streaming WinZip `AE-2` `AES-256` `.zip` writer (`PBKDF2-HMAC-SHA1`, `AES-256-CTR`, 80-bit `HMAC-SHA1`).

#### SupaBeam Local Transfer & Remote Storage
- **`WifiTransferServer.kt`** — Local HTTP/1.1 keep-alive transfer server and session coordinator supporting one-off Beam, scoped folder, and full-drive sharing postures.
- **`SupaBeamHotspot.kt`** — Manages Wi-Fi Direct 5 GHz autonomous group owner (`DIRECT-SupaBeam`), `LocalOnlyHotspot` fallback, and peer link bootstrapping.
- **`SupaBeamRadar.kt`** — Discovers nearby SupaFile devices over Wi-Fi Direct Bonjour (`_supabeam._tcp`) and LAN multicast without internet access.
- **`SupaBeamMdns.kt`** — Lightweight RFC-6762 mDNS responder resolving `supabeam.local` on local Wi-Fi, hotspot, and USB tethering interfaces.
- **`SupaBeamHttpIo.kt`** — Low-allocation HTTP/1.1 request parser, header framer, range-stream helper, and JSON builder.
- **`SupaBeamPortal.kt`** — Self-contained HTML/CSS/JS browser UI served to PCs, Macs, and iPhones for QR-code downloads and uploads.
- **`SupaBeamPull.kt`** — 3-lane parallel persistent HTTP/1.1 client for high-throughput device-to-device SupaFile transfers.
- **`SupaBeamStorage.kt`** — Enforces per-session virtual path jails (`vol0`, `drop`, `scoped`, `sel`), serves thumbnails, and stages incoming uploads safely.
- **`SupaBeamService.kt`** — Foreground service holding Wi-Fi high-performance and multicast locks during active SupaBeam sessions.
- **`RemoteClient.kt`** — Pure-socket WebDAV/WebDAVS and FTP/Explicit FTPS client with Android Keystore credential storage.

### UI & Built-In Viewers (`com.supafile.app.ui`)

- **`MarkdownSections.kt`** — Splits long text and Markdown into bounded display sections.
- **`SelectionActions.kt`** — Configures text-selection actions for protected viewers.
- **`TextPageRanges.kt`** — Computes text preview ranges and page boundaries.

#### Main Shell, Navigation & File Browsing
- **`MainChromeController.kt`** — Manages the top app bar, navigation drawer, floating bottom bar, FAB stack, selection bars, and top notice slot.
- **`MainNavigationController.kt`** — Switches fragments (`HomeFragment` and `BrowseFragment` stay warm via `show`/`hide`) and handles back-stack transitions.
- **`MainDialogs.kt`** — Hosts folder creation, single-file rename (with `SmartFileNamer` chips), `.zip` compression, clipboard queue, and rich file Properties dialogs.
- **`FileActionCoordinator.kt`** — Connects selection/menu actions (copy, move, merge, delete, lock, extract, share) to `FileOps` and `FileTaskService`.
- **`TaskProgressController.kt`** — Drives the non-blocking in-app task progress card and syncs with `FileTaskService`.
- **`HomeFragment.kt`** — Home dashboard showing the 8-category grid (led by `Just Arrived`), Continue Reading, Quick Access, Pinned Folders, and storage summary.
- **`BrowseFragment.kt`** — Core folder, category, and virtual-archive browser with multi-select, drag-range selection, and inline filtering.
- **`BrowseBreadcrumbs.kt`** — Renders the horizontal volume/folder/archive breadcrumb bar with one-tap storage volume switching.
- **`DirSnapshotCache.kt`** — In-memory cache of parsed directory listings for navigation.
- **`FileAdapter.kt`** — `RecyclerView` adapter rendering list and grid file rows with date headers and selection states.
- **`AlbumAdapter.kt`** — Groups the Images category into folder albums while respecting active view/sort options.
- **`ListHost.kt`** — Common interface implemented by file-list fragments so `MainActivity` selection chrome works uniformly everywhere.
- **`BottomChromeAutoHide.kt`** — Smoothly tucks the floating bottom bar and FABs away on downward scroll and restores them on upward scroll.
- **`FastScroller.kt`** — Draggable fast-scroll thumb (`LIST_ACCENT` for file lists, `PAPER_GRIP` for long documents).
- **`WelcomeActivity.kt`** — First-launch welcome screen explaining storage access before opening `MainActivity`.
- **`FilePickerActivity.kt`** — Entry activity answering external Android `ACTION_GET_CONTENT` and `ACTION_PICK` file-picker requests.
- **`SystemPickerController.kt`** — Enforces MIME filtering and packages `content://` result URIs for `FilePickerActivity`.

#### Built-In Viewers & Document Studio
- **`ExternalOpenActivity.kt`** — Isolated-task trampoline for files opened or shared from external apps so pressing Back returns directly to the sender app.
- **`ViewerChrome.kt`** — Shared top bar, find-in-document search bar, page pill, and 3-dot action sheet used across `ImageViewer`, `PdfActivity`, and `TextActivity`.
- **`ImageViewer.kt`** — Full-screen swipeable photo/GIF/SVG viewer with EXIF metadata, rotation, Vault support, and sibling-order matching.
- **`ZoomTouch.kt`** — Custom pinch-to-zoom, double-tap zoom, inertial pan, and ViewPager2 edge-swipe handoff engine.
- **`PdfActivity.kt`** — `PdfRenderer`-backed PDF reader with high-DPI zoom tile re-rendering, in-PDF text search (embedded text + on-demand OCR fallback), long-press text selection, and page memory.
- **`PdfFreeCropDialog.kt`** — Full-screen interactive 4-corner and 4-edge cropper with a 2.5x magnifier loupe, `Auto edges`/`Reset` toggle, live-preview `Clean scan` whitening, and 90° rotation.
- **`PdfSignController.kt`** — In-viewer PDF signature & text/date stamp overlay with quadratic Bezier ink smoothing and saved-signature reuse.
- **`DocumentToolsUi.kt`** — Streamlined Material 3 dialogs and background runners for Save as PDF / Combine PDFs (visual page strip, drag reorder, 1-tap OCR title), Extract Pages, Create archive, and Save as JPG.
- **`TextActivity.kt`** — Reader and plain-text editor for Office documents, spreadsheets, slides, EPUBs, Markdown, CSV/TSV, and source code with instant first-chunk preview.
- **`DocStylizer.kt`** — Formats parsed prose, headings, Markdown, CSV blocks, and syntax-highlighted code spans for `TextActivity`.
- **`OfficeTableRenderer.kt`** — Virtualized single-Canvas spreadsheet/table view that pre-measures layouts off-thread and draws visible cells.
- **`MediaActivity.kt`** — Built-in audio and video player with folder playlist stepping, speed control, background/Vault playback, and resume memory.
- **`QuickView.kt`** — Extracts rich Properties metadata (EXIF camera tags, audio/video codecs & bitrates, APK package/SDK info, archive summaries, checksums).

#### Search, Vault, Analyzer, Apps & Trash
- **`OmniSearch.kt`** — Global search sheet combining instant filename matches with `DocSearch` FTS4 inside-document text snippets.
- **`SearchResults.kt`** — Sectioned adapter rendering filename hits and highlighted content-snippet hits inside `OmniSearch`.
- **`VaultFragment.kt`** — Biometric-gated UI for `SupaVault` supporting virtual subfolders, encrypted previews, and direct viewer launch.
- **`VaultBackupUi.kt`** — Password-creation and restore dialogs for portable `.supavault` backups.
- **`AnalyzerFragment.kt`** — Visual storage analyzer showing category bars, cleanable temp files, large files, folder sizes, SHA-256 duplicates, and leftover app data.
- **`DuplicateAdapter.kt`** — Grouped list adapter for reviewing and smart-selecting duplicate files while keeping originals safe.
- **`AppsFragment.kt`** — Installed apps browser with split-bundle (`.apks`) sharing and SupaBeam send.
- **`ApkInstallController.kt`** — 1-tap installer for standalone `.apk` files and split bundles (`.xapk`, `.apks`, `.apkm`), including automatic OBB copy.
- **`TrashFragment.kt`** — Soft-deleted items screen (30-day `.trashed-*` retention) with restore and permanent delete.
- **`SettingsFragment.kt`** — Theme mode (System / Light / Pitch-Black Dark), Material You toggle, hidden-files preference, locked folders, and Vault setup.

#### SupaBeam, Remote, Archives & Shared Dialogs
- **`WifiTransferSheet.kt`** — Single-screen SupaBeam controller managing Wi-Fi/hotspot permissions, QR display, peer radar, and transfer state.
- **`SupaBeamSheetViews.kt`** — Programmatic view layout for `WifiTransferSheet`.
- **`SupaBeamRemoteSheet.kt`** — Native device-to-device remote file browser when connecting two SupaFile phones over SupaBeam.
- **`SupaBeamRadarBanner.kt`** — Compact status pill shown in `MainActivity` when a nearby SupaBeam peer or active session is running.
- **`RemoteFragment.kt`** — Saved servers list and remote directory browser for WebDAV/WebDAVS and FTP/FTPS shares.
- **`ArchiveBrowserSheet.kt`** — Coordinates archive password prompts, conflict resolution, single-file preview, and extraction tasks.
- **`DropBasketSheet.kt`** — Bottom sheet for inspecting, reordering, beaming, vaulting, zipping, or converting staged Drop Basket items to PDF.
- **`BatchRenameDialog.kt`** — Multi-file rename dialog supporting sequential numbering and find/replace with collision-safe two-phase renames.
- **`DialogCard.kt`** — Shared Material 3 modal card builder (`confirm`, `notice`, `choose`, `input`, `panel`, `busy`, `custom`).
- **`SheetMenu.kt`** — Reusable Material 3 bottom-sheet action menu with section headers.
- **`SheetChrome.kt`** — Builds context-aware file/selection action menus and applies edge-to-edge navigation-bar insets to sheets.
- **`ViewOptionsSheet.kt`** — Sort mode (`Name`, `Size`, `Date`) and view mode (`List`, `Grid`) bottom sheets.
- **`ThumbLoader.kt`** — LIFO-prioritized thumbnail decoder with RAM + disk caching for photos, videos, PDF cover pages, APK icons, and audio art.

### Utilities (`com.supafile.app.util`)
- **`AppExecutors.kt`** — Bounded thread pools (`nav`, `viewer`, `io`, `index`) preventing thread-creation spikes on quad-core devices.
- **`AppPrefs.kt`** — Typed `SharedPreferences` wrapper for UI preferences, pinned folders, sort/view state, and locked paths.
- **`BiometricAuth.kt`** — Framework `BiometricPrompt` wrapper supporting fingerprint, face, and device PIN/pattern fallback without `androidx.biometric`.
- **`BundleInstallReceiver.kt`** — `BroadcastReceiver` handling `PackageInstaller.Session` confirmation prompts and completion callbacks for split APK bundles.
- **`CrashHandler.kt`** — Uncaught exception logger writing plain-text diagnostics to `SupaFile/crashes/SupaFile-Crash-Report.txt`.
- **`ExternalOpen.kt`** — Safely resolves, caches, and sanitizes external `content://` streams shared or opened from other apps.
- **`FileIcons.kt`** — Maps file extensions and well-known folder names (`Download`, `DCIM`, `Documents`, `Android`, etc.) to color-coded vector icons.
- **`Notify.kt`** — Unified top-centered floating pill notification system (`chip_notice.xml`) with optional action buttons (such as `Undo` or `Open`).
- **`PermissionHelper.kt`** — Scoped-storage and `MANAGE_EXTERNAL_STORAGE` permission checks and settings navigation for Android 10–17.
- **`QrBitmap.kt`** — Dependency-free ISO/IEC 18004 QR code bitmap generator for SupaBeam browser URLs and Wi-Fi hotspot credentials.
- **`ThemeHelper.kt`** — Applies Light / Pitch-Black Dark themes, optional Android 12+ Material You dynamic colors, and runtime theme-attribute lookups.

### Resources (`app/src/main/res`)

#### Theme & Values (`values/`, `values-night/`)
- **`colors.xml` & `values-night/colors.xml`** — Royal Indigo + Mint-Emerald default light palette and pitch-black (`#000000`) AMOLED dark palette.
- **`themes.xml` & `values-night/themes.xml`** — Material 3 day/night app themes, cold-start splash attributes, and `Theme.Supafile.Fullscreen` viewer theme.
- **`styles.xml`, `dimens.xml`, `strings.xml`** — Shared button/chip/sheet widget styles, spacing & typography tokens, and all user-facing strings.

#### XML Layouts (`layout/`)
- **Activities**: `activity_main.xml` (drawer + fragment host + selection/bottom chrome), `activity_image_viewer.xml` (shared full-screen shell for `ImageViewer` and `PdfActivity`), `activity_text_viewer.xml` (reader/editor shell), `activity_media.xml` (audio/video player), `activity_welcome.xml` (first-run storage onboarding).
- **Fragments**: `fragment_home.xml` (Home dashboard), `fragment_browse.xml` (breadcrumbs + file list/grid + empty state), `fragment_analyzer.xml` (storage breakdown & cleanup), `fragment_remote.xml` (WebDAV/FTPS browser), `fragment_trash.xml` (Trash list), `fragment_settings.xml` (preferences).
- **Included Bars & Chrome**: `drawer_header.xml` & `include_drawer_nav.xml` (side drawer), `include_selection_top.xml` & `include_selection_bottom.xml` (multi-select bars), `include_task_progress.xml` (in-app background job banner), `include_viewer_bar.xml` (viewer top bar + search strip), `chip_notice.xml` (floating top toast pill).
- **Dialogs**: `dialog_frame.xml` & `dialog_card.xml` (modal card shell), `dialog_name.xml` (rename/new folder), `dialog_batch_rename.xml` (multi-file rename), `dialog_images_to_pdf.xml` (visual Save as PDF preview & horizontal page strip), `dialog_compress.xml` (ZIP & AES-256 password options), `dialog_archive_prompt.xml`, `dialog_archive_password.xml`, & `dialog_extract_conflict.xml` (archive flows), `dialog_clipboard.xml` (staged copy/move queue), `dialog_properties.xml` (file metadata & checksums), `dialog_remote_server.xml` (add/edit WebDAV or FTPS server).
- **Bottom Sheets**: `sheet_omni.xml` (`OmniSearch`), `sheet_menu.xml` (context actions), `sheet_sort.xml` (sort options), `sheet_view_options.xml` (view mode & grid columns).
- **List & Grid Rows**: `item_file.xml` & `item_file_grid.xml` (file/folder rows), `item_date_header.xml` (date group header), `item_category.xml` (Home category card), `item_pinned_folder.xml` (Home pinned chip), `item_album.xml` (photo album tile), `item_search_header.xml` & `item_search_row.xml` (`OmniSearch` hits), `item_analyzer_row.xml` & `item_duplicate.xml` (Storage Analyzer & duplicate rows), `item_remote_row.xml` (remote server/file row), `item_menu_row.xml` (sheet menu row), `item_chrome_chip.xml` & `item_chrome_chip_danger.xml` (selection action pills).

#### Icons, Configs & State Lists (`drawable/`, `mipmap-anydpi-v26/`, `xml/`, `menu/`, `color/`)
- **`mipmap-anydpi-v26/ic_launcher.xml` & `ic_launcher_round.xml`** — Adaptive launcher icon definitions backed by `ic_launcher_background.xml`, `ic_launcher_foreground.xml`, and `ic_launcher_monochrome.xml`.
- **`drawable/`** — `ic_splash_logo.xml` & `ic_supafile_logo.xml` (brand marks), `ic_file_*.xml` (filetype badges), `ic_dir_*.xml` (folder badges), `ic_*.xml` (action/navigation icons), and `bg_*.xml` (rounded cards, pills, and scrims).
- **`xml/file_paths.xml`** — `FileProvider` path roots for secure external `content://` sharing.
- **`xml/shortcuts.xml`** — Static launcher long-press shortcuts.
- **`xml/backup_rules.xml` & `xml/data_extraction_rules.xml`** — Cloud/device-transfer rules excluding Vault keys and encrypted Vault blobs.
- **`menu/drawer_menu.xml` & `color/*.xml`** — Navigation drawer items and checked/unchecked icon & text tint selectors.

### Complete resource file inventory

Paths below are relative to `app/src/main/res/`.

#### `color/`

- `drawer_item_fill.xml` — Color state list: drawer item fill.
- `drawer_item_icon.xml` — Color state list: drawer item icon.
- `drawer_item_text.xml` — Color state list: drawer item text.
- `tab_icon.xml` — Color state list: tab icon.
- `tab_label.xml` — Color state list: tab label.

#### `drawable/`

- `bg_analyzer_pill.xml` — Drawable background: analyzer pill.
- `bg_badge.xml` — Drawable background: badge.
- `bg_brand_badge.xml` — Drawable background: brand badge.
- `bg_clipboard_badge.xml` — Drawable background: clipboard badge.
- `bg_dialog_header_badge.xml` — Drawable background: dialog header badge.
- `bg_dialog_header_badge_danger.xml` — Drawable background: dialog header badge danger.
- `bg_dialog_inner_box.xml` — Drawable background: dialog inner box.
- `bg_folder_corner_pill.xml` — Drawable background: folder corner pill.
- `bg_folder_corner_pill_sm.xml` — Drawable background: folder corner pill sm.
- `bg_media_scrim.xml` — Drawable background: media scrim.
- `bg_row.xml` — Drawable background: row.
- `bg_search_field.xml` — Drawable background: search field.
- `bg_selected.xml` — Drawable background: selected.
- `bg_settings_group_bottom.xml` — Drawable background: settings group bottom.
- `bg_settings_group_top.xml` — Drawable background: settings group top.
- `bg_sheet_circle.xml` — Drawable background: sheet circle.
- `bg_sheet_handle.xml` — Drawable background: sheet handle.
- `bg_storage_bar.xml` — Drawable background: storage bar.
- `bg_tab_pill.xml` — Drawable background: tab pill.
- `bg_welcome_hero.xml` — Drawable background: welcome hero.
- `ic_add.xml` — Vector icon: add.
- `ic_analyzer.xml` — Vector icon: analyzer.
- `ic_apps.xml` — Vector icon: apps.
- `ic_archive.xml` — Vector icon: archive.
- `ic_audio.xml` — Vector icon: audio.
- `ic_back.xml` — Vector icon: back.
- `ic_basket.xml` — Vector icon: basket.
- `ic_cat_just_arrived.xml` — Vector icon: cat just arrived.
- `ic_check.xml` — Vector icon: check.
- `ic_chevron_right.xml` — Vector icon: chevron right.
- `ic_clock.xml` — Vector icon: clock.
- `ic_close.xml` — Vector icon: close.
- `ic_cloud.xml` — Vector icon: cloud.
- `ic_copy.xml` — Vector icon: copy.
- `ic_crop.xml` — Vector icon: crop.
- `ic_cut.xml` — Vector icon: cut.
- `ic_delete.xml` — Vector icon: delete.
- `ic_dir_android.xml` — Vector icon: dir android.
- `ic_dir_archive.xml` — Vector icon: dir archive.
- `ic_dir_audio.xml` — Vector icon: dir audio.
- `ic_dir_code.xml` — Vector icon: dir code.
- `ic_dir_docs.xml` — Vector icon: dir docs.
- `ic_dir_download.xml` — Vector icon: dir download.
- `ic_dir_folder_yellow.xml` — Vector icon: dir folder yellow.
- `ic_dir_images.xml` — Vector icon: dir images.
- `ic_dir_video.xml` — Vector icon: dir video.
- `ic_doc.xml` — Vector icon: doc.
- `ic_down.xml` — Vector icon: down.
- `ic_download.xml` — Vector icon: download.
- `ic_edit.xml` — Vector icon: edit.
- `ic_erase.xml` — Vector icon: erase.
- `ic_extract.xml` — Vector icon: extract.
- `ic_file_apk.xml` — Vector icon: file apk.
- `ic_file_audio.xml` — Vector icon: file audio.
- `ic_file_console.xml` — Vector icon: file console.
- `ic_file_css.xml` — Vector icon: file css.
- `ic_file_database.xml` — Vector icon: file database.
- `ic_file_default.xml` — Vector icon: file default.
- `ic_file_email.xml` — Vector icon: file email.
- `ic_file_exe.xml` — Vector icon: file exe.
- `ic_file_font.xml` — Vector icon: file font.
- `ic_file_git.xml` — Vector icon: file git.
- `ic_file_html.xml` — Vector icon: file html.
- `ic_file_image.xml` — Vector icon: file image.
- `ic_file_js.xml` — Vector icon: file js.
- `ic_file_json.xml` — Vector icon: file json.
- `ic_file_key.xml` — Vector icon: file key.
- `ic_file_kotlin.xml` — Vector icon: file kotlin.
- `ic_file_license.xml` — Vector icon: file license.
- `ic_file_lock.xml` — Vector icon: file lock.
- `ic_file_log.xml` — Vector icon: file log.
- `ic_file_markdown.xml` — Vector icon: file markdown.
- `ic_file_pdf.xml` — Vector icon: file pdf.
- `ic_file_python.xml` — Vector icon: file python.
- `ic_file_readme.xml` — Vector icon: file readme.
- `ic_file_slides.xml` — Vector icon: file slides.
- `ic_file_svg.xml` — Vector icon: file svg.
- `ic_file_table.xml` — Vector icon: file table.
- `ic_file_text.xml` — Vector icon: file text.
- `ic_file_video.xml` — Vector icon: file video.
- `ic_file_word.xml` — Vector icon: file word.
- `ic_file_xml.xml` — Vector icon: file xml.
- `ic_file_yaml.xml` — Vector icon: file yaml.
- `ic_file_zip.xml` — Vector icon: file zip.
- `ic_folder.xml` — Vector icon: folder.
- `ic_folder_new.xml` — Vector icon: folder new.
- `ic_forward.xml` — Vector icon: forward.
- `ic_grid.xml` — Vector icon: grid.
- `ic_home.xml` — Vector icon: home.
- `ic_image.xml` — Vector icon: image.
- `ic_info.xml` — Vector icon: info.
- `ic_launcher_background.xml` — Vector icon: launcher background.
- `ic_launcher_foreground.xml` — Vector icon: launcher foreground.
- `ic_launcher_monochrome.xml` — Vector icon: launcher monochrome.
- `ic_list.xml` — Vector icon: list.
- `ic_lock.xml` — Vector icon: lock.
- `ic_menu.xml` — Vector icon: menu.
- `ic_more.xml` — Vector icon: more.
- `ic_open.xml` — Vector icon: open.
- `ic_paste.xml` — Vector icon: paste.
- `ic_pause.xml` — Vector icon: pause.
- `ic_pin.xml` — Vector icon: pin.
- `ic_pin_off.xml` — Vector icon: pin off.
- `ic_play.xml` — Vector icon: play.
- `ic_refresh.xml` — Vector icon: refresh.
- `ic_replay.xml` — Vector icon: replay.
- `ic_rotate.xml` — Vector icon: rotate.
- `ic_search.xml` — Vector icon: search.
- `ic_select_all.xml` — Vector icon: select all.
- `ic_select_similar.xml` — Vector icon: select similar.
- `ic_settings.xml` — Vector icon: settings.
- `ic_share.xml` — Vector icon: share.
- `ic_shield.xml` — Vector icon: shield.
- `ic_skip_next.xml` — Vector icon: skip next.
- `ic_skip_prev.xml` — Vector icon: skip prev.
- `ic_sort.xml` — Vector icon: sort.
- `ic_splash_logo.xml` — Vector icon: splash logo.
- `ic_star.xml` — Vector icon: star.
- `ic_star_outline.xml` — Vector icon: star outline.
- `ic_supabeam.xml` — Vector icon: supabeam.
- `ic_supafile_logo.xml` — Vector icon: supafile logo.
- `ic_trash.xml` — Vector icon: trash.
- `ic_up.xml` — Vector icon: up.
- `ic_usb.xml` — Vector icon: usb.
- `ic_vault_restore.xml` — Vector icon: vault restore.
- `ic_visibility.xml` — Vector icon: visibility.
- `ic_visibility_off.xml` — Vector icon: visibility off.

#### `layout/`

- `activity_image_viewer.xml` — Layout: activity image viewer.
- `activity_main.xml` — Layout: activity main.
- `activity_media.xml` — Layout: activity media.
- `activity_text_viewer.xml` — Layout: activity text viewer.
- `activity_welcome.xml` — Layout: activity welcome.
- `chip_notice.xml` — Layout: chip notice.
- `dialog_archive_password.xml` — Layout: dialog archive password.
- `dialog_archive_prompt.xml` — Layout: dialog archive prompt.
- `dialog_batch_rename.xml` — Layout: dialog batch rename.
- `dialog_card.xml` — Layout: dialog card.
- `dialog_clipboard.xml` — Layout: dialog clipboard.
- `dialog_compress.xml` — Layout: dialog compress.
- `dialog_extract_conflict.xml` — Layout: dialog extract conflict.
- `dialog_frame.xml` — Layout: dialog frame.
- `dialog_images_to_pdf.xml` — Layout: dialog images to pdf.
- `dialog_name.xml` — Layout: dialog name.
- `dialog_properties.xml` — Layout: dialog properties.
- `dialog_remote_server.xml` — Layout: dialog remote server.
- `drawer_header.xml` — Layout: drawer header.
- `fragment_analyzer.xml` — Layout: fragment analyzer.
- `fragment_browse.xml` — Layout: fragment browse.
- `fragment_home.xml` — Layout: fragment home.
- `fragment_remote.xml` — Layout: fragment remote.
- `fragment_settings.xml` — Layout: fragment settings.
- `fragment_trash.xml` — Layout: fragment trash.
- `include_drawer_nav.xml` — Layout: include drawer nav.
- `include_selection_bottom.xml` — Layout: include selection bottom.
- `include_selection_top.xml` — Layout: include selection top.
- `include_task_progress.xml` — Layout: include task progress.
- `include_viewer_bar.xml` — Layout: include viewer bar.
- `item_album.xml` — Layout: item album.
- `item_analyzer_row.xml` — Layout: item analyzer row.
- `item_category.xml` — Layout: item category.
- `item_chrome_chip.xml` — Layout: item chrome chip.
- `item_chrome_chip_danger.xml` — Layout: item chrome chip danger.
- `item_date_header.xml` — Layout: item date header.
- `item_duplicate.xml` — Layout: item duplicate.
- `item_file.xml` — Layout: item file.
- `item_file_grid.xml` — Layout: item file grid.
- `item_menu_row.xml` — Layout: item menu row.
- `item_pinned_folder.xml` — Layout: item pinned folder.
- `item_remote_row.xml` — Layout: item remote row.
- `item_search_header.xml` — Layout: item search header.
- `item_search_row.xml` — Layout: item search row.
- `sheet_menu.xml` — Layout: sheet menu.
- `sheet_omni.xml` — Layout: sheet omni.
- `sheet_sort.xml` — Layout: sheet sort.
- `sheet_view_options.xml` — Layout: sheet view options.

#### `menu/`

- `drawer_menu.xml` — Menu resource: drawer menu.

#### `mipmap-anydpi-v26/`

- `ic_launcher.xml` — Adaptive launcher icon: ic launcher.
- `ic_launcher_round.xml` — Adaptive launcher icon: ic launcher round.

#### `values/`

- `colors.xml` — Resource values: colors.
- `dimens.xml` — Resource values: dimens.
- `strings.xml` — Resource values: strings.
- `styles.xml` — Resource values: styles.
- `themes.xml` — Resource values: themes.

#### `values-night/`

- `colors.xml` — Resource values: colors.
- `themes.xml` — Resource values: themes.

#### `xml/`

- `backup_rules.xml` — Android configuration: backup rules.
- `data_extraction_rules.xml` — Android configuration: data extraction rules.
- `file_paths.xml` — Android configuration: file paths.
- `shortcuts.xml` — Android configuration: shortcuts.

### Unit Tests (`app/src/test/java/com/supafile/app`)
- **`engine/ArchiveFormatTest.kt`** — Tests archive format detection.
- **`engine/BoundedReadTest.kt`** — Tests bounded input reads.
- **`engine/SafeFileReplaceTest.kt`** — Exercises staged replacement and failure recovery.
- **`engine/SupaBeamLinkPolicyTest.kt`** — Tests local network interface classification.
- **`ui/DocStylizerPerformanceTest.kt`** — Tests text styling complexity safeguards.
- **`ui/MarkdownSectionsTest.kt`** — Tests long-text and Markdown section splitting.
- **`ui/TextPageRangesTest.kt`** — Tests text preview ranges.
- **`ui/TrashSortTest.kt`** — Tests Trash sorting.
- **`engine/ArchivesAndZipDecryptTest.kt`** — Tests ZIP Central Directory parsing, ZipCrypto, and WinZip AES encryption/decryption round-trips.
- **`engine/DocumentToolsAndNamerTest.kt`** — Verifies PDF 1.4 `/DCTDecode` xref byte offsets, page boxes, format eligibility, and `SmartFileNamer` title extraction.
- **`engine/PdfSearchAndFreeCropTest.kt`** — Tests front-loaded `3 Tr` searchable PDF text layers with `PdfTextExtractor`, OCR match boxes, 4-corner perspective homography warping, auto-edge detection, and `TextInputLayout` `LayoutParams` safety.
- **`engine/VaultBackupAndPdfToolsTest.kt`** — Tests `.supavault` PBKDF2/AES-GCM round-trips, wrong-password rejection, Clean Scan whitening, and page-range parsing.
- **`engine/DocumentsProviderSecurityTest.kt`** — Verifies canonical path-boundary and traversal checks in `SupaFileDocumentsProvider`.
- **`engine/SafPickerConsistencyTest.kt`** — Tests SAF MIME-type matching and picker URI handling.
- **`engine/ImageZoomMathTest.kt`** — Tests zoom clamping, double-tap target scales, and pan bounds in `ZoomTouch`.
- **`engine/ProductivityAndAlbumOrderTest.kt`** — Tests `ReadingHub` incoming source labels, relative timestamps, and album-to-viewer photo ordering.
- **`engine/RemotePathNormalizationTest.kt`** — Tests WebDAV/FTP path normalization and traversal guards.
- **`engine/Tier3FeaturesTest.kt`** — Tests duplicate grouping, batch rename collision hops, and Drop Basket state transitions.
- **`model/FileUtilsAndSanitizeTest.kt`** — Tests filename sanitization, extension parsing, and size formatting.
- **`util/TaskScopeTest.kt`** — Tests background task cancellation and progress propagation.
- **`util/ThemeAndLauncherIconTest.kt`** — Verifies light/dark theme tokens, launcher XML integrity, and Android adaptive icon safe-zone bounds.

---

## Build & test

Requirements: JDK 17, Android SDK platform 37.2 and build tools 36.0.0. Gradle 9.6.1 is downloaded by the wrapper. Minimum Android version: 10 (API 29).

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
./gradlew :app:assembleRelease
```

The local release APK is unsigned unless `release.properties` supplies `storeFile`, `storePassword`, `keyAlias` and `keyPassword`. Release builds enable R8 and resource shrinking. Test the installed release before distribution.

## Continuous integration

`ci.yml` runs on every push to `master`, on every pull request, on demand, and weekly on Monday at 06:00 UTC so dependency rot surfaces without a commit. It builds the debug app, runs the unit tests and Android lint, then builds the release variant so R8 and resource shrinking break on a pull request rather than on a release tag. Test and lint reports are uploaded as artifacts and kept for 14 days.

Every action in both workflows is pinned to a commit SHA with the version in a trailing comment, so a moved tag cannot change what runs. `gradle/actions/wrapper-validation` checks the committed `gradle-wrapper.jar` against Gradle's published checksums on every CI run.

`dependency-submission.yml` submits the Gradle dependency graph on each push to `master`, which is what populates the dependency graph view and lets Dependabot raise alerts for vulnerable transitive dependencies. `.github/dependabot.yml` opens weekly grouped pull requests for Gradle dependencies, Gradle plugins and the pinned workflow actions.

`master` is protected: the `build` check must pass, force pushes and branch deletions are blocked, and conversations must be resolved before merging. Squash merging is the only enabled strategy and branches are deleted on merge.

## GitHub Actions release

1. Add repository secrets under **Settings → Secrets and variables → Actions**. The names must match exactly, because the workflow reads them under these names:
   - `KEYSTORE_BASE64` — base64-encoded signing keystore (`base64 -w 0 release.keystore` on Linux). The decoded file must be PKCS12 or JKS.
   - `KEYSTORE_PASSWORD` — keystore password.
   - `KEY_ALIAS` — signing key alias.
   - `KEY_PASSWORD` — key password.
2. Update `versionCode` and `versionName` in `app/build.gradle.kts`; increment `versionCode` for each update.
3. Run **Signed Android release** manually for an APK artifact, or push a matching tag such as `v1.1.0` to publish a GitHub release.

A tag push publishes the release directly: the workflow attaches the APK and checksum and publishes it, so there is no draft to review and nothing to publish by hand. If a release for that tag already exists, the workflow replaces its assets in place instead of creating a second release.

The tag must match `versionName`: `versionName = "1.1"` accepts the tag `v1.1` or `v1.1.0`, and any other tag fails the run before the build starts. Without that check a stray tag would label an APK with a version it does not contain.

Publishing runs in the `release` environment, which holds the signing secrets and requires a reviewer. A tag push therefore queues the job for approval instead of signing immediately. Attach the four secrets to that environment rather than to the repository, or the job will not see them.

Each release APK is also attested: the workflow records a signed build-provenance statement linking the APK digest to the commit and workflow run. Verify a download with:

```sh
gh attestation verify SupaFile-v1.1.0.apk --repo nyekeza/SupaFile
```

The APK asset is named after the release version, so a tag `v1.2.0` uploads `SupaFile-v1.2.0.apk`. A manual **Signed Android release** run that is not on a tag takes the version from `versionName`, so `versionName = "1.2"` uploads `SupaFile-v1.2.apk`. `SHA256SUMS.txt` names the same file, so `sha256sum -c SHA256SUMS.txt` keeps working. Refer to the versioned name in release notes rather than the older `SupaFile-release.apk`.

The workflow runs unit tests, builds, signs and verifies the release APK, and uploads the APK, checksum and R8 mapping. Retain each mapping separately for crash analysis; workflow artifacts expire. The published release contains the APK and checksum.

Back up the signing key and passwords securely. Updates must use the same signing key; never commit signing material. Builds and release behavior should be verified on a device.
