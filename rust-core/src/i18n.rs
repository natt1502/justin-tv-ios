use crate::text_vi::{fold_vi, to_nfc};

pub fn norm_app_lang(raw: &str) -> &'static str {
    let low = raw.trim().to_ascii_lowercase();
    if low.starts_with("en") {
        "en"
    } else if low.starts_with("ko") {
        "ko"
    } else if low.starts_with("ja") {
        "ja"
    } else if low.starts_with("zh") {
        "zh"
    } else {
        "vi"
    }
}

pub fn preferred_sub_iso(app_lang: &str) -> &'static str {
    match norm_app_lang(app_lang) {
        "en" => "eng",
        "ko" => "kor",
        "ja" => "jpn",
        "zh" => "zho",
        _ => "vie",
    }
}

pub fn format_season_ep(season: &str, ep: &str, is_next: bool, app_lang: &str) -> String {
    match norm_app_lang(app_lang) {
        "en" => {
            if is_next {
                format!("Up Next: S{season} · E{ep}")
            } else {
                format!("Season {season} · Ep {ep}")
            }
        }
        "ko" => {
            if is_next {
                format!("다음: 시즌 {season} · {ep}화")
            } else {
                format!("시즌 {season} · {ep}화")
            }
        }
        "ja" => {
            if is_next {
                format!("次へ: シーズン{season}・第{ep}話")
            } else {
                format!("シーズン{season}・第{ep}話")
            }
        }
        "zh" => {
            if is_next {
                format!("下一集：第{season}季 · 第{ep}集")
            } else {
                format!("第{season}季 · 第{ep}集")
            }
        }
        _ => {
            if is_next {
                format!("Tiếp theo: Phần {season} · Tập {ep}")
            } else {
                format!("Phần {season} · Tập {ep}")
            }
        }
    }
}

pub fn episode_fallback_title(ep: i32, app_lang: &str) -> String {
    match norm_app_lang(app_lang) {
        "en" => format!("Episode {ep}"),
        "ko" => format!("{ep}화"),
        "ja" => format!("第{ep}話"),
        "zh" => format!("第{ep}集"),
        _ => format!("Tập {ep}"),
    }
}

fn match_genre_canonical(key: &str) -> Option<&'static str> {
    match key {
        "action" | "phim hanh dong" | "hanh dong" | "액션" | "アクション" | "动作" => {
            Some("action")
        }
        "adventure" | "phim phieu luu" | "phieu luu" | "모험" | "アドベンチャー" | "冒险" => {
            Some("adventure")
        }
        "action adventure" | "phim hanh dong phieu luu" | "hanh dong phieu luu" => {
            Some("action_adventure")
        }
        "animation" | "phim hoat hinh" | "hoat hinh" | "애니메이션" | "アニメ" | "动画" => {
            Some("animation")
        }
        "comedy" | "phim hai" | "hai" | "hai huoc" | "코미디" | "コメディ" | "喜剧" => {
            Some("comedy")
        }
        "crime" | "phim hinh su" | "hinh su" | "toi pham" | "범죄" | "犯罪" => Some("crime"),
        "documentary"
        | "phim tai lieu"
        | "tai lieu"
        | "다큐멘터리"
        | "ドキュメンタリー"
        | "纪录片" => Some("documentary"),
        "drama" | "phim chinh kich" | "chinh kich" | "tam ly" | "드라마" | "ドラマ" | "剧情" => {
            Some("drama")
        }
        "family" | "phim gia dinh" | "gia dinh" | "가족" | "ファミリー" | "家庭" => {
            Some("family")
        }
        "fantasy" | "phim gia tuong" | "gia tuong" | "판타지" | "ファンタジー" | "奇幻" => {
            Some("fantasy")
        }
        "history" | "phim lich su" | "lich su" | "역사" | "歴史" | "历史" => Some("history"),
        "horror" | "phim kinh di" | "kinh di" | "공포" | "ホラー" | "恐怖" => Some("horror"),
        "music" | "musical" | "phim nhac" | "phim am nhac" | "am nhac" | "ca nhac" | "음악"
        | "音楽" | "音乐" => Some("music"),
        "mystery" | "phim bi an" | "bi an" | "미스터리" | "ミステリー" | "悬疑" => {
            Some("mystery")
        }
        "romance" | "phim lang man" | "lang man" | "tinh cam" | "로맨스" | "ロマンス" | "爱情" => {
            Some("romance")
        }
        "sci fi"
        | "science fiction"
        | "phim khoa hoc vien tuong"
        | "khoa hoc vien tuong"
        | "sf"
        | "科幻" => Some("scifi"),
        "sci fi fantasy"
        | "khoa hoc vien tuong gia tuong"
        | "phim khoa hoc vien tuong gia tuong" => Some("scifi_fantasy"),
        "thriller" | "phim gay can" | "gay can" | "giat gan" | "스릴러" | "スリラー" | "惊悚" => {
            Some("thriller")
        }
        "tv movie"
        | "phim chuong trinh truyen hinh"
        | "chuong trinh truyen hinh"
        | "phim truyen hinh" => Some("tv_movie"),
        "war" | "phim chien tranh" | "chien tranh" | "전쟁" | "戦争" | "战争" => Some("war"),
        "war politics" | "phim chien tranh chinh tri" | "chien tranh chinh tri" => {
            Some("war_politics")
        }
        "western" | "phim mien tay" | "mien tay" | "서부" | "西部劇" | "西部" => {
            Some("western")
        }
        "kids" | "thieu nhi" | "tre em" => Some("kids"),
        "reality" | "thuc te" | "truyen hinh thuc te" => Some("reality"),
        "news" | "tin tuc" => Some("news"),
        "soap" | "dai tap" => Some("soap"),
        "talk" | "tro chuyen" => Some("talk"),
        "biography" | "tieu su" => Some("biography"),
        "sport" | "sports" | "the thao" => Some("sport"),
        _ => {
            if key.contains("sci fi") || key.contains("khoa hoc vien tuong") {
                Some("scifi")
            } else {
                None
            }
        }
    }
}

