use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, OnceLock, RwLock};
use std::time::Duration;

use chrono::Utc;
use serde_json::{json, Value};

use crate::auth_cloud::{AuthCloud, ProgressUpdate};
use crate::catalog_home::{
    discover_catalog, load_detail, load_home, load_similar, refresh_home_user_sections,
    search_catalogs,
};
use crate::disk_cache::DiskCache;
use crate::doh_resolver::DohFallbackResolver;
use crate::hls_adblock::{clean_playlist, fetch_and_clean_hls_to_file};
use crate::i18n::norm_app_lang;
use crate::models::{
    LibraryItem, MetaDetail, ResumeState, RpcRequest, RpcResponse, StreamSubHint, StreamsResult,
};
use crate::skip_segments::fetch_skip_segments;
use crate::stream_resolver::{resolve_streams, StreamQuery};
use crate::subtitles::{fetch_subtitles, SubtitleQuery};
use crate::translator::{
    init_translation_cache, test_ai_translator, translate_live_cue,
    translate_live_cue_batch_with_ai, translate_subtitle_url_to_file, AiTranslatorConfig,
};

const STREAMS_CACHE_TTL_MS: i64 = 5 * 60 * 1000;
const STREAMS_CACHE_MAX_ENTRIES: usize = 40;

pub struct CoreRuntime {
    pub rt: tokio::runtime::Runtime,
    pub client: reqwest::Client,
    pub auth: AuthCloud,
    pub cache: DiskCache,
    pub streams_cache: RwLock<HashMap<String, (i64, StreamsResult)>>,
    pub data_dir: PathBuf,
    pub low_gpu: AtomicBool,
    pub lang: RwLock<String>,
}

pub static RUNTIME: OnceLock<CoreRuntime> = OnceLock::new();
#[cfg(feature = "android-remote-hub")]
static REMOTE_HUB: OnceLock<Arc<justin_remote_core::web_hub::HubContext>> = OnceLock::new();

pub fn init_runtime(data_dir: PathBuf, is_low_gpu: bool) -> Result<&'static CoreRuntime, String> {
    if let Some(rt) = RUNTIME.get() {
        rt.low_gpu.store(is_low_gpu, Ordering::Relaxed);
        return Ok(rt);
    }
    let tokio_rt = tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .worker_threads(4)
        .build()
        .map_err(|e| format!("tokio init failed: {e}"))?;

    let client = reqwest::Client::builder()
        .connect_timeout(Duration::from_secs(4))
        .timeout(Duration::from_secs(16))
        .dns_resolver(Arc::new(DohFallbackResolver::new()))
        .user_agent("Mozilla/5.0 (Linux; Android 11; Android TV) AppleWebKit/537.36 (KHTML, like Gecko) Stremio/1.6.12 Chrome/120.0.0.0 Safari/537.36")
        .build()
        .map_err(|e| format!("reqwest init failed: {e}"))?;

    let cache = DiskCache::new(&data_dir);
    init_translation_cache(&data_dir);
    let auth = AuthCloud::new(data_dir.clone(), client.clone());
    let core = CoreRuntime {
        rt: tokio_rt,
        client,
        auth,
        cache,
        streams_cache: RwLock::new(HashMap::new()),
        data_dir,
        low_gpu: AtomicBool::new(is_low_gpu),
        lang: RwLock::new("vi".to_string()),
    };
    let _ = RUNTIME.set(core);
    let core_ref = RUNTIME.get().expect("runtime initialized");
    Ok(core_ref)
}

fn refresh_detail_user_state(detail: &mut MetaDetail, auth: &AuthCloud) {
    let lib = auth.library_item(&detail.id);
    detail.in_library = auth.is_in_library(&detail.id);
    for ep in &mut detail.episodes {
        let is_cur = lib
            .as_ref()
            .and_then(|l| l.state.video_id.as_deref())
            .is_some_and(|lv| lv == ep.id);
        ep.progress_ratio = if is_cur {
            let l = lib.as_ref().expect("checked");
            if l.state.duration > 0 {
                (l.state.time_offset as f64 / l.state.duration as f64).clamp(0.0, 1.0)
            } else {
                0.0
            }
        } else {
            0.0
        };
        ep.watched = ep.progress_ratio >= 0.9;
    }
    detail.resume = lib.and_then(|l| {
        if l.state.time_offset > 0 {
            Some(ResumeState {
                video_id: l.state.video_id.unwrap_or_else(|| detail.id.clone()),
                time_offset: l.state.time_offset,
                duration: l.state.duration,
            })
        } else {
            None
        }
    });
}

pub fn ok_json<T: serde::Serialize>(data: T) -> String {
    serde_json::to_string(&RpcResponse::success(data))
        .unwrap_or_else(|e| err_json("SERIALIZE_ERROR", &e.to_string()))
}

pub fn err_json(code: &str, message: &str) -> String {
    serde_json::to_string(&RpcResponse::<Value>::err(code, message)).unwrap_or_else(|_| {
        r#"{"ok":false,"error":{"code":"FATAL","message":"json error"}}"#.to_string()
    })
}

fn clear_stream_caches(core: &CoreRuntime) {
    if let Ok(mut guard) = core.streams_cache.write() {
        guard.clear();
    }
    crate::stream_resolver::clear_addon_cooldowns();
}

