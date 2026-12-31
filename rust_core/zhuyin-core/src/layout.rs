use crate::phonology::{char_to_sym, ALL_SYMBOLS_MASK, SYMBOL_COUNT};
use crate::syllables_data::SYLLABLES;
use std::collections::HashMap;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
#[repr(u8)]
pub enum LayoutId {
    /// Default: 大千交錯 11 鍵
    Daqian11 = 0,
    /// Option: 傳統 Nokia 10 鍵順序排法
    Nokia10 = 1,
    /// Experimental: 嚴格 9 鍵聲韻正交實驗組
    Orthogonal9 = 2,
    /// Full 41-key standard Daqian keyboard (exact symbols + deterministic pipeline)
    Daqian41 = 3,
    /// Option: HTC / TouchPal 11-group (v1 default). Symbol grouping is identical
    /// to Daqian11 (verified against v1 ZhuyinKeyLayout.kt), offered as a named
    /// selectable option so v1 users can pick their familiar layout name.
    HtcTouchPal11 = 4,
}

impl LayoutId {
    pub fn from_u8(v: u8) -> Self {
        match v {
            1 => LayoutId::Nokia10,
            2 => LayoutId::Orthogonal9,
            3 => LayoutId::Daqian41,
            4 => LayoutId::HtcTouchPal11,
            _ => LayoutId::Daqian11,
        }
    }

    #[inline]
    pub fn is_41_key(self) -> bool {
        self == LayoutId::Daqian41
    }

    pub fn key_definitions(self) -> &'static [(u8, &'static str)] {
        match self {
            LayoutId::Daqian11 => &DAQIAN11_KEYS,
            LayoutId::Nokia10 => &NOKIA10_KEYS,
            LayoutId::Orthogonal9 => &ORTHOGONAL9_KEYS,
            LayoutId::Daqian41 => &[],
            LayoutId::HtcTouchPal11 => &DAQIAN11_KEYS,
        }
    }
}

pub const DAQIAN11_KEYS: [(u8, &str); 11] = [
    (b'1', "ㄅㄉㄚ"),
    (b'2', "ㄍㄐㄞ"),
    (b'3', "ㄓㄗㄢㄦ"),
    (b'4', "ㄆㄊㄛ"),
    (b'5', "ㄎㄑㄟ"),
    (b'6', "ㄔㄘㄣㄧ"),
    (b'7', "ㄇㄋㄜ"),
    (b'8', "ㄏㄒㄠㄡ"),
    (b'9', "ㄕㄙㄤㄨ"),
    (b'0', "ㄈㄌㄝ"),
    (b'v', "ㄖㄥㄩ"),
];

pub const NOKIA10_KEYS: [(u8, &str); 10] = [
    (b'1', "ㄅㄆㄇㄈ"),
    (b'2', "ㄉㄊㄋㄌ"),
    (b'3', "ㄍㄎㄏ"),
    (b'4', "ㄐㄑㄒ"),
    (b'5', "ㄓㄔㄕㄖ"),
    (b'6', "ㄗㄘㄙ"),
    (b'7', "ㄧㄨㄩ"),
    (b'8', "ㄚㄛㄜㄝ"),
    (b'9', "ㄞㄟㄠㄡ"),
    (b'0', "ㄢㄣㄤㄥㄦ"),
];

pub const ORTHOGONAL9_KEYS: [(u8, &str); 9] = [
    (b'1', "ㄅㄇㄩㄚ"),
    (b'2', "ㄆㄈㄜㄞ"),
    (b'3', "ㄉㄊㄛㄟ"),
    (b'4', "ㄋㄌㄝㄠ"),
    (b'5', "ㄍㄎㄧㄡ"),
    (b'6', "ㄏㄐㄨㄢ"),
    (b'7', "ㄑㄒㄖㄣ"),
    (b'8', "ㄓㄔㄗㄤ"),
    (b'9', "ㄕㄘㄙㄥㄦ"),
];

#[derive(Clone, Debug)]
pub struct LayoutMap {
    pub id: LayoutId,
    /// Lookup from ASCII key byte (0..128) -> 37-bit mask of mapped symbols.
    key_masks: [u64; 128],
    /// Lookup from symbol ID (0..37) -> ASCII key byte.
    sym_to_key: [u8; SYMBOL_COUNT],
}

impl LayoutMap {
    pub fn new(id: LayoutId) -> Self {
        let mut key_masks = [0u64; 128];
        let mut sym_to_key = [0u8; SYMBOL_COUNT];
        for &(key_byte, syms) in id.key_definitions() {
            let mut mask = 0u64;
            for ch in syms.chars() {
                if let Some(sid) = char_to_sym(ch) {
                    mask |= 1u64 << sid;
                    sym_to_key[sid as usize] = key_byte;
                }
            }
            if (key_byte as usize) < 128 {
                key_masks[key_byte as usize] = mask;
            }
        }
        Self {
            id,
            key_masks,
            sym_to_key,
        }
    }

    #[inline]
    pub fn symbols_for_key(&self, key_byte: u8) -> u64 {
        let k = key_byte.to_ascii_lowercase() as usize;
        if k < 128 {
            self.key_masks[k]
        } else {
            0
        }
    }

    #[inline]
    pub fn key_for_symbol(&self, sym_id: u8) -> u8 {
        self.sym_to_key.get(sym_id as usize).copied().unwrap_or(0)
    }

    /// Encode a toneless Bopomofo string into fuzzy key bytes under this layout.
    pub fn encode_bopomofo(&self, bopomofo: &str) -> Vec<u8> {
        let mut keys = Vec::with_capacity(bopomofo.len());
        for ch in bopomofo.chars() {
            if let Some(sid) = char_to_sym(ch) {
                let k = self.key_for_symbol(sid);
                if k != 0 {
                    keys.push(k);
                }
            }
        }
        keys
    }

