use once_cell::sync::Lazy;
use regex::Regex;
use unicode_normalization::UnicodeNormalization;

static RE_HTML_TAG: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"<[^>]+>").expect("valid html tag regex"));
static RE_WS: Lazy<Regex> = Lazy::new(|| Regex::new(r"\s+").expect("valid ws regex"));
static RE_SEASON_EN: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"(?i)\bseason\s*0*(\d+)\b").expect("valid season regex"));
static RE_TMDB_SIZE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"image\.tmdb\.org/t/p/(?:original|w\d+)/").expect("valid tmdb regex"));

pub fn to_nfc(input: &str) -> String {
    input.nfc().collect()
}

pub fn strip_html(input: &str) -> String {
    let no_tags = RE_HTML_TAG.replace_all(input, " ");
    let collapsed = RE_WS.replace_all(no_tags.trim(), " ");
    to_nfc(collapsed.trim())
}

/// Chuẩn hóa chuỗi tiếng Việt để so khớp tên phim chính xác:
/// xử lý riêng đ/Đ trước khi phân rã NFD bỏ dấu thanh.
pub fn fold_vi(input: &str) -> String {
    let replaced = input.replace('đ', "d").replace('Đ', "D");
    let mut out = String::with_capacity(replaced.len());
    for ch in replaced.nfd() {
        if unicode_normalization::char::is_combining_mark(ch) {
            continue;
        }
        if ch.is_alphanumeric() {
            for lc in ch.to_lowercase() {
                out.push(lc);
            }
        } else {
            out.push(' ');
        }
    }
    RE_WS.replace_all(out.trim(), " ").to_string()
}

pub fn has_vietnamese_diacritics(input: &str) -> bool {
    const VI_CHARS: &str = "àáảãạăằắẳẵặâầấẩẫậèéẻẽẹêềếểễệìíỉĩịòóỏõọôồốổỗộơờớởỡợùúủũụưừứửữựỳýỷỹỵđÀÁẢÃẠĂẰẮẲẴẶÂẦẤẨẪẬÈÉẺẼẸÊỀẾỂỄỆÌÍỈĨỊÒÓỎÕỌÔỒỐỔỖỘƠỜỚỞỠỢÙÚỦŨỤƯỪỨỬỮỰỲÝỶỸỴĐ";
    input.chars().any(|c| VI_CHARS.contains(c))
}

/// Làm sạch tiêu đề phim ghép song ngữ từ KKPhim / PhimAPI và chuẩn hóa NFC.
pub fn clean_display_title(raw: &str, is_vi: bool) -> String {
    let clean = strip_html(raw);
    if clean.is_empty() {
        return String::new();
    }
    let picked = if let Some((left, right)) = clean.split_once(" - ") {
        let l = left.trim();
        let r = right.trim();
        let l_vi = has_vietnamese_diacritics(l);
        let r_vi = has_vietnamese_diacritics(r);
        if is_vi {
            if l_vi && !r.is_empty() {
                l
            } else if r_vi && !l.is_empty() {
                r
            } else {
                clean.as_str()
            }
        } else if l_vi && !r_vi && !r.is_empty() {
            r
        } else if r_vi && !l_vi && !l.is_empty() {
            l
        } else {
            clean.as_str()
        }
    } else {
        clean.as_str()
    };
    let final_str = if is_vi {
        RE_SEASON_EN
            .replace_all(picked, |caps: &regex::Captures| {
                format!("Phần {}", &caps[1])
            })
            .into_owned()
    } else {
        picked.to_string()
    };
    to_nfc(&final_str)
}

