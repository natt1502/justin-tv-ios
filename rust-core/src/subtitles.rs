use std::collections::{HashMap, HashSet};
use std::time::Duration;

use once_cell::sync::Lazy;
use regex::Regex;
use serde_json::Value;

use crate::i18n::{
    preferred_sub_iso, sub_embedded_suffix, sub_exact_hash_tag, sub_lang_label, sub_rip_match_tag,
};
use crate::models::{AddonEntry, StreamSubHint, SubtitleItem};

static RE_RELEASE_GROUP: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r"(?i)-([a-z0-9]{2,14})(?:\.[a-z0-9]{2,4})?$").expect("release group regex")
});

#[derive(Debug, Clone, Copy)]
pub struct SubtitleQuery<'a> {
    pub media_type: &'a str,
    pub video_id: &'a str,
    pub imdb_id: Option<&'a str>,
    pub filename: Option<&'a str>,
    pub video_size: Option<u64>,
    pub video_hash: Option<&'a str>,
    pub stream_subs: &'a [StreamSubHint],
    pub preferred_sub_lang: &'a str,
    pub app_lang: &'a str,
    pub suppress_auto_start: bool,
}

#[derive(Debug, Clone)]
pub struct RawAddonSub {
    pub url: String,
    pub lang: String,
    pub addon_name: String,
    pub is_hash_match: bool,
    pub release_format: String,
    pub release_group: String,
    pub release_name: String,
    pub fps_milli: Option<i64>,
    pub ai_translated: bool,
    pub from_trusted: bool,
}

pub fn subtitle_source_name(addon_name: &str, url: &str) -> String {
    let raw = format!("{addon_name} {url}").to_ascii_lowercase();
    if raw.contains("opensubtitlesv3-pro")
        || raw.contains("opensubtitles.stremio.homes")
        || (raw.contains("opensubtitles") && raw.contains("pro"))
    {
        return "OpenSubtitles PRO".to_string();
    }
    if raw.contains("subsense") {
        return "SubSense".to_string();
    }
    if raw.contains("subdl") {
        return "SubDL".to_string();
    }
    if raw.contains("subsource") {
        return "SubSource".to_string();
    }
    if raw.contains("opensubtitles") {
        return "OpenSubtitles".to_string();
    }
    if !addon_name.trim().is_empty() {
        return addon_name.trim().to_string();
    }
    "Addon".to_string()
}

pub fn norm_lang(lang: &str) -> String {
    let low = lang.trim().to_ascii_lowercase();
    if low == "vi"
        || low == "vie"
        || low == "vietnamese"
        || low.starts_with("vi-")
        || low.starts_with("vie-")
    {
        return "vie".to_string();
    }
    if low == "en"
        || low == "eng"
        || low == "english"
        || low.starts_with("en-")
        || low.starts_with("eng-")
    {
        return "eng".to_string();
    }
    if low == "ko"
        || low == "kor"
        || low == "korean"
        || low.starts_with("ko-")
        || low.starts_with("kor-")
    {
        return "kor".to_string();
    }
    if low == "ja"
        || low == "jpn"
        || low == "japanese"
        || low.starts_with("ja-")
        || low.starts_with("jpn-")
    {
        return "jpn".to_string();
    }
    if low == "zh"
        || low == "zho"
        || low == "chi"
        || low == "cmn"
        || low == "chinese"
        || low.starts_with("zh-")
        || low.starts_with("zho-")
    {
        return "zho".to_string();
    }
    if low == "pob" || low == "pb" || low == "pt-br" {
        return "pob".to_string();
    }
    if low == "fr" || low == "fra" || low == "fre" || low.starts_with("fr-") {
        return "fra".to_string();
    }
    if low == "es" || low == "spa" || low.starts_with("es-") {
        return "spa".to_string();
    }
    if low == "de" || low == "deu" || low == "ger" || low.starts_with("de-") {
        return "deu".to_string();
    }
    if low == "pt" || low == "por" || low.starts_with("pt-") {
        return "por".to_string();
    }
    if low == "it" || low == "ita" || low.starts_with("it-") {
        return "ita".to_string();
    }
    if low == "ru" || low == "rus" || low.starts_with("ru-") {
        return "rus".to_string();
    }
    if low == "th" || low == "tha" || low.starts_with("th-") {
        return "tha".to_string();
    }
    if low == "id" || low == "ind" || low.starts_with("id-") {
        return "ind".to_string();
    }
    low
}

