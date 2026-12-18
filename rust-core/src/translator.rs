use std::collections::HashMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicI64, AtomicU64, Ordering};
use std::sync::{OnceLock, RwLock};
use std::time::Duration;

use chrono::Utc;
use once_cell::sync::Lazy;
use regex::Regex;
use serde_json::Value;

use crate::i18n::norm_app_lang;
use crate::text_vi::{has_vietnamese_diacritics, to_nfc};

static TRANSLATE_CACHE: Lazy<RwLock<HashMap<(String, String), String>>> =
    Lazy::new(|| RwLock::new(HashMap::new()));
static CACHE_PATH: OnceLock<PathBuf> = OnceLock::new();
static GTX_COOLDOWN_UNTIL_MS: AtomicI64 = AtomicI64::new(0);
static LIVE_DIRTY_COUNT: AtomicI64 = AtomicI64::new(0);
static TR_TMP_SEQ: AtomicU64 = AtomicU64::new(1);

const GTX_COOLDOWN_MS: i64 = 10 * 60 * 1000;

pub fn init_translation_cache(data_dir: &Path) {
    let path = data_dir.join("cache").join("translations.json");
    let _ = CACHE_PATH.set(path.clone());
    let Ok(raw) = fs::read_to_string(&path) else {
        return;
    };
    let Ok(entries) = serde_json::from_str::<Vec<(String, String, String)>>(&raw) else {
        return;
    };
    if let Ok(mut guard) = TRANSLATE_CACHE.write() {
        for (lang, src, dst) in entries.into_iter().take(MAX_CACHE_ENTRIES) {
            if !src.is_empty() && !dst.is_empty() {
                guard.insert((lang, src), dst);
            }
        }
    }
}

fn flush_translation_cache() {
    let Some(path) = CACHE_PATH.get() else {
        return;
    };
    let snapshot: Vec<(String, String, String)> = match TRANSLATE_CACHE.read() {
        Ok(guard) => guard
            .iter()
            .take(MAX_CACHE_ENTRIES)
            .map(|((l, s), d)| (l.clone(), s.clone(), d.clone()))
            .collect(),
        Err(_) => return,
    };
    if snapshot.is_empty() {
        return;
    }
    if let Some(parent) = path.parent() {
        let _ = fs::create_dir_all(parent);
    }
    if let Ok(bytes) = serde_json::to_vec(&snapshot) {
        let seq = TR_TMP_SEQ.fetch_add(1, Ordering::Relaxed);
        let tmp = path.with_extension(format!("tmp.{}.{seq}", std::process::id()));
        if fs::write(&tmp, &bytes).is_ok() && fs::rename(&tmp, path).is_err() {
            let _ = fs::remove_file(&tmp);
        }
    }
}

static RE_VTT_TIME: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r"^(?:(\d{1,2}):)?(\d{2}):(\d{2})[.,](\d{3})\s*-->\s*(?:(\d{1,2}):)?(\d{2}):(\d{2})[.,](\d{3})")
        .expect("vtt time regex")
});
static RE_TAG: Lazy<Regex> = Lazy::new(|| Regex::new(r"<[^>]+>").expect("tag regex"));
static RE_ASS_TAG: Lazy<Regex> = Lazy::new(|| Regex::new(r"\{\\[^}]*\}").expect("ass tag regex"));

const MAX_CACHE_ENTRIES: usize = 3000;
const GTX_UA: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36";

pub fn target_gtx_code(app_lang: &str) -> &'static str {
    match norm_app_lang(app_lang) {
        "en" => "en",
        "ko" => "ko",
        "ja" => "ja",
        "zh" => "zh-CN",
        _ => "vi",
    }
}

fn has_hangul(s: &str) -> bool {
    s.chars()
        .any(|c| ('\u{AC00}'..='\u{D7A3}').contains(&c) || ('\u{1100}'..='\u{11FF}').contains(&c))
}

fn has_kana(s: &str) -> bool {
    s.chars().any(|c| ('\u{3040}'..='\u{30FF}').contains(&c))
}

fn has_cjk(s: &str) -> bool {
    s.chars().any(|c| ('\u{4E00}'..='\u{9FFF}').contains(&c))
}

fn has_non_ascii_alpha(s: &str) -> bool {
    s.chars().any(|c| !c.is_ascii() && c.is_alphabetic())
}

