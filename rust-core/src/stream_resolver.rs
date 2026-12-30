use std::collections::HashMap;
use std::sync::RwLock;
use std::time::{Duration, Instant};

use once_cell::sync::Lazy;
use regex::Regex;
use serde_json::Value;

use crate::i18n::{stream_best_badge, stream_instant_label, stream_seeds_label};
use crate::models::{AddonEntry, AddonManifest, StreamItem, StreamSubHint, StreamsResult};
use crate::text_vi::{clean_display_title, fold_vi, has_vietnamese_diacritics};

type AddonCooldownMap = HashMap<String, (u8, Option<Instant>)>;
const ADDON_COOLDOWN_DURATION: Duration = Duration::from_secs(120);
const ADDON_FAIL_THRESHOLD: u8 = 2;
static ADDON_COOLDOWN: Lazy<RwLock<AddonCooldownMap>> = Lazy::new(|| RwLock::new(HashMap::new()));

pub fn clear_addon_cooldowns() {
    if let Ok(mut guard) = ADDON_COOLDOWN.write() {
        guard.clear();
    }
}

pub fn is_local_loopback_addon(url: &str) -> bool {
    let low = url.trim().to_ascii_lowercase();
    low.starts_with("http://127.0.0.1")
        || low.starts_with("https://127.0.0.1")
        || low.starts_with("http://localhost")
        || low.starts_with("https://localhost")
        || low.starts_with("http://[::1]")
        || low.starts_with("https://[::1]")
}

pub fn should_skip_addon_url(url: &str) -> bool {
    #[cfg(test)]
    {
        let low = url.trim().to_ascii_lowercase();
        is_local_loopback_addon(&low) && low.contains(":11470")
    }
    #[cfg(not(test))]
    {
        is_local_loopback_addon(url)
    }
}

fn is_addon_in_cooldown(transport_url: &str) -> bool {
    let Ok(guard) = ADDON_COOLDOWN.read() else {
        return false;
    };
    let Some(&(_, Some(until))) = guard.get(transport_url) else {
        return false;
    };
    Instant::now() < until
}

fn mark_addon_failed(transport_url: &str) {
    if let Ok(mut guard) = ADDON_COOLDOWN.write() {
        let entry = guard.entry(transport_url.to_string()).or_insert((0, None));
        entry.0 = entry.0.saturating_add(1);
        if entry.0 >= ADDON_FAIL_THRESHOLD {
            entry.1 = Some(Instant::now() + ADDON_COOLDOWN_DURATION);
        }
    }
}

fn mark_addon_ok(transport_url: &str) {
    if let Ok(mut guard) = ADDON_COOLDOWN.write() {
        guard.remove(transport_url);
    }
}

static RE_RES: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"(?i)\b(2160p|4k|1080p|720p|480p)\b").expect("res regex"));
static RE_SEEDS: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"(?i)(?:👤|seed(?:s|ers)?\s*:?)\s*(\d+)").expect("seeds regex"));
static RE_EP_NUM: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r"(?i)(?:tap-|tập|tap|ep(?:isode)?)\s*0*(\d+)|^0*(\d+)$").expect("ep regex")
});
static RE_SIZE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"(?i)💾\s*([0-9.,]+\s*(?:TB|GB|MB))").expect("size regex"));
static RE_TRACKER_SRC: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"⚙️\s*([^\n\r]+)").expect("tracker source regex"));

const PHIMAPI_BASE: &str = "https://phimapi.com";
const CINEMETA_BASE: &str = "https://v3-cinemeta.strem.io";

fn parse_resolution(text: &str) -> (String, i32) {
    let low = text.to_ascii_lowercase();
    if low.contains("2160p") || low.contains("4k") {
        ("4K".to_string(), 2160)
    } else if low.contains("1080p") {
        ("1080p".to_string(), 1080)
    } else if low.contains("720p") {
        ("720p".to_string(), 720)
    } else if low.contains("480p") {
        ("480p".to_string(), 480)
    } else {
        ("HD".to_string(), 720)
    }
}

fn parse_seeds(text: &str) -> i32 {
    RE_SEEDS
        .captures(text)
        .and_then(|c| c.get(1))
        .and_then(|m| m.as_str().parse::<i32>().ok())
        .unwrap_or(0)
}

pub fn norm_season_title(raw: &str) -> String {
    let folded = fold_vi(raw);
    folded
        .replace("phan ", "season ")
        .replace("mua ", "season ")
        .trim()
        .to_string()
}

pub fn title_mismatch_penalty(stream_title: &str, provider: &str, expected_title: &str) -> i32 {
    let prov = provider.to_ascii_lowercase();
    if prov.contains("kkphim")
        || prov.contains("justin vn")
        || prov.contains("justin-vn")
        || prov.contains("torrentio")
        || expected_title.trim().is_empty()
    {
        return 0;
    }
    let exp_fold = fold_vi(&clean_display_title(expected_title, true));
    let exp_tokens: Vec<&str> = exp_fold
        .split(|c: char| !c.is_alphanumeric())
        .filter(|w| w.len() >= 3)
        .collect();
    if exp_tokens.is_empty() {
        return 0;
    }
    let st_fold = fold_vi(stream_title);
    let hits = exp_tokens.iter().filter(|w| st_fold.contains(**w)).count();
    if hits == 0 {
        -4500
    } else {
        0
    }
}

pub fn score_stream(item: &StreamItem, is_low_gpu: bool) -> i32 {
    let mut score = 0i32;
    if item.is_direct_cdn {
        score += 5000;
        let low = format!("{} {}", item.title, item.subtitle).to_lowercase();
        if low.contains("vietsub") {
            score += 400;
        } else if low.contains("thuyết minh") || low.contains("thuyet minh") {
            score += 250;
        } else if low.contains("lồng tiếng") || low.contains("long tieng") {
            score += 200;
        }
    } else if item.is_torrent {
        if item.seeds == 0 {
            score -= 2000;
        } else {
            score += item.seeds.min(400) * 6;
        }
        if item.has_embedded_sub_hint {
            score += 180;
        }
        let meta_low = format!(
            "{} {} {}",
            item.title,
            item.subtitle,
            item.filename.as_deref().unwrap_or("")
        )
        .to_lowercase();
        let is_fake = meta_low.contains("readme")
            || meta_low
                .split(|c: char| !c.is_ascii_alphanumeric())
                .any(|w| w == "sample");
        if is_fake {
            score -= 4000;
        }
        let is_cam = meta_low.contains("hdcam")
            || meta_low.contains("camrip")
            || meta_low.contains("telesync")
            || meta_low
                .split(|c: char| !c.is_ascii_alphanumeric())
                .any(|w| w == "cam" || w == "ts");
        if is_cam {
            score -= 600;
        }
        if let Some(bytes) = item.video_size {
            if bytes > 0 && item.seeds > 0 {
                let gb = (bytes as f64 / 1_073_741_824.0).max(0.25);
                let density = item.seeds as f64 / gb;
                if density >= 15.0 {
                    score += 320;
                } else if density >= 8.0 {
                    score += 180;
                } else if density >= 3.0 {
                    score += 60;
                }
                if gb > 12.0 && item.seeds < 15 {
                    score -= 700;
                }
            }
        }
    } else if item.url.is_some() {
        score += 3000;
    }

    // Trên TV ES 2.0 (Mali-470), giới hạn Quick-Play ưu tiên 1080p để giải mã mượt tuyệt đối
    if is_low_gpu && item.resolution_px > 1080 {
        score -= 1800;
    } else {
        match item.resolution_px {
            2160 => score += 320,
            1080 => score += 260,
            720 => score += 140,
            _ => {}
        }
    }
    score
}

