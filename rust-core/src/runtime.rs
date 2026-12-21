use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, OnceLock, RwLock};
use std::time::Duration;

use serde_json::{json, Value};

use crate::auth_cloud::{AuthCloud, ProgressUpdate};
use crate::catalog_home::{
    discover_catalog, load_detail, load_home, load_similar, search_catalogs,
};
use crate::disk_cache::DiskCache;
use crate::doh_resolver::DohFallbackResolver;
use crate::hls_adblock::clean_playlist;
use crate::i18n::norm_app_lang;
use crate::models::{LibraryItem, MetaDetail, ResumeState, RpcRequest, RpcResponse, StreamSubHint};
use crate::skip_segments::fetch_skip_segments;
use crate::stream_resolver::{resolve_streams, StreamQuery};
use crate::subtitles::{fetch_subtitles, SubtitleQuery};
use crate::translator::{
    init_translation_cache, test_ai_translator, translate_live_cue, translate_live_cue_batch,
    translate_subtitle_url_to_file, AiTranslatorConfig,
};

pub struct CoreRuntime {
    pub rt: tokio::runtime::Runtime,
    pub client: reqwest::Client,
    pub auth: AuthCloud,
    pub cache: DiskCache,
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
        data_dir,
        low_gpu: AtomicBool::new(is_low_gpu),
        lang: RwLock::new("vi".to_string()),
    };
    let _ = RUNTIME.set(core);
    let core_ref = RUNTIME.get().expect("runtime initialized");
    #[cfg(all(feature = "ios-torrent", not(test)))]
    {
        let warm_dir = core_ref.data_dir.clone();
        core_ref.rt.spawn(async move {
            let _ = crate::torrent_engine::get_or_init_manager(&warm_dir).await;
        });
    }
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
                    ok_json(st)
                }
                Err(msg) => err_json("AUTH_FAILED", &msg),
            }
        }
        "auth_logout" => {
            core.cache.invalidate_all();
            ok_json(core.auth.logout())
        }
        "addons_refresh" => match core.rt.block_on(core.auth.refresh_addons()) {
            Ok(addons) => {
                core.cache.invalidate_all();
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
                Ok(in_lib) => {
                    core.cache.invalidate_home();
                    ok_json(json!({ "inLibrary": in_lib }))
                }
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
                Ok(ok) => {
                    if ok {
                        core.cache.invalidate_home();
                    }
                    ok_json(json!({ "dismissed": ok }))
                }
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
                Ok(ok) => {
                    if ok {
                        core.cache.invalidate_home();
                    }
                    ok_json(json!({ "watched": ok }))
                }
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
        "home_cached" => match core.cache.get_home(&app_lang) {
            Some(c) => ok_json(json!({ "cached": true, "stale": c.stale, "home": c.data })),
            None => ok_json(json!({ "cached": false })),
        },
        "home_load" => {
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
            ok_json(res)
        }
        "hls_clean" => {
            let raw = p.get("playlist").and_then(|v| v.as_str()).unwrap_or("");
            let url = p.get("url").and_then(|v| v.as_str()).unwrap_or("");
            ok_json(clean_playlist(raw, url))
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
            let results = core.rt.block_on(translate_live_cue_batch(
                &core.client,
                &texts,
                target_lang,
            ));
            let items: Vec<Value> = results
                .into_iter()
                .map(|(translated, changed)| json!({ "translated": translated, "changed": changed }))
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
                provider: p.get("aiProvider").and_then(|v| v.as_str()).unwrap_or("").to_string(),
                api_key: p.get("aiApiKey").and_then(|v| v.as_str()).unwrap_or("").to_string(),
                model: p.get("aiModel").and_then(|v| v.as_str()).unwrap_or("").to_string(),
                base_url: p.get("aiBaseUrl").and_then(|v| v.as_str()).unwrap_or("").to_string(),
                media_title: p.get("mediaTitle").and_then(|v| v.as_str()).unwrap_or("").to_string(),
                media_type: p.get("mediaType").and_then(|v| v.as_str()).unwrap_or("").to_string(),
                style_hint: p.get("styleHint").and_then(|v| v.as_str()).unwrap_or("natural").to_string(),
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
            let target_lang = p
                .get("targetLang")
                .and_then(|v| v.as_str())
                .unwrap_or("vi");
            let ai_cfg = AiTranslatorConfig {
                provider: p.get("aiProvider").and_then(|v| v.as_str()).unwrap_or("gemini").to_string(),
                api_key: p.get("aiApiKey").and_then(|v| v.as_str()).unwrap_or("").to_string(),
                model: p.get("aiModel").and_then(|v| v.as_str()).unwrap_or("").to_string(),
                base_url: p.get("aiBaseUrl").and_then(|v| v.as_str()).unwrap_or("").to_string(),
                media_title: "Test Dialogue".to_string(),
                media_type: "movie".to_string(),
                style_hint: p.get("styleHint").and_then(|v| v.as_str()).unwrap_or("natural").to_string(),
            };
            match core.rt.block_on(test_ai_translator(&core.client, &ai_cfg, target_lang)) {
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
                Ok(synced) => {
                    core.cache.invalidate_home();
                    ok_json(json!({ "synced": synced, "timeOffset": time_offset }))
                }
                Err(msg) => {
                    core.cache.invalidate_home();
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
            let file_idx = p
                .get("fileIdx")
                .and_then(|v| v.as_i64())
                .and_then(|i| if i >= 0 { Some(i as usize) } else { None });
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
        "torrent_stats" => ok_json(core.rt.block_on(crate::torrent_engine::get_stats())),
        #[cfg(feature = "ios-torrent")]
        "torrent_stop" => {
            core.rt.block_on(crate::torrent_engine::stop_torrent());
            ok_json(json!({ "stopped": true }))
        }
        #[cfg(not(feature = "ios-torrent"))]
        "torrent_start" | "torrent_stats" | "torrent_stop" => {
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
}
