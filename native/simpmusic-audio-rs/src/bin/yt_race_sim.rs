use std::collections::{HashMap, HashSet};
use std::io::Read;
use std::sync::Arc;
use std::time::{Duration, Instant};

use serde_json::{json, Value};

use simpmusic_audio::youtube_race::{
    diagnose_all_clients, get_or_fetch_visitor_data, race_youtube_players, RacedRaceOutcome,
};
use simpmusic_audio::EngineState;

/// Recursively extracts (videoId, title) pairs from a YouTube Music InnerTube browse JSON response.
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

/// Fetches real track video IDs from a public YouTube Music playlist via InnerTube browse.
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
    let resp = agent
        .post("https://music.youtube.com/youtubei/v1/browse?prettyPrint=false")
        .set("Content-Type", "application/json")
        .set("Origin", "https://music.youtube.com")
        .set(
            "User-Agent",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36",
        )
        .send_json(body);

    let Ok(r) = resp else {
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

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let tail_only = args.iter().any(|a| a == "--tail-only");

    let engine = Arc::new(EngineState::new_for_sim());
    let t_warm = Instant::now();
    let visitor = get_or_fetch_visitor_data();
    println!(
        "[WARMUP] visitorData={} ({} ms)",
        if visitor.is_some() { "OK" } else { "NONE" },
        t_warm.elapsed().as_millis()
    );

    let mut passed = 0usize;
    let mut total_tracks_p2 = 0usize;
    let mut raced_cache: HashMap<String, RacedRaceOutcome> = HashMap::new();

    if !tail_only {
    // Phase 1: Per-client diagnostic breakdown across 6 distinct track categories
    let diag_tracks: &[(&str, &str)] = &[
        ("4NRXx6U8ABQ", "Official MV (The Weeknd - Blinding Lights)"),
        ("fHI8X4OXluQ", "Topic/Audio (The Weeknd - Blinding Lights)"),
        ("YQHsXMglC9A", "Vevo (Adele - Hello)"),
        ("XbGs_qK2PQA", "Explicit/Label (Eminem - Rap God)"),
        ("4xDzrJKXOOY", "Live Stream (Lofi Girl Synthwave Radio)"),
        ("6Ejga4kJUts", "Classic/Label (The Cranberries - Zombie)"),
    ];
    println!("\n=== PHASE 1: PER-CLIENT DIAGNOSTICS (ALL CLIENTS, NO EARLY CANCEL) ===");
    for (vid, desc) in diag_tracks {
        println!("Track: {} ({})", desc, vid);
        let rows = diagnose_all_clients(&engine, vid, "GB", "en");
        for row in rows {
            match row.result {
                Ok((itag, head, streams, is_live)) => println!(
                    "    [OK  ] {:<16} {:>4} ms | itag={:<3} | head={:>6} B | streams={:<2} | live={}",
                    row.label, row.elapsed_ms, itag, head, streams, is_live
                ),
                Err(reason) => println!(
                    "    [FAIL] {:<16} {:>4} ms | {}",
                    row.label, row.elapsed_ms, reason
                ),
            }
        }
    }

    // Phase 2: Fetch a real YouTube Music playlist live via InnerTube browse
    let t_pl = Instant::now();
    let mut live_playlist = fetch_real_ytm_playlist("VLPL4fGSI1pDJn6puJdseH2Rt9sMvt9E2M4i", 12);
    if live_playlist.is_empty() {
        live_playlist = fetch_real_ytm_playlist("VLRDCLAK5uy_kmPRjHDECIcuVwnKsx2Ng7fyNgFKWNJFs", 12);
    }
    println!(
        "\n[PLAYLIST FETCH] Fetched {} real tracks from YouTube Music playlist in {} ms",
        live_playlist.len(),
        t_pl.elapsed().as_millis()
    );

    // Combine curated diverse tracks (Vevo, Topic, MV, explicit/age-sensitive, remixes, J-pop/K-pop, live)
    // with the live-fetched YouTube Music playlist tracks.
    let curated: &[(&str, &str)] = &[
        ("4NRXx6U8ABQ", "The Weeknd - Blinding Lights (Official Video)"),
        ("fHI8X4OXluQ", "The Weeknd - Blinding Lights (Topic/Audio)"),
        ("dQw4w9WgXcQ", "Rick Astley - Never Gonna Give You Up"),
        ("kTJczUoc26U", "The Kid LAROI, Justin Bieber - STAY"),
        ("JGwWNGJdvx8", "Ed Sheeran - Shape of You"),
        ("OPf0YbXqDm0", "Mark Ronson - Uptown Funk ft. Bruno Mars"),
        ("YQHsXMglC9A", "Adele - Hello (Vevo)"),
        ("09R8_2nJtjg", "Maroon 5 - Sugar (Vevo)"),
        ("RgKAFK5djSk", "Wiz Khalifa - See You Again"),
        ("DyDfgMOUjCI", "Billie Eilish - bad guy"),
        ("pRpeEdMmmQ0", "Shakira - Waka Waka"),
        ("hT_nvWreIhg", "OneRepublic - Counting Stars"),
        ("XbGs_qK2PQA", "Eminem - Rap God (Explicit/Vevo)"),
        ("tvTRZJ-4EyI", "Kendrick Lamar - HUMBLE. (Explicit/Vevo)"),
        ("hTWKbfoikeg", "Nirvana - Smells Like Teen Spirit (Vevo)"),
        ("gdZLi9oWNZg", "BTS - Dynamite (K-Pop)"),
        ("ZRtdQ81jPUQ", "YOASOBI - Idol (J-Pop)"),
        ("60ItHLz5WEA", "Alan Walker - Faded (EDM/Remix)"),
        ("4xDzrJKXOOY", "Lofi Girl - Synthwave Radio (LIVE)"),
        ("UceaB4D0jpo", "Post Malone - rockstar ft. 21 Savage (Age/Explicit)"),
    ];

    let mut all_tracks: Vec<(String, String)> = curated
        .iter()
        .map(|(v, l)| ((*v).to_string(), (*l).to_string()))
        .collect();
    let mut seen: HashSet<String> = all_tracks.iter().map(|(v, _)| v.clone()).collect();
    for (vid, title) in live_playlist {
        if seen.insert(vid.clone()) {
            all_tracks.push((vid, format!("[YTM-PL] {}", title)));
        }
    }

    total_tracks_p2 = all_tracks.len();
    let mut total_ms = 0u64;
    let mut min_ms = u64::MAX;
    let mut max_ms = 0u64;

    println!(
        "\n=== PHASE 2: RUST PARALLEL YOUTUBE PLAYER RACE ({} tracks) ===",
        all_tracks.len()
    );
    for (idx, (vid, label)) in all_tracks.iter().enumerate() {
        let out = race_youtube_players(&engine, vid, "GB", "en", 7000);
        if out.ok {
            passed += 1;
            total_ms += out.elapsed_ms;
            min_ms = min_ms.min(out.elapsed_ms);
            max_ms = max_ms.max(out.elapsed_ms);
            println!(
                "  [{:02}/{}] PASS  {:>4} ms | winner={:<14} | itag={:<3} | head={:>6} B | streams={:<2} | live={:<5} | {} ({})",
                idx + 1,
                all_tracks.len(),
                out.elapsed_ms,
                out.winner_client,
                out.best_audio_itag,
                out.head_cached_bytes,
                out.streams.len(),
                out.is_live,
                label,
                vid
            );
            raced_cache.insert(vid.clone(), out);
        } else {
            println!(
                "  [{:02}/{}] FAIL  {:>4} ms | {} ({}) | diags: {}",
                idx + 1,
                all_tracks.len(),
                out.elapsed_ms,
                label,
                vid,
                out.diagnostics.join(" ; ")
            );
        }
    }

    let avg_ms = if passed > 0 { total_ms / passed as u64 } else { 0 };
    println!(
        "\n=== SUMMARY: {}/{} PASSED | avg={} ms | min={} ms | max={} ms ===",
        passed,
        all_tracks.len(),
        avg_ms,
        if passed > 0 { min_ms } else { 0 },
        max_ms
    );
    } // end if !tail_only

    // Phase 3: Live multi-MB head-to-tail streaming through engine.wrap_url(...) localhost proxy
    // Proves byte 0..128 KiB (RAM head) AND byte 128 KiB..1 MiB (upstream tail) stream continuously
    // with ZERO stalls, ZERO premature EOF, and ZERO 403s.
    let tail_tracks: &[(&str, &str)] = &[
        ("4NRXx6U8ABQ", "The Weeknd - Blinding Lights (Official Video)"),
        ("fHI8X4OXluQ", "The Weeknd - Blinding Lights (Topic/Audio)"),
        ("dQw4w9WgXcQ", "Rick Astley - Never Gonna Give You Up"),
        ("kTJczUoc26U", "The Kid LAROI, Justin Bieber - STAY"),
        ("JGwWNGJdvx8", "Ed Sheeran - Shape of You"),
        ("OPf0YbXqDm0", "Mark Ronson - Uptown Funk ft. Bruno Mars"),
        ("YQHsXMglC9A", "Adele - Hello (Vevo)"),
        ("09R8_2nJtjg", "Maroon 5 - Sugar (Vevo)"),
        ("RgKAFK5djSk", "Wiz Khalifa - See You Again"),
        ("DyDfgMOUjCI", "Billie Eilish - bad guy"),
        ("XbGs_qK2PQA", "Eminem - Rap God (Explicit/Vevo)"),
        ("hTWKbfoikeg", "Nirvana - Smells Like Teen Spirit (Vevo)"),
    ];
    let target_stream_bytes: usize = 1024 * 1024; // 1 MiB (~50-65s of 128-160 kbps Opus/AAC)
    let local_agent = ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(5))
        .timeout_read(Duration::from_secs(20))
        .build();

    println!(
        "\n=== PHASE 3: LIVE HEAD+TAIL PROXY STREAMING ({} tracks, target={} KiB each) ===",
        tail_tracks.len(),
        target_stream_bytes / 1024
    );
    let mut tail_passed = 0usize;
    for (idx, (vid, label)) in tail_tracks.iter().enumerate() {
        let out = match raced_cache.get(*vid) {
            Some(cached) => cached.clone(),
            None => race_youtube_players(&engine, vid, "GB", "en", 7000),
        };
        if !out.ok || out.is_live {
            println!(
                "  [{:02}/{}] FAIL (race) | {} ({}) | diags: {}",
                idx + 1,
                tail_tracks.len(),
                label,
                vid,
                out.diagnostics.join(" ; ")
            );
            continue;
        }
        let proxy_url = engine.wrap_url(&out.best_audio_url, &out.user_agent);
        let t_req = Instant::now();
        let resp = match local_agent.get(&proxy_url).call() {
            Ok(r) => r,
            Err(e) => {
                println!(
                    "  [{:02}/{}] FAIL (GET proxy) | {} ({}) | err={}",
                    idx + 1,
                    tail_tracks.len(),
                    label,
                    vid,
                    e
                );
                continue;
            }
        };
        let status = resp.status();
        let content_len = resp
            .header("Content-Length")
            .and_then(|v| v.parse::<usize>().ok());
        let expected_min = content_len
            .map(|cl| cl.min(target_stream_bytes))
            .unwrap_or(target_stream_bytes);

        let mut reader = resp.into_reader();
        let mut buf = [0u8; 32 * 1024];
        let mut total_read = 0usize;
        let mut first_byte_ms = None;
        let mut head_done_ms = None;
        let mut read_err: Option<String> = None;

        while total_read < expected_min {
            match reader.read(&mut buf) {
                Ok(0) => {
                    read_err = Some(format!(
                        "PREMATURE_EOF at {} B (expected >= {} B, content_len={:?})",
                        total_read, expected_min, content_len
                    ));
                    break;
                }
                Ok(n) => {
                    if first_byte_ms.is_none() {
                        first_byte_ms = Some(t_req.elapsed().as_millis());
                    }
                    total_read += n;
                    if head_done_ms.is_none() && total_read >= 131_072 {
                        head_done_ms = Some(t_req.elapsed().as_millis());
                    }
                }
                Err(e) => {
                    read_err = Some(format!("READ_ERR at {} B: {}", total_read, e));
                    break;
                }
            }
        }
        let elapsed_ms = t_req.elapsed().as_millis();

        // Also verify mid-track range seek (bytes=262144-524287) through proxy
        let seek_ok = match local_agent
            .get(&proxy_url)
            .set("Range", "bytes=262144-524287")
            .call()
        {
            Ok(r) if r.status() == 206 => {
                let mut seek_buf = Vec::new();
                r.into_reader().read_to_end(&mut seek_buf).is_ok() && seek_buf.len() == 262_144
            }
            _ => false,
        };

        if status == 200 && read_err.is_none() && total_read >= expected_min && seek_ok {
            tail_passed += 1;
            println!(
                "  [{:02}/{}] PASS | first={:>3} ms | 128KiB={:>3} ms | {} KiB in {:>4} ms | seek=OK | winner={:<8} | {} ({})",
                idx + 1,
                tail_tracks.len(),
                first_byte_ms.unwrap_or(0),
                head_done_ms.unwrap_or(0),
                total_read / 1024,
                elapsed_ms,
                out.winner_client,
                label,
                vid
            );
        } else {
            println!(
                "  [{:02}/{}] FAIL | status={} | read={} B / {} B | seek={} | err={:?} | winner={:<8} | {} ({})",
                idx + 1,
                tail_tracks.len(),
                status,
                total_read,
                expected_min,
                seek_ok,
                read_err,
                out.winner_client,
                label,
                vid
            );
            // Probe direct googlevideo.com behavior on failure
            let probe_agent = ureq::AgentBuilder::new()
                .timeout_connect(Duration::from_secs(5))
                .timeout_read(Duration::from_secs(10))
                .max_idle_connections(0)
                .build();
            for (pname, rng) in [
                ("hdr-256k", "bytes=131072-393215"),
                ("hdr-512k", "bytes=131072-655359"),
                ("hdr-2m", "bytes=131072-2228223"),
                ("hdr-open", "bytes=131072-"),
            ] {
                let res = probe_agent
                    .get(&out.best_audio_url)
                    .set("User-Agent", &out.user_agent)
                    .set("Range", rng)
                    .call();
                let summary = match res {
                    Ok(r) => format!("HTTP {} cr={:?}", r.status(), r.header("Content-Range")),
                    Err(e) => format!("ERR {}", e),
                };
                println!("      [PROBE {}] {}", pname, summary);
            }
            let sep = if out.best_audio_url.contains('?') { '&' } else { '?' };
            let qurl = format!("{}{}range=131072-655359", out.best_audio_url, sep);
            let qres = probe_agent
                .get(&qurl)
                .set("User-Agent", &out.user_agent)
                .call();
            let qsum = match qres {
                Ok(r) => format!("HTTP {} cl={:?}", r.status(), r.header("Content-Length")),
                Err(e) => format!("ERR {}", e),
            };
            println!("      [PROBE query-512k] {}", qsum);
        }
    }
    println!(
        "=== PHASE 3 SUMMARY: {}/{} PASSED | stats={} ===",
        tail_passed,
        tail_tracks.len(),
        engine.stats_json()
    );

    if (!tail_only && passed < total_tracks_p2) || tail_passed < tail_tracks.len() {
        std::process::exit(1);
    }
}
