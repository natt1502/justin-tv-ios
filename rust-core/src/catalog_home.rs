use std::collections::{HashMap, HashSet};
use std::sync::Arc;
use std::time::Duration;

use serde_json::Value;
use tokio::sync::Semaphore;
use tokio::task::JoinSet;

use crate::auth_cloud::AuthCloud;
use crate::i18n::{
    episode_fallback_title, format_season_ep, genre_label, norm_app_lang, translate_row_title_lang,
};
use crate::models::{
    AddonEntry, CatalogRow, EpisodeInfo, HomeData, LibraryItem, MetaCard, MetaDetail, ResumeState,
};
use crate::text_vi::{
    clean_display_title, has_vietnamese_diacritics, scale_artwork, strip_html, to_nfc,
};
use crate::translator::{
    flush_cache_now, needs_translation, translate_cached_only, translate_card_pair,
    translate_card_pair_deferred, translate_lines_batch,
};

const CINEMETA_BASE: &str = "https://v3-cinemeta.strem.io";

pub fn parse_runtime_minutes(raw: &str) -> Option<i32> {
    let low = raw.trim().to_ascii_lowercase();
    if low.is_empty() {
        return None;
    }
    if let Some(h_idx) = low.find('h') {
        let hours: i32 = low[..h_idx]
            .chars()
            .filter(|c| c.is_ascii_digit())
            .collect::<String>()
            .parse()
            .unwrap_or(0);
        let mins: i32 = low[h_idx + 1..]
            .chars()
            .skip_while(|c| !c.is_ascii_digit())
            .take_while(|c| c.is_ascii_digit())
            .collect::<String>()
            .parse()
            .unwrap_or(0);
        let total = hours * 60 + mins;
        return (total > 0).then_some(total);
    }
    let digits: String = low
        .chars()
        .skip_while(|c| !c.is_ascii_digit())
        .take_while(|c| c.is_ascii_digit())
        .collect();
    digits.parse::<i32>().ok().filter(|&m| m > 0)
}

fn parse_rating(v: Option<&Value>) -> Option<String> {
    let raw = match v {
        Some(Value::String(s)) => s.trim().to_string(),
        Some(Value::Number(n)) => n.to_string(),
        _ => return None,
    };
    if raw.is_empty() || raw.eq_ignore_ascii_case("n/a") || raw.eq_ignore_ascii_case("null") {
        return None;
    }
    let val = raw.parse::<f32>().ok()?;
    if val <= 0.0 || !val.is_finite() {
        return None;
    }
    Some(raw)
}

fn parse_genres(v: Option<&Value>, app_lang: &str) -> Vec<String> {
    let Some(arr) = v.and_then(|x| x.as_array()) else {
        return Vec::new();
    };
    arr.iter()
        .filter_map(|g| g.as_str())
        .map(|s| genre_label(s, app_lang))
        .filter(|s| !s.is_empty())
        .take(4)
        .collect()
}

fn is_placeholder_meta_card(
    id: &str,
    name: &str,
    release_info: Option<&str>,
    description: Option<&str>,
) -> bool {
    let id_low = id.trim().to_ascii_lowercase();
    if id_low.contains("no-result")
        || id_low.contains("no_result")
        || id_low.contains("noresult")
        || id_low.contains("no-content")
        || id_low.contains("placeholder")
        || id_low == "empty"
    {
        return true;
    }
    let name_low = name.trim().to_lowercase();
    if matches!(
        name_low.as_str(),
        "no results"
            | "no content"
            | "nothing found"
            | "empty"
            | "error"
            | "không có nội dung"
            | "không tìm thấy"
    ) || name_low.starts_with("no results")
    {
        return true;
    }
    if let Some(rel) = release_info {
        let rel_low = rel.trim().to_ascii_lowercase();
        if rel_low.contains("no results") || rel_low.contains("no content") {
            return true;
        }
    }
    if let Some(desc) = description {
        let desc_low = desc.trim().to_lowercase();
        if desc_low.contains("no results found for the selected filter")
            || desc_low.contains("không tìm thấy nội dung cho bộ lọc")
        {
            return true;
        }
    }
    false
}

fn parse_meta_card(
    v: &Value,
    is_low_gpu: bool,
    is_backdrop_card: bool,
    app_lang: &str,
) -> Option<MetaCard> {
    let is_vi = norm_app_lang(app_lang) == "vi";
    let id = v.get("id").and_then(|x| x.as_str())?.trim().to_string();
    let media_type = v
        .get("type")
        .and_then(|x| x.as_str())
        .unwrap_or("movie")
        .to_string();
    let raw_name = v.get("name").and_then(|x| x.as_str()).unwrap_or("").trim();
    if id.is_empty() || raw_name.is_empty() {
        return None;
    }
    let release_info = v
        .get("releaseInfo")
        .and_then(|x| x.as_str())
        .map(|s| s.trim().to_string());
    let description = v
        .get("description")
        .and_then(|x| x.as_str())
        .map(strip_html)
        .filter(|s| !s.is_empty());
    if is_placeholder_meta_card(
        &id,
        raw_name,
        release_info.as_deref(),
        description.as_deref(),
    ) {
        return None;
    }
    let name = clean_display_title(raw_name, is_vi);
    let poster = v
        .get("poster")
        .and_then(|x| x.as_str())
        .map(|u| scale_artwork(u, is_low_gpu, false))
        .filter(|u| !u.is_empty());
    let background = v
        .get("background")
        .and_then(|x| x.as_str())
        .map(|u| scale_artwork(u, is_low_gpu, true))
        .filter(|u| !u.is_empty())
        .or_else(|| {
            if is_backdrop_card {
                poster.clone()
            } else {
                None
            }
        });
    let logo = v
        .get("logo")
        .and_then(|x| x.as_str())
        .map(|u| u.trim().to_string())
        .filter(|u| !u.is_empty());

    Some(MetaCard {
        id,
        media_type,
        name,
        poster,
        background,
        logo,
        description,
        imdb_rating: parse_rating(v.get("imdbRating")),
        release_info,
        runtime: v
            .get("runtime")
            .and_then(|x| x.as_str())
            .map(|s| s.trim().to_string()),
        genres: parse_genres(v.get("genres").or_else(|| v.get("genre")), app_lang),
        rank: None,
        video_id: None,
        episode_label: None,
        progress_ratio: None,
        time_offset_ms: None,
        duration_ms: None,
    })
}

struct CatalogFetchOpts<'a> {
    is_low_gpu: bool,
    app_lang: &'a str,
    timeout_ms: u64,
}

async fn fetch_catalog_json(
    client: &reqwest::Client,
    base_url: &str,
    media_type: &str,
    cat_id: &str,
    extra_seg: Option<&str>,
    is_low_gpu: bool,
    app_lang: &str,
) -> Vec<MetaCard> {
    fetch_catalog_json_timeout(
        client,
        base_url,
        media_type,
        cat_id,
        extra_seg,
        CatalogFetchOpts {
            is_low_gpu,
            app_lang,
            timeout_ms: 6000,
        },
    )
    .await
}

async fn fetch_catalog_json_timeout(
    client: &reqwest::Client,
    base_url: &str,
    media_type: &str,
    cat_id: &str,
    extra_seg: Option<&str>,
    opts: CatalogFetchOpts<'_>,
) -> Vec<MetaCard> {
    let CatalogFetchOpts {
        is_low_gpu,
        app_lang,
        timeout_ms,
    } = opts;
    let base = base_url
        .trim_end_matches("/manifest.json")
        .trim_end_matches('/');
    let url = match extra_seg {
        Some(ex) if !ex.is_empty() => format!("{base}/catalog/{media_type}/{cat_id}/{ex}.json"),
        _ => format!("{base}/catalog/{media_type}/{cat_id}.json"),
    };
    let Ok(resp) = client
        .get(&url)
        .timeout(Duration::from_millis(timeout_ms))
        .send()
        .await
    else {
        return Vec::new();
    };
    let Ok(json) = resp.json::<Value>().await else {
        return Vec::new();
    };
    let Some(metas) = json.get("metas").and_then(|v| v.as_array()) else {
        return Vec::new();
    };
    metas
        .iter()
        .filter_map(|m| parse_meta_card(m, is_low_gpu, false, app_lang))
        .take(25)
        .collect()
}

