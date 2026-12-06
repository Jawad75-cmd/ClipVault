# ClipVault

Clipboard history and direct device synchronization for Windows and Android.

## Version 1.0

- Windows: version 1.0 (assembly 1.0.0.0).
- Android: version 1.0 (versionCode 155).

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

## Source layout

- `Windows/`: WPF application targeting .NET 10 for Windows.
- `Android/`: native Android application; Android 8.0 or later, target/compile SDK 35.

## Build Windows

Install the .NET 10 SDK on Windows, then run:

```powershell
dotnet build Windows/ClipVault.csproj -c Release
```

## Build Android

Open `Android/` in Android Studio, install Android SDK 35, and configure its local SDK location. The project uses Gradle 8.9 and Java 17 or later.

```powershell
cd Android
.\setup-gradle-wrapper.ps1
.\gradlew.bat assembleDebug
```

Use Android Studio's signed APK workflow to prepare a distributable release. Keep signing keys and credentials outside the repository. Release signing is not configured with private keys in this source tree.

## Privacy

This repository contains application source and static assets. Clipboard databases, paired-device settings, local machine configuration, signing keys, build output, and personal diagnostic reports are excluded.

## Distribution

Download the Windows installer, Android APK, and checksums from [Release 1.0](https://github.com/Jawad75-cmd/ClipVault/releases/tag/v1.0). The source folders do not contain installation packages or signing credentials.
