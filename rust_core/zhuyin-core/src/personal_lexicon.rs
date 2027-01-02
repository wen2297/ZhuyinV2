use std::collections::{HashMap, HashSet};
use std::time::{SystemTime, UNIX_EPOCH};

/// Exponential logical-clock decay rate (half-life ≈ 154 commits).
const DECAY_LAMBDA: f64 = 0.0045;
/// Maximum milli-log10 boost granted to a strongly learned personal word.
const MAX_PERSONAL_BOOST: i32 = 2600;
/// Gentle cap for a word committed only once (count <= 1): a single selection
/// (possibly a mis-tap) must never hijack core common words （的/他/這樣）.
/// Full boost curve only applies from the second commit (count >= 2).
const SINGLE_COMMIT_BOOST_CAP: i32 = 150;
/// Maximum stored personal lexicon entries before LRU / weakest-entry eviction.
const MAX_PERSONAL_ENTRIES: usize = 4096;
/// Prune entries whose decayed strength falls below this floor during persistence.
const PRUNE_STRENGTH_FLOOR: f32 = 0.08;
/// Maximum milli-log10 boost for a strongly learned personal bigram (prev -> next).
/// Lower than the unigram cap: the next word already gets its unigram boost,
/// the bigram only adds context-specific evidence on top.
const MAX_PERSONAL_BIGRAM_BOOST: i32 = 1800;
/// Maximum stored personal bigram pairs before weakest-entry eviction.
const MAX_PERSONAL_BIGRAMS: usize = 8192;
/// Undo rollback window in milliseconds: deleting a freshly committed phrase within
/// 3 seconds automatically reverts its positive learning transaction.
pub const REVERT_WINDOW_MS: u64 = 3000;

/// High-ambiguity trailing particles (嗎/吧/啊/呢/喔/嘛/啦/咧/耶/喲):
/// require 2 explicit selections before entering positive personal memory
/// so accidental mis-taps on sentence-ending particles never pollute rankings.
pub fn is_ambiguous_ending_word(text: &str) -> bool {
    let trimmed = text.trim();
    let Some(last) = trimmed.chars().last() else {
        return false;
    };
    matches!(
        last,
        '嗎' | '吧' | '啊' | '呢' | '喔' | '嘛' | '啦' | '咧' | '耶' | '喲'
    )
}

pub(crate) fn current_time_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

#[derive(Clone, Debug)]
struct CommitTransaction {
    text: String,
    timestamp_ms: u64,
    prev_entry: Option<PersonalEntry>,
    prev_pending_count: Option<u8>,
    bigram_key: Option<(String, String)>,
    prev_bigram: Option<PersonalBigram>,
    prev_clock: u64,
}

#[derive(Clone, Debug)]
pub struct PersonalBigram {
    pub prev: String,
    pub next: String,
    pub count: u32,
    pub last_tick: u64,
    pub strength: f32,
}

#[derive(Clone, Debug)]
pub struct PersonalEntry {
    pub text: String,
    pub count: u32,
    pub last_tick: u64,
    pub strength: f32,
}

/// Pure-Rust in-memory personal lexicon with logical-clock LRU decay,
/// anti-pollution (3s undo rollback + 2-commit high-ambiguity particle gate),
/// active forget/exclusion list, and zero-dependency UTF-8 JSON export/import.
/// Hot-path calls are strictly in-memory; disk flush happens asynchronously on `onFinishInputView`.
#[derive(Clone, Debug, Default)]
pub struct PersonalLexicon {
    logical_clock: u64,
    entries: HashMap<String, PersonalEntry>,
    /// prev -> (next -> entry); nested so hot-path lookup borrows &str, no allocation.
    bigrams: HashMap<String, HashMap<String, PersonalBigram>>,
    /// High-ambiguity ending words observed once (requires 2nd explicit selection to write memory).
    ambiguous_pending: HashMap<String, u8>,
    /// Most recent commit transaction eligible for 3-second backspace rollback.
    last_transaction: Option<CommitTransaction>,
    excluded: HashSet<String>,
    dirty: bool,
}

impl PersonalLexicon {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn logical_clock(&self) -> u64 {
        self.logical_clock
    }

    pub fn entry_count(&self) -> usize {
        self.entries.len()
    }

    pub fn bigram_count(&self) -> usize {
        self.bigrams.values().map(|m| m.len()).sum()
    }

    pub fn excluded_count(&self) -> usize {
        self.excluded.len()
    }

