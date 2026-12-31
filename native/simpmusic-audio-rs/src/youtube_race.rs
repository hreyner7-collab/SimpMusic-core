use std::io::Read;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{mpsc, Arc, RwLock};
use std::thread;
use std::time::{Duration, Instant};

use once_cell::sync::Lazy;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

use crate::EngineState;

const VISITOR_TTL_SECS: u64 = 1800; // 30 min
pub const DEFAULT_HEAD_PREWARM_BYTES: usize = 256 * 1024; // 256 KiB byte-0 verified head chunk (SIM 03 winner: 7043 KiB/s)
/// YouTube PO-token-bucketed `visitorData` tokens pass bytes 0..786,431 with HTTP 206
/// and return HTTP 403 starting at byte 786,432 (768 KiB). Probing 16 bytes at 1 MiB
/// (in parallel with the 256 KiB head fetch) catches poisoned URLs in ~0ms extra latency.
const PO_TOKEN_CLIFF_BYTES: u64 = 768 * 1024;
const PO_TOKEN_PROBE_OFFSET: u64 = 1024 * 1024;
const PO_TOKEN_PROBE_LEN: u64 = 16;
const MAX_VISITOR_ROTATIONS: usize = 3;

#[derive(Clone, Copy)]
pub struct YtClientProfile {
    pub label: &'static str,
    pub client_name: &'static str,
    pub client_version: &'static str,
    pub api_key: &'static str,
    pub user_agent: &'static str,
    pub x_client_name: &'static str,
    pub os_name: Option<&'static str>,
    pub os_version: Option<&'static str>,
    pub device_make: Option<&'static str>,
    pub device_model: Option<&'static str>,
    pub third_party_embed: bool,
    pub is_tv_embed: bool,
    pub send_visitor_data: bool,
    pub origin: Option<&'static str>,
    /// True for clients (like IOS) whose progressive googlevideo.com URLs pass byte-0
    /// but hit YouTube's PO-token HTTP 403 cutoff mid-stream (~128-900 KiB). Such clients
    /// must NOT race against healthy clients like VISIONOS and steal wins from them;
    /// they are only used as a last-resort fallback if all primary clients fail.
    pub fallback_only: bool,
}

/// 4 simultaneous YouTube InnerTube player clients raced in parallel.
/// Ordered by real-world direct-URL hit rate & latency (no JS signature cipher needed).
/// Pruning dead/403 clients cuts per-track request fan-out and avoids IP rate-limiting.
pub const RACED_CLIENTS: &[YtClientProfile] = &[
    YtClientProfile {
        label: "VISIONOS",
        client_name: "VISIONOS",
        client_version: "1.04",
        api_key: "AIzaSyB-63vPrdThhKuerbB2N_l7Kwwcxj6yUAc",
        user_agent: "com.google.visionos.youtube/1.04(RealityDevice17,1; U; CPU visionOS 26_6_0 like Mac OS X; US)",
        x_client_name: "101",
        os_name: Some("visionOS"),
        os_version: Some("26.6.0.23O770"),
        device_make: Some("Apple"),
        device_model: Some("RealityDevice17,1"),
        third_party_embed: false,
        is_tv_embed: false,
        send_visitor_data: true,
        origin: None,
        fallback_only: false,
    },
    YtClientProfile {
        label: "IOS",
        client_name: "IOS",
        client_version: "20.10.4",
        api_key: "AIzaSyB-63vPrdThhKuerbB2N_l7Kwwcxj6yUAc",
        user_agent: "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
        x_client_name: "5",
        os_name: Some("iPhone"),
        os_version: Some("18.3.2.22D82"),
        device_make: Some("Apple"),
        device_model: Some("iPhone16,2"),
        third_party_embed: false,
        is_tv_embed: false,
        send_visitor_data: true,
        origin: None,
        fallback_only: true,
    },
    YtClientProfile {
        label: "ANDROID_VR",
        client_name: "ANDROID_VR",
        client_version: "1.62.27",
        api_key: "AIzaSyA8eiZmM1FaDVjRy-df2KTyQ_vz_yYM39w",
        user_agent: "com.google.android.apps.youtube.vr.oculus/1.62.27 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
        x_client_name: "28",
        os_name: Some("Android"),
        os_version: Some("12L"),
        device_make: Some("Oculus"),
        device_model: Some("Quest 3"),
        third_party_embed: false,
        is_tv_embed: false,
        send_visitor_data: true,
        origin: None,
        fallback_only: false,
    },
    YtClientProfile {
        label: "WEB_EMBEDDED",
        client_name: "WEB_EMBEDDED_PLAYER",
        client_version: "1.20250310.01.00",
        api_key: "",
        user_agent: "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36",
        x_client_name: "56",
        os_name: None,
        os_version: None,
        device_make: None,
        device_model: None,
        third_party_embed: true,
        is_tv_embed: false,
        send_visitor_data: true,
        origin: Some("https://www.youtube.com"),
        fallback_only: false,
    },
];

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct RacedStreamItem {
    pub itag: i32,
    pub url: String,
    pub mime_type: String,
    pub bitrate: i64,
    pub content_length: Option<u64>,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct RacedRaceOutcome {
    pub ok: bool,
    pub video_id: String,
    pub winner_client: String,
    pub elapsed_ms: u64,
    pub best_audio_itag: i32,
    pub best_audio_url: String,
    pub user_agent: String,
    pub title: Option<String>,
    pub author: Option<String>,
    pub length_seconds: Option<String>,
    pub is_live: bool,
    pub hls_manifest_url: Option<String>,
    pub head_cached_bytes: usize,
    pub streams: Vec<RacedStreamItem>,
    pub diagnostics: Vec<String>,
}

struct CachedVisitor {
    value: String,
    fetched_at: Instant,
}

static VISITOR_CACHE: Lazy<RwLock<Option<CachedVisitor>>> = Lazy::new(|| RwLock::new(None));

static YT_AGENT: Lazy<ureq::Agent> = Lazy::new(|| {
    ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(4))
        .timeout_read(Duration::from_secs(7))
        .max_idle_connections(48)
        .max_idle_connections_per_host(12)
        .build()
});

