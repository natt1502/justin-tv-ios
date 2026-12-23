use std::time::Duration;

use serde::{Deserialize, Serialize};
use serde_json::Value;

const SKIP_TIMEOUT: Duration = Duration::from_millis(2500);
const SKIP_UA: &str = concat!(
    "Mozilla/5.0 (Linux; Android TV) JustinTV/",
    env!("CARGO_PKG_VERSION")
);

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct SkipSegment {
    #[serde(rename = "type")]
    pub kind: String,
    pub start: f64,
    pub end: f64,
}

fn parse_season_ep(video_id: &str, imdb_id: Option<&str>) -> Option<(String, i32, i32)> {
    let parts: Vec<&str> = video_id.split(':').collect();
    if parts.len() < 3 {
        return None;
    }
    let (tt, s_str, e_str) = if video_id.starts_with("tmdb:") && parts.len() >= 4 {
        (imdb_id?.trim().to_string(), parts[2], parts[3])
    } else if video_id.starts_with("tt") {
        (parts[0].to_string(), parts[1], parts[2])
    } else {
        return None;
    };
    if !tt.starts_with("tt") {
        return None;
    }
    let season = s_str.parse::<i32>().ok().filter(|&n| n > 0)?;
    let episode = e_str.parse::<i32>().ok().filter(|&n| n > 0)?;
    Some((tt, season, episode))
}

fn push_segment_obj(out: &mut Vec<SkipSegment>, kind: &str, obj: &Value) {
    let start = obj.get("start_sec").and_then(|v| v.as_f64()).or_else(|| {
        obj.get("start_ms")
            .and_then(|v| v.as_f64())
            .map(|ms| ms / 1000.0)
    });
    let end = obj
        .get("end_sec")
        .and_then(|v| v.as_f64())
        .or_else(|| {
            obj.get("end_ms")
                .and_then(|v| v.as_f64())
                .map(|ms| ms / 1000.0)
        })
        .unwrap_or(-1.0);
    if let Some(st) = start {
        if (kind == "credits" && end < 0.0) || end > st + 2.0 {
            out.push(SkipSegment {
                kind: kind.to_string(),
                start: st.max(0.0),
                end,
            });
        }
    }
}

pub fn parse_introdb_segments(val: &Value) -> Vec<SkipSegment> {
    let mut out = Vec::new();
    for (field, kind) in [("intro", "intro"), ("recap", "recap"), ("outro", "credits")] {
        if let Some(obj) = val.get(field).filter(|v| v.is_object()) {
            push_segment_obj(&mut out, kind, obj);
        }
    }
    out
}

pub fn parse_theintrodb_v2(val: &Value) -> Vec<SkipSegment> {
    let mut out = Vec::new();
    for (field, kind) in [
        ("intro", "intro"),
        ("recap", "recap"),
        ("credits", "credits"),
    ] {
        if let Some(arr) = val.get(field).and_then(|v| v.as_array()) {
            for item in arr {
                if item.is_object() {
                    push_segment_obj(&mut out, kind, item);
                }
            }
        }
    }
    out
}

pub async fn fetch_skip_segments(
    client: &reqwest::Client,
    video_id: &str,
    imdb_id: Option<&str>,
) -> Vec<SkipSegment> {
    let Some((tt, season, episode)) = parse_season_ep(video_id, imdb_id) else {
        return Vec::new();
    };

    // 1) Nguồn chính đã xác minh sống 200 OK: api.introdb.app/segments
    let primary_url =
        format!("https://api.introdb.app/segments?imdb_id={tt}&season={season}&episode={episode}");
    if let Ok(resp) = client
        .get(&primary_url)
        .header("User-Agent", SKIP_UA)
        .timeout(SKIP_TIMEOUT)
        .send()
        .await
    {
        if resp.status().is_success() {
            if let Ok(val) = resp.json::<Value>().await {
                let segs = parse_introdb_segments(&val);
                if !segs.is_empty() {
                    return segs;
                }
            }
        }
    }

    // 2) Nguồn dự phòng đã xác minh sống 200 OK: api.theintrodb.org/v2/media
    let fallback_url = format!(
        "https://api.theintrodb.org/v2/media?imdb_id={tt}&season={season}&episode={episode}"
    );
    if let Ok(resp) = client
        .get(&fallback_url)
        .header("User-Agent", SKIP_UA)
        .timeout(SKIP_TIMEOUT)
        .send()
        .await
    {
        if resp.status().is_success() {
            if let Ok(val) = resp.json::<Value>().await {
                return parse_theintrodb_v2(&val);
            }
        }
    }

    Vec::new()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_parse_introdb_and_theintrodb_v2_segments() {
        let introdb_sample = serde_json::json!({
            "imdb_id": "tt10919420",
            "season": 1,
            "episode": 1,
            "intro": { "start_sec": 45.0, "end_sec": 120.5 },
            "recap": null,
            "outro": { "start_ms": 3312000, "end_ms": 3582000 }
        });
        let segs1 = parse_introdb_segments(&introdb_sample);
        assert_eq!(segs1.len(), 2);
        assert_eq!(segs1[0].kind, "intro");
        assert!((segs1[0].start - 45.0).abs() < 0.01);
        assert_eq!(segs1[1].kind, "credits");
        assert!((segs1[1].start - 3312.0).abs() < 0.01);

        let v2_sample = serde_json::json!({
            "recap": [{ "start_ms": 0, "end_ms": 0 }],
            "credits": [{ "start_ms": 3312532, "end_ms": null }]
        });
        let segs2 = parse_theintrodb_v2(&v2_sample);
        assert_eq!(segs2.len(), 1);
        assert_eq!(segs2[0].kind, "credits");
        assert!(segs2[0].end < 0.0);

        assert_eq!(
            parse_season_ep("tmdb:93405:1:2", Some("tt10919420")),
            Some(("tt10919420".to_string(), 1, 2))
        );
        assert_eq!(parse_season_ep("tt1234567", None), None);
    }
}
