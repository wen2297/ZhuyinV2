//! Mistouch-injection simulation for 41-key spatial decoding (desktop only).
//! Each intended symbol is pushed as a spatial distribution where the touch
//! centre landed on a physical neighbour (edge crossing) and the intended
//! symbol is a neighbour choice with a Gaussian penalty, mirroring
//! Daqian41SpatialModel: legal continuations get +legal_prior milli-log10.
//! Usage: cargo run --release --example spatial_sim -- \
//!   --sentences eval/genre_chat.txt [--legal-prior 140] [--spatial-scale 1000]
use std::collections::HashMap;
use std::sync::Arc;
use zhuyin_core::layout::adjacent_symbols_41;
use zhuyin_core::lexicon::StaticLexicon;
use zhuyin_core::phonology::char_to_sym;
use zhuyin_core::syllables_data::{SYLLABLES, SYLLABLE_COUNT};
use zhuyin_core::{DecoderEngine, DecoderParams, LayoutId, SpatialChoice};

fn build_word_readings(lex: &StaticLexicon) -> HashMap<String, (i16, Vec<u16>)> {
    let mut best: HashMap<String, (i16, Vec<u16>)> = HashMap::new();
    let mut stack: Vec<(u32, Vec<u16>)> = Vec::new();
    for sid in 0..SYLLABLE_COUNT as u16 {
        if let Some(node) = lex.root_child(sid) {
            stack.push((node, vec![sid]));
        }
    }
    while let Some((node, path)) = stack.pop() {
        for idx in 0..lex.node_entries_count(node) {
            if let Some(entry) = lex.node_entry(node, idx) {
                if entry.text.chars().count() != path.len() {
                    continue;
                }
                let slot = best.entry(entry.text.to_string()).or_insert((i16::MIN, Vec::new()));
                if entry.score > slot.0 {
                    *slot = (entry.score, path.clone());
                }
            }
        }
        if path.len() < 8 {
            for sid in 0..SYLLABLE_COUNT as u16 {
                if let Some(child) = lex.step_child(node, sid) {
                    let mut next = path.clone();
                    next.push(sid);
                    stack.push((child, next));
                }
            }
        }
    }
    best
}

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let mut sentences = "eval/genre_chat.txt".to_string();
    let mut lexicon = "app/src/main/assets/zhuyin_v2_lexicon.bin".to_string();
    let mut legal_prior: i32 = 140;
    let mut spatial_scale: i32 = 1000;
    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--sentences" => { i += 1; sentences = args[i].clone(); }
            "--lexicon" => { i += 1; lexicon = args[i].clone(); }
            "--legal-prior" => { i += 1; legal_prior = args[i].parse().unwrap(); }
            "--spatial-scale" => { i += 1; spatial_scale = args[i].parse().unwrap(); }
            other => panic!("unknown arg {other}"),
        }
        i += 1;
    }
    let lex = Arc::new(StaticLexicon::from_file(&lexicon).expect("lexicon"));
    let readings = build_word_readings(&lex);
    let raw = std::fs::read_to_string(&sentences).expect("sentences");

    // (name, intended penalty milli, inject every Nth token)
    let scenarios: [(&str, i32, usize); 4] = [
        ("exact", 0, 0),
        ("edge-1in3 pen180", -180, 3),
        ("edge-1in2 pen300", -300, 2),
        ("deep-1in2 pen480", -480, 2),
    ];
    for (name, penalty, every) in scenarios {
        let mut total = 0usize;
        let mut hits = 0usize;
        let mut top5 = 0usize;
        for line in raw.lines() {
            let line = line.trim();
            if line.is_empty() || line.starts_with('#') { continue; }
            let words: Vec<&str> = line.split_whitespace().collect();
            let target: String = words.concat();
            let mut syllables: Vec<u16> = Vec::new();
            let mut typable = true;
            for word in &words {
                if let Some((_, r)) = readings.get(*word) {
                    syllables.extend_from_slice(r);
                } else {
                    for ch in word.chars() {
                        match readings.get(&ch.to_string()) {
                            Some((_, r)) => syllables.extend_from_slice(r),
                            None => { typable = false; break; }
                        }
                    }
                    if !typable { break; }
                }
            }
            if !typable { continue; }
            total += 1;
            let mut engine = DecoderEngine::new(lex.clone(), LayoutId::Daqian41);
            let mut params = DecoderParams::default();
            params.spatial_scale_permille = spatial_scale;
            engine.set_params(params);
            let mut tok_idx = 0usize;
            for &sid in &syllables {
                for ch in SYLLABLES[sid as usize].text.chars() {
                    let sym = char_to_sym(ch).expect("sym");
                    tok_idx += 1;
                    if every == 0 || tok_idx % every != 0 {
                        engine.push_exact_symbol(sym);
                        continue;
                    }
                    // Touch centre crossed into first physical neighbour;
                    // intended symbol survives as neighbour choice.
                    let nbrs = adjacent_symbols_41(sym);
                    if nbrs.is_empty() {
                        engine.push_exact_symbol(sym);
                        continue;
                    }
                    let wrong = nbrs[0];
                    // Intended symbol is a legal continuation by construction
                    // (it continues the true syllable); wrong centre may or
                    // may not be legal — approximate: half the time legal.
                    // Deterministic: wrong legal iff same class as intended.
                    let class = |s: u8| if s < 21 { 0 } else if s < 24 { 1 } else { 2 };
                    let wrong_legal = class(wrong) == class(sym);
                    let center_lp = if wrong_legal { legal_prior } else { 0 } + 35;
                    let intended_lp = penalty + legal_prior;
                    let max_lp = center_lp.max(intended_lp);
                    let mut choices = vec![
                        SpatialChoice { sym_id: wrong, log_prob_milli: (center_lp - max_lp) as i16 },
                        SpatialChoice { sym_id: sym, log_prob_milli: (intended_lp - max_lp) as i16 },
                    ];
                    for &n in nbrs.iter().skip(1).take(2) {
                        if n != wrong && n != sym {
                            choices.push(SpatialChoice { sym_id: n, log_prob_milli: -650 });
                        }
                    }
                    engine.push_spatial_41(&choices);
                }
            }
            let snap = engine.snapshot(1, 36);
            if snap.candidates.first().map(|c| c.text.as_str()) == Some(target.as_str()) {
                hits += 1;
            }
            if snap.candidates.iter().take(5).any(|c| c.text == target) {
                top5 += 1;
            }
        }
        println!("{name}: top1 {hits}/{total}={:.1}% top5 {top5}/{total}={:.1}% (legal_prior={legal_prior} spatial_scale={spatial_scale})",
            hits as f64 * 100.0 / total as f64, top5 as f64 * 100.0 / total as f64);
    }
}