pub fn get_or_fetch_visitor_data() -> Option<String> {
    if let Ok(guard) = VISITOR_CACHE.read() {
        if let Some(ref c) = *guard {
            if c.fetched_at.elapsed().as_secs() < VISITOR_TTL_SECS {
                return Some(c.value.clone());
            }
        }
    }
    let resp = YT_AGENT
        .get("https://music.youtube.com/sw.js_data")
        .set(
            "User-Agent",
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36",
        )
        .call()
        .ok()?;
    let body = resp.into_string().ok()?;
    let trimmed = body.strip_prefix(")]}'").unwrap_or(&body).trim();
    let val: Value = serde_json::from_str(trimmed).ok()?;
    let visitor = val
        .get(0)?
        .get(2)?
        .get(0)?
        .get(0)?
        .get(13)?
        .as_str()?
        .to_string();
    if visitor.is_empty() {
        return None;
    }
    if let Ok(mut guard) = VISITOR_CACHE.write() {
        *guard = Some(CachedVisitor {
            value: visitor.clone(),
            fetched_at: Instant::now(),
        });
    }
    Some(visitor)
}

pub fn invalidate_visitor_data() {
    if let Ok(mut guard) = VISITOR_CACHE.write() {
        *guard = None;
    }
}

/// Priority ranking for audio itags (Opus high -> AAC high -> Opus med -> AAC med -> any audio).
fn audio_itag_rank(itag: i32) -> i32 {
    match itag {
        251 => 100,
        140 => 95,
        141 => 98,
        774 => 99,
        250 => 80,
        139 => 70,
        249 => 65,
        18 => 40, // muxed fallback
        _ => 10,
    }
}

fn is_audio_or_muxed(itag: i32, mime: &str) -> bool {
    mime.starts_with("audio/") || matches!(itag, 251 | 250 | 249 | 140 | 141 | 139 | 774 | 18 | 22)
}

fn build_player_body(
    client: &YtClientProfile,
    video_id: &str,
    visitor_data: Option<&str>,
    gl: &str,
    hl: &str,
) -> Value {
    let mut client_obj = json!({
        "clientName": client.client_name,
        "clientVersion": client.client_version,
        "gl": gl,
        "hl": hl,
        "userAgent": client.user_agent,
    });
    if let Some(m) = client_obj.as_object_mut() {
        if client.send_visitor_data {
            if let Some(v) = visitor_data {
                m.insert("visitorData".to_string(), json!(v));
            }
        }
        if let Some(v) = client.os_name {
            m.insert("osName".to_string(), json!(v));
        }
        if let Some(v) = client.os_version {
            m.insert("osVersion".to_string(), json!(v));
        }
        if let Some(v) = client.device_make {
            m.insert("deviceMake".to_string(), json!(v));
        }
        if let Some(v) = client.device_model {
            m.insert("deviceModel".to_string(), json!(v));
        }
    }
    let mut context = json!({
        "client": client_obj,
    });
    if client.third_party_embed {
        if let Some(m) = context.as_object_mut() {
            m.insert(
                "thirdParty".to_string(),
                json!({ "embedUrl": "https://www.youtube.com/" }),
            );
        }
    }
    json!({
        "context": context,
        "videoId": video_id,
        "contentCheckOk": true,
        "racyCheckOk": true,
    })
}

fn parse_content_range_total(header: &str) -> Option<u64> {
    let slash = header.rfind('/')?;
    let s = header[slash + 1..].trim();
    if s == "*" {
        None
    } else {
        s.parse::<u64>().ok()
    }
}

fn tail_cliff_probe_offset(total_len: Option<u64>) -> Option<u64> {
    let total = total_len?;
    if total <= PO_TOKEN_CLIFF_BYTES + PO_TOKEN_PROBE_LEN {
        return None;
    }
    if total > PO_TOKEN_PROBE_OFFSET + PO_TOKEN_PROBE_LEN {
        Some(PO_TOKEN_PROBE_OFFSET)
    } else {
        Some(total - PO_TOKEN_PROBE_LEN)
    }
}

