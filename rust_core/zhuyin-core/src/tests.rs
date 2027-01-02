use crate::decoder::{DecoderEngine, SpatialChoice, SpatialKeyChoice, MAX_BEAM_NODES};
use crate::layout::{compute_collision_metrics, LayoutId, LayoutMap};
use crate::lexicon::StaticLexicon;
use crate::personal_lexicon::{is_ambiguous_ending_word, PersonalLexicon};
use crate::phonology::{char_to_sym, PhonologyTable, ALL_SYMBOLS_MASK};
use crate::{snapshot_to_binary, snapshot_to_json, SNAPSHOT_BINARY_MAGIC};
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

fn feed_fuzzy_with_anchors(
    engine: &mut DecoderEngine,
    layout: LayoutId,
    readings: &str,
    all_tones: bool,
    anchor_indices: &[usize],
) {
    let map = LayoutMap::new(layout);
    for (syl_idx, syl) in readings.split_whitespace().enumerate() {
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
        if all_tones || anchor_indices.contains(&syl_idx) {
            assert!(
                engine.push_tone(tone),
                "Tone push failed for {syl} tone={tone}"
            );
        }
    }
}

fn feed_exact_41key(engine: &mut DecoderEngine, raw_bopomofo: &str) {
    for ch in raw_bopomofo.chars() {
        if ch.is_whitespace() {
            continue;
        }
        match ch {
            '1' => assert!(engine.push_tone(1)),
            'ˊ' => assert!(engine.push_tone(2)),
            'ˇ' => assert!(engine.push_tone(3)),
            'ˋ' => assert!(engine.push_tone(4)),
            '˙' => assert!(engine.push_tone(5)),
            c => assert!(engine.push_exact_char(c), "Exact push failed for {c}"),
        }
    }
}

#[test]
fn test_lexicon_v2_scaled_collision_bigrams() {
    let lex = load_real_lexicon();
    assert_eq!(lex.version(), 2);
    assert!(
        lex.bigram_count() >= 80_000,
        "Expected >= 80,000 collision-filtered bigrams, got {}",
        lex.bigram_count()
    );
    println!(
        "Lexicon v2: {:.2} MiB, {} entries, {} collision bigrams",
        lex.byte_len() as f64 / 1024.0 / 1024.0,
        lex.entry_count(),
        lex.bigram_count()
    );
    assert!(lex.bigram_bonus("再", "說") > 0);
    assert!(lex.bigram_bonus("在", "家") > 0);
    assert!(lex.bigram_bonus("跑", "得") > 0);
    assert!(lex.bigram_bonus("慢慢", "地") > 0);
    assert!(lex.bigram_bonus("做", "決定") > 0);
    assert!(lex.bigram_bonus("寫", "作業") > 0);
    assert!(lex.bigram_bonus("已經", "完成") > 0);
    assert!(lex.bigram_bonus("再", "家") < 0);
}

#[test]
fn test_412_canonical_syllables_coverage() {
    assert_eq!(SYLLABLE_COUNT, 412);
    assert_eq!(SYLLABLES.len(), 412);

    let table = PhonologyTable::global();
    let mut seen = HashSet::new();
    for (id, info) in SYLLABLES.iter().enumerate() {
        assert!(seen.insert(info.text), "Duplicate syllable: {}", info.text);
        assert_eq!(table.lookup_str(info.text), Some(id as u16));
        assert_ne!(info.valid_tones_mask & 0x1F, 0);
    }
    assert_eq!(table.lookup_str("ㄐㄚ"), None);
    assert_eq!(table.lookup_str("ㄅㄩ"), None);
    assert_eq!(table.lookup_str("ㄍㄧ"), None);
}

#[test]
fn test_three_layouts_zero_missing_and_collision_metrics() {
    let d11 = compute_collision_metrics(LayoutId::Daqian11);
    let n10 = compute_collision_metrics(LayoutId::Nokia10);
    let o9 = compute_collision_metrics(LayoutId::Orthogonal9);
    let htc = compute_collision_metrics(LayoutId::HtcTouchPal11);

    for m in [&d11, &n10, &o9, &htc] {
        assert!(m.symbol_coverage_ok);
        assert_eq!(m.total_syllables, 412);
    }
    assert!(d11.unique_codes > 200);
    assert!(d11.max_bucket_size <= 6);
    assert!(o9.unique_codes > 150);
    assert!(o9.max_bucket_size <= 6);
    assert_eq!(n10.same_key_adjacent_syllables, 0);
    // HTC/TouchPal 11-group grouping is identical to Daqian11 (v1-verified).
    assert_eq!(htc.unique_codes, d11.unique_codes);
    assert_eq!(htc.max_bucket_size, d11.max_bucket_size);
    assert_eq!(LayoutId::from_u8(4), LayoutId::HtcTouchPal11);
}

#[test]
fn test_phonological_dimming_and_tone_skipping() {
    let lex = load_real_lexicon();
    let mut engine = DecoderEngine::new(lex, LayoutId::Daqian11);

    assert_eq!(engine.compute_dimming_mask(), ALL_SYMBOLS_MASK);

    let sym_j = char_to_sym('ㄐ').unwrap();
    let sym_i = char_to_sym('ㄧ').unwrap();
    let sym_u = char_to_sym('ㄨ').unwrap();
    let sym_yu = char_to_sym('ㄩ').unwrap();
    let sym_er = char_to_sym('ㄦ').unwrap();

    engine.push_exact_symbol(sym_j);
    let mask = engine.compute_dimming_mask();
    assert_ne!(mask & (1u64 << sym_i), 0);
    assert_ne!(mask & (1u64 << sym_yu), 0);
    assert_eq!(mask & (1u64 << sym_u), 0);
    assert_eq!(mask & (1u64 << sym_er), 0);

    let m = 0b01011u8;
    assert_eq!(PhonologyTable::cycle_valid_tone(m, 0), 1);
    assert_eq!(PhonologyTable::cycle_valid_tone(m, 1), 2);
    assert_eq!(PhonologyTable::cycle_valid_tone(m, 2), 4);
    assert_eq!(PhonologyTable::cycle_valid_tone(m, 4), 1);
}

