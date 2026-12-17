# Justin TV Rust (`v3.0.0`) — SPEC

## Mục tiêu V1 (1 câu)
Xây dựng ứng dụng xem phim Android TV thuần Native kết hợp lõi xử lý Rust (`libjustin_core.so`), loại bỏ 100% Android System WebView để đạt mức RAM `≤ 110 MB`, lướt phím D-pad `60 FPS` trên cả TV yếu (`Mali-470` OpenGL ES 2.0) lẫn Box mạnh (`Mali-G31` OpenGL ES 3.2), cài song song qua mã gói `vn.justindo.tv`.

---

## Người dùng và luồng cốt lõi
1. **Người dùng chính:** Người dùng Android TV / Google TV điều khiển hoàn toàn bằng remote D-pad (hỗ trợ cả TV phổ thông RAM 1.5–2 GB chip ES 2.0 và Android TV Box mạnh).
2. **Luồng cốt lõi:**
   - Mở app → Intro 38 dãy đèn + âm thanh Ta-Dum → kiểm tra phiên Stremio Cloud (`auth_cloud`).
   - Nếu chưa đăng nhập → màn hình Đăng nhập tài khoản Stremio (email/password).
   - Nếu đã đăng nhập → đồng bộ Add-on + thư viện từ Stremio Cloud → hiển thị Trang Chủ (`Spotlight` + `Tiếp tục xem` + `TOP 10 Phim lẻ / Phim bộ tại Việt Nam hôm nay` + các hàng `KKPhim`, `TMDB vi-VN`, `Netflix`, `K-Drama`, `Anime`).
   - Chọn phim → màn hình Chi Tiết (chọn mùa/tập, chọn nguồn phát hoặc bấm `Phát nhanh`) → mở `PlayerActivity` (ExoPlayer + FFmpeg Dolby/DTS + `libtorrent4j` + phụ đề `Sẵn trong phim / Rời` + lọc quảng cáo `.m3u8` + chọn tập cùng nguồn + chỉnh lệch phụ đề `±0.25s / ±1.0s`).
   - Trong lúc xem, khi `Pause` / `Home` / tắt TV, và khi thoát phim → ghi nhận phút xem và đẩy thẳng lên Stremio Cloud (`datastorePut`) để TV khác mở lên nhận đúng tiến độ ngay lập tức.

---

## Thuật ngữ (Glossary)
- **`justin_core` (`libjustin_core.so`):** Thư viện Rust biên dịch thành shared library JNI cho `armeabi-v7a` và `arm64-v8a`.
- **Deep Module:** Module ẩn toàn bộ chi tiết phức tạp (HTTP, retry, parse, thuật toán xếp hạng, cache) sau một ranh giới hàm đơn giản.
- **Profile `ES 2.0` (`LOW_GPU`):** Thiết bị có `reqGlEsVersion < 0x30000` (như TV TCL `Mali-470`).
- **Profile `ES 3.2` (`FULL_GPU`):** Thiết bị có `reqGlEsVersion >= 0x30000` (như FPT Play Box + `Mali-G31`).
- **`Phát nhanh` (Quick-Play):** Cơ chế chấm điểm và tự chọn nguồn tối ưu nhất (ưu tiên CDN nhanh, không quảng cáo hoặc Torrent nhiều seeder phù hợp phần cứng).

---

## Nguồn chân lý dữ liệu và auth (chỉ một)
- **Nguồn chân lý duy nhất cho tài khoản, Add-on và tiến độ xem:** **Stremio Cloud API** (`https://api.strem.io/api/...`: `login`, `getUser`, `addonCollectionGet`, `datastoreGet`, `datastorePut`), do module `auth_cloud` trong Rust sở hữu duy nhất.
- **Bộ nhớ đệm cục bộ (`EncryptedSharedPreferences` / file JSON nội bộ của `rust-core`):** Chỉ lưu `authKey`, hồ sơ `user`, ảnh chụp `addons` và cache metadata/library tạm để hiển thị tức thì khi mở app (stale-while-revalidate), luôn đồng bộ lại với Stremio Cloud. Không lưu hai trạng thái tiến độ tách rời nhau giữa UI và Core.

