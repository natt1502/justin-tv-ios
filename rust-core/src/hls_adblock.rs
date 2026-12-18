use serde::{Deserialize, Serialize};
use url::Url;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CleanHlsResult {
    pub playlist: String,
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
        || low.contains("convertv7")
        || low.contains("/promo")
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

            if (any_ad_name && blk.len() <= 16 && blk_secs <= 90.0)
                || (has_aes_movie && all_method_none && blk.len() <= 20 && blk_secs <= 90.0)
                || (foreign_dir && blk.len() <= 5 && blk_secs <= 32.0)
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
                let has_key_in_meta = seg.meta_lines.iter().any(|l| l.starts_with("#EXT-X-KEY:"));
                if !has_key_in_meta {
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
        let res3 = clean_playlist(&long_ad_path.join("\n"), "https://cdn.example.com/index.m3u8");
        assert_eq!(res3.removed_segments, 0);
        assert!(res3.playlist.contains("movie_19.ts"));
    }
}