/// Phase 2.5 Nine-Grid Golden Regression Suite (46 cases)
#[test]
fn test_taiwan_colloquial_golden_regression_46_cases() {
    let lex = load_real_lexicon();
    let mut engine = DecoderEngine::new(lex, LayoutId::Daqian11);

    let short_modern_cases: [(&str, &str); 20] = [
        ("優化", "ㄧㄡ ㄏㄨㄚˋ"),
        ("介面", "ㄐㄧㄝˋ ㄇㄧㄢˋ"),
        ("觸控", "ㄔㄨˋ ㄎㄨㄥˋ"),
        ("雲端", "ㄩㄣˊ ㄉㄨㄢ"),
        ("備份", "ㄅㄟˋ ㄈㄣˋ"),
        ("載具", "ㄗㄞˋ ㄐㄩˋ"),
        ("超商", "ㄔㄠ ㄕㄤ"),
        ("順暢", "ㄕㄨㄣˋ ㄔㄤˋ"),
        ("順暢度", "ㄕㄨㄣˋ ㄔㄤˋ ㄉㄨˋ"),
        ("截圖", "ㄐㄧㄝˊ ㄊㄨˊ"),
        ("刷機", "ㄕㄨㄚ ㄐㄧ"),
        ("演算法", "ㄧㄢˇ ㄙㄨㄢˋ ㄈㄚˇ"),
        ("高鐵", "ㄍㄠ ㄊㄧㄝˇ"),
        ("捷運", "ㄐㄧㄝˊ ㄩㄣˋ"),
        ("便當", "ㄅㄧㄢˋ ㄉㄤ"),
        ("外送", "ㄨㄞˋ ㄙㄨㄥˋ"),
        ("藍牙", "ㄌㄢˊ ㄧㄚˊ"),
        ("快充", "ㄎㄨㄞˋ ㄔㄨㄥ"),
        ("螢幕", "ㄧㄥˊ ㄇㄨˋ"),
        ("珍奶", "ㄓㄣ ㄋㄞˇ"),
    ];

    let long_sentence_cases: [(&str, &str, &[usize]); 10] = [
        (
            "今天晚上一起去台北車站吃晚餐",
            "ㄐㄧㄣ ㄊㄧㄢ ㄨㄢˇ ㄕㄤˋ ㄧ ㄑㄧˇ ㄑㄩˋ ㄊㄞˊ ㄅㄟˇ ㄔㄜ ㄓㄢˋ ㄔ ㄨㄢˇ ㄘㄢ",
            &[],
        ),
        ("但順暢度呢", "ㄉㄢˋ ㄕㄨㄣˋ ㄔㄤˋ ㄉㄨˋ ㄋㄜ˙", &[]),
        (
            "明天下午一起去超商買咖啡",
            "ㄇㄧㄥˊ ㄊㄧㄢ ㄒㄧㄚˋ ㄨˇ ㄧ ㄑㄧˇ ㄑㄩˋ ㄔㄠ ㄕㄤ ㄇㄞˇ ㄎㄚ ㄈㄟ",
            &[9],
        ),
        (
            "手機螢幕截圖備份到雲端",
            "ㄕㄡˇ ㄐㄧ ㄧㄥˊ ㄇㄨˋ ㄐㄧㄝˊ ㄊㄨˊ ㄅㄟˋ ㄈㄣˋ ㄉㄠˋ ㄩㄣˊ ㄉㄨㄢ",
            &[8],
        ),
        (
            "這個介面優化後觸控很順暢",
            "ㄓㄜˋ ㄍㄜ˙ ㄐㄧㄝˋ ㄇㄧㄢˋ ㄧㄡ ㄏㄨㄚˋ ㄏㄡˋ ㄔㄨˋ ㄎㄨㄥˋ ㄏㄣˇ ㄕㄨㄣˋ ㄔㄤˋ",
            &[6, 9],
        ),
        (
            "下班去搭捷運轉高鐵回家",
            "ㄒㄧㄚˋ ㄅㄢ ㄑㄩˋ ㄉㄚ ㄐㄧㄝˊ ㄩㄣˋ ㄓㄨㄢˇ ㄍㄠ ㄊㄧㄝˇ ㄏㄨㄟˊ ㄐㄧㄚ",
            &[3, 6],
        ),
        (
            "刷機前記得先備份資料",
            "ㄕㄨㄚ ㄐㄧ ㄑㄧㄢˊ ㄐㄧˋ ㄉㄜ˙ ㄒㄧㄢ ㄅㄟˋ ㄈㄣˋ ㄗ ㄌㄧㄠˋ",
            &[2, 5],
        ),
        (
            "系統更新完重新開機",
            "ㄒㄧˋ ㄊㄨㄥˇ ㄍㄥ ㄒㄧㄣ ㄨㄢˊ ㄔㄨㄥˊ ㄒㄧㄣ ㄎㄞ ㄐㄧ",
            &[4],
        ),
        (
            "超商買便當記得刷載具",
            "ㄔㄠ ㄕㄤ ㄇㄞˇ ㄅㄧㄢˋ ㄉㄤ ㄐㄧˋ ㄉㄜ˙ ㄕㄨㄚ ㄗㄞˋ ㄐㄩˋ",
            &[2, 7],
        ),
        (
            "九宮格注音輸入法很好用",
            "ㄐㄧㄡˇ ㄍㄨㄥ ㄍㄜˊ ㄓㄨˋ ㄧㄣ ㄕㄨ ㄖㄨˋ ㄈㄚˇ ㄏㄣˇ ㄏㄠˇ ㄩㄥˋ",
            &[8],
        ),
    ];

    let bigram_homophone_cases: [(&str, &str, &[usize]); 12] = [
        ("明天再說", "ㄇㄧㄥˊ ㄊㄧㄢ ㄗㄞˋ ㄕㄨㄛ", &[2]),
        ("回家再看", "ㄏㄨㄟˊ ㄐㄧㄚ ㄗㄞˋ ㄎㄢˋ", &[2]),
        ("在家休息", "ㄗㄞˋ ㄐㄧㄚ ㄒㄧㄡ ㄒㄧˊ", &[0]),
        ("在台灣工作", "ㄗㄞˋ ㄊㄞˊ ㄨㄢ ㄍㄨㄥ ㄗㄨㄛˋ", &[0]),
        ("跑得很快", "ㄆㄠˇ ㄉㄜ˙ ㄏㄣˇ ㄎㄨㄞˋ", &[0, 1]),
        ("我的手機", "ㄨㄛˇ ㄉㄜ˙ ㄕㄡˇ ㄐㄧ", &[1]),
        ("慢慢地走", "ㄇㄢˋ ㄇㄢˋ ㄉㄜ˙ ㄗㄡˇ", &[2, 3]),
        ("做決定", "ㄗㄨㄛˋ ㄐㄩㄝˊ ㄉㄧㄥˋ", &[0]),
        ("寫作業", "ㄒㄧㄝˇ ㄗㄨㄛˋ ㄧㄝˋ", &[0]),
        ("已經完成", "ㄧˇ ㄐㄧㄥ ㄨㄢˊ ㄔㄥˊ", &[0]),
        ("以前見過", "ㄧˇ ㄑㄧㄢˊ ㄐㄧㄢˋ ㄍㄨㄛˋ", &[0]),
        ("應該可以", "ㄧㄥ ㄍㄞ ㄎㄜˇ ㄧˇ", &[]),
    ];

    let bu_sandhi_cases: [(&str, &str, &str); 4] = [
        ("不要", "ㄅㄨˊ ㄧㄠˋ", "ㄅㄨˋ ㄧㄠˋ"),
        ("不錯", "ㄅㄨˊ ㄘㄨㄛˋ", "ㄅㄨˋ ㄘㄨㄛˋ"),
        ("不是", "ㄅㄨˊ ㄕˋ", "ㄅㄨˋ ㄕˋ"),
        ("不會", "ㄅㄨˊ ㄏㄨㄟˋ", "ㄅㄨˋ ㄏㄨㄟˋ"),
    ];

    let mut total = 0usize;
    let mut passed = 0usize;
    let mut failures: Vec<String> = Vec::new();

    for (expected, reading) in short_modern_cases {
        total += 1;
        engine.clear();
        feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, reading, false, &[]);
        let snap = engine.snapshot(total as u64, 12);
        let got = snap.candidates.first().map(|c| c.text.as_str()).unwrap_or("");
        if got == expected {
            passed += 1;
        } else {
            failures.push(format!(
                "[Short] expected={expected}, got={got}, top5={:?}",
                snap.candidates.iter().take(5).map(|c| &c.text).collect::<Vec<_>>()
            ));
        }
    }

    for (expected, reading, anchors) in long_sentence_cases {
        total += 1;
        engine.clear();
        feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, reading, false, anchors);
        let snap = engine.snapshot(total as u64, 12);
        assert!(engine.max_observed_beam_width() <= MAX_BEAM_NODES && MAX_BEAM_NODES <= 170);
        let got = snap.candidates.first().map(|c| c.text.as_str()).unwrap_or("");
        if got == expected {
            passed += 1;
        } else {
            failures.push(format!(
                "[Long] expected={expected}, got={got}, top5={:?}",
                snap.candidates.iter().take(5).map(|c| &c.text).collect::<Vec<_>>()
            ));
        }
    }

    for (expected, reading, anchors) in bigram_homophone_cases {
        total += 1;
        engine.clear();
        feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, reading, false, anchors);
        let snap = engine.snapshot(total as u64, 12);
        let got = snap.candidates.first().map(|c| c.text.as_str()).unwrap_or("");
        if got == expected {
            passed += 1;
        } else {
            failures.push(format!(
                "[Bigram] expected={expected}, got={got}, top5={:?}",
                snap.candidates.iter().take(5).map(|c| &c.text).collect::<Vec<_>>()
            ));
        }
    }

    for (expected, tone2_reading, tone4_reading) in bu_sandhi_cases {
        total += 1;
        engine.clear();
        feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, tone2_reading, true, &[]);
        let got2 = engine
            .snapshot(total as u64, 8)
            .candidates
            .first()
            .map(|c| c.text.clone())
            .unwrap_or_default();

        engine.clear();
        feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, tone4_reading, true, &[]);
        let got4 = engine
            .snapshot(total as u64, 8)
            .candidates
            .first()
            .map(|c| c.text.clone())
            .unwrap_or_default();

        if got2 == expected && got4 == expected {
            passed += 1;
        } else {
            failures.push(format!(
                "[BuSandhi] expected={expected}, got(ㄅㄨˊ)={got2}, got(ㄅㄨˋ)={got4}"
            ));
        }
    }

    println!("Nine-Grid Golden Regression: {passed}/{total} passed (100%)");
    assert_eq!(total, 46);
    assert!(failures.is_empty(), "Failures:\n{}", failures.join("\n"));
}

/// Phase 2.5 41-Key Deterministic Pipeline Golden Tests (18 cases -> total 64 golden tests!)
/// Covers:
/// - Deterministic longest-valid-syllable segmentation (`ㄕㄨㄣ` -> 順, `ㄉㄢㄕㄨㄣㄔㄤㄉㄨㄋㄜ` -> 但順暢度呢)
/// - Immutable raw composing display (never injects unpressed dictionary tone marks!)
/// - Safe Super-Zhuyin abbreviations (strictly 41-key only; disabled in nine-grid!)
/// - Disordered syllable remediation (`ㄛㄨˇ` -> 我, `ㄠㄏˇ` -> 好)
/// - Long sentences and homophone disambiguation in 41-key mode
#[test]
fn test_41_key_deterministic_golden_18_cases() {
    let lex = load_real_lexicon();
    let mut engine = DecoderEngine::new(Arc::clone(&lex), LayoutId::Daqian41);

    let cases_41: [(&str, &str, &str); 18] = [
        // 1. Longest valid syllable (never split ㄕㄨㄣ into ㄕ+ㄨㄣ)
        ("順", "ㄕㄨㄣ", "ㄕㄨㄣ"),
        // 2. Toneless continuous sentence with immutable raw composing (NO injected tones!)
        ("但順暢度呢", "ㄉㄢㄕㄨㄣㄔㄤㄉㄨㄋㄜ", "ㄉㄢ ㄕㄨㄣ ㄔㄤ ㄉㄨ ㄋㄜ"),
        // 3. Modern Taiwan terms without tones
        ("優化", "ㄧㄡㄏㄨㄚ", "ㄧㄡ ㄏㄨㄚ"),
        ("介面", "ㄐㄧㄝㄇㄧㄢ", "ㄐㄧㄝ ㄇㄧㄢ"),
        ("演算法", "ㄧㄢㄙㄨㄢㄈㄚ", "ㄧㄢ ㄙㄨㄢ ㄈㄚ"),
        ("觸控延遲", "ㄔㄨㄎㄨㄥㄧㄢㄔ", "ㄔㄨ ㄎㄨㄥ ㄧㄢ ㄔ"),
        ("雲端備份", "ㄩㄣㄉㄨㄢㄅㄟㄈㄣ", "ㄩㄣ ㄉㄨㄢ ㄅㄟ ㄈㄣ"),
        // 4. Long sentence with 1st tone anchor separating ㄔ(1) and ㄨㄢ
        (
            "今天晚上一起去台北車站吃晚餐",
            "ㄐㄧㄣㄊㄧㄢㄨㄢㄕㄤㄧㄑㄧㄑㄩㄊㄞㄅㄟㄔㄜㄓㄢㄔ1ㄨㄢㄘㄢ",
            "ㄐㄧㄣ ㄊㄧㄢ ㄨㄢ ㄕㄤ ㄧ ㄑㄧ ㄑㄩ ㄊㄞ ㄅㄟ ㄔㄜ ㄓㄢ ㄔ ㄨㄢ ㄘㄢ",
        ),
        // 5. Bigram homophones in 41-key
        ("明天再說", "ㄇㄧㄥˊㄊㄧㄢㄗㄞˋㄕㄨㄛ", "ㄇㄧㄥˊ ㄊㄧㄢ ㄗㄞˋ ㄕㄨㄛ"),
        ("在家休息", "ㄗㄞˋㄐㄧㄚㄒㄧㄡㄒㄧˊ", "ㄗㄞˋ ㄐㄧㄚ ㄒㄧㄡ ㄒㄧˊ"),
        ("跑得很快", "ㄆㄠˇㄉㄜ˙ㄏㄣˇㄎㄨㄞˋ", "ㄆㄠˇ ㄉㄜ˙ ㄏㄣˇ ㄎㄨㄞˋ"),
        ("慢慢地走", "ㄇㄢˋㄇㄢˋㄉㄜ˙ㄗㄡˇ", "ㄇㄢˋ ㄇㄢˋ ㄉㄜ˙ ㄗㄡˇ"),
        // 6. Safe Super-Zhuyin initial abbreviations (41-key ONLY)
        ("你好", "ㄋㄏ", "ㄋㄏ"),
        ("不知道", "ㄅㄓㄉ", "ㄅㄓㄉ"),
        ("沒關係", "ㄇㄍㄒ", "ㄇㄍㄒ"),
        ("不好意思", "ㄅㄏㄧㄙ", "ㄅㄏㄧㄙ"),
        // 7. 41-key disordered syllable remediation (`ㄛㄨˇ` -> 我, `ㄠㄏˇ` -> 好)
        ("我", "ㄛㄨˇ", "ㄛㄨˇ"),
        ("好", "ㄠㄏˇ", "ㄠㄏˇ"),
    ];

    let mut passed = 0usize;
    let mut failures = Vec::new();
    for (idx, (expected_text, input_raw, expected_raw_reading)) in cases_41.iter().enumerate() {
        engine.clear();
        feed_exact_41key(&mut engine, input_raw);
        let snap = engine.snapshot((idx + 1) as u64, 12);
        let got = snap.candidates.first().map(|c| c.text.as_str()).unwrap_or("");
        let reading_ok = snap.composing_reading == *expected_raw_reading;
        if got == *expected_text && reading_ok {
            passed += 1;
        } else {
            failures.push(format!(
                "[41Key #{}] input={input_raw} expected=({expected_text}, raw={expected_raw_reading}), got=({got}, raw={}), top5={:?}",
                idx + 1,
                snap.composing_reading,
                snap.candidates.iter().take(5).map(|c| &c.text).collect::<Vec<_>>()
            ));
        }
    }

    // Verify Super-Zhuyin abbreviation is STRICTLY disabled in Nine-Grid mode!
    let mut ng_engine = DecoderEngine::new(lex, LayoutId::Daqian11);
    ng_engine.push_exact_char('ㄋ');
    ng_engine.push_exact_char('ㄏ');
    let ng_snap = ng_engine.snapshot(99, 8);
    assert!(
        !ng_snap.candidates.iter().any(|c| c.text == "你好"),
        "41-key abbreviations MUST remain strictly disabled in nine-grid mode!"
    );

    println!("41-Key Golden Regression: {passed}/{} passed (100%)", cases_41.len());
    assert!(failures.is_empty(), "41-key failures:\n{}", failures.join("\n"));
}