pub fn dispatch_json(core: &CoreRuntime, request_json: &str) -> String {
    let req: RpcRequest = match serde_json::from_str(request_json) {
        Ok(r) => r,
        Err(e) => return err_json("BAD_REQUEST", &format!("JSON không hợp lệ: {e}")),
    };
    let is_low_gpu = core.low_gpu.load(Ordering::Relaxed);
    let app_lang = core
        .lang
        .read()
        .map(|g| g.clone())
        .unwrap_or_else(|_| "vi".to_string());
    let p = &req.payload;

    match req.cmd.as_str() {
        "set_language" => {
            let raw = p.get("lang").and_then(|v| v.as_str()).unwrap_or("vi");
            let norm = norm_app_lang(raw);
            if let Ok(mut guard) = core.lang.write() {
                *guard = norm.to_string();
            }
            ok_json(json!({ "lang": norm }))
        }
        "auth_status" => ok_json(core.auth.status()),
        "auth_login" => {
            let email = p.get("email").and_then(|v| v.as_str()).unwrap_or("");
            let password = p.get("password").and_then(|v| v.as_str()).unwrap_or("");
            match core.rt.block_on(core.auth.login(email, password)) {
                Ok(st) => {
                    core.cache.invalidate_all();
                    clear_stream_caches(core);
                    ok_json(st)
                }
                Err(msg) => err_json("AUTH_FAILED", &msg),
            }
        }
        "auth_logout" => {
            core.cache.invalidate_all();
            clear_stream_caches(core);
            ok_json(core.auth.logout())
        }
        "addons_refresh" => match core.rt.block_on(core.auth.refresh_addons()) {
            Ok(addons) => {
                core.cache.invalidate_all();
                clear_stream_caches(core);
                ok_json(json!({ "count": addons.len() }))
            }
            Err(msg) => err_json("ADDONS_ERROR", &msg),
        },
        "addons_list" => ok_json(json!({ "addons": core.auth.addon_summaries() })),
        "addons_install" => {
            let url = p.get("manifestUrl").and_then(|v| v.as_str()).unwrap_or("");
            match core.rt.block_on(core.auth.install_addon(url)) {
                Ok(addons) => {
                    core.cache.invalidate_all();
                    clear_stream_caches(core);
                    ok_json(json!({ "addons": addons }))
                }
                Err(msg) => err_json("ADDON_INSTALL_ERROR", &msg),
            }
        }
        "addons_remove" => {
            let url = p.get("transportUrl").and_then(|v| v.as_str()).unwrap_or("");
            match core.rt.block_on(core.auth.remove_addon(url)) {
                Ok(addons) => {
                    core.cache.invalidate_all();
                    clear_stream_caches(core);
                    ok_json(json!({ "addons": addons }))
                }
                Err(msg) => err_json("ADDON_REMOVE_ERROR", &msg),
            }
        }
        "library_toggle" => {
            let item_id = p.get("itemId").and_then(|v| v.as_str()).unwrap_or("");
            let media_type = p.get("type").and_then(|v| v.as_str()).unwrap_or("movie");
            let name = p.get("name").and_then(|v| v.as_str()).unwrap_or("");
            let poster = p.get("poster").and_then(|v| v.as_str()).unwrap_or("");
            let year = p.get("year").and_then(|v| v.as_str()).unwrap_or("");
            if item_id.is_empty() {
                return err_json("BAD_REQUEST", "Thiếu itemId");
            }
            match core.rt.block_on(
                core.auth
                    .toggle_library(item_id, media_type, name, poster, year),
            ) {
                Ok(in_lib) => ok_json(json!({ "inLibrary": in_lib })),
                Err(msg) => err_json("LIBRARY_ERROR", &msg),
            }
        }
        "library_dismiss_continue" => {
            let item_id = p.get("itemId").and_then(|v| v.as_str()).unwrap_or("");
            if item_id.is_empty() {
                return err_json("BAD_REQUEST", "Thiếu itemId");
            }
            match core
                .rt
                .block_on(core.auth.dismiss_continue_watching(item_id))
            {
                Ok(ok) => ok_json(json!({ "dismissed": ok })),
                Err(msg) => err_json("LIBRARY_ERROR", &msg),
            }
        }
        "library_mark_watched" => {
            let item_id = p.get("itemId").and_then(|v| v.as_str()).unwrap_or("");
            let media_type = p.get("type").and_then(|v| v.as_str()).unwrap_or("movie");
            let name = p.get("name").and_then(|v| v.as_str()).unwrap_or("");
            if item_id.is_empty() {
                return err_json("BAD_REQUEST", "Thiếu itemId");
            }
            match core
                .rt
                .block_on(core.auth.mark_watched(item_id, media_type, name))
            {
                Ok(ok) => ok_json(json!({ "watched": ok })),
                Err(msg) => err_json("LIBRARY_ERROR", &msg),
            }
        }
        "similar_load" => {
            let media_type = p.get("type").and_then(|v| v.as_str()).unwrap_or("movie");
            let exclude_id = p.get("excludeId").and_then(|v| v.as_str()).unwrap_or("");
            let genres: Vec<String> = p
                .get("genres")
                .and_then(|v| v.as_array())
                .map(|arr| {
                    arr.iter()
                        .filter_map(|x| x.as_str().map(String::from))
                        .collect()
                })
                .unwrap_or_default();
            let items = core.rt.block_on(load_similar(
                &core.client,
                &core.auth,
                media_type,
                &genres,
                exclude_id,
                is_low_gpu,
                &app_lang,
            ));
            ok_json(json!({ "items": items }))
        }
        "app_bootstrap" => {
            let effective_lang = if let Some(raw) = p.get("lang").and_then(|v| v.as_str()) {
                let norm = norm_app_lang(raw);
                if let Ok(mut guard) = core.lang.write() {
                    *guard = norm.to_string();
                }
                norm.to_string()
            } else {
                app_lang.clone()
            };
            let auth = core.auth.status();
            let addons = core.auth.addon_summaries();
            match core.cache.get_home(&effective_lang) {
                Some(mut c) => {
                    refresh_home_user_sections(
                        &mut c.data,
                        &core.auth,
                        is_low_gpu,
                        &effective_lang,
                    );
                    ok_json(json!({
                        "lang": effective_lang,
                        "auth": auth,
                        "addons": addons,
                        "cached": true,
                        "stale": c.stale,
                        "home": c.data,
                    }))
                }
                None => ok_json(json!({
                    "lang": effective_lang,
                    "auth": auth,
                    "addons": addons,
                    "cached": false,
                    "stale": false,
                    "home": Value::Null,
                })),
            }
        }
        "home_cached" => match core.cache.get_home(&app_lang) {
            Some(mut c) => {
                refresh_home_user_sections(&mut c.data, &core.auth, is_low_gpu, &app_lang);
                ok_json(json!({ "cached": true, "stale": c.stale, "home": c.data }))
            }
            None => ok_json(json!({ "cached": false })),
        },
        "home_load" => {
            if core.auth.addons_need_refresh(5 * 60 * 1000) {
                if let Ok(Ok(_)) = core.rt.block_on(tokio::time::timeout(
                    Duration::from_secs(4),
                    core.auth.refresh_addons(),
                )) {
                    clear_stream_caches(core);
                }
            }
            let home = core
                .rt
                .block_on(load_home(&core.client, &core.auth, is_low_gpu, &app_lang));
            core.cache.put_home(&app_lang, &home);
            ok_json(home)
        }
        "detail_load" => {
            let media_type = p.get("type").and_then(|v| v.as_str()).unwrap_or("movie");
            let id = p.get("id").and_then(|v| v.as_str()).unwrap_or("");
            let force = p.get("force").and_then(|v| v.as_bool()).unwrap_or(false);
            if id.is_empty() {
                return err_json("BAD_REQUEST", "Thiếu id phim");
            }
            if !force {
                if let Some(mut cached) = core.cache.get_detail(id, &app_lang) {
                    refresh_detail_user_state(&mut cached, &core.auth);
                    return ok_json(cached);
                }
            }
            match core.rt.block_on(load_detail(
                &core.client,
                &core.auth,
                media_type,
                id,
                is_low_gpu,
                &app_lang,
            )) {
                Ok(detail) => {
                    core.cache.put_detail(id, &app_lang, &detail);
                    ok_json(detail)
                }
                Err(msg) => err_json("DETAIL_ERROR", &msg),
            }
        }
        "detail_prefetch" => {
            let media_type = p.get("type").and_then(|v| v.as_str()).unwrap_or("movie");
            let id = p.get("id").and_then(|v| v.as_str()).unwrap_or("");
            if id.is_empty() || !core.cache.try_begin_prefetch(id, &app_lang) {
                return ok_json(json!({ "prefetched": false }));
            }
            let fetched = core.rt.block_on(tokio::time::timeout(
                Duration::from_secs(4),
                load_detail(
                    &core.client,
                    &core.auth,
                    media_type,
                    id,
                    is_low_gpu,
                    &app_lang,
                ),
            ));
            let ok = match fetched {
                Ok(Ok(detail)) => {
                    core.cache.put_detail(id, &app_lang, &detail);
                    true
                }
                _ => false,
            };
            core.cache.end_prefetch(id, &app_lang);
            ok_json(json!({ "prefetched": ok }))
        }
        "skip_segments_load" => {
            let video_id = p.get("videoId").and_then(|v| v.as_str()).unwrap_or("");
            let imdb_id = p.get("imdbId").and_then(|v| v.as_str());
            let segs = core
                .rt
                .block_on(fetch_skip_segments(&core.client, video_id, imdb_id));
            ok_json(json!({ "skips": segs }))
        }
        "streams_load" => {
            let media_type = p.get("type").and_then(|v| v.as_str()).unwrap_or("movie");
            let id = p.get("id").and_then(|v| v.as_str()).unwrap_or("");
            let video_id = p.get("videoId").and_then(|v| v.as_str()).unwrap_or(id);
            let title_hint = p.get("title").and_then(|v| v.as_str()).unwrap_or("");
            let tmdb_id = p.get("tmdbId").and_then(|v| v.as_str());
            let imdb_id = p.get("imdbId").and_then(|v| v.as_str());
            let pref = p.get("preferredGroup").and_then(|v| v.as_str());
            let force_refresh = p
                .get("forceRefresh")
                .and_then(|v| v.as_bool())
                .unwrap_or(false);
            if force_refresh {
                crate::stream_resolver::clear_addon_cooldowns();
            }

            let cache_key = format!("{media_type}|{id}|{video_id}|{app_lang}");
            let now_ms = Utc::now().timestamp_millis();
            if !force_refresh {
                let hit = core.streams_cache.read().ok().and_then(|guard| {
                    let (saved_at, cached) = guard.get(&cache_key)?;
                    if (0..=STREAMS_CACHE_TTL_MS).contains(&(now_ms - *saved_at))
                        && !cached.streams.is_empty()
                    {
                        Some(cached.clone())
                    } else {
                        None
                    }
                });
                if let Some(mut res) = hit {
                    if let Some(pf) = pref.filter(|s| !s.is_empty()) {
                        for st in &mut res.streams {
                            if st.binge_group.as_deref() == Some(pf)
                                || st.provider.eq_ignore_ascii_case(pf)
                            {
                                st.score += 10_000;
                            }
                        }
                        res.streams.sort_by_key(|a| std::cmp::Reverse(a.score));
                        res.quick_pick = res.streams.first().cloned();
                    }
                    return ok_json(res);
                }
            }

            let addons = core.auth.addons();
            let q = StreamQuery {
                media_type,
                meta_id: id,
                video_id,
                title_hint,
                tmdb_id,
                imdb_id,
                preferred_group: pref,
                is_low_gpu,
                app_lang: &app_lang,
            };
            let res = core.rt.block_on(resolve_streams(&core.client, &addons, &q));
            if !res.streams.is_empty() {
                if let Ok(mut guard) = core.streams_cache.write() {
                    if guard.len() >= STREAMS_CACHE_MAX_ENTRIES && !guard.contains_key(&cache_key) {
                        if let Some(oldest_key) = guard
                            .iter()
                            .min_by_key(|(_, (ts, _))| *ts)
                            .map(|(k, _)| k.clone())
                        {
                            guard.remove(&oldest_key);
                        }
                    }
                    guard.insert(cache_key, (now_ms, res.clone()));
                }
            }
            ok_json(res)
        }
        "hls_clean" => {
            let raw = p.get("playlist").and_then(|v| v.as_str()).unwrap_or("");
            let url = p.get("url").and_then(|v| v.as_str()).unwrap_or("");
            ok_json(clean_playlist(raw, url))
        }
        "hls_prepare_clean" => {
            let url = p.get("url").and_then(|v| v.as_str()).unwrap_or("");
            if url.trim().is_empty() {
                return err_json("BAD_REQUEST", "Thiếu url HLS");
            }
            let mut headers: HashMap<String, String> = HashMap::new();
            if let Some(obj) = p.get("headers").and_then(|v| v.as_object()) {
                for (k, v) in obj {
                    if let Some(s) = v.as_str() {
                        headers.insert(k.clone(), s.to_string());
                    }
                }
            }
            let cache_root = core.data_dir.join("cache");
            match core.rt.block_on(fetch_and_clean_hls_to_file(
                &core.client,
                url,
                &headers,
                &cache_root,
            )) {
                Ok(res) => ok_json(res),
                Err(msg) => err_json("HLS_CLEAN_ERROR", &msg),
            }
        }
        "subtitles_load" => {
            let media_type = p.get("type").and_then(|v| v.as_str()).unwrap_or("movie");
            let video_id = p.get("videoId").and_then(|v| v.as_str()).unwrap_or("");
            let imdb_id = p.get("imdbId").and_then(|v| v.as_str());
            let filename = p.get("filename").and_then(|v| v.as_str());
            let video_size = p.get("videoSize").and_then(|v| v.as_u64());
            let video_hash = p.get("videoHash").and_then(|v| v.as_str());
            let preferred_sub_lang = p
                .get("preferredSubLang")
                .and_then(|v| v.as_str())
                .unwrap_or(&app_lang);
            let suppress_auto_start = p
                .get("suppressAutoSub")
                .and_then(|v| v.as_bool())
                .unwrap_or(false);
            let stream_subs: Vec<StreamSubHint> = p
                .get("streamSubs")
                .and_then(|v| serde_json::from_value(v.clone()).ok())
                .unwrap_or_default();
            let addons = core.auth.addons();
            let q = SubtitleQuery {
                media_type,
                video_id,
                imdb_id,
                filename,
                video_size,
                video_hash,
                stream_subs: &stream_subs,
                preferred_sub_lang,
                app_lang: &app_lang,
                suppress_auto_start,
            };
            let subs = core.rt.block_on(fetch_subtitles(&core.client, &addons, &q));
            ok_json(json!({ "subtitles": subs }))
        }
        "sub_auto_sync" => {
            let mut req: crate::subsync::SubAutoSyncRequest =
                match serde_json::from_value(p.clone()) {
                    Ok(r) => r,
                    Err(e) => {
                        return err_json("BAD_REQUEST", &format!("sub_auto_sync payload lỗi: {e}"))
                    }
                };
            if req.current_url.trim().is_empty() {
                return err_json("BAD_REQUEST", "Thiếu currentUrl");
            }
            if req.candidates.is_empty() && req.reference_cues.is_empty() {
                let vid = p.get("videoId").and_then(|v| v.as_str()).unwrap_or("");
                if !vid.trim().is_empty() {
                    let media_type = p.get("type").and_then(|v| v.as_str()).unwrap_or("movie");
                    let imdb_id = p.get("imdbId").and_then(|v| v.as_str());
                    let addons = core.auth.addons();
                    let sq = SubtitleQuery {
                        media_type,
                        video_id: vid,
                        imdb_id,
                        filename: req.filename.as_deref(),
                        video_size: None,
                        video_hash: None,
                        stream_subs: &[],
                        preferred_sub_lang: "eng",
                        app_lang: &app_lang,
                        suppress_auto_start: true,
                    };
                    let fetched = core
                        .rt
                        .block_on(fetch_subtitles(&core.client, &addons, &sq));
                    req.candidates = fetched
                        .into_iter()
                        .map(|s| crate::subsync::SyncCandidate {
                            url: s.url,
                            lang: s.lang,
                            source: s.source,
                            is_hash_match: s.is_hash_match,
                            release_hint: s.release_hint,
                            label: Some(s.label),
                        })
                        .collect();
                }
            }
            let res = core
                .rt
                .block_on(crate::subsync::auto_sync_subtitle(&core.client, req));
            ok_json(res)
        }
        "translate_cue" => {
            let text = p.get("text").and_then(|v| v.as_str()).unwrap_or("");
            let target_lang = p
                .get("targetLang")
                .and_then(|v| v.as_str())
                .unwrap_or(&app_lang);
            let (translated, changed) =
                core.rt
                    .block_on(translate_live_cue(&core.client, text, target_lang));
            ok_json(json!({ "translated": translated, "changed": changed }))
        }
        "translate_cue_batch" => {
            let texts: Vec<String> = p
                .get("texts")
                .and_then(|v| v.as_array())
                .map(|arr| {
                    arr.iter()
                        .filter_map(|item| item.as_str().map(str::to_string))
                        .collect()
                })
                .unwrap_or_default();
            let target_lang = p
                .get("targetLang")
                .and_then(|v| v.as_str())
                .unwrap_or(&app_lang);
            let ai_cfg = AiTranslatorConfig {
                provider: p
                    .get("aiProvider")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string(),
                api_key: p
                    .get("aiApiKey")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string(),
                model: p
                    .get("aiModel")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string(),
                base_url: p
                    .get("aiBaseUrl")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string(),
                media_title: p
                    .get("mediaTitle")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string(),
                media_type: p
                    .get("mediaType")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string(),
                style_hint: p
                    .get("styleHint")
                    .and_then(|v| v.as_str())
                    .unwrap_or("natural")
                    .to_string(),
            };
            let results = core.rt.block_on(translate_live_cue_batch_with_ai(
                &core.client,
                &texts,
                target_lang,
                Some(&ai_cfg),
            ));
            let items: Vec<Value> = results
                .into_iter()
                .map(
                    |(translated, changed)| json!({ "translated": translated, "changed": changed }),
                )
                .collect();
            ok_json(json!({ "items": items }))
        }
        "sub_translate" => {
            let url = p.get("url").and_then(|v| v.as_str()).unwrap_or("");
            let target_lang = p
                .get("targetLang")
                .and_then(|v| v.as_str())
                .unwrap_or(&app_lang);
            let out_path = p.get("outPath").and_then(|v| v.as_str()).unwrap_or("");
            if url.trim().is_empty() || out_path.trim().is_empty() {
                return err_json("BAD_REQUEST", "Thiếu url hoặc outPath");
            }
            let ai_cfg = AiTranslatorConfig {
                provider: p
                    .get("aiProvider")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string(),
                api_key: p
                    .get("aiApiKey")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string(),
                model: p
                    .get("aiModel")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string(),
                base_url: p
                    .get("aiBaseUrl")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string(),
                media_title: p
                    .get("mediaTitle")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string(),
                media_type: p
                    .get("mediaType")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string(),
                style_hint: p
                    .get("styleHint")
                    .and_then(|v| v.as_str())
                    .unwrap_or("natural")
                    .to_string(),
            };
            match core.rt.block_on(translate_subtitle_url_to_file(
                &core.client,
                url,
                target_lang,
                std::path::Path::new(out_path),
                Some(&ai_cfg),
            )) {
                Ok((path, engine)) => ok_json(json!({ "path": path, "engine": engine })),
                Err(msg) => err_json("SUB_TRANSLATE_ERROR", &msg),
            }
        }
        "ai_sub_test" => {
            let target_lang = p.get("targetLang").and_then(|v| v.as_str()).unwrap_or("vi");
            let ai_cfg = AiTranslatorConfig {
                provider: p
                    .get("aiProvider")
                    .and_then(|v| v.as_str())
                    .unwrap_or("gemini")
                    .to_string(),
                api_key: p
                    .get("aiApiKey")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string(),
                model: p
                    .get("aiModel")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string(),
                base_url: p
                    .get("aiBaseUrl")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string(),
                media_title: "Test Dialogue".to_string(),
                media_type: "movie".to_string(),
                style_hint: p
                    .get("styleHint")
                    .and_then(|v| v.as_str())
                    .unwrap_or("natural")
                    .to_string(),
            };
            match core
                .rt
                .block_on(test_ai_translator(&core.client, &ai_cfg, target_lang))
            {
                Ok((provider, model, sample)) => ok_json(json!({
                    "ok": true,
                    "provider": provider,
                    "model": model,
                    "sample": sample
                })),
                Err(err) => ok_json(json!({
                    "ok": false,
                    "error": err
                })),
            }
        }
        "search_query" => {
            let query = p.get("query").and_then(|v| v.as_str()).unwrap_or("");
            if query.trim().is_empty() {
                return ok_json(json!({ "movies": [], "series": [] }));
            }
            let res = core.rt.block_on(search_catalogs(
                &core.client,
                &core.auth,
                query,
                is_low_gpu,
                &app_lang,
            ));
            ok_json(res)
        }
        "discover_load" => {
            let idx = p.get("catalogIdx").and_then(|v| v.as_u64()).unwrap_or(0) as usize;
            let genre = p.get("genre").and_then(|v| v.as_str());
            let skip = p.get("skip").and_then(|v| v.as_u64()).unwrap_or(0) as usize;
            let res = core.rt.block_on(discover_catalog(
                &core.client,
                &core.auth,
                idx,
                genre,
                skip,
                is_low_gpu,
                &app_lang,
            ));
            ok_json(res)
        }
        "library_load" => {
            let _ = core.rt.block_on(core.auth.pull_library());
            let filter_type = p.get("type").and_then(|v| v.as_str()).unwrap_or("");
            let mut items: Vec<LibraryItem> = core
                .auth
                .library_snapshot()
                .into_iter()
                .filter(|it| {
                    !it.removed && (filter_type.is_empty() || it.media_type == filter_type)
                })
                .collect();
            items.sort_by(|a, b| b.state.last_watched.cmp(&a.state.last_watched));
            ok_json(json!({ "items": items }))
        }
        "library_save_progress" => {
            let item_id = p.get("itemId").and_then(|v| v.as_str()).unwrap_or("");
            let media_type = p.get("type").and_then(|v| v.as_str()).unwrap_or("movie");
            let name = p.get("name").and_then(|v| v.as_str()).unwrap_or("");
            let poster = p.get("poster").and_then(|v| v.as_str()).unwrap_or("");
            let video_id = p.get("videoId").and_then(|v| v.as_str()).unwrap_or("");
            let time_offset = p.get("timeOffset").and_then(|v| v.as_i64()).unwrap_or(0);
            let duration = p.get("duration").and_then(|v| v.as_i64()).unwrap_or(0);
            let ended = p.get("ended").and_then(|v| v.as_bool()).unwrap_or(false);
            if item_id.is_empty() {
                return err_json("BAD_REQUEST", "Thiếu itemId");
            }
            let upd = ProgressUpdate {
                item_id,
                media_type,
                name,
                poster,
                video_id,
                time_offset,
                duration,
                ended,
            };
            match core.rt.block_on(core.auth.save_progress(upd)) {
                Ok(synced) => ok_json(json!({ "synced": synced, "timeOffset": time_offset })),
                Err(msg) => {
                    ok_json(json!({ "synced": false, "timeOffset": time_offset, "warning": msg }))
                }
            }
        }
        #[cfg(feature = "android-remote-hub")]
        "remote_hub_start" => {
            let port = p.get("port").and_then(|v| v.as_u64()).unwrap_or(8787) as u16;
            let hub = if let Some(existing) = REMOTE_HUB.get() {
                existing.clone()
            } else {
                let remote_dir = core.data_dir.join("remote");
                match justin_remote_core::web_hub::HubContext::init(&remote_dir, port, true) {
                    Ok(ctx) => {
                        let arc = Arc::new(ctx);
                        if REMOTE_HUB.set(arc.clone()).is_ok() {
                            let srv = arc.clone();
                            core.rt.spawn(async move {
                                let _ = justin_remote_core::web_hub::serve(srv).await;
                            });
                        }
                        REMOTE_HUB.get().cloned().unwrap_or(arc)
                    }
                    Err(e) => return err_json("REMOTE_HUB_ERR", &e.to_string()),
                }
            };
            let url = hub.hub_url();
            let qr = justin_remote_core::web_hub::qr_matrix(&url);
            ok_json(json!({ "running": true, "port": hub.port, "url": url, "qrMatrix": qr }))
        }
        #[cfg(not(feature = "android-remote-hub"))]
        "remote_hub_start" | "remote_hub_info" => {
            err_json("UNSUPPORTED", "Remote hub không hỗ trợ trên nền tảng này")
        }
        #[cfg(feature = "android-remote-hub")]
        "remote_hub_info" => {
            if let Some(hub) = REMOTE_HUB.get() {
                let url = hub.hub_url();
                let qr = justin_remote_core::web_hub::qr_matrix(&url);
                ok_json(json!({ "running": true, "port": hub.port, "url": url, "qrMatrix": qr }))
            } else {
                ok_json(json!({ "running": false, "port": 8787, "url": "", "qrMatrix": [] }))
            }
        }
        #[cfg(feature = "ios-torrent")]
        "torrent_start" => {
            let magnet = p.get("magnet").and_then(|v| v.as_str());
            let info_hash = p.get("infoHash").and_then(|v| v.as_str()).unwrap_or("");
            let file_idx = p.get("fileIdx").and_then(|v| v.as_i64()).and_then(|i| {
                if i >= 0 {
                    Some(i as usize)
                } else {
                    None
                }
            });
            let trackers: Vec<String> = p
                .get("trackers")
                .and_then(|v| v.as_array())
                .map(|arr| {
                    arr.iter()
                        .filter_map(|x| x.as_str().map(String::from))
                        .collect()
                })
                .unwrap_or_default();
            match core.rt.block_on(crate::torrent_engine::start_torrent(
                &core.client,
                &core.data_dir,
                magnet,
                info_hash,
                file_idx,
                &trackers,
            )) {
                Ok(res) => ok_json(res),
                Err(msg) => err_json("TORRENT_ERROR", &msg),
            }
        }
        #[cfg(feature = "ios-torrent")]
        "torrent_warmup" => {
            let dir = core.data_dir.clone();
            core.rt.spawn(async move {
                crate::torrent_engine::warm_up(&dir).await;
            });
            ok_json(json!({ "warming": true }))
        }
        #[cfg(feature = "ios-torrent")]
        "torrent_stats" => ok_json(core.rt.block_on(crate::torrent_engine::get_stats())),
        #[cfg(feature = "ios-torrent")]
        "torrent_stop" => {
            core.rt.block_on(crate::torrent_engine::stop_torrent());
            ok_json(json!({ "stopped": true }))
        }
        #[cfg(feature = "ios-torrent")]
        "torrent_download_start" => {
            let download_id = p.get("downloadId").and_then(|v| v.as_str()).unwrap_or("");
            if download_id.is_empty() {
                return err_json("BAD_REQUEST", "Thiếu downloadId");
            }
            let magnet = p.get("magnet").and_then(|v| v.as_str());
            let info_hash = p.get("infoHash").and_then(|v| v.as_str()).unwrap_or("");
            let file_idx = p.get("fileIdx").and_then(|v| v.as_i64()).and_then(|i| {
                if i >= 0 {
                    Some(i as usize)
                } else {
                    None
                }
            });
            let trackers: Vec<String> = p
                .get("trackers")
                .and_then(|v| v.as_array())
                .map(|arr| {
                    arr.iter()
                        .filter_map(|x| x.as_str().map(String::from))
                        .collect()
                })
                .unwrap_or_default();
            match core.rt.block_on(crate::torrent_engine::start_download(
                &core.client,
                &core.data_dir,
                download_id,
                magnet,
                info_hash,
                file_idx,
                &trackers,
            )) {
                Ok(res) => ok_json(res),
                Err(msg) => err_json("TORRENT_DOWNLOAD_ERROR", &msg),
            }
        }
        #[cfg(feature = "ios-torrent")]
        "torrent_download_stats" => {
            let download_id = p.get("downloadId").and_then(|v| v.as_str()).unwrap_or("");
            ok_json(
                core.rt
                    .block_on(crate::torrent_engine::get_download_stats(download_id)),
            )
        }
        #[cfg(feature = "ios-torrent")]
        "torrent_download_cancel" => {
            let download_id = p.get("downloadId").and_then(|v| v.as_str()).unwrap_or("");
            let delete_files = p
                .get("deleteFiles")
                .and_then(|v| v.as_bool())
                .unwrap_or(true);
            core.rt.block_on(crate::torrent_engine::cancel_download(
                download_id,
                delete_files,
            ));
            ok_json(json!({ "cancelled": true }))
        }
        #[cfg(not(feature = "ios-torrent"))]
        "torrent_start"
        | "torrent_warmup"
        | "torrent_stats"
        | "torrent_stop"
        | "torrent_download_start"
        | "torrent_download_stats"
        | "torrent_download_cancel" => {
            err_json("UNSUPPORTED", "Torrent engine tích hợp chỉ bật cho iOS")
        }
        other => err_json("UNKNOWN_CMD", &format!("Lệnh không hỗ trợ: {other}")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_dispatch_json_handles_invalid_and_unknown_cmds() {
        let tmp = std::env::temp_dir().join("justin_core_test_rt");
        let core = init_runtime(tmp, true).expect("init test runtime");
        let bad = dispatch_json(core, "{not-json");
        assert!(bad.contains("BAD_REQUEST"));

        let unk = dispatch_json(core, r#"{"cmd":"nonexistent","payload":{}}"#);
        assert!(unk.contains("UNKNOWN_CMD"));

        let status = dispatch_json(core, r#"{"cmd":"auth_status","payload":{}}"#);
        assert!(status.contains(r#""ok":true"#));

        let cached = dispatch_json(core, r#"{"cmd":"home_cached","payload":{}}"#);
        assert!(cached.contains(r#""ok":true"#));

        let skips = dispatch_json(
            core,
            r#"{"cmd":"skip_segments_load","payload":{"videoId":"tt1234567"}}"#,
        );
        assert!(skips.contains(r#""skips":[]"#));

        let cue = dispatch_json(
            core,
            r#"{"cmd":"translate_cue","payload":{"text":"Xin chào các bạn","targetLang":"vi"}}"#,
        );
        assert!(cue.contains(r#""changed":false"#));
    }

    #[test]
    fn test_home_cache_survives_progress_and_library_mutations_under_10ms() {
        use crate::models::{HomeData, MetaCard};
        use std::time::Instant;

        let tmp = std::env::temp_dir().join("justin_core_test_home_survive");
        let _ = std::fs::remove_dir_all(&tmp);
        let rt = tokio::runtime::Builder::new_multi_thread()
            .enable_all()
            .worker_threads(2)
            .build()
            .expect("rt");
        let client = reqwest::Client::new();
        let cache = DiskCache::new(&tmp);
        let auth = AuthCloud::new(tmp.clone(), client.clone());
        let core = CoreRuntime {
            rt,
            client,
            auth,
            cache,
            streams_cache: RwLock::new(HashMap::new()),
            data_dir: tmp.clone(),
            low_gpu: AtomicBool::new(false),
            lang: RwLock::new("vi".to_string()),
        };

        let seed = HomeData {
            spotlight: vec![MetaCard {
                id: "tt0133093".to_string(),
                media_type: "movie".to_string(),
                name: "Ma Trận".to_string(),
                ..Default::default()
            }],
            ..Default::default()
        };
        core.cache.put_home("vi", &seed);

        let _ = dispatch_json(
            &core,
            r#"{"cmd":"library_save_progress","payload":{"itemId":"tt0133093","type":"movie","name":"Ma Trận","poster":"","videoId":"tt0133093","timeOffset":120000,"duration":7200000,"ended":false}}"#,
        );
        let _ = dispatch_json(
            &core,
            r#"{"cmd":"library_toggle","payload":{"itemId":"tt0816692","type":"movie","name":"Hố Đen Tử Thần","poster":"","year":"2014"}}"#,
        );

        let start = Instant::now();
        let resp = dispatch_json(&core, r#"{"cmd":"home_cached","payload":{}}"#);
        let elapsed = start.elapsed();
        println!("home_cached elapsed after mutations: {:?}", elapsed);

        let val: Value = serde_json::from_str(&resp).expect("valid json");
        let data = val.get("data").expect("data");
        assert_eq!(data.get("cached").and_then(|v| v.as_bool()), Some(true));
        let cw = data["home"]["continueWatching"]
            .as_array()
            .expect("continueWatching");
        assert!(
            cw.iter()
                .any(|c| c.get("id").and_then(|v| v.as_str()) == Some("tt0133093")),
            "continueWatching should reflect newly saved progress"
        );
        let my_list = data["home"]["myList"].as_array().expect("myList");
        assert!(
            my_list
                .iter()
                .any(|c| c.get("id").and_then(|v| v.as_str()) == Some("tt0816692")),
            "myList should reflect newly toggled item"
        );
        assert!(
            elapsed.as_millis() < 50,
            "home_cached took too long: {:?}",
            elapsed
        );

        let boot_resp = dispatch_json(&core, r#"{"cmd":"app_bootstrap","payload":{"lang":"vi"}}"#);
        let boot_val: Value = serde_json::from_str(&boot_resp).expect("valid boot json");
        assert_eq!(boot_val["data"]["cached"].as_bool(), Some(true));
        assert_eq!(boot_val["data"]["lang"].as_str(), Some("vi"));

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn test_load_home_global_deadline_cuts_hung_addon() {
        use crate::models::{AddonEntry, AddonManifest, CatalogDescriptor, SessionData};
        use std::time::Instant;
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        use tokio::net::TcpListener;

        let rt = tokio::runtime::Builder::new_multi_thread()
            .enable_all()
            .worker_threads(2)
            .build()
            .expect("rt");

        let (port, server_handle) = rt.block_on(async {
            let listener = TcpListener::bind(("127.0.0.1", 0)).await.expect("bind");
            let port = listener.local_addr().expect("addr").port();
            let handle = tokio::spawn(async move {
                loop {
                    let Ok((mut sock, _)) = listener.accept().await else {
                        break;
                    };
                    tokio::spawn(async move {
                        let mut buf = [0u8; 1024];
                        let n = sock.read(&mut buf).await.unwrap_or(0);
                        let req = String::from_utf8_lossy(&buf[..n]);
                        if req.contains("/slow/") {
                            tokio::time::sleep(Duration::from_secs(6)).await;
                        }
                        let body = r#"{"metas":[{"id":"tt9999999","type":"movie","name":"Phim Nhanh"}]}"#;
                        let resp = format!(
                            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                            body.len(),
                            body
                        );
                        let _ = sock.write_all(resp.as_bytes()).await;
                    });
                }
            });
            (port, handle)
        });

        let tmp = std::env::temp_dir().join("justin_core_test_home_deadline");
        let _ = std::fs::remove_dir_all(&tmp);
        let _ = std::fs::create_dir_all(&tmp);

        let session = SessionData {
            auth_key: String::new(),
            email: String::new(),
            avatar: None,
            addons: vec![
                AddonEntry {
                    transport_url: format!("http://127.0.0.1:{port}/fast/manifest.json"),
                    manifest: AddonManifest {
                        id: "fast.addon".to_string(),
                        name: "Fast".to_string(),
                        catalogs: vec![CatalogDescriptor {
                            media_type: "movie".to_string(),
                            id: "top".to_string(),
                            name: Some("Popular".to_string()),
                            extra: vec![],
                        }],
                        ..Default::default()
                    },
                },
                AddonEntry {
                    transport_url: format!("http://127.0.0.1:{port}/slow/manifest.json"),
                    manifest: AddonManifest {
                        id: "slow.addon".to_string(),
                        name: "Slow".to_string(),
                        catalogs: vec![CatalogDescriptor {
                            media_type: "movie".to_string(),
                            id: "top".to_string(),
                            name: Some("Slow".to_string()),
                            extra: vec![],
                        }],
                        ..Default::default()
                    },
                },
            ],
            updated_at_ms: 0,
        };
        std::fs::write(
            tmp.join("session.json"),
            serde_json::to_vec(&session).expect("ser"),
        )
        .expect("write session");

        let client = reqwest::Client::builder()
            .timeout(Duration::from_secs(10))
            .build()
            .expect("client");
        let auth = AuthCloud::new(tmp.clone(), client.clone());

        let start = Instant::now();
        let home = rt.block_on(load_home(&client, &auth, false, "vi"));
        let elapsed = start.elapsed();
        println!("load_home with 6s hung addon elapsed: {:?}", elapsed);

        server_handle.abort();
        let _ = std::fs::remove_dir_all(&tmp);

        assert!(
            elapsed.as_millis() <= 2900,
            "load_home exceeded 2.9s deadline: {:?}",
            elapsed
        );
        assert!(
            home.rows
                .iter()
                .flat_map(|r| r.items.iter())
                .any(|c| c.id == "tt9999999")
                || home.top10_movies.iter().any(|c| c.id == "tt9999999"),
            "fast catalog item should be preserved"
        );
    }

    #[test]
    fn test_streams_load_deadline_and_ram_cache() {
        use crate::models::{AddonEntry, AddonManifest, SessionData};
        use std::time::Instant;
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        use tokio::net::TcpListener;

        let rt = tokio::runtime::Builder::new_multi_thread()
            .enable_all()
            .worker_threads(2)
            .build()
            .expect("rt");

        let (port, server_handle) = rt.block_on(async {
            let listener = TcpListener::bind(("127.0.0.1", 0)).await.expect("bind");
            let port = listener.local_addr().expect("addr").port();
            let handle = tokio::spawn(async move {
                loop {
                    let Ok((mut sock, _)) = listener.accept().await else {
                        break;
                    };
                    tokio::spawn(async move {
                        let mut buf = [0u8; 1024];
                        let n = sock.read(&mut buf).await.unwrap_or(0);
                        let req = String::from_utf8_lossy(&buf[..n]);
                        if req.contains("/slow/") {
                            tokio::time::sleep(Duration::from_secs(10)).await;
                        } else {
                            tokio::time::sleep(Duration::from_millis(30)).await;
                        }
                        let body = r#"{"streams":[{"name":"Fast\n1080p","title":"Fast Test Stream","url":"https://cdn.example.com/ok.m3u8"}]}"#;
                        let resp = format!(
                            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                            body.len(),
                            body
                        );
                        let _ = sock.write_all(resp.as_bytes()).await;
                    });
                }
            });
            (port, handle)
        });

        let tmp = std::env::temp_dir().join("justin_core_test_streams_cache");
        let _ = std::fs::remove_dir_all(&tmp);
        let _ = std::fs::create_dir_all(&tmp);

        let session = SessionData {
            auth_key: String::new(),
            email: String::new(),
            avatar: None,
            addons: vec![
                AddonEntry {
                    transport_url: format!("http://127.0.0.1:{port}/fast/manifest.json"),
                    manifest: AddonManifest {
                        id: "fast.stream".to_string(),
                        name: "FastStream".to_string(),
                        resources: vec![json!("stream")],
                        types: vec!["movie".to_string()],
                        ..Default::default()
                    },
                },
                AddonEntry {
                    transport_url: format!("http://127.0.0.1:{port}/slow/manifest.json"),
                    manifest: AddonManifest {
                        id: "slow.stream".to_string(),
                        name: "SlowStream".to_string(),
                        resources: vec![json!("stream")],
                        types: vec!["movie".to_string()],
                        ..Default::default()
                    },
                },
                // Mark built-in extra addons as installed so test doesn't hit external network
                AddonEntry {
                    transport_url: "https://torrentsdb.com/manifest.json".to_string(),
                    manifest: AddonManifest {
                        id: "com.torrentsdb.addon".to_string(),
                        name: "TorrentsDB".to_string(),
                        ..Default::default()
                    },
                },
                AddonEntry {
                    transport_url: "https://peerflix.mov/manifest.json".to_string(),
                    manifest: AddonManifest {
                        id: "com.keopps.peerflix".to_string(),
                        name: "Peerflix".to_string(),
                        ..Default::default()
                    },
                },
            ],
            updated_at_ms: 0,
        };
        std::fs::write(
            tmp.join("session.json"),
            serde_json::to_vec(&session).expect("ser"),
        )
        .expect("write session");

        let client = reqwest::Client::builder()
            .timeout(Duration::from_secs(10))
            .build()
            .expect("client");
        let cache = DiskCache::new(&tmp);
        let auth = AuthCloud::new(tmp.clone(), client.clone());
        let core = CoreRuntime {
            rt,
            client,
            auth,
            cache,
            streams_cache: RwLock::new(HashMap::new()),
            data_dir: tmp.clone(),
            low_gpu: AtomicBool::new(false),
            lang: RwLock::new("vi".to_string()),
        };

        let req = r#"{"cmd":"streams_load","payload":{"type":"movie","id":"tt0133093","videoId":"tt0133093","title":""}}"#;
        let t1 = Instant::now();
        let resp1 = dispatch_json(&core, req);
        let elapsed1 = t1.elapsed();
        println!(
            "streams_load first (10s hung addon) elapsed: {:?}",
            elapsed1
        );

        let v1: Value = serde_json::from_str(&resp1).expect("valid json 1");
        let arr1 = v1["data"]["streams"].as_array().expect("streams array");
        assert!(
            arr1.iter()
                .any(|s| s["provider"].as_str() == Some("FastStream")),
            "expected FastStream in results: {resp1}"
        );
        assert!(
            elapsed1.as_millis() < 3600,
            "streams_load exceeded 3.6s deadline: {:?}",
            elapsed1
        );

        let t2 = Instant::now();
        let resp2 = dispatch_json(&core, req);
        let elapsed2 = t2.elapsed();
        println!("streams_load second (RAM cache) elapsed: {:?}", elapsed2);
        let v2: Value = serde_json::from_str(&resp2).expect("valid json 2");
        assert!(!v2["data"]["streams"].as_array().unwrap().is_empty());
        assert!(
            elapsed2.as_millis() < 25,
            "streams_load cache hit took too long: {:?}",
            elapsed2
        );

        server_handle.abort();
        let _ = std::fs::remove_dir_all(&tmp);
    }
}
