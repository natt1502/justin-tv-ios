use std::collections::{HashMap, HashSet};
use std::io::SeekFrom;
use std::path::{Path, PathBuf};
use std::sync::{Arc, OnceLock};
use std::time::Duration;

use librqbit::api::TorrentIdOrHash;
use librqbit::{
    AddTorrent, AddTorrentOptions, ManagedTorrent, PeerConnectionOptions, Session, SessionOptions,
    TorrentStatsState,
};
use serde::Serialize;
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncSeekExt, AsyncWriteExt, BufReader};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::Mutex;

const OPEN_TRACKERS: &[&str] = &[
    "udp://tracker.opentrackr.org:1337/announce",
    "udp://open.stealth.si:80/announce",
    "udp://tracker.torrent.eu.org:451/announce",
    "udp://tracker.bittor.pw:1337/announce",
    "udp://public.popcorn-tracker.org:6969/announce",
    "udp://tracker.dler.org:6969/announce",
    "udp://exodus.desync.com:6969/announce",
    "udp://open.demonii.com:1337/announce",
    "http://tracker.opentrackr.org:1337/announce",
    "https://tracker.tamersunion.org:443/announce",
    "https://tracker.gbitt.info:443/announce",
    "https://tracker.loligirl.cn:443/announce",
    "https://tracker.renfei.net:443/announce",
    "udp://tracker.openbittorrent.com:6969/announce",
    "udp://tracker.leechers-paradise.org:6969/announce",
    "udp://9.rarbg.com:2810/announce",
    "udp://tracker.cyberia.is:6969/announce",
    "udp://tracker.moeking.me:6969/announce",
];

fn merge_tracker_list(trackers: &[String]) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    for tr in trackers.iter().take(22) {
        let t = tr.trim();
        if !t.is_empty() && !out.iter().any(|x| x == t) {
            out.push(t.to_string());
        }
    }
    for tr in OPEN_TRACKERS {
        if !out.iter().any(|x| x == tr) {
            out.push((*tr).to_string());
        }
    }
    out
}

fn is_valid_info_hash_hex(ih: &str) -> bool {
    ih.len() == 40 && ih.bytes().all(|b| b.is_ascii_hexdigit())
}

async fn fetch_torrent_bytes_fast(
    client: &reqwest::Client,
    data_dir: &Path,
    info_hash: &str,
) -> Option<Vec<u8>> {
    let ih_trim = info_hash.trim();
    if !is_valid_info_hash_hex(ih_trim) {
        return None;
    }
    let meta_dir = data_dir.join("torrent_meta");
    let cache_path = meta_dir.join(format!("{}.torrent", ih_trim.to_ascii_lowercase()));
    if let Ok(cached) = std::fs::read(&cache_path) {
        if cached.len() > 32 && cached.first() == Some(&b'd') {
            return Some(cached);
        }
    }
    let url = format!(
        "https://itorrents.org/torrent/{}.torrent",
        ih_trim.to_ascii_uppercase()
    );
    let resp = client
        .get(&url)
        .header(
            "Accept",
            "application/x-bittorrent, application/octet-stream, */*",
        )
        .timeout(Duration::from_secs(2))
        .send()
        .await
        .ok()?;
    if !resp.status().is_success() {
        return None;
    }
    let bytes = resp.bytes().await.ok()?;
    if bytes.len() <= 32 || bytes.first() != Some(&b'd') {
        return None;
    }
    let vec = bytes.to_vec();
    let _ = std::fs::create_dir_all(&meta_dir);
    let _ = std::fs::write(&cache_path, &vec);
    Some(vec)
}