    pub fn is_dirty(&self) -> bool {
        self.dirty
    }

    pub fn clear_dirty(&mut self) {
        self.dirty = false;
    }

    /// Advance the logical clock (used internally on commits and in decay unit tests).
    pub fn advance_clock(&mut self, ticks: u64) {
        self.logical_clock = self.logical_clock.saturating_add(ticks);
        self.dirty = true;
    }

    /// Record a committed phrase into the in-memory personal lexicon using current wall clock.
    pub fn record_commit(&mut self, text: &str) {
        self.record_commit_at(text, current_time_ms());
    }

    /// Record a committed phrase at an explicit timestamp (ms), capturing a reversible
    /// transaction for 3-second backspace undo and enforcing the 2-commit threshold on
    /// high-ambiguity ending particles (嗎/吧/啊/呢/喔...).
    pub fn record_commit_at(&mut self, text: &str, now_ms: u64) {
        let trimmed = text.trim();
        if trimmed.is_empty() {
            return;
        }
        let prev_clock = self.logical_clock;
        self.logical_clock = self.logical_clock.saturating_add(1);
        let now = self.logical_clock;

        if self.excluded.contains(trimmed) {
            self.last_transaction = None;
            return;
        }

        let char_len = trimmed.chars().count();
        if char_len > 12 {
            self.last_transaction = None;
            return;
        }

        let prev_entry = self.entries.get(trimmed).cloned();
        let prev_pending_count = self.ambiguous_pending.get(trimmed).copied();

        // Anti-pollution gate: high-ambiguity ending particles require 2 explicit selections
        // before entering positive personal memory.
        if is_ambiguous_ending_word(trimmed) && prev_entry.is_none() {
            let seen = prev_pending_count.unwrap_or(0);
            if seen < 1 {
                self.ambiguous_pending.insert(trimmed.to_string(), 1);
                if self.ambiguous_pending.len() > 256 {
                    self.ambiguous_pending.clear();
                    self.ambiguous_pending.insert(trimmed.to_string(), 1);
                }
                self.last_transaction = Some(CommitTransaction {
                    text: trimmed.to_string(),
                    timestamp_ms: now_ms,
                    prev_entry: None,
                    prev_pending_count,
                    bigram_key: None,
                    prev_bigram: None,
                    prev_clock,
                });
                return;
            }
            // Second explicit commit: graduate into positive memory!
            self.ambiguous_pending.remove(trimmed);
            let increment = if char_len >= 2 { 1.6f32 } else { 0.9f32 };
            self.entries.insert(
                trimmed.to_string(),
                PersonalEntry {
                    text: trimmed.to_string(),
                    count: 2,
                    last_tick: now,
                    strength: increment,
                },
            );
            self.dirty = true;
            self.last_transaction = Some(CommitTransaction {
                text: trimmed.to_string(),
                timestamp_ms: now_ms,
                prev_entry: None,
                prev_pending_count,
                bigram_key: None,
                prev_bigram: None,
                prev_clock,
            });
            return;
        }

        let increment = if char_len >= 2 { 1.0f32 } else { 0.45f32 };
        let entry = self
            .entries
            .entry(trimmed.to_string())
            .or_insert_with(|| PersonalEntry {
                text: trimmed.to_string(),
                count: 0,
                last_tick: now,
                strength: 0.0,
            });
        let dt = now.saturating_sub(entry.last_tick) as f64;
        let decayed = (entry.strength as f64) * (-DECAY_LAMBDA * dt).exp();
        entry.strength = ((decayed + increment as f64).min(12.0)) as f32;
        entry.count = entry.count.saturating_add(1);
        entry.last_tick = now;
        self.dirty = true;

        self.last_transaction = Some(CommitTransaction {
            text: trimmed.to_string(),
            timestamp_ms: now_ms,
            prev_entry,
            prev_pending_count,
            bigram_key: None,
            prev_bigram: None,
            prev_clock,
        });

        if self.entries.len() > MAX_PERSONAL_ENTRIES {
            self.prune_weakest(MAX_PERSONAL_ENTRIES - 128);
        }
    }

