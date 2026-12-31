#!/usr/bin/env python3
"""
Reproducible Layer 4 static lexicon compiler for ZhuyinV2.

Downloads (or reads from --source-dir) MIT-licensed openvanilla/McBopomofo
data files (`BPMFMappings.txt`, `BPMFBase.txt`, `phrase.occ`), augments them
with modern Taiwan high-frequency vocabulary, and compiles a compact,
zero-copy mmap-ready binary trie (`zhuyin_v2_lexicon.bin`) together with
the canonical 412 Mandarin toneless syllable table for Rust (`syllables_data.rs`).
"""

import argparse
import math
import os
import struct
import subprocess
import sys
from collections import defaultdict

MAGIC = b"ZYV2LEX\0"
VERSION = 1
MAX_PHRASE_SYLLABLES = 8

INITIALS = "ㄅㄆㄇㄈㄉㄊㄋㄌㄍㄎㄏㄐㄑㄒㄓㄔㄕㄖㄗㄘㄙ"
MEDIALS = "ㄧㄨㄩ"
FINALS = "ㄚㄛㄜㄝㄞㄟㄠㄡㄢㄣㄤㄥㄦ"
ALL_SYMBOLS = INITIALS + MEDIALS + FINALS
assert len(ALL_SYMBOLS) == 37

SYM_TO_ID = {ch: i for i, ch in enumerate(ALL_SYMBOLS)}
TONE_CHARS = {"ˊ": 2, "ˇ": 3, "ˋ": 4, "˙": 5}

