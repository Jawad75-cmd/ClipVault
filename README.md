# ClipVault

**A cross-platform clipboard manager for Windows and Android, with local history and direct device-to-device synchronization.**

Save useful text, pictures, and files; organize them with pinning and reordering; and exchange content between trusted devices without a cloud synchronization backend.

[Download version 1.0](https://github.com/Jawad75-cmd/ClipVault/releases/tag/v1.0) · [Screenshots](#screenshots) · [Architecture](#architecture) · [Build from source](#build-from-source)

## Project overview

ClipVault is an independent portfolio project exploring native desktop and Android development, persistent local data, authenticated networking, and responsive interfaces. The two applications share a synchronization protocol while keeping platform-specific user experiences.

| Platform | Implementation | Release |
|---|---|---|
| Windows | C#, .NET 10, WPF / XAML, SQLite | 1.0 |
| Android | Kotlin, native Android Views, SQLite | 1.0 — versionCode 155 |

## Key features

- **Local clipboard history:** separate Text, Pictures, and Files views, search, pinning, and manual ordering.
- **Trusted-device synchronization:** QR/link pairing, device management, and independent Text/Pictures/Files sharing preferences.
- **Transfer visibility:** active transfers, progress and transfer rates, cancellation controls, and persistent transfer history.
- **Content management:** image preview and zoom, file-type icons, Trash restoration, and automatic removal after 30 days in Trash.
- **Native interaction:** Windows clipboard capture controls; Android sharing, selected-text capture, and a Quick Settings save tile.
- **Accessible presentation:** English/Arabic interfaces, RTL layouts, multiple themes, and Windows interface scaling.

## Screenshots

All screenshots use synthetic demo content. No personal clipboard data, real filenames, paired-device names, or pairing links are shown. Click an image to open it full-size.

### Windows

<table>
<tr><th>Text</th><th>Pictures</th><th>Files</th></tr>
<tr><td><a href="docs/screenshots/windows-text.png"><img src="docs/screenshots/windows-text.png" alt="ClipVault Windows text — demo data" width="280"></a></td><td><a href="docs/screenshots/windows-pictures.png"><img src="docs/screenshots/windows-pictures.png" alt="ClipVault Windows pictures — demo data" width="280"></a></td><td><a href="docs/screenshots/windows-files.png"><img src="docs/screenshots/windows-files.png" alt="ClipVault Windows files — demo data" width="280"></a></td></tr>
</table>

### Android

<table>
<tr><th>Text</th><th>Pictures</th><th>Files</th></tr>
<tr><td><a href="docs/screenshots/android-text.png"><img src="docs/screenshots/android-text.png" alt="ClipVault Android text — demo data" width="220"></a></td><td><a href="docs/screenshots/android-pictures.png"><img src="docs/screenshots/android-pictures.png" alt="ClipVault Android pictures — demo data" width="220"></a></td><td><a href="docs/screenshots/android-files.png"><img src="docs/screenshots/android-files.png" alt="ClipVault Android files — demo data" width="220"></a></td></tr>
</table>

## Architecture

Each device maintains its own local history and saved media. Trusted peers exchange item metadata and payloads directly over TCP using the same Wire V2 contract.

| Area | Windows | Android |
|---|---|---|
| Interface | WPF templates and window components | Native Views and custom UI components |
| Persistence | Microsoft.Data.Sqlite and local media snapshots | SQLiteOpenHelper-backed ClipStore and local files |
| Peer communication | PeerSyncService | PeerSyncManager |
| Synchronization | Item revisions, metadata updates, tombstones | Matching revision and tombstone handling |
| Wire format | Shared CVP2 / Wire V2 contract | Shared CVP2 / Wire V2 contract |

The wire implementation uses per-connection challenges, HMAC-SHA-256 key derivation, AES-GCM authenticated frames, and SHA-256 payload verification. These describe implementation mechanisms, not an independent security audit. See the [wire contract](docs/superpowers/wire-v2-contract.md) and [device-mesh design notes](Windows/docs/ANDROID_MESH_V1.md).

### Engineering work represented

- **Cross-platform interoperability:** matching framing, item states, and transfer acknowledgements across C# and Kotlin implementations.
- **Conflict handling:** checking incoming revisions against newer local changes, permanent-deletion records, and history-clear boundaries.
- **Efficient file synchronization:** separating metadata changes from payload transfers when an existing local file is valid.
- **Cancellation:** preserving verified content and tracking stopped transfer versions rather than committing incomplete payloads.
- **Interface performance:** bounded Android history windows, cached Windows text-preview drawing, and asynchronous media work.
- **RTL support:** separating content reading direction from interface layout and filename alignment.

### Source entry points

- Windows: [main window](Windows/MainWindow.xaml.cs), [history paging](Windows/MainWindow.HistoryPaging.cs), [snapshot fingerprints](Windows/MainWindow.SnapshotFingerprint.cs), [peer service](Windows/PeerSyncService.cs), [wire framing](Windows/PeerSyncService.WireV2.cs).
- Android: [main activity](Android/app/src/main/java/com/clipvault/android/ui/MainActivity.kt), [local store](Android/app/src/main/java/com/clipvault/android/data/ClipStore.kt), [history window](Android/app/src/main/java/com/clipvault/android/ui/HistoryWindow.kt), [peer manager](Android/app/src/main/java/com/clipvault/android/peer/PeerSyncManager.kt), [wire framing](Android/app/src/main/java/com/clipvault/android/peer/WireV2.kt).

## Try the application

Download the Windows installer or Android APK from [Release 1.0](https://github.com/Jawad75-cmd/ClipVault/releases/tag/v1.0). SHA-256 checksums are provided alongside both files.

- **Windows:** Windows 10 version 2004 or later / Windows 11, x64. The installer includes the .NET runtime.
- **Android:** Android 8.0 or later. Install the APK, then use Android Share, selected-text capture, or the Quick Settings tile to save content.
- **Sync:** pair reachable devices using a QR code or pairing link, then choose the content types to synchronize.

### Current scope and distribution notes

- Direct synchronization requires network reachability between peers. No hosted relay or Internet NAT traversal is provided.
- Android clipboard access follows platform restrictions; the share and explicit-capture flows are part of the intended workflow.
- The Windows installer is currently unsigned by an Authenticode publisher certificate.
- Android 1.0 uses the first official release signing key. Earlier development builds with another signature cannot be updated directly. Preserve any needed data before changing installations.

## Build from source

### Windows

Install the .NET 10 SDK on Windows:

```powershell
dotnet build Windows/ClipVault.csproj -c Release
```

### Android

Open `Android/` in Android Studio. Install Android SDK 35 and use Java 17 or later. The project uses Gradle 8.9, Android Gradle Plugin 8.7.3, and Kotlin 2.0.21.

```powershell
cd Android
.\setup-gradle-wrapper.ps1
.\gradlew.bat assembleDebug
```

The wrapper setup script verifies the official Gradle wrapper checksum. Configure SDK paths locally; `local.properties` is excluded from Git. Release signing credentials are not included.

## Verification and repository contents

The 1.0 publishing preparation included a Windows Release build, Android Release APK build, APK signature/alignment verification, and checksums for the published downloads. This is not a claim of comprehensive automated test coverage or certification.

Android instrumentation sources are included under `Android/app/src/androidTest/`. Existing QA fixtures use an isolated application ID and include device-specific guards; they are not a general-purpose one-command test suite for arbitrary devices.

- `Windows/` and `Android/` contain the application sources.
- `docs/screenshots/` contains reviewed screenshots with synthetic content.
- `docs/historical/` preserves earlier development notes; those notes are not current release instructions.
- Clipboard databases, paired-device configuration, local machine settings, build output, private signing keys, and passwords are excluded.

## License status

No license file has been added. The source is public for review and portfolio presentation; this repository is not currently licensed as an open-source project.