fn count_vi_unique_chars(s: &str) -> usize {
    const VI_UNIQUE: &str = "ăằắẳẵặâầấẩẫậêềếểễệôồốổỗộơờớởỡợưừứửữựđảẻỉỏủỷạẹịọụỵỹẽĂẰẮẲẴẶÂẦẤẨẪẬÊỀẾỂỄỆÔỒỐỔỖỘƠỜỚỞỠỢƯỪỨỬỮỰĐẢẺỈỎỦỶẠẸỊỌỤỴỸẼ";
    s.chars().filter(|c| VI_UNIQUE.contains(*c)).count()
}

fn has_non_vi_euro_chars(s: &str) -> bool {
    const EURO_ONLY: &str = "ñÑ¿¡çÇßäÄöÖüÜëËïÏœŒæÆšŠžŽčČłŁ";
    s.chars().any(|c| EURO_ONLY.contains(c))
}

fn has_non_latin_script(s: &str) -> bool {
    s.chars().any(|c| {
        ('\u{0400}'..='\u{04FF}').contains(&c) // Cyrillic
            || ('\u{0600}'..='\u{06FF}').contains(&c) // Arabic
            || ('\u{0E00}'..='\u{0E7F}').contains(&c) // Thai
            || has_hangul(&c.to_string())
            || has_kana(&c.to_string())
            || has_cjk(&c.to_string())
    })
}

fn looks_non_english_romance(s: &str) -> bool {
    let padded = format!(" {} ", s.to_ascii_lowercase());
    const MARKERS: &[&str] = &[
        " de ", " del ", " en ", " el ", " la ", " un ", " una ", " los ", " las ", " otro ",
        " otra ", " para ", " por ", " con ", " que ", " nombre ", " pour ", " avec ", " dans ",
        " une ", " des ", " les ", " le ", " sur ", " della ", " degli ", " nella ", " phim ",
        " tap ", " phan ",
    ];
    let hits = MARKERS.iter().filter(|m| padded.contains(**m)).count();
    hits >= 2 || (hits >= 1 && s.split_whitespace().count() <= 6)
}

fn looks_vietnamese(s: &str) -> bool {
    let vi_unique = count_vi_unique_chars(s);
    if has_non_latin_script(s) {
        return false;
    }
    if vi_unique == 0 && (has_non_vi_euro_chars(s) || looks_non_english_romance(s)) {
        return false;
    }
    let words = s.split_whitespace().count().max(1);
    if words <= 6 {
        if vi_unique >= 1 {
            return true;
        }
        if has_vietnamese_diacritics(s) {
            let padded = format!(" {} ", s.to_ascii_lowercase());
            const EN_WORDS: &[&str] = &[
                " the ", " of ", " and ", " in ", " to ", " with ", " from ", " for ",
            ];
            if EN_WORDS.iter().any(|w| padded.contains(*w)) {
                return false;
            }
            return true;
        }
        return false;
    }
    // Văn xuôi dài (mô tả phim): tiếng Việt thật luôn có nhiều ký tự đặc thù (ă/â/ê/ô/ơ/ư/đ/hỏi/ngã/nặng)
    vi_unique >= 2 && vi_unique * 18 >= words
}

pub fn needs_translation(text: &str, app_lang: &str) -> bool {
    let trimmed = text.trim();
    if trimmed.is_empty() {
        return false;
    }
    let alpha_count = trimmed.chars().filter(|c| c.is_alphabetic()).count();
    if alpha_count <= 1 {
        return false;
    }
    match norm_app_lang(app_lang) {
        "ko" => !has_hangul(trimmed),
        "ja" => !has_kana(trimmed) && !has_cjk(trimmed),
        "zh" => !has_cjk(trimmed),
        "vi" => !looks_vietnamese(trimmed),
        "en" => {
            count_vi_unique_chars(trimmed) > 0
                || has_non_latin_script(trimmed)
                || looks_non_english_romance(trimmed)
                || trimmed
                    .split_whitespace()
                    .filter(|w| has_non_ascii_alpha(w))
                    .count()
                    >= 2
        }
        _ => false,
    }
}

fn source_bucket(text: &str) -> u8 {
    if looks_vietnamese(text) {
        1
    } else if has_hangul(text) || has_kana(text) || has_cjk(text) {
        2
    } else if has_non_ascii_alpha(text) || looks_non_english_romance(text) {
        3
    } else {
        0
    }
}

fn cache_get(lang: &str, text: &str) -> Option<String> {
    let guard = TRANSLATE_CACHE.read().ok()?;
    guard.get(&(lang.to_string(), text.to_string())).cloned()
}