pub async fn warm_up(data_dir: &Path) {
    let _ = get_or_init_manager(data_dir).await;
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct TorrentStartResult {
    pub torrent_id: usize,
    pub url: String,
    pub filename: String,
    pub video_size: u64,
    pub file_idx: usize,
    pub info_hash: String,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct TorrentStatsResult {
    pub active: bool,
    pub state: String,
    pub progress_bytes: u64,
    pub total_bytes: u64,
    pub down_bytes_per_sec: u64,
    pub peers: u32,
    pub seeds: u32,
    pub seen: u32,
    pub error: Option<String>,
}

impl TorrentStatsResult {
    pub fn inactive() -> Self {
        Self {
            active: false,
            state: "idle".to_string(),
            progress_bytes: 0,
            total_bytes: 0,
            down_bytes_per_sec: 0,
            peers: 0,
            seeds: 0,
            seen: 0,
            error: None,
        }
    }
}

struct ActiveStream {
    torrent_id: usize,
    handle: Arc<ManagedTorrent>,
    file_idx: usize,
    file_len: u64,
    mime: &'static str,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct TorrentDownloadStartResult {
    pub download_id: String,
    pub torrent_id: usize,
    pub filename: String,
    pub video_size: u64,
    pub file_idx: usize,
    pub local_path: String,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct TorrentDownloadStatsResult {
    pub active: bool,
    pub state: String,
    pub progress_bytes: u64,
    pub total_bytes: u64,
    pub down_bytes_per_sec: u64,
    pub peers: u32,
    pub seeds: u32,
    pub finished: bool,
    pub local_path: Option<String>,
    pub error: Option<String>,
}

impl TorrentDownloadStatsResult {
    pub fn inactive() -> Self {
        Self {
            active: false,
            state: "idle".to_string(),
            progress_bytes: 0,
            total_bytes: 0,
            down_bytes_per_sec: 0,
            peers: 0,
            seeds: 0,
            finished: false,
            local_path: None,
            error: None,
        }
    }
}

struct ActiveDownload {
    torrent_id: usize,
    handle: Arc<ManagedTorrent>,
    file_len: u64,
    local_path: PathBuf,
}

pub struct TorrentManager {
    session: Arc<Session>,
    port: u16,
    active: Arc<Mutex<Option<ActiveStream>>>,
    downloads: Arc<Mutex<HashMap<String, ActiveDownload>>>,
}

static MANAGER: OnceLock<Arc<TorrentManager>> = OnceLock::new();

pub async fn get_or_init_manager(data_dir: &Path) -> Result<Arc<TorrentManager>, String> {
    if let Some(m) = MANAGER.get() {
        return Ok(m.clone());
    }
    let dl_dir = data_dir.join("torrents");
    let _ = std::fs::create_dir_all(&dl_dir);

    let mut opts = SessionOptions::default();
    opts.fastresume = false;
    opts.persistence = None;
    opts.listen = None;

    let session = Session::new_with_opts(dl_dir, opts)
        .await
        .map_err(|e| format!("Khởi tạo engine torrent thất bại: {e}"))?;

    let listener = TcpListener::bind(("127.0.0.1", 0))
        .await
        .map_err(|e| format!("Không thể mở HTTP loopback: {e}"))?;
    let port = listener
        .local_addr()
        .map_err(|e| format!("local_addr lỗi: {e}"))?
        .port();

    let active: Arc<Mutex<Option<ActiveStream>>> = Arc::new(Mutex::new(None));
    let active_srv = active.clone();
    tokio::spawn(async move {
        run_http_server(listener, active_srv).await;
    });

    let mgr = Arc::new(TorrentManager {
        session,
        port,
        active,
        downloads: Arc::new(Mutex::new(HashMap::new())),
    });
    let _ = MANAGER.set(mgr.clone());
    Ok(MANAGER.get().cloned().unwrap_or(mgr))
}

fn build_magnet(
    info_hash: &str,
    magnet: Option<&str>,
    trackers: &[String],
) -> Result<String, String> {
    let base = if let Some(m) = magnet.map(str::trim).filter(|s| s.starts_with("magnet:")) {
        m.to_string()
    } else {
        let ih = info_hash.trim();
        if ih.is_empty() {
            return Err("Thiếu magnet hoặc infoHash".to_string());
        }
        format!("magnet:?xt=urn:btih:{ih}")
    };
    let mut out = base;
    for tr in trackers.iter().take(18) {
        let t = tr.trim();
        if t.is_empty() || out.contains(t) {
            continue;
        }
        let enc: String = url::form_urlencoded::byte_serialize(t.as_bytes()).collect();
        out.push_str("&tr=");
        out.push_str(&enc);
    }
    for tr in OPEN_TRACKERS {
        let enc: String = url::form_urlencoded::byte_serialize(tr.as_bytes()).collect();
        if !out.contains(tr) && !out.contains(&enc) {
            out.push_str("&tr=");
            out.push_str(&enc);
        }
    }
    Ok(out)
}

fn is_video_ext(name: &str) -> bool {
    let lower = name.to_ascii_lowercase();
    lower.ends_with(".mkv")
        || lower.ends_with(".mp4")
        || lower.ends_with(".m4v")
        || lower.ends_with(".avi")
        || lower.ends_with(".mov")
        || lower.ends_with(".webm")
        || lower.ends_with(".ts")
}

fn mime_for_name(name: &str) -> &'static str {
    let lower = name.to_ascii_lowercase();
    if lower.ends_with(".mp4") || lower.ends_with(".m4v") {
        "video/mp4"
    } else if lower.ends_with(".webm") {
        "video/webm"
    } else if lower.ends_with(".mov") {
        "video/quicktime"
    } else if lower.ends_with(".avi") {
        "video/x-msvideo"
    } else if lower.ends_with(".ts") {
        "video/mp2t"
    } else {
        "video/x-matroska"
    }
}

pub async fn start_torrent(
    client: &reqwest::Client,
    data_dir: &Path,
    magnet: Option<&str>,
    info_hash: &str,
    requested_file_idx: Option<usize>,
    trackers: &[String],
) -> Result<TorrentStartResult, String> {
    let mgr = get_or_init_manager(data_dir).await?;
    stop_active_inner(&mgr).await;

    let merged_trackers = merge_tracker_list(trackers);
    let fast_bytes = fetch_torrent_bytes_fast(client, data_dir, info_hash).await;
    let add_opts = AddTorrentOptions {
        overwrite: true,
        only_files: requested_file_idx.map(|fi| vec![fi]),
        peer_opts: Some(PeerConnectionOptions {
            connect_timeout: Some(Duration::from_secs(3)),
            read_write_timeout: Some(Duration::from_secs(6)),
            ..Default::default()
        }),
        peer_limit: Some(150),
        trackers: Some(merged_trackers.clone()),
        ..Default::default()
    };

    let resp = if let Some(bytes) = fast_bytes {
        match mgr
            .session
            .add_torrent(
                AddTorrent::from_bytes(bytes),
                Some(AddTorrentOptions {
                    overwrite: true,
                    only_files: requested_file_idx.map(|fi| vec![fi]),
                    peer_opts: Some(PeerConnectionOptions {
                        connect_timeout: Some(Duration::from_secs(3)),
                        read_write_timeout: Some(Duration::from_secs(6)),
                        ..Default::default()
                    }),
                    peer_limit: Some(150),
                    trackers: Some(merged_trackers.clone()),
                    ..Default::default()
                }),
            )
            .await
        {
            Ok(r) => r,
            Err(_) => {
                let magnet_uri = build_magnet(info_hash, magnet, &merged_trackers)?;
                mgr.session
                    .add_torrent(AddTorrent::from_url(magnet_uri), Some(add_opts))
                    .await
                    .map_err(|e| format!("Không thể thêm torrent: {e}"))?
            }
        }
    } else {
        let magnet_uri = build_magnet(info_hash, magnet, &merged_trackers)?;
        mgr.session
            .add_torrent(AddTorrent::from_url(magnet_uri), Some(add_opts))
            .await
            .map_err(|e| format!("Không thể thêm torrent: {e}"))?
    };

    let (tid, handle) = match resp {
        librqbit::AddTorrentResponse::Added(id, h)
        | librqbit::AddTorrentResponse::AlreadyManaged(id, h) => (id, h),
        librqbit::AddTorrentResponse::ListOnly(_) => {
            return Err("Torrent trả về dạng list_only".to_string());
        }
    };

    // Wait up to 35s for metadata & live state
    tokio::time::timeout(
        std::time::Duration::from_secs(35),
        handle.wait_until_initialized(),
    )
    .await
    .map_err(|_| "Quá thời gian chờ metadata torrent (35s)".to_string())?
    .map_err(|e| format!("Lỗi khởi tạo torrent: {e}"))?;

    let picked = handle
        .with_metadata(|meta| {
            let files: Vec<(usize, String, u64)> = meta
                .info
                .iter_file_details()
                .enumerate()
                .map(|(i, fd)| (i, fd.filename.to_string(), fd.len))
                .collect();
            if files.is_empty() {
                return None;
            }
            if let Some(req) = requested_file_idx {
                if let Some(found) = files.iter().find(|(i, _, _)| *i == req) {
                    return Some(found.clone());
                }
            }
            files
                .iter()
                .filter(|(_, name, _)| is_video_ext(name))
                .max_by_key(|(_, _, len)| *len)
                .cloned()
                .or_else(|| files.into_iter().max_by_key(|(_, _, len)| *len))
        })
        .map_err(|e| format!("Không đọc được metadata torrent: {e}"))?
        .ok_or_else(|| "Torrent không chứa file video".to_string())?;

    let (file_idx, filename, video_size) = picked;
    if requested_file_idx.is_none() {
        let only = HashSet::from([file_idx]);
        let _ = mgr.session.update_only_files(&handle, &only).await;
    }
    let mime = mime_for_name(&filename);
    let ih = handle.info_hash().as_string();

    let prewarm_handle = handle.clone();
    {
        let mut guard = mgr.active.lock().await;
        *guard = Some(ActiveStream {
            torrent_id: tid,
            handle,
            file_idx,
            file_len: video_size,
            mime,
        });
    }

    // Pre-warm head (0..64KB) and tail (MKV Cues / MP4 moov) so MPV starts faster
    tokio::spawn(async move {
        let _ = tokio::time::timeout(Duration::from_secs(6), async move {
            if let Ok(mut st) = prewarm_handle.stream(file_idx).await {
                let mut buf = vec![0u8; 64 * 1024];
                let _ = st.read(&mut buf).await;
                if video_size > 2_097_152 {
                    let tail_off = video_size.saturating_sub(524_288);
                    if st.seek(SeekFrom::Start(tail_off)).await.is_ok() {
                        let _ = st.read(&mut buf).await;
                    }
                }
            }
        })
        .await;
    });

    let safe_name: String = filename
        .rsplit(['/', '\\'])
        .next()
        .unwrap_or("video.mkv")
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_') {
                c
            } else {
                '_'
            }
        })
        .collect();

    Ok(TorrentStartResult {
        torrent_id: tid,
        url: format!("http://127.0.0.1:{}/stream/{}", mgr.port, safe_name),
        filename,
        video_size,
        file_idx,
        info_hash: ih,
    })
}

