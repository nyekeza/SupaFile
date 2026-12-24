# SupaFile

**Every file on your phone. On every screen in the room.**

SupaFile is a free Android app that finds, opens, tidies and shares the files on your phone — all in one place.

It replaces the pile of separate apps people install to deal with files: a file browser, a photo and video viewer, a document reader, a way to open ZIP files, a tool to free up space, and a way to send big files to a laptop or another phone. No account, no sign-up, and nothing sent to a cloud.

**New here? [Download it and try it](https://github.com/nyekeza/SupaFile/releases/latest)** — it takes a minute.

[![Android CI](https://github.com/nyekeza/SupaFile/actions/workflows/ci.yml/badge.svg?branch=master)](https://github.com/nyekeza/SupaFile/actions/workflows/ci.yml)
[![Latest release](https://img.shields.io/github/v/release/nyekeza/SupaFile?color=3DDC84&label=release)](https://github.com/nyekeza/SupaFile/releases/latest)
[![Android](https://img.shields.io/badge/Android-10%2B-3DDC84?logo=android&logoColor=white)](#download)
[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)
[![Stars](https://img.shields.io/github/stars/nyekeza/SupaFile?color=yellow)](https://github.com/nyekeza/SupaFile/stargazers)

**[Download the latest release](https://github.com/nyekeza/SupaFile/releases/latest)** · [All releases](https://github.com/nyekeza/SupaFile/releases) · [What's new](CHANGELOG.md)

## 📱 Screenshots

|                                                                                                           |                                                                                      |                                                                                           |
| :-------------------------------------------------------------------------------------------------------: | :----------------------------------------------------------------------------------: | :---------------------------------------------------------------------------------------: |
|               <img src="docs/screenshots/Home.jpg" width="240" alt="SupaFile home screen">                | <img src="docs/screenshots/Browse.jpg" width="240" alt="Browsing files in SupaFile"> |   <img src="docs/screenshots/Search.jpg" width="240" alt="Searching files in SupaFile">   |
|             <img src="docs/screenshots/Justarrived.jpg" width="240" alt="Just-arrived files">             |   <img src="docs/screenshots/Sidepanel.jpg" width="240" alt="SupaFile side panel">   | <img src="docs/screenshots/Supabeam.jpg" width="240" alt="Sharing storage with SupaBeam"> |
| <img src="docs/screenshots/SupaAnalyzer.jpg" width="240" alt="Storage analyzer showing where space went"> |                                                                                      |                                                                                           |

## ⬇️ Download

1. Open the [latest release](https://github.com/nyekeza/SupaFile/releases/latest).
2. Under **Assets**, tap the APK that ends in **`arm64-v8a`**. That is the right one for almost every phone made since about 2016. If your phone is older, use the **`armeabi-v7a`** file instead.
3. When Android says it is not sure about installing apps from this source, allow it — that prompt is normal for any app downloaded outside a store.
4. Open SupaFile and allow access to your files when asked.

Not sure which file? Install the `arm64-v8a` one first. If it is the wrong version for your phone, Android simply refuses to install it — nothing breaks, and you can go back and try the other one.

SupaFile works on Android 10 and newer.

### Is the download safe to install?

Every release includes a `SHA256SUMS.txt` file so you can check your download is
intact and unmodified. To verify, put it in the same folder as the APK and run:

```sh
sha256sum -c SHA256SUMS.txt
```

The APK is signed with the project's release key, so updates come only from this
repository — a build signed with another key cannot install over it. Each
release also carries a machine-readable proof linking the APK to the build that
produced it, which advanced users can verify with GitHub's attestation tooling.

Only ARM phones are supported, which covers every ordinary Android phone. x86
tablets and emulators are not supported.

## ✨ What it does

### 📡 SupaBeam — your files, on any device in the room

Your phone already holds your files. SupaBeam lets a laptop, tablet or another phone open them in its normal web browser — no cable, no router, no internet connection, and nothing to install on the other device.

- **Scan the QR code and you are in.** SupaBeam shows its own simple web page, with upload and download built in.
- **Share only what you choose** — a single file, one folder, or your whole storage.
- **Works over the phone's own Wi-Fi**, with a USB cable as a backup.
- **Phone to phone at full speed.** Two phones running SupaFile find each other by themselves and transfer at once.
- **Nothing leaves the room.** No cloud account, no server in the middle, no data plan.

### 📦 Install apps and app bundles

- One-tap install for `.apk` files, plus bundles like `.xapk`, `.apks` and `.apkm`.
- Extra app data files are copied for you automatically.
- Save the apps already on your phone as bundles you can share.

### 🔒 SupaVault — a locked room inside your phone

- Files are scrambled with strong encryption and a key held in your phone's secure hardware.
- Unlock with your fingerprint, face or phone PIN. Even the thumbnails stay private.
- Photos and videos play straight from the vault, so unlocked copies never sit on your phone.
- Move the whole vault to a new phone with a password-protected backup file.

### 📄 Read, scan and edit documents

- Read PDFs, including scanned ones thanks to built-in text recognition.
- Tidy up a photo of a page, straighten it and brighten it into a clean scan, then save it as a PDF — or as a plain JPG.
- Sign a PDF, combine several into one, or take single pages out.
- Open Word, Excel and PowerPoint files, ebooks, Markdown, CSV and code files.
- Give a badly-named file a sensible name in one tap, taken from its contents.

### 🔍 Find anything — by name or by what is inside it

- One search box looks at both file names and the words inside your documents.
- All searching happens on your phone, so it works offline and nothing is uploaded.
- Search remembers what you looked for: recent searches appear as chips above the type filters, and a toggle in Settings turns the history off.

### 🧹 Free up space

- See where your storage went, by type of file, by folder, and the biggest offenders.
- Find real duplicates — files with identical contents, not just similar sizes.
- Clear leftovers from apps you have uninstalled, and other safe junk.

### 🗜️ Open archives without another app

- Open and extract `.zip`, `.tar.*`, `.7z`, `.rar`, `.xz`, `.zst` and `.iso`.
- Password-protected archives work too, including WinZip AES.
- Create `.zip` archives protected with a password.

### ☁️ Connect to your own servers

- Add WebDAV, FTP and secure variants, and browse them right next to your phone's storage.
- Your logins are kept in the phone's secure storage.

### ⚡ Everyday things that just work

- **A Home screen that knows your files** — a "Just Arrived" stream of everything new (WhatsApp, downloads, SupaBeam), Quick Access to starred files, Recently Opened cards, and folders you pin to the top.
- **Rename a hundred files at once** — number them in order, or find and replace text, safely.
- **Attach files from any app** — SupaFile appears in the standard Android file picker.
- **See what a file really is** — camera details, audio and video quality, app version, archive contents and checksums, all in one place.
- **Trash instead of regret** — deleted files are kept for 30 days and come back with one tap.
- **Continue where you left off** — reading positions, playback and scrolling are remembered for each file.
- **Drop Basket** — collect files from different folders, then share, lock or zip them all at once.
- **Media player** with speed control, folder playlists and background playback.
- **Fits into Android** — send files to SupaFile, or lock them into SupaVault, from other apps.
- **Home-screen widgets** — a storage card showing free space, and a SupaBeam card that starts a send or receive in one tap. Launcher long-press shortcuts jump straight to SupaBeam or Duplicate Finder.

## ⚠️ Good to know

- SupaBeam's web page is served without encryption over your local network. Use it on a network you trust, such as your own home Wi-Fi.
- Document text recognition works entirely on your phone, with no internet and no Google Play Services needed. It works on Huawei and other phones without Google apps.

## 🐞 Found a problem?

Open an [issue](https://github.com/nyekeza/SupaFile/issues) and tell us the app version (it is at the bottom of **Settings**), your phone model, your Android version, and what you did just before it went wrong. If you think you have found a security flaw, please follow [SECURITY.md](SECURITY.md) instead of posting it publicly.

## 🛠️ Building it yourself

SupaFile is open source. If you want to build it, test it or cut a release, start with [docs/DEVELOPING.md](docs/DEVELOPING.md). [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) walks through the source tree, and [CHANGELOG.md](CHANGELOG.md) lists what changed in each version.

Code contributions are welcome. Please read [CONTRIBUTING.md](CONTRIBUTING.md) before opening a pull request; by submitting code you agree to the [CLA](CLA.md).

## 💚 Support SupaFile

SupaFile is made by independent developers, with no ads and nothing locked behind a payment — every feature is in the build published here. If it is useful to you and you would like to help it continue:

- **GitHub Sponsors** — [github.com/sponsors/nyekeza](https://github.com/sponsors/nyekeza)
- **Other ways to give** — see [.github/FUNDING.yml](.github/FUNDING.yml)
- **An app store version** is planned for people who prefer to install from a store. It will have the same features as the build here.

## 📜 License

SupaFile is free software under the **GNU General Public License v3** (`GPL-3.0-only`). In plain terms: you can use it and share it freely, and anyone who releases a modified version must also release its source. See [LICENSE](LICENSE) for the full terms.

Copyright © 2026 SupaFile. SupaFile and the SupaFile logo are project marks.

SupaFile is provided "as is", without warranty of any kind, to the extent permitted by applicable law.

For commercial licensing enquiries, contact the maintainer through GitHub.

**Third-party notice:** text recognition uses Google's ML Kit, with the model bundled inside the app. All libraries used are licensed under compatible terms.