fn lang_rank(lang: &str, preferred: &str) -> u8 {
    let n = norm_lang(lang);
    if n == preferred {
        0
    } else if n == "eng" || n == "vie" {
        1
    } else {
        2
    }
}

fn extract_release_group(name: &str) -> Option<String> {
    let trimmed = name.trim().trim_end_matches(']').trim();
    RE_RELEASE_GROUP
        .captures(trimmed)
        .and_then(|c| c.get(1))
        .map(|m| m.as_str().to_ascii_lowercase())
        .filter(|g| {
            !matches!(
                g.as_str(),
                "dl" | "rip"
                    | "x264"
                    | "x265"
                    | "h264"
                    | "h265"
                    | "hevc"
                    | "hdr"
                    | "hdr10"
                    | "dv"
                    | "ray"
                    | "aac"
                    | "ddp"
                    | "atmos"
            )
        })
}

fn detect_format_family(text: &str) -> Option<&'static str> {
    let low = text.to_ascii_lowercase();
    if low.contains("cam")
        || low.contains("telesync")
        || low.contains("hdcam")
        || low.contains("dvdscr")
        || low.contains("workprint")
        || regex_has_ts(&low)
    {
        Some("cam")
    } else if low.contains("web-dl")
        || low.contains("webdl")
        || low.contains("webrip")
        || low.contains(".web.")
    {
        Some("web")
    } else if low.contains("bluray")
        || low.contains("blu-ray")
        || low.contains("bdrip")
        || low.contains("brrip")
        || low.contains("remux")
    {
        Some("bluray")
    } else if low.contains("hdtv") {
        Some("hdtv")
    } else {
        None
    }
}

fn regex_has_ts(low: &str) -> bool {
    low.split(|c: char| !c.is_ascii_alphanumeric())
        .any(|t| t == "ts" || t == "hdts")
}

fn detect_service(text: &str) -> Option<&'static str> {
    let low = text.to_ascii_lowercase();
    for tok in low.split(|c: char| !c.is_ascii_alphanumeric()) {
        match tok {
            "nf" | "netflix" => return Some("nf"),
            "amzn" | "amazon" => return Some("amzn"),
            "atvp" | "appletv" => return Some("atvp"),
            "dsnp" | "disney" => return Some("dsnp"),
            "hmax" | "max" => return Some("hmax"),
            _ => {}
        }
    }
    None
}