fn probe_tail_cliff(url: &str, user_agent: &str, offset: u64) -> Result<(), String> {
    let range_hdr = format!("bytes={}-{}", offset, offset + PO_TOKEN_PROBE_LEN - 1);
    let resp = YT_AGENT
        .get(url)
        .set("User-Agent", user_agent)
        .set("Range", &range_hdr)
        .call()
        .map_err(|e| match e {
            ureq::Error::Status(403, _) => "PO_TOKEN_403".to_string(),
            ureq::Error::Status(code, _) => format!("TAIL_HTTP_{}", code),
            ureq::Error::Transport(t) => format!("TAIL_NET({})", t.kind()),
        })?;
    let status = resp.status();
    if status == 200 || status == 206 {
        Ok(())
    } else if status == 403 {
        Err("PO_TOKEN_403".to_string())
    } else {
        Err(format!("TAIL_HTTP_{}", status))
    }
}

/// Verifies byte 0 of `url` with an HTTP Range request (`bytes=0-(head_bytes-1)`) AND verifies
/// a 16-byte tail probe past YouTube's 768 KiB PO-token 403 cliff (in parallel when `known_total`
/// is provided, adding ~0ms latency on healthy streams). Only caches the head bytes into native
/// Rust RAM (`EngineState`) after BOTH checks pass so poisoned URLs never reach Android ExoPlayer.
fn verify_and_prewarm_head(
    engine: &EngineState,
    url: &str,
    user_agent: &str,
    known_total: Option<u64>,
    head_bytes: usize,
) -> Result<usize, String> {
    let cap = head_bytes.max(16 * 1024).min(1024 * 1024);
    let range_hdr = format!("bytes=0-{}", cap - 1);
    let upfront_probe_offset = tail_cliff_probe_offset(known_total);

    let (head_res, parallel_tail_res) = thread::scope(|s| {
        let tail_handle = upfront_probe_offset.map(|off| {
            s.spawn(move || probe_tail_cliff(url, user_agent, off))
        });

        let head_res: Result<(Vec<u8>, Option<u64>, String), String> = (|| {
            let resp = YT_AGENT
                .get(url)
                .set("User-Agent", user_agent)
                .set("Range", &range_hdr)
                .call()
                .map_err(|e| match e {
                    ureq::Error::Status(code, _) => format!("HTTP_{}", code),
                    ureq::Error::Transport(t) => format!("NET({})", t.kind()),
                })?;
            let status = resp.status();
            if status != 200 && status != 206 {
                return Err(format!("HTTP_{}", status));
            }
            let content_type = resp
                .header("Content-Type")
                .unwrap_or("application/octet-stream")
                .to_string();
            let total_len = resp
                .header("Content-Range")
                .and_then(parse_content_range_total)
                .or(known_total)
                .or_else(|| {
                    if status == 200 {
                        resp.header("Content-Length")
                            .and_then(|v| v.parse::<u64>().ok())
                    } else {
                        None
                    }
                });
            let mut buf = Vec::with_capacity(cap);
            resp.into_reader()
                .take(cap as u64)
                .read_to_end(&mut buf)
                .map_err(|e| format!("READ_ERR({})", e))?;
            if buf.len() < 512 {
                return Err(format!("SHORT_BODY({})", buf.len()));
            }
            Ok((buf, total_len, content_type))
        })();

        let tail_res = tail_handle.map(|h| {
            h.join()
                .unwrap_or_else(|_| Err("TAIL_THREAD_PANIC".to_string()))
        });
        (head_res, tail_res)
    });

    if let Some(Err(tail_err)) = parallel_tail_res {
        return Err(tail_err);
    }

    let (buf, total_len, content_type) = head_res?;

    // If `known_total` wasn't in InnerTube JSON, run the 16-byte tail-cliff probe now
    // using the `Content-Range` total discovered from the head response.
    if upfront_probe_offset.is_none() {
        if let Some(off) = tail_cliff_probe_offset(total_len) {
            probe_tail_cliff(url, user_agent, off)?;
        }
    }

    let n = buf.len();
    engine.put_head_with_ua(
        url.to_string(),
        buf,
        total_len,
        content_type,
        Some(user_agent.to_string()),
    );
    Ok(n)
}

