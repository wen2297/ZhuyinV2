//! Offline top-1 evaluation for the ZhuyinV2 Rust decoder.
//!
//! Protocol mirrors Zhuyin v1 `scripts/eval_decoder.py`: each sentence is
//! space-separated words; input is simulated as the concatenated toneless
//! key codes of each word's highest-scoring reading in the shipped lexicon
//! (no tone anchors, no left context, no personal learning). A hit means
//! the top candidate equals the whole sentence. Words missing from the V2
//! lexicon fall back to per-character readings (how a user could still type
//! them); sentences with a character missing entirely are reported as
//! untypable and counted as misses in the headline rate.
//!
//! Eval sets (see eval/README.md for provenance/licensing):
//!   eval/sentences.txt    481 hand-written sentences (from Zhuyin v1)
//!   eval/sentences_v2.txt 3000 held-out Tatoeba cmn sentences (CC BY 2.0 FR)
//! Numbers from the two sets are NOT comparable to each other, and layout
//! changes the input ambiguity, so always state set + layout with a number.
//! Zhuyin v1 reference (HTC 11-key, official basis): old 302/481 = 62.8%,
//! new 967/3000 = 32.2%.
//!
//! Usage:
//!   cargo run --release --example eval_decoder -- \
//!     --sentences eval/sentences.txt --layout daqian11
//!   cargo run --release --example eval_decoder -- \
//!     --sentences eval/sentences_v2.txt --layout daqian11 --show-misses 10
//!
//! This example is a desktop measurement tool only; it is not part of the APK.

use std::collections::HashMap;
use std::sync::Arc;
use std::time::Instant;

use zhuyin_core::layout::{LayoutId, LayoutMap};
use zhuyin_core::lexicon::StaticLexicon;
use zhuyin_core::phonology::char_to_sym;
use zhuyin_core::syllables_data::{SYLLABLES, SYLLABLE_COUNT};
use zhuyin_core::{DecoderEngine, DecoderParams};

fn parse_args() -> (String, LayoutId, String, usize, DecoderParams, usize, usize) {
    let mut sentences = String::new();
    let mut layout = LayoutId::Daqian11;
    let mut lexicon = "app/src/main/assets/zhuyin_v2_lexicon.bin".to_string();
    let mut show_misses = 0usize;
    let mut params = DecoderParams::default();
    // Deterministic dev/test split: keep lines where index % split_mod == split_rem.
    let mut split_mod = 1usize;
    let mut split_rem = 0usize;
    let args: Vec<String> = std::env::args().skip(1).collect();
    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--sentences" => {
                i += 1;
                sentences = args.get(i).cloned().unwrap_or_default();
            }
            "--lexicon" => {
                i += 1;
                lexicon = args.get(i).cloned().unwrap_or_default();
            }
            "--layout" => {
                i += 1;
                layout = match args.get(i).map(|s| s.as_str()) {
                    Some("daqian11") => LayoutId::Daqian11,
                    Some("nokia10") => LayoutId::Nokia10,
                    Some("orthogonal9") => LayoutId::Orthogonal9,
                    Some("daqian41") => LayoutId::Daqian41,
                    Some("htc11") => LayoutId::HtcTouchPal11,
                    other => {
                        eprintln!("unknown layout: {other:?} (daqian11|nokia10|orthogonal9|daqian41|htc11)");
                        std::process::exit(2);
                    }
                };
            }
            "--boundary" => {
                i += 1;
                params.word_boundary_penalty = args.get(i).and_then(|s| s.parse().ok()).unwrap_or(params.word_boundary_penalty);
            }
            "--length-comp" => {
                i += 1;
                params.phrase_length_compensation_per_syl = args.get(i).and_then(|s| s.parse().ok()).unwrap_or(params.phrase_length_compensation_per_syl);
            }
            "--trusted" => {
                i += 1;
                params.trusted_dict_hit_bonus = args.get(i).and_then(|s| s.parse().ok()).unwrap_or(params.trusted_dict_hit_bonus);
            }
            "--trusted-floor" => {
                i += 1;
                params.trusted_dict_score_floor = args.get(i).and_then(|s| s.parse().ok()).unwrap_or(params.trusted_dict_score_floor);
            }
            "--bigram-scale" => {
                i += 1;
                params.bigram_scale_permille = args.get(i).and_then(|s| s.parse().ok()).unwrap_or(params.bigram_scale_permille);
            }
            "--split-mod" => {
                i += 1;
                split_mod = args.get(i).and_then(|s| s.parse().ok()).unwrap_or(1).max(1);
            }
            "--split-rem" => {
                i += 1;
                split_rem = args.get(i).and_then(|s| s.parse().ok()).unwrap_or(0);
            }
            "--show-misses" => {
                i += 1;
                show_misses = args.get(i).and_then(|s| s.parse().ok()).unwrap_or(0);
            }
            other => {
                eprintln!("unknown argument: {other}");
                std::process::exit(2);
            }
        }
        i += 1;
    }
    if sentences.is_empty() {
        eprintln!("--sentences <path> is required");
        std::process::exit(2);
    }
    (sentences, layout, lexicon, show_misses, params, split_mod, split_rem)
}