fn stream_resource_info(addon: &AddonEntry, media_type: &str) -> Option<Option<Vec<String>>> {
    for r in &addon.manifest.resources {
        match r {
            Value::String(s) if s == "stream" => {
                let type_ok = addon.manifest.types.is_empty()
                    || addon.manifest.types.iter().any(|t| t == media_type);
                if type_ok {
                    return Some(addon.manifest.id_prefixes.clone());
                }
            }
            Value::Object(map) if map.get("name").and_then(|v| v.as_str()) == Some("stream") => {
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
                if types_ok {
                    let prefixes = map
                        .get("idPrefixes")
                        .and_then(|v| v.as_array())
                        .map(|arr| {
                            arr.iter()
                                .filter_map(|v| v.as_str().map(String::from))
                                .collect::<Vec<String>>()
                        })
                        .or_else(|| addon.manifest.id_prefixes.clone());
                    return Some(prefixes);
                }
            }
            _ => {}
        }
    }
    None
}

fn parse_addon_stream(
    addon_name: &str,
    v: &Value,
    idx: usize,
    is_low_gpu: bool,
    app_lang: &str,
) -> Option<StreamItem> {
    let url = v
        .get("url")
        .and_then(|x| x.as_str())
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());
    let info_hash = v
        .get("infoHash")
        .and_then(|x| x.as_str())
        .map(|s| s.trim().to_ascii_lowercase())
        .filter(|s| !s.is_empty());
    if url.is_none() && info_hash.is_none() {
        return None;
    }
    if v.get("externalUrl").and_then(|x| x.as_str()).is_some() && url.is_none() {
        return None;
    }

    let raw_name = v.get("name").and_then(|x| x.as_str()).unwrap_or(addon_name);
    let raw_desc = v
        .get("description")
        .or_else(|| v.get("title"))
        .and_then(|x| x.as_str())
        .unwrap_or("");
    let combined = format!("{raw_name}\n{raw_desc}");
    let (quality, resolution_px) = if let Some(cap) = RE_RES.captures(&combined) {
        parse_resolution(&cap[1])
    } else {
        parse_resolution(&combined)
    };
    let is_torrent = info_hash.is_some() && url.is_none();
    let is_direct_cdn = url.as_deref().is_some_and(|u| {
        let addon_low = addon_name.to_ascii_lowercase();
        let raw_low = raw_name.to_ascii_lowercase();
        let path = u.split('?').next().unwrap_or(u).to_ascii_lowercase();
        addon_low.contains("kkphim")
            || raw_low.contains("kkphim")
            || addon_low.contains("phimapi")
            || addon_low.contains("justin vn")
            || addon_low.contains("justin-vn")
            || raw_low.contains("justin vn")
            || path.ends_with(".m3u8")
            || path.ends_with("/m3u8")
    });
    let seeds = if is_torrent {
        parse_seeds(&combined)
    } else {
        0
    };

    let file_idx = v.get("fileIdx").and_then(|x| x.as_i64()).map(|n| n as i32);

    let mut trackers = Vec::new();
    for key in ["announce", "sources"] {
        if let Some(arr) = v.get(key).and_then(|x| x.as_array()) {
            for t in arr {
                if let Some(s) = t.as_str() {
                    let cleaned = s.strip_prefix("tracker:").unwrap_or(s).trim();
                    if cleaned.starts_with("http://")
                        || cleaned.starts_with("https://")
                        || cleaned.starts_with("udp://")
                        || cleaned.starts_with("wss://")
                    {
                        trackers.push(cleaned.to_string());
                    }
                }
            }
        }
    }

    let hints = v.get("behaviorHints");
    let filename = hints
        .and_then(|h| h.get("filename"))
        .and_then(|x| x.as_str())
        .map(String::from);
    let video_size = hints
        .and_then(|h| h.get("videoSize"))
        .and_then(|x| x.as_u64())
        .filter(|&n| n > 0);
    let binge_group = hints
        .and_then(|h| h.get("bingeGroup"))
        .and_then(|x| x.as_str())
        .map(String::from);

    let mut headers = HashMap::new();
    if let Some(req_headers) = hints
        .and_then(|h| h.get("proxyHeaders"))
        .and_then(|p| p.get("request"))
        .and_then(|r| r.as_object())
    {
        for (k, val) in req_headers {
            if let Some(s) = val.as_str() {
                headers.insert(k.clone(), s.to_string());
            }
        }
    }

    let mut stream_subs = Vec::new();
    if let Some(subs) = v.get("subtitles").and_then(|x| x.as_array()) {
        for sub in subs {
            if let Some(su) = sub.get("url").and_then(|x| x.as_str()) {
                stream_subs.push(StreamSubHint {
                    url: su.to_string(),
                    lang: sub
                        .get("lang")
                        .and_then(|x| x.as_str())
                        .unwrap_or("vie")
                        .to_string(),
                    id: sub.get("id").and_then(|x| x.as_str()).map(String::from),
                });
            }
        }
    }

    let title_line = raw_desc
        .lines()
        .next()
        .map(|s| s.trim())
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| raw_name.trim())
        .to_string();

    let extra_lines: Vec<&str> = raw_desc
        .lines()
        .skip(1)
        .map(|s| s.trim())
        .filter(|s| !s.is_empty())
        .collect();
    let detail_line = if extra_lines.is_empty() {
        None
    } else {
        Some(extra_lines.join("  ·  "))
    };
    let size_label = RE_SIZE
        .captures(&combined)
        .and_then(|c| c.get(1))
        .map(|m| m.as_str().trim().to_string());
    let hdr_tags = raw_name
        .lines()
        .skip(1)
        .map(|s| s.trim())
        .filter(|s| !s.is_empty())
        .collect::<Vec<_>>()
        .join(" · ");
    let hdr_tags = if hdr_tags.is_empty() {
        None
    } else {
        Some(hdr_tags)
    };
    let low_all = combined.to_lowercase();
    let has_embedded_sub_hint = combined.contains("🇻🇳")
        || (is_direct_cdn && low_all.contains("vietsub"))
        || low_all.contains("nf.web-dl")
        || low_all.contains("atvp.web-dl")
        || low_all.contains("dsnp.web-dl")
        || low_all.contains("amzn.web-dl")
        || low_all.contains("multi");
    let suppress_auto_sub = is_direct_cdn
        && stream_subs.is_empty()
        && (low_all.contains("vietsub")
            || low_all.contains("thuyết minh")
            || low_all.contains("thuyet minh")
            || low_all.contains("lồng tiếng")
            || low_all.contains("long tieng"));

    let subtitle = if is_direct_cdn {
        stream_instant_label(addon_name, app_lang)
    } else if is_torrent {
        let mut parts = vec![stream_seeds_label(addon_name, seeds, app_lang)];
        if let Some(sz) = size_label.as_deref() {
            parts.push(sz.to_string());
        }
        if let Some(src) = RE_TRACKER_SRC.captures(&combined).and_then(|c| c.get(1)) {
            let src_clean = src.as_str().trim();
            if !src_clean.is_empty() {
                parts.push(src_clean.to_string());
            }
        }
        parts.join(" · ")
    } else {
        addon_name.to_string()
    };

    let mut item = StreamItem {
        id: format!("{addon_name}:{idx}"),
        provider: addon_name.to_string(),
        title: title_line,
        subtitle,
        quality,
        resolution_px,
        url,
        info_hash,
        file_idx,
        trackers,
        filename,
        video_size,
        size_label,
        detail_line,
        hdr_tags,
        has_embedded_sub_hint,
        suppress_auto_sub,
        headers,
        is_direct_cdn,
        is_torrent,
        seeds,
        binge_group,
        badge: None,
        score: 0,
        stream_subs,
    };
    item.score = score_stream(&item, is_low_gpu);
    Some(item)
}