    /// Record a committed word-to-word transition (prev -> next).
    /// Only all-CJK words are learned: punctuation, English and digits break
    /// the chain in the decoder and are never stored as bigram endpoints.
    /// Does not advance the logical clock; the paired `record_commit` for
    /// `next` already ticked it.
    pub fn record_bigram(&mut self, prev: &str, next: &str) {
        let prev = prev.trim();
        let next = next.trim();
        if !is_learnable_word(prev) || !is_learnable_word(next) {
            return;
        }
        if self.excluded.contains(prev) || self.excluded.contains(next) {
            return;
        }
        // Do not learn a positive bigram targeting an ambiguous particle that has
        // not yet cleared the 2-commit anti-pollution threshold.
        if is_ambiguous_ending_word(next) && !self.entries.contains_key(next) {
            return;
        }
        let prev_bigram = self
            .bigrams
            .get(prev)
            .and_then(|m| m.get(next))
            .cloned();
        let now = self.logical_clock;
        let entry = self
            .bigrams
            .entry(prev.to_string())
            .or_default()
            .entry(next.to_string())
            .or_insert_with(|| PersonalBigram {
                prev: prev.to_string(),
                next: next.to_string(),
                count: 0,
                last_tick: now,
                strength: 0.0,
            });
        let dt = now.saturating_sub(entry.last_tick) as f64;
        let decayed = (entry.strength as f64) * (-DECAY_LAMBDA * dt).exp();
        entry.strength = ((decayed + 1.0).min(12.0)) as f32;
        entry.count = entry.count.saturating_add(1);
        entry.last_tick = now;
        self.dirty = true;
        if let Some(tx) = self.last_transaction.as_mut() {
            if tx.text == next && tx.bigram_key.is_none() {
                tx.bigram_key = Some((prev.to_string(), next.to_string()));
                tx.prev_bigram = prev_bigram;
            }
        }
        if self.bigram_count() > MAX_PERSONAL_BIGRAMS {
            self.prune_weakest_bigrams(MAX_PERSONAL_BIGRAMS - 256);
        }
    }

    /// 3-second mis-commit undo rollback (`RevertRecentTransaction`):
    /// if the user deletes a freshly committed word within `window_ms` (default 3000 ms),
    /// atomically reverts its unigram, bigram, pending-particle, and logical-clock updates.
    pub fn revert_recent_commit(&mut self, now_ms: u64, window_ms: u64) -> Option<String> {
        let tx = self.last_transaction.take()?;
        if now_ms.saturating_sub(tx.timestamp_ms) > window_ms {
            return None;
        }
        match tx.prev_entry {
            Some(prev) => {
                self.entries.insert(tx.text.clone(), prev);
            }
            None => {
                self.entries.remove(&tx.text);
            }
        }
        match tx.prev_pending_count {
            Some(cnt) => {
                self.ambiguous_pending.insert(tx.text.clone(), cnt);
            }
            None => {
                self.ambiguous_pending.remove(&tx.text);
            }
        }
        if let Some((b_prev, b_next)) = tx.bigram_key {
            match tx.prev_bigram {
                Some(orig) => {
                    self.bigrams
                        .entry(b_prev)
                        .or_default()
                        .insert(b_next, orig);
                }
                None => {
                    if let Some(m) = self.bigrams.get_mut(&b_prev) {
                        m.remove(&b_next);
                    }
                    self.bigrams.retain(|_, m| !m.is_empty());
                }
            }
        }
        self.logical_clock = tx.prev_clock;
        self.dirty = true;
        Some(tx.text)
    }

    /// Decayed milli-log10 boost for a learned prev -> next transition.
    /// Same gentle single-commit cap as unigrams: one observation (count
    /// <= 1) can add at most SINGLE_COMMIT_BOOST_CAP and never hijack a
    /// core common word; the full curve applies from the second time.
    #[inline]
    pub fn bigram_boost(&self, prev: &str, next: &str) -> i32 {
        if self.bigrams.is_empty() || prev.is_empty() || next.is_empty() {
            return 0;
        }
        let Some(entry) = self.bigrams.get(prev).and_then(|m| m.get(next)) else {
            return 0;
        };
        let dt = self.logical_clock.saturating_sub(entry.last_tick) as f64;
        let eff = (entry.strength as f64) * (-DECAY_LAMBDA * dt).exp();
        if eff < PRUNE_STRENGTH_FLOOR as f64 {
            return 0;
        }
        let boost = (eff.ln_1p() * 900.0).round() as i32;
        let cap = if entry.count <= 1 {
            SINGLE_COMMIT_BOOST_CAP
        } else {
            MAX_PERSONAL_BIGRAM_BOOST
        };
        boost.clamp(0, cap)
    }

