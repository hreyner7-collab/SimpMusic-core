pub mod youtube_race;

use std::collections::{HashMap, HashSet, VecDeque};
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{mpsc, Arc, Mutex, RwLock};
use std::thread;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use once_cell::sync::Lazy;

const MAX_CACHE_ENTRIES: usize = 64;
const MAX_CACHE_TOTAL_BYTES: usize = 16 * 1024 * 1024; // 16 MiB native RAM cap
const MAX_TARGETS: usize = 128;
const MAX_INFLIGHT_PREWARMS: usize = 6;
const DEFAULT_PREWARM_BYTES: usize = 256 * 1024; // 256 KiB head chunk
const STREAM_BUF_SIZE: usize = 32 * 1024;
const DEFAULT_TAIL_CHUNK_SIZE: u64 = 2 * 1024 * 1024; // 2 MiB windowed upstream tail chunks (SIM 02 winner: 6240 KiB/s)
const DEFAULT_PREFETCH_QUEUE_CHUNKS: usize = 32; // 32 * 32 KiB = 1 MiB bounded lookahead (SIM 04 winner: 6927 KiB/s)
const MAX_TAIL_RETRIES: u32 = 5;

#[derive(Clone)]
pub struct HeadEntry {
    pub bytes: Arc<Vec<u8>>,
    pub total_len: Option<u64>,
    pub content_type: String,
    pub user_agent: Option<String>,
    pub inserted_at: Instant,
}

struct HeadCache {
    map: HashMap<String, HeadEntry>,
    order: VecDeque<String>,
    total_bytes: usize,
}

impl HeadCache {
    fn new() -> Self {
        Self {
            map: HashMap::with_capacity(MAX_CACHE_ENTRIES),
            order: VecDeque::with_capacity(MAX_CACHE_ENTRIES),
            total_bytes: 0,
        }
    }

    fn put(
        &mut self,
        url: String,
        bytes: Vec<u8>,
        total_len: Option<u64>,
        content_type: String,
        user_agent: Option<String>,
    ) {
        if bytes.is_empty() {
            return;
        }
        if let Some(old) = self.map.remove(&url) {
            self.total_bytes = self.total_bytes.saturating_sub(old.bytes.len());
            self.order.retain(|k| k != &url);
        }
        let new_len = bytes.len();
        while (self.map.len() >= MAX_CACHE_ENTRIES
            || self.total_bytes.saturating_add(new_len) > MAX_CACHE_TOTAL_BYTES)
            && !self.order.is_empty()
        {
            if let Some(oldest_key) = self.order.pop_front() {
                if let Some(removed) = self.map.remove(&oldest_key) {
                    self.total_bytes = self.total_bytes.saturating_sub(removed.bytes.len());
                }
            }
        }
        self.total_bytes = self.total_bytes.saturating_add(new_len);
        self.order.push_back(url.clone());
        self.map.insert(
            url,
            HeadEntry {
                bytes: Arc::new(bytes),
                total_len,
                content_type: if content_type.is_empty() {
                    "application/octet-stream".to_string()
                } else {
                    content_type
                },
                user_agent: user_agent.filter(|u| !u.is_empty()),
                inserted_at: Instant::now(),
            },
        );
    }

    fn get(&self, url: &str) -> Option<HeadEntry> {
        self.map.get(url).cloned()
    }

    fn remove(&mut self, url: &str) {
        if let Some(removed) = self.map.remove(url) {
            self.total_bytes = self.total_bytes.saturating_sub(removed.bytes.len());
            self.order.retain(|k| k != url);
        }
    }

    #[allow(dead_code)]
    fn clear(&mut self) {
        self.map.clear();
        self.order.clear();
        self.total_bytes = 0;
    }
}

#[derive(Clone)]
struct ProxyTarget {
    upstream_url: String,
    user_agent: String,
    video_id: Option<String>,
}

struct TargetTable {
    map: HashMap<String, ProxyTarget>,
    order: VecDeque<String>,
}

impl TargetTable {
    fn new() -> Self {
        Self {
            map: HashMap::with_capacity(MAX_TARGETS),
            order: VecDeque::with_capacity(MAX_TARGETS),
        }
    }

    fn insert(&mut self, id: String, target: ProxyTarget) {
        while self.map.len() >= MAX_TARGETS {
            if let Some(oldest) = self.order.pop_front() {
                self.map.remove(&oldest);
            } else {
                break;
            }
        }
        self.order.push_back(id.clone());
        self.map.insert(id, target);
    }

    fn get(&self, id: &str) -> Option<ProxyTarget> {
        self.map.get(id).cloned()
    }

    fn update_url(&mut self, id: &str, new_url: String, new_ua: String) {
        if let Some(entry) = self.map.get_mut(id) {
            entry.upstream_url = new_url;
            if !new_ua.is_empty() {
                entry.user_agent = new_ua;
            }
        }
    }
}

pub struct EngineState {
    cache: RwLock<HeadCache>,
    targets: RwLock<TargetTable>,
    inflight_prewarms: Mutex<HashSet<String>>,
    active_prewarm_threads: AtomicUsize,
    agent: ureq::Agent,
    token: String,
    seq: AtomicU64,
    port: AtomicU64,
    started: AtomicBool,
    start_lock: Mutex<()>,
    tail_chunk_size: AtomicU64,
    eager_prefetch: AtomicBool,
    prefetch_queue_chunks: AtomicUsize,
    cache_hits: AtomicU64,
    cache_misses: AtomicU64,
    requests_served: AtomicU64,
    tail_retries: AtomicU64,
    tail_errors: AtomicU64,
    url_reraces: AtomicU64,
    last_tail_error: Mutex<String>,
}

static ENGINE: Lazy<Arc<EngineState>> = Lazy::new(|| Arc::new(EngineState::new()));

fn generate_token() -> String {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let pid = std::process::id() as u128;
    let mixed = nanos
        .wrapping_mul(0x9E3779B97F4A7C15_u128)
        .wrapping_add(pid << 64)
        ^ 0xD1B54A32D192ED03_u128;
    format!("{:032x}", mixed)
}

impl EngineState {
    pub fn new_for_sim() -> Self {
        Self::new()
    }

    fn new() -> Self {
        let agent = ureq::AgentBuilder::new()
            .timeout_connect(Duration::from_secs(10))
            .timeout_read(Duration::from_secs(20))
            .max_idle_connections_per_host(8)
            .max_idle_connections(32)
            .build();
        Self {
            cache: RwLock::new(HeadCache::new()),
            targets: RwLock::new(TargetTable::new()),
            inflight_prewarms: Mutex::new(HashSet::new()),
            active_prewarm_threads: AtomicUsize::new(0),
            agent,
            token: generate_token(),
            seq: AtomicU64::new(0),
            port: AtomicU64::new(0),
            started: AtomicBool::new(false),
            start_lock: Mutex::new(()),
            tail_chunk_size: AtomicU64::new(DEFAULT_TAIL_CHUNK_SIZE),
            eager_prefetch: AtomicBool::new(true),
            prefetch_queue_chunks: AtomicUsize::new(DEFAULT_PREFETCH_QUEUE_CHUNKS),
            cache_hits: AtomicU64::new(0),
            cache_misses: AtomicU64::new(0),
            requests_served: AtomicU64::new(0),
            tail_retries: AtomicU64::new(0),
            tail_errors: AtomicU64::new(0),
            url_reraces: AtomicU64::new(0),
            last_tail_error: Mutex::new(String::new()),
        }
    }

    pub fn last_tail_error(&self) -> String {
        self.last_tail_error
            .lock()
            .map(|s| s.clone())
            .unwrap_or_default()
    }

    fn record_tail_error(&self, msg: String) {
        self.tail_errors.fetch_add(1, Ordering::Relaxed);
        if let Ok(mut guard) = self.last_tail_error.lock() {
            *guard = msg;
        }
    }

    pub fn set_tail_chunk_size(&self, bytes: u64) {
        self.tail_chunk_size
            .store(bytes.clamp(64 * 1024, 4 * 1024 * 1024), Ordering::Release);
    }

    pub fn tail_chunk_size(&self) -> u64 {
        self.tail_chunk_size.load(Ordering::Acquire)
    }

    pub fn set_eager_prefetch(&self, enabled: bool) {
        self.eager_prefetch.store(enabled, Ordering::Release);
    }

    pub fn set_prefetch_queue_chunks(&self, chunks: usize) {
        self.prefetch_queue_chunks
            .store(chunks.clamp(4, 64), Ordering::Release);
    }

    pub fn tail_retries_count(&self) -> u64 {
        self.tail_retries.load(Ordering::Acquire)
    }

    pub fn tail_errors_count(&self) -> u64 {
        self.tail_errors.load(Ordering::Acquire)
    }

    pub fn url_reraces_count(&self) -> u64 {
        self.url_reraces.load(Ordering::Acquire)
    }

    pub fn cache_usage(&self) -> (usize, usize) {
        self.cache
            .read()
            .map(|c| (c.map.len(), c.total_bytes))
            .unwrap_or((0, 0))
    }

    pub fn ensure_proxy_started(self: &Arc<Self>) -> Result<u16, String> {
        if self.started.load(Ordering::Acquire) {
            let p = self.port.load(Ordering::Acquire);
            if p > 0 {
                return Ok(p as u16);
            }
        }
        let _guard = self.start_lock.lock().map_err(|e| e.to_string())?;
        if self.started.load(Ordering::Acquire) {
            let p = self.port.load(Ordering::Acquire);
            if p > 0 {
                return Ok(p as u16);
            }
        }
        let listener = TcpListener::bind("127.0.0.1:0").map_err(|e| e.to_string())?;
        let local_addr: SocketAddr = listener.local_addr().map_err(|e| e.to_string())?;
        let port = local_addr.port();
        self.port.store(port as u64, Ordering::Release);
        self.started.store(true, Ordering::Release);

        let engine = Arc::clone(self);
        thread::Builder::new()
            .name("simpmusic-rs-accept".to_string())
            .spawn(move || {
                for incoming in listener.incoming() {
                    let Ok(stream) = incoming else { continue };
                    let eng = Arc::clone(&engine);
                    let _ = thread::Builder::new()
                        .name("simpmusic-rs-worker".to_string())
                        .spawn(move || {
                            handle_client(eng, stream);
                        });
                }
            })
            .map_err(|e| e.to_string())?;

        Ok(port)
    }

