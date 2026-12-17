use std::collections::HashMap;
use std::fs;
use std::path::Path;
use std::sync::RwLock;
use std::time::Duration;

use once_cell::sync::Lazy;
use regex::Regex;
use serde_json::Value;

use crate::i18n::norm_app_lang;
use crate::text_vi::{has_vietnamese_diacritics, to_nfc};

static TRANSLATE_CACHE: Lazy<RwLock<HashMap<(String, String), String>>> =
    Lazy::new(|| RwLock::new(HashMap::new()));

static RE_VTT_TIME: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r"^(?:(\d{1,2}):)?(\d{2}):(\d{2})[.,](\d{3})\s*-->\s*(?:(\d{1,2}):)?(\d{2}):(\d{2})[.,](\d{3})")
        .expect("vtt time regex")
});
static RE_TAG: Lazy<Regex> = Lazy::new(|| Regex::new(r"<[^>]+>").expect("tag regex"));

const MAX_CACHE_ENTRIES: usize = 2000;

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

fn has_non_latin_script(s: &str) -> bool {
    s.chars().any(|c| {
        ('\u{0400}'..='\u{04FF}').contains(&c) // Cyrillic
            || ('\u{0E00}'..='\u{0E7F}').contains(&c) // Thai
            || ('\u{0600}'..='\u{06FF}').contains(&c) // Arabic
            || has_hangul(s)
            || has_kana(s)
            || has_cjk(s)
    })
}

pub fn needs_translation(text: &str, app_lang: &str) -> bool {
    let trimmed = text.trim();
    if trimmed.is_empty() {
        return false;
    }
    let alpha_count = trimmed.chars().filter(|c| c.is_alphabetic()).count();
    if alpha_count <= 2 {
        return false;
    }
    match norm_app_lang(app_lang) {
        "ko" => !has_hangul(trimmed),
        "ja" => !has_kana(trimmed) && !has_cjk(trimmed),
        "zh" => !has_cjk(trimmed),
        "vi" => !has_vietnamese_diacritics(trimmed),
        "en" => has_vietnamese_diacritics(trimmed) || has_non_latin_script(trimmed),
        _ => false,
    }
}

fn cache_get(lang: &str, text: &str) -> Option<String> {
    let guard = TRANSLATE_CACHE.read().ok()?;
    guard.get(&(lang.to_string(), text.to_string())).cloned()
}

fn cache_put(lang: &str, src: &str, translated: &str) {
    if let Ok(mut guard) = TRANSLATE_CACHE.write() {
        if guard.len() >= MAX_CACHE_ENTRIES {
            let keys: Vec<(String, String)> = guard.keys().take(400).cloned().collect();
            for k in keys {
                guard.remove(&k);
            }
        }
        guard.insert((lang.to_string(), src.to_string()), translated.to_string());
    }
}

async fn call_gtx(client: &reqwest::Client, text: &str, target_code: &str) -> Option<String> {
    let enc: String = url::form_urlencoded::byte_serialize(text.as_bytes()).collect();
    let url = format!(
        "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl={target_code}&dt=t&q={enc}"
    );
    let resp = client
        .get(&url)
        .timeout(Duration::from_millis(5000))
        .send()
        .await
        .ok()?;
    if !resp.status().is_success() {
        return None;
    }
    let val: Value = resp.json().await.ok()?;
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

pub async fn translate_text(client: &reqwest::Client, text: &str, app_lang: &str) -> String {
    let trimmed = text.trim();
    if trimmed.is_empty() || !needs_translation(trimmed, app_lang) {
        return to_nfc(trimmed);
    }
    let tl = target_gtx_code(app_lang);
    if let Some(cached) = cache_get(tl, trimmed) {
        return cached;
    }
    if let Some(res) = call_gtx(client, trimmed, tl).await {
        cache_put(tl, trimmed, &res);
        return res;
    }
    to_nfc(trimmed)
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
    let mut pending: Vec<(usize, String)> = Vec::new();

    for (idx, line) in out.iter_mut().enumerate() {
        if line.is_empty() || !needs_translation(line, app_lang) {
            continue;
        }
        if let Some(cached) = cache_get(tl, line) {
            *line = cached;
        } else {
            pending.push((idx, line.replace('\n', " ")));
        }
    }
    if pending.is_empty() {
        return out;
    }

    let mut chunk: Vec<(usize, String)> = Vec::new();
    let mut char_len = 0usize;
    let mut chunks: Vec<Vec<(usize, String)>> = Vec::new();
    for item in pending {
        let item_len = item.1.len() + 1;
        if !chunk.is_empty() && char_len + item_len > 2200 {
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

    for batch in chunks {
        let joined = batch
            .iter()
            .map(|(_, t)| t.as_str())
            .collect::<Vec<_>>()
            .join("\n");
        if let Some(translated) = call_gtx(client, &joined, tl).await {
            let parts: Vec<&str> = translated.split('\n').collect();
            if parts.len() == batch.len() {
                for ((idx, src), tr) in batch.iter().zip(parts.iter()) {
                    let clean = to_nfc(tr.trim());
                    if !clean.is_empty() {
                        cache_put(tl, src, &clean);
                        out[*idx] = clean;
                    }
                }
            } else {
                for (idx, src) in batch {
                    if let Some(single) = call_gtx(client, &src, tl).await {
                        cache_put(tl, &src, &single);
                        out[idx] = single;
                    }
                }
            }
        }
    }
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
                let stripped = RE_TAG.replace_all(lines[i].trim(), "");
                let clean = stripped.trim();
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
        if !current.is_empty() && (current.len() >= 35 || char_len + clean.len() > 2000) {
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

    for chunk in batches.chunks(3) {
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
                let tr = call_gtx(&c, &joined, &code).await;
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
                        }
                    }
                }
            }
        }
    }

    if let Some(parent) = out_path.parent() {
        fs::create_dir_all(parent).map_err(|e| format!("create_dir_all failed: {e}"))?;
    }
    let srt = format_srt_cues(&cues);
    let tmp = out_path.with_extension("tmp");
    fs::write(&tmp, srt.as_bytes()).map_err(|e| format!("write sub tmp failed: {e}"))?;
    fs::rename(&tmp, out_path).map_err(|e| format!("rename sub failed: {e}"))?;
    Ok(out_path.to_string_lossy().to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_needs_translation_detects_scripts_accurately() {
        assert!(needs_translation("The Gorge", "vi"));
        assert!(!needs_translation("Ngày tồi tệ", "vi"));
        assert!(needs_translation("Ngày tồi tệ", "en"));
        assert!(!needs_translation("Bad Day", "en"));
        assert!(needs_translation("Bad Day", "ko"));
        assert!(!needs_translation("나쁜 날", "ko"));
        assert!(needs_translation("Bad Day", "ja"));
        assert!(!needs_translation("悪い日", "ja"));
        assert!(needs_translation("Bad Day", "zh"));
        assert!(!needs_translation("糟糕的一天", "zh"));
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
    }
}