    /// Predict top-K learned next words following `prev`, ordered by decayed strength.
    /// Excludes any actively forgotten words and runs in O(deg(prev)) with zero I/O.
    pub fn predict_next_words(&self, prev: &str, top_k: usize) -> Vec<String> {
        let key = prev.trim();
        if key.is_empty() || top_k == 0 || self.bigrams.is_empty() {
            return Vec::new();
        }
        let Some(next_map) = self.bigrams.get(key) else {
            return Vec::new();
        };
        let mut scored: Vec<(f64, u32, &str)> = Vec::with_capacity(next_map.len());
        for (next, entry) in next_map {
            if self.is_excluded(next) {
                continue;
            }
            let dt = self.logical_clock.saturating_sub(entry.last_tick) as f64;
            let eff = (entry.strength as f64) * (-DECAY_LAMBDA * dt).exp();
            if eff >= PRUNE_STRENGTH_FLOOR as f64 {
                scored.push((eff, entry.count, next.as_str()));
            }
        }
        scored.sort_by(|a, b| {
            b.0.partial_cmp(&a.0)
                .unwrap_or(std::cmp::Ordering::Equal)
                .then_with(|| b.1.cmp(&a.1))
                .then_with(|| a.2.cmp(b.2))
        });
        scored
            .into_iter()
            .take(top_k)
            .map(|(_, _, w)| w.to_string())
            .collect()
    }

    /// Actively forget / exclude a word (long-press candidate -> forget).
    /// Removes from learned entries and adds to exclusion list so it won't resurface.
    pub fn forget_word(&mut self, text: &str) -> bool {
        let trimmed = text.trim();
        if trimmed.is_empty() {
            return false;
        }
        self.entries.remove(trimmed);
        self.ambiguous_pending.remove(trimmed);
        if self
            .last_transaction
            .as_ref()
            .map(|tx| tx.text == trimmed)
            .unwrap_or(false)
        {
            self.last_transaction = None;
        }
        // Forgetting a word also forgets every learned transition touching it.
        self.bigrams.remove(trimmed);
        for m in self.bigrams.values_mut() {
            m.remove(trimmed);
        }
        self.bigrams.retain(|_, m| !m.is_empty());
        self.excluded.insert(trimmed.to_string());
        self.dirty = true;
        true
    }

    /// Restore a previously excluded word.
    pub fn unexclude_word(&mut self, text: &str) -> bool {
        if self.excluded.remove(text.trim()) {
            self.dirty = true;
            true
        } else {
            false
        }
    }

    #[inline]
    pub fn is_excluded(&self, text: &str) -> bool {
        !self.excluded.is_empty() && self.excluded.contains(text)
    }

    /// Compute decayed milli-log10 boost for `text` at the current logical clock.
    #[inline]
    pub fn effective_boost(&self, text: &str) -> i32 {
        if self.entries.is_empty() {
            return 0;
        }
        let Some(entry) = self.entries.get(text) else {
            return 0;
        };
        let dt = self.logical_clock.saturating_sub(entry.last_tick) as f64;
        let eff = (entry.strength as f64) * (-DECAY_LAMBDA * dt).exp();
        if eff < PRUNE_STRENGTH_FLOOR as f64 {
            return 0;
        }
        // Smooth saturating curve: 2nd commit ≈ +1400, frequent ≈ +2400..2600.
        // A single commit (count <= 1) is capped gently so one mis-selection
        // cannot hijack core common words; decay above still applies.
        let boost = (eff.ln_1p() * 1280.0).round() as i32;
        let cap = if entry.count <= 1 {
            SINGLE_COMMIT_BOOST_CAP
        } else {
            MAX_PERSONAL_BOOST
        };
        boost.clamp(0, cap)
    }

    pub fn prune_decayed(&mut self) {
        let now = self.logical_clock;
        let alive = |strength: f32, last_tick: u64| {
            let dt = now.saturating_sub(last_tick) as f64;
            (strength as f64) * (-DECAY_LAMBDA * dt).exp() >= PRUNE_STRENGTH_FLOOR as f64
        };
        self.entries.retain(|_, e| alive(e.strength, e.last_tick));
        for m in self.bigrams.values_mut() {
            m.retain(|_, b| alive(b.strength, b.last_tick));
        }
        self.bigrams.retain(|_, m| !m.is_empty());
    }

