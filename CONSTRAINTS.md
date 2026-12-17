# CONSTRAINTS — Justin TV Rust (`v3.0.0`)

## Lệnh phải xanh trước khi bàn giao
### 1. Lõi Rust (`rust-core/`)
- Format check: `cargo fmt --check`
- Lint chặt: `cargo clippy --all-targets -- -D warnings`
- Unit & Integration test: `cargo test`
- Cross-compile Android NDK: `cargo ndk -t armeabi-v7a -t arm64-v8a -o ../android-tv/app/src/main/jniLibs build --release`

### 2. Ứng dụng Android TV (`android-tv/`)
- Unit test Kotlin: `.\gradlew.bat test`
- Build Release APK: `.\gradlew.bat assembleRelease`
- Kiểm chứng chữ ký: `apksigner.bat verify --print-certs justin-tv-rust.apk` (`CN=Justin Do`)

### 3. Kiểm chứng không WebView & Nghiệm thu trên TV thật
- Kiểm tra mã nguồn: không tồn tại `android.webkit.WebView` trong `android-tv/`.
- Nghiệm thu qua ADB trên TV TCL (`Mali-470`) và FPT Play Box + (`Mali-G31`):
  - `dumpsys meminfo vn.justindo.tv`: `TOTAL PSS <= 110 MB` trên TV TCL.
  - `ps -A | grep webview`: tiến trình app không gắn `webview:sandboxed_process0`.
  - Lướt D-pad 20 nhịp, phát thử `KKPhim` + `Torrentio`, kiểm tra đồng bộ phút xem 2 chiều lên Stremio Cloud, `0` crash trong `logcat -d -s AndroidRuntime:E`.

## Không được hạ chuẩn
- Cấm thêm `#[allow(dead_code)]` / `#[allow(warnings)]` che lỗi clippy hay bỏ qua bài test.
- Cấm dùng `android.webkit.WebView` dưới bất kỳ hình thức nào trong V1.
- Cấm tự ý cài lên TV đang phát phim (`PlayerActivity`) hoặc ghi đè mã gói `com.notdxbi.dxbi.tv`.
- Mọi thao tác đọc/ghi tệp trên Windows PowerShell 5.1 dùng UTF-8 không BOM và `;` nối lệnh kèm kiểm tra `$LASTEXITCODE`.
