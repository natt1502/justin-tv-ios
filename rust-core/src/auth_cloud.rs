use std::collections::HashMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::RwLock;
use std::time::Duration;

use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

static TMP_SEQ: AtomicU64 = AtomicU64::new(1);

use crate::models::{
    AddonEntry, AddonManifest, AddonSummary, LibraryItem, LibraryState, SessionData,
};

const STREMIO_API: &str = "https://api.strem.io/api";

pub struct AuthCloud {
    data_dir: PathBuf,
    client: reqwest::Client,
    session: RwLock<Option<SessionData>>,
    library: RwLock<HashMap<String, LibraryItem>>,
}

#[derive(Debug, Clone, Copy)]
pub struct ProgressUpdate<'a> {
    pub item_id: &'a str,
    pub media_type: &'a str,
    pub name: &'a str,
    pub poster: &'a str,
    pub video_id: &'a str,
    pub time_offset: i64,
    pub duration: i64,
    pub ended: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AuthStatus {
    pub logged_in: bool,
    pub email: Option<String>,
    pub avatar: Option<String>,
}

fn atomic_write(path: &Path, bytes: &[u8]) -> Result<(), String> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).map_err(|e| format!("create_dir_all failed: {e}"))?;
    }
    let seq = TMP_SEQ.fetch_add(1, Ordering::Relaxed);
    let tmp = path.with_extension(format!("tmp.{}.{seq}", std::process::id()));
    fs::write(&tmp, bytes).map_err(|e| format!("write tmp failed: {e}"))?;
    if let Err(e) = fs::rename(&tmp, path) {
        let _ = fs::remove_file(&tmp);
        return Err(format!("rename failed: {e}"));
    }
    Ok(())
}

fn cloud_library_change(item: &LibraryItem) -> Value {
    let mut v = serde_json::to_value(item).unwrap_or_else(|_| json!({}));
    if let Some(state_obj) = v.get_mut("state").and_then(|s| s.as_object_mut()) {
        if let Some(vid) = state_obj.get("videoId").cloned() {
            state_obj.insert("video_id".to_string(), vid);
        }
    }
    v
}

fn is_newer_ts(candidate: &str, baseline: &str) -> bool {
    if candidate.is_empty() {
        return false;
    }
    if baseline.is_empty() {
        return true;
    }
    match (
        DateTime::parse_from_rfc3339(candidate),
        DateTime::parse_from_rfc3339(baseline),
    ) {
        (Ok(a), Ok(b)) => a > b,
        _ => candidate > baseline,
    }
}

fn cloud_response_error(val: &Value) -> Option<String> {
    let err = val.get("error").filter(|v| !v.is_null())?;
    Some(
        err.get("message")
            .and_then(|v| v.as_str())
            .filter(|s| !s.trim().is_empty())
            .unwrap_or("Stremio Cloud trả về lỗi.")
            .to_string(),
    )
}

pub fn addon_tier(addon: &AddonEntry) -> u8 {
    let hay = format!(
        "{} {} {}",
        addon.manifest.id, addon.manifest.name, addon.transport_url
    )
    .to_ascii_lowercase();
    if hay.contains("topstreaming") || hay.contains("top-streaming") {
        10
    } else if hay.contains("tmdb") {
        20
    } else if hay.contains("streaming-catalogs") || hay.contains("netflix") {
        25
    } else if hay.contains("kkphim") || hay.contains("phimapi") {
        30
    } else if hay.contains("cinemeta") {
        40
    } else {
        50
    }
}

pub fn sort_addons(mut addons: Vec<AddonEntry>) -> Vec<AddonEntry> {
    addons.sort_by_key(addon_tier);
    addons
}

impl AuthCloud {
    pub fn new(data_dir: PathBuf, client: reqwest::Client) -> Self {
        let session = Self::read_session_disk(&data_dir);
        let library = Self::read_library_disk(&data_dir);
        Self {
            data_dir,
            client,
            session: RwLock::new(session),
            library: RwLock::new(library),
        }
    }

    fn session_path(dir: &Path) -> PathBuf {
        dir.join("session.json")
    }

    fn library_path(dir: &Path) -> PathBuf {
        dir.join("library_cache.json")
    }