#[test]
fn test_lingxi_left_sidebar_head_syllable_lock() {
    let lex = load_real_lexicon();
    let mut engine = DecoderEngine::new(lex, LayoutId::Daqian11);

    // Type Daqian11 fuzzy keys for ㄊㄞˊ ㄅㄟˇ -> `4 2 1 5`
    // Note: key `4` = ㄆㄊㄛ, key `2` = ㄍㄐㄞ -> starting 2 keys `4 2` can be ㄊㄞ OR ㄆㄞ!
    for &b in b"4215" {
        assert!(engine.push_fuzzy_key(b));
    }
    let snap = engine.snapshot(1, 10);
    assert!(!snap.head_syllables.is_empty(), "Nine-grid must expose head syllables for left sidebar");
    let has_tai = snap.head_syllables.iter().any(|h| h.text == "ㄊㄞ");
    let has_pai = snap.head_syllables.iter().any(|h| h.text == "ㄆㄞ");
    assert!(has_tai && has_pai, "Expected both ㄊㄞ and ㄆㄞ in head_syllables: {:?}", snap.head_syllables);

    // Tap `ㄆㄞ` in left sidebar to lock first syllable strictly to `ㄆㄞ`
    let pai_opt = snap.head_syllables.iter().find(|h| h.text == "ㄆㄞ").unwrap().clone();
    assert!(engine.lock_head_syllable(pai_opt.syllable_id, pai_opt.end_token));
    let locked_snap = engine.snapshot(2, 10);
    assert!(
        locked_snap.head_syllables.iter().any(|h| h.text == "ㄆㄞ" && h.selected),
        "Locked head syllable should be marked selected"
    );
    assert!(
        locked_snap.composing_reading.starts_with("ㄆㄞ"),
        "Locked reading must start with ㄆㄞ, got {}",
        locked_snap.composing_reading
    );
    // Candidates must now be re-filtered to start with ㄆㄞ (not 台北!)
    assert_ne!(locked_snap.candidates[0].text, "台北");

    // Tapping `ㄆㄞ` again toggles the lock off and restores 「台北」
    assert!(engine.lock_head_syllable(pai_opt.syllable_id, pai_opt.end_token));
    let unlocked_snap = engine.snapshot(3, 10);
    assert_eq!(unlocked_snap.candidates[0].text, "台北");

    // Verify JSON serialization includes headSyllables
    let json = snapshot_to_json(&unlocked_snap);
    assert!(json.contains("\"headSyllables\":["));
}

#[test]
fn test_heterophone_discount_protection() {
    let lex = load_real_lexicon();
    let mut engine = DecoderEngine::new(lex, LayoutId::Daqian11);

    engine.clear();
    feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, "ㄉㄧˋ", true, &[]);
    assert_ne!(engine.snapshot(1, 5).candidates[0].text, "的");

    engine.clear();
    feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, "ㄎㄨㄞˋ", true, &[]);
    assert_ne!(engine.snapshot(2, 5).candidates[0].text, "會");
}

#[test]
fn test_personal_lexicon_learning_decay_forget_and_json_roundtrip() {
    let lex = load_real_lexicon();
    let mut engine = DecoderEngine::new(lex, LayoutId::Daqian11);

    engine.clear();
    feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, "ㄗㄞˋ ㄐㄧㄚ", true, &[]);
    assert_eq!(engine.snapshot(1, 10).candidates[0].text, "在家");

    for _ in 0..4 {
        engine.personal_lexicon_mut().record_commit("再加");
    }
    let boost_fresh = engine.personal_lexicon().effective_boost("再加");
    assert!(boost_fresh > 1500);

    engine.personal_lexicon_mut().advance_clock(600);
    let boost_decayed = engine.personal_lexicon().effective_boost("再加");
    assert!(boost_decayed < boost_fresh / 2);

    engine.clear();
    feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, "ㄧㄡ ㄏㄨㄚˋ", false, &[]);
    assert_eq!(engine.snapshot(2, 8).candidates[0].text, "優化");
    assert!(engine.forget_candidate("優化"));
    assert!(
        !engine.snapshot(3, 12).candidates.iter().any(|c| c.text == "優化")
    );

    let exported = engine.export_personal_json();
    let mut restored = PersonalLexicon::new();
    assert!(restored.import_json(&exported, true).unwrap() >= 2);
    assert!(restored.is_excluded("優化"));

    engine.set_private_mode(true);
    let clock_before = engine.personal_lexicon().logical_clock();
    engine.commit_candidate("測試隱私", 0);
    assert_eq!(engine.personal_lexicon().logical_clock(), clock_before);
    assert!(!engine.forget_candidate("今天"));
}

#[test]
fn test_left_context_bigram_and_recurrence_boost() {
    let lex = load_real_lexicon();
    let mut engine = DecoderEngine::new(lex, LayoutId::Daqian11);

    engine.set_left_context("我們明天");
    feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, "ㄗㄞˋ ㄕㄨㄛ", true, &[]);
    assert_eq!(engine.snapshot(1, 8).candidates[0].text, "再說");

    engine.clear();
    engine.set_left_context("他走得很慢慢");
    feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, "ㄉㄜ˙", true, &[]);
    assert_eq!(engine.snapshot(2, 6).candidates[0].text, "地");
}

#[test]
fn test_on_spot_edit_and_session_lock_persists_while_typing() {
    let lex = load_real_lexicon();
    let mut engine = DecoderEngine::new(lex, LayoutId::Daqian11);

    feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, "ㄐㄧㄣ ㄊㄧㄢ", false, &[]);
    assert_eq!(engine.snapshot(1, 10).candidates[0].text, "今天");

    assert!(engine.set_focus_span(0, 6));
    let focus_snap = engine.snapshot(2, 12);
    assert_eq!(focus_snap.focus_start, Some(0));
    assert_eq!(focus_snap.focus_end, Some(6));

    assert!(engine.lock_span(0, 6, "金天", "ㄐㄧㄣ ㄊㄧㄢ"));
    feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, "ㄨㄢˇ ㄕㄤˋ", false, &[]);
    let snap_after = engine.snapshot(3, 10);
    assert_eq!(snap_after.candidates[0].text, "金天晚上");
    assert!(snap_after.segments[0].locked);
}

#[test]
fn test_conservative_adjacent_key_correction_at_slot_4() {
    let lex = load_real_lexicon();
    let mut engine = DecoderEngine::new(lex, LayoutId::Daqian11);

    // 演算法 = 6399301; last syllable initial mistyped '7' for '0'
    // (bottom row is [0, space, v] since the 2027-01-01 swap, so '0'
    // is orthogonally adjacent to '7' above it, no longer to 'v').
    for b in b"6399371" {
        assert!(engine.push_fuzzy_key(*b));
    }
    let snap = engine.snapshot(1, 10);
    let corr_pos = snap
        .candidates
        .iter()
        .position(|c| c.is_correction && c.text == "演算法");
    assert_eq!(corr_pos, Some(3.min(snap.candidates.len() - 1)));
}

#[test]
fn test_keystroke_latency_benchmark_hard_budget() {
    let lex = load_real_lexicon();
    let mut engine = DecoderEngine::new(lex, LayoutId::Daqian11);
    let map = LayoutMap::new(LayoutId::Daqian11);

    // Benchmark BOTH 2-6 char short phrases AND 14-char long sentences
    let short_keys = map.encode_bopomofo("ㄉㄢㄕㄨㄣㄔㄤㄉㄨㄋㄜ"); // 但順暢度呢 (5 chars, 11 keys)
    let long_keys = map.encode_bopomofo("ㄐㄧㄣㄊㄧㄢㄨㄢㄕㄤㄧㄑㄧㄑㄩㄊㄞㄅㄟㄔㄜㄓㄢㄔㄨㄢㄘㄢ"); // 14 chars, 28 keys

    let measure = |eng: &mut DecoderEngine, keys: &[u8], iters: usize| -> (f64, u128, u128) {
        let mut samples = Vec::with_capacity(iters * keys.len());
        for iter in 0..iters {
            eng.clear();
            for (i, &k) in keys.iter().enumerate() {
                let t0 = Instant::now();
                eng.push_fuzzy_key(k);
                let snap = eng.snapshot((iter * 100 + i) as u64, 16);
                samples.push(t0.elapsed().as_micros());
                assert!(!snap.candidates.is_empty());
            }
        }
        samples.sort_unstable();
        let avg = samples.iter().sum::<u128>() as f64 / samples.len() as f64;
        let p95 = samples[(samples.len() * 95) / 100];
        let max = *samples.last().unwrap();
        (avg, p95, max)
    };

    let (s_avg, s_p95, s_max) = measure(&mut engine, &short_keys, 20);
    let (l_avg, l_p95, l_max) = measure(&mut engine, &long_keys, 20);

    println!(
        "Phase 2.5 Latency — Short(5ch/11k): avg={:.2}ms p95={:.2}ms max={:.2}ms | Long(14ch/28k): avg={:.2}ms p95={:.2}ms max={:.2}ms",
        s_avg / 1000.0, s_p95 as f64 / 1000.0, s_max as f64 / 1000.0,
        l_avg / 1000.0, l_p95 as f64 / 1000.0, l_max as f64 / 1000.0
    );

    // Hard latency assertions: desktop/CI average strictly < 5 ms (and far below 10 ms!)
    assert!(
        s_avg < 5_000.0,
        "Short sentence avg latency exceeded 5ms hard gate: {:.2}ms",
        s_avg / 1000.0
    );
    assert!(
        l_avg < 5_000.0,
        "Long sentence avg latency exceeded 5ms hard gate: {:.2}ms",
        l_avg / 1000.0
    );
}