pub fn build_continue_watching(
    library: &[LibraryItem],
    is_low_gpu: bool,
    app_lang: &str,
) -> Vec<MetaCard> {
    let is_vi = norm_app_lang(app_lang) == "vi";
    let mut active: Vec<&LibraryItem> = library
        .iter()
        .filter(|it| !it.removed && (it.state.time_offset > 0 || it.state.flagged_watched > 0))
        .collect();
    active.sort_by(|a, b| b.state.last_watched.cmp(&a.state.last_watched));

    let mut seen: HashSet<String> = HashSet::new();
    let mut out = Vec::new();
    for it in active {
        if !seen.insert(it.id.clone()) {
            continue;
        }
        let dur = it.state.duration.max(0);
        let off = it.state.time_offset.max(0);
        let finished = dur > 0 && off * 10 >= dur * 9;
        if finished && it.media_type != "series" {
            continue;
        }
        let mut ratio = if dur > 0 {
            (off as f64 / dur as f64).clamp(0.0, 1.0)
        } else {
            0.0
        };
        let mut resolved_vid = it.state.video_id.clone();
        let mut resolved_off = off;
        let ep_label = it.state.video_id.as_deref().and_then(|vid| {
            let parts: Vec<&str> = vid.split(':').collect();
            let (season_str, ep_str, is_tmdb_4) = if parts.len() >= 4 && parts[0] == "tmdb" {
                (parts[2], parts[3], true)
            } else if parts.len() >= 3 && parts[0].starts_with("tt") {
                (parts[1], parts[2], false)
            } else {
                return None;
            };
            if finished {
                if let Ok(ep_num) = ep_str.parse::<i32>() {
                    let next_ep = ep_num + 1;
                    let next_ep_str = next_ep.to_string();
                    resolved_vid = Some(if is_tmdb_4 {
                        format!("{}:{}:{}:{}", parts[0], parts[1], season_str, next_ep)
                    } else {
                        format!("{}:{}:{}", parts[0], season_str, next_ep)
                    });
                    ratio = 0.0;
                    resolved_off = 0;
                    return Some(format_season_ep(season_str, &next_ep_str, true, app_lang));
                } else {
                    ratio = 0.0;
                    resolved_off = 0;
                }
            }
            Some(format_season_ep(season_str, ep_str, false, app_lang))
        });
        let poster = it
            .poster
            .as_deref()
            .map(|u| scale_artwork(u, is_low_gpu, false));
        let bg = if it.id.starts_with("tt") {
            Some(if is_low_gpu {
                format!(
                    "https://images.metahub.space/background/medium/{}/img",
                    it.id
                )
            } else {
                format!(
                    "https://images.metahub.space/background/large/{}/img",
                    it.id
                )
            })
        } else {
            poster.clone()
        };
        out.push(MetaCard {
            id: it.id.clone(),
            media_type: if it.media_type.is_empty() {
                "movie".to_string()
            } else {
                it.media_type.clone()
            },
            name: clean_display_title(&it.name, is_vi),
            poster,
            background: bg,
            logo: None,
            description: None,
            imdb_rating: None,
            release_info: it.year.clone(),
            runtime: None,
            genres: Vec::new(),
            rank: None,
            video_id: resolved_vid,
            episode_label: ep_label,
            progress_ratio: Some(ratio),
            time_offset_ms: Some(resolved_off),
            duration_ms: Some(dur),
        });
        if out.len() >= 15 {
            break;
        }
    }
    out
}

pub fn build_my_list(library: &[LibraryItem], is_low_gpu: bool, app_lang: &str) -> Vec<MetaCard> {
    let is_vi = norm_app_lang(app_lang) == "vi";
    let mut saved: Vec<&LibraryItem> = library
        .iter()
        .filter(|it| !it.removed && !it.temp && !it.name.trim().is_empty())
        .collect();
    saved.sort_by(|a, b| b.state.last_watched.cmp(&a.state.last_watched));

    let mut seen: HashSet<String> = HashSet::new();
    let mut out = Vec::new();
    for it in saved {
        if !seen.insert(it.id.clone()) {
            continue;
        }
        out.push(MetaCard {
            id: it.id.clone(),
            media_type: if it.media_type.is_empty() {
                "movie".to_string()
            } else {
                it.media_type.clone()
            },
            name: clean_display_title(&it.name, is_vi),
            poster: it
                .poster
                .as_deref()
                .map(|u| scale_artwork(u, is_low_gpu, false)),
            background: None,
            logo: None,
            description: None,
            imdb_rating: None,
            release_info: it.year.clone(),
            runtime: None,
            genres: Vec::new(),
            rank: None,
            video_id: it.state.video_id.clone(),
            episode_label: None,
            progress_ratio: None,
            time_offset_ms: None,
            duration_ms: None,
        });
        if out.len() >= 20 {
            break;
        }
    }
    out
}

pub fn refresh_home_user_sections(
    home: &mut HomeData,
    auth: &AuthCloud,
    is_low_gpu: bool,
    app_lang: &str,
) {
    let library = auth.library_snapshot();
    home.continue_watching = build_continue_watching(&library, is_low_gpu, app_lang);
    home.my_list = build_my_list(&library, is_low_gpu, app_lang);
}

pub fn select_home_catalog_targets(
    addons: &[AddonEntry],
    max_total: usize,
    per_addon_first_pass: usize,
) -> Vec<(AddonEntry, String, String, String)> {
    let mut pools: Vec<Vec<(AddonEntry, String, String, String)>> = Vec::new();
    for addon in addons {
        if crate::stream_resolver::should_skip_addon_url(&addon.transport_url) {
            continue;
        }
        let mut pool = Vec::new();
        for cat in &addon.manifest.catalogs {
            if cat.extra.iter().any(|e| e.is_required == Some(true)) {
                continue;
            }
            pool.push((
                addon.clone(),
                cat.media_type.clone(),
                cat.id.clone(),
                cat.name.clone().unwrap_or_else(|| cat.id.clone()),
            ));
        }
        if !pool.is_empty() {
            pools.push(pool);
        }
    }

    let mut targets = Vec::new();
    // Pass 1: round-robin up to `per_addon_first_pass` per addon so TMDB doesn't starve other catalogs
    let mut cursors = vec![0usize; pools.len()];
    for (p_idx, pool) in pools.iter().enumerate() {
        let take = pool.len().min(per_addon_first_pass);
        for item in pool.iter().take(take) {
            if targets.len() >= max_total {
                return targets;
            }
            targets.push(item.clone());
        }
        cursors[p_idx] = take;
    }
    // Pass 2: fill remaining slots
    for (p_idx, pool) in pools.iter().enumerate() {
        for item in pool.iter().skip(cursors[p_idx]) {
            if targets.len() >= max_total {
                return targets;
            }
            targets.push(item.clone());
        }
    }
    targets
}

pub fn supports_meta(addon: &AddonEntry, media_type: &str, id: &str) -> bool {
    if crate::stream_resolver::should_skip_addon_url(&addon.transport_url) {
        return false;
    }
    addon.manifest.resources.iter().any(|r| match r {
        Value::String(s) if s == "meta" => {
            let type_ok = addon.manifest.types.is_empty()
                || addon.manifest.types.iter().any(|t| t == media_type);
            let prefix_ok = match &addon.manifest.id_prefixes {
                Some(ps) if !ps.is_empty() => ps.iter().any(|p| id.starts_with(p.as_str())),
                _ => true,
            };
            type_ok && prefix_ok
        }
        Value::Object(map) if map.get("name").and_then(|v| v.as_str()) == Some("meta") => {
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
                Some(ps) if !ps.is_empty() => ps.iter().any(|p| id.starts_with(*p)),
                _ => match &addon.manifest.id_prefixes {
                    Some(ps) if !ps.is_empty() => ps.iter().any(|p| id.starts_with(p.as_str())),
                    _ => true,
                },
            };
            types_ok && prefix_ok
        }
        _ => false,
    })
}