    fn prune_weakest_bigrams(&mut self, target_len: usize) {
        let now = self.logical_clock;
        let mut ranked: Vec<((String, String), f64)> = self
            .bigrams
            .values()
            .flat_map(|m| m.values())
            .map(|b| {
                let dt = now.saturating_sub(b.last_tick) as f64;
                (
                    (b.prev.clone(), b.next.clone()),
                    (b.strength as f64) * (-DECAY_LAMBDA * dt).exp(),
                )
            })
            .collect();
        ranked.sort_unstable_by(|a, b| a.1.partial_cmp(&b.1).unwrap_or(std::cmp::Ordering::Equal));
        let remove_count = ranked.len().saturating_sub(target_len);
        for ((prev, next), _) in ranked.into_iter().take(remove_count) {
            if let Some(m) = self.bigrams.get_mut(&prev) {
                m.remove(&next);
            }
        }
        self.bigrams.retain(|_, m| !m.is_empty());
    }

    fn prune_weakest(&mut self, target_len: usize) {
        let now = self.logical_clock;
        let mut ranked: Vec<(String, f64)> = self
            .entries
            .iter()
            .map(|(k, e)| {
                let dt = now.saturating_sub(e.last_tick) as f64;
                (k.clone(), (e.strength as f64) * (-DECAY_LAMBDA * dt).exp())
            })
            .collect();
        ranked.sort_unstable_by(|a, b| a.1.partial_cmp(&b.1).unwrap_or(std::cmp::Ordering::Equal));
        let remove_count = ranked.len().saturating_sub(target_len);
        for (k, _) in ranked.into_iter().take(remove_count) {
            self.entries.remove(&k);
        }
    }

    /// Export full personal lexicon (learned entries + excluded words + clock) to UTF-8 JSON.
    pub fn export_json(&self) -> String {
        let mut out = String::with_capacity(256 + self.entries.len() * 64 + self.excluded.len() * 20);
        out.push_str("{\"version\":2,\"clock\":");
        out.push_str(&self.logical_clock.to_string());
        out.push_str(",\"entries\":[");

        let mut sorted_entries: Vec<&PersonalEntry> = self.entries.values().collect();
        sorted_entries.sort_unstable_by(|a, b| {
            b.last_tick
                .cmp(&a.last_tick)
                .then_with(|| a.text.cmp(&b.text))
        });
        for (i, e) in sorted_entries.iter().enumerate() {
            if i > 0 {
                out.push(',');
            }
            out.push_str("{\"text\":");
            push_json_escaped(&mut out, &e.text);
            out.push_str(",\"count\":");
            out.push_str(&e.count.to_string());
            out.push_str(",\"lastTick\":");
            out.push_str(&e.last_tick.to_string());
            out.push_str(",\"strength\":");
            out.push_str(&format!("{:.4}", e.strength));
            out.push('}');
        }

        out.push_str("],\"bigrams\":[");
        let mut sorted_bigrams: Vec<&PersonalBigram> =
            self.bigrams.values().flat_map(|m| m.values()).collect();
        sorted_bigrams.sort_unstable_by(|a, b| {
            b.last_tick
                .cmp(&a.last_tick)
                .then_with(|| a.prev.cmp(&b.prev))
                .then_with(|| a.next.cmp(&b.next))
        });
        for (i, b) in sorted_bigrams.iter().enumerate() {
            if i > 0 {
                out.push(',');
            }
            out.push_str("{\"prev\":");
            push_json_escaped(&mut out, &b.prev);
            out.push_str(",\"next\":");
            push_json_escaped(&mut out, &b.next);
            out.push_str(",\"count\":");
            out.push_str(&b.count.to_string());
            out.push_str(",\"lastTick\":");
            out.push_str(&b.last_tick.to_string());
            out.push_str(",\"strength\":");
            out.push_str(&format!("{:.4}", b.strength));
            out.push('}');
        }
        out.push_str("],\"excluded\":[");
        let mut sorted_excl: Vec<&String> = self.excluded.iter().collect();
        sorted_excl.sort_unstable();
        for (i, w) in sorted_excl.iter().enumerate() {
            if i > 0 {
                out.push(',');
            }
            push_json_escaped(&mut out, w);
        }
        out.push_str("]}");
        out
    }

