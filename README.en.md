<p align="center">
  <img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="88" height="88" alt="DuckSend" />
</p>

<h1 align="center">DuckSend</h1>

<p align="center">
  <strong>English</strong> · <a href="README.md">Tiếng Việt</a>
</p>

<p align="center">
  Minimalist, high-speed local file sharing app (inspired by AirDrop) for <strong>Android</strong> and <strong>Windows PC</strong> — works seamlessly over your local network with no account and no relay server.
</p>

## Download

Download the latest binaries from [**GitHub Releases**](https://github.com/Hailmit/DuckSend/releases/latest):

| Platform | File | Size | Requirements |
| :--- | :--- | :---: | :--- |
| **Android** | [`DuckSend.apk`](https://github.com/Hailmit/DuckSend/releases/latest/download/DuckSend.apk) | ~1.9 MB | Android 7.0 – 15+ |
| **Windows (Installer)** | [`DuckSend-Setup.msi`](https://github.com/Hailmit/DuckSend/releases/latest/download/DuckSend-Setup.msi) | ~176 KB | Windows 10 / 11 (64-bit) |
| **Windows (Portable)** | [`DuckSend.exe`](https://github.com/Hailmit/DuckSend/releases/latest/download/DuckSend.exe) | ~77 KB | Windows 10 / 11 (64-bit) |

## Key Features

- **1-Tap Nearby Send (LAN / Wi-Fi):** Automatic local device discovery (Android ↔ Windows), including multi-NIC and Windows Mobile Hotspot support.
- **NFC & QR (Android ↔ Android):** Tap phones via NFC or scan a QR code to pair instantly; automatically switches to **Offline Hotspot** when no Wi-Fi is available.
- **End-to-End Security:** Encrypted with **HTTPS / TLS 1.2–1.3** using ephemeral in-memory RSA-2048 self-signed certificates + **SHA-256 Certificate Pinning** (MITM protection) + 8-character session codes that auto-expire after 5 minutes.
- **Fast & Lightweight:** 3-stream parallel transfer (HTTP/1.1 Keep-Alive, 256 KB buffers), native Android Share Sheet integration, and Windows Drag & Drop.
- **Auto Save:** Received files are saved to `Download/DuckSend` (Android) and `Downloads\DuckSend` (Windows).

## Quick Start

1. Open **DuckSend** on both devices (same Wi-Fi / LAN, or Offline Hotspot).
2. Select files (or use **Share → DuckSend** on Android / Drag & Drop on Windows).
3. Tap the receiver's name (or tap NFC / scan QR on Android) → click **Accept**.

## Build from Source

```powershell
# Android (JDK 17–25, Android SDK 35)
.\gradlew.bat assembleRelease

# Windows (.NET 8 SDK + Python 3.11)
dotnet build desktop\DuckSend.csproj -c Release -o desktop\dist
python desktop\build_msi.py
```

## Contributors

- [**Hailmit**](https://github.com/Hailmit) — Author & Product Direction
- [**Gemini**](https://github.com/apps/gemini-code-assist) (Google DeepMind) — AI Co-developer

