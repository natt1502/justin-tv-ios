use std::collections::{HashMap, HashSet};
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Mutex, RwLock};

static CACHE_TMP_SEQ: AtomicU64 = AtomicU64::new(1);

use chrono::Utc;
use serde::{Deserialize, Serialize};

use crate::i18n::norm_app_lang;
use crate::models::{HomeData, MetaDetail};

const HOME_SOFT_TTL_MS: i64 = 15 * 60 * 1000;
const HOME_MAX_STALE_MS: i64 = 7 * 24 * 60 * 60 * 1000;
const DETAIL_TTL_MS: i64 = 6 * 60 * 60 * 1000;
const MAX_DETAIL_FILES: usize = 60;
const MAX_DETAIL_RAM: usize = 24;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct TimedEnvelope<T> {
    saved_at_ms: i64,
    data: T,
}

#[derive(Debug, Clone)]
pub struct CachedHome {
    pub data: HomeData,
    pub stale: bool,
}

pub struct DiskCache {
    cache_dir: PathBuf,
    detail_ram: RwLock<HashMap<String, (i64, MetaDetail)>>,
    in_flight: Mutex<HashSet<String>>,
}

fn sanitize_key(raw: &str) -> String {
    raw.chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || c == '-' || c == '_' {
                c
            } else {
                '_'
            }
        })
        .take(80)
        .collect()
}

fn atomic_write(path: &Path, bytes: &[u8]) -> Result<(), String> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).map_err(|e| format!("create_dir_all: {e}"))?;
    }
    let seq = CACHE_TMP_SEQ.fetch_add(1, Ordering::Relaxed);
    let tmp = path.with_extension(format!("tmp.{}.{seq}", std::process::id()));
    fs::write(&tmp, bytes).map_err(|e| format!("write tmp: {e}"))?;
    if let Err(e) = fs::rename(&tmp, path) {
        let _ = fs::remove_file(&tmp);
        return Err(format!("rename tmp: {e}"));
    }
    Ok(())
}

impl DiskCache {
    pub fn new(data_dir: &Path) -> Self {
        let cache_dir = data_dir.join("cache");
        let _ = fs::create_dir_all(&cache_dir);
        Self {
            cache_dir,
            detail_ram: RwLock::new(HashMap::new()),
            in_flight: Mutex::new(HashSet::new()),
        }
    }

    fn home_path(&self, app_lang: &str) -> PathBuf {
        let lang = norm_app_lang(app_lang);
        self.cache_dir.join(format!("home_v2_{lang}.json"))
    }

    fn detail_key(id: &str, app_lang: &str) -> String {
        format!("{}_{}", sanitize_key(id), norm_app_lang(app_lang))
    }

    fn detail_path(&self, key: &str) -> PathBuf {
        self.cache_dir.join(format!("detail_{key}.json"))
    }

    pub fn get_home(&self, app_lang: &str) -> Option<CachedHome> {
        let raw = fs::read_to_string(self.home_path(app_lang)).ok()?;
        let env: TimedEnvelope<HomeData> = serde_json::from_str(&raw).ok()?;
        let age = Utc::now().timestamp_millis() - env.saved_at_ms;
        if !(0..=HOME_MAX_STALE_MS).contains(&age) {
            return None;
        }
        Some(CachedHome {
            data: env.data,
            stale: age > HOME_SOFT_TTL_MS,
        })
    }

    pub fn put_home(&self, app_lang: &str, data: &HomeData) {
        if data.spotlight.is_empty() && data.rows.is_empty() && data.top10_movies.is_empty() {
            return;
        }
        let env = TimedEnvelope {
            saved_at_ms: Utc::now().timestamp_millis(),
            data: data.clone(),
        };
        if let Ok(bytes) = serde_json::to_vec(&env) {
            let _ = atomic_write(&self.home_path(app_lang), &bytes);
        }
    }

    pub fn get_detail(&self, id: &str, app_lang: &str) -> Option<MetaDetail> {
        let key = Self::detail_key(id, app_lang);
        let now = Utc::now().timestamp_millis();
        if let Ok(guard) = self.detail_ram.read() {
            if let Some((ts, detail)) = guard.get(&key) {
                if (now - *ts) <= DETAIL_TTL_MS {
                    return Some(detail.clone());
                }
            }
        }
        let raw = fs::read_to_string(self.detail_path(&key)).ok()?;
        let env: TimedEnvelope<MetaDetail> = serde_json::from_str(&raw).ok()?;
        if (now - env.saved_at_ms) > DETAIL_TTL_MS {
            return None;
        }
        if let Ok(mut guard) = self.detail_ram.write() {
            if guard.len() >= MAX_DETAIL_RAM {
                if let Some(oldest) = guard
                    .iter()
                    .min_by_key(|(_, (ts, _))| *ts)
                    .map(|(k, _)| k.clone())
                {
                    guard.remove(&oldest);
                }
            }
            guard.insert(key, (env.saved_at_ms, env.data.clone()));
        }
        Some(env.data)
    }

