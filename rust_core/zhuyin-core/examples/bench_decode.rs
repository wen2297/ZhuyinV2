//! Desktop hot-path benchmark: per-key push+snapshot+JSON (current JNI path)
//! vs burst-coalesced (push all keys, one snapshot at the end).
//! Usage: cargo run --release --example bench_decode -- [lexicon_path]
use std::sync::Arc;
use std::time::Instant;
use zhuyin_core::{snapshot_to_json, DecoderEngine, LayoutId, StaticLexicon};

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
}
