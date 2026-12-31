use crate::syllables_data::{SYLLABLES, SYLLABLE_COUNT};
use std::sync::OnceLock;

pub const SYMBOL_COUNT: usize = 37;
pub const INITIAL_COUNT: u8 = 21;
pub const MEDIAL_START: u8 = 21;
pub const MEDIAL_END: u8 = 24;
pub const FINAL_START: u8 = 24;
pub const FINAL_END: u8 = 37;
pub const NONE_SYM: u8 = 255;

pub const ALL_SYMBOLS: [char; SYMBOL_COUNT] = [
    // 21 initials (0..21)
    'ㄅ', 'ㄆ', 'ㄇ', 'ㄈ', 'ㄉ', 'ㄊ', 'ㄋ', 'ㄌ', 'ㄍ', 'ㄎ', 'ㄏ',
    'ㄐ', 'ㄑ', 'ㄒ', 'ㄓ', 'ㄔ', 'ㄕ', 'ㄖ', 'ㄗ', 'ㄘ', 'ㄙ',
    // 3 medials (21..24)
    'ㄧ', 'ㄨ', 'ㄩ',
    // 13 finals (24..37)
    'ㄚ', 'ㄛ', 'ㄜ', 'ㄝ', 'ㄞ', 'ㄟ', 'ㄠ', 'ㄡ', 'ㄢ', 'ㄣ', 'ㄤ', 'ㄥ', 'ㄦ',
];

pub const ALL_SYMBOLS_MASK: u64 = (1u64 << SYMBOL_COUNT) - 1;
pub const INITIALS_MASK: u64 = (1u64 << INITIAL_COUNT) - 1;
pub const MEDIALS_MASK: u64 = ((1u64 << 3) - 1) << MEDIAL_START;
pub const FINALS_MASK: u64 = ((1u64 << 13) - 1) << FINAL_START;

#[inline]
pub fn char_to_sym(c: char) -> Option<u8> {
    ALL_SYMBOLS.iter().position(|&s| s == c).map(|i| i as u8)
}

#[inline]
pub fn sym_to_char(id: u8) -> Option<char> {
    ALL_SYMBOLS.get(id as usize).copied()
}

#[inline]
pub fn is_initial(sym: u8) -> bool {
    sym < INITIAL_COUNT
}

#[inline]
pub fn is_medial(sym: u8) -> bool {
    (MEDIAL_START..MEDIAL_END).contains(&sym)
}

#[inline]
pub fn is_final(sym: u8) -> bool {
    (FINAL_START..FINAL_END).contains(&sym)
}

#[inline]
pub fn tone_to_char(tone: u8) -> Option<char> {
    match tone {
        2 => Some('ˊ'),
        3 => Some('ˇ'),
        4 => Some('ˋ'),
        5 => Some('˙'),
        _ => None,
    }
}

/// Precomputed O(1) phonological constraint tables for the 412 Mandarin toneless syllables.
pub struct PhonologyTable {
    /// [init_slot: 0..22 (21=none)][med_slot: 0..4 (3=none)][fin_slot: 0..14 (13=none)] -> syllable_id or u16::MAX
    lookup: [[[u16; 14]; 4]; 22],
    /// For each initial (0..21), 37-bit mask of medials and finals that can legally follow it.
    valid_after_initial: [u64; 21],
    /// For each (init_slot 0..22, med_slot 0..4), 37-bit mask of finals that can legally follow.
    valid_finals_after_init_med: [[u64; 4]; 22],
    /// For each medial (0..3), 37-bit mask of finals that can legally follow (with no initial).
    valid_after_bare_medial: [u64; 3],
}

static PHONOLOGY: OnceLock<PhonologyTable> = OnceLock::new();

