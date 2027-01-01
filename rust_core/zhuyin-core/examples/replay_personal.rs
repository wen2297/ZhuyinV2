//! Personal-learning replay simulation (desktop measurement only, not in APK).
//!
//! Public eval sets cannot measure personalization (no personal learning in
//! the protocol), so this simulates the user's actual loop instead: type a
//! sentence word by word, commit the correct word each time (as a user
//! selecting it would), repeat the same sentences for several rounds, and
//! measure per-word top-1 hit rate per round. Round 0 is the cold start.
//!
//! Two engines run the identical replay for ablation:
//!   - personal_bigram_scale = 0    (personal unigram learning only)
//!   - personal_bigram_scale = 1000 (unigram + personal prev->next bigram)
//! The gap between them is the personal-bigram effect on repeated phrasing.
//! This is a simulation on hand-written genre sentences, NOT a claim about
//! real-world accuracy; report it as replay numbers only.
//!
//! Usage:
//!   cargo run --release --example replay_personal -- \
//!     --sentences eval/genre_chat.txt --rounds 5

use std::collections::HashMap;
use std::sync::Arc;

use zhuyin_core::layout::{LayoutId, LayoutMap};
use zhuyin_core::lexicon::StaticLexicon;
use zhuyin_core::syllables_data::{SYLLABLES, SYLLABLE_COUNT};
use zhuyin_core::{DecoderEngine, DecoderParams};

fn build_word_readings(lex: &StaticLexicon) -> HashMap<String, Vec<u16>> {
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
                let slot = best
                    .entry(entry.text.to_string())
                    .or_insert((i16::MIN, Vec::new()));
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
    best.into_iter().map(|(k, (_, v))| (k, v)).collect()
}

fn replay(
    lex: &Arc<StaticLexicon>,
    sentences: &[Vec<String>],
    readings: &HashMap<String, Vec<u16>>,
    rounds: usize,
    personal_bigram_scale: i32,
) -> Vec<(usize, usize)> {
    let layout = LayoutId::Daqian11;
    let map = LayoutMap::new(layout);
    let mut engine = DecoderEngine::new(lex.clone(), layout);
    let mut params = DecoderParams::default();
    params.personal_bigram_scale_permille = personal_bigram_scale;
    engine.set_params(params);

    let mut per_round = Vec::new();
    for _round in 0..rounds {
        let (mut hits, mut total) = (0usize, 0usize);
        for words in sentences {
            // New sentence: external left-context refresh breaks the chain,
            // exactly like starting a fresh message in the editor.
            engine.clear();
            engine.set_left_context("");
            let mut committed = String::new();
            for word in words {
                let Some(reading) = readings.get(word) else {
                    // Untypable as one word; commit it directly (user picked
                    // it char by char) so the chain still learns.
                    engine.commit_candidate(word, 0);
                    committed.push_str(word);
                    engine.set_left_context(&committed);
                    continue;
                };
                engine.clear();
                for &sid in reading {
                    for key in map.encode_bopomofo(SYLLABLES[sid as usize].text) {
                        assert!(engine.push_fuzzy_key(key));
                    }
                }
                let snap = engine.snapshot(1, 36);
                total += 1;
                if snap.candidates.first().map(|c| c.text.as_str()) == Some(word.as_str()) {
                    hits += 1;
                }
                // User selects the correct word; then Kotlin refreshes the
                // left context from the editor (chain must survive this).
                let consumed = engine.token_count();
                engine.commit_candidate(word, consumed);
                committed.push_str(word);
                engine.set_left_context(&committed);
            }
        }
        per_round.push((hits, total));
    }
    per_round
}

fn main() {
    let mut sentences_path = "eval/genre_chat.txt".to_string();
    let mut rounds = 5usize;
    let args: Vec<String> = std::env::args().skip(1).collect();
    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--sentences" => {
                i += 1;
                sentences_path = args.get(i).cloned().unwrap_or_default();
            }
            "--rounds" => {
                i += 1;
                rounds = args.get(i).and_then(|s| s.parse().ok()).unwrap_or(5);
            }
            other => {
                eprintln!("unknown argument: {other}");
                std::process::exit(2);
            }
        }
        i += 1;
    }
    let lex = Arc::new(
        StaticLexicon::from_file("app/src/main/assets/zhuyin_v2_lexicon.bin")
            .expect("load lexicon bin"),
    );
    let readings = build_word_readings(&lex);
    let raw = std::fs::read_to_string(&sentences_path).expect("read sentences");
    let sentences: Vec<Vec<String>> = raw
        .lines()
        .map(|l| l.trim())
        .filter(|l| !l.is_empty() && !l.starts_with('#'))
        .map(|l| l.split_whitespace().map(|w| w.to_string()).collect())
        .collect();
    println!(
        "replay set={} sentences={} layout=daqian11 word-by-word commit, toneless",
        sentences_path,
        sentences.len()
    );
    for (label, scale) in [
        ("unigram-only   ", 0),
        ("unigram+bigram ", 1000),
    ] {
        let per_round = replay(&lex, &sentences, &readings, rounds, scale);
        let parts: Vec<String> = per_round
            .iter()
            .enumerate()
            .map(|(r, (h, t))| format!("r{r} {h}/{t}={:.1}%", 100.0 * *h as f64 / *t as f64))
            .collect();
        println!("{label} {}", parts.join("  "));
    }
}