pub fn translate_row_title(addon_name: &str, catalog_name: &str, media_type: &str) -> String {
    let addon_low = addon_name.to_lowercase();
    let cat_low = catalog_name.to_lowercase();
    let is_series = media_type.eq_ignore_ascii_case("series");
    let kind_vi = if is_series { "Phim bộ" } else { "Phim lẻ" };

    if addon_low.contains("kkphim") || addon_low.contains("phimapi") {
        if cat_low.contains("phim-le") || cat_low.contains("movie") {
            return "Phim lẻ mới · KKPhim".to_string();
        }
        if cat_low.contains("phim-bo") || cat_low.contains("series") {
            return "Phim bộ mới · KKPhim".to_string();
        }
        return format!("{} · KKPhim", to_nfc(catalog_name));
    }
    if cat_low.contains("netflix") || addon_low.contains("netflix") {
        return format!("{kind_vi} Netflix Hot");
    }
    if cat_low == "top" || cat_low == "popular" {
        return format!("{kind_vi} thịnh hành");
    }
    if cat_low == "featured" {
        return format!("{kind_vi} nổi bật");
    }
    if cat_low.contains("trending") {
        return format!("{kind_vi} đang thịnh hành");
    }
    if catalog_name.trim().is_empty() {
        format!("{kind_vi} · {}", to_nfc(addon_name))
    } else {
        format!("{} · {}", to_nfc(catalog_name), kind_vi)
    }
}

pub fn scale_artwork(url: &str, is_low_gpu: bool, is_backdrop: bool) -> String {
    let trimmed = url.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    if RE_TMDB_SIZE.is_match(trimmed) {
        let target = match (is_low_gpu, is_backdrop) {
            (true, true) => "image.tmdb.org/t/p/w780/",
            (true, false) => "image.tmdb.org/t/p/w342/",
            (false, true) => "image.tmdb.org/t/p/w1280/",
            (false, false) => "image.tmdb.org/t/p/w500/",
        };
        return RE_TMDB_SIZE.replace(trimmed, target).to_string();
    }
    if is_low_gpu && trimmed.contains("images.metahub.space/background/large/") {
        return trimmed.replace("/background/large/", "/background/medium/");
    }
    trimmed.to_string()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_fold_vi_handles_d_and_nfd() {
        let nfd = "Đu\u{031b}o\u{031b}\u{0300}ng Đi Tie\u{0302}\u{0301}ng Vie\u{0323}\u{0302}t";
        assert_eq!(fold_vi(nfd), "duong di tieng viet");
        assert_eq!(fold_vi("ĐẤT RỪNG PHƯƠNG NAM"), "dat rung phuong nam");
    }

    #[test]
    fn test_clean_display_title_splits_bilingual_and_strips_html() {
        assert_eq!(
            clean_display_title(
                "<p>Khách Miền Hoang - The Reluctant Traveller (Season 2)</p>",
                true
            ),
            "Khách Miền Hoang"
        );
        assert_eq!(
            clean_display_title("Trò Chơi Con Mực (Season 2)", true),
            "Trò Chơi Con Mực (Phần 2)"
        );
        assert_eq!(
            clean_display_title(
                "Khách Miền Hoang - The Reluctant Traveller (Season 2)",
                false
            ),
            "The Reluctant Traveller (Season 2)"
        );
        assert_eq!(
            clean_display_title("The Bear (Season 2) - Gấu (Phần 2)", true),
            "Gấu (Phần 2)"
        );
        assert_eq!(
            clean_display_title("The Bear (Season 2) - Gấu (Phần 2)", false),
            "The Bear (Season 2)"
        );
    }

    #[test]
    fn test_scale_artwork_respects_low_gpu() {
        let tmdb = "https://image.tmdb.org/t/p/original/abc.jpg";
        assert_eq!(
            scale_artwork(tmdb, true, false),
            "https://image.tmdb.org/t/p/w342/abc.jpg"
        );
        assert_eq!(
            scale_artwork(tmdb, true, true),
            "https://image.tmdb.org/t/p/w780/abc.jpg"
        );
        assert_eq!(
            scale_artwork(tmdb, false, true),
            "https://image.tmdb.org/t/p/w1280/abc.jpg"
        );
    }
}