pub async fn load_home(
    client: &reqwest::Client,
    auth: &AuthCloud,
    is_low_gpu: bool,
    app_lang: &str,
) -> HomeData {
    let addons = auth.addons();
    let pull_lib_fut = tokio::time::timeout(Duration::from_millis(2500), auth.pull_library());

    let mut targets = select_home_catalog_targets(&addons, 16, 3);

    if targets.is_empty() {
        let fallback_entry = AddonEntry {
            transport_url: format!("{CINEMETA_BASE}/manifest.json"),
            manifest: Default::default(),
        };
        targets.push((
            fallback_entry.clone(),
            "movie".to_string(),
            "top".to_string(),
            "Popular".to_string(),
        ));
        targets.push((
            fallback_entry,
            "series".to_string(),
            "top".to_string(),
            "Popular".to_string(),
        ));
    }

    let mut join_set = JoinSet::new();
    for (idx, (addon, mtype, cat_id, cat_name)) in targets.into_iter().enumerate() {
        let c = client.clone();
        let lang_owned = app_lang.to_string();
        join_set.spawn(async move {
            let items = fetch_catalog_json_timeout(
                &c,
                &addon.transport_url,
                &mtype,
                &cat_id,
                None,
                CatalogFetchOpts {
                    is_low_gpu,
                    app_lang: &lang_owned,
                    timeout_ms: 3500,
                },
            )
            .await;
            (idx, addon, mtype, cat_id, cat_name, items)
        });
    }

    let soft_deadline = tokio::time::Instant::now() + Duration::from_millis(2500);
    let hard_deadline = tokio::time::Instant::now() + Duration::from_millis(3500);
    let mut collected: Vec<(usize, AddonEntry, String, String, String, Vec<MetaCard>)> = Vec::new();
    let mut any_non_empty = false;

    let collect_fut = async {
        loop {
            let now = tokio::time::Instant::now();
            let deadline = if any_non_empty {
                soft_deadline
            } else {
                hard_deadline
            };
            if now >= deadline {
                join_set.abort_all();
                break;
            }
            match tokio::time::timeout_at(deadline, join_set.join_next()).await {
                Ok(Some(Ok(res))) => {
                    if !res.5.is_empty() {
                        any_non_empty = true;
                    }
                    collected.push(res);
                }
                Ok(Some(Err(_))) => continue,
                Ok(None) => break,
                Err(_) => {
                    join_set.abort_all();
                    break;
                }
            }
        }
    };

    let _ = tokio::join!(pull_lib_fut, collect_fut);
    collected.sort_by_key(|(idx, _, _, _, _, _)| *idx);

    let library = auth.library_snapshot();
    let continue_watching = build_continue_watching(&library, is_low_gpu, app_lang);
    let my_list = build_my_list(&library, is_low_gpu, app_lang);

    let mut top10_movies: Vec<MetaCard> = Vec::new();
    let mut top10_series: Vec<MetaCard> = Vec::new();
    let mut spotlight: Vec<MetaCard> = Vec::new();
    let mut seen_spot: HashSet<String> = HashSet::new();
    let mut rows: Vec<CatalogRow> = Vec::new();

    for (_, addon, mtype, cat_id, cat_name, items) in collected {
        if items.is_empty() {
            continue;
        }
        let hay = format!("{} {} {}", addon.manifest.id, addon.manifest.name, cat_id)
            .to_ascii_lowercase();
        let is_top10_vn = hay.contains("topstreaming")
            || hay.contains("netflix-movies-vietnam")
            || hay.contains("netflix-series-vietnam");

        if is_top10_vn && mtype == "movie" && top10_movies.is_empty() {
            top10_movies = items
                .iter()
                .take(10)
                .enumerate()
                .map(|(idx, c)| {
                    let mut card = c.clone();
                    card.rank = Some((idx + 1) as u32);
                    card
                })
                .collect();
        } else if is_top10_vn && mtype == "series" && top10_series.is_empty() {
            top10_series = items
                .iter()
                .take(10)
                .enumerate()
                .map(|(idx, c)| {
                    let mut card = c.clone();
                    card.rank = Some((idx + 1) as u32);
                    card
                })
                .collect();
        } else {
            rows.push(CatalogRow {
                id: format!("{}:{}:{}", addon.manifest.id, mtype, cat_id),
                title: translate_row_title_lang(&addon.manifest.name, &cat_name, &mtype, app_lang),
                kind: "poster".to_string(),
                items: items.clone(),
            });
        }
    }

    if top10_movies.is_empty() {
        if let Some(first_movie) = rows.iter().find(|r| r.id.contains(":movie:")) {
            top10_movies = first_movie
                .items
                .iter()
                .take(10)
                .enumerate()
                .map(|(i, c)| {
                    let mut card = c.clone();
                    card.rank = Some((i + 1) as u32);
                    card
                })
                .collect();
        }
    }
    if top10_series.is_empty() {
        if let Some(first_series) = rows.iter().find(|r| r.id.contains(":series:")) {
            top10_series = first_series
                .items
                .iter()
                .take(10)
                .enumerate()
                .map(|(i, c)| {
                    let mut card = c.clone();
                    card.rank = Some((i + 1) as u32);
                    card
                })
                .collect();
        }
    }

    // Spotlight kiểu Netflix: xen kẽ Top 10 Phim lẻ & Top 10 Phim bộ thịnh hành trước
    let max_spot = if is_low_gpu { 6 } else { 10 };
    let push_spot = |item: &MetaCard, spot_list: &mut Vec<MetaCard>, seen: &mut HashSet<String>| {
        if spot_list.len() >= max_spot {
            return;
        }
        let has_art = item.background.is_some() || item.poster.is_some();
        if has_art && seen.insert(item.id.clone()) {
            let mut spot = item.clone();
            if spot.background.is_none() && spot.id.starts_with("tt") {
                spot.background = Some(if is_low_gpu {
                    format!(
                        "https://images.metahub.space/background/medium/{}/img",
                        spot.id
                    )
                } else {
                    format!(
                        "https://images.metahub.space/background/large/{}/img",
                        spot.id
                    )
                });
            }
            spot_list.push(spot);
        }
    };
    let max_pair = top10_movies.len().max(top10_series.len());
    for i in 0..max_pair {
        if spotlight.len() >= max_spot {
            break;
        }
        if let Some(m) = top10_movies.get(i) {
            push_spot(m, &mut spotlight, &mut seen_spot);
        }
        if let Some(s) = top10_series.get(i) {
            push_spot(s, &mut spotlight, &mut seen_spot);
        }
    }
    if spotlight.len() < max_spot {
        for row in &rows {
            if spotlight.len() >= max_spot {
                break;
            }
            let r_low = row.id.to_ascii_lowercase();
            if r_low.contains("kkphim") || r_low.contains("phimapi") {
                continue;
            }
            for item in row.items.iter().take(4) {
                if spotlight.len() >= max_spot {
                    break;
                }
                push_spot(item, &mut spotlight, &mut seen_spot);
            }
        }
    }

    let norm_ui = norm_app_lang(app_lang);
    let is_vi = norm_ui == "vi";
    if !spotlight.is_empty() {
        let tmdb_base = addons
            .iter()
            .find(|a| {
                format!("{} {}", a.manifest.id, a.transport_url)
                    .to_ascii_lowercase()
                    .contains("tmdb")
            })
            .map(|a| {
                a.transport_url
                    .trim_end_matches("/manifest.json")
                    .trim_end_matches('/')
                    .to_string()
            });
        let mut enrich_set = JoinSet::new();
        for (idx, card) in spotlight.iter().take(6).enumerate() {
            let needs_en =
                !is_vi && has_vietnamese_diacritics(&card.name) && card.id.starts_with("tt");
            let needs_vi =
                is_vi && (!has_vietnamese_diacritics(&card.name) || card.description.is_none());
            let base_opt = if needs_en {
                Some(CINEMETA_BASE.to_string())
            } else if needs_vi {
                tmdb_base.clone()
            } else {
                None
            };
            let Some(base) = base_opt else {
                continue;
            };
            let c = client.clone();
            let mtype = card.media_type.clone();
            let id = card.id.clone();
            enrich_set.spawn(async move {
                let url = format!("{base}/meta/{mtype}/{id}.json");
                let Ok(resp) = c
                    .get(&url)
                    .timeout(Duration::from_millis(1500))
                    .send()
                    .await
                else {
                    return None;
                };
                let Ok(json) = resp.json::<Value>().await else {
                    return None;
                };
                json.get("meta").cloned().map(|m| (idx, m))
            });
        }
        let enrich_deadline = tokio::time::Instant::now() + Duration::from_millis(1600);
        loop {
            match tokio::time::timeout_at(enrich_deadline, enrich_set.join_next()).await {
                Ok(Some(Ok(Some((idx, meta))))) => {
                    if let Some(card) = spotlight.get_mut(idx) {
                        if let Some(n) = meta
                            .get("name")
                            .and_then(|v| v.as_str())
                            .filter(|s| !s.trim().is_empty())
                        {
                            card.name = clean_display_title(n, is_vi);
                        }
                        if let Some(desc) = meta
                            .get("description")
                            .and_then(|v| v.as_str())
                            .map(strip_html)
                            .filter(|s| !s.is_empty())
                        {
                            card.description = Some(desc);
                        }
                        let gs = parse_genres(
                            meta.get("genres").or_else(|| meta.get("genre")),
                            app_lang,
                        );
                        if !gs.is_empty() {
                            card.genres = gs;
                        }
                    }
                }
                Ok(Some(_)) => continue,
                Ok(None) => break,
                Err(_) => {
                    enrich_set.abort_all();
                    break;
                }
            }
        }

        // Dịch nhanh thẻ Spotlight song song (Semaphore(4)) + trần 1.2s, chỉ flush đĩa 1 lần
        let sem = Arc::new(Semaphore::new(4));
        let mut tr_set = JoinSet::new();
        for (idx, card) in spotlight.iter().enumerate() {
            let need_t = needs_translation(&card.name, app_lang);
            let need_d = card
                .description
                .as_deref()
                .is_some_and(|d| needs_translation(d, app_lang));
            if !need_t && !need_d {
                continue;
            }
            let c = client.clone();
            let permit_sem = Arc::clone(&sem);
            let title = card.name.clone();
            let desc = card.description.clone();
            let lang_owned = app_lang.to_string();
            tr_set.spawn(async move {
                let _permit = permit_sem.acquire_owned().await.ok()?;
                let (new_t, new_d) =
                    translate_card_pair_deferred(&c, &title, desc.as_deref(), &lang_owned).await;
                Some((idx, new_t, new_d))
            });
        }
        let tr_deadline = tokio::time::Instant::now() + Duration::from_millis(1200);
        let mut any_tr = false;
        loop {
            match tokio::time::timeout_at(tr_deadline, tr_set.join_next()).await {
                Ok(Some(Ok(Some((idx, new_t, new_d))))) => {
                    if let Some(card) = spotlight.get_mut(idx) {
                        if !new_t.trim().is_empty() {
                            card.name = new_t;
                            any_tr = true;
                        }
                        if let Some(d) = new_d.filter(|s| !s.trim().is_empty()) {
                            card.description = Some(d);
                            any_tr = true;
                        }
                    }
                }
                Ok(Some(_)) => continue,
                Ok(None) => break,
                Err(_) => {
                    tr_set.abort_all();
                    break;
                }
            }
        }
        if any_tr {
            flush_cache_now();
        }
    }

    // Áp bản dịch cache ngay trong RAM (< 1 ms), phần chưa có đẩy xuống tác vụ nền không chặn Home
    {
        let mut uncached: Vec<String> = Vec::new();
        let mut seen_uncached: HashSet<String> = HashSet::new();
        let apply_cached = |cards: &mut [MetaCard],
                            uncached: &mut Vec<String>,
                            seen: &mut HashSet<String>| {
            for card in cards.iter_mut() {
                if let Some(cached) = translate_cached_only(&card.name, app_lang) {
                    if !cached.is_empty() {
                        card.name = cached;
                    }
                } else if needs_translation(&card.name, app_lang) && seen.insert(card.name.clone())
                {
                    uncached.push(card.name.clone());
                }
            }
        };
        apply_cached(&mut top10_movies, &mut uncached, &mut seen_uncached);
        apply_cached(&mut top10_series, &mut uncached, &mut seen_uncached);
        for row in &mut rows {
            apply_cached(&mut row.items, &mut uncached, &mut seen_uncached);
        }
        if !uncached.is_empty() {
            let bg_client = client.clone();
            let bg_lang = app_lang.to_string();
            tokio::spawn(async move {
                let _ = translate_lines_batch(&bg_client, &uncached, &bg_lang).await;
            });
        }
    }

    HomeData {
        spotlight,
        continue_watching,
        my_list,
        top10_movies,
        top10_series,
        rows,
    }
}

