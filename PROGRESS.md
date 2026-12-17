# PROGRESS — Justin TV Rust (`v3.4.0`)

## Trạng thái hiện tại (`2026-12-17`)
- **Hoàn thành nâng cấp toàn diện `v3.4.0` (`versionCode=30400`)** — đã biên dịch `libjustin_core.so` (`armeabi-v7a` + `arm64-v8a`), đóng gói ký số `CN=Justin Do` tại [justin-tv-rust.apk](file:///C:/Users/Phuc/Downloads/justin-tv-rust.apk) (`43,106,661 bytes`), cài đặt và nghiệm thu bằng mắt thật (Vision QA) trên **FPT Play Box + (`192.168.1.22:5555`)**.
- **TV TCL (`192.168.1.135:5555`):** Đang tắt/offline trên mạng LAN (có thể cài song song ngay khi bật TV bằng lệnh bên dưới).

## Tổng hợp thay đổi đã hoàn thiện & kiểm chứng (`v3.4.0`)
- [x] **Bước 0 — Baseline & An toàn Git:** Tạo `.gitignore` chặn `target/`, `jniLibs/`, `.gradle/`, `.kotlin/`, `build/`, `keystore.properties`, `*.jks`, `*.apk`, `.env*`; khởi tạo Git repo sạch (`0` secret trong `git ls-files`).
- [x] **Pha 1 — Chống trộn ngôn ngữ Spotlight 100% & Phụ đề 0ms:**
  - [translator.rs](file:///C:/Users/Phuc/.gemini/antigravity/scratch/justin-tv-rust/rust-core/src/translator.rs): Chuyển Google GTX sang `HTTP POST` (`url::form_urlencoded`), tách dịch độc lập từng thẻ Spotlight (`translate_card_pair`, `Semaphore(2)`), lọc ký tự đặc thù tiếng Việt (`VI_UNIQUE`) tránh nhầm dấu Tây Ban Nha/Pháp (`José`, `día`), viết hoa đầu tiêu đề (`capitalize_title`), **cache dịch bền vững trên đĩa** (`files/cache/translations.json`), ngắt mạch 10 phút khi GTX trả `429/sorry` và **tự động chuyển dự phòng sang MyMemory Neural MT** (`Autodetect|{tl}`).
  - [catalog_home.rs](file:///C:/Users/Phuc/.gemini/antigravity/scratch/justin-tv-rust/rust-core/src/catalog_home.rs): Dịch đồng bộ Spotlight, Top 10, Detail, Discover và 20 tập đầu qua đủ 5 ngôn ngữ (`vi`, `en`, `ko`, `ja`, `zh`), lọc bỏ `N/A`/`0.0` khỏi `imdbRating`.
  - [PlayerActivity.kt](file:///C:/Users/Phuc/.gemini/antigravity/scratch/justin-tv-rust/android-tv/app/src/main/java/vn/justindo/tv/player/PlayerActivity.kt) & [PlayerLauncher.kt](file:///C:/Users/Phuc/.gemini/antigravity/scratch/justin-tv-rust/android-tv/app/src/main/java/vn/justindo/tv/player/PlayerLauncher.kt): Đẩy `score` phụ đề từ Rust sang Player, `targetSubAppLang()` bám theo cài đặt phụ đề, âm thầm tiền dịch phụ đề AI chuẩn 0ms nền khi chưa có track nhúng/khớp bản rip (`score < 1200`), reset lệch phụ đề `0 ms` khi đổi track, tự tắt phụ đề rời trên KKPhim Vietsub cứng.
  - [TorrentEngine.kt](file:///C:/Users/Phuc/.gemini/antigravity/scratch/justin-tv-rust/android-tv/app/src/main/java/vn/justindo/tv/player/TorrentEngine.kt): Giữ nguyên cửa sổ trượt an toàn `96 MB` + 5 DHT bootstrap nodes + `computeOpenSubtitlesHash`, bổ sung `file_pool_size = 16`, `max_out_request_queue = 200` (không dùng `fallocate` punch-hole gây hỏng bitmap libtorrent4j).
- [x] **Pha 2 — 3 Deep Module lõi Rust (`< 400` dòng/file):**
  - [disk_cache.rs](file:///C:/Users/Phuc/.gemini/antigravity/scratch/justin-tv-rust/rust-core/src/disk_cache.rs): Stale-While-Revalidate JSON nguyên tử (`.tmp` + `rename`) cho `home_{lang}.json` (soft TTL 15 phút / stale 24 giờ) và `detail_{id}_{lang}.json` (TTL 6 giờ, RAM LRU 24, tối đa 60 file đĩa, `in_flight` guard chống gọi trùng); luôn làm mới `in_library` và tiến độ `resume` từ `AuthCloud`.
  - [doh_resolver.rs](file:///C:/Users/Phuc/.gemini/antigravity/scratch/justin-tv-rust/rust-core/src/doh_resolver.rs): DNS-over-HTTPS Fallback (`reqwest::dns::Resolve`) ưu tiên DNS hệ thống IPv4-first → dự phòng `1.1.1.1/dns-query` → `8.8.8.8/resolve`, cache IP 10 phút chống nhà mạng VN chặn tên miền.
  - [skip_segments.rs](file:///C:/Users/Phuc/.gemini/antigravity/scratch/justin-tv-rust/rust-core/src/skip_segments.rs): Tích hợp API Skip Intro / Recap / Credits sống (`api.introdb.app/segments` → `api.theintrodb.org/v2/media`, timeout cứng `2.5s`), gọi song song cùng phụ đề không làm chậm lúc mở phim.
- [x] **Pha 3 — 3 Deep Module Android TV & Trải nghiệm Rạp chiếu:**
  - [DetailPrefetcher.kt](file:///C:/Users/Phuc/.gemini/antigravity/scratch/justin-tv-rust/android-tv/app/src/main/java/vn/justindo/tv/ui/DetailPrefetcher.kt): Tự nạp trước chi tiết phim sau khi dừng remote `650 ms` trên thẻ ở `HomeView` / `DiscoverView` (tự tắt trên GPU Ultra-Lite).
  - [DisplayFrameRate.kt](file:///C:/Users/Phuc/.gemini/antigravity/scratch/justin-tv-rust/android-tv/app/src/main/java/vn/justindo/tv/player/DisplayFrameRate.kt) & HDMI Passthrough trong `PlayerActivity.kt`: Khớp tần số quét rạp `23.976/24/50/59.94 Hz` (`Surface.setFrameRate` API 30+ / `preferredDisplayModeId` API 24–29) + xuất âm thanh vòm HDMI (cả 2 mặc định TẮT, bật trong nhóm **Trình phát & Rạp chiếu** của `SettingsDialog.kt`).
  - [TvChannelSync.kt](file:///C:/Users/Phuc/.gemini/antigravity/scratch/justin-tv-rust/android-tv/app/src/main/java/vn/justindo/tv/player/TvChannelSync.kt): Đồng bộ kênh **Justin TV · TOP 10 Hôm Nay** lên màn hình chính Android TV (`androidx.tvprovider:tvprovider:1.0.0`) kèm kiểm tra chặt deep-link `justintv://detail/{type}/{id}`.
  - [HomeView.kt](file:///C:/Users/Phuc/.gemini/antigravity/scratch/justin-tv-rust/android-tv/app/src/main/java/vn/justindo/tv/ui/HomeView.kt): Nạp Home tức thì từ SWR cache (`loadHomeCached()`), chỉ cập nhật lại khi chữ ký dữ liệu đổi và giữ nguyên vị trí cuộn khi quay lại từ Chi tiết.
- [x] **Pha 4 & Pha 5 — Kiểm định & Nghiệm thu Vision trên FPT Play Box + (`192.168.1.22:5555`):**
  - Rust: `cargo fmt --check` đạt, `cargo clippy --all-targets -- -D warnings` đạt (`0` cảnh báo, `0` `#[allow(`), `cargo test` đạt **`26/26 passed`**.
  - Android: `.\gradlew.bat test assembleRelease` đạt (`BUILD SUCCESSFUL`, `0` cảnh báo Kotlin, `0` dòng `WebView`, `0` `[DEBUG-`), `apksigner verify` hợp lệ `CN=Justin Do`.
  - TV thật (`vn.justindo.tv`, `versionCode=30400`, `versionName=3.4.0`):
    - Khởi động lạnh: **`641 ms`** (`skipIntro=true`), RAM **`118–132 MB` (`TOTAL PSS`)**, **`0`** tiến trình WebView, **`0`** crash (`logcat -b crash -d` & `AndroidRuntime:E` sạch).
    - Vision xác minh: Tiếng Việt (`Ngày tồi tệ`, `Người Nhện: Khởi Đầu Mới`, `Thay mặt người khác` qua MyMemory khi GTX 429, `Súng rỗng`, `Tantara: Chậm Mà Mãnh Liệt` — 0 còn `★ N/A IMDb`), Tiếng Hàn (`나쁜 날`, `쿵치앙` — 0 trộn tiếng Anh), Tiếng Anh (`Bad Day`, Discover `All / Action / Fantasy / History` — 0 còn `Phim Giả Tượng`), chuyển ngược Tiếng Việt mở `< 2s` từ SWR cache, phát thực tế nguồn **Torrentio 1080p HEVC x265 5.1 (2.02 GB)** thành công (`dhtNodes=113`).

## Lệnh cài song song lên TV TCL khi bật nguồn
```powershell
C:\Users\Phuc\AppData\Local\Android\Sdk\platform-tools\adb.exe connect 192.168.1.135:5555
C:\Users\Phuc\AppData\Local\Android\Sdk\platform-tools\adb.exe -s 192.168.1.135:5555 install -r "C:\Users\Phuc\Downloads\justin-tv-rust.apk"
```
