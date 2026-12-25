<p align="center">
  <img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="88" height="88" alt="DuckSend" />
</p>

<h1 align="center">DuckSend</h1>

<p align="center">
  <strong>Tiếng Việt</strong> · <a href="README.en.md">English</a>
</p>

<p align="center">
  Ứng dụng chia sẻ tệp tốc độ cao phong cách tối giản (lấy cảm hứng từ AirDrop), hoạt động 2 chiều giữa <strong>Android</strong> và <strong>Windows PC</strong> trong mạng nội bộ — không cần tài khoản, không qua máy chủ trung gian.
</p>

## Tải về

Tải bản mới nhất tại trang [**GitHub Releases**](https://github.com/Hailmit/DuckSend/releases/latest):

| Nền tảng | Tệp cài đặt | Dung lượng | Yêu cầu |
| :--- | :--- | :---: | :--- |
| **Android** | [`DuckSend.apk`](https://github.com/Hailmit/DuckSend/releases/latest/download/DuckSend.apk) | ~1.9 MB | Android 7.0 – 15+ |
| **Windows (Cài đặt)** | [`DuckSend-Setup.msi`](https://github.com/Hailmit/DuckSend/releases/latest/download/DuckSend-Setup.msi) | ~176 KB | Windows 10 / 11 (64-bit) |
| **Windows (Chạy ngay)** | [`DuckSend.exe`](https://github.com/Hailmit/DuckSend/releases/latest/download/DuckSend.exe) | ~77 KB | Windows 10 / 11 (64-bit) |

## Tính năng chính

- **Gửi nhanh 1 chạm (LAN / Wi-Fi):** Tự động tìm thiết bị xung quanh (Android ↔ Windows), hỗ trợ đa card mạng và Windows Mobile Hotspot.
- **NFC & QR (Android ↔ Android):** Chạm lưng NFC hoặc quét mã QR để ghép nối nhanh; tự bật **Offline Hotspot** khi không có Wi-Fi.
- **Bảo mật đầu-cuối:** Mã hóa **HTTPS / TLS 1.2–1.3** bằng chứng chỉ tự ký RSA-2048 sinh mới mỗi phiên + **SHA-256 Certificate Pinning** chống nghe lén/MITM + mã phiên 8 ký tự tự hủy sau 5 phút.
- **Tốc độ cao & gọn nhẹ:** Tải song song 3 luồng (HTTP/1.1 Keep-Alive, buffer 256 KB), hỗ trợ Share trực tiếp trên Android và Kéo-Thả (Drag & Drop) trên Windows.
- **Lưu tệp tự động:** Lưu vào `Download/DuckSend` (Android) và `Downloads\DuckSend` (Windows).

## Cách dùng nhanh

1. Mở **DuckSend** trên cả 2 thiết bị (cùng Wi-Fi / LAN, hoặc bật Offline Hotspot).
2. Chọn tệp (hoặc **Share → DuckSend** trên Android / kéo thả trên Windows).
3. Chạm vào tên thiết bị nhận (hoặc chạm NFC / quét QR trên Android) → bấm **Accept**.

## Build từ mã nguồn

```powershell
# Android (JDK 17–25, Android SDK 35)
.\gradlew.bat assembleRelease

# Windows (.NET 8 SDK + Python 3.11)
dotnet build desktop\DuckSend.csproj -c Release -o desktop\dist
python desktop\build_msi.py
```

## Đóng góp (Contributors)

- [**Hailmit**](https://github.com/Hailmit) — Tác giả & Ý tưởng sản phẩm
- [**Gemini**](https://github.com/apps/gemini-code-assist) (Google DeepMind) — Đồng phát triển (AI Co-developer)