pub async fn load_detail(
    client: &reqwest::Client,
    auth: &AuthCloud,
    media_type: &str,
    id: &str,
    is_low_gpu: bool,
    app_lang: &str,
) -> Result<MetaDetail, String> {
    let is_vi = norm_app_lang(app_lang) == "vi";
    let addons = auth.addons();
    let mut candidate_bases: Vec<String> = Vec::new();
    if !is_vi && id.starts_with("tt") {
        candidate_bases.push(CINEMETA_BASE.to_string());
    }
    for a in &addons {
        if !supports_meta(a, media_type, id) {
            continue;
        }
        let s = format!("{} {}", a.manifest.id, a.transport_url).to_ascii_lowercase();
        let matches = (id.starts_with("tmdb:") && s.contains("tmdb"))
            || (id.starts_with("tt") && (s.contains("tmdb") || s.contains("cinemeta")))
            || (!id.starts_with("tt") && !id.starts_with("tmdb:"));
        if matches {
            let b = a
                .transport_url
                .trim_end_matches("/manifest.json")
                .trim_end_matches('/')
                .to_string();
            if !candidate_bases.contains(&b) {
                candidate_bases.push(b);
            }
        }
    }
    if id.starts_with("tt") && !candidate_bases.iter().any(|b| b.contains("cinemeta")) {
        candidate_bases.push(CINEMETA_BASE.to_string());
    }

    let mut chosen_meta: Option<Value> = None;
    let mut meta_set = JoinSet::new();
    for base in candidate_bases {
        let c = client.clone();
        let url = format!("{base}/meta/{media_type}/{id}.json");
        meta_set.spawn(async move {
            let Ok(resp) = c.get(&url).timeout(Duration::from_secs(4)).send().await else {
                return None;
            };
            let Ok(json) = resp.json::<Value>().await else {
                return None;
            };
            json.get("meta").filter(|v| v.is_object()).cloned()
        });
    }
    while let Some(res) = meta_set.join_next().await {
        if let Ok(Some(m)) = res {
            chosen_meta = Some(m);
            meta_set.abort_all();
            break;
        }
    }

    let meta = chosen_meta.ok_or_else(|| "Không tải được thông tin phim.".to_string())?;
    let lib = auth.library_item(id);

    let mut name = clean_display_title(
        meta.get("name").and_then(|v| v.as_str()).unwrap_or(id),
        is_vi,
    );
    let poster = meta
        .get("poster")
        .and_then(|v| v.as_str())
        .map(|u| scale_artwork(u, is_low_gpu, false));
    let background = meta
        .get("background")
        .and_then(|v| v.as_str())
        .map(|u| scale_artwork(u, is_low_gpu, true))
        .or_else(|| poster.clone());
    let logo = meta
        .get("logo")
        .and_then(|v| v.as_str())
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());
    let mut description = strip_html(
        meta.get("description")
            .and_then(|v| v.as_str())
            .unwrap_or(""),
    );
    if needs_translation(&name, app_lang) || needs_translation(&description, app_lang) {
        let (tr_n, tr_d) = translate_card_pair(
            client,
            &name,
            (!description.is_empty()).then_some(description.as_str()),
            app_lang,
        )
        .await;
        if !tr_n.trim().is_empty() {
            name = tr_n;
        }
        if let Some(d) = tr_d.filter(|s| !s.trim().is_empty()) {
            description = d;
        }
    }
    let runtime = meta
        .get("runtime")
        .and_then(|v| v.as_str())
        .map(|s| s.trim().to_string());
    let runtime_minutes = runtime.as_deref().and_then(parse_runtime_minutes);

    let mut episodes = Vec::new();
    if let Some(videos) = meta.get("videos").and_then(|v| v.as_array()) {
        for v in videos {
            let vid = v
                .get("id")
                .and_then(|x| x.as_str())
                .unwrap_or("")
                .to_string();
            let parse_int_or_str = |key: &str| -> Option<i32> {
                v.get(key).and_then(|x| {
                    x.as_i64()
                        .map(|n| n as i32)
                        .or_else(|| x.as_str()?.trim().parse::<i32>().ok())
                })
            };
            let season = parse_int_or_str("season").unwrap_or(1);
            let episode = parse_int_or_str("episode").unwrap_or(1);
            if vid.is_empty() || season <= 0 {
                continue;
            }
            let raw_title = v
                .get("title")
                .or_else(|| v.get("name"))
                .and_then(|x| x.as_str())
                .unwrap_or("");
            let cleaned_raw = strip_html(raw_title);
            let title = if cleaned_raw.is_empty() {
                episode_fallback_title(episode, app_lang)
            } else {
                to_nfc(&cleaned_raw)
            };
            let is_cur = lib
                .as_ref()
                .and_then(|l| l.state.video_id.as_deref())
                .is_some_and(|lv| lv == vid);
            let progress_ratio = if is_cur {
                let l = lib.as_ref().expect("checked");
                if l.state.duration > 0 {
                    (l.state.time_offset as f64 / l.state.duration as f64).clamp(0.0, 1.0)
                } else {
                    0.0
                }
            } else {
                0.0
            };
            episodes.push(EpisodeInfo {
                id: vid,
                season,
                episode,
                title,
                thumbnail: v
                    .get("thumbnail")
                    .and_then(|x| x.as_str())
                    .map(|u| scale_artwork(u, is_low_gpu, false)),
                overview: v
                    .get("overview")
                    .and_then(|x| x.as_str())
                    .map(strip_html)
                    .filter(|s| !s.is_empty()),
                released: v
                    .get("released")
                    .and_then(|x| x.as_str())
                    .map(|s| s.chars().take(10).collect()),
                progress_ratio,
                watched: progress_ratio >= 0.9,
            });
        }
    }

    if !episodes.is_empty() {
        let titles: Vec<String> = episodes.iter().map(|e| e.title.clone()).collect();
        let translated = translate_lines_batch(client, &titles, app_lang).await;
        for (ep, tr_t) in episodes.iter_mut().zip(translated) {
            if !tr_t.trim().is_empty() {
                ep.title = tr_t;
            }
        }
    }

    let resume = lib.and_then(|l| {
        if l.state.time_offset > 0 {
            Some(ResumeState {
                video_id: l.state.video_id.unwrap_or_else(|| id.to_string()),
                time_offset: l.state.time_offset,
                duration: l.state.duration,
            })
        } else {
            None
        }
    });

    let in_library = auth.is_in_library(id);

    Ok(MetaDetail {
        id: id.to_string(),
        media_type: media_type.to_string(),
        name,
        poster,
        background,
        logo,
        description,
        imdb_rating: parse_rating(meta.get("imdbRating")),
        release_info: meta
            .get("releaseInfo")
            .and_then(|v| v.as_str())
            .map(|s| s.trim().to_string()),
        runtime,
        runtime_minutes,
        genres: parse_genres(meta.get("genres").or_else(|| meta.get("genre")), app_lang),
        cast: meta
            .get("cast")
            .and_then(|v| v.as_array())
            .map(|arr| {
                arr.iter()
                    .filter_map(|x| x.as_str())
                    .map(|s| to_nfc(s.trim()))
                    .take(8)
                    .collect()
            })
            .unwrap_or_default(),
        tmdb_id: meta
            .get("moviedb_id")
            .and_then(|v| {
                v.as_i64()
                    .map(|n| n.to_string())
                    .or_else(|| v.as_str().map(String::from))
            })
            .or_else(|| id.strip_prefix("tmdb:").map(String::from)),
        imdb_id: meta
            .get("imdb_id")
            .or_else(|| meta.get("imdbId"))
            .and_then(|v| v.as_str())
            .map(|s| s.trim().to_string())
            .filter(|s| s.starts_with("tt"))
            .or_else(|| {
                meta.get("behaviorHints")
                    .and_then(|b| b.get("defaultVideoId"))
                    .and_then(|v| v.as_str())
                    .and_then(|s| s.split(':').next())
                    .map(|s| s.trim().to_string())
                    .filter(|s| s.starts_with("tt"))
            })
            .or_else(|| {
                if id.starts_with("tt") {
                    Some(id.to_string())
                } else {
                    episodes
                        .first()
                        .and_then(|ep| ep.id.split(':').next())
                        .map(|s| s.trim().to_string())
                        .filter(|s| s.starts_with("tt"))
                }
            }),
        trailer_yt_id: parse_trailer_yt_id(&meta),
        episodes,
        resume,
        in_library,
    })
}