    fn read_session_disk(dir: &Path) -> Option<SessionData> {
        let raw = fs::read_to_string(Self::session_path(dir)).ok()?;
        serde_json::from_str(&raw).ok()
    }

    fn read_library_disk(dir: &Path) -> HashMap<String, LibraryItem> {
        let Ok(raw) = fs::read_to_string(Self::library_path(dir)) else {
            return HashMap::new();
        };
        serde_json::from_str::<Vec<LibraryItem>>(&raw)
            .unwrap_or_default()
            .into_iter()
            .map(|item| (item.id.clone(), item))
            .collect()
    }

    fn persist_session(&self, s: Option<&SessionData>) {
        let p = Self::session_path(&self.data_dir);
        match s {
            Some(data) => {
                if let Ok(bytes) = serde_json::to_vec_pretty(data) {
                    let _ = atomic_write(&p, &bytes);
                }
            }
            None => {
                let _ = fs::remove_file(p);
            }
        }
    }

    fn persist_library(&self, map: &HashMap<String, LibraryItem>) {
        let list: Vec<&LibraryItem> = map.values().collect();
        if let Ok(bytes) = serde_json::to_vec(&list) {
            let _ = atomic_write(&Self::library_path(&self.data_dir), &bytes);
        }
    }

    pub fn status(&self) -> AuthStatus {
        let guard = self.session.read().unwrap_or_else(|e| e.into_inner());
        match guard.as_ref() {
            Some(s) if !s.auth_key.is_empty() => AuthStatus {
                logged_in: true,
                email: Some(s.email.clone()),
                avatar: s.avatar.clone(),
            },
            _ => AuthStatus {
                logged_in: false,
                email: None,
                avatar: None,
            },
        }
    }

    pub fn addons(&self) -> Vec<AddonEntry> {
        let guard = self.session.read().unwrap_or_else(|e| e.into_inner());
        guard.as_ref().map(|s| s.addons.clone()).unwrap_or_default()
    }

    pub fn auth_key(&self) -> Option<String> {
        let guard = self.session.read().unwrap_or_else(|e| e.into_inner());
        guard
            .as_ref()
            .map(|s| s.auth_key.clone())
            .filter(|k| !k.is_empty())
    }

    pub fn addons_need_refresh(&self, max_age_ms: i64) -> bool {
        let guard = self.session.read().unwrap_or_else(|e| e.into_inner());
        let Some(s) = guard.as_ref() else {
            return false;
        };
        if s.auth_key.is_empty() {
            return false;
        }
        (Utc::now().timestamp_millis() - s.updated_at_ms).abs() > max_age_ms
    }

    pub fn library_snapshot(&self) -> Vec<LibraryItem> {
        let guard = self.library.read().unwrap_or_else(|e| e.into_inner());
        guard.values().cloned().collect()
    }

    pub fn library_item(&self, id: &str) -> Option<LibraryItem> {
        let guard = self.library.read().unwrap_or_else(|e| e.into_inner());
        guard.get(id).cloned()
    }

    pub fn is_in_library(&self, id: &str) -> bool {
        let guard = self.library.read().unwrap_or_else(|e| e.into_inner());
        guard.get(id).is_some_and(|it| !it.removed && !it.temp)
    }

    pub fn addon_summaries(&self) -> Vec<AddonSummary> {
        self.addons()
            .into_iter()
            .map(|a| AddonSummary {
                id: a.manifest.id,
                name: a.manifest.name,
                version: a.manifest.version.unwrap_or_default(),
                transport_url: a.transport_url,
                description: a.manifest.description.unwrap_or_default(),
                types: a.manifest.types,
            })
            .collect()
    }

