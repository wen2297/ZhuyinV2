use crate::decoder::{DecoderEngine, MAX_BEAM_NODES};
use crate::layout::{compute_collision_metrics, LayoutId, LayoutMap};
use crate::lexicon::StaticLexicon;
use crate::personal_lexicon::PersonalLexicon;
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

/// Feed space-separated readings into engine as fuzzy keys.
/// `anchor_indices`: optional slice of 0-based syllable indices where explicit tone anchors are pressed;
/// if `all_tones` is true, explicit tone anchors are pressed on every syllable.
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

#[test]
fn test_lexicon_v2_header_and_bigrams() {
    let lex = load_real_lexicon();
    assert_eq!(lex.version(), 2);
    assert!(lex.bigram_count() >= 500, "Expected >= 500 collision bigrams");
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

    for m in [&d11, &n10, &o9] {
        assert!(m.symbol_coverage_ok);
        assert_eq!(m.total_syllables, 412);
    }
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

/// Phase 2 Golden Regression Suite: 46 real Taiwan colloquial test cases covering:
/// - 2-4 char toneless modern Taiwan terms (20 cases)
/// - 6-12 char long sentences with 0-2 tone anchors (10 cases)
/// - Taiwan homophone collision Bigram contexts: 再/在, 得/的/地, 做/作, 已/以, 那/哪, 應/因 (12 cases)
/// - 「不」 dual-tone sandhi variants (4 cases)
#[test]
fn test_taiwan_colloquial_golden_regression_46_cases() {
    let lex = load_real_lexicon();
    let mut engine = DecoderEngine::new(lex, LayoutId::Daqian11);

    // Group A: 20 toneless 2-4 char modern Taiwan terms (zero tone keys pressed)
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

    // Group B: 10 long Taiwan sentences (6-14 chars) with 0-2 tone anchors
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

    // Group C: 12 Taiwan homophone collision Bigram cases (再/在, 得/的/地, 做/作, 已/以, 那/哪, 應/因)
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

    // Group D: 4 「不」 dual-tone sandhi cases (both tone 2 ㄅㄨˊ and tone 4 ㄅㄨˋ must decode identically)
    let bu_sandhi_cases: [(&str, &str, &str); 4] = [
        ("不要", "ㄅㄨˊ ㄧㄠˋ", "ㄅㄨˋ ㄧㄠˋ"),
        ("不錯", "ㄅㄨˊ ㄘㄨㄛˋ", "ㄅㄨˋ ㄘㄨㄛˋ"),
        ("不是", "ㄅㄨˊ ㄕˋ", "ㄅㄨˋ ㄕˋ"),
        ("不會", "ㄅㄨˊ ㄏㄨㄟˋ", "ㄅㄨˋ ㄏㄨㄟˋ"),
    ];

    let mut total_cases = 0usize;
    let mut passed_cases = 0usize;
    let mut failures: Vec<String> = Vec::new();

    for (expected, reading) in short_modern_cases {
        total_cases += 1;
        engine.clear();
        feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, reading, false, &[]);
        let snap = engine.snapshot(total_cases as u64, 12);
        let got = snap.candidates.first().map(|c| c.text.as_str()).unwrap_or("");
        if got == expected {
            passed_cases += 1;
        } else {
            failures.push(format!("[Short] expected={expected}, got={got}, top5={:?}",
                snap.candidates.iter().take(5).map(|c| &c.text).collect::<Vec<_>>()));
        }
    }

    for (expected, reading, anchors) in long_sentence_cases {
        total_cases += 1;
        engine.clear();
        feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, reading, false, anchors);
        let snap = engine.snapshot(total_cases as u64, 12);
        assert!(engine.max_observed_beam_width() <= MAX_BEAM_NODES && MAX_BEAM_NODES <= 170);
        let got = snap.candidates.first().map(|c| c.text.as_str()).unwrap_or("");
        if got == expected {
            passed_cases += 1;
        } else {
            failures.push(format!("[Long] expected={expected}, got={got}, top5={:?}",
                snap.candidates.iter().take(5).map(|c| &c.text).collect::<Vec<_>>()));
        }
    }

    for (expected, reading, anchors) in bigram_homophone_cases {
        total_cases += 1;
        engine.clear();
        feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, reading, false, anchors);
        let snap = engine.snapshot(total_cases as u64, 12);
        let got = snap.candidates.first().map(|c| c.text.as_str()).unwrap_or("");
        if got == expected {
            passed_cases += 1;
        } else {
            failures.push(format!("[Bigram] expected={expected}, got={got}, top5={:?}",
                snap.candidates.iter().take(5).map(|c| &c.text).collect::<Vec<_>>()));
        }
    }

    for (expected, tone2_reading, tone4_reading) in bu_sandhi_cases {
        total_cases += 1;
        engine.clear();
        feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, tone2_reading, true, &[]);
        let got2 = engine
            .snapshot(total_cases as u64, 8)
            .candidates
            .first()
            .map(|c| c.text.clone())
            .unwrap_or_default();

        engine.clear();
        feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, tone4_reading, true, &[]);
        let got4 = engine
            .snapshot(total_cases as u64, 8)
            .candidates
            .first()
            .map(|c| c.text.clone())
            .unwrap_or_default();

        if got2 == expected && got4 == expected {
            passed_cases += 1;
        } else {
            failures.push(format!(
                "[BuSandhi] expected={expected}, got(ㄅㄨˊ)={got2}, got(ㄅㄨˋ)={got4}"
            ));
        }
    }

    println!(
        "Taiwan Golden Regression Suite: {passed_cases}/{total_cases} passed ({:.1}%)",
        (passed_cases as f64) * 100.0 / (total_cases as f64)
    );
    assert!(total_cases >= 40, "Must have at least 40 golden tests");
    assert!(
        failures.is_empty(),
        "Golden regression failures ({}):\n{}",
        failures.len(),
        failures.join("\n")
    );
}

