# Galaxy Watch Active 2 Maps (`galaxy-watch-active2`)

Ứng dụng bản đồ dẫn đường, hiển thị tốc độ, cảnh báo tốc độ đoạn đường và chỉ dẫn rẽ cho **Samsung Galaxy Watch Active 2 (Tizen OS, màn hình tròn 360×360)**.

## Tải plugin cần thiết (cho Android 14+)

- **Watch Active2 Plugin (`2.2.08.24012551`, bấm Download APK):** https://www.apkmirror.com/apk/samsung-electronics-co-ltd/watch-active2-plugin/watch-active2-plugin-2-2-08-24012551-release/watch-active2-plugin-2-2-08-24012551-android-apk-download/
- **Samsung Accessory Service (`3.1.96.61130`, bấm Download APK):** https://www.apkmirror.com/apk/samsung-electronics-co-ltd/samsung-accessory-service/samsung-accessory-service-3-1-96-61130-release/samsung-accessory-service-3-1-96-61130-android-apk-download/

## Các bước cài đặt nhanh

- Bước 1: Cài Galaxy Wearable từ Google Play.
- Bước 2: Tải và cài Watch Active2 Plugin + Samsung Accessory Service từ 2 link trên (Android 14+ dùng `adb install --bypass-low-target-sdk-block -r <file>.apk`).
- Bước 3: Mở Galaxy Wearable -> ghép nối Galaxy Watch Active 2.
- Bước 4: Cài `SamsungInternet-Carrier.apk` -> chờ 20-30 giây đồng hồ tự có app Internet (không gỡ app này trên điện thoại).
- Bước 5: Cài `GW2-Maps.apk` -> mở app, cấp quyền Vị trí -> bấm START -> copy địa chỉ `http://<IP-ĐT>:8765`.
- Bước 6: Mở `http://<IP-ĐT>:8765` trên Internet của đồng hồ -> thêm vào Bookmark.
- Đi đường (4G): Bật 4G + Hotspot trên điện thoại, nối Wi-Fi đồng hồ vào Hotspot (Always on) -> mở IP mới và thêm vào Bookmark.

---

## Cấu trúc mã nguồn

- `gw2-mobile/` — Ứng dụng Android (Kotlin + HTTP server `:8765`, bản đồ OSM/Google, tìm kiếm Photon + Nominatim, chỉ đường OSRM/Google, lịch sử 30 địa điểm, yêu thích, mô phỏng chạy).
- `gw2-watch/` — Giao diện web tròn `360×360` cho trình duyệt Samsung Internet trên đồng hồ (Gradle tự nhúng vào APK khi build).

## Build từ mã nguồn

```bash
cd gw2-mobile
./gradlew assembleDebug
```

File APK xuất ra tại `gw2-mobile/app/build/outputs/apk/debug/app-debug.apk`.
*(Tuỳ chọn: thêm `GOOGLE_MAPS_API_KEY=...` vào `gw2-mobile/local.properties` nếu muốn dùng Google Maps/Places.)*