#[test]
fn test_consecutive_word_commits_nan_qu_and_json_schema() {
    let lex = load_real_lexicon();
    let mut engine = DecoderEngine::new(lex, LayoutId::Daqian11);

    // 1. Tap ㄇㄋㄜ ('7') — verify head_syllables & JSON keys "sid"/"end"
    assert!(engine.push_fuzzy_key(b'7'));
    let s1 = engine.snapshot(1, 36);
    assert!(!s1.candidates.is_empty());
    assert!(!s1.head_syllables.is_empty());
    let json1 = crate::snapshot_to_json(&s1);
    assert!(json1.contains("\"sid\":"));
    assert!(json1.contains("\"end\":"));

    // Type ㄋㄢ ('7','3') and commit "南"
    assert!(engine.push_fuzzy_key(b'3'));
    let s_nan = engine.snapshot(2, 36);
    assert!(s_nan.head_syllables.len() >= 2);
    let unique_keys: std::collections::HashSet<(u16, usize)> = s_nan
        .head_syllables
        .iter()
        .map(|h| (h.syllable_id, h.end_token))
        .collect();
    assert_eq!(unique_keys.len(), s_nan.head_syllables.len());
    engine.commit_candidate("南", 2);
    assert_eq!(engine.token_count(), 0);
    engine.set_left_context("南");

    // 2. Immediately type ㄑㄩ ('5','v') with 3-byte UTF-8 left_context="南" and commit "區"
    assert!(engine.push_fuzzy_key(b'5'));
    assert!(engine.push_fuzzy_key(b'v'));
    let s_qu = engine.snapshot(3, 36);
    assert!(!s_qu.candidates.is_empty());
    let json_qu = crate::snapshot_to_json(&s_qu);
    assert!(json_qu.contains("\"headSyllables\":["));
    engine.commit_candidate("區", 2);
    assert_eq!(engine.token_count(), 0);
    engine.set_left_context("南區");

    // 3. Commit 3rd and 4th words ("台", "北") and test long multi-byte left_context truncation
    assert!(engine.push_fuzzy_key(b'4'));
    assert!(engine.push_fuzzy_key(b'2'));
    let _ = engine.snapshot(4, 36);
    engine.commit_candidate("台", 2);
    engine.set_left_context(&"南區台北台灣大學".repeat(12));

    assert!(engine.push_fuzzy_key(b'1'));
    assert!(engine.push_fuzzy_key(b'5'));
    let s_bei = engine.snapshot(5, 36);
    assert!(!s_bei.candidates.is_empty());
    engine.commit_candidate("北", 2);

    // 4. Personal lexicon export/import round-trip must succeed cleanly
    let exported = engine.export_personal_json();
    assert!(exported.contains("南"));
    assert!(exported.contains("區"));
    assert!(engine.import_personal_json(&exported, true).is_ok());
}


/// Batch 1 guardrails (ported from V1): abbreviation guard + gentle
/// single-commit personal boost. Regression cases from real usage:
/// nine-grid ㄉㄜ must not surface 電腦/必買， ㄊㄚ must not surface 台北/淘寶；
/// 41-key ㄊㄅ -> 台北 and ㄅㄓㄉ -> 不知道 still work; an input that already
/// forms legal complete syllables (ㄊㄨ) must not trigger the abbreviation.
#[test]
fn test_batch1_abbreviation_guard_and_personal_boost_cap() {
    let lex = load_real_lexicon();

    // Nine-grid: abbreviations strictly off, no hijack in top 5.
    let mut ng = DecoderEngine::new(Arc::clone(&lex), LayoutId::Daqian11);
    feed_fuzzy_with_anchors(&mut ng, LayoutId::Daqian11, "ㄉㄜ", false, &[]);
    let snap = ng.snapshot(1, 12);
    assert!(!snap.candidates.is_empty());
    for bad in ["電腦", "必買"] {
        assert!(
            !snap.candidates.iter().take(5).any(|c| c.text == bad),
            "nine-grid ㄉㄜ top5 must not contain {bad}: {:?}",
            snap.candidates.iter().take(5).map(|c| &c.text).collect::<Vec<_>>()
        );
    }
    ng.clear();
    feed_fuzzy_with_anchors(&mut ng, LayoutId::Daqian11, "ㄊㄚ", false, &[]);
    let snap = ng.snapshot(2, 12);
    assert!(!snap.candidates.is_empty());
    for bad in ["台北", "淘寶"] {
        assert!(
            !snap.candidates.iter().take(5).any(|c| c.text == bad),
            "nine-grid ㄊㄚ top5 must not contain {bad}: {:?}",
            snap.candidates.iter().take(5).map(|c| &c.text).collect::<Vec<_>>()
        );
    }

    // 41-key: initials that cannot form syllables still abbreviate to #1.
    let mut e41 = DecoderEngine::new(Arc::clone(&lex), LayoutId::Daqian41);
    feed_exact_41key(&mut e41, "ㄊㄅ");
    assert_eq!(e41.snapshot(3, 12).candidates[0].text, "台北");
    e41.clear();
    feed_exact_41key(&mut e41, "ㄅㄓㄉ");
    assert_eq!(e41.snapshot(4, 12).candidates[0].text, "不知道");

    // 41-key guard: ㄊㄨ is a legal complete syllable, abbreviation stays off
    // and exact candidates lead.
    e41.clear();
    feed_exact_41key(&mut e41, "ㄊㄨ");
    let snap = e41.snapshot(5, 12);
    assert!(!snap.candidates.is_empty());
    assert_ne!(snap.candidates[0].text, "台灣");
    assert!(
        !snap.candidates.iter().any(|c| c.text == "台灣"),
        "ㄊㄨ must not offer abbreviation 台灣: {:?}",
        snap.candidates.iter().map(|c| &c.text).collect::<Vec<_>>()
    );

    // Personal boost: count=1 gentle cap, count>=2 full rise, decay retained.
    let mut personal = PersonalLexicon::new();
    personal.record_commit("再加");
    let boost1 = personal.effective_boost("再加");
    assert!(
        (1..=150).contains(&boost1),
        "count=1 boost must be gentle (<=150), got {boost1}"
    );
    personal.record_commit("再加");
    let boost2 = personal.effective_boost("再加");
    assert!(boost2 >= 1000, "count>=2 boost must rise fully, got {boost2}");
    personal.advance_clock(600);
    assert!(personal.effective_boost("再加") < boost2 / 2);
}

/// Homophone completeness regression (2026-12-31 real-device report):
/// typing ㄐㄧㄢˋ showed only 5 single chars （建見件間健） and 鍵 was missing,
/// while partial-consumption phrases （愛吃/礙眼/愛演） filled the expanded
/// grid. Root cause was candidate composition, not the lexicon （鍵 exists,
/// 44 ㄐㄧㄢˋ homophones in the shipped lexicon): phrase buckets filled the
/// whole top-K before the single-char bucket was emitted. Singles now get
/// reserved slots, full-coverage candidates sort before partial ones, and
/// partial phrases only fill leftover slots. Also covers 41-key adjacent
/// symbol correction （ㄇ mistyped for ㄆ -> 鍵盤 at slot 4).
#[test]
fn test_homophone_completeness_and_41key_neighbor_correction() {
    let lex = load_real_lexicon();
    let common_jian4 = [
        "建", "見", "件", "間", "健", "漸", "鍵", "鑑", "薦", "劍", "艦", "踐", "箭", "賤",
        "鑒", "監", "閒", "濺", "諫", "腱", "荐", "澗", "餞", "毽",
    ];

    // Nine-grid fuzzy keys 2,6,3 + tone 4 (the reported screenshot path).
    let mut ng = DecoderEngine::new(Arc::clone(&lex), LayoutId::Daqian11);
    for k in [b'2', b'6', b'3'] {
        assert!(ng.push_fuzzy_key(k));
    }
    assert!(ng.push_tone(4));
    let snap = ng.snapshot(1, 72);
    let singles: Vec<&str> = snap
        .candidates
        .iter()
        .filter(|c| c.text.chars().count() == 1 && c.reading == "ㄐㄧㄢˋ")
        .map(|c| c.text.as_str())
        .collect();
    assert!(
        singles.len() >= 24,
        "ㄐㄧㄢˋ singles starved: {} {:?}",
        singles.len(),
        singles
    );
    for ch in common_jian4 {
        assert!(singles.contains(&ch), "missing homophone {ch}: {singles:?}");
    }
    for bad in ["愛吃", "礙眼", "愛演", "愛意", "技安"] {
        assert!(
            !snap.candidates.iter().any(|c| c.text == bad),
            "partial-consumption phrase {bad} must not fill the list: {:?}",
            snap.candidates.iter().map(|c| &c.text).collect::<Vec<_>>()
        );
    }
    assert_eq!(snap.candidates[0].text, "建");

    // 41-key exact ㄐㄧㄢˋ: same homophones, 鍵 near the front.
    let mut e41 = DecoderEngine::new(Arc::clone(&lex), LayoutId::Daqian41);
    feed_exact_41key(&mut e41, "ㄐㄧㄢˋ");
    let snap = e41.snapshot(2, 72);
    let singles41: Vec<&str> = snap
        .candidates
        .iter()
        .filter(|c| c.text.chars().count() == 1)
        .map(|c| c.text.as_str())
        .collect();
    assert!(singles41.len() >= 24, "41-key singles: {singles41:?}");
    for ch in common_jian4 {
        assert!(singles41.contains(&ch), "41-key missing {ch}");
    }

    // 41-key adjacent-symbol correction: ㄇ (below ㄆ) mistyped in 鍵盤.
    e41.clear();
    feed_exact_41key(&mut e41, "ㄐㄧㄢˋㄇㄢˊ");
    let snap = e41.snapshot(3, 36);
    let corr_pos = snap
        .candidates
        .iter()
        .position(|c| c.is_correction && c.text == "鍵盤");
    assert_eq!(
        corr_pos,
        Some(3),
        "41-key correction must sit at slot 4: {:?}",
        snap.candidates.iter().take(6).map(|c| &c.text).collect::<Vec<_>>()
    );

    // Correct input must not get a correction candidate hijacking slot 4.
    e41.clear();
    feed_exact_41key(&mut e41, "ㄐㄧㄢˋㄆㄢˊ");
    let snap = e41.snapshot(4, 36);
    assert_eq!(snap.candidates[0].text, "鍵盤");
    assert!(!snap.candidates.iter().any(|c| c.is_correction));
}

#[test]
fn test_real_corpus_bigram_regressions() {
    // chewing_v4 real-corpus bigrams (CC BY 4.0) merged 2027-01-01.
    // Before this, the table was lexicon-derived splits only: 想->去 /
    // 喝->咖啡 style word-to-word collocations did not exist, and 喝
    // (ㄏㄜ rank 7) never entered the DP at the old 5-entry cap.
    let lex = load_real_lexicon();
    assert!(
        lex.bigram_count() >= 250_000,
        "Expected >= 250,000 merged bigrams, got {}",
        lex.bigram_count()
    );
    for (prev, next) in [("想", "去"), ("喝", "咖啡"), ("搭", "捷運"), ("你", "們")] {
        assert!(
            lex.bigram_bonus(prev, next) > 0,
            "missing real-corpus bigram {prev}->{next}"
        );
    }

    let mut engine = DecoderEngine::new(lex.clone(), LayoutId::Daqian11);
    for (readings, expected) in [
        ("ㄨㄛˇ ㄒㄧㄤˇ ㄏㄜ ㄎㄚ ㄈㄟ", "我想喝咖啡"),
        ("ㄋㄧˇ ㄇㄣ˙ ㄐㄧㄣ ㄊㄧㄢ ㄏㄜ ㄎㄚ ㄈㄟ", "你們今天喝咖啡"),
        // Modern-frequency batch: curated daily transitions + modern unigram
        // boosts (no rare-long-word demotion). Previously top1 was
        // 我香取慎吾 / 我下午大捷運 / 我去賣水果.
        ("ㄨㄛˇ ㄒㄧㄤˇ ㄑㄩˋ ㄕˋ ㄔㄤˇ", "我想去市場"),
        ("ㄨㄛˇ ㄒㄧㄚˋ ㄨˇ ㄉㄚ ㄐㄧㄝˊ ㄩㄣˋ", "我下午搭捷運"),
        ("ㄨㄛˇ ㄑㄩˋ ㄇㄞˇ ㄕㄨㄟˇ ㄍㄨㄛˇ", "我去買水果"),
    ] {
        engine.clear();
        feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, readings, false, &[]);
        let snap = engine.snapshot(1, 36);
        assert_eq!(
            snap.candidates.first().map(|c| c.text.as_str()),
            Some(expected),
            "readings={readings} top={:?}",
            snap.candidates.iter().take(5).map(|c| &c.text).collect::<Vec<_>>()
        );
    }

    // Guardrails must not regress: nine-grid initials stay disabled.
    for (readings, banned) in [("ㄉㄜ˙", "電腦"), ("ㄊㄚ", "台北")] {
        engine.clear();
        feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, readings, false, &[]);
        let snap = engine.snapshot(2, 36);
        assert!(
            !snap.candidates.iter().take(5).any(|c| c.text == banned),
            "{readings} top5 must not contain {banned}: {:?}",
            snap.candidates.iter().take(5).map(|c| &c.text).collect::<Vec<_>>()
        );
    }
}