fn score_subtitle_candidate(
    stream_filename: Option<&str>,
    is_stream_sub: bool,
    cand: &RawAddonSub,
) -> (i32, bool, Option<String>) {
    let mut score = 0i32;
    let mut rip_matched = false;
    let mut release_hint: Option<String> = None;

    if cand.is_hash_match {
        score += 10_000;
        rip_matched = true;
    }
    if is_stream_sub {
        score += 5_000;
    }

    let sname = subtitle_source_name(&cand.addon_name, &cand.url);
    score += match sname.as_str() {
        "SubSense" | "SubDL" | "SubSource" => 600,
        "OpenSubtitles PRO" => 400,
        "OpenSubtitles" => 250,
        _ => 100,
    };
    if cand.from_trusted {
        score += 150;
    }
    if cand.ai_translated {
        score -= 120;
    }

    let cand_hay = format!(
        "{} {} {}",
        cand.release_format, cand.release_group, cand.release_name
    );
    let cand_fmt = detect_format_family(&cand_hay);
    let cand_group = if !cand.release_group.trim().is_empty() {
        Some(cand.release_group.trim().to_ascii_lowercase())
    } else {
        extract_release_group(&cand.release_name)
    };
    let cand_svc = detect_service(&cand_hay);

    if let Some(sf) = stream_filename.filter(|s| !s.trim().is_empty()) {
        let sf_fmt = detect_format_family(sf);
        let sf_group = extract_release_group(sf);
        let sf_svc = detect_service(sf);

        if let (Some(sg), Some(cg)) = (&sf_group, &cand_group) {
            if sg == cg {
                score += 3_200;
                rip_matched = true;
                release_hint = Some(cg.to_ascii_uppercase());
            }
        }
        if let (Some(ff), Some(cf)) = (sf_fmt, cand_fmt) {
            if ff == cf {
                score += 1_500;
                if release_hint.is_none() {
                    release_hint = Some(match cf {
                        "web" => "WEB-DL".to_string(),
                        "bluray" => "BluRay".to_string(),
                        "hdtv" => "HDTV".to_string(),
                        _ => "CAM".to_string(),
                    });
                }
            } else if cf == "cam" && ff != "cam" {
                score -= 3_000;
            }
        } else if cand_fmt == Some("cam") {
            score -= 2_600;
        }

        if let (Some(ss), Some(cs)) = (sf_svc, cand_svc) {
            if ss == cs {
                score += 1_200;
                rip_matched = true;
            }
        }
        if matches!(sf_fmt, Some("web" | "bluray")) && cand.fps_milli == Some(25_000) {
            score -= 1_800;
        }
    } else if cand_fmt == Some("cam") {
        score -= 2_000;
    }

    let low_rel = cand.release_name.to_ascii_lowercase();
    if low_rel.contains("machine translated") || low_rel.contains("chatgpt") {
        score -= 120;
    }
    if release_hint.is_none() {
        if let Some(cf) = cand_fmt {
            release_hint = Some(match cf {
                "web" => "WEB".to_string(),
                "bluray" => "BluRay".to_string(),
                "hdtv" => "HDTV".to_string(),
                _ => "CAM".to_string(),
            });
        }
    }
    (score, rip_matched, release_hint)
}