    pub fn wrap_url(self: &Arc<Self>, upstream_url: &str, user_agent: &str) -> String {
        self.wrap_url_with_video_id(upstream_url, user_agent, None)
    }

    pub fn wrap_url_with_video_id(
        self: &Arc<Self>,
        upstream_url: &str,
        user_agent: &str,
        video_id: Option<&str>,
    ) -> String {
        let lower = upstream_url.to_ascii_lowercase();
        if (!lower.starts_with("http://") && !lower.starts_with("https://"))
            || lower.contains(".m3u8")
            || lower.contains(".mpd")
        {
            return upstream_url.to_string();
        }
        let Ok(port) = self.ensure_proxy_started() else {
            return upstream_url.to_string();
        };
        let clean_url = strip_range_query_param(upstream_url);
        let eff_ua = if !user_agent.is_empty() {
            user_agent.to_string()
        } else {
            self.get_head(&clean_url)
                .or_else(|| self.get_head(upstream_url))
                .and_then(|h| h.user_agent)
                .or_else(|| infer_user_agent_from_url(&clean_url).map(|s| s.to_string()))
                .unwrap_or_default()
        };
        let clean_vid = video_id
            .map(|v| v.trim())
            .filter(|v| !v.is_empty())
            .map(|v| v.to_string());
        let id = self.seq.fetch_add(1, Ordering::AcqRel).wrapping_add(1).to_string();
        if let Ok(mut table) = self.targets.write() {
            table.insert(
                id.clone(),
                ProxyTarget {
                    upstream_url: clean_url,
                    user_agent: eff_ua,
                    video_id: clean_vid,
                },
            );
        } else {
            return upstream_url.to_string();
        }
        format!("http://127.0.0.1:{}/{}/{}", port, self.token, id)
    }

    pub fn put_head(
        &self,
        url: String,
        bytes: Vec<u8>,
        total_len: Option<u64>,
        content_type: String,
    ) {
        self.put_head_with_ua(url, bytes, total_len, content_type, None);
    }

    pub fn put_head_with_ua(
        &self,
        url: String,
        bytes: Vec<u8>,
        total_len: Option<u64>,
        content_type: String,
        user_agent: Option<String>,
    ) {
        let key = strip_range_query_param(&url);
        if let Ok(mut cache) = self.cache.write() {
            cache.put(key, bytes, total_len, content_type, user_agent);
        }
    }

    pub fn get_head(&self, url: &str) -> Option<HeadEntry> {
        let key = strip_range_query_param(url);
        self.cache
            .read()
            .ok()
            .and_then(|c| c.get(&key).or_else(|| c.get(url)))
    }

    pub fn remove_head(&self, url: &str) {
        let key = strip_range_query_param(url);
        if let Ok(mut cache) = self.cache.write() {
            cache.remove(&key);
            if key != url {
                cache.remove(url);
            }
        }
    }

    pub fn prewarm_url(self: &Arc<Self>, url: String, user_agent: String, max_bytes: usize) -> bool {
        if self.get_head(&url).is_some() {
            return true;
        }
        if self.active_prewarm_threads.load(Ordering::Acquire) >= MAX_INFLIGHT_PREWARMS {
            return false;
        }
        {
            let Ok(mut inflight) = self.inflight_prewarms.lock() else {
                return false;
            };
            if !inflight.insert(url.clone()) {
                return true;
            }
        }
        let target_bytes = if max_bytes == 0 {
            DEFAULT_PREWARM_BYTES
        } else {
            max_bytes.min(1024 * 1024)
        };
        let eng = Arc::clone(self);
        self.active_prewarm_threads.fetch_add(1, Ordering::AcqRel);
        let url_for_thread = url.clone();
        let spawned = thread::Builder::new()
            .name("simpmusic-rs-prewarm".to_string())
            .spawn(move || {
                let _ = fetch_and_cache_head(&eng, &url_for_thread, &user_agent, target_bytes);
                if let Ok(mut inflight) = eng.inflight_prewarms.lock() {
                    inflight.remove(&url_for_thread);
                }
                eng.active_prewarm_threads.fetch_sub(1, Ordering::AcqRel);
            });
        if spawned.is_err() {
            if let Ok(mut inflight) = self.inflight_prewarms.lock() {
                inflight.remove(&url);
            }
            self.active_prewarm_threads.fetch_sub(1, Ordering::AcqRel);
            return false;
        }
        true
    }

    pub fn stats_json(&self) -> String {
        let (entries, total_bytes) = self
            .cache
            .read()
            .map(|c| (c.map.len(), c.total_bytes))
            .unwrap_or((0, 0));
        format!(
            "{{\"port\":{},\"entries\":{},\"cachedBytes\":{},\"hits\":{},\"misses\":{},\"requests\":{},\"tailRetries\":{},\"tailErrors\":{},\"urlReraces\":{}}}",
            self.port.load(Ordering::Acquire),
            entries,
            total_bytes,
            self.cache_hits.load(Ordering::Acquire),
            self.cache_misses.load(Ordering::Acquire),
            self.requests_served.load(Ordering::Acquire),
            self.tail_retries.load(Ordering::Acquire),
            self.tail_errors.load(Ordering::Acquire),
            self.url_reraces.load(Ordering::Acquire)
        )
    }
}

fn fetch_and_cache_head(
    engine: &EngineState,
    url: &str,
    user_agent: &str,
    max_bytes: usize,
) -> Result<usize, String> {
    let range_val = format!("bytes=0-{}", max_bytes.saturating_sub(1));
    let mut req = engine.agent.get(url).set("Range", &range_val);
    if !user_agent.is_empty() {
        req = req.set("User-Agent", user_agent);
    }
    let resp = req.call().map_err(|e| e.to_string())?;
    let status = resp.status();
    if status != 200 && status != 206 {
        return Err(format!("HTTP {}", status));
    }
    let content_type = resp
        .header("Content-Type")
        .unwrap_or("application/octet-stream")
        .to_string();
    let total_len = resp
        .header("Content-Range")
        .and_then(parse_content_range_total)
        .or_else(|| {
            if status == 200 {
                resp.header("Content-Length").and_then(|v| v.parse::<u64>().ok())
            } else {
                None
            }
        });
    let mut buf = Vec::with_capacity(max_bytes.min(512 * 1024));
    let mut reader = resp.into_reader().take(max_bytes as u64);
    reader.read_to_end(&mut buf).map_err(|e| e.to_string())?;
    let n = buf.len();
    if n > 0 {
        let ua_opt = if user_agent.is_empty() {
            None
        } else {
            Some(user_agent.to_string())
        };
        engine.put_head_with_ua(url.to_string(), buf, total_len, content_type, ua_opt);
    }
    Ok(n)
}

/// Strips a conflicting `range=...` query parameter from progressive stream URLs
/// (e.g. `googlevideo.com/videoplayback?...&range=0-131071`) so HTTP `Range:` headers
/// never conflict with an embedded query range. Leaves HLS/DASH manifest URLs untouched.
pub fn strip_range_query_param(url: &str) -> String {
    let lower = url.to_ascii_lowercase();
    if lower.contains(".m3u8") || lower.contains(".mpd") || !lower.contains("range=") {
        return url.to_string();
    }
    let Some((base, query)) = url.split_once('?') else {
        return url.to_string();
    };
    let (query_part, fragment) = match query.split_once('#') {
        Some((q, f)) => (q, Some(f)),
        None => (query, None),
    };
    let mut kept = Vec::new();
    let mut removed = false;
    for pair in query_part.split('&') {
        let key = pair.split('=').next().unwrap_or("");
        if key.eq_ignore_ascii_case("range") {
            removed = true;
            continue;
        }
        if !pair.is_empty() {
            kept.push(pair);
        }
    }
    if !removed {
        return url.to_string();
    }
    let mut out = String::with_capacity(url.len());
    out.push_str(base);
    if !kept.is_empty() {
        out.push('?');
        out.push_str(&kept.join("&"));
    }
    if let Some(frag) = fragment {
        out.push('#');
        out.push_str(frag);
    }
    out
}

/// Infers the canonical YouTube client User-Agent from the `c=` query parameter in a
/// `googlevideo.com` URL so tail requests always match the client that minted the stream URL.
pub fn infer_user_agent_from_url(url: &str) -> Option<&'static str> {
    let (_, query) = url.split_once('?')?;
    let query_part = query.split('#').next().unwrap_or(query);
    let mut client_param = None;
    for pair in query_part.split('&') {
        if let Some((k, v)) = pair.split_once('=') {
            if k.eq_ignore_ascii_case("c") {
                client_param = Some(v);
                break;
            }
        }
    }
    let c = client_param?.to_ascii_uppercase();
    for profile in youtube_race::RACED_CLIENTS {
        if profile.client_name.eq_ignore_ascii_case(&c) || profile.label.eq_ignore_ascii_case(&c) {
            return Some(profile.user_agent);
        }
    }
    match c.as_str() {
        "ANDROID" | "ANDROID_MUSIC" => Some(
            "com.google.android.youtube/19.29.37 (Linux; U; Android 14) gzip",
        ),
        "WEB" | "WEB_REMIX" | "MWEB" => Some(
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36",
        ),
        _ => None,
    }
}

/// Extracts the `itag=` query parameter from a YouTube/googlevideo stream URL.
pub fn extract_itag_from_url(url: &str) -> Option<i32> {
    let (_, query) = url.split_once('?')?;
    let query_part = query.split('#').next().unwrap_or(query);
    for pair in query_part.split('&') {
        if let Some((k, v)) = pair.split_once('=') {
            if k.eq_ignore_ascii_case("itag") {
                return v.parse::<i32>().ok();
            }
        }
    }
    None
}

