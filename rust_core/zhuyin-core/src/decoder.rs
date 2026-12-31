use crate::layout::{LayoutId, LayoutMap};
use crate::lexicon::{LexiconEntry, StaticLexicon};
use crate::phonology::{
    char_to_sym, is_final, is_initial, is_medial, sym_to_char, PhonologyTable, ALL_SYMBOLS_MASK,
    INITIALS_MASK, NONE_SYM,
};
use crate::syllables_data::SYLLABLES;
use std::collections::{HashMap, HashSet};
use std::sync::Arc;

/// Hard upper bound for incremental Beam Search states per step (spec: <= 170).
pub const MAX_BEAM_NODES: usize = 160;
/// Maximum syllables in a single lexicon phrase lookup.
pub const MAX_PHRASE_SYLLABLES: usize = 8;
/// Maximum composing tokens in a single session buffer.
pub const MAX_COMPOSING_TOKENS: usize = 64;
/// Maximum active Trie walk prefixes kept per token position.
const MAX_TRIE_STATES_PER_POS: usize = 160;
/// Maximum lexicon entries expanded per Trie node in the DAG.
const MAX_ENTRIES_PER_NODE_DP: usize = 4;
/// Word boundary penalty (in milli-log10 units) to favor genuine multi-char phrases.
const WORD_BOUNDARY_PENALTY: i32 = 450;
/// Multi-character phrase cohesion bonus per extra syllable (in milli-log10 units).
const PHRASE_COHESION_BONUS_PER_SYL: i32 = 420;
/// Bonus when an explicit tone anchor matches a lexicon entry.
const EXPLICIT_TONE_BONUS: i32 = 120;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum InputToken {
    /// Fuzzy nine-grid key byte ('1'..'9', '0', 'v').
    FuzzyKey(u8),
    /// Exact Bopomofo symbol ID (0..37).
    ExactSymbol(u8),
    /// Explicit tone anchor (1=一, 2=二ˊ, 3=三ˇ, 4=四ˋ, 5=輕˙).
    /// Acts simultaneously as tone filter and hard syllable boundary anchor.
    Tone(u8),
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Candidate {
    pub text: String,
    pub reading: String,
    pub consumed_tokens: usize,
    pub score: i32,
    pub is_full_sentence: bool,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct DecodeSnapshot {
    pub session_id: u64,
    pub layout: LayoutId,
    /// Single-line primary Bopomofo reading for the top path (with tone marks).
    pub composing_reading: String,
    /// 37-bit mask of bright (phonologically valid) symbols for keycap dimming.
    pub dimming_mask: u64,
    /// 5-bit mask of valid tones (bits 0..4 => tones 1..5) for the trailing syllable.
    pub valid_tones_mask: u8,
    /// Active explicit tone at end of buffer (0 = none, 1..=5 = active tone).
    pub active_tone: u8,
    /// Number of input tokens currently in the composing buffer.
    pub token_count: usize,
    /// Immutable Top-K candidates (slot 0 = best joint DAG-DP decode).
    pub candidates: Vec<Candidate>,
}

#[derive(Clone, Copy, Debug)]
struct SylSpan {
    start: u16,
    syllable_id: u16,
    /// 0 = toneless (unspecified), 1..=5 = explicit tone anchor consumed.
    tone_filter: u8,
}

#[derive(Clone, Copy, Debug)]
struct TriePrefixState {
    phrase_start: u16,
    node_id: u32,
    syl_len: u8,
    syl_ids: [u16; MAX_PHRASE_SYLLABLES],
    req_tones: [u8; MAX_PHRASE_SYLLABLES],
    best_prefix_score: i32,
}

#[derive(Clone, Debug)]
struct BeamNode {
    score: i32,
    prev_pos: u16,
    prev_beam_idx: u16,
    phrase_text: String,
    syl_len: u8,
    syl_ids: [u16; MAX_PHRASE_SYLLABLES],
    tones_packed: u32,
    /// Trailing syllable ID for valid-tone and dimming queries.
    last_syllable_id: u16,
    /// Cached prefix surface string for O(1) deduplication inside beam.
    surface_hash: u64,
}

#[inline]
fn fnv1a_extend(mut hash: u64, bytes: &[u8]) -> u64 {
    for &b in bytes {
        hash ^= b as u64;
        hash = hash.wrapping_mul(0x100000001b3);
    }
    hash
}

/// Layer 3 stateful incremental decoding session using memoized DAG-DP (Viterbi)
/// and bounded incremental Beam Search (<= 170 nodes per step).
pub struct DecoderEngine {
    lexicon: Arc<StaticLexicon>,
    phonology: &'static PhonologyTable,
    layout: LayoutMap,
    tokens: Vec<InputToken>,
    /// Memoized Trie prefix states ending at token position `pos` (`0..=tokens.len()`).
    trie_states: Vec<Vec<TriePrefixState>>,
    /// Memoized Viterbi beam states ending at token position `pos` (`0..=tokens.len()`).
    beam: Vec<Vec<BeamNode>>,
    /// Memoized incoming syllable spans ending at `pos` (`0..=tokens.len()`).
    syl_spans_ending: Vec<Vec<SylSpan>>,
    /// Privacy flag: when true (password / IME_FLAG_NO_PERSONALIZED_LEARNING), disables learning/caching.
    private_mode: bool,
    /// Optional small in-memory user boost table (strictly disabled & cleared in private mode).
    session_boost: HashMap<String, i32>,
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
            private_mode: false,
            session_boost: HashMap::new(),
        };
        engine.reset_memo_tables();
        engine
    }

    fn reset_memo_tables(&mut self) {
        self.trie_states.clear();
        self.beam.clear();
        self.syl_spans_ending.clear();
        // Position 0: empty root beam state
        self.trie_states.push(Vec::new());
        self.syl_spans_ending.push(Vec::new());
        self.beam.push(vec![BeamNode {
            score: 0,
            prev_pos: 0,
            prev_beam_idx: 0,
            phrase_text: String::new(),
            syl_len: 0,
            syl_ids: [0; MAX_PHRASE_SYLLABLES],
            tones_packed: 0,
            last_syllable_id: u16::MAX,
            surface_hash: 0xcbf29ce484222325,
        }]);
    }

    pub fn set_layout(&mut self, layout_id: LayoutId) {
        if self.layout.id != layout_id {
            self.layout = LayoutMap::new(layout_id);
            let saved = std::mem::take(&mut self.tokens);
            self.reset_memo_tables();
            for tok in saved {
                self.push_token_internal(tok);
            }
        }
    }

    pub fn layout_id(&self) -> LayoutId {
        self.layout.id
    }

    pub fn set_private_mode(&mut self, enabled: bool) {
        self.private_mode = enabled;
        if enabled {
            self.session_boost.clear();
        }
    }

    pub fn is_private_mode(&self) -> bool {
        self.private_mode
    }

    pub fn clear(&mut self) {
        self.tokens.clear();
        self.reset_memo_tables();
    }

    pub fn token_count(&self) -> usize {
        self.tokens.len()
    }

    pub fn push_fuzzy_key(&mut self, key_byte: u8) -> bool {
        if self.tokens.len() >= MAX_COMPOSING_TOKENS {
            return false;
        }
        let k = key_byte.to_ascii_lowercase();
        if self.layout.symbols_for_key(k) == 0 {
            return false;
        }
        self.push_token_internal(InputToken::FuzzyKey(k));
        true
    }

    pub fn push_exact_symbol(&mut self, sym_id: u8) -> bool {
        if self.tokens.len() >= MAX_COMPOSING_TOKENS || sym_id >= 37 {
            return false;
        }
        self.push_token_internal(InputToken::ExactSymbol(sym_id));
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

    /// Push an explicit tone anchor (1..=5). If the trailing token is already a Tone,
    /// replaces it with `tone`.
    pub fn push_tone(&mut self, tone: u8) -> bool {
        if !(1..=5).contains(&tone) || self.tokens.is_empty() {
            return false;
        }
        if matches!(self.tokens.last(), Some(InputToken::Tone(_))) {
            self.pop_token();
        }
        if self.tokens.is_empty() || self.tokens.len() >= MAX_COMPOSING_TOKENS {
            return false;
        }
        self.push_token_internal(InputToken::Tone(tone));
        true
    }

    /// Side tone button handler: cycles through legal tones (1->2->3->4->5->1)
    /// for the current trailing syllable, automatically skipping illegal tones.
    pub fn cycle_tone(&mut self) -> u8 {
        if self.tokens.is_empty() {
            return 0;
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

    /// O(1) incremental backspace: simply pops the top memoized DP slice.
    pub fn pop_token(&mut self) -> bool {
        if self.tokens.pop().is_some() {
            self.trie_states.pop();
            self.beam.pop();
            self.syl_spans_ending.pop();
            true
        } else {
            false
        }
    }

    /// Commit a chosen candidate consuming `consumed_tokens` from the front of the buffer,
    /// preserving any remaining composing tokens cleanly.
    pub fn commit_candidate(&mut self, text: &str, consumed_tokens: usize) {
        if !self.private_mode && !text.is_empty() && text.chars().count() >= 2 {
            let entry = self.session_boost.entry(text.to_string()).or_insert(0);
            *entry = (*entry + 150).min(600);
        }
        let consume = consumed_tokens.min(self.tokens.len());
        if consume == self.tokens.len() {
            self.clear();
        } else if consume > 0 {
            let remaining: Vec<InputToken> = self.tokens[consume..].to_vec();
            self.tokens.clear();
            self.reset_memo_tables();
            for tok in remaining {
                self.push_token_internal(tok);
            }
        }
    }

    #[inline]
    fn token_sym_mask(&self, tok: InputToken) -> u64 {
        match tok {
            InputToken::FuzzyKey(k) => self.layout.symbols_for_key(k),
            InputToken::ExactSymbol(sym) => 1u64 << sym,
            InputToken::Tone(_) => 0,
        }
    }

    /// Compute all valid Mandarin syllables ending at `end_pos` (`1..=tokens.len()`).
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

        // Syllable spans 1, 2, or 3 symbol tokens immediately before `sym_end`.
        // Reject any span containing an embedded Tone token (hard boundary anchor!).
        for len in 1..=3usize {
            if len > sym_end {
                break;
            }
            let start = sym_end - len;
            // Cannot cross a Tone token inside the symbol span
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
            self.match_syllables_for_masks(start as u16, len, &masks, tone_filter, &mut spans);
        }
        spans
    }

    fn match_syllables_for_masks(
        &self,
        start: u16,
        len: usize,
        masks: &[u64; 3],
        tone_filter: u8,
        out: &mut Vec<SylSpan>,
    ) {
        let mut push_if_valid = |init: u8, med: u8, fin: u8| {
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
                });
            }
        };

        match len {
            1 => {
                let mut m = masks[0];
                while m != 0 {
                    let s = m.trailing_zeros() as u8;
                    m &= m - 1;
                    if is_initial(s) {
                        push_if_valid(s, NONE_SYM, NONE_SYM);
                    } else if is_medial(s) {
                        push_if_valid(NONE_SYM, s, NONE_SYM);
                    } else if is_final(s) {
                        push_if_valid(NONE_SYM, NONE_SYM, s);
                    }
                }
            }
            2 => {
                // Valid 2-symbol combinations: (I, M), (I, F), (M, F)
                let m0 = masks[0];
                let m1 = masks[1];
                let mut a = m0;
                while a != 0 {
                    let s0 = a.trailing_zeros() as u8;
                    a &= a - 1;
                    let mut b = m1;
                    while b != 0 {
                        let s1 = b.trailing_zeros() as u8;
                        b &= b - 1;
                        if is_initial(s0) && is_medial(s1) {
                            push_if_valid(s0, s1, NONE_SYM);
                        } else if is_initial(s0) && is_final(s1) {
                            push_if_valid(s0, NONE_SYM, s1);
                        } else if is_medial(s0) && is_final(s1) {
                            push_if_valid(NONE_SYM, s0, s1);
                        }
                    }
                }
            }
            3 => {
                // Valid 3-symbol combination: strictly (I, M, F)
                let mut a = masks[0] & INITIALS_MASK;
                let b_all = masks[1] & crate::phonology::MEDIALS_MASK;
                let c_all = masks[2] & crate::phonology::FINALS_MASK;
                if a == 0 || b_all == 0 || c_all == 0 {
                    return;
                }
                while a != 0 {
                    let s0 = a.trailing_zeros() as u8;
                    a &= a - 1;
                    let mut b = b_all;
                    while b != 0 {
                        let s1 = b.trailing_zeros() as u8;
                        b &= b - 1;
                        let mut c = c_all;
                        while c != 0 {
                            let s2 = c.trailing_zeros() as u8;
                            c &= c - 1;
                            push_if_valid(s0, s1, s2);
                        }
                    }
                }
            }
            _ => {}
        }
    }

    /// Incremental single-step joint DAG-DP + Trie walk update for appending `tok`.
    fn push_token_internal(&mut self, tok: InputToken) {
        self.tokens.push(tok);
        let end_pos = self.tokens.len();

        let spans = self.compute_syl_spans_ending_at(end_pos);
        let mut new_trie_states: Vec<TriePrefixState> = Vec::new();
        let mut candidates_beam: Vec<BeamNode> = Vec::new();
        let mut matched_entries: Vec<LexiconEntry<'_>> = Vec::with_capacity(MAX_ENTRIES_PER_NODE_DP);

        for &span in &spans {
            let start = span.start as usize;

            // 1. Depth-1 Trie transition (single-syllable words) if `beam[start]` is reachable.
            if let Some(best_prev) = self.beam[start].first() {
                if let Some(root_node) = self.lexicon.root_child(span.syllable_id) {
                    let mut syl_ids = [0u16; MAX_PHRASE_SYLLABLES];
                    syl_ids[0] = span.syllable_id;
                    let mut req_tones = [0u8; MAX_PHRASE_SYLLABLES];
                    req_tones[0] = span.tone_filter;

                    new_trie_states.push(TriePrefixState {
                        phrase_start: span.start,
                        node_id: root_node,
                        syl_len: 1,
                        syl_ids,
                        req_tones,
                        best_prefix_score: best_prev.score,
                    });

                    matched_entries.clear();
                    self.lexicon.collect_matching_entries(
                        root_node,
                        &req_tones[..1],
                        MAX_ENTRIES_PER_NODE_DP,
                        &mut matched_entries,
                    );
                    self.expand_beam_edges(
                        start,
                        1,
                        &syl_ids,
                        &req_tones[..1],
                        &matched_entries,
                        &mut candidates_beam,
                    );
                }
            }

            // 2. Depth 2..=MAX_PHRASE_SYLLABLES Trie transitions extending memoized `trie_states[start]`.
            if !self.trie_states[start].is_empty() {
                for prev_st in &self.trie_states[start] {
                    if (prev_st.syl_len as usize) >= MAX_PHRASE_SYLLABLES {
                        continue;
                    }
                    if let Some(next_node) = self.lexicon.step_child(prev_st.node_id, span.syllable_id)
                    {
                        let new_len = prev_st.syl_len as usize + 1;
                        let mut syl_ids = prev_st.syl_ids;
                        syl_ids[new_len - 1] = span.syllable_id;
                        let mut req_tones = prev_st.req_tones;
                        req_tones[new_len - 1] = span.tone_filter;

                        new_trie_states.push(TriePrefixState {
                            phrase_start: prev_st.phrase_start,
                            node_id: next_node,
                            syl_len: new_len as u8,
                            syl_ids,
                            req_tones,
                            best_prefix_score: prev_st.best_prefix_score,
                        });

                        matched_entries.clear();
                        self.lexicon.collect_matching_entries(
                            next_node,
                            &req_tones[..new_len],
                            MAX_ENTRIES_PER_NODE_DP,
                            &mut matched_entries,
                        );
                        self.expand_beam_edges(
                            prev_st.phrase_start as usize,
                            new_len as u8,
                            &syl_ids,
                            &req_tones[..new_len],
                            &matched_entries,
                            &mut candidates_beam,
                        );
                    }
                }
            }
        }

        // Prune active Trie prefix states to bounded beam width (prefer higher prefix score + longer match).
        if new_trie_states.len() > MAX_TRIE_STATES_PER_POS {
            new_trie_states.sort_unstable_by(|a, b| {
                let ka = a.best_prefix_score + (a.syl_len as i32) * 350;
                let kb = b.best_prefix_score + (b.syl_len as i32) * 350;
                kb.cmp(&ka)
            });
            new_trie_states.truncate(MAX_TRIE_STATES_PER_POS);
        }

        // Sort and deduplicate beam hypotheses, strictly enforcing `<= MAX_BEAM_NODES` (<= 170).
        candidates_beam.sort_unstable_by(|a, b| b.score.cmp(&a.score));
        let mut pruned_beam: Vec<BeamNode> =
            Vec::with_capacity(candidates_beam.len().min(MAX_BEAM_NODES));
        let mut seen_hashes: HashSet<u64> = HashSet::with_capacity(MAX_BEAM_NODES);
        for node in candidates_beam {
            if seen_hashes.insert(node.surface_hash) {
                pruned_beam.push(node);
                if pruned_beam.len() >= MAX_BEAM_NODES {
                    break;
                }
            }
        }

        self.syl_spans_ending.push(spans);
        self.trie_states.push(new_trie_states);
        self.beam.push(pruned_beam);
    }

    fn expand_beam_edges(
        &self,
        phrase_start: usize,
        syl_len: u8,
        syl_ids: &[u16; MAX_PHRASE_SYLLABLES],
        req_tones: &[u8],
        entries: &[LexiconEntry<'_>],
        out_beam: &mut Vec<BeamNode>,
    ) {
        if entries.is_empty() || self.beam[phrase_start].is_empty() {
            return;
        }
        let prev_limit = self.beam[phrase_start].len().min(8);
        let explicit_tones_count = req_tones.iter().filter(|&&t| t != 0).count() as i32;
        let cohesion_bonus = ((syl_len as i32) - 1) * PHRASE_COHESION_BONUS_PER_SYL;
        let last_sid = syl_ids[(syl_len as usize) - 1];

        for (prev_idx, prev_node) in self.beam[phrase_start][..prev_limit].iter().enumerate() {
            // Only expand top entry for non-top beam predecessors to keep step latency minimal.
            let entry_limit = if prev_idx == 0 { entries.len() } else { 1 };
            for entry in &entries[..entry_limit] {
                let user_boost = if !self.private_mode {
                    self.session_boost.get(entry.text).copied().unwrap_or(0)
                } else {
                    0
                };
                let step_score = (entry.score as i32) - WORD_BOUNDARY_PENALTY
                    + cohesion_bonus
                    + explicit_tones_count * EXPLICIT_TONE_BONUS
                    + user_boost;
                let total_score = prev_node.score + step_score;
                let surface_hash = fnv1a_extend(prev_node.surface_hash, entry.text.as_bytes());
                out_beam.push(BeamNode {
                    score: total_score,
                    prev_pos: phrase_start as u16,
                    prev_beam_idx: prev_idx as u16,
                    phrase_text: entry.text.to_string(),
                    syl_len,
                    syl_ids: *syl_ids,
                    tones_packed: entry.tones_packed,
                    last_syllable_id: last_sid,
                    surface_hash,
                });
            }
        }
    }

    /// Reconstruct full surface string and canonical single-line Bopomofo reading from a beam node.
    fn reconstruct_path(&self, end_pos: usize, beam_idx: usize) -> (String, String) {
        let mut texts: Vec<&str> = Vec::new();
        let mut readings: Vec<String> = Vec::new();

        let mut pos = end_pos;
        let mut idx = beam_idx;
        while pos > 0 {
            let Some(node) = self.beam.get(pos).and_then(|b| b.get(idx)) else {
                break;
            };
            texts.push(node.phrase_text.as_str());
            for s_idx in (0..node.syl_len as usize).rev() {
                let sid = node.syl_ids[s_idx];
                let tone = ((node.tones_packed >> (3 * s_idx)) & 0x7) as u8;
                readings.push(PhonologyTable::format_syllable_with_tone(sid, tone));
            }
            pos = node.prev_pos as usize;
            idx = node.prev_beam_idx as usize;
        }

        texts.reverse();
        readings.reverse();
        (texts.concat(), readings.join(" "))
    }

    /// Compute the 37-bit Phonological Dimming mask for keycap labels.
    /// Legal medials/finals that can continue the active trailing prefix stay bright (bit=1);
    /// phonologically impossible medials/finals are dimmed (bit=0). Initials remain bright
    /// so key positions stay visually stable and keys are never locked.
    pub fn compute_dimming_mask(&self) -> u64 {
        let n = self.tokens.len();
        if n == 0 {
            return ALL_SYMBOLS_MASK;
        }
        // After an explicit tone anchor, a brand new syllable starts => all symbols bright.
        if matches!(self.tokens[n - 1], InputToken::Tone(_)) {
            return ALL_SYMBOLS_MASK;
        }

        let last_mask = self.token_sym_mask(self.tokens[n - 1]);
        let prev_mask = if n >= 2 && !matches!(self.tokens[n - 2], InputToken::Tone(_)) {
            self.token_sym_mask(self.tokens[n - 2])
        } else {
            0
        };

        let mut cont_mask = 0u64;

        // 1. Continuations after any initial in the last token
        let mut inits = last_mask & INITIALS_MASK;
        while inits != 0 {
            let init = inits.trailing_zeros() as u8;
            inits &= inits - 1;
            cont_mask |= self.phonology.valid_continuations_after_initial(init);
        }

        // 2. Continuations after any bare medial in the last token
        let mut meds = last_mask & crate::phonology::MEDIALS_MASK;
        while meds != 0 {
            let med = meds.trailing_zeros() as u8;
            meds &= meds - 1;
            cont_mask |= self.phonology.valid_continuations_after_medial(med);
        }

        // 3. Continuations after (initial, medial) across the last two tokens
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

    /// Compute the 5-bit mask of valid tones (bits 0..4 => tones 1..5) for the trailing syllable.
    pub fn compute_valid_tones_mask(&self) -> u8 {
        let n = self.tokens.len();
        if n == 0 {
            return 0x1F;
        }
        // If the trailing token is already a Tone, look at the syllable ending right before it.
        let check_pos = if matches!(self.tokens[n - 1], InputToken::Tone(_)) {
            n - 1
        } else {
            n
        };
        if check_pos == 0 {
            return 0x1F;
        }
        // Prefer the top beam hypothesis's trailing syllable so illegal tones are skipped accurately.
        if let Some(top) = self.beam[check_pos].first() {
            if top.last_syllable_id != u16::MAX {
                let m = self.phonology.valid_tones_mask(top.last_syllable_id);
                if m != 0 {
                    return m;
                }
            }
        }
        // Fallback: union of valid tones across all valid syllable spans ending at `check_pos`.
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

    fn format_raw_tail(&self, from_pos: usize) -> String {
        let mut out = String::new();
        for &tok in &self.tokens[from_pos..] {
            match tok {
                InputToken::ExactSymbol(sid) => {
                    if let Some(ch) = sym_to_char(sid) {
                        out.push(ch);
                    }
                }
                InputToken::FuzzyKey(k) => {
                    let mask = self.layout.symbols_for_key(k);
                    if mask != 0 {
                        let first_sym = mask.trailing_zeros() as u8;
                        if let Some(ch) = sym_to_char(first_sym) {
                            out.push(ch);
                        }
                    }
                }
                InputToken::Tone(t) => {
                    if let Some(tc) = crate::phonology::tone_to_char(t) {
                        out.push(tc);
                    }
                }
            }
        }
        out
    }

    /// Produce an immutable Top-K candidate snapshot for Layer 2 / Layer 1.
    pub fn snapshot(&self, session_id: u64, top_k: usize) -> DecodeSnapshot {
        let n = self.tokens.len();
        let active_tone = match self.tokens.last() {
            Some(InputToken::Tone(t)) => *t,
            _ => 0,
        };
        let dimming_mask = self.compute_dimming_mask();
        let valid_tones_mask = self.compute_valid_tones_mask();

        if n == 0 {
            return DecodeSnapshot {
                session_id,
                layout: self.layout.id,
                composing_reading: String::new(),
                dimming_mask,
                valid_tones_mask,
                active_tone: 0,
                token_count: 0,
                candidates: Vec::new(),
            };
        }

        let limit = top_k.max(1);
        let mut candidates: Vec<Candidate> = Vec::with_capacity(limit);
        let mut seen_texts: HashSet<String> = HashSet::with_capacity(limit * 2);

        // 1. Full-sentence joint DAG-DP candidates from `beam[n]`.
        let full_sentence_cap = if n <= 4 { limit } else { 5.min(limit) };
        let mut composing_reading = String::new();

        if !self.beam[n].is_empty() {
            for (idx, node) in self.beam[n].iter().enumerate() {
                let (text, reading) = self.reconstruct_path(n, idx);
                if idx == 0 {
                    composing_reading = reading.clone();
                }
                if seen_texts.insert(text.clone()) {
                    candidates.push(Candidate {
                        text,
                        reading,
                        consumed_tokens: n,
                        score: node.score,
                        is_full_sentence: true,
                    });
                    if candidates.len() >= full_sentence_cap {
                        break;
                    }
                }
            }
        } else {
            // Trailing token(s) form an incomplete syllable prefix (e.g. bare initial `ㄅ`).
            // Find the longest valid decoded prefix `p < n` and append raw tail preview.
            let mut best_p = 0usize;
            for p in (1..n).rev() {
                if !self.beam[p].is_empty() {
                    best_p = p;
                    break;
                }
            }
            let tail_str = self.format_raw_tail(best_p);
            if best_p > 0 {
                let (prefix_text, prefix_reading) = self.reconstruct_path(best_p, 0);
                composing_reading = if tail_str.is_empty() {
                    prefix_reading.clone()
                } else {
                    format!("{prefix_reading} {tail_str}")
                };
                if seen_texts.insert(prefix_text.clone()) {
                    candidates.push(Candidate {
                        text: prefix_text,
                        reading: prefix_reading,
                        consumed_tokens: best_p,
                        score: self.beam[best_p][0].score,
                        is_full_sentence: false,
                    });
                }
            } else {
                composing_reading = tail_str;
            }
        }

        // 2. Prefix / head-phrase alternatives starting at position 0 (for partial commit / homophone picking).
        if candidates.len() < limit {
            let mut prefix_alts: Vec<Candidate> = Vec::new();
            let mut tmp_entries: Vec<LexiconEntry<'_>> = Vec::new();
            for end_p in (1..=n).rev() {
                for st in &self.trie_states[end_p] {
                    if st.phrase_start != 0 {
                        continue;
                    }
                    let req = &st.req_tones[..st.syl_len as usize];
                    tmp_entries.clear();
                    self.lexicon
                        .collect_matching_entries(st.node_id, req, 16, &mut tmp_entries);
                    for entry in &tmp_entries {
                        let mut r_parts = Vec::with_capacity(st.syl_len as usize);
                        for s_idx in 0..st.syl_len as usize {
                            r_parts.push(PhonologyTable::format_syllable_with_tone(
                                st.syl_ids[s_idx],
                                entry.tone_at(s_idx),
                            ));
                        }
                        let sort_score = (entry.score as i32)
                            + ((st.syl_len as i32) - 1) * PHRASE_COHESION_BONUS_PER_SYL
                            + (end_p as i32) * 120;
                        prefix_alts.push(Candidate {
                            text: entry.text.to_string(),
                            reading: r_parts.join(" "),
                            consumed_tokens: end_p,
                            score: sort_score,
                            is_full_sentence: end_p == n,
                        });
                    }
                }
            }
            prefix_alts.sort_unstable_by(|a, b| {
                b.consumed_tokens
                    .cmp(&a.consumed_tokens)
                    .then_with(|| b.score.cmp(&a.score))
            });
            for alt in prefix_alts {
                if seen_texts.insert(alt.text.clone()) {
                    candidates.push(alt);
                    if candidates.len() >= limit {
                        break;
                    }
                }
            }
        }

        // Fallback preview for single-key incomplete initial (e.g. Nokia10 key '1' = ㄅㄆㄇㄈ)
        if candidates.is_empty() && n == 1 {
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
                            consumed_tokens: 1,
                            score: -9999,
                            is_full_sentence: true,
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
            token_count: n,
            candidates,
        }
    }

    /// Diagnostic helper: returns maximum beam width observed across all token positions.
    pub fn max_observed_beam_width(&self) -> usize {
        self.beam.iter().map(|b| b.len()).max().unwrap_or(0)
    }

    /// Helper: returns canonical syllable strings for tests.
    pub fn syllable_text(id: u16) -> &'static str {
        SYLLABLES.get(id as usize).map(|s| s.text).unwrap_or("")
    }
}
