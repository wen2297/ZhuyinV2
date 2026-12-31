use std::collections::{HashMap, HashSet};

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

#[derive(Clone, Debug)]
pub struct PersonalEntry {
    pub text: String,
    pub count: u32,
    pub last_tick: u64,
    pub strength: f32,
}

/// Pure-Rust in-memory personal lexicon with logical-clock LRU decay,
/// active forget/exclusion list, and zero-dependency UTF-8 JSON export/import.
/// Hot-path calls are strictly in-memory; disk flush happens asynchronously on `onFinishInputView`.
#[derive(Clone, Debug, Default)]
pub struct PersonalLexicon {
    logical_clock: u64,
    entries: HashMap<String, PersonalEntry>,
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

    /// Record a committed phrase into the in-memory personal lexicon (no-op for empty strings).
    pub fn record_commit(&mut self, text: &str) {
        let trimmed = text.trim();
        if trimmed.is_empty() {
            return;
        }
        self.logical_clock = self.logical_clock.saturating_add(1);
        let now = self.logical_clock;

        if self.excluded.contains(trimmed) {
            return;
        }

        let char_len = trimmed.chars().count();
        if char_len > 12 {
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

        if self.entries.len() > MAX_PERSONAL_ENTRIES {
            self.prune_weakest(MAX_PERSONAL_ENTRIES - 128);
        }
    }

    /// Actively forget / exclude a word (long-press candidate -> forget).
    /// Removes from learned entries and adds to exclusion list so it won't resurface.
    pub fn forget_word(&mut self, text: &str) -> bool {
        let trimmed = text.trim();
        if trimmed.is_empty() {
            return false;
        }
        self.entries.remove(trimmed);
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
        self.entries.retain(|_, e| {
            let dt = now.saturating_sub(e.last_tick) as f64;
            let eff = (e.strength as f64) * (-DECAY_LAMBDA * dt).exp();
            eff >= PRUNE_STRENGTH_FLOOR as f64
        });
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
        out.push_str("{\"version\":1,\"clock\":");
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
            self.excluded.clear();
            self.logical_clock = parsed.clock;
        } else {
            self.logical_clock = self.logical_clock.max(parsed.clock);
        }

        let mut imported = 0usize;
        for w in parsed.excluded {
            if !w.is_empty() {
                self.entries.remove(&w);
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
        if self.entries.len() > MAX_PERSONAL_ENTRIES {
            self.prune_weakest(MAX_PERSONAL_ENTRIES);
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
    excluded: Vec<String>,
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
        excluded,
    })
}