    pub async fn login(&self, email: &str, password: &str) -> Result<AuthStatus, String> {
        let email = email.trim();
        if email.is_empty() || password.is_empty() {
            return Err("Vui lòng nhập đầy đủ Email và Mật khẩu Stremio.".to_string());
        }
        let body = json!({
            "type": "Login",
            "email": email,
            "password": password,
            "facebook": false,
        });
        let resp = self
            .client
            .post(format!("{STREMIO_API}/login"))
            .json(&body)
            .timeout(Duration::from_secs(12))
            .send()
            .await
            .map_err(|e| format!("Không kết nối được máy chủ Stremio: {e}"))?;

        let val: Value = resp
            .json()
            .await
            .map_err(|e| format!("Lỗi đọc phản hồi đăng nhập: {e}"))?;

        if let Some(err) = val.get("error").filter(|v| !v.is_null()) {
            let msg = err
                .get("message")
                .and_then(|v| v.as_str())
                .unwrap_or("Email hoặc mật khẩu không đúng.");
            return Err(msg.to_string());
        }

        let res = val
            .get("result")
            .ok_or_else(|| "Phản hồi đăng nhập thiếu dữ liệu.".to_string())?;
        let auth_key = res
            .get("authKey")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_string();
        if auth_key.is_empty() {
            return Err("Không nhận được authKey từ Stremio.".to_string());
        }
        let user = res.get("user");
        let user_email = user
            .and_then(|u| u.get("email"))
            .and_then(|v| v.as_str())
            .unwrap_or(email)
            .to_string();
        let avatar = user
            .and_then(|u| u.get("avatar"))
            .and_then(|v| v.as_str())
            .map(|s| s.to_string());

        let addons = match self.fetch_addons_internal(&auth_key).await {
            Ok(list) if !list.is_empty() => list,
            _ => {
                let prev = self.addons();
                if !prev.is_empty() {
                    prev
                } else {
                    self.fetch_addons_internal(&auth_key)
                        .await
                        .unwrap_or_default()
                }
            }
        };
        let session = SessionData {
            auth_key,
            email: user_email.clone(),
            avatar: avatar.clone(),
            addons,
            updated_at_ms: Utc::now().timestamp_millis(),
        };
        self.persist_session(Some(&session));
        *self.session.write().unwrap_or_else(|e| e.into_inner()) = Some(session);

        let _ = self.pull_library().await;
        Ok(AuthStatus {
            logged_in: true,
            email: Some(user_email),
            avatar,
        })
    }

    pub fn logout(&self) -> AuthStatus {
        self.persist_session(None);
        *self.session.write().unwrap_or_else(|e| e.into_inner()) = None;
        self.library
            .write()
            .unwrap_or_else(|e| e.into_inner())
            .clear();
        let _ = fs::remove_file(Self::library_path(&self.data_dir));
        AuthStatus {
            logged_in: false,
            email: None,
            avatar: None,
        }
    }

    async fn fetch_addons_internal(&self, auth_key: &str) -> Result<Vec<AddonEntry>, String> {
        let body = json!({
            "type": "addonCollectionGet",
            "authKey": auth_key,
            "update": true,
        });
        let resp = self
            .client
            .post(format!("{STREMIO_API}/addonCollectionGet"))
            .json(&body)
            .timeout(Duration::from_secs(10))
            .send()
            .await
            .map_err(|e| format!("addonCollectionGet error: {e}"))?;
        let val: Value = resp
            .json()
            .await
            .map_err(|e| format!("addonCollectionGet json: {e}"))?;
        let raw_addons = val
            .get("result")
            .and_then(|r| r.get("addons"))
            .ok_or_else(|| "Thiếu danh sách addons".to_string())?;
        let mut addons: Vec<AddonEntry> = serde_json::from_value(raw_addons.clone())
            .map_err(|e| format!("parse addons failed: {e}"))?;

        // Bổ sung TOP Streaming VN vào bộ nhớ nếu tài khoản chưa có (không ghi đè Cloud)
        let has_top = addons.iter().any(|a| {
            let s = format!("{} {}", a.manifest.id, a.transport_url).to_ascii_lowercase();
            s.contains("topstreaming") || s.contains("top-streaming")
        });
        if !has_top {
            if let Ok(top_resp) = self
                .client
                .get("https://top-streaming.stream/manifest.json")
                .timeout(Duration::from_secs(5))
                .send()
                .await
            {
                if let Ok(manifest) = top_resp.json().await {
                    addons.push(AddonEntry {
                        transport_url: "https://top-streaming.stream/manifest.json".to_string(),
                        manifest,
                    });
                }
            }
        }
        Ok(sort_addons(addons))
    }