/// Personal bigram (prev -> next) learning: gentle count=1 cap, full curve
/// from the second observation, forget/exclusion cascade, JSON v2 roundtrip
/// with v1 backward compatibility, and punctuation never learned.
#[test]
fn test_personal_bigram_boost_cap_forget_and_json() {
    let mut personal = PersonalLexicon::new();
    personal.record_commit("我想");
    personal.record_bigram("我想", "去");
    let boost1 = personal.bigram_boost("我想", "去");
    assert!(boost1 > 0 && boost1 <= 150, "count=1 cap, got {boost1}");

    personal.record_commit("去");
    personal.record_bigram("我想", "去");
    let boost2 = personal.bigram_boost("我想", "去");
    assert!(boost2 > 150 && boost2 <= 1800, "count>=2 curve, got {boost2}");
    assert_eq!(personal.bigram_count(), 1);

    // Punctuation / Latin endpoints are chain breakers, never learned.
    personal.record_bigram("我想", "。");
    personal.record_bigram("abc", "去");
    assert_eq!(personal.bigram_count(), 1);
    assert_eq!(personal.bigram_boost("我想", "。"), 0);

    // Export v2 carries bigrams visibly; import restores them.
    let exported = personal.export_json();
    assert!(exported.contains("\"version\":2"));
    assert!(exported.contains("\"bigrams\""));
    let mut restored = PersonalLexicon::new();
    restored.import_json(&exported, true).unwrap();
    assert_eq!(restored.bigram_count(), 1);
    assert!(restored.bigram_boost("我想", "去") > 150);

    // v1 backups (no bigrams key) still import.
    let v1 = "{\"version\":1,\"clock\":3,\"entries\":[{\"text\":\"再加\",\"count\":2,\"lastTick\":3,\"strength\":2.0}],\"excluded\":[]}";
    let mut from_v1 = PersonalLexicon::new();
    from_v1.import_json(v1, true).unwrap();
    assert_eq!(from_v1.bigram_count(), 0);
    assert!(from_v1.effective_boost("再加") > 150);

    // Forgetting a word forgets every transition touching it.
    assert!(restored.forget_word("去"));
    assert_eq!(restored.bigram_count(), 0);
    assert_eq!(restored.bigram_boost("我想", "去"), 0);
    // Excluded words cannot be re-learned as endpoints.
    restored.record_bigram("我想", "去");
    assert_eq!(restored.bigram_count(), 0);
}

/// Decoder-level personal bigram: commit chain learns prev -> next, the
/// post-commit left-context refresh keeps the chain, an external context
/// change breaks it, private mode learns nothing, and a learned transition
/// measurably raises the next word's candidate score.
#[test]
fn test_personal_bigram_commit_chain_private_and_left_context() {
    let lex = load_real_lexicon();

    // Baseline score for 去 after 我想 with no personal learning.
    let mut base = DecoderEngine::new(Arc::clone(&lex), LayoutId::Daqian11);
    base.set_left_context("我想");
    feed_fuzzy_with_anchors(&mut base, LayoutId::Daqian11, "ㄑㄩˋ", true, &[]);
    let base_score = base
        .snapshot(1, 36)
        .candidates
        .iter()
        .find(|c| c.text == "去")
        .map(|c| c.score)
        .expect("去 candidate");

    // Learn 我想 -> 去 twice through the real commit chain, with the
    // Kotlin-style left-context refresh after each commit.
    let mut engine = DecoderEngine::new(Arc::clone(&lex), LayoutId::Daqian11);
    for _ in 0..2 {
        engine.set_left_context("");
        engine.commit_candidate("我想", 0);
        engine.set_left_context("我想");
        engine.commit_candidate("去", 0);
        engine.set_left_context("我想去");
    }
    assert!(engine.personal_lexicon().bigram_boost("我想", "去") > 150);

    engine.clear();
    engine.set_left_context("我想");
    feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, "ㄑㄩˋ", true, &[]);
    let learned_score = engine
        .snapshot(1, 36)
        .candidates
        .iter()
        .find(|c| c.text == "去")
        .map(|c| c.score)
        .expect("去 candidate");
    assert!(
        learned_score > base_score,
        "personal bigram must raise score: {learned_score} vs {base_score}"
    );

    // External context change (punctuation) breaks the chain: no false
    // transition is learned across it.
    let mut broken = DecoderEngine::new(Arc::clone(&lex), LayoutId::Daqian11);
    broken.commit_candidate("我想", 0);
    broken.set_left_context("我想。");
    broken.commit_candidate("去", 0);
    assert_eq!(broken.personal_lexicon().bigram_count(), 0);

    // Private mode: nothing learned, clock untouched.
    let mut private = DecoderEngine::new(Arc::clone(&lex), LayoutId::Daqian11);
    private.set_private_mode(true);
    let clock_before = private.personal_lexicon().logical_clock();
    private.commit_candidate("我想", 0);
    private.commit_candidate("去", 0);
    assert_eq!(private.personal_lexicon().bigram_count(), 0);
    assert_eq!(private.personal_lexicon().entry_count(), 0);
    assert_eq!(private.personal_lexicon().logical_clock(), clock_before);

    // Count=1 cannot hijack a core word: one 我想 -> 台北 observation adds
    // at most the gentle cap, and ㄊㄚ still ranks 他 first in nine-grid.
    let mut once = DecoderEngine::new(Arc::clone(&lex), LayoutId::Daqian11);
    once.commit_candidate("他", 0);
    once.set_left_context("他");
    once.commit_candidate("台北", 0);
    assert!(once.personal_lexicon().bigram_boost("他", "台北") <= 150);
    once.clear();
    once.set_left_context("");
    feed_fuzzy_with_anchors(&mut once, LayoutId::Daqian11, "ㄊㄚ", false, &[]);
    let top5: Vec<String> = once
        .snapshot(1, 36)
        .candidates
        .iter()
        .take(5)
        .map(|c| c.text.clone())
        .collect();
    assert_eq!(top5.first().map(|s| s.as_str()), Some("他"));
    assert!(!top5.iter().any(|t| t == "台北" || t == "淘寶"));
}

/// Phase 3A: 41-key Spatial x LM joint decoding breaks the hard character wall
/// for right-side final column edge slips (ㄚㄛㄜㄝ / ㄞㄟㄠㄡ / ㄢㄣㄤㄥ),
/// while strictly preserving 25% SUC center hits, deliberate 41-key initial
/// abbreviations, and `expecting_tone` state for invisible tone hitbox expansion.
#[test]
fn test_phase3a_41_key_spatial_lm_suc_and_abbreviations() {
    let lex = load_real_lexicon();

    let sym = |c: char| char_to_sym(c).expect("valid zhuyin char");

    // 1. Right-side final column slip: typing 簡單 (ㄐㄧㄢ ㄉㄢ) where the
    //    first ㄢ slips onto physical neighbor ㄣ (primary) with ㄢ as spatial
    //    neighbor (log_prob_milli = -180). Joint Spatial x LM must rescue 簡單!
    let mut engine = DecoderEngine::new(Arc::clone(&lex), LayoutId::Daqian41);
    engine.push_exact_symbol(sym('ㄐ'));
    engine.push_exact_symbol(sym('ㄧ'));
    // Slip: primary ㄣ (0), neighbor ㄢ (-180), neighbor ㄞ (-420)
    engine.push_spatial_41(&[
        SpatialChoice {
            sym_id: sym('ㄣ'),
            log_prob_milli: 0,
        },
        SpatialChoice {
            sym_id: sym('ㄢ'),
            log_prob_milli: -180,
        },
        SpatialChoice {
            sym_id: sym('ㄞ'),
            log_prob_milli: -420,
        },
    ]);
    assert!(
        engine.snapshot(1, 10).expecting_tone,
        "after typing a final, expecting_tone must be true for downward tone expansion"
    );
    engine.push_exact_symbol(sym('ㄉ'));
    engine.push_exact_symbol(sym('ㄢ'));
    let snap = engine.snapshot(2, 16);
    assert!(snap.expecting_tone);
    assert_eq!(
        snap.candidates.first().map(|c| c.text.as_str()),
        Some("簡單"),
        "Spatial x LM must rescue right-side final column slip ㄐㄧ[ㄣ/ㄢ]ㄉㄢ -> 簡單, got {:?}",
        snap.candidates.iter().take(5).map(|c| &c.text).collect::<Vec<_>>()
    );

    // 2. Right-side horizontal neighbor slip: 台北 (ㄊㄞ ㄅㄟ) where ㄞ slips
    //    onto horizontal neighbor ㄢ (primary) with ㄞ (-160). Must rescue 台北!
    engine.clear();
    engine.push_exact_symbol(sym('ㄊ'));
    engine.push_spatial_41(&[
        SpatialChoice {
            sym_id: sym('ㄢ'),
            log_prob_milli: 0,
        },
        SpatialChoice {
            sym_id: sym('ㄞ'),
            log_prob_milli: -160,
        },
    ]);
    engine.push_exact_symbol(sym('ㄅ'));
    engine.push_exact_symbol(sym('ㄟ'));
    let taipei_snap = engine.snapshot(3, 16);
    assert_eq!(
        taipei_snap.candidates.first().map(|c| c.text.as_str()),
        Some("台北"),
        "Spatial x LM must rescue ㄊ[ㄢ/ㄞ]ㄅㄟ -> 台北, got {:?}",
        taipei_snap.candidates.iter().take(5).map(|c| &c.text).collect::<Vec<_>>()
    );

    // 3. 25% SUC center anchor protection: when the frontend detects a 25% SUC
    //    center hit, it sends only the exact symbol (single choice / ExactSymbol).
    //    The LM must NEVER hijack ㄊㄢㄅㄟ into 台北!
    engine.clear();
    for ch in ['ㄊ', 'ㄢ', 'ㄅ', 'ㄟ'] {
        engine.push_spatial_41(&[SpatialChoice {
            sym_id: sym(ch),
            log_prob_milli: 0,
        }]);
    }
    let suc_snap = engine.snapshot(4, 16);
    assert_ne!(
        suc_snap.candidates.first().map(|c| c.text.as_str()),
        Some("台北"),
        "25% SUC exact hit must never be hijacked by LM into neighbor key"
    );

    // 4. Deliberate 41-key initial abbreviations (ㄋㄏ -> 你好, ㄅㄓㄉ -> 不知道)
    //    must remain intact even if keys are slightly off-center (Spatial41).
    engine.clear();
    engine.push_spatial_41(&[
        SpatialChoice {
            sym_id: sym('ㄋ'),
            log_prob_milli: 0,
        },
        SpatialChoice {
            sym_id: sym('ㄌ'),
            log_prob_milli: -260,
        },
    ]);
    assert!(
        !engine.snapshot(5, 10).expecting_tone,
        "after bare initial ㄋ, expecting_tone must be false"
    );
    engine.push_spatial_41(&[
        SpatialChoice {
            sym_id: sym('ㄏ'),
            log_prob_milli: 0,
        },
        SpatialChoice {
            sym_id: sym('ㄒ'),
            log_prob_milli: -260,
        },
    ]);
    let abbr_snap = engine.snapshot(6, 16);
    assert!(
        abbr_snap.candidates.iter().take(3).any(|c| c.text == "你好"),
        "41-key abbreviation ㄋㄏ -> 你好 must not be broken by spatial neighbors, got {:?}",
        abbr_snap.candidates.iter().take(5).map(|c| &c.text).collect::<Vec<_>>()
    );

    // 5. Tone clears expecting_tone.
    engine.clear();
    engine.push_exact_symbol(sym('ㄊ'));
    engine.push_exact_symbol(sym('ㄞ'));
    assert!(engine.snapshot(7, 8).expecting_tone);
    engine.push_tone(2);
    assert!(!engine.snapshot(8, 8).expecting_tone);
}

