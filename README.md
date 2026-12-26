<img src="web/shared/logo.svg" alt="" width="72" align="right">

# Glide

Glide moves files and text between a Windows PC and an Android phone or tablet over your own Wi-Fi. The phone needs no app. It opens a page in its browser after you scan a code.

This is an early version. Sending files and text both ways works, and a file that gets cut off carries on when the phone is back. Transfers over mobile data are not in it yet.

## Using it

1. Start Glide on the PC. If Windows asks about the network, allow it.
2. Put the phone on the same Wi-Fi and scan the QR code with its camera.
3. Type the PIN on the phone, then choose Allow on the PC.

Files from the phone are saved in `Downloads\Glide`. You can change that in Settings.

Glide needs Windows 10 or 11 with the Microsoft Edge WebView2 Runtime, which Windows 11 already has. On the phone, use an up to date Chrome or another browser based on it.

## Security

Everything you send is encrypted on the way with a key that is only in the QR code. [SECURITY.md](SECURITY.md) explains how it works and where the limits are.

## Building

You need [Go](https://go.dev/dl/) 1.27.5 or newer, and nothing else.

```powershell
go test ./...
go build -tags production -trimpath -ldflags="-w -s -H windowsgui" -o dist/glide.exe .
```

The icon and version details are in `rsrc_windows_amd64.syso`. If you change the files in `build/windows`, make it again:

```powershell
go run github.com/wailsapp/wails/v3/cmd/wails3@v3.2.0 generate syso -arch amd64 -manifest build/windows/glide.manifest -info build/windows/info.json -icon build/windows/glide.ico -out rsrc_windows_amd64.syso
```

## Licence

[![GPLv3, free as in freedom](docs/gplv3-with-text-136x68.png)](LICENSE)

Copyright (C) 2026 Vorpilo

Glide is free software under the GNU General Public License, version 3 only. It comes with no warranty. See [LICENSE](LICENSE), and [THIRD-PARTY-LICENSES.md](THIRD-PARTY-LICENSES.md) for the code written by others.