    pub async fn refresh_addons(&self) -> Result<Vec<AddonEntry>, String> {
        let auth_key = self
            .auth_key()
            .ok_or_else(|| "Chưa đăng nhập Stremio.".to_string())?;
        let addons = self.fetch_addons_internal(&auth_key).await?;
        let mut guard = self.session.write().unwrap_or_else(|e| e.into_inner());
        if let Some(s) = guard.as_mut() {
            s.addons = addons.clone();
            s.updated_at_ms = Utc::now().timestamp_millis();
            self.persist_session(Some(s));
        }
        Ok(addons)
    }

    pub async fn pull_library(&self) -> Result<Vec<LibraryItem>, String> {
        let Some(auth_key) = self.auth_key() else {
            return Ok(Vec::new());
        };
        let body = json!({
            "type": "DatastoreGet",
            "authKey": auth_key,
            "collection": "libraryItem",
            "all": true,
        });
        let resp = self
            .client
            .post(format!("{STREMIO_API}/datastoreGet"))
            .json(&body)
            .timeout(Duration::from_secs(8))
            .send()
            .await
            .map_err(|e| format!("datastoreGet error: {e}"))?;
        let val: Value = resp
            .json()
            .await
            .map_err(|e| format!("datastoreGet json: {e}"))?;
        let Some(arr) = val.get("result").and_then(|v| v.as_array()) else {
            return Ok(self.library_snapshot());
        };
        let items: Vec<LibraryItem> = arr
            .iter()
            .filter_map(|v| serde_json::from_value::<LibraryItem>(v.clone()).ok())
            .collect();

        let mut guard = self.library.write().unwrap_or_else(|e| e.into_inner());
        for item in &items {
            // Giữ bản mới hơn nếu máy vừa xem hoặc vừa sửa mà Cloud chưa kịp trả về
            if let Some(existing) = guard.get(&item.id) {
                if is_newer_ts(&existing.state.last_watched, &item.state.last_watched) {
                    continue;
                }
            }
            guard.insert(item.id.clone(), item.clone());
        }
        self.persist_library(&guard);
        Ok(guard.values().cloned().collect())
    }

    pub async fn save_progress(&self, upd: ProgressUpdate<'_>) -> Result<bool, String> {
        let now_iso = Utc::now().to_rfc3339_opts(chrono::SecondsFormat::Millis, true);
        let finished = upd.ended || (upd.duration > 0 && upd.time_offset * 10 >= upd.duration * 9);
        let clean_offset = upd.time_offset.max(0);
        let clean_duration = upd.duration.max(0);

        let updated = {
            let mut guard = self.library.write().unwrap_or_else(|e| e.into_inner());
            let mut item = guard
                .get(upd.item_id)
                .cloned()
                .unwrap_or_else(|| LibraryItem {
                    id: upd.item_id.to_string(),
                    name: upd.name.to_string(),
                    media_type: upd.media_type.to_string(),
                    poster: if upd.poster.is_empty() {
                        None
                    } else {
                        Some(upd.poster.to_string())
                    },
                    year: None,
                    removed: false,
                    temp: false,
                    state: LibraryState::default(),
                });
            if !upd.name.trim().is_empty() {
                item.name = upd.name.to_string();
            }
            if !upd.poster.trim().is_empty() {
                item.poster = Some(upd.poster.to_string());
            }
            item.removed = false;
            item.state.last_watched = now_iso;
            item.state.time_offset = clean_offset;
            let trimmed_vid = upd.video_id.trim();
            if !trimmed_vid.is_empty() {
                if item.state.video_id.as_deref() != Some(trimmed_vid) && clean_duration == 0 {
                    item.state.duration = 0;
                }
                item.state.video_id = Some(trimmed_vid.to_string());
            }
            if clean_duration > 0 {
                item.state.duration = clean_duration;
            }
            if finished {
                item.state.flagged_watched = 1;
                item.state.times_watched = item.state.times_watched.max(1);
            }
            guard.insert(upd.item_id.to_string(), item.clone());
            self.persist_library(&guard);
            item
        };

        let Some(auth_key) = self.auth_key() else {
            return Ok(false);
        };
        let body = json!({
            "type": "DatastorePut",
            "authKey": auth_key,
            "collection": "libraryItem",
            "changes": [cloud_library_change(&updated)],
        });
        let resp = self
            .client
            .post(format!("{STREMIO_API}/datastorePut"))
            .json(&body)
            .timeout(Duration::from_secs(8))
            .send()
            .await
            .map_err(|e| format!("datastorePut error: {e}"))?;
        if !resp.status().is_success() {
            return Ok(false);
        }
        let val: Value = resp.json().await.unwrap_or(Value::Null);
        Ok(cloud_response_error(&val).is_none())
    }

