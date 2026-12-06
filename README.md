# ClipVault

Clipboard history and direct device synchronization for Windows and Android.

## Version 1.0

- Windows: version 1.0 (assembly 1.0.0.0).
- Android: version 1.0 (versionCode 155).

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

This source upload does not include an installer or APK. Downloadable application releases will be published separately.