fn match_episode_num(ep_obj: &Value, target_ep: i32) -> bool {
    let slug = ep_obj
        .get("slug")
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .trim();
    if let Some(cap) = RE_EP_NUM.captures(slug) {
        if let Some(m) = cap.get(1).or_else(|| cap.get(2)) {
            if m.as_str().parse::<i32>().ok() == Some(target_ep) {
                return true;
            }
        }
    }
    let name = ep_obj
        .get("name")
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .trim();
    if let Some(cap) = RE_EP_NUM.captures(name) {
        if let Some(m) = cap.get(1).or_else(|| cap.get(2)) {
            if m.as_str().parse::<i32>().ok() == Some(target_ep) {
                return true;
            }
        }
    }
    false
}

fn phimapi_search_queries(clean: &str) -> Vec<String> {
    let mut queries = Vec::new();
    let trimmed = clean.trim();
    if trimmed.is_empty() {
        return queries;
    }
    queries.push(trimmed.to_string());
    if let Some((head, _)) = trimmed.split_once([':', '–', '—', '|']) {
        let base = head.trim();
        if base.chars().count() >= 4 && !base.eq_ignore_ascii_case(trimmed) {
            queries.push(base.to_string());
        }
    }
    queries
}

fn match_phimapi_item(
    items: &[Value],
    target_fold: &str,
    base_fold: Option<&str>,
    media_type: &str,
    target_season: i32,
) -> Option<String> {
    let season_ok = |nf: &str, onf: &str| {
        if media_type == "series" && target_season > 1 {
            let s_tag = format!("season {target_season}");
            let hay = format!("{nf} {onf}");
            if hay.contains("season ") && !hay.contains(&s_tag) {
                return false;
            }
        }
        true
    };
    let exact = items.iter().find(|it| {
        let nf = norm_season_title(it.get("name").and_then(|v| v.as_str()).unwrap_or(""));
        let onf = norm_season_title(it.get("origin_name").and_then(|v| v.as_str()).unwrap_or(""));
        (nf == target_fold || onf == target_fold) && season_ok(&nf, &onf)
    });
    if let Some(m) = exact {
        return m.get("slug").and_then(|v| v.as_str()).map(String::from);
    }
    let base = base_fold.filter(|b| b.len() >= 4)?;
    items
        .iter()
        .find(|it| {
            let nf = norm_season_title(it.get("name").and_then(|v| v.as_str()).unwrap_or(""));
            let onf =
                norm_season_title(it.get("origin_name").and_then(|v| v.as_str()).unwrap_or(""));
            (nf == base || onf == base) && season_ok(&nf, &onf)
        })
        .and_then(|m| m.get("slug").and_then(|v| v.as_str()).map(String::from))
}

