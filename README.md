# Galaxy Watch Active 2 Maps (`galaxy-watch-active2`)

Bộ source cho **Samsung Galaxy Watch Active 2 (Tizen OS, màn hình tròn 360×360)** gồm 2 thành phần:

1. **`android-companion/`** — Ứng dụng Android (APK):
   - Tích hợp **Google Maps Platform** (Map Tiles API 2D, Places Autocomplete/Details, Routes API v2) & fallback OSM.
   - Chạy HTTP server nội bộ (`:8765`) phát ảnh bản đồ `360×360` JPEG + thông tin rẽ từng bước (`turnText`, `streetText`, khoảng cách/thời gian).
   - Đóng gói sẵn `osm_map_tizen.wgt` vào `assets/` và tích hợp **SDB-over-Wi-Fi Installer** (cổng `26101`) để đẩy & cài `.wgt` trực tiếp từ điện thoại lên đồng hồ.
2. **`tizen-watchapp/`** — Ứng dụng Tizen Web App (`.wgt`):
   - Giao diện tròn `360×360` tối ưu cho Galaxy Watch Active 2.
   - Hỗ trợ vòng xoay cảm ứng (**Touch Bezel** `rotarydetent`) để zoom +/- gửi lệnh ngược về điện thoại.

---

## 1. Build Watch App (`.wgt`)

```bash
cd tizen-watchapp
./build_wgt.sh
```

> **Lưu ý quan trọng về Tizen Certificate:**  
> Samsung Galaxy Watch Active 2 **yêu cầu** file `.wgt` phải được ký bằng **Author Certificate + Distributor Certificate** có chứa **DUID** của chính chiếc đồng hồ đó, nếu không `pkgcmd` sẽ từ chối cài (`AUTHOR_CERT_NOT_MATCH` / `DISTRIBUTOR_CERT_NOT_MATCH`).  
> Khi phát triển thực tế trên đồng hồ thật:
> 1. Cài **Tizen Studio** (Certificate Manager + Wearable 5.5).
> 2. Bật **Developer Options** trên đồng hồ (*Settings → About watch → Software → chạm 5 lần vào Software version*) và bật **Debugging = ON**.
> 3. Tạo Samsung Tizen Certificate gắn DUID đồng hồ, rồi chạy `./build_wgt.sh` (khi có `tizen` CLI, script tự động `tizen package -t wgt` kèm chữ ký).

---

## 2. Build Android Companion APK

Kiểm tra `android-companion/local.properties` đã có `sdk.dir` và `GOOGLE_MAPS_API_KEY`:

```bash
cd android-companion
./gradlew assembleDebug
```

File APK xuất ra tại:  
`android-companion/app/build/outputs/apk/debug/app-debug.apk`

---

## 3. Cài `.wgt` lên Galaxy Watch Active 2 & sử dụng

1. Kết nối điện thoại Android và Galaxy Watch Active 2 vào **cùng mạng Wi-Fi**.
2. Trên đồng hồ: bật **Debugging** trong Developer Options và xem địa chỉ IP Wi-Fi của đồng hồ.
3. Mở app **GW2 Maps** trên Android → bấm **Watch** → nhập IP của đồng hồ → bấm **Cài .wgt lên Watch (Wi-Fi SDB)** (hoặc cài từ máy tính qua `sdb connect <watch-ip>:26101 && sdb install tizen-watchapp/dist/osm_map_tizen.wgt`).
4. Mở app **GW2 Maps** trên đồng hồ, bấm **Nhập IP ĐT** (hiển thị trong mục **Watch** trên điện thoại, cổng `8765`), rồi bấm **Gửi lên Watch** trên điện thoại.
