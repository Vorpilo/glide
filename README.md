<img src="web/shared/logo.svg" alt="" width="72" align="right">

# Glide

Glide moves files and text between a Windows PC and an Android phone or tablet over your own Wi-Fi. There is a small Android app for the phone. Without it, Glide also works in the phone's browser.

This is an early version. Sending files and text both ways works, and either side can pause, resume or cancel a file. One that gets cut off carries on when the phone is back. With the app, files keep moving while the screen is off. Transfers over mobile data are not in it yet.

## Using it

1. Start Glide on the PC. If Windows asks about the network, allow it.
2. Put the phone on the same Wi-Fi, open the Glide app and scan the QR code on the PC.
3. Type the PIN on the phone, then choose Allow on the PC.

There is no ready-made download of the app yet, so for now you have to [build it yourself](#building). To use the browser instead, scan the code with the phone's own camera and open the link.

Tap Disconnect on the phone when you are done. Closing the app does the same, also while a file is still moving, and you have to scan a new code to connect again. The PC has a Disconnect button too. Both ask first while a file is moving. Switching to another app or turning the screen off does not disconnect.

On the phone, slide a message or file sideways to take it off the list. Files you add on the PC arrive on the phone by themselves, one after another. The app saves them in `Download/Glide`. Files from the phone are saved in `Downloads\Glide` on the PC. You can change that in Settings.

If the app asks to send notifications, it is to show the progress while you do something else. In the browser, Chrome may ask whether Glide can download several files. Allow that, or only the first one arrives.

## Minimum requirements

- PC: 64-bit Windows 10 or 11 with the Microsoft Edge WebView2 Runtime, which Windows 11 already has.
- Phone or tablet with the app: Android 10 or newer, and a camera to scan the code.
- Phone or tablet without the app: an up to date Chrome or another browser based on it.
- Both on the same Wi-Fi, or the PC on the phone's hotspot. Internet is not needed.

Keep the app and the PC program on the same version.

## Security

Everything you send is encrypted on the way with a key that is only in the QR code. [SECURITY.md](SECURITY.md) explains how it works and where the limits are.

## Building

You need [PowerShell](https://github.com/PowerShell/PowerShell) 7.4 or newer and these tools:

- For the Windows program: [Go](https://go.dev/dl/) 1.27.5 or newer.
- For the Android app: a [JDK](https://adoptium.net/temurin/releases/) 25 and the [Android SDK](https://developer.android.com/studio) with platform 37.2. Set `JAVA_HOME` and `ANDROID_HOME` to their folders.

This checks and tests everything, builds `dist\Glide.exe` and `dist\Glide.apk`, and deletes all other files the build made:

```powershell
./build.ps1
```

Add `-SkipAndroid` to build only the Windows program.

Copy `Glide.apk` to the phone and open it to install. It is signed with the debug key of your own PC, which is fine for your own phone. An app you give to others needs a key of its own.

The icon and version details of the Windows program are in `rsrc_windows_amd64.syso`. If you change the files in `build/windows`, make it again:

```powershell
go run github.com/wailsapp/wails/v3/cmd/wails3@v3.2.0 generate syso -arch amd64 -manifest build/windows/glide.manifest -info build/windows/info.json -icon build/windows/glide.ico -out rsrc_windows_amd64.syso
```

## Licence

[![GPLv3, free as in freedom](docs/gplv3-with-text-136x68.png)](LICENSE)

Copyright (C) 2026 Vorpilo

Glide is free software under the GNU General Public License, version 3 only. It comes with no warranty. See [LICENSE](LICENSE), and [THIRD-PARTY-LICENSES.md](THIRD-PARTY-LICENSES.md) for the code written by others. The Android app shows both when you tap the i on its scan screen.