#[allow(clippy::too_many_arguments)]
fn try_single_client(
    engine: &EngineState,
    client: &YtClientProfile,
    video_id: &str,
    visitor_data: Option<&str>,
    gl: &str,
    hl: &str,
    won_flag: &AtomicBool,
    t0: Instant,
    head_bytes: usize,
) -> Result<RacedRaceOutcome, String> {
    if won_flag.load(Ordering::Acquire) {
        return Err(format!("{}=CANCELLED", client.label));
    }
    let endpoint = if client.api_key.is_empty() {
        "https://www.youtube.com/youtubei/v1/player?prettyPrint=false".to_string()
    } else {
        format!(
            "https://www.youtube.com/youtubei/v1/player?key={}&prettyPrint=false",
            client.api_key
        )
    };
    let body = build_player_body(client, video_id, visitor_data, gl, hl);
    let mut req = YT_AGENT
        .post(&endpoint)
        .set("Content-Type", "application/json")
        .set("User-Agent", client.user_agent)
        .set("X-YouTube-Client-Name", client.x_client_name)
        .set("X-YouTube-Client-Version", client.client_version);
    if let Some(orig) = client.origin {
        req = req
            .set("Origin", orig)
            .set("Referer", &format!("{}/", orig));
    }
    if client.send_visitor_data {
        if let Some(v) = visitor_data {
            req = req.set("X-Goog-Visitor-Id", v);
        }
    }

    let resp = req.send_json(body).map_err(|e| match e {
        ureq::Error::Status(code, _) => format!("{}=API_HTTP_{}", client.label, code),
        ureq::Error::Transport(t) => format!("{}=API_NET({:?})", client.label, t.kind()),
    })?;

    if won_flag.load(Ordering::Acquire) {
        return Err(format!("{}=CANCELLED", client.label));
    }

    let val: Value = resp
        .into_json()
        .map_err(|e| format!("{}=JSON_ERR({})", client.label, e))?;

    let status = val
        .pointer("/playabilityStatus/status")
        .and_then(|v| v.as_str())
        .unwrap_or("UNKNOWN");
    let reason = val
        .pointer("/playabilityStatus/reason")
        .and_then(|v| v.as_str())
        .unwrap_or("");

    let vd = val.get("videoDetails");
    let title = vd
        .and_then(|v| v.get("title"))
        .and_then(|v| v.as_str())
        .map(|s| s.to_string());
    let author = vd
        .and_then(|v| v.get("author"))
        .and_then(|v| v.as_str())
        .map(|s| s.to_string());
    let length_seconds = vd
        .and_then(|v| v.get("lengthSeconds"))
        .and_then(|v| v.as_str())
        .map(|s| s.to_string());
    let is_live_flag = vd
        .and_then(|v| v.get("isLive"))
        .and_then(|v| v.as_bool())
        .unwrap_or(false);
    let is_live_content = vd
        .and_then(|v| v.get("isLiveContent"))
        .and_then(|v| v.as_bool())
        .unwrap_or(false);

    if status != "OK" {
        return Err(format!("{}=PLAYABILITY_{}({})", client.label, status, reason));
    }

    let streaming_data = val
        .get("streamingData")
        .ok_or_else(|| format!("{}=NO_STREAMING_DATA", client.label))?;

    let hls_manifest_url = streaming_data
        .get("hlsManifestUrl")
        .and_then(|v| v.as_str())
        .map(|s| s.to_string());

    // Some clients (e.g. IOS) omit `isLive: true` on 24/7 streams while setting
    // `isLiveContent: true`, `lengthSeconds: "0"`, and `hlsManifestUrl`.
    let is_live = is_live_flag
        || (hls_manifest_url.is_some()
            && (is_live_content || length_seconds.as_deref() == Some("0")));

    let mut streams: Vec<RacedStreamItem> = Vec::new();
    let mut cipher_only_count = 0usize;
    for arr_key in ["adaptiveFormats", "formats"] {
        if let Some(arr) = streaming_data.get(arr_key).and_then(|v| v.as_array()) {
            for item in arr {
                let itag = item.get("itag").and_then(|v| v.as_i64()).unwrap_or(0) as i32;
                let mime = item
                    .get("mimeType")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string();
                let bitrate = item.get("bitrate").and_then(|v| v.as_i64()).unwrap_or(0);
                let content_length = item
                    .get("contentLength")
                    .and_then(|v| v.as_str())
                    .and_then(|s| s.parse::<u64>().ok());
                if let Some(url) = item.get("url").and_then(|v| v.as_str()) {
                    if !url.is_empty() && itag > 0 {
                        streams.push(RacedStreamItem {
                            itag,
                            url: url.to_string(),
                            mime_type: mime,
                            bitrate,
                            content_length,
                        });
                    }
                } else if item.get("signatureCipher").is_some() || item.get("cipher").is_some() {
                    cipher_only_count += 1;
                }
            }
        }
    }

    if is_live {
        if let Some(hls) = hls_manifest_url.clone() {
            let hls_ok = YT_AGENT
                .get(&hls)
                .set("User-Agent", client.user_agent)
                .call()
                .map(|r| r.status() == 200)
                .unwrap_or(false);
            if hls_ok {
                return Ok(RacedRaceOutcome {
                    ok: true,
                    video_id: video_id.to_string(),
                    winner_client: client.label.to_string(),
                    elapsed_ms: t0.elapsed().as_millis() as u64,
                    best_audio_itag: 96,
                    best_audio_url: hls.clone(),
                    user_agent: client.user_agent.to_string(),
                    title,
                    author,
                    length_seconds,
                    is_live: true,
                    hls_manifest_url: Some(hls),
                    head_cached_bytes: 0,
                    streams,
                    diagnostics: vec![],
                });
            }
            return Err(format!("{}=LIVE_HLS_UNREACHABLE", client.label));
        }
    }

    if streams.is_empty() {
        if let Some(hls) = hls_manifest_url.clone() {
            let hls_ok = YT_AGENT
                .get(&hls)
                .set("User-Agent", client.user_agent)
                .call()
                .map(|r| r.status() == 200)
                .unwrap_or(false);
            if hls_ok {
                return Ok(RacedRaceOutcome {
                    ok: true,
                    video_id: video_id.to_string(),
                    winner_client: client.label.to_string(),
                    elapsed_ms: t0.elapsed().as_millis() as u64,
                    best_audio_itag: 96,
                    best_audio_url: hls.clone(),
                    user_agent: client.user_agent.to_string(),
                    title,
                    author,
                    length_seconds,
                    is_live,
                    hls_manifest_url: Some(hls),
                    head_cached_bytes: 0,
                    streams,
                    diagnostics: vec![],
                });
            }
        }
        return Err(format!(
            "{}=NO_DIRECT_URLS(cipher_only={})",
            client.label, cipher_only_count
        ));
    }

    // Sort audio/muxed candidates by preference; try up to top 4 distinct audio itags
    // so if one itag (e.g. 251) returns 403, we immediately verify 140/250/139/18 from the SAME response!
    let mut audio_candidates: Vec<&RacedStreamItem> = streams
        .iter()
        .filter(|s| is_audio_or_muxed(s.itag, &s.mime_type))
        .collect();
    audio_candidates.sort_by(|a, b| {
        audio_itag_rank(b.itag)
            .cmp(&audio_itag_rank(a.itag))
            .then_with(|| b.bitrate.cmp(&a.bitrate))
    });

    if audio_candidates.is_empty() {
        return Err(format!("{}=NO_AUDIO_ITAGS", client.label));
    }

    let mut probe_errs = Vec::new();
    for cand in audio_candidates.into_iter().take(4) {
        if won_flag.load(Ordering::Acquire) {
            return Err(format!("{}=CANCELLED", client.label));
        }
        match verify_and_prewarm_head(
            engine,
            &cand.url,
            client.user_agent,
            cand.content_length,
            head_bytes,
        ) {
            Ok(cached_bytes) => {
                return Ok(RacedRaceOutcome {
                    ok: true,
                    video_id: video_id.to_string(),
                    winner_client: client.label.to_string(),
                    elapsed_ms: t0.elapsed().as_millis() as u64,
                    best_audio_itag: cand.itag,
                    best_audio_url: cand.url.clone(),
                    user_agent: client.user_agent.to_string(),
                    title,
                    author,
                    length_seconds,
                    is_live: false,
                    hls_manifest_url,
                    head_cached_bytes: cached_bytes,
                    streams,
                    diagnostics: vec![],
                });
            }
            Err(e) => {
                if e == "PO_TOKEN_403" {
                    // PO-token bucketing applies to the entire response/visitorData;
                    // abort immediately so the outer racer rotates visitorData without wasting probes.
                    return Err(format!("{}=PO_TOKEN_403(itag{})", client.label, cand.itag));
                }
                probe_errs.push(format!("itag{}:{}", cand.itag, e));
            }
        }
    }

    Err(format!(
        "{}=ALL_PROBES_FAILED({})",
        client.label,
        probe_errs.join(",")
    ))
}