pub fn select_search_targets(
    addons: &[AddonEntry],
    app_lang: &str,
) -> Vec<(String, String, String)> {
    let mut ranked: Vec<(u8, String, String, String)> = Vec::new();
    let is_vi = norm_app_lang(app_lang) == "vi";
    for addon in addons {
        if crate::stream_resolver::should_skip_addon_url(&addon.transport_url) {
            continue;
        }
        let hay = format!("{} {}", addon.manifest.id, addon.manifest.name).to_ascii_lowercase();
        let priority = if is_vi
            && (hay.contains("tmdb") || hay.contains("kkphim") || hay.contains("phimapi"))
        {
            0
        } else if hay.contains("cinemeta") {
            1
        } else {
            2
        };
        for cat in &addon.manifest.catalogs {
            if cat.extra.iter().any(|e| e.name == "search") {
                ranked.push((
                    priority,
                    addon.transport_url.clone(),
                    cat.media_type.clone(),
                    cat.id.clone(),
                ));
            }
        }
    }
    ranked.sort_by_key(|item| item.0);
    ranked
        .into_iter()
        .take(8)
        .map(|(_, url, mtype, cid)| (url, mtype, cid))
        .collect()
}

pub async fn search_catalogs(
    client: &reqwest::Client,
    auth: &AuthCloud,
    query: &str,
    is_low_gpu: bool,
    app_lang: &str,
) -> HashMap<String, Vec<MetaCard>> {
    let encoded: String = url::form_urlencoded::byte_serialize(query.trim().as_bytes()).collect();
    let addons = auth.addons();
    let targets = select_search_targets(&addons, app_lang);
    let mut handles = Vec::new();
    for (turl, mtype, cid) in targets {
        let c = client.clone();
        let q = format!("search={encoded}");
        let lang_owned = app_lang.to_string();
        handles.push(tokio::spawn(async move {
            let items =
                fetch_catalog_json(&c, &turl, &mtype, &cid, Some(&q), is_low_gpu, &lang_owned)
                    .await;
            (mtype, items)
        }));
    }
    if handles.is_empty() {
        for mtype in ["movie", "series"] {
            let c = client.clone();
            let q = format!("search={encoded}");
            let mt = mtype.to_string();
            let lang_owned = app_lang.to_string();
            handles.push(tokio::spawn(async move {
                let items = fetch_catalog_json(
                    &c,
                    CINEMETA_BASE,
                    &mt,
                    "top",
                    Some(&q),
                    is_low_gpu,
                    &lang_owned,
                )
                .await;
                (mt, items)
            }));
        }
    }

    let mut movies = Vec::new();
    let mut series = Vec::new();
    let mut seen = HashSet::new();
    for h in handles {
        let Ok((mtype, items)) = h.await else {
            continue;
        };
        for item in items {
            if !seen.insert(format!("{}:{}", item.media_type, item.id)) {
                continue;
            }
            if mtype == "series" {
                series.push(item);
            } else {
                movies.push(item);
            }
        }
    }
    let m_names: Vec<String> = movies.iter().map(|c| c.name.clone()).collect();
    let s_names: Vec<String> = series.iter().map(|c| c.name.clone()).collect();
    let (tr_m, tr_s) = tokio::join!(
        translate_lines_batch(client, &m_names, app_lang),
        translate_lines_batch(client, &s_names, app_lang)
    );
    for (card, new_n) in movies.iter_mut().zip(tr_m) {
        if !new_n.is_empty() {
            card.name = new_n;
        }
    }
    for (card, new_n) in series.iter_mut().zip(tr_s) {
        if !new_n.is_empty() {
            card.name = new_n;
        }
    }
    let mut out = HashMap::new();
    out.insert("movies".to_string(), movies);
    out.insert("series".to_string(), series);
    out
}