#[test]
fn test_heterophone_discount_protection() {
    let lex = load_real_lexicon();
    let mut engine = DecoderEngine::new(lex, LayoutId::Daqian11);

    // ㄉㄧˋ should prioritize 地/第/帝, NOT rare heterophone reading of 的
    engine.clear();
    feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, "ㄉㄧˋ", true, &[]);
    let top = &engine.snapshot(1, 5).candidates[0].text;
    assert_ne!(top, "的", "Rare heterophone reading ㄉㄧˋ of 的 must be discounted");

    // ㄎㄨㄞˋ should prioritize 快/塊, NOT rare heterophone reading of 會
    engine.clear();
    feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, "ㄎㄨㄞˋ", true, &[]);
    let top2 = &engine.snapshot(2, 5).candidates[0].text;
    assert_ne!(top2, "會", "Rare heterophone reading ㄎㄨㄞˋ of 會 must be discounted");
}

#[test]
fn test_personal_lexicon_learning_decay_forget_and_json_roundtrip() {
    let lex = load_real_lexicon();
    let mut engine = DecoderEngine::new(lex, LayoutId::Daqian11);

    // 1. Personal learning promotes a lower-ranked valid homophone phrase
    // Type ㄐㄧㄣ ㄊㄧㄢ -> default top1 is 今天; learn 「金天」 or 「介面」 vs homophone
    // Let's use ㄗㄞˋ ㄐㄧㄚ (在家 vs 再加): commit 「再加」 3 times to test personal learning promotion
    engine.clear();
    feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, "ㄗㄞˋ ㄐㄧㄚ", true, &[]);
    let initial_top = engine.snapshot(1, 10).candidates[0].text.clone();
    assert_eq!(initial_top, "在家");

    // Record 「再加」 repeatedly in personal lexicon
    for _ in 0..4 {
        engine.personal_lexicon_mut().record_commit("再加");
    }
    let boost_fresh = engine.personal_lexicon().effective_boost("再加");
    assert!(boost_fresh > 1500, "Freshly learned word should have strong boost: {boost_fresh}");

    // 2. Logical-clock decay reduces boost over many commits
    engine.personal_lexicon_mut().advance_clock(600);
    let boost_decayed = engine.personal_lexicon().effective_boost("再加");
    assert!(
        boost_decayed < boost_fresh / 2,
        "Personal boost must decay over logical clock: fresh={boost_fresh}, decayed={boost_decayed}"
    );

    // 3. Long-press forget / exclusion removes word from candidates permanently
    engine.clear();
    feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, "ㄧㄡ ㄏㄨㄚˋ", false, &[]);
    assert_eq!(engine.snapshot(2, 8).candidates[0].text, "優化");
    assert!(engine.forget_candidate("優化"));
    let after_forget = engine.snapshot(3, 12);
    assert!(
        !after_forget.candidates.iter().any(|c| c.text == "優化"),
        "Forgotten word 優化 must be excluded from candidates"
    );

    // 4. JSON export & import round-trip preserves entries, clock, and exclusions
    let exported = engine.export_personal_json();
    let mut restored = PersonalLexicon::new();
    let imported_count = restored.import_json(&exported, true).expect("JSON import failed");
    assert!(imported_count >= 2);
    assert!(restored.is_excluded("優化"));
    assert_eq!(restored.logical_clock(), engine.personal_lexicon().logical_clock());

    // 5. Private mode blocks learning & forgetting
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

    // Cross-sentence Bigram via left_context:
    // Left context ends with "明天" -> typing ㄗㄞˋ ㄕㄨㄛ favours "再說"
    engine.set_left_context("我們明天");
    feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, "ㄗㄞˋ ㄕㄨㄛ", true, &[]);
    assert_eq!(engine.snapshot(1, 8).candidates[0].text, "再說");

    // Left context ends with "慢慢" -> typing ㄉㄜ˙ favours "地"
    engine.clear();
    engine.set_left_context("他走得很慢慢");
    feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, "ㄉㄜ˙", true, &[]);
    let snap_de = engine.snapshot(2, 6);
    assert_eq!(
        snap_de.candidates[0].text, "地",
        "Left context '慢慢' should promote 地 for ㄉㄜ˙, got {:?}",
        snap_de.candidates.iter().take(4).map(|c| &c.text).collect::<Vec<_>>()
    );
}

