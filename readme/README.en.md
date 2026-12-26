<h1 align="center">S Picture</h1>

<p align="center"><a href="../README.md">简体中文</a> · <b>English</b></p>

<p align="center">
  <b>Browse photos from your phone and home NAS in one gallery</b><br>
  Local photos and videos · Direct NAS access · Automatic backups · Encrypted albums
</p>

<p align="center">
  <a href="https://github.com/LinnBenson/S-Picture/releases/latest"><img src="https://img.shields.io/github/v/release/LinnBenson/S-Picture?label=release&color=23527c" alt="Latest release" /></a>
  <a href="https://github.com/LinnBenson/S-Picture/releases/latest"><img src="https://img.shields.io/badge/Android-11%2B%20(arm64)-3ddc84?logo=android&logoColor=white" alt="Android 11+" /></a>
  <a href="../LICENSE"><img src="https://img.shields.io/badge/License-Apache%202.0-blue.svg" alt="Apache 2.0" /></a>
</p>

<p align="center">
  <img src="01-waterfall-light.png" width="23%" alt="Waterfall view with original aspect ratios" />&nbsp;
  <img src="02-albums-nas.png" width="23%" alt="Local and network albums" />&nbsp;
  <img src="03-timeline-dark.png" width="23%" alt="Timeline in dark mode" />&nbsp;
  <img src="04-backup-settings.png" width="23%" alt="Automatic album backup" />
</p>

---

**S Picture** is an Android gallery for photos and videos on your phone and your home NAS. It has no ads or activity tracking, and you don’t need to install any extra software on your server.

## Features

### 🖼️ Browse photos in their original proportions

- **Waterfall and timeline views.** Portraits, landscapes and panoramas keep their original aspect ratios in Waterfall view. Switch to the timeline to browse by year, month or day.
- **Full-screen browsing.** Pinch to change the number of columns or drag the slider on the right to jump to a date. Enable **Full-screen waterfall view** to hide the top and bottom bars as you scroll up.

### ☁️ Connect directly to your NAS

- **Keep your folder structure.** Browse photos and videos on your NAS or personal server over **SMB**, **WebDAV** or **SFTP**.
- **Connect at home or away.** Save multiple addresses for the same album, such as a local address and a remote one. S Picture picks the first one it can reach when you open the album.
- **Share a connection.** Long-press a network album to create a QR code, then scan it on another device. The code includes any saved password, so only show it to people you trust.

### 🔄 Back up albums and free up space

- **Automatic backups.** Choose a network album as the destination and select the local albums to back up. Backups run in the background over Wi-Fi by default. Use two-way sync to bring photos and videos to a new phone.
- **Free up space.** S Picture checks each file against the server copy before removing the local original. You can restore files later if the app still has the records and the server copies are unchanged.

### 🔒 Keep private photos private

- **Hide or lock albums.** Long-press an album to hide it or protect it with fingerprint or face recognition.
- **Encrypted albums.** Move private photos and videos into a separate encrypted album. Set a dedicated password for encrypted backups on your server and sync across devices.
- **Temporary access.** Choose **Allow access for 1 minute** to share an encrypted photo. Other apps can read the temporary, unencrypted copy. S Picture schedules it for deletion after a minute.

### 🎞️ Edit photos and play videos

- **Photo editor.** Crop, rotate, correct perspective or brush over part of a photo to blur it.
- **Image formats.** View Live Photos, Motion Photos, HDR photos, TIFF, JPEG XL, animated AVIF and APNG. Preview CR3 raw files and PSD documents.
- **Video playback.** Play older formats such as RMVB, WMV and ASF. Keep watching in a floating window while you browse your albums.

<details>
<summary>Preview the photo editor</summary>
<br>
<p>
  <img src="05-photo-editor.png" width="260" alt="Photo editor" />
</p>
</details>

---

## Download and install

Download the APK ending in `arm64-v8a.apk` from the [latest GitHub release](https://github.com/LinnBenson/S-Picture/releases/latest). You’ll need a 64-bit ARM device running Android 11 or later.

Grant access to photos and videos the first time you open the app. To verify the download, compare the APK’s SHA-256 checksum with the entry in `SHA256SUMS.txt` from the same release.

---

## Connect a network album

Open **Albums**, tap **＋** in the upper-right corner and choose a protocol.

| Protocol | Connection details |
| :--- | :--- |
| **SMB** | For shared folders on your home network, enter the server address, username and password, then select a share. |
| **WebDAV** | For remote access, enter the full folder URL, such as `https://nas.example.com/dav/photos/`, and your login details. |
| **SFTP** | Enter the host, port and username. Use a password or import a private key. Verify the server fingerprint the first time you connect. |

> **Tip** For large collections, long-press the network album and choose **Generate thumbnails**. Thumbnail generation and background backups give priority to browsing and video playback.

<details>
<summary><b>📖 Tips and important notes</b></summary>

- **Shortcuts.** Double-tap the page title or the selected navigation icon to jump to the top. Long-press an album name and drag to reorder albums. Find hidden albums under **Albums → More**.
- **QR codes.** The code contains the server address and saved password. It excludes SFTP private keys. **Anyone who sees the code can read the password.** Show it only in person to someone you trust or scan it on your own device.
- **Deleting network files.** Files deleted from a network album **bypass your phone’s trash**. Check the destination before moving files or deleting originals.
- **Multiple addresses and duplicate names.** Use **Manage addresses** to add and reorder addresses pointing to **the same folder**. Backups use album names as subfolder names on the server. Rename local albums with identical names to keep their backups separate.
- **Encrypted backups.** Starting with version `2.2.2`, S Picture reserves `ns_EncryptedPhotoAlbum` for encrypted backups. Leave `vault.info` and `deleted/` untouched. Update all devices sharing the backup to the latest version before enabling sync.

</details>

<details>
<summary><b>🛠️ Build from source</b></summary>

Install Java 17, Android SDK 36, NDK `27.1.12297006` and CMake `3.22.1`. Run this command from the repository root.

```sh
./gradlew :app:assembleRelease
```

The first build downloads and verifies the source archives for `libtiff` and `IJG JPEG`. For an offline build, place `tiff-4.7.1.tar.gz` and `jpegsrc.v9f.tar.gz` in `.gradle/third-party/`.

Sign the APK in `app/build/outputs/apk/release/` before installing it. An APK signed with a different key cannot update the official release in place.

</details>

---

## Languages, privacy and licensing

- **Languages.** Switch between Simplified Chinese, Traditional Chinese, English, Japanese and Korean in Settings.
- **Privacy.** S Picture has no accounts, ads or third-party behavioral analytics. Read the [Privacy Policy](../app/src/main/assets/en/about/privacy.txt), [User Agreement](../app/src/main/assets/en/about/terms.txt) and [third-party licenses](../app/src/main/assets/licenses/) offline under **Settings → About S Picture**.
- **Feedback.** Email [service@todu.io](mailto:service@todu.io). Redact personal information from screenshots and never send passwords, private keys or album QR codes.
- **License.** S Picture is available under the [Apache License 2.0](../LICENSE).