/// word -> (best score, syllable-id reading), built by walking the whole trie
/// through the public lexicon API (root_child / step_child / node_entry).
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
                // Only keep readings whose syllable count matches the char
                // count, so per-word key simulation stays well-defined.
                if entry.text.chars().count() != path.len() {
                    continue;
                }
                let slot = best
                    .entry(entry.text.to_string())
                    .or_insert((i16::MIN, Vec::new()));
                if entry.score > slot.0 {
                    *slot = (entry.score, path.clone());
                }
            }
        }
        // Words in the eval sets are at most 6 chars; cap depth to keep the
        // walk bounded even if the lexicon grows longer entries.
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
    let (sentences_path, layout, lexicon_path, show_misses, params, split_mod, split_rem) = parse_args();
    let started = Instant::now();
    let lex = Arc::new(
        StaticLexicon::from_file(&lexicon_path)
            .unwrap_or_else(|e| panic!("cannot load lexicon {lexicon_path}: {e}")),
    );
    let readings = build_word_readings(&lex);
    eprintln!(
        "lexicon: {} entries, {} bigrams, {} words with readings (walk {:.2}s)",
        lex.entry_count(),
        lex.bigram_count(),
        readings.len(),
        started.elapsed().as_secs_f64()
    );

    let raw = std::fs::read_to_string(&sentences_path)
        .unwrap_or_else(|e| panic!("cannot read {sentences_path}: {e}"));
    let map = LayoutMap::new(layout);
    let mut engine = DecoderEngine::new(lex.clone(), layout);
    engine.set_params(params);

    let mut total = 0usize;
    let mut hits = 0usize;
    let mut top5_hits = 0usize;
    let mut untypable = 0usize;
    let mut fallback_words = 0usize;
    let mut misses: Vec<(String, String)> = Vec::new();
    let eval_started = Instant::now();

    let mut line_index = 0usize;
    for line in raw.lines() {
        let line = line.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let keep = line_index % split_mod == split_rem % split_mod;
        line_index += 1;
        if !keep {
            continue;
        }
        let words: Vec<&str> = line.split_whitespace().collect();
        let target: String = words.concat();
        total += 1;

        // Resolve the toneless syllable sequence for this sentence.
        let mut syllables: Vec<u16> = Vec::new();
        let mut typable = true;
        for word in &words {
            if let Some((_, reading)) = readings.get(*word) {
                syllables.extend_from_slice(reading);
            } else {
                fallback_words += 1;
                for ch in word.chars() {
                    let single = ch.to_string();
                    match readings.get(&single) {
                        Some((_, reading)) => syllables.extend_from_slice(reading),
                        None => {
                            typable = false;
                            break;
                        }
                    }
                }
                if !typable {
                    break;
                }
            }
        }
        if !typable {
            untypable += 1;
            if misses.len() < show_misses {
                misses.push((target, "<untypable: character missing from lexicon>".into()));
            }
            continue;
        }

        engine.clear();
        engine.set_left_context("");
        for &sid in &syllables {
            let text = SYLLABLES[sid as usize].text;
            if layout.is_41_key() {
                for ch in text.chars() {
                    let sym = char_to_sym(ch).expect("syllable symbol");
                    assert!(engine.push_exact_symbol(sym), "exact push failed");
                }
            } else {
                for key in map.encode_bopomofo(text) {
                    assert!(engine.push_fuzzy_key(key), "fuzzy push failed");
                }
            }
        }
        let snap = engine.snapshot(1, 36);
        let top1 = snap
            .candidates
            .first()
            .map(|c| c.text.clone())
            .unwrap_or_default();
        if top1 == target {
            hits += 1;
        } else if misses.len() < show_misses {
            misses.push((target.clone(), top1));
        }
        if snap.candidates.iter().take(5).any(|c| c.text == target) {
            top5_hits += 1;
        }
    }

    let layout_name = match layout {
        LayoutId::Daqian11 => "daqian11",
        LayoutId::Nokia10 => "nokia10",
        LayoutId::Orthogonal9 => "orthogonal9",
        LayoutId::Daqian41 => "daqian41",
        LayoutId::HtcTouchPal11 => "htc11",
    };
    println!(
        "eval set={} layout={} top1={}/{}={:.1}% top5={}/{}={:.1}% untypable={} fallback_words={} elapsed={:.2}s",
        sentences_path,
        layout_name,
        hits,
        total,
        100.0 * hits as f64 / total.max(1) as f64,
        top5_hits,
        total,
        100.0 * top5_hits as f64 / total.max(1) as f64,
        untypable,
        fallback_words,
        eval_started.elapsed().as_secs_f64()
    );
    for (target, got) in &misses {
        println!("  miss: target={target} top1={got}");
    }
}