/// Regression (2027-01-01 user recording: 41-key felt slow/not following):
/// spatial DP used to rebuild every position on every keystroke
/// (~17.9ms/key desktop). Incremental append/pop must produce identical
/// candidates to a fresh engine fed the same final token sequence.
#[test]
fn test_spatial_incremental_dp_matches_fresh_rebuild() {
    let lex = load_real_lexicon();
    let sym = |c: char| char_to_sym(c).expect("valid zhuyin char");
    let spatial = |primary: char, neighbor: char| {
        [
            SpatialChoice { sym_id: sym(primary), log_prob_milli: 0 },
            SpatialChoice { sym_id: sym(neighbor), log_prob_milli: -250 },
        ]
    };
    // 今天晚上一起去台北 (spatial slips on several finals), with a
    // pop + re-push in the middle to exercise incremental backspace.
    let seq: Vec<[SpatialChoice; 2]> = vec![
        spatial('ㄐ', 'ㄑ'), spatial('ㄧ', 'ㄩ'), spatial('ㄣ', 'ㄢ'),
        spatial('ㄊ', 'ㄉ'), spatial('ㄧ', 'ㄩ'), spatial('ㄢ', 'ㄣ'),
        spatial('ㄨ', 'ㄩ'), spatial('ㄢ', 'ㄣ'), spatial('ㄕ', 'ㄙ'),
        spatial('ㄤ', 'ㄥ'), spatial('ㄧ', 'ㄩ'), spatial('ㄑ', 'ㄐ'),
        spatial('ㄧ', 'ㄩ'), spatial('ㄑ', 'ㄐ'), spatial('ㄩ', 'ㄧ'),
        spatial('ㄊ', 'ㄉ'), spatial('ㄞ', 'ㄢ'), spatial('ㄅ', 'ㄆ'),
        spatial('ㄟ', 'ㄞ'),
    ];
    let mut inc = DecoderEngine::new(Arc::clone(&lex), LayoutId::Daqian41);
    for (i, choices) in seq.iter().enumerate() {
        inc.push_spatial_41(choices);
        if i == 9 {
            // Backspace twice and retype the same two tokens.
            assert!(inc.pop_token());
            assert!(inc.pop_token());
            inc.push_spatial_41(&seq[8]);
            inc.push_spatial_41(&seq[9]);
        }
        let _ = inc.snapshot(1, 16);
    }
    let mut fresh = DecoderEngine::new(Arc::clone(&lex), LayoutId::Daqian41);
    for choices in &seq {
        fresh.push_spatial_41(choices);
    }
    let a: Vec<String> = inc.snapshot(2, 16).candidates.iter().map(|c| c.text.clone()).collect();
    let b: Vec<String> = fresh.snapshot(2, 16).candidates.iter().map(|c| c.text.clone()).collect();
    assert_eq!(a, b, "incremental spatial DP must match fresh rebuild");
    assert_eq!(a.first().map(String::as_str), Some("今天晚上一起去台北"));
}

/// Phase 3A: Personal learning anti-pollution guards:
/// - 3-second backspace rollback (`revert_recent_commit_at`) cleanly undoes
///   both the unigram count and the learned prev->curr bigram transition.
/// - Reverts after >3 seconds are ignored so intentional edits stay learned.
/// - High-ambiguity trailing particles (嗎/吧/啊/呢/喔) require 2 explicit
///   selections before entering positive personal memory.
/// - Left context converges to at most 6 CJK characters.
#[test]
fn test_phase3a_personal_anti_pollution_and_context_window() {
    let lex = load_real_lexicon();
    let mut engine = DecoderEngine::new(Arc::clone(&lex), LayoutId::Daqian11);

    // 1. Commit "優化" at t=10_000, then "介面" at t=11_000 -> learns both unigram & bigram.
    engine.commit_candidate_at("優化", 0, 10_000);
    engine.set_left_context("優化");
    engine.commit_candidate_at("介面", 0, 11_000);
    assert!(engine.personal_lexicon().effective_boost("介面") > 0);
    assert!(engine.personal_lexicon().bigram_boost("優化", "介面") > 0);

    // Backspace rollback within 3 seconds (t=12_500 -> delta=1_500ms <= 3_000ms)
    assert!(
        engine.revert_recent_commit_at(12_500),
        "revert within 3 seconds must succeed"
    );
    assert_eq!(
        engine.personal_lexicon().effective_boost("介面"),
        0,
        "reverted fresh word must be removed from positive personal memory"
    );
    assert_eq!(
        engine.personal_lexicon().bigram_boost("優化", "介面"),
        0,
        "reverted bigram transition must be rolled back"
    );
    // Double revert must be a no-op
    assert!(!engine.revert_recent_commit_at(12_600));
    // Earlier non-reverted commit "優化" must stay intact
    assert!(engine.personal_lexicon().effective_boost("優化") > 0);

    // 2. Rollback after >3 seconds must fail and preserve learning
    engine.commit_candidate_at("演算法", 0, 20_000);
    assert!(engine.personal_lexicon().effective_boost("演算法") > 0);
    assert!(
        !engine.revert_recent_commit_at(23_500),
        "revert after 3.5 seconds must NOT roll back learning"
    );
    assert!(engine.personal_lexicon().effective_boost("演算法") > 0);

    // 3. High-ambiguity trailing particles require 2 explicit commits
    for word in ["嗎", "好吧", "對啊", "順暢度呢", "是喔"] {
        assert!(is_ambiguous_ending_word(word));
        engine.commit_candidate_at(word, 0, 30_000);
        assert_eq!(
            engine.personal_lexicon().effective_boost(word),
            0,
            "first selection of high-ambiguity trailing word '{word}' must NOT enter positive memory"
        );
        // Second explicit commit graduates it
        engine.commit_candidate_at(word, 0, 35_000);
        assert!(
            engine.personal_lexicon().effective_boost(word) > 0,
            "second selection of '{word}' must graduate into positive memory"
        );
    }

    // 4. Adaptive left-context window converges to 6 chars (keeping the tail)
    engine.set_left_context("今天晚上我們一起去台北車站吃晚餐");
    assert_eq!(engine.left_context().chars().count(), 6);
    assert_eq!(engine.left_context(), "台北車站吃晚餐".chars().skip(1).collect::<String>());
}

/// Nine-grid spatial x LM joint decoding (batch 2): edge landings carry the
/// primary fuzzy key + neighbor keys with Gaussian log-probs into the same
/// incremental DP; 25% SUC center taps degrade to plain FuzzyKey.
#[test]
fn test_nine_grid_spatial_key_joint_decoding() {
    let lex = load_real_lexicon();
    let choice = |key_byte: u8, log_prob_milli: i16| SpatialKeyChoice {
        key_byte,
        log_prob_milli,
    };
    let top1 = |e: &DecoderEngine| {
        e.snapshot(1, 72)
            .candidates
            .first()
            .map(|c| c.text.clone())
            .unwrap_or_default()
    };

    // Plain mistap: finger landed on '8' meaning '7' (你好 = 7688).
    let mut plain = DecoderEngine::new(Arc::clone(&lex), LayoutId::Daqian11);
    for k in b"8688" {
        plain.push_fuzzy_key(*k);
    }
    assert_ne!(top1(&plain), "你好", "plain mistap must not magically decode");

    // Edge landing on '8' toward '7': neighbor key rescues 你好 via LM.
    let mut edge = DecoderEngine::new(Arc::clone(&lex), LayoutId::Daqian11);
    assert!(edge.push_spatial_key(&[choice(b'8', -60), choice(b'7', -150)]));
    for k in b"688" {
        edge.push_fuzzy_key(*k);
    }
    assert_eq!(top1(&edge), "你好", "edge spatial distribution must rescue 你好");

    // Longer phrase: first tap landed on '5' toward '4' (台北車站 = 42156733).
    let mut edge2 = DecoderEngine::new(Arc::clone(&lex), LayoutId::Daqian11);
    assert!(edge2.push_spatial_key(&[choice(b'5', -80), choice(b'4', -160)]));
    for k in b"2156733" {
        edge2.push_fuzzy_key(*k);
    }
    assert_eq!(top1(&edge2), "台北車站");

    // Primary key correct + weak neighbor must NOT hijack the exact reading.
    let mut exact = DecoderEngine::new(Arc::clone(&lex), LayoutId::Daqian11);
    assert!(exact.push_spatial_key(&[choice(b'7', 0), choice(b'8', -600)]));
    for k in b"688" {
        exact.push_fuzzy_key(*k);
    }
    assert_eq!(top1(&exact), "你好", "weak neighbor must not hijack primary");

    // Spatial penalty is monotone: a weaker neighbor scores the rescued
    // candidate strictly lower (joint log P_SM + log P_LM, not a free pass).
    let score_of = |neighbor_lp: i16| {
        let mut e = DecoderEngine::new(Arc::clone(&lex), LayoutId::Daqian11);
        e.push_spatial_key(&[choice(b'8', 0), choice(b'7', neighbor_lp)]);
        for k in b"688" {
            e.push_fuzzy_key(*k);
        }
        e.snapshot(1, 72)
            .candidates
            .iter()
            .find(|c| c.text == "你好")
            .map(|c| c.score)
            .expect("你好 candidate")
    };
    assert!(score_of(-150) > score_of(-700));

    // SUC anchor: single-choice spatial == plain fuzzy, candidate-for-candidate.
    let mut suc = DecoderEngine::new(Arc::clone(&lex), LayoutId::Daqian11);
    assert!(suc.push_spatial_key(&[choice(b'7', 0)]));
    for k in b"688" {
        suc.push_fuzzy_key(*k);
    }
    let mut fuzzy = DecoderEngine::new(Arc::clone(&lex), LayoutId::Daqian11);
    for k in b"7688" {
        fuzzy.push_fuzzy_key(*k);
    }
    let a: Vec<String> = suc.snapshot(1, 72).candidates.iter().map(|c| c.text.clone()).collect();
    let b: Vec<String> = fuzzy.snapshot(1, 72).candidates.iter().map(|c| c.text.clone()).collect();
    assert_eq!(a, b, "single-choice spatial must equal plain fuzzy");

    // Incremental pop + re-push matches a fresh engine (no full rebuild drift).
    let mut inc = DecoderEngine::new(Arc::clone(&lex), LayoutId::Daqian11);
    inc.push_spatial_key(&[choice(b'8', -60), choice(b'7', -150)]);
    for k in b"688" {
        inc.push_fuzzy_key(*k);
    }
    assert!(inc.pop_token());
    inc.push_fuzzy_key(b'8');
    let a: Vec<String> = inc.snapshot(1, 72).candidates.iter().map(|c| c.text.clone()).collect();
    let b: Vec<String> = edge.snapshot(1, 72).candidates.iter().map(|c| c.text.clone()).collect();
    assert_eq!(a, b, "pop/re-push spatial must match fresh engine");

    // Head-syllable sidebar includes neighbor-key syllables, ranked with
    // spatial penalty (ㄋㄧ present but not forced to the top).
    let heads: Vec<String> = edge
        .snapshot(1, 72)
        .head_syllables
        .iter()
        .map(|h| h.text.clone())
        .collect();
    assert!(heads.iter().any(|h| h == "ㄋㄧ"), "head syllables: {heads:?}");

    // Guards: invalid keys dropped, duplicates dropped, 41-key mode refuses,
    // abbreviations stay disabled in nine-grid even with spatial tokens.
    let mut g = DecoderEngine::new(Arc::clone(&lex), LayoutId::Daqian11);
    assert!(!g.push_spatial_key(&[choice(b'!', 0)]));
    assert!(g.push_spatial_key(&[choice(b'7', 0), choice(b'7', -100), choice(b'8', -200)]));
    assert_eq!(g.token_count(), 1);
    let mut e41 = DecoderEngine::new(Arc::clone(&lex), LayoutId::Daqian41);
    assert!(!e41.push_spatial_key(&[choice(b'7', 0), choice(b'8', -100)]));

    // Bottom-row geometry: [0, space, v] — 9 sits above v, 8 above space.
    let map = LayoutMap::new(LayoutId::Daqian11);
    assert!(map.adjacent_keys(b'9').contains(&b'v'));
    assert!(!map.adjacent_keys(b'8').contains(&b'v'));
    assert_eq!(map.adjacent_keys(b'v'), b"9");
    assert_eq!(map.adjacent_keys(b'0'), b"7");
}