pub fn genre_label(raw: &str, app_lang: &str) -> String {
    let trimmed = to_nfc(raw.trim());
    if trimmed.is_empty() {
        return trimmed;
    }
    let lang = norm_app_lang(app_lang);
    let low_trimmed = trimmed.to_lowercase();
    let folded = fold_vi(&trimmed);
    let canonical = match_genre_canonical(&low_trimmed).or_else(|| match_genre_canonical(&folded));

    let Some(key) = canonical else {
        return trimmed;
    };
    let out = match (key, lang) {
        ("action", "en") => "Action",
        ("action", "ko") => "액션",
        ("action", "ja") => "アクション",
        ("action", "zh") => "动作",
        ("action", _) => "Hành động",

        ("adventure", "en") => "Adventure",
        ("adventure", "ko") => "모험",
        ("adventure", "ja") => "アドベンチャー",
        ("adventure", "zh") => "冒险",
        ("adventure", _) => "Phiêu lưu",

        ("animation", "en") => "Animation",
        ("animation", "ko") => "애니메이션",
        ("animation", "ja") => "アニメ",
        ("animation", "zh") => "动画",
        ("animation", _) => "Hoạt hình",

        ("comedy", "en") => "Comedy",
        ("comedy", "ko") => "코미디",
        ("comedy", "ja") => "コメディ",
        ("comedy", "zh") => "喜剧",
        ("comedy", _) => "Hài",

        ("crime", "en") => "Crime",
        ("crime", "ko") => "범죄",
        ("crime", "ja") => "犯罪",
        ("crime", "zh") => "犯罪",
        ("crime", _) => "Hình sự",

        ("documentary", "en") => "Documentary",
        ("documentary", "ko") => "다큐멘터리",
        ("documentary", "ja") => "ドキュメンタリー",
        ("documentary", "zh") => "纪录片",
        ("documentary", _) => "Tài liệu",

        ("drama", "en") => "Drama",
        ("drama", "ko") => "드라마",
        ("drama", "ja") => "ドラマ",
        ("drama", "zh") => "剧情",
        ("drama", _) => "Chính kịch",

        ("family", "en") => "Family",
        ("family", "ko") => "가족",
        ("family", "ja") => "ファミリー",
        ("family", "zh") => "家庭",
        ("family", _) => "Gia đình",

        ("fantasy", "en") => "Fantasy",
        ("fantasy", "ko") => "판타지",
        ("fantasy", "ja") => "ファンタジー",
        ("fantasy", "zh") => "奇幻",
        ("fantasy", _) => "Giả tưởng",

        ("horror", "en") => "Horror",
        ("horror", "ko") => "공포",
        ("horror", "ja") => "ホラー",
        ("horror", "zh") => "恐怖",
        ("horror", _) => "Kinh dị",

        ("mystery", "en") => "Mystery",
        ("mystery", "ko") => "미스터리",
        ("mystery", "ja") => "ミステリー",
        ("mystery", "zh") => "悬疑",
        ("mystery", _) => "Bí ẩn",

        ("romance", "en") => "Romance",
        ("romance", "ko") => "로맨스",
        ("romance", "ja") => "ロマンス",
        ("romance", "zh") => "爱情",
        ("romance", _) => "Lãng mạn",

        ("scifi", "en") => "Sci-Fi",
        ("scifi", "ko") => "SF",
        ("scifi", "ja") => "SF",
        ("scifi", "zh") => "科幻",
        ("scifi", _) => "Khoa học viễn tưởng",

        ("thriller", "en") => "Thriller",
        ("thriller", "ko") => "스릴러",
        ("thriller", "ja") => "スリラー",
        ("thriller", "zh") => "惊悚",
        ("thriller", _) => "Gây cấn",

        ("war", "en") => "War",
        ("war", "ko") => "전쟁",
        ("war", "ja") => "戦争",
        ("war", "zh") => "战争",
        ("war", _) => "Chiến tranh",

        ("history", "en") => "History",
        ("history", "ko") => "역사",
        ("history", "ja") => "歴史",
        ("history", "zh") => "历史",
        ("history", _) => "Lịch sử",

        ("music", "en") => "Music",
        ("music", "ko") => "음악",
        ("music", "ja") => "音楽",
        ("music", "zh") => "音乐",
        ("music", _) => "Âm nhạc",

        ("western", "en") => "Western",
        ("western", "ko") => "서부",
        ("western", "ja") => "西部劇",
        ("western", "zh") => "西部",
        ("western", _) => "Miền Tây",

        ("tv_movie", "en") => "TV Movie",
        ("tv_movie", "ko") => "TV 영화",
        ("tv_movie", "ja") => "テレビ映画",
        ("tv_movie", "zh") => "电视电影",
        ("tv_movie", _) => "Phim truyền hình",

        ("action_adventure", "en") => "Action & Adventure",
        ("action_adventure", "ko") => "액션 & 모험",
        ("action_adventure", "ja") => "アクション＆アドベンチャー",
        ("action_adventure", "zh") => "动作冒险",
        ("action_adventure", _) => "Hành động & Phiêu lưu",

        ("scifi_fantasy", "en") => "Sci-Fi & Fantasy",
        ("scifi_fantasy", "ko") => "SF & 판타지",
        ("scifi_fantasy", "ja") => "SF＆ファンタジー",
        ("scifi_fantasy", "zh") => "科幻奇幻",
        ("scifi_fantasy", _) => "Viễn tưởng & Giả tưởng",

        ("war_politics", "en") => "War & Politics",
        ("war_politics", "ko") => "전쟁 & 정치",
        ("war_politics", "ja") => "戦争＆政治",
        ("war_politics", "zh") => "战争与政治",
        ("war_politics", _) => "Chiến tranh & Chính trị",

        ("kids", "en") => "Kids",
        ("kids", "ko") => "키즈",
        ("kids", "ja") => "キッズ",
        ("kids", "zh") => "儿童",
        ("kids", _) => "Thiếu nhi",

        ("reality", "en") => "Reality",
        ("reality", "ko") => "리얼리티",
        ("reality", "ja") => "リアリティ",
        ("reality", "zh") => "真人秀",
        ("reality", _) => "Thực tế",

        ("news", "en") => "News",
        ("news", "ko") => "뉴스",
        ("news", "ja") => "ニュース",
        ("news", "zh") => "新闻",
        ("news", _) => "Tin tức",

        ("soap", "en") => "Soap",
        ("soap", "ko") => "연속극",
        ("soap", "ja") => "ソープオペラ",
        ("soap", "zh") => "肥皂剧",
        ("soap", _) => "Dài tập",

        ("talk", "en") => "Talk",
        ("talk", "ko") => "토크쇼",
        ("talk", "ja") => "トーク",
        ("talk", "zh") => "脱口秀",
        ("talk", _) => "Trò chuyện",

        ("biography", "en") => "Biography",
        ("biography", "ko") => "전기",
        ("biography", "ja") => "伝記",
        ("biography", "zh") => "传记",
        ("biography", _) => "Tiểu sử",

        ("sport", "en") => "Sport",
        ("sport", "ko") => "스포츠",
        ("sport", "ja") => "スポーツ",
        ("sport", "zh") => "体育",
        ("sport", _) => "Thể thao",
        _ => return trimmed,
    };
    out.to_string()
}