pub async fn get_stats() -> TorrentStatsResult {
    let Some(mgr) = MANAGER.get() else {
        return TorrentStatsResult::inactive();
    };
    let guard = mgr.active.lock().await;
    let Some(active) = guard.as_ref() else {
        return TorrentStatsResult::inactive();
    };
    let stats = active.handle.stats();
    let state = match stats.state {
        TorrentStatsState::Initializing { .. } => "initializing",
        TorrentStatsState::Live => "live",
        TorrentStatsState::Paused => "paused",
        TorrentStatsState::Error => "error",
    }
    .to_string();

    let (down_bps, peers, seeds, seen) = if let Some(live) = stats.live {
        (
            live.download_speed.as_bytes(),
            live.snapshot.peer_stats.live,
            live.snapshot.peer_stats.live_seeders,
            live.snapshot.peer_stats.seen,
        )
    } else {
        (0, 0, 0, 0)
    };

    TorrentStatsResult {
        active: true,
        state,
        progress_bytes: stats.progress_bytes,
        total_bytes: if active.file_len > 0 {
            active.file_len
        } else {
            stats.total_bytes
        },
        down_bytes_per_sec: down_bps,
        peers,
        seeds,
        seen,
        error: stats.error,
    }
}

async fn stop_active_inner(mgr: &TorrentManager) {
    let prev = {
        let mut guard = mgr.active.lock().await;
        guard.take()
    };
    if let Some(a) = prev {
        let _ = mgr
            .session
            .delete(TorrentIdOrHash::Id(a.torrent_id), true)
            .await;
    }
}