    /// Import and merge (or replace when `replace = true`) personal lexicon from UTF-8 JSON.
    /// Returns number of imported entries + exclusions.
    pub fn import_json(&mut self, json: &str, replace: bool) -> Result<usize, String> {
        let parsed = parse_personal_json(json)?;
        if replace {
            self.entries.clear();
            self.bigrams.clear();
            self.excluded.clear();
            self.logical_clock = parsed.clock;
        } else {
            self.logical_clock = self.logical_clock.max(parsed.clock);
        }

        let mut imported = 0usize;
        for w in parsed.excluded {
            if !w.is_empty() {
                self.entries.remove(&w);
                self.bigrams.remove(&w);
                for m in self.bigrams.values_mut() {
                    m.remove(&w);
                }
                self.bigrams.retain(|_, m| !m.is_empty());
                self.excluded.insert(w);
                imported += 1;
            }
        }
        for e in parsed.entries {
            if e.text.is_empty() || self.excluded.contains(&e.text) {
                continue;
            }
            match self.entries.get_mut(&e.text) {
                Some(existing) => {
                    existing.count = existing.count.max(e.count);
                    existing.last_tick = existing.last_tick.max(e.last_tick);
                    existing.strength = existing.strength.max(e.strength);
                }
                None => {
                    self.entries.insert(e.text.clone(), e);
                }
            }
            imported += 1;
        }
        for b in parsed.bigrams {
            if !is_learnable_word(&b.prev)
                || !is_learnable_word(&b.next)
                || self.excluded.contains(&b.prev)
                || self.excluded.contains(&b.next)
            {
                continue;
            }
            let slot = self
                .bigrams
                .entry(b.prev.clone())
                .or_default()
                .entry(b.next.clone())
                .or_insert_with(|| PersonalBigram {
                    prev: b.prev.clone(),
                    next: b.next.clone(),
                    count: 0,
                    last_tick: 0,
                    strength: 0.0,
                });
            slot.count = slot.count.max(b.count);
            slot.last_tick = slot.last_tick.max(b.last_tick);
            slot.strength = slot.strength.max(b.strength);
            imported += 1;
        }
        if self.entries.len() > MAX_PERSONAL_ENTRIES {
            self.prune_weakest(MAX_PERSONAL_ENTRIES);
        }
        if self.bigram_count() > MAX_PERSONAL_BIGRAMS {
            self.prune_weakest_bigrams(MAX_PERSONAL_BIGRAMS);
        }
        self.dirty = true;
        Ok(imported)
    }
}

fn push_json_escaped(out: &mut String, s: &str) {
    out.push('"');
    for ch in s.chars() {
        match ch {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => out.push_str(&format!("\\u{:04x}", c as u32)),
            c => out.push(c),
        }
    }
    out.push('"');
}

struct ParsedPersonalJson {
    clock: u64,
    entries: Vec<PersonalEntry>,
    bigrams: Vec<PersonalBigram>,
    excluded: Vec<String>,
}

/// A word eligible for personal bigram learning: 1..=12 chars, all CJK.
/// Punctuation / Latin / digits are chain breakers, never endpoints.
pub(crate) fn is_learnable_word(text: &str) -> bool {
    let mut n = 0usize;
    for ch in text.chars() {
        n += 1;
        if n > 12 || !matches!(ch, '\u{3400}'..='\u{4dbf}' | '\u{4e00}'..='\u{9fff}') {
            return false;
        }
    }
    n >= 1
}

/// Minimal strict recursive-descent JSON reader for personal lexicon backups (zero external crates).
struct JsonReader<'a> {
    bytes: &'a [u8],
    pos: usize,
}

impl<'a> JsonReader<'a> {
    fn new(s: &'a str) -> Self {
        Self {
            bytes: s.as_bytes(),
            pos: 0,
        }
    }

    fn skip_ws(&mut self) {
        while self.pos < self.bytes.len() {
            match self.bytes[self.pos] {
                b' ' | b'\t' | b'\n' | b'\r' => self.pos += 1,
                _ => break,
            }
        }
    }

    fn peek(&mut self) -> Option<u8> {
        self.skip_ws();
        self.bytes.get(self.pos).copied()
    }

    fn expect(&mut self, ch: u8) -> Result<(), String> {
        self.skip_ws();
        if self.bytes.get(self.pos) == Some(&ch) {
            self.pos += 1;
            Ok(())
        } else {
            Err(format!("expected '{}' at byte {}", ch as char, self.pos))
        }
    }