#[test]
fn test_on_spot_edit_and_session_lock_persists_while_typing() {
    let lex = load_real_lexicon();
    let mut engine = DecoderEngine::new(lex, LayoutId::Daqian11);

    // Type 「今天」(6 keys in Daqian11)
    feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, "ㄐㄧㄣ ㄊㄧㄢ", false, &[]);
    let snap1 = engine.snapshot(1, 10);
    assert_eq!(snap1.candidates[0].text, "今天");
    assert!(!snap1.segments.is_empty());

    // User taps the segment [0..6) to edit on-spot and locks it to 「金天」
    assert!(engine.set_focus_span(0, 6));
    let focus_snap = engine.snapshot(2, 12);
    assert_eq!(focus_snap.focus_start, Some(0));
    assert_eq!(focus_snap.focus_end, Some(6));
    assert!(!focus_snap.candidates.is_empty());

    assert!(engine.lock_span(0, 6, "金天", "ㄐㄧㄣ ㄊㄧㄢ"));
    // Continue typing 「晚上」 after the locked span
    feed_fuzzy_with_anchors(&mut engine, LayoutId::Daqian11, "ㄨㄢˇ ㄕㄤˋ", false, &[]);
    let snap_after = engine.snapshot(3, 10);
    assert_eq!(
        snap_after.candidates[0].text, "金天晚上",
        "Locked segment '金天' must NOT be overwritten when continuing to type!"
    );
    assert!(snap_after.segments[0].locked);
    assert_eq!(snap_after.segments[0].text, "金天");
}

#[test]
fn test_conservative_adjacent_key_correction_at_slot_4() {
    let lex = load_real_lexicon();
    let mut engine = DecoderEngine::new(lex, LayoutId::Daqian11);

    // Real key sequence for 「演算法」 (ㄧㄢˇ ㄙㄨㄢˋ ㄈㄚˇ) in Daqian11:
    // ㄧ(6) ㄢ(3) ㄙ(9) ㄨ(9) ㄢ(3) ㄈ(0) ㄚ(1) -> "6399301"
    // Introduce 1 adjacent key slip: '0' slipped to adjacent 'v' -> "63993v1"
    for b in b"63993v1" {
        assert!(engine.push_fuzzy_key(*b));
    }
    let snap = engine.snapshot(1, 10);
    let corr_pos = snap
        .candidates
        .iter()
        .position(|c| c.is_correction && c.text == "演算法");
    assert_eq!(
        corr_pos,
        Some(3.min(snap.candidates.len() - 1)),
        "Conservative adjacent-key correction for 演算法 should appear strictly at slot #4 (index 3); got {:?}",
        snap.candidates
            .iter()
            .enumerate()
            .map(|(i, c)| (i, &c.text, c.is_correction))
            .collect::<Vec<_>>()
    );
}

#[test]
fn test_mixed_fuzzy_exact_and_other_layouts() {
    let lex = load_real_lexicon();

    let mut engine = DecoderEngine::new(Arc::clone(&lex), LayoutId::Daqian11);
    engine.push_exact_char('ㄧ');
    engine.push_fuzzy_key(b'8');
    engine.push_exact_char('ㄏ');
    engine.push_fuzzy_key(b'9');
    engine.push_fuzzy_key(b'1');
    engine.push_tone(4);
    let snap = engine.snapshot(42, 8);
    assert_eq!(snap.candidates[0].text, "優化");

    let json = snapshot_to_json(&snap);
    assert!(json.contains("\"text\":\"優化\""));
    assert!(json.contains("\"segments\":["));

    for layout in [LayoutId::Nokia10, LayoutId::Orthogonal9] {
        engine.set_layout(layout);
        engine.clear();
        feed_fuzzy_with_anchors(&mut engine, layout, "ㄧㄡ ㄏㄨㄚˋ", true, &[]);
        assert_eq!(engine.snapshot(1, 5).candidates[0].text, "優化");
    }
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
            let snap = engine.snapshot((iter * 100 + i) as u64, 16);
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
        "Phase 2 Keystroke decode latency ({} samples): avg={:.2} ms ({:.0} us), p95={:.2} ms, max={:.2} ms",
        keystroke_us.len(),
        avg_us / 1000.0,
        avg_us,
        p95_us as f64 / 1000.0,
        max_us as f64 / 1000.0
    );
    assert!(
        avg_us < 20_000.0,
        "Average per-keystroke latency exceeded 20ms: {:.2}ms",
        avg_us / 1000.0
    );
}