fn cache_put(lang: &str, src: &str, translated: &str) {
    if let Ok(mut guard) = TRANSLATE_CACHE.write() {
        if guard.len() >= MAX_CACHE_ENTRIES {
            let keys: Vec<(String, String)> = guard.keys().take(500).cloned().collect();
            for k in keys {
                guard.remove(&k);
            }
        }
        guard.insert((lang.to_string(), src.to_string()), translated.to_string());
    }
}

fn gtx_in_cooldown() -> bool {
    Utc::now().timestamp_millis() < GTX_COOLDOWN_UNTIL_MS.load(Ordering::Relaxed)
}

fn trip_gtx_cooldown() {
    GTX_COOLDOWN_UNTIL_MS.store(
        Utc::now().timestamp_millis() + GTX_COOLDOWN_MS,
        Ordering::Relaxed,
    );
}

async fn call_gtx_once(client: &reqwest::Client, text: &str, target_code: &str) -> Option<String> {
    if gtx_in_cooldown() {
        return None;
    }
    let url = format!(
        "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl={target_code}&dt=t"
    );
    let form_body = url::form_urlencoded::Serializer::new(String::new())
        .append_pair("q", text)
        .finish();
    let resp = client
        .post(&url)
        .header("User-Agent", GTX_UA)
        .header(
            "Content-Type",
            "application/x-www-form-urlencoded; charset=utf-8",
        )
        .body(form_body)
        .timeout(Duration::from_millis(5000))
        .send()
        .await
        .ok()?;
    let status = resp.status().as_u16();
    if status == 429 || status == 403 || status == 302 || status == 503 {
        trip_gtx_cooldown();
        return None;
    }
    if !resp.status().is_success() {
        return None;
    }
    let body = resp.text().await.ok()?;
    let Ok(val) = serde_json::from_str::<Value>(&body) else {
        if body.contains("/sorry/") || body.contains("automated queries") {
            trip_gtx_cooldown();
        }
        return None;
    };
    let arr = val.get(0)?.as_array()?;
    let mut out = String::new();
    for seg in arr {
        if let Some(piece) = seg.get(0).and_then(|v| v.as_str()) {
            out.push_str(piece);
        }
    }
    let cleaned = to_nfc(out.trim());
    if cleaned.is_empty() {
        None
    } else {
        Some(cleaned)
    }
}

pub fn parse_mymemory_json(val: &Value) -> Option<String> {
    if val.get("quotaFinished").and_then(|v| v.as_bool()) == Some(true) {
        return None;
    }
    let status = val
        .get("responseStatus")
        .and_then(|v| v.as_i64())
        .or_else(|| {
            val.get("responseStatus")
                .and_then(|v| v.as_str())
                .and_then(|s| s.parse::<i64>().ok())
        })
        .unwrap_or(0);
    if status != 200 {
        return None;
    }
    let is_valid = |s: &str| -> bool {
        let up = s.to_ascii_uppercase();
        !s.trim().is_empty()
            && !up.contains("MYMEMORY WARNING")
            && !up.contains("QUERY LENGTH LIMIT")
            && !up.contains("PLEASE SELECT TWO DISTINCT")
    };
    if let Some(matches) = val.get("matches").and_then(|v| v.as_array()) {
        for m in matches {
            let is_mt = m
                .get("model")
                .and_then(|v| v.as_str())
                .is_some_and(|s| s.eq_ignore_ascii_case("neural"))
                || m.get("created-by")
                    .and_then(|v| v.as_str())
                    .is_some_and(|s| s.eq_ignore_ascii_case("MT!"));
            if is_mt {
                if let Some(tr) = m.get("translation").and_then(|v| v.as_str()) {
                    if is_valid(tr) {
                        return Some(to_nfc(tr.trim()));
                    }
                }
            }
        }
    }
    val.get("responseData")
        .and_then(|d| d.get("translatedText"))
        .and_then(|v| v.as_str())
        .filter(|s| is_valid(s))
        .map(|s| to_nfc(s.trim()))
}

async fn call_mymemory_chunk(
    client: &reqwest::Client,
    text: &str,
    target_code: &str,
) -> Option<String> {
    let q: String = url::form_urlencoded::byte_serialize(text.as_bytes()).collect();
    let url = format!(
        "https://api.mymemory.translated.net/get?q={q}&langpair=Autodetect|{target_code}&de=justin@justindo.vn"
    );
    let resp = client
        .get(&url)
        .header("User-Agent", GTX_UA)
        .timeout(Duration::from_millis(5500))
        .send()
        .await
        .ok()?;
    if !resp.status().is_success() {
        return None;
    }
    let val: Value = resp.json().await.ok()?;
    parse_mymemory_json(&val)
}

