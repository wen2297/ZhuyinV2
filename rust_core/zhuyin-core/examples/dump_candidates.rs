//! Dump top candidates with scores for one toneless syllable sequence.
//! Usage: cargo run --release --example dump_candidates -- \
//!   --lexicon app/src/main/assets/zhuyin_v2_lexicon.bin \
//!   --layout daqian11 --syllables "ㄨㄛ ㄒㄧㄤ ㄑㄩ ㄕ ㄔㄤ" [--boundary N ...]
//! Desktop measurement tool only; not part of the APK.

use std::sync::Arc;
use zhuyin_core::layout::{LayoutId, LayoutMap};
use zhuyin_core::lexicon::StaticLexicon;
use zhuyin_core::phonology::char_to_sym;
use zhuyin_core::{DecoderEngine, DecoderParams};

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let mut lexicon = "app/src/main/assets/zhuyin_v2_lexicon.bin".to_string();
    let mut layout = LayoutId::Daqian11;
    let mut syllables = String::new();
    let mut params = DecoderParams::default();
    let mut i = 0;
    while i < args.len() {
        let val = args.get(i + 1).cloned().unwrap_or_default();
        match args[i].as_str() {
            "--lexicon" => lexicon = val,
            "--syllables" => syllables = val,
            "--layout" => {
                layout = match val.as_str() {
                    "daqian41" => LayoutId::Daqian41,
                    "nokia10" => LayoutId::Nokia10,
                    "orthogonal9" => LayoutId::Orthogonal9,
                    "htc11" => LayoutId::HtcTouchPal11,
                    _ => LayoutId::Daqian11,
                }
            }
            "--boundary" => params.word_boundary_penalty = val.parse().unwrap_or(params.word_boundary_penalty),
            "--length-comp" => {
                params.phrase_length_compensation_per_syl =
                    val.parse().unwrap_or(params.phrase_length_compensation_per_syl)
            }
            "--trusted" => params.trusted_dict_hit_bonus = val.parse().unwrap_or(params.trusted_dict_hit_bonus),
            "--bigram-scale" => params.bigram_scale_permille = val.parse().unwrap_or(params.bigram_scale_permille),
            other => eprintln!("unknown argument: {other}"),
        }
        i += 2;
    }
    let lex = Arc::new(StaticLexicon::from_file(&lexicon).expect("load lexicon"));
    println!("bigrams={} params={params:?}", lex.bigram_count());
    let map = LayoutMap::new(layout);
    let mut engine = DecoderEngine::new(lex, layout);
    engine.set_params(params);
    for syl in syllables.split_whitespace() {
        if layout.is_41_key() {
            for ch in syl.chars() {
                engine.push_exact_symbol(char_to_sym(ch).expect("symbol"));
            }
        } else {
            for key in map.encode_bopomofo(syl) {
                engine.push_fuzzy_key(key);
            }
        }
    }
    let snap = engine.snapshot(1, 36);
    for (idx, c) in snap.candidates.iter().take(12).enumerate() {
        println!("#{} {} score={} consumed={} reading={}", idx + 1, c.text, c.score, c.consumed_tokens, c.reading);
    }
    println!("segments: {:?}", snap.segments.iter().map(|s| s.text.as_str()).collect::<Vec<_>>());
}