pub fn translate_row_title_lang(
    addon_name: &str,
    catalog_name: &str,
    media_type: &str,
    app_lang: &str,
) -> String {
    let lang = norm_app_lang(app_lang);
    let is_series = media_type.eq_ignore_ascii_case("series");
    let low_cat = catalog_name.to_ascii_lowercase();
    let low_addon = addon_name.to_ascii_lowercase();

    let kind_movie = match lang {
        "en" => "Movies",
        "ko" => "영화",
        "ja" => "映画",
        "zh" => "电影",
        _ => "Phim lẻ",
    };
    let kind_series = match lang {
        "en" => "Series",
        "ko" => "시리즈",
        "ja" => "シリーズ",
        "zh" => "剧集",
        _ => "Phim bộ",
    };
    let kind = if is_series { kind_series } else { kind_movie };

    if low_addon.contains("top streaming") || low_cat.contains("vietnam") {
        return match lang {
            "en" => format!("TOP 10 {kind} Today"),
            "ko" => format!("오늘의 TOP 10 {kind}"),
            "ja" => format!("今日のTOP 10 {kind}"),
            "zh" => format!("今日 TOP 10 {kind}"),
            _ => format!("TOP 10 {kind} tại Việt Nam hôm nay"),
        };
    }
    if low_cat.contains("netflix") || low_addon.contains("netflix") {
        return match lang {
            "en" => format!("Trending {kind} on Netflix"),
            "ko" => format!("Netflix 인기 {kind}"),
            "ja" => format!("Netflix 人気の{kind}"),
            "zh" => format!("Netflix 热门{kind}"),
            _ => format!("{kind} Netflix Hot"),
        };
    }
    if low_cat.contains("popular") || low_cat.contains("trending") || low_cat == "top" {
        return match lang {
            "en" => format!("Popular {kind}"),
            "ko" => format!("인기 {kind}"),
            "ja" => format!("人気の{kind}"),
            "zh" => format!("热门{kind}"),
            _ => format!("{kind} thịnh hành"),
        };
    }
    if low_cat.contains("featured") || low_cat.contains("new") {
        return match lang {
            "en" => format!("Featured {kind}"),
            "ko" => format!("추천 {kind}"),
            "ja" => format!("注目の{kind}"),
            "zh" => format!("精选{kind}"),
            _ => format!("{kind} nổi bật"),
        };
    }
    if low_cat.contains("year") {
        return match lang {
            "en" => format!("{kind} by Year"),
            "ko" => format!("연도별 {kind}"),
            "ja" => format!("年代別の{kind}"),
            "zh" => format!("按年份{kind}"),
            _ => format!("{kind} theo năm"),
        };
    }
    if low_cat.contains("language") {
        return match lang {
            "en" => format!("{kind} by Language"),
            "ko" => format!("언어별 {kind}"),
            "ja" => format!("言語別の{kind}"),
            "zh" => format!("按语言{kind}"),
            _ => format!("{kind} theo ngôn ngữ"),
        };
    }
    if low_addon.contains("k-drama") || low_addon.contains("kdrama") || low_cat.contains("kdrama") {
        return match lang {
            "en" => format!("K-Drama · {kind}"),
            "ko" => format!("한국 드라마 · {kind}"),
            "ja" => format!("韓国ドラマ · {kind}"),
            "zh" => format!("韩剧 · {kind}"),
            _ => format!("Phim Hàn Quốc · {kind}"),
        };
    }
    if low_addon.contains("anime") || low_cat.contains("anime") {
        return match lang {
            "en" => format!("Anime · {kind}"),
            "ko" => format!("애니메이션 · {kind}"),
            "ja" => format!("アニメ · {kind}"),
            "zh" => format!("动漫 · {kind}"),
            _ => format!("Anime · {kind}"),
        };
    }
    if low_addon.contains("kkphim") || low_addon.contains("phimapi") {
        if lang == "vi" && !catalog_name.trim().is_empty() {
            if low_cat.contains("phim-le") || low_cat.contains("movie") {
                return "Phim lẻ mới · KKPhim".to_string();
            }
            if low_cat.contains("phim-bo") || low_cat.contains("series") {
                return "Phim bộ mới · KKPhim".to_string();
            }
            return format!("{} · KKPhim", to_nfc(catalog_name.trim()));
        }
        return format!("KKPhim · {kind}");
    }
    if catalog_name.trim().is_empty() {
        format!("{kind} · {}", to_nfc(addon_name))
    } else {
        format!("{} · {kind}", to_nfc(catalog_name.trim()))
    }
}

