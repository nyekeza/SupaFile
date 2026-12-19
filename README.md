# SupaFile

**Every file on your phone. On every screen in the room.**

SupaFile replaces the pile of apps you installed to deal with files: **SupaBeam** for sharing your storage with any device in the room, a document studio, **SupaVault** for an encrypted vault, archive tools, a storage analyzer and a split-bundle installer — in one app, with no account and no cloud in the middle.

[![Android CI](https://github.com/nyekeza/SupaFile/actions/workflows/ci.yml/badge.svg?branch=master)](https://github.com/nyekeza/SupaFile/actions/workflows/ci.yml)
[![Latest release](https://img.shields.io/github/v/release/nyekeza/SupaFile?color=3DDC84&label=release)](https://github.com/nyekeza/SupaFile/releases/latest)
[![Android](https://img.shields.io/badge/Android-10%2B-3DDC84?logo=android&logoColor=white)](#download)
[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)
[![Stars](https://img.shields.io/github/stars/nyekeza/SupaFile?color=yellow)](https://github.com/nyekeza/SupaFile/stargazers)

**[Download the latest release](https://github.com/nyekeza/SupaFile/releases/latest)** · [All releases](https://github.com/nyekeza/SupaFile/releases) · [What's new](CHANGELOG.md)

## 📱 Screenshots

| | | |
|:---:|:---:|:---:|
| <img src="docs/screenshots/Supafile_01.jpg" width="240" alt="SupaFile screenshot 1"> | <img src="docs/screenshots/Supafile_02.jpg" width="240" alt="SupaFile screenshot 2"> | <img src="docs/screenshots/Supafile_03.jpg" width="240" alt="SupaFile screenshot 3"> |
| <img src="docs/screenshots/Supafile_04.jpg" width="240" alt="SupaFile screenshot 4"> | <img src="docs/screenshots/Supafile_05.jpg" width="240" alt="SupaFile screenshot 5"> | <img src="docs/screenshots/Supafile_06.jpg" width="240" alt="SupaFile screenshot 6"> |

## ⬇️ Download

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

## ✨ Features

### 📡 SupaBeam — your storage, on any device in the room

Your phone already holds the files. SupaBeam turns it into its own Wi-Fi hotspot and file server, so a PC, Mac, iPad, iPhone or another Android can browse and download your storage in a plain browser — no router, no internet connection, no cable, and nothing to install on the other side.

- **Scan the QR code and you are in.** SupaBeam serves its own web portal, with upload and download built in.
- **Share exactly as much as you want** — a one-off file beam, one scoped folder, or the entire drive.
- **Built on 5 GHz Wi-Fi Direct**, with a LocalOnlyHotspot fallback and support for USB tethering.
- **Phone to phone at full speed.** Two SupaFile devices find each other on their own and transfer in three parallel lanes.
- **Nothing leaves the room.** No cloud account, no server in the middle, no data plan.

### 📦 Install anything, including the bundles other managers refuse

- One-tap install for `.apk`, plus split bundles `.xapk`, `.apks` and `.apkm`.
- OBB expansion files are copied automatically and the right CPU ABI split is chosen for your device.
- Share the apps installed on your phone as ready-to-install bundles.

### 🔒 SupaVault — a locked room inside your phone

- Files are encrypted with AES-256-GCM in chunks, keyed by the hardware-backed Android Keystore.
- Unlock with fingerprint, face or your device PIN; thumbnails stay encrypted too.
- Encrypted media streams straight from the vault without ever landing on disk in the clear.
- Move the whole vault to a new phone with a password-protected `.supavault` backup.

### 📄 A document studio, not just a viewer

- Read PDFs with in-document search, including an OCR fallback for scanned pages.
- Crop a photographed page with a magnifier loupe, whiten it into a clean scan, then save as PDF or JPG.
- Sign a PDF, combine several into one, or pull single pages out.
- Open `.docx`, `.xlsx`, `.pptx`, `.odt`, `.ods`, `.odp`, `.epub`, `.rtf`, legacy Office files, Markdown, CSV and source code.
- Rename cryptic files from their own headings with one-tap name suggestions.

### 🔍 Find anything — by name or by what is inside it

- One search box covers file names and the full text of your documents.
- Indexing runs on the device, so search works offline and nothing is uploaded.

### 🧹 Reclaim your storage

- See where the space went, broken down by category, folder and largest file.
- Find true duplicates with SHA-256 hashing, not just matching sizes.
- Clear leftover folders from uninstalled apps and other safe junk.

### 🗜️ Archives without a second app

- Open and extract `.zip`, `.tar.*`, `.7z`, `.rar`, `.xz`, `.zst` and `.iso`.
- Password-protected archives are handled, including WinZip AES.
- Create `.zip` archives with AES-256 password protection.

### ☁️ Your servers, in your pocket

- Connect WebDAV, WebDAVS, FTP and FTPS shares and browse them next to local storage.
- Credentials stay in the Android Keystore.

### ⚡ Built for everyday use

- **Rename a hundred files at once** — sequential numbering or find-and-replace, with collision-safe two-phase renames.
- **Other apps can see your files** — SupaFile exposes them through the system file picker, so you can attach a file from any app without hunting for it.
- **Know what a file really is** — EXIF camera data, audio and video codecs and bitrates, APK package and SDK details, archive contents and checksums, all in one Properties sheet.
- **Trash instead of regret** — deleted files are kept for 30 days and restore in one tap.
- **Continue where you left off** — reading positions, playback and scroll are remembered per file.
- **Drop Basket** — collect files from different folders or apps, then beam, vault, zip or merge them in one go.
- **Media player** with speed control, folder playlists and background playback.
- **Fits into Android** — file-picker and Share Sheet integration, so files can be sent to SupaFile or locked into SupaVault from other apps.

## ⚠️ Known limitations

- The SupaBeam browser portal serves over unencrypted HTTP on the local network. Use it only on a trusted network.
- OCR uses Google Play Services and may need an initial model download before it works.

## 🐞 Reporting problems

Include the app version from **Settings**, your Android version and device model, and the steps that reproduce the problem. Security issues should go through [SECURITY.md](SECURITY.md), not a public issue.

## 🛠️ For developers

Building, testing and releasing are documented in [docs/DEVELOPING.md](docs/DEVELOPING.md). The source tree is described file by file in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md), and [CHANGELOG.md](CHANGELOG.md) lists what changed in each release.

Contributions are welcome. Read [CONTRIBUTING.md](CONTRIBUTING.md) before opening a pull request; by submitting code you agree to the [CLA](CLA.md), which keeps the project able to offer commercial licenses alongside the free GPL build.

## 💚 Support SupaFile

SupaFile is free and open source for everyone, and every feature is unlocked in the build here. If it earns a place on your phone, you can support its development with a donation — or buy it if you would rather pay for something you use:

- **GitHub Sponsors** — [github.com/sponsors/nyekeza](https://github.com/sponsors/nyekeza)
- **Other donation channels** — Ko-fi and Buy Me a Coffee links can be enabled in [.github/FUNDING.yml](.github/FUNDING.yml)
- **Paid convenience build** — a paid listing (for example on Google Play) is planned; buying it is another way to donate, not a feature unlock.

## 📜 License

SupaFile is free software: you can redistribute it and/or modify it under the terms of the **GNU General Public License, version 3** (`GPL-3.0-only`) as published by the Free Software Foundation. See [LICENSE](LICENSE) for the full terms.

Copyright (c) 2026 SupaFile contributors.

SupaFile is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.

If you distribute a modified build, the GPL requires you to make the modified source available under GPL-3.0 and keep the license notices. The SupaFile name and logo are not covered by the GPL, so forks should use their own name.

For a closed-source or commercial license, contact the maintainer through GitHub.

**Third-party note:** the OCR feature uses Google's ML Kit from Google Play Services, which is proprietary. Distributing an APK that includes it alongside GPL-3.0 source has a compatibility wrinkle; replacing it with an open-source OCR engine is planned. Everything else is built from open-source libraries.