async fn resolve_phimapi_direct(
    client: &reqwest::Client,
    q: &StreamQuery<'_>,
    stream_vid: &str,
) -> Vec<StreamItem> {
    let media_type = q.media_type;
    let meta_id = q.meta_id;
    let video_id = stream_vid;
    let title_hint = q.title_hint;
    let tmdb_id = q.tmdb_id;
    let is_low_gpu = q.is_low_gpu;
    let app_lang = q.app_lang;
    let mut detail_json: Option<Value> = None;

    // 1) Thử tra theo TMDB ID nếu có
    if let Some(tid) = tmdb_id.filter(|s| !s.is_empty()) {
        let kind = if media_type == "series" {
            "tv"
        } else {
            "movie"
        };
        let url = format!("{PHIMAPI_BASE}/tmdb/{kind}/{tid}");
        if let Ok(resp) = client
            .get(&url)
            .timeout(Duration::from_secs(3))
            .send()
            .await
        {
            if let Ok(j) = resp.json::<Value>().await {
                if j.get("movie").is_some() && j.get("episodes").is_some() {
                    detail_json = Some(j);
                }
            }
        }
    }

    // 2) Thử tìm kiếm theo tên (và tên chính trước dấu `:`) nếu chưa khớp TMDB
    if detail_json.is_none() && !title_hint.trim().is_empty() {
        let clean = clean_display_title(title_hint, true);
        let vid_parts: Vec<&str> = video_id.split(':').collect();
        let target_season: i32 = if vid_parts.len() >= 4 && vid_parts[0] == "tmdb" {
            vid_parts[2].parse::<i32>().unwrap_or(1)
        } else if vid_parts.len() >= 3 {
            vid_parts[1].parse::<i32>().unwrap_or(1)
        } else {
            1
        };
        let target_fold = norm_season_title(&clean);
        let base_fold = clean
            .split_once([':', '–', '—', '|'])
            .map(|(head, _)| norm_season_title(head))
            .filter(|b| b.len() >= 4 && b != &target_fold);
        let mut matched_slug: Option<String> = None;
        for query in phimapi_search_queries(&clean) {
            let q: String = url::form_urlencoded::byte_serialize(query.as_bytes()).collect();
            let search_url = format!("{PHIMAPI_BASE}/v1/api/tim-kiem?keyword={q}&limit=6");
            if let Ok(resp) = client
                .get(&search_url)
                .timeout(Duration::from_secs(3))
                .send()
                .await
            {
                if let Ok(j) = resp.json::<Value>().await {
                    if let Some(items) = j
                        .get("data")
                        .and_then(|d| d.get("items"))
                        .and_then(|x| x.as_array())
                    {
                        matched_slug = match_phimapi_item(
                            items,
                            &target_fold,
                            base_fold.as_deref(),
                            media_type,
                            target_season,
                        );
                        if matched_slug.is_some() {
                            break;
                        }
                    }
                }
            }
        }
        if let Some(slug) = matched_slug {
            let durl = format!("{PHIMAPI_BASE}/phim/{slug}");
            if let Ok(dresp) = client
                .get(&durl)
                .timeout(Duration::from_secs(3))
                .send()
                .await
            {
                if let Ok(dj) = dresp.json::<Value>().await {
                    if dj.get("movie").is_some() && dj.get("episodes").is_some() {
                        detail_json = Some(dj);
                    }
                }
            }
        }
    }

    let Some(detail) = detail_json else {
        return Vec::new();
    };
    let Some(servers) = detail.get("episodes").and_then(|v| v.as_array()) else {
        return Vec::new();
    };
    let ep_num: i32 = video_id
        .rsplit(':')
        .next()
        .and_then(|s| s.parse::<i32>().ok())
        .unwrap_or(1);
    let movie_name = clean_display_title(
        detail
            .get("movie")
            .and_then(|m| m.get("name"))
            .and_then(|v| v.as_str())
            .unwrap_or(title_hint),
        true,
    );
    let slug = detail
        .get("movie")
        .and_then(|m| m.get("slug"))
        .and_then(|v| v.as_str())
        .unwrap_or(meta_id);

    let mut out = Vec::new();
    for (s_idx, srv) in servers.iter().enumerate() {
        let srv_name = srv
            .get("server_name")
            .and_then(|v| v.as_str())
            .unwrap_or("Vietsub");
        let low = srv_name.to_lowercase();
        let kind = if low.contains("lồng tiếng") {
            "Lồng Tiếng"
        } else if low.contains("thuyết minh") {
            "Thuyết Minh"
        } else {
            "Vietsub"
        };
        let Some(list) = srv.get("server_data").and_then(|v| v.as_array()) else {
            continue;
        };
        let ep_opt = if media_type == "movie" {
            list.iter().find(|e| {
                e.get("link_m3u8")
                    .and_then(|v| v.as_str())
                    .is_some_and(|u| !u.is_empty())
            })
        } else {
            list.iter().find(|e| match_episode_num(e, ep_num))
        };
        let Some(ep) = ep_opt else {
            continue;
        };
        let Some(m3u8) = ep
            .get("link_m3u8")
            .and_then(|v| v.as_str())
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
        else {
            continue;
        };
        let title = if media_type == "series" {
            let ep_label = match crate::i18n::norm_app_lang(app_lang) {
                "en" => format!("Episode {ep_num}"),
                "ko" => format!("{ep_num}화"),
                "ja" => format!("第{ep_num}話"),
                "zh" => format!("第{ep_num}集"),
                _ => format!("Tập {ep_num}"),
            };
            format!("{kind} · {movie_name} · {ep_label}")
        } else {
            format!("{kind} · {movie_name}")
        };
        let kk_detail = match crate::i18n::norm_app_lang(app_lang) {
            "en" => "⚡ Instant CDN · Ad-Free · 0ms Synced",
            "ko" => "⚡ 즉시 재생 · 광고 없음 · 0ms 싱크",
            "ja" => "⚡ 即時再生 · 広告なし · 0ms 同期",
            "zh" => "⚡ 高速直连 · 无广告 · 0ms 同步",
            _ => "⚡ Phát ngay · Không quảng cáo · 0ms khớp hình",
        };
        let mut st = StreamItem {
            id: format!("kkphim-direct:{s_idx}"),
            provider: "KKPhim".to_string(),
            title,
            subtitle: stream_instant_label("KKPhim CDN", app_lang),
            quality: "1080p".to_string(),
            resolution_px: 1080,
            url: Some(m3u8),
            info_hash: None,
            file_idx: None,
            trackers: Vec::new(),
            filename: None,
            video_size: None,
            size_label: None,
            detail_line: Some(kk_detail.to_string()),
            hdr_tags: Some("1080p · HLS".to_string()),
            has_embedded_sub_hint: kind == "Vietsub",
            suppress_auto_sub: true,
            headers: HashMap::new(),
            is_direct_cdn: true,
            is_torrent: false,
            seeds: 0,
            binge_group: Some(format!("kkphim-{slug}-{kind}")),
            badge: None,
            score: 0,
            stream_subs: Vec::new(),
        };
        st.score = score_stream(&st, is_low_gpu);
        out.push(st);
    }
    out
}

#[derive(Debug, Clone, Copy)]
pub struct StreamQuery<'a> {
    pub media_type: &'a str,
    pub meta_id: &'a str,
    pub video_id: &'a str,
    pub title_hint: &'a str,
    pub tmdb_id: Option<&'a str>,
    pub imdb_id: Option<&'a str>,
    pub preferred_group: Option<&'a str>,
    pub is_low_gpu: bool,
    pub app_lang: &'a str,
}

pub fn build_imdb_video_id(video_id: &str, imdb_id: Option<&str>) -> Option<String> {
    let tt = imdb_id.map(str::trim).filter(|s| s.starts_with("tt"))?;
    if video_id.starts_with("tt") {
        return Some(video_id.to_string());
    }
    let parts: Vec<&str> = video_id.split(':').collect();
    if video_id.starts_with("tmdb:") && parts.len() >= 4 {
        return Some(format!("{}:{}:{}", tt, parts[2], parts[3]));
    }
    if parts.len() >= 3 && !video_id.starts_with("tmdb:") {
        return Some(format!("{}:{}:{}", tt, parts[1], parts[2]));
    }
    Some(tt.to_string())
}

fn pick_addon_video_id(
    addon: &AddonEntry,
    prefixes_opt: Option<&[String]>,
    stream_vid: &str,
    imdb_vid: Option<&str>,
) -> Option<String> {
    if let Some(prefixes) = prefixes_opt {
        if !prefixes.is_empty() {
            if prefixes.iter().any(|p| stream_vid.starts_with(p.as_str())) {
                return Some(stream_vid.to_string());
            }
            if let Some(tt_vid) = imdb_vid {
                if prefixes.iter().any(|p| tt_vid.starts_with(p.as_str())) {
                    return Some(tt_vid.to_string());
                }
            }
            return None;
        }
    }
    if let Some(tt_vid) = imdb_vid {
        if !stream_vid.starts_with("tt") {
            let h = format!("{} {}", addon.manifest.id, addon.manifest.name).to_ascii_lowercase();
            if !h.contains("kkphim") && !h.contains("phimapi") {
                return Some(tt_vid.to_string());
            }
        }
    }
    Some(stream_vid.to_string())
}