# Modern Taiwan high-frequency vocabulary supplement & boosts (MIT, clean-room).
# Format: (phrase, space-separated readings with tones, synthetic occurrence count)
TAIWAN_MODERN_PHRASES = [
    # Explicitly requested Taiwan modern terms
    ("優化", "ㄧㄡ ㄏㄨㄚˋ", 8500),
    ("介面", "ㄐㄧㄝˋ ㄇㄧㄢˋ", 9500),
    ("觸控", "ㄔㄨˋ ㄎㄨㄥˋ", 7500),
    ("雲端", "ㄩㄣˊ ㄉㄨㄢ", 8200),
    ("備份", "ㄅㄟˋ ㄈㄣˋ", 7800),
    ("載具", "ㄗㄞˋ ㄐㄩˋ", 7600),
    ("載具", "ㄗㄞˇ ㄐㄩˋ", 7600),
    ("超商", "ㄔㄠ ㄕㄤ", 9200),
    ("順暢", "ㄕㄨㄣˋ ㄔㄤˋ", 8800),
    ("順暢度", "ㄕㄨㄣˋ ㄔㄤˋ ㄉㄨˋ", 8500),
    ("呢", "ㄋㄜ˙", 42000),
    ("截圖", "ㄐㄧㄝˊ ㄊㄨˊ", 7400),
    ("刷機", "ㄕㄨㄚ ㄐㄧ", 6800),
    ("演算法", "ㄧㄢˇ ㄙㄨㄢˋ ㄈㄚˇ", 7900),
    # Core daily Taiwan conversation & mobile/tech phrases
    ("今天", "ㄐㄧㄣ ㄊㄧㄢ", 25000),
    ("晚上", "ㄨㄢˇ ㄕㄤˋ", 18000),
    ("一起", "ㄧ ㄑㄧˇ", 22000),
    ("一起", "ㄧˋ ㄑㄧˇ", 22000),
    ("台北", "ㄊㄞˊ ㄅㄟˇ", 24000),
    ("台北車站", "ㄊㄞˊ ㄅㄟˇ ㄔㄜ ㄓㄢˋ", 14000),
    ("車站", "ㄔㄜ ㄓㄢˋ", 12000),
    ("晚餐", "ㄨㄢˇ ㄘㄢ", 12000),
    ("吃晚餐", "ㄔ ㄨㄢˇ ㄘㄢ", 11000),
    ("午餐", "ㄨˇ ㄘㄢ", 10000),
    ("早餐", "ㄗㄠˇ ㄘㄢ", 11000),
    ("手機", "ㄕㄡˇ ㄐㄧ", 18000),
    ("鍵盤", "ㄐㄧㄢˋ ㄆㄢˊ", 11000),
    ("輸入法", "ㄕㄨ ㄖㄨˋ ㄈㄚˇ", 10000),
    ("九宮格", "ㄐㄧㄡˇ ㄍㄨㄥ ㄍㄜˊ", 9000),
    ("注音", "ㄓㄨˋ ㄧㄣ", 12000),
    ("延遲", "ㄧㄢˊ ㄔˊ", 8000),
    ("熱區", "ㄖㄜˋ ㄑㄩ", 6000),
    ("螢幕", "ㄧㄥˊ ㄇㄨˋ", 12000),
    ("鏡頭", "ㄐㄧㄥˋ ㄊㄡˊ", 9000),
    ("相機", "ㄒㄧㄤˋ ㄐㄧ", 9500),
    ("電池", "ㄉㄧㄢˋ ㄔˊ", 9500),
    ("充電", "ㄔㄨㄥ ㄉㄧㄢˋ", 9000),
    ("快充", "ㄎㄨㄞˋ ㄔㄨㄥ", 6500),
    ("藍牙", "ㄌㄢˊ ㄧㄚˊ", 7000),
    ("記憶體", "ㄐㄧˋ ㄧˋ ㄊㄧˇ", 8500),
    ("晶片", "ㄐㄧㄥ ㄆㄧㄢˋ", 8500),
    ("效能", "ㄒㄧㄠˋ ㄋㄥˊ", 9000),
    ("架構", "ㄐㄧㄚˋ ㄍㄡˋ", 9000),
    ("資料庫", "ㄗ ㄌㄧㄠˋ ㄎㄨˋ", 8500),
    ("伺服器", "ㄙˋ ㄈㄨˊ ㄑㄧˋ", 8500),
    ("程式碼", "ㄔㄥˊ ㄕˋ ㄇㄚˇ", 8000),
    ("專案", "ㄓㄨㄢ ㄢˋ", 9500),
    ("系統", "ㄒㄧˋ ㄊㄨㄥˇ", 14000),
    ("設定", "ㄕㄜˋ ㄉㄧㄥˋ", 13000),
    ("更新", "ㄍㄥ ㄒㄧㄣ", 12000),
    ("安裝", "ㄢ ㄓㄨㄤ", 10000),
    ("下載", "ㄒㄧㄚˋ ㄗㄞˇ", 11000),
    ("下載", "ㄒㄧㄚˋ ㄗㄞˋ", 11000),
    ("切換", "ㄑㄧㄝ ㄏㄨㄢˋ", 9500),
    ("訊息", "ㄒㄩㄣˋ ㄒㄧˊ", 13000),
    ("行動支付", "ㄒㄧㄥˊ ㄉㄨㄥˋ ㄓ ㄈㄨˋ", 6500),
    ("發票", "ㄈㄚ ㄆㄧㄠˋ", 9000),
    ("捷運", "ㄐㄧㄝˊ ㄩㄣˋ", 13000),
    ("高鐵", "ㄍㄠ ㄊㄧㄝˇ", 12000),
    ("台鐵", "ㄊㄞˊ ㄊㄧㄝˇ", 9000),
    ("外送", "ㄨㄞˋ ㄙㄨㄥˋ", 8500),
    ("便當", "ㄅㄧㄢˋ ㄉㄤ", 9500),
    ("咖啡", "ㄎㄚ ㄈㄟ", 11000),
    ("珍奶", "ㄓㄣ ㄋㄞˇ", 6500),
    ("手搖飲", "ㄕㄡˇ ㄧㄠˊ ㄧㄣˇ", 6000),
    ("早安", "ㄗㄠˇ ㄢ", 12000),
    ("午安", "ㄨˇ ㄢ", 9000),
    ("晚安", "ㄨㄢˇ ㄢ", 12000),
    ("謝謝", "ㄒㄧㄝˋ ㄒㄧㄝ˙", 20000),
    ("謝謝", "ㄒㄧㄝˋ ㄒㄧㄝˋ", 18000),
    ("麻煩", "ㄇㄚˊ ㄈㄢˊ", 14000),
    ("可以", "ㄎㄜˇ ㄧˇ", 26000),
    ("沒關係", "ㄇㄟˊ ㄍㄨㄢ ㄒㄧ", 14000),
    ("沒問題", "ㄇㄟˊ ㄨㄣˋ ㄊㄧˊ", 14000),
    ("不知道", "ㄅㄨˋ ㄓ ㄉㄠˋ", 18000),
    ("怎麼辦", "ㄗㄣˇ ㄇㄜ˙ ㄅㄢˋ", 13000),
    ("不好意思", "ㄅㄨˋ ㄏㄠˇ ㄧˋ ㄙ˙", 14000),
    ("不好意思", "ㄅㄨˋ ㄏㄠˇ ㄧˋ ㄙ", 14000),
    ("什麼時候", "ㄕㄜˊ ㄇㄜ˙ ㄕˊ ㄏㄡˋ", 14000),
    ("明天", "ㄇㄧㄥˊ ㄊㄧㄢ", 20000),
    ("昨天", "ㄗㄨㄛˊ ㄊㄧㄢ", 16000),
    ("現在", "ㄒㄧㄢˋ ㄗㄞˋ", 26000),
    ("開會", "ㄎㄞ ㄏㄨㄟˋ", 12000),
    ("測試", "ㄘㄜˋ ㄕˋ", 12000),
    ("部署", "ㄅㄨˋ ㄕㄨˇ", 7500),
    ("發布", "ㄈㄚ ㄅㄨˋ", 9000),
    ("深色", "ㄕㄣ ㄙㄜˋ", 7500),
    ("淺色", "ㄑㄧㄢˇ ㄙㄜˋ", 7500),
    ("主題", "ㄓㄨˇ ㄊㄧˊ", 10000),
    ("隱私", "ㄧㄣˇ ㄙ", 9000),
    ("離線", "ㄌㄧˊ ㄒㄧㄢˋ", 8000),
    ("語音", "ㄩˇ ㄧㄣ", 9500),
    ("通知", "ㄊㄨㄥ ㄓ", 11000),
    ("權限", "ㄑㄩㄢˊ ㄒㄧㄢˋ", 8500),
    ("資料", "ㄗ ㄌㄧㄠˋ", 15000),
    ("檔案", "ㄉㄤˇ ㄢˋ", 13000),
    ("連結", "ㄌㄧㄢˊ ㄐㄧㄝˊ", 11000),
    ("網頁", "ㄨㄤˇ ㄧㄝˋ", 10000),
    ("瀏覽器", "ㄌㄧㄡˊ ㄌㄢˇ ㄑㄧˋ", 8500),
    ("應用程式", "ㄧㄥˋ ㄩㄥˋ ㄔㄥˊ ㄕˋ", 8500),
    ("使用者", "ㄕˇ ㄩㄥˋ ㄓㄜˇ", 11000),
    ("體驗", "ㄊㄧˇ ㄧㄢˋ", 12000),
    ("手感", "ㄕㄡˇ ㄍㄢˇ", 7500),
    ("準確率", "ㄓㄨㄣˇ ㄑㄩㄝˋ ㄌㄩˋ", 7500),
    ("詞庫", "ㄘˊ ㄎㄨˋ", 7500),
    ("選字", "ㄒㄩㄢˇ ㄗˋ", 7500),
    ("候選", "ㄏㄡˋ ㄒㄩㄢˇ", 8500),
    ("單手", "ㄉㄢ ㄕㄡˇ", 7500),
    ("台灣", "ㄊㄞˊ ㄨㄢ", 26000),
    ("臺灣", "ㄊㄞˊ ㄨㄢ", 22000),
    ("台中", "ㄊㄞˊ ㄓㄨㄥ", 16000),
    ("台南", "ㄊㄞˊ ㄋㄢˊ", 15000),
    ("高雄", "ㄍㄠ ㄒㄩㄥˊ", 16000),
    ("新竹", "ㄒㄧㄣ ㄓㄨˊ", 14000),
    ("桃園", "ㄊㄠˊ ㄩㄢˊ", 14000),
    ("新北", "ㄒㄧㄣ ㄅㄟˇ", 14000),
    ("小米", "ㄒㄧㄠˇ ㄇㄧˇ", 9500),
]