pub fn stream_instant_label(addon: &str, app_lang: &str) -> String {
    match norm_app_lang(app_lang) {
        "en" => format!("{addon} · Instant CDN"),
        "ko" => format!("{addon} · 즉시 재생 서버"),
        "ja" => format!("{addon} · 高速再生サーバー"),
        "zh" => format!("{addon} · 高速直连"),
        _ => format!("{addon} · Máy chủ phát ngay"),
    }
}

pub fn stream_seeds_label(addon: &str, seeds: i32, app_lang: &str) -> String {
    if seeds <= 0 {
        return format!("{addon} · Torrent P2P");
    }
    match norm_app_lang(app_lang) {
        "en" => format!("{addon} · {seeds} seeders"),
        "ko" => format!("{addon} · 시더 {seeds}명"),
        "ja" => format!("{addon} · {seeds} シーダー"),
        "zh" => format!("{addon} · {seeds} 做种"),
        _ => format!("{addon} · {seeds} người chia sẻ"),
    }
}

pub fn stream_best_badge(app_lang: &str) -> &'static str {
    match norm_app_lang(app_lang) {
        "en" => "BEST PICK · AD-FREE",
        "ko" => "최적 추천 · 광고 없음",
        "ja" => "おすすめ・広告なし",
        "zh" => "最佳推荐 · 无广告",
        _ => "ĐỀ XUẤT TỐI ƯU · KHÔNG QUẢNG CÁO",
    }
}

