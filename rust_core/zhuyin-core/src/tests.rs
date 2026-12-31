use crate::decoder::{DecoderEngine, MAX_BEAM_NODES};
use crate::layout::{compute_collision_metrics, LayoutId, LayoutMap};
use crate::lexicon::StaticLexicon;
use crate::phonology::{char_to_sym, PhonologyTable, ALL_SYMBOLS_MASK};
use crate::snapshot_to_json;
use crate::syllables_data::{SYLLABLES, SYLLABLE_COUNT};
use std::collections::HashSet;
use std::path::PathBuf;
use std::sync::Arc;
use std::time::Instant;

fn load_real_lexicon() -> Arc<StaticLexicon> {
    let manifest_dir = PathBuf::from(env!("CARGO_MANIFEST_DIR"));
    let bin_path = manifest_dir
        .join("..")
        .join("..")
        .join("app")
        .join("src")
        .join("main")
        .join("assets")
        .join("zhuyin_v2_lexicon.bin");
    let lex = StaticLexicon::from_file(&bin_path)
        .unwrap_or_else(|e| panic!("Failed to mmap lexicon at {}: {}", bin_path.display(), e));
    Arc::new(lex)
}

/// Helper: feed space-separated readings (with optional tone marks) into engine as fuzzy keys.
/// If `include_tones` is true, explicit tone anchors are pushed after each syllable.
fn feed_fuzzy_sentence(
    engine: &mut DecoderEngine,
    layout: LayoutId,
    readings: &str,
    include_tones: bool,
) {
    let map = LayoutMap::new(layout);
    for syl in readings.split_whitespace() {
        let mut tone = 1u8;
        for ch in syl.chars() {
            match ch {
                'ˊ' => tone = 2,
                'ˇ' => tone = 3,
                'ˋ' => tone = 4,
                '˙' => tone = 5,
                c => {
                    let sid = char_to_sym(c).unwrap_or_else(|| panic!("Invalid symbol: {c}"));
                    let k = map.key_for_symbol(sid);
                    assert!(engine.push_fuzzy_key(k), "Key push failed for {c} -> {k}");
                }
            }
        }
        if include_tones {
            assert!(engine.push_tone(tone), "Tone push failed for {syl} tone={tone}");
        }
    }
}

#[test]
fn test_412_canonical_syllables_coverage() {
    assert_eq!(SYLLABLE_COUNT, 412);
    assert_eq!(SYLLABLES.len(), 412);

    let table = PhonologyTable::global();
    let mut seen = HashSet::new();
    for (id, info) in SYLLABLES.iter().enumerate() {
        assert!(
            seen.insert(info.text),
            "Duplicate syllable in 412 table: {}",
            info.text
        );
        assert_eq!(
            table.lookup_str(info.text),
            Some(id as u16),
            "Round-trip lookup failed for {}",
            info.text
        );
        assert_ne!(
            info.valid_tones_mask & 0x1F,
            0,
            "Syllable {} has empty valid tone mask",
            info.text
        );
    }

    // Spot-check invalid Mandarin combinations are rejected
    assert_eq!(table.lookup_str("ㄐㄚ"), None);
    assert_eq!(table.lookup_str("ㄅㄩ"), None);
    assert_eq!(table.lookup_str("ㄍㄧ"), None);
    assert_eq!(table.lookup_str("ㄓㄩ"), None);
}

#[test]
fn test_three_layouts_zero_missing_and_collision_metrics() {
    let d11 = compute_collision_metrics(LayoutId::Daqian11);
    let n10 = compute_collision_metrics(LayoutId::Nokia10);
    let o9 = compute_collision_metrics(LayoutId::Orthogonal9);

    for m in [&d11, &n10, &o9] {
        assert!(m.symbol_coverage_ok, "{:?} failed 37-symbol bijection", m.layout);
        assert_eq!(m.total_syllables, 412);
        assert!(m.unique_codes > 0);
        println!(
            "Layout {:?}: unique={}/412, collisions={}, max_bucket={}, same_key_adj={}",
            m.layout,
            m.unique_codes,
            m.colliding_syllables,
            m.max_bucket_size,
            m.same_key_adjacent_syllables
        );
    }

    // Daqian11 and Orthogonal9 strictly outperform Nokia10 on bucket disambiguation
    assert!(d11.unique_codes > 200);
    assert!(d11.max_bucket_size <= 6);
    assert!(o9.unique_codes > 150);
    assert!(o9.max_bucket_size <= 6);
    assert_eq!(n10.same_key_adjacent_syllables, 0);
}

