use crate::layout::{adjacent_symbols_41, LayoutId, LayoutMap};
use crate::lexicon::{LexiconEntry, StaticLexicon};
use crate::personal_lexicon::{
    current_time_ms, is_learnable_word, PersonalLexicon, REVERT_WINDOW_MS,
};
use crate::phonology::{
    char_to_sym, is_final, is_initial, is_medial, sym_to_char, tone_to_char, PhonologyTable,
    ALL_SYMBOLS_MASK, INITIALS_MASK, NONE_SYM,
};
use crate::syllables_data::SYLLABLES;
use std::collections::{HashMap, HashSet};
use std::sync::Arc;

/// FxHash (rustc-hash algorithm): fast non-cryptographic hasher for internal
/// hot-path maps keyed by short word strings. SipHash dominated several
/// per-keystroke maps; keys here are never attacker-controlled.
#[derive(Default)]
struct FxHasher {
    hash: u64,
}
const FX_SEED: u64 = 0x51_7c_c1_b7_27_22_0a_95;
impl FxHasher {
    #[inline]
    fn add(&mut self, word: u64) {
        self.hash = (self.hash.rotate_left(5) ^ word).wrapping_mul(FX_SEED);
    }
}
impl std::hash::Hasher for FxHasher {
    #[inline]
    fn finish(&self) -> u64 {
        self.hash
    }
    #[inline]
    fn write(&mut self, bytes: &[u8]) {
        let mut chunks = bytes.chunks_exact(8);
        for c in &mut chunks {
            self.add(u64::from_le_bytes(c.try_into().unwrap()));
        }
        let rem = chunks.remainder();
        if !rem.is_empty() {
            let mut buf = [0u8; 8];
            buf[..rem.len()].copy_from_slice(rem);
            self.add(u64::from_le_bytes(buf));
        }
    }
    #[inline]
    fn write_u8(&mut self, n: u8) { self.add(n as u64); }
    #[inline]
    fn write_u16(&mut self, n: u16) { self.add(n as u64); }
    #[inline]
    fn write_u32(&mut self, n: u32) { self.add(n as u64); }
    #[inline]
    fn write_u64(&mut self, n: u64) { self.add(n); }
    #[inline]
    fn write_usize(&mut self, n: usize) { self.add(n as u64); }
}
type FxBuildHasher = std::hash::BuildHasherDefault<FxHasher>;
type FxHashMap<K, V> = HashMap<K, V, FxBuildHasher>;
type FxHashSet<T> = HashSet<T, FxBuildHasher>;

/// Tightened hard upper bound for incremental Beam Search states per step (spec: <= 170).
pub const MAX_BEAM_NODES: usize = 96;
/// Maximum syllables in a single lexicon phrase lookup.
pub const MAX_PHRASE_SYLLABLES: usize = 8;
/// Maximum composing tokens in a single session buffer.
pub const MAX_COMPOSING_TOKENS: usize = 64;
/// Converged adaptive left context window (~6 CJK chars) balancing cross-sentence Bigram
/// coherence against stale distant-text noise.
pub const MAX_LEFT_CONTEXT_CHARS: usize = 6;
/// Maximum active Trie walk prefixes kept per token position.
const MAX_TRIE_STATES_PER_POS: usize = 112;
/// Maximum lexicon entries expanded per Trie node in the DAG.
/// 8 (was 5): at 5, common-but-not-top-5 homophones like 喝 (ㄏㄜ, rank 7)
/// never entered the DP, so no bigram could ever rescue 喝咖啡 over 和咖啡.
const MAX_ENTRIES_PER_NODE_DP: usize = 8;
/// Maximum DAG edges kept per ending position for Yen's K-Shortest Path.
const MAX_DAG_EDGES_PER_POS: usize = 32;
/// Bonus when an explicit tone anchor matches a lexicon entry.
const EXPLICIT_TONE_BONUS: i32 = 140;
/// Nine-grid spatial span floor relative to the best span ending at the same
/// position: syllables needing neighbor-key substitutions on every token at
/// deep-edge penalties are dropped before DP, bounding lattice width. The
/// primary-key path always survives (its log-prob is the reference).
const SPATIAL_KEY_SPAN_RELATIVE_FLOOR: i32 = -1600;

/// Tunable decoding parameters (milli-log10 units unless noted).
///
/// Defaults are the shipped values; the offline eval tool sweeps these
/// (`eval_decoder --boundary/--length-comp/--trusted/--bigram-scale`) on a
/// dev split and reports the held-out split, so parameter choices are
/// measured rather than guessed. Production code uses `Default`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct DecoderParams {
    /// Word boundary penalty to favor genuine multi-char phrases.
    pub word_boundary_penalty: i32,
    /// Unigram word-length compensation per extra syllable
    /// (McBopomofo 2.7^(len - 1) => log10(2.7) * 1000 ≈ 431).
    pub phrase_length_compensation_per_syl: i32,
    /// Trusted Dictionary Hit bonus when the full key sequence directly
    /// hits a high-frequency phrase.
    pub trusted_dict_hit_bonus: i32,
    /// High-frequency unigram score floor for Trusted Dictionary Hit.
    pub trusted_dict_score_floor: i32,
    /// Bigram bonus scale in permille (1000 = as stored in the lexicon).
    pub bigram_scale_permille: i32,
    /// Personal bigram (prev -> next) bonus scale in permille.
    /// 0 disables personal-bigram scoring (learning still records);
    /// used by the replay ablation to isolate its effect.
    pub personal_bigram_scale_permille: i32,
    /// Spatial (mistouch) log-prob weight in permille for 41-key lattice
    /// decoding. 1000 = as emitted by the touch model; lower lets the LM
    /// rescue edge touches more aggressively. Swept by spatial_sim.
    pub spatial_scale_permille: i32,
}

impl Default for DecoderParams {
    fn default() -> Self {
        Self {
            word_boundary_penalty: 520,
            phrase_length_compensation_per_syl: 431,
            trusted_dict_hit_bonus: 720,
            trusted_dict_score_floor: -3600,
            bigram_scale_permille: 1000,
            personal_bigram_scale_permille: 1000,
            spatial_scale_permille: 1000,
        }
    }
}
/// Heavy penalty for isolated / tone-mismatched fallback paths so anchored paths always dominate.
const TONE_MISMATCH_PENALTY: i32 = 4500;
/// Recurrence boost when a multi-char word reappears within the adaptive left context window.
const RECURRENCE_BOOST: i32 = 360;
/// High-frequency score floor required for conservative single-key adjacent typo correction.
const CORRECTION_HIGH_FREQ_FLOOR: i32 = -3650;
/// Maximum number of Yen's K-Shortest Path full-sentence candidates extracted (spec: K <= 8).
const YEN_K_PATHS: usize = 5;

/// Safe Super-Zhuyin initial abbreviations — STRICTLY enabled ONLY in 41-key mode (`Daqian41`).
/// Strictly disabled in all nine-grid modes to avoid polluting fuzzy keystrokes.
const ABBREV_41KEY: [(&str, &str, &str); 68] = [
    ("ㄋㄏ", "你好", "ㄋㄧˇ ㄏㄠˇ"),
    ("ㄅㄓㄉ", "不知道", "ㄅㄨˋ ㄓ ㄉㄠˋ"),
    ("ㄇㄍㄒ", "沒關係", "ㄇㄟˊ ㄍㄨㄢ ㄒㄧ"),
    ("ㄅㄏㄧㄙ", "不好意思", "ㄅㄨˋ ㄏㄠˇ ㄧˋ ㄙ˙"),
    ("ㄕㄇ", "什麼", "ㄕㄜˊ ㄇㄜ˙"),
    ("ㄗㄇ", "怎麼", "ㄗㄣˇ ㄇㄜ˙"),
    ("ㄗㄇㄅ", "怎麼辦", "ㄗㄣˇ ㄇㄜ˙ ㄅㄢˋ"),
    ("ㄇㄨㄊ", "沒問題", "ㄇㄟˊ ㄨㄣˋ ㄊㄧˊ"),
    ("ㄎㄧ", "可以", "ㄎㄜˇ ㄧˇ"),
    ("ㄒㄒ", "謝謝", "ㄒㄧㄝˋ ㄒㄧㄝ˙"),
    ("ㄉㄅㄑ", "對不起", "ㄉㄨㄟˋ ㄅㄨˋ ㄑㄧˇ"),
    ("ㄧㄍ", "應該", "ㄧㄥ ㄍㄞ"),
    ("ㄧㄨ", "因為", "ㄧㄣ ㄨㄟˋ"),
    ("ㄐㄊ", "今天", "ㄐㄧㄣ ㄊㄧㄢ"),
    ("ㄇㄊ", "明天", "ㄇㄧㄥˊ ㄊㄧㄢ"),
    ("ㄗㄊ", "昨天", "ㄗㄨㄛˊ ㄊㄧㄢ"),
    ("ㄨㄕ", "晚上", "ㄨㄢˇ ㄕㄤˋ"),
    ("ㄊㄅ", "台北", "ㄊㄞˊ ㄅㄟˇ"),
    ("ㄊㄨ", "台灣", "ㄊㄞˊ ㄨㄢ"),
    ("ㄕㄐ", "手機", "ㄕㄡˇ ㄐㄧ"),
    ("ㄅㄎㄑ", "不客氣", "ㄅㄨˊ ㄎㄜˋ ㄑㄧˋ"),
    ("ㄇㄅㄈ", "沒辦法", "ㄇㄟˊ ㄅㄢˋ ㄈㄚˇ"),
    ("ㄇㄕㄇ", "沒什麼", "ㄇㄟˊ ㄕㄜˊ ㄇㄜ˙"),
    ("ㄉㄧㄒ", "等一下", "ㄉㄥˇ ㄧˊ ㄒㄧㄚˋ"),
    ("ㄓㄉㄇ", "真的嗎", "ㄓㄣ ㄉㄜ˙ ㄇㄚ˙"),
    ("ㄓㄉ", "知道", "ㄓ ㄉㄠˋ"),
    ("ㄅㄏ", "不會", "ㄅㄨˊ ㄏㄨㄟˋ"),
    ("ㄎㄋ", "可能", "ㄎㄜˇ ㄋㄥˊ"),
    ("ㄐㄉ", "覺得", "ㄐㄩㄝˊ ㄉㄜ˙"),
    ("ㄒㄗ", "現在", "ㄒㄧㄢˋ ㄗㄞˋ"),
    ("ㄨㄇ", "我們", "ㄨㄛˇ ㄇㄣ˙"),
    ("ㄋㄇ", "你們", "ㄋㄧˇ ㄇㄣ˙"),
    ("ㄊㄇ", "他們", "ㄊㄚ ㄇㄣ˙"),
    ("ㄗㄐ", "自己", "ㄗˋ ㄐㄧˇ"),
    ("ㄉㄐ", "大家", "ㄉㄚˋ ㄐㄧㄚ"),
    ("ㄏㄒ", "好像", "ㄏㄠˇ ㄒㄧㄤˋ"),
    ("ㄑㄕ", "其實", "ㄑㄧˊ ㄕˊ"),
    ("ㄖㄍ", "如果", "ㄖㄨˊ ㄍㄨㄛˇ"),
    ("ㄙㄧ", "所以", "ㄙㄨㄛˇ ㄧˇ"),
    ("ㄉㄕ", "但是", "ㄉㄢˋ ㄕˋ"),
    ("ㄅㄍ", "不過", "ㄅㄨˊ ㄍㄨㄛˋ"),
    ("ㄏㄕ", "還是", "ㄏㄞˊ ㄕˋ"),
    ("ㄖㄏ", "然後", "ㄖㄢˊ ㄏㄡˋ"),
    ("ㄅㄧ", "不要", "ㄅㄨˊ ㄧㄠˋ"),
    ("ㄅㄧㄉ", "不一定", "ㄅㄨˋ ㄧˊ ㄉㄧㄥˋ"),
    ("ㄧㄉ", "一定", "ㄧˊ ㄉㄧㄥˋ"),
    ("ㄇㄧ", "沒有", "ㄇㄟˊ ㄧㄡˇ"),
    ("ㄓㄧ", "這樣", "ㄓㄜˋ ㄧㄤˋ"),
    ("ㄋㄧ", "那樣", "ㄋㄚˋ ㄧㄤˋ"),
    ("ㄍㄐ", "感覺", "ㄍㄢˇ ㄐㄩㄝˊ"),
    ("ㄨㄊ", "問題", "ㄨㄣˋ ㄊㄧˊ"),
    ("ㄈㄈ", "方法", "ㄈㄤ ㄈㄚˇ"),
    ("ㄒㄊ", "系統", "ㄒㄧˋ ㄊㄨㄥˇ"),
    ("ㄕㄉ", "設定", "ㄕㄜˋ ㄉㄧㄥˋ"),
    ("ㄍㄒ", "更新", "ㄍㄥ ㄒㄧㄣ"),
    ("ㄐㄇ", "介面", "ㄐㄧㄝˋ ㄇㄧㄢˋ"),
    ("ㄔㄎ", "觸控", "ㄔㄨˋ ㄎㄨㄥˋ"),
    ("ㄅㄈ", "備份", "ㄅㄟˋ ㄈㄣˋ"),
    ("ㄔㄕ", "超商", "ㄔㄠ ㄕㄤ"),
    ("ㄉㄋ", "電腦", "ㄉㄧㄢˋ ㄋㄠˇ"),
    ("ㄐㄆ", "鍵盤", "ㄐㄧㄢˋ ㄆㄢˊ"),
    ("ㄍㄗ", "工作", "ㄍㄨㄥ ㄗㄨㄛˋ"),
    ("ㄍㄙ", "公司", "ㄍㄨㄥ ㄙ"),
    ("ㄆㄧ", "朋友", "ㄆㄥˊ ㄧㄡˇ"),
    ("ㄐㄔ", "檢查", "ㄐㄧㄢˇ ㄔㄚˊ"),
    ("ㄑㄖ", "確認", "ㄑㄩㄝˋ ㄖㄣˋ"),
    ("ㄊㄌ", "討論", "ㄊㄠˇ ㄌㄨㄣˋ"),
    ("ㄐㄏ", "計畫", "ㄐㄧˋ ㄏㄨㄚˋ"),
];

/// Single spatial candidate from a 41-key non-SUC touch point (primary key + up to 3 physical neighbors).
/// `log_prob_milli` is normalized in milli-log10 (`0` for top/center key, `<= 0` for neighbors).
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub struct SpatialChoice {
    pub sym_id: u8,
    pub log_prob_milli: i16,
}

/// Single spatial candidate from a nine-grid edge touch point (primary fuzzy
/// key + up to 3 immediate physical neighbor keys). `log_prob_milli` is
/// normalized in milli-log10 (`0` for the closest key center, `<= 0` else).
/// Nine-grid keys are large, so the UI only emits a distribution for edge
/// landings; center (25% SUC anchor) taps stay plain `FuzzyKey`.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub struct SpatialKeyChoice {
    pub key_byte: u8,
    pub log_prob_milli: i16,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum InputToken {
    /// Fuzzy nine-grid key byte ('1'..'9', '0', 'v').
    FuzzyKey(u8),
    /// Exact Bopomofo symbol ID (0..37) — used for 25% SUC center taps and deterministic 41-key input.
    ExactSymbol(u8),
    /// 41-key non-SUC spatial touch distribution: primary symbol + up to 3 immediate physical neighbors
    /// with 2D normalized Gaussian spatial log-probabilities for joint Spatial × LM lattice decoding.
    Spatial41 {
        primary: u8,
        choices: [SpatialChoice; 4],
        count: u8,
    },
    /// Nine-grid edge touch distribution: primary fuzzy key + up to 3 immediate
    /// physical neighbor keys with 2D Gaussian spatial log-probabilities for
    /// joint Spatial × LM lattice decoding. Each symbol belongs to exactly one
    /// key per layout, so a syllable's spatial log-prob is the exact sum of
    /// its symbols' key log-probs.
    SpatialKey {
        primary: u8,
        choices: [SpatialKeyChoice; 4],
        count: u8,
    },
    /// Explicit tone anchor (1=一, 2=二ˊ, 3=三ˇ, 4=四ˋ, 5=輕˙).
    Tone(u8),
}