pub fn sub_embedded_suffix(app_lang: &str) -> &'static str {
    match norm_app_lang(app_lang) {
        "en" => "Embedded",
        "ko" => "내장 자막",
        "ja" => "内蔵字幕",
        "zh" => "内置字幕",
        _ => "Sẵn trong phim",
    }
}

pub fn sub_exact_hash_tag(app_lang: &str) -> &'static str {
    match norm_app_lang(app_lang) {
        "en" => "★ Exact Sync",
        "ko" => "★ 100% 싱크",
        "ja" => "★ 完全一致",
        "zh" => "★ 精准同步",
        _ => "★ Khớp 100%",
    }
}

pub fn sub_rip_match_tag(app_lang: &str) -> &'static str {
    match norm_app_lang(app_lang) {
        "en" => "★ Rip Match",
        "ko" => "★ 릴리즈 일치",
        "ja" => "★ リリース一致",
        "zh" => "★ 版本匹配",
        _ => "★ Khớp bản phim",
    }
}

pub fn stream_vi_sub_ready_tag(app_lang: &str) -> &'static str {
    match norm_app_lang(app_lang) {
        "en" => "✓ Sub Ready",
        "ko" => "✓ 자막 내장",
        "ja" => "✓ 字幕対応",
        "zh" => "✓ 内置字幕",
        _ => "✓ Sub Việt sẵn",
    }
}