    fn parse_string(&mut self) -> Result<String, String> {
        self.expect(b'"')?;
        let mut out = String::new();
        while self.pos < self.bytes.len() {
            let b = self.bytes[self.pos];
            if b == b'"' {
                self.pos += 1;
                return Ok(out);
            }
            if b == b'\\' {
                self.pos += 1;
                let esc = *self
                    .bytes
                    .get(self.pos)
                    .ok_or_else(|| "unexpected EOF in string escape".to_string())?;
                self.pos += 1;
                match esc {
                    b'"' => out.push('"'),
                    b'\\' => out.push('\\'),
                    b'/' => out.push('/'),
                    b'n' => out.push('\n'),
                    b'r' => out.push('\r'),
                    b't' => out.push('\t'),
                    b'u' => {
                        if self.pos + 4 > self.bytes.len() {
                            return Err("truncated \\u escape".to_string());
                        }
                        let hex = std::str::from_utf8(&self.bytes[self.pos..self.pos + 4])
                            .map_err(|_| "invalid utf8 in \\u".to_string())?;
                        let code = u32::from_str_radix(hex, 16)
                            .map_err(|_| "invalid hex in \\u".to_string())?;
                        self.pos += 4;
                        if let Some(c) = char::from_u32(code) {
                            out.push(c);
                        }
                    }
                    _ => return Err("unsupported escape sequence".to_string()),
                }
            } else {
                // Consume full UTF-8 char
                let rest = std::str::from_utf8(&self.bytes[self.pos..])
                    .map_err(|_| "invalid UTF-8 in JSON string".to_string())?;
                let Some(ch) = rest.chars().next() else {
                    return Err("unexpected EOF in JSON string".to_string());
                };
                out.push(ch);
                self.pos += ch.len_utf8();
            }
        }
        Err("unterminated JSON string".to_string())
    }

    fn parse_number_str(&mut self) -> Result<&'a str, String> {
        self.skip_ws();
        let start = self.pos;
        while self.pos < self.bytes.len() {
            match self.bytes[self.pos] {
                b'0'..=b'9' | b'-' | b'+' | b'.' | b'e' | b'E' => self.pos += 1,
                _ => break,
            }
        }
        if self.pos == start {
            return Err(format!("expected number at byte {}", self.pos));
        }
        std::str::from_utf8(&self.bytes[start..self.pos]).map_err(|_| "invalid number".to_string())
    }

    fn skip_value(&mut self) -> Result<(), String> {
        match self.peek().ok_or_else(|| "unexpected EOF".to_string())? {
            b'"' => {
                let _ = self.parse_string()?;
                Ok(())
            }
            b'{' => {
                self.expect(b'{')?;
                if self.peek() == Some(b'}') {
                    self.pos += 1;
                    return Ok(());
                }
                loop {
                    let _ = self.parse_string()?;
                    self.expect(b':')?;
                    self.skip_value()?;
                    match self.peek() {
                        Some(b',') => self.pos += 1,
                        Some(b'}') => {
                            self.pos += 1;
                            return Ok(());
                        }
                        _ => return Err("malformed object".to_string()),
                    }
                }
            }
            b'[' => {
                self.expect(b'[')?;
                if self.peek() == Some(b']') {
                    self.pos += 1;
                    return Ok(());
                }
                loop {
                    self.skip_value()?;
                    match self.peek() {
                        Some(b',') => self.pos += 1,
                        Some(b']') => {
                            self.pos += 1;
                            return Ok(());
                        }
                        _ => return Err("malformed array".to_string()),
                    }
                }
            }
            b't' | b'f' | b'n' => {
                while self.pos < self.bytes.len() && self.bytes[self.pos].is_ascii_alphabetic() {
                    self.pos += 1;
                }
                Ok(())
            }
            _ => {
                let _ = self.parse_number_str()?;
                Ok(())
            }
        }
    }
}