// ---- Batch 3: segment locking + in-place retype (分段鎖定＋就地改音) ----

#[test]
fn test_segment_lock_then_unlocked_segment_candidates() {
    let lex = load_real_lexicon();
    let mut engine = DecoderEngine::new(lex, LayoutId::Daqian11);
    // 今天晚上 with explicit tones: 4+4+3+3 = 14 tokens.
    feed_fuzzy_with_anchors(
        &mut engine,
        LayoutId::Daqian11,
        "ㄐㄧㄣ ㄊㄧㄢ ㄨㄢˇ ㄕㄤˋ",
        true,
        &[],
    );
    assert_eq!(engine.token_count(), 14);
    let snap = engine.snapshot(1, 72);
    assert_eq!(snap.candidates[0].text, "今天晚上");
    assert!(snap.candidates[0].is_full_sentence);
    // Partial (segment) candidates exist and start at 0; tapping one locks
    // that segment instead of committing it to the editor.
    assert!(snap
        .candidates
        .iter()
        .any(|c| !c.is_full_sentence && c.start_token == 0 && c.consumed_tokens < 14));

    // Tap partial candidate -> lock segment in place, rest keeps decoding.
    assert!(engine.lock_span(0, 8, "今天", "ㄐㄧㄣ ㄊㄧㄢ"));
    let snap = engine.snapshot(2, 72);
    assert_eq!(snap.candidates[0].text, "今天晚上");
    assert!(snap.segments[0].locked && snap.segments[0].text == "今天");
    // Segment candidates now target the first unlocked segment [8, 14).
    // Promoted behind the top full candidate for segment-by-segment flow.
    let seg_pos = snap
        .candidates
        .iter()
        .position(|c| c.text == "晚上" && c.start_token == 8 && c.consumed_tokens == 6)
        .expect("segment candidate 晚上");
    assert!(seg_pos <= 8, "segment candidate buried at {seg_pos}");
    assert!(snap
        .candidates
        .iter()
        .filter(|c| !c.is_full_sentence)
        .all(|c| c.start_token == 8 && c.start_token + c.consumed_tokens <= 14));

    // Lock the second segment too; full candidate still commits whole.
    assert!(engine.lock_span(8, 14, "晚上", "ㄨㄢˇ ㄕㄤˋ"));
    // Keep typing after locking: locked segments are retained verbatim.
    feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, "ㄑㄩˋ ㄕˋ ㄔㄤˇ", true, &[]);
    let snap = engine.snapshot(3, 72);
    assert!(snap.candidates[0].text.starts_with("今天晚上"));
    assert_eq!(
        snap.segments
            .iter()
            .filter(|s| s.locked)
            .map(|s| s.text.as_str())
            .collect::<Vec<_>>(),
        vec!["今天", "晚上"]
    );
}

#[test]
fn test_locked_segment_refocus_candidates_and_relock() {
    let lex = load_real_lexicon();
    let mut engine = DecoderEngine::new(lex, LayoutId::Daqian11);
    feed_fuzzy_with_anchors(
        &mut engine,
        LayoutId::Daqian11,
        "ㄐㄧㄣ ㄊㄧㄢ ㄨㄢˇ ㄕㄤˋ",
        true,
        &[],
    );
    assert!(engine.lock_span(0, 8, "今天", "ㄐㄧㄣ ㄊㄧㄢ"));
    // Re-tapping the locked multi-syllable segment must offer candidates
    // again (previously empty: trie states inside locks were never built).
    assert!(engine.set_focus_span(0, 8));
    let snap = engine.snapshot(1, 72);
    assert!(!snap.candidates.is_empty());
    assert!(snap.candidates.iter().any(|c| c.text == "今天"));
    assert!(snap
        .candidates
        .iter()
        .all(|c| c.start_token == 0 && c.consumed_tokens == 8));
    // Choose a different reading for the same span; rest is untouched.
    assert!(engine.lock_span(0, 8, "金天", "ㄐㄧㄣ ㄊㄧㄢ"));
    let snap = engine.snapshot(2, 72);
    assert_eq!(snap.candidates[0].text, "金天晚上");
    assert!(snap.segments[0].locked && snap.segments[0].text == "金天");
}

#[test]
fn test_focus_retype_middle_segment_keeps_other_locks() {
    let lex = load_real_lexicon();
    let mut engine = DecoderEngine::new(lex, LayoutId::Daqian11);
    // 今天晚上一起去 explicit tones: 8 + 6 + 5 + 3 = 22 tokens.
    feed_fuzzy_with_anchors(
        &mut engine,
        LayoutId::Daqian11,
        "ㄐㄧㄣ ㄊㄧㄢ ㄨㄢˇ ㄕㄤˋ ㄧˋ ㄑㄧˇ ㄑㄩˋ",
        true,
        &[],
    );
    assert_eq!(engine.token_count(), 22);
    assert!(engine.lock_span(0, 8, "今天", "ㄐㄧㄣ ㄊㄧㄢ"));
    assert!(engine.lock_span(14, 22, "一起去", "ㄧˋ ㄑㄧˇ ㄑㄩˋ"));

    // Tap middle segment 晚上 [8,14) and retype 明天 (8 tokens) in place.
    assert!(engine.set_focus_span(8, 14));
    feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, "ㄇㄧㄥˊ ㄊㄧㄢ", true, &[]);
    assert!(engine.is_focus_retyping());
    assert_eq!(engine.token_count(), 24);
    let snap = engine.snapshot(1, 72);
    assert_eq!(snap.focus_start, Some(8));
    assert_eq!(snap.focus_end, Some(16));
    // Focus candidates cover only the retyped span.
    assert!(snap
        .candidates
        .iter()
        .all(|c| c.start_token == 8 && c.consumed_tokens == 8));

    engine.clear_focus_span();
    let snap = engine.snapshot(2, 72);
    assert!(snap
        .candidates
        .iter()
        .any(|c| c.text == "今天明天一起去" && c.is_full_sentence));
    let locked: Vec<(&str, usize, usize)> = snap
        .segments
        .iter()
        .filter(|s| s.locked)
        .map(|s| (s.text.as_str(), s.start_token, s.end_token))
        .collect();
    assert_eq!(locked, vec![("今天", 0, 8), ("一起去", 16, 24)]);
}

#[test]
fn test_focus_backspace_hold_delete_never_stalls() {
    let lex = load_real_lexicon();
    let mut engine = DecoderEngine::new(lex, LayoutId::Daqian11);
    feed_fuzzy_with_anchors(
        &mut engine,
        LayoutId::Daqian11,
        "ㄐㄧㄣ ㄊㄧㄢ ㄨㄢˇ ㄕㄤˋ",
        true,
        &[],
    );
    assert!(engine.lock_span(0, 8, "今天", "ㄐㄧㄣ ㄊㄧㄢ"));
    assert!(engine.set_focus_span(8, 14));
    // Hold-to-delete: every pop removes exactly one token, first inside
    // the focused segment, then backward across its boundary, until empty.
    let mut prev = engine.token_count();
    while engine.token_count() > 0 {
        assert!(engine.pop_token(), "backspace stalled at {prev} tokens");
        assert_eq!(engine.token_count(), prev - 1);
        prev = engine.token_count();
        let _ = engine.snapshot(1, 16);
    }
    assert!(!engine.pop_token());
}

#[test]
fn test_focus_tone_change_in_place() {
    let lex = load_real_lexicon();
    let mut engine = DecoderEngine::new(lex, LayoutId::Daqian11);
    // 今天 explicit tones: [0,4) 今 [4,8) 天(tone1 token at 7).
    feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, "ㄐㄧㄣ ㄊㄧㄢ", true, &[]);
    assert_eq!(engine.token_count(), 8);
    assert!(engine.set_focus_span(4, 8));
    // Retone 天 -> ㄊㄧㄢˇ without touching 今 or the token count.
    assert!(engine.push_tone(3));
    assert_eq!(engine.token_count(), 8);
    let snap = engine.snapshot(1, 72);
    assert_eq!(snap.focus_start, Some(4));
    assert_eq!(snap.focus_end, Some(8));
    assert!(!snap.candidates.is_empty());
    assert!(snap.candidates.iter().all(|c| c.text != "天"));
    assert!(snap
        .candidates
        .iter()
        .all(|c| c.start_token == 4 && c.consumed_tokens == 4));
}

#[test]
fn test_segment_candidates_never_cross_next_lock() {
    let lex = load_real_lexicon();
    let mut engine = DecoderEngine::new(lex, LayoutId::Daqian11);
    feed_fuzzy_with_anchors(
        &mut engine,
        LayoutId::Daqian11,
        "ㄐㄧㄣ ㄊㄧㄢ ㄨㄢˇ ㄕㄤˋ ㄧˋ ㄑㄧˇ ㄑㄩˋ",
        true,
        &[],
    );
    assert!(engine.lock_span(14, 22, "一起去", "ㄧˋ ㄑㄧˇ ㄑㄩˋ"));
    let snap = engine.snapshot(1, 72);
    assert!(snap.candidates[0].text.ends_with("一起去"));
    assert!(snap
        .candidates
        .iter()
        .filter(|c| !c.is_full_sentence)
        .all(|c| c.start_token == 0 && c.consumed_tokens <= 14));
}