async fn call_mymemory(client: &reqwest::Client, text: &str, target_code: &str) -> Option<String> {
    let trimmed = text.trim();
    if trimmed.is_empty() || trimmed.contains('\n') {
        return None;
    }
    if trimmed.len() <= 440 {
        return call_mymemory_chunk(client, trimmed, target_code).await;
    }
    let mut parts = Vec::new();
    let mut buf = String::new();
    for sentence in trimmed.split_inclusive(". ") {
        if !buf.is_empty() && buf.len() + sentence.len() > 440 {
            parts.push(buf);
            buf = String::new();
        }
        buf.push_str(sentence);
    }
    if !buf.is_empty() {
        parts.push(buf);
    }
    let mut out = Vec::with_capacity(parts.len());
    for part in parts {
        let tr = call_mymemory_chunk(client, part.trim(), target_code).await?;
        out.push(tr);
    }
    Some(to_nfc(&out.join(" ")))
}

async fn call_gtx(client: &reqwest::Client, text: &str, target_code: &str) -> Option<String> {
    if let Some(res) = call_gtx_once(client, text, target_code).await {
        return Some(res);
    }
    call_mymemory(client, text, target_code).await
}

pub async fn translate_text(client: &reqwest::Client, text: &str, app_lang: &str) -> String {
    let trimmed = to_nfc(text.trim());
    if trimmed.is_empty() || !needs_translation(&trimmed, app_lang) {
        return trimmed;
    }
    let tl = target_gtx_code(app_lang);
    if let Some(cached) = cache_get(tl, &trimmed) {
        return cached;
    }
    if let Some(res) = call_gtx(client, &trimmed, tl).await {
        cache_put(tl, &trimmed, &res);
        flush_translation_cache();
        return res;
    }
    trimmed
}

fn capitalize_title(s: &str) -> String {
    let trimmed = s.trim();
    let mut chars = trimmed.chars();
    let Some(first) = chars.next() else {
        return String::new();
    };
    if first.is_lowercase() {
        let mut out = String::with_capacity(trimmed.len() + 2);
        for c in first.to_uppercase() {
            out.push(c);
        }
        out.push_str(chars.as_str());
        to_nfc(&out)
    } else {
        to_nfc(trimmed)
    }
}

/// Dịch riêng cặp (tiêu đề, mô tả) của 1 bộ phim — tuyệt đối không trộn ngôn ngữ nguồn giữa nhiều phim.
pub async fn translate_card_pair(
    client: &reqwest::Client,
    title: &str,
    desc: Option<&str>,
    app_lang: &str,
) -> (String, Option<String>) {
    let clean_title = to_nfc(title.trim());
    let clean_desc = desc.map(|d| to_nfc(d.trim())).filter(|d| !d.is_empty());

    let need_t = needs_translation(&clean_title, app_lang);
    let need_d = clean_desc
        .as_deref()
        .is_some_and(|d| needs_translation(d, app_lang));

    if !need_t && !need_d {
        return (clean_title, clean_desc);
    }

    let tl = target_gtx_code(app_lang);
    let mut out_t = clean_title.clone();
    let mut out_d = clean_desc.clone();

    let t_cached = if need_t {
        cache_get(tl, &clean_title)
    } else {
        Some(clean_title.clone())
    };
    let d_cached = match (&clean_desc, need_d) {
        (Some(d), true) => cache_get(tl, d),
        (Some(d), false) => Some(d.clone()),
        (None, _) => None,
    };

    if let Some(tc) = t_cached.clone() {
        out_t = tc;
    }
    if let Some(dc) = d_cached.clone() {
        out_d = Some(dc);
    }

    let miss_t = need_t && t_cached.is_none();
    let miss_d = need_d && d_cached.is_none();

    if miss_t && miss_d {
        if let Some(d_src) = clean_desc.as_deref() {
            let same_lang_bucket =
                !gtx_in_cooldown() && source_bucket(&clean_title) == source_bucket(d_src);
            if same_lang_bucket {
                let combined = format!(
                    "{}\n{}",
                    clean_title.replace('\n', " "),
                    d_src.replace('\n', " ")
                );
                if let Some(tr) = call_gtx_once(client, &combined, tl).await {
                    let parts: Vec<&str> = tr.split('\n').collect();
                    if parts.len() == 2 {
                        let t_part = to_nfc(parts[0].trim());
                        let d_part = to_nfc(parts[1].trim());
                        if !t_part.is_empty() && !d_part.is_empty() {
                            let t_cap = capitalize_title(&t_part);
                            cache_put(tl, &clean_title, &t_cap);
                            cache_put(tl, d_src, &d_part);
                            out_t = t_cap;
                            out_d = Some(d_part);
                            // Nếu tiêu đề vẫn chưa chuyển sang ngôn ngữ đích (vd tên Tây Ban Nha + mô tả tiếng Anh), dịch riêng tiêu đề
                            if needs_translation(&out_t, app_lang) {
                                if let Some(t_solo) = call_gtx(client, &clean_title, tl).await {
                                    let t_solo_cap = capitalize_title(&t_solo);
                                    cache_put(tl, &clean_title, &t_solo_cap);
                                    out_t = t_solo_cap;
                                }
                            }
                            flush_translation_cache();
                            return (out_t, out_d);
                        }
                    }
                }
            }
            let (tr_t, tr_d) = tokio::join!(
                call_gtx(client, &clean_title, tl),
                call_gtx(client, d_src, tl)
            );
            if let Some(t_res) = tr_t {
                let t_cap = capitalize_title(&t_res);
                cache_put(tl, &clean_title, &t_cap);
                out_t = t_cap;
            }
            if let Some(d_res) = tr_d {
                cache_put(tl, d_src, &d_res);
                out_d = Some(d_res);
            }
            flush_translation_cache();
            return (out_t, out_d);
        }
    }

    let mut changed = false;
    if miss_t {
        if let Some(t_res) = call_gtx(client, &clean_title, tl).await {
            let t_cap = capitalize_title(&t_res);
            cache_put(tl, &clean_title, &t_cap);
            out_t = t_cap;
            changed = true;
        }
    }
    if miss_d {
        if let Some(d_src) = clean_desc.as_deref() {
            if let Some(d_res) = call_gtx(client, d_src, tl).await {
                cache_put(tl, d_src, &d_res);
                out_d = Some(d_res);
                changed = true;
            }
        }
    }
    if changed {
        flush_translation_cache();
    }
    (out_t, out_d)
}