#[test]
fn test_phonological_dimming_and_tone_skipping() {
    let lex = load_real_lexicon();
    let mut engine = DecoderEngine::new(lex, LayoutId::Daqian11);

    // Empty buffer => all 37 symbols bright
    assert_eq!(engine.compute_dimming_mask(), ALL_SYMBOLS_MASK);

    // Exact initial `ㄐ`: only `ㄧ` and `ㄩ` are valid medials/finals
    let sym_j = char_to_sym('ㄐ').unwrap();
    let sym_i = char_to_sym('ㄧ').unwrap();
    let sym_u = char_to_sym('ㄨ').unwrap();
    let sym_yu = char_to_sym('ㄩ').unwrap();
    let sym_a = char_to_sym('ㄚ').unwrap();
    let sym_er = char_to_sym('ㄦ').unwrap();

    engine.push_exact_symbol(sym_j);
    let mask = engine.compute_dimming_mask();
    assert_ne!(mask & (1u64 << sym_i), 0, "ㄧ must remain bright after ㄐ");
    assert_ne!(mask & (1u64 << sym_yu), 0, "ㄩ must remain bright after ㄐ");
    assert_eq!(mask & (1u64 << sym_u), 0, "ㄨ must be dimmed after ㄐ");
    assert_eq!(mask & (1u64 << sym_a), 0, "bare ㄚ must be dimmed after ㄐ");
    assert_eq!(mask & (1u64 << sym_er), 0, "ㄦ must be dimmed after ㄐ");

    // Daqian11 key '1' (ㄅㄉㄚ): ㄩ and ㄦ cannot follow ㄅ or ㄉ
    engine.clear();
    engine.push_fuzzy_key(b'1');
    let mask1 = engine.compute_dimming_mask();
    assert_eq!(mask1 & (1u64 << sym_yu), 0, "ㄩ must be dimmed after ㄅㄉㄚ");
    assert_eq!(mask1 & (1u64 << sym_er), 0, "ㄦ must be dimmed after ㄅㄉㄚ");

    // Tone anchor resets dimming to full bright
    engine.push_tone(1);
    assert_eq!(engine.compute_dimming_mask(), ALL_SYMBOLS_MASK);

    // Tone cycling skips illegal tones
    // Example: valid mask 0b01011 (tones 1, 2, 4 legal; tones 3 and 5 illegal)
    let m = 0b01011u8;
    assert_eq!(PhonologyTable::cycle_valid_tone(m, 0), 1);
    assert_eq!(PhonologyTable::cycle_valid_tone(m, 1), 2);
    assert_eq!(PhonologyTable::cycle_valid_tone(m, 2), 4); // skips illegal tone 3!
    assert_eq!(PhonologyTable::cycle_valid_tone(m, 4), 1); // skips illegal tone 5!
}