---

## Kiến trúc 3 tầng (Deep Modules)

### Tầng 1 & 2 — Lõi Rust (`rust-core/`, crate `justin_core`)
Sử dụng `tokio` (multi-thread runtime dùng chung), `reqwest` (`rustls-tls`, `gzip`, `json`), `serde` / `serde_json`, `jni`, `regex` / `once_cell`:

1. **`auth_cloud`:**
   - Đăng nhập Stremio (`login`), kiểm tra phiên (`getUser`), kéo & sắp xếp Add-on (`addonCollectionGet`).
   - Đọc/ghi thư viện và phút xem 2 chiều trực tiếp qua `datastoreGet` / `datastorePut` (`collection: "libraryItem"`), bảo toàn `timeOffset`, `duration`, `video_id`, `flaggedWatched`, `lastWatched` theo chuẩn Stremio.
2. **`catalog_home`:**
   - Gọi song song các catalog từ danh sách Add-on của tài khoản (có timeout & cô lập lỗi từng Add-on).
   - Dựng `Spotlight` (5–10 phim thịnh hành, lọc bỏ stub/placeholder, chạy `clean_display_title` chuẩn NFC bỏ chuỗi ghép song ngữ lê thê).
   - Dựng `Tiếp tục xem` (khử trùng lặp theo series, tự nhảy tập kế tiếp khi đã xem `≥ 90%`), `TOP 10 Phim lẻ tại Việt Nam hôm nay`, `TOP 10 Phim bộ tại Việt Nam hôm nay`, và các hàng danh mục bên dưới (`KKPhim`, `TMDB vi-VN`, `Netflix`, `K-Drama`, `Anime`).
3. **`stream_resolver`:**
   - Truy vấn song song mọi Add-on nguồn (`/stream/{type}/{id}.json`) + bộ giải mã trực tiếp `PhimAPI / KKPhim CDN` (khớp IMDb/TMDB + tên chuẩn hóa + `Mùa/Phần`, tuyệt đối không cache lỗi mạng tạm thời).
   - Thuật toán chấm điểm `Phát nhanh` (Quick-Play): ưu tiên nguồn sạch quảng cáo, CDN phản hồi ngay (`KKPhim`), hoặc Torrent nhiều seeder khỏe phù hợp thiết bị.
4. **`hls_adblock`:**
   - Bộ lọc cắt quảng cáo `.m3u8` 2 lớp viết bằng Rust: phát hiện khối `#EXT-X-DISCONTINUITY`, khối `METHOD=NONE`, đoạn URL quảng cáo (`convertv7`/cluster lạ), đồng thời khôi phục chính xác `#EXT-X-KEY` (`AES-128`) và `#EXT-X-MAP` cho phần phim chính sau quảng cáo.
5. **`subtitles`:**
   - Truy vấn song song các Add-on phụ đề (`/subtitles/{type}/{id}.json`), hợp nhất với phụ đề `Sẵn trong phim` và xếp hạng theo thứ tự: `Sẵn trong phim` → `SubSense / SubDL / SubSource` → `OpenSubtitles v3` → khác; giữ tối đa **10 bản Tiếng Việt** + **3 bản Tiếng Anh**.
6. **`jni_bridge`:**
   - Cửa giao tiếp JNI duy nhất nối Kotlin với Rust, bọc `std::panic::catch_unwind` để không bao giờ gây sập tiến trình Android.
   - Đóng gói mọi xử lý nghiệp vụ thuần Rust để test `100%` bằng `cargo test` trên Windows trước khi biên dịch `.so`.