async fn lookup_cinemeta_imdb_id(
    client: &reqwest::Client,
    media_type: &str,
    title_hint: &str,
) -> Option<String> {
    let primary = clean_display_title(title_hint, false);
    let fallback = clean_display_title(title_hint, true);
    let query = if !primary.is_empty() {
        primary
    } else {
        fallback
    };
    if query.trim().is_empty() {
        return None;
    }
    let encoded: String = url::form_urlencoded::byte_serialize(query.trim().as_bytes()).collect();
    let url = format!("{CINEMETA_BASE}/catalog/{media_type}/top/search={encoded}.json");
    let resp = client
        .get(&url)
        .timeout(Duration::from_secs(3))
        .send()
        .await
        .ok()?;
    let json: Value = resp.json().await.ok()?;
    let metas = json.get("metas").and_then(|v| v.as_array())?;
    let target_fold = fold_vi(&query);
    if target_fold.is_empty() {
        return None;
    }
    let exact = metas.iter().find(|m| {
        let id = m.get("id").and_then(|v| v.as_str()).unwrap_or("");
        let name = m.get("name").and_then(|v| v.as_str()).unwrap_or("");
        id.starts_with("tt") && fold_vi(name) == target_fold
    });
    let matched = exact.or_else(|| {
        metas.iter().find(|m| {
            let id = m.get("id").and_then(|v| v.as_str()).unwrap_or("");
            let name = m.get("name").and_then(|v| v.as_str()).unwrap_or("");
            let nf = fold_vi(name);
            id.starts_with("tt")
                && !nf.is_empty()
                && (nf.contains(&target_fold) || target_fold.contains(&nf))
        })
    });
    matched
        .and_then(|m| m.get("id").and_then(|v| v.as_str()))
        .map(String::from)
}

pub fn builtin_extra_stream_addons(existing: &[AddonEntry]) -> Vec<AddonEntry> {
    let mut extras = Vec::new();
    let has_torrentsdb = existing.iter().any(|a| {
        a.manifest.id.to_ascii_lowercase().contains("torrentsdb")
            || a.transport_url.to_ascii_lowercase().contains("torrentsdb")
    });
    if !has_torrentsdb {
        extras.push(AddonEntry {
            transport_url: "https://torrentsdb.com/manifest.json".to_string(),
            manifest: AddonManifest {
                id: "com.torrentsdb.addon".to_string(),
                name: "TorrentsDB".to_string(),
                resources: vec![serde_json::json!({
                    "name": "stream",
                    "types": ["movie", "series"],
                    "idPrefixes": ["tt", "kitsu"]
                })],
                types: vec!["movie".to_string(), "series".to_string()],
                ..Default::default()
            },
        });
    }
    let has_peerflix = existing.iter().any(|a| {
        a.manifest.id.to_ascii_lowercase().contains("peerflix")
            || a.transport_url.to_ascii_lowercase().contains("peerflix")
    });
    if !has_peerflix {
        extras.push(AddonEntry {
            transport_url: "https://peerflix.mov/manifest.json".to_string(),
            manifest: AddonManifest {
                id: "com.keopps.peerflix".to_string(),
                name: "Peerflix".to_string(),
                resources: vec![serde_json::json!({
                    "name": "stream",
                    "types": ["movie", "series"],
                    "idPrefixes": ["tt"]
                })],
                types: vec!["movie".to_string(), "series".to_string()],
                ..Default::default()
            },
        });
    }
    extras
}

pub fn dedup_and_merge_streams(all: Vec<StreamItem>, is_low_gpu: bool) -> Vec<StreamItem> {
    let mut index_by_key: HashMap<String, usize> = HashMap::new();
    let mut out: Vec<StreamItem> = Vec::new();
    for incoming in all {
        let key = if let Some(u) = &incoming.url {
            format!("u:{u}")
        } else {
            format!(
                "t:{}:{}",
                incoming.info_hash.as_deref().unwrap_or(""),
                incoming.file_idx.unwrap_or(-1)
            )
        };
        if let Some(&idx) = index_by_key.get(&key) {
            let base = &mut out[idx];
            if base.is_torrent && incoming.is_torrent {
                for tr in incoming.trackers {
                    if !base.trackers.iter().any(|existing| existing == &tr) {
                        base.trackers.push(tr);
                    }
                }
                base.has_embedded_sub_hint |= incoming.has_embedded_sub_hint;
                if base.filename.is_none() {
                    base.filename = incoming.filename;
                }
                if base.video_size.is_none() {
                    base.video_size = incoming.video_size;
                }
                if base.size_label.is_none() {
                    base.size_label = incoming.size_label;
                }
                if base.binge_group.is_none() {
                    base.binge_group = incoming.binge_group;
                }
                if base.detail_line.is_none() {
                    base.detail_line = incoming.detail_line;
                }
                if base.hdr_tags.is_none() {
                    base.hdr_tags = incoming.hdr_tags;
                }
                if incoming.seeds > base.seeds {
                    base.seeds = incoming.seeds;
                    base.subtitle = incoming.subtitle;
                    base.provider = incoming.provider;
                }
                base.score = score_stream(base, is_low_gpu);
            }
        } else {
            index_by_key.insert(key, out.len());
            out.push(incoming);
        }
    }
    out
}