pub async fn discover_catalog(
    client: &reqwest::Client,
    auth: &AuthCloud,
    catalog_idx: usize,
    genre: Option<&str>,
    skip: usize,
    is_low_gpu: bool,
    app_lang: &str,
) -> Value {
    let mut cats = Vec::new();
    for addon in auth.addons() {
        if crate::stream_resolver::should_skip_addon_url(&addon.transport_url) {
            continue;
        }
        for cat in addon.manifest.catalogs {
            if cat.extra.iter().any(|e| e.is_required == Some(true)) {
                continue;
            }
            let genres = cat
                .extra
                .iter()
                .find(|e| e.name == "genre")
                .and_then(|e| e.options.clone())
                .unwrap_or_default();
            cats.push((
                addon.transport_url.clone(),
                cat.media_type.clone(),
                cat.id.clone(),
                translate_row_title_lang(
                    &addon.manifest.name,
                    cat.name.as_deref().unwrap_or(&cat.id),
                    &cat.media_type,
                    app_lang,
                ),
                genres,
            ));
        }
    }
    let cat_meta: Vec<Value> = cats
        .iter()
        .enumerate()
        .map(|(i, (_, mt, _, title, genres))| {
            let labels: Vec<String> = genres.iter().map(|g| genre_label(g, app_lang)).collect();
            serde_json::json!({
                "index": i,
                "title": title,
                "type": mt,
                "genres": genres,
                "genreLabels": labels,
            })
        })
        .collect();

    let mut items = if let Some((turl, mtype, cid, _, _)) = cats.get(catalog_idx) {
        let mut extra_parts = Vec::new();
        if let Some(g) = genre.filter(|s| {
            let t = s.trim();
            !t.is_empty() && !matches!(t, "Tất cả" | "All" | "전체" | "すべて" | "全部")
        }) {
            let enc: String = url::form_urlencoded::byte_serialize(g.as_bytes()).collect();
            extra_parts.push(format!("genre={enc}"));
        }
        if skip > 0 {
            extra_parts.push(format!("skip={skip}"));
        }
        let extra = if extra_parts.is_empty() {
            None
        } else {
            Some(extra_parts.join("&"))
        };
        fetch_catalog_json(
            client,
            turl,
            mtype,
            cid,
            extra.as_deref(),
            is_low_gpu,
            app_lang,
        )
        .await
    } else {
        Vec::new()
    };

    if !items.is_empty() {
        let names: Vec<String> = items.iter().map(|c| c.name.clone()).collect();
        let tr = translate_lines_batch(client, &names, app_lang).await;
        for (card, new_n) in items.iter_mut().zip(tr) {
            if !new_n.is_empty() {
                card.name = new_n;
            }
        }
    }

    serde_json::json!({
        "catalogs": cat_meta,
        "items": items,
    })
}

pub fn parse_trailer_yt_id(meta: &serde_json::Value) -> Option<String> {
    fn valid_yt_id(raw: &str) -> Option<String> {
        let t = raw.trim();
        if t.len() == 11
            && t.chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
        {
            return Some(t.to_string());
        }
        if let Some(rest) = t.split("v=").nth(1) {
            let id = rest.split('&').next().unwrap_or("").trim();
            if id.len() == 11 {
                return Some(id.to_string());
            }
        }
        if let Some(rest) = t.split("youtu.be/").nth(1) {
            let id = rest.split(['?', '&', '/']).next().unwrap_or("").trim();
            if id.len() == 11 {
                return Some(id.to_string());
            }
        }
        None
    }

    if let Some(arr) = meta.get("trailers").and_then(|v| v.as_array()) {
        for item in arr {
            let kind = item.get("type").and_then(|v| v.as_str()).unwrap_or("");
            if kind.eq_ignore_ascii_case("Trailer") {
                if let Some(src) = item.get("source").and_then(|v| v.as_str()) {
                    if let Some(id) = valid_yt_id(src) {
                        return Some(id);
                    }
                }
            }
        }
        for item in arr {
            if let Some(src) = item.get("source").and_then(|v| v.as_str()) {
                if let Some(id) = valid_yt_id(src) {
                    return Some(id);
                }
            }
        }
    }
    if let Some(arr) = meta.get("trailerStreams").and_then(|v| v.as_array()) {
        for item in arr {
            if let Some(src) = item.get("ytId").and_then(|v| v.as_str()) {
                if let Some(id) = valid_yt_id(src) {
                    return Some(id);
                }
            }
        }
    }
    meta.get("trailer")
        .and_then(|v| v.as_str())
        .and_then(valid_yt_id)
}

pub fn resolve_catalog_genre_param(
    cat: &crate::models::CatalogDescriptor,
    genres: &[String],
) -> Option<String> {
    let canonical_targets: Vec<String> = genres
        .iter()
        .map(|g| genre_label(g, "en").trim().to_lowercase())
        .filter(|g| !g.is_empty())
        .collect();
    if canonical_targets.is_empty() {
        return None;
    }

    if let Some(opts) = cat
        .extra
        .iter()
        .find(|e| e.name == "genre")
        .and_then(|e| e.options.as_ref())
    {
        for target in &canonical_targets {
            if let Some(matched) = opts
                .iter()
                .find(|opt| genre_label(opt, "en").trim().to_lowercase() == *target)
            {
                return Some(matched.clone());
            }
        }
    }

    genres
        .first()
        .map(|g| genre_label(g, "en"))
        .map(|g| g.trim().to_string())
        .filter(|g| !g.is_empty())
}

