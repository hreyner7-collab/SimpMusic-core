use std::collections::HashSet;
use std::sync::Arc;
use std::time::{Duration, Instant};

use serde_json::{json, Value};

use simpmusic_audio::youtube_race::{
    diagnose_all_clients, get_or_fetch_visitor_data, race_youtube_players,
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
    let engine = Arc::new(EngineState::new_for_sim());
    let t_warm = Instant::now();
    let visitor = get_or_fetch_visitor_data();
    println!(
        "[WARMUP] visitorData={} ({} ms)",
        if visitor.is_some() { "OK" } else { "NONE" },
        t_warm.elapsed().as_millis()
    );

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

    let mut passed = 0usize;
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
    if passed < all_tracks.len() {
        std::process::exit(1);
    }
}
