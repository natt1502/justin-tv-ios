use std::collections::{HashMap, HashSet};
use std::io::SeekFrom;
use std::net::SocketAddr;
use std::path::{Path, PathBuf};
use std::sync::{Arc, OnceLock};
use std::time::Duration;

use librqbit::api::TorrentIdOrHash;
use librqbit::dht::DhtPersistenceConfig;
use librqbit::{
    AddTorrent, AddTorrentOptions, ConnectionOptions, DhtSessionConfig, ListenerMode,
    ListenerOptions, ManagedTorrent, PeerConnectionOptions, Session, SessionOptions,
    TorrentStatsState,
};
use serde::Serialize;
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncSeekExt, AsyncWriteExt, BufReader};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::Mutex;

const MAX_MERGED_TRACKERS: usize = 28;

const OPEN_TRACKERS: &[&str] = &[
    // 12 UDP trackers verified alive
    "udp://tracker2.dler.org:80/announce",
    "udp://tracker.dler.org:6969/announce",
    "udp://open.demonii.com:1337/announce",
    "udp://tracker.qu.ax:6969/announce",
    "udp://tracker-udp.gbitt.info:80/announce",
    "udp://tracker.opentrackr.org:1337/announce",
    "udp://tracker.torrent.eu.org:451/announce",
    "udp://tracker.theoks.net:6969/announce",
    "udp://open.stealth.si:80/announce",
    "udp://tracker.bittor.pw:1337/announce",
    "udp://explodie.org:6969/announce",
    "udp://open.tracker.cl:1337/announce",
    // 5 HTTP/HTTPS trackers verified alive (fallback when UDP is blocked)
    "http://tracker.dler.org:6969/announce",
    "http://tracker.dler.com:6969/announce",
    "http://tracker.opentrackr.org:1337/announce",
    "http://tracker.mywaifu.best:6969/announce",
    "https://tracker.aburaya.live:443/announce",
];

const BLOCKED_TRACKER_HOSTS: &[&str] = &[
    "127.0.0.1",
    "localhost",
    "0.0.0.0",
    "leechers-paradise.org",
    "9.rarbg.com",
    "public.popcorn-tracker.org",
    "tracker.cyberia.is",
    "tracker.tamersunion.org",
    "tracker.gbitt.info",
    "tracker.loligirl.cn",
    "tracker.renfei.net",
    "tracker.openbittorrent.com",
    "tracker.moeking.me",
];

fn is_usable_tracker_url(raw: &str) -> bool {
    let t = raw.trim();
    if t.is_empty() {
        return false;
    }
    let Ok(parsed) = url::Url::parse(t) else {
        return false;
    };
    if !matches!(parsed.scheme(), "udp" | "http" | "https") {
        return false;
    }
    let Some(host) = parsed.host_str() else {
        return false;
    };
    let host_low = host.to_ascii_lowercase();
    !BLOCKED_TRACKER_HOSTS
        .iter()
        .any(|b| host_low == *b || host_low.ends_with(&format!(".{b}")))
}

fn merge_tracker_list(trackers: &[String]) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    for tr in OPEN_TRACKERS {
        if out.len() >= MAX_MERGED_TRACKERS {
            break;
        }
        if !out.iter().any(|x| x == tr) {
            out.push((*tr).to_string());
        }
    }
    for tr in trackers {
        if out.len() >= MAX_MERGED_TRACKERS {
            break;
        }
        let t = tr.trim();
        if is_usable_tracker_url(t) && !out.iter().any(|x| x == t) {
            out.push(t.to_string());
        }
    }
    out
}

fn default_peer_opts() -> PeerConnectionOptions {
    PeerConnectionOptions {
        connect_timeout: Some(Duration::from_secs(5)),
        read_write_timeout: Some(Duration::from_secs(20)),
        keep_alive_interval: Some(Duration::from_secs(60)),
        max_request_window: Some(32),
    }
}