/// Re-races YouTube InnerTube players for `video_id` when a cached stream URL expires (403/410)
/// or hits a PO-token mid-stream cutoff, invalidating any poisoned `visitorData` first and
/// selecting the matching `orig_itag` (or best compatible audio stream).
fn rerace_expired_url(
    engine: &Arc<EngineState>,
    target_id: &str,
    video_id: &str,
    orig_itag: Option<i32>,
) -> Option<(String, String)> {
    engine.url_reraces.fetch_add(1, Ordering::Relaxed);
    youtube_race::invalidate_visitor_data();
    let outcome = youtube_race::race_youtube_players(engine, video_id, "GB", "en", 5000);
    if !outcome.ok || outcome.best_audio_url.is_empty() {
        return None;
    }
    let chosen_url = orig_itag
        .and_then(|want| {
            outcome
                .streams
                .iter()
                .find(|s| s.itag == want && !s.url.is_empty())
                .map(|s| s.url.clone())
        })
        .unwrap_or(outcome.best_audio_url);
    let clean = strip_range_query_param(&chosen_url);
    let ua = outcome.user_agent;
    if let Ok(mut table) = engine.targets.write() {
        table.update_url(target_id, clean.clone(), ua.clone());
    }
    Some((clean, ua))
}

fn build_fresh_agent() -> ureq::Agent {
    ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(10))
        .timeout_read(Duration::from_secs(20))
        .max_idle_connections(0)
        .max_idle_connections_per_host(0)
        .build()
}

fn parse_content_range_start(header: &str) -> Option<u64> {
    // Format: "bytes 131072-1048575/3800000"
    let rest = header.trim().strip_prefix("bytes ")?;
    let range_part = rest.split('/').next()?.trim();
    let (start_s, _) = range_part.split_once('-')?;
    start_s.trim().parse::<u64>().ok()
}

fn parse_content_range_total(header: &str) -> Option<u64> {
    // Format: "bytes 0-262143/4123456"
    let slash = header.rfind('/')?;
    let total_str = header[slash + 1..].trim();
    if total_str == "*" {
        None
    } else {
        total_str.parse::<u64>().ok()
    }
}

fn parse_byte_range(header: Option<&str>) -> Option<(u64, Option<u64>)> {
    let raw = header?.trim();
    let rest = raw.strip_prefix("bytes=")?;
    let first = rest.split(',').next()?.trim();
    let (start_s, end_s) = first.split_once('-')?;
    if start_s.is_empty() {
        return None;
    }
    let start = start_s.trim().parse::<u64>().ok()?;
    let end = if end_s.trim().is_empty() {
        None
    } else {
        Some(end_s.trim().parse::<u64>().ok()?)
    };
    Some((start, end))
}

fn write_simple_error(stream: &mut TcpStream, code: u16, reason: &str) {
    let resp = format!(
        "HTTP/1.1 {} {}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
        code, reason
    );
    let _ = stream.write_all(resp.as_bytes());
    let _ = stream.flush();
}

fn handle_client(engine: Arc<EngineState>, mut stream: TcpStream) {
    let _ = stream.set_nodelay(true);
    let _ = stream.set_read_timeout(Some(Duration::from_secs(15)));
    // Do NOT set a short write timeout on the loopback socket: when a player pauses
    // playback for >30s, backpressure fills the loopback send buffer and a short
    // write timeout would falsely kill the stream. Client disconnects still fail
    // immediately with BrokenPipe / ConnectionReset.
    let _ = stream.set_write_timeout(None);

    let Ok(read_clone) = stream.try_clone() else {
        return;
    };
    let mut reader = BufReader::with_capacity(4096, read_clone);
    let mut request_line = String::new();
    if reader.read_line(&mut request_line).unwrap_or(0) == 0 {
        return;
    }
    let parts: Vec<&str> = request_line.trim().split_whitespace().collect();
    if parts.len() < 2 {
        write_simple_error(&mut stream, 400, "Bad Request");
        return;
    }
    let method = parts[0].to_ascii_uppercase();
    if method != "GET" && method != "HEAD" {
        write_simple_error(&mut stream, 405, "Method Not Allowed");
        return;
    }
    let raw_path = parts[1].split('?').next().unwrap_or("");

    let mut range_header: Option<String> = None;
    loop {
        let mut line = String::new();
        match reader.read_line(&mut line) {
            Ok(0) => break,
            Ok(_) => {
                let trimmed = line.trim_end_matches(&['\r', '\n'][..]);
                if trimmed.is_empty() {
                    break;
                }
                if let Some((k, v)) = trimmed.split_once(':') {
                    if k.trim().eq_ignore_ascii_case("Range") {
                        range_header = Some(v.trim().to_string());
                    }
                }
            }
            Err(_) => return,
        }
    }

    let segments: Vec<&str> = raw_path.trim_start_matches('/').split('/').collect();
    if segments.len() < 2 || segments[0] != engine.token {
        write_simple_error(&mut stream, 403, "Forbidden");
        return;
    }
    let target_id = segments[segments.len() - 1];
    let target = match engine.targets.read() {
        Ok(t) => t.get(target_id),
        Err(_) => None,
    };
    let Some(target) = target else {
        write_simple_error(&mut stream, 404, "Not Found");
        return;
    };

    engine.requests_served.fetch_add(1, Ordering::Relaxed);
    let parsed_range = parse_byte_range(range_header.as_deref());
    let req_start = parsed_range.map(|(s, _)| s).unwrap_or(0);
    let req_end = parsed_range.and_then(|(_, e)| e);

    if let Some(head) = engine.get_head(&target.upstream_url) {
        if (req_start as usize) < head.bytes.len() {
            engine.cache_hits.fetch_add(1, Ordering::Relaxed);
            let _ = serve_from_head_and_upstream(
                &engine,
                &method,
                target_id,
                &target,
                &head,
                parsed_range.is_some(),
                req_start,
                req_end,
                &mut stream,
            );
            return;
        }
    }

    engine.cache_misses.fetch_add(1, Ordering::Relaxed);
    let _ = serve_upstream_direct(
        &engine,
        &method,
        target_id,
        &target,
        range_header.as_deref(),
        &mut stream,
    );
}

