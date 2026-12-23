use std::collections::HashMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicI64, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock, RwLock};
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
static FLUSH_LOCK: Lazy<Mutex<()>> = Lazy::new(|| Mutex::new(()));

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
    let _flush_guard = match FLUSH_LOCK.lock() {
        Ok(g) => g,
        Err(e) => e.into_inner(),
    };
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

fn count_vi_strict_unique_chars(s: &str) -> usize {
    const VI_STRICT_UNIQUE: &str = "ăằắẳẵặầấẩẫậềếểễệồốổỗộơờớởỡợưừứửữựđảẻỉỏủỷạẹịọụỵỹẽĂẰẮẲẴẶẦẤẨẪẬỀẾỂỄỆỒỐỔỖỘƠỜỚỞỠỢƯỪỨỬỮỰĐẢẺỈỎỦỶẠẸỊỌỤỴỸẼ";
    s.chars().filter(|c| VI_STRICT_UNIQUE.contains(*c)).count()
}

fn has_non_vi_euro_chars(s: &str) -> bool {
    const EURO_ONLY: &str = "ñÑ¿¡çÇßäÄöÖüÜëËïÏœŒæÆšŠžŽčČłŁ";
    s.chars().any(|c| EURO_ONLY.contains(c))
}

fn has_non_latin_script(s: &str) -> bool {
    s.chars().any(|c| {
        ('\u{0370}'..='\u{03FF}').contains(&c) // Greek
            || ('\u{0400}'..='\u{04FF}').contains(&c) // Cyrillic
            || ('\u{0530}'..='\u{058F}').contains(&c) // Armenian
            || ('\u{0590}'..='\u{05FF}').contains(&c) // Hebrew
            || ('\u{0600}'..='\u{06FF}').contains(&c) // Arabic
            || ('\u{0900}'..='\u{097F}').contains(&c) // Devanagari
            || ('\u{0E00}'..='\u{0E7F}').contains(&c) // Thai
            || ('\u{0E80}'..='\u{0EFF}').contains(&c) // Lao
            || ('\u{1000}'..='\u{109F}').contains(&c) // Myanmar
            || ('\u{10A0}'..='\u{10FF}').contains(&c) // Georgian
            || ('\u{1780}'..='\u{17FF}').contains(&c) // Khmer
            || has_hangul(&c.to_string())
            || has_kana(&c.to_string())
            || has_cjk(&c.to_string())
    })
}

fn looks_non_english_romance(s: &str) -> bool {
    let cleaned: String = s
        .to_lowercase()
        .chars()
        .map(|c| match c {
            '.' | ',' | '!' | '?' | ':' | ';' | '"' | '(' | ')' | '¿' | '¡' => ' ',
            _ => c,
        })
        .collect();
    let padded = format!(" {cleaned} ");
    const MARKERS: &[&str] = &[
        " de ",
        " del ",
        " en ",
        " el ",
        " la ",
        " un ",
        " una ",
        " los ",
        " las ",
        " otro ",
        " otra ",
        " para ",
        " por ",
        " con ",
        " que ",
        " nombre ",
        " pour ",
        " avec ",
        " dans ",
        " une ",
        " des ",
        " les ",
        " le ",
        " sur ",
        " della ",
        " degli ",
        " nella ",
        " está ",
        " estás ",
        " más ",
        " cómo ",
        " qué ",
        " sí ",
        " aquí ",
        " allá ",
        " también ",
        " dónde ",
        " quién ",
        " rápido ",
        " muy ",
        " bien ",
        " déjà ",
        " très ",
        " bientôt ",
        " être ",
        " voilà ",
        " aussi ",
        " mais ",
        " oui ",
        " c'est ",
        " n'est ",
        " j'ai ",
        " d'accord ",
        " não ",
        " você ",
        " então ",
        " também ",
        " perché ",
        " così ",
        " più ",
        " già ",
        " è ",
    ];
    let hits = MARKERS.iter().filter(|m| padded.contains(**m)).count();
    hits >= 2 || (hits >= 1 && s.split_whitespace().count() <= 6)
}

fn looks_romanized_vietnamese_ascii(s: &str) -> bool {
    let padded = format!(" {} ", s.to_ascii_lowercase());
    const ROMANIZED_VI: &[&str] = &[" phim ", " tap ", " phan "];
    ROMANIZED_VI.iter().any(|w| padded.contains(*w))
}

fn has_vi_common_words(s: &str) -> bool {
    let cleaned: String =
        s.to_lowercase()
            .chars()
            .map(|c| match c {
                '.' | ',' | '!' | '?' | ':' | ';' | '"' | '\'' | '(' | ')' | '-' | '–' | '—'
                | '…' => ' ',
                _ => c,
            })
            .collect();
    let padded = format!(" {cleaned} ");
    const VI_COMMON_WORDS: &[&str] = &[
        " chào ",
        " nhà ",
        " làm ",
        " vào ",
        " tối ",
        " sáng ",
        " chiều ",
        " nói ",
        " nghe ",
        " biết ",
        " muốn ",
        " thích ",
        " lên ",
        " xuống ",
        " về ",
        " đi ",
        " ra ",
        " tới ",
        " đến ",
        " nào ",
        " sao ",
        " gì ",
        " đâu ",
        " quá ",
        " lắm ",
        " rất ",
        " cũng ",
        " vẫn ",
        " thôi ",
        " nhé ",
        " nha ",
        " không ",
        " của ",
        " này ",
        " đây ",
        " đó ",
        " rồi ",
        " nhưng ",
        " một ",
        " người ",
        " được ",
        " tiếng ",
        " ngày ",
        " tôi ",
        " mình ",
        " chúng ",
        " hãy ",
        " phải ",
        " đang ",
        " sẽ ",
        " đã ",
        " có ",
        " là ",
        " và ",
        " vì ",
        " để ",
        " với ",
    ];
    VI_COMMON_WORDS.iter().any(|w| padded.contains(w))
}