#[allow(clippy::too_many_arguments)]
fn race_client_slice(
    engine: &Arc<EngineState>,
    clients: &[YtClientProfile],
    video_id: &str,
    visitor: Option<&str>,
    gl: &str,
    hl: &str,
    t0: Instant,
    deadline: Instant,
    head_bytes: usize,
    diagnostics: &mut Vec<String>,
) -> Option<RacedRaceOutcome> {
    if clients.is_empty() {
        return None;
    }
    let won = Arc::new(AtomicBool::new(false));
    let (tx, rx) = mpsc::channel::<Result<RacedRaceOutcome, String>>();

    let total_racers = clients.len();
    for &client in clients {
        let tx_i = tx.clone();
        let eng = Arc::clone(engine);
        let won_i = Arc::clone(&won);
        let vid = video_id.to_string();
        let vis = visitor.map(|s| s.to_string());
        let gl_s = gl.to_string();
        let hl_s = hl.to_string();
        let _ = thread::Builder::new()
            .name(format!("yt-race-{}", client.label))
            .spawn(move || {
                let res = try_single_client(
                    &eng,
                    &client,
                    &vid,
                    vis.as_deref(),
                    &gl_s,
                    &hl_s,
                    &won_i,
                    t0,
                    head_bytes,
                );
                let _ = tx_i.send(res);
            });
    }
    drop(tx);

    let mut finished = 0usize;
    while finished < total_racers {
        let remaining = deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            diagnostics.push(format!("RACE_TIMEOUT({}ms)", t0.elapsed().as_millis()));
            break;
        }
        match rx.recv_timeout(remaining) {
            Ok(Ok(mut winner)) => {
                won.store(true, Ordering::Release);
                winner.elapsed_ms = t0.elapsed().as_millis() as u64;
                winner.diagnostics = diagnostics.clone();
                return Some(winner);
            }
            Ok(Err(diag)) => {
                finished += 1;
                diagnostics.push(diag);
            }
            Err(_) => {
                diagnostics.push("CHANNEL_CLOSED_OR_TIMEOUT".to_string());
                break;
            }
        }
    }
    None
}