    pub async fn toggle_library(
        &self,
        item_id: &str,
        media_type: &str,
        name: &str,
        poster: &str,
        year: &str,
    ) -> Result<bool, String> {
        let now_iso = Utc::now().to_rfc3339_opts(chrono::SecondsFormat::Millis, true);
        let (updated, now_in_lib) = {
            let mut guard = self.library.write().unwrap_or_else(|e| e.into_inner());
            let currently_in = guard.get(item_id).is_some_and(|it| !it.removed && !it.temp);
            let target_in = !currently_in;
            let mut item = guard.get(item_id).cloned().unwrap_or_else(|| LibraryItem {
                id: item_id.to_string(),
                name: name.to_string(),
                media_type: media_type.to_string(),
                poster: if poster.is_empty() {
                    None
                } else {
                    Some(poster.to_string())
                },
                year: if year.is_empty() {
                    None
                } else {
                    Some(year.to_string())
                },
                removed: false,
                temp: false,
                state: LibraryState::default(),
            });
            if !name.trim().is_empty() {
                item.name = name.to_string();
            }
            if !poster.trim().is_empty() {
                item.poster = Some(poster.to_string());
            }
            if !year.trim().is_empty() {
                item.year = Some(year.to_string());
            }
            item.removed = !target_in;
            item.temp = false;
            item.state.last_watched = now_iso;
            guard.insert(item_id.to_string(), item.clone());
            self.persist_library(&guard);
            (item, target_in)
        };

        if let Some(auth_key) = self.auth_key() {
            let body = json!({
                "type": "DatastorePut",
                "authKey": auth_key,
                "collection": "libraryItem",
                "changes": [cloud_library_change(&updated)],
            });
            let _ = self
                .client
                .post(format!("{STREMIO_API}/datastorePut"))
                .json(&body)
                .timeout(Duration::from_secs(8))
                .send()
                .await;
        }
        Ok(now_in_lib)
    }

    pub async fn dismiss_continue_watching(&self, item_id: &str) -> Result<bool, String> {
        let now_iso = Utc::now().to_rfc3339_opts(chrono::SecondsFormat::Millis, true);
        let updated = {
            let mut guard = self.library.write().unwrap_or_else(|e| e.into_inner());
            let Some(mut item) = guard.get(item_id).cloned() else {
                return Ok(false);
            };
            item.state.last_watched = now_iso;
            item.state.time_offset = 0;
            item.state.duration = 0;
            item.state.video_id = None;
            guard.insert(item_id.to_string(), item.clone());
            self.persist_library(&guard);
            item
        };

        if let Some(auth_key) = self.auth_key() {
            let body = json!({
                "type": "DatastorePut",
                "authKey": auth_key,
                "collection": "libraryItem",
                "changes": [cloud_library_change(&updated)],
            });
            let _ = self
                .client
                .post(format!("{STREMIO_API}/datastorePut"))
                .json(&body)
                .timeout(Duration::from_secs(8))
                .send()
                .await;
        }
        Ok(true)
    }

    pub async fn mark_watched(
        &self,
        item_id: &str,
        media_type: &str,
        name: &str,
    ) -> Result<bool, String> {
        let now_iso = Utc::now().to_rfc3339_opts(chrono::SecondsFormat::Millis, true);
        let updated = {
            let mut guard = self.library.write().unwrap_or_else(|e| e.into_inner());
            let mut item = guard.get(item_id).cloned().unwrap_or_else(|| LibraryItem {
                id: item_id.to_string(),
                name: name.to_string(),
                media_type: media_type.to_string(),
                poster: None,
                year: None,
                removed: false,
                temp: false,
                state: LibraryState::default(),
            });
            if !name.trim().is_empty() && item.name.trim().is_empty() {
                item.name = name.to_string();
            }
            item.state.flagged_watched = 1;
            item.state.times_watched = item.state.times_watched.max(1);
            item.state.last_watched = now_iso;
            item.state.time_offset = 0;
            item.state.duration = 0;
            item.state.video_id = None;
            guard.insert(item_id.to_string(), item.clone());
            self.persist_library(&guard);
            item
        };

        if let Some(auth_key) = self.auth_key() {
            let body = json!({
                "type": "DatastorePut",
                "authKey": auth_key,
                "collection": "libraryItem",
                "changes": [cloud_library_change(&updated)],
            });
            let _ = self
                .client
                .post(format!("{STREMIO_API}/datastorePut"))
                .json(&body)
                .timeout(Duration::from_secs(8))
                .send()
                .await;
        }
        Ok(true)
    }