    /// Verify bijection of the 37 symbols (every symbol mapped once, zero missing/duplicate).
    pub fn verify_complete_coverage(&self) -> bool {
        let mut seen_mask = 0u64;
        let mut total_count = 0usize;
        for &(_, syms) in self.id.key_definitions() {
            for ch in syms.chars() {
                let Some(sid) = char_to_sym(ch) else {
                    return false;
                };
                if (seen_mask & (1u64 << sid)) != 0 {
                    return false;
                }
                seen_mask |= 1u64 << sid;
                total_count += 1;
            }
        }
        seen_mask == ALL_SYMBOLS_MASK && total_count == SYMBOL_COUNT
    }

    /// Physical orthogonal adjacent keys on the 4-row nine-grid for conservative typo correction.
    pub fn adjacent_keys(&self, key_byte: u8) -> &'static [u8] {
        let k = key_byte.to_ascii_lowercase();
        match self.id {
            LayoutId::Daqian11 | LayoutId::HtcTouchPal11 => match k {
                b'1' => b"24",
                b'2' => b"135",
                b'3' => b"26",
                b'4' => b"157",
                b'5' => b"2468",
                b'6' => b"359",
                b'7' => b"480",
                b'8' => b"579v",
                b'9' => b"68",
                b'0' => b"7v",
                b'v' => b"80",
                _ => b"",
            },
            LayoutId::Nokia10 => match k {
                b'1' => b"24",
                b'2' => b"135",
                b'3' => b"26",
                b'4' => b"157",
                b'5' => b"2468",
                b'6' => b"359",
                b'7' => b"480",
                b'8' => b"579",
                b'9' => b"68",
                b'0' => b"7",
                _ => b"",
            },
            LayoutId::Orthogonal9 => match k {
                b'1' => b"24",
                b'2' => b"135",
                b'3' => b"26",
                b'4' => b"157",
                b'5' => b"2468",
                b'6' => b"359",
                b'7' => b"48",
                b'8' => b"579",
                b'9' => b"68",
                _ => b"",
            },
            LayoutId::Daqian41 => b"",
        }
    }
}

/// Physical 41-key Daqian grid rows (symbols only; tone keys ˇˋˊ˙ sit in
/// row 1 between ㄉ/ㄓ/ㄚ and are handled by the downward guard in the UI).
/// Used for conservative adjacent-symbol typo correction in 41-key mode.
pub const DAQIAN41_SYMBOL_ROWS: [&str; 4] = [
    "ㄅㄉㄓㄚㄞㄢㄦ",
    "ㄆㄊㄍㄐㄔㄗㄧㄛㄟㄣ",
    "ㄇㄋㄎㄑㄕㄘㄨㄜㄠㄤ",
    "ㄈㄌㄏㄒㄖㄙㄩㄝㄡㄥ",
];

/// Orthogonal physical neighbours of a symbol on the 41-key grid
/// (same row left/right, row above/below at the same column index).
/// Row 1 is shorter and tone keys occupy the gaps, so column alignment is
/// approximate there — correction stays conservative via its score gates.
pub fn adjacent_symbols_41(sym_id: u8) -> Vec<u8> {
    let mut pos: Option<(usize, usize)> = None;
    for (r, row) in DAQIAN41_SYMBOL_ROWS.iter().enumerate() {
        for (c, ch) in row.chars().enumerate() {
            if char_to_sym(ch) == Some(sym_id) {
                pos = Some((r, c));
            }
        }
    }
    let Some((r, c)) = pos else {
        return Vec::new();
    };
    let mut out = Vec::new();
    for (dr, dc) in [(0isize, -1isize), (0, 1), (-1, 0), (1, 0)] {
        let nr = r as isize + dr;
        let nc = c as isize + dc;
        if nr < 0 || nc < 0 {
            continue;
        }
        if let Some(row) = DAQIAN41_SYMBOL_ROWS.get(nr as usize) {
            if let Some(ch) = row.chars().nth(nc as usize) {
                if let Some(id) = char_to_sym(ch) {
                    out.push(id);
                }
            }
        }
    }
    out
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct CollisionMetrics {
    pub layout: LayoutId,
    pub total_syllables: usize,
    pub unique_codes: usize,
    pub colliding_syllables: usize,
    pub max_bucket_size: usize,
    pub same_key_adjacent_syllables: usize,
    pub symbol_coverage_ok: bool,
}

pub fn compute_collision_metrics(layout: LayoutId) -> CollisionMetrics {
    let map = LayoutMap::new(layout);
    let mut buckets: HashMap<Vec<u8>, usize> = HashMap::new();
    let mut same_key_adjacent_syllables = 0usize;

    for info in SYLLABLES.iter() {
        let code = map.encode_bopomofo(info.text);
        if code.windows(2).any(|w| w[0] == w[1]) {
            same_key_adjacent_syllables += 1;
        }
        *buckets.entry(code).or_insert(0) += 1;
    }

    let unique_codes = buckets.len();
    let colliding_syllables = SYLLABLES.len().saturating_sub(unique_codes);
    let max_bucket_size = buckets.values().copied().max().unwrap_or(0);

    CollisionMetrics {
        layout,
        total_syllables: SYLLABLES.len(),
        unique_codes,
        colliding_syllables,
        max_bucket_size,
        same_key_adjacent_syllables,
        symbol_coverage_ok: map.verify_complete_coverage(),
    }
}