pub async fn stop_torrent() {
    if let Some(mgr) = MANAGER.get() {
        stop_active_inner(mgr).await;
    }
}

fn sanitize_download_id(raw: &str) -> String {
    let cleaned: String = raw
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || matches!(c, '-' | '_') {
                c
            } else {
                '_'
            }
        })
        .take(80)
        .collect();
    if cleaned.is_empty() {
        "dl_item".to_string()
    } else {
        cleaned
    }
}

pub async fn start_download(
    client: &reqwest::Client,
    data_dir: &Path,
    download_id: &str,
    magnet: Option<&str>,
    info_hash: &str,
    requested_file_idx: Option<usize>,
    trackers: &[String],
) -> Result<TorrentDownloadStartResult, String> {
    let mgr = get_or_init_manager(data_dir).await?;
    let safe_id = sanitize_download_id(download_id);
    let dest_dir = data_dir.join("downloads").join(&safe_id);
    std::fs::create_dir_all(&dest_dir)
        .map_err(|e| format!("Không thể tạo thư mục tải xuống: {e}"))?;

    // Replace existing download entry with the same ID if any
    if let Some(prev) = mgr.downloads.lock().await.remove(&safe_id) {
        let _ = mgr
            .session
            .delete(TorrentIdOrHash::Id(prev.torrent_id), false)
            .await;
    }

    let merged_trackers = merge_tracker_list(trackers);
    let fast_bytes = fetch_torrent_bytes_fast(client, data_dir, info_hash).await;
    let add_opts = AddTorrentOptions {
        overwrite: true,
        output_folder: Some(dest_dir.to_string_lossy().to_string()),
        only_files: requested_file_idx.map(|fi| vec![fi]),
        peer_opts: Some(PeerConnectionOptions {
            connect_timeout: Some(Duration::from_secs(3)),
            read_write_timeout: Some(Duration::from_secs(6)),
            ..Default::default()
        }),
        peer_limit: Some(150),
        trackers: Some(merged_trackers.clone()),
        ..Default::default()
    };

    let resp = if let Some(bytes) = fast_bytes {
        match mgr
            .session
            .add_torrent(
                AddTorrent::from_bytes(bytes),
                Some(AddTorrentOptions {
                    overwrite: true,
                    output_folder: Some(dest_dir.to_string_lossy().to_string()),
                    only_files: requested_file_idx.map(|fi| vec![fi]),
                    peer_opts: Some(PeerConnectionOptions {
                        connect_timeout: Some(Duration::from_secs(3)),
                        read_write_timeout: Some(Duration::from_secs(6)),
                        ..Default::default()
                    }),
                    peer_limit: Some(150),
                    trackers: Some(merged_trackers.clone()),
                    ..Default::default()
                }),
            )
            .await
        {
            Ok(r) => r,
            Err(_) => {
                let magnet_uri = build_magnet(info_hash, magnet, &merged_trackers)?;
                mgr.session
                    .add_torrent(AddTorrent::from_url(magnet_uri), Some(add_opts))
                    .await
                    .map_err(|e| format!("Không thể thêm torrent tải offline: {e}"))?
            }
        }
    } else {
        let magnet_uri = build_magnet(info_hash, magnet, &merged_trackers)?;
        mgr.session
            .add_torrent(AddTorrent::from_url(magnet_uri), Some(add_opts))
            .await
            .map_err(|e| format!("Không thể thêm torrent tải offline: {e}"))?
    };

    let (tid, handle) = match resp {
        librqbit::AddTorrentResponse::Added(id, h)
        | librqbit::AddTorrentResponse::AlreadyManaged(id, h) => (id, h),
        librqbit::AddTorrentResponse::ListOnly(_) => {
            return Err("Torrent trả về dạng list_only".to_string());
        }
    };

    tokio::time::timeout(
        std::time::Duration::from_secs(35),
        handle.wait_until_initialized(),
    )
    .await
    .map_err(|_| "Quá thời gian chờ metadata torrent (35s)".to_string())?
    .map_err(|e| format!("Lỗi khởi tạo torrent: {e}"))?;

    let picked = handle
        .with_metadata(|meta| {
            let files: Vec<(usize, String, u64)> = meta
                .info
                .iter_file_details()
                .enumerate()
                .map(|(i, fd)| (i, fd.filename.to_string(), fd.len))
                .collect();
            if files.is_empty() {
                return None;
            }
            if let Some(req) = requested_file_idx {
                if let Some(found) = files.iter().find(|(i, _, _)| *i == req) {
                    return Some(found.clone());
                }
            }
            files
                .iter()
                .filter(|(_, name, _)| is_video_ext(name))
                .max_by_key(|(_, _, len)| *len)
                .cloned()
                .or_else(|| files.into_iter().max_by_key(|(_, _, len)| *len))
        })
        .map_err(|e| format!("Không đọc được metadata torrent: {e}"))?
        .ok_or_else(|| "Torrent không chứa file video".to_string())?;

    let (file_idx, filename, video_size) = picked;
    if requested_file_idx.is_none() {
        let only = HashSet::from([file_idx]);
        let _ = mgr.session.update_only_files(&handle, &only).await;
    }

    let local_path = dest_dir.join(&filename);
    let local_path_str = local_path.to_string_lossy().to_string();

    mgr.downloads.lock().await.insert(
        safe_id.clone(),
        ActiveDownload {
            torrent_id: tid,
            handle,
            file_len: video_size,
            local_path,
        },
    );

    Ok(TorrentDownloadStartResult {
        download_id: safe_id,
        torrent_id: tid,
        filename,
        video_size,
        file_idx,
        local_path: local_path_str,
    })
}