/// Races primary YouTube InnerTube player clients simultaneously in native Rust OS threads.
/// The FIRST primary client whose audio stream passes real byte-0 HTTP 200/206 verification
/// (and caches its head chunk into native Rust RAM) immediately wins and returns!
/// Clients marked `fallback_only` (e.g. IOS, which hits PO-token 403 cutoffs mid-stream) are
/// only tried if all primary clients fail.
pub fn race_youtube_players(
    engine: &Arc<EngineState>,
    video_id: &str,
    gl: &str,
    hl: &str,
    timeout_ms: u64,
) -> RacedRaceOutcome {
    race_youtube_players_with_head_bytes(
        engine,
        video_id,
        gl,
        hl,
        timeout_ms,
        DEFAULT_HEAD_PREWARM_BYTES,
    )
}

pub fn race_youtube_players_with_head_bytes(
    engine: &Arc<EngineState>,
    video_id: &str,
    gl: &str,
    hl: &str,
    timeout_ms: u64,
    head_bytes: usize,
) -> RacedRaceOutcome {
    let t0 = Instant::now();
    let deadline = t0 + Duration::from_millis(timeout_ms.max(1500));
    let mut diagnostics = Vec::with_capacity(RACED_CLIENTS.len() * 2);

    let primary: Vec<YtClientProfile> = RACED_CLIENTS
        .iter()
        .copied()
        .filter(|c| !c.fallback_only)
        .collect();

    let mut visitor = get_or_fetch_visitor_data();
    for attempt in 0..MAX_VISITOR_ROTATIONS {
        let diag_start = diagnostics.len();
        if let Some(winner) = race_client_slice(
            engine,
            &primary,
            video_id,
            visitor.as_deref(),
            gl,
            hl,
            t0,
            deadline,
            head_bytes,
            &mut diagnostics,
        ) {
            return winner;
        }
        let round_diags = &diagnostics[diag_start..];
        let poisoned_visitor = round_diags.iter().any(|d| {
            d.contains("PO_TOKEN_403")
                || (d.contains("LOGIN_REQUIRED") && d.to_ascii_lowercase().contains("bot"))
        });
        if poisoned_visitor {
            invalidate_visitor_data();
            if attempt + 1 < MAX_VISITOR_ROTATIONS && Instant::now() < deadline {
                diagnostics.push(format!("VISITOR_ROTATE(attempt={})", attempt + 1));
                visitor = get_or_fetch_visitor_data();
                continue;
            }
        }
        break;
    }

    let fallback: Vec<YtClientProfile> = RACED_CLIENTS
        .iter()
        .copied()
        .filter(|c| c.fallback_only)
        .collect();
    if !fallback.is_empty() && Instant::now() < deadline {
        if let Some(winner) = race_client_slice(
            engine,
            &fallback,
            video_id,
            visitor.as_deref(),
            gl,
            hl,
            t0,
            deadline,
            head_bytes,
            &mut diagnostics,
        ) {
            return winner;
        }
    }

    if diagnostics.iter().any(|d| {
        d.contains("PO_TOKEN_403")
            || (d.contains("LOGIN_REQUIRED") && d.to_ascii_lowercase().contains("bot"))
    }) {
        invalidate_visitor_data();
    }

    RacedRaceOutcome {
        ok: false,
        video_id: video_id.to_string(),
        winner_client: String::new(),
        elapsed_ms: t0.elapsed().as_millis() as u64,
        best_audio_itag: 0,
        best_audio_url: String::new(),
        user_agent: String::new(),
        title: None,
        author: None,
        length_seconds: None,
        is_live: false,
        hls_manifest_url: None,
        head_cached_bytes: 0,
        streams: vec![],
        diagnostics,
    }
}

#[derive(Clone, Debug)]
pub struct ClientDiagRow {
    pub label: String,
    pub elapsed_ms: u64,
    pub result: Result<(i32, usize, usize, bool), String>, // (itag, head_bytes, streams, is_live)
}

/// Runs every client in `RACED_CLIENTS` independently in parallel (without early cancellation)
/// and returns exact per-client latency and pass/fail reason for diagnostics.
pub fn diagnose_all_clients(
    engine: &Arc<EngineState>,
    video_id: &str,
    gl: &str,
    hl: &str,
) -> Vec<ClientDiagRow> {
    let visitor = get_or_fetch_visitor_data();
    let never_cancel = Arc::new(AtomicBool::new(false));
    let mut handles = Vec::with_capacity(RACED_CLIENTS.len());

    for &client in RACED_CLIENTS {
        let eng = Arc::clone(engine);
        let flag = Arc::clone(&never_cancel);
        let vid = video_id.to_string();
        let vis = visitor.clone();
        let gl_s = gl.to_string();
        let hl_s = hl.to_string();
        handles.push(thread::spawn(move || {
            let t0 = Instant::now();
            let res = try_single_client(
                &eng,
                &client,
                &vid,
                vis.as_deref(),
                &gl_s,
                &hl_s,
                &flag,
                t0,
                DEFAULT_HEAD_PREWARM_BYTES,
            );
            let elapsed_ms = t0.elapsed().as_millis() as u64;
            let mapped = res.map(|o| (o.best_audio_itag, o.head_cached_bytes, o.streams.len(), o.is_live));
            ClientDiagRow {
                label: client.label.to_string(),
                elapsed_ms,
                result: mapped,
            }
        }));
    }

    handles
        .into_iter()
        .filter_map(|h| h.join().ok())
        .collect()
}