pub fn sub_lang_label(norm_sub_lang: &str, app_lang: &str) -> String {
    let ui = norm_app_lang(app_lang);
    match (norm_sub_lang, ui) {
        ("vie", "en") => "Vietnamese".to_string(),
        ("vie", "ko") => "베트남어".to_string(),
        ("vie", "ja") => "ベトナム語".to_string(),
        ("vie", "zh") => "越南语".to_string(),
        ("vie", _) => "Tiếng Việt".to_string(),

        ("eng", "en") => "English".to_string(),
        ("eng", "ko") => "영어".to_string(),
        ("eng", "ja") => "英語".to_string(),
        ("eng", "zh") => "英语".to_string(),
        ("eng", _) => "Tiếng Anh".to_string(),

        ("kor", "en") => "Korean".to_string(),
        ("kor", "ko") => "한국어".to_string(),
        ("kor", "ja") => "韓国語".to_string(),
        ("kor", "zh") => "韩语".to_string(),
        ("kor", _) => "Tiếng Hàn".to_string(),

        ("jpn", "en") => "Japanese".to_string(),
        ("jpn", "ko") => "일본어".to_string(),
        ("jpn", "ja") => "日本語".to_string(),
        ("jpn", "zh") => "日语".to_string(),
        ("jpn", _) => "Tiếng Nhật".to_string(),

        ("zho" | "chi", "en") => "Chinese".to_string(),
        ("zho" | "chi", "ko") => "중국어".to_string(),
        ("zho" | "chi", "ja") => "中国語".to_string(),
        ("zho" | "chi", "zh") => "中文".to_string(),
        ("zho" | "chi", _) => "Tiếng Trung".to_string(),

        ("fra" | "fre", "en") => "French".to_string(),
        ("fra" | "fre", "ko") => "프랑스어".to_string(),
        ("fra" | "fre", "ja") => "フランス語".to_string(),
        ("fra" | "fre", "zh") => "法语".to_string(),
        ("fra" | "fre", _) => "Tiếng Pháp".to_string(),
        ("spa", "en") => "Spanish".to_string(),
        ("spa", "ko") => "스페인어".to_string(),
        ("spa", "ja") => "スペイン語".to_string(),
        ("spa", "zh") => "西班牙语".to_string(),
        ("spa", _) => "Tiếng Tây Ban Nha".to_string(),
        ("pob", "en") => "Portuguese (BR)".to_string(),
        ("pob", "ko") => "포르투갈어(BR)".to_string(),
        ("pob", "ja") => "ポルトガル語(BR)".to_string(),
        ("pob", "zh") => "葡萄牙语(BR)".to_string(),
        ("pob", _) => "Tiếng Bồ Đào Nha (BR)".to_string(),
        (other, _) => other.to_uppercase(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_i18n_row_titles_badges_and_genres_for_all_languages() {
        assert_eq!(
            translate_row_title_lang("Cinemeta", "Popular", "movie", "vi"),
            "Phim lẻ thịnh hành"
        );
        assert_eq!(
            translate_row_title_lang("Cinemeta", "Popular", "movie", "en"),
            "Popular Movies"
        );
        assert_eq!(
            translate_row_title_lang("Cinemeta", "Popular", "series", "ko"),
            "인기 시리즈"
        );
        assert_eq!(
            translate_row_title_lang("Cinemeta", "Popular", "movie", "ja"),
            "人気の映画"
        );
        assert_eq!(
            translate_row_title_lang("Cinemeta", "Popular", "series", "zh"),
            "热门剧集"
        );
        assert_eq!(stream_best_badge("en"), "BEST PICK · AD-FREE");
        assert_eq!(sub_lang_label("vie", "en"), "Vietnamese");
        assert_eq!(sub_lang_label("eng", "vi"), "Tiếng Anh");
        assert_eq!(genre_label("Phim Hành Động", "en"), "Action");
        assert_eq!(genre_label("Action", "vi"), "Hành động");
        assert_eq!(genre_label("Phim Giả Tượng", "en"), "Fantasy");
        assert_eq!(genre_label("Phim Giả Tưởng", "ko"), "판타지");
        assert_eq!(genre_label("Phim Lịch Sử", "ja"), "歴史");
        assert_eq!(
            genre_label("Phim Chương Trình Truyền Hình", "en"),
            "TV Movie"
        );
        assert_eq!(genre_label("Phim Miền Tây", "zh"), "西部");
        assert_eq!(genre_label("Phim Nhạc", "en"), "Music");
        assert_eq!(genre_label("액션", "vi"), "Hành động");
        assert_eq!(genre_label("アクション", "en"), "Action");
        assert_eq!(genre_label("动作", "vi"), "Hành động");
    }
}
