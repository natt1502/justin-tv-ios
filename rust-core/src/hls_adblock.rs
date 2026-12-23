use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::time::Duration;

use once_cell::sync::Lazy;
use regex::Regex;
use serde::{Deserialize, Serialize};
use url::Url;

static RE_HASHED_AD_SEG: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"(?i)/v\d+/[0-9a-f]{24,}/segment_").expect("hashed ad seg regex"));

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CleanHlsResult {
    pub playlist: String,
    pub removed_segments: usize,
    pub removed_seconds: f64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PreparedHlsResult {
    pub local_url: String,
    pub local_path: String,
    pub resolved_url: String,
    pub removed_segments: usize,
    pub removed_seconds: f64,
}

#[derive(Debug, Clone)]
struct SegItem {
    raw_uri: String,
    duration: f64,
    meta_lines: Vec<String>,
    key_line: String,
    raw_key_line: String,
    map_line: String,
    raw_map_line: String,
    resolved_uri: String,
    dir_prefix: String,
    ad_named: bool,
    method_none: bool,
    discont_before: bool,
}

fn resolve_uri(base: Option<&Url>, raw: &str) -> String {
    if let Some(b) = base {
        if let Ok(joined) = b.join(raw.trim()) {
            return joined.to_string();
        }
    }
    raw.trim().to_string()
}

fn dir_prefix_of(uri: &str) -> String {
    let no_q = uri.split('?').next().unwrap_or(uri);
    match no_q.rfind('/') {
        Some(idx) => no_q[..=idx].to_string(),
        None => String::new(),
    }
}

fn is_ad_named(uri: &str) -> bool {
    let low = uri.to_ascii_lowercase();
    low.contains("/adjump/")
        || low.contains("/ads/")
        || low.contains("/ad/")
        || low.contains("convertv")
        || low.contains("/promo")
        || RE_HASHED_AD_SEG.is_match(&low)
}

fn resolve_attr_uri(line: &str, base: Option<&Url>) -> String {
    let Some(start) = line.find("URI=\"") else {
        return line.to_string();
    };
    let rest = &line[start + 5..];
    let Some(end) = rest.find('"') else {
        return line.to_string();
    };
    let raw_uri = &rest[..end];
    let abs = resolve_uri(base, raw_uri);
    format!("{}URI=\"{}\"{}", &line[..start], abs, &rest[end + 1..])
}

/// Bộ lọc cắt quảng cáo HLS `.m3u8` 2 lớp thuần Rust:
/// 1. Phân tích các block theo `#EXT-X-DISCONTINUITY`.
/// 2. Loại bỏ block quảng cáo (`METHOD=NONE` xen giữa AES-128, URL `/adjump/`/`convertv7`, hoặc cụm ngắn `<= 5` segment & `<= 32s` khác thư mục chính).
/// 3. Khôi phục `#EXT-X-KEY` (AES-128) và `#EXT-X-MAP` cho phần phim ngay sau block quảng cáo bị cắt.
pub fn clean_playlist(raw: &str, playlist_url: &str) -> CleanHlsResult {
    if !raw.contains("#EXTINF:") || raw.contains("#EXT-X-STREAM-INF") {
        return CleanHlsResult {
            playlist: raw.to_string(),
            removed_segments: 0,
            removed_seconds: 0.0,
        };
    }

    let base = Url::parse(playlist_url).ok();
    let lines: Vec<&str> = raw.split('\n').map(|l| l.trim_end_matches('\r')).collect();
    let mut header_lines: Vec<String> = Vec::new();
    let mut footer_lines: Vec<String> = Vec::new();
    let mut segments: Vec<SegItem> = Vec::new();

    let mut cur_key = String::new();
    let mut cur_raw_key = String::new();
    let mut cur_map = String::new();
    let mut cur_raw_map = String::new();
    let mut pending_meta: Vec<String> = Vec::new();
    let mut pending_dur: Option<f64> = None;
    let mut discont_before = false;
    let mut seen_first_seg = false;
    let mut seen_endlist = false;

    for line in lines {
        let trimmed = line.trim();
        if trimmed.is_empty() {
            continue;
        }
        if seen_endlist {
            footer_lines.push(trimmed.to_string());
            continue;
        }
        if trimmed.starts_with("#EXT-X-ENDLIST") {
            seen_endlist = true;
            footer_lines.push(trimmed.to_string());
            continue;
        }
        if trimmed.starts_with("#EXT-X-KEY:") {
            cur_raw_key = trimmed.to_string();
            cur_key = resolve_attr_uri(trimmed, base.as_ref());
            if !seen_first_seg {
                header_lines.push(cur_key.clone());
            } else {
                pending_meta.push(cur_key.clone());
            }
            continue;
        }
        if trimmed.starts_with("#EXT-X-MAP:") {
            cur_raw_map = trimmed.to_string();
            cur_map = resolve_attr_uri(trimmed, base.as_ref());
            if !seen_first_seg {
                header_lines.push(cur_map.clone());
            } else {
                pending_meta.push(cur_map.clone());
            }
            continue;
        }
        if trimmed.starts_with("#EXT-X-DISCONTINUITY") {
            if seen_first_seg {
                discont_before = true;
            }
            continue;
        }
        if trimmed.starts_with("#EXTINF:") {
            seen_first_seg = true;
            let dur_str = trimmed
                .strip_prefix("#EXTINF:")
                .unwrap_or("")
                .split(',')
                .next()
                .unwrap_or("0")
                .trim();
            pending_dur = Some(dur_str.parse::<f64>().unwrap_or(0.0));
            pending_meta.push(trimmed.to_string());
            continue;
        }
        if trimmed.starts_with('#') {
            if !seen_first_seg {
                header_lines.push(trimmed.to_string());
            } else {
                pending_meta.push(trimmed.to_string());
            }
            continue;
        }

        // URI của segment
        seen_first_seg = true;
        let dur = pending_dur.take().unwrap_or(0.0);
        let resolved_uri = resolve_uri(base.as_ref(), trimmed);
        let dir_prefix = dir_prefix_of(&resolved_uri);
        let method_none = cur_key.to_ascii_uppercase().contains("METHOD=NONE");
        let ad_named = is_ad_named(&resolved_uri);

        segments.push(SegItem {
            raw_uri: trimmed.to_string(),
            duration: dur,
            meta_lines: std::mem::take(&mut pending_meta),
            key_line: cur_key.clone(),
            raw_key_line: cur_raw_key.clone(),
            map_line: cur_map.clone(),
            raw_map_line: cur_raw_map.clone(),
            resolved_uri,
            dir_prefix,
            ad_named,
            method_none,
            discont_before,
        });
        discont_before = false;
    }

    if segments.len() < 6 {
        return CleanHlsResult {
            playlist: raw.to_string(),
            removed_segments: 0,
            removed_seconds: 0.0,
        };
    }

    // Gom segment thành các block theo ranh giới #EXT-X-DISCONTINUITY
    let mut blocks: Vec<Vec<usize>> = Vec::new();
    let mut cur_block: Vec<usize> = Vec::new();
    for (idx, seg) in segments.iter().enumerate() {
        if seg.discont_before && !cur_block.is_empty() {
            blocks.push(cur_block);
            cur_block = Vec::new();
        }
        cur_block.push(idx);
    }
    if !cur_block.is_empty() {
        blocks.push(cur_block);
    }

    if blocks.len() <= 1 && !segments.iter().any(|s| s.ad_named) {
        return CleanHlsResult {
            playlist: raw.to_string(),
            removed_segments: 0,
            removed_seconds: 0.0,
        };
    }

    // Tìm dir_prefix phổ biến nhất (thuộc phần phim chính)
    let mut dir_counts: std::collections::HashMap<&str, usize> = std::collections::HashMap::new();
    for seg in &segments {
        if !seg.ad_named {
            *dir_counts.entry(seg.dir_prefix.as_str()).or_insert(0) += 1;
        }
    }
    let main_dir = dir_counts
        .into_iter()
        .max_by_key(|(_, c)| *c)
        .map(|(d, _)| d.to_string())
        .unwrap_or_default();
    let has_aes_movie = segments
        .iter()
        .any(|s| s.key_line.to_ascii_uppercase().contains("METHOD=AES-128"));

    let mut drop_block = vec![false; blocks.len()];
    let single_block = blocks.len() <= 1;
    if !single_block {
        for (b_idx, blk) in blocks.iter().enumerate() {
            let blk_secs: f64 = blk.iter().map(|&i| segments[i].duration).sum();
            let any_ad_name = blk.iter().any(|&i| segments[i].ad_named);
            let all_method_none = blk.iter().all(|&i| segments[i].method_none);
            let foreign_dir = !main_dir.is_empty()
                && blk.iter().all(|&i| {
                    !segments[i].dir_prefix.is_empty() && segments[i].dir_prefix != main_dir
                });

            if (any_ad_name && blk.len() <= 24 && blk_secs <= 90.0)
                || (has_aes_movie && all_method_none && blk.len() <= 24 && blk_secs <= 90.0)
                || (all_method_none && foreign_dir && blk.len() <= 24 && blk_secs <= 90.0)
                || (foreign_dir && blk.len() <= 16 && blk_secs <= 65.0)
            {
                drop_block[b_idx] = true;
            }
        }
    }

    let mut removed_segments = 0usize;
    let mut removed_seconds = 0.0f64;
    let mut kept_segments = 0usize;
    let mut out_lines = header_lines;
    if drop_block.first().copied().unwrap_or(false) {
        out_lines.retain(|l| !l.starts_with("#EXT-X-KEY:") && !l.starts_with("#EXT-X-MAP:"));
    }
    let mut emitted_key = out_lines
        .iter()
        .rev()
        .find(|l| l.starts_with("#EXT-X-KEY:"))
        .cloned()
        .unwrap_or_default();
    let mut emitted_map = out_lines
        .iter()
        .rev()
        .find(|l| l.starts_with("#EXT-X-MAP:"))
        .cloned()
        .unwrap_or_default();
    let mut last_kept_block: Option<usize> = None;

    for (b_idx, blk) in blocks.iter().enumerate() {
        if drop_block[b_idx] {
            for &i in blk {
                removed_segments += 1;
                removed_seconds += segments[i].duration;
            }
            continue;
        }

        let need_discont = match last_kept_block {
            Some(prev) => prev + 1 == b_idx && segments[blk[0]].discont_before,
            None => false,
        };
        if need_discont {
            out_lines.push("#EXT-X-DISCONTINUITY".to_string());
        }

        for &i in blk {
            let seg = &segments[i];
            if single_block && seg.ad_named {
                removed_segments += 1;
                removed_seconds += seg.duration;
                continue;
            }
            kept_segments += 1;
            if !seg.key_line.is_empty() && seg.key_line != emitted_key {
                let redundant_none = !has_aes_movie && seg.method_none;
                let has_key_in_meta = seg.meta_lines.iter().any(|l| l.starts_with("#EXT-X-KEY:"));
                if !redundant_none && !has_key_in_meta {
                    out_lines.push(if !seg.key_line.is_empty() {
                        seg.key_line.clone()
                    } else {
                        seg.raw_key_line.clone()
                    });
                }
                emitted_key = seg.key_line.clone();
            }
            if !seg.map_line.is_empty() && seg.map_line != emitted_map {
                let has_map_in_meta = seg.meta_lines.iter().any(|l| l.starts_with("#EXT-X-MAP:"));
                if !has_map_in_meta {
                    out_lines.push(if !seg.map_line.is_empty() {
                        seg.map_line.clone()
                    } else {
                        seg.raw_map_line.clone()
                    });
                }
                emitted_map = seg.map_line.clone();
            }
            for meta in &seg.meta_lines {
                if meta.starts_with("#EXT-X-KEY:") {
                    emitted_key = meta.clone();
                } else if meta.starts_with("#EXT-X-MAP:") {
                    emitted_map = meta.clone();
                }
                out_lines.push(meta.clone());
            }
            out_lines.push(if seg.resolved_uri.is_empty() {
                seg.raw_uri.clone()
            } else {
                seg.resolved_uri.clone()
            });
        }
        last_kept_block = Some(b_idx);
    }

    if kept_segments == 0 {
        return CleanHlsResult {
            playlist: raw.to_string(),
            removed_segments: 0,
            removed_seconds: 0.0,
        };
    }

    out_lines.extend(footer_lines);
    CleanHlsResult {
        playlist: out_lines.join("\n"),
        removed_segments,
        removed_seconds,
    }
}

/// Resolves every segment URI and `#EXT-X-KEY`/`#EXT-X-MAP` `URI="..."` in a media playlist
/// to an absolute URL so local `file://` playlists can fetch remote HTTPS segments cleanly.
pub fn absolutize_playlist(raw: &str, playlist_url: &str) -> String {
    let base = Url::parse(playlist_url).ok();
    raw.split('\n')
        .map(|l| {
            let t = l.trim_end_matches('\r').trim();
            if t.is_empty() {
                String::new()
            } else if t.starts_with("#EXT-X-KEY:") || t.starts_with("#EXT-X-MAP:") {
                resolve_attr_uri(t, base.as_ref())
            } else if t.starts_with('#') {
                t.to_string()
            } else {
                resolve_uri(base.as_ref(), t)
            }
        })
        .filter(|l| !l.is_empty())
        .collect::<Vec<_>>()
        .join("\n")
}

/// Picks the highest-bandwidth variant URL from an HLS master playlist.
pub fn pick_best_variant_url(master: &str, master_url: &str) -> Option<String> {
    if !master.contains("#EXT-X-STREAM-INF") {
        return None;
    }
    let base = Url::parse(master_url).ok();
    let lines: Vec<&str> = master
        .split('\n')
        .map(|l| l.trim_end_matches('\r').trim())
        .collect();
    let mut best: Option<(u64, String)> = None;
    let mut last_uri: Option<String> = None;
    let mut pending_bw: Option<u64> = None;

    for line in lines {
        if line.is_empty() {
            continue;
        }
        if line.starts_with("#EXT-X-STREAM-INF:") {
            let attrs = line.trim_start_matches("#EXT-X-STREAM-INF:");
            let bw = attrs
                .split(',')
                .find_map(|part| {
                    let p = part.trim();
                    p.strip_prefix("BANDWIDTH=")
                        .or_else(|| p.strip_prefix("AVERAGE-BANDWIDTH="))
                        .and_then(|v| v.parse::<u64>().ok())
                })
                .unwrap_or(0);
            pending_bw = Some(bw);
            continue;
        }
        if line.starts_with('#') {
            continue;
        }
        let abs = resolve_uri(base.as_ref(), line);
        if let Some(bw) = pending_bw.take() {
            if best.as_ref().is_none_or(|(cur, _)| bw >= *cur) {
                best = Some((bw, abs.clone()));
            }
        }
        last_uri = Some(abs);
    }

    best.map(|(_, u)| u).or(last_uri)
}

fn fnv1a_64(input: &str) -> u64 {
    let mut h: u64 = 0xcbf29ce484222325;
    for b in input.as_bytes() {
        h ^= *b as u64;
        h = h.wrapping_mul(0x100000001b3);
    }
    h
}

fn prune_old_hls_files(dir: &Path, keep: usize) {
    let Ok(rd) = std::fs::read_dir(dir) else {
        return;
    };
    let mut entries: Vec<(std::time::SystemTime, PathBuf)> = rd
        .flatten()
        .filter_map(|e| {
            let p = e.path();
            if p.extension().and_then(|x| x.to_str()) != Some("m3u8") {
                return None;
            }
            let mt = e.metadata().and_then(|m| m.modified()).ok()?;
            Some((mt, p))
        })
        .collect();
    if entries.len() <= keep {
        return;
    }
    entries.sort_by_key(|(t, _)| *t);
    let to_remove = entries.len().saturating_sub(keep);
    for (_, p) in entries.into_iter().take(to_remove) {
        let _ = std::fs::remove_file(p);
    }
}

/// Fetches an HLS URL (following master playlists to highest-bandwidth variant),
/// strips ad segments with `clean_playlist`, resolves all URIs to absolute URLs,
/// and writes a local `.m3u8` file suitable for direct `libmpv` playback.
pub async fn fetch_and_clean_hls_to_file(
    client: &reqwest::Client,
    url: &str,
    headers: &HashMap<String, String>,
    cache_root: &Path,
) -> Result<PreparedHlsResult, String> {
    let target = url.trim();
    if target.is_empty() {
        return Err("URL HLS rỗng".to_string());
    }

    let build_req = |u: &str| {
        let mut req = client.get(u).timeout(Duration::from_secs(4));
        for (k, v) in headers {
            if !k.trim().is_empty() && !v.trim().is_empty() {
                req = req.header(k.as_str(), v.as_str());
            }
        }
        req
    };

    let resp = build_req(target)
        .send()
        .await
        .map_err(|e| format!("Không tải được playlist HLS: {e}"))?;
    if !resp.status().is_success() {
        return Err(format!("HLS HTTP {}", resp.status().as_u16()));
    }
    let first_url = resp.url().to_string();
    let first_text = resp
        .text()
        .await
        .map_err(|e| format!("Đọc playlist HLS lỗi: {e}"))?;

    let (resolved_url, media_text) =
        if let Some(var_url) = pick_best_variant_url(&first_text, &first_url) {
            let vresp = build_req(&var_url)
                .send()
                .await
                .map_err(|e| format!("Không tải được variant HLS: {e}"))?;
            if !vresp.status().is_success() {
                return Err(format!("Variant HLS HTTP {}", vresp.status().as_u16()));
            }
            let v_final = vresp.url().to_string();
            let v_text = vresp
                .text()
                .await
                .map_err(|e| format!("Đọc variant HLS lỗi: {e}"))?;
            (v_final, v_text)
        } else {
            (first_url, first_text)
        };

    if !media_text.contains("#EXTINF:") {
        return Err("Nội dung không phải HLS media playlist".to_string());
    }

    let cleaned = clean_playlist(&media_text, &resolved_url);
    let final_playlist = if cleaned.removed_segments > 0 {
        cleaned.playlist
    } else {
        absolutize_playlist(&media_text, &resolved_url)
    };

    let hls_dir = cache_root.join("hls_clean");
    std::fs::create_dir_all(&hls_dir)
        .map_err(|e| format!("Không tạo được thư mục hls_clean: {e}"))?;
    prune_old_hls_files(&hls_dir, 30);

    let file_name = format!("{:016x}.m3u8", fnv1a_64(&resolved_url));
    let out_path = hls_dir.join(file_name);
    std::fs::write(&out_path, final_playlist.as_bytes())
        .map_err(|e| format!("Không ghi được file m3u8 sạch: {e}"))?;

    let path_str = out_path.to_string_lossy().to_string();
    let local_url = Url::from_file_path(&out_path)
        .map(|u| u.to_string())
        .unwrap_or_else(|_| format!("file://{path_str}"));

    Ok(PreparedHlsResult {
        local_url,
        local_path: path_str,
        resolved_url,
        removed_segments: cleaned.removed_segments,
        removed_seconds: cleaned.removed_seconds,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_clean_playlist_strips_method_none_ads_and_restores_aes128_and_map() {
        let mut lines = vec![
            "#EXTM3U".to_string(),
            "#EXT-X-VERSION:6".to_string(),
            "#EXT-X-PLAYLIST-TYPE:VOD".to_string(),
            "#EXT-X-TARGETDURATION:6".to_string(),
            r#"#EXT-X-KEY:METHOD=AES-128,URI="https://cdn.example.com/key.bin""#.to_string(),
            r#"#EXT-X-MAP:URI="https://cdn.example.com/init.mp4""#.to_string(),
        ];
        for i in 0..12 {
            lines.push("#EXTINF:6.0,".to_string());
            lines.push(format!("https://cdn.example.com/movie/seg_{i}.ts"));
        }
        lines.push("#EXT-X-DISCONTINUITY".to_string());
        lines.push("#EXT-X-KEY:METHOD=NONE".to_string());
        lines.push("#EXTINF:5.0,".to_string());
        lines.push("https://cdn.example.com/convertv7/ad_1.ts".to_string());
        lines.push("#EXTINF:5.0,".to_string());
        lines.push("https://cdn.example.com/convertv7/ad_2.ts".to_string());
        lines.push("#EXT-X-DISCONTINUITY".to_string());
        lines
            .push(r#"#EXT-X-KEY:METHOD=AES-128,URI="https://cdn.example.com/key.bin""#.to_string());
        for i in 12..24 {
            lines.push("#EXTINF:6.0,".to_string());
            lines.push(format!("https://cdn.example.com/movie/seg_{i}.ts"));
        }
        lines.push("#EXT-X-ENDLIST".to_string());

        let res = clean_playlist(&lines.join("\n"), "https://cdn.example.com/index.m3u8");
        assert_eq!(res.removed_segments, 2);
        assert!((res.removed_seconds - 10.0).abs() < 0.01);
        assert!(!res.playlist.contains("METHOD=NONE"));
        assert!(!res.playlist.contains("convertv7/ad_"));
        assert!(res
            .playlist
            .contains(r#"#EXT-X-KEY:METHOD=AES-128,URI="https://cdn.example.com/key.bin""#));
        assert!(res
            .playlist
            .contains(r#"#EXT-X-MAP:URI="https://cdn.example.com/init.mp4""#));
        assert!(res.playlist.contains("seg_12.ts"));
    }

    #[test]
    fn test_clean_playlist_single_block_keeps_movie_and_drops_preroll_ad_key() {
        let mut single_lines = vec!["#EXTM3U".to_string(), "#EXT-X-TARGETDURATION:6".to_string()];
        for i in 0..5 {
            single_lines.push("#EXTINF:6.0,".to_string());
            single_lines.push(format!("https://cdn.example.com/movie/seg_{i}.ts"));
        }
        single_lines.push("#EXTINF:5.0,".to_string());
        single_lines.push("https://cdn.example.com/convertv7/ad_1.ts".to_string());
        single_lines.push("#EXTINF:6.0,".to_string());
        single_lines.push("https://cdn.example.com/movie/seg_5.ts".to_string());
        single_lines.push("#EXT-X-ENDLIST".to_string());
        let res = clean_playlist(
            &single_lines.join("\n"),
            "https://cdn.example.com/index.m3u8",
        );
        assert_eq!(res.removed_segments, 1);
        assert!(res.playlist.contains("seg_0.ts"));
        assert!(res.playlist.contains("seg_5.ts"));
        assert!(!res.playlist.contains("convertv7/ad_1.ts"));

        let mut pre_lines = vec![
            "#EXTM3U".to_string(),
            "#EXT-X-KEY:METHOD=NONE".to_string(),
            "#EXTINF:5.0,".to_string(),
            "https://cdn.example.com/ads/pre_1.ts".to_string(),
            "#EXT-X-DISCONTINUITY".to_string(),
            r#"#EXT-X-KEY:METHOD=AES-128,URI="https://cdn.example.com/real.key""#.to_string(),
        ];
        for i in 0..6 {
            pre_lines.push("#EXTINF:6.0,".to_string());
            pre_lines.push(format!("https://cdn.example.com/movie/m_{i}.ts"));
        }
        pre_lines.push("#EXT-X-ENDLIST".to_string());
        let res2 = clean_playlist(&pre_lines.join("\n"), "https://cdn.example.com/index.m3u8");
        assert_eq!(res2.removed_segments, 1);
        assert!(!res2.playlist.contains("METHOD=NONE"));
        assert!(res2.playlist.contains("real.key"));
        assert!(res2.playlist.contains("m_0.ts"));

        // Phim chính chứa `/ad/` dài hơn 90s không bị cắt nhầm
        let mut long_ad_path = vec![
            "#EXTM3U".to_string(),
            "#EXTINF:5.0,".to_string(),
            "https://cdn.example.com/intro/0.ts".to_string(),
            "#EXT-X-DISCONTINUITY".to_string(),
        ];
        for i in 0..20 {
            long_ad_path.push("#EXTINF:6.0,".to_string());
            long_ad_path.push(format!("https://cdn.example.com/ad/movie_{i}.ts"));
        }
        long_ad_path.push("#EXT-X-ENDLIST".to_string());
        let res3 = clean_playlist(
            &long_ad_path.join("\n"),
            "https://cdn.example.com/index.m3u8",
        );
        assert_eq!(res3.removed_segments, 0);
        assert!(res3.playlist.contains("movie_19.ts"));
    }

    #[test]
    fn test_clean_playlist_strips_kkphim_convertv9_and_hashed_v9_ads() {
        let mut lines = vec![
            "#EXTM3U".to_string(),
            "#EXT-X-VERSION:3".to_string(),
            "#EXT-X-TARGETDURATION:6".to_string(),
        ];
        for i in 0..10 {
            lines.push("#EXTINF:3.5,".to_string());
            lines.push(format!("movie_{i}.ts"));
        }
        // 6 convertv9 segments separated by double discontinuity tags (real phimapi pattern)
        for i in 0..6 {
            lines.push("#EXT-X-DISCONTINUITY".to_string());
            lines.push("#EXTINF:3.8,".to_string());
            lines.push(format!("convertv9/ad_{i}.ts"));
            lines.push("#EXT-X-DISCONTINUITY".to_string());
        }
        for i in 10..20 {
            lines.push("#EXTINF:3.5,".to_string());
            lines.push(format!("movie_{i}.ts"));
        }
        // 9 mid-roll /v9/<32-hex>/segment_XXXX.ts METHOD=NONE segments
        lines.push("#EXT-X-DISCONTINUITY".to_string());
        lines.push("#EXT-X-KEY:METHOD=NONE".to_string());
        for i in 1..=9 {
            lines.push("#EXTINF:4.0,".to_string());
            lines.push(format!(
                "/v9/d3b54219ece57fa7c8af6d2076384ce0/segment_{i:04}.ts"
            ));
        }
        lines.push("#EXT-X-DISCONTINUITY".to_string());
        for i in 20..30 {
            lines.push("#EXTINF:3.5,".to_string());
            lines.push(format!("movie_{i}.ts"));
        }
        lines.push("#EXT-X-ENDLIST".to_string());

        let base = "https://a.kvp1202.com/20261223/NEuV4mPQ/3500kb/hls/index.m3u8";
        let res = clean_playlist(&lines.join("\n"), base);
        assert_eq!(
            res.removed_segments, 15,
            "expected 6 + 9 ad segments removed"
        );
        assert!(!res.playlist.contains("convertv9/"));
        assert!(!res.playlist.contains("d3b54219ece57fa7c8af6d2076384ce0"));
        assert!(!res.playlist.contains("METHOD=NONE"));
        assert!(res
            .playlist
            .contains("https://a.kvp1202.com/20261223/NEuV4mPQ/3500kb/hls/movie_0.ts"));
        assert!(res
            .playlist
            .contains("https://a.kvp1202.com/20261223/NEuV4mPQ/3500kb/hls/movie_29.ts"));
    }

    #[test]
    fn test_pick_best_variant_url_selects_highest_bandwidth() {
        let master = "#EXTM3U\n\
#EXT-X-STREAM-INF:BANDWIDTH=1200000,RESOLUTION=854x480\n\
480p/index.m3u8\n\
#EXT-X-STREAM-INF:BANDWIDTH=3500000,RESOLUTION=1920x960\n\
3500kb/hls/index.m3u8\n\
#EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1280x720\n\
720p/index.m3u8\n";
        let picked =
            pick_best_variant_url(master, "https://a.kvp1202.com/20261223/NEuV4mPQ/index.m3u8");
        assert_eq!(
            picked.as_deref(),
            Some("https://a.kvp1202.com/20261223/NEuV4mPQ/3500kb/hls/index.m3u8")
        );
    }
}