def parse_syllable_and_tone(raw: str):
    """Split a Bopomofo reading with optional tone mark into (toneless, tone 1..5)."""
    tone = 1
    chars = []
    for ch in raw:
        if ch in TONE_CHARS:
            tone = TONE_CHARS[ch]
        elif ch in SYM_TO_ID:
            chars.append(ch)
        else:
            return None, 0
    toneless = "".join(chars)
    if not toneless:
        return None, 0
    return toneless, tone


def decompose_syllable(syl: str):
    """Return (initial_opt, medial_opt, final_opt) as 0-based symbol IDs or 255 for None."""
    init = 255
    med = 255
    fin = 255
    for ch in syl:
        idx = SYM_TO_ID[ch]
        if idx < 21:
            if init != 255:
                raise ValueError(f"Duplicate initial in {syl}")
            init = idx
        elif idx < 24:
            if med != 255:
                raise ValueError(f"Duplicate medial in {syl}")
            med = idx
        else:
            if fin != 255:
                raise ValueError(f"Duplicate final in {syl}")
            fin = idx
    return init, med, fin


def ensure_mcbopomofo(source_dir: str | None, cache_dir: str) -> str:
    if source_dir:
        data_dir = os.path.join(source_dir, "Source", "Data")
        if os.path.isdir(data_dir):
            return data_dir
        if os.path.isfile(os.path.join(source_dir, "BPMFMappings.txt")):
            return source_dir
        raise FileNotFoundError(f"BPMFMappings.txt not found under {source_dir}")

    repo_dir = os.path.join(cache_dir, "McBopomofo")
    data_dir = os.path.join(repo_dir, "Source", "Data")
    if not os.path.isfile(os.path.join(data_dir, "BPMFMappings.txt")):
        os.makedirs(cache_dir, exist_ok=True)
        print("Cloning openvanilla/McBopomofo (MIT)...", file=sys.stderr)
        subprocess.run(
            ["git", "clone", "--depth=1", "https://github.com/openvanilla/McBopomofo.git", repo_dir],
            check=True,
        )
    return data_dir


