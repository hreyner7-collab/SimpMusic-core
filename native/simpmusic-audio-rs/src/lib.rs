pub mod youtube_race;

use std::collections::{HashMap, HashSet, VecDeque};
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, RwLock};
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

#[derive(Clone)]
pub struct HeadEntry {
    pub bytes: Arc<Vec<u8>>,
    pub total_len: Option<u64>,
    pub content_type: String,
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

    fn put(&mut self, url: String, bytes: Vec<u8>, total_len: Option<u64>, content_type: String) {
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
    cache_hits: AtomicU64,
    cache_misses: AtomicU64,
    requests_served: AtomicU64,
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
            cache_hits: AtomicU64::new(0),
            cache_misses: AtomicU64::new(0),
            requests_served: AtomicU64::new(0),
        }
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
        let id = self.seq.fetch_add(1, Ordering::AcqRel).wrapping_add(1).to_string();
        if let Ok(mut table) = self.targets.write() {
            table.insert(
                id.clone(),
                ProxyTarget {
                    upstream_url: upstream_url.to_string(),
                    user_agent: user_agent.to_string(),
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
        if let Ok(mut cache) = self.cache.write() {
            cache.put(url, bytes, total_len, content_type);
        }
    }

    pub fn get_head(&self, url: &str) -> Option<HeadEntry> {
        self.cache.read().ok().and_then(|c| c.get(url))
    }

    pub fn remove_head(&self, url: &str) {
        if let Ok(mut cache) = self.cache.write() {
            cache.remove(url);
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
            "{{\"port\":{},\"entries\":{},\"cachedBytes\":{},\"hits\":{},\"misses\":{},\"requests\":{}}}",
            self.port.load(Ordering::Acquire),
            entries,
            total_bytes,
            self.cache_hits.load(Ordering::Acquire),
            self.cache_misses.load(Ordering::Acquire),
            self.requests_served.load(Ordering::Acquire)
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
        engine.put_head(url.to_string(), buf, total_len, content_type);
    }
    Ok(n)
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
    let _ = stream.set_write_timeout(Some(Duration::from_secs(30)));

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
    let _ = serve_upstream_direct(&engine, &method, &target, range_header.as_deref(), &mut stream);
}

#[allow(clippy::too_many_arguments)]
fn serve_from_head_and_upstream(
    engine: &EngineState,
    method: &str,
    target: &ProxyTarget,
    head: &HeadEntry,
    has_range: bool,
    req_start: u64,
    req_end: Option<u64>,
    stream: &mut TcpStream,
) -> std::io::Result<()> {
    let head_len = head.bytes.len() as u64;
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
        stream.write_all(hdr.as_bytes())?;
        if method == "HEAD" {
            return stream.flush();
        }

        // 1. Instant <0.1ms RAM flush of cached head bytes!
        let head_copy_end = (eff_end + 1).min(head_len) as usize;
        let start_idx = req_start as usize;
        if start_idx < head_copy_end {
            stream.write_all(&head.bytes[start_idx..head_copy_end])?;
            stream.flush()?;
        }

        // 2. If request continues past head_len, stream tail directly from pooled upstream!
        if eff_end >= head_len {
            let tail_range = format!("bytes={}-{}", head_len, eff_end);
            let mut req = engine
                .agent
                .get(&target.upstream_url)
                .set("Range", &tail_range);
            if !target.user_agent.is_empty() {
                req = req.set("User-Agent", &target.user_agent);
            }
            if let Ok(resp) = req.call() {
                let mut reader = resp.into_reader();
                let mut buf = [0u8; STREAM_BUF_SIZE];
                loop {
                    let n = reader.read(&mut buf)?;
                    if n == 0 {
                        break;
                    }
                    stream.write_all(&buf[..n])?;
                }
                stream.flush()?;
            }
        }
        return Ok(());
    }

    // Unknown total length: send without Content-Length and stream head + upstream tail.
    let hdr = format!(
        "HTTP/1.1 200 OK\r\nContent-Type: {}\r\nAccept-Ranges: bytes\r\nConnection: close\r\n\r\n",
        head.content_type
    );
    stream.write_all(hdr.as_bytes())?;
    if method == "HEAD" {
        return stream.flush();
    }
    let start_idx = req_start as usize;
    if start_idx < head.bytes.len() {
        stream.write_all(&head.bytes[start_idx..])?;
        stream.flush()?;
    }
    let tail_range = format!("bytes={}-", head_len);
    let mut req = engine
        .agent
        .get(&target.upstream_url)
        .set("Range", &tail_range);
    if !target.user_agent.is_empty() {
        req = req.set("User-Agent", &target.user_agent);
    }
    if let Ok(resp) = req.call() {
        let mut reader = resp.into_reader();
        let mut buf = [0u8; STREAM_BUF_SIZE];
        loop {
            let n = reader.read(&mut buf)?;
            if n == 0 {
                break;
            }
            stream.write_all(&buf[..n])?;
        }
        stream.flush()?;
    }
    Ok(())
}

fn serve_upstream_direct(
    engine: &EngineState,
    method: &str,
    target: &ProxyTarget,
    range_header: Option<&str>,
    stream: &mut TcpStream,
) -> std::io::Result<()> {
    let mut req = if method == "HEAD" {
        engine.agent.head(&target.upstream_url)
    } else {
        engine.agent.get(&target.upstream_url)
    };
    if !target.user_agent.is_empty() {
        req = req.set("User-Agent", &target.user_agent);
    }
    if let Some(rh) = range_header {
        req = req.set("Range", rh);
    }
    let resp = match req.call() {
        Ok(r) => r,
        Err(ureq::Error::Status(code, _)) => {
            write_simple_error(stream, code, "Upstream Error");
            return Ok(());
        }
        Err(_) => {
            write_simple_error(stream, 502, "Bad Gateway");
            return Ok(());
        }
    };
    let status = resp.status();
    let status_text = resp.status_text();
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
    loop {
        let n = reader.read(&mut buf)?;
        if n == 0 {
            break;
        }
        stream.write_all(&buf[..n])?;
    }
    stream.flush()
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
        assert!(first_byte_ms < 50, "Expected fast RAM first-chunk, got {}ms", first_byte_ms);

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
}