impl PhonologyTable {
    pub fn global() -> &'static PhonologyTable {
        PHONOLOGY.get_or_init(PhonologyTable::build)
    }

    fn build() -> Self {
        let mut lookup = [[[u16::MAX; 14]; 4]; 22];
        let mut valid_after_initial = [0u64; 21];
        let mut valid_finals_after_init_med = [[0u64; 4]; 22];
        let mut valid_after_bare_medial = [0u64; 3];

        for (id, info) in SYLLABLES.iter().enumerate() {
            let init_slot = if info.initial == NONE_SYM {
                21
            } else {
                info.initial as usize
            };
            let med_slot = if info.medial == NONE_SYM {
                3
            } else {
                (info.medial - MEDIAL_START) as usize
            };
            let fin_slot = if info.final_sym == NONE_SYM {
                13
            } else {
                (info.final_sym - FINAL_START) as usize
            };
            lookup[init_slot][med_slot][fin_slot] = id as u16;

            if info.initial != NONE_SYM {
                let i = info.initial as usize;
                if info.medial != NONE_SYM {
                    valid_after_initial[i] |= 1u64 << info.medial;
                }
                if info.final_sym != NONE_SYM && info.medial == NONE_SYM {
                    valid_after_initial[i] |= 1u64 << info.final_sym;
                }
            }
            if info.final_sym != NONE_SYM {
                valid_finals_after_init_med[init_slot][med_slot] |= 1u64 << info.final_sym;
                if info.initial == NONE_SYM && info.medial != NONE_SYM {
                    valid_after_bare_medial[med_slot] |= 1u64 << info.final_sym;
                }
            }
        }

        Self {
            lookup,
            valid_after_initial,
            valid_finals_after_init_med,
            valid_after_bare_medial,
        }
    }

    #[inline]
    pub fn lookup_syllable(&self, initial: u8, medial: u8, final_sym: u8) -> Option<u16> {
        let init_slot = if initial == NONE_SYM {
            21
        } else if initial < INITIAL_COUNT {
            initial as usize
        } else {
            return None;
        };
        let med_slot = if medial == NONE_SYM {
            3
        } else if (MEDIAL_START..MEDIAL_END).contains(&medial) {
            (medial - MEDIAL_START) as usize
        } else {
            return None;
        };
        let fin_slot = if final_sym == NONE_SYM {
            13
        } else if (FINAL_START..FINAL_END).contains(&final_sym) {
            (final_sym - FINAL_START) as usize
        } else {
            return None;
        };
        let id = self.lookup[init_slot][med_slot][fin_slot];
        if id == u16::MAX {
            None
        } else {
            Some(id)
        }
    }

    /// Look up syllable ID from exact Bopomofo string (toneless).
    pub fn lookup_str(&self, s: &str) -> Option<u16> {
        let mut init = NONE_SYM;
        let mut med = NONE_SYM;
        let mut fin = NONE_SYM;
        for ch in s.chars() {
            let sym = char_to_sym(ch)?;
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
            } else {
                if fin != NONE_SYM {
                    return None;
                }
                fin = sym;
            }
        }
        self.lookup_syllable(init, med, fin)
    }

    /// Returns a 37-bit mask of legal continuing medials/finals for a given initial symbol (0..21).
    /// Non-initial inputs return `ALL_SYMBOLS_MASK`.
    #[inline]
    pub fn valid_continuations_after_initial(&self, initial: u8) -> u64 {
        if initial < INITIAL_COUNT {
            self.valid_after_initial[initial as usize]
        } else {
            ALL_SYMBOLS_MASK
        }
    }

    /// Returns a 37-bit mask of legal continuing finals for `(initial, medial)`.
    #[inline]
    pub fn valid_continuations_after_initial_medial(&self, initial: u8, medial: u8) -> u64 {
        let init_slot = if initial == NONE_SYM {
            21
        } else if initial < INITIAL_COUNT {
            initial as usize
        } else {
            return 0;
        };
        let med_slot = if medial == NONE_SYM {
            3
        } else if (MEDIAL_START..MEDIAL_END).contains(&medial) {
            (medial - MEDIAL_START) as usize
        } else {
            return 0;
        };
        self.valid_finals_after_init_med[init_slot][med_slot]
    }

    /// Returns a 37-bit mask of legal continuing finals after a bare medial (`ㄧ`/`ㄨ`/`ㄩ`).
    #[inline]
    pub fn valid_continuations_after_medial(&self, medial: u8) -> u64 {
        if (MEDIAL_START..MEDIAL_END).contains(&medial) {
            self.valid_after_bare_medial[(medial - MEDIAL_START) as usize]
        } else {
            0
        }
    }

    /// Returns the valid tone bitmask (bits 0..4 => tones 1..5) for `syllable_id`.
    #[inline]
    pub fn valid_tones_mask(&self, syllable_id: u16) -> u8 {
        SYLLABLES
            .get(syllable_id as usize)
            .map(|s| s.valid_tones_mask)
            .unwrap_or(0)
    }

    /// Given a 5-bit `valid_tones_mask` and `current_tone` (0 if none, or 1..=5),
    /// returns the next valid tone in cycle order 1 -> 2 -> 3 -> 4 -> 5 -> 1,
    /// automatically skipping illegal tones.
    pub fn cycle_valid_tone(valid_tones_mask: u8, current_tone: u8) -> u8 {
        let mask = if valid_tones_mask & 0x1F == 0 {
            0x0F // fallback to tones 1..4 if mask empty
        } else {
            valid_tones_mask & 0x1F
        };
        let start = if (1..=5).contains(&current_tone) {
            current_tone
        } else {
            0
        };
        for step in 1..=5 {
            let candidate = ((start + step - 1) % 5) + 1;
            if (mask & (1u8 << (candidate - 1))) != 0 {
                return candidate;
            }
        }
        1
    }

    pub fn format_syllable_with_tone(syllable_id: u16, tone: u8) -> String {
        if let Some(info) = SYLLABLES.get(syllable_id as usize) {
            let mut out = String::with_capacity(info.text.len() + 3);
            out.push_str(info.text);
            if let Some(tc) = tone_to_char(tone) {
                out.push(tc);
            }
            out
        } else {
            String::new()
        }
    }

    pub fn syllable_count() -> usize {
        SYLLABLE_COUNT
    }
}