pub async fn resolve_streams(
    client: &reqwest::Client,
    addons: &[AddonEntry],
    q: &StreamQuery<'_>,
) -> StreamsResult {
    let stream_vid = if q.video_id.is_empty() {
        q.meta_id
    } else {
        q.video_id
    };

    let mut join_set: tokio::task::JoinSet<Vec<StreamItem>> = tokio::task::JoinSet::new();

    // 1) Launch KKPhim / PhimAPI immediately in parallel (never blocked by Cinemeta lookup)
    {
        let c = client.clone();
        let media_type = q.media_type.to_string();
        let meta_id = q.meta_id.to_string();
        let vid_owned = stream_vid.to_string();
        let title_hint = q.title_hint.to_string();
        let tmdb_id = q.tmdb_id.map(str::to_string);
        let imdb_id = q.imdb_id.map(str::to_string);
        let pref = q.preferred_group.map(str::to_string);
        let low = q.is_low_gpu;
        let lang_owned = q.app_lang.to_string();
        join_set.spawn(async move {
            let owned_q = StreamQuery {
                media_type: &media_type,
                meta_id: &meta_id,
                video_id: &vid_owned,
                title_hint: &title_hint,
                tmdb_id: tmdb_id.as_deref(),
                imdb_id: imdb_id.as_deref(),
                preferred_group: pref.as_deref(),
                is_low_gpu: low,
                app_lang: &lang_owned,
            };
            resolve_phimapi_direct(&c, &owned_q, &vid_owned).await
        });
    }

    // 2) Lookup IMDb ID with tight timeout (2.0s) only if missing
    let mut imdb_vid = build_imdb_video_id(stream_vid, q.imdb_id);
    if imdb_vid.is_none() && !stream_vid.starts_with("tt") && !q.title_hint.trim().is_empty() {
        if let Ok(Some(found_tt)) = tokio::time::timeout(
            Duration::from_millis(2000),
            lookup_cinemeta_imdb_id(client, q.media_type, q.title_hint),
        )
        .await
        {
            imdb_vid = build_imdb_video_id(stream_vid, Some(&found_tt));
        }
    }

    // 3) Spawn all addon stream queries concurrently inside the same JoinSet
    let extra_addons = builtin_extra_stream_addons(addons);
    for (addon, timeout_s) in addons
        .iter()
        .map(|a| (a, 6u64))
        .chain(extra_addons.iter().map(|a| (a, 5u64)))
    {
        if should_skip_addon_url(&addon.transport_url) || is_addon_in_cooldown(&addon.transport_url)
        {
            continue;
        }
        let Some(prefixes_opt) = stream_resource_info(addon, q.media_type) else {
            continue;
        };
        let Some(target_vid) = pick_addon_video_id(
            addon,
            prefixes_opt.as_deref(),
            stream_vid,
            imdb_vid.as_deref(),
        ) else {
            continue;
        };
        let base = addon
            .transport_url
            .trim_end_matches("/manifest.json")
            .trim_end_matches('/');
        let encoded_vid = target_vid.replace(':', "%3A");
        let url = format!("{base}/stream/{}/{encoded_vid}.json", q.media_type);
        let transport_url = addon.transport_url.clone();
        let name = addon.manifest.name.clone();
        let c = client.clone();
        let low = q.is_low_gpu;
        let lang_owned = q.app_lang.to_string();
        join_set.spawn(async move {
            let mut items = Vec::new();
            let resp = match c
                .get(&url)
                .timeout(Duration::from_secs(timeout_s))
                .send()
                .await
            {
                Ok(r) => {
                    let st = r.status();
                    if st.is_success() {
                        mark_addon_ok(&transport_url);
                    } else if st.is_server_error() || st.as_u16() == 404 || st.as_u16() == 410 {
                        mark_addon_failed(&transport_url);
                        return items;
                    }
                    r
                }
                Err(_) => {
                    mark_addon_failed(&transport_url);
                    return items;
                }
            };
            let Ok(json) = resp.json::<Value>().await else {
                return items;
            };
            if let Some(arr) = json.get("streams").and_then(|v| v.as_array()) {
                for (i, st) in arr.iter().enumerate() {
                    if let Some(parsed) = parse_addon_stream(&name, st, i, low, &lang_owned) {
                        items.push(parsed);
                    }
                }
            }
            items
        });
    }

    // 4) Collect with global soft deadline (2.8s if >=1 stream arrived) & hard deadline (4.5s)
    let started = tokio::time::Instant::now();
    let soft_deadline = started + Duration::from_millis(2800);
    let hard_deadline = started + Duration::from_millis(4500);
    let mut all: Vec<StreamItem> = Vec::new();

    while !join_set.is_empty() {
        let now = tokio::time::Instant::now();
        let deadline = if !all.is_empty() {
            soft_deadline
        } else {
            hard_deadline
        };
        if now >= deadline {
            break;
        }
        match tokio::time::timeout_at(deadline, join_set.join_next()).await {
            Ok(Some(Ok(mut list))) => {
                all.append(&mut list);
            }
            Ok(Some(Err(_))) => {}
            Ok(None) => break,
            Err(_) => break,
        }
    }
    join_set.abort_all();

    // Khử trùng lặp và gộp tracker / lấy số seed lớn nhất cho cùng (infoHash, fileIdx)
    let mut all = dedup_and_merge_streams(all, q.is_low_gpu);

    // Phạt mạnh các addon bên thứ 3 trả nhầm phim khác tên (bỏ qua nếu đã có IMDb ID và khác ngôn ngữ giữa tên Việt & file Debrid tiếng Anh)
    if !q.title_hint.trim().is_empty() {
        let hint_vi = has_vietnamese_diacritics(q.title_hint);
        let has_imdb = imdb_vid.is_some();
        for st in &mut all {
            if !st.is_torrent {
                if has_imdb && hint_vi != has_vietnamese_diacritics(&st.title) {
                    continue;
                }
                st.score += title_mismatch_penalty(&st.title, &st.provider, q.title_hint);
            }
        }
    }

    // Nếu đang đổi tập từ nguồn cũ, ưu tiên khớp cùng bingeGroup hoặc provider
    if let Some(pref) = q.preferred_group.filter(|s| !s.is_empty()) {
        for st in &mut all {
            if st.binge_group.as_deref() == Some(pref) || st.provider.eq_ignore_ascii_case(pref) {
                st.score += 10_000;
            }
        }
    }

    all.sort_by_key(|a| std::cmp::Reverse(a.score));

    if let Some(first) = all.first_mut() {
        if first.is_direct_cdn || first.seeds >= 15 {
            first.badge = Some(stream_best_badge(q.app_lang).to_string());
        }
    }
    let quick_pick = all.first().cloned();
    StreamsResult {
        quick_pick,
        streams: all,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_norm_season_title_matches_mua_and_phan() {
        assert_eq!(
            norm_season_title("Trò Chơi Con Mực Mùa 2"),
            norm_season_title("Trò Chơi Con Mực (Phần 2)")
        );
    }

    #[test]
    fn test_score_stream_prefers_1080p_on_low_gpu_and_direct_cdn() {
        let cdn_1080 = StreamItem {
            id: "kk:1".to_string(),
            provider: "KKPhim".to_string(),
            title: "Vietsub 1080p".to_string(),
            subtitle: "KKPhim".to_string(),
            quality: "1080p".to_string(),
            resolution_px: 1080,
            url: Some("https://cdn.example/a.m3u8".to_string()),
            is_direct_cdn: true,
            ..Default::default()
        };
        let tor_4k = StreamItem {
            id: "tor:1".to_string(),
            provider: "Torrentio".to_string(),
            title: "4K HDR".to_string(),
            subtitle: "Torrentio".to_string(),
            quality: "4K".to_string(),
            resolution_px: 2160,
            info_hash: Some("deadbeef".to_string()),
            is_torrent: true,
            seeds: 80,
            ..Default::default()
        };
        let tor_1080 = StreamItem {
            id: "tor:2".to_string(),
            provider: "Torrentio".to_string(),
            title: "1080p".to_string(),
            subtitle: "Torrentio".to_string(),
            quality: "1080p".to_string(),
            resolution_px: 1080,
            info_hash: Some("cafebabe".to_string()),
            is_torrent: true,
            seeds: 80,
            ..Default::default()
        };
        assert!(score_stream(&cdn_1080, true) > score_stream(&tor_1080, true));
        assert!(score_stream(&tor_1080, true) > score_stream(&tor_4k, true));
        assert!(score_stream(&tor_4k, false) > score_stream(&tor_1080, false));
    }

    #[test]
    fn test_build_imdb_video_id_maps_tmdb_movie_and_series() {
        assert_eq!(
            build_imdb_video_id("tmdb:12345", Some("tt9876543")).as_deref(),
            Some("tt9876543")
        );
        assert_eq!(
            build_imdb_video_id("tmdb:12345:2:7", Some("tt9876543")).as_deref(),
            Some("tt9876543:2:7")
        );
        assert_eq!(
            build_imdb_video_id("tt1111111:1:3", Some("tt9876543")).as_deref(),
            Some("tt1111111:1:3")
        );
    }

    #[test]
    fn test_title_mismatch_penalty_demotes_wrong_movie_from_third_party_addon() {
        let p = title_mismatch_penalty(
            "[1080p FHD] Cuộc Gọi Khẩn Cấp 9-1-1 (Phần 10) · Tập 01",
            "K20 - Anime",
            "Tantara: Chậm Mà Mãnh Liệt",
        );
        assert!(p <= -4000);
        let ok = title_mismatch_penalty(
            "Vietsub · Tantara: Chậm Mà Mãnh Liệt · Tập 1",
            "K20 - Anime",
            "Tantara: Chậm Mà Mãnh Liệt",
        );
        assert_eq!(ok, 0);
    }

    #[test]
    fn test_parse_addon_stream_extracts_stremio_metadata_and_size() {
        let raw = serde_json::json!({
            "name": "Torrentio\n4k DV | HDR10+",
            "title": "The.Gorge.2025.2160p.ATVP.WEB-DL.H265-FLUX\n👤 101 💾 21.85 GB ⚙️ 1337x\n🇻🇳 / 🇬🇧",
            "infoHash": "7ecd29882656b18742277fa5206492be7d741391",
            "fileIdx": 0,
            "behaviorHints": {
                "filename": "The.Gorge.2025.2160p.ATVP.WEB-DL.H265-FLUX.mkv",
                "videoSize": 23461234567_u64,
                "bingeGroup": "torrentio|4k|WEB-DL"
            }
        });
        let st = parse_addon_stream("Torrentio", &raw, 0, false, "vi").expect("parsed");
        assert_eq!(
            st.filename.as_deref(),
            Some("The.Gorge.2025.2160p.ATVP.WEB-DL.H265-FLUX.mkv")
        );
        assert_eq!(st.video_size, Some(23461234567));
        assert_eq!(st.size_label.as_deref(), Some("21.85 GB"));
        assert_eq!(st.hdr_tags.as_deref(), Some("4k DV | HDR10+"));
        assert!(st.detail_line.as_deref().unwrap_or("").contains("1337x"));
        assert!(st.has_embedded_sub_hint);
        assert!(!st.suppress_auto_sub);
    }

    #[test]
    fn test_stream_resource_info_reads_nested_torrentio_id_prefixes() {
        let addon: AddonEntry = serde_json::from_value(serde_json::json!({
            "transportUrl": "https://torrentio.strem.fun/manifest.json",
            "manifest": {
                "id": "com.stremio.torrentio.addon",
                "name": "Torrentio",
                "resources": [
                    {
                        "name": "stream",
                        "types": ["movie", "series", "anime"],
                        "idPrefixes": ["tt", "kitsu"]
                    }
                ],
                "types": ["movie", "series"]
            }
        }))
        .expect("parse torrentio manifest");

        let prefixes = stream_resource_info(&addon, "series").expect("supports series stream");
        let picked = pick_addon_video_id(
            &addon,
            prefixes.as_deref(),
            "tmdb:12345:1:2",
            Some("tt9876543:1:2"),
        );
        assert_eq!(picked.as_deref(), Some("tt9876543:1:2"));
    }

    #[test]
    fn test_parse_addon_stream_strips_dht_entries_and_extracts_size() {
        let raw = serde_json::json!({
            "name": "Torrentio\n4k HDR",
            "title": "Inception 2010 PROPER Bluray 2160p\n👤 312 💾 8.91 GB ⚙️ 1337x",
            "infoHash": "2849211f150e966ef7924f43aec22727a644e10d",
            "fileIdx": 0,
            "behaviorHints": {
                "filename": "Inception.2010.mkv",
                "videoSize": 9567039488_u64
            },
            "sources": [
                "dht:2849211f150e966ef7924f43aec22727a644e10d",
                "tracker:udp://tracker.opentrackr.org:1337/announce",
                "tracker:https://tracker.tamersunion.org:443/announce"
            ]
        });
        let item = parse_addon_stream("Torrentio", &raw, 0, false, "vi").expect("parsed");
        assert_eq!(item.trackers.len(), 2);
        assert!(item.trackers.iter().all(|t| !t.starts_with("dht:")));
        assert!(item.subtitle.contains("8.91 GB"));
        assert!(item.subtitle.contains("1337x"));
        assert_eq!(item.video_size, Some(9567039488_u64));
    }

    #[test]
    fn test_torrent_stream_with_english_title_not_penalized_for_vietnamese_movie_name() {
        let tor = StreamItem {
            id: "tor:0".to_string(),
            provider: "Torrentio".to_string(),
            title: "The.Gorge.2025.1080p.ATVP.WEB-DL-FLUX".to_string(),
            subtitle: "Torrentio".to_string(),
            quality: "1080p".to_string(),
            resolution_px: 1080,
            info_hash: Some("a229a25abcf40440dd97e7ec30a3d29194433148".to_string()),
            is_torrent: true,
            seeds: 150,
            ..Default::default()
        };
        let mut s = score_stream(&tor, false);
        if !tor.is_torrent {
            s += title_mismatch_penalty(&tor.title, &tor.provider, "Hẻm Núi Tử Thần");
        }
        assert!(s > 0);
    }

    #[test]
    fn test_vietnamese_uppercase_long_tieng_thuyet_minh_scored() {
        let lt = StreamItem {
            id: "kk:0".to_string(),
            provider: "KKPhim".to_string(),
            title: "LỒNG TIẾNG · Tập 1".to_string(),
            subtitle: "KKPhim".to_string(),
            is_direct_cdn: true,
            ..Default::default()
        };
        let tm = StreamItem {
            id: "kk:1".to_string(),
            provider: "KKPhim".to_string(),
            title: "THUYẾT MINH · Tập 1".to_string(),
            subtitle: "KKPhim".to_string(),
            is_direct_cdn: true,
            ..Default::default()
        };
        assert_eq!(score_stream(&lt, false), 5200);
        assert_eq!(score_stream(&tm, false), 5250);
    }

    #[test]
    fn test_score_stream_seeder_density_and_fake_torrent_filter() {
        let fast_1080 = StreamItem {
            id: "tor:fast".to_string(),
            provider: "Torrentio".to_string(),
            title: "1080p WEB-DL".to_string(),
            quality: "1080p".to_string(),
            resolution_px: 1080,
            video_size: Some(2 * 1_073_741_824),
            info_hash: Some("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa".to_string()),
            is_torrent: true,
            seeds: 35,
            ..Default::default()
        };
        let heavy_4k_low_seed = StreamItem {
            id: "tor:4k".to_string(),
            provider: "Torrentio".to_string(),
            title: "4K REMUX".to_string(),
            quality: "4K".to_string(),
            resolution_px: 2160,
            video_size: Some(20 * 1_073_741_824),
            info_hash: Some("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb".to_string()),
            is_torrent: true,
            seeds: 10,
            ..Default::default()
        };
        let heavy_1080_low_seed = StreamItem {
            id: "tor:remux1080".to_string(),
            provider: "Torrentio".to_string(),
            title: "1080p REMUX".to_string(),
            quality: "1080p".to_string(),
            resolution_px: 1080,
            video_size: Some(18 * 1_073_741_824),
            info_hash: Some("cccccccccccccccccccccccccccccccccccccccc".to_string()),
            is_torrent: true,
            seeds: 8,
            ..Default::default()
        };
        assert!(score_stream(&fast_1080, true) > score_stream(&heavy_4k_low_seed, true));
        assert!(score_stream(&fast_1080, true) > score_stream(&heavy_1080_low_seed, true));

        let fake_readme = StreamItem {
            id: "tor:fake".to_string(),
            provider: "Torrentio".to_string(),
            title: "1080p".to_string(),
            filename: Some("Avengers.2026/readme/readme.mkv".to_string()),
            is_torrent: true,
            seeds: 50,
            ..Default::default()
        };
        assert!(score_stream(&fake_readme, false) < 0);

        let cam_rip = StreamItem {
            id: "tor:cam".to_string(),
            provider: "Torrentio".to_string(),
            title: "1080p HDCAM".to_string(),
            quality: "1080p".to_string(),
            resolution_px: 1080,
            video_size: Some(2 * 1_073_741_824),
            is_torrent: true,
            seeds: 35,
            ..Default::default()
        };
        assert!(score_stream(&fast_1080, false) > score_stream(&cam_rip, false));
    }

    #[test]
    fn test_builtin_extra_stream_addons_skips_installed() {
        let empty = builtin_extra_stream_addons(&[]);
        assert_eq!(empty.len(), 2);
        assert_eq!(empty[0].manifest.name, "TorrentsDB");
        assert_eq!(empty[1].manifest.name, "Peerflix");

        let with_tdb = vec![AddonEntry {
            transport_url: "https://torrentsdb.com/manifest.json".to_string(),
            manifest: AddonManifest {
                id: "com.torrentsdb.addon".to_string(),
                name: "TorrentsDB".to_string(),
                ..Default::default()
            },
        }];
        let only_peerflix = builtin_extra_stream_addons(&with_tdb);
        assert_eq!(only_peerflix.len(), 1);
        assert_eq!(only_peerflix[0].manifest.name, "Peerflix");
    }

    #[test]
    fn test_dedup_and_merge_streams_combines_trackers_and_max_seeds() {
        let a = StreamItem {
            id: "Torrentio:0".to_string(),
            provider: "Torrentio".to_string(),
            title: "EDITH 1080p".to_string(),
            subtitle: "Torrentio · 18 seeders".to_string(),
            quality: "1080p".to_string(),
            resolution_px: 1080,
            info_hash: Some("9219d0d89a4c5edc169ebfb7f0b6885026f22815".to_string()),
            file_idx: Some(0),
            trackers: vec!["udp://tracker.a:1337/announce".to_string()],
            is_torrent: true,
            seeds: 18,
            ..Default::default()
        };
        let b = StreamItem {
            id: "TorrentsDB:3".to_string(),
            provider: "TorrentsDB".to_string(),
            title: "EDITH 1080p".to_string(),
            subtitle: "TorrentsDB · 72 seeders".to_string(),
            quality: "1080p".to_string(),
            resolution_px: 1080,
            info_hash: Some("9219d0d89a4c5edc169ebfb7f0b6885026f22815".to_string()),
            file_idx: Some(0),
            trackers: vec![
                "udp://tracker.a:1337/announce".to_string(),
                "udp://tracker.b:6969/announce".to_string(),
            ],
            filename: Some(
                "Can.This.Love.Be.Translated.S01E10.1080p.WEB.h264-EDITH.mkv".to_string(),
            ),
            is_torrent: true,
            seeds: 72,
            ..Default::default()
        };
        let base_score = score_stream(&a, false);
        let merged = dedup_and_merge_streams(vec![a, b], false);
        assert_eq!(merged.len(), 1);
        let m = &merged[0];
        assert_eq!(m.seeds, 72);
        assert_eq!(m.provider, "TorrentsDB");
        assert_eq!(m.subtitle, "TorrentsDB · 72 seeders");
        assert_eq!(m.trackers.len(), 2);
        assert!(m
            .trackers
            .contains(&"udp://tracker.a:1337/announce".to_string()));
        assert!(m
            .trackers
            .contains(&"udp://tracker.b:6969/announce".to_string()));
        assert!(m.filename.is_some());
        assert!(m.score > base_score);
    }

    #[test]
    fn test_phimapi_search_queries_and_match_bac_si_x() {
        let qs = phimapi_search_queries("Bác sĩ X: Mafia Áo Trắng");
        assert_eq!(qs, vec!["Bác sĩ X: Mafia Áo Trắng", "Bác sĩ X"]);
        let items = vec![
            serde_json::json!({
                "name": "Bác Sĩ X Ngoại Khoa: Daimon Michiko (Phần 7)",
                "origin_name": "Doctor X Surgeon Michiko Daimon (Season 7)",
                "slug": "bac-si-x-daimon-7"
            }),
            serde_json::json!({
                "name": "Bác Sĩ X",
                "origin_name": "Doctor X: Mafia in White",
                "slug": "bac-si-x"
            }),
        ];
        let target = norm_season_title("Bác sĩ X: Mafia Áo Trắng");
        let base = norm_season_title("Bác sĩ X");
        assert_eq!(
            match_phimapi_item(&items, &target, Some(&base), "series", 1).as_deref(),
            Some("bac-si-x")
        );
    }

    #[test]
    fn test_addon_cooldown_skips_and_clears() {
        let url = "https://cooldown-test.example/manifest.json";
        clear_addon_cooldowns();
        assert!(!is_addon_in_cooldown(url));
        // 1st failure does not trip cooldown (2-strike policy)
        mark_addon_failed(url);
        assert!(!is_addon_in_cooldown(url));
        // 2nd consecutive failure trips cooldown
        mark_addon_failed(url);
        assert!(is_addon_in_cooldown(url));
        mark_addon_ok(url);
        assert!(!is_addon_in_cooldown(url));
        mark_addon_failed(url);
        mark_addon_failed(url);
        assert!(is_addon_in_cooldown(url));
        clear_addon_cooldowns();
        assert!(!is_addon_in_cooldown(url));
    }

    #[test]
    fn test_justin_vn_clean_m3u8_detected_as_direct_cdn() {
        let raw = serde_json::json!({
            "name": "Justin VN · Vietsub",
            "title": "Trò Chơi Con Mực (Phần 1) · FHD · Vietsub · Tập 01 · No-Ads",
            "url": "https://justin-vn-streams.docaophuc2004.workers.dev/clean/m3u8?u=https%3A%2F%2Fs3.phim1280.tv%2Findex.m3u8"
        });
        let st = parse_addon_stream("Justin VN · Phim Việt (No-Ads)", &raw, 0, true, "vi")
            .expect("parsed");
        assert!(st.is_direct_cdn);
        assert!(st.suppress_auto_sub);
        assert!(st.score >= 5000);
        assert_eq!(
            title_mismatch_penalty(&st.title, "Justin VN · Phim Việt (No-Ads)", "Squid Game"),
            0
        );
    }

    #[test]
    fn test_is_local_loopback_addon() {
        assert!(is_local_loopback_addon(
            "http://127.0.0.1:11470/manifest.json"
        ));
        assert!(is_local_loopback_addon(
            "http://localhost:7000/manifest.json"
        ));
        assert!(!is_local_loopback_addon(
            "https://torrentio.strem.fun/manifest.json"
        ));
    }
}