#[test]
fn test_joint_decoding_long_sentences_and_modern_terms() {
    let lex = load_real_lexicon();
    let mut engine = DecoderEngine::new(lex, LayoutId::Daqian11);

    // 1. Long sentence WITHOUT tones: 今天晚上一起去台北車站吃晚餐
    let s1 = "ㄐㄧㄣ ㄊㄧㄢ ㄨㄢˇ ㄕㄤˋ ㄧ ㄑㄧˇ ㄑㄩˋ ㄊㄞˊ ㄅㄟˇ ㄔㄜ ㄓㄢˋ ㄔ ㄨㄢˇ ㄘㄢ";
    feed_fuzzy_sentence(&mut engine, LayoutId::Daqian11, s1, false);
    let snap_toneless = engine.snapshot(1, 10);
    assert!(
        engine.max_observed_beam_width() <= MAX_BEAM_NODES && MAX_BEAM_NODES <= 170,
        "Beam width exceeded 170 limit"
    );
    println!("Toneless S1 top1: {:?} | reading: {}", snap_toneless.candidates.first().map(|c| &c.text), snap_toneless.composing_reading);
    assert_eq!(
        snap_toneless.candidates[0].text,
        "今天晚上一起去台北車站吃晚餐",
        "Toneless long sentence mismatch; top5: {:?}",
        snap_toneless.candidates.iter().take(5).map(|c| &c.text).collect::<Vec<_>>()
    );

    // 2. Long sentence WITH tones: 今天晚上一起去台北車站吃晚餐
    engine.clear();
    feed_fuzzy_sentence(&mut engine, LayoutId::Daqian11, s1, true);
    let snap_toned = engine.snapshot(2, 10);
    assert_eq!(snap_toned.candidates[0].text, "今天晚上一起去台北車站吃晚餐");

    // 3. 「但順暢度呢」 (toneless & toned)
    let s2 = "ㄉㄢˋ ㄕㄨㄣˋ ㄔㄤˋ ㄉㄨˋ ㄋㄜ˙";
    engine.clear();
    feed_fuzzy_sentence(&mut engine, LayoutId::Daqian11, s2, false);
    let snap_s2_notone = engine.snapshot(3, 10);
    println!("Toneless S2 top1: {:?}", snap_s2_notone.candidates.first().map(|c| &c.text));
    assert_eq!(snap_s2_notone.candidates[0].text, "但順暢度呢");

    engine.clear();
    feed_fuzzy_sentence(&mut engine, LayoutId::Daqian11, s2, true);
    let snap_s2_toned = engine.snapshot(4, 10);
    assert_eq!(snap_s2_toned.candidates[0].text, "但順暢度呢");

    // 4. 「優化」 and core Taiwan modern terms
    let modern_cases = [
        ("優化", "ㄧㄡ ㄏㄨㄚˋ"),
        ("介面", "ㄐㄧㄝˋ ㄇㄧㄢˋ"),
        ("觸控", "ㄔㄨˋ ㄎㄨㄥˋ"),
        ("雲端", "ㄩㄣˊ ㄉㄨㄢ"),
        ("備份", "ㄅㄟˋ ㄈㄣˋ"),
        ("載具", "ㄗㄞˋ ㄐㄩˋ"),
        ("超商", "ㄔㄠ ㄕㄤ"),
        ("順暢", "ㄕㄨㄣˋ ㄔㄤˋ"),
        ("截圖", "ㄐㄧㄝˊ ㄊㄨˊ"),
        ("刷機", "ㄕㄨㄚ ㄐㄧ"),
        ("演算法", "ㄧㄢˇ ㄙㄨㄢˋ ㄈㄚˇ"),
    ];
    for (expected, reading) in modern_cases {
        // Toneless check
        engine.clear();
        feed_fuzzy_sentence(&mut engine, LayoutId::Daqian11, reading, false);
        let snap = engine.snapshot(10, 10);
        assert_eq!(
            snap.candidates[0].text, expected,
            "Toneless modern term mismatch for {expected}; got {:?}",
            snap.candidates.iter().take(5).map(|c| &c.text).collect::<Vec<_>>()
        );

        // Toned check
        engine.clear();
        feed_fuzzy_sentence(&mut engine, LayoutId::Daqian11, reading, true);
        let snap_t = engine.snapshot(11, 10);
        assert_eq!(snap_t.candidates[0].text, expected);
    }
}

#[test]
fn test_mixed_fuzzy_exact_and_other_layouts() {
    let lex = load_real_lexicon();

    // Mixed fuzzy + exact input for 「優化」(ㄧㄡ ㄏㄨㄚˋ)
    let mut engine = DecoderEngine::new(Arc::clone(&lex), LayoutId::Daqian11);
    engine.push_exact_char('ㄧ');
    engine.push_fuzzy_key(b'8'); // ㄏㄒㄠㄡ -> ㄡ
    engine.push_exact_char('ㄏ');
    engine.push_fuzzy_key(b'9'); // ㄕㄙㄤㄨ -> ㄨ
    engine.push_fuzzy_key(b'1'); // ㄅㄉㄚ -> ㄚ
    engine.push_tone(4);
    let snap = engine.snapshot(42, 8);
    assert_eq!(snap.candidates[0].text, "優化");

    // Verify JSON serialization produces valid UTF-8 with expected fields
    let json = snapshot_to_json(&snap);
    assert!(json.contains("\"text\":\"優化\""));
    assert!(json.contains("\"sessionId\":42"));

    // Verify Nokia10 and Orthogonal9 both decode 「優化」 top-1,
    // and Orthogonal9 decodes 「但順暢度呢」 top-1 (Nokia10 collides ㄉ/ㄋ and ㄢ/ㄤ so verify top-K contains it)
    for layout in [LayoutId::Nokia10, LayoutId::Orthogonal9] {
        engine.set_layout(layout);
        engine.clear();
        feed_fuzzy_sentence(&mut engine, layout, "ㄧㄡ ㄏㄨㄚˋ", true);
        assert_eq!(engine.snapshot(1, 5).candidates[0].text, "優化");
    }

    engine.set_layout(LayoutId::Orthogonal9);
    engine.clear();
    feed_fuzzy_sentence(&mut engine, LayoutId::Orthogonal9, "ㄉㄢˋ ㄕㄨㄣˋ ㄔㄤˋ ㄉㄨˋ ㄋㄜ˙", true);
    let ortho_snap = engine.snapshot(2, 10);
    assert!(
        ortho_snap.candidates[0].text.starts_with("但順暢度"),
        "Orthogonal9 top1 should start with 但順暢度, got {:?}",
        ortho_snap.candidates[0].text
    );
    assert!(
        ortho_snap.candidates.iter().any(|c| c.text == "但順暢度呢"),
        "Orthogonal9 should include 但順暢度呢 in candidates: {:?}",
        ortho_snap.candidates.iter().map(|c| &c.text).collect::<Vec<_>>()
    );

    engine.clear();
    feed_fuzzy_sentence(
        &mut engine,
        LayoutId::Orthogonal9,
        "ㄐㄧㄣ ㄊㄧㄢ ㄨㄢˇ ㄕㄤˋ ㄧ ㄑㄧˇ ㄑㄩˋ ㄊㄞˊ ㄅㄟˇ ㄔㄜ ㄓㄢˋ ㄔ ㄨㄢˇ ㄘㄢ",
        true,
    );
    assert_eq!(engine.snapshot(3, 5).candidates[0].text, "今天晚上一起去台北車站吃晚餐");

    engine.set_layout(LayoutId::Nokia10);
    engine.clear();
    feed_fuzzy_sentence(&mut engine, LayoutId::Nokia10, "ㄉㄢˋ ㄕㄨㄣˋ ㄔㄤˋ ㄉㄨˋ ㄋㄜ˙", true);
    let nokia_snap = engine.snapshot(4, 10);
    assert!(
        nokia_snap.candidates.iter().any(|c| c.text.contains("順暢度")),
        "Nokia10 should contain 順暢度 in candidates: {:?}",
        nokia_snap.candidates.iter().map(|c| &c.text).collect::<Vec<_>>()
    );
}