def build_canonical_syllables(base_path: str):
    """Build exact 412 canonical Taiwan Mandarin toneless syllables and valid tone masks."""
    syl_tones = defaultdict(int)
    with open(base_path, encoding="utf-8") as f:
        for line in f:
            parts = line.strip().split()
            if len(parts) < 5:
                continue
            toneless, tone = parse_syllable_and_tone(parts[1])
            if not toneless:
                continue
            # Exclude bare non-syllabic initials (ㄅ..ㄒ)
            if len(toneless) == 1 and toneless in "ㄅㄆㄇㄈㄉㄊㄋㄌㄍㄎㄏㄐㄑㄒ":
                continue
            if parts[4] == "big5":
                syl_tones[toneless] |= 1 << (tone - 1)
            elif toneless in ("ㄓㄟ", "ㄙㄟ"):
                syl_tones[toneless] |= 1 << (tone - 1)

    # Ensure ㄓㄟ (這) and ㄙㄟ (塞) are included in the 412 canonical set
    syl_tones["ㄓㄟ"] |= 1 << 3  # 4th tone
    syl_tones["ㄙㄟ"] |= 1 << 0  # 1st tone

    # Sort canonically by (initial, medial, final) tuple for clean ordering
    def sort_key(s):
        init, med, fin = decompose_syllable(s)
        return (
            -1 if init == 255 else init,
            -1 if med == 255 else med,
            -1 if fin == 255 else fin,
        )

    syllables = sorted(syl_tones.keys(), key=sort_key)
    assert len(syllables) == 412, f"Expected 412 syllables, got {len(syllables)}"
    return syllables, syl_tones