pub async fn load_similar(
    client: &reqwest::Client,
    auth: &AuthCloud,
    media_type: &str,
    genres: &[String],
    exclude_id: &str,
    is_low_gpu: bool,
    app_lang: &str,
) -> Vec<MetaCard> {
    let mut target_addons: Vec<(String, crate::models::CatalogDescriptor)> = Vec::new();
    for addon in auth.addons() {
        let lower = addon.transport_url.to_lowercase();
        let is_tmdb = lower.contains("tmdb");
        let is_cinemeta = lower.contains("cinemeta");
        if !is_tmdb && !is_cinemeta {
            continue;
        }
        for cat in &addon.manifest.catalogs {
            if cat.media_type == media_type {
                target_addons.push((addon.transport_url.clone(), cat.clone()));
                break;
            }
        }
    }
    if target_addons.is_empty() {
        target_addons.push((
            "https://v3-cinemeta.strem.io/manifest.json".to_string(),
            crate::models::CatalogDescriptor {
                media_type: media_type.to_string(),
                id: "top".to_string(),
                ..Default::default()
            },
        ));
    }

    let mut handles = Vec::new();
    for (turl, cat) in target_addons.into_iter().take(2) {
        let c = client.clone();
        let mt = media_type.to_string();
        let cid = cat.id.clone();
        let extra = resolve_catalog_genre_param(&cat, genres).map(|g| {
            let enc: String = url::form_urlencoded::byte_serialize(g.as_bytes()).collect();
            format!("genre={enc}")
        });
        let lang = app_lang.to_string();
        handles.push(tokio::spawn(async move {
            let mut items =
                fetch_catalog_json(&c, &turl, &mt, &cid, extra.as_deref(), is_low_gpu, &lang).await;
            if items.is_empty() && extra.is_some() {
                items = fetch_catalog_json(&c, &turl, &mt, &cid, None, is_low_gpu, &lang).await;
            }
            items
        }));
    }

    let target_genres: HashSet<String> = genres
        .iter()
        .map(|g| genre_label(g, "en").trim().to_lowercase())
        .filter(|g| !g.is_empty())
        .collect();
    let mut seen: HashSet<String> = HashSet::new();
    seen.insert(exclude_id.to_string());
    let mut scored: Vec<(usize, MetaCard)> = Vec::new();
    for h in handles {
        if let Ok(items) = h.await {
            for card in items {
                if card.poster.is_none() && card.background.is_none() {
                    continue;
                }
                if !seen.insert(card.id.clone()) {
                    continue;
                }
                let overlap = card
                    .genres
                    .iter()
                    .filter(|g| target_genres.contains(&genre_label(g, "en").trim().to_lowercase()))
                    .count();
                scored.push((overlap, card));
            }
        }
    }
    scored.sort_by_key(|a| std::cmp::Reverse(a.0));
    scored.into_iter().take(16).map(|(_, c)| c).collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::models::LibraryState;

    #[test]
    fn test_build_continue_watching_deduplicates_and_sorts_latest() {
        let items = vec![
            LibraryItem {
                id: "tt111".to_string(),
                name: "Phim Cũ".to_string(),
                media_type: "movie".to_string(),
                poster: None,
                year: Some("2024".to_string()),
                removed: false,
                temp: false,
                state: LibraryState {
                    last_watched: "2026-12-15T10:00:00.000Z".to_string(),
                    time_offset: 120_000,
                    duration: 3_600_000,
                    video_id: Some("tt111".to_string()),
                    ..Default::default()
                },
            },
            LibraryItem {
                id: "tt222".to_string(),
                name: "Phim Mới - New Film".to_string(),
                media_type: "series".to_string(),
                poster: None,
                year: Some("2026".to_string()),
                removed: false,
                temp: false,
                state: LibraryState {
                    last_watched: "2026-12-16T22:00:00.000Z".to_string(),
                    time_offset: 900_000,
                    duration: 1_800_000,
                    video_id: Some("tt222:1:4".to_string()),
                    ..Default::default()
                },
            },
            LibraryItem {
                id: "tt222".to_string(),
                name: "Phim Mới".to_string(),
                media_type: "series".to_string(),
                poster: None,
                year: None,
                removed: false,
                temp: false,
                state: LibraryState {
                    last_watched: "2026-12-16T20:00:00.000Z".to_string(),
                    time_offset: 300_000,
                    duration: 1_800_000,
                    video_id: Some("tt222:1:3".to_string()),
                    ..Default::default()
                },
            },
        ];

        let cw = build_continue_watching(&items, true, "vi");
        assert_eq!(cw.len(), 2);
        assert_eq!(cw[0].id, "tt222");
        assert_eq!(cw[0].name, "Phim Mới");
        assert_eq!(cw[0].episode_label.as_deref(), Some("Phần 1 · Tập 4"));
        assert!((cw[0].progress_ratio.unwrap_or(0.0) - 0.5).abs() < 0.01);
        assert_eq!(cw[1].id, "tt111");

        let cw_en = build_continue_watching(&items, true, "en");
        assert_eq!(cw_en[0].episode_label.as_deref(), Some("Season 1 · Ep 4"));
    }

    #[test]
    fn test_build_continue_watching_advances_series_at_90_percent_and_hides_finished_movie() {
        let items = vec![
            LibraryItem {
                id: "tt_movie_done".to_string(),
                name: "Phim Lẻ Đã Xong".to_string(),
                media_type: "movie".to_string(),
                poster: None,
                year: None,
                removed: false,
                temp: false,
                state: LibraryState {
                    last_watched: "2026-12-16T22:00:00.000Z".to_string(),
                    time_offset: 5_500_000,
                    duration: 6_000_000,
                    video_id: Some("tt_movie_done".to_string()),
                    ..Default::default()
                },
            },
            LibraryItem {
                id: "tt_series_done".to_string(),
                name: "Phim Bộ Tập 3 Xong".to_string(),
                media_type: "series".to_string(),
                poster: None,
                year: None,
                removed: false,
                temp: false,
                state: LibraryState {
                    last_watched: "2026-12-16T23:00:00.000Z".to_string(),
                    time_offset: 1_850_000,
                    duration: 2_000_000,
                    video_id: Some("tt_series_done:1:3".to_string()),
                    ..Default::default()
                },
            },
        ];

        let cw = build_continue_watching(&items, false, "vi");
        assert_eq!(cw.len(), 1);
        assert_eq!(cw[0].id, "tt_series_done");
        assert_eq!(cw[0].video_id.as_deref(), Some("tt_series_done:1:4"));
        assert_eq!(
            cw[0].episode_label.as_deref(),
            Some("Tiếp theo: Phần 1 · Tập 4")
        );
        assert_eq!(cw[0].time_offset_ms, Some(0));
    }

    #[test]
    fn test_parse_runtime_minutes_handles_hours_and_minutes() {
        assert_eq!(parse_runtime_minutes("2h6min"), Some(126));
        assert_eq!(parse_runtime_minutes("1h 45m"), Some(105));
        assert_eq!(parse_runtime_minutes("2h"), Some(120));
        assert_eq!(parse_runtime_minutes("52 min"), Some(52));
        assert_eq!(parse_rating(Some(&serde_json::json!("N/A"))), None);
        assert_eq!(parse_rating(Some(&serde_json::json!("0.0"))), None);
        assert_eq!(
            parse_rating(Some(&serde_json::json!("6.9"))),
            Some("6.9".to_string())
        );
    }

    #[test]
    fn test_parse_trailer_yt_id() {
        let m1 = serde_json::json!({
            "trailers": [
                { "source": "clip1234567", "type": "Clip" },
                { "source": "dQw4w9WgXcQ", "type": "Trailer" }
            ]
        });
        assert_eq!(parse_trailer_yt_id(&m1).as_deref(), Some("dQw4w9WgXcQ"));

        let m2 = serde_json::json!({
            "trailer": "https://www.youtube.com/watch?v=9bZkp7q19f0&feature=share"
        });
        assert_eq!(parse_trailer_yt_id(&m2).as_deref(), Some("9bZkp7q19f0"));

        let m3 = serde_json::json!({ "trailer": "invalid" });
        assert_eq!(parse_trailer_yt_id(&m3), None);
    }

    #[test]
    fn test_resolve_catalog_genre_param_matches_localized_and_english_options() {
        let tmdb_vi_cat = crate::models::CatalogDescriptor {
            media_type: "movie".to_string(),
            id: "tmdb.popular".to_string(),
            name: None,
            extra: vec![crate::models::CatalogExtra {
                name: "genre".to_string(),
                options: Some(vec![
                    "Phim Hành Động".to_string(),
                    "Phim Chính Kịch".to_string(),
                    "Phim Hình Sự".to_string(),
                ]),
                is_required: None,
            }],
        };
        let cinemeta_cat = crate::models::CatalogDescriptor {
            media_type: "movie".to_string(),
            id: "top".to_string(),
            name: None,
            extra: vec![crate::models::CatalogExtra {
                name: "genre".to_string(),
                options: Some(vec!["Action".to_string(), "Drama".to_string()]),
                is_required: None,
            }],
        };
        let vi_genres = vec!["Chính kịch".to_string(), "Hình sự".to_string()];
        assert_eq!(
            resolve_catalog_genre_param(&tmdb_vi_cat, &vi_genres).as_deref(),
            Some("Phim Chính Kịch")
        );
        assert_eq!(
            resolve_catalog_genre_param(&cinemeta_cat, &vi_genres).as_deref(),
            Some("Drama")
        );
    }

    #[test]
    fn test_continue_watching_handles_tmdb_four_part_video_ids() {
        let mut active_item = crate::models::LibraryItem {
            id: "tmdb:93405".to_string(),
            name: "Squid Game".to_string(),
            media_type: "series".to_string(),
            ..Default::default()
        };
        active_item.state.video_id = Some("tmdb:93405:1:2".to_string());
        active_item.state.time_offset = 1_200_000;
        active_item.state.duration = 3_600_000;

        let cards = build_continue_watching(&[active_item.clone()], false, "vi");
        assert_eq!(cards.len(), 1);
        assert_eq!(cards[0].episode_label.as_deref(), Some("Phần 1 · Tập 2"));
        assert_eq!(cards[0].video_id.as_deref(), Some("tmdb:93405:1:2"));

        active_item.state.time_offset = 3_400_000;
        let next_cards = build_continue_watching(&[active_item], false, "vi");
        assert_eq!(next_cards.len(), 1);
        assert_eq!(
            next_cards[0].episode_label.as_deref(),
            Some("Tiếp theo: Phần 1 · Tập 3")
        );
        assert_eq!(next_cards[0].video_id.as_deref(), Some("tmdb:93405:1:3"));

        let kitsu_item = crate::models::LibraryItem {
            id: "kitsu:12345".to_string(),
            name: "One Piece".to_string(),
            media_type: "series".to_string(),
            state: crate::models::LibraryState {
                last_watched: "2026-12-16T21:00:00.000Z".to_string(),
                time_offset: 600_000,
                duration: 1_400_000,
                video_id: Some("kitsu:12345:8".to_string()),
                ..Default::default()
            },
            ..Default::default()
        };
        let kitsu_cards = build_continue_watching(&[kitsu_item], false, "vi");
        assert_eq!(kitsu_cards.len(), 1);
        assert_eq!(kitsu_cards[0].episode_label, None);
    }

    #[test]
    fn test_select_search_targets_keeps_tmdb_and_kkphim_past_sixth_addon() {
        let no_search = |id: &str| AddonEntry {
            transport_url: format!("https://{id}.example/manifest.json"),
            manifest: crate::models::AddonManifest {
                id: id.to_string(),
                name: id.to_string(),
                ..Default::default()
            },
        };
        let with_search = |id: &str, cat_id: &str| AddonEntry {
            transport_url: format!("https://{id}.example/manifest.json"),
            manifest: crate::models::AddonManifest {
                id: id.to_string(),
                name: id.to_string(),
                catalogs: vec![crate::models::CatalogDescriptor {
                    media_type: "movie".to_string(),
                    id: cat_id.to_string(),
                    name: None,
                    extra: vec![crate::models::CatalogExtra {
                        name: "search".to_string(),
                        options: None,
                        is_required: None,
                    }],
                }],
                ..Default::default()
            },
        };
        let addons = vec![
            no_search("torrentio"),
            no_search("opensubtitles"),
            no_search("mediafusion"),
            no_search("comet"),
            no_search("peerflix"),
            no_search("jackett"),
            with_search("cinemeta", "top"),
            with_search("tmdb", "tmdb.top"),
            with_search("kkphim", "kkphim.movies"),
        ];
        let targets = select_search_targets(&addons, "vi");
        assert_eq!(targets.len(), 3);
        assert!(targets[0].0.contains("tmdb"));
        assert!(targets[1].0.contains("kkphim"));
        assert!(targets[2].0.contains("cinemeta"));
    }

    #[test]
    fn test_parse_meta_card_rejects_no_results_placeholder() {
        let fake = serde_json::json!({
            "id": "addon:no-results",
            "type": "series",
            "name": "No Content",
            "releaseInfo": "No Results",
            "description": "No results found for the selected filter. Please try another option."
        });
        assert!(parse_meta_card(&fake, false, false, "vi").is_none());

        let fake_vi = serde_json::json!({
            "id": "tt0000000",
            "type": "movie",
            "name": "Không có nội dung",
            "description": "Không tìm thấy nội dung cho bộ lọc đã chọn."
        });
        assert!(parse_meta_card(&fake_vi, false, false, "vi").is_none());

        let real = serde_json::json!({
            "id": "tt0816692",
            "type": "movie",
            "name": "Interstellar",
            "releaseInfo": "2014",
            "poster": "https://example.com/poster.jpg"
        });
        assert!(parse_meta_card(&real, false, false, "vi").is_some());
    }

    #[test]
    fn test_select_home_catalog_targets_round_robins_past_tmdb() {
        let mk_cat = |id: &str| crate::models::CatalogDescriptor {
            media_type: "movie".to_string(),
            id: id.to_string(),
            name: Some(id.to_string()),
            extra: Vec::new(),
        };
        let addons = vec![
            AddonEntry {
                transport_url: "https://tmdb.example/manifest.json".to_string(),
                manifest: crate::models::AddonManifest {
                    id: "tmdb-addon".to_string(),
                    name: "TMDB".to_string(),
                    catalogs: (0..12).map(|i| mk_cat(&format!("tmdb_{i}"))).collect(),
                    ..Default::default()
                },
            },
            AddonEntry {
                transport_url: "https://kdrama.example/manifest.json".to_string(),
                manifest: crate::models::AddonManifest {
                    id: "kdrama".to_string(),
                    name: "K-Drama".to_string(),
                    catalogs: vec![mk_cat("kd_1"), mk_cat("kd_2")],
                    ..Default::default()
                },
            },
            AddonEntry {
                transport_url: "http://127.0.0.1:11470/manifest.json".to_string(),
                manifest: crate::models::AddonManifest {
                    id: "local".to_string(),
                    name: "Local".to_string(),
                    catalogs: vec![mk_cat("local_1")],
                    ..Default::default()
                },
            },
        ];
        let picked = select_home_catalog_targets(&addons, 16, 3);
        assert!(picked.iter().any(|(a, _, _, _)| a.manifest.id == "kdrama"));
        assert!(!picked.iter().any(|(a, _, _, _)| a.manifest.id == "local"));
        assert_eq!(picked.len(), 14);
    }

    #[test]
    fn test_supports_meta_checks_resources_and_prefixes() {
        let stream_only = AddonEntry {
            transport_url: "https://stream.example/manifest.json".to_string(),
            manifest: crate::models::AddonManifest {
                id: "stream-only".to_string(),
                resources: vec![serde_json::json!("stream")],
                types: vec!["movie".to_string()],
                ..Default::default()
            },
        };
        assert!(!supports_meta(&stream_only, "movie", "tt12345"));

        let meta_tt = AddonEntry {
            transport_url: "https://meta.example/manifest.json".to_string(),
            manifest: crate::models::AddonManifest {
                id: "meta-tt".to_string(),
                resources: vec![serde_json::json!({
                    "name": "meta",
                    "types": ["movie", "series"],
                    "idPrefixes": ["tt"]
                })],
                ..Default::default()
            },
        };
        assert!(supports_meta(&meta_tt, "movie", "tt12345"));
        assert!(!supports_meta(&meta_tt, "movie", "tmdb:123"));
    }
}
