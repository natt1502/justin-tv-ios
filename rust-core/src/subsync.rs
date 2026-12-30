use std::cmp::Ordering;
use std::collections::HashSet;
use std::fs;
use std::path::Path;
use std::time::Duration;

use once_cell::sync::Lazy;
use regex::Regex;
use serde::{Deserialize, Serialize};

use crate::subtitles::norm_lang;

const X_MAX: usize = 4000;
const R_MAX: usize = 3000;
const PAIRS_MAX: usize = 20_000;
const STEP: f64 = 0.05;
const PEAKS: usize = 6;
const REF_TRIES: usize = 5;
const REF_MAX_BYTES: usize = 4 * 1024 * 1024;
const REF_BEHIND: f64 = 1e6;
const REF_AHEAD: f64 = 1e6;
const REF_RANGE: f64 = 300.0;
const REF_LOCAL: f64 = 600.0;

const SCALES: [f64; 7] = [
    1.0,
    25.0 / 23.976,
    23.976 / 25.0,
    24.0 / 23.976,
    23.976 / 24.0,
    25.0 / 24.0,
    24.0 / 25.0,
];

static RE_TIMING: Lazy<Regex> = Lazy::new(|| {
    Regex::new(
        r"^(?:(\d{1,2}):)?(\d{2}):(\d{2})[.,](\d{1,3})\s*-->\s*(?:(\d{1,2}):)?(\d{2}):(\d{2})[.,](\d{1,3})",
    )
    .expect("subsync timing regex")
});
static RE_MICRODVD: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"^\{(\d+)\}\{(\d+)\}(.*)$").expect("microdvd regex"));
static RE_TAG_ANGLE: Lazy<Regex> = Lazy::new(|| Regex::new(r"<[^>]*>").expect("angle tag regex"));
static RE_TAG_BRACE: Lazy<Regex> = Lazy::new(|| Regex::new(r"\{[^}]*\}").expect("brace tag regex"));

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SyncCue {
    pub start: f64,
    pub end: f64,
    pub text: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct SyncCandidate {
    pub url: String,
    #[serde(default)]
    pub lang: String,
    #[serde(default)]
    pub source: String,
    #[serde(default)]
    pub is_hash_match: bool,
    #[serde(default)]
    pub release_hint: Option<String>,
    #[serde(default)]
    pub label: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct SubAutoSyncRequest {
    pub current_url: String,
    #[serde(default)]
    pub current_lang: String,
    #[serde(default)]
    pub playhead_sec: f64,
    #[serde(default)]
    pub filename: Option<String>,
    #[serde(default)]
    pub video_fps: Option<f64>,
    #[serde(default)]
    pub out_path: Option<String>,
    #[serde(default)]
    pub candidates: Vec<SyncCandidate>,
    #[serde(default)]
    pub reference_cues: Vec<SyncCue>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SubAutoSyncResult {
    pub status: String,
    pub delay_sec: f64,
    pub scale: f64,
    pub score: f32,
    pub by_words: bool,
    pub speed_adjusted: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub reference_label: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub synced_path: Option<String>,
}

impl SubAutoSyncResult {
    fn empty(status: &str) -> Self {
        Self {
            status: status.to_string(),
            delay_sec: 0.0,
            scale: 1.0,
            score: 0.0,
            by_words: false,
            speed_adjusted: false,
            reference_label: None,
            synced_path: None,
        }
    }
}

#[derive(Debug, Clone)]
struct WLine {
    s: f64,
    e: f64,
    w: Vec<u32>,
    n: usize,
}

#[derive(Debug, Clone, Copy)]
struct Cand {
    r: f64,
    f: f64,
    d: f64,
}

#[derive(Debug, Clone, Copy, Default)]
struct TimingAns {
    best: Option<Cand>,
    second: Option<Cand>,
    z: f64,
    ok: bool,
    local: bool,
}

#[derive(Debug, Clone, Copy)]
struct RefAns {
    ci: usize,
    ok: bool,
    f: f64,
    d: f64,
    r: f64,
    m: f64,
}

struct SyncCtx {
    center: f64,
    behind: f64,
    ahead: f64,
    range: f64,
    x: Vec<WLine>,
    r: Vec<WLine>,
}

pub fn decode_sub_bytes(bytes: &[u8]) -> String {
    if bytes.starts_with(&[0xEF, 0xBB, 0xBF]) {
        return String::from_utf8_lossy(&bytes[3..]).into_owned();
    }
    if bytes.starts_with(&[0xFF, 0xFE]) && bytes.len() >= 2 {
        let u16s: Vec<u16> = bytes[2..]
            .as_chunks::<2>()
            .0
            .iter()
            .map(|&c| u16::from_le_bytes(c))
            .collect();
        return String::from_utf16_lossy(&u16s);
    }
    if bytes.starts_with(&[0xFE, 0xFF]) && bytes.len() >= 2 {
        let u16s: Vec<u16> = bytes[2..]
            .as_chunks::<2>()
            .0
            .iter()
            .map(|&c| u16::from_be_bytes(c))
            .collect();
        return String::from_utf16_lossy(&u16s);
    }
    if let Ok(utf8) = std::str::from_utf8(bytes) {
        return utf8.to_string();
    }
    // Latin-1 fallback (1:1 byte to Unicode scalar)
    bytes.iter().map(|&b| b as char).collect()
}

fn strip_sub_tags(raw: &str) -> String {
    if raw.contains("{\\p1}")
        || raw.contains("{\\p2}")
        || raw.contains("{\\p3}")
        || raw.contains("{\\p4}")
    {
        return String::new();
    }
    let no_brace = RE_TAG_BRACE.replace_all(raw, "");
    let no_angle = RE_TAG_ANGLE.replace_all(&no_brace, "");
    no_angle
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&nbsp;", " ")
        .trim()
        .to_string()
}

fn parse_ass_time(raw: &str) -> Option<f64> {
    let mut parts = raw.trim().split(':');
    let h: f64 = parts.next()?.parse().ok()?;
    let m: f64 = parts.next()?.parse().ok()?;
    let s: f64 = parts.next()?.replace(',', ".").parse().ok()?;
    Some(h * 3600.0 + m * 60.0 + s)
}

fn parse_timing_pair(line: &str) -> Option<(f64, f64)> {
    let caps = RE_TIMING.captures(line.trim())?;
    let parse_ms = |raw: &str| -> f64 {
        let mut s = raw.to_string();
        while s.len() < 3 {
            s.push('0');
        }
        s.parse::<f64>().unwrap_or(0.0) / 1000.0
    };
    let h1: f64 = caps
        .get(1)
        .and_then(|m| m.as_str().parse().ok())
        .unwrap_or(0.0);
    let m1: f64 = caps.get(2)?.as_str().parse().ok()?;
    let s1: f64 = caps.get(3)?.as_str().parse().ok()?;
    let ms1 = parse_ms(caps.get(4)?.as_str());

    let h2: f64 = caps
        .get(5)
        .and_then(|m| m.as_str().parse().ok())
        .unwrap_or(0.0);
    let m2: f64 = caps.get(6)?.as_str().parse().ok()?;
    let s2: f64 = caps.get(7)?.as_str().parse().ok()?;
    let ms2 = parse_ms(caps.get(8)?.as_str());

    let start = h1 * 3600.0 + m1 * 60.0 + s1 + ms1;
    let end = h2 * 3600.0 + m2 * 60.0 + s2 + ms2;
    (end > start).then_some((start, end))
}

pub fn parse_timed_cues(raw: &str) -> Vec<SyncCue> {
    let no_bom = raw.trim_start_matches('\u{FEFF}');
    let normalized = no_bom.replace("\r\n", "\n").replace('\r', "\n");

    // 1) ASS / SSA
    if normalized.contains("[Events]") && normalized.contains("Dialogue:") {
        let mut cues = Vec::new();
        for line in normalized.lines() {
            let trimmed = line.trim();
            let Some(payload) = trimmed.strip_prefix("Dialogue:") else {
                continue;
            };
            let parts: Vec<&str> = payload.splitn(10, ',').collect();
            if parts.len() < 10 {
                continue;
            }
            let (Some(start), Some(end)) = (parse_ass_time(parts[1]), parse_ass_time(parts[2]))
            else {
                continue;
            };
            if end <= start {
                continue;
            }
            let text = strip_sub_tags(
                &parts[9]
                    .replace("\\N", "\n")
                    .replace("\\n", "\n")
                    .replace("\\h", " "),
            );
            if !text.is_empty() {
                cues.push(SyncCue { start, end, text });
            }
        }
        if !cues.is_empty() {
            cues.sort_by(|a, b| a.start.partial_cmp(&b.start).unwrap_or(Ordering::Equal));
            return cues;
        }
    }

    let lines: Vec<&str> = normalized.lines().collect();

    // 2) MicroDVD `{start}{end}text`
    if let Some(first_non_empty) = lines.iter().map(|l| l.trim()).find(|l| !l.is_empty()) {
        if RE_MICRODVD.is_match(first_non_empty) {
            let mut fps = 23.976f64;
            let mut cues = Vec::new();
            for line in &lines {
                let Some(caps) = RE_MICRODVD.captures(line.trim()) else {
                    continue;
                };
                let (Ok(sf), Ok(ef)) = (caps[1].parse::<u64>(), caps[2].parse::<u64>()) else {
                    continue;
                };
                let raw_text = caps[3].trim();
                if sf <= 1 && ef <= 1 {
                    if let Ok(parsed_fps) = raw_text.parse::<f64>() {
                        if (15.0..=60.0).contains(&parsed_fps) {
                            fps = parsed_fps;
                            continue;
                        }
                    }
                }
                let text = strip_sub_tags(&raw_text.replace('|', "\n"));
                if text.is_empty() {
                    continue;
                }
                let start = sf as f64 / fps;
                let end = (ef as f64 / fps).max(start + 0.25);
                cues.push(SyncCue { start, end, text });
            }
            if !cues.is_empty() {
                cues.sort_by(|a, b| a.start.partial_cmp(&b.start).unwrap_or(Ordering::Equal));
                return cues;
            }
        }
    }

    // 3) SRT / WebVTT
    let mut cues = Vec::new();
    let mut i = 0usize;
    while i < lines.len() {
        let line = lines[i].trim();
        if let Some((start, end)) = parse_timing_pair(line) {
            i += 1;
            let mut body_lines = Vec::new();
            while i < lines.len() {
                let cur = lines[i].trim();
                if cur.is_empty() {
                    i += 1;
                    break;
                }
                if parse_timing_pair(cur).is_some()
                    || (cur.chars().all(|c| c.is_ascii_digit())
                        && lines
                            .get(i + 1)
                            .is_some_and(|nx| parse_timing_pair(nx).is_some()))
                {
                    break;
                }
                let cleaned = strip_sub_tags(cur);
                if !cleaned.is_empty() {
                    body_lines.push(cleaned);
                }
                i += 1;
            }
            let text = body_lines.join("\n").trim().to_string();
            if !text.is_empty() {
                cues.push(SyncCue { start, end, text });
            }
        } else {
            i += 1;
        }
    }
    cues.sort_by(|a, b| a.start.partial_cmp(&b.start).unwrap_or(Ordering::Equal));
    cues
}

fn words_of(text: &str) -> (Vec<u32>, usize) {
    let mut words = Vec::with_capacity(16);
    let mut h: u32 = 2_166_136_261;
    let mut len = 0usize;
    let mut skip: Option<char> = None;

    for ch in text.chars() {
        if let Some(end_ch) = skip {
            if ch == end_ch {
                skip = None;
            }
            continue;
        }
        if ch == '<' {
            skip = Some('>');
            if len > 1 && words.len() < 64 {
                words.push(h);
            }
            h = 2_166_136_261;
            len = 0;
            continue;
        }
        if ch == '{' {
            skip = Some('}');
            if len > 1 && words.len() < 64 {
                words.push(h);
            }
            h = 2_166_136_261;
            len = 0;
            continue;
        }
        if ch.is_alphanumeric() {
            for lc in ch.to_lowercase() {
                let mut buf = [0u8; 4];
                for b in lc.encode_utf8(&mut buf).as_bytes() {
                    h = (h ^ (*b as u32)).wrapping_mul(16_777_619);
                }
                len += 1;
            }
        } else {
            if len > 1 && words.len() < 64 {
                words.push(h);
            }
            h = 2_166_136_261;
            len = 0;
        }
    }
    if len > 1 && words.len() < 64 {
        words.push(h);
    }
    let total = words.len();
    words.sort_unstable();
    words.dedup();
    (words, total)
}

fn inter_of(a: &[u32], b: &[u32]) -> usize {
    let (mut i, mut k, mut n) = (0usize, 0usize, 0usize);
    while i < a.len() && k < b.len() {
        match a[i].cmp(&b[k]) {
            Ordering::Equal => {
                n += 1;
                i += 1;
                k += 1;
            }
            Ordering::Less => i += 1,
            Ordering::Greater => k += 1,
        }
    }
    n
}

fn apart(f1: f64, d1: f64, f2: f64, d2: f64, t0: f64, t1: f64) -> bool {
    (t0 * (f1 - f2) + d1 - d2).abs() > 1.5 || (t1 * (f1 - f2) + d1 - d2).abs() > 1.5
}

fn x_span(ctx: &SyncCtx) -> (f64, f64) {
    let lo = ctx.center - ctx.behind;
    let hi = ctx.center + ctx.ahead;
    let mut t0 = f64::INFINITY;
    let mut t1 = f64::NEG_INFINITY;
    for l in &ctx.x {
        if l.e > lo - ctx.range - 80.0 && l.s < hi + ctx.range + 80.0 {
            if l.s < t0 {
                t0 = l.s;
            }
            if l.e > t1 {
                t1 = l.e;
            }
        }
    }
    if t0 > t1 {
        (ctx.center, ctx.center)
    } else {
        (t0, t1)
    }
}

fn build_wlines(
    cues: &[SyncCue],
    max_lines: usize,
    lo: Option<f64>,
    hi: Option<f64>,
) -> Vec<WLine> {
    let mut out = Vec::with_capacity(cues.len().min(max_lines));
    for c in cues {
        if out.len() >= max_lines {
            break;
        }
        if let (Some(l), Some(h)) = (lo, hi) {
            if c.end < l || c.start > h {
                continue;
            }
        }
        let (w, n) = words_of(&c.text);
        out.push(WLine {
            s: c.start,
            e: c.end,
            w,
            n,
        });
    }
    out.sort_by(|a, b| a.s.partial_cmp(&b.s).unwrap_or(Ordering::Equal));
    out
}

fn by_text(ctx: &SyncCtx) -> Option<(f64, f64)> {
    let lo_w = ctx.center - ctx.behind;
    let hi_w = ctx.center + ctx.ahead;
    let nrn = ctx
        .r
        .iter()
        .filter(|r| !r.w.is_empty() && r.e > lo_w && r.s < hi_w)
        .count();
    if nrn < 8 {
        return None;
    }

    let mut pairs: Vec<(f64, f64)> = Vec::new();
    for r in &ctx.r {
        if pairs.len() >= PAIRS_MAX {
            break;
        }
        if r.w.is_empty() || r.e <= lo_w || r.s >= hi_w || r.n < 3 {
            continue;
        }
        let lo = r.s / 1.05 - ctx.range - 10.0;
        let hi = r.s / 0.95 + ctx.range + 10.0;
        let start_idx = ctx.x.partition_point(|xl| xl.s < lo);
        for x in &ctx.x[start_idx..] {
            if x.s > hi || pairs.len() >= PAIRS_MAX {
                break;
            }
            if x.n < 2 {
                continue;
            }
            let inter = inter_of(&x.w, &r.w);
            if inter >= 2 {
                let union = r.w.len() + x.w.len() - inter;
                if union > 0 && (inter as f64 / union as f64) >= 0.6 {
                    pairs.push((x.s, r.s));
                }
            }
        }
    }
    if pairs.len() < 4 {
        return None;
    }

    let mut best = (0usize, 1.0f64, 0.0f64);
    let mut clusters: Vec<(usize, f64, f64)> = Vec::new();
    let mut ds: Vec<f64> = Vec::with_capacity(pairs.len());

    for &fs in &SCALES {
        ds.clear();
        for &(xs, rs) in &pairs {
            let v = rs - xs * fs;
            if v >= -ctx.range && v <= ctx.range {
                ds.push(v);
            }
        }
        ds.sort_by(|a, b| a.partial_cmp(b).unwrap_or(Ordering::Equal));
        let mut k = 0usize;
        for i in 0..ds.len() {
            while ds[i] - ds[k] > 0.6 {
                k += 1;
            }
            let m = i - k + 1;
            let mid = ds[k + (m >> 1)];
            clusters.push((m, fs, mid));
            if m > best.0 {
                best = (m, fs, mid);
            }
        }
    }

    let (t0, t1) = x_span(ctx);
    let mut second = 0usize;
    for &(cnt, fs, mid) in &clusters {
        if apart(fs, mid, best.1, best.2, t0, t1) && cnt > second {
            second = cnt;
        }
    }
    if best.0 >= 4 && (best.0 as f64) >= 2.5 * (second.max(1) as f64) {
        let rounded_d = (best.2 * 100.0).round() / 100.0;
        Some((rounded_d, best.1))
    } else {
        None
    }
}

struct TimingRef {
    rs: Vec<f64>,
    re: Vec<f64>,
    prefix: Vec<i32>,
    n_bins: usize,
    w0: f64,
    w1: f64,
}

impl TimingRef {
    fn cover(&self, a: f64, b: f64) -> f64 {
        let ia = ((a - self.w0) / STEP).clamp(0.0, self.n_bins as f64);
        let ib = ((b - self.w0) / STEP).clamp(0.0, self.n_bins as f64);
        if ib <= ia {
            return 0.0;
        }
        (self.prefix[ib as usize] - self.prefix[ia as usize]) as f64 * STEP
    }

    fn near(arr: &[f64], v: f64) -> bool {
        if arr.is_empty() {
            return false;
        }
        let idx = arr.partition_point(|&x| x < v);
        let a = arr
            .get(idx)
            .map(|&x| (x - v).abs())
            .unwrap_or(f64::INFINITY);
        let b = if idx > 0 {
            (arr[idx - 1] - v).abs()
        } else {
            f64::INFINITY
        };
        a.min(b) < 0.35
    }

    fn score(&self, xs: &[(f64, f64)], dd: f64) -> f64 {
        let mut ov = 0.0;
        let mut tot = 0.0;
        let mut hit = 0usize;
        let mut cnt = 0usize;
        for &(s0, e0) in xs {
            let s1 = s0 + dd;
            let e1 = e0 + dd;
            if e1 <= self.w0 || s1 >= self.w1 {
                continue;
            }
            tot += e1.min(self.w1) - s1.max(self.w0);
            ov += self.cover(s1, e1);
            cnt += 2;
            if Self::near(&self.rs, s1) {
                hit += 1;
            }
            if Self::near(&self.re, e1) {
                hit += 1;
            }
        }
        if tot < 20.0 || cnt == 0 {
            -1.0
        } else {
            0.35 * (ov / tot) + 0.65 * (hit as f64 / cnt as f64)
        }
    }
}

fn by_timing(ctx: &SyncCtx) -> TimingAns {
    let mut ans = TimingAns::default();
    let lo = ctx.center - ctx.behind;
    let hi = ctx.center + ctx.ahead;
    let rg = ctx.range;

    let mut rs = Vec::new();
    let mut re = Vec::new();
    let mut w0 = f64::INFINITY;
    let mut w1 = f64::NEG_INFINITY;
    for r in &ctx.r {
        if r.e > lo && r.s < hi {
            rs.push(r.s);
            re.push(r.e);
            if r.s < w0 {
                w0 = r.s;
            }
            if r.e > w1 {
                w1 = r.e;
            }
        }
    }
    if rs.len() < 6 || (w1 - w0) > 4.0 * 3600.0 || w1 <= w0 {
        return ans;
    }

    let n_bins = ((w1 - w0) / STEP).ceil() as usize + 1;
    let mut occ = vec![0i32; n_bins];
    for i in 0..rs.len() {
        let k0 = (((rs[i] - w0) / STEP).floor() as isize).clamp(0, (n_bins - 1) as isize) as usize;
        let k1 = (((re[i] - w0) / STEP).floor() as isize).clamp(0, (n_bins - 1) as isize) as usize;
        for slot in &mut occ[k0..=k1] {
            *slot = 1;
        }
    }
    let mut prefix = vec![0i32; n_bins + 1];
    for i in 0..n_bins {
        prefix[i + 1] = prefix[i] + occ[i];
    }
    rs.sort_by(|a, b| a.partial_cmp(b).unwrap_or(Ordering::Equal));
    re.sort_by(|a, b| a.partial_cmp(b).unwrap_or(Ordering::Equal));

    let tref = TimingRef {
        rs,
        re,
        prefix,
        n_bins,
        w0,
        w1,
    };

    let nd = (2.0 * rg / 0.2) as usize + 1;
    let (t0, t1) = x_span(ctx);
    let mut all_cands: Vec<Cand> = Vec::new();
    let mut best = Cand {
        r: -1.0,
        f: 1.0,
        d: 0.0,
    };
    let mut best_z = 0.0f64;
    let mut ov = vec![-1.0f64; nd];
    let mut xs: Vec<(f64, f64)> = Vec::with_capacity(ctx.x.len());

    for &fs in &SCALES {
        xs.clear();
        for x in &ctx.x {
            let a = x.s * fs;
            let b = x.e * fs;
            if b > tref.w0 - rg - 5.0 && a < tref.w1 + rg + 5.0 {
                xs.push((a, b));
            }
        }
        if xs.len() < 6 {
            continue;
        }

        let mut sum = 0.0;
        let mut sq = 0.0;
        let mut nv = 0usize;
        for (k, slot) in ov.iter_mut().enumerate() {
            let dd = -rg + k as f64 * 0.2;
            let mut o = 0.0;
            let mut tot = 0.0;
            for &(s0, e0) in &xs {
                let s1 = s0 + dd;
                let e1 = e0 + dd;
                if e1 <= tref.w0 || s1 >= tref.w1 {
                    continue;
                }
                tot += e1.min(tref.w1) - s1.max(tref.w0);
                o += tref.cover(s1, e1);
            }
            if tot >= 20.0 {
                let ratio = o / tot;
                *slot = ratio;
                sum += ratio;
                sq += ratio * ratio;
                nv += 1;
            } else {
                *slot = -1.0;
            }
        }
        if nv < 3 {
            continue;
        }
        let mean = sum / nv as f64;
        let sd = ((sq / nv as f64) - mean * mean).max(1e-9).sqrt();

        let mut peaks: Vec<usize> = Vec::with_capacity(PEAKS);
        for k in 0..nd {
            if ov[k] < 0.0 {
                continue;
            }
            let lo_q = k.saturating_sub(3);
            let hi_q = (k + 3).min(nd - 1);
            let is_top = (lo_q..=hi_q)
                .filter(|&q| q != k)
                .all(|q| ov[q] < ov[k] || (ov[q] == ov[k] && q > k));
            if !is_top {
                continue;
            }
            if peaks.len() < PEAKS {
                peaks.push(k);
            } else if let Some((wi, _)) = peaks
                .iter()
                .enumerate()
                .min_by(|a, b| ov[*a.1].partial_cmp(&ov[*b.1]).unwrap_or(Ordering::Equal))
            {
                if ov[k] > ov[peaks[wi]] {
                    peaks[wi] = k;
                }
            }
        }

        for p in peaks {
            let z = (ov[p] - mean) / sd;
            for step_i in 0..=16 {
                let fd = -rg + p as f64 * 0.2 - 0.4 + step_i as f64 * STEP;
                let sc = tref.score(&xs, fd);
                if sc < 0.0 {
                    continue;
                }
                all_cands.push(Cand {
                    r: sc,
                    f: fs,
                    d: fd,
                });
                if sc > best.r {
                    best = Cand {
                        r: sc,
                        f: fs,
                        d: fd,
                    };
                    best_z = z;
                }
            }
        }
    }

    if best.r < 0.0 {
        return ans;
    }

    let mut top: Vec<Cand> = Vec::with_capacity(3);
    for _ in 0..3 {
        let mut next_best: Option<Cand> = None;
        for &cand in &all_cands {
            let fresh = top.iter().all(|t| apart(cand.f, cand.d, t.f, t.d, t0, t1));
            if fresh && next_best.is_none_or(|b| cand.r > b.r) {
                next_best = Some(cand);
            }
        }
        match next_best {
            Some(c) => top.push(c),
            None => break,
        }
    }
    let second_cand = top.get(1).copied();
    let second_r = second_cand.map(|c| c.r).unwrap_or(0.0);
    let s2 = (best.r * 100.0).round() / 100.0;
    let margin = ((best.r - second_r) * 100.0).round() / 100.0;
    let ok = s2 >= 0.45 && margin >= 0.08 && (rg <= 60.0 || best_z >= 4.5);

    ans.best = Some(Cand {
        r: s2,
        f: best.f,
        d: (best.d * 100.0).round() / 100.0,
    });
    ans.second = second_cand;
    ans.z = best_z;
    ans.ok = ok;
    ans
}

fn match_ref(ctx: &mut SyncCtx) -> (bool, bool, f64, f64, f32, TimingAns) {
    if let Some((d, f)) = by_text(ctx) {
        return (true, true, d, f, 1.0, TimingAns::default());
    }
    let mut tm = by_timing(ctx);
    if tm.ok {
        let b = tm.best.unwrap();
        return (true, false, b.d, b.f, b.r as f32, tm);
    }

    let orig_b = ctx.behind;
    let orig_a = ctx.ahead;
    ctx.behind = REF_LOCAL;
    ctx.ahead = REF_LOCAL;

    let res = if let Some((d, f)) = by_text(ctx) {
        (true, true, d, f, 1.0, tm)
    } else {
        let mut lt = by_timing(ctx);
        let best_r_prev = tm.best.map(|c| c.r).unwrap_or(0.0);
        let best_r_loc = lt.best.map(|c| c.r).unwrap_or(0.0);
        let ok = lt.ok;
        if ok || best_r_loc > best_r_prev {
            lt.local = true;
            tm = lt;
        }
        let (d, f, sc) = tm
            .best
            .map(|c| (c.d, c.f, c.r as f32))
            .unwrap_or((0.0, 1.0, 0.0));
        (ok, false, d, f, sc, tm)
    };

    ctx.behind = orig_b;
    ctx.ahead = orig_a;
    res
}

fn agree(ctx: &SyncCtx, a: &RefAns, b: &RefAns) -> bool {
    let (t0, t1) = x_span(ctx);
    let points = [ctx.center, t0, t1];
    points
        .iter()
        .all(|&t| (t * (a.f - b.f) + a.d - b.d).abs() <= 0.5)
}

fn name_words(s: &str) -> Vec<String> {
    const SKIP: &[&str] = &[
        "mkv", "mp4", "avi", "srt", "sub", "ass", "ssa", "vtt", "www", "com", "org", "eng",
        "english", "en", "the", "and",
    ];
    let mut words = Vec::new();
    let mut cur = String::new();
    for ch in s.chars() {
        if ch.is_ascii_alphanumeric() {
            if cur.len() < 23 {
                cur.push(ch.to_ascii_lowercase());
            }
        } else {
            if (cur.len() >= 2 || (cur.len() == 1 && cur.as_bytes()[0].is_ascii_digit()))
                && !SKIP.contains(&cur.as_str())
                && !words.contains(&cur)
                && words.len() < 48
            {
                words.push(cur.clone());
            }
            cur.clear();
        }
    }
    if !cur.is_empty()
        && (cur.len() >= 2 || (cur.len() == 1 && cur.as_bytes()[0].is_ascii_digit()))
        && !SKIP.contains(&cur.as_str())
        && !words.contains(&cur)
        && words.len() < 48
    {
        words.push(cur);
    }
    words
}

fn rel_kind(name: &str) -> u8 {
    let words = name_words(name);
    let mut k = 0u8;
    for w in &words {
        if matches!(
            w.as_str(),
            "cam"
                | "hdcam"
                | "camrip"
                | "ts"
                | "hdts"
                | "telesync"
                | "tc"
                | "telecine"
                | "scr"
                | "dvdscr"
                | "screener"
                | "r5"
        ) {
            return 4;
        }
        if k == 0
            && matches!(
                w.as_str(),
                "bluray" | "bdrip" | "brrip" | "bdremux" | "remux" | "bd" | "uhd"
            )
        {
            k = 1;
        } else if k == 0
            && matches!(
                w.as_str(),
                "web" | "webrip" | "webdl" | "amzn" | "nf" | "dsnp" | "hmax" | "atvp"
            )
        {
            k = 2;
        } else if k == 0 && matches!(w.as_str(), "dvdrip" | "dvd" | "dvd5" | "dvd9") {
            k = 3;
        }
    }
    k
}

fn name_score(file: &str, rel: &str) -> f32 {
    if file.trim().is_empty() || rel.trim().is_empty() {
        return 0.0;
    }
    let a = name_words(file);
    let b = name_words(rel);
    if a.is_empty() || b.is_empty() {
        return 0.0;
    }
    let bset: HashSet<&str> = b.iter().map(String::as_str).collect();
    let common = a.iter().filter(|w| bset.contains(w.as_str())).count();
    let mut bonus = 0.0f32;
    if let Some((_, tail)) = file.rsplit_once('-') {
        if let Some(g) = name_words(tail).first() {
            if bset.contains(g.as_str()) {
                bonus = 0.25;
            }
        }
    }
    ((common as f32 / a.len() as f32) + bonus).min(1.0)
}

fn format_srt_ms(sec: f64) -> String {
    let ms_total = (sec.max(0.0) * 1000.0).round() as u64;
    let h = ms_total / 3_600_000;
    let m = (ms_total / 60_000) % 60;
    let s = (ms_total / 1_000) % 60;
    let ms = ms_total % 1_000;
    format!("{h:02}:{m:02}:{s:02},{ms:03}")
}

pub fn rewrite_synced_srt(cues: &[SyncCue], scale: f64, delay_sec: f64) -> String {
    let mut out = String::with_capacity(cues.len() * 64);
    for (idx, cue) in cues.iter().enumerate() {
        let s = (cue.start * scale + delay_sec).max(0.0);
        let e = (cue.end * scale + delay_sec).max(s + 0.2);
        out.push_str(&format!(
            "{}\n{} --> {}\n{}\n\n",
            idx + 1,
            format_srt_ms(s),
            format_srt_ms(e),
            cue.text.trim()
        ));
    }
    out
}

fn write_synced_file(
    out_path: &str,
    cues: &[SyncCue],
    scale: f64,
    delay_sec: f64,
) -> Option<String> {
    let path = Path::new(out_path);
    if let Some(parent) = path.parent() {
        let _ = fs::create_dir_all(parent);
    }
    let srt = rewrite_synced_srt(cues, scale, delay_sec);
    let tmp = path.with_extension("srt.tmp");
    if fs::write(&tmp, srt.as_bytes()).is_ok() && fs::rename(&tmp, path).is_ok() {
        Some(out_path.to_string())
    } else {
        let _ = fs::remove_file(&tmp);
        None
    }
}

async fn download_sub_text(client: &reqwest::Client, url: &str) -> Option<String> {
    let trimmed = url.trim();
    if trimmed.is_empty() {
        return None;
    }
    if let Some(rest) = trimmed.strip_prefix("file://") {
        let path_str = rest.strip_prefix("localhost").unwrap_or(rest);
        let bytes = fs::read(path_str).ok()?;
        if bytes.is_empty() || bytes.len() > REF_MAX_BYTES {
            return None;
        }
        return Some(decode_sub_bytes(&bytes));
    }
    let resp = client
        .get(trimmed)
        .timeout(Duration::from_secs(8))
        .send()
        .await
        .ok()?;
    if !resp.status().is_success() {
        return None;
    }
    let bytes = resp.bytes().await.ok()?;
    if bytes.is_empty() || bytes.len() > REF_MAX_BYTES {
        return None;
    }
    Some(decode_sub_bytes(&bytes))
}

pub fn sync_cues_against_reference(
    target_cues: &[SyncCue],
    ref_cues: &[SyncCue],
    playhead_sec: f64,
    range: f64,
) -> SubAutoSyncResult {
    if target_cues.len() < 10 {
        return SubAutoSyncResult::empty("no_sub");
    }
    if ref_cues.len() < 6 {
        return SubAutoSyncResult::empty("no_ref");
    }
    let lo = (playhead_sec - REF_BEHIND - range - 50.0) / 1.05;
    let hi = (playhead_sec + REF_AHEAD + range + 50.0) / 0.95;
    let mut ctx = SyncCtx {
        center: playhead_sec.max(0.0),
        behind: REF_BEHIND,
        ahead: REF_AHEAD,
        range,
        x: build_wlines(target_cues, X_MAX, Some(lo), Some(hi)),
        r: build_wlines(ref_cues, R_MAX, None, None),
    };
    let (ok, by_words, d, f, score, _) = match_ref(&mut ctx);
    if ok {
        SubAutoSyncResult {
            status: "ok".to_string(),
            delay_sec: d,
            scale: f,
            score,
            by_words,
            speed_adjusted: (f - 1.0).abs() > 0.0005,
            reference_label: None,
            synced_path: None,
        }
    } else {
        SubAutoSyncResult::empty("unsure")
    }
}

pub async fn auto_sync_subtitle(
    client: &reqwest::Client,
    req: SubAutoSyncRequest,
) -> SubAutoSyncResult {
    let Some(target_raw) = download_sub_text(client, &req.current_url).await else {
        return SubAutoSyncResult::empty("no_sub");
    };
    let target_cues = parse_timed_cues(&target_raw);
    if target_cues.len() < 10 {
        return SubAutoSyncResult::empty("no_sub");
    }

    // 1) Direct embedded/supplied reference cues path
    if req.reference_cues.len() >= 10 {
        let mut res =
            sync_cues_against_reference(&target_cues, &req.reference_cues, req.playhead_sec, 30.0);
        if res.status != "ok" {
            res = sync_cues_against_reference(
                &target_cues,
                &req.reference_cues,
                req.playhead_sec,
                REF_RANGE,
            );
        }
        if res.status == "ok" {
            if let Some(out) = req.out_path.as_deref() {
                res.synced_path = write_synced_file(out, &target_cues, res.scale, res.delay_sec);
            }
        }
        return res;
    }

    // 2) Rank external reference candidates
    let cur_url = req.current_url.trim();
    let cur_lang = norm_lang(&req.current_lang);
    let fname = req.filename.as_deref().unwrap_or("");
    let vk = rel_kind(fname);

    let mut ranked: Vec<(f32, &SyncCandidate)> = Vec::new();
    for cand in &req.candidates {
        let u = cand.url.trim();
        if u.is_empty() || u == cur_url {
            continue;
        }
        let rel = cand
            .release_hint
            .as_deref()
            .or(cand.label.as_deref())
            .unwrap_or("");
        let rk = rel_kind(rel);
        if rk == 4 && vk != 4 {
            continue;
        }
        let ns = name_score(fname, rel);
        let mut sc = if cand.is_hash_match {
            5.0 + ns
        } else if cand.source.eq_ignore_ascii_case("stream") {
            4.0 + ns
        } else if ns >= 0.5 {
            3.0 + ns
        } else {
            1.0 + 0.6 * ns + if vk != 0 && rk == vk { 0.3 } else { 0.0 }
        };
        if !cur_lang.is_empty() && norm_lang(&cand.lang) == cur_lang {
            sc += 0.2;
        }
        ranked.push((sc, cand));
    }
    if ranked.is_empty() {
        return SubAutoSyncResult::empty("no_ref");
    }
    ranked.sort_by(|a, b| b.0.partial_cmp(&a.0).unwrap_or(Ordering::Equal));

    let lo = (req.playhead_sec - REF_BEHIND - REF_RANGE - 50.0) / 1.05;
    let hi = (req.playhead_sec + REF_AHEAD + REF_RANGE + 50.0) / 0.95;
    let mut ctx = SyncCtx {
        center: req.playhead_sec.max(0.0),
        behind: REF_BEHIND,
        ahead: REF_AHEAD,
        range: REF_RANGE,
        x: build_wlines(&target_cues, X_MAX, Some(lo), Some(hi)),
        r: Vec::new(),
    };

    let mut answers: Vec<RefAns> = Vec::new();
    let mut tried = 0usize;
    let mut fails = 0usize;
    let mut final_res: Option<SubAutoSyncResult> = None;

    for (ci, (_, cand)) in ranked.iter().enumerate() {
        if tried >= REF_TRIES {
            break;
        }
        tried += 1;
        let Some(ref_raw) = download_sub_text(client, &cand.url).await else {
            fails += 1;
            continue;
        };
        let ref_cues = parse_timed_cues(&ref_raw);
        if ref_cues.len() < 6 {
            fails += 1;
            continue;
        }
        ctx.r = build_wlines(&ref_cues, R_MAX, None, None);
        let (ok, by_words, d, f, score, tm) = match_ref(&mut ctx);

        let a = if ok {
            let margin = if by_words {
                1.0
            } else {
                tm.best.map(|b| b.r).unwrap_or(0.0) - tm.second.map(|s| s.r).unwrap_or(0.0)
            };
            RefAns {
                ci,
                ok: true,
                f,
                d,
                r: if by_words { 1.0 } else { score as f64 },
                m: margin,
            }
        } else if let Some(b) = tm.best {
            if b.r >= 0.35 && tm.z >= 5.0 {
                RefAns {
                    ci,
                    ok: false,
                    f: b.f,
                    d: b.d,
                    r: b.r,
                    m: b.r - tm.second.map(|s| s.r).unwrap_or(0.0),
                }
            } else {
                continue;
            }
        } else {
            continue;
        };

        let cand_label = cand.label.clone().or_else(|| cand.release_hint.clone());
        if a.ok && a.r >= 0.55 && a.m >= 0.15 {
            final_res = Some(SubAutoSyncResult {
                status: "ok".to_string(),
                delay_sec: a.d,
                scale: a.f,
                score: a.r as f32,
                by_words,
                speed_adjusted: (a.f - 1.0).abs() > 0.0005,
                reference_label: cand_label,
                synced_path: None,
            });
            break;
        }

        let mut agreed = None;
        for prev in &answers {
            if agree(&ctx, prev, &a) {
                let prev_rel = ranked[prev.ci].1.release_hint.as_deref().unwrap_or("");
                let cur_rel = cand.release_hint.as_deref().unwrap_or("");
                if !prev.ok
                    && !a.ok
                    && !prev_rel.is_empty()
                    && !cur_rel.is_empty()
                    && name_score(prev_rel, cur_rel) >= 0.8
                    && name_score(cur_rel, prev_rel) >= 0.8
                {
                    continue;
                }
                let winner = if prev.r >= a.r { *prev } else { a };
                agreed = Some(winner);
                break;
            }
        }
        answers.push(a);

        if let Some(w) = agreed {
            final_res = Some(SubAutoSyncResult {
                status: "ok".to_string(),
                delay_sec: w.d,
                scale: w.f,
                score: w.r as f32,
                by_words: false,
                speed_adjusted: (w.f - 1.0).abs() > 0.0005,
                reference_label: ranked[w.ci]
                    .1
                    .label
                    .clone()
                    .or_else(|| ranked[w.ci].1.release_hint.clone()),
                synced_path: None,
            });
            break;
        }
    }

    if final_res.is_none() {
        let best_ok = answers
            .iter()
            .filter(|a| a.ok)
            .max_by(|a, b| a.r.partial_cmp(&b.r).unwrap_or(Ordering::Equal));
        if let Some(b) = best_ok {
            let clash = answers
                .iter()
                .any(|o| o.ok && o.ci != b.ci && !agree(&ctx, o, b));
            if !clash {
                final_res = Some(SubAutoSyncResult {
                    status: "ok".to_string(),
                    delay_sec: b.d,
                    scale: b.f,
                    score: b.r as f32,
                    by_words: false,
                    speed_adjusted: (b.f - 1.0).abs() > 0.0005,
                    reference_label: ranked[b.ci]
                        .1
                        .label
                        .clone()
                        .or_else(|| ranked[b.ci].1.release_hint.clone()),
                    synced_path: None,
                });
            }
        }
    }

    match final_res {
        Some(mut res) => {
            if let Some(out) = req.out_path.as_deref() {
                res.synced_path = write_synced_file(out, &target_cues, res.scale, res.delay_sec);
            }
            res
        }
        None => {
            if !answers.is_empty() {
                SubAutoSyncResult::empty("unsure")
            } else if fails > 0 && fails == tried {
                SubAutoSyncResult::empty("no_sub")
            } else {
                SubAutoSyncResult::empty("unsure")
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_en_cues() -> Vec<SyncCue> {
        let lines = [
            "We need to leave this building right now",
            "Did you hear that sound from the hallway",
            "Check the emergency exit on the third floor",
            "I already locked the front door behind us",
            "There is no time to explain everything here",
            "Follow my lead and stay close to the wall",
            "Turn off your phone before somebody tracks us",
            "The helicopter is waiting on the roof deck",
            "Wait a second did you grab the hard drive",
            "Yes it is inside my black leather backpack",
            "Hurry up the guards are coming upstairs now",
            "Almost there just one more flight of stairs",
            "Cover me while I open the heavy metal door",
            "Go go get inside before the storm hits us",
            "We finally made it out alive tonight",
        ];
        let timings: [(f64, f64); 15] = [
            (10.0, 12.1),
            (13.4, 15.8),
            (22.1, 24.0),
            (24.7, 27.9),
            (35.3, 37.2),
            (39.0, 41.6),
            (48.8, 52.4),
            (54.1, 56.0),
            (63.5, 65.9),
            (67.2, 70.1),
            (79.4, 81.2),
            (84.6, 87.8),
            (93.1, 95.3),
            (105.0, 108.5),
            (112.4, 115.0),
        ];
        lines
            .iter()
            .zip(timings.iter())
            .map(|(text, &(s, e))| SyncCue {
                start: s,
                end: e,
                text: (*text).to_string(),
            })
            .collect()
    }

    #[test]
    fn test_subsync_text_constant_offset() {
        let ref_cues = sample_en_cues();
        let shifted_plus: Vec<SyncCue> = ref_cues
            .iter()
            .map(|c| SyncCue {
                start: c.start - 3.45,
                end: c.end - 3.45,
                text: c.text.clone(),
            })
            .collect();
        let res_plus = sync_cues_against_reference(&shifted_plus, &ref_cues, 30.0, 30.0);
        assert_eq!(res_plus.status, "ok");
        assert!(res_plus.by_words);
        assert!(
            (res_plus.delay_sec - 3.45).abs() < 0.05,
            "got {}",
            res_plus.delay_sec
        );
        assert!(!res_plus.speed_adjusted);

        let shifted_minus: Vec<SyncCue> = ref_cues
            .iter()
            .map(|c| SyncCue {
                start: c.start + 8.20,
                end: c.end + 8.20,
                text: c.text.clone(),
            })
            .collect();
        let res_minus = sync_cues_against_reference(&shifted_minus, &ref_cues, 30.0, 30.0);
        assert_eq!(res_minus.status, "ok");
        assert!(
            (res_minus.delay_sec + 8.20).abs() < 0.05,
            "got {}",
            res_minus.delay_sec
        );
    }

    #[test]
    fn test_subsync_timing_cross_language_vi_against_en() {
        let ref_cues = sample_en_cues();
        let vi_lines = [
            "Chúng ta phải rời khỏi tòa nhà ngay bây giờ",
            "Bạn có nghe tiếng động ngoài hành lang không",
            "Kiểm tra lối thoát hiểm trên tầng ba đi",
            "Tôi đã khóa cửa trước phía sau chúng ta",
            "Không còn thời gian giải thích mọi chuyện đâu",
            "Đi theo tôi và bám sát vào bức tường",
            "Tắt điện thoại trước khi bị theo dõi mất",
            "Trực thăng đang chờ sẵn trên sân thượng kia",
            "Chờ chút cậu đã lấy ổ cứng chưa vậy",
            "Rồi nó nằm trong chiếc ba lô da đen",
            "Nhanh lên bảo vệ đang chạy lên lầu rồi",
            "Sắp tới nơi chỉ còn một nhịp cầu thang",
            "Yểm trợ tôi mở cánh cửa sắt nặng này",
            "Đi nhanh lên trước khi cơn bão ập tới",
            "Cuối cùng cũng thoát ra an toàn đêm nay",
        ];
        let vi_shifted: Vec<SyncCue> = ref_cues
            .iter()
            .zip(vi_lines.iter())
            .map(|(c, txt)| SyncCue {
                start: c.start - 4.80,
                end: c.end - 4.80,
                text: (*txt).to_string(),
            })
            .collect();
        let res = sync_cues_against_reference(&vi_shifted, &ref_cues, 35.0, 30.0);
        assert_eq!(res.status, "ok");
        assert!(!res.by_words);
        assert!(
            (res.delay_sec - 4.80).abs() <= 0.15,
            "got {}",
            res.delay_sec
        );
    }

    #[test]
    fn test_subsync_fps_25_to_23976_with_offset() {
        let mut ref_cues = Vec::new();
        for i in 0..40 {
            let s = 20.0 + i as f64 * 12.0 + ((i * 7) % 5) as f64 * 0.9;
            ref_cues.push(SyncCue {
                start: s,
                end: s + 2.2 + (i % 3) as f64 * 0.4,
                text: format!("Câu thoại mẫu số {i} có đủ nhiều từ để khớp"),
            });
        }
        let ratio = 25.0 / 23.976;
        let offset = 1.50;
        // Target sub was timed at 25fps while reference is 23.976fps
        let target_cues: Vec<SyncCue> = ref_cues
            .iter()
            .map(|c| SyncCue {
                start: (c.start - offset) / ratio,
                end: (c.end - offset) / ratio,
                text: format!("Dòng tiếng Việt hoàn toàn khác biệt {0}", c.text.len()),
            })
            .collect();

        let res = sync_cues_against_reference(&target_cues, &ref_cues, 200.0, 30.0);
        assert_eq!(res.status, "ok");
        assert!(
            res.speed_adjusted,
            "expected speed_adjusted=true, got {res:?}"
        );
        assert!(
            (res.scale - ratio).abs() < 0.005,
            "expected scale ~{ratio}, got {}",
            res.scale
        );
        assert!(
            (res.delay_sec - offset).abs() < 0.25,
            "expected delay ~{offset}, got {}",
            res.delay_sec
        );
    }

    #[test]
    fn test_subsync_rejects_unrelated_movie() {
        let ref_cues = sample_en_cues();
        let unrelated: Vec<SyncCue> = (0..15)
            .map(|i| {
                let s = 500.0 + i as f64 * 17.3;
                SyncCue {
                    start: s,
                    end: s + 1.4,
                    text: format!("Một bộ phim hoàn toàn khác không liên quan {i}"),
                }
            })
            .collect();
        let res = sync_cues_against_reference(&unrelated, &ref_cues, 30.0, 30.0);
        assert_eq!(res.status, "unsure");
    }

    #[test]
    fn test_rewrite_synced_srt_applies_scale_and_delay() {
        let cues = vec![SyncCue {
            start: 10.0,
            end: 12.0,
            text: "Xin chào Justin".to_string(),
        }];
        let out = rewrite_synced_srt(&cues, 1.0, 2.5);
        assert!(out.contains("00:00:12,500 --> 00:00:14,500"));
        assert!(out.contains("Xin chào Justin"));
    }
}
