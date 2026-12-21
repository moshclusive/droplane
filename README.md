<div align="center">

<img src="assets/icon-192.png" width="96" alt="DropLane icon">

# DropLane

### Your PC and your phone, connected directly.

**Send files, chat, mirror notifications and control your PC from your phone, over your own Wi-Fi. No cloud account, no cable, no size limit from a third party.**

[![Download](https://img.shields.io/badge/Download-Latest_Release-0A84FF?style=for-the-badge)](https://github.com/moshclusive/droplane/releases/latest)
[![Licence](https://img.shields.io/badge/Licence-PolyForm_Noncommercial_1.0.0-lightgrey?style=for-the-badge)](LICENSE)

</div>

> [!WARNING]
> **Android users, read this before installing the APK.** **Play Protect blocks the DropLane APK because the app accesses phone messages. That access is what powers SMS and OTP sync to your own PC, missed call alerts and message mirroring. DropLane is made for connecting your own personal PC and your own personal phone.** **To install: open Play Store, tap your profile icon, tap Play Protect, tap the gear icon at the top right, and pause Play Protect. Install the APK, then turn Play Protect back on right after installation.**

---

## Screenshots

| Receive | Send | Chat |
| --- | --- | --- |
| ![Receive screen](docs/screenshots/receive.png) | ![Send screen](docs/screenshots/send.png) | ![Chat screen](docs/screenshots/chat.png) |

---

## What DropLane does

DropLane pairs a Windows PC app with an Android app on the same local network. Once paired, the two devices find each other automatically and work as one workspace.

### File transfer

- Drag and drop files and folders from PC to phone, and share files from any phone app straight to DropLane with the Android share sheet.
- Offline queue: send while the PC is off, and the files go automatically when the PC comes back online.
- Folder rules by extension, for example PDFs to Documents, APKs to Apps, videos to Videos. Rules are editable on the PC.
- Custom save folder on Android, including SD card, chosen through the system folder picker.
- Two-way folder sync (mirror mode) between a PC folder and a phone folder. Off by default, both sides opt in.
- Live transfer speed graph on the PC, and transfer progress with a Cancel button in the phone notification bar.
- Storage cleaner: after photos are confirmed saved on the PC, delete them from the phone in one tap, always with your confirmation.

### Chat between your devices

- A private chat saved between your PC and phone, with filters for text, links, images, videos and files.
- Read receipts in both directions.
- Link previews with title and thumbnail, video thumbnails, and Markdown plus code snippet formatting.
- Voice notes with local voice-to-text transcription on the phone.
- Optional auto-delete of old chat media after 7 or 30 days.

### Phone events on your PC

- SMS and OTP sync: one-time codes appear in the PC chat, with a corner popup and a one-click **Copy OTP** button.
- Missed call alerts on the PC with caller name and number.
- Message mirroring from the phone to the PC.
- Charging alert on the PC when the phone reaches 100 percent.
- Find My Phone: the phone location as a mini map and a Google Maps link on the PC.

### Control and extras

- Media remote: play, pause, volume and next for PC media, controlled from the phone.
- Contact vCard export: send one contact, or back up all contacts, to the PC.
- Gallery grid on the phone for received media.
- Battery level of the phone shown on the PC.

---

## Download

Get the latest build from the [Releases page](https://github.com/moshclusive/droplane/releases/latest):

| File | For |
| --- | --- |
| `DropLane-Setup.exe` | Windows installer, recommended for most people |
| `DropLane-Portable.exe` | Windows portable, no installation, runs from any folder |
| `DropLane.apk` | Android app |

### Windows

1. Download `DropLane-Setup.exe` and run it, or download `DropLane-Portable.exe` and run it from any folder.
2. If Windows SmartScreen asks, choose **More info**, then **Run anyway**. The app is not code-signed yet.
3. Allow DropLane through Windows Firewall on your private network when asked, so your phone can reach it.

### Android

> [!WARNING]
> **Play Protect blocks the DropLane APK because the app accesses phone messages. That access is what powers SMS and OTP sync to your own PC, missed call alerts and message mirroring. DropLane is made for connecting your own personal PC and your own personal phone.**
>
> **Install it like this:**
>
> 1. **Open the Play Store and tap your profile icon.**
> 2. **Tap Play Protect.**
> 3. **Tap the gear icon at the top right and pause Play Protect.**
> 4. **Install the DropLane APK.**
> 5. **Turn Play Protect back on right after installation.**

Then open DropLane on both devices, make sure they are on the same Wi-Fi network, and pair them from the PC app with **Connect Phone**.

### Permissions on the phone, and why

DropLane only asks for a permission when you use the feature that needs it. If you decline, the rest of the app keeps working.

- **Notifications / message access:** SMS and OTP sync and message mirroring to your PC.
- **Call log and phone state:** missed call alerts with caller name and number.
- **Contacts:** caller name lookup and vCard export.
- **SMS (optional, off by default):** reading OTP codes directly from SMS.
- **Microphone:** voice-to-text, only when you tap the mic button.
- **Media access:** gallery grid and video thumbnails.
- **Location:** Find My Phone.

---

## Known limits, stated plainly

- SMS and OTP sync works from notifications, so Message Mirror must be on. If a banking app hides the code in its notification, the code will not reach the PC. An optional SMS permission can be enabled in Settings instead.
- The storage cleaner always asks for your confirmation, and on Android 11 and newer the system asks again. That is an Android rule.
- Link previews depend on what the website exposes. Sites that need JavaScript to show their title or image may not preview.
- Voice-to-text uses the phone voice service. On some Huawei phones without Google voice services it may not work, and the app says so clearly.
- The Find My Phone mini map needs internet on the PC to load the map image.
- Two-way sync cannot use system-restricted folders on the phone.

---

## Build from source

See [BUILDING.md](BUILDING.md) for full instructions. In short:

- **PC app (Rust + WebView2):** install Rust, then run `cargo build --release` on Windows.
- **Android app (Java):** use `build-android.bat` on Windows or `build-android.sh` on Linux, with the Android SDK build tools installed. Sign the APK with your own keystore. Never commit a keystore or its password.

---

## Contributing

Bug reports, ideas and pull requests are welcome. Please read [CONTRIBUTING.md](CONTRIBUTING.md) first.

---

## Licence

DropLane is free for personal, non-commercial use under the [PolyForm Noncommercial License 1.0.0](LICENSE), with credit to the author. You may not sell it or claim it as your own.

---

<div align="center">

Made by **Moshiur Rahman**

[Facebook](https://www.facebook.com/moshclusive) · [LinkedIn](https://www.linkedin.com/in/moshclusive/) · [Instagram](https://www.instagram.com/moshclusive) · [Behance](https://www.behance.net/moshclusive) · [YouTube](https://www.youtube.com/@moshclusive) · [Pinterest](https://www.pinterest.com/moshclusive)

[Buy me a coffee](https://www.supportkori.com/moshclusive)

</div>