pub async fn translate_lines_batch(
    client: &reqwest::Client,
    lines: &[String],
    app_lang: &str,
) -> Vec<String> {
    if lines.is_empty() {
        return Vec::new();
    }
    let tl = target_gtx_code(app_lang);
    let mut out: Vec<String> = lines.iter().map(|s| to_nfc(s.trim())).collect();
    let mut by_bucket: HashMap<u8, Vec<(usize, String)>> = HashMap::new();

    for (idx, line) in out.iter_mut().enumerate() {
        if line.is_empty() || !needs_translation(line, app_lang) {
            continue;
        }
        if let Some(cached) = cache_get(tl, line) {
            *line = cached;
        } else {
            let clean = line.replace('\n', " ");
            let bucket = source_bucket(&clean);
            by_bucket.entry(bucket).or_default().push((idx, clean));
        }
    }
    if by_bucket.is_empty() {
        return out;
    }

    let mut chunks: Vec<Vec<(usize, String)>> = Vec::new();
    for (_bucket, pending) in by_bucket {
        let mut chunk: Vec<(usize, String)> = Vec::new();
        let mut char_len = 0usize;
        for item in pending {
            let item_len = item.1.len() + 1;
            if !chunk.is_empty() && (chunk.len() >= 8 || char_len + item_len > 900) {
                chunks.push(chunk);
                chunk = Vec::new();
                char_len = 0;
            }
            char_len += item_len;
            chunk.push(item);
        }
        if !chunk.is_empty() {
            chunks.push(chunk);
        }
    }

    for batch in chunks {
        let joined = batch
            .iter()
            .map(|(_, t)| t.as_str())
            .collect::<Vec<_>>()
            .join("\n");
        let applied = if let Some(translated) = call_gtx(client, &joined, tl).await {
            let parts: Vec<&str> = translated.split('\n').collect();
            if parts.len() == batch.len() {
                for ((idx, src), tr) in batch.iter().zip(parts.iter()) {
                    let clean = capitalize_title(tr.trim());
                    if !clean.is_empty() {
                        cache_put(tl, src, &clean);
                        out[*idx] = clean;
                    }
                }
                true
            } else {
                false
            }
        } else {
            false
        };
        if !applied {
            for (idx, src) in batch {
                if let Some(single) = call_gtx(client, &src, tl).await {
                    let cap = capitalize_title(&single);
                    cache_put(tl, &src, &cap);
                    out[idx] = cap;
                }
            }
        }
    }
    flush_translation_cache();
    out
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SrtCue {
    pub timing: String,
    pub text: String,
}

fn normalize_timing_line(line: &str) -> Option<String> {
    let caps = RE_VTT_TIME.captures(line.trim())?;
    let h1 = caps
        .get(1)
        .and_then(|m| m.as_str().parse::<u32>().ok())
        .unwrap_or(0);
    let m1 = caps.get(2)?.as_str();
    let s1 = caps.get(3)?.as_str();
    let ms1 = caps.get(4)?.as_str();

    let h2 = caps
        .get(5)
        .and_then(|m| m.as_str().parse::<u32>().ok())
        .unwrap_or(0);
    let m2 = caps.get(6)?.as_str();
    let s2 = caps.get(7)?.as_str();
    let ms2 = caps.get(8)?.as_str();

    Some(format!(
        "{h1:02}:{m1}:{s1},{ms1} --> {h2:02}:{m2}:{s2},{ms2}"
    ))
}

pub fn parse_sub_cues(raw: &str) -> Vec<SrtCue> {
    let no_bom = raw.trim_start_matches('\u{FEFF}');
    let normalized = no_bom.replace("\r\n", "\n").replace('\r', "\n");
    let mut cues = Vec::new();
    let lines: Vec<&str> = normalized.lines().collect();
    let mut i = 0usize;

    while i < lines.len() {
        let line = lines[i].trim();
        if let Some(timing) = normalize_timing_line(line) {
            i += 1;
            let mut body_lines = Vec::new();
            while i < lines.len() && !lines[i].trim().is_empty() {
                let no_ass = RE_ASS_TAG.replace_all(lines[i].trim(), "");
                let stripped = RE_TAG.replace_all(&no_ass, "");
                let clean = stripped
                    .trim()
                    .trim_matches(|c| c == '♪' || c == '♫')
                    .trim();
                if !clean.is_empty() {
                    body_lines.push(clean.to_string());
                }
                i += 1;
            }
            if !body_lines.is_empty() {
                cues.push(SrtCue {
                    timing,
                    text: body_lines.join(" / "),
                });
            }
        } else {
            i += 1;
        }
    }
    cues
}

pub fn format_srt_cues(cues: &[SrtCue]) -> String {
    let mut out = String::with_capacity(cues.len() * 64);
    for (idx, cue) in cues.iter().enumerate() {
        let text = cue.text.replace(" / ", "\n");
        out.push_str(&format!("{}\n{}\n{}\n\n", idx + 1, cue.timing, text));
    }
    out
}

pub fn prepare_live_cue_segments(raw: &str) -> (Vec<String>, bool) {
    let no_ass = RE_ASS_TAG.replace_all(raw, "");
    let cleaned_tags = RE_TAG.replace_all(&no_ass, "");
    let normalized = cleaned_tags.replace("\r\n", "\n").replace('\r', "\n");
    let lines: Vec<String> = normalized
        .lines()
        .map(|l| {
            l.trim()
                .trim_matches(|c| c == '♪' || c == '♫')
                .trim()
                .to_string()
        })
        .filter(|l| !l.is_empty())
        .collect();
    if lines.is_empty() {
        return (Vec::new(), false);
    }
    let is_dialog = lines.len() > 1
        && lines
            .iter()
            .any(|l| l.starts_with('-') || l.starts_with('–') || l.starts_with('—'));
    if is_dialog {
        (lines, true)
    } else {
        (vec![lines.join(" ")], false)
    }
}

/// Dịch nhanh 1 câu phụ đề thời gian thực (cho cả phụ đề nhúng MKV lẫn phụ đề rời):
/// giữ nguyên nhịp 0ms, dùng RAM + disk cache và tự chuyển MyMemory khi GTX bị 429.
pub async fn translate_live_cue(
    client: &reqwest::Client,
    raw_text: &str,
    app_lang: &str,
) -> (String, bool) {
    let (segments, is_dialog) = prepare_live_cue_segments(raw_text);
    if segments.is_empty() {
        return (String::new(), false);
    }
    let tl = target_gtx_code(app_lang);
    let mut out_parts = Vec::with_capacity(segments.len());
    let mut any_changed = false;
    let mut any_new_cache = false;

    for seg in segments {
        let seg_nfc = to_nfc(&seg);
        if !needs_translation(&seg_nfc, app_lang) {
            out_parts.push(seg_nfc);
            continue;
        }
        if let Some(cached) = cache_get(tl, &seg_nfc) {
            any_changed |= cached != seg_nfc;
            out_parts.push(cached);
            continue;
        }
        if let Some(tr) = call_gtx(client, &seg_nfc, tl).await {
            cache_put(tl, &seg_nfc, &tr);
            any_changed |= tr != seg_nfc;
            any_new_cache = true;
            out_parts.push(tr);
        } else {
            out_parts.push(seg_nfc);
        }
    }

    if any_new_cache {
        let count = LIVE_DIRTY_COUNT.fetch_add(1, Ordering::Relaxed) + 1;
        if count % 10 == 0 {
            flush_translation_cache();
        }
    }

    let joined = if is_dialog {
        out_parts.join("\n")
    } else {
        out_parts.join(" ")
    };
    (to_nfc(&joined), any_changed)
}

pub async fn translate_subtitle_url_to_file(
    client: &reqwest::Client,
    sub_url: &str,
    target_lang: &str,
    out_path: &Path,
) -> Result<String, String> {
    if let Ok(meta) = fs::metadata(out_path) {
        if meta.len() > 64 {
            return Ok(out_path.to_string_lossy().to_string());
        }
    }

    let resp = client
        .get(sub_url)
        .timeout(Duration::from_secs(8))
        .send()
        .await
        .map_err(|e| format!("Không tải được phụ đề nguồn: {e}"))?;
    if !resp.status().is_success() {
        return Err(format!("Máy chủ phụ đề trả về HTTP {}", resp.status()));
    }
    let raw = resp
        .text()
        .await
        .map_err(|e| format!("Không đọc được nội dung phụ đề: {e}"))?;
    let mut cues = parse_sub_cues(&raw);
    if cues.is_empty() {
        return Err("Tệp phụ đề trống hoặc không đúng định dạng SRT/VTT.".to_string());
    }

    let tl = target_gtx_code(target_lang);
    let mut batches: Vec<Vec<(usize, String)>> = Vec::new();
    let mut current: Vec<(usize, String)> = Vec::new();
    let mut char_len = 0usize;

    for (idx, cue) in cues.iter().enumerate() {
        let clean = cue.text.replace('\n', " / ");
        if !current.is_empty() && (current.len() >= 30 || char_len + clean.len() > 1600) {
            batches.push(current);
            current = Vec::new();
            char_len = 0;
        }
        char_len += clean.len() + 1;
        current.push((idx, clean));
    }
    if !current.is_empty() {
        batches.push(current);
    }

    if gtx_in_cooldown() {
        return Err(
            "Dịch toàn bộ tệp đang tạm giới hạn — tự chuyển sang AI dịch trực tiếp 0ms."
                .to_string(),
        );
    }

    let mut translated_count = 0usize;
    for chunk in batches.chunks(2) {
        if gtx_in_cooldown() {
            break;
        }
        let mut handles = Vec::new();
        for batch in chunk {
            let c = client.clone();
            let items = batch.clone();
            let code = tl.to_string();
            handles.push(tokio::spawn(async move {
                let joined = items
                    .iter()
                    .map(|(_, t)| t.as_str())
                    .collect::<Vec<_>>()
                    .join("\n");
                let tr = call_gtx_once(&c, &joined, &code).await;
                (items, tr)
            }));
        }
        for h in handles {
            if let Ok((items, Some(translated))) = h.await {
                let parts: Vec<&str> = translated.split('\n').collect();
                if parts.len() == items.len() {
                    for ((idx, _), tr_line) in items.iter().zip(parts.iter()) {
                        let clean = to_nfc(tr_line.trim());
                        if !clean.is_empty() {
                            cues[*idx].text = clean;
                            translated_count += 1;
                        }
                    }
                }
            }
        }
    }

    // Không bao giờ ghi tệp gốc chưa dịch ra đĩa và báo giả là đã dịch xong
    if translated_count * 2 < cues.len() {
        return Err(
            "Dịch toàn bộ tệp chưa đủ câu — tự chuyển sang AI dịch trực tiếp 0ms.".to_string(),
        );
    }

    if let Some(parent) = out_path.parent() {
        fs::create_dir_all(parent).map_err(|e| format!("create_dir_all failed: {e}"))?;
    }
    let srt = format_srt_cues(&cues);
    let seq = TR_TMP_SEQ.fetch_add(1, Ordering::Relaxed);
    let tmp = out_path.with_extension(format!("tmp.{}.{seq}", std::process::id()));
    fs::write(&tmp, srt.as_bytes()).map_err(|e| format!("write sub tmp failed: {e}"))?;
    if let Err(e) = fs::rename(&tmp, out_path) {
        let _ = fs::remove_file(&tmp);
        return Err(format!("rename sub failed: {e}"));
    }
    Ok(out_path.to_string_lossy().to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_needs_translation_detects_scripts_and_romance_accurately() {
        assert!(needs_translation("The Gorge", "vi"));
        assert!(needs_translation("En nombre de otro", "vi"));
        assert!(needs_translation("En nombre de otro", "en"));
        assert!(!needs_translation("Ngày tồi tệ", "vi"));
        assert!(needs_translation("Ngày tồi tệ", "en"));
        assert!(!needs_translation("Bad Day", "en"));
        assert!(needs_translation("Bad Day", "ko"));
        assert!(!needs_translation("나쁜 날", "ko"));
        assert!(needs_translation("Bad Day", "ja"));
        assert!(!needs_translation("悪い日", "ja"));
        assert!(needs_translation("Bad Day", "zh"));
        assert!(!needs_translation("糟糕的一天", "zh"));
        // Tiếng Anh/Tây Ban Nha có dấu sắc/huyền (José, día, café) vẫn phải nhận diện cần dịch sang tiếng Việt
        assert!(needs_translation(
            "When José moves to Los Angeles, he discovers a secret conspiracy.",
            "vi"
        ));
        assert!(!needs_translation(
            "When José moves to Los Angeles, he discovers a secret conspiracy.",
            "en"
        ));
        assert!(needs_translation("Un día malo en la ciudad", "vi"));
        assert!(!needs_translation(
            "Một người đàn ông mất tích ở Sài Gòn sau nhiều năm tìm kiếm sự thật.",
            "vi"
        ));
        assert_eq!(
            capitalize_title("thay mặt cho người khác"),
            "Thay mặt cho người khác"
        );
        assert_eq!(
            capitalize_title("on behalf of another"),
            "On behalf of another"
        );
        let mm = serde_json::json!({
            "responseStatus": 200,
            "quotaFinished": false,
            "responseData": { "translatedText": "TL. " },
            "matches": [
                { "created-by": "MateCat", "translation": "TL. " },
                { "created-by": "MT!", "model": "neural", "translation": "Thay mặt người khác" }
            ]
        });
        assert_eq!(
            parse_mymemory_json(&mm),
            Some("Thay mặt người khác".to_string())
        );
    }

    #[test]
    fn test_parse_srt_and_vtt_preserves_exact_timestamps() {
        let vtt = "\u{FEFF}WEBVTT\n\n00:12.345 --> 00:15.678\n<i>Hello</i> world\nSecond line\n\n01:02:03.400 --> 01:02:05.900\nBye!\n";
        let cues = parse_sub_cues(vtt);
        assert_eq!(cues.len(), 2);
        assert_eq!(cues[0].timing, "00:00:12,345 --> 00:00:15,678");
        assert_eq!(cues[0].text, "Hello world / Second line");
        assert_eq!(cues[1].timing, "01:02:03,400 --> 01:02:05,900");
        assert_eq!(cues[1].text, "Bye!");

        let out = format_srt_cues(&cues);
        assert!(out.contains("1\n00:00:12,345 --> 00:00:15,678\nHello world\nSecond line\n"));
        assert!(out.contains("2\n01:02:03,400 --> 01:02:05,900\nBye!\n"));

        // Câu 1 người nói xuống dòng được gộp tự nhiên; thoại 2 người có '-' giữ nguyên 2 dòng
        let (single, is_d1) = prepare_live_cue_segments("<i>I told you not to</i>\ncome back!");
        assert!(!is_d1);
        assert_eq!(single, vec!["I told you not to come back!".to_string()]);
        let (dialog, is_d2) = prepare_live_cue_segments("- Are you ready?\n- Always.");
        assert!(is_d2);
        assert_eq!(
            dialog,
            vec!["- Are you ready?".to_string(), "- Always.".to_string()]
        );
    }

    #[test]
    fn test_live_cue_strips_ass_tags_and_translates_short_dialogue() {
        let (seg, is_d) = prepare_live_cue_segments("{\\an8}<i>Go!</i>");
        assert!(!is_d);
        assert_eq!(seg, vec!["Go!".to_string()]);
        let (music_only, _) = prepare_live_cue_segments("{\\an8}♪ ♫");
        assert!(music_only.is_empty());
        assert!(needs_translation("No.", "vi"));
        assert!(needs_translation("Go!", "vi"));
        assert!(!needs_translation("A", "vi"));
    }
}