/// Core resumable upstream range fetcher that streams bytes `[start_offset ..= end_offset]`
/// (or `[start_offset .. EOF]` when `end_offset` is `None`) into `emit`.
/// - Windowed Range requests (configurable via `engine.tail_chunk_size()`)
/// - Automatic resume from exact `cursor` on stale pooled connections, transport errors, 5xx, or premature EOF
/// - Fresh unpooled TLS connection on any retry so dead keep-alive sockets are never reused
/// - Client-matched `User-Agent` fallback + chunk shrink + `&range=` fallback on HTTP 403
/// - Self-healing expired-URL re-race via `youtube_race::race_youtube_players` on unrecoverable 403/410 when `video_id` is set
/// - Safe byte-skip alignment if upstream responds with HTTP 200 instead of 206
/// - Immediate abort (no retry) if `cancel` is set or `emit` fails (e.g. player disconnected/skipped)
#[allow(clippy::too_many_arguments)]
fn stream_upstream_to_sink<F>(
    engine: &Arc<EngineState>,
    target_id: &str,
    target: &ProxyTarget,
    head_ua: Option<&str>,
    start_offset: u64,
    end_offset: Option<u64>,
    cancel: Option<&AtomicBool>,
    mut emit: F,
) -> std::io::Result<()>
where
    F: FnMut(&[u8]) -> std::io::Result<()>,
{
    let mut clean_url = strip_range_query_param(&target.upstream_url);
    let orig_itag = extract_itag_from_url(&clean_url);
    let mut inferred_ua = infer_user_agent_from_url(&clean_url);
    let mut active_ua = if !target.user_agent.is_empty() {
        target.user_agent.clone()
    } else if let Some(hua) = head_ua.filter(|s| !s.is_empty()) {
        hua.to_string()
    } else {
        inferred_ua.unwrap_or("").to_string()
    };
    let mut tried_fallback_ua = false;
    let mut url_rerace_attempts: u32 = 0;
    const MAX_URL_RERACES: u32 = 3;

    let mut cursor = start_offset;
    let mut consecutive_failures: u32 = 0;
    let mut chunk_size: u64 = engine.tail_chunk_size();
    let mut use_query_range = false;
    let mut is_googlevideo = clean_url.to_ascii_lowercase().contains("googlevideo.com");

    let is_cancelled = || cancel.map_or(false, |c| c.load(Ordering::Acquire));

    while end_offset.map_or(true, |end| cursor <= end) {
        if is_cancelled() {
            return Ok(());
        }
        let chunk_start = cursor;
        let chunk_end = match end_offset {
            Some(end) => end.min(cursor.saturating_add(chunk_size - 1)),
            None => cursor.saturating_add(chunk_size - 1),
        };
        let tail_range = format!("bytes={}-{}", chunk_start, chunk_end);

        // First attempt uses the fast pooled agent; any retry uses a brand-new unpooled
        // connection so a stale/closed keep-alive socket to googlevideo.com never poisons retries.
        let fresh_agent;
        let agent = if consecutive_failures == 0 {
            &engine.agent
        } else {
            fresh_agent = build_fresh_agent();
            &fresh_agent
        };

        let mut req = if use_query_range {
            let sep = if clean_url.contains('?') { '&' } else { '?' };
            let qurl = format!("{}{}range={}-{}", clean_url, sep, chunk_start, chunk_end);
            agent.get(&qurl)
        } else {
            agent.get(&clean_url).set("Range", &tail_range)
        };
        if !active_ua.is_empty() {
            req = req.set("User-Agent", &active_ua);
        }

        let resp = match req.call() {
            Ok(r) => r,
            Err(ureq::Error::Status(416, _)) if end_offset.is_none() => {
                return Ok(());
            }
            Err(ureq::Error::Status(410, _)) => {
                if url_rerace_attempts < MAX_URL_RERACES {
                    if let Some(ref vid) = target.video_id {
                        url_rerace_attempts += 1;
                        if let Some((new_url, new_ua)) =
                            rerace_expired_url(engine, target_id, vid, orig_itag)
                        {
                            clean_url = new_url;
                            inferred_ua = infer_user_agent_from_url(&clean_url);
                            active_ua = new_ua;
                            tried_fallback_ua = false;
                            use_query_range = false;
                            chunk_size = engine.tail_chunk_size();
                            is_googlevideo =
                                clean_url.to_ascii_lowercase().contains("googlevideo.com");
                            consecutive_failures = 0;
                            engine.tail_retries.fetch_add(1, Ordering::Relaxed);
                            continue;
                        }
                    }
                }
                engine.remove_head(&target.upstream_url);
                let msg = format!("HTTP 410 Gone at cursor={} url_len={}", cursor, clean_url.len());
                engine.record_tail_error(msg.clone());
                return Err(std::io::Error::new(
                    std::io::ErrorKind::PermissionDenied,
                    msg,
                ));
            }
            Err(ureq::Error::Status(403, _)) => {
                if !tried_fallback_ua {
                    let alt = inferred_ua
                        .filter(|u| !u.is_empty() && *u != active_ua)
                        .or_else(|| head_ua.filter(|u| !u.is_empty() && *u != active_ua));
                    tried_fallback_ua = true;
                    if let Some(new_ua) = alt {
                        active_ua = new_ua.to_string();
                        consecutive_failures += 1;
                        engine.tail_retries.fetch_add(1, Ordering::Relaxed);
                        continue;
                    }
                }
                // Some googlevideo.com edge nodes reject large Range spans with 403 while
                // accepting 256-512 KiB chunks or native `&range=start-end` query params.
                if is_googlevideo && chunk_size > 256 * 1024 {
                    chunk_size = 256 * 1024;
                    consecutive_failures += 1;
                    engine.tail_retries.fetch_add(1, Ordering::Relaxed);
                    thread::sleep(Duration::from_millis(80));
                    continue;
                }
                if is_googlevideo && !use_query_range {
                    use_query_range = true;
                    consecutive_failures += 1;
                    engine.tail_retries.fetch_add(1, Ordering::Relaxed);
                    thread::sleep(Duration::from_millis(100));
                    continue;
                }
                // Unrecoverable 403 on expired URL or PO-token bucketed visitorData:
                // self-heal via fresh visitorData + live YouTube re-race if video_id is known!
                if url_rerace_attempts < MAX_URL_RERACES {
                    if let Some(ref vid) = target.video_id {
                        url_rerace_attempts += 1;
                        if let Some((new_url, new_ua)) =
                            rerace_expired_url(engine, target_id, vid, orig_itag)
                        {
                            clean_url = new_url;
                            inferred_ua = infer_user_agent_from_url(&clean_url);
                            active_ua = new_ua;
                            tried_fallback_ua = false;
                            use_query_range = false;
                            chunk_size = engine.tail_chunk_size();
                            is_googlevideo =
                                clean_url.to_ascii_lowercase().contains("googlevideo.com");
                            consecutive_failures = 0;
                            engine.tail_retries.fetch_add(1, Ordering::Relaxed);
                            continue;
                        }
                    }
                }
                consecutive_failures += 1;
                if consecutive_failures <= MAX_TAIL_RETRIES {
                    engine.tail_retries.fetch_add(1, Ordering::Relaxed);
                    thread::sleep(Duration::from_millis(150 * consecutive_failures as u64));
                    continue;
                }
                engine.remove_head(&target.upstream_url);
                let msg = format!(
                    "HTTP 403 at cursor={} chunk_size={} qrange={} reraces={}",
                    cursor, chunk_size, use_query_range, url_rerace_attempts
                );
                engine.record_tail_error(msg.clone());
                return Err(std::io::Error::new(
                    std::io::ErrorKind::PermissionDenied,
                    msg,
                ));
            }
            Err(ureq::Error::Status(code, _))
                if code >= 500 || code == 429 || code == 408 =>
            {
                consecutive_failures += 1;
                if consecutive_failures <= MAX_TAIL_RETRIES {
                    engine.tail_retries.fetch_add(1, Ordering::Relaxed);
                    let backoff_ms = if consecutive_failures == 1 {
                        0
                    } else {
                        150 * (consecutive_failures - 1) as u64
                    };
                    if backoff_ms > 0 {
                        thread::sleep(Duration::from_millis(backoff_ms));
                    }
                    continue;
                }
                engine.tail_errors.fetch_add(1, Ordering::Relaxed);
                return Err(std::io::Error::new(
                    std::io::ErrorKind::Other,
                    format!("Upstream tail returned HTTP {}", code),
                ));
            }
            Err(ureq::Error::Status(code, _)) => {
                engine.remove_head(&target.upstream_url);
                engine.tail_errors.fetch_add(1, Ordering::Relaxed);
                return Err(std::io::Error::new(
                    std::io::ErrorKind::Other,
                    format!("Upstream tail returned HTTP {}", code),
                ));
            }
            Err(ureq::Error::Transport(t)) => {
                consecutive_failures += 1;
                if consecutive_failures <= MAX_TAIL_RETRIES {
                    engine.tail_retries.fetch_add(1, Ordering::Relaxed);
                    // Immediate retry on first failure (typically stale pooled keep-alive socket)
                    let backoff_ms = if consecutive_failures == 1 {
                        0
                    } else {
                        150 * (consecutive_failures - 1) as u64
                    };
                    if backoff_ms > 0 {
                        thread::sleep(Duration::from_millis(backoff_ms));
                    }
                    continue;
                }
                engine.tail_errors.fetch_add(1, Ordering::Relaxed);
                return Err(std::io::Error::new(
                    std::io::ErrorKind::BrokenPipe,
                    format!("Upstream tail transport error: {}", t),
                ));
            }
        };

        let status = resp.status();
        if status != 200 && status != 206 {
            consecutive_failures += 1;
            if consecutive_failures <= MAX_TAIL_RETRIES {
                engine.tail_retries.fetch_add(1, Ordering::Relaxed);
                continue;
            }
            engine.tail_errors.fetch_add(1, Ordering::Relaxed);
            return Err(std::io::Error::new(
                std::io::ErrorKind::Other,
                format!("Unexpected upstream tail status {}", status),
            ));
        }

        // Determine leading bytes to discard if server ignored Range (200) or returned an earlier start.
        // Note: when `use_query_range` is true, googlevideo.com returns HTTP 200 whose body starts at `chunk_start`.
        let mut skip_bytes: u64 = if status == 200 {
            if use_query_range {
                0
            } else {
                cursor
            }
        } else if let Some(cr_start) = resp.header("Content-Range").and_then(parse_content_range_start) {
            if cr_start > cursor {
                consecutive_failures += 1;
                if consecutive_failures <= MAX_TAIL_RETRIES {
                    engine.tail_retries.fetch_add(1, Ordering::Relaxed);
                    continue;
                }
                engine.tail_errors.fetch_add(1, Ordering::Relaxed);
                return Err(std::io::Error::new(
                    std::io::ErrorKind::InvalidData,
                    format!("Upstream Content-Range gap: expected {}, got {}", cursor, cr_start),
                ));
            }
            cursor - cr_start
        } else {
            0
        };

        let mut reader = resp.into_reader();
        let mut buf = [0u8; STREAM_BUF_SIZE];
        let mut read_failed = false;
        let mut chunk_forwarded: u64 = 0;

        loop {
            if is_cancelled() {
                return Ok(());
            }
            match reader.read(&mut buf) {
                Ok(0) => break,
                Ok(n) => {
                    let mut slice_start = 0usize;
                    if skip_bytes > 0 {
                        let to_skip = (n as u64).min(skip_bytes) as usize;
                        skip_bytes -= to_skip as u64;
                        slice_start = to_skip;
                        if slice_start >= n {
                            continue;
                        }
                    }
                    let mut slice_end = n;
                    if let Some(end) = end_offset {
                        if cursor > end {
                            break;
                        }
                        let remaining = (end - cursor + 1) as usize;
                        if slice_end - slice_start > remaining {
                            slice_end = slice_start + remaining;
                        }
                    }
                    let slice = &buf[slice_start..slice_end];
                    if !slice.is_empty() {
                        // Emit error here means local client (mpv/ExoPlayer) closed the socket
                        // or channel receiver dropped. Propagate immediately; do NOT retry.
                        emit(slice)?;
                        cursor += slice.len() as u64;
                        chunk_forwarded += slice.len() as u64;
                        consecutive_failures = 0;
                    }
                    if end_offset.map_or(false, |end| cursor > end) {
                        return Ok(());
                    }
                }
                Err(_) => {
                    // Upstream mid-stream read error (reset / timeout / unexpected EOF).
                    // Break and resume from exact `cursor` on a fresh connection.
                    read_failed = true;
                    break;
                }
            }
        }

        if let Some(end) = end_offset {
            if cursor > end {
                return Ok(());
            }
            if read_failed || cursor <= chunk_end {
                // Upstream dropped before completing the requested chunk -> retry from `cursor`
                consecutive_failures += 1;
                if consecutive_failures <= MAX_TAIL_RETRIES {
                    engine.tail_retries.fetch_add(1, Ordering::Relaxed);
                    let backoff_ms = if consecutive_failures == 1 {
                        0
                    } else {
                        150 * (consecutive_failures - 1) as u64
                    };
                    if backoff_ms > 0 {
                        thread::sleep(Duration::from_millis(backoff_ms));
                    }
                    continue;
                }
                let msg = format!("Upstream tail truncated at cursor={} (chunk_end={} read_failed={})", cursor, chunk_end, read_failed);
                engine.record_tail_error(msg.clone());
                return Err(std::io::Error::new(
                    std::io::ErrorKind::UnexpectedEof,
                    msg,
                ));
            }
        } else {
            // Unknown total length
            if read_failed {
                consecutive_failures += 1;
                if consecutive_failures <= MAX_TAIL_RETRIES {
                    engine.tail_retries.fetch_add(1, Ordering::Relaxed);
                    let backoff_ms = if consecutive_failures == 1 {
                        0
                    } else {
                        150 * (consecutive_failures - 1) as u64
                    };
                    if backoff_ms > 0 {
                        thread::sleep(Duration::from_millis(backoff_ms));
                    }
                    continue;
                }
                engine.tail_errors.fetch_add(1, Ordering::Relaxed);
                return Err(std::io::Error::new(
                    std::io::ErrorKind::UnexpectedEof,
                    format!("Upstream tail read failed at byte {}", cursor),
                ));
            }
            if (!use_query_range && status == 200) || chunk_forwarded == 0 || cursor <= chunk_end {
                // Clean EOF on full response or short final chunk
                return Ok(());
            }
        }
    }

    Ok(())
}