### Tầng 3 — Giao diện & Trình phát Android TV Native (`android-tv/`, Kotlin, 0% WebView)
1. **UI Android TV Native (`RecyclerView` + Custom View tăng tốc phần cứng `hwui`):**
   - Hoàn toàn không dùng `android.webkit.WebView` (tương thích 100% cả OpenGL ES 2.0 lẫn 3.2).
   - Tự động phát hiện GPU qua `ActivityManager.deviceConfigurationInfo.reqGlEsVersion`:
     - `< 0x30000` (`ES 2.0` — TV TCL `Mali-470`): dùng bảng màu `RGB_565` cho ảnh poster/backdrop, tải ảnh `w342`/`w780`, tắt chuyển động phóng to/bóng đổ, Spotlight 5 slide không tự xoay.
     - `>= 0x30000` (`ES 3.2` — FPT Play Box + `Mali-G31`): dùng `ARGB_8888`, tải ảnh `w500`/`w1280`, hiệu ứng chuyển cảnh mượt, Spotlight 10 slide tự xoay.
2. **Trình phát Native kế thừa từ hệ thống đã kiểm chứng:**
   - `Intro` (38 dãy đèn + âm thanh Ta-Dum), `PlayerActivity` (Media3 ExoPlayer + Jellyfin FFmpeg giải mã Dolby/DTS + `TorrentEngine` `libtorrent4j` + chọn tập cùng nguồn ngay trong player + chỉnh lệch phụ đề `±0.25s / ±1.0s` + `WatchNext`).
   - Đẩy tiến độ xem thẳng xuống `justin_core` (`library_save_progress`) mỗi `25s`, ngay khi `onPause` (Pause / Home / tắt TV), và khi đóng trình phát.

---

## Schema / JNI API Contract

### Entrypoint JNI duy nhất (package `vn.justindo.tv.core`)
- `external fun nativeInit(dataDir: String, isLowGpu: Boolean): String`
- `external fun nativeCall(requestJson: String): String`

### Cấu trúc JSON chuẩn
- **Request:** `{ "cmd": "<tên_lệnh>", "payload": { ... } }`
- **Response:** `{ "ok": true, "data": ... }` hoặc `{ "ok": false, "error": { "code": "...", "message": "..." } }`

| Lệnh `cmd` | `payload` đầu vào | `data` trả về |
| :--- | :--- | :--- |
| `auth_status` | `{}` | `{ "loggedIn": bool, "email": string?, "avatar": string? }` |
| `auth_login` | `{ "email": string, "password": string }` | `{ "loggedIn": true, "email": string }` |
| `auth_logout` | `{}` | `{ "loggedIn": false }` |
| `home_load` | `{ "forceRefresh": bool }` | `{ "spotlight": [...], "continueWatching": [...], "top10Movies": [...], "top10Series": [...], "rows": [...] }` |
| `detail_load` | `{ "type": "movie"\|"series", "id": string }` | `{ "meta": {...}, "episodes": [...], "resume": { "videoId": string, "timeOffset": number, "duration": number }? }` |
| `streams_load` | `{ "type": string, "id": string, "videoId": string }` | `{ "quickPick": Stream?, "streams": [...] }` |
| `hls_clean` | `{ "url": string }` | `{ "cleanUrl": string, "playlist": string?, "removedSegments": number }` |
| `subtitles_load` | `{ "type": string, "id": string, "videoId": string, "streamSubs": [...] }` | `{ "subtitles": [{ "url", "lang", "label", "source", "start" }] }` |
| `search_query` | `{ "query": string }` | `{ "movies": [...], "series": [...] }` |
| `discover_load` | `{ "catalogIdx": number, "genre": string?, "skip": number }` | `{ "catalogs": [...], "items": [...] }` |
| `library_load` | `{ "type": string? }` | `{ "items": [...] }` |
| `library_save_progress` | `{ "itemId": string, "type": string, "name": string, "poster": string, "videoId": string, "timeOffset": number, "duration": number, "ended": bool }` | `{ "synced": bool, "timeOffset": number }` |

---

## Ma trận màn hình × State × Lỗi