    async fn push_addons_to_cloud(&self, addons: &[AddonEntry]) -> Result<(), String> {
        let auth_key = self
            .auth_key()
            .ok_or_else(|| "Chưa đăng nhập Stremio.".to_string())?;
        // Chỉ đẩy các addon thật trên Cloud, không tự chèn top-streaming nếu chỉ là fallback bộ nhớ
        let body = json!({
            "type": "AddonCollectionSet",
            "authKey": auth_key,
            "addons": addons,
        });
        let resp = self
            .client
            .post(format!("{STREMIO_API}/addonCollectionSet"))
            .json(&body)
            .timeout(Duration::from_secs(10))
            .send()
            .await
            .map_err(|e| format!("Không lưu được danh sách Add-on lên Cloud: {e}"))?;
        if !resp.status().is_success() {
            return Err(format!(
                "Stremio Cloud từ chối cập nhật Add-on ({})",
                resp.status()
            ));
        }
        let val: Value = resp.json().await.unwrap_or(Value::Null);
        if let Some(msg) = cloud_response_error(&val) {
            return Err(msg);
        }
        Ok(())
    }

    pub async fn install_addon(&self, raw_url: &str) -> Result<Vec<AddonSummary>, String> {
        let mut url = raw_url.trim().to_string();
        if url.is_empty() {
            return Err("Vui lòng nhập đường dẫn manifest.json của Add-on.".to_string());
        }
        if let Some(rest) = url.strip_prefix("stremio://") {
            url = format!("https://{rest}");
        }
        if !url
            .split('?')
            .next()
            .unwrap_or("")
            .ends_with("/manifest.json")
        {
            url = format!("{}/manifest.json", url.trim_end_matches('/'));
        }

        let resp = self
            .client
            .get(&url)
            .timeout(Duration::from_secs(10))
            .send()
            .await
            .map_err(|e| format!("Không tải được manifest Add-on: {e}"))?;
        if !resp.status().is_success() {
            return Err(format!("Add-on trả về mã lỗi HTTP {}", resp.status()));
        }
        let manifest: AddonManifest = resp
            .json()
            .await
            .map_err(|e| format!("Tệp manifest.json không hợp lệ: {e}"))?;
        if manifest.id.trim().is_empty() {
            return Err("Manifest Add-on thiếu trường id.".to_string());
        }

        let new_entry = AddonEntry {
            transport_url: url.clone(),
            manifest,
        };
        let mut updated_list = self.addons();
        updated_list.retain(|a| a.transport_url != url);
        updated_list.push(new_entry);
        let sorted = sort_addons(updated_list);
        self.push_addons_to_cloud(&sorted).await?;

        let mut guard = self.session.write().unwrap_or_else(|e| e.into_inner());
        if let Some(s) = guard.as_mut() {
            s.addons = sorted;
            s.updated_at_ms = Utc::now().timestamp_millis();
            self.persist_session(Some(s));
        }
        drop(guard);
        Ok(self.addon_summaries())
    }