pub fn merge_and_rank_subtitles(
    stream_subs: &[StreamSubHint],
    addon_subs: Vec<RawAddonSub>,
    preferred_sub_lang: &str,
    app_lang: &str,
    stream_filename: Option<&str>,
    suppress_auto_start: bool,
) -> Vec<SubtitleItem> {
    let preferred = if preferred_sub_lang.trim().is_empty() {
        preferred_sub_iso(app_lang).to_string()
    } else {
        norm_lang(preferred_sub_lang)
    };

    struct Ranked {
        url: String,
        nlang: String,
        lrank: u8,
        source: String,
        addon_name: String,
        score: i32,
        is_hash_match: bool,
        rip_matched: bool,
        release_hint: Option<String>,
    }

    let mut ranked: Vec<Ranked> = Vec::new();
    for s in stream_subs {
        if !s.url.trim().is_empty() {
            let nlang = norm_lang(&s.lang);
            let lrank = lang_rank(&nlang, &preferred);
            let dummy = RawAddonSub {
                url: s.url.trim().to_string(),
                lang: nlang.clone(),
                addon_name: "stream".to_string(),
                is_hash_match: false,
                release_format: String::new(),
                release_group: String::new(),
                release_name: String::new(),
                fps_milli: None,
                ai_translated: false,
                from_trusted: false,
            };
            let (score, rip_matched, release_hint) =
                score_subtitle_candidate(stream_filename, true, &dummy);
            ranked.push(Ranked {
                url: dummy.url,
                nlang,
                lrank,
                source: "stream".to_string(),
                addon_name: String::new(),
                score,
                is_hash_match: false,
                rip_matched,
                release_hint,
            });
        }
    }

    for cand in addon_subs {
        if cand.url.trim().is_empty() {
            continue;
        }
        let nlang = norm_lang(&cand.lang);
        let lrank = lang_rank(&nlang, &preferred);
        let (score, rip_matched_flag, release_hint) =
            score_subtitle_candidate(stream_filename, false, &cand);
        let is_hash_match = cand.is_hash_match;
        let rip_matched = !is_hash_match && rip_matched_flag;
        ranked.push(Ranked {
            url: cand.url.trim().to_string(),
            nlang,
            lrank,
            source: "addon".to_string(),
            addon_name: cand.addon_name,
            score,
            is_hash_match,
            rip_matched,
            release_hint,
        });
    }

    ranked.sort_by(|a, b| a.lrank.cmp(&b.lrank).then_with(|| b.score.cmp(&a.score)));

    let mut seen_urls: HashSet<String> = HashSet::new();
    let mut counts: HashMap<String, usize> = HashMap::new();
    let mut out: Vec<SubtitleItem> = Vec::new();
    let mut started = false;

    for r in ranked {
        if !seen_urls.insert(r.url.clone()) {
            continue;
        }
        let limit = match r.lrank {
            0 => 10,
            1 => 4,
            _ => 2,
        };
        let cnt = counts.entry(r.nlang.clone()).or_insert(0);
        if *cnt >= limit {
            continue;
        }
        *cnt += 1;

        let lang_name = sub_lang_label(&r.nlang, app_lang);
        let base = if *cnt > 1 {
            format!("{lang_name} {}", *cnt)
        } else {
            lang_name
        };

        let label = if r.source == "stream" {
            format!("{base} · {}", sub_embedded_suffix(app_lang))
        } else {
            let sname = subtitle_source_name(&r.addon_name, &r.url);
            if r.is_hash_match {
                format!("{base} · {} · {sname}", sub_exact_hash_tag(app_lang))
            } else if r.rip_matched {
                match &r.release_hint {
                    Some(h) => format!("{base} · {} ({h}) · {sname}", sub_rip_match_tag(app_lang)),
                    None => format!("{base} · {} · {sname}", sub_rip_match_tag(app_lang)),
                }
            } else if let Some(h) = &r.release_hint {
                format!("{base} · {h} · {sname}")
            } else {
                format!("{base} · {sname}")
            }
        };

        let start = if !suppress_auto_start && !started && r.nlang == preferred && r.score > -1500 {
            started = true;
            true
        } else {
            false
        };

        out.push(SubtitleItem {
            url: r.url,
            lang: r.nlang,
            label,
            source: r.source,
            start,
            score: r.score,
            is_hash_match: r.is_hash_match,
            release_hint: r.release_hint,
        });
        if out.len() >= 60 {
            break;
        }
    }
    out
}

pub fn build_stremio_sub_extra(
    video_hash: Option<&str>,
    video_size: Option<u64>,
    filename: Option<&str>,
) -> Option<String> {
    let mut parts = Vec::new();
    if let Some(h) = video_hash.map(str::trim).filter(|s| s.len() == 16) {
        parts.push(format!("videoHash={h}"));
    }
    if let Some(sz) = video_size.filter(|&n| n > 0) {
        parts.push(format!("videoSize={sz}"));
    }
    if let Some(fn_raw) = filename.map(str::trim).filter(|s| !s.is_empty()) {
        let enc: String = url::form_urlencoded::byte_serialize(fn_raw.as_bytes()).collect();
        parts.push(format!("filename={enc}"));
    }
    if parts.is_empty() {
        None
    } else {
        Some(parts.join("&"))
    }
}