fn looks_vietnamese(s: &str) -> bool {
    let vi_strict = count_vi_strict_unique_chars(s);
    if has_non_latin_script(s) {
        return false;
    }
    if vi_strict == 0 && (has_non_vi_euro_chars(s) || looks_non_english_romance(s)) {
        return false;
    }
    let words = s.split_whitespace().count().max(1);
    if words <= 6 {
        if vi_strict >= 1 {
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
            return has_vi_common_words(s);
        }
        return false;
    }
    // Văn xuôi dài (mô tả phim): tiếng Việt thật luôn có nhiều ký tự đặc thù (không dùng chung Pháp/BĐN)
    vi_strict >= 2 && vi_strict * 18 >= words
}

pub fn needs_translation(text: &str, app_lang: &str) -> bool {
    let normalized = to_nfc(text.trim());
    let trimmed = normalized.as_str();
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
            count_vi_strict_unique_chars(trimmed) > 0
                || has_non_latin_script(trimmed)
                || looks_non_english_romance(trimmed)
                || looks_romanized_vietnamese_ascii(trimmed)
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

pub fn flush_cache_now() {
    flush_translation_cache();
}

pub fn translate_cached_only(text: &str, app_lang: &str) -> Option<String> {
    let trimmed = to_nfc(text.trim());
    if trimmed.is_empty() || !needs_translation(&trimmed, app_lang) {
        return None;
    }
    let tl = target_gtx_code(app_lang);
    cache_get(tl, &trimmed)
}

/// Dịch riêng cặp (tiêu đề, mô tả) của 1 bộ phim — tuyệt đối không trộn ngôn ngữ nguồn giữa nhiều phim.
pub async fn translate_card_pair(
    client: &reqwest::Client,
    title: &str,
    desc: Option<&str>,
    app_lang: &str,
) -> (String, Option<String>) {
    translate_card_pair_inner(client, title, desc, app_lang, true).await
}

/// Giống `translate_card_pair` nhưng hoãn ghi đĩa `translations.json` để caller flush 1 lần sau cả batch.
pub async fn translate_card_pair_deferred(
    client: &reqwest::Client,
    title: &str,
    desc: Option<&str>,
    app_lang: &str,
) -> (String, Option<String>) {
    translate_card_pair_inner(client, title, desc, app_lang, false).await
}

async fn translate_card_pair_inner(
    client: &reqwest::Client,
    title: &str,
    desc: Option<&str>,
    app_lang: &str,
    flush_disk: bool,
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
                            if flush_disk {
                                flush_translation_cache();
                            }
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
            if flush_disk {
                flush_translation_cache();
            }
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
    if changed && flush_disk {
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
                let cur_trimmed = lines[i].trim();
                if normalize_timing_line(cur_trimmed).is_some()
                    || (cur_trimmed.chars().all(|c| c.is_ascii_digit())
                        && lines
                            .get(i + 1)
                            .is_some_and(|nx| normalize_timing_line(nx.trim()).is_some()))
                {
                    break;
                }
                let no_ass = RE_ASS_TAG.replace_all(cur_trimmed, "");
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
                let is_dialog = body_lines.len() > 1
                    && body_lines
                        .iter()
                        .any(|l| l.starts_with('-') || l.starts_with('–') || l.starts_with('—'));
                let joined = if is_dialog {
                    body_lines.join("\n")
                } else {
                    body_lines.join(" ")
                };
                cues.push(SrtCue {
                    timing,
                    text: joined,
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
    let with_ass_newlines = raw.replace("\\N", "\n").replace("\\n", "\n");
    let no_ass = RE_ASS_TAG.replace_all(&with_ass_newlines, "");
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

async fn translate_live_cue_chunk_16(
    client: &reqwest::Client,
    texts: &[String],
    app_lang: &str,
    ai_cfg: Option<&AiTranslatorConfig>,
) -> Vec<(String, bool)> {
    const MAX_GTX_BATCH_LINES: usize = 12;
    const MAX_GTX_BATCH_CHARS: usize = 1400;

    if texts.is_empty() {
        return Vec::new();
    }

    struct SegSlot {
        src: String,
        out: String,
        changed: bool,
        pending: bool,
    }
    struct CueSlot {
        is_dialog: bool,
        segments: Vec<SegSlot>,
    }

    let tl = target_gtx_code(app_lang);
    let mut slots: Vec<CueSlot> = Vec::with_capacity(texts.len());
    let mut pending_refs: Vec<(usize, usize, String)> = Vec::new();

    for (cue_idx, raw) in texts.iter().enumerate() {
        let (segments, is_dialog) = prepare_live_cue_segments(raw);
        let mut seg_slots = Vec::with_capacity(segments.len());
        for (seg_idx, seg) in segments.into_iter().enumerate() {
            let src = to_nfc(&seg);
            if !needs_translation(&src, app_lang) {
                seg_slots.push(SegSlot {
                    out: src.clone(),
                    src,
                    changed: false,
                    pending: false,
                });
                continue;
            }
            if let Some(cached) = cache_get(tl, &src) {
                let changed = cached != src;
                seg_slots.push(SegSlot {
                    src,
                    out: cached,
                    changed,
                    pending: false,
                });
                continue;
            }
            let single_line = src.replace('\n', " ");
            pending_refs.push((cue_idx, seg_idx, single_line));
            seg_slots.push(SegSlot {
                out: src.clone(),
                src,
                changed: false,
                pending: true,
            });
        }
        slots.push(CueSlot {
            is_dialog,
            segments: seg_slots,
        });
    }

    let mut any_new_cache = false;
    if !pending_refs.is_empty() {
        let mut sub_batches: Vec<Vec<(usize, usize, String)>> = Vec::new();
        let mut cur_batch: Vec<(usize, usize, String)> = Vec::new();
        let mut cur_chars = 0usize;
        for item in pending_refs {
            let len = item.2.len();
            if !cur_batch.is_empty()
                && (cur_batch.len() >= MAX_GTX_BATCH_LINES
                    || cur_chars + len + 1 > MAX_GTX_BATCH_CHARS)
            {
                sub_batches.push(cur_batch);
                cur_batch = Vec::new();
                cur_chars = 0;
            }
            cur_chars += len + 1;
            cur_batch.push(item);
        }
        if !cur_batch.is_empty() {
            sub_batches.push(cur_batch);
        }

        for sub in sub_batches {
            if let Some(cfg) = ai_cfg.filter(|c| c.is_llm_enabled()) {
                let llm_items: Vec<(usize, String)> = sub
                    .iter()
                    .enumerate()
                    .map(|(i, (_, _, s))| (i, s.clone()))
                    .collect();
                if let Ok(mapped) = call_llm_batch(client, cfg, app_lang, &[], &llm_items).await {
                    for (local_idx, (cue_idx, seg_idx, _)) in sub.iter().enumerate() {
                        if let Some(raw_tr) = mapped.get(&local_idx) {
                            let clean = to_nfc(raw_tr.trim());
                            if !clean.is_empty() {
                                let seg_slot = &mut slots[*cue_idx].segments[*seg_idx];
                                cache_put(tl, &seg_slot.src, &clean);
                                seg_slot.changed = clean != seg_slot.src;
                                seg_slot.out = clean;
                                seg_slot.pending = false;
                                any_new_cache = true;
                            }
                        }
                    }
                }
            }

            let pending_after_llm: Vec<(usize, usize, String)> = sub
                .iter()
                .filter(|(cue_idx, seg_idx, _)| slots[*cue_idx].segments[*seg_idx].pending)
                .cloned()
                .collect();

            if pending_after_llm.len() >= 2 && !gtx_in_cooldown() {
                let joined = pending_after_llm
                    .iter()
                    .map(|(_, _, s)| s.as_str())
                    .collect::<Vec<_>>()
                    .join("\n");
                if let Some(translated) = call_gtx_once(client, &joined, tl).await {
                    let parts: Vec<&str> = translated.split('\n').collect();
                    if parts.len() == pending_after_llm.len() {
                        for ((cue_idx, seg_idx, _), part) in
                            pending_after_llm.iter().zip(parts.iter())
                        {
                            let clean = to_nfc(part.trim());
                            if !clean.is_empty() {
                                let seg_slot = &mut slots[*cue_idx].segments[*seg_idx];
                                cache_put(tl, &seg_slot.src, &clean);
                                seg_slot.changed = clean != seg_slot.src;
                                seg_slot.out = clean;
                                seg_slot.pending = false;
                                any_new_cache = true;
                            }
                        }
                    }
                }
            }

            let mut remaining: Vec<(usize, usize, String)> = Vec::new();
            for (cue_idx, seg_idx, _) in sub {
                let seg_slot = &mut slots[cue_idx].segments[seg_idx];
                if !seg_slot.pending {
                    continue;
                }
                if let Some(cached) = cache_get(tl, &seg_slot.src) {
                    seg_slot.changed = cached != seg_slot.src;
                    seg_slot.out = cached;
                    seg_slot.pending = false;
                    continue;
                }
                remaining.push((cue_idx, seg_idx, seg_slot.src.clone()));
            }
            if !remaining.is_empty() {
                let sem = Arc::new(tokio::sync::Semaphore::new(4));
                let mut futs = Vec::with_capacity(remaining.len());
                for (cue_idx, seg_idx, src) in remaining {
                    let c = client.clone();
                    let code = tl.to_string();
                    let s = Arc::clone(&sem);
                    futs.push(tokio::spawn(async move {
                        let _permit = s.acquire_owned().await.ok();
                        let tr = call_gtx(&c, &src, &code).await;
                        (cue_idx, seg_idx, tr)
                    }));
                }
                for h in futs {
                    if let Ok((cue_idx, seg_idx, Some(tr))) = h.await {
                        let seg_slot = &mut slots[cue_idx].segments[seg_idx];
                        cache_put(tl, &seg_slot.src, &tr);
                        seg_slot.changed = tr != seg_slot.src;
                        seg_slot.out = tr;
                        seg_slot.pending = false;
                        any_new_cache = true;
                    }
                }
                for slot in &mut slots {
                    for seg_slot in &mut slot.segments {
                        seg_slot.pending = false;
                    }
                }
            }
        }
    }

    if any_new_cache {
        let count = LIVE_DIRTY_COUNT.fetch_add(1, Ordering::Relaxed) + 1;
        if count % 10 == 0 {
            flush_translation_cache();
        }
    }

    let mut out = Vec::with_capacity(texts.len());
    for slot in slots {
        if slot.segments.is_empty() {
            out.push((String::new(), false));
            continue;
        }
        let any_changed = slot.segments.iter().any(|s| s.changed);
        let parts: Vec<String> = slot.segments.into_iter().map(|s| s.out).collect();
        let joined = if slot.is_dialog {
            parts.join("\n")
        } else {
            parts.join(" ")
        };
        out.push((to_nfc(&joined), any_changed));
    }
    out
}

/// Dịch nhanh theo lô các câu phụ đề trong cửa sổ đệm trước để giữ ngữ cảnh và hạn chế gọi mạng rời rạc.
pub async fn translate_live_cue_batch(
    client: &reqwest::Client,
    texts: &[String],
    app_lang: &str,
) -> Vec<(String, bool)> {
    translate_live_cue_batch_with_ai(client, texts, app_lang, None).await
}

/// Dịch nhanh theo lô có ưu tiên AI LLM (nếu người dùng đã cấu hình API Key), fallback về GTX/MyMemory.
pub async fn translate_live_cue_batch_with_ai(
    client: &reqwest::Client,
    texts: &[String],
    app_lang: &str,
    ai_cfg: Option<&AiTranslatorConfig>,
) -> Vec<(String, bool)> {
    if texts.is_empty() {
        return Vec::new();
    }
    let mut out = Vec::with_capacity(texts.len());
    for chunk in texts.chunks(16) {
        out.extend(translate_live_cue_chunk_16(client, chunk, app_lang, ai_cfg).await);
    }
    out
}

#[derive(Debug, Clone, Default)]
pub struct AiTranslatorConfig {
    pub provider: String,
    pub api_key: String,
    pub model: String,
    pub base_url: String,
    pub media_title: String,
    pub media_type: String,
    pub style_hint: String,
}

impl AiTranslatorConfig {
    pub fn is_llm_enabled(&self) -> bool {
        !self.api_key.trim().is_empty() && !self.provider.trim().eq_ignore_ascii_case("gtx")
    }

    pub fn resolved_provider(&self) -> String {
        let p = self.provider.trim().to_ascii_lowercase();
        if p.is_empty() {
            "gemini".to_string()
        } else {
            p
        }
    }

    pub fn resolved_model(&self) -> String {
        let custom = self.model.trim();
        if !custom.is_empty() {
            return custom.to_string();
        }
        match self.resolved_provider().as_str() {
            "gemini" => "gemini-3.5-flash-lite".to_string(),
            "groq" => "llama-3.3-70b-versatile".to_string(),
            "openrouter" => "google/gemini-2.5-flash".to_string(),
            _ => "gpt-4o-mini".to_string(),
        }
    }

    pub fn resolved_openai_base_url(&self) -> String {
        match self.resolved_provider().as_str() {
            "groq" => "https://api.groq.com/openai/v1".to_string(),
            "openrouter" => "https://openrouter.ai/api/v1".to_string(),
            _ => {
                let custom = self.base_url.trim().trim_end_matches('/');
                if custom.is_empty() {
                    "https://api.openai.com/v1".to_string()
                } else {
                    custom.to_string()
                }
            }
        }
    }
}

fn strip_markdown_code_fence(raw: &str) -> &str {
    let trimmed = raw.trim();
    if let Some(rest) = trimmed.strip_prefix("```") {
        let after_lang = rest.split_once('\n').map(|(_, body)| body).unwrap_or(rest);
        if let Some(stripped) = after_lang.trim_end().strip_suffix("```") {
            return stripped.trim();
        }
        return after_lang.trim();
    }
    trimmed
}

pub fn parse_llm_batch_json(raw: &str) -> Option<HashMap<usize, String>> {
    let cleaned = strip_markdown_code_fence(raw);
    let val: Value = serde_json::from_str(cleaned).ok()?;
    let arr = if let Some(items) = val.get("items").and_then(|v| v.as_array()) {
        items
    } else {
        val.as_array()?
    };
    let mut map = HashMap::with_capacity(arr.len());
    for entry in arr {
        let id = entry.get("id").and_then(|v| v.as_u64()).or_else(|| {
            entry
                .get("id")
                .and_then(|v| v.as_str())
                .and_then(|s| s.parse::<u64>().ok())
        })? as usize;
        if let Some(text) = entry.get("text").and_then(|v| v.as_str()) {
            let norm = to_nfc(text.trim());
            if !norm.is_empty() {
                map.insert(id, norm);
            }
        }
    }
    if map.is_empty() {
        None
    } else {
        Some(map)
    }
}

fn build_llm_subtitle_prompts(
    cfg: &AiTranslatorConfig,
    target_lang: &str,
    prev_context: &[(String, String)],
    items: &[(usize, String)],
) -> (String, String) {
    let tl = norm_app_lang(target_lang);
    let system_prompt = if tl == "vi" {
        let style_desc = match cfg.style_hint.trim().to_ascii_lowercase().as_str() {
            "casual" => "Ưu tiên văn phong đời thường, gần gũi, khẩu ngữ tự nhiên (bạn thân dùng tao/mày hoặc cậu/tớ, người yêu dùng anh/em, gia đình dùng con/bố/mẹ/chú/bác).",
            "formal" => "Ưu tiên văn phong lịch sự, chỉn chu, tôn trọng (tôi/anh/chị/ông/bà/ngài) khi nhân vật chưa thân hoặc trong bối cảnh công việc/tòa án/quân đội.",
            _ => "Văn phong điện ảnh Netflix tự nhiên, linh hoạt theo đúng mối quan hệ và cảm xúc từng cảnh thoại.",
        };
        format!(
            "Bạn là chuyên gia biên dịch phụ đề phim chiếu rạp và Netflix sang tiếng Việt.\n\
            Quy tắc bắt buộc:\n\
            1. XƯNG HÔ ĐÚNG NGỮ CẢNH: Dựa vào cả đoạn hội thoại, mối quan hệ, tuổi tác, địa vị và cảm xúc để chọn đại từ xưng hô tiếng Việt tự nhiên (anh/em, tao/mày, cậu/tớ, con/bố/mẹ, cháu/bác, tôi/ông/chị, huynh/đệ, ngài/tôi...). TUYỆT ĐỐI KHÔNG dịch máy móc 'I = tôi', 'you = bạn' khi ngữ cảnh là bạn bè, người yêu, gia đình, kẻ thù hay cấp trên/dưới.\n\
            2. {style_desc}\n\
            3. LIỀN MẠCH GIỮA CÁC DÒNG: Đọc trọn đoạn hội thoại liên tiếp; nếu một câu tiếng gốc bị tách qua 2–3 dòng phụ đề thì dịch trọn nghĩa tự nhiên rồi chia lại khớp đúng từng id.\n\
            4. PHỤ ĐỀ SẮC GỌN: Dịch thoáng thành ngữ/tiếng lóng, giữ nguyên tên riêng nhân vật/địa danh, giữ dấu gạch ngang '- ' ở đầu mỗi dòng khi có 2 người nói, không thêm chú thích thừa.\n\
            5. ĐỊNH DẠNG ĐẦU RA: CHỈ trả về JSON hợp lệ dạng {{\"items\":[{{\"id\":0,\"text\":\"...\"}}]}} với ĐÚNG và ĐỦ mọi id đầu vào. Không dùng markdown, không giải thích."
        )
    } else {
        format!(
            "You are a professional Netflix film subtitle translator. Translate the following dialogue cues naturally into target language '{tl}'. Preserve character tone, cross-cue sentence continuity, proper nouns, and '- ' multi-speaker dashes. Output ONLY valid JSON matching {{\"items\":[{{\"id\":0,\"text\":\"...\"}}]}} with every input id preserved."
        )
    };

    let mut user_prompt = String::new();
    let title = cfg.media_title.trim();
    if !title.is_empty() {
        let kind = if cfg.media_type.trim().eq_ignore_ascii_case("series") {
            "Phim bộ / Series"
        } else {
            "Phim lẻ / Movie"
        };
        user_prompt.push_str(&format!("[FILM]: {title} ({kind})\n\n"));
    }
    if !prev_context.is_empty() {
        user_prompt.push_str("[PREVIOUS CONTEXT - giữ nhất quán cách xưng hô]\n");
        for (src, dst) in prev_context {
            user_prompt.push_str(&format!(
                "- {} => {}\n",
                src.replace('\n', " / "),
                dst.replace('\n', " / ")
            ));
        }
        user_prompt.push('\n');
    }
    let payload_items: Vec<Value> = items
        .iter()
        .map(|(id, text)| serde_json::json!({ "id": id, "text": text }))
        .collect();
    let items_json = serde_json::to_string(&payload_items).unwrap_or_else(|_| "[]".to_string());
    user_prompt.push_str("[LINES TO TRANSLATE]\n");
    user_prompt.push_str(&items_json);
    (system_prompt, user_prompt)
}

async fn call_gemini_batch(
    client: &reqwest::Client,
    cfg: &AiTranslatorConfig,
    system_prompt: &str,
    user_prompt: &str,
) -> Result<String, (u16, String)> {
    let model = cfg.resolved_model();
    let url =
        format!("https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent");
    let body = serde_json::json!({
        "systemInstruction": {
            "parts": [{ "text": system_prompt }]
        },
        "contents": [{
            "role": "user",
            "parts": [{ "text": user_prompt }]
        }],
        "generationConfig": {
            "temperature": 0.25,
            "responseMimeType": "application/json"
        }
    });
    let resp = client
        .post(&url)
        .header("x-goog-api-key", cfg.api_key.trim())
        .header("Content-Type", "application/json")
        .json(&body)
        .timeout(Duration::from_secs(25))
        .send()
        .await
        .map_err(|e| (0u16, format!("Lỗi kết nối Gemini: {e}")))?;
    let status = resp.status().as_u16();
    let text = resp
        .text()
        .await
        .map_err(|e| (status, format!("Không đọc được phản hồi Gemini: {e}")))?;
    if !(200..=299).contains(&status) {
        return Err((status, format!("Gemini trả về HTTP {status}")));
    }
    let val: Value = serde_json::from_str(&text)
        .map_err(|_| (status, "Phản hồi JSON từ Gemini không hợp lệ.".to_string()))?;
    let content = val
        .get("candidates")
        .and_then(|v| v.as_array())
        .and_then(|arr| arr.first())
        .and_then(|c| c.get("content"))
        .and_then(|c| c.get("parts"))
        .and_then(|p| p.as_array())
        .and_then(|arr| arr.first())
        .and_then(|part| part.get("text"))
        .and_then(|v| v.as_str())
        .ok_or_else(|| (status, "Gemini không trả về nội dung phụ đề.".to_string()))?;
    Ok(content.to_string())
}

async fn call_openai_compat_batch(
    client: &reqwest::Client,
    cfg: &AiTranslatorConfig,
    system_prompt: &str,
    user_prompt: &str,
) -> Result<String, (u16, String)> {
    let base = cfg.resolved_openai_base_url();
    let url = format!("{base}/chat/completions");
    let body = serde_json::json!({
        "model": cfg.resolved_model(),
        "temperature": 0.25,
        "response_format": { "type": "json_object" },
        "messages": [
            { "role": "system", "content": system_prompt },
            { "role": "user", "content": user_prompt }
        ]
    });
    let resp = client
        .post(&url)
        .header("Authorization", format!("Bearer {}", cfg.api_key.trim()))
        .header("Content-Type", "application/json")
        .json(&body)
        .timeout(Duration::from_secs(25))
        .send()
        .await
        .map_err(|e| (0u16, format!("Lỗi kết nối máy chủ AI: {e}")))?;
    let status = resp.status().as_u16();
    let text = resp
        .text()
        .await
        .map_err(|e| (status, format!("Không đọc được phản hồi AI: {e}")))?;
    if !(200..=299).contains(&status) {
        return Err((status, format!("Máy chủ AI trả về HTTP {status}")));
    }
    let val: Value = serde_json::from_str(&text).map_err(|_| {
        (
            status,
            "Phản hồi JSON từ máy chủ AI không hợp lệ.".to_string(),
        )
    })?;
    let content = val
        .get("choices")
        .and_then(|v| v.as_array())
        .and_then(|arr| arr.first())
        .and_then(|c| c.get("message"))
        .and_then(|m| m.get("content"))
        .and_then(|v| v.as_str())
        .ok_or_else(|| {
            (
                status,
                "Máy chủ AI không trả về nội dung phụ đề.".to_string(),
            )
        })?;
    Ok(content.to_string())
}

async fn call_llm_batch(
    client: &reqwest::Client,
    cfg: &AiTranslatorConfig,
    target_lang: &str,
    prev_context: &[(String, String)],
    items: &[(usize, String)],
) -> Result<HashMap<usize, String>, (u16, String)> {
    let (system_prompt, user_prompt) =
        build_llm_subtitle_prompts(cfg, target_lang, prev_context, items);
    let raw = if cfg.resolved_provider() == "gemini" {
        call_gemini_batch(client, cfg, &system_prompt, &user_prompt).await?
    } else {
        call_openai_compat_batch(client, cfg, &system_prompt, &user_prompt).await?
    };
    parse_llm_batch_json(&raw)
        .ok_or_else(|| (0u16, "Không phân tích được JSON phụ đề từ AI.".to_string()))
}

fn friendly_ai_error(status: u16, msg: &str) -> String {
    match status {
        401 | 403 => {
            "API Key không hợp lệ hoặc không có quyền truy cập (HTTP 401/403).".to_string()
        }
        429 => "Hết hạn mức tạm thời (HTTP 429). Vui lòng đợi vài giây rồi thử lại.".to_string(),
        404 => "Không tìm thấy model AI đã chọn (HTTP 404). Kiểm tra lại tên model.".to_string(),
        _ => msg.to_string(),
    }
}

pub async fn test_ai_translator(
    client: &reqwest::Client,
    cfg: &AiTranslatorConfig,
    target_lang: &str,
) -> Result<(String, String, String), String> {
    if !cfg.is_llm_enabled() {
        return Err("Chưa nhập API Key hoặc đang chọn Google Translate (GTX).".to_string());
    }
    let sample_lines = vec![
        (0usize, "- Hey, are you okay?".to_string()),
        (1usize, "- I'm fine, stop worrying about me.".to_string()),
        (2usize, "Don't lie to me, bro.".to_string()),
    ];
    let map = call_llm_batch(client, cfg, target_lang, &[], &sample_lines)
        .await
        .map_err(|(code, msg)| friendly_ai_error(code, &msg))?;
    let mut lines = Vec::with_capacity(sample_lines.len());
    for (id, src) in &sample_lines {
        let tr = map.get(id).cloned().unwrap_or_else(|| src.clone());
        lines.push(tr);
    }
    Ok((
        cfg.resolved_provider(),
        cfg.resolved_model(),
        lines.join("\n"),
    ))
}

pub async fn translate_subtitle_url_to_file(
    client: &reqwest::Client,
    sub_url: &str,
    target_lang: &str,
    out_path: &Path,
    ai_cfg: Option<&AiTranslatorConfig>,
) -> Result<(String, String), String> {
    let want_llm = ai_cfg.is_some_and(AiTranslatorConfig::is_llm_enabled);
    let cached_engine = if want_llm { "llm" } else { "gtx" };
    if let Ok(meta) = fs::metadata(out_path) {
        if meta.len() > 64 {
            return Ok((
                out_path.to_string_lossy().to_string(),
                cached_engine.to_string(),
            ));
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
    let mut done = vec![false; cues.len()];
    let mut translated_count = 0usize;
    let mut llm_translated_count = 0usize;

    // 1. Ưu tiên dịch AI ngữ cảnh theo từng lô liên tiếp (giữ mạch xưng hô xuyên suốt phim)
    if let Some(cfg) = ai_cfg.filter(|c| c.is_llm_enabled()) {
        let mut llm_batches: Vec<Vec<(usize, String)>> = Vec::new();
        let mut cur: Vec<(usize, String)> = Vec::new();
        let mut cur_chars = 0usize;
        for (idx, cue) in cues.iter().enumerate() {
            let clean = cue.text.trim().to_string();
            if !cur.is_empty() && (cur.len() >= 30 || cur_chars + clean.len() > 3200) {
                llm_batches.push(cur);
                cur = Vec::new();
                cur_chars = 0;
            }
            cur_chars += clean.len() + 1;
            cur.push((idx, clean));
        }
        if !cur.is_empty() {
            llm_batches.push(cur);
        }

        let mut prev_context: Vec<(String, String)> = Vec::with_capacity(4);
        let mut consecutive_failures = 0usize;
        for batch in llm_batches {
            match call_llm_batch(client, cfg, target_lang, &prev_context, &batch).await {
                Ok(map) => {
                    consecutive_failures = 0;
                    for (idx, src) in &batch {
                        if let Some(tr) = map.get(idx) {
                            let clean = to_nfc(tr.trim());
                            if !clean.is_empty() {
                                cues[*idx].text = clean.clone();
                                if !done[*idx] {
                                    done[*idx] = true;
                                    translated_count += 1;
                                    llm_translated_count += 1;
                                }
                                if prev_context.len() >= 4 {
                                    prev_context.remove(0);
                                }
                                prev_context.push((src.clone(), clean));
                            }
                        }
                    }
                }
                Err((status, _)) => {
                    if status == 401 || status == 403 {
                        break;
                    }
                    consecutive_failures += 1;
                    if consecutive_failures >= 2 {
                        break;
                    }
                }
            }
        }
    }

    // 2. Fallback GTX cho toàn bộ câu còn chưa dịch (hoặc khi chưa cấu hình AI key)
    let mut batches: Vec<Vec<(usize, String)>> = Vec::new();
    let mut current: Vec<(usize, String)> = Vec::new();
    let mut char_len = 0usize;

    for (idx, cue) in cues.iter().enumerate() {
        if done[idx] {
            continue;
        }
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

    if !batches.is_empty() && !gtx_in_cooldown() {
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
                if let Ok((items, opt_translated)) = h.await {
                    let mut matched = false;
                    if let Some(translated) = opt_translated {
                        let parts: Vec<&str> = translated.split('\n').collect();
                        if parts.len() == items.len() {
                            for ((idx, _), tr_line) in items.iter().zip(parts.iter()) {
                                let clean = to_nfc(tr_line.trim());
                                if !clean.is_empty() && !done[*idx] {
                                    cues[*idx].text = clean;
                                    done[*idx] = true;
                                    translated_count += 1;
                                }
                            }
                            matched = true;
                        }
                    }
                    if !matched {
                        // Fallback chia nhỏ cụm 5 câu hoặc từng câu qua call_gtx (kèm MyMemory)
                        for sub_chunk in items.chunks(5) {
                            if gtx_in_cooldown() {
                                for (idx, line_txt) in sub_chunk {
                                    if done[*idx] {
                                        continue;
                                    }
                                    if let Some(tr) = call_mymemory(client, line_txt, tl).await {
                                        let clean = to_nfc(tr.trim());
                                        if !clean.is_empty() {
                                            cues[*idx].text = clean;
                                            done[*idx] = true;
                                            translated_count += 1;
                                        }
                                    }
                                }
                                continue;
                            }
                            let joined_sub = sub_chunk
                                .iter()
                                .map(|(_, t)| t.as_str())
                                .collect::<Vec<_>>()
                                .join("\n");
                            let sub_tr = if sub_chunk.len() >= 2 {
                                call_gtx_once(client, &joined_sub, tl).await
                            } else {
                                None
                            };
                            let sub_parts = sub_tr
                                .as_deref()
                                .map(|t| t.split('\n').collect::<Vec<_>>())
                                .filter(|p| p.len() == sub_chunk.len());
                            if let Some(parts) = sub_parts {
                                for ((idx, _), tr_line) in sub_chunk.iter().zip(parts.iter()) {
                                    let clean = to_nfc(tr_line.trim());
                                    if !clean.is_empty() && !done[*idx] {
                                        cues[*idx].text = clean;
                                        done[*idx] = true;
                                        translated_count += 1;
                                    }
                                }
                            } else {
                                for (idx, line_txt) in sub_chunk {
                                    if done[*idx] {
                                        continue;
                                    }
                                    if let Some(tr) = call_gtx(client, line_txt, tl).await {
                                        let clean = to_nfc(tr.trim());
                                        if !clean.is_empty() {
                                            cues[*idx].text = clean;
                                            done[*idx] = true;
                                            translated_count += 1;
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // Không bao giờ ghi tệp gốc chưa dịch đủ >= 90% ra đĩa để tránh cache hỏng vĩnh viễn
    if translated_count * 10 < cues.len() * 9 {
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
    let engine = if llm_translated_count * 2 >= cues.len() {
        "llm"
    } else {
        "gtx"
    };
    Ok((out_path.to_string_lossy().to_string(), engine.to_string()))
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
        assert_eq!(cues[0].text, "Hello world Second line");
        assert_eq!(cues[1].timing, "01:02:03,400 --> 01:02:05,900");
        assert_eq!(cues[1].text, "Bye!");

        let out = format_srt_cues(&cues);
        assert!(out.contains("1\n00:00:12,345 --> 00:00:15,678\nHello world Second line\n"));
        assert!(out.contains("2\n01:02:03,400 --> 01:02:05,900\nBye!\n"));

        // Thoại 2 người bắt đầu bằng '-' giữ nguyên dấu xuống dòng
        let dialog_vtt = "00:00:01.000 --> 00:00:03.000\n- Are you okay?\n- I'm fine.\n";
        let dcues = parse_sub_cues(dialog_vtt);
        assert_eq!(dcues.len(), 1);
        assert_eq!(dcues[0].text, "- Are you okay?\n- I'm fine.");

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

    #[test]
    fn test_multilingual_short_phrases_and_non_latin_detection() {
        for foreign in [
            "Está bien",
            "Más rápido",
            "C'est déjà fini",
            "Bientôt",
            "Très bien",
            "Cómo estás",
            "नमस्ते दोस्त",
            "Γεια σου",
            "שלום עולם",
            "សួស្តី",
        ] {
            assert!(
                needs_translation(foreign, "vi"),
                "Expected needs_translation=true for: {foreign}"
            );
        }

        for vi in [
            "Xin chào",
            "Ngày tồi tệ",
            "Không sao đâu",
            "Đi về nhà",
            "Làm gì vậy?",
            "Phim này hay",
        ] {
            assert!(
                !needs_translation(vi, "vi"),
                "Expected needs_translation=false for: {vi}"
            );
        }
        // NFD tiếng Việt vẫn phải nhận diện đúng là tiếng Việt
        assert!(!needs_translation(
            "Pho\u{0300}ng na\u{0300}y ra\u{0302}\u{0301}t \u{0111}e\u{0323}p",
            "vi"
        ));

        let no_blank_srt = "1\n00:00:01,000 --> 00:00:02,000\nLine one\n2\n00:00:03,000 --> 00:00:04,000\nLine two\n";
        let parsed = parse_sub_cues(no_blank_srt);
        assert_eq!(parsed.len(), 2);
        assert_eq!(parsed[0].text, "Line one");
        assert_eq!(parsed[1].text, "Line two");
    }

    #[test]
    fn test_translate_live_cue_batch_handles_empty_vi_and_music() {
        let rt = tokio::runtime::Runtime::new().expect("tokio runtime");
        let client = reqwest::Client::new();
        rt.block_on(async {
            let empty = translate_live_cue_batch(&client, &[], "vi").await;
            assert!(empty.is_empty());

            let inputs = vec![
                "Xin chào".to_string(),
                "♪ ♫".to_string(),
                "Đi về nhà thôi.".to_string(),
            ];
            let res = translate_live_cue_batch(&client, &inputs, "vi").await;
            assert_eq!(res.len(), 3);
            assert_eq!(res[0], ("Xin chào".to_string(), false));
            assert_eq!(res[1], ("".to_string(), false));
            assert_eq!(res[2], ("Đi về nhà thôi.".to_string(), false));

            let disabled_cfg = AiTranslatorConfig {
                provider: "off".to_string(),
                api_key: String::new(),
                ..Default::default()
            };
            let res_ai_off =
                translate_live_cue_batch_with_ai(&client, &inputs, "vi", Some(&disabled_cfg)).await;
            assert_eq!(res_ai_off, res);
            let res_none = translate_live_cue_batch_with_ai(&client, &inputs, "vi", None).await;
            assert_eq!(res_none, res);
        });
    }

    #[test]
    fn test_parse_llm_batch_json_handles_plain_fenced_and_array() {
        let plain = r#"{"items":[{"id":0,"text":"Anh ổn không?"},{"id":1,"text":"Em ổn mà."}]}"#;
        let m1 = parse_llm_batch_json(plain).expect("plain json");
        assert_eq!(m1.get(&0).map(String::as_str), Some("Anh ổn không?"));
        assert_eq!(m1.get(&1).map(String::as_str), Some("Em ổn mà."));

        let fenced = "```json\n{\"items\":[{\"id\":\"2\",\"text\":\"Đừng nói dối tao!\"}]}\n```";
        let m2 = parse_llm_batch_json(fenced).expect("fenced json");
        assert_eq!(m2.get(&2).map(String::as_str), Some("Đừng nói dối tao!"));

        let arr = r#"[{"id":5,"text":"Đi thôi cậu."}]"#;
        let m3 = parse_llm_batch_json(arr).expect("array json");
        assert_eq!(m3.get(&5).map(String::as_str), Some("Đi thôi cậu."));

        assert!(parse_llm_batch_json("not valid json").is_none());
    }

    #[test]
    fn test_ai_translator_config_defaults_and_enabled() {
        let empty = AiTranslatorConfig::default();
        assert!(!empty.is_llm_enabled());
        assert_eq!(empty.resolved_provider(), "gemini");
        assert_eq!(empty.resolved_model(), "gemini-3.5-flash-lite");

        let gtx = AiTranslatorConfig {
            provider: "gtx".to_string(),
            api_key: "sk-ignored".to_string(),
            ..Default::default()
        };
        assert!(!gtx.is_llm_enabled());

        let groq = AiTranslatorConfig {
            provider: "groq".to_string(),
            api_key: "gsk_test".to_string(),
            ..Default::default()
        };
        assert!(groq.is_llm_enabled());
        assert_eq!(groq.resolved_model(), "llama-3.3-70b-versatile");
        assert_eq!(
            groq.resolved_openai_base_url(),
            "https://api.groq.com/openai/v1"
        );

        let custom = AiTranslatorConfig {
            provider: "custom".to_string(),
            api_key: "sk-test".to_string(),
            model: "my-model".to_string(),
            base_url: "https://example.com/v1/".to_string(),
            ..Default::default()
        };
        assert!(custom.is_llm_enabled());
        assert_eq!(custom.resolved_model(), "my-model");
        assert_eq!(custom.resolved_openai_base_url(), "https://example.com/v1");
    }
}