| Màn hình | Dữ liệu | Hành động chính | Trạng thái Rỗng / Đang tải / Lỗi |
| :--- | :--- | :--- | :--- |
| **Intro** | Khởi tạo `nativeInit` + kiểm tra phiên | Cross-fade vào Home / Login | Tối đa 4.5s; bấm phím bất kỳ bỏ qua ngay |
| **Đăng nhập** | `auth_login` | Nhập email/mật khẩu qua bàn phím TV | Loading nút; báo lỗi tiếng Việt rõ ràng nếu sai mật khẩu/mất mạng |
| **Trang Chủ** | `home_load` | D-pad lướt Spotlight, `Tiếp tục xem`, `TOP 10`, các hàng phim | Skeleton tối giản khi tải; nếu mạng lỗi giữ cache gần nhất + nút `Thử lại` |
| **Chi Tiết Phim** | `detail_load`, `streams_load` | `Phát nhanh`, chọn tập, chọn nguồn | Shimmer danh sách nguồn; rỗng báo `"Chưa có nguồn phát cho tập này"` |
| **Khám Phá & Thư Viện** | `discover_load`, `library_load` | Lọc danh mục/thể loại, mở phim đã lưu | Trạng thái rỗng có hướng dẫn rõ ràng bằng tiếng Việt |
| **Tìm Kiếm** | `search_query` | Tìm bằng giọng nói `vi-VN` hoặc nhập phím | Chờ 350ms debounce; rỗng báo `"Không tìm thấy kết quả phù hợp"` |
| **Trình Phát (`PlayerActivity`)** | `hls_clean`, `subtitles_load`, `library_save_progress` | Phát ExoPlayer/Torrent, chọn tập cùng nguồn, chỉnh lệch phụ đề | Nguồn Torrent 0 seed báo rõ `"Nguồn này hiện không có người chia sẻ. Bấm ← để chọn nguồn khác"`; lỗi nguồn đề xuất chuyển nguồn khác |
| **Cài Đặt** | Cấu hình thiết bị & tài khoản | Xem thông số GPU (`ES 2.0` / `ES 3.2`), đăng xuất, làm mới Add-on | Hiện rõ profile phần cứng đang tự áp dụng |

---

## Ngoài phạm vi V1 (để V2)
- **Watch Party xem chung nhiều phòng** (WebSocket sync phòng xem chung — tách riêng cho V2 để V1 tập trung độ mượt TV).
- **Ứng dụng Mobile / iOS IPA / Tauri Desktop** (V1 ưu tiên hoàn thiện triệt để bản Android TV `vn.justindo.tv`).
- **Tải phim offline trên điện thoại** (chỉ dành cho thiết bị di động ở V2).

---

## Tiêu chí nghiệm thu
1. **0% WebView:** `0` dòng import `android.webkit.WebView` trong toàn bộ `android-tv/`; khi chạy trên TV TCL không tồn tại tiến trình `webview:sandboxed_process0`.
2. **Nhẹ RAM & Mượt trên TV TCL:** Tổng RAM (`TOTAL PSS`) khi duyệt Trang Chủ trên TV TCL `≤ 110 MB` (giảm ≥ 3 lần so với bản WebView); lướt 20 nhịp D-pad liên tiếp mượt mà không khựng dài hay crash.
3. **Đầy đủ tính năng cốt lõi:** Đăng nhập Stremio Cloud, Spotlight, `Tiếp tục xem`, `TOP 10` VN, `KKPhim` + `Torrentio`, `Phát nhanh`, lọc quảng cáo `.m3u8`, phụ đề `Sẵn trong phim / Rời` + chỉnh lệch `±0.25s / ±1.0s`, chọn tập trong player, tìm kiếm giọng nói `vi-VN`.
4. **Đồng bộ phút xem 2 chiều chính xác:** Xem trên TV TCL (`Pause`/`Back`/tắt TV) đẩy lên Cloud và mở trên FPT Play Box + nhận đúng vị trí đang xem (và ngược lại).
5. **Chạy song song an toàn:** Cài bằng mã gói `vn.justindo.tv`, không ghi đè hay làm mất bản Justin TV `v2.38` đang dùng.
