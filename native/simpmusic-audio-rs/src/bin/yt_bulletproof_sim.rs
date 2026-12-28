use std::collections::HashSet;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::TcpListener;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

use serde_json::{json, Value};

use simpmusic_audio::youtube_race::{
    get_or_fetch_visitor_data, race_youtube_players, race_youtube_players_with_head_bytes,
};
use simpmusic_audio::EngineState;

struct SimResult {
    id: usize,
    name: &'static str,
    passed: bool,
    elapsed_ms: u64,
    metrics: String,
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

fn read_http_request(
    sock: &std::net::TcpStream,
) -> Option<(String, String, Option<String>, String)> {
    let mut reader = BufReader::new(sock.try_clone().ok()?);
    let mut req_line = String::new();
    if reader.read_line(&mut req_line).unwrap_or(0) == 0 {
        return None;
    }
    let mut parts = req_line.split_whitespace();
    let method = parts.next().unwrap_or("GET").to_string();
    let path = parts.next().unwrap_or("/").to_string();
    let mut range_hdr = None;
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
    Some((method, path, range_hdr, ua_hdr))
}

fn make_deterministic_payload(len: usize, seed: u8) -> Arc<Vec<u8>> {
    let mut v = Vec::with_capacity(len);
    for i in 0..len {
        v.push(((i.wrapping_mul(17) ^ (i >> 5)).wrapping_add(seed as usize) % 251) as u8);
    }
    Arc::new(v)
}

fn spawn_standard_mock(payload: Arc<Vec<u8>>) -> u16 {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let port = listener.local_addr().unwrap().port();
    thread::spawn(move || {
        for incoming in listener.incoming() {
            let Ok(mut sock) = incoming else { break };
            let data = Arc::clone(&payload);
            thread::spawn(move || {
                let Some((method, _path, range_hdr, _ua)) = read_http_request(&sock) else {
                    return;
                };
                let total = data.len() as u64;
                if let Some((s, e)) = parse_byte_range(range_hdr.as_deref()) {
                    let end = e.unwrap_or(total - 1).min(total - 1);
                    let slice = &data[s as usize..=end as usize];
                    let hdr = format!(
                        "HTTP/1.1 206 Partial Content\r\nContent-Type: audio/webm\r\nAccept-Ranges: bytes\r\nContent-Range: bytes {}-{}/{}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                        s, end, total, slice.len()
                    );
                    let _ = sock.write_all(hdr.as_bytes());
                    if method != "HEAD" {
                        let _ = sock.write_all(slice);
                    }
                } else {
                    let hdr = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: audio/webm\r\nAccept-Ranges: bytes\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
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

struct StreamMeasure {
    ok: bool,
    bytes_read: usize,
    first_byte_ms: f64,
    handoff_gap_ms: f64,
    total_ms: f64,
    kbps: f64,
    err: Option<String>,
}

/// Streams `target_bytes` from `proxy_url`.
/// When `head_pace_ms_per_16k > 0`, reads the head in 16 KiB slices with `head_pace_ms_per_16k` ms
/// between reads (simulating real audio decoder consumption while the head is still draining from
/// the proxy socket), then measures the exact handoff gap between byte `head_len - 1` and byte `head_len`.
fn measure_proxy_stream(
    proxy_url: &str,
    head_len: usize,
    target_bytes: usize,
    head_pace_ms_per_16k: u64,
) -> StreamMeasure {
    let agent = ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(5))
        .timeout_read(Duration::from_secs(25))
        .build();
    let t0 = Instant::now();
    let resp = match agent.get(proxy_url).call() {
        Ok(r) => r,
        Err(e) => {
            return StreamMeasure {
                ok: false,
                bytes_read: 0,
                first_byte_ms: 0.0,
                handoff_gap_ms: 0.0,
                total_ms: t0.elapsed().as_secs_f64() * 1000.0,
                kbps: 0.0,
                err: Some(format!("GET failed: {}", e)),
            }
        }
    };
    let status = resp.status();
    if status != 200 && status != 206 {
        return StreamMeasure {
            ok: false,
            bytes_read: 0,
            first_byte_ms: 0.0,
            handoff_gap_ms: 0.0,
            total_ms: t0.elapsed().as_secs_f64() * 1000.0,
            kbps: 0.0,
            err: Some(format!("Unexpected HTTP {}", status)),
        };
    }
    let content_len = resp
        .header("Content-Length")
        .and_then(|v| v.parse::<usize>().ok());
    let eff_target = content_len
        .map(|cl| cl.min(target_bytes))
        .unwrap_or(target_bytes);

    let mut reader = resp.into_reader();
    let mut first_byte_ms = None;
    let mut total_read = 0usize;
    let mut total_pace_ms = 0u64;

    // Step 1: Read exact head_len bytes from RAM
    let head_goal = eff_target.min(head_len);
    let slice_cap = if head_pace_ms_per_16k > 0 {
        16 * 1024
    } else {
        32 * 1024
    };
    let mut head_buf = vec![0u8; slice_cap];
    while total_read < head_goal {
        let want = (head_goal - total_read).min(head_buf.len());
        match reader.read(&mut head_buf[..want]) {
            Ok(0) => {
                return StreamMeasure {
                    ok: false,
                    bytes_read: total_read,
                    first_byte_ms: first_byte_ms.unwrap_or(0.0),
                    handoff_gap_ms: 0.0,
                    total_ms: t0.elapsed().as_secs_f64() * 1000.0,
                    kbps: 0.0,
                    err: Some(format!("Premature EOF in head at {} B", total_read)),
                };
            }
            Ok(n) => {
                if first_byte_ms.is_none() {
                    first_byte_ms = Some(t0.elapsed().as_secs_f64() * 1000.0);
                }
                total_read += n;
                if head_pace_ms_per_16k > 0 && total_read < head_goal {
                    thread::sleep(Duration::from_millis(head_pace_ms_per_16k));
                    total_pace_ms += head_pace_ms_per_16k;
                }
            }
            Err(e) => {
                return StreamMeasure {
                    ok: false,
                    bytes_read: total_read,
                    first_byte_ms: first_byte_ms.unwrap_or(0.0),
                    handoff_gap_ms: 0.0,
                    total_ms: t0.elapsed().as_secs_f64() * 1000.0,
                    kbps: 0.0,
                    err: Some(format!("Head read err: {}", e)),
                };
            }
        }
    }

    // Step 2: Measure exact handoff gap between byte (head_len - 1) and byte (head_len)
    let mut handoff_gap_ms = 0.0;
    if total_read < eff_target {
        let t_handoff = Instant::now();
        let mut one_tail = [0u8; 4096];
        let want = (eff_target - total_read).min(one_tail.len());
        match reader.read(&mut one_tail[..want]) {
            Ok(0) => {
                return StreamMeasure {
                    ok: false,
                    bytes_read: total_read,
                    first_byte_ms: first_byte_ms.unwrap_or(0.0),
                    handoff_gap_ms: t_handoff.elapsed().as_secs_f64() * 1000.0,
                    total_ms: t0.elapsed().as_secs_f64() * 1000.0,
                    kbps: 0.0,
                    err: Some(format!("Premature EOF right at handoff byte {}", total_read)),
                };
            }
            Ok(n) => {
                handoff_gap_ms = t_handoff.elapsed().as_secs_f64() * 1000.0;
                total_read += n;
            }
            Err(e) => {
                return StreamMeasure {
                    ok: false,
                    bytes_read: total_read,
                    first_byte_ms: first_byte_ms.unwrap_or(0.0),
                    handoff_gap_ms: t_handoff.elapsed().as_secs_f64() * 1000.0,
                    total_ms: t0.elapsed().as_secs_f64() * 1000.0,
                    kbps: 0.0,
                    err: Some(format!("Handoff read err: {}", e)),
                };
            }
        }
    }

    // Step 3: Drain remaining bytes up to eff_target
    let mut tail_buf = [0u8; 32 * 1024];
    while total_read < eff_target {
        let want = (eff_target - total_read).min(tail_buf.len());
        match reader.read(&mut tail_buf[..want]) {
            Ok(0) => {
                return StreamMeasure {
                    ok: false,
                    bytes_read: total_read,
                    first_byte_ms: first_byte_ms.unwrap_or(0.0),
                    handoff_gap_ms,
                    total_ms: t0.elapsed().as_secs_f64() * 1000.0,
                    kbps: 0.0,
                    err: Some(format!(
                        "Premature EOF at {} B / {} B",
                        total_read, eff_target
                    )),
                };
            }
            Ok(n) => {
                total_read += n;
            }
            Err(e) => {
                return StreamMeasure {
                    ok: false,
                    bytes_read: total_read,
                    first_byte_ms: first_byte_ms.unwrap_or(0.0),
                    handoff_gap_ms,
                    total_ms: t0.elapsed().as_secs_f64() * 1000.0,
                    kbps: 0.0,
                    err: Some(format!("Tail read err at {} B: {}", total_read, e)),
                };
            }
        }
    }

    let total_ms = t0.elapsed().as_secs_f64() * 1000.0;
    let net_ms = (total_ms - total_pace_ms as f64).max(1.0);
    let kbps = (total_read as f64 / 1024.0) / (net_ms / 1000.0);
    StreamMeasure {
        ok: true,
        bytes_read: total_read,
        first_byte_ms: first_byte_ms.unwrap_or(0.0),
        handoff_gap_ms,
        total_ms,
        kbps,
        err: None,
    }
}

fn collect_playlist_items(val: &Value, out: &mut Vec<(String, String)>, seen: &mut HashSet<String>) {
    match val {
        Value::Object(map) => {
            if let Some(vid) = map.get("videoId").and_then(|v| v.as_str()) {
                if vid.len() == 11 && seen.insert(vid.to_string()) {
                    let title = map
                        .get("title")
                        .and_then(|t| {
                            t.as_str().or_else(|| {
                                t.pointer("/runs/0/text")
                                    .and_then(|r| r.as_str())
                                    .or_else(|| t.get("simpleText").and_then(|s| s.as_str()))
                            })
                        })
                        .unwrap_or("Playlist Track")
                        .to_string();
                    out.push((vid.to_string(), title));
                }
            }
            for v in map.values() {
                collect_playlist_items(v, out, seen);
            }
        }
        Value::Array(arr) => {
            for v in arr {
                collect_playlist_items(v, out, seen);
            }
        }
        _ => {}
    }
}

fn fetch_real_ytm_playlist(browse_id: &str, max_tracks: usize) -> Vec<(String, String)> {
    let agent = ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(5))
        .timeout_read(Duration::from_secs(8))
        .build();
    let body = json!({
        "context": {
            "client": {
                "clientName": "WEB_REMIX",
                "clientVersion": "1.20250310.01.00",
                "gl": "GB",
                "hl": "en"
            }
        },
        "browseId": browse_id
    });
    let Ok(r) = agent
        .post("https://music.youtube.com/youtubei/v1/browse?prettyPrint=false")
        .set("Content-Type", "application/json")
        .set("Origin", "https://music.youtube.com")
        .set(
            "User-Agent",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36",
        )
        .send_json(body)
    else {
        return vec![];
    };
    let Ok(val) = r.into_json::<Value>() else {
        return vec![];
    };
    let mut items = Vec::new();
    let mut seen = HashSet::new();
    collect_playlist_items(&val, &mut items, &mut seen);
    items.truncate(max_tracks);
    items
}

fn run_live_stress_sim(
    id: usize,
    name: &'static str,
    engine: &Arc<EngineState>,
    video_id: &str,
    target_bytes: usize,
) -> SimResult {
    let t0 = Instant::now();
    let out = race_youtube_players(engine, video_id, "GB", "en", 7000);
    if !out.ok {
        return SimResult {
            id,
            name,
            passed: false,
            elapsed_ms: t0.elapsed().as_millis() as u64,
            metrics: format!("race failed: {}", out.diagnostics.join("; ")),
        };
    }
    let proxy_url =
        engine.wrap_url_with_video_id(&out.best_audio_url, &out.user_agent, Some(video_id));
    let m = measure_proxy_stream(&proxy_url, out.head_cached_bytes, target_bytes, 0);
    let elapsed_ms = t0.elapsed().as_millis() as u64;
    if m.ok {
        SimResult {
            id,
            name,
            passed: true,
            elapsed_ms,
            metrics: format!(
                "vid={} client={} itag={} read={} KiB first={:.1}ms gap={:.1}ms rate={:.0} KiB/s",
                video_id,
                out.winner_client,
                out.best_audio_itag,
                m.bytes_read / 1024,
                m.first_byte_ms,
                m.handoff_gap_ms,
                m.kbps
            ),
        }
    } else {
        SimResult {
            id,
            name,
            passed: false,
            elapsed_ms,
            metrics: format!(
                "vid={} client={} err={:?} engine_err={}",
                video_id,
                out.winner_client,
                m.err,
                engine.last_tail_error()
            ),
        }
    }
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    if args.iter().any(|a| a == "--probe-clients") {
        let eng = Arc::new(EngineState::new_for_sim());
        let vis = get_or_fetch_visitor_data();
        println!("[PROBE] visitor={}", vis.is_some());
        for vid in ["4NRXx6U8ABQ", "YQHsXMglC9A", "XbGs_qK2PQA"] {
            println!("\n=== PROBE {} (target 2.5 MiB) ===", vid);
            for client in simpmusic_audio::youtube_race::RACED_CLIENTS {
                let rows = simpmusic_audio::youtube_race::probe_client_tail(
                    &eng,
                    client,
                    vid,
                    vis.as_deref(),
                    "GB",
                    "en",
                    2_500_000,
                );
                println!("  {:<14} => {}", client.label, rows);
            }
            let out = race_youtube_players(&eng, vid, "GB", "en", 7000);
            let pu = eng.wrap_url_with_video_id(&out.best_audio_url, &out.user_agent, Some(vid));
            let m = measure_proxy_stream(&pu, out.head_cached_bytes, 2 * 1024 * 1024, 0);
            println!(
                "  PROXY(2MiB)    => ok={} read={} KiB gap={:.1}ms total={:.0}ms err={:?} eng_err={}",
                m.ok,
                m.bytes_read / 1024,
                m.handoff_gap_ms,
                m.total_ms,
                m.err,
                eng.last_tail_error()
            );
        }
        return;
    }
    println!("==========================================================================================");
    println!("  SIMPMUSIC RUST AUDIO ENGINE — 20-SCENARIO BULLETPROOF BENCHMARK & CHAOS SIMULATOR");
    println!("==========================================================================================");

    let t_warm = Instant::now();
    let vis = get_or_fetch_visitor_data();
    println!(
        "[WARMUP] visitorData={} ({} ms)\n",
        if vis.is_some() { "OK" } else { "NONE" },
        t_warm.elapsed().as_millis()
    );

    let mut results: Vec<SimResult> = Vec::with_capacity(20);
    let live_engine = Arc::new(EngineState::new_for_sim());

    // =========================================================================
    // SIM 01: Optimization Matrix — Lazy vs Eager Parallel Tail Prefetch (Live YT)
    // =========================================================================
    {
        let t0 = Instant::now();
        let vid = "4NRXx6U8ABQ";
        let out = race_youtube_players(&live_engine, vid, "GB", "en", 7000);
        let res = if out.ok {
            live_engine.set_tail_chunk_size(2 * 1024 * 1024);
            let proxy_url =
                live_engine.wrap_url_with_video_id(&out.best_audio_url, &out.user_agent, Some(vid));

            // Lazy tail (sequential)
            live_engine.set_eager_prefetch(false);
            let lazy = measure_proxy_stream(&proxy_url, out.head_cached_bytes, 1024 * 1024, 0);

            // Eager parallel tail prefetch (concurrent background sync_channel)
            live_engine.set_eager_prefetch(true);
            let eager = measure_proxy_stream(&proxy_url, out.head_cached_bytes, 1024 * 1024, 0);

            let ok = lazy.ok && eager.ok;
            SimResult {
                id: 1,
                name: "Matrix: Lazy vs Eager Parallel Tail Prefetch (Live YT)",
                passed: ok,
                elapsed_ms: t0.elapsed().as_millis() as u64,
                metrics: format!(
                    "LAZY(gap={:.1}ms, 1MiB={:.0}ms, {:.0} KiB/s, err={:?}) vs EAGER(gap={:.1}ms, 1MiB={:.0}ms, {:.0} KiB/s, err={:?}) eng={}",
                    lazy.handoff_gap_ms,
                    lazy.total_ms,
                    lazy.kbps,
                    lazy.err,
                    eager.handoff_gap_ms,
                    eager.total_ms,
                    eager.kbps,
                    eager.err,
                    live_engine.last_tail_error()
                ),
            }
        } else {
            SimResult {
                id: 1,
                name: "Matrix: Lazy vs Eager Parallel Tail Prefetch (Live YT)",
                passed: false,
                elapsed_ms: t0.elapsed().as_millis() as u64,
                metrics: format!("race failed: {}", out.diagnostics.join("; ")),
            }
        };
        println!(
            "[SIM {:02}/20] {:<4} | {:>5} ms | {} | {}",
            res.id,
            if res.passed { "PASS" } else { "FAIL" },
            res.elapsed_ms,
            res.name,
            res.metrics
        );
        results.push(res);
    }

    // =========================================================================
    // SIM 02: Optimization Matrix — Tail Chunk Size Sweep (256K / 512K / 1M / 2M)
    // =========================================================================
    {
        let t0 = Instant::now();
        let vid = "fHI8X4OXluQ";
        live_engine.set_eager_prefetch(true);
        let out = race_youtube_players(&live_engine, vid, "GB", "en", 7000);
        let res = if out.ok {
            let proxy_url =
                live_engine.wrap_url_with_video_id(&out.best_audio_url, &out.user_agent, Some(vid));
            let mut parts = Vec::new();
            let mut all_ok = true;
            let mut best_label = "1MiB";
            let mut best_rate = 0.0_f64;
            for (label, sz) in [
                ("256K", 256 * 1024_u64),
                ("512K", 512 * 1024_u64),
                ("1MiB", 1024 * 1024_u64),
                ("2MiB", 2 * 1024 * 1024_u64),
            ] {
                live_engine.set_tail_chunk_size(sz);
                let m = measure_proxy_stream(&proxy_url, out.head_cached_bytes, 1024 * 1024, 0);
                if !m.ok {
                    all_ok = false;
                }
                if m.kbps > best_rate {
                    best_rate = m.kbps;
                    best_label = label;
                }
                parts.push(format!(
                    "{}:gap={:.1}ms/{:.0}ms/{:.0}KiB/s",
                    label, m.handoff_gap_ms, m.total_ms, m.kbps
                ));
            }
            live_engine.set_tail_chunk_size(2 * 1024 * 1024);
            SimResult {
                id: 2,
                name: "Matrix: Chunk Size Sweep 256K/512K/1M/2M (Live YT)",
                passed: all_ok,
                elapsed_ms: t0.elapsed().as_millis() as u64,
                metrics: format!("winner={} | {}", best_label, parts.join(" | ")),
            }
        } else {
            SimResult {
                id: 2,
                name: "Matrix: Chunk Size Sweep 256K/512K/1M/2M (Live YT)",
                passed: false,
                elapsed_ms: t0.elapsed().as_millis() as u64,
                metrics: format!("race failed: {}", out.diagnostics.join("; ")),
            }
        };
        println!(
            "[SIM {:02}/20] {:<4} | {:>5} ms | {} | {}",
            res.id,
            if res.passed { "PASS" } else { "FAIL" },
            res.elapsed_ms,
            res.name,
            res.metrics
        );
        results.push(res);
    }

    // =========================================================================
    // SIM 03: Optimization Matrix — Head Size 128 KiB vs 256 KiB (Live YT)
    // =========================================================================
    {
        let t0 = Instant::now();
        let vid = "dQw4w9WgXcQ";
        let eng128 = Arc::new(EngineState::new_for_sim());
        let eng256 = Arc::new(EngineState::new_for_sim());
        let out128 = race_youtube_players_with_head_bytes(&eng128, vid, "GB", "en", 7000, 128 * 1024);
        let out256 = race_youtube_players_with_head_bytes(&eng256, vid, "GB", "en", 7000, 256 * 1024);
        let res = if out128.ok && out256.ok {
            let p128 = eng128.wrap_url_with_video_id(&out128.best_audio_url, &out128.user_agent, Some(vid));
            let p256 = eng256.wrap_url_with_video_id(&out256.best_audio_url, &out256.user_agent, Some(vid));
            let m128 = measure_proxy_stream(&p128, out128.head_cached_bytes, 1024 * 1024, 0);
            let m256 = measure_proxy_stream(&p256, out256.head_cached_bytes, 1024 * 1024, 0);
            SimResult {
                id: 3,
                name: "Matrix: Head Size 128 KiB vs 256 KiB (Live YT)",
                passed: m128.ok && m256.ok,
                elapsed_ms: t0.elapsed().as_millis() as u64,
                metrics: format!(
                    "128KiB(race={}ms, gap={:.1}ms, 1MiB={:.0}ms, {:.0}KiB/s) vs 256KiB(race={}ms, gap={:.1}ms, 1MiB={:.0}ms, {:.0}KiB/s)",
                    out128.elapsed_ms,
                    m128.handoff_gap_ms,
                    m128.total_ms,
                    m128.kbps,
                    out256.elapsed_ms,
                    m256.handoff_gap_ms,
                    m256.total_ms,
                    m256.kbps
                ),
            }
        } else {
            SimResult {
                id: 3,
                name: "Matrix: Head Size 128 KiB vs 256 KiB (Live YT)",
                passed: false,
                elapsed_ms: t0.elapsed().as_millis() as u64,
                metrics: "race failed".to_string(),
            }
        };
        println!(
            "[SIM {:02}/20] {:<4} | {:>5} ms | {} | {}",
            res.id,
            if res.passed { "PASS" } else { "FAIL" },
            res.elapsed_ms,
            res.name,
            res.metrics
        );
        results.push(res);
    }

    // =========================================================================
    // SIM 04: Optimization Matrix — Prefetch Queue Depth 16 / 24 / 32 chunks
    // =========================================================================
    {
        let t0 = Instant::now();
        let vid = "JGwWNGJdvx8";
        let out = race_youtube_players(&live_engine, vid, "GB", "en", 7000);
        let res = if out.ok {
            let proxy_url =
                live_engine.wrap_url_with_video_id(&out.best_audio_url, &out.user_agent, Some(vid));
            let mut parts = Vec::new();
            let mut all_ok = true;
            for q in [16usize, 24, 32] {
                live_engine.set_prefetch_queue_chunks(q);
                let m = measure_proxy_stream(&proxy_url, out.head_cached_bytes, 1024 * 1024, 0);
                if !m.ok {
                    all_ok = false;
                }
                parts.push(format!(
                    "q={}({}KiB):gap={:.1}ms/{:.0}KiB/s",
                    q,
                    q * 32,
                    m.handoff_gap_ms,
                    m.kbps
                ));
            }
            live_engine.set_prefetch_queue_chunks(32);
            SimResult {
                id: 4,
                name: "Matrix: Prefetch Queue Depth 16/24/32 Chunks (Live YT)",
                passed: all_ok,
                elapsed_ms: t0.elapsed().as_millis() as u64,
                metrics: parts.join(" | "),
            }
        } else {
            SimResult {
                id: 4,
                name: "Matrix: Prefetch Queue Depth 16/24/32 Chunks (Live YT)",
                passed: false,
                elapsed_ms: t0.elapsed().as_millis() as u64,
                metrics: format!("race failed: {}", out.diagnostics.join("; ")),
            }
        };
        println!(
            "[SIM {:02}/20] {:<4} | {:>5} ms | {} | {}",
            res.id,
            if res.passed { "PASS" } else { "FAIL" },
            res.elapsed_ms,
            res.name,
            res.metrics
        );
        results.push(res);
    }

    // =========================================================================
    // SIM 05–10: Live YouTube Multi-Track Stress (2+ MiB continuous streams)
    // =========================================================================
    let mut playlist_tracks = fetch_real_ytm_playlist("VLPL4fGSI1pDJn6puJdseH2Rt9sMvt9E2M4i", 5);
    if playlist_tracks.is_empty() {
        playlist_tracks = fetch_real_ytm_playlist("VLRDCLAK5uy_kmPRjHDECIcuVwnKsx2Ng7fyNgFKWNJFs", 5);
    }
    let pl_vid = playlist_tracks
        .first()
        .map(|(v, _)| v.clone())
        .unwrap_or_else(|| "kTJczUoc26U".to_string());

    let stress_cases: Vec<(usize, &'static str, String)> = vec![
        (5, "Live 2MiB Stress: Vevo (Adele - Hello)", "YQHsXMglC9A".to_string()),
        (6, "Live 2MiB Stress: Topic/Audio (Blinding Lights)", "fHI8X4OXluQ".to_string()),
        (7, "Live 2MiB Stress: Official MV (Blinding Lights)", "4NRXx6U8ABQ".to_string()),
        (8, "Live 2MiB Stress: Remix/EDM (Alan Walker - Faded)", "60ItHLz5WEA".to_string()),
        (9, "Live 2MiB Stress: Explicit/Label (Eminem - Rap God)", "XbGs_qK2PQA".to_string()),
        (10, "Live 2MiB Stress: Live-Fetched YTM Playlist Track", pl_vid),
    ];

    for (id, name, vid) in stress_cases {
        let res = run_live_stress_sim(id, name, &live_engine, &vid, 2 * 1024 * 1024);
        println!(
            "[SIM {:02}/20] {:<4} | {:>5} ms | {} | {}",
            res.id,
            if res.passed { "PASS" } else { "FAIL" },
            res.elapsed_ms,
            res.name,
            res.metrics
        );
        results.push(res);
    }

    // =========================================================================
    // SIM 11: Chaos — HTTP 403 at byte 131,072 with UA & range= query recovery
    // =========================================================================
    {
        let t0 = Instant::now();
        let eng = Arc::new(EngineState::new_for_sim());
        let payload = make_deterministic_payload(512 * 1024, 11);
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let data_srv = Arc::clone(&payload);
        thread::spawn(move || {
            for incoming in listener.incoming() {
                let Ok(mut sock) = incoming else { break };
                let data = Arc::clone(&data_srv);
                thread::spawn(move || {
                    let Some((_m, path, range_hdr, ua_hdr)) = read_http_request(&sock) else {
                        return;
                    };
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
        eng.put_head(
            up_url.clone(),
            payload[..128 * 1024].to_vec(),
            Some(payload.len() as u64),
            "audio/webm".to_string(),
        );
        let proxy_url = eng.wrap_url(&up_url, "BadMismatchedUA/0.1");
        let mut received = Vec::new();
        let ok = ureq::get(&proxy_url)
            .call()
            .ok()
            .and_then(|r| r.into_reader().read_to_end(&mut received).ok())
            .is_some()
            && received == *payload
            && eng.tail_retries_count() >= 1
            && eng.tail_errors_count() == 0;
        let res = SimResult {
            id: 11,
            name: "Chaos: HTTP 403 at 131,072 -> UA & range= Recovery",
            passed: ok,
            elapsed_ms: t0.elapsed().as_millis() as u64,
            metrics: format!(
                "bytes={} exact={} retries={} errors={}",
                received.len(),
                received == *payload,
                eng.tail_retries_count(),
                eng.tail_errors_count()
            ),
        };
        println!(
            "[SIM {:02}/20] {:<4} | {:>5} ms | {} | {}",
            res.id,
            if res.passed { "PASS" } else { "FAIL" },
            res.elapsed_ms,
            res.name,
            res.metrics
        );
        results.push(res);
    }

    // =========================================================================
    // SIM 12: Chaos — HTTP 503 Burst (2 failures then 206)
    // =========================================================================
    {
        let t0 = Instant::now();
        let eng = Arc::new(EngineState::new_for_sim());
        let payload = make_deterministic_payload(512 * 1024, 12);
        let hits = Arc::new(AtomicUsize::new(0));
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let data_srv = Arc::clone(&payload);
        let hits_srv = Arc::clone(&hits);
        thread::spawn(move || {
            for incoming in listener.incoming() {
                let Ok(mut sock) = incoming else { break };
                let data = Arc::clone(&data_srv);
                let h = hits_srv.fetch_add(1, Ordering::AcqRel);
                thread::spawn(move || {
                    let Some((_m, _p, range_hdr, _ua)) = read_http_request(&sock) else {
                        return;
                    };
                    if h < 2 {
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
                    let _ = sock.write_all(slice);
                    let _ = sock.flush();
                });
            }
        });

        let up_url = format!("http://127.0.0.1:{}/burst503.webm", port);
        eng.put_head(
            up_url.clone(),
            payload[..128 * 1024].to_vec(),
            Some(payload.len() as u64),
            "audio/webm".to_string(),
        );
        let proxy_url = eng.wrap_url(&up_url, "SimpMusic-Sim/1.0");
        let mut received = Vec::new();
        let ok = ureq::get(&proxy_url)
            .call()
            .ok()
            .and_then(|r| r.into_reader().read_to_end(&mut received).ok())
            .is_some()
            && received == *payload
            && eng.tail_retries_count() >= 2
            && eng.tail_errors_count() == 0;
        let res = SimResult {
            id: 12,
            name: "Chaos: HTTP 503 Burst (2 Failures -> 206 Recovery)",
            passed: ok,
            elapsed_ms: t0.elapsed().as_millis() as u64,
            metrics: format!(
                "bytes={} exact={} retries={} errors={}",
                received.len(),
                received == *payload,
                eng.tail_retries_count(),
                eng.tail_errors_count()
            ),
        };
        println!(
            "[SIM {:02}/20] {:<4} | {:>5} ms | {} | {}",
            res.id,
            if res.passed { "PASS" } else { "FAIL" },
            res.elapsed_ms,
            res.name,
            res.metrics
        );
        results.push(res);
    }

    // =========================================================================
    // SIM 13: Chaos — Mid-Tail TCP Reset/Truncation at 300 KiB & 600 KiB
    // =========================================================================
    {
        let t0 = Instant::now();
        let eng = Arc::new(EngineState::new_for_sim());
        let payload = make_deterministic_payload(1024 * 1024, 13);
        let trunc1_done = Arc::new(AtomicUsize::new(0));
        let trunc2_done = Arc::new(AtomicUsize::new(0));
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let data_srv = Arc::clone(&payload);
        let t1 = Arc::clone(&trunc1_done);
        let t2 = Arc::clone(&trunc2_done);
        thread::spawn(move || {
            for incoming in listener.incoming() {
                let Ok(mut sock) = incoming else { break };
                let data = Arc::clone(&data_srv);
                let t1c = Arc::clone(&t1);
                let t2c = Arc::clone(&t2);
                thread::spawn(move || {
                    let Some((_m, _p, range_hdr, _ua)) = read_http_request(&sock) else {
                        return;
                    };
                    let total = data.len() as u64;
                    let (s, e) = parse_byte_range(range_hdr.as_deref()).unwrap_or((0, None));
                    let end = e.unwrap_or(total - 1).min(total - 1);
                    let slice = &data[s as usize..=end as usize];
                    let hdr = format!(
                        "HTTP/1.1 206 Partial Content\r\nContent-Type: audio/webm\r\nContent-Range: bytes {}-{}/{}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                        s, end, total, slice.len()
                    );
                    let _ = sock.write_all(hdr.as_bytes());
                    if s <= 300 * 1024 && end >= 300 * 1024 && t1c.fetch_add(1, Ordering::AcqRel) == 0 {
                        let cut = (300 * 1024 - s as usize).min(slice.len());
                        let _ = sock.write_all(&slice[..cut]);
                    } else if s <= 600 * 1024 && end >= 600 * 1024 && t2c.fetch_add(1, Ordering::AcqRel) == 0 {
                        let cut = (600 * 1024 - s as usize).min(slice.len());
                        let _ = sock.write_all(&slice[..cut]);
                    } else {
                        let _ = sock.write_all(slice);
                    }
                    let _ = sock.flush();
                });
            }
        });

        let up_url = format!("http://127.0.0.1:{}/trunc300_600.webm", port);
        eng.put_head(
            up_url.clone(),
            payload[..128 * 1024].to_vec(),
            Some(payload.len() as u64),
            "audio/webm".to_string(),
        );
        let proxy_url = eng.wrap_url(&up_url, "SimpMusic-Sim/1.0");
        let mut received = Vec::new();
        let ok = ureq::get(&proxy_url)
            .call()
            .ok()
            .and_then(|r| r.into_reader().read_to_end(&mut received).ok())
            .is_some()
            && received == *payload
            && eng.tail_retries_count() >= 2
            && eng.tail_errors_count() == 0;
        let res = SimResult {
            id: 13,
            name: "Chaos: Mid-Tail TCP Truncation at 300 KiB & 600 KiB",
            passed: ok,
            elapsed_ms: t0.elapsed().as_millis() as u64,
            metrics: format!(
                "bytes={} exact={} retries={} errors={}",
                received.len(),
                received == *payload,
                eng.tail_retries_count(),
                eng.tail_errors_count()
            ),
        };
        println!(
            "[SIM {:02}/20] {:<4} | {:>5} ms | {} | {}",
            res.id,
            if res.passed { "PASS" } else { "FAIL" },
            res.elapsed_ms,
            res.name,
            res.metrics
        );
        results.push(res);
    }

    // =========================================================================
    // SIM 14: Chaos — Slow/Jittery Upstream (50 ms/chunk) Proving Eager Prefetch
    // =========================================================================
    {
        let t0 = Instant::now();
        let eng = Arc::new(EngineState::new_for_sim());
        let head_sz = 128 * 1024;
        let payload = make_deterministic_payload(384 * 1024, 14);
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let data_srv = Arc::clone(&payload);
        thread::spawn(move || {
            for incoming in listener.incoming() {
                let Ok(mut sock) = incoming else { break };
                let data = Arc::clone(&data_srv);
                thread::spawn(move || {
                    let Some((_m, _p, range_hdr, _ua)) = read_http_request(&sock) else {
                        return;
                    };
                    // 80ms initial TTFB + 50ms jitter per 64 KiB chunk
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
                    for chunk in slice.chunks(64 * 1024) {
                        let _ = sock.write_all(chunk);
                        let _ = sock.flush();
                        thread::sleep(Duration::from_millis(50));
                    }
                });
            }
        });

        let up_url = format!("http://127.0.0.1:{}/slow_jitter.webm", port);
        eng.put_head(
            up_url.clone(),
            payload[..head_sz].to_vec(),
            Some(payload.len() as u64),
            "audio/webm".to_string(),
        );
        let proxy_url = eng.wrap_url(&up_url, "SimpMusic-Sim/1.0");

        // Baseline: cold tail open without prefetch head-start (pace=0 -> exposes raw 80ms TTFB)
        eng.set_eager_prefetch(false);
        let cold_lazy = measure_proxy_stream(&proxy_url, head_sz, payload.len(), 0);

        // Eager parallel prefetch while player consumes the 128 KiB head (~120ms = 15ms/16KiB)
        // -> background producer finishes 80ms TTFB + buffers first slow chunk in RAM -> 0.0ms handoff!
        eng.set_eager_prefetch(true);
        let eager = measure_proxy_stream(&proxy_url, head_sz, payload.len(), 15);

        let ok = cold_lazy.ok
            && eager.ok
            && eager.handoff_gap_ms < 10.0
            && cold_lazy.handoff_gap_ms >= 60.0;
        let res = SimResult {
            id: 14,
            name: "Chaos: Slow/Jittery Upstream (50ms/chunk) Eager Hides Latency",
            passed: ok,
            elapsed_ms: t0.elapsed().as_millis() as u64,
            metrics: format!(
                "COLD_LAZY_gap={:.1}ms vs EAGER_PREFETCH_gap={:.1}ms (saved {:.1}ms at handoff!)",
                cold_lazy.handoff_gap_ms,
                eager.handoff_gap_ms,
                cold_lazy.handoff_gap_ms - eager.handoff_gap_ms
            ),
        };
        println!(
            "[SIM {:02}/20] {:<4} | {:>5} ms | {} | {}",
            res.id,
            if res.passed { "PASS" } else { "FAIL" },
            res.elapsed_ms,
            res.name,
            res.metrics
        );
        results.push(res);
    }

    // =========================================================================
    // SIM 15: Chaos — Upstream Ignoring Range: and Returning 200 OK
    // =========================================================================
    {
        let t0 = Instant::now();
        let eng = Arc::new(EngineState::new_for_sim());
        let payload = make_deterministic_payload(512 * 1024, 15);
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let data_srv = Arc::clone(&payload);
        thread::spawn(move || {
            for incoming in listener.incoming() {
                let Ok(mut sock) = incoming else { break };
                let data = Arc::clone(&data_srv);
                thread::spawn(move || {
                    let Some(_) = read_http_request(&sock) else {
                        return;
                    };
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

        let up_url = format!("http://127.0.0.1:{}/ignore_range_200.m4a", port);
        eng.put_head(
            up_url.clone(),
            payload[..128 * 1024].to_vec(),
            Some(payload.len() as u64),
            "audio/mp4".to_string(),
        );
        let proxy_url = eng.wrap_url(&up_url, "SimpMusic-Sim/1.0");
        let mut received = Vec::new();
        let ok = ureq::get(&proxy_url)
            .call()
            .ok()
            .and_then(|r| r.into_reader().read_to_end(&mut received).ok())
            .is_some()
            && received == *payload;
        let res = SimResult {
            id: 15,
            name: "Chaos: Upstream Ignores Range: and Returns 200 OK",
            passed: ok,
            elapsed_ms: t0.elapsed().as_millis() as u64,
            metrics: format!("bytes={} exact={}", received.len(), received == *payload),
        };
        println!(
            "[SIM {:02}/20] {:<4} | {:>5} ms | {} | {}",
            res.id,
            if res.passed { "PASS" } else { "FAIL" },
            res.elapsed_ms,
            res.name,
            res.metrics
        );
        results.push(res);
    }

    // =========================================================================
    // SIM 16: Chaos — Expired URL 403 Triggering Self-Healing Live URL Re-Race!
    // =========================================================================
    {
        let t0 = Instant::now();
        let eng = Arc::new(EngineState::new_for_sim());
        let vid = "4NRXx6U8ABQ";
        // First race once to obtain a real 128 KiB head & itag, then point proxy at an
        // expired mock URL that ALWAYS returns HTTP 403 on byte 131,072+!
        let seed_race = race_youtube_players(&eng, vid, "GB", "en", 7000);
        let res = if seed_race.ok {
            let real_head = eng.get_head(&seed_race.best_audio_url).unwrap();
            let listener = TcpListener::bind("127.0.0.1:0").unwrap();
            let port = listener.local_addr().unwrap().port();
            thread::spawn(move || {
                for incoming in listener.incoming() {
                    let Ok(mut sock) = incoming else { break };
                    thread::spawn(move || {
                        let Some(_) = read_http_request(&sock) else {
                            return;
                        };
                        let _ = sock.write_all(
                            b"HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                        );
                        let _ = sock.flush();
                    });
                }
            });

            let expired_url = format!(
                "http://127.0.0.1:{}/expired_videoplayback?itag={}&expire=1000",
                port, seed_race.best_audio_itag
            );
            eng.put_head(
                expired_url.clone(),
                real_head.bytes.as_ref().clone(),
                real_head.total_len,
                real_head.content_type.clone(),
            );
            let proxy_url = eng.wrap_url_with_video_id(&expired_url, "ExpiredUA/1.0", Some(vid));
            let m = measure_proxy_stream(&proxy_url, real_head.bytes.len(), 1024 * 1024, 0);
            let reraces = eng.url_reraces_count();
            let ok = m.ok && reraces >= 1 && m.bytes_read >= 1024 * 1024;
            SimResult {
                id: 16,
                name: "Chaos: Expired URL 403 -> Self-Healing Live URL Re-Race",
                passed: ok,
                elapsed_ms: t0.elapsed().as_millis() as u64,
                metrics: format!(
                    "reraces={} read={} KiB itag={} total={:.0}ms err={:?}",
                    reraces,
                    m.bytes_read / 1024,
                    seed_race.best_audio_itag,
                    m.total_ms,
                    m.err
                ),
            }
        } else {
            SimResult {
                id: 16,
                name: "Chaos: Expired URL 403 -> Self-Healing Live URL Re-Race",
                passed: false,
                elapsed_ms: t0.elapsed().as_millis() as u64,
                metrics: "seed race failed".to_string(),
            }
        };
        println!(
            "[SIM {:02}/20] {:<4} | {:>5} ms | {} | {}",
            res.id,
            if res.passed { "PASS" } else { "FAIL" },
            res.elapsed_ms,
            res.name,
            res.metrics
        );
        results.push(res);
    }

    // =========================================================================
    // SIM 17: Rapid 20-Track Skip Storm (Early Socket Aborts, Zero Leaks/Panics)
    // =========================================================================
    {
        let t0 = Instant::now();
        let eng = Arc::new(EngineState::new_for_sim());
        let payload = make_deterministic_payload(1024 * 1024, 17);
        let up_port = spawn_standard_mock(Arc::clone(&payload));
        let mut aborted = 0usize;
        for i in 0..20 {
            let up_url = format!("http://127.0.0.1:{}/skip_{}.webm", up_port, i);
            eng.put_head(
                up_url.clone(),
                payload[..128 * 1024].to_vec(),
                Some(payload.len() as u64),
                "audio/webm".to_string(),
            );
            let proxy_url = eng.wrap_url(&up_url, "SimpMusic-Skip/1.0");
            if let Ok(resp) = ureq::get(&proxy_url).call() {
                let mut reader = resp.into_reader();
                let mut partial = vec![0u8; 16 * 1024 + (i % 4) * 16 * 1024];
                if reader.read_exact(&mut partial).is_ok() {
                    aborted += 1;
                }
                // Drop reader immediately to simulate rapid user track skip!
            }
        }
        // Verify proxy is still 100% healthy after 20 rapid aborts
        let check_url = format!("http://127.0.0.1:{}/post_storm.webm", up_port);
        eng.put_head(
            check_url.clone(),
            payload[..128 * 1024].to_vec(),
            Some(payload.len() as u64),
            "audio/webm".to_string(),
        );
        let proxy_check = eng.wrap_url(&check_url, "SimpMusic-Skip/1.0");
        let mut full = Vec::new();
        let healthy = ureq::get(&proxy_check)
            .call()
            .ok()
            .and_then(|r| r.into_reader().read_to_end(&mut full).ok())
            .is_some()
            && full == *payload;
        let ok = aborted == 20 && healthy && eng.tail_errors_count() == 0;
        let res = SimResult {
            id: 17,
            name: "Storm: Rapid 20-Track Skip Storm (Early Aborts)",
            passed: ok,
            elapsed_ms: t0.elapsed().as_millis() as u64,
            metrics: format!(
                "aborts={}/20 post_health={} errors={}",
                aborted,
                healthy,
                eng.tail_errors_count()
            ),
        };
        println!(
            "[SIM {:02}/20] {:<4} | {:>5} ms | {} | {}",
            res.id,
            if res.passed { "PASS" } else { "FAIL" },
            res.elapsed_ms,
            res.name,
            res.metrics
        );
        results.push(res);
    }

    // =========================================================================
    // SIM 18: 10 Rapid Random Mid-Song Range Seeks (206 Partial Content)
    // =========================================================================
    {
        let t0 = Instant::now();
        let eng = Arc::new(EngineState::new_for_sim());
        let payload = make_deterministic_payload(2 * 1024 * 1024, 18);
        let up_port = spawn_standard_mock(Arc::clone(&payload));
        let up_url = format!("http://127.0.0.1:{}/seek_2mb.webm", up_port);
        eng.put_head(
            up_url.clone(),
            payload[..128 * 1024].to_vec(),
            Some(payload.len() as u64),
            "audio/webm".to_string(),
        );
        let proxy_url = eng.wrap_url(&up_url, "SimpMusic-Seek/1.0");
        let seek_ranges: &[(usize, usize)] = &[
            (0, 65_535),
            (65_536, 196_607),       // straddles head -> tail boundary!
            (131_072, 262_143),      // exact tail boundary
            (500_000, 749_999),
            (1_200_000, 1_499_999),
            (1_900_000, 2_097_151),  // exact EOF
            (32_000, 400_000),       // straddles head -> tail
            (950_000, 999_999),
            (1_500_000, 1_565_535),
            (100_000, 150_000),      // straddles head -> tail
        ];
        let mut exact_seeks = 0usize;
        for &(s, e) in seek_ranges {
            let hdr = format!("bytes={}-{}", s, e);
            if let Ok(resp) = ureq::get(&proxy_url).set("Range", &hdr).call() {
                if resp.status() == 206 {
                    let mut buf = Vec::new();
                    if resp.into_reader().read_to_end(&mut buf).is_ok()
                        && buf == payload[s..=e]
                    {
                        exact_seeks += 1;
                    }
                }
            }
        }
        let ok = exact_seeks == seek_ranges.len();
        let res = SimResult {
            id: 18,
            name: "Seek Storm: 10 Rapid Mid-Song Range Seeks (206)",
            passed: ok,
            elapsed_ms: t0.elapsed().as_millis() as u64,
            metrics: format!("exact_seeks={}/{}", exact_seeks, seek_ranges.len()),
        };
        println!(
            "[SIM {:02}/20] {:<4} | {:>5} ms | {} | {}",
            res.id,
            if res.passed { "PASS" } else { "FAIL" },
            res.elapsed_ms,
            res.name,
            res.metrics
        );
        results.push(res);
    }

    // =========================================================================
    // SIM 19: 4 Concurrent Parallel Streams (Main + Crossfade + Precache + Mirror)
    // =========================================================================
    {
        let t0 = Instant::now();
        let eng = Arc::new(EngineState::new_for_sim());
        let mut handles = Vec::new();
        for idx in 0..4u8 {
            let eng_c = Arc::clone(&eng);
            handles.push(thread::spawn(move || {
                let payload = make_deterministic_payload(1024 * 1024, 19 + idx);
                let up_port = spawn_standard_mock(Arc::clone(&payload));
                let up_url = format!("http://127.0.0.1:{}/parallel_{}.webm", up_port, idx);
                eng_c.put_head(
                    up_url.clone(),
                    payload[..128 * 1024].to_vec(),
                    Some(payload.len() as u64),
                    "audio/webm".to_string(),
                );
                let proxy_url = eng_c.wrap_url(&up_url, "SimpMusic-Parallel/1.0");
                let mut got = Vec::new();
                let ok = ureq::get(&proxy_url)
                    .call()
                    .ok()
                    .and_then(|r| r.into_reader().read_to_end(&mut got).ok())
                    .is_some()
                    && got == *payload;
                (ok, got.len())
            }));
        }
        let mut passed_streams = 0usize;
        let mut total_bytes = 0usize;
        for h in handles {
            if let Ok((ok, n)) = h.join() {
                if ok {
                    passed_streams += 1;
                }
                total_bytes += n;
            }
        }
        let ok = passed_streams == 4 && eng.tail_errors_count() == 0;
        let res = SimResult {
            id: 19,
            name: "Concurrency: 4 Parallel Streams (Main+Xfade+Precache+Mirror)",
            passed: ok,
            elapsed_ms: t0.elapsed().as_millis() as u64,
            metrics: format!(
                "streams={}/4 total={} MiB errors={}",
                passed_streams,
                total_bytes / (1024 * 1024),
                eng.tail_errors_count()
            ),
        };
        println!(
            "[SIM {:02}/20] {:<4} | {:>5} ms | {} | {}",
            res.id,
            if res.passed { "PASS" } else { "FAIL" },
            res.elapsed_ms,
            res.name,
            res.metrics
        );
        results.push(res);
    }

    // =========================================================================
    // SIM 20: Full 16 MiB LRU Cache Pressure & Eviction Stability
    // =========================================================================
    {
        let t0 = Instant::now();
        let eng = Arc::new(EngineState::new_for_sim());
        let payload = make_deterministic_payload(384 * 1024, 20);
        let up_port = spawn_standard_mock(Arc::clone(&payload));
        let mut urls = Vec::new();
        // Insert 100 * 256 KiB = 25 MiB (> 16 MiB cap & > 64 entry cap)
        for i in 0..100 {
            let u = format!("http://127.0.0.1:{}/lru_{}.webm", up_port, i);
            eng.put_head(
                u.clone(),
                payload[..256 * 1024].to_vec(),
                Some(payload.len() as u64),
                "audio/webm".to_string(),
            );
            urls.push(u);
        }
        let (entries, cached_bytes) = eng.cache_usage();
        let cap_ok = entries <= 64 && cached_bytes <= 16 * 1024 * 1024;
        let evicted_oldest = eng.get_head(&urls[0]).is_none();
        let retained_newest = eng.get_head(&urls[99]).is_some();

        // Both evicted track (upstream fallback) and retained track (RAM hit) must stream 100% intact!
        let p_old = eng.wrap_url(&urls[0], "SimpMusic-LRU/1.0");
        let p_new = eng.wrap_url(&urls[99], "SimpMusic-LRU/1.0");
        let mut got_old = Vec::new();
        let mut got_new = Vec::new();
        let old_ok = ureq::get(&p_old)
            .call()
            .ok()
            .and_then(|r| r.into_reader().read_to_end(&mut got_old).ok())
            .is_some()
            && got_old == *payload;
        let new_ok = ureq::get(&p_new)
            .call()
            .ok()
            .and_then(|r| r.into_reader().read_to_end(&mut got_new).ok())
            .is_some()
            && got_new == *payload;

        let ok = cap_ok && evicted_oldest && retained_newest && old_ok && new_ok;
        let res = SimResult {
            id: 20,
            name: "Memory: 16 MiB LRU Cache Pressure & Eviction Stability",
            passed: ok,
            elapsed_ms: t0.elapsed().as_millis() as u64,
            metrics: format!(
                "entries={}/64 ram={} MiB/16 MiB evicted_old={} kept_new={} stream_old={} stream_new={}",
                entries,
                cached_bytes / (1024 * 1024),
                evicted_oldest,
                retained_newest,
                old_ok,
                new_ok
            ),
        };
        println!(
            "[SIM {:02}/20] {:<4} | {:>5} ms | {} | {}",
            res.id,
            if res.passed { "PASS" } else { "FAIL" },
            res.elapsed_ms,
            res.name,
            res.metrics
        );
        results.push(res);
    }

    let passed_count = results.iter().filter(|r| r.passed).count();
    println!("\n==========================================================================================");
    println!(
        "  FINAL SCORE: {}/{} SIMULATIONS PASSED",
        passed_count,
        results.len()
    );
    println!("==========================================================================================");
    if passed_count != results.len() {
        std::process::exit(1);
    }
}