fn supports_subtitles(addon: &AddonEntry, media_type: &str, video_id: &str) -> bool {
    addon.manifest.resources.iter().any(|r| match r {
        Value::String(s) if s == "subtitles" => {
            let type_ok = addon.manifest.types.is_empty()
                || addon.manifest.types.iter().any(|t| t == media_type);
            let prefix_ok = match &addon.manifest.id_prefixes {
                Some(ps) if !ps.is_empty() => ps.iter().any(|p| video_id.starts_with(p.as_str())),
                _ => true,
            };
            type_ok && prefix_ok
        }
        Value::Object(map) if map.get("name").and_then(|v| v.as_str()) == Some("subtitles") => {
            let types_ok = match map.get("types").and_then(|v| v.as_array()) {
                Some(arr) if !arr.is_empty() => arr
                    .iter()
                    .filter_map(|v| v.as_str())
                    .any(|t| t == media_type),
                _ => {
                    addon.manifest.types.is_empty()
                        || addon.manifest.types.iter().any(|t| t == media_type)
                }
            };
            let prefix_ok = match map
                .get("idPrefixes")
                .and_then(|v| v.as_array())
                .map(|arr| arr.iter().filter_map(|v| v.as_str()).collect::<Vec<_>>())
            {
                Some(ps) if !ps.is_empty() => ps.iter().any(|p| video_id.starts_with(*p)),
                _ => match &addon.manifest.id_prefixes {
                    Some(ps) if !ps.is_empty() => {
                        ps.iter().any(|p| video_id.starts_with(p.as_str()))
                    }
                    _ => true,
                },
            };
            types_ok && prefix_ok
        }
        _ => false,
    })
}

fn parse_subtitles_array(
    json: &Value,
    addon_name: &str,
    query_video_hash: Option<&str>,
) -> Vec<RawAddonSub> {
    let Some(arr) = json.get("subtitles").and_then(|v| v.as_array()) else {
        return Vec::new();
    };
    let mut list = Vec::with_capacity(arr.len());
    for item in arr {
        let Some(u) = item.get("url").and_then(|v| v.as_str()) else {
            continue;
        };
        let l = item
            .get("lang")
            .and_then(|v| v.as_str())
            .unwrap_or("vie")
            .to_string();
        let item_hash = item.get("moviehash").and_then(|v| v.as_str());
        let is_hash_match = item.get("m").and_then(|v| v.as_str()) == Some("h")
            || matches!(
                (query_video_hash, item_hash),
                (Some(qh), Some(ih)) if !qh.is_empty() && qh.eq_ignore_ascii_case(ih)
            );
        let release_format = item
            .get("releaseFormat")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_string();
        let release_group = item
            .get("releaseGroup")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_string();
        let release_name = item
            .get("movieReleaseName")
            .or_else(|| item.get("subtitleFileName"))
            .or_else(|| item.get("title"))
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_string();
        let fps_milli = item.get("fpsMilli").and_then(|v| v.as_i64());
        let ai_translated = item
            .get("ai_translated")
            .and_then(|v| v.as_bool())
            .unwrap_or(false);
        let from_trusted = item
            .get("from_trusted")
            .and_then(|v| v.as_bool())
            .unwrap_or(false);
        list.push(RawAddonSub {
            url: u.to_string(),
            lang: l,
            addon_name: addon_name.to_string(),
            is_hash_match,
            release_format,
            release_group,
            release_name,
            fps_milli,
            ai_translated,
            from_trusted,
        });
    }
    list
}

