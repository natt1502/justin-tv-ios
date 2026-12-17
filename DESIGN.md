# Justin TV Rust (`v3.0.0`) — DESIGN

## Hướng thẩm mỹ
**Netflix Cinematic 10-Foot TV UI** — nền đen OLED sâu, hình ảnh poster/backdrop làm chủ đạo, chữ trắng tương phản cao, điều hướng hoàn toàn bằng phím D-pad dễ nhìn từ khoảng cách 3 mét.

---

## Token màu Dark Mode (chuẩn 10-foot & vượt tương phản WCAG AAA)

| Token | Giá trị Hex | Mục đích |
| :--- | :--- | :--- |
| `bg_canvas` | `#0B0B0D` | Nền chính toàn màn hình (không dùng gradient nặng nền) |
| `bg_surface` | `#16161B` | Nền thẻ phim, hộp thoại, panel chọn nguồn/tập |
| `bg_elevated` | `#22222A` | Nền nút phụ, mục đang hover/focus nhẹ |
| `accent_red` | `#E50914` | Thương hiệu `JUSTIN DO`, huy hiệu `TOP 10`, thanh tiến trình đã xem, gạch chân tab |
| `text_primary` | `#FFFFFF` | Tiêu đề phim, nút chính, văn bản chính (tương phản `> 17:1` trên `#0B0B0D`) |
| `text_secondary` | `#B3B3BE` | Mô tả, thể loại, thông tin phụ (tương phản `> 8.5:1` trên `#0B0B0D`) |
| `focus_ring` | `#FFFFFF` | Viền chọn D-pad sắc nét `3dp` |
| `imdb_gold` | `#F5C518` | Nhãn điểm IMDb |

---

## Typography & Khoảng cách
- **Wordmark `JUSTIN DO` & Số thứ hạng `TOP 10`:** Font `Bebas Neue` (`bebas_neue.ttf`).
- **Toàn bộ chữ Tiếng Việt có dấu:** `sans-serif` / `sans-serif-medium` hệ thống Android (đảm bảo hiển thị chuẩn Unicode NFC `ă, â, đ, ê, ô, ơ, ư` sắc nét, không lỗi font).
- **Cỡ chữ chuẩn trên 1080p TV (`sp`):**
  - Tiêu đề Spotlight: `34sp` (tối đa **2 dòng**, ellipsize cuối dòng, không tràn lên thanh điều hướng).
  - Tiêu đề hàng phim: `18sp` Bold.
  - Tên thẻ phim dưới poster: `13sp` Medium (tối đa 1 dòng).
  - Mô tả Spotlight: `15sp` (tối đa 3 dòng).

---

## Layout & Safe-Zone TV (1920×1080 / 1280×720)
- **Safe-Zone chống Overscan 4 cạnh:** Padding ngang tối thiểu **`48dp`** ở 2 bên trái/phải và **`24dp`** ở mép trên/dưới cho mọi thanh điều hướng, Spotlight và hàng phim — đảm bảo chữ `JUSTIN DO`, nút `Phát` và thẻ `TOP 10` số `1` không bao giờ bị cắt mép TV.
- **Thanh điều hướng trên cùng:** Cao `56dp`, gồm `JUSTIN DO`, các tab `Trang Chủ`, `Khám Phá`, `Thư Viện`, `Tìm Kiếm`, `Cài Đặt`, và nút Tìm giọng nói / Hồ sơ ở góc phải.
- **Spotlight Hero:** Cao ~`64%` chiều cao màn hình, lớp phủ scrim đen bên trái & bên dưới đọc rõ chữ.
- **Các hàng phim (`RecyclerView` lồng ngang):**
  - Hàng `Tiếp tục xem`: thẻ ngang `16:9` (`240×135dp`) có thanh đỏ tiến độ phía dưới.
  - Hàng `TOP 10 Phim lẻ / Phim bộ`: số lớn `1..10` bên trái thẻ dọc `2:3`.
  - Hàng danh mục chuẩn: thẻ dọc `2:3` (`140×210dp`).

---

## Đối chiếu 2 Profile phần cứng tự động (Auto-Adaptive)

| Thuộc tính | Profile `ES 2.0` (`reqGlEsVersion < 0x30000`, TV TCL) | Profile `ES 3.2` (`reqGlEsVersion >= 0x30000`, FPT Box) |
| :--- | :--- | :--- |
| **Định dạng giải mã ảnh** | `Bitmap.Config.RGB_565` (giảm 50% VRAM/RAM mỗi ảnh) | `Bitmap.Config.ARGB_8888` |
| **Kích thước ảnh tải** | Poster `w342`, Backdrop Spotlight `w780` | Poster `w500`, Backdrop Spotlight `w1280` |
| **Hiệu ứng focus & chuyển slide** | Tắt animation/zoom/blur, vẽ viền trắng `3dp` tức thì (1-frame) | Phóng nhẹ `1.04x` mượt + cross-fade Spotlight |
| **Số slide Spotlight & tự xoay** | Tối đa `5` slide, tắt tự xoay nền (vẫn bấm Trái/Phải) | Tối đa `10` slide, tự xoay mỗi `9s` |

---

## Component chính & Trạng thái Focus (D-pad)
- **Thẻ phim:** Mặc định viền tối mảnh `1dp` `rgba(255,255,255,0.08)`; khi `focused` hiện viền trắng sáng `#FFFFFF` `3dp` + viền đen lót trong `2dp` để luôn nổi bật kể cả trên poster nền trắng.
- **Nút hành động (`Phát`, `Phát nhanh`, `Chi tiết`):** Nút chính nền `#FFFFFF` chữ `#000000` (hoặc nền `#E50914` chữ `#FFFFFF` khi focus); nút phụ nền `#22222A` chữ `#FFFFFF`, chuyển nền trắng chữ đen khi focus.
