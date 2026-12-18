use std::collections::HashMap;
use std::net::{IpAddr, SocketAddr};
use std::sync::{Arc, RwLock};
use std::time::{Duration, Instant};

use reqwest::dns::{Addrs, Name, Resolve, Resolving};
use serde_json::Value;

const CACHE_TTL: Duration = Duration::from_secs(600);
const DOH_TIMEOUT: Duration = Duration::from_millis(2500);

type DnsCacheMap = HashMap<String, (Vec<IpAddr>, Instant)>;

pub struct DohFallbackResolver {
    doh_client: reqwest::Client,
    cache: Arc<RwLock<DnsCacheMap>>,
}

impl Default for DohFallbackResolver {
    fn default() -> Self {
        Self::new()
    }
}

impl DohFallbackResolver {
    pub fn new() -> Self {
        let doh_client = reqwest::Client::builder()
            .timeout(DOH_TIMEOUT)
            .user_agent(concat!("JustinTV-DoH/", env!("CARGO_PKG_VERSION")))
            .build()
            .unwrap_or_else(|_| reqwest::Client::new());
        Self {
            doh_client,
            cache: Arc::new(RwLock::new(HashMap::new())),
        }
    }

    fn get_cached(&self, host: &str) -> Option<Vec<IpAddr>> {
        let guard = self.cache.read().ok()?;
        let (ips, expires) = guard.get(host)?;
        if Instant::now() < *expires && !ips.is_empty() {
            Some(ips.clone())
        } else {
            None
        }
    }
}

fn store_cached(cache: &RwLock<DnsCacheMap>, host: &str, ips: &[IpAddr]) {
    if ips.is_empty() {
        return;
    }
    if let Ok(mut guard) = cache.write() {
        if guard.len() >= 256 {
            let now = Instant::now();
            guard.retain(|_, (_, exp)| *exp > now);
        }
        guard.insert(host.to_string(), (ips.to_vec(), Instant::now() + CACHE_TTL));
    }
}

pub fn parse_doh_json_answers(val: &Value) -> Vec<IpAddr> {
    let Some(answers) = val.get("Answer").and_then(|v| v.as_array()) else {
        return Vec::new();
    };
    let mut ips = Vec::new();
    for ans in answers {
        let rtype = ans.get("type").and_then(|v| v.as_u64()).unwrap_or(0);
        if rtype != 1 && rtype != 28 {
            continue;
        }
        if let Some(data) = ans.get("data").and_then(|v| v.as_str()) {
            if let Ok(ip) = data.trim().parse::<IpAddr>() {
                if !ips.contains(&ip) {
                    ips.push(ip);
                }
            }
        }
    }
    ips.sort_by_key(|ip| if ip.is_ipv4() { 0 } else { 1 });
    ips
}

async fn query_doh_endpoint(
    client: &reqwest::Client,
    url: &str,
    accept_dns_json: bool,
) -> Vec<IpAddr> {
    let mut req = client.get(url).timeout(DOH_TIMEOUT);
    if accept_dns_json {
        req = req.header("Accept", "application/dns-json");
    }
    let Ok(resp) = req.send().await else {
        return Vec::new();
    };
    if !resp.status().is_success() {
        return Vec::new();
    }
    let Ok(val) = resp.json::<Value>().await else {
        return Vec::new();
    };
    parse_doh_json_answers(&val)
}

async fn resolve_via_doh(client: &reqwest::Client, host: &str) -> Vec<IpAddr> {
    let enc: String = url::form_urlencoded::byte_serialize(host.as_bytes()).collect();
    let cf_url = format!("https://1.1.1.1/dns-query?name={enc}&type=A");
    let cf_ips = query_doh_endpoint(client, &cf_url, true).await;
    if !cf_ips.is_empty() {
        return cf_ips;
    }
    let google_url = format!("https://8.8.8.8/resolve?name={enc}&type=A");
    query_doh_endpoint(client, &google_url, false).await
}

fn to_addrs(ips: Vec<IpAddr>) -> Addrs {
    let sockets: Vec<SocketAddr> = ips.into_iter().map(|ip| SocketAddr::new(ip, 0)).collect();
    Box::new(sockets.into_iter())
}

impl Resolve for DohFallbackResolver {
    fn resolve(&self, name: Name) -> Resolving {
        let host = name.as_str().to_string();
        if let Ok(ip) = host.parse::<IpAddr>() {
            return Box::pin(async move { Ok(to_addrs(vec![ip])) });
        }
        if let Some(cached) = self.get_cached(&host) {
            return Box::pin(async move { Ok(to_addrs(cached)) });
        }

        let doh_client = self.doh_client.clone();
        let cache = Arc::clone(&self.cache);

        Box::pin(async move {
            // 1) Ưu tiên DNS hệ thống IPv4-first (nhanh nhất ~5ms)
            if let Ok(iter) = tokio::net::lookup_host((host.as_str(), 0)).await {
                let mut ips: Vec<IpAddr> = iter.map(|sa| sa.ip()).collect();
                ips.sort_by_key(|ip| if ip.is_ipv4() { 0 } else { 1 });
                ips.dedup();
                if !ips.is_empty() {
                    store_cached(&cache, &host, &ips);
                    return Ok(to_addrs(ips));
                }
            }

            // 2) Fallback sang DoH JSON (1.1.1.1 -> 8.8.8.8) chống nhà mạng VN chặn tên miền
            let doh_ips = resolve_via_doh(&doh_client, &host).await;
            if !doh_ips.is_empty() {
                store_cached(&cache, &host, &doh_ips);
                return Ok(to_addrs(doh_ips));
            }

            Err(std::io::Error::new(
                std::io::ErrorKind::NotFound,
                format!("DNS & DoH resolution failed for {host}"),
            )
            .into())
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_parse_doh_json_extracts_ipv4_answers() {
        let sample = serde_json::json!({
            "Status": 0,
            "Answer": [
                { "name": "torrentio.strem.fun", "type": 5, "data": "alias.example." },
                { "name": "torrentio.strem.fun", "type": 28, "data": "2606:4700:3030::6815:2001" },
                { "name": "torrentio.strem.fun", "type": 1, "data": "104.21.32.1" },
                { "name": "torrentio.strem.fun", "type": 1, "data": "172.67.182.10" }
            ]
        });
        let ips = parse_doh_json_answers(&sample);
        assert_eq!(ips.len(), 3);
        assert!(ips[0].is_ipv4());
        assert_eq!(ips[0].to_string(), "104.21.32.1");
        assert!(ips[2].is_ipv6());
    }
}