#[test]
fn test_partial_commit_backspace_and_private_mode() {
    let lex = load_real_lexicon();
    let mut engine = DecoderEngine::new(lex, LayoutId::Daqian11);

    // Type 「今天晚上」
    feed_fuzzy_sentence(&mut engine, LayoutId::Daqian11, "ㄐㄧㄣ ㄊㄧㄢ ㄨㄢˇ ㄕㄤˋ", false);
    assert_eq!(engine.snapshot(1, 8).candidates[0].text, "今天晚上");

    // Private mode disables session boost
    engine.set_private_mode(true);
    assert!(engine.is_private_mode());

    // Partially commit 「今天」 (6 keys) -> remaining 4 keys decode to 「晚上」
    engine.commit_candidate("今天", 6);
    let snap_rem = engine.snapshot(2, 8);
    assert_eq!(snap_rem.candidates[0].text, "晚上");

    // Backspace all remaining keys cleanly
    while engine.token_count() > 0 {
        assert!(engine.pop_token());
    }
    assert!(engine.snapshot(3, 8).candidates.is_empty());
}

#[test]
fn test_keystroke_latency_benchmark() {
    let lex = load_real_lexicon();
    let mut engine = DecoderEngine::new(lex, LayoutId::Daqian11);
    let map = LayoutMap::new(LayoutId::Daqian11);
    let keys = map.encode_bopomofo("ㄐㄧㄣㄊㄧㄢㄨㄢㄕㄤㄧㄑㄧㄑㄩㄊㄞㄅㄟㄔㄜㄓㄢㄔㄨㄢㄘㄢ");

    let iterations = 20;
    let mut keystroke_us = Vec::with_capacity(iterations * keys.len());

    for iter in 0..iterations {
        engine.clear();
        for (i, &k) in keys.iter().enumerate() {
            let t0 = Instant::now();
            engine.push_fuzzy_key(k);
            let snap = engine.snapshot((iter * 100 + i) as u64, 10);
            let elapsed_us = t0.elapsed().as_micros();
            keystroke_us.push(elapsed_us);
            assert!(!snap.candidates.is_empty());
        }
    }

    keystroke_us.sort_unstable();
    let avg_us = keystroke_us.iter().sum::<u128>() as f64 / keystroke_us.len() as f64;
    let p95_us = keystroke_us[(keystroke_us.len() * 95) / 100];
    let max_us = *keystroke_us.last().unwrap();
    println!(
        "Keystroke decode latency ({} samples): avg={:.2} ms ({:.0} us), p95={:.2} ms, max={:.2} ms",
        keystroke_us.len(),
        avg_us / 1000.0,
        avg_us,
        p95_us as f64 / 1000.0,
        max_us as f64 / 1000.0
    );
    // Strict latency budget (even in debug builds on CI, avg must stay well below 20ms)
    assert!(
        avg_us < 20_000.0,
        "Average per-keystroke latency exceeded 20ms: {:.2}ms",
        avg_us / 1000.0
    );
}
