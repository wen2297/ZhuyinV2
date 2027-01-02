//! Desktop hot-path benchmark: per-key push+snapshot+JSON (current JNI path)
//! vs burst-coalesced (push all keys, one snapshot at the end).
//! Usage: cargo run --release --example bench_decode -- [lexicon_path]
use std::sync::Arc;
use std::time::Instant;
use zhuyin_core::{
    snapshot_to_json, DecoderEngine, LayoutId, SpatialChoice, SpatialKeyChoice, StaticLexicon,
};

fn pct(mut v: Vec<u128>, p: usize) -> u128 {
    v.sort_unstable();
    v[(v.len() * p / 100).min(v.len() - 1)]
}
fn report(name: &str, v: Vec<u128>) {
    let avg = v.iter().sum::<u128>() / v.len() as u128;
    println!("{name}: n={} avg={}us p50={}us p95={}us max={}us",
        v.len(), avg, pct(v.clone(), 50), pct(v.clone(), 95), v.iter().max().unwrap());
}
fn main() {
    let path = std::env::args().nth(1)
        .unwrap_or_else(|| "app/src/main/assets/zhuyin_v2_lexicon.bin".into());
    let t0 = Instant::now();
    let lex = Arc::new(StaticLexicon::from_file(&path).expect("lexicon"));
    println!("lexicon load: {}us", t0.elapsed().as_micros());
    // 今天晚上一起去台北車站吃晚餐 Daqian11 keys (same as in-app benchmark)
    let keys = b"26646393996565v4215673369363";
    let rounds = 200;

    // A: current path — snapshot(top72)+JSON after every key
    let mut per_key = Vec::new();
    let mut json_bytes = 0usize;
    for _ in 0..rounds {
        let mut e = DecoderEngine::new(lex.clone(), LayoutId::Daqian11);
        for &k in keys {
            let t = Instant::now();
            e.push_fuzzy_key(k);
            let snap = e.snapshot(1, 72);
            let json = snapshot_to_json(&snap);
            json_bytes = json.len();
            per_key.push(t.elapsed().as_micros());
        }
    }
    report("A per-key push+snapshot72+json", per_key);
    println!("  last snapshot json bytes={json_bytes}");

    // B: burst coalesced — push all keys, one snapshot+JSON per 5-key burst
    let mut per_burst = Vec::new();
    for _ in 0..rounds {
        let mut e = DecoderEngine::new(lex.clone(), LayoutId::Daqian11);
        for chunk in keys.chunks(5) {
            let t = Instant::now();
            for &k in chunk { e.push_fuzzy_key(k); }
            let snap = e.snapshot(1, 72);
            let _ = snapshot_to_json(&snap);
            per_burst.push(t.elapsed().as_micros());
        }
    }
    report("B per-5key-burst push+1snapshot+json", per_burst);

    // C: snapshot only (decode) at full length, top72 vs top36
    for topk in [72usize, 36] {
        let mut e = DecoderEngine::new(lex.clone(), LayoutId::Daqian11);
        for &k in keys { e.push_fuzzy_key(k); }
        let mut v = Vec::new();
        for _ in 0..2000 {
            let t = Instant::now();
            let snap = e.snapshot(1, topk);
            std::hint::black_box(&snap);
            v.push(t.elapsed().as_micros());
        }
        report(&format!("C snapshot-only top{topk} full-length"), v);
    }
    // D: JSON only
    let mut e = DecoderEngine::new(lex.clone(), LayoutId::Daqian11);
    for &k in keys { e.push_fuzzy_key(k); }
    let snap = e.snapshot(1, 72);
    let mut v = Vec::new();
    for _ in 0..2000 {
        let t = Instant::now();
        std::hint::black_box(snapshot_to_json(&snap));
        v.push(t.elapsed().as_micros());
    }
    report("D json-only top72", v);

    // E/F: 41-key exact (SUC center) vs spatial distribution (primary + 3
    // neighbors) per-key push+snapshot72+json. Same sentence as above in
    // exact bopomofo: 今天晚上一起去台北車站吃晚餐 (no tones).
    let syms: Vec<u8> = "ㄐㄧㄣㄊㄧㄢㄨㄢㄕㄤㄧㄑㄧㄑㄩㄊㄞㄅㄟㄔㄜㄓㄢㄔㄨㄢㄘㄢ"
        .chars()
        .map(|c| {
            const ALL: &str = "ㄅㄆㄇㄈㄉㄊㄋㄌㄍㄎㄏㄐㄑㄒㄓㄔㄕㄖㄗㄘㄙㄧㄨㄩㄚㄛㄜㄝㄞㄟㄠㄡㄢㄣㄤㄥㄦ";
            ALL.chars().position(|s| s == c).unwrap() as u8
        })
        .collect();
    let mut exact = Vec::new();
    for _ in 0..rounds {
        let mut e = DecoderEngine::new(lex.clone(), LayoutId::Daqian41);
        for &s in &syms {
            let t = Instant::now();
            e.push_exact_symbol(s);
            let snap = e.snapshot(1, 72);
            let _ = snapshot_to_json(&snap);
            exact.push(t.elapsed().as_micros());
        }
    }
    report("E 41key exact per-key push+snapshot72+json", exact);
    let mut spatial = Vec::new();
    for _ in 0..rounds {
        let mut e = DecoderEngine::new(lex.clone(), LayoutId::Daqian41);
        for &s in &syms {
            let choices = [
                SpatialChoice { sym_id: s, log_prob_milli: 0 },
                SpatialChoice { sym_id: (s + 1) % 37, log_prob_milli: -300 },
                SpatialChoice { sym_id: (s + 10) % 37, log_prob_milli: -600 },
                SpatialChoice { sym_id: (s + 11) % 37, log_prob_milli: -900 },
            ];
            let t = Instant::now();
            e.push_spatial_41(&choices);
            let snap = e.snapshot(1, 72);
            let _ = snapshot_to_json(&snap);
            spatial.push(t.elapsed().as_micros());
        }
    }
    report("F 41key spatial4 per-key push+snapshot72+json", spatial);

    // G/H: nine-grid spatial edge landings (primary + 2 neighbor keys).
    // G = worst case, every tap on a key edge; H = realistic mix, 1 edge
    // tap in 4, the rest plain fuzzy (SUC center anchor path).
    fn neighbors_of(k: u8) -> &'static [u8] {
        match k {
            b'1' => b"24",
            b'2' => b"135",
            b'3' => b"26",
            b'4' => b"157",
            b'5' => b"2468",
            b'6' => b"359",
            b'7' => b"480",
            b'8' => b"579",
            b'9' => b"68v",
            b'0' => b"7",
            b'v' => b"9",
            _ => b"",
        }
    }
    for (name, edge_every) in [("G 9grid spatial-edge every key", 1usize), ("H 9grid spatial-edge 1-in-4", 4)] {
        let mut v = Vec::new();
        for _ in 0..rounds {
            let mut e = DecoderEngine::new(lex.clone(), LayoutId::Daqian11);
            for (i, &k) in keys.iter().enumerate() {
                let t = Instant::now();
                if i % edge_every == 0 {
                    let nbrs = neighbors_of(k);
                    let mut choices = vec![SpatialKeyChoice { key_byte: k, log_prob_milli: -50 }];
                    if let Some(&n0) = nbrs.first() {
                        choices.push(SpatialKeyChoice { key_byte: n0, log_prob_milli: -280 });
                    }
                    if let Some(&n1) = nbrs.get(1) {
                        choices.push(SpatialKeyChoice { key_byte: n1, log_prob_milli: -560 });
                    }
                    e.push_spatial_key(&choices);
                } else {
                    e.push_fuzzy_key(k);
                }
                let snap = e.snapshot(1, 72);
                let _ = snapshot_to_json(&snap);
                v.push(t.elapsed().as_micros());
            }
        }
        report(&format!("{name} per-key push+snapshot72+json"), v);
    }

    // I-M: actual hot path (top12 + binary ZHB1) 41-key exact vs spatial
    // mixes vs nine-grid plain. SUC covers central 50%x50% of a key, so a
    // realistic thumb lands spatial roughly half the time (mix 1-in-2);
    // once any spatial token exists the lattice stays spatial.
    for (name, spatial_every) in [
        ("I 41key exact top12+binary", 0usize),
        ("J 41key spatial 1-in-2 top12+binary", 2),
        ("K 41key spatial every key top12+binary", 1),
    ] {
        let mut v = Vec::new();
        for _ in 0..rounds {
            let mut e = DecoderEngine::new(lex.clone(), LayoutId::Daqian41);
            for (i, &s) in syms.iter().enumerate() {
                let t = Instant::now();
                if spatial_every > 0 && i % spatial_every == 0 {
                    let choices = [
                        SpatialChoice { sym_id: s, log_prob_milli: 0 },
                        SpatialChoice { sym_id: (s + 1) % 37, log_prob_milli: -300 },
                        SpatialChoice { sym_id: (s + 10) % 37, log_prob_milli: -600 },
                        SpatialChoice { sym_id: (s + 11) % 37, log_prob_milli: -900 },
                    ];
                    e.push_spatial_41(&choices);
                } else {
                    e.push_exact_symbol(s);
                }
                let snap = e.snapshot(1, 12);
                std::hint::black_box(zhuyin_core::snapshot_to_binary(&snap));
                v.push(t.elapsed().as_micros());
            }
        }
        report(name, v);
    }
    // L: nine-grid plain hot path for comparison.
    let mut v = Vec::new();
    for _ in 0..rounds {
        let mut e = DecoderEngine::new(lex.clone(), LayoutId::Daqian11);
        for &k in keys {
            let t = Instant::now();
            e.push_fuzzy_key(k);
            let snap = e.snapshot(1, 12);
            std::hint::black_box(zhuyin_core::snapshot_to_binary(&snap));
            v.push(t.elapsed().as_micros());
        }
    }
    report("L 9grid plain top12+binary", v);
    // M: candidate commit (select) cost in 41-key spatial state: commit
    // first candidate repeatedly after retyping a short phrase.
    let mut v = Vec::new();
    for _ in 0..rounds {
        let mut e = DecoderEngine::new(lex.clone(), LayoutId::Daqian41);
        for &s in &syms[..11] {
            let choices = [
                SpatialChoice { sym_id: s, log_prob_milli: 0 },
                SpatialChoice { sym_id: (s + 1) % 37, log_prob_milli: -300 },
            ];
            e.push_spatial_41(&choices);
        }
        let snap = e.snapshot(1, 12);
        if let Some(c) = snap.candidates.first() {
            let (text, consumed) = (c.text.clone(), c.consumed_tokens);
            let t = Instant::now();
            e.commit_candidate(&text, consumed);
            let snap2 = e.snapshot(1, 12);
            std::hint::black_box(zhuyin_core::snapshot_to_binary(&snap2));
            v.push(t.elapsed().as_micros());
        }
    }
    report("M 41key commit-candidate+snapshot12+binary", v);
}