pub async fn fetch_subtitles(
    client: &reqwest::Client,
    addons: &[AddonEntry],
    q: &SubtitleQuery<'_>,
) -> Vec<SubtitleItem> {
    let query_vid = crate::stream_resolver::build_imdb_video_id(q.video_id, q.imdb_id)
        .unwrap_or_else(|| q.video_id.to_string());
    let encoded_vid = query_vid.replace(':', "%3A");
    let extra = build_stremio_sub_extra(q.video_hash, q.video_size, q.filename);
    let qhash = q.video_hash.map(str::to_string);
    let mut handles = Vec::new();
    for addon in addons {
        if crate::stream_resolver::should_skip_addon_url(&addon.transport_url) {
            continue;
        }
        if !supports_subtitles(addon, q.media_type, &query_vid) {
            continue;
        }
        let base = addon
            .transport_url
            .trim_end_matches("/manifest.json")
            .trim_end_matches('/');
        let primary_url = match &extra {
            Some(ex) => format!("{base}/subtitles/{}/{encoded_vid}/{ex}.json", q.media_type),
            None => format!("{base}/subtitles/{}/{encoded_vid}.json", q.media_type),
        };
        let fallback_url = format!("{base}/subtitles/{}/{encoded_vid}.json", q.media_type);
        let has_extra = extra.is_some();
        let addon_name = addon.manifest.name.clone();
        let c = client.clone();
        let qh_owned = qhash.clone();
        handles.push(tokio::spawn(async move {
            let mut list = Vec::new();
            if let Ok(resp) = c
                .get(&primary_url)
                .timeout(Duration::from_millis(5500))
                .send()
                .await
            {
                if resp.status().is_success() {
                    if let Ok(json) = resp.json::<Value>().await {
                        list = parse_subtitles_array(&json, &addon_name, qh_owned.as_deref());
                    }
                }
            }
            if list.is_empty() && has_extra {
                if let Ok(resp) = c
                    .get(&fallback_url)
                    .timeout(Duration::from_millis(4000))
                    .send()
                    .await
                {
                    if resp.status().is_success() {
                        if let Ok(json) = resp.json::<Value>().await {
                            list = parse_subtitles_array(&json, &addon_name, qh_owned.as_deref());
                        }
                    }
                }
            }
            list
        }));
    }

    let mut addon_subs = Vec::new();
    for h in handles {
        if let Ok(mut items) = h.await {
            addon_subs.append(&mut items);
        }
    }
    merge_and_rank_subtitles(
        q.stream_subs,
        addon_subs,
        q.preferred_sub_lang,
        q.app_lang,
        q.filename,
        q.suppress_auto_start,
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_merge_and_rank_subtitles_prioritizes_stream_then_subdl_and_caps_at_10_vi() {
        let stream_subs = vec![StreamSubHint {
            url: "https://cdn.example.com/sub.srt".to_string(),
            lang: "vi".to_string(),
            id: None,
        }];
        let mut addon_subs = Vec::new();
        for i in 0..8 {
            addon_subs.push(RawAddonSub {
                url: format!("https://opensubtitles.org/vi_{i}.srt"),
                lang: "vie".to_string(),
                addon_name: "OpenSubtitles v3".to_string(),
                is_hash_match: false,
                release_format: String::new(),
                release_group: String::new(),
                release_name: String::new(),
                fps_milli: None,
                ai_translated: false,
                from_trusted: false,
            });
        }
        for i in 0..5 {
            addon_subs.push(RawAddonSub {
                url: format!("https://subdl.com/vi_{i}.srt"),
                lang: "vi".to_string(),
                addon_name: "SubDL".to_string(),
                is_hash_match: false,
                release_format: String::new(),
                release_group: String::new(),
                release_name: String::new(),
                fps_milli: None,
                ai_translated: false,
                from_trusted: false,
            });
        }
        addon_subs.push(RawAddonSub {
            url: "https://subdl.com/en_1.srt".to_string(),
            lang: "en".to_string(),
            addon_name: "SubDL".to_string(),
            is_hash_match: false,
            release_format: String::new(),
            release_group: String::new(),
            release_name: String::new(),
            fps_milli: None,
            ai_translated: false,
            from_trusted: false,
        });

        let merged = merge_and_rank_subtitles(&stream_subs, addon_subs, "vie", "vi", None, false);
        let vi_items: Vec<_> = merged.iter().filter(|s| s.lang == "vie").collect();
        assert_eq!(vi_items.len(), 10);
        assert_eq!(vi_items[0].source, "stream");
        assert!(vi_items[0].start);
        assert!(vi_items[1].label.contains("SubDL"));
    }

    #[test]
    fn test_score_demotes_cam_25fps_and_promotes_webdl_flux_and_hash_match() {
        let addon_subs = vec![
            RawAddonSub {
                url: "https://subs.example/cam25.srt".to_string(),
                lang: "vie".to_string(),
                addon_name: "OpenSubtitles v3".to_string(),
                is_hash_match: false,
                release_format: "Cam".to_string(),
                release_group: "LKRG".to_string(),
                release_name: "The.Gorge.2025.CAM.XviD-LKRG".to_string(),
                fps_milli: Some(25_000),
                ai_translated: false,
                from_trusted: false,
            },
            RawAddonSub {
                url: "https://subs.example/webdl_flux.srt".to_string(),
                lang: "vie".to_string(),
                addon_name: "OpenSubtitles v3".to_string(),
                is_hash_match: false,
                release_format: "WEB-DL".to_string(),
                release_group: "FLUX".to_string(),
                release_name: "The.Gorge.2025.1080p.ATVP.WEB-DL.H264-FLUX".to_string(),
                fps_milli: Some(23_976),
                ai_translated: false,
                from_trusted: false,
            },
            RawAddonSub {
                url: "https://subs.example/hash_exact.srt".to_string(),
                lang: "vie".to_string(),
                addon_name: "OpenSubtitles v3".to_string(),
                is_hash_match: true,
                release_format: "WEB-DL".to_string(),
                release_group: String::new(),
                release_name: "The.Gorge.2025.WEB-DL".to_string(),
                fps_milli: Some(23_976),
                ai_translated: false,
                from_trusted: false,
            },
        ];

        let merged = merge_and_rank_subtitles(
            &[],
            addon_subs,
            "vie",
            "vi",
            Some("The.Gorge.2025.2160p.ATVP.WEB-DL.DDP5.1.H265-FLUX.mkv"),
            false,
        );
        assert_eq!(merged.len(), 3);
        assert_eq!(merged[0].url, "https://subs.example/hash_exact.srt");
        assert!(merged[0].is_hash_match);
        assert!(merged[0].start);
        assert_eq!(merged[1].url, "https://subs.example/webdl_flux.srt");
        assert!(merged[1].label.contains("Khớp bản phim"));
        assert_eq!(merged[2].url, "https://subs.example/cam25.srt");
        assert!(merged[2].score < 0);
    }

    #[test]
    fn test_build_stremio_sub_extra_formats_valid_params() {
        let ex = build_stremio_sub_extra(
            Some("8e245d9679d31e12"),
            Some(12909756),
            Some("Movie 2025.mkv"),
        );
        assert_eq!(
            ex.as_deref(),
            Some("videoHash=8e245d9679d31e12&videoSize=12909756&filename=Movie+2025.mkv")
        );
    }

    #[test]
    fn test_opensubtitles_pro_parsing_and_scoring() {
        let json = serde_json::json!({
            "subtitles": [
                {
                    "id": "v3+|1",
                    "url": "https://opensubtitles.stremio.homes/sub.vtt/?lang_code=vi&sub_id=1",
                    "lang": "vietnamese",
                    "title": "Squid.Game.S01E01.1080p.NF.WEB-DL-FLUX",
                    "from_trusted": true,
                    "ai_translated": false,
                    "moviehash": "abcdef1234567890"
                },
                {
                    "id": "v3+|2",
                    "url": "https://opensubtitles.stremio.homes/sub.vtt/?lang_code=vi&sub_id=2",
                    "lang": "vie",
                    "title": "Squid.Game.S01E01.AI",
                    "from_trusted": false,
                    "ai_translated": true
                }
            ]
        });
        let parsed = parse_subtitles_array(&json, "opensubtitles PRO", Some("abcdef1234567890"));
        assert_eq!(parsed.len(), 2);
        assert!(parsed[0].is_hash_match);
        assert!(parsed[0].from_trusted);
        assert_eq!(
            parsed[0].release_name,
            "Squid.Game.S01E01.1080p.NF.WEB-DL-FLUX"
        );
        assert!(parsed[1].ai_translated);
        assert_eq!(norm_lang("vietnamese"), "vie");

        let ranked = merge_and_rank_subtitles(
            &[],
            parsed,
            "vie",
            "vi",
            Some("Squid.Game.S01E01.1080p.NF.WEB-DL-FLUX.mkv"),
            false,
        );
        assert_eq!(ranked.len(), 2);
        assert!(ranked[0].label.contains("OpenSubtitles PRO"));
        assert!(ranked[0].score > ranked[1].score);
    }
}