/// Diagnostic helper: tests a single client for full multi-MB tail streaming (up to `target_bytes`).
pub fn probe_client_tail(
    engine: &Arc<EngineState>,
    client: &YtClientProfile,
    video_id: &str,
    visitor: Option<&str>,
    gl: &str,
    hl: &str,
    target_bytes: usize,
) -> String {
    let t0 = Instant::now();
    let flag = AtomicBool::new(false);
    let out = match try_single_client(
        engine,
        client,
        video_id,
        visitor,
        gl,
        hl,
        &flag,
        t0,
        DEFAULT_HEAD_PREWARM_BYTES,
    ) {
        Ok(o) => o,
        Err(e) => return format!("RACE_ERR: {}", e),
    };
    let mut cursor: u64 = out.head_cached_bytes as u64;
    let total_goal = out
        .streams
        .iter()
        .find(|s| s.itag == out.best_audio_itag)
        .and_then(|s| s.content_length)
        .map(|cl| cl.min(target_bytes as u64))
        .unwrap_or(target_bytes as u64);
    let mut chunks = 0usize;
    while cursor < total_goal {
        let end = (cursor + 512 * 1024 - 1).min(total_goal - 1);
        let rng = format!("bytes={}-{}", cursor, end);
        match YT_AGENT
            .get(&out.best_audio_url)
            .set("User-Agent", &out.user_agent)
            .set("Range", &rng)
            .call()
        {
            Ok(r) => {
                let st = r.status();
                let mut buf = Vec::new();
                let read_res = r.into_reader().read_to_end(&mut buf);
                chunks += 1;
                cursor += buf.len() as u64;
                if read_res.is_err() || buf.is_empty() {
                    return format!(
                        "itag={} STOPPED at {} B / {} B after {} chunks (HTTP {}, read={:?})",
                        out.best_audio_itag, cursor, total_goal, chunks, st, read_res
                    );
                }
            }
            Err(ureq::Error::Status(code, _)) => {
                return format!(
                    "itag={} HTTP {} at byte {} / {} B (chunks={})",
                    out.best_audio_itag, code, cursor, total_goal, chunks
                );
            }
            Err(e) => {
                return format!(
                    "itag={} NET_ERR at byte {}: {}",
                    out.best_audio_itag, cursor, e
                );
            }
        }
    }
    format!(
        "OK itag={} streamed {} KiB in {} ms ({} chunks)",
        out.best_audio_itag,
        cursor / 1024,
        t0.elapsed().as_millis(),
        chunks
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn audio_itag_priority_prefers_opus_251_then_aac_140_then_fallback() {
        assert!(audio_itag_rank(251) > audio_itag_rank(140));
        assert!(audio_itag_rank(140) > audio_itag_rank(250));
        assert!(audio_itag_rank(250) > audio_itag_rank(139));
        assert!(audio_itag_rank(139) > audio_itag_rank(18));
        assert!(is_audio_or_muxed(251, "audio/webm; codecs=\"opus\""));
        assert!(is_audio_or_muxed(18, "video/mp4"));
        assert!(!is_audio_or_muxed(137, "video/mp4"));
    }

    #[test]
    fn ios_client_is_fallback_only_so_it_never_steals_wins_from_visionos() {
        let visionos = RACED_CLIENTS.iter().find(|c| c.label == "VISIONOS").unwrap();
        let ios = RACED_CLIENTS.iter().find(|c| c.label == "IOS").unwrap();
        assert!(!visionos.fallback_only);
        assert!(ios.fallback_only);
    }

    #[test]
    fn tail_cliff_probe_offset_handles_short_medium_and_long_tracks() {
        assert_eq!(tail_cliff_probe_offset(None), None);
        assert_eq!(tail_cliff_probe_offset(Some(500_000)), None);
        assert_eq!(
            tail_cliff_probe_offset(Some(PO_TOKEN_CLIFF_BYTES + PO_TOKEN_PROBE_LEN)),
            None
        );
        assert_eq!(
            tail_cliff_probe_offset(Some(900_000)),
            Some(900_000 - PO_TOKEN_PROBE_LEN)
        );
        assert_eq!(
            tail_cliff_probe_offset(Some(4_000_000)),
            Some(PO_TOKEN_PROBE_OFFSET)
        );
    }

    #[test]
    fn verify_and_prewarm_head_rejects_po_token_403_cliff_without_caching() {
        use std::io::{BufRead, BufReader, Write};
        use std::net::TcpListener;

        let total: u64 = 2 * 1024 * 1024;
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        thread::spawn(move || {
            for incoming in listener.incoming().take(4) {
                let Ok(mut sock) = incoming else { break };
                thread::spawn(move || {
                    let mut reader = BufReader::new(sock.try_clone().unwrap());
                    let mut range_hdr = String::new();
                    loop {
                        let mut line = String::new();
                        if reader.read_line(&mut line).unwrap_or(0) == 0 || line.trim().is_empty() {
                            break;
                        }
                        if let Some((k, v)) = line.split_once(':') {
                            if k.trim().eq_ignore_ascii_case("Range") {
                                range_hdr = v.trim().to_string();
                            }
                        }
                    }
                    let start: u64 = range_hdr
                        .strip_prefix("bytes=")
                        .and_then(|r| r.split('-').next())
                        .and_then(|s| s.parse().ok())
                        .unwrap_or(0);
                    let end: u64 = range_hdr
                        .strip_prefix("bytes=")
                        .and_then(|r| r.split('-').nth(1))
                        .and_then(|s| s.parse().ok())
                        .unwrap_or(total - 1);
                    if start >= PO_TOKEN_CLIFF_BYTES {
                        let _ = sock.write_all(
                            b"HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                        );
                    } else {
                        let len = (end - start + 1) as usize;
                        let hdr = format!(
                            "HTTP/1.1 206 Partial Content\r\nContent-Type: audio/webm\r\nContent-Range: bytes {}-{}/{}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                            start, end, total, len
                        );
                        let _ = sock.write_all(hdr.as_bytes());
                        let _ = sock.write_all(&vec![0xAB; len]);
                    }
                    let _ = sock.flush();
                });
            }
        });

        let engine = EngineState::new_for_sim();
        let url = format!("http://127.0.0.1:{}/videoplayback?c=VISIONOS&itag=251", port);
        let res = verify_and_prewarm_head(&engine, &url, "TestUA", Some(total), 32 * 1024);
        assert_eq!(res, Err("PO_TOKEN_403".to_string()));
        assert!(
            engine.get_head(&url).is_none(),
            "Poisoned PO-token URL must NOT be cached in EngineState"
        );
    }

    #[test]
    fn verify_and_prewarm_head_caches_when_both_head_and_1mb_probe_pass() {
        use std::io::{BufRead, BufReader, Write};
        use std::net::TcpListener;

        let total: u64 = 2 * 1024 * 1024;
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        thread::spawn(move || {
            for incoming in listener.incoming().take(4) {
                let Ok(mut sock) = incoming else { break };
                thread::spawn(move || {
                    let mut reader = BufReader::new(sock.try_clone().unwrap());
                    let mut range_hdr = String::new();
                    loop {
                        let mut line = String::new();
                        if reader.read_line(&mut line).unwrap_or(0) == 0 || line.trim().is_empty() {
                            break;
                        }
                        if let Some((k, v)) = line.split_once(':') {
                            if k.trim().eq_ignore_ascii_case("Range") {
                                range_hdr = v.trim().to_string();
                            }
                        }
                    }
                    let start: u64 = range_hdr
                        .strip_prefix("bytes=")
                        .and_then(|r| r.split('-').next())
                        .and_then(|s| s.parse().ok())
                        .unwrap_or(0);
                    let end: u64 = range_hdr
                        .strip_prefix("bytes=")
                        .and_then(|r| r.split('-').nth(1))
                        .and_then(|s| s.parse().ok())
                        .unwrap_or(total - 1);
                    let len = (end - start + 1) as usize;
                    let hdr = format!(
                        "HTTP/1.1 206 Partial Content\r\nContent-Type: audio/webm\r\nContent-Range: bytes {}-{}/{}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                        start, end, total, len
                    );
                    let _ = sock.write_all(hdr.as_bytes());
                    let _ = sock.write_all(&vec![0xCD; len]);
                    let _ = sock.flush();
                });
            }
        });

        let engine = EngineState::new_for_sim();
        let url = format!("http://127.0.0.1:{}/videoplayback?c=VISIONOS&itag=251", port);
        let res = verify_and_prewarm_head(&engine, &url, "TestUA", Some(total), 32 * 1024);
        assert_eq!(res, Ok(32 * 1024));
        let cached = engine.get_head(&url).expect("Healthy URL should be cached");
        assert_eq!(cached.bytes.len(), 32 * 1024);
        assert_eq!(cached.total_len, Some(total));
    }

    #[test]
    fn race_outcome_json_schema_has_expected_fields() {
        let outcome = RacedRaceOutcome {
            ok: true,
            video_id: "4NRXx6U8ABQ".to_string(),
            winner_client: "VISIONOS".to_string(),
            elapsed_ms: 142,
            best_audio_itag: 251,
            best_audio_url: "https://example.invalid/audio".to_string(),
            user_agent: "TestUA".to_string(),
            title: Some("Blinding Lights".to_string()),
            author: Some("The Weeknd".to_string()),
            length_seconds: Some("200".to_string()),
            is_live: false,
            hls_manifest_url: None,
            head_cached_bytes: 131072,
            streams: vec![RacedStreamItem {
                itag: 251,
                url: "https://example.invalid/audio".to_string(),
                mime_type: "audio/webm; codecs=\"opus\"".to_string(),
                bitrate: 160000,
                content_length: Some(3_800_000),
            }],
            diagnostics: vec![],
        };
        let v: Value = serde_json::to_value(&outcome).unwrap();
        assert_eq!(v["ok"], true);
        assert_eq!(v["video_id"], "4NRXx6U8ABQ");
        assert_eq!(v["winner_client"], "VISIONOS");
        assert_eq!(v["best_audio_itag"], 251);
        assert_eq!(v["head_cached_bytes"], 131072);
        assert_eq!(v["streams"][0]["itag"], 251);
    }
}
