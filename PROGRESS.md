# PROGRESS — Justin TV Rust (`v3.0.0`)

## Trạng thái hiện tại
- **Hoàn thành Pha 1 → Pha 4 (Build & Kiểm chứng APK hoàn tất):** Đã hoàn thiện lõi Rust `justin_core` (`libjustin_core.so`), giao diện Android TV Native 100% Kotlin `0% WebView` (`vn.justindo.tv`), bộ test Rust + Kotlin, đóng gói và ký số `C:\Users\Phuc\Downloads\justin-tv-rust.apk` (`CN=Justin Do`).
- **Trạng thái TV qua ADB (`2026-12-17` — `v3.2.0`):**
  - **FPT Play Box + (`192.168.1.22:5555`, ES 3.2):** Đã cài và nghiệm thu **`v3.2.0`** (`vn.justindo.tv`, `versionCode=30200`, ký `CN=Justin Do`).
  - **Đồng bộ 100% Đa Ngôn Ngữ (`vi`, `en`, `ko`, `ja`, `zh`):**
    - Lõi Rust (`rust-core/src/i18n.rs`, `text_vi.rs`, `catalog_home.rs`, `stream_resolver.rs`, `subtitles.rs`, `jni_bridge.rs`): đồng bộ `set_language` RPC, tiêu đề song ngữ, tên hàng phim, thể loại (`Discover` + `Spotlight` + `Detail`), phụ đề ưu tiên theo ngôn ngữ UI, nhãn nguồn phát (`Instant CDN` / `seeders` / `BEST PICK`), tự động bồi đắp metadata `Spotlight` & `Detail` (`TMDB vi-VN` ↔ `Cinemeta en`).
    - Giao diện Android TV + Trình phát (`I18n.kt`, `MainActivity`, `SettingsDialog`, `AddonsDialog`, `LoginView`, `HomeView`, `DetailActivity`, `DiscoverView`, `LibraryView`, `SearchView`, `PlayerActivity`, `PlayerControls`, `SoundMode`, `TorrentEngine`, `PlaybackBus`): dịch toàn bộ 100%, chuyển ngôn ngữ tức thì trong `Cài Đặt` không chạy lại Intro, giọng nói tự chuyển locale (`vi-VN` / `en-US` / `ko-KR` / `ja-JP` / `zh-CN`).
  - **Kiểm chứng:** `cargo fmt --check`, `cargo clippy --all-targets -- -D warnings` (`0`), `cargo test` (`15/15 passed`), `.\gradlew.bat test assembleRelease` xanh 100%, `0` crash trên TV thật khi chuyển `vi` ↔ `en` ↔ `vi`.
  - **TV TCL:** Đang tắt/offline trên mạng LAN.

## Đã xong
- [x] **Pha 1:** Bộ tài liệu [SPEC.md](file:///C:/Users/Phuc/.gemini/antigravity/scratch/justin-tv-rust/SPEC.md), [DESIGN.md](file:///C:/Users/Phuc/.gemini/antigravity/scratch/justin-tv-rust/DESIGN.md), [CONSTRAINTS.md](file:///C:/Users/Phuc/.gemini/antigravity/scratch/justin-tv-rust/CONSTRAINTS.md).
- [x] **Pha 2 (`rust-core/`):** `auth_cloud.rs`, `catalog_home.rs` (kèm tự nhảy tập `>= 90%`), `stream_resolver.rs`, `hls_adblock.rs`, `subtitles.rs`, `text_vi.rs`, `jni_bridge.rs`.
  - `cargo fmt --check`: đạt (0 lỗi).
  - `cargo clippy --all-targets -- -D warnings`: đạt (0 cảnh báo, 0 `#[allow(`).
  - `cargo test`: `10 passed; 0 failed`.
  - `cargo ndk --platform 24 -t armeabi-v7a -t arm64-v8a`: xuất `libjustin_core.so` cho cả `armeabi-v7a` và `arm64-v8a`.
- [x] **Pha 3 (`android-tv/`):**
  - Core & Player: `JustinApp.kt`, `GpuProfile.kt` (`RGB_565` trên ES 2.0 / `ARGB_8888` trên ES 3.2), `JustinCore.kt`, `Models.kt`, `Intro.kt`, `PlayerLauncher.kt`, `PlayerActivity.kt`, `PlayerControls.kt`, `HlsAdFilter.kt`, `TorrentEngine.kt`, `WatchNext.kt`.
  - Giao diện Native TV (`0% WebView`): `UiStyles.kt`, `LoginView.kt`, `HomeView.kt`, `DetailActivity.kt`, `DiscoverView.kt`, `LibraryView.kt`, `SearchView.kt`, `SettingsDialog.kt`, `MainActivity.kt`.
- [x] **Pha 4 (Kiểm chứng):**
  - Rà soát mã nguồn: `0` dòng `android.webkit.WebView`, `0` dòng `androidx.webkit`, `0` dòng `[DEBUG-`, `0` dòng `#[allow(`.
  - `.\gradlew.bat test assembleRelease`: `BUILD SUCCESSFUL` (bao gồm `JustinJsonContractTest`).
  - `apksigner.bat verify --print-certs`: hợp lệ với `CN=Justin Do, OU=Home, O=Justin, L=HCM, ST=HCM, C=VN`.
  - File đầu ra: `C:\Users\Phuc\Downloads\justin-tv-rust.apk` (`42,057,048 bytes`, chứa `lib/armeabi-v7a/libjustin_core.so` và `lib/arm64-v8a/libjustin_core.so`).

## Lệnh cài song song ngay khi bật TV
```powershell
C:\Users\Phuc\AppData\Local\Android\Sdk\platform-tools\adb.exe connect 192.168.1.147:5555
C:\Users\Phuc\AppData\Local\Android\Sdk\platform-tools\adb.exe -s 192.168.1.147:5555 install -r "C:\Users\Phuc\Downloads\justin-tv-rust.apk"
```
(Thay `192.168.1.147:5555` bằng `192.168.1.138:5555` cho FPT Play Box +.)