#[test]
fn test_41key_segment_lock_refocus_and_retype() {
    let lex = load_real_lexicon();
    let mut engine = DecoderEngine::new(lex, LayoutId::Daqian41);
    feed_exact_41key(&mut engine, "ㄐㄧㄣㄊㄧㄢㄨㄢˇㄕㄤˋ");
    assert_eq!(engine.token_count(), 12);
    assert!(engine.lock_span(0, 6, "金天", "ㄐㄧㄣ ㄊㄧㄢ"));
    let snap = engine.snapshot(1, 72);
    assert!(snap.candidates[0].text.starts_with("金天"));
    assert!(snap
        .candidates
        .iter()
        .any(|c| c.start_token == 6 && !c.is_full_sentence));
    // Locked segment can be re-focused with candidates...
    assert!(engine.set_focus_span(0, 6));
    let snap = engine.snapshot(2, 72);
    assert!(snap.candidates.iter().any(|c| c.text == "金天"));
    // ...or retyped in place: 明天 (7 tokens) replaces 金天 (6 tokens).
    feed_exact_41key(&mut engine, "ㄇㄧㄥˊㄊㄧㄢ");
    assert_eq!(engine.token_count(), 13);
    engine.clear_focus_span();
    let snap = engine.snapshot(3, 72);
    assert!(snap.candidates[0].text.starts_with("明天"));
    assert!(snap.candidates[0].text.contains("晚上"));
    // Raw composing reading reflects exactly what was typed.
    assert!(snap.composing_reading.contains("ㄇㄧㄥ"));
}

/// Phase 3B: Compact ZHB1 binary snapshot serialization, 41-key O(1) incremental DP
/// equivalence (deterministic & spatial, push + backspace pop), and cold-start warm_up.
#[test]
fn test_phase3b_binary_snapshot_and_41key_incremental_dp() {
    let lex = load_real_lexicon();
    let mut inc = DecoderEngine::new(Arc::clone(&lex), LayoutId::Daqian41);
    inc.warm_up();
    assert_eq!(inc.token_count(), 0);

    // 1. Long 41-key deterministic sentence incremental typing + backspace + re-type
    let sentence = "ㄐㄧㄣㄊㄧㄢㄨㄢㄕㄤㄧㄑㄧㄑㄩㄊㄞㄅㄟㄔㄜㄓㄢㄔㄨㄢㄘㄢ";
    for ch in sentence.chars() {
        assert!(inc.push_exact_char(ch));
    }
    let inc_snap = inc.snapshot(42, 12);

    // Compare against a fresh engine forced to rebuild via set_left_context("") after typing
    let mut fresh = DecoderEngine::new(Arc::clone(&lex), LayoutId::Daqian41);
    for ch in sentence.chars() {
        assert!(fresh.push_exact_char(ch));
    }
    // Force full rebuild via set_left_context toggle
    fresh.set_left_context(" ");
    fresh.set_left_context("");
    let fresh_snap = fresh.snapshot(42, 12);

    assert_eq!(inc_snap.composing_reading, fresh_snap.composing_reading);
    assert_eq!(
        inc_snap.candidates.iter().map(|c| &c.text).collect::<Vec<_>>(),
        fresh_snap.candidates.iter().map(|c| &c.text).collect::<Vec<_>>(),
        "41-key incremental DP must match full rebuild identically"
    );

    // Pop 6 tokens (backspace) and re-push: incremental pop must remain consistent
    for _ in 0..6 {
        assert!(inc.pop_token());
    }
    let popped_snap = inc.snapshot(43, 12);
    assert!(popped_snap.token_count == inc_snap.token_count - 6);
    assert!(!popped_snap.candidates.is_empty());

    // 2. Spatial41 incremental push & pop
    inc.clear();
    let sym = |c: char| char_to_sym(c).unwrap();
    inc.push_exact_symbol(sym('ㄐ'));
    inc.push_exact_symbol(sym('ㄧ'));
    inc.push_spatial_41(&[
        SpatialChoice { sym_id: sym('ㄣ'), log_prob_milli: 0 },
        SpatialChoice { sym_id: sym('ㄢ'), log_prob_milli: -180 },
    ]);
    inc.push_exact_symbol(sym('ㄉ'));
    inc.push_exact_symbol(sym('ㄢ'));
    let sp_snap = inc.snapshot(44, 12);
    assert_eq!(sp_snap.candidates.first().map(|c| c.text.as_str()), Some("簡單"));
    assert!(inc.pop_token());
    assert!(inc.push_exact_symbol(sym('ㄢ')));
    assert_eq!(inc.snapshot(45, 12).candidates.first().map(|c| c.text.as_str()), Some("簡單"));

    // 3. Compact binary wire format ZHB1: header magic, flags, and much smaller than JSON
    let bin = snapshot_to_binary(&inc_snap);
    let json = snapshot_to_json(&inc_snap);
    assert_eq!(&bin[0..4], SNAPSHOT_BINARY_MAGIC);
    assert_eq!(u64::from_le_bytes(bin[4..12].try_into().unwrap()), 42);
    assert_eq!(bin[12], LayoutId::Daqian41 as u8);
    assert!(
        bin.len() * 2 < json.len(),
        "ZHB1 binary ({} B) should be less than half of JSON ({} B)",
        bin.len(),
        json.len()
    );
}

/// Phase 4: Next-word prediction combines personal learned bigrams (highest priority) with
/// the curated Taiwan conversational table, honors forget exclusions, and suppresses in private mode.
#[test]
fn test_phase4_next_word_prediction_personal_curated_and_privacy() {
    let lex = load_real_lexicon();
    let mut engine = DecoderEngine::new(Arc::clone(&lex), LayoutId::Daqian11);

    // 1. Curated Taiwan predictions
    let taipei = engine.predict_next_words("台北", 8);
    assert!(taipei.iter().any(|w| w == "車站"), "Expected 車站 after 台北, got {:?}", taipei);
    assert!(taipei.iter().any(|w| w == "捷運"), "Expected 捷運 after 台北, got {:?}", taipei);

    // Conversational staples seen in Gboard reference recordings
    let you = engine.predict_next_words("有", 8);
    assert_eq!(you.first().map(|s| s.as_str()), Some("沒有"), "有->沒有 first, got {:?}", you);
    let self_pred = engine.predict_next_words("自己", 8);
    assert!(self_pred.iter().any(|w| w == "來"), "自己->來, got {:?}", self_pred);
    let practice = engine.predict_next_words("練習", 8);
    assert!(practice.iter().any(|w| w == "看看"), "練習->看看, got {:?}", practice);

    // Tail-2 fallback on multi-word committed phrase
    let tail_pred = engine.predict_next_words("明天去台北", 6);
    assert!(tail_pred.iter().any(|w| w == "車站"), "Expected tail-2 fallback 車站, got {:?}", tail_pred);

    // 2. Personal learned bigram takes #1 priority over curated defaults
    engine.commit_candidate_at("台北", 0, 1_000);
    engine.commit_candidate_at("大巨蛋", 0, 2_000);
    engine.commit_candidate_at("台北", 0, 3_000);
    engine.commit_candidate_at("大巨蛋", 0, 4_000);
    let personalized = engine.predict_next_words("台北", 6);
    assert_eq!(
        personalized.first().map(|s| s.as_str()),
        Some("大巨蛋"),
        "Personal bigram must take #1 slot, got {:?}",
        personalized
    );

    // 3. Actively forgotten word must never appear in next-word predictions
    assert!(engine.forget_candidate("車站"));
    let after_forget = engine.predict_next_words("台北", 8);
    assert!(!after_forget.iter().any(|w| w == "車站"), "Forgotten word must be excluded");

    // 4. Private mode strictly suppresses next-word predictions
    engine.set_private_mode(true);
    assert!(engine.predict_next_words("台北", 8).is_empty());
}

/// Phase 5: 41-key illegal missing-medial remediation (e.g. ㄐㄢ -> ㄐㄧㄢ, ㄒㄤ -> ㄒㄧㄤ),
/// expanded safe 41-key abbreviations, and zero-allocation reusable ZHB1 buffer parity.
#[test]
fn test_phase5_missing_medial_expanded_abbrev_and_reusable_binary_buf() {
    let lex = load_real_lexicon();
    let mut engine = DecoderEngine::new(Arc::clone(&lex), LayoutId::Daqian41);

    // 1. Missing-medial rescue on strictly illegal palatal + final (ㄐㄢ -> ㄐㄧㄢ)
    for ch in "ㄐㄢ".chars() {
        engine.push_exact_symbol(char_to_sym(ch).unwrap());
    }
    let snap = engine.snapshot(1, 12);
    assert!(
        snap.candidates.iter().any(|c| matches!(c.text.as_str(), "見" | "建" | "間" | "件" | "健" | "簡")),
        "Expected missing-medial rescue for ㄐㄢ -> ㄐㄧㄢ, got {:?}",
        snap.candidates.iter().map(|c| &c.text).collect::<Vec<_>>()
    );

    // Missing-medial rescue on ㄒㄤ -> ㄒㄧㄤ
    engine.clear();
    for ch in "ㄒㄤ".chars() {
        engine.push_exact_symbol(char_to_sym(ch).unwrap());
    }
    let snap_xiang = engine.snapshot(2, 12);
    assert!(
        snap_xiang.candidates.iter().any(|c| matches!(c.text.as_str(), "想" | "像" | "向" | "相" | "鄉" | "香")),
        "Expected missing-medial rescue for ㄒㄤ -> ㄒㄧㄤ, got {:?}",
        snap_xiang.candidates.iter().map(|c| &c.text).collect::<Vec<_>>()
    );

    // 2. Expanded safe 41-key abbreviations (ㄅㄎㄑ -> 不客氣, ㄉㄧㄒ -> 等一下, ㄐㄆ -> 鍵盤)
    for (abbr, expected) in [("ㄅㄎㄑ", "不客氣"), ("ㄉㄧㄒ", "等一下"), ("ㄐㄆ", "鍵盤")] {
        engine.clear();
        for ch in abbr.chars() {
            engine.push_exact_symbol(char_to_sym(ch).unwrap());
        }
        let s = engine.snapshot(3, 12);
        assert!(
            s.candidates.iter().any(|c| c.text == expected),
            "Expected 41-key abbreviation {abbr} -> {expected}, got {:?}",
            s.candidates.iter().map(|c| &c.text).collect::<Vec<_>>()
        );
    }

    // 3. Reusable ZHB1 binary buffer produces byte-for-byte identical output across repeated calls
    let mut reuse_buf = Vec::with_capacity(64);
    let snap_a = engine.snapshot(42, 12);
    crate::snapshot_into_binary(&snap_a, &mut reuse_buf);
    assert_eq!(reuse_buf, crate::snapshot_to_binary(&snap_a));

    engine.clear();
    for ch in "ㄐㄧㄣㄊㄧㄢ".chars() {
        engine.push_exact_symbol(char_to_sym(ch).unwrap());
    }
    let snap_b = engine.snapshot(43, 12);
    crate::snapshot_into_binary(&snap_b, &mut reuse_buf);
    assert_eq!(reuse_buf, crate::snapshot_to_binary(&snap_b));

    // 4. Zero-copy BOS/EOS/skip-bigram lookups never panic even on older v2 lexicons
    let _ = lex.bos_bonus("我");
    let _ = lex.eos_bonus("嗎");
    let _ = lex.skip_bigram_bonus("不", "了");
}