pub async fn get_download_stats(download_id: &str) -> TorrentDownloadStatsResult {
    let Some(mgr) = MANAGER.get() else {
        return TorrentDownloadStatsResult::inactive();
    };
    let safe_id = sanitize_download_id(download_id);
    let (tid, handle, file_len, local_path, stats) = {
        let guard = mgr.downloads.lock().await;
        let Some(dl) = guard.get(&safe_id) else {
            return TorrentDownloadStatsResult::inactive();
        };
        (
            dl.torrent_id,
            dl.handle.clone(),
            dl.file_len,
            dl.local_path.clone(),
            dl.handle.stats(),
        )
    };
    let _ = handle;

    let state = match stats.state {
        TorrentStatsState::Initializing { .. } => "initializing",
        TorrentStatsState::Live => "live",
        TorrentStatsState::Paused => "paused",
        TorrentStatsState::Error => "error",
    }
    .to_string();

    let (down_bps, peers, seeds) = if let Some(live) = stats.live {
        (
            live.download_speed.as_bytes(),
            live.snapshot.peer_stats.live,
            live.snapshot.peer_stats.live_seeders,
        )
    } else {
        (0, 0, 0)
    };

    let total_bytes = if file_len > 0 {
        file_len
    } else {
        stats.total_bytes
    };
    let finished = stats.finished || (total_bytes > 0 && stats.progress_bytes >= total_bytes);
    let local_path_str = local_path.to_string_lossy().to_string();

    if finished {
        mgr.downloads.lock().await.remove(&safe_id);
        let _ = mgr.session.delete(TorrentIdOrHash::Id(tid), false).await;
    }

    TorrentDownloadStatsResult {
        active: !finished,
        state: if finished {
            "finished".to_string()
        } else {
            state
        },
        progress_bytes: stats.progress_bytes,
        total_bytes,
        down_bytes_per_sec: down_bps,
        peers,
        seeds,
        finished,
        local_path: Some(local_path_str),
        error: stats.error,
    }
}