fn build_session_opts(data_dir: &Path, enable_listen: bool) -> SessionOptions {
    SessionOptions {
        fastresume: false,
        persistence: None,
        ipv4_only: true,
        disable_local_service_discovery: true,
        dht: Some(DhtSessionConfig {
            persistence: Some(DhtPersistenceConfig {
                dump_interval: Some(Duration::from_secs(60)),
                config_filename: Some(data_dir.join("dht.json")),
            }),
            ..Default::default()
        }),
        listen: if enable_listen {
            Some(ListenerOptions {
                mode: ListenerMode::TcpAndUtp,
                listen_addr: SocketAddr::from(([0, 0, 0, 0], 0)),
                enable_upnp_port_forwarding: false,
                ipv4_only: true,
                ..Default::default()
            })
        } else {
            None
        },
        connect: Some(ConnectionOptions {
            enable_tcp: true,
            proxy_url: None,
            peer_opts: Some(default_peer_opts()),
        }),
        peer_limit: Some(100),
        client_name_and_version: Some("qBittorrent/4.6.0".to_string()),
        ..Default::default()
    }
}

fn build_add_torrent_opts(
    output_folder: Option<String>,
    requested_file_idx: Option<usize>,
    merged_trackers: &[String],
) -> AddTorrentOptions {
    AddTorrentOptions {
        overwrite: true,
        output_folder,
        only_files: requested_file_idx.map(|fi| vec![fi]),
        peer_opts: Some(default_peer_opts()),
        peer_limit: Some(100),
        trackers: Some(merged_trackers.to_vec()),
        ..Default::default()
    }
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

    let session =
        match Session::new_with_opts(dl_dir.clone(), build_session_opts(data_dir, true)).await {
            Ok(s) => s,
            Err(_) => Session::new_with_opts(dl_dir, build_session_opts(data_dir, false))
                .await
                .map_err(|e| format!("Khởi tạo engine torrent thất bại: {e}"))?,
        };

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
    for tr in merge_tracker_list(trackers) {
        let enc: String = url::form_urlencoded::byte_serialize(tr.as_bytes()).collect();
        if !out.contains(&tr) && !out.contains(&enc) {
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
    let add_opts = build_add_torrent_opts(None, requested_file_idx, &merged_trackers);

    let resp = if let Some(bytes) = fast_bytes {
        match mgr
            .session
            .add_torrent(
                AddTorrent::from_bytes(bytes),
                Some(build_add_torrent_opts(
                    None,
                    requested_file_idx,
                    &merged_trackers,
                )),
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
    let out_folder = Some(dest_dir.to_string_lossy().to_string());
    let add_opts = build_add_torrent_opts(out_folder.clone(), requested_file_idx, &merged_trackers);

    let resp = if let Some(bytes) = fast_bytes {
        match mgr
            .session
            .add_torrent(
                AddTorrent::from_bytes(bytes),
                Some(build_add_torrent_opts(
                    out_folder,
                    requested_file_idx,
                    &merged_trackers,
                )),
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
    let s_trim = s.trim();
    let e_trim = e.trim();
    if s_trim.is_empty() {
        let suffix = e_trim.parse::<u64>().ok()?;
        if suffix == 0 || total == 0 {
            return None;
        }
        return Some((total.saturating_sub(suffix), total - 1));
    }
    let start = s_trim.parse::<u64>().ok()?;
    if start >= total {
        return None;
    }
    let end_inclusive = if e_trim.is_empty() {
        total.saturating_sub(1)
    } else {
        e_trim.parse::<u64>().ok()?.min(total.saturating_sub(1))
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
    let mut peer_eof_buf = [0u8; 1];
    while remaining > 0 {
        let to_read = (remaining as usize).min(buf.len());
        let n = tokio::select! {
            res = stream.read(&mut buf[..to_read]) => res?,
            eof_res = buf_reader.read(&mut peer_eof_buf) => {
                match eof_res {
                    Ok(0) | Err(_) => return Ok(()),
                    Ok(_) => continue,
                }
            }
        };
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
    fn test_parse_range_header_supports_suffix_range() {
        assert_eq!(parse_range_header("bytes=-1000", 5000), Some((4000, 4999)));
        assert_eq!(parse_range_header("bytes=-99999", 5000), Some((0, 4999)));
        assert_eq!(parse_range_header("bytes=-0", 5000), None);
        assert_eq!(parse_range_header("bytes=-100", 0), None);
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
        assert!(m.contains("aburaya.live"));
    }

    #[test]
    fn test_merge_tracker_list_filters_poisoned_and_includes_live_http_udp() {
        let list = merge_tracker_list(&[
            "udp://custom.tracker:1337/announce".to_string(),
            "udp://tracker.leechers-paradise.org:6969/announce".to_string(),
            "http://127.0.0.1:6969/announce".to_string(),
            "udp://9.rarbg.com:2810/announce".to_string(),
        ]);
        assert!(list.len() <= MAX_MERGED_TRACKERS);
        assert!(list.iter().any(|t| t.starts_with("https://")));
        assert!(list.iter().any(|t| t.starts_with("http://")));
        assert!(list.iter().any(|t| t.starts_with("udp://")));
        assert!(list.contains(&"udp://custom.tracker:1337/announce".to_string()));
        assert!(!list.iter().any(|t| t.contains("leechers-paradise.org")));
        assert!(!list.iter().any(|t| t.contains("127.0.0.1")));
        assert!(!list.iter().any(|t| t.contains("9.rarbg.com")));
    }

    #[tokio::test]
    async fn test_http_stream_no_active_returns_404_quickly() {
        let listener = TcpListener::bind(("127.0.0.1", 0)).await.unwrap();
        let addr = listener.local_addr().unwrap();
        let active = Arc::new(Mutex::new(None));
        let srv = tokio::spawn(async move {
            let (sock, _) = listener.accept().await.unwrap();
            handle_http_conn(sock, active).await.unwrap();
        });
        let mut client = TcpStream::connect(addr).await.unwrap();
        client
            .write_all(b"GET /stream/test.mkv HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
            .await
            .unwrap();
        let mut resp = Vec::new();
        client.read_to_end(&mut resp).await.unwrap();
        let text = String::from_utf8_lossy(&resp);
        assert!(text.starts_with("HTTP/1.1 404 Not Found"));
        srv.await.unwrap();
    }

    #[tokio::test]
    #[ignore = "live network P2P benchmark on real high-seed torrent"]
    async fn test_live_real_torrent_p2p_peers_and_first_64kb() {
        let tmp_dir = std::env::temp_dir().join(format!(
            "justin_tv_p2p_probe_{}",
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_millis()
        ));
        std::fs::create_dir_all(&tmp_dir).unwrap();
        let client = reqwest::Client::builder()
            .connect_timeout(Duration::from_secs(4))
            .timeout(Duration::from_secs(12))
            .build()
            .unwrap();

        let (ih, file_idx) = {
            let fallback = (
                "2849211f150e966ef7924f43aec22727a644e10d".to_string(),
                Some(0usize),
            );
            match client
                .get("https://torrentio.strem.fun/stream/movie/tt0816692.json")
                .header("User-Agent", "Mozilla/5.0")
                .timeout(Duration::from_secs(6))
                .send()
                .await
            {
                Ok(resp) => match resp.json::<serde_json::Value>().await {
                    Ok(json) => json
                        .get("streams")
                        .and_then(|v| v.as_array())
                        .and_then(|arr| {
                            arr.iter().find_map(|s| {
                                let hash = s.get("infoHash").and_then(|x| x.as_str())?;
                                let title = s.get("title").and_then(|x| x.as_str()).unwrap_or("");
                                let seeds: u32 = title
                                    .split("👤")
                                    .nth(1)
                                    .and_then(|rest| rest.split_whitespace().next())
                                    .and_then(|num| num.parse().ok())
                                    .unwrap_or(0);
                                if seeds >= 50 && is_valid_info_hash_hex(hash) {
                                    let fi = s
                                        .get("fileIdx")
                                        .and_then(|x| x.as_u64())
                                        .map(|n| n as usize);
                                    Some((hash.to_ascii_lowercase(), fi))
                                } else {
                                    None
                                }
                            })
                        })
                        .unwrap_or(fallback),
                    Err(_) => fallback,
                },
                Err(_) => fallback,
            }
        };

        println!("testing live hash={ih} file_idx={file_idx:?}");
        let t0 = std::time::Instant::now();
        let started = start_torrent(&client, &tmp_dir, None, &ih, file_idx, &[])
            .await
            .expect("start_torrent failed");
        println!(
            "start_torrent ok in {:?}: file={} size={} url={}",
            t0.elapsed(),
            started.filename,
            started.video_size,
            started.url
        );

        let peer_t0 = std::time::Instant::now();
        let mut first_peer_at = None;
        for _ in 0..30 {
            let st = get_stats().await;
            println!(
                "  stats @{:?}: state={} peers={} seeds={} seen={} down={}B/s err={:?}",
                peer_t0.elapsed(),
                st.state,
                st.peers,
                st.seeds,
                st.seen,
                st.down_bytes_per_sec,
                st.error
            );
            if st.peers > 0 || st.seeds > 0 {
                first_peer_at = Some(peer_t0.elapsed());
                break;
            }
            tokio::time::sleep(Duration::from_millis(500)).await;
        }
        let first_peer = first_peer_at.expect("expected peers >= 1 within 15s");
        println!("FIRST PEER CONNECTED in {:?}", first_peer);

        // Request first 64KB via loopback HTTP
        let parsed = url::Url::parse(&started.url).unwrap();
        let port = parsed.port().unwrap();
        let path = parsed.path();
        let dl_t0 = std::time::Instant::now();
        let mut tcp = TcpStream::connect(("127.0.0.1", port)).await.unwrap();
        let req = format!(
            "GET {path} HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nRange: bytes=0-65535\r\nConnection: close\r\n\r\n"
        );
        tcp.write_all(req.as_bytes()).await.unwrap();
        let resp = tokio::time::timeout(Duration::from_secs(25), async {
            let mut buf = Vec::new();
            tcp.read_to_end(&mut buf).await.unwrap();
            buf
        })
        .await
        .expect("timed out reading first 64KB");
        let hdr_end = resp
            .windows(4)
            .position(|w| w == b"\r\n\r\n")
            .expect("missing HTTP header end");
        let hdr = String::from_utf8_lossy(&resp[..hdr_end]);
        let body_len = resp.len() - (hdr_end + 4);
        println!(
            "FIRST 64KB in {:?}: body={}B hdr={}",
            dl_t0.elapsed(),
            body_len,
            hdr.lines().next().unwrap_or("")
        );
        assert!(hdr.starts_with("HTTP/1.1 206 Partial Content"));
        assert_eq!(body_len, 65536);

        // Suffix range header check (HEAD avoids waiting for tail piece)
        let mut tcp2 = TcpStream::connect(("127.0.0.1", port)).await.unwrap();
        let req2 = format!(
            "HEAD {path} HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nRange: bytes=-65536\r\nConnection: close\r\n\r\n"
        );
        tcp2.write_all(req2.as_bytes()).await.unwrap();
        let mut resp2 = Vec::new();
        tokio::time::timeout(Duration::from_secs(5), tcp2.read_to_end(&mut resp2))
            .await
            .expect("HEAD suffix range timed out")
            .unwrap();
        let hdr2 = String::from_utf8_lossy(&resp2);
        println!("SUFFIX HEAD: {}", hdr2.lines().next().unwrap_or(""));
        assert!(hdr2.starts_with("HTTP/1.1 206 Partial Content"));

        stop_torrent().await;
        let _ = std::fs::remove_dir_all(&tmp_dir);
    }
}