def write_rust_syllable_table(rust_out: str, syllables: list[str], syl_tones: dict[str, int]):
    os.makedirs(os.path.dirname(rust_out), exist_ok=True)
    lines = [
        "// @generated by scripts/build_lexicon.py from openvanilla/McBopomofo (MIT).",
        "// Canonical 412 Mandarin toneless syllables with phonological decomposition and valid tone masks.",
        "",
        "pub const SYLLABLE_COUNT: usize = 412;",
        "",
        "#[derive(Clone, Copy, Debug, PartialEq, Eq)]",
        "pub struct SyllableInfo {",
        "    pub text: &'static str,",
        "    /// 0..21 for initials, 255 for none",
        "    pub initial: u8,",
        "    /// 21..24 for medials (ㄧㄨㄩ), 255 for none",
        "    pub medial: u8,",
        "    /// 24..37 for finals, 255 for none",
        "    pub final_sym: u8,",
        "    /// Bitmask of valid tones: bit 0 = tone 1, ..., bit 4 = tone 5 (輕聲)",
        "    pub valid_tones_mask: u8,",
        "}",
        "",
        "pub const SYLLABLES: [SyllableInfo; SYLLABLE_COUNT] = [",
    ]
    for s in syllables:
        init, med, fin = decompose_syllable(s)
        mask = syl_tones[s] & 0x1F
        if mask == 0:
            mask = 0x0F
        lines.append(
            f'    SyllableInfo {{ text: "{s}", initial: {init}, medial: {med}, final_sym: {fin}, valid_tones_mask: 0x{mask:02X} }},'
        )
    lines.append("];")
    lines.append("")
    with open(rust_out, "w", encoding="utf-8") as f:
        f.write("\n".join(lines))
    print(f"Wrote {rust_out} ({len(syllables)} syllables)", file=sys.stderr)


class TrieNode:
    __slots__ = ("children", "entries")

    def __init__(self):
        self.children: dict[int, "TrieNode"] = {}
        self.entries: list[tuple[str, int, int]] = []  # (text, tones_packed, score_i16)


def pack_tones(tones: list[int]) -> int:
    packed = 0
    for i, t in enumerate(tones):
        packed |= (t & 0x7) << (3 * i)
    return packed


