# Nearby Nest

[![Latest release](https://img.shields.io/github/v/release/ikramarshad/Nearby_Nest?label=download)](https://github.com/ikramarshad/Nearby_Nest/releases/latest)
[![CI](https://github.com/ikramarshad/Nearby_Nest/actions/workflows/ci.yml/badge.svg)](https://github.com/ikramarshad/Nearby_Nest/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

Send files, folders and text between Android phones and Windows PCs on the same Wi-Fi network.
Nothing goes through the internet or a cloud service: devices find each other on the local network,
pair once with a 6-digit PIN, and talk over encrypted connections.

Works **Android ↔ Windows**, **Android ↔ Android** and **Windows ↔ Windows**.

<p align="center">
  <img src="docs/screenshots/windows.png" width="64%" alt="Nearby Nest on Windows: paired phones, a folder of photos arriving with speed and verified-file count, and finished transfers">
  &nbsp;
  <img src="docs/screenshots/android.png" width="24%" alt="Nearby Nest on Android: ready to receive, paired devices, and a folder of photos being sent to a PC">
</p>
<p align="center"><sub>Sample devices and files. Both images are rendered from the app's own UI code by CI.</sub></p>

## Features

- **Finds devices automatically** with mDNS (`_nearbynest._tcp`), plus a UDP broadcast fallback for networks that block multicast.
- **PIN pairing.** The first time two devices connect, one shows a 6-digit PIN and you type it on the other. After that they recognize each other by certificate fingerprint. Unpair any time.
- **Files and whole folders**, with the folder structure kept. Files over 4 GB are fine.
- **Exact copies, guaranteed.** Every 4 MiB block and every whole file is checked with SHA-256. A transfer is only shown as done after the receiver has verified the file, flushed it to disk and confirmed it back to the sender.
- **Fast.** Data streams in large blocks over up to 4 parallel TLS connections, so a single transfer can use the full speed of your Wi-Fi.
- **Resume.** If the connection drops, resuming re-sends only the blocks that are missing or failed verification.
- **Never overwrites.** If a name is taken, the new file becomes `name (1).ext`.
- **Accept or decline** each incoming transfer (sender, file count and total size are shown), or let a trusted device send without asking.
- **Text and clipboard sharing** in both directions.
- **Progress** per transfer with speed and time left, per-file verification marks, cancel, and a history list.
- Dark, minimal interface.

**Android** (8.0 and newer): share sheet target ("Share → Nearby Nest"), a "Ready to receive" switch that keeps the phone reachable in the background, a progress notification that keeps going with the screen off, files saved to `Download/NearbyNest`.

**Windows** (10 and 11): tray icon, start with Windows (optional), **Send to phone** in Explorer's right-click menu, drag and drop onto the window or a device card, notifications for requests and finished transfers, files saved to `Downloads\NearbyNest` (configurable).

## Install

Get the latest version from the [Releases page](https://github.com/ikramarshad/Nearby_Nest/releases/latest). Each release has three files:

| File | For |
| --- | --- |
| `NearbyNest-<version>.apk` | Android 8.0 and newer |
| `NearbyNest-<version>-win-x64.zip` | Windows 10 and 11, 64-bit |
| `SHA256SUMS.txt` | Checksums to verify your download |

**Android:** download the APK on your phone and open it. The first time, Android asks you to allow installs from your browser or file manager. On first launch, allow notifications and nearby Wi-Fi devices.

**Windows:** extract the zip to a folder you keep (for example `C:\Users\<you>\Apps\NearbyNest`) and run `NearbyNest.exe`. No .NET install is needed. On first run the app explains why it needs one Windows Firewall rule and asks for administrator permission once, so phones can reach the PC. SmartScreen may warn about an unrecognized app because the build isn't code-signed; choose **More info → Run anyway** if you trust the download.

**Updating:** install the new APK over the old one, and replace the Windows files after choosing **Quit** from the tray icon (the app keeps running in the tray when its window is closed).

### Verify your download

Compare the file's SHA-256 with the line in `SHA256SUMS.txt`:

```powershell
Get-FileHash .\NearbyNest-1.0.0-win-x64.zip -Algorithm SHA256   # Windows
```
```bash
sha256sum -c SHA256SUMS.txt                                     # Linux / macOS
```

Release APKs are signed with this certificate (SHA-256). `apksigner verify --print-certs` or `keytool -printcert -jarfile` shows it:

```
37:88:03:E8:E1:D3:B9:F1:99:CA:64:B0:E9:42:F6:9E:B6:BA:11:C8:5A:1B:68:06:11:54:F9:8E:E4:BB:9D:6D
```

## How to use

1. Open Nearby Nest on both devices, connected to the same Wi-Fi.
2. Tap or click **Pair** on the other device. A PIN appears on it; type that PIN on the first device.
3. Send: tap a paired device on Android, or drop files on a device card on Windows. Or use the Android share sheet, or right-click files in Explorer → **Send to phone**.
4. The receiver accepts, and the transfer shows as done once every file is verified.

## Troubleshooting

- **A device shows "not on this network right now".** Both devices must be on the same Wi-Fi. Guest networks and some routers isolate devices from each other ("AP isolation" or "client isolation"); turn that off or use the main network. On Android, keep **Ready to receive** on.
- **Phones can't reach the PC.** If the Windows app shows a firewall warning, click **Allow** on it (it asks for administrator permission once). Or allow `NearbyNest.exe` on private networks in Windows Firewall yourself.
- **A new Windows version looks like the old one.** Only one copy runs at a time, so starting a new `NearbyNest.exe` opens the window of the copy already in the tray. Choose **Quit** from the tray icon first, then start the new one.
- **"App not installed" on Android.** Uninstall any other build of Nearby Nest first (builds signed with a different key can't replace each other; you'll need to pair again). Some phones (for example some Vivo models) block installs opened from certain apps; try the phone's own file manager, or install from a PC with `adb install NearbyNest-<version>.apk`.
- **"Identity changed".** The other device was reinstalled or reset, so its certificate is new. Unpair it and pair again.

## Security model

- **Pairing:** a PIN alone is short, so it is never sent or used as a key directly. The devices run **SRP-6a** (RFC 5054, 2048-bit group, SHA-256) with the PIN as the password. An eavesdropper learns nothing that lets them test PIN guesses offline, and an active attacker gets one guess per attempt. A PIN expires after 2 minutes or 3 wrong tries and pairs only once.
- **Binding:** the SRP session key is used to confirm the TLS certificate fingerprints of both devices, so a man-in-the-middle with their own certificates is detected during pairing.
- **Connections:** every connection is **mutual TLS** (1.2 or 1.3) with a self-signed ECDSA P-256 certificate per device. After pairing, a device only accepts the exact certificate it paired with; a changed certificate is refused and shown as "identity changed".
- **Unpaired devices** can't send anything; the only thing they can do is ask to pair, which you must confirm by typing a PIN.
- **Only what you choose is shared.** Nothing on your device is browsable by others; only files you pick are sent.
- **Received paths are sanitized:** absolute paths, `..`, drive letters, reserved Windows names and control characters are rejected or cleaned, so a sender can't write outside the save folder.
- **Keys stay on the device:** on Android the private key is encrypted with a key held in the Android Keystore; on Windows it is protected with DPAPI for your user account. Backups of app data are disabled on Android.

The full wire protocol is documented in [docs/PROTOCOL.md](docs/PROTOCOL.md).

## Build from source

Repository layout:

| Path | What it is |
| --- | --- |
| `android/` | Android app (Kotlin, Jetpack Compose), the shared Kotlin core, and a CLI used for tests |
| `windows/` | Windows app (C#, .NET 8, WPF), the C# core, tests and a CLI |
| `docs/` | Protocol specification and shared test vectors |
| `tools/interop/` | Test that makes the Kotlin and C# implementations talk to each other |

**Android** — needs Android Studio (Ladybug or newer) with JDK 17.
1. Open the `android` folder in Android Studio and let Gradle sync.
2. Run the `app` configuration on a phone or emulator, or build from a terminal:
   ```bash
   cd android
   ./gradlew :app:assembleDebug        # APK in app/build/outputs/apk/debug/
   ```

**Windows** — needs Visual Studio 2022 (17.8+) with the ".NET desktop development" workload, or the .NET 8 SDK.
1. Open `windows/NearbyNest.sln` and set **NearbyNest.App** as the startup project, then press F5.
2. Or from a terminal:
   ```powershell
   dotnet publish windows/src/NearbyNest.App -c Release -r win-x64 --self-contained true -p:PublishSingleFile=true -o publish
   ```

**Tests**
```bash
cd android && ./gradlew -PcoreOnly :core:test        # Kotlin core
dotnet test windows/tests/NearbyNest.Core.Tests     # C# core
tools/interop/run.sh                                # Kotlin <-> C# over real TLS (needs JDK 17 and .NET 8)
```

**Releases** are built by GitHub Actions when a `v*` tag is pushed (see `.github/workflows/release.yml`). Before tagging, set `versionName` and `versionCode` in `android/app/build.gradle.kts` to match the tag (`v1.2.3` is `1.2.3` and `10203`); the workflow stops if they differ. The Android signing key is read from repository secrets; no keys or passwords are stored in the repository.

## Contributing

Issues and pull requests are welcome. Please read [CONTRIBUTING.md](CONTRIBUTING.md) first; in short, a change to the protocol must update the spec, both implementations and the test vectors together.

## License

[MIT](LICENSE) © 2026 Ikram Arshad (Schatz)