    pub async fn remove_addon(&self, transport_url: &str) -> Result<Vec<AddonSummary>, String> {
        let target = transport_url.trim();
        let mut updated_list = self.addons();
        let before = updated_list.len();
        updated_list.retain(|a| a.transport_url != target);
        if updated_list.len() == before {
            return Err("Không tìm thấy Add-on cần gỡ.".to_string());
        }
        self.push_addons_to_cloud(&updated_list).await?;

        let mut guard = self.session.write().unwrap_or_else(|e| e.into_inner());
        if let Some(s) = guard.as_mut() {
            s.addons = updated_list;
            s.updated_at_ms = Utc::now().timestamp_millis();
            self.persist_session(Some(s));
        }
        drop(guard);
        Ok(self.addon_summaries())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_toggle_library_preserves_progress_and_flips_state() {
        let tmp = std::env::temp_dir().join("justin_core_test_lib_toggle");
        let _ = fs::remove_dir_all(&tmp);
        let client = reqwest::Client::new();
        let auth = AuthCloud::new(tmp.clone(), client);
        let rt = tokio::runtime::Runtime::new().expect("rt");

        let saved = rt
            .block_on(auth.save_progress(ProgressUpdate {
                item_id: "tt777",
                media_type: "movie",
                name: "Test Film",
                poster: "https://img/p.jpg",
                video_id: "tt777",
                time_offset: 300_000,
                duration: 3_600_000,
                ended: false,
            }))
            .expect("save");
        assert!(!saved);
        assert!(auth.is_in_library("tt777"));

        let after_remove = rt
            .block_on(auth.toggle_library("tt777", "movie", "Test Film", "", "2026"))
            .expect("toggle off");
        assert!(!after_remove);
        assert!(!auth.is_in_library("tt777"));
        assert_eq!(
            auth.library_item("tt777").unwrap().state.time_offset,
            300_000
        );

        let after_add = rt
            .block_on(auth.toggle_library("tt777", "movie", "Test Film", "", "2026"))
            .expect("toggle on");
        assert!(after_add);
        assert!(auth.is_in_library("tt777"));
        let _ = fs::remove_dir_all(&tmp);
    }

    #[test]
    fn test_dismiss_continue_and_mark_watched() {
        let tmp = std::env::temp_dir().join("justin_core_test_dismiss_watched");
        let _ = fs::remove_dir_all(&tmp);
        let client = reqwest::Client::new();
        let auth = AuthCloud::new(tmp.clone(), client);
        let rt = tokio::runtime::Runtime::new().expect("rt");

        rt.block_on(auth.save_progress(ProgressUpdate {
            item_id: "tt888",
            media_type: "movie",
            name: "Dismiss Film",
            poster: "",
            video_id: "tt888",
            time_offset: 600_000,
            duration: 3_600_000,
            ended: false,
        }))
        .expect("save");

        let dismissed = rt
            .block_on(auth.dismiss_continue_watching("tt888"))
            .expect("dismiss");
        assert!(dismissed);
        let after_dismiss = auth.library_item("tt888").expect("exists");
        assert_eq!(after_dismiss.state.time_offset, 0);
        assert!(after_dismiss.state.video_id.is_none());

        let marked = rt
            .block_on(auth.mark_watched("tt888", "series", "Dismiss Film"))
            .expect("mark watched");
        assert!(marked);
        let after_mark = auth.library_item("tt888").expect("exists");
        assert_eq!(after_mark.state.flagged_watched, 1);
        assert!(after_mark.state.times_watched >= 1);
        assert_eq!(after_mark.state.time_offset, 0);
        assert!(after_mark.state.video_id.is_none());

        let cloud_item: LibraryItem = serde_json::from_value(serde_json::json!({
            "_id": "tt999",
            "name": "Cloud Series",
            "type": "series",
            "year": 2024,
            "state": {
                "lastWatched": "2026-12-16T10:00:00Z",
                "timeOffset": 1234.6,
                "duration": 3600000.2,
                "video_id": "tt999:1:3"
            }
        }))
        .expect("parse flexible cloud item");
        assert_eq!(cloud_item.year.as_deref(), Some("2024"));
        assert_eq!(cloud_item.state.time_offset, 1235);
        assert_eq!(cloud_item.state.duration, 3600000);
        assert_eq!(cloud_item.state.video_id.as_deref(), Some("tt999:1:3"));

        let wire = cloud_library_change(&cloud_item);
        assert_eq!(wire["state"]["video_id"].as_str(), Some("tt999:1:3"));
        assert_eq!(wire["state"]["videoId"].as_str(), Some("tt999:1:3"));

        assert!(is_newer_ts(
            "2026-12-16T10:00:00.500Z",
            "2026-12-16T10:00:00Z"
        ));
        assert!(!is_newer_ts(
            "2026-12-16T10:00:00Z",
            "2026-12-16T10:00:00.500Z"
        ));
        let _ = fs::remove_dir_all(&tmp);
    }
}