pub async fn cancel_download(download_id: &str, delete_files: bool) {
    let Some(mgr) = MANAGER.get() else {
        return;
    };
    let safe_id = sanitize_download_id(download_id);
    let removed = mgr.downloads.lock().await.remove(&safe_id);
    if let Some(dl) = removed {
        let _ = mgr
            .session
            .delete(TorrentIdOrHash::Id(dl.torrent_id), delete_files)
            .await;
    }
}

async fn run_http_server(listener: TcpListener, active: Arc<Mutex<Option<ActiveStream>>>) {
    loop {
        let Ok((socket, _)) = listener.accept().await else {
            continue;
        };
        let active_c = active.clone();
        tokio::spawn(async move {
            let _ = handle_http_conn(socket, active_c).await;
        });
    }
}

fn parse_range_header(val: &str, total: u64) -> Option<(u64, u64)> {
    let raw = val.trim().strip_prefix("bytes=")?;
    let (s, e) = raw.split_once('-')?;
    let start = s.trim().parse::<u64>().ok()?;
    if start >= total {
        return None;
    }
    let end_inclusive = if e.trim().is_empty() {
        total.saturating_sub(1)
    } else {
        e.trim().parse::<u64>().ok()?.min(total.saturating_sub(1))
    };
    if end_inclusive < start {
        return None;
    }
    Some((start, end_inclusive))
}