fn stream_upstream_range(
    engine: &Arc<EngineState>,
    target_id: &str,
    target: &ProxyTarget,
    head_ua: Option<&str>,
    start_offset: u64,
    end_offset: Option<u64>,
    stream: &mut TcpStream,
) -> std::io::Result<()> {
    let res = stream_upstream_to_sink(
        engine,
        target_id,
        target,
        head_ua,
        start_offset,
        end_offset,
        None,
        |slice| stream.write_all(slice),
    );
    let _ = stream.flush();
    res
}

/// Spawns a background producer thread that opens the upstream tail (`bytes=start_offset-`)
/// IMMEDIATELY and streams 32 KiB chunks into a bounded `mpsc::sync_channel` lookahead buffer
/// while the caller is still flushing the RAM head chunk to the player.
fn spawn_eager_tail_prefetch(
    engine: &Arc<EngineState>,
    target_id: &str,
    target: &ProxyTarget,
    head_ua: Option<&str>,
    start_offset: u64,
    end_offset: Option<u64>,
) -> (
    mpsc::Receiver<Result<Vec<u8>, std::io::Error>>,
    Arc<AtomicBool>,
) {
    let queue_cap = engine.prefetch_queue_chunks.load(Ordering::Acquire).max(4);
    let (tx, rx) = mpsc::sync_channel::<Result<Vec<u8>, std::io::Error>>(queue_cap);
    let cancel = Arc::new(AtomicBool::new(false));
    let cancel_bg = Arc::clone(&cancel);
    let eng_bg = Arc::clone(engine);
    let tid_bg = target_id.to_string();
    let target_bg = target.clone();
    let hua_bg = head_ua.map(|s| s.to_string());

    let spawn_res = thread::Builder::new()
        .name("simpmusic-rs-tail-prefetch".to_string())
        .spawn(move || {
            let tx_err = tx.clone();
            let res = stream_upstream_to_sink(
                &eng_bg,
                &tid_bg,
                &target_bg,
                hua_bg.as_deref(),
                start_offset,
                end_offset,
                Some(&cancel_bg),
                move |slice| {
                    tx.send(Ok(slice.to_vec())).map_err(|_| {
                        std::io::Error::new(std::io::ErrorKind::BrokenPipe, "prefetch receiver dropped")
                    })
                },
            );
            if let Err(e) = res {
                if !cancel_bg.load(Ordering::Acquire) {
                    let _ = tx_err.send(Err(e));
                }
            }
        });

    if let Err(e) = spawn_res {
        // Fallback if OS thread spawn fails: return error on channel
        let (etx, erx) = mpsc::sync_channel(1);
        let _ = etx.send(Err(e));
        return (erx, cancel);
    }

    (rx, cancel)
}

#[allow(clippy::too_many_arguments)]
fn serve_from_head_and_upstream(
    engine: &Arc<EngineState>,
    method: &str,
    target_id: &str,
    target: &ProxyTarget,
    head: &HeadEntry,
    has_range: bool,
    req_start: u64,
    req_end: Option<u64>,
    stream: &mut TcpStream,
) -> std::io::Result<()> {
    let head_len = head.bytes.len() as u64;
    let eager = engine.eager_prefetch.load(Ordering::Acquire);

    if let Some(total) = head.total_len {
        if req_start >= total {
            let hdr = format!(
                "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */{}\r\nConnection: close\r\n\r\n",
                total
            );
            stream.write_all(hdr.as_bytes())?;
            return stream.flush();
        }
        let eff_end = req_end.unwrap_or(total - 1).min(total - 1);
        if req_start > eff_end {
            let hdr = format!(
                "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */{}\r\nConnection: close\r\n\r\n",
                total
            );
            stream.write_all(hdr.as_bytes())?;
            return stream.flush();
        }

        // 0. EAGER PARALLEL TAIL PREFETCH: for GET requests extending past head_len,
        // spawn the upstream tail producer thread BEFORE flushing the RAM head so
        // the YouTube tail is ALREADY open & buffering in RAM when byte head_len is reached!
        let needs_tail = method == "GET" && eff_end >= head_len;
        let prefetch = if needs_tail && eager {
            Some(spawn_eager_tail_prefetch(
                engine,
                target_id,
                target,
                head.user_agent.as_deref(),
                head_len,
                Some(eff_end),
            ))
        } else {
            None
        };

        let resp_len = eff_end - req_start + 1;
        let hdr = if has_range {
            format!(
                "HTTP/1.1 206 Partial Content\r\nContent-Type: {}\r\nAccept-Ranges: bytes\r\nContent-Range: bytes {}-{}/{}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                head.content_type, req_start, eff_end, total, resp_len
            )
        } else {
            format!(
                "HTTP/1.1 200 OK\r\nContent-Type: {}\r\nAccept-Ranges: bytes\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                head.content_type, resp_len
            )
        };
        if let Err(e) = stream.write_all(hdr.as_bytes()) {
            if let Some((_, cancel)) = prefetch {
                cancel.store(true, Ordering::Release);
            }
            return Err(e);
        }
        if method == "HEAD" {
            return stream.flush();
        }

        // 1. Instant <0.1ms RAM flush of cached head bytes (in parallel with tail prefetch)!
        let head_copy_end = (eff_end + 1).min(head_len) as usize;
        let start_idx = req_start as usize;
        if start_idx < head_copy_end {
            if let Err(e) = stream
                .write_all(&head.bytes[start_idx..head_copy_end])
                .and_then(|_| stream.flush())
            {
                if let Some((_, cancel)) = prefetch {
                    cancel.store(true, Ordering::Release);
                }
                return Err(e);
            }
        }

        // 2. Seamlessly drain the pre-buffered tail (or lazy stream if eager is disabled)
        if needs_tail {
            if let Some((rx, cancel)) = prefetch {
                for item in rx {
                    match item {
                        Ok(chunk) => {
                            if let Err(e) = stream.write_all(&chunk) {
                                cancel.store(true, Ordering::Release);
                                return Err(e);
                            }
                        }
                        Err(e) => {
                            cancel.store(true, Ordering::Release);
                            return Err(e);
                        }
                    }
                }
                return stream.flush();
            } else {
                return stream_upstream_range(
                    engine,
                    target_id,
                    target,
                    head.user_agent.as_deref(),
                    head_len,
                    Some(eff_end),
                    stream,
                );
            }
        }
        return Ok(());
    }

    // Unknown total length: spawn eager prefetch immediately, send headers + RAM head, then drain tail.
    let needs_tail = method == "GET" && req_end.map_or(true, |e| e >= head_len);
    let prefetch = if needs_tail && eager {
        Some(spawn_eager_tail_prefetch(
            engine,
            target_id,
            target,
            head.user_agent.as_deref(),
            head_len,
            req_end,
        ))
    } else {
        None
    };

    let hdr = format!(
        "HTTP/1.1 200 OK\r\nContent-Type: {}\r\nAccept-Ranges: bytes\r\nConnection: close\r\n\r\n",
        head.content_type
    );
    if let Err(e) = stream.write_all(hdr.as_bytes()) {
        if let Some((_, cancel)) = prefetch {
            cancel.store(true, Ordering::Release);
        }
        return Err(e);
    }
    if method == "HEAD" {
        return stream.flush();
    }
    let start_idx = req_start as usize;
    if start_idx < head.bytes.len() {
        if let Err(e) = stream
            .write_all(&head.bytes[start_idx..])
            .and_then(|_| stream.flush())
        {
            if let Some((_, cancel)) = prefetch {
                cancel.store(true, Ordering::Release);
            }
            return Err(e);
        }
    }
    if needs_tail {
        if let Some((rx, cancel)) = prefetch {
            for item in rx {
                match item {
                    Ok(chunk) => {
                        if let Err(e) = stream.write_all(&chunk) {
                            cancel.store(true, Ordering::Release);
                            return Err(e);
                        }
                    }
                    Err(e) => {
                        cancel.store(true, Ordering::Release);
                        return Err(e);
                    }
                }
            }
            return stream.flush();
        } else {
            return stream_upstream_range(
                engine,
                target_id,
                target,
                head.user_agent.as_deref(),
                head_len,
                req_end,
                stream,
            );
        }
    }
    Ok(())
}