impl InputToken {
    #[inline]
    pub fn primary_symbol(self) -> Option<u8> {
        match self {
            InputToken::ExactSymbol(sym) => Some(sym),
            InputToken::Spatial41 { primary, .. } => Some(primary),
            _ => None,
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct HeadSyllableOption {
    pub syllable_id: u16,
    pub text: String,
    pub end_token: usize,
    pub selected: bool,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ComposingSegment {
    pub text: String,
    pub reading: String,
    pub start_token: usize,
    pub end_token: usize,
    pub locked: bool,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Candidate {
    pub text: String,
    pub reading: String,
    /// Token index where this candidate's span starts. 0 for full-sentence
    /// and head candidates; > 0 for the first-unlocked-segment candidates
    /// offered after earlier segments were locked (batch 3 segment lock).
    pub start_token: usize,
    pub consumed_tokens: usize,
    pub score: i32,
    pub is_full_sentence: bool,
    pub is_correction: bool,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct DecodeSnapshot {
    pub session_id: u64,
    pub layout: LayoutId,
    /// Single-line primary Bopomofo reading (for 41-key mode: immutable raw typed symbols!).
    pub composing_reading: String,
    /// 37-bit mask of bright (phonologically valid) symbols for keycap dimming.
    pub dimming_mask: u64,
    /// 5-bit mask of valid tones (bits 0..4 => tones 1..5) for the trailing syllable.
    pub valid_tones_mask: u8,
    /// Active explicit tone at end of buffer (0 = none, 1..=5 = active tone).
    pub active_tone: u8,
    /// True when the trailing token completes a valid syllable/final and a tone key may follow
    /// (enables downward invisible touch extension of Row 1 tone keys in 41-key mode).
    pub expecting_tone: bool,
    /// Number of input tokens currently in the composing buffer.
    pub token_count: usize,
    /// Lingxi-style left sidebar exact first-syllable lock options (nine-grid mode only).
    pub head_syllables: Vec<HeadSyllableOption>,
    /// Segmented top path for on-spot composing edit and session lock display.
    pub segments: Vec<ComposingSegment>,
    /// Active on-spot edit focus span `[start, end)` if user tapped a composing segment.
    pub focus_start: Option<usize>,
    pub focus_end: Option<usize>,
    /// Immutable Top-K candidates following strict ranking & slot #4 correction rules.
    pub candidates: Vec<Candidate>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
struct SessionLock {
    start_token: usize,
    end_token: usize,
    text: String,
    reading: String,
}

#[derive(Clone, Copy, Debug)]
struct SylSpan {
    start: u16,
    syllable_id: u16,
    tone_filter: u8,
    tone_mismatch: bool,
    /// Cumulative 2D spatial log-probability (milli-log10, <= 0) for 41-key Spatial × LM lattice.
    spatial_log_prob: i32,
}

#[derive(Clone, Copy, Debug)]
struct TriePrefixState {
    phrase_start: u16,
    node_id: u32,
    syl_len: u8,
    syl_ids: [u16; MAX_PHRASE_SYLLABLES],
    req_tones: [u8; MAX_PHRASE_SYLLABLES],
    best_prefix_score: i32,
    tone_mismatch: bool,
    spatial_log_prob: i32,
}

#[derive(Clone, Debug)]
struct DagPhraseEdge {
    start: u16,
    end: u16,
    // Arc<str>: edges are cloned into beam nodes (<=10 expansions each) and
    // Yen paths; refcount clones replace two heap allocations per clone.
    text: Arc<str>,
    reading: Arc<str>,
    base_step_score: i32,
    raw_entry_score: i16,
    last_syllable_id: u16,
    locked: bool,
    tone_mismatch: bool,
}

#[derive(Clone, Debug)]
struct BeamNode {
    score: i32,
    prev_pos: u16,
    prev_beam_idx: u16,
    phrase_text: Arc<str>,
    reading: Arc<str>,
    last_syllable_id: u16,
    locked: bool,
    surface_hash: u64,
}

/// Lightweight head-candidate for snapshot Tier 2/3 bucketing: borrows the
/// lexicon text and defers `String` allocation (text + reading) until the
/// candidate is actually emitted. Bucketing previously materialized a full
/// `Candidate` (two heap strings) for every matching entry on every
/// keystroke, which dominated snapshot latency.
#[derive(Clone, Copy)]
struct HeadCandidate<'a> {
    text: &'a str,
    start_token: usize,
    syl_ids: [u16; MAX_PHRASE_SYLLABLES],
    syl_len: u8,
    tones_packed: u32,
    consumed_tokens: usize,
    score: i32,
}

impl HeadCandidate<'_> {
    fn materialize(&self, total_tokens: usize) -> Candidate {
        Candidate {
            text: self.text.to_string(),
            reading: DecoderEngine::format_phrase_reading(
                &self.syl_ids[..self.syl_len as usize],
                self.tones_packed,
            ),
            start_token: self.start_token,
            consumed_tokens: self.consumed_tokens,
            score: self.score,
            is_full_sentence: self.start_token == 0 && self.consumed_tokens == total_tokens,
            is_correction: false,
        }
    }
}

/// Yen candidate-path edge reference: into `dag_edges_to`, or into a small
/// synthetic side table for beam segments cut by the dedup cap.
#[derive(Clone, Copy)]
enum PathEdge {
    Dag(usize, usize), // (end_pos, edge_idx)
    Synthetic(usize),  // index into synthetics
}

/// Yen spur-DP node (module-level so the DP scratch buffer can be reused
/// across spur positions within one snapshot).
#[derive(Clone, Copy)]
struct SpurNode<'a> {
    score: i32,
    prev_pos: u16,
    prev_idx: u8,
    edge_idx: u16,
    last_word: &'a str,
}

#[derive(Clone, Copy, Debug)]
struct Deterministic41Syllable {
    start: usize,
    end: usize,
    syllable_id: u16,
    tone_filter: u8,
}

#[inline]
fn fnv1a_extend(mut hash: u64, bytes: &[u8]) -> u64 {
    for &b in bytes {
        hash ^= b as u64;
        hash = hash.wrapping_mul(0x100000001b3);
    }
    hash
}

/// Layer 3 stateful incremental decoding session supporting:
/// - Nine-grid fuzzy + exact decoding with Bigram DAG-DP, Yen's K-Shortest Path (K <= 8),
///   McBopomofo 2.7^(len-1) length compensation, Trusted Dictionary Hit gate, Lingxi head-syllable
///   lock, session locks, personal lexicon with decay & anti-pollution, and conservative slot-4 correction.
/// - 41-key standard Daqian dual pipeline: deterministic longest-valid-syllable segmentation for
///   exact/SUC taps, plus Weighted Syllable Lattice (`log P_SM + lambda * log P_LM`) joint decoding
///   for non-SUC edge taps, immutable raw composing display, safe Super-Zhuyin abbreviations,
///   and disordered syllable remediation.
pub struct DecoderEngine {
    lexicon: Arc<StaticLexicon>,
    phonology: &'static PhonologyTable,
    layout: LayoutMap,
    tokens: Vec<InputToken>,
    trie_states: Vec<Vec<TriePrefixState>>,
    beam: Vec<Vec<BeamNode>>,
    syl_spans_ending: Vec<Vec<SylSpan>>,
    dag_edges_to: Vec<Vec<DagPhraseEdge>>,
    /// Converged adaptive left context (up to 6 CJK chars).
    left_context: String,
    /// Precomputed trailing 1..=4 char slices of `left_context` (zero allocation in inner DP loops!).
    left_context_tails: [String; 4],
    /// Lingxi left-sidebar head-syllable lock `(syllable_id, end_token)` (nine-grid mode).
    head_syllable_lock: Option<(u16, usize)>,
    /// Locked token spans created via on-spot composing edit.
    locks: Vec<SessionLock>,
    /// Active on-spot edit focus span `[start, end)`.
    focus_span: Option<(usize, usize)>,
    /// Batch 3 in-place retype: while `Some(cursor)`, keystrokes insert at
    /// `cursor` inside the focused segment instead of appending at the end,
    /// and `focus_span == (segment_start, cursor)`. Other segments and
    /// locks shift but are never rewritten.
    focus_retype_cursor: Option<usize>,
    /// Privacy flag: disables personal learning, forgetting, and context in password/no-learn fields.
    private_mode: bool,
    personal: PersonalLexicon,
    /// Last committed word, for personal bigram (prev -> next) learning.
    /// Cleared by private mode, punctuation/non-CJK commits, and by an
    /// external left-context refresh that no longer ends with it.
    last_committed_word: Option<String>,
    /// Previous `last_committed_word` snapshot so 3-second backspace rollback restores the chain.
    prev_committed_word: Option<String>,
    /// Phase 3B: Incremental 41-key DP state (tracks whether current DP tables are spatial vs deterministic).
    dp_41_is_spatial: bool,
    /// Phase 3B: Cached deterministic 41-key syllables corresponding to current DP tables.
    dp_41_det_syls: Vec<Deterministic41Syllable>,
    params: DecoderParams,
}

impl DecoderEngine {
    pub fn new(lexicon: Arc<StaticLexicon>, layout_id: LayoutId) -> Self {
        let mut engine = Self {
            lexicon,
            phonology: PhonologyTable::global(),
            layout: LayoutMap::new(layout_id),
            tokens: Vec::with_capacity(MAX_COMPOSING_TOKENS),
            trie_states: Vec::with_capacity(MAX_COMPOSING_TOKENS + 1),
            beam: Vec::with_capacity(MAX_COMPOSING_TOKENS + 1),
            syl_spans_ending: Vec::with_capacity(MAX_COMPOSING_TOKENS + 1),
            dag_edges_to: Vec::with_capacity(MAX_COMPOSING_TOKENS + 1),
            left_context: String::new(),
            left_context_tails: [String::new(), String::new(), String::new(), String::new()],
            head_syllable_lock: None,
            locks: Vec::new(),
            focus_span: None,
            focus_retype_cursor: None,
            private_mode: false,
            personal: PersonalLexicon::new(),
            last_committed_word: None,
            prev_committed_word: None,
            dp_41_is_spatial: false,
            dp_41_det_syls: Vec::with_capacity(16),
            params: DecoderParams::default(),
        };
        engine.reset_memo_tables();
        engine
    }

    /// Pre-faults hot mmap lexicon pages (FST root, high-frequency syllables, and bigram index)
    /// into page cache off the UI thread so the very first keystroke has zero cold-start stutter.
    pub fn warm_up(&self) {
        let probe_syls = ["ㄊㄞ", "ㄅㄟ", "ㄨㄛ", "ㄋㄧ", "ㄐㄧㄣ", "ㄊㄧㄢ"];
        for syl in probe_syls {
            let mut syms = [NONE_SYM; 3];
            let mut k = 0;
            for ch in syl.chars() {
                if let Some(id) = char_to_sym(ch) {
                    if k < 3 {
                        syms[k] = id;
                        k += 1;
                    }
                }
            }
            let (init, med, fin) = match k {
                1 => (syms[0], NONE_SYM, NONE_SYM),
                2 => {
                    if is_initial(syms[0]) && is_medial(syms[1]) {
                        (syms[0], syms[1], NONE_SYM)
                    } else if is_initial(syms[0]) && is_final(syms[1]) {
                        (syms[0], NONE_SYM, syms[1])
                    } else {
                        (NONE_SYM, syms[0], syms[1])
                    }
                }
                _ => (syms[0], syms[1], syms[2]),
            };
            if let Some(sid) = self.phonology.lookup_syllable(init, med, fin) {
                if let Some(node) = self.lexicon.root_child(sid) {
                    let _ = self.lexicon.node_entry(node, 0);
                }
            }
        }
        let _ = self.lexicon.bigram_bonus("台北", "車站");
        let _ = self.lexicon.bigram_bonus("今天", "晚上");
    }

    /// Phase 4: Predict top-K next words following the most recently committed word/phrase.
    /// Priority: Personal learned bigrams > Curated Taiwan conversational table.
    /// Strictly suppressed in private/password fields and excludes forgotten words.
    pub fn predict_next_words(&self, prev_word: &str, top_k: usize) -> Vec<String> {
        if self.private_mode || top_k == 0 {
            return Vec::new();
        }
        let key = prev_word.trim();
        if key.is_empty() {
            return Vec::new();
        }
        let mut out: Vec<String> = Vec::with_capacity(top_k);
        let push_unique = |list: &mut Vec<String>, word: &str, personal: &PersonalLexicon| {
            if list.len() >= top_k || word.is_empty() || personal.is_excluded(word) {
                return;
            }
            if !list.iter().any(|existing| existing == word) {
                list.push(word.to_string());
            }
        };

        // 1. Personal learned bigrams for exact committed phrase (highest priority)
        for w in self.personal.predict_next_words(key, top_k) {
            push_unique(&mut out, &w, &self.personal);
        }
        // 1b. If a longer sentence was committed (e.g. "明天去台北"), also check last 2 chars
        let chars: Vec<char> = key.chars().collect();
        if out.len() < top_k && chars.len() > 2 {
            let tail2: String = chars[chars.len() - 2..].iter().collect();
            for w in self.personal.predict_next_words(&tail2, top_k) {
                push_unique(&mut out, &w, &self.personal);
            }
        }
        // 2. Curated Taiwan conversational follow-up table
        if out.len() < top_k {
            for &w in crate::next_word::curated_next_words(key) {
                push_unique(&mut out, w, &self.personal);
            }
        }
        out
    }

    fn reset_memo_tables(&mut self) {
        self.trie_states.clear();
        self.beam.clear();
        self.syl_spans_ending.clear();
        self.dag_edges_to.clear();
        self.dp_41_is_spatial = false;
        self.dp_41_det_syls.clear();

        self.trie_states.push(Vec::new());
        self.syl_spans_ending.push(Vec::new());
        self.dag_edges_to.push(Vec::new());
        self.beam.push(vec![BeamNode {
            score: 0,
            prev_pos: 0,
            prev_beam_idx: 0,
            phrase_text: Arc::from(""),
            reading: Arc::from(""),
            last_syllable_id: u16::MAX,
            locked: false,
            surface_hash: 0xcbf29ce484222325,
        }]);
    }

    fn rebuild_all_dp(&mut self) {
        let saved = std::mem::take(&mut self.tokens);
        self.reset_memo_tables();
        if self.layout.id.is_41_key() {
            self.tokens = saved;
            self.rebuild_41_key_dp();
        } else {
            for tok in saved {
                self.push_token_nine_grid(tok);
            }
        }
    }

    fn update_left_context_tails(&mut self) {
        for slot in &mut self.left_context_tails {
            slot.clear();
        }
        if self.private_mode || self.left_context.is_empty() {
            return;
        }
        let chars: Vec<char> = self.left_context.chars().collect();
        let n = chars.len();
        for len in 1..=4.min(n) {
            self.left_context_tails[len - 1] = chars[n - len..].iter().collect();
        }
    }

    pub fn set_layout(&mut self, layout_id: LayoutId) {
        if self.layout.id != layout_id {
            self.layout = LayoutMap::new(layout_id);
            self.locks.clear();
            self.head_syllable_lock = None;
            self.focus_span = None;
            self.focus_retype_cursor = None;
            self.rebuild_all_dp();
        }
    }

    pub fn layout_id(&self) -> LayoutId {
        self.layout.id
    }

    pub fn params(&self) -> DecoderParams {
        self.params
    }

    /// Override decoding parameters (offline eval sweep). Rebuilds the DP
    /// tables so an in-progress composition is rescored consistently.
    pub fn set_params(&mut self, params: DecoderParams) {
        if self.params != params {
            self.params = params;
            if !self.tokens.is_empty() {
                self.rebuild_all_dp();
            }
        }
    }

    pub fn set_private_mode(&mut self, enabled: bool) {
        self.private_mode = enabled;
        if enabled {
            self.left_context.clear();
            self.last_committed_word = None;
            self.update_left_context_tails();
        }
    }

    pub fn is_private_mode(&self) -> bool {
        self.private_mode
    }

    pub fn set_left_context(&mut self, text: &str) {
        if self.private_mode {
            self.left_context.clear();
            self.update_left_context_tails();
            return;
        }
        let chars: Vec<char> = text.chars().collect();
        let trimmed: String = if chars.len() > MAX_LEFT_CONTEXT_CHARS {
            chars[chars.len() - MAX_LEFT_CONTEXT_CHARS..]
                .iter()
                .collect()
        } else {
            text.to_string()
        };
        // Personal-bigram chain survives the post-commit left-context
        // refresh (editor text still ends with the word just committed);
        // any other external change (cursor move, punctuation, paste,
        // English) breaks the chain so we never learn a false transition.
        if let Some(last) = &self.last_committed_word {
            if !trimmed.ends_with(last.as_str()) {
                self.last_committed_word = None;
            }
        }
        if self.left_context != trimmed {
            self.left_context = trimmed;
            self.update_left_context_tails();
            if !self.tokens.is_empty() {
                self.rebuild_all_dp();
            }
        }
    }

    pub fn left_context(&self) -> &str {
        &self.left_context
    }

    pub fn personal_lexicon(&self) -> &PersonalLexicon {
        &self.personal
    }

    pub fn personal_lexicon_mut(&mut self) -> &mut PersonalLexicon {
        &mut self.personal
    }

    pub fn export_personal_json(&self) -> String {
        self.personal.export_json()
    }

    pub fn import_personal_json(&mut self, json: &str, replace: bool) -> Result<usize, String> {
        let count = self.personal.import_json(json, replace)?;
        if !self.tokens.is_empty() {
            self.rebuild_all_dp();
        }
        Ok(count)
    }

    pub fn forget_candidate(&mut self, text: &str) -> bool {
        if self.private_mode {
            return false;
        }
        let ok = self.personal.forget_word(text);
        if ok && !self.tokens.is_empty() {
            self.rebuild_all_dp();
        }
        ok
    }

    /// Lingxi left-sidebar action: lock (or toggle off) the exact starting syllable at token 0.
    pub fn lock_head_syllable(&mut self, syllable_id: u16, end_token: usize) -> bool {
        if self.layout.id.is_41_key() || end_token == 0 || end_token > self.tokens.len() {
            self.head_syllable_lock = None;
            return false;
        }
        if self.head_syllable_lock == Some((syllable_id, end_token)) {
            self.head_syllable_lock = None;
        } else if (syllable_id as usize) < SYLLABLES.len() {
            self.head_syllable_lock = Some((syllable_id, end_token));
        } else {
            return false;
        }
        self.focus_span = None;
        self.focus_retype_cursor = None;
        self.rebuild_all_dp();
        true
    }

    pub fn clear_head_syllable_lock(&mut self) {
        if self.head_syllable_lock.is_some() {
            self.head_syllable_lock = None;
            self.rebuild_all_dp();
        }
    }

    pub fn set_focus_span(&mut self, start_token: usize, end_token: usize) -> bool {
        self.focus_retype_cursor = None;
        if start_token < end_token && end_token <= self.tokens.len() {
            self.focus_span = Some((start_token, end_token));
            true
        } else {
            self.focus_span = None;
            false
        }
    }

    pub fn clear_focus_span(&mut self) {
        self.focus_span = None;
        self.focus_retype_cursor = None;
    }

    /// True while the user is retyping the focused segment in place.
    pub fn is_focus_retyping(&self) -> bool {
        self.focus_retype_cursor.is_some()
    }

    /// Shift locks starting at/after `from` by `delta` (retype insert/delete).
    fn shift_locks_from(&mut self, from: usize, delta: isize) {
        for lock in &mut self.locks {
            if lock.start_token >= from {
                lock.start_token = (lock.start_token as isize + delta).max(0) as usize;
                lock.end_token = (lock.end_token as isize + delta).max(0) as usize;
            }
        }
    }

    /// Insert one token at the focus-retype cursor. The first keystroke
    /// after tapping a segment replaces that segment's tokens wholesale;
    /// later keystrokes insert at the cursor. Locks overlapping the old
    /// segment are dropped (it is being rewritten); locks after it shift.
    /// Full DP rebuild: retype is a deliberate edit, not the typing hot
    /// path, and correctness of shifted spans beats incremental patching.
    fn focus_retype_insert(&mut self, tok: InputToken) -> bool {
        let Some((fs, fe)) = self.focus_span else {
            return false;
        };
        self.head_syllable_lock = None;
        match self.focus_retype_cursor {
            None => {
                if self.tokens.len() - (fe - fs) + 1 > MAX_COMPOSING_TOKENS {
                    return false;
                }
                self.locks
                    .retain(|l| l.end_token <= fs || l.start_token >= fe);
                let delta = 1isize - (fe - fs) as isize;
                self.shift_locks_from(fe, delta);
                self.tokens.splice(fs..fe, [tok]);
                self.focus_retype_cursor = Some(fs + 1);
                self.focus_span = Some((fs, fs + 1));
            }
            Some(cursor) => {
                if self.tokens.len() >= MAX_COMPOSING_TOKENS {
                    return false;
                }
                self.shift_locks_from(cursor, 1);
                self.tokens.insert(cursor, tok);
                self.focus_retype_cursor = Some(cursor + 1);
                self.focus_span = Some((fs, cursor + 1));
            }
        }
        self.rebuild_all_dp();
        true
    }

    /// Tone key during focus edit. Not retyping yet: retone the focused
    /// segment in place (replace its trailing tone token, or append one at
    /// its end) without touching other segments. Retyping: tone applies to
    /// the syllable just typed at the cursor.
    fn focus_apply_tone(&mut self, tone: u8) -> bool {
        let Some((fs, fe)) = self.focus_span else {
            return false;
        };
        self.head_syllable_lock = None;
        match self.focus_retype_cursor {
            None => {
                if fe > fs && matches!(self.tokens.get(fe - 1), Some(InputToken::Tone(_))) {
                    self.tokens[fe - 1] = InputToken::Tone(tone);
                } else {
                    if self.tokens.len() >= MAX_COMPOSING_TOKENS {
                        return false;
                    }
                    self.shift_locks_from(fe, 1);
                    self.tokens.insert(fe, InputToken::Tone(tone));
                    self.focus_span = Some((fs, fe + 1));
                }
                // A lock on exactly this span no longer matches its reading.
                self.locks
                    .retain(|l| !(l.start_token == fs && l.end_token >= fe));
            }
            Some(cursor) => {
                if cursor == fs {
                    return false;
                }
                if matches!(self.tokens.get(cursor - 1), Some(InputToken::Tone(_))) {
                    self.tokens[cursor - 1] = InputToken::Tone(tone);
                } else {
                    if self.tokens.len() >= MAX_COMPOSING_TOKENS {
                        return false;
                    }
                    self.shift_locks_from(cursor, 1);
                    self.tokens.insert(cursor, InputToken::Tone(tone));
                    self.focus_retype_cursor = Some(cursor + 1);
                    self.focus_span = Some((fs, cursor + 1));
                }
            }
        }
        self.rebuild_all_dp();
        true
    }

    /// Backspace during focus edit: deletes inside the focused segment
    /// first (entering retype mode), then keeps deleting backward across
    /// the segment boundary so hold-to-delete never stalls or jumps to
    /// the buffer end. Tokens after the cursor are never touched until
    /// everything before them is gone.
    fn focus_backspace(&mut self) -> bool {
        let Some((fs, fe)) = self.focus_span else {
            return false;
        };
        self.head_syllable_lock = None;
        match self.focus_retype_cursor {
            None => {
                if fe == 0 {
                    self.clear_focus_span();
                    return false;
                }
                // Delete the focused segment's last token, enter retype.
                self.locks
                    .retain(|l| l.end_token <= fs || l.start_token >= fe);
                self.shift_locks_from(fe, -1);
                self.tokens.remove(fe - 1);
                let cursor = fe - 1;
                self.focus_retype_cursor = Some(cursor);
                self.focus_span = Some((fs.min(cursor), cursor));
            }
            Some(cursor) => {
                if cursor == 0 {
                    self.clear_focus_span();
                    return false;
                }
                self.tokens.remove(cursor - 1);
                // Locks entirely after the deletion shift left; a lock
                // straddling it is dropped (its reading changed).
                self.locks.retain(|l| {
                    l.end_token <= cursor - 1 || l.start_token >= cursor
                });
                self.shift_locks_from(cursor, -1);
                let new_cursor = cursor - 1;
                let new_fs = fs.min(new_cursor);
                self.focus_retype_cursor = Some(new_cursor);
                self.focus_span = Some((new_fs, new_cursor));
            }
        }
        if self.tokens.is_empty() {
            self.clear();
            return true;
        }
        self.rebuild_all_dp();
        true
    }

    pub fn lock_span(
        &mut self,
        start_token: usize,
        end_token: usize,
        text: &str,
        reading: &str,
    ) -> bool {
        if start_token >= end_token || end_token > self.tokens.len() || text.is_empty() {
            return false;
        }
        self.locks
            .retain(|l| l.end_token <= start_token || l.start_token >= end_token);
        self.locks.push(SessionLock {
            start_token,
            end_token,
            text: text.to_string(),
            reading: reading.to_string(),
        });
        self.locks.sort_unstable_by_key(|l| l.start_token);
        self.focus_span = None;
        self.focus_retype_cursor = None;
        self.rebuild_all_dp();
        true
    }

    pub fn clear(&mut self) {
        self.tokens.clear();
        self.locks.clear();
        self.head_syllable_lock = None;
        self.focus_span = None;
        self.focus_retype_cursor = None;
        self.reset_memo_tables();
    }

    pub fn token_count(&self) -> usize {
        self.tokens.len()
    }

    pub fn push_fuzzy_key(&mut self, key_byte: u8) -> bool {
        if self.layout.id.is_41_key() {
            return false;
        }
        let k = key_byte.to_ascii_lowercase();
        if self.layout.symbols_for_key(k) == 0 {
            return false;
        }
        if self.focus_span.is_some() {
            return self.focus_retype_insert(InputToken::FuzzyKey(k));
        }
        if self.tokens.len() >= MAX_COMPOSING_TOKENS {
            return false;
        }
        self.push_token_nine_grid(InputToken::FuzzyKey(k));
        true
    }

    /// Push a nine-grid edge-touch spatial distribution (primary fuzzy key +
    /// up to 3 immediate physical neighbor keys with 2D Gaussian spatial
    /// log-probabilities in milli-log10). When `choices.len() == 1` (25% SUC
    /// center anchor, or no neighbor inside the penalty budget), degrades to
    /// strict `FuzzyKey` so the language model cannot hijack the key.
    /// Decoding stays on the incremental nine-grid DP: only the new end
    /// position is computed, exactly like a plain fuzzy key.
    pub fn push_spatial_key(&mut self, choices: &[SpatialKeyChoice]) -> bool {
        if self.layout.id.is_41_key() {
            return false;
        }
        let mut sanitized = [SpatialKeyChoice {
            key_byte: 0,
            log_prob_milli: 0,
        }; 4];
        let mut count = 0usize;
        for &c in choices {
            let k = c.key_byte.to_ascii_lowercase();
            if self.layout.symbols_for_key(k) == 0 {
                continue;
            }
            if sanitized[..count].iter().any(|x| x.key_byte == k) {
                continue;
            }
            sanitized[count] = SpatialKeyChoice {
                key_byte: k,
                log_prob_milli: c.log_prob_milli.min(0),
            };
            count += 1;
            if count == 4 {
                break;
            }
        }
        if count == 0 {
            return false;
        }
        let tok = if count == 1 {
            InputToken::FuzzyKey(sanitized[0].key_byte)
        } else {
            InputToken::SpatialKey {
                primary: sanitized[0].key_byte,
                choices: sanitized,
                count: count as u8,
            }
        };
        if self.focus_span.is_some() {
            return self.focus_retype_insert(tok);
        }
        if self.tokens.len() >= MAX_COMPOSING_TOKENS {
            return false;
        }
        self.push_token_nine_grid(tok);
        true
    }

    pub fn push_exact_symbol(&mut self, sym_id: u8) -> bool {
        if sym_id >= 37 {
            return false;
        }
        if self.focus_span.is_some() {
            return self.focus_retype_insert(InputToken::ExactSymbol(sym_id));
        }
        if self.tokens.len() >= MAX_COMPOSING_TOKENS {
            return false;
        }
        if self.layout.id.is_41_key() {
            self.tokens.push(InputToken::ExactSymbol(sym_id));
            self.push_token_41_incremental();
        } else {
            self.push_token_nine_grid(InputToken::ExactSymbol(sym_id));
        }
        true
    }

    /// Push a 41-key non-SUC spatial touch distribution (center symbol + up to 3 physical neighbors
    /// with 2D normalized Gaussian spatial log-probabilities in milli-log10).
    /// When `choices.len() == 1` (25% SUC center anchor), degrades to strict `ExactSymbol` so the
    /// language model is forbidden from hijacking the key.
    pub fn push_spatial_41(&mut self, choices: &[SpatialChoice]) -> bool {
        if !self.layout.id.is_41_key() {
            return false;
        }
        let mut sanitized = [SpatialChoice {
            sym_id: 0,
            log_prob_milli: 0,
        }; 4];
        let mut count = 0usize;
        for &c in choices {
            if c.sym_id >= 37 {
                continue;
            }
            if sanitized[..count].iter().any(|x| x.sym_id == c.sym_id) {
                continue;
            }
            sanitized[count] = SpatialChoice {
                sym_id: c.sym_id,
                log_prob_milli: c.log_prob_milli.min(0),
            };
            count += 1;
            if count == 4 {
                break;
            }
        }
        if count == 0 {
            return false;
        }
        let tok = if count == 1 {
            InputToken::ExactSymbol(sanitized[0].sym_id)
        } else {
            InputToken::Spatial41 {
                primary: sanitized[0].sym_id,
                choices: sanitized,
                count: count as u8,
            }
        };
        if self.focus_span.is_some() {
            return self.focus_retype_insert(tok);
        }
        if self.tokens.len() >= MAX_COMPOSING_TOKENS {
            return false;
        }
        self.tokens.push(tok);
        self.push_token_41_incremental();
        true
    }

    pub fn push_exact_char(&mut self, ch: char) -> bool {
        match ch {
            'ˊ' => self.push_tone(2),
            'ˇ' => self.push_tone(3),
            'ˋ' => self.push_tone(4),
            '˙' => self.push_tone(5),
            _ => {
                if let Some(sym) = char_to_sym(ch) {
                    self.push_exact_symbol(sym)
                } else {
                    false
                }
            }
        }
    }

    pub fn push_tone(&mut self, tone: u8) -> bool {
        if !(1..=5).contains(&tone) || self.tokens.is_empty() {
            return false;
        }
        if self.focus_span.is_some() {
            return self.focus_apply_tone(tone);
        }
        if matches!(self.tokens.last(), Some(InputToken::Tone(_))) {
            self.pop_token();
        }
        if self.tokens.is_empty() || self.tokens.len() >= MAX_COMPOSING_TOKENS {
            return false;
        }
        if self.layout.id.is_41_key() {
            self.tokens.push(InputToken::Tone(tone));
            self.push_token_41_incremental();
        } else {
            self.push_token_nine_grid(InputToken::Tone(tone));
        }
        true
    }

    pub fn cycle_tone(&mut self) -> u8 {
        if self.tokens.is_empty() {
            return 0;
        }
        // Focus edit: cycle the focused segment's tone in place.
        if let Some((_, fe)) = self.focus_span {
            let end = self.focus_retype_cursor.unwrap_or(fe);
            if end == 0 {
                return 0;
            }
            let current_tone = match self.tokens.get(end - 1) {
                Some(InputToken::Tone(t)) => *t,
                _ => 0,
            };
            let valid_mask = self.compute_valid_tones_mask_at(end);
            let next_tone = PhonologyTable::cycle_valid_tone(valid_mask, current_tone);
            if self.focus_apply_tone(next_tone) {
                return next_tone;
            }
            return current_tone;
        }
        let current_tone = match self.tokens.last() {
            Some(InputToken::Tone(t)) => *t,
            _ => 0,
        };
        let valid_mask = self.compute_valid_tones_mask();
        let next_tone = PhonologyTable::cycle_valid_tone(valid_mask, current_tone);
        self.push_tone(next_tone);
        next_tone
    }

    pub fn pop_token(&mut self) -> bool {
        if self.focus_span.is_some() {
            return self.focus_backspace();
        }
        if self.tokens.pop().is_some() {
            let new_len = self.tokens.len();
            let locks_before = self.locks.len();
            self.locks.retain(|l| l.end_token <= new_len);
            let locks_dropped = self.locks.len() != locks_before;
            if let Some((_, lock_end)) = self.head_syllable_lock {
                if lock_end > new_len {
                    self.head_syllable_lock = None;
                }
            }
            if self.layout.id.is_41_key() {
                if locks_dropped {
                    self.rebuild_41_key_dp();
                } else {
                    self.pop_token_41_incremental();
                }
            } else {
                // Spatial lattice prefix tables stay valid after popping
                // the last token; just drop its position (no full rebuild).
                // (Also the nine-grid path.)
                self.trie_states.pop();
                self.beam.pop();
                self.syl_spans_ending.pop();
                self.dag_edges_to.pop();
            }
            true
        } else {
            false
        }
    }

    pub fn commit_candidate(&mut self, text: &str, consumed_tokens: usize) {
        self.commit_candidate_at(text, consumed_tokens, current_time_ms());
    }

    pub fn commit_candidate_at(&mut self, text: &str, consumed_tokens: usize, now_ms: u64) {
        if !self.private_mode && !text.is_empty() {
            self.personal.record_commit_at(text, now_ms);
            let prev = self.last_committed_word.take();
            if let Some(ref p) = prev {
                self.personal.record_bigram(p, text);
            }
            self.prev_committed_word = prev;
            self.last_committed_word = if is_learnable_word(text) {
                Some(text.to_string())
            } else {
                None
            };
            let mut combined = self.left_context.clone();
            combined.push_str(text);
            let chars: Vec<char> = combined.chars().collect();
            self.left_context = if chars.len() > MAX_LEFT_CONTEXT_CHARS {
                chars[chars.len() - MAX_LEFT_CONTEXT_CHARS..]
                    .iter()
                    .collect()
            } else {
                combined
            };
            self.update_left_context_tails();
        }
        self.focus_span = None;
        self.focus_retype_cursor = None;
        self.head_syllable_lock = None;
        let consume = consumed_tokens.min(self.tokens.len());
        if consume == self.tokens.len() {
            self.tokens.clear();
            self.locks.clear();
            self.reset_memo_tables();
        } else if consume > 0 {
            let remaining: Vec<InputToken> = self.tokens[consume..].to_vec();
            let shifted_locks: Vec<SessionLock> = self
                .locks
                .iter()
                .filter(|l| l.start_token >= consume)
                .map(|l| SessionLock {
                    start_token: l.start_token - consume,
                    end_token: l.end_token - consume,
                    text: l.text.clone(),
                    reading: l.reading.clone(),
                })
                .collect();
            self.tokens = remaining;
            self.locks = shifted_locks;
            self.rebuild_all_dp();
        }
    }

    /// 3-second mis-commit undo rollback: called when idle Backspace deletes a freshly committed
    /// word within `REVERT_WINDOW_MS` (3000 ms). Reverts positive unigram/bigram memory.
    pub fn revert_recent_commit(&mut self) -> bool {
        self.revert_recent_commit_at(current_time_ms())
    }

    pub fn revert_recent_commit_at(&mut self, now_ms: u64) -> bool {
        if self.private_mode {
            return false;
        }
        if self
            .personal
            .revert_recent_commit(now_ms, REVERT_WINDOW_MS)
            .is_some()
        {
            self.last_committed_word = self.prev_committed_word.take();
            if !self.tokens.is_empty() {
                self.rebuild_all_dp();
            }
            true
        } else {
            false
        }
    }

    #[inline]
    fn token_sym_mask(&self, tok: InputToken) -> u64 {
        match tok {
            InputToken::FuzzyKey(k) => self.layout.symbols_for_key(k),
            InputToken::ExactSymbol(sym) => 1u64 << sym,
            InputToken::Spatial41 { primary, .. } => 1u64 << primary,
            InputToken::SpatialKey { choices, count, .. } => {
                let mut mask = 0u64;
                for c in &choices[..(count as usize).min(4)] {
                    mask |= self.layout.symbols_for_key(c.key_byte);
                }
                mask
            }
            InputToken::Tone(_) => 0,
        }
    }

    /// Mask of the key the finger actually landed on (no neighbor widening).
    /// Used for keycap dimming so an edge tap does not brighten neighbor keys.
    #[inline]
    fn token_primary_mask(&self, tok: InputToken) -> u64 {
        match tok {
            InputToken::SpatialKey { primary, .. } => self.layout.symbols_for_key(primary),
            other => self.token_sym_mask(other),
        }
    }

    /// Per-symbol spatial log-prob table for a nine-grid spatial token:
    /// `table[sym]` is the log-prob of the (unique) choice key containing
    /// `sym`, or `i16::MIN` when no choice key contains it. `None` for
    /// non-spatial tokens (all-zero log-probs, fast path unchanged).
    #[inline]
    fn token_spatial_lp_table(&self, tok: InputToken) -> Option<[i16; 37]> {
        match tok {
            InputToken::SpatialKey { choices, count, .. } => {
                let mut table = [i16::MIN; 37];
                for c in &choices[..(count as usize).min(4)] {
                    let mut mask = self.layout.symbols_for_key(c.key_byte);
                    while mask != 0 {
                        let sym = mask.trailing_zeros() as usize;
                        mask &= mask - 1;
                        if c.log_prob_milli > table[sym] {
                            table[sym] = c.log_prob_milli;
                        }
                    }
                }
                Some(table)
            }
            _ => None,
        }
    }

    #[inline]
    fn span_violates_lock(&self, start: usize, end: usize) -> bool {
        for lock in &self.locks {
            if start < lock.end_token && end > lock.start_token {
                return true;
            }
        }
        false
    }

    #[inline]
    fn lock_ending_at(&self, end_pos: usize) -> Option<&SessionLock> {
        self.locks.iter().find(|l| l.end_token == end_pos)
    }

    /// ------------------------------------------------------------------------
    /// 41-KEY DETERMINISTIC + SPATIAL × LM LATTICE PIPELINE (Daqian41)
    /// ------------------------------------------------------------------------

    #[inline]
    fn has_spatial_41_tokens(&self) -> bool {
        self.tokens
            .iter()
            .any(|t| matches!(t, InputToken::Spatial41 { .. }))
    }

    #[inline]
    fn token_spatial_choices(tok: InputToken) -> ([SpatialChoice; 4], usize) {
        match tok {
            InputToken::ExactSymbol(sym) => (
                [
                    SpatialChoice {
                        sym_id: sym,
                        log_prob_milli: 0,
                    },
                    SpatialChoice {
                        sym_id: 0,
                        log_prob_milli: 0,
                    },
                    SpatialChoice {
                        sym_id: 0,
                        log_prob_milli: 0,
                    },
                    SpatialChoice {
                        sym_id: 0,
                        log_prob_milli: 0,
                    },
                ],
                1,
            ),
            InputToken::Spatial41 { choices, count, .. } => (choices, (count as usize).min(4)),
            _ => (
                [SpatialChoice {
                    sym_id: 0,
                    log_prob_milli: 0,
                }; 4],
                0,
            ),
        }
    }

    /// Try to match a 1..3 symbol slice as an exact canonical (I?, M?, F?) syllable using primary symbols.
    fn match_exact_ordered_syllable(&self, slice: &[InputToken]) -> Option<u16> {
        let mut init = NONE_SYM;
        let mut med = NONE_SYM;
        let mut fin = NONE_SYM;
        for &tok in slice {
            let sym = tok.primary_symbol()?;
            if is_initial(sym) {
                if init != NONE_SYM || med != NONE_SYM || fin != NONE_SYM {
                    return None;
                }
                init = sym;
            } else if is_medial(sym) {
                if med != NONE_SYM || fin != NONE_SYM {
                    return None;
                }
                med = sym;
            } else if is_final(sym) {
                if fin != NONE_SYM {
                    return None;
                }
                fin = sym;
            } else {
                return None;
            }
        }
        self.phonology.lookup_syllable(init, med, fin)
    }

    /// 41-key disordered syllable remediation (e.g. `ㄛㄨˇ` -> `ㄨㄛˇ` "我", `ㄠㄏˇ` -> `ㄏㄠˇ` "好"):
    /// accepts any 2..3 distinct-category `(I?, M?, F?)` permutation that forms a valid 412 syllable.
    fn match_exact_disordered_syllable(&self, slice: &[InputToken]) -> Option<u16> {
        if !(2..=3).contains(&slice.len()) {
            return None;
        }
        let mut init = NONE_SYM;
        let mut med = NONE_SYM;
        let mut fin = NONE_SYM;
        for &tok in slice {
            let sym = tok.primary_symbol()?;
            if is_initial(sym) {
                if init != NONE_SYM {
                    return None;
                }
                init = sym;
            } else if is_medial(sym) {
                if med != NONE_SYM {
                    return None;
                }
                med = sym;
            } else if is_final(sym) {
                if fin != NONE_SYM {
                    return None;
                }
                fin = sym;
            } else {
                return None;
            }
        }
        self.phonology.lookup_syllable(init, med, fin)
    }

    /// Phase 5: Phonological missing-medial remediation for 41-key fast typing.
    /// ONLY triggers on 2-symbol `(initial, final)` pairs that are strictly ILLEGAL
    /// without a medial (e.g., `ㄐㄢ` -> `ㄐㄧㄢ`, `ㄒㄤ` -> `ㄒㄧㄤ`, `ㄐㄠ` -> `ㄐㄧㄠ`),
    /// so every legal 2-symbol syllable (`ㄉㄢ`, `ㄍㄠ`, `ㄕㄤ`, etc.) is 100% untouched.
    fn match_missing_medial_syllable(&self, slice: &[InputToken]) -> Option<u16> {
        if slice.len() != 2 {
            return None;
        }
        let s0 = slice[0].primary_symbol()?;
        let s1 = slice[1].primary_symbol()?;
        if !is_initial(s0) || !is_final(s1) {
            return None;
        }
        if self.phonology.lookup_syllable(s0, NONE_SYM, s1).is_some() {
            return None;
        }
        // Try standard Mandarin medials: ㄧ (21), ㄨ (22), ㄩ (23)
        for med in [21u8, 22u8, 23u8] {
            if let Some(sid) = self.phonology.lookup_syllable(s0, med, s1) {
                return Some(sid);
            }
        }
        None
    }

    /// Deterministic longest-valid-syllable segmentation for 41-key mode.
    /// Never splits a valid contiguous 2-3 symbol syllable (e.g. `ㄕㄨㄣ` is always `順`),
    /// respects explicit `Tone` hard anchors, remediates disordered 2-3 symbol clusters
    /// (`ㄛㄨˇ` -> `ㄨㄛˇ`, `ㄠㄏˇ` -> `ㄏㄠˇ`), and rescues illegal missing-medial pairs
    /// (`ㄐㄢ` -> `ㄐㄧㄢ`, `ㄒㄤ` -> `ㄒㄧㄤ`).
    fn segment_41_key_deterministic(&self) -> (Vec<Deterministic41Syllable>, usize) {
        let n = self.tokens.len();
        let mut out = Vec::new();
        let mut i = 0usize;

        while i < n {
            if matches!(self.tokens[i], InputToken::Tone(_)) {
                i += 1;
                continue;
            }

            // 1. Check if a Tone anchor sits 1..3 tokens ahead: try canonical order first,
            //    then disordered remediation, then illegal missing-medial remediation.
            let mut matched_before_tone = false;
            for len in (1..=3usize).rev() {
                if i + len < n && matches!(self.tokens[i + len], InputToken::Tone(_)) {
                    let InputToken::Tone(tone) = self.tokens[i + len] else {
                        unreachable!()
                    };
                    let slice = &self.tokens[i..i + len];
                    if slice.iter().all(|t| t.primary_symbol().is_some()) {
                        if let Some(sid) = self
                            .match_exact_ordered_syllable(slice)
                            .or_else(|| self.match_exact_disordered_syllable(slice))
                            .or_else(|| self.match_missing_medial_syllable(slice))
                        {
                            out.push(Deterministic41Syllable {
                                start: i,
                                end: i + len + 1,
                                syllable_id: sid,
                                tone_filter: tone,
                            });
                            i += len + 1;
                            matched_before_tone = true;
                            break;
                        }
                    }
                }
            }
            if matched_before_tone {
                continue;
            }

            // 2. Standard greedy longest valid ordered syllable (3 -> 2 -> 1)
            let mut best_ordered: Option<(usize, u16)> = None;
            for len in (1..=3usize).rev() {
                if i + len > n {
                    continue;
                }
                let slice = &self.tokens[i..i + len];
                if let Some(sid) = self.match_exact_ordered_syllable(slice) {
                    best_ordered = Some((len, sid));
                    break;
                }
            }

            // 3. If ordered match only consumed 1 symbol (or none) at a disordered 2-3 symbol cluster
            //    where the very next symbol can't start cleanly (e.g. `ㄛㄨ` or `ㄠㄏ`), try disordered remediation!
            let mut chosen = best_ordered;
            if best_ordered.map(|(l, _)| l <= 1).unwrap_or(true) {
                for len in (2..=3usize).rev() {
                    if i + len <= n {
                        let slice = &self.tokens[i..i + len];
                        if let Some(sid) = self.match_exact_disordered_syllable(slice) {
                            let at_boundary = i + len == n
                                || matches!(self.tokens[i + len], InputToken::Tone(_))
                                || self.tokens[i + len]
                                    .primary_symbol()
                                    .map(is_initial)
                                    .unwrap_or(false);
                            if at_boundary {
                                chosen = Some((len, sid));
                                break;
                            }
                        }
                    }
                }
            }

            // 4. If no ordered or disordered match was found (e.g. bare illegal palatal + final `ㄐㄢ` / `ㄒㄤ`),
            //    rescue via missing-medial remediation so fast typing never stalls.
            if chosen.is_none() && i + 2 <= n {
                if let Some(sid) = self.match_missing_medial_syllable(&self.tokens[i..i + 2]) {
                    chosen = Some((2, sid));
                }
            }

            if let Some((len, sid)) = chosen {
                let (end_pos, tone_filter) = if i + len < n {
                    if let InputToken::Tone(t) = self.tokens[i + len] {
                        (i + len + 1, t)
                    } else {
                        (i + len, 0)
                    }
                } else {
                    (i + len, 0)
                };
                out.push(Deterministic41Syllable {
                    start: i,
                    end: end_pos,
                    syllable_id: sid,
                    tone_filter,
                });
                i = end_pos;
            } else {
                // Trailing incomplete initial (e.g. bare `ㄅ`, `ㄋ`, `ㄏ`) -> stop deterministic syllables here
                break;
            }
        }

        (out, i)
    }

    /// Format immutable raw composing text for 41-key mode: strictly preserves user-typed symbols
    /// and user-typed explicit tones ONLY (never injects dictionary tone marks!).
    fn format_41_key_immutable_raw(&self, syls: &[Deterministic41Syllable], consumed_end: usize) -> String {
        let mut parts: Vec<String> = Vec::with_capacity(syls.len() + 1);
        for s in syls {
            let mut chunk = String::new();
            for &tok in &self.tokens[s.start..s.end] {
                match tok {
                    InputToken::ExactSymbol(id) | InputToken::Spatial41 { primary: id, .. } => {
                        if let Some(ch) = sym_to_char(id) {
                            chunk.push(ch);
                        }
                    }
                    InputToken::Tone(t) => {
                        if let Some(tc) = tone_to_char(t) {
                            chunk.push(tc);
                        }
                    }
                    InputToken::FuzzyKey(_) | InputToken::SpatialKey { .. } => {}
                }
            }
            if !chunk.is_empty() {
                parts.push(chunk);
            }
        }
        if consumed_end < self.tokens.len() {
            let tail = self.format_raw_tail(consumed_end);
            if !tail.is_empty() {
                parts.push(tail);
            }
        }
        parts.join(" ")
    }

    /// True when the whole token buffer (by primary aimed symbols) can be segmented into legal
    /// complete syllables. Abbreviations stay off in that case so they never hijack full syllables
    /// (e.g. `ㄊㄨ` is the syllable 圖， not the abbreviation for 台灣）.
    fn can_form_complete_syllables(&self) -> bool {
        let n = self.tokens.len();
        let mut reachable = vec![false; n + 1];
        reachable[0] = true;
        for start in 0..n {
            if !reachable[start] {
                continue;
            }
            for len in 1..=3usize {
                if start + len > n {
                    break;
                }
                let slice = &self.tokens[start..start + len];
                if self.match_exact_ordered_syllable(slice).is_some()
                    || self.match_exact_disordered_syllable(slice).is_some()
                {
                    reachable[start + len] = true;
                }
            }
        }
        reachable[n]
    }

    /// Safe 41-key Super-Zhuyin initial abbreviation lookup (e.g. `ㄋㄏ` -> `你好`, `ㄅㄓㄉ` -> `不知道`).
    /// Guard: only when primary symbols cannot form legal complete syllables; never in nine-grid modes.
    fn lookup_41_key_abbreviation(&self) -> Option<Candidate> {
        if !self.layout.id.is_41_key() || self.tokens.len() < 2 || self.tokens.len() > 5 {
            return None;
        }
        if self.can_form_complete_syllables() {
            return None;
        }
        let mut raw = String::with_capacity(self.tokens.len() * 3);
        for &tok in &self.tokens {
            let id = tok.primary_symbol()?;
            raw.push(sym_to_char(id)?);
        }
        for &(abbr, text, reading) in &ABBREV_41KEY {
            if raw == abbr && (self.private_mode || !self.personal.is_excluded(text)) {
                return Some(Candidate {
                    text: text.to_string(),
                    reading: reading.to_string(),
                    start_token: 0,
                    consumed_tokens: self.tokens.len(),
                    score: -100,
                    is_full_sentence: true,
                    is_correction: false,
                });
            }
        }
        None
    }

    /// Enumerate Weighted Syllable Lattice spans ending at `end_pos` for 41-key non-SUC touches.
    /// Combines primary + up to 3 physical neighbors (`SpatialChoice`) with 2D spatial log-probs.
    fn compute_spatial_41_spans_ending_at(&self, end_pos: usize) -> Vec<SylSpan> {
        // Small-Vec linear dedup: at most ~100 combos, hashing each key cost
        // more than the scan on this per-keystroke hot path.
        let mut best_map: Vec<((u16, u16, u8, bool), i32)> = Vec::with_capacity(64);
        if end_pos == 0 {
            return Vec::new();
        }
        let (sym_end, tone_filter) = match self.tokens[end_pos - 1] {
            InputToken::Tone(t) => (end_pos - 1, t),
            _ => (end_pos, 0u8),
        };
        if sym_end == 0 {
            return Vec::new();
        }

        let mut insert_span = |start: u16, sid: u16, tf: u8, tm: bool, sp_lp: i32| {
            let key = (start, sid, tf, tm);
            match best_map.iter_mut().find(|(k, _)| *k == key) {
                Some((_, cur)) => {
                    if sp_lp > *cur {
                        *cur = sp_lp;
                    }
                }
                None => best_map.push((key, sp_lp)),
            }
        };

        for len in 1..=3usize {
            if len > sym_end {
                break;
            }
            let start = sym_end - len;
            if matches!(self.tokens[start], InputToken::Tone(_)) {
                break;
            }
            let (c0, n0) = Self::token_spatial_choices(self.tokens[start]);
            if n0 == 0 {
                continue;
            }
            match len {
                1 => {
                    for ch0 in &c0[..n0] {
                        let s0 = ch0.sym_id;
                        let sid_opt = if is_initial(s0) {
                            self.phonology.lookup_syllable(s0, NONE_SYM, NONE_SYM)
                        } else if is_medial(s0) {
                            self.phonology.lookup_syllable(NONE_SYM, s0, NONE_SYM)
                        } else if is_final(s0) {
                            self.phonology.lookup_syllable(NONE_SYM, NONE_SYM, s0)
                        } else {
                            None
                        };
                        if let Some(sid) = sid_opt {
                            let valid_tones = self.phonology.valid_tones_mask(sid);
                            let tm = tone_filter != 0
                                && (valid_tones & (1u8 << (tone_filter - 1))) == 0;
                            let tf = if tm { 0 } else { tone_filter };
                            insert_span(start as u16, sid, tf, tm, ch0.log_prob_milli as i32);
                        }
                    }
                }
                2 => {
                    let (c1, n1) = Self::token_spatial_choices(self.tokens[start + 1]);
                    if n1 == 0 {
                        continue;
                    }
                    for ch0 in &c0[..n0] {
                        for ch1 in &c1[..n1] {
                            let s0 = ch0.sym_id;
                            let s1 = ch1.sym_id;
                            let sid_opt = if is_initial(s0) && is_medial(s1) {
                                self.phonology.lookup_syllable(s0, s1, NONE_SYM)
                            } else if is_initial(s0) && is_final(s1) {
                                self.phonology.lookup_syllable(s0, NONE_SYM, s1)
                            } else if is_medial(s0) && is_final(s1) {
                                self.phonology.lookup_syllable(NONE_SYM, s0, s1)
                            } else {
                                None
                            };
                            if let Some(sid) = sid_opt {
                                let valid_tones = self.phonology.valid_tones_mask(sid);
                                let tm = tone_filter != 0
                                    && (valid_tones & (1u8 << (tone_filter - 1))) == 0;
                                let tf = if tm { 0 } else { tone_filter };
                                let lp = (ch0.log_prob_milli as i32) + (ch1.log_prob_milli as i32);
                                insert_span(start as u16, sid, tf, tm, lp);
                            }
                        }
                    }
                    // Also allow primary-symbol disordered remediation (e.g. ㄛㄨˇ -> ㄨㄛˇ)
                    if let Some(sid) =
                        self.match_exact_disordered_syllable(&self.tokens[start..start + 2])
                    {
                        let valid_tones = self.phonology.valid_tones_mask(sid);
                        let tm = tone_filter != 0
                            && (valid_tones & (1u8 << (tone_filter - 1))) == 0;
                        let tf = if tm { 0 } else { tone_filter };
                        insert_span(start as u16, sid, tf, tm, -120);
                    } else if let Some(sid) =
                        self.match_missing_medial_syllable(&self.tokens[start..start + 2])
                    {
                        // Missing-medial rescue (e.g. ㄐㄢ -> ㄐㄧㄢ) with conservative penalty
                        let valid_tones = self.phonology.valid_tones_mask(sid);
                        let tm = tone_filter != 0
                            && (valid_tones & (1u8 << (tone_filter - 1))) == 0;
                        let tf = if tm { 0 } else { tone_filter };
                        insert_span(start as u16, sid, tf, tm, -320);
                    }
                }
                3 => {
                    let (c1, n1) = Self::token_spatial_choices(self.tokens[start + 1]);
                    let (c2, n2) = Self::token_spatial_choices(self.tokens[start + 2]);
                    if n1 == 0 || n2 == 0 {
                        continue;
                    }
                    for ch0 in &c0[..n0] {
                        if !is_initial(ch0.sym_id) {
                            continue;
                        }
                        for ch1 in &c1[..n1] {
                            if !is_medial(ch1.sym_id) {
                                continue;
                            }
                            for ch2 in &c2[..n2] {
                                if !is_final(ch2.sym_id) {
                                    continue;
                                }
                                if let Some(sid) = self.phonology.lookup_syllable(
                                    ch0.sym_id,
                                    ch1.sym_id,
                                    ch2.sym_id,
                                ) {
                                    let valid_tones = self.phonology.valid_tones_mask(sid);
                                    let tm = tone_filter != 0
                                        && (valid_tones & (1u8 << (tone_filter - 1))) == 0;
                                    let tf = if tm { 0 } else { tone_filter };
                                    let lp = (ch0.log_prob_milli as i32)
                                        + (ch1.log_prob_milli as i32)
                                        + (ch2.log_prob_milli as i32);
                                    insert_span(start as u16, sid, tf, tm, lp);
                                }
                            }
                        }
                    }
                    if let Some(sid) =
                        self.match_exact_disordered_syllable(&self.tokens[start..start + 3])
                    {
                        let valid_tones = self.phonology.valid_tones_mask(sid);
                        let tm = tone_filter != 0
                            && (valid_tones & (1u8 << (tone_filter - 1))) == 0;
                        let tf = if tm { 0 } else { tone_filter };
                        insert_span(start as u16, sid, tf, tm, -120);
                    }
                }
                _ => {}
            }
        }

        let mut spans: Vec<SylSpan> = best_map
            .into_iter()
            .map(|((start, syllable_id, tone_filter, tone_mismatch), spatial_log_prob)| SylSpan {
                start,
                syllable_id,
                tone_filter,
                tone_mismatch,
                spatial_log_prob,
            })
            .collect();
        spans.sort_unstable_by(|a, b| b.spatial_log_prob.cmp(&a.spatial_log_prob));
        if spans.len() > 24 {
            spans.truncate(24);
        }
        spans
    }

    /// Build memoized Bigram DAG-DP tables for 41-key mode:
    /// - Exact / 25% SUC taps (or deliberate Super-Zhuyin abbreviations): strict deterministic
    ///   longest-valid-syllable segmentation (zero overhead, zero eval regression).
    /// - Non-SUC edge taps (`Spatial41`): Weighted Syllable Lattice jointly decoded with the
    ///   150,502+ Bigram language model (`log P_SM + lambda * log P_LM`).
    fn rebuild_41_key_dp(&mut self) {
        self.reset_memo_tables();
        let n = self.tokens.len();
        if n == 0 {
            return;
        }
        for _ in 0..n {
            self.trie_states.push(Vec::new());
            self.syl_spans_ending.push(Vec::new());
            self.dag_edges_to.push(Vec::new());
            self.beam.push(Vec::new());
        }

        // Fast deterministic path: all exact/SUC taps OR deliberate 41-key initial abbreviation
        if !self.has_spatial_41_tokens() || self.lookup_41_key_abbreviation().is_some() {
            self.dp_41_is_spatial = false;
            let (syls, _) = self.segment_41_key_deterministic();
            for s in &syls {
                let valid_mask = self.phonology.valid_tones_mask(s.syllable_id);
                let tone_mismatch =
                    s.tone_filter != 0 && (valid_mask & (1u8 << (s.tone_filter - 1))) == 0;
                let span = SylSpan {
                    start: s.start as u16,
                    syllable_id: s.syllable_id,
                    tone_filter: if tone_mismatch { 0 } else { s.tone_filter },
                    tone_mismatch,
                    spatial_log_prob: 0,
                };
                self.syl_spans_ending[s.end].push(span);
                self.populate_dp_at_pos(s.end, &[span]);
            }
            self.dp_41_det_syls = syls;
            return;
        }

        // Weighted Syllable Lattice path: spatial probability x Bigram LM joint decoding
        self.dp_41_is_spatial = true;
        self.dp_41_det_syls.clear();
        for end_pos in 1..=n {
            let spans = self.compute_spatial_41_spans_ending_at(end_pos);
            if !spans.is_empty() {
                self.syl_spans_ending[end_pos] = spans.clone();
                self.populate_dp_at_pos(end_pos, &spans);
            }
        }
    }

    /// Phase 3B O(1) incremental 41-key DP step on key push (avoids O(N^2) full rebuild on long sentences).
    /// Produces bit-for-bit identical DP states to `rebuild_41_key_dp()`.
    fn push_token_41_incremental(&mut self) {
        let n = self.tokens.len();
        if n == 0 {
            self.reset_memo_tables();
            return;
        }
        let want_spatial =
            self.has_spatial_41_tokens() && self.lookup_41_key_abbreviation().is_none();

        if want_spatial {
            if self.dp_41_is_spatial && self.syl_spans_ending.len() == n {
                self.trie_states.push(Vec::new());
                self.syl_spans_ending.push(Vec::new());
                self.dag_edges_to.push(Vec::new());
                self.beam.push(Vec::new());
                let spans = self.compute_spatial_41_spans_ending_at(n);
                if !spans.is_empty() {
                    self.syl_spans_ending[n] = spans.clone();
                    self.populate_dp_at_pos(n, &spans);
                }
                return;
            }
            self.rebuild_41_key_dp();
            return;
        }

        // Deterministic 41-key incremental tail update
        if !self.dp_41_is_spatial && self.syl_spans_ending.len() == n {
            self.sync_41_deterministic_incremental(n);
        } else {
            self.rebuild_41_key_dp();
        }
    }

    /// Phase 3B O(1) incremental 41-key DP step on backspace pop.
    fn pop_token_41_incremental(&mut self) {
        let n = self.tokens.len();
        if n == 0 {
            self.reset_memo_tables();
            return;
        }
        let want_spatial =
            self.has_spatial_41_tokens() && self.lookup_41_key_abbreviation().is_none();

        if want_spatial && self.dp_41_is_spatial && self.syl_spans_ending.len() == n + 2 {
            self.trie_states.pop();
            self.beam.pop();
            self.syl_spans_ending.pop();
            self.dag_edges_to.pop();
            return;
        }

        if !want_spatial && !self.dp_41_is_spatial && self.syl_spans_ending.len() >= 1 {
            self.sync_41_deterministic_incremental(n);
        } else {
            self.rebuild_41_key_dp();
        }
    }

    /// Reuses all unchanged leading syllables' DP/FST/Bigram tables and only re-scores the 1–2
    /// tail syllables affected by the latest push or pop.
    fn sync_41_deterministic_incremental(&mut self, n: usize) {
        let (new_syls, _) = self.segment_41_key_deterministic();
        let common = self
            .dp_41_det_syls
            .iter()
            .zip(new_syls.iter())
            .take_while(|(a, b)| {
                a.start == b.start
                    && a.end == b.end
                    && a.syllable_id == b.syllable_id
                    && a.tone_filter == b.tone_filter
            })
            .count();

        let keep_end = if common == 0 {
            0
        } else {
            new_syls[common - 1].end
        };
        if keep_end + 1 > self.syl_spans_ending.len() {
            self.rebuild_41_key_dp();
            return;
        }

        self.trie_states.truncate(keep_end + 1);
        self.syl_spans_ending.truncate(keep_end + 1);
        self.dag_edges_to.truncate(keep_end + 1);
        self.beam.truncate(keep_end + 1);

        while self.syl_spans_ending.len() <= n {
            self.trie_states.push(Vec::new());
            self.syl_spans_ending.push(Vec::new());
            self.dag_edges_to.push(Vec::new());
            self.beam.push(Vec::new());
        }

        for s in &new_syls[common..] {
            let valid_mask = self.phonology.valid_tones_mask(s.syllable_id);
            let tone_mismatch =
                s.tone_filter != 0 && (valid_mask & (1u8 << (s.tone_filter - 1))) == 0;
            let span = SylSpan {
                start: s.start as u16,
                syllable_id: s.syllable_id,
                tone_filter: if tone_mismatch { 0 } else { s.tone_filter },
                tone_mismatch,
                spatial_log_prob: 0,
            };
            self.syl_spans_ending[s.end].push(span);
            self.populate_dp_at_pos(s.end, &[span]);
        }
        self.dp_41_is_spatial = false;
        self.dp_41_det_syls = new_syls;
    }

    /// ------------------------------------------------------------------------
    /// NINE-GRID INCREMENTAL MEMOIZED DAG-DP PIPELINE
    /// ------------------------------------------------------------------------

    fn compute_syl_spans_ending_at(&self, end_pos: usize) -> Vec<SylSpan> {
        let mut spans = Vec::new();
        if end_pos == 0 {
            return spans;
        }
        let (sym_end, tone_filter) = match self.tokens[end_pos - 1] {
            InputToken::Tone(t) => (end_pos - 1, t),
            _ => (end_pos, 0u8),
        };
        if sym_end == 0 {
            return spans;
        }

        self.collect_nine_grid_spans(sym_end, end_pos, tone_filter, false, &mut spans);
        if spans.is_empty() && tone_filter != 0 {
            self.collect_nine_grid_spans(sym_end, end_pos, 0, true, &mut spans);
        }

        // Conservative lattice bound: when spatial tokens widened the masks,
        // drop spans far below the best span at this position before DP.
        // Plain fuzzy input has all-zero log-probs and is untouched.
        if spans.iter().any(|sp| sp.spatial_log_prob != 0) {
            let best_lp = spans.iter().map(|sp| sp.spatial_log_prob).max().unwrap_or(0);
            let floor = best_lp + SPATIAL_KEY_SPAN_RELATIVE_FLOOR;
            spans.retain(|sp| sp.spatial_log_prob >= floor);
            spans.sort_unstable_by(|a, b| b.spatial_log_prob.cmp(&a.spatial_log_prob));
            // Bound worst-case lattice width (corner taps with 4 choices):
            // keep the 20 highest-log-prob syllables per start position.
            let mut per_start = [0usize; 4];
            spans.retain(|sp| {
                let slot = (end_pos - sp.start as usize).min(3);
                per_start[slot] += 1;
                per_start[slot] <= 20
            });
        }
        spans
    }

    fn collect_nine_grid_spans(
        &self,
        sym_end: usize,
        end_pos: usize,
        tone_filter: u8,
        tone_mismatch: bool,
        spans: &mut Vec<SylSpan>,
    ) {
        for len in 1..=3usize {
            if len > sym_end {
                break;
            }
            let start = sym_end - len;
            if matches!(self.tokens[start], InputToken::Tone(_)) {
                break;
            }
            let masks: [u64; 3] = [
                self.token_sym_mask(self.tokens[start]),
                if len >= 2 {
                    self.token_sym_mask(self.tokens[start + 1])
                } else {
                    0
                },
                if len >= 3 {
                    self.token_sym_mask(self.tokens[start + 2])
                } else {
                    0
                },
            ];
            let lp_tables: [Option<[i16; 37]>; 3] = [
                self.token_spatial_lp_table(self.tokens[start]),
                if len >= 2 {
                    self.token_spatial_lp_table(self.tokens[start + 1])
                } else {
                    None
                },
                if len >= 3 {
                    self.token_spatial_lp_table(self.tokens[start + 2])
                } else {
                    None
                },
            ];
            self.match_syllables_for_masks(
                start as u16,
                end_pos,
                len,
                &masks,
                &lp_tables,
                tone_filter,
                tone_mismatch,
                spans,
            );
        }
    }

    #[inline]
    fn sym_spatial_lp(table: &Option<[i16; 37]>, sym: u8) -> i32 {
        match table {
            Some(t) => t[sym as usize] as i32,
            None => 0,
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn match_syllables_for_masks(
        &self,
        start: u16,
        end_pos: usize,
        len: usize,
        masks: &[u64; 3],
        lp_tables: &[Option<[i16; 37]>; 3],
        tone_filter: u8,
        tone_mismatch: bool,
        out: &mut Vec<SylSpan>,
    ) {
        let head_lock = self.head_syllable_lock;
        let mut push_if_valid = |init: u8, med: u8, fin: u8, spatial_log_prob: i32| {
            if let Some(sid) = self.phonology.lookup_syllable(init, med, fin) {
                // Enforce Lingxi left-sidebar head-syllable lock at token 0
                if start == 0 {
                    if let Some((locked_sid, locked_end)) = head_lock {
                        if sid != locked_sid || end_pos != locked_end {
                            return;
                        }
                    }
                }
                if tone_filter != 0 {
                    let valid_tones = self.phonology.valid_tones_mask(sid);
                    if (valid_tones & (1u8 << (tone_filter - 1))) == 0 {
                        return;
                    }
                }
                out.push(SylSpan {
                    start,
                    syllable_id: sid,
                    tone_filter,
                    tone_mismatch,
                    spatial_log_prob,
                });
            }
        };

        match len {
            1 => {
                let mut m = masks[0];
                while m != 0 {
                    let s = m.trailing_zeros() as u8;
                    m &= m - 1;
                    let lp = Self::sym_spatial_lp(&lp_tables[0], s);
                    if is_initial(s) {
                        push_if_valid(s, NONE_SYM, NONE_SYM, lp);
                    } else if is_medial(s) {
                        push_if_valid(NONE_SYM, s, NONE_SYM, lp);
                    } else if is_final(s) {
                        push_if_valid(NONE_SYM, NONE_SYM, s, lp);
                    }
                }
            }
            2 => {
                let m0 = masks[0];
                let m1 = masks[1];
                let mut a = m0;
                while a != 0 {
                    let s0 = a.trailing_zeros() as u8;
                    a &= a - 1;
                    let lp0 = Self::sym_spatial_lp(&lp_tables[0], s0);
                    let mut b = m1;
                    while b != 0 {
                        let s1 = b.trailing_zeros() as u8;
                        b &= b - 1;
                        let lp = lp0 + Self::sym_spatial_lp(&lp_tables[1], s1);
                        if is_initial(s0) && is_medial(s1) {
                            push_if_valid(s0, s1, NONE_SYM, lp);
                        } else if is_initial(s0) && is_final(s1) {
                            push_if_valid(s0, NONE_SYM, s1, lp);
                        } else if is_medial(s0) && is_final(s1) {
                            push_if_valid(NONE_SYM, s0, s1, lp);
                        }
                    }
                }
            }
            3 => {
                let mut a = masks[0] & INITIALS_MASK;
                let b_all = masks[1] & crate::phonology::MEDIALS_MASK;
                let c_all = masks[2] & crate::phonology::FINALS_MASK;
                if a == 0 || b_all == 0 || c_all == 0 {
                    return;
                }
                while a != 0 {
                    let s0 = a.trailing_zeros() as u8;
                    a &= a - 1;
                    let lp0 = Self::sym_spatial_lp(&lp_tables[0], s0);
                    let mut b = b_all;
                    while b != 0 {
                        let s1 = b.trailing_zeros() as u8;
                        b &= b - 1;
                        let lp01 = lp0 + Self::sym_spatial_lp(&lp_tables[1], s1);
                        let mut c = c_all;
                        while c != 0 {
                            let s2 = c.trailing_zeros() as u8;
                            c &= c - 1;
                            let lp = lp01 + Self::sym_spatial_lp(&lp_tables[2], s2);
                            push_if_valid(s0, s1, s2, lp);
                        }
                    }
                }
            }
            _ => {}
        }
    }

    #[inline]
    fn compute_bigram_bonus(&self, prev_word: &str, next_word: &str) -> i32 {
        self.scale_bigram(self.compute_bigram_bonus_raw(prev_word, next_word))
    }

    #[inline]
    fn scale_bigram(&self, bonus: i32) -> i32 {
        bonus * self.params.bigram_scale_permille / 1000
    }

    fn compute_bigram_bonus_raw(&self, prev_word: &str, next_word: &str) -> i32 {
        let corpus = self.corpus_bigram_bonus_raw(prev_word, next_word);
        let personal = self.personal_bigram_bonus(prev_word, next_word);
        (corpus + personal).min(3000)
    }

    /// Personal prev -> next boost with segmentation fallbacks mirroring
    /// the corpus lookup (last char of prev / first char of next), so a
    /// transition learned at commit granularity still fires when the DP
    /// segments the same text differently. Max, never summed fallbacks.
    fn personal_bigram_bonus(&self, prev_word: &str, next_word: &str) -> i32 {
        if self.private_mode {
            return 0;
        }
        let mut best = self.personal.bigram_boost(prev_word, next_word);
        if let Some(last_ch) = prev_word.chars().last() {
            let mut lbuf = [0u8; 4];
            let last_s = last_ch.encode_utf8(&mut lbuf);
            if last_s != prev_word {
                best = best.max(self.personal.bigram_boost(last_s, next_word));
            }
            if let Some(first_ch) = next_word.chars().next() {
                let mut fbuf = [0u8; 4];
                let first_s = first_ch.encode_utf8(&mut fbuf);
                if first_s != next_word {
                    best = best.max(self.personal.bigram_boost(prev_word, first_s));
                    if last_s != prev_word {
                        best = best.max(self.personal.bigram_boost(last_s, first_s) / 2);
                    }
                }
            }
        }
        best * self.params.personal_bigram_scale_permille / 1000
    }

    fn corpus_bigram_bonus_raw(&self, prev_word: &str, next_word: &str) -> i32 {
        if prev_word.is_empty() || next_word.is_empty() {
            return 0;
        }
        let exact = self.lexicon.bigram_bonus(prev_word, next_word);
        if exact != 0 {
            return exact;
        }
        if let Some(last_ch) = prev_word.chars().last() {
            let mut lbuf = [0u8; 4];
            let last_s = last_ch.encode_utf8(&mut lbuf);
            if last_s != prev_word {
                let b = self.lexicon.bigram_bonus(last_s, next_word);
                if b != 0 {
                    return b;
                }
            }
            if let Some(first_ch) = next_word.chars().next() {
                let mut fbuf = [0u8; 4];
                let first_s = first_ch.encode_utf8(&mut fbuf);
                if first_s != next_word {
                    let b2 = self.lexicon.bigram_bonus(prev_word, first_s);
                    if b2 != 0 {
                        return b2;
                    }
                    if last_s != prev_word {
                        let b3 = self.lexicon.bigram_bonus(last_s, first_s);
                        if b3 != 0 {
                            return b3 / 2;
                        }
                    }
                }
            }
        }
        0
    }

    /// Zero-allocation cross-sentence Bigram lookup using precomputed `left_context_tails`.
    #[inline]
    fn compute_left_context_bigram(&self, next_word: &str) -> i32 {
        self.scale_bigram(self.compute_left_context_bigram_raw(next_word))
    }

    fn compute_left_context_bigram_raw(&self, next_word: &str) -> i32 {
        if self.private_mode || self.left_context.is_empty() || next_word.is_empty() {
            return 0;
        }
        let corpus = self.corpus_left_context_bigram_raw(next_word);
        // Personal transitions keyed by any left-context tail (the word
        // just committed is the longest matching tail in practice).
        let mut personal = 0;
        for len_idx in 0..4 {
            let tail = self.left_context_tails[len_idx].as_str();
            if !tail.is_empty() {
                personal = personal.max(self.personal_bigram_bonus(tail, next_word));
            }
        }
        (corpus + personal).min(3000)
    }

    fn corpus_left_context_bigram_raw(&self, next_word: &str) -> i32 {
        for len_idx in (0..4).rev() {
            let tail = self.left_context_tails[len_idx].as_str();
            if tail.is_empty() {
                continue;
            }
            let b = self.lexicon.bigram_bonus(tail, next_word);
            if b != 0 {
                return b;
            }
        }
        if let Some(first_ch) = next_word.chars().next() {
            let mut fbuf = [0u8; 4];
            let first_s = first_ch.encode_utf8(&mut fbuf);
            if first_s != next_word {
                for len_idx in (0..3).rev() {
                    let tail = self.left_context_tails[len_idx].as_str();
                    if tail.is_empty() {
                        continue;
                    }
                    let b = self.lexicon.bigram_bonus(tail, first_s);
                    if b != 0 {
                        return b;
                    }
                }
            }
        }
        0
    }

    #[inline]
    fn compute_recurrence_boost(&self, word: &str) -> i32 {
        if self.private_mode || self.left_context.is_empty() {
            return 0;
        }
        if word.chars().count() >= 2 && self.left_context.contains(word) {
            RECURRENCE_BOOST
        } else {
            0
        }
    }

    fn format_phrase_reading(syl_ids: &[u16], tones_packed: u32) -> String {
        let mut out = String::with_capacity(syl_ids.len() * 10);
        for (i, &sid) in syl_ids.iter().enumerate() {
            if i > 0 {
                out.push(' ');
            }
            let tone = ((tones_packed >> (3 * i)) & 0x7) as u8;
            out.push_str(&PhonologyTable::format_syllable_with_tone(sid, tone));
        }
        out
    }

    fn push_token_nine_grid(&mut self, tok: InputToken) {
        self.tokens.push(tok);
        let end_pos = self.tokens.len();
        let spans = self.compute_syl_spans_ending_at(end_pos);
        self.syl_spans_ending.push(spans.clone());
        self.trie_states.push(Vec::new());
        self.dag_edges_to.push(Vec::new());
        self.beam.push(Vec::new());
        self.populate_dp_at_pos(end_pos, &spans);
    }

    fn populate_dp_at_pos(&mut self, end_pos: usize, spans: &[SylSpan]) {
        let mut new_trie_states: Vec<TriePrefixState>;
        let mut candidates_beam: Vec<BeamNode> = Vec::new();
        let mut new_dag_edges: Vec<DagPhraseEdge> = Vec::new();

        // Locked segment ending here: its edge is the only beam path across
        // the span. Trie transitions below are still built for every span
        // (including inside locks) so a locked segment can be re-focused
        // and re-chosen in place; only edge emission respects locks.
        if let Some(lock) = self.lock_ending_at(end_pos).cloned() {
            let start = lock.start_token;
            if !self.beam[start].is_empty() {
                let locked_edge = DagPhraseEdge {
                    start: start as u16,
                    end: end_pos as u16,
                    text: Arc::from(lock.text.as_str()),
                    reading: Arc::from(lock.reading.as_str()),
                    base_step_score: 0,
                    raw_entry_score: 0,
                    last_syllable_id: u16::MAX,
                    locked: true,
                    tone_mismatch: false,
                };
                self.expand_single_edge(&locked_edge, &mut candidates_beam);
                new_dag_edges.push(locked_edge);
            }
        }
        {
            // Collect trie transitions first, dedup dominated variants, then
            // emit edges once per kept transition. Spatial widening (41-key
            // neighbors / nine-grid neighbor keys) multiplies span x state
            // combinations that land on the same trie node; emitting edges
            // for every variant was the hot-path blowup (nine-grid all-edge
            // taps measured ~4.4ms/key push-only desktop vs ~0.67ms plain).
            // Same (phrase_start, node, req_tones, tone_mismatch) means the
            // same entry set, so keeping the best prefix+spatial variant is
            // dominance-safe; only the reading of a same-text candidate can
            // come from the kept variant.
            let mut transitions: Vec<TriePrefixState> = Vec::new();
            for &span in spans {
                let start = span.start as usize;

                // 1. Depth-1 Trie transition. Beam is empty strictly inside
                // a locked span (no path crosses it except the lock edge);
                // fall back to score 0 there so focus candidates for the
                // locked segment still resolve. Edge emission below still
                // suppresses every lock-violating span, and collect_edges
                // re-checks beam reachability, so no path leaks through.
                let best_prev_score = match self.beam[start].first() {
                    Some(best_prev) => Some(best_prev.score),
                    None if self
                        .locks
                        .iter()
                        .any(|l| start > l.start_token && start < l.end_token) =>
                    {
                        Some(0)
                    }
                    None => None,
                };
                if let Some(best_prev_score) = best_prev_score {
                    if let Some(root_node) = self.lexicon.root_child(span.syllable_id) {
                        let mut syl_ids = [0u16; MAX_PHRASE_SYLLABLES];
                        syl_ids[0] = span.syllable_id;
                        let mut req_tones = [0u8; MAX_PHRASE_SYLLABLES];
                        req_tones[0] = span.tone_filter;
                        transitions.push(TriePrefixState {
                            phrase_start: span.start,
                            node_id: root_node,
                            syl_len: 1,
                            syl_ids,
                            req_tones,
                            best_prefix_score: best_prev_score,
                            tone_mismatch: span.tone_mismatch,
                            spatial_log_prob: span.spatial_log_prob,
                        });
                    }
                }

                // 2. Depth 2..=MAX_PHRASE_SYLLABLES extending memoized `trie_states[start]`
                if !self.trie_states[start].is_empty() {
                    for prev_st in &self.trie_states[start] {
                        if (prev_st.syl_len as usize) >= MAX_PHRASE_SYLLABLES {
                            continue;
                        }
                        if let Some(next_node) =
                            self.lexicon.step_child(prev_st.node_id, span.syllable_id)
                        {
                            let new_len = prev_st.syl_len as usize + 1;
                            let mut syl_ids = prev_st.syl_ids;
                            syl_ids[new_len - 1] = span.syllable_id;
                            let mut req_tones = prev_st.req_tones;
                            req_tones[new_len - 1] = span.tone_filter;
                            transitions.push(TriePrefixState {
                                phrase_start: prev_st.phrase_start,
                                node_id: next_node,
                                syl_len: new_len as u8,
                                syl_ids,
                                req_tones,
                                best_prefix_score: prev_st.best_prefix_score,
                                tone_mismatch: prev_st.tone_mismatch || span.tone_mismatch,
                                spatial_log_prob: prev_st.spatial_log_prob
                                    + span.spatial_log_prob,
                            });
                        }
                    }
                }
            }

            // Dedup dominated transitions (keep max prefix + spatial score).
            let mut best_idx: FxHashMap<(u16, u32, [u8; MAX_PHRASE_SYLLABLES], bool), usize> =
                FxHashMap::default();
            let mut deduped: Vec<TriePrefixState> = Vec::with_capacity(transitions.len());
            for st in transitions {
                let key = (st.phrase_start, st.node_id, st.req_tones, st.tone_mismatch);
                match best_idx.get(&key) {
                    Some(&idx) => {
                        let cur = &deduped[idx];
                        if st.best_prefix_score + st.spatial_log_prob
                            > cur.best_prefix_score + cur.spatial_log_prob
                        {
                            deduped[idx] = st;
                        }
                    }
                    None => {
                        best_idx.insert(key, deduped.len());
                        deduped.push(st);
                    }
                }
            }
            new_trie_states = deduped;

            // Phase 5 DP Bigram Fast-Lane: cache top-4 distinct preceding words per phrase_start
            // so crowded single-syllable nodes (> 8 homophones) can rescue lower-unigram words
            // that have a strong corpus bigram (>= 350) or personal boost.
            let mut prev_words_cache: Vec<(usize, Vec<&str>)> = Vec::with_capacity(8);
            let mut matched_entries: Vec<LexiconEntry<'_>> =
                Vec::with_capacity(MAX_ENTRIES_PER_NODE_DP + 4);
            for st in &new_trie_states {
                let pstart = st.phrase_start as usize;
                if self.span_violates_lock(pstart, end_pos) {
                    continue;
                }
                matched_entries.clear();
                let should_scan_rescue =
                    st.syl_len == 1 && self.lexicon.node_entries_count(st.node_id) > MAX_ENTRIES_PER_NODE_DP;
                if should_scan_rescue {
                    let cache_idx = match prev_words_cache.iter().position(|(s, _)| *s == pstart) {
                        Some(i) => i,
                        None => {
                            let mut pws: Vec<&str> = Vec::with_capacity(4);
                            if pstart == 0 {
                                if !self.private_mode && !self.left_context.is_empty() {
                                    for len_idx in (0..4).rev() {
                                        let tail = self.left_context_tails[len_idx].as_str();
                                        if !tail.is_empty() && !pws.contains(&tail) {
                                            pws.push(tail);
                                            if pws.len() >= 4 {
                                                break;
                                            }
                                        }
                                    }
                                }
                            } else {
                                for node in self.beam[pstart].iter().take(16) {
                                    let w = &*node.phrase_text;
                                    if !w.is_empty() && !pws.contains(&w) {
                                        pws.push(w);
                                        if pws.len() >= 4 {
                                            break;
                                        }
                                    }
                                }
                            }
                            prev_words_cache.push((pstart, pws));
                            prev_words_cache.len() - 1
                        }
                    };
                    let pws = &prev_words_cache[cache_idx].1;
                    self.lexicon.collect_matching_entries_with_rescue(
                        st.node_id,
                        &st.req_tones[..st.syl_len as usize],
                        MAX_ENTRIES_PER_NODE_DP,
                        12,
                        2,
                        |word, score| {
                            if !self.private_mode && self.personal.effective_boost(word) > 0 {
                                return true;
                            }
                            if score < -4600 {
                                return false;
                            }
                            for &pw in pws {
                                if self.lexicon.bigram_bonus(pw, word) >= 700 {
                                    return true;
                                }
                            }
                            false
                        },
                        &mut matched_entries,
                    );
                } else {
                    self.lexicon.collect_matching_entries(
                        st.node_id,
                        &st.req_tones[..st.syl_len as usize],
                        MAX_ENTRIES_PER_NODE_DP,
                        &mut matched_entries,
                    );
                }
                self.collect_edges(
                    pstart,
                    end_pos,
                    st.syl_len,
                    &st.syl_ids,
                    &st.req_tones[..st.syl_len as usize],
                    st.tone_mismatch,
                    st.spatial_log_prob,
                    &matched_entries,
                    &mut new_dag_edges,
                );
            }
        }

        // Trusted Dictionary Hit protection: when `0..end_pos` directly hits a single strong
        // multi-char dictionary phrase that leads competing direct phrases by >= 250 milli-log10,
        // shield it against noisy single-char Bigram patchwork (e.g. 優化 vs 有+化).
        let mut best_direct: Option<(usize, i32)> = None;
        let mut second_direct_score = i32::MIN;
        for (idx, e) in new_dag_edges.iter().enumerate() {
            if e.start == 0 && !e.tone_mismatch && !e.locked && e.text.chars().count() >= 2 {
                let sc = e.raw_entry_score as i32;
                if sc >= self.params.trusted_dict_score_floor {
                    match best_direct {
                        None => best_direct = Some((idx, sc)),
                        Some((_, bsc)) if sc > bsc => {
                            second_direct_score = bsc;
                            best_direct = Some((idx, sc));
                        }
                        Some(_) if sc > second_direct_score => {
                            second_direct_score = sc;
                        }
                        _ => {}
                    }
                }
            }
        }
        let mut trusted_edge: Option<DagPhraseEdge> = None;
        if let Some((best_idx, best_sc)) = best_direct {
            if second_direct_score == i32::MIN || best_sc >= second_direct_score + 250 {
                new_dag_edges[best_idx].base_step_score += self.params.trusted_dict_hit_bonus;
                trusted_edge = Some(new_dag_edges[best_idx].clone());
            }
        }

        // Edge prune before beam expansion: spatial widening can emit ~500
        // edges/position, each expanding to 10 prev beam nodes with bigram
        // lookups, only to prune the beam back to 96. Keep the top edges by
        // an upper-bound key (best prev score at start + base step score);
        // the trusted edge is force-kept. Plain fuzzy input emits ~100
        // edges/position and is mostly below the cap.
        const MAX_EXPAND_EDGES_PER_POS: usize = 128;
        if new_dag_edges.len() > MAX_EXPAND_EDGES_PER_POS {
            let beam_best: Vec<i32> = (0..=end_pos)
                .map(|pos| self.beam[pos].first().map(|n| n.score).unwrap_or(i32::MIN / 2))
                .collect();
            new_dag_edges.sort_unstable_by(|a, b| {
                let ka = beam_best[a.start as usize] + a.base_step_score;
                let kb = beam_best[b.start as usize] + b.base_step_score;
                kb.cmp(&ka)
            });
            new_dag_edges.truncate(MAX_EXPAND_EDGES_PER_POS);
            if let Some(te) = &trusted_edge {
                if !new_dag_edges.iter().any(|e| {
                    e.start == te.start
                        && e.text == te.text
                        && e.base_step_score == te.base_step_score
                }) {
                    new_dag_edges.push(te.clone());
                }
            }
        }

        // Expand kept edges into beam candidates (prev indices cached per start).
        {
            let mut prev_cache: Vec<(usize, Vec<usize>)> = Vec::new();
            for edge in &new_dag_edges {
                if edge.locked {
                    continue; // locked edge already expanded above
                }
                let start = edge.start as usize;
                let idx = match prev_cache.iter().position(|(s, _)| *s == start) {
                    Some(i) => i,
                    None => {
                        prev_cache.push((start, self.diverse_prev_indices(start)));
                        prev_cache.len() - 1
                    }
                };
                let prev_indices = &prev_cache[idx].1;
                self.expand_single_edge_with_prev(edge, prev_indices, &mut candidates_beam);
            }
        }

        if new_trie_states.len() > MAX_TRIE_STATES_PER_POS {
            new_trie_states.sort_unstable_by(|a, b| {
                let ka = a.best_prefix_score + (a.syl_len as i32) * 350 + a.spatial_log_prob;
                let kb = b.best_prefix_score + (b.syl_len as i32) * 350 + b.spatial_log_prob;
                kb.cmp(&ka)
            });
            new_trie_states.truncate(MAX_TRIE_STATES_PER_POS);
        }

        new_dag_edges.sort_unstable_by(|a, b| b.base_step_score.cmp(&a.base_step_score));
        let mut dedup_edges: Vec<DagPhraseEdge> =
            Vec::with_capacity(new_dag_edges.len().min(MAX_DAG_EDGES_PER_POS));
        let mut seen_edge_keys: FxHashSet<(u16, Arc<str>)> = FxHashSet::default();
        for e in new_dag_edges {
            if seen_edge_keys.insert((e.start, e.text.clone())) {
                dedup_edges.push(e);
                if dedup_edges.len() >= MAX_DAG_EDGES_PER_POS {
                    break;
                }
            }
        }

        candidates_beam.sort_unstable_by(|a, b| b.score.cmp(&a.score));
        let mut pruned_beam: Vec<BeamNode> =
            Vec::with_capacity(candidates_beam.len().min(MAX_BEAM_NODES));
        let mut seen_hashes: FxHashSet<u64> = FxHashSet::default();
        // Diversity cap: at most 2 paths per last word. Without it the beam
        // (and the top-10 prev expansion) fills with variants of the same
        // last word, and a path ending in a lower-unigram word that a
        // strong bigram would rescue (搭->捷運, 喝->咖啡) is pruned before
        // the bigram ever gets applied.
        let mut per_last_word: FxHashMap<Arc<str>, usize> = FxHashMap::default();
        for node in candidates_beam {
            if !seen_hashes.insert(node.surface_hash) {
                continue;
            }
            let cnt = per_last_word.entry(node.phrase_text.clone()).or_insert(0);
            if *cnt >= 2 {
                continue;
            }
            *cnt += 1;
            pruned_beam.push(node);
            if pruned_beam.len() >= MAX_BEAM_NODES {
                break;
            }
        }

        self.trie_states[end_pos] = new_trie_states;
        self.dag_edges_to[end_pos] = dedup_edges;
        self.beam[end_pos] = pruned_beam;
    }

    #[allow(clippy::too_many_arguments)]
    #[allow(clippy::too_many_arguments)]
    fn collect_edges(
        &self,
        phrase_start: usize,
        end_pos: usize,
        syl_len: u8,
        syl_ids: &[u16; MAX_PHRASE_SYLLABLES],
        req_tones: &[u8],
        tone_mismatch: bool,
        spatial_log_prob: i32,
        entries: &[LexiconEntry<'_>],
        out_edges: &mut Vec<DagPhraseEdge>,
    ) {
        if entries.is_empty() || self.beam[phrase_start].is_empty() {
            return;
        }
        let explicit_tones_count = req_tones.iter().filter(|&&t| t != 0).count() as i32;
        // McBopomofo Unigram word-length compensation: 2.7^(len - 1)
        let length_comp = ((syl_len as i32) - 1) * self.params.phrase_length_compensation_per_syl;
        let mismatch_pen = if tone_mismatch { TONE_MISMATCH_PENALTY } else { 0 };
        let spatial_term = (spatial_log_prob * self.params.spatial_scale_permille) / 1000;
        let last_sid = syl_ids[(syl_len as usize) - 1];
        // Entries sharing tones_packed share the formatted reading; cache
        // the Arc instead of re-formatting + allocating per entry.
        let mut reading_cache: Vec<(u32, Arc<str>)> = Vec::new();

        for entry in entries {
            if !self.private_mode && self.personal.is_excluded(entry.text) {
                continue;
            }
            let personal_boost = if !self.private_mode {
                self.personal.effective_boost(entry.text)
            } else {
                0
            };
            let recurrence_boost = self.compute_recurrence_boost(entry.text);
            let base_step_score = (entry.score as i32) - self.params.word_boundary_penalty
                + length_comp
                + explicit_tones_count * EXPLICIT_TONE_BONUS
                + personal_boost
                + recurrence_boost
                + spatial_term
                - mismatch_pen;

            let reading: Arc<str> = match reading_cache
                .iter()
                .find(|(tp, _)| *tp == entry.tones_packed)
            {
                Some((_, r)) => r.clone(),
                None => {
                    let r: Arc<str> = Arc::from(
                        Self::format_phrase_reading(
                            &syl_ids[..syl_len as usize],
                            entry.tones_packed,
                        )
                        .as_str(),
                    );
                    reading_cache.push((entry.tones_packed, r.clone()));
                    r
                }
            };
            let edge = DagPhraseEdge {
                start: phrase_start as u16,
                end: end_pos as u16,
                text: Arc::from(entry.text),
                reading,
                base_step_score,
                raw_entry_score: entry.score,
                last_syllable_id: last_sid,
                locked: false,
                tone_mismatch,
            };
            out_edges.push(edge);
        }
    }

    /// Diversity-aware prev selection: scan up to 40 beam nodes but expand
    /// at most 10, at most 1 per last word (the best path per last word is
    /// what the bigram sees). A plain top-10 cut is filled by variants of a
    /// few last words, so a path ending in 搭 never reaches the 捷運 edge
    /// where its bigram bonus applies. Computed once per phrase_start and
    /// shared by every edge emitted from that start.
    fn diverse_prev_indices(&self, start: usize) -> Vec<usize> {
        let mut prev_indices: Vec<usize> = Vec::with_capacity(10);
        // At most 10 distinct last words: linear scan beats a HashMap.
        let mut seen_last_words: Vec<&str> = Vec::with_capacity(10);
        for (idx, node) in self.beam[start].iter().take(40).enumerate() {
            let last = &*node.phrase_text;
            if seen_last_words.contains(&last) {
                continue;
            }
            seen_last_words.push(last);
            prev_indices.push(idx);
            if prev_indices.len() >= 10 {
                break;
            }
        }
        prev_indices
    }

    fn expand_single_edge(&self, edge: &DagPhraseEdge, out_beam: &mut Vec<BeamNode>) {
        let prev_indices = self.diverse_prev_indices(edge.start as usize);
        self.expand_single_edge_with_prev(edge, &prev_indices, out_beam);
    }

    fn expand_single_edge_with_prev(
        &self,
        edge: &DagPhraseEdge,
        prev_indices: &[usize],
        out_beam: &mut Vec<BeamNode>,
    ) {
        let start = edge.start as usize;
        if self.beam[start].is_empty() {
            return;
        }
        for &prev_idx in prev_indices {
            let prev_node = &self.beam[start][prev_idx];
            let bigram_bonus = if start == 0 {
                let left_bg = self.compute_left_context_bigram(&edge.text);
                if left_bg != 0 {
                    left_bg
                } else if self.left_context.is_empty() {
                    self.scale_bigram(self.lexicon.bos_bonus(&edge.text))
                } else {
                    0
                }
            } else {
                let direct_bg = self.compute_bigram_bonus(&prev_node.phrase_text, &edge.text);
                let skip_bg = if prev_node.prev_pos > 0 {
                    let prev2_pos = prev_node.prev_pos as usize;
                    let prev2_idx = prev_node.prev_beam_idx as usize;
                    if let Some(prev2_node) = self.beam.get(prev2_pos).and_then(|b| b.get(prev2_idx)) {
                        self.scale_bigram(
                            self.lexicon
                                .skip_bigram_bonus(&prev2_node.phrase_text, &edge.text),
                        )
                    } else {
                        0
                    }
                } else {
                    0
                };
                direct_bg + skip_bg
            };
            let total_score = prev_node.score + edge.base_step_score + bigram_bonus;
            let surface_hash = fnv1a_extend(prev_node.surface_hash, edge.text.as_bytes());
            out_beam.push(BeamNode {
                score: total_score,
                prev_pos: edge.start,
                prev_beam_idx: prev_idx as u16,
                phrase_text: edge.text.clone(),
                reading: edge.reading.clone(),
                last_syllable_id: edge.last_syllable_id,
                locked: edge.locked,
                surface_hash,
            });
        }
    }

    fn reconstruct_segments(&self, end_pos: usize, beam_idx: usize) -> Vec<ComposingSegment> {
        let mut segs: Vec<ComposingSegment> = Vec::new();
        let mut pos = end_pos;
        let mut idx = beam_idx;
        while pos > 0 {
            let Some(node) = self.beam.get(pos).and_then(|b| b.get(idx)) else {
                break;
            };
            segs.push(ComposingSegment {
                text: node.phrase_text.to_string(),
                reading: node.reading.to_string(),
                start_token: node.prev_pos as usize,
                end_token: pos,
                locked: node.locked,
            });
            pos = node.prev_pos as usize;
            idx = node.prev_beam_idx as usize;
        }
        segs.reverse();
        segs
    }

    /// Bounded Yen's K-Shortest Path (K <= 8) with zero-copy spur search.
    fn path_edge<'a>(&'a self, synthetics: &'a [DagPhraseEdge], pe: PathEdge) -> &'a DagPhraseEdge {
        match pe {
            PathEdge::Dag(end_pos, idx) => &self.dag_edges_to[end_pos][idx],
            PathEdge::Synthetic(idx) => &synthetics[idx],
        }
    }

    fn extract_yen_k_shortest_paths(&self, k_target: usize) -> Vec<Candidate> {
        // Paths are stored as references into `dag_edges_to` (plus a small
        // synthetic-edge side table for beam segments whose edge was cut by
        // the per-position dedup cap) instead of cloning every edge's two
        // heap strings per candidate path. Bigram bonuses are memoized for
        // the whole extraction: spur DPs revisit the same (prev, next)
        // pairs many times and each uncached lookup is up to four binary
        // searches over the 300k-entry corpus table. This was ~95% of
        // snapshot latency at long composing lengths.
        let n = self.tokens.len();
        if n == 0 || self.beam[n].is_empty() {
            return Vec::new();
        }
        let k_capped = k_target.min(8);

        let mut synthetics: Vec<DagPhraseEdge> = Vec::new();

        let mut accepted: Vec<(i32, Vec<PathEdge>)> = Vec::with_capacity(k_capped);
        let mut accepted_texts: FxHashSet<String> = FxHashSet::default();

        let top_segs = self.reconstruct_segments(n, 0);
        let mut top_edges: Vec<PathEdge> = Vec::with_capacity(top_segs.len());
        for seg in &top_segs {
            if let Some(idx) = self.dag_edges_to[seg.end_token]
                .iter()
                .position(|e| e.start as usize == seg.start_token && &*e.text == seg.text.as_str())
            {
                top_edges.push(PathEdge::Dag(seg.end_token, idx));
            } else {
                synthetics.push(DagPhraseEdge {
                    start: seg.start_token as u16,
                    end: seg.end_token as u16,
                    text: Arc::from(seg.text.as_str()),
                    reading: Arc::from(seg.reading.as_str()),
                    base_step_score: 0,
                    raw_entry_score: 0,
                    last_syllable_id: u16::MAX,
                    locked: seg.locked,
                    tone_mismatch: false,
                });
                top_edges.push(PathEdge::Synthetic(synthetics.len() - 1));
            }
        }
        let top_text: String = top_edges
            .iter()
            .map(|&pe| &*self.path_edge(&synthetics, pe).text)
            .collect();
        accepted_texts.insert(top_text);
        accepted.push((self.beam[n][0].score, top_edges));

        let mut pool_b: Vec<(i32, Vec<PathEdge>)> = Vec::new();
        let mut pool_b_texts: FxHashSet<String> = FxHashSet::default();
        let mut bigram_cache: FxHashMap<(&str, &str), i32> = FxHashMap::default();
        let mut left_cache: FxHashMap<&str, i32> = FxHashMap::default();
        let mut spur_dp: Vec<Vec<SpurNode<'_>>> = Vec::new();

        for k in 1..k_capped {
            // Clone the (Copy) edge refs so `accepted` can grow below.
            let prev_edges: Vec<PathEdge> = accepted[k - 1].1.clone();
            let mut root_score = 0i32;
            // Bound spur expansion to at most the last 6 segments for O(1) bounded long-sentence latency
            let spur_window_start = prev_edges.len().saturating_sub(6);

            for spur_idx in 0..prev_edges.len() {
                let spur_edge = self.path_edge(&synthetics, prev_edges[spur_idx]);
                let spur_pos = spur_edge.start as usize;
                let root_slice = &prev_edges[..spur_idx];
                let root_last_word = root_slice
                    .last()
                    .map(|&pe| &*self.path_edge(&synthetics, pe).text)
                    .unwrap_or("");

                if spur_idx >= spur_window_start {
                    let mut forbidden: Vec<(u16, u16, &str)> = Vec::new();
                    for (_, path) in &accepted {
                        if path.len() > spur_idx
                            && path[..spur_idx].iter().zip(root_slice.iter()).all(|(&a, &b)| {
                                let ea = self.path_edge(&synthetics, a);
                                let eb = self.path_edge(&synthetics, b);
                                ea.start == eb.start && ea.end == eb.end && ea.text == eb.text
                            })
                        {
                            let fe = self.path_edge(&synthetics, path[spur_idx]);
                            forbidden.push((fe.start, fe.end, &*fe.text));
                        }
                    }

                    if let Some((spur_score, spur_edges)) = self.best_path_from_spur(
                        spur_pos,
                        root_last_word,
                        &forbidden,
                        &mut bigram_cache,
                        &mut left_cache,
                        &mut spur_dp,
                    ) {
                        let total_score = root_score + spur_score;
                        let mut combined =
                            Vec::with_capacity(root_slice.len() + spur_edges.len());
                        combined.extend_from_slice(root_slice);
                        combined.extend(
                            spur_edges
                                .into_iter()
                                .map(|(end_pos, idx)| PathEdge::Dag(end_pos, idx)),
                        );
                        let surf: String = combined
                            .iter()
                            .map(|&pe| &*self.path_edge(&synthetics, pe).text)
                            .collect();
                        if !accepted_texts.contains(&surf) && pool_b_texts.insert(surf) {
                            pool_b.push((total_score, combined));
                        }
                    }
                }

                let cur_e = self.path_edge(&synthetics, prev_edges[spur_idx]);
                let bg = if spur_pos == 0 {
                    *left_cache
                        .entry(&*cur_e.text)
                        .or_insert_with(|| self.compute_left_context_bigram(&cur_e.text))
                } else {
                    *bigram_cache
                        .entry((root_last_word, &*cur_e.text))
                        .or_insert_with(|| {
                            self.compute_bigram_bonus(root_last_word, &cur_e.text)
                        })
                };
                root_score += cur_e.base_step_score + bg;
            }

            if pool_b.is_empty() {
                break;
            }
            let mut best_i = 0usize;
            for i in 1..pool_b.len() {
                if pool_b[i].0 > pool_b[best_i].0 {
                    best_i = i;
                }
            }
            let best = pool_b.swap_remove(best_i);
            let surf: String = best
                .1
                .iter()
                .map(|&pe| &*self.path_edge(&synthetics, pe).text)
                .collect();
            accepted_texts.insert(surf);
            accepted.push(best);
        }

        // Apply gentle sentence-end (EOS) prior only to multi-segment final paths so
        // mid-sentence beam states stay completely unpolluted while sentence-final
        // particles (了/嗎/呢/吧/啊) win cleanly at sentence end.
        let mut any_eos = false;
        for (score, edges) in &mut accepted {
            if edges.len() >= 2 {
                if let Some(&last_pe) = edges.last() {
                    let eos = self.scale_bigram(
                        self.lexicon
                            .eos_bonus(&self.path_edge(&synthetics, last_pe).text),
                    );
                    if eos != 0 {
                        *score += eos;
                        any_eos = true;
                    }
                }
            }
        }
        if any_eos {
            accepted.sort_by(|a, b| b.0.cmp(&a.0));
        }

        accepted
            .into_iter()
            .map(|(score, edges)| {
                let text: String = edges
                    .iter()
                    .map(|&pe| &*self.path_edge(&synthetics, pe).text)
                    .collect();
                let reading = edges
                    .iter()
                    .map(|&pe| &*self.path_edge(&synthetics, pe).reading)
                    .filter(|r| !r.is_empty())
                    .collect::<Vec<_>>()
                    .join(" ");
                Candidate {
                    text,
                    reading,
                    start_token: 0,
                    consumed_tokens: n,
                    score,
                    is_full_sentence: true,
                    is_correction: false,
                }
            })
            .collect()
    }

    fn best_path_from_spur<'a>(
        &'a self,
        spur_pos: usize,
        root_last_word: &'a str,
        forbidden: &[(u16, u16, &str)],
        bigram_cache: &mut FxHashMap<(&'a str, &'a str), i32>,
        left_cache: &mut FxHashMap<&'a str, i32>,
        dp: &mut Vec<Vec<SpurNode<'a>>>,
    ) -> Option<(i32, Vec<(usize, usize)>)> {
        let n = self.tokens.len();
        if dp.len() < n + 1 {
            dp.resize_with(n + 1, Vec::new);
        }
        for slot in dp.iter_mut() {
            slot.clear();
        }
        dp[spur_pos].push(SpurNode {
            score: 0,
            prev_pos: spur_pos as u16,
            prev_idx: 0,
            edge_idx: u16::MAX,
            last_word: root_last_word,
        });

        let mut cands: Vec<SpurNode<'a>> = Vec::with_capacity(24);
        for pos in (spur_pos + 1)..=n {
            cands.clear();
            let edges = &self.dag_edges_to[pos];
            let edge_limit = edges.len().min(16);
            for (e_idx, edge) in edges[..edge_limit].iter().enumerate() {
                let st = edge.start as usize;
                if st < spur_pos || dp[st].is_empty() {
                    continue;
                }
                if st == spur_pos
                    && forbidden
                        .iter()
                        .any(|&(fs, fe, ft)| fs == edge.start && fe == edge.end && ft == &*edge.text)
                {
                    continue;
                }
                for (p_idx, pnode) in dp[st].iter().enumerate() {
                    let bg = if st == 0 {
                        *left_cache
                            .entry(&*edge.text)
                            .or_insert_with(|| self.compute_left_context_bigram(&edge.text))
                    } else {
                        *bigram_cache
                            .entry((pnode.last_word, &*edge.text))
                            .or_insert_with(|| {
                                self.compute_bigram_bonus(pnode.last_word, &edge.text)
                            })
                    };
                    cands.push(SpurNode {
                        score: pnode.score + edge.base_step_score + bg,
                        prev_pos: st as u16,
                        prev_idx: p_idx as u8,
                        edge_idx: e_idx as u16,
                        last_word: &*edge.text,
                    });
                }
            }
            if cands.is_empty() {
                continue;
            }
            cands.sort_unstable_by(|a, b| b.score.cmp(&a.score));
            let mut kept: Vec<SpurNode<'a>> = Vec::with_capacity(2);
            for &c in &cands {
                if !kept.iter().any(|k| k.last_word == c.last_word) {
                    kept.push(c);
                    if kept.len() >= 2 {
                        break;
                    }
                }
            }
            dp[pos] = kept;
        }

        let best_end = dp[n].first()?;
        let best_score = best_end.score;
        let mut path: Vec<(usize, usize)> = Vec::new();
        let mut cur_pos = n;
        let mut cur_idx = 0usize;
        while cur_pos > spur_pos {
            let node = dp[cur_pos][cur_idx];
            path.push((cur_pos, node.edge_idx as usize));
            cur_idx = node.prev_idx as usize;
            cur_pos = node.prev_pos as usize;
        }
        path.reverse();
        Some((best_score, path))
    }

    /// Compute Lingxi-style left sidebar exact starting-syllable options for nine-grid mode.
    /// Always enumerates ALL valid starting syllables from `tokens[0..1..4]` (ignoring active head lock
    /// so the user can freely switch between locked syllables or tap again to unlock!).
    pub fn compute_head_syllables(&self) -> Vec<HeadSyllableOption> {
        let n = self.tokens.len();
        if self.layout.id.is_41_key() || n == 0 {
            return Vec::new();
        }
        let mut scored: Vec<(i32, HeadSyllableOption)> = Vec::new();
        let mut seen: HashSet<(u16, usize)> = HashSet::new();

        let max_end = n.min(4);
        for end_pos in 1..=max_end {
            let (sym_end, tone_filter) = match self.tokens[end_pos - 1] {
                InputToken::Tone(t) => (end_pos - 1, t),
                _ => (end_pos, 0u8),
            };
            if sym_end == 0 || sym_end > 3 {
                continue;
            }
            if self.tokens[..sym_end]
                .iter()
                .any(|t| matches!(t, InputToken::Tone(_)))
            {
                continue;
            }
            let masks = [
                self.token_sym_mask(self.tokens[0]),
                if sym_end >= 2 {
                    self.token_sym_mask(self.tokens[1])
                } else {
                    0
                },
                if sym_end >= 3 {
                    self.token_sym_mask(self.tokens[2])
                } else {
                    0
                },
            ];
            let lp_tables: [Option<[i16; 37]>; 3] = [
                self.token_spatial_lp_table(self.tokens[0]),
                if sym_end >= 2 {
                    self.token_spatial_lp_table(self.tokens[1])
                } else {
                    None
                },
                if sym_end >= 3 {
                    self.token_spatial_lp_table(self.tokens[2])
                } else {
                    None
                },
            ];
            let mut tmp_spans = Vec::new();
            // Temporarily evaluate without head_syllable_lock filter
            self.match_syllables_unfiltered(
                0,
                sym_end,
                &masks,
                &lp_tables,
                tone_filter,
                &mut tmp_spans,
            );
            for sp in tmp_spans {
                if !seen.insert((sp.syllable_id, end_pos)) {
                    continue;
                }
                let Some(root_node) = self.lexicon.root_child(sp.syllable_id) else {
                    continue;
                };
                let best_entry_sc = self
                    .lexicon
                    .node_entry(root_node, 0)
                    .map(|e| e.score as i32)
                    .unwrap_or(-9000);
                // Prefer longer valid starting syllables slightly (e.g. ㄊㄞ over bare ㄜ)
                let rank_sc = best_entry_sc + (sym_end as i32) * 420 + sp.spatial_log_prob;
                let selected = self.head_syllable_lock == Some((sp.syllable_id, end_pos));
                scored.push((
                    rank_sc,
                    HeadSyllableOption {
                        syllable_id: sp.syllable_id,
                        text: SYLLABLES[sp.syllable_id as usize].text.to_string(),
                        end_token: end_pos,
                        selected,
                    },
                ));
            }
        }

        scored.sort_unstable_by(|a, b| {
            b.1.selected
                .cmp(&a.1.selected)
                .then_with(|| b.0.cmp(&a.0))
        });
        scored.into_iter().take(8).map(|(_, opt)| opt).collect()
    }

    fn match_syllables_unfiltered(
        &self,
        start: u16,
        len: usize,
        masks: &[u64; 3],
        lp_tables: &[Option<[i16; 37]>; 3],
        tone_filter: u8,
        out: &mut Vec<SylSpan>,
    ) {
        let mut push_if_valid = |init: u8, med: u8, fin: u8, spatial_log_prob: i32| {
            if let Some(sid) = self.phonology.lookup_syllable(init, med, fin) {
                if tone_filter != 0 {
                    let valid_tones = self.phonology.valid_tones_mask(sid);
                    if (valid_tones & (1u8 << (tone_filter - 1))) == 0 {
                        return;
                    }
                }
                out.push(SylSpan {
                    start,
                    syllable_id: sid,
                    tone_filter,
                    tone_mismatch: false,
                    spatial_log_prob,
                });
            }
        };
        match len {
            1 => {
                let mut m = masks[0];
                while m != 0 {
                    let s = m.trailing_zeros() as u8;
                    m &= m - 1;
                    let lp = Self::sym_spatial_lp(&lp_tables[0], s);
                    if is_initial(s) {
                        push_if_valid(s, NONE_SYM, NONE_SYM, lp);
                    } else if is_medial(s) {
                        push_if_valid(NONE_SYM, s, NONE_SYM, lp);
                    } else if is_final(s) {
                        push_if_valid(NONE_SYM, NONE_SYM, s, lp);
                    }
                }
            }
            2 => {
                let mut a = masks[0];
                while a != 0 {
                    let s0 = a.trailing_zeros() as u8;
                    a &= a - 1;
                    let lp0 = Self::sym_spatial_lp(&lp_tables[0], s0);
                    let mut b = masks[1];
                    while b != 0 {
                        let s1 = b.trailing_zeros() as u8;
                        b &= b - 1;
                        let lp = lp0 + Self::sym_spatial_lp(&lp_tables[1], s1);
                        if is_initial(s0) && is_medial(s1) {
                            push_if_valid(s0, s1, NONE_SYM, lp);
                        } else if is_initial(s0) && is_final(s1) {
                            push_if_valid(s0, NONE_SYM, s1, lp);
                        } else if is_medial(s0) && is_final(s1) {
                            push_if_valid(NONE_SYM, s0, s1, lp);
                        }
                    }
                }
            }
            3 => {
                let mut a = masks[0] & INITIALS_MASK;
                let b_all = masks[1] & crate::phonology::MEDIALS_MASK;
                let c_all = masks[2] & crate::phonology::FINALS_MASK;
                if a == 0 || b_all == 0 || c_all == 0 {
                    return;
                }
                while a != 0 {
                    let s0 = a.trailing_zeros() as u8;
                    a &= a - 1;
                    let lp0 = Self::sym_spatial_lp(&lp_tables[0], s0);
                    let mut b = b_all;
                    while b != 0 {
                        let s1 = b.trailing_zeros() as u8;
                        b &= b - 1;
                        let lp01 = lp0 + Self::sym_spatial_lp(&lp_tables[1], s1);
                        let mut c = c_all;
                        while c != 0 {
                            let s2 = c.trailing_zeros() as u8;
                            c &= c - 1;
                            let lp = lp01 + Self::sym_spatial_lp(&lp_tables[2], s2);
                            push_if_valid(s0, s1, s2, lp);
                        }
                    }
                }
            }
            _ => {}
        }
    }

    fn find_conservative_neighbor_correction(
        &self,
        already_seen: &FxHashSet<String>,
    ) -> Option<Candidate> {
        let n = self.tokens.len();
        if !(2..=9).contains(&n)
            || !self.locks.is_empty()
            || self.head_syllable_lock.is_some()
            || self.focus_span.is_some()
        {
            return None;
        }
        // Nine-grid: substitute a fuzzy key with a physically adjacent key.
        // 41-key: substitute an exact symbol with a physically adjacent
        // symbol on the Daqian grid (same conservative gates + slot 4).
        let fuzzy_positions: Vec<usize> = self
            .tokens
            .iter()
            .enumerate()
            .filter_map(|(i, t)| match t {
                InputToken::FuzzyKey(_)
                | InputToken::ExactSymbol(_)
                | InputToken::Spatial41 { .. }
                | InputToken::SpatialKey { .. } => Some(i),
                _ => None,
            })
            .collect();
        if fuzzy_positions.is_empty() {
            return None;
        }

        let has_strong_direct_phrase = self.dag_edges_to[n]
            .iter()
            .any(|e| e.start == 0 && !e.tone_mismatch && (e.raw_entry_score as i32) >= -4300);
        if has_strong_direct_phrase {
            return None;
        }
        if let Some(top) = self.beam[n].first() {
            if top.score > -3200 - (n as i32) * 580 {
                return None;
            }
        }

        let mut best_corr: Option<(i32, String, String)> = None;
        let mut modified = self.tokens.clone();

        for &pos in &fuzzy_positions {
            let orig = self.tokens[pos];
            let substitutes: Vec<InputToken> = match orig {
                InputToken::FuzzyKey(orig_k) => self
                    .layout
                    .adjacent_keys(orig_k)
                    .iter()
                    .map(|&adj_k| InputToken::FuzzyKey(adj_k))
                    .collect(),
                InputToken::SpatialKey {
                    primary,
                    choices,
                    count,
                } => self
                    .layout
                    .adjacent_keys(primary)
                    .iter()
                    .filter(|&&adj_k| {
                        !choices[..(count as usize).min(4)]
                            .iter()
                            .any(|c| c.key_byte == adj_k)
                    })
                    .map(|&adj_k| InputToken::FuzzyKey(adj_k))
                    .collect(),
                InputToken::ExactSymbol(sym) | InputToken::Spatial41 { primary: sym, .. }
                    if self.layout.id.is_41_key() =>
                {
                    adjacent_symbols_41(sym)
                        .into_iter()
                        .map(InputToken::ExactSymbol)
                        .collect()
                }
                _ => Vec::new(),
            };
            for sub in substitutes {
                modified[pos] = sub;
                if let Some((sc, text, reading)) =
                    self.lookup_direct_full_phrase_for_tokens(&modified, already_seen)
                {
                    if sc >= CORRECTION_HIGH_FREQ_FLOOR {
                        if best_corr.as_ref().map(|b| sc > b.0).unwrap_or(true) {
                            best_corr = Some((sc, text, reading));
                        }
                    }
                }
            }
            modified[pos] = orig;
        }

        best_corr.map(|(score, text, reading)| Candidate {
            text,
            reading,
            start_token: 0,
            consumed_tokens: n,
            score,
            is_full_sentence: true,
            is_correction: true,
        })
    }

    fn lookup_direct_full_phrase_for_tokens(
        &self,
        toks: &[InputToken],
        already_seen: &FxHashSet<String>,
    ) -> Option<(i32, String, String)> {
        let n = toks.len();
        let mut states: Vec<Vec<(u32, u8, [u16; MAX_PHRASE_SYLLABLES], [u8; MAX_PHRASE_SYLLABLES])>> =
            vec![Vec::new(); n + 1];

        for end_pos in 1..=n {
            let (sym_end, tone_filter) = match toks[end_pos - 1] {
                InputToken::Tone(t) => (end_pos - 1, t),
                _ => (end_pos, 0u8),
            };
            if sym_end == 0 {
                continue;
            }
            let mut spans = Vec::new();
            for len in 1..=3usize {
                if len > sym_end {
                    break;
                }
                let start = sym_end - len;
                if matches!(toks[start], InputToken::Tone(_)) {
                    break;
                }
                let masks = [
                    self.token_sym_mask(toks[start]),
                    if len >= 2 {
                        self.token_sym_mask(toks[start + 1])
                    } else {
                        0
                    },
                    if len >= 3 {
                        self.token_sym_mask(toks[start + 2])
                    } else {
                        0
                    },
                ];
                self.match_syllables_unfiltered(
                    start as u16,
                    len,
                    &masks,
                    &[None, None, None],
                    tone_filter,
                    &mut spans,
                );
            }

            for span in spans {
                let start = span.start as usize;
                if start == 0 {
                    if let Some(root_node) = self.lexicon.root_child(span.syllable_id) {
                        let mut sids = [0u16; MAX_PHRASE_SYLLABLES];
                        sids[0] = span.syllable_id;
                        let mut tones = [0u8; MAX_PHRASE_SYLLABLES];
                        tones[0] = span.tone_filter;
                        states[end_pos].push((root_node, 1, sids, tones));
                    }
                } else if !states[start].is_empty() {
                    let prev_list = states[start].clone();
                    for (node_id, slen, mut sids, mut tones) in prev_list {
                        if (slen as usize) >= MAX_PHRASE_SYLLABLES {
                            continue;
                        }
                        if let Some(nxt) = self.lexicon.step_child(node_id, span.syllable_id) {
                            let nl = slen as usize + 1;
                            sids[nl - 1] = span.syllable_id;
                            tones[nl - 1] = span.tone_filter;
                            states[end_pos].push((nxt, nl as u8, sids, tones));
                        }
                    }
                }
            }
            if states[end_pos].len() > 48 {
                states[end_pos].truncate(48);
            }
        }

        let mut best: Option<(i32, String, String)> = None;
        let mut entries = Vec::with_capacity(4);
        for (node_id, slen, sids, tones) in &states[n] {
            if *slen < 2 {
                continue;
            }
            entries.clear();
            self.lexicon
                .collect_matching_entries(*node_id, &tones[..*slen as usize], 3, &mut entries);
            for e in &entries {
                if (!self.private_mode && self.personal.is_excluded(e.text))
                    || already_seen.contains(e.text)
                {
                    continue;
                }
                let sc = e.score as i32;
                if best.as_ref().map(|b| sc > b.0).unwrap_or(true) {
                    let reading =
                        Self::format_phrase_reading(&sids[..*slen as usize], e.tones_packed);
                    best = Some((sc, e.text.to_string(), reading));
                }
            }
        }
        best
    }

    fn collect_focus_span_candidates(&self, fs: usize, fe: usize, limit: usize) -> Vec<Candidate> {
        let mut raw: Vec<Candidate> = Vec::new();
        let mut entries = Vec::new();

        for st in &self.trie_states[fe] {
            if st.phrase_start as usize != fs {
                continue;
            }
            entries.clear();
            self.lexicon.collect_matching_entries(
                st.node_id,
                &st.req_tones[..st.syl_len as usize],
                32,
                &mut entries,
            );
            for e in &entries {
                if !self.private_mode && self.personal.is_excluded(e.text) {
                    continue;
                }
                let reading =
                    Self::format_phrase_reading(&st.syl_ids[..st.syl_len as usize], e.tones_packed);
                let boost = if !self.private_mode {
                    self.personal.effective_boost(e.text)
                } else {
                    0
                };
                raw.push(Candidate {
                    text: e.text.to_string(),
                    reading,
                    start_token: fs,
                    consumed_tokens: fe - fs,
                    score: (e.score as i32) + boost,
                    is_full_sentence: false,
                    is_correction: false,
                });
            }
        }

        for span in &self.syl_spans_ending[fe] {
            if span.start as usize != fs {
                continue;
            }
            if let Some(root_node) = self.lexicon.root_child(span.syllable_id) {
                entries.clear();
                self.lexicon
                    .collect_matching_entries(root_node, &[span.tone_filter], 48, &mut entries);
                for e in &entries {
                    if !self.private_mode && self.personal.is_excluded(e.text) {
                        continue;
                    }
                    let reading =
                        PhonologyTable::format_syllable_with_tone(span.syllable_id, e.tone_at(0));
                    raw.push(Candidate {
                        text: e.text.to_string(),
                        reading,
                        start_token: fs,
                        consumed_tokens: fe - fs,
                        score: e.score as i32,
                        is_full_sentence: false,
                        is_correction: false,
                    });
                }
            }
        }

        raw.sort_unstable_by(|a, b| b.score.cmp(&a.score));
        // Re-focusing an already-locked segment: its current text stays
        // selectable (first) even if the lexicon ranking dropped it.
        if let Some(lock) = self
            .locks
            .iter()
            .find(|l| l.start_token == fs && l.end_token == fe)
        {
            if !raw.iter().any(|c| c.text == lock.text) {
                raw.insert(
                    0,
                    Candidate {
                        text: lock.text.clone(),
                        reading: lock.reading.clone(),
                        start_token: fs,
                        consumed_tokens: fe - fs,
                        score: i32::MAX / 2,
                        is_full_sentence: false,
                        is_correction: false,
                    },
                );
            }
        }
        let mut out = Vec::with_capacity(limit);
        let mut seen = HashSet::new();
        for c in raw {
            if seen.insert(c.text.clone()) {
                out.push(c);
                if out.len() >= limit {
                    break;
                }
            }
        }
        out
    }

    pub fn compute_dimming_mask(&self) -> u64 {
        let n = self.tokens.len();
        if n == 0 || matches!(self.tokens[n - 1], InputToken::Tone(_)) {
            return ALL_SYMBOLS_MASK;
        }
        let last_mask = self.token_primary_mask(self.tokens[n - 1]);
        let prev_mask = if n >= 2 && !matches!(self.tokens[n - 2], InputToken::Tone(_)) {
            self.token_primary_mask(self.tokens[n - 2])
        } else {
            0
        };
        let mut cont_mask = 0u64;

        let mut inits = last_mask & INITIALS_MASK;
        while inits != 0 {
            let init = inits.trailing_zeros() as u8;
            inits &= inits - 1;
            cont_mask |= self.phonology.valid_continuations_after_initial(init);
        }

        let mut meds = last_mask & crate::phonology::MEDIALS_MASK;
        while meds != 0 {
            let med = meds.trailing_zeros() as u8;
            meds &= meds - 1;
            cont_mask |= self.phonology.valid_continuations_after_medial(med);
        }

        let prev_inits_all = prev_mask & INITIALS_MASK;
        let last_meds_all = last_mask & crate::phonology::MEDIALS_MASK;
        if prev_inits_all != 0 && last_meds_all != 0 {
            let mut pi = prev_inits_all;
            while pi != 0 {
                let init = pi.trailing_zeros() as u8;
                pi &= pi - 1;
                let mut lm = last_meds_all;
                while lm != 0 {
                    let med = lm.trailing_zeros() as u8;
                    lm &= lm - 1;
                    cont_mask |= self
                        .phonology
                        .valid_continuations_after_initial_medial(init, med);
                }
            }
        }

        if cont_mask == 0 {
            ALL_SYMBOLS_MASK
        } else {
            INITIALS_MASK | cont_mask
        }
    }

    pub fn compute_valid_tones_mask(&self) -> u8 {
        self.compute_valid_tones_mask_at(self.tokens.len())
    }

    fn compute_valid_tones_mask_at(&self, end_pos: usize) -> u8 {
        let n = end_pos.min(self.tokens.len());
        if n == 0 {
            return 0x1F;
        }
        let check_pos = if matches!(self.tokens[n - 1], InputToken::Tone(_)) {
            n - 1
        } else {
            n
        };
        if check_pos == 0 {
            return 0x1F;
        }
        if let Some(top) = self.beam[check_pos].first() {
            if top.last_syllable_id != u16::MAX {
                let m = self.phonology.valid_tones_mask(top.last_syllable_id);
                if m != 0 {
                    return m;
                }
            }
        }
        let mut union_mask = 0u8;
        for span in &self.syl_spans_ending[check_pos] {
            union_mask |= self.phonology.valid_tones_mask(span.syllable_id);
        }
        if union_mask == 0 {
            0x0F
        } else {
            union_mask
        }
    }

    pub fn compute_expecting_tone(&self) -> bool {
        let n = self.tokens.len();
        if n == 0 || matches!(self.tokens[n - 1], InputToken::Tone(_)) {
            return false;
        }
        // Expect tone when trailing token is a final OR already completes a valid syllable
        if let Some(sym) = self.tokens[n - 1].primary_symbol() {
            if is_final(sym) {
                return true;
            }
        }
        !self.syl_spans_ending[n].is_empty()
    }

    fn format_raw_tail(&self, from_pos: usize) -> String {
        let mut out = String::new();
        for &tok in &self.tokens[from_pos..] {
            match tok {
                InputToken::ExactSymbol(sid) | InputToken::Spatial41 { primary: sid, .. } => {
                    if let Some(ch) = sym_to_char(sid) {
                        out.push(ch);
                    }
                }
                InputToken::FuzzyKey(k) | InputToken::SpatialKey { primary: k, .. } => {
                    let mask = self.layout.symbols_for_key(k);
                    if mask != 0 {
                        let first_sym = mask.trailing_zeros() as u8;
                        if let Some(ch) = sym_to_char(first_sym) {
                            out.push(ch);
                        }
                    }
                }
                InputToken::Tone(t) => {
                    if let Some(tc) = tone_to_char(t) {
                        out.push(tc);
                    }
                }
            }
        }
        out
    }

    pub fn snapshot(&self, session_id: u64, top_k: usize) -> DecodeSnapshot {
        let n = self.tokens.len();
        let active_tone = match self.tokens.last() {
            Some(InputToken::Tone(t)) => *t,
            _ => 0,
        };
        let dimming_mask = self.compute_dimming_mask();
        let valid_tones_mask = self.compute_valid_tones_mask();
        let expecting_tone = self.compute_expecting_tone();

        if n == 0 {
            return DecodeSnapshot {
                session_id,
                layout: self.layout.id,
                composing_reading: String::new(),
                dimming_mask,
                valid_tones_mask,
                active_tone: 0,
                expecting_tone: false,
                token_count: 0,
                head_syllables: Vec::new(),
                segments: Vec::new(),
                focus_start: None,
                focus_end: None,
                candidates: Vec::new(),
            };
        }

        let limit = top_k.max(4);
        let is_41 = self.layout.id.is_41_key();
        let head_syllables = if is_41 {
            Vec::new()
        } else {
            self.compute_head_syllables()
        };

        let mut candidates: Vec<Candidate> = Vec::with_capacity(limit);
        let mut seen_texts: FxHashSet<String> = FxHashSet::default();
        // First token not covered by a lock (segment-lock anchor).
        let anchor = (0..n)
            .find(|&i| !self.locks.iter().any(|l| i >= l.start_token && i < l.end_token))
            .unwrap_or(n);

        // Compute composing reading & segments:
        // In 41-key mode, `composing_reading` is strictly immutable raw typed Bopomofo (no injected tones!).
        let (segments, composing_reading) = if is_41 {
            let (syls, consumed_end) = self.segment_41_key_deterministic();
            let raw_reading = self.format_41_key_immutable_raw(&syls, consumed_end);
            let segs = if !self.beam[n].is_empty() {
                self.reconstruct_segments(n, 0)
            } else if consumed_end > 0 && !self.beam[consumed_end].is_empty() {
                self.reconstruct_segments(consumed_end, 0)
            } else {
                Vec::new()
            };
            (segs, raw_reading)
        } else if !self.beam[n].is_empty() {
            let segs = self.reconstruct_segments(n, 0);
            let reading = segs
                .iter()
                .map(|s| s.reading.as_str())
                .filter(|r| !r.is_empty())
                .collect::<Vec<_>>()
                .join(" ");
            (segs, reading)
        } else {
            let mut best_p = 0usize;
            for p in (1..n).rev() {
                if !self.beam[p].is_empty() {
                    best_p = p;
                    break;
                }
            }
            let tail_str = self.format_raw_tail(best_p);
            if best_p > 0 {
                let mut segs = self.reconstruct_segments(best_p, 0);
                let prefix_reading = segs
                    .iter()
                    .map(|s| s.reading.as_str())
                    .filter(|r| !r.is_empty())
                    .collect::<Vec<_>>()
                    .join(" ");
                if !tail_str.is_empty() {
                    segs.push(ComposingSegment {
                        text: tail_str.clone(),
                        reading: tail_str.clone(),
                        start_token: best_p,
                        end_token: n,
                        locked: false,
                    });
                }
                let reading = if tail_str.is_empty() {
                    prefix_reading
                } else {
                    format!("{prefix_reading} {tail_str}")
                };
                (segs, reading)
            } else {
                (Vec::new(), tail_str)
            }
        };

        // Focus-edit mode
        if let Some((fs, fe)) = self.focus_span {
            let focus_cands = self.collect_focus_span_candidates(fs, fe, limit);
            return DecodeSnapshot {
                session_id,
                layout: self.layout.id,
                composing_reading,
                dimming_mask,
                valid_tones_mask,
                active_tone,
                expecting_tone,
                token_count: n,
                head_syllables,
                segments,
                focus_start: Some(fs),
                focus_end: Some(fe),
                candidates: focus_cands,
            };
        }

        // Tier 1: Full-coverage Yen's K-Shortest Path sentences (K <= 8)
        if !self.beam[n].is_empty() {
            let yen_cap = if n <= 4 { YEN_K_PATHS.min(limit) } else { 3.min(limit) };
            for c in self.extract_yen_k_shortest_paths(yen_cap) {
                if seen_texts.insert(c.text.clone()) {
                    candidates.push(c);
                    if candidates.len() >= yen_cap {
                        break;
                    }
                }
            }
        } else if !segments.is_empty() {
            let valid_end = segments
                .iter()
                .filter(|s| s.end_token < n)
                .map(|s| s.end_token)
                .max()
                .unwrap_or(0);
            if valid_end > 0 && !self.beam[valid_end].is_empty() {
                let p_segs = self.reconstruct_segments(valid_end, 0);
                let text: String = p_segs.iter().map(|s| s.text.as_str()).collect();
                let reading = p_segs
                    .iter()
                    .map(|s| s.reading.as_str())
                    .collect::<Vec<_>>()
                    .join(" ");
                if seen_texts.insert(text.clone()) {
                    candidates.push(Candidate {
                        text,
                        reading,
                        start_token: 0,
                        consumed_tokens: valid_end,
                        score: self.beam[valid_end][0].score,
                        is_full_sentence: false,
                        is_correction: false,
                    });
                }
            }
        }

        // 41-key abbreviation sits AFTER Tier 1 exact/full-syllable candidates:
        // it may lead only when no exact full-coverage candidate exists, and
        // the lookup itself is guarded to inputs that cannot form legal
        // complete syllables. Strictly disabled in nine-grid modes.
        if is_41 && candidates.len() < limit && self.locks.is_empty() {
            if let Some(abbr_cand) = self.lookup_41_key_abbreviation() {
                if seen_texts.insert(abbr_cand.text.clone()) {
                    candidates.push(abbr_cand);
                }
            }
        }

        // Tier 2 & Tier 3: segment candidates for the first unlocked span
        // in strict 4 / 3 / 2 round-robin -> 1-char -> demoted. With no
        // locks the anchor is 0 and this is exactly the old head-candidate
        // behavior; after segment locking, candidates target the first
        // unlocked segment (never crossing the next lock) so tapping one
        // locks that segment and decoding continues on the rest.
        // Buckets hold allocation-free HeadCandidates (index = char len capped
        // at 5); text/reading strings are materialized only on emission.
        if candidates.len() < limit {
            let mut buckets: [Vec<HeadCandidate<'_>>; 6] = Default::default();
            let mut demoted: Vec<HeadCandidate<'_>> = Vec::new();
            let mut tmp_entries: Vec<LexiconEntry<'_>> = Vec::new();

            // Dedup head states by (end_p, node, req_tones): spatial widening
            // creates many variants landing on the same trie node with the
            // same entry set; only the best spatial variant can win.
            let mut seen_head_nodes: FxHashSet<(usize, u32, [u8; MAX_PHRASE_SYLLABLES])> =
                FxHashSet::default();
            // End of the anchor region (next lock start, or buffer end).
            let region_end = self
                .locks
                .iter()
                .map(|l| l.start_token)
                .filter(|&st| st > anchor)
                .min()
                .unwrap_or(n);
            let region_len = region_end.saturating_sub(anchor);
            let prev_locked_text: Option<&str> = self
                .locks
                .iter()
                .find(|l| l.end_token == anchor)
                .map(|l| l.text.as_str());
            for end_p in ((anchor + 1)..=region_end).rev() {
                // Best spatial variant first so dedup keeps it.
                let mut head_states: Vec<&TriePrefixState> = self.trie_states[end_p]
                    .iter()
                    .filter(|st| st.phrase_start as usize == anchor)
                    .collect();
                head_states.sort_unstable_by(|a, b| b.spatial_log_prob.cmp(&a.spatial_log_prob));
                for st in head_states {
                    if !seen_head_nodes.insert((end_p, st.node_id, st.req_tones)) {
                        continue;
                    }
                    let req = &st.req_tones[..st.syl_len as usize];
                    tmp_entries.clear();
                    self.lexicon
                        .collect_matching_entries(st.node_id, req, 64, &mut tmp_entries);
                    for entry in &tmp_entries {
                        if !self.private_mode && self.personal.is_excluded(entry.text) {
                            continue;
                        }
                        let personal_boost = if !self.private_mode {
                            self.personal.effective_boost(entry.text)
                        } else {
                            0
                        };
                        let bg = if anchor == 0 {
                            self.compute_left_context_bigram(entry.text)
                        } else if let Some(prev) = prev_locked_text {
                            self.compute_bigram_bonus(prev, entry.text)
                        } else {
                            0
                        };
                        let sort_score = (entry.score as i32)
                            + ((st.syl_len as i32) - 1) * self.params.phrase_length_compensation_per_syl
                            + personal_boost
                            + bg
                            + st.spatial_log_prob;

                        let cand = HeadCandidate {
                            text: entry.text,
                            start_token: anchor,
                            syl_ids: st.syl_ids,
                            syl_len: st.syl_len,
                            tones_packed: entry.tones_packed,
                            consumed_tokens: end_p - anchor,
                            score: sort_score,
                        };
                        if st.tone_mismatch {
                            demoted.push(cand);
                        } else {
                            let clen = entry.text.chars().count().min(5);
                            buckets[clen].push(cand);
                        }
                    }
                }
            }

            // Full-coverage candidates first, then score: a candidate that
            // consumes the whole composing buffer (e.g. every ㄐㄧㄢˋ homophone)
            // must outrank partial-consumption alternatives (e.g. ㄐㄧ singles
            // or 愛吃 consuming only 2 of 4 tokens), otherwise the phrase
            // buckets fill the whole list and common homophones like 鍵 vanish.
            for list in buckets.iter_mut().skip(1) {
                list.sort_unstable_by(|a, b| {
                    b.consumed_tokens
                        .cmp(&a.consumed_tokens)
                        .then_with(|| b.score.cmp(&a.score))
                });
            }

            // Reserve slots for single-char candidates so the expanded
            // 「單字」section is never starved by phrase buckets.
            let singles_available = buckets[1]
                .iter()
                .filter(|c| {
                    !seen_texts.contains(c.text)
                        && !matches!(c.text, "ˊ" | "ˇ" | "ˋ" | "˙")
                })
                .count();
            let singles_reserve = singles_available.min((limit / 2).max(12));
            let phrase_cap = limit.saturating_sub(singles_reserve);

            let mut deferred_long: Vec<HeadCandidate<'_>> = Vec::new();
            for c in &buckets[5] {
                if candidates.len() < phrase_cap && seen_texts.insert(c.text.to_string()) {
                    candidates.push(c.materialize(n));
                } else if !seen_texts.contains(c.text) {
                    deferred_long.push(*c);
                }
            }

            let mut idx_4 = 0usize;
            let mut idx_3 = 0usize;
            let mut idx_2 = 0usize;
            let b4 = &buckets[4];
            let b3 = &buckets[3];
            let b2 = &buckets[2];

            // First pass: full-coverage phrases only. Partial-consumption
            // phrases (bucket tails) wait until after the singles reserve,
            // so they cannot crowd out homophones in the expanded grid.
            loop {
                if candidates.len() >= phrase_cap {
                    break;
                }
                let mut progressed = false;
                for (bucket, idx) in [(b4, &mut idx_4), (b3, &mut idx_3), (b2, &mut idx_2)] {
                    if candidates.len() >= phrase_cap {
                        break;
                    }
                    while *idx < bucket.len() && seen_texts.contains(bucket[*idx].text) {
                        *idx += 1;
                    }
                    if *idx < bucket.len() && bucket[*idx].consumed_tokens == region_len {
                        let c = &bucket[*idx];
                        *idx += 1;
                        progressed = true;
                        if seen_texts.insert(c.text.to_string()) {
                            candidates.push(c.materialize(n));
                        }
                    }
                }
                if !progressed {
                    break;
                }
            }

            // Reserved single-char slots (full-coverage homophones first).
            let mut singles_emitted = 0usize;
            for c in &buckets[1] {
                if singles_emitted >= singles_reserve || candidates.len() >= limit {
                    break;
                }
                if matches!(c.text, "ˊ" | "ˇ" | "ˋ" | "˙") {
                    demoted.push(*c);
                    continue;
                }
                if seen_texts.insert(c.text.to_string()) {
                    candidates.push(c.materialize(n));
                    singles_emitted += 1;
                }
            }

            for c in &buckets[1] {
                if candidates.len() >= limit {
                    break;
                }
                if matches!(c.text, "ˊ" | "ˇ" | "ˋ" | "˙") {
                    continue;
                }
                if seen_texts.insert(c.text.to_string()) {
                    candidates.push(c.materialize(n));
                }
            }

            // Remaining phrases (partial-consumption ones sit at bucket tails,
            // so they only fill leftover slots), then deferred long phrases,
            // then any remaining singles.
            while candidates.len() < limit
                && (idx_4 < b4.len() || idx_3 < b3.len() || idx_2 < b2.len())
            {
                let mut progressed = false;
                for (bucket, idx) in [(b4, &mut idx_4), (b3, &mut idx_3), (b2, &mut idx_2)] {
                    if candidates.len() >= limit {
                        break;
                    }
                    if *idx < bucket.len() {
                        let c = &bucket[*idx];
                        *idx += 1;
                        progressed = true;
                        if seen_texts.insert(c.text.to_string()) {
                            candidates.push(c.materialize(n));
                        }
                    }
                }
                if !progressed {
                    break;
                }
            }
            for c in deferred_long {
                if candidates.len() >= limit {
                    break;
                }
                if seen_texts.insert(c.text.to_string()) {
                    candidates.push(c.materialize(n));
                }
            }
            demoted.sort_unstable_by(|a, b| b.score.cmp(&a.score));
            for c in demoted {
                if candidates.len() >= limit {
                    break;
                }
                if seen_texts.insert(c.text.to_string()) {
                    candidates.push(c.materialize(n));
                }
            }
        }

        // Segment-lock flow: once any segment is locked, the next segment's
        // candidates move right behind the top full-sentence candidate so
        // locking segment-by-segment does not require opening the expanded
        // grid. No locks -> ordering untouched (eval baseline invariant).
        if !self.locks.is_empty() && candidates.len() > 1 && anchor < n {
            let mut reordered: Vec<Candidate> = Vec::with_capacity(candidates.len());
            reordered.push(candidates[0].clone());
            for c in candidates.iter().skip(1) {
                if c.start_token == anchor && !c.is_full_sentence {
                    reordered.push(c.clone());
                }
            }
            for c in candidates.iter().skip(1) {
                if !(c.start_token == anchor && !c.is_full_sentence) {
                    reordered.push(c.clone());
                }
            }
            candidates = reordered;
        }

        // Conservative single-key adjacent substitution correction strictly at 4th slot (index 3)
        if let Some(corr) = self.find_conservative_neighbor_correction(&seen_texts) {
            let insert_idx = 3.min(candidates.len());
            candidates.insert(insert_idx, corr);
            if candidates.len() > limit {
                candidates.truncate(limit);
            }
        }

        if candidates.is_empty() && n == 1 && self.locks.is_empty() {
            let mask = self.token_sym_mask(self.tokens[0]);
            let mut m = mask;
            while m != 0 && candidates.len() < limit {
                let sym = m.trailing_zeros() as u8;
                m &= m - 1;
                if let Some(ch) = sym_to_char(sym) {
                    let s = ch.to_string();
                    if seen_texts.insert(s.clone()) {
                        candidates.push(Candidate {
                            text: s.clone(),
                            reading: s,
                            start_token: 0,
                            consumed_tokens: 1,
                            score: -9999,
                            is_full_sentence: true,
                            is_correction: false,
                        });
                    }
                }
            }
        }

        DecodeSnapshot {
            session_id,
            layout: self.layout.id,
            composing_reading,
            dimming_mask,
            valid_tones_mask,
            active_tone,
            expecting_tone,
            token_count: n,
            head_syllables,
            segments,
            focus_start: None,
            focus_end: None,
            candidates,
        }
    }

    pub fn max_observed_beam_width(&self) -> usize {
        self.beam.iter().map(|b| b.len()).max().unwrap_or(0)
    }

    pub fn syllable_text(id: u16) -> &'static str {
        SYLLABLES.get(id as usize).map(|s| s.text).unwrap_or("")
    }
}