async fn handle_http_conn(
    socket: TcpStream,
    active: Arc<Mutex<Option<ActiveStream>>>,
) -> std::io::Result<()> {
    let _ = socket.set_nodelay(true);
    let (reader, mut writer) = socket.into_split();
    let mut buf_reader = BufReader::new(reader);

    let mut req_line = String::new();
    if buf_reader.read_line(&mut req_line).await? == 0 {
        return Ok(());
    }
    let is_head = req_line.starts_with("HEAD ");

    let mut range_hdr: Option<String> = None;
    loop {
        let mut line = String::new();
        let n = buf_reader.read_line(&mut line).await?;
        if n == 0 || line == "\r\n" || line == "\n" {
            break;
        }
        if let Some((k, v)) = line.split_once(':') {
            if k.trim().eq_ignore_ascii_case("range") {
                range_hdr = Some(v.trim().to_string());
            }
        }
    }

    let (handle, file_idx, total, mime) = {
        let guard = active.lock().await;
        let Some(a) = guard.as_ref() else {
            let body = b"no active torrent";
            let hdr = format!(
                "HTTP/1.1 404 Not Found\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                body.len()
            );
            writer.write_all(hdr.as_bytes()).await?;
            if !is_head {
                writer.write_all(body).await?;
            }
            return Ok(());
        };
        (a.handle.clone(), a.file_idx, a.file_len, a.mime)
    };

    let Ok(mut stream) = handle.stream(file_idx).await else {
        let hdr =
            "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
        writer.write_all(hdr.as_bytes()).await?;
        return Ok(());
    };

    let stream_len = if stream.len() > 0 {
        stream.len()
    } else {
        total
    };

    let (status_line, start, end_inclusive, content_range_hdr) = if let Some(ref rh) = range_hdr {
        if let Some((s, e)) = parse_range_header(rh, stream_len) {
            (
                "HTTP/1.1 206 Partial Content",
                s,
                e,
                Some(format!("Content-Range: bytes {s}-{e}/{stream_len}\r\n")),
            )
        } else {
            let hdr = format!(
                "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */{stream_len}\r\nConnection: close\r\n\r\n"
            );
            writer.write_all(hdr.as_bytes()).await?;
            return Ok(());
        }
    } else {
        ("HTTP/1.1 200 OK", 0, stream_len.saturating_sub(1), None)
    };

    let content_len = if stream_len == 0 {
        0
    } else {
        end_inclusive.saturating_sub(start) + 1
    };

    let mut hdr = format!(
        "{status_line}\r\nContent-Type: {mime}\r\nAccept-Ranges: bytes\r\nContent-Length: {content_len}\r\n"
    );
    if let Some(cr) = content_range_hdr {
        hdr.push_str(&cr);
    }
    hdr.push_str("Connection: close\r\n\r\n");
    writer.write_all(hdr.as_bytes()).await?;

    if is_head || content_len == 0 {
        return Ok(());
    }

    if start > 0 {
        stream.seek(SeekFrom::Start(start)).await?;
    }

    let mut remaining = content_len;
    let mut buf = vec![0u8; 256 * 1024];
    while remaining > 0 {
        let to_read = (remaining as usize).min(buf.len());
        let n = stream.read(&mut buf[..to_read]).await?;
        if n == 0 {
            break;
        }
        writer.write_all(&buf[..n]).await?;
        remaining -= n as u64;
    }
    let _ = writer.flush().await;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_parse_range_header_valid_and_invalid() {
        assert_eq!(parse_range_header("bytes=0-1023", 5000), Some((0, 1023)));
        assert_eq!(parse_range_header("bytes=100-", 5000), Some((100, 4999)));
        assert_eq!(
            parse_range_header("bytes=4999-9999", 5000),
            Some((4999, 4999))
        );
        assert_eq!(parse_range_header("bytes=5000-", 5000), None);
        assert_eq!(parse_range_header("invalid", 5000), None);
    }

    #[test]
    fn test_build_magnet_appends_open_trackers() {
        let m = build_magnet(
            "abcdef1234567890",
            None,
            &["udp://custom.tracker:1337/announce".to_string()],
        )
        .unwrap();
        assert!(m.starts_with("magnet:?xt=urn:btih:abcdef1234567890"));
        assert!(m.contains("custom.tracker"));
        assert!(m.contains("opentrackr.org"));
        assert!(m.contains("tamersunion.org"));
    }

    #[test]
    fn test_merge_tracker_list_has_mixed_udp_and_https() {
        let list = merge_tracker_list(&["udp://custom.tracker:1337/announce".to_string()]);
        assert!(list.len() >= 18);
        assert!(list.iter().any(|t| t.starts_with("https://")));
        assert!(list.iter().any(|t| t.starts_with("udp://")));
        assert!(list.contains(&"udp://custom.tracker:1337/announce".to_string()));
    }
}