def compile_lexicon(data_dir: str, out_bin: str, rust_syllables_out: str):
    base_path = os.path.join(data_dir, "BPMFBase.txt")
    map_path = os.path.join(data_dir, "BPMFMappings.txt")
    occ_path = os.path.join(data_dir, "phrase.occ")

    syllables, syl_tones = build_canonical_syllables(base_path)
    syl_to_id = {s: i for i, s in enumerate(syllables)}

    # Load occurrence counts from phrase.occ
    occ = {}
    total_occ = 0
    with open(occ_path, encoding="utf-8") as f:
        for line in f:
            parts = line.strip().split()
            if len(parts) >= 2:
                try:
                    cnt = int(parts[1])
                except ValueError:
                    continue
                if cnt > 0:
                    occ[parts[0]] = cnt
                    total_occ += cnt
    total_occ = max(total_occ, 1)

    def freq_to_score(count: float, is_single_big5: bool = True, char_len: int = 1) -> int:
        # Smoothed log10 probability scaled by 1000 into i16
        prob = (count + 0.5) / (total_occ + 50000.0)
        val = int(round(math.log10(prob) * 1000.0))
        if not is_single_big5 and char_len == 1:
            val -= 1800
        return max(-30000, min(-100, val))

    # Deduplicated entries: key = (syl_ids_tuple, tones_packed, text) -> max score
    entries_map: dict[tuple[tuple[int, ...], int, str], int] = {}

    # 1. Single characters from BPMFBase.txt (all Big5 + any UTF-8 char that appears in phrase.occ)
    single_rank: dict[tuple[int, int], int] = defaultdict(int)
    with open(base_path, encoding="utf-8") as f:
        for line in f:
            parts = line.strip().split()
            if len(parts) < 5:
                continue
            ch, raw_syl, tier = parts[0], parts[1], parts[4]
            toneless, tone = parse_syllable_and_tone(raw_syl)
            if toneless not in syl_to_id:
                continue
            sid = syl_to_id[toneless]
            cnt = occ.get(ch, 0)
            is_big5 = (tier == "big5")
            if not is_big5 and cnt == 0:
                continue
            # Slight rank tie-breaker from BPMFBase canonical ordering for zero-count chars
            rank = single_rank[(sid, tone)]
            single_rank[(sid, tone)] = rank + 1
            if cnt == 0:
                eff_cnt = max(0.05, 1.5 / (rank + 1.0))
            else:
                eff_cnt = float(cnt)
            sc = freq_to_score(eff_cnt, is_single_big5=is_big5, char_len=1)
            k = ((sid,), pack_tones([tone]), ch)
            if k not in entries_map or sc > entries_map[k]:
                entries_map[k] = sc

    # 2. Multi-character phrases from BPMFMappings.txt
    with open(map_path, encoding="utf-8") as f:
        for line in f:
            parts = line.strip().split()
            if len(parts) < 2:
                continue
            phrase = parts[0]
            readings = parts[1:]
            if len(readings) > MAX_PHRASE_SYLLABLES:
                continue
            syl_ids = []
            tones = []
            ok = True
            for r in readings:
                toneless, tone = parse_syllable_and_tone(r)
                if toneless not in syl_to_id:
                    ok = False
                    break
                syl_ids.append(syl_to_id[toneless])
                tones.append(tone)
                # Also ensure this tone is marked valid for this syllable
                syl_tones[toneless] |= 1 << (tone - 1)
            if not ok:
                continue
            cnt = occ.get(phrase, 0)
            # Keep all phrases with cnt > 0, plus 2..4-char phrases from McBopomofo even if cnt == 0 (low prior)
            if cnt == 0 and len(readings) > 4:
                continue
            eff_cnt = float(cnt) if cnt > 0 else 0.4
            sc = freq_to_score(eff_cnt, is_single_big5=True, char_len=len(readings))
            k = (tuple(syl_ids), pack_tones(tones), phrase)
            if k not in entries_map or sc > entries_map[k]:
                entries_map[k] = sc

    # 3. Inject & boost modern Taiwan high-frequency terms
    for phrase, reading_str, syn_cnt in TAIWAN_MODERN_PHRASES:
        readings = reading_str.split()
        if len(readings) > MAX_PHRASE_SYLLABLES:
            continue
        syl_ids = []
        tones = []
        for r in readings:
            toneless, tone = parse_syllable_and_tone(r)
            assert toneless in syl_to_id, f"Unknown syllable {toneless} in {phrase}"
            syl_ids.append(syl_to_id[toneless])
            tones.append(tone)
            syl_tones[toneless] |= 1 << (tone - 1)
        sc = freq_to_score(float(syn_cnt), is_single_big5=True, char_len=len(readings))
        k = (tuple(syl_ids), pack_tones(tones), phrase)
        if k not in entries_map or sc > entries_map[k]:
            entries_map[k] = sc

    # Write Rust 412-syllable table now that tone masks include all valid phrase tones
    write_rust_syllable_table(rust_syllables_out, syllables, syl_tones)

    # Build in-memory Trie
    root = TrieNode()
    for (syl_ids, tones_packed, text), score in entries_map.items():
        node = root
        for sid in syl_ids:
            nxt = node.children.get(sid)
            if nxt is None:
                nxt = TrieNode()
                node.children[sid] = nxt
            node = nxt
        node.entries.append((text, tones_packed, score))

    # Flatten Trie in BFS order for strong cache locality during mmap walks
    nodes_list: list[TrieNode] = []
    node_ids: dict[int, int] = {}
    queue = [root]
    node_ids[id(root)] = 0
    nodes_list.append(root)
    q_idx = 0
    while q_idx < len(queue):
        cur = queue[q_idx]
        q_idx += 1
        for sid in sorted(cur.children.keys()):
            child = cur.children[sid]
            node_ids[id(child)] = len(nodes_list)
            nodes_list.append(child)
            queue.append(child)

    # Build root direct jump table (412 x u32, 0xFFFFFFFF = absent)
    root_table = [0xFFFFFFFF] * 412
    for sid, child in root.children.items():
        root_table[sid] = node_ids[id(child)]

    # Deduplicated UTF-8 string pool
    string_pool = bytearray()
    string_offsets: dict[str, tuple[int, int]] = {}

    def intern_str(s: str) -> tuple[int, int]:
        res = string_offsets.get(s)
        if res is not None:
            return res
        b = s.encode("utf-8")
        off = len(string_pool)
        string_pool.extend(b)
        res = (off, len(b))
        string_offsets[s] = res
        return res

    # Flatten edges, entries, and node records
    node_records = bytearray()   # each 12 bytes: children_off(u32), children_cnt(u16), entries_cnt(u16), entries_off(u32)
    edge_records = bytearray()   # each 8 bytes:  syllable_id(u16), pad(u16), target_node(u32)
    entry_records = bytearray()  # each 12 bytes: text_off(u32), tones_packed(u32), text_len(u16), score(i16)

    total_edges = 0
    total_entries = 0

    for node in nodes_list:
        c_off = total_edges
        sorted_children = sorted(node.children.items())
        c_cnt = len(sorted_children)
        for sid, child in sorted_children:
            edge_records.extend(struct.pack("<HHI", sid, 0, node_ids[id(child)]))
        total_edges += c_cnt

        e_off = total_entries
        # Sort entries by score descending (best phrases first!), then text for determinism
        node.entries.sort(key=lambda x: (-x[2], x[0]))
        # Cap ultra-long homophone buckets at 128 to keep lookup O(1) bounded
        kept = node.entries[:128]
        e_cnt = len(kept)
        for text, tones_packed, score in kept:
            t_off, t_len = intern_str(text)
            entry_records.extend(struct.pack("<IIHh", t_off, tones_packed, t_len, score))
        total_entries += e_cnt

        node_records.extend(struct.pack("<IHHI", c_off, c_cnt, e_cnt, e_off))

    # Header layout (64 bytes, 8-byte aligned sections):
    #   magic[8]
    #   version: u32
    #   syllable_count: u32 (412)
    #   root_table_off: u32
    #   nodes_off: u32, nodes_count: u32
    #   edges_off: u32, edges_count: u32
    #   entries_off: u32, entries_count: u32
    #   strings_off: u32, strings_len: u32
    #   reserved[12]
    header_size = 64
    root_table_bytes = struct.pack("<412I", *root_table)

    def align8(n: int) -> int:
        return (n + 7) & ~7

    off = header_size
    root_table_off = off
    off = align8(off + len(root_table_bytes))
    nodes_off = off
    off = align8(off + len(node_records))
    edges_off = off
    off = align8(off + len(edge_records))
    entries_off = off
    off = align8(off + len(entry_records))
    strings_off = off
    total_size = align8(off + len(string_pool))

    header = struct.pack(
        "<8s11I12x",
        MAGIC,
        VERSION,
        412,
        root_table_off,
        nodes_off,
        len(nodes_list),
        edges_off,
        total_edges,
        entries_off,
        total_entries,
        strings_off,
        len(string_pool),
    )
    assert len(header) == header_size

    out = bytearray(total_size)
    out[0:header_size] = header
    out[root_table_off : root_table_off + len(root_table_bytes)] = root_table_bytes
    out[nodes_off : nodes_off + len(node_records)] = node_records
    out[edges_off : edges_off + len(edge_records)] = edge_records
    out[entries_off : entries_off + len(entry_records)] = entry_records
    out[strings_off : strings_off + len(string_pool)] = string_pool

    os.makedirs(os.path.dirname(out_bin), exist_ok=True)
    with open(out_bin, "wb") as f:
        f.write(out)

    print(
        f"Compiled {out_bin}: {total_size:,} bytes ({total_size/1024/1024:.2f} MiB), "
        f"{len(nodes_list):,} nodes, {total_edges:,} edges, {total_entries:,} entries, "
        f"{len(string_pool):,} string bytes",
        file=sys.stderr,
    )


def main():
    parser = argparse.ArgumentParser(description="Build ZhuyinV2 static mmap binary lexicon")
    parser.add_argument("--source-dir", default=None, help="Path to local McBopomofo checkout or Source/Data")
    parser.add_argument("--cache-dir", default=os.path.join(os.path.dirname(__file__), ".cache"))
    parser.add_argument(
        "--out-bin",
        default=os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "assets", "zhuyin_v2_lexicon.bin"),
    )
    parser.add_argument(
        "--out-syllables-rs",
        default=os.path.join(
            os.path.dirname(__file__), "..", "rust_core", "zhuyin-core", "src", "syllables_data.rs"
        ),
    )
    args = parser.parse_args()
    data_dir = ensure_mcbopomofo(args.source_dir, args.cache_dir)
    compile_lexicon(data_dir, os.path.abspath(args.out_bin), os.path.abspath(args.out_syllables_rs))


if __name__ == "__main__":
    main()