    pub fn put_detail(&self, id: &str, app_lang: &str, detail: &MetaDetail) {
        let key = Self::detail_key(id, app_lang);
        let now = Utc::now().timestamp_millis();
        if let Ok(mut guard) = self.detail_ram.write() {
            if guard.len() >= MAX_DETAIL_RAM {
                if let Some(oldest) = guard
                    .iter()
                    .min_by_key(|(_, (ts, _))| *ts)
                    .map(|(k, _)| k.clone())
                {
                    guard.remove(&oldest);
                }
            }
            guard.insert(key.clone(), (now, detail.clone()));
        }
        let env = TimedEnvelope {
            saved_at_ms: now,
            data: detail.clone(),
        };
        if let Ok(bytes) = serde_json::to_vec(&env) {
            let _ = atomic_write(&self.detail_path(&key), &bytes);
            self.prune_detail_files();
        }
    }

    pub fn try_begin_prefetch(&self, id: &str, app_lang: &str) -> bool {
        if self.get_detail(id, app_lang).is_some() {
            return false;
        }
        let key = Self::detail_key(id, app_lang);
        self.in_flight
            .lock()
            .map(|mut set| set.insert(key))
            .unwrap_or(false)
    }

    pub fn end_prefetch(&self, id: &str, app_lang: &str) {
        let key = Self::detail_key(id, app_lang);
        if let Ok(mut set) = self.in_flight.lock() {
            set.remove(&key);
        }
    }

    pub fn invalidate_home(&self) {
        for lang in ["vi", "en", "ko", "ja", "zh"] {
            let _ = fs::remove_file(self.home_path(lang));
        }
    }

    pub fn invalidate_all(&self) {
        if let Ok(mut guard) = self.detail_ram.write() {
            guard.clear();
        }
        if let Ok(entries) = fs::read_dir(&self.cache_dir) {
            for ent in entries.flatten() {
                let p = ent.path();
                if p.file_name().is_some_and(|n| n == "translations.json") {
                    continue;
                }
                if p.extension().is_some_and(|e| e == "json" || e == "tmp") {
                    let _ = fs::remove_file(p);
                }
            }
        }
    }

    fn prune_detail_files(&self) {
        let Ok(entries) = fs::read_dir(&self.cache_dir) else {
            return;
        };
        let mut files: Vec<(PathBuf, std::time::SystemTime)> = entries
            .flatten()
            .filter_map(|e| {
                let name = e.file_name().to_string_lossy().to_string();
                if !name.starts_with("detail_") || !name.ends_with(".json") {
                    return None;
                }
                let mtime = e
                    .metadata()
                    .ok()
                    .and_then(|m| m.modified().ok())
                    .unwrap_or(std::time::UNIX_EPOCH);
                Some((e.path(), mtime))
            })
            .collect();
        if files.len() <= MAX_DETAIL_FILES {
            return;
        }
        files.sort_by_key(|(_, t)| *t);
        let drop_n = files.len() - MAX_DETAIL_FILES;
        for (p, _) in files.into_iter().take(drop_n) {
            let _ = fs::remove_file(p);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::models::MetaCard;

    #[test]
    fn test_disk_cache_home_and_detail_atomic_ttl_and_in_flight() {
        let dir = std::env::temp_dir().join("justin_disk_cache_unit_test");
        let _ = fs::remove_dir_all(&dir);
        let cache = DiskCache::new(&dir);

        let home = HomeData {
            spotlight: vec![MetaCard {
                id: "tt123".to_string(),
                media_type: "movie".to_string(),
                name: "Test Film".to_string(),
                ..Default::default()
            }],
            ..Default::default()
        };
        cache.put_home("vi", &home);
        let loaded = cache.get_home("vi").expect("cached home");
        assert!(!loaded.stale);
        assert_eq!(loaded.data.spotlight[0].name, "Test Film");
        assert!(cache.get_home("ko").is_none());

        assert!(cache.try_begin_prefetch("tt123", "vi"));
        assert!(!cache.try_begin_prefetch("tt123", "vi"));
        cache.end_prefetch("tt123", "vi");

        let detail = MetaDetail {
            id: "tt123".to_string(),
            media_type: "movie".to_string(),
            name: "Test Film".to_string(),
            description: "Desc".to_string(),
            ..Default::default()
        };
        cache.put_detail("tt123", "vi", &detail);
        assert!(!cache.try_begin_prefetch("tt123", "vi"));
        let got = cache.get_detail("tt123", "vi").expect("cached detail");
        assert_eq!(got.name, "Test Film");

        cache.invalidate_all();
        assert!(cache.get_home("vi").is_none());
        let _ = fs::remove_dir_all(&dir);
    }
}