fn parse_personal_json(json: &str) -> Result<ParsedPersonalJson, String> {
    let mut r = JsonReader::new(json);
    r.expect(b'{')?;
    let mut clock = 0u64;
    let mut entries = Vec::new();
    let mut bigrams = Vec::new();
    let mut excluded = Vec::new();

    if r.peek() != Some(b'}') {
        loop {
            let key = r.parse_string()?;
            r.expect(b':')?;
            match key.as_str() {
                "clock" => {
                    clock = r
                        .parse_number_str()?
                        .parse::<u64>()
                        .map_err(|_| "invalid clock".to_string())?;
                }
                "entries" => {
                    r.expect(b'[')?;
                    if r.peek() != Some(b']') {
                        loop {
                            r.expect(b'{')?;
                            let mut text = String::new();
                            let mut count = 1u32;
                            let mut last_tick = 0u64;
                            let mut strength = 1.0f32;
                            if r.peek() != Some(b'}') {
                                loop {
                                    let ek = r.parse_string()?;
                                    r.expect(b':')?;
                                    match ek.as_str() {
                                        "text" => text = r.parse_string()?,
                                        "count" => {
                                            count = r
                                                .parse_number_str()?
                                                .parse::<u32>()
                                                .unwrap_or(1);
                                        }
                                        "lastTick" => {
                                            last_tick = r
                                                .parse_number_str()?
                                                .parse::<u64>()
                                                .unwrap_or(0);
                                        }
                                        "strength" => {
                                            strength = r
                                                .parse_number_str()?
                                                .parse::<f32>()
                                                .unwrap_or(1.0);
                                        }
                                        _ => r.skip_value()?,
                                    }
                                    match r.peek() {
                                        Some(b',') => r.pos += 1,
                                        Some(b'}') => {
                                            r.pos += 1;
                                            break;
                                        }
                                        _ => return Err("malformed entry object".to_string()),
                                    }
                                }
                            } else {
                                r.pos += 1;
                            }
                            if !text.is_empty() {
                                entries.push(PersonalEntry {
                                    text,
                                    count,
                                    last_tick,
                                    strength,
                                });
                            }
                            match r.peek() {
                                Some(b',') => r.pos += 1,
                                Some(b']') => {
                                    r.pos += 1;
                                    break;
                                }
                                _ => return Err("malformed entries array".to_string()),
                            }
                        }
                    } else {
                        r.pos += 1;
                    }
                }
                "bigrams" => {
                    r.expect(b'[')?;
                    if r.peek() != Some(b']') {
                        loop {
                            r.expect(b'{')?;
                            let mut prev = String::new();
                            let mut next = String::new();
                            let mut count = 1u32;
                            let mut last_tick = 0u64;
                            let mut strength = 1.0f32;
                            if r.peek() != Some(b'}') {
                                loop {
                                    let ek = r.parse_string()?;
                                    r.expect(b':')?;
                                    match ek.as_str() {
                                        "prev" => prev = r.parse_string()?,
                                        "next" => next = r.parse_string()?,
                                        "count" => {
                                            count = r
                                                .parse_number_str()?
                                                .parse::<u32>()
                                                .unwrap_or(1);
                                        }
                                        "lastTick" => {
                                            last_tick = r
                                                .parse_number_str()?
                                                .parse::<u64>()
                                                .unwrap_or(0);
                                        }
                                        "strength" => {
                                            strength = r
                                                .parse_number_str()?
                                                .parse::<f32>()
                                                .unwrap_or(1.0);
                                        }
                                        _ => r.skip_value()?,
                                    }
                                    match r.peek() {
                                        Some(b',') => r.pos += 1,
                                        Some(b'}') => {
                                            r.pos += 1;
                                            break;
                                        }
                                        _ => return Err("malformed bigram object".to_string()),
                                    }
                                }
                            } else {
                                r.pos += 1;
                            }
                            if !prev.is_empty() && !next.is_empty() {
                                bigrams.push(PersonalBigram {
                                    prev,
                                    next,
                                    count,
                                    last_tick,
                                    strength,
                                });
                            }
                            match r.peek() {
                                Some(b',') => r.pos += 1,
                                Some(b']') => {
                                    r.pos += 1;
                                    break;
                                }
                                _ => return Err("malformed bigrams array".to_string()),
                            }
                        }
                    } else {
                        r.pos += 1;
                    }
                }
                "excluded" => {
                    r.expect(b'[')?;
                    if r.peek() != Some(b']') {
                        loop {
                            excluded.push(r.parse_string()?);
                            match r.peek() {
                                Some(b',') => r.pos += 1,
                                Some(b']') => {
                                    r.pos += 1;
                                    break;
                                }
                                _ => return Err("malformed excluded array".to_string()),
                            }
                        }
                    } else {
                        r.pos += 1;
                    }
                }
                _ => r.skip_value()?,
            }
            match r.peek() {
                Some(b',') => r.pos += 1,
                Some(b'}') => break,
                _ => return Err("malformed root object".to_string()),
            }
        }
    }
    Ok(ParsedPersonalJson {
        clock,
        entries,
        bigrams,
        excluded,
    })
}