fn serve_upstream_direct(
    engine: &Arc<EngineState>,
    method: &str,
    target_id: &str,
    target: &ProxyTarget,
    range_header: Option<&str>,
    stream: &mut TcpStream,
) -> std::io::Result<()> {
    let mut clean_url = strip_range_query_param(&target.upstream_url);
    let orig_itag = extract_itag_from_url(&clean_url);
    let mut inferred_ua = infer_user_agent_from_url(&clean_url);
    let mut active_ua = if !target.user_agent.is_empty() {
        target.user_agent.clone()
    } else {
        inferred_ua.unwrap_or("").to_string()
    };
    let mut tried_fallback_ua = false;
    let mut url_rerace_attempts: u32 = 0;
    const MAX_URL_RERACES: u32 = 3;

    let mut attempt: u32 = 0;
    let resp = loop {
        let fresh_agent;
        let agent = if attempt == 0 {
            &engine.agent
        } else {
            fresh_agent = build_fresh_agent();
            &fresh_agent
        };
        let mut req = if method == "HEAD" {
            agent.head(&clean_url)
        } else {
            agent.get(&clean_url)
        };
        if !active_ua.is_empty() {
            req = req.set("User-Agent", &active_ua);
        }
        if let Some(rh) = range_header {
            req = req.set("Range", rh);
        }
        match req.call() {
            Ok(r) => break r,
            Err(ureq::Error::Status(403, _)) if !tried_fallback_ua => {
                tried_fallback_ua = true;
                if let Some(alt) = inferred_ua.filter(|u| !u.is_empty() && *u != active_ua) {
                    active_ua = alt.to_string();
                    attempt += 1;
                    engine.tail_retries.fetch_add(1, Ordering::Relaxed);
                    continue;
                }
                if url_rerace_attempts < MAX_URL_RERACES {
                    if let Some(ref vid) = target.video_id {
                        url_rerace_attempts += 1;
                        if let Some((new_url, new_ua)) =
                            rerace_expired_url(engine, target_id, vid, orig_itag)
                        {
                            clean_url = new_url;
                            inferred_ua = infer_user_agent_from_url(&clean_url);
                            active_ua = new_ua;
                            attempt += 1;
                            engine.tail_retries.fetch_add(1, Ordering::Relaxed);
                            continue;
                        }
                    }
                }
                write_simple_error(stream, 403, "Upstream Error");
                return Ok(());
            }
            Err(ureq::Error::Status(code, _))
                if (code == 403 || code == 410) && url_rerace_attempts < MAX_URL_RERACES =>
            {
                if let Some(ref vid) = target.video_id {
                    url_rerace_attempts += 1;
                    if let Some((new_url, new_ua)) =
                        rerace_expired_url(engine, target_id, vid, orig_itag)
                    {
                        clean_url = new_url;
                        inferred_ua = infer_user_agent_from_url(&clean_url);
                        active_ua = new_ua;
                        attempt += 1;
                        engine.tail_retries.fetch_add(1, Ordering::Relaxed);
                        continue;
                    }
                }
                write_simple_error(stream, code, "Upstream Error");
                return Ok(());
            }
            Err(ureq::Error::Status(code, _))
                if (code >= 500 || code == 429 || code == 408) && attempt < 3 =>
            {
                attempt += 1;
                engine.tail_retries.fetch_add(1, Ordering::Relaxed);
                thread::sleep(Duration::from_millis(150 * attempt as u64));
                continue;
            }
            Err(ureq::Error::Status(code, _)) => {
                write_simple_error(stream, code, "Upstream Error");
                return Ok(());
            }
            Err(ureq::Error::Transport(_)) if attempt < 3 => {
                attempt += 1;
                engine.tail_retries.fetch_add(1, Ordering::Relaxed);
                if attempt > 1 {
                    thread::sleep(Duration::from_millis(150 * (attempt - 1) as u64));
                }
                continue;
            }
            Err(_) => {
                write_simple_error(stream, 502, "Bad Gateway");
                return Ok(());
            }
        }
    };

    let status = resp.status();
    let status_text = resp.status_text();
    let expected_len = resp
        .header("Content-Length")
        .and_then(|v| v.parse::<u64>().ok());
    let range_start = if status == 206 {
        resp.header("Content-Range")
            .and_then(parse_content_range_start)
            .or_else(|| parse_byte_range(range_header).map(|(s, _)| s))
            .unwrap_or(0)
    } else {
        0
    };

    let mut hdr = format!("HTTP/1.1 {} {}\r\n", status, status_text);
    for name in ["Content-Type", "Content-Length", "Content-Range", "Accept-Ranges"] {
        if let Some(v) = resp.header(name) {
            hdr.push_str(&format!("{}: {}\r\n", name, v));
        }
    }
    hdr.push_str("Connection: close\r\n\r\n");
    stream.write_all(hdr.as_bytes())?;
    if method == "HEAD" {
        return stream.flush();
    }

    let mut reader = resp.into_reader();
    let mut buf = [0u8; STREAM_BUF_SIZE];
    let mut forwarded: u64 = 0;
    let mut upstream_err = false;
    loop {
        match reader.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => {
                stream.write_all(&buf[..n])?;
                forwarded += n as u64;
            }
            Err(_) => {
                upstream_err = true;
                break;
            }
        }
    }
    stream.flush()?;

    // If upstream truncated or dropped mid-stream on a known-length GET, seamlessly resume the rest!
    if let Some(exp) = expected_len {
        if (upstream_err || forwarded < exp) && forwarded < exp {
            let resume_start = range_start + forwarded;
            let resume_end = range_start + exp - 1;
            let mut updated_target = target.clone();
            updated_target.upstream_url = clean_url;
            updated_target.user_agent = active_ua.clone();
            engine.tail_retries.fetch_add(1, Ordering::Relaxed);
            return stream_upstream_range(
                engine,
                target_id,
                &updated_target,
                if active_ua.is_empty() { None } else { Some(&active_ua) },
                resume_start,
                Some(resume_end),
                stream,
            );
        }
    }
    Ok(())
}

// ======================= JNI EXPORTS (PC .dll + Android .so) =======================
// Java/Kotlin class: com.simpmusic.nativeaudio.RustAudioBridge

fn get_jstring(env: &mut JNIEnv, s: JString) -> String {
    env.get_string(&s).map(|js| js.into()).unwrap_or_default()
}

#[no_mangle]
pub extern "system" fn Java_com_simpmusic_nativeaudio_RustAudioBridge_nativeStartProxy(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    match ENGINE.ensure_proxy_started() {
        Ok(port) => port as jint,
        Err(_) => -1,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_simpmusic_nativeaudio_RustAudioBridge_nativeWrapUrl(
    mut env: JNIEnv,
    _class: JClass,
    upstream_url: JString,
    user_agent: JString,
) -> jstring {
    let url = get_jstring(&mut env, upstream_url);
    let ua = get_jstring(&mut env, user_agent);
    let wrapped = ENGINE.wrap_url(&url, &ua);
    env.new_string(wrapped)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_simpmusic_nativeaudio_RustAudioBridge_nativeWrapUrlWithVideoId(
    mut env: JNIEnv,
    _class: JClass,
    upstream_url: JString,
    user_agent: JString,
    video_id: JString,
) -> jstring {
    let url = get_jstring(&mut env, upstream_url);
    let ua = get_jstring(&mut env, user_agent);
    let vid = get_jstring(&mut env, video_id);
    let vid_opt = if vid.trim().is_empty() {
        None
    } else {
        Some(vid.as_str())
    };
    let wrapped = ENGINE.wrap_url_with_video_id(&url, &ua, vid_opt);
    env.new_string(wrapped)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_simpmusic_nativeaudio_RustAudioBridge_nativePutHead(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
    bytes: JByteArray,
    total_length: jlong,
    content_type: JString,
) {
    let url_s = get_jstring(&mut env, url);
    let ct_s = get_jstring(&mut env, content_type);
    if let Ok(raw) = env.convert_byte_array(bytes) {
        let total = if total_length > 0 {
            Some(total_length as u64)
        } else {
            None
        };
        ENGINE.put_head(url_s, raw, total, ct_s);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_simpmusic_nativeaudio_RustAudioBridge_nativeGetHead(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
) -> jbyteArray {
    let url_s = get_jstring(&mut env, url);
    let Some(entry) = ENGINE.get_head(&url_s) else {
        return std::ptr::null_mut();
    };
    env.byte_array_from_slice(&entry.bytes)
        .map(|arr| arr.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_simpmusic_nativeaudio_RustAudioBridge_nativeGetHeadTotalLength(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
) -> jlong {
    let url_s = get_jstring(&mut env, url);
    match ENGINE.get_head(&url_s).and_then(|e| e.total_len) {
        Some(len) => len as jlong,
        None => -1,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_simpmusic_nativeaudio_RustAudioBridge_nativeRemoveHead(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
) {
    let url_s = get_jstring(&mut env, url);
    ENGINE.remove_head(&url_s);
}

#[no_mangle]
pub extern "system" fn Java_com_simpmusic_nativeaudio_RustAudioBridge_nativePrewarmUrl(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
    user_agent: JString,
    max_bytes: jint,
) -> jboolean {
    let url_s = get_jstring(&mut env, url);
    let ua_s = get_jstring(&mut env, user_agent);
    let cap = if max_bytes > 0 {
        max_bytes as usize
    } else {
        DEFAULT_PREWARM_BYTES
    };
    if ENGINE.prewarm_url(url_s, ua_s, cap) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_simpmusic_nativeaudio_RustAudioBridge_nativeStatsJson(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    let json = ENGINE.stats_json();
    env.new_string(json)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_simpmusic_nativeaudio_RustAudioBridge_nativeRaceYouTubePlayer(
    mut env: JNIEnv,
    _class: JClass,
    video_id: JString,
    gl: JString,
    hl: JString,
    timeout_ms: jlong,
) -> jstring {
    let vid = get_jstring(&mut env, video_id);
    let gl_s = get_jstring(&mut env, gl);
    let hl_s = get_jstring(&mut env, hl);
    let gl_eff = if gl_s.is_empty() { "GB" } else { &gl_s };
    let hl_eff = if hl_s.is_empty() { "en" } else { &hl_s };
    let outcome = youtube_race::race_youtube_players(
        &ENGINE,
        &vid,
        gl_eff,
        hl_eff,
        if timeout_ms > 0 { timeout_ms as u64 } else { 6000 },
    );
    let json = serde_json::to_string(&outcome).unwrap_or_else(|_| "{\"ok\":false}".to_string());
    env.new_string(json)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_maxrave_kotlinytmusicscraper_RustYouTubeRacer_nativeRacePlayer(
    mut env: JNIEnv,
    _class: JClass,
    video_id: JString,
    gl: JString,
    hl: JString,
    timeout_ms: jlong,
) -> jstring {
    let vid = get_jstring(&mut env, video_id);
    let gl_s = get_jstring(&mut env, gl);
    let hl_s = get_jstring(&mut env, hl);
    let gl_eff = if gl_s.is_empty() { "GB" } else { &gl_s };
    let hl_eff = if hl_s.is_empty() { "en" } else { &hl_s };
    let outcome = youtube_race::race_youtube_players(
        &ENGINE,
        &vid,
        gl_eff,
        hl_eff,
        if timeout_ms > 0 { timeout_ms as u64 } else { 6000 },
    );
    let json = serde_json::to_string(&outcome).unwrap_or_else(|_| "{\"ok\":false}".to_string());
    env.new_string(json)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_maxrave_kotlinytmusicscraper_RustYouTubeRacer_nativeWarmUpVisitor(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    if youtube_race::get_or_fetch_visitor_data().is_some() {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_maxrave_kotlinytmusicscraper_RustYouTubeRacer_nativeGetHead(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
) -> jbyteArray {
    let url_s = get_jstring(&mut env, url);
    let Some(entry) = ENGINE.get_head(&url_s) else {
        return std::ptr::null_mut();
    };
    env.byte_array_from_slice(&entry.bytes)
        .map(|arr| arr.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_maxrave_kotlinytmusicscraper_RustYouTubeRacer_nativeGetHeadTotalLength(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
) -> jlong {
    let url_s = get_jstring(&mut env, url);
    match ENGINE.get_head(&url_s).and_then(|e| e.total_len) {
        Some(len) => len as jlong,
        None => -1,
    }
}

// ======================= C ABI DIAGNOSTIC EXPORTS =======================

#[no_mangle]
pub extern "C" fn simpmusic_audio_start_proxy() -> i32 {
    match ENGINE.ensure_proxy_started() {
        Ok(port) => port as i32,
        Err(_) => -1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn spawn_mock_upstream(payload: Arc<Vec<u8>>) -> u16 {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        thread::spawn(move || {
            for incoming in listener.incoming() {
                let Ok(mut sock) = incoming else { break };
                let data = Arc::clone(&payload);
                thread::spawn(move || {
                    let mut reader = BufReader::new(sock.try_clone().unwrap());
                    let mut req_line = String::new();
                    if reader.read_line(&mut req_line).unwrap_or(0) == 0 {
                        return;
                    }
                    let method = req_line.split_whitespace().next().unwrap_or("GET");
                    let mut range_hdr: Option<String> = None;
                    loop {
                        let mut line = String::new();
                        if reader.read_line(&mut line).unwrap_or(0) == 0 {
                            break;
                        }
                        if line.trim().is_empty() {
                            break;
                        }
                        if let Some((k, v)) = line.split_once(':') {
                            if k.trim().eq_ignore_ascii_case("Range") {
                                range_hdr = Some(v.trim().to_string());
                            }
                        }
                    }
                    let total = data.len() as u64;
                    if let Some((s, e)) = parse_byte_range(range_hdr.as_deref()) {
                        let end = e.unwrap_or(total - 1).min(total - 1);
                        let slice = &data[s as usize..=end as usize];
                        let hdr = format!(
                            "HTTP/1.1 206 Partial Content\r\nContent-Type: audio/mp4\r\nAccept-Ranges: bytes\r\nContent-Range: bytes {}-{}/{}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                            s, end, total, slice.len()
                        );
                        let _ = sock.write_all(hdr.as_bytes());
                        if method != "HEAD" {
                            let _ = sock.write_all(slice);
                        }
                    } else {
                        let hdr = format!(
                            "HTTP/1.1 200 OK\r\nContent-Type: audio/mp4\r\nAccept-Ranges: bytes\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                            total
                        );
                        let _ = sock.write_all(hdr.as_bytes());
                        if method != "HEAD" {
                            let _ = sock.write_all(&data);
                        }
                    }
                    let _ = sock.flush();
                });
            }
        });
        port
    }

    #[test]
    fn head_plus_tail_streams_exact_bytes_and_sub_ms_first_byte() {
        let engine = Arc::new(EngineState::new());
        let payload: Arc<Vec<u8>> = Arc::new((0..512 * 1024).map(|i| (i % 251) as u8).collect());
        let up_port = spawn_mock_upstream(Arc::clone(&payload));
        let up_url = format!("http://127.0.0.1:{}/track.m4a", up_port);

        // Pre-populate 128 KiB head in native Rust RAM cache
        engine.put_head(
            up_url.clone(),
            payload[..128 * 1024].to_vec(),
            Some(payload.len() as u64),
            "audio/mp4".to_string(),
        );

        let proxy_url = engine.wrap_url(&up_url, "SimpMusic-Test/1.0");
        assert!(proxy_url.starts_with("http://127.0.0.1:"));

        let t0 = Instant::now();
        let resp = ureq::get(&proxy_url).call().unwrap();
        assert_eq!(resp.status(), 200);
        let mut reader = resp.into_reader();
        let mut first_buf = [0u8; 4096];
        reader.read_exact(&mut first_buf).unwrap();
        let first_byte_ms = t0.elapsed().as_millis();
        assert!(first_byte_ms < 250, "Expected fast RAM first-chunk, got {}ms", first_byte_ms);

        let mut received = Vec::with_capacity(payload.len());
        received.extend_from_slice(&first_buf);
        reader.read_to_end(&mut received).unwrap();
        assert_eq!(received.len(), payload.len());
        assert_eq!(received, *payload);
        assert_eq!(engine.cache_hits.load(Ordering::Relaxed), 1);
    }

    #[test]
    fn range_seek_mid_track_returns_206_exact_slice() {
        let engine = Arc::new(EngineState::new());
        let payload: Arc<Vec<u8>> = Arc::new((0..400 * 1024).map(|i| ((i * 7) % 256) as u8).collect());
        let up_port = spawn_mock_upstream(Arc::clone(&payload));
        let up_url = format!("http://127.0.0.1:{}/seek.webm", up_port);
        engine.put_head(
            up_url.clone(),
            payload[..64 * 1024].to_vec(),
            Some(payload.len() as u64),
            "audio/webm".to_string(),
        );
        let proxy_url = engine.wrap_url(&up_url, "SimpMusic-Test/1.0");
        let resp = ureq::get(&proxy_url)
            .set("Range", "bytes=200000-299999")
            .call()
            .unwrap();
        assert_eq!(resp.status(), 206);
        let mut out = Vec::new();
        resp.into_reader().read_to_end(&mut out).unwrap();
        assert_eq!(out.len(), 100_000);
        assert_eq!(out, &payload[200_000..=299_999]);
    }

    #[test]
    fn prewarm_url_populates_cache_and_rejects_bad_token() {
        let engine = Arc::new(EngineState::new());
        let payload: Arc<Vec<u8>> = Arc::new((0..300 * 1024).map(|i| (i % 199) as u8).collect());
        let up_port = spawn_mock_upstream(Arc::clone(&payload));
        let up_url = format!("http://127.0.0.1:{}/warm.m4a", up_port);

        let n = fetch_and_cache_head(&engine, &up_url, "SimpMusic-Test/1.0", 128 * 1024).unwrap();
        assert_eq!(n, 128 * 1024);
        let cached = engine.get_head(&up_url).unwrap();
        assert_eq!(cached.total_len, Some(payload.len() as u64));
        assert_eq!(&cached.bytes[..], &payload[..128 * 1024]);

        let port = engine.ensure_proxy_started().unwrap();
        let bad_url = format!("http://127.0.0.1:{}/wrongtoken/1", port);
        let err = ureq::get(&bad_url).call().unwrap_err();
        match err {
            ureq::Error::Status(code, _) => assert_eq!(code, 403),
            other => panic!("Expected 403, got {:?}", other),
        }
    }

    #[test]
    fn strip_range_and_infer_ua_work_for_googlevideo_urls() {
        let raw = "https://rr1---sn.googlevideo.com/videoplayback?expire=123&range=0-131071&c=VISIONOS&itag=251";
        let clean = strip_range_query_param(raw);
        assert_eq!(
            clean,
            "https://rr1---sn.googlevideo.com/videoplayback?expire=123&c=VISIONOS&itag=251"
        );
        let ua = infer_user_agent_from_url(&clean).unwrap();
        assert!(ua.starts_with("com.google.visionos.youtube/"));

        let hls = "https://manifest.googlevideo.com/api/manifest/hls_playlist/index.m3u8?range=0-100";
        assert_eq!(strip_range_query_param(hls), hls);
    }

    #[test]
    fn tail_retries_on_drop_503_and_midstream_truncation() {
        let engine = Arc::new(EngineState::new());
        let payload: Arc<Vec<u8>> = Arc::new((0..512 * 1024).map(|i| ((i * 13) % 251) as u8).collect());
        let hits = Arc::new(AtomicUsize::new(0));

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let data_srv = Arc::clone(&payload);
        let hits_srv = Arc::clone(&hits);
        thread::spawn(move || {
            for incoming in listener.incoming() {
                let Ok(mut sock) = incoming else { break };
                let data = Arc::clone(&data_srv);
                let hit_num = hits_srv.fetch_add(1, Ordering::AcqRel);
                thread::spawn(move || {
                    let mut reader = BufReader::new(sock.try_clone().unwrap());
                    let mut req_line = String::new();
                    if reader.read_line(&mut req_line).unwrap_or(0) == 0 {
                        return;
                    }
                    let mut range_hdr: Option<String> = None;
                    loop {
                        let mut line = String::new();
                        if reader.read_line(&mut line).unwrap_or(0) == 0 || line.trim().is_empty() {
                            break;
                        }
                        if let Some((k, v)) = line.split_once(':') {
                            if k.trim().eq_ignore_ascii_case("Range") {
                                range_hdr = Some(v.trim().to_string());
                            }
                        }
                    }
                    // Attempt 0: drop TCP socket abruptly (simulates stale keep-alive connection)
                    if hit_num == 0 {
                        return;
                    }
                    // Attempt 1: transient 503
                    if hit_num == 1 {
                        let _ = sock.write_all(
                            b"HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                        );
                        return;
                    }
                    let total = data.len() as u64;
                    let (s, e) = parse_byte_range(range_hdr.as_deref()).unwrap_or((0, None));
                    let end = e.unwrap_or(total - 1).min(total - 1);
                    let slice = &data[s as usize..=end as usize];
                    let hdr = format!(
                        "HTTP/1.1 206 Partial Content\r\nContent-Type: audio/webm\r\nContent-Range: bytes {}-{}/{}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                        s, end, total, slice.len()
                    );
                    let _ = sock.write_all(hdr.as_bytes());
                    // Attempt 2: send only 64 KiB then prematurely close TCP socket!
                    if hit_num == 2 {
                        let partial = slice.len().min(64 * 1024);
                        let _ = sock.write_all(&slice[..partial]);
                    } else {
                        let _ = sock.write_all(slice);
                    }
                    let _ = sock.flush();
                });
            }
        });

        let up_url = format!("http://127.0.0.1:{}/flaky.webm", port);
        engine.put_head(
            up_url.clone(),
            payload[..128 * 1024].to_vec(),
            Some(payload.len() as u64),
            "audio/webm".to_string(),
        );
        let proxy_url = engine.wrap_url(&up_url, "SimpMusic-Test/1.0");
        let resp = ureq::get(&proxy_url).call().unwrap();
        assert_eq!(resp.status(), 200);
        let mut received = Vec::new();
        resp.into_reader().read_to_end(&mut received).unwrap();
        assert_eq!(received.len(), payload.len());
        assert_eq!(received, *payload);
        assert!(engine.tail_retries.load(Ordering::Relaxed) >= 3);
        assert_eq!(engine.tail_errors.load(Ordering::Relaxed), 0);
    }

    #[test]
    fn tail_recovers_from_403_with_client_matched_ua_and_strips_range_query() {
        let engine = Arc::new(EngineState::new());
        let payload: Arc<Vec<u8>> = Arc::new((0..300 * 1024).map(|i| (i % 239) as u8).collect());

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let data_srv = Arc::clone(&payload);
        thread::spawn(move || {
            for incoming in listener.incoming() {
                let Ok(mut sock) = incoming else { break };
                let data = Arc::clone(&data_srv);
                thread::spawn(move || {
                    let mut reader = BufReader::new(sock.try_clone().unwrap());
                    let mut req_line = String::new();
                    if reader.read_line(&mut req_line).unwrap_or(0) == 0 {
                        return;
                    }
                    let path = req_line.split_whitespace().nth(1).unwrap_or("");
                    let mut range_hdr: Option<String> = None;
                    let mut ua_hdr = String::new();
                    loop {
                        let mut line = String::new();
                        if reader.read_line(&mut line).unwrap_or(0) == 0 || line.trim().is_empty() {
                            break;
                        }
                        if let Some((k, v)) = line.split_once(':') {
                            if k.trim().eq_ignore_ascii_case("Range") {
                                range_hdr = Some(v.trim().to_string());
                            } else if k.trim().eq_ignore_ascii_case("User-Agent") {
                                ua_hdr = v.trim().to_string();
                            }
                        }
                    }
                    // Reject if range= query param wasn't stripped or if UA doesn't match VISIONOS
                    if path.contains("range=") || !ua_hdr.starts_with("com.google.visionos.youtube/") {
                        let _ = sock.write_all(
                            b"HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                        );
                        return;
                    }
                    let total = data.len() as u64;
                    let (s, e) = parse_byte_range(range_hdr.as_deref()).unwrap_or((0, None));
                    let end = e.unwrap_or(total - 1).min(total - 1);
                    let slice = &data[s as usize..=end as usize];
                    let hdr = format!(
                        "HTTP/1.1 206 Partial Content\r\nContent-Type: audio/webm\r\nContent-Range: bytes {}-{}/{}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                        s, end, total, slice.len()
                    );
                    let _ = sock.write_all(hdr.as_bytes());
                    let _ = sock.write_all(slice);
                    let _ = sock.flush();
                });
            }
        });

        let up_url = format!(
            "http://127.0.0.1:{}/videoplayback?c=VISIONOS&range=0-131071&itag=251",
            port
        );
        engine.put_head(
            up_url.clone(),
            payload[..128 * 1024].to_vec(),
            Some(payload.len() as u64),
            "audio/webm".to_string(),
        );
        // Deliberately pass a mismatched UA to verify 403 -> client-matched UA fallback!
        let proxy_url = engine.wrap_url(&up_url, "WrongBrowser/1.0");
        let resp = ureq::get(&proxy_url).call().unwrap();
        assert_eq!(resp.status(), 200);
        let mut received = Vec::new();
        resp.into_reader().read_to_end(&mut received).unwrap();
        assert_eq!(received.len(), payload.len());
        assert_eq!(received, *payload);
        assert!(engine.tail_retries.load(Ordering::Relaxed) >= 1);
    }

    #[test]
    fn tail_aligns_correctly_when_upstream_ignores_range_and_returns_200() {
        let engine = Arc::new(EngineState::new());
        let payload: Arc<Vec<u8>> = Arc::new((0..300 * 1024).map(|i| ((i * 5) % 251) as u8).collect());

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let data_srv = Arc::clone(&payload);
        thread::spawn(move || {
            for incoming in listener.incoming() {
                let Ok(mut sock) = incoming else { break };
                let data = Arc::clone(&data_srv);
                thread::spawn(move || {
                    let mut reader = BufReader::new(sock.try_clone().unwrap());
                    loop {
                        let mut line = String::new();
                        if reader.read_line(&mut line).unwrap_or(0) == 0 || line.trim().is_empty() {
                            break;
                        }
                    }
                    let hdr = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: audio/mp4\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                        data.len()
                    );
                    let _ = sock.write_all(hdr.as_bytes());
                    let _ = sock.write_all(&data);
                    let _ = sock.flush();
                });
            }
        });

        let up_url = format!("http://127.0.0.1:{}/no_range.m4a", port);
        engine.put_head(
            up_url.clone(),
            payload[..128 * 1024].to_vec(),
            Some(payload.len() as u64),
            "audio/mp4".to_string(),
        );
        let proxy_url = engine.wrap_url(&up_url, "SimpMusic-Test/1.0");
        let resp = ureq::get(&proxy_url).call().unwrap();
        assert_eq!(resp.status(), 200);
        let mut received = Vec::new();
        resp.into_reader().read_to_end(&mut received).unwrap();
        assert_eq!(received.len(), payload.len());
        assert_eq!(received, *payload);
    }

    #[test]
    fn eager_parallel_prefetch_hides_upstream_latency_at_head_boundary() {
        let engine = Arc::new(EngineState::new());
        engine.set_eager_prefetch(true);
        let payload: Arc<Vec<u8>> = Arc::new((0..384 * 1024).map(|i| ((i * 11) % 251) as u8).collect());

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let data_srv = Arc::clone(&payload);
        thread::spawn(move || {
            for incoming in listener.incoming() {
                let Ok(mut sock) = incoming else { break };
                let data = Arc::clone(&data_srv);
                thread::spawn(move || {
                    let mut reader = BufReader::new(sock.try_clone().unwrap());
                    let mut range_hdr: Option<String> = None;
                    loop {
                        let mut line = String::new();
                        if reader.read_line(&mut line).unwrap_or(0) == 0 || line.trim().is_empty() {
                            break;
                        }
                        if let Some((k, v)) = line.split_once(':') {
                            if k.trim().eq_ignore_ascii_case("Range") {
                                range_hdr = Some(v.trim().to_string());
                            }
                        }
                    }
                    // Simulate 80ms upstream TTFB
                    thread::sleep(Duration::from_millis(80));
                    let total = data.len() as u64;
                    let (s, e) = parse_byte_range(range_hdr.as_deref()).unwrap_or((0, None));
                    let end = e.unwrap_or(total - 1).min(total - 1);
                    let slice = &data[s as usize..=end as usize];
                    let hdr = format!(
                        "HTTP/1.1 206 Partial Content\r\nContent-Type: audio/webm\r\nContent-Range: bytes {}-{}/{}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                        s, end, total, slice.len()
                    );
                    let _ = sock.write_all(hdr.as_bytes());
                    let _ = sock.write_all(slice);
                    let _ = sock.flush();
                });
            }
        });

        let up_url = format!("http://127.0.0.1:{}/slow_ttfb.webm", port);
        engine.put_head(
            up_url.clone(),
            payload[..128 * 1024].to_vec(),
            Some(payload.len() as u64),
            "audio/webm".to_string(),
        );
        let proxy_url = engine.wrap_url(&up_url, "SimpMusic-Test/1.0");
        let resp = ureq::get(&proxy_url).call().unwrap();
        let mut reader = resp.into_reader();
        let mut head_buf = vec![0u8; 128 * 1024];
        reader.read_exact(&mut head_buf).unwrap();
        // Simulate player taking 100ms to decode/consume the 128 KiB head chunk
        thread::sleep(Duration::from_millis(100));
        // Now read byte 131,072+ — with eager prefetch it's ALREADY in RAM -> near-0ms!
        let t_handoff = Instant::now();
        let mut first_tail = [0u8; 4096];
        reader.read_exact(&mut first_tail).unwrap();
        let handoff_ms = t_handoff.elapsed().as_millis();
        assert!(
            handoff_ms < 30,
            "Expected <30ms handoff with eager prefetch (upstream TTFB=80ms), got {}ms",
            handoff_ms
        );
        let mut rest = Vec::new();
        reader.read_to_end(&mut rest).unwrap();
        let mut full = Vec::with_capacity(payload.len());
        full.extend_from_slice(&head_buf);
        full.extend_from_slice(&first_tail);
        full.extend_from_slice(&rest);
        assert_eq!(full, *payload);
    }

    #[test]
    fn extract_itag_and_lru_cache_cap_work() {
        assert_eq!(
            extract_itag_from_url("https://rr1---sn.googlevideo.com/videoplayback?c=VISIONOS&itag=251&expire=999"),
            Some(251)
        );
        assert_eq!(extract_itag_from_url("https://example.com/no_itag"), None);

        let engine = Arc::new(EngineState::new());
        // Insert 80 entries of 256 KiB = 20 MiB -> must stay capped at <= 16 MiB and <= 64 entries
        for i in 0..80 {
            engine.put_head(
                format!("https://example.com/track_{}.webm", i),
                vec![(i % 251) as u8; 256 * 1024],
                Some(2_000_000),
                "audio/webm".to_string(),
            );
        }
        let (entries, total_bytes) = engine.cache_usage();
        assert!(entries <= MAX_CACHE_ENTRIES);
        assert!(total_bytes <= MAX_CACHE_TOTAL_BYTES);
    }
}
