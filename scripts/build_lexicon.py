#!/usr/bin/env python3
"""
Reproducible Layer 4 static lexicon compiler (v2.5) for ZhuyinV2.

Downloads (or reads from --source-dir) MIT-licensed openvanilla/McBopomofo
data files (`BPMFMappings.txt`, `BPMFBase.txt`, `phrase.occ`), augments them with:
1. Core modern Taiwan high-frequency vocabulary.
2. Data-driven + curated heterophone (破音字) tiered discount protection.
3. Dual-tone (`ㄅㄨˊ` / `ㄅㄨˋ`) sandhi indexing for multi-char phrases containing 「不」.
4. Real-corpus word-pair bigrams from libchewing-data `dict/chewing_v4`
   (CC BY 4.0, libchewing Core Team; distributed as `bigram/chewing-v4.tsv`
   in the 0c-ime-data release `bigram-20261019`, SHA-256
   67fc25d67d002bb45421ba725d9f815df829adf521e1274f5248fa52916eecec),
   converted from P(next|prev) to capped-PMI milli-log10 bonuses, merged
   (max wins) with lexicon-derived collision pairs and curated Taiwan
   disambiguation pairs, compiled into the single zero-copy mmap binary
   (`zhuyin_v2_lexicon.bin`, version 2). By default the pinned release
   tarball is downloaded into the cache dir and the TSV SHA-256 verified
   (CI rebuilds the lexicon this way); pass `--bigram-tsv <path>` to use a
   local copy, or `--no-bigram` for derived+curated only.
"""

import argparse
import hashlib
import math
import os
import struct
import subprocess
import sys
from collections import defaultdict

MAGIC = b"ZYV2LEX\0"
VERSION = 2
MAX_PHRASE_SYLLABLES = 8
MAX_CORPUS_BIGRAMS = 220000
# Real-corpus (chewing_v4) bigram ingestion limits. Each shipped record is
# 12 bytes in the mmap table, so the total cap is also the size budget.
MAX_PER_PREV_REAL = 56
DEFAULT_MAX_TOTAL_BIGRAMS = 300000

INITIALS = "ㄅㄆㄇㄈㄉㄊㄋㄌㄍㄎㄏㄐㄑㄒㄓㄔㄕㄖㄗㄘㄙ"
MEDIALS = "ㄧㄨㄩ"
FINALS = "ㄚㄛㄜㄝㄞㄟㄠㄡㄢㄣㄤㄥㄦ"
ALL_SYMBOLS = INITIALS + MEDIALS + FINALS
assert len(ALL_SYMBOLS) == 37

SYM_TO_ID = {ch: i for i, ch in enumerate(ALL_SYMBOLS)}
TONE_CHARS = {"ˊ": 2, "ˇ": 3, "ˋ": 4, "˙": 5}

DAQIAN11_MAP = {
    "1": "ㄅㄉㄚ", "2": "ㄍㄐㄞ", "3": "ㄓㄗㄢㄦ",
    "4": "ㄆㄊㄛ", "5": "ㄎㄑㄟ", "6": "ㄔㄘㄣㄧ",
    "7": "ㄇㄋㄜ", "8": "ㄏㄒㄠㄡ", "9": "ㄕㄙㄤㄨ",
    "0": "ㄈㄌㄝ", "v": "ㄖㄥㄩ",
}
SYM_TO_D11 = {ch: k for k, v in DAQIAN11_MAP.items() for ch in v}

# Modern Taiwan high-frequency vocabulary supplement & boosts (MIT, clean-room).
TAIWAN_MODERN_PHRASES = [
    ("優化", "ㄧㄡ ㄏㄨㄚˋ", 14000),
    ("介面", "ㄐㄧㄝˋ ㄇㄧㄢˋ", 14000),
    ("觸控", "ㄔㄨˋ ㄎㄨㄥˋ", 11500),
    ("雲端", "ㄩㄣˊ ㄉㄨㄢ", 12000),
    ("備份", "ㄅㄟˋ ㄈㄣˋ", 12000),
    ("載具", "ㄗㄞˋ ㄐㄩˋ", 11500),
    ("載具", "ㄗㄞˇ ㄐㄩˋ", 11500),
    ("超商", "ㄔㄠ ㄕㄤ", 13500),
    ("順暢", "ㄕㄨㄣˋ ㄔㄤˋ", 13500),
    ("順暢度", "ㄕㄨㄣˋ ㄔㄤˋ ㄉㄨˋ", 13000),
    ("呢", "ㄋㄜ˙", 42000),
    ("截圖", "ㄐㄧㄝˊ ㄊㄨˊ", 11000),
    ("刷機", "ㄕㄨㄚ ㄐㄧ", 11000),
    ("演算法", "ㄧㄢˇ ㄙㄨㄢˋ ㄈㄚˇ", 12500),
    ("今天", "ㄐㄧㄣ ㄊㄧㄢ", 28000),
    ("明天", "ㄇㄧㄥˊ ㄊㄧㄢ", 24000),
    ("昨天", "ㄗㄨㄛˊ ㄊㄧㄢ", 18000),
    ("現在", "ㄒㄧㄢˋ ㄗㄞˋ", 28000),
    ("晚上", "ㄨㄢˇ ㄕㄤˋ", 20000),
    ("下午", "ㄒㄧㄚˋ ㄨˇ", 19000),
    ("早上", "ㄗㄠˇ ㄕㄤˋ", 19000),
    ("中午", "ㄓㄨㄥ ㄨˇ", 18000),
    ("一起", "ㄧ ㄑㄧˇ", 24000),
    ("一起", "ㄧˋ ㄑㄧˇ", 24000),
    ("台北", "ㄊㄞˊ ㄅㄟˇ", 26000),
    ("台北車站", "ㄊㄞˊ ㄅㄟˇ ㄔㄜ ㄓㄢˋ", 16000),
    ("車站", "ㄔㄜ ㄓㄢˋ", 14500),
    ("晚餐", "ㄨㄢˇ ㄘㄢ", 14500),
    ("吃晚餐", "ㄔ ㄨㄢˇ ㄘㄢ", 12500),
    ("午餐", "ㄨˇ ㄘㄢ", 12500),
    ("早餐", "ㄗㄠˇ ㄘㄢ", 13500),
    ("手機", "ㄕㄡˇ ㄐㄧ", 22000),
    ("鍵盤", "ㄐㄧㄢˋ ㄆㄢˊ", 14000),
    ("輸入法", "ㄕㄨ ㄖㄨˋ ㄈㄚˇ", 13500),
    ("九宮格", "ㄐㄧㄡˇ ㄍㄨㄥ ㄍㄜˊ", 12000),
    ("注音", "ㄓㄨˋ ㄧㄣ", 15000),
    ("延遲", "ㄧㄢˊ ㄔˊ", 11000),
    ("熱區", "ㄖㄜˋ ㄑㄩ", 8500),
    ("螢幕", "ㄧㄥˊ ㄇㄨˋ", 15500),
    ("鏡頭", "ㄐㄧㄥˋ ㄊㄡˊ", 11500),
    ("相機", "ㄒㄧㄤˋ ㄐㄧ", 12000),
    ("電池", "ㄉㄧㄢˋ ㄔˊ", 12000),
    ("充電", "ㄔㄨㄥ ㄉㄧㄢˋ", 11500),
    ("快充", "ㄎㄨㄞˋ ㄔㄨㄥ", 9500),
    ("藍牙", "ㄌㄢˊ ㄧㄚˊ", 9800),
    ("記憶體", "ㄐㄧˋ ㄧˋ ㄊㄧˇ", 11000),
    ("晶片", "ㄐㄧㄥ ㄆㄧㄢˋ", 11000),
    ("效能", "ㄒㄧㄠˋ ㄋㄥˊ", 12000),
    ("架構", "ㄐㄧㄚˋ ㄍㄡˋ", 11500),
    ("資料庫", "ㄗ ㄌㄧㄠˋ ㄎㄨˋ", 11000),
    ("伺服器", "ㄙˋ ㄈㄨˊ ㄑㄧˋ", 11000),
    ("程式碼", "ㄔㄥˊ ㄕˋ ㄇㄚˇ", 10500),
    ("專案", "ㄓㄨㄢ ㄢˋ", 11500),
    ("系統", "ㄒㄧˋ ㄊㄨㄥˇ", 16500),
    ("設定", "ㄕㄜˋ ㄉㄧㄥˋ", 15500),
    ("更新", "ㄍㄥ ㄒㄧㄣ", 14500),
    ("安裝", "ㄢ ㄓㄨㄤ", 12500),
    ("下載", "ㄒㄧㄚˋ ㄗㄞˇ", 13500),
    ("下載", "ㄒㄧㄚˋ ㄗㄞˋ", 13500),
    ("切換", "ㄑㄧㄝ ㄏㄨㄢˋ", 12500),
    ("訊息", "ㄒㄩㄣˋ ㄒㄧˊ", 15500),
    ("行動支付", "ㄒㄧㄥˊ ㄉㄨㄥˋ ㄓ ㄈㄨˋ", 9000),
    ("發票", "ㄈㄚ ㄆㄧㄠˋ", 12000),
    ("捷運", "ㄐㄧㄝˊ ㄩㄣˋ", 16500),
    # Modern daily-life vocabulary: phrase.occ (old corpus) badly undercounts
    # these (市場 5579, 水果 507, 搭捷運/買水果 absent), so everyday paths
    # lose to rare long phrases / homophones on unigram mass alone.
    ("市場", "ㄕˋ ㄔㄤˇ", 18000),
    ("菜市場", "ㄘㄞˋ ㄕˋ ㄔㄤˇ", 13500),
    ("夜市", "ㄧㄝˋ ㄕˋ", 14000),
    ("超市", "ㄔㄠ ㄕˋ", 13500),
    ("水果", "ㄕㄨㄟˇ ㄍㄨㄛˇ", 14000),
    ("搭捷運", "ㄉㄚ ㄐㄧㄝˊ ㄩㄣˋ", 12500),
    ("搭車", "ㄉㄚ ㄔㄜ", 11500),
    ("買菜", "ㄇㄞˇ ㄘㄞˋ", 11000),
    ("高鐵", "ㄍㄠ ㄊㄧㄝˇ", 15500),
    ("台鐵", "ㄊㄞˊ ㄊㄧㄝˇ", 11500),
    ("外送", "ㄨㄞˋ ㄙㄨㄥˋ", 11500),
    ("便當", "ㄅㄧㄢˋ ㄉㄤ", 12500),
    ("咖啡", "ㄎㄚ ㄈㄟ", 14500),
    ("珍奶", "ㄓㄣ ㄋㄞˇ", 9500),
    ("手搖飲", "ㄕㄡˇ ㄧㄠˊ ㄧㄣˇ", 8500),
    ("你好", "ㄋㄧˇ ㄏㄠˇ", 24000),
    ("早安", "ㄗㄠˇ ㄢ", 14500),
    ("午安", "ㄨˇ ㄢ", 10500),
    ("晚安", "ㄨㄢˇ ㄢ", 14500),
    ("謝謝", "ㄒㄧㄝˋ ㄒㄧㄝ˙", 22000),
    ("謝謝", "ㄒㄧㄝˋ ㄒㄧㄝˋ", 20000),
    ("對不起", "ㄉㄨㄟˋ ㄅㄨˋ ㄑㄧˇ", 18000),
    ("麻煩", "ㄇㄚˊ ㄈㄢˊ", 16000),
    ("可以", "ㄎㄜˇ ㄧˇ", 28000),
    ("應該", "ㄧㄥ ㄍㄞ", 24000),
    ("因為", "ㄧㄣ ㄨㄟˋ", 26000),
    ("已經", "ㄧˇ ㄐㄧㄥ", 28000),
    ("以前", "ㄧˇ ㄑㄧㄢˊ", 20000),
    ("以後", "ㄧˇ ㄏㄡˋ", 20000),
    ("決定", "ㄐㄩㄝˊ ㄉㄧㄥˋ", 18000),
    ("作業", "ㄗㄨㄛˋ ㄧㄝˋ", 16000),
    ("作品", "ㄗㄨㄛˋ ㄆㄧㄣˇ", 16000),
    ("創作", "ㄔㄨㄤˋ ㄗㄨㄛˋ", 14000),
    ("工作", "ㄍㄨㄥ ㄗㄨㄛˋ", 24000),
    ("休息", "ㄒㄧㄡ ㄒㄧˊ", 16000),
    ("下雨", "ㄒㄧㄚˋ ㄩˇ", 15000),
    ("回家", "ㄏㄨㄟˊ ㄐㄧㄚ", 19000),
    ("下班", "ㄒㄧㄚˋ ㄅㄢ", 16000),
    ("上班", "ㄕㄤˋ ㄅㄢ", 16000),
    ("記得", "ㄐㄧˋ ㄉㄜ˙", 17000),
    ("覺得", "ㄐㄩㄝˊ ㄉㄜ˙", 24000),
    ("不錯", "ㄅㄨˊ ㄘㄨㄛˋ", 18500),
    ("不要", "ㄅㄨˊ ㄧㄠˋ", 24500),
    ("不是", "ㄅㄨˊ ㄕˋ", 26500),
    ("不會", "ㄅㄨˊ ㄏㄨㄟˋ", 24500),
    ("不用", "ㄅㄨˊ ㄩㄥˋ", 18500),
    ("不過", "ㄅㄨˊ ㄍㄨㄛˋ", 20500),
    ("不對", "ㄅㄨˊ ㄉㄨㄟˋ", 15500),
    ("不能", "ㄅㄨˋ ㄋㄥˊ", 22500),
    ("沒有", "ㄇㄟˊ ㄧㄡˇ", 30000),
    ("沒關係", "ㄇㄟˊ ㄍㄨㄢ ㄒㄧ", 17500),
    ("沒問題", "ㄇㄟˊ ㄨㄣˋ ㄊㄧˊ", 17500),
    ("不知道", "ㄅㄨˋ ㄓ ㄉㄠˋ", 22000),
    ("怎麼辦", "ㄗㄣˇ ㄇㄜ˙ ㄅㄢˋ", 16000),
    ("不好意思", "ㄅㄨˋ ㄏㄠˇ ㄧˋ ㄙ˙", 18000),
    ("不好意思", "ㄅㄨˋ ㄏㄠˇ ㄧˋ ㄙ", 18000),
    ("什麼時候", "ㄕㄜˊ ㄇㄜ˙ ㄕˊ ㄏㄡˋ", 16500),
    ("慢慢", "ㄇㄢˋ ㄇㄢˋ", 14500),
    ("很快", "ㄏㄣˇ ㄎㄨㄞˋ", 16500),
    ("地方", "ㄉㄧˋ ㄈㄤ", 19000),
    ("哪裡", "ㄋㄚˇ ㄌㄧˇ", 19500),
    ("那個", "ㄋㄚˋ ㄍㄜ˙", 22000),
    ("這個", "ㄓㄜˋ ㄍㄜ˙", 26000),
    ("開會", "ㄎㄞ ㄏㄨㄟˋ", 14000),
    ("開機", "ㄎㄞ ㄐㄧ", 11500),
    ("重開機", "ㄔㄨㄥˊ ㄎㄞ ㄐㄧ", 9500),
    ("重新", "ㄔㄨㄥˊ ㄒㄧㄣ", 16000),
    ("測試", "ㄘㄜˋ ㄕˋ", 14500),
    ("部署", "ㄅㄨˋ ㄕㄨˇ", 9500),
    ("發布", "ㄈㄚ ㄅㄨˋ", 11000),
    ("深色", "ㄕㄣ ㄙㄜˋ", 9000),
    ("淺色", "ㄑㄧㄢˇ ㄙㄜˋ", 9000),
    ("主題", "ㄓㄨˇ ㄊㄧˊ", 11500),
    ("隱私", "ㄧㄣˇ ㄙ", 10500),
    ("離線", "ㄌㄧˊ ㄒㄧㄢˋ", 10000),
    ("語音", "ㄩˇ ㄧㄣ", 11000),
    ("通知", "ㄊㄨㄥ ㄓ", 12500),
    ("權限", "ㄑㄩㄢˊ ㄒㄧㄢˋ", 10500),
    ("資料", "ㄗ ㄌㄧㄠˋ", 18000),
    ("檔案", "ㄉㄤˇ ㄢˋ", 15000),
    ("連結", "ㄌㄧㄢˊ ㄐㄧㄝˊ", 12500),
    ("網頁", "ㄨㄤˇ ㄧㄝˋ", 11500),
    ("瀏覽器", "ㄌㄧㄡˊ ㄌㄢˇ ㄑㄧˋ", 9800),
    ("應用程式", "ㄧㄥˋ ㄩㄥˋ ㄔㄥˊ ㄕˋ", 9800),
    ("使用者", "ㄕˇ ㄩㄥˋ ㄓㄜˇ", 12500),
    ("體驗", "ㄊㄧˇ ㄧㄢˋ", 14000),
    ("手感", "ㄕㄡˇ ㄍㄢˇ", 9500),
    ("準確率", "ㄓㄨㄣˇ ㄑㄩㄝˋ ㄌㄩˋ", 9500),
    ("詞庫", "ㄘˊ ㄎㄨˋ", 10000),
    ("選字", "ㄒㄩㄢˇ ㄗˋ", 9800),
    ("候選", "ㄏㄡˋ ㄒㄩㄢˇ", 9800),
    ("單手", "ㄉㄢ ㄕㄡˇ", 9500),
    ("校正", "ㄐㄧㄠˋ ㄓㄥˋ", 9800),
    ("落點", "ㄌㄨㄛˋ ㄉㄧㄢˇ", 8500),
    ("台灣", "ㄊㄞˊ ㄨㄢ", 28000),
    ("臺灣", "ㄊㄞˊ ㄨㄢ", 23000),
    ("台中", "ㄊㄞˊ ㄓㄨㄥ", 18000),
    ("台南", "ㄊㄞˊ ㄋㄢˊ", 17000),
    ("高雄", "ㄍㄠ ㄒㄩㄥˊ", 18000),
    ("新竹", "ㄒㄧㄣ ㄓㄨˊ", 15000),
    ("桃園", "ㄊㄠˊ ㄩㄢˊ", 15000),
    ("新北", "ㄒㄧㄣ ㄅㄟˇ", 15000),
    ("小米", "ㄒㄧㄠˇ ㄇㄧˇ", 11500),
]

HETEROPHONE_TIERS = {
    "的": ({"ㄉㄜ˙"}, set()),
    "了": ({"ㄌㄜ˙"}, {"ㄌㄧㄠˇ"}),
    "得": ({"ㄉㄜ˙", "ㄉㄜˊ"}, {"ㄉㄟˇ"}),
    "地": ({"ㄉㄧˋ", "ㄉㄜ˙"}, set()),
    "和": ({"ㄏㄢˋ", "ㄏㄜˊ"}, {"ㄏㄨㄛˋ"}),
    "為": ({"ㄨㄟˋ", "ㄨㄟˊ"}, set()),
    "著": ({"ㄓㄜ˙"}, {"ㄓㄠˊ", "ㄓㄨㄛˊ"}),
    "都": ({"ㄉㄡ"}, {"ㄉㄨ"}),
    "還": ({"ㄏㄞˊ"}, {"ㄏㄨㄢˊ"}),
    "會": ({"ㄏㄨㄟˋ"}, set()),
    "沒": ({"ㄇㄟˊ"}, set()),
    "給": ({"ㄍㄟˇ"}, {"ㄐㄧˇ"}),
    "長": ({"ㄔㄤˊ", "ㄓㄤˇ"}, set()),
    "重": ({"ㄓㄨㄥˋ", "ㄔㄨㄥˊ"}, set()),
    "行": ({"ㄒㄧㄥˊ", "ㄏㄤˊ"}, set()),
    "樂": ({"ㄌㄜˋ", "ㄩㄝˋ"}, set()),
    "好": ({"ㄏㄠˇ"}, {"ㄏㄠˋ"}),
    "看": ({"ㄎㄢˋ"}, {"ㄎㄢ"}),
    "過": ({"ㄍㄨㄛˋ", "ㄍㄨㄛ˙"}, set()),
    "只": ({"ㄓˇ"}, {"ㄓ"}),
    "便": ({"ㄅㄧㄢˋ"}, {"ㄆㄧㄢˊ"}),
    "分": ({"ㄈㄣ", "ㄈㄣˋ"}, set()),
    "少": ({"ㄕㄠˇ"}, {"ㄕㄠˋ"}),
    "當": ({"ㄉㄤ", "ㄉㄤˋ"}, set()),
    "教": ({"ㄐㄧㄠ", "ㄐㄧㄠˋ"}, set()),
    "中": ({"ㄓㄨㄥ"}, {"ㄓㄨㄥˋ"}),
    "要": ({"ㄧㄠˋ"}, {"ㄧㄠ"}),
    "間": ({"ㄐㄧㄢ"}, {"ㄐㄧㄢˋ"}),
    "數": ({"ㄕㄨˋ", "ㄕㄨˇ"}, set()),
    "覺": ({"ㄐㄩㄝˊ"}, {"ㄐㄧㄠˋ"}),
    "處": ({"ㄔㄨˋ", "ㄔㄨˇ"}, set()),
    "相": ({"ㄒㄧㄤ", "ㄒㄧㄤˋ"}, set()),
    "應": ({"ㄧㄥ", "ㄧㄥˋ"}, set()),
    "正": ({"ㄓㄥˋ"}, {"ㄓㄥ"}),
    "差": ({"ㄔㄚ"}, {"ㄔㄞ"}),
    "調": ({"ㄉㄧㄠˋ", "ㄊㄧㄠˊ"}, set()),
    "傳": ({"ㄔㄨㄢˊ"}, {"ㄓㄨㄢˋ"}),
    "落": ({"ㄌㄨㄛˋ"}, {"ㄌㄚˋ"}),
    "校": ({"ㄒㄧㄠˋ", "ㄐㄧㄠˋ"}, set()),
    "率": ({"ㄌㄩˋ"}, {"ㄕㄨㄞˋ"}),
    "度": ({"ㄉㄨˋ"}, {"ㄉㄨㄛˋ"}),
    "降": ({"ㄐㄧㄤˋ"}, {"ㄒㄧㄤˊ"}),
    "那": ({"ㄋㄚˋ"}, {"ㄋㄟˋ"}),
    "哪": ({"ㄋㄚˇ"}, {"ㄋㄜ˙"}),
    "什": ({"ㄕㄜˊ", "ㄕㄣˊ"}, set()),
    "發": ({"ㄈㄚ"}, {"ㄈㄚˋ"}),
    "載": ({"ㄗㄞˋ", "ㄗㄞˇ"}, set()),
}


def build_curated_taiwan_bigrams() -> dict[tuple[str, str], int]:
    """High-priority curated Taiwan homophone collision bigrams."""
    pairs: dict[tuple[str, str], int] = {}

    def add(prev: str, nxt: str, bonus: int):
        k = (prev, nxt)
        if k not in pairs or bonus > pairs[k]:
            pairs[k] = bonus

    def add_many(prevs: list[str], nxts: list[str], bonus: int):
        for p in prevs:
            for n in nxts:
                add(p, n, bonus)

    # 1. 再 vs 在 (ㄗㄞˋ)
    add_many(
        ["再"],
        [
            "說", "來", "見", "看", "試", "等", "去", "吃", "想", "問", "買", "找",
            "確認", "討論", "一次", "一下", "聯絡", "通知", "提醒", "麻煩", "決定",
            "考慮", "檢查", "測試", "更新", "調整", "優化", "補", "加", "換", "改",
            "傳", "寄", "打", "聊", "約", "出發", "回來", "回去",
        ],
        1950,
    )
    add_many(
        [
            "先", "晚點", "明天", "下次", "改天", "之後", "後來", "等等", "有空",
            "回家", "下班", "吃完", "睡醒", "整理", "確認", "不要", "別", "不能",
            "不想", "不會", "還沒", "不用",
        ],
        ["再"],
        1750,
    )
    add_many(
        ["在"],
        [
            "家", "公司", "學校", "台灣", "臺灣", "台北", "台中", "台南", "高雄",
            "新竹", "桃園", "新北", "這裡", "這邊", "那裡", "那邊", "哪裡", "哪邊",
            "外面", "裡面", "上面", "下面", "中間", "旁邊", "前面", "後面", "路上",
            "車上", "手機", "電腦", "網路", "雲端", "超商", "車站", "捷運", "高鐵",
            "工作", "上班", "開會", "吃飯", "睡覺", "休息", "忙", "聊", "跑", "寫",
            "線上", "現場", "等我", "等你", "找", "用",
        ],
        1950,
    )
    add_many(
        ["我", "你", "他", "她", "我們", "你們", "他們", "大家", "人", "住", "放", "留", "停", "坐", "站", "存"],
        ["在"],
        1550,
    )
    add_many(["再"], ["家", "台灣", "台北", "公司", "學校", "哪裡", "這裡", "超商", "車站"], -1250)
    add_many(["在"], ["說", "一次", "見", "聯絡"], -950)

    # 2. 得 vs 的 vs 地 (ㄉㄜ˙)
    add_many(
        ["跑", "走", "說", "講", "寫", "做", "打", "吃", "玩", "睡", "長", "變", "用", "開", "滑", "切", "買", "花", "穿", "唱", "跳", "過", "飛", "聽", "看", "想", "找", "拿"],
        ["得"],
        1950,
    )
    add_many(
        ["得"],
        [
            "很", "很快", "很好", "很多", "好", "快", "慢", "多", "少", "對", "錯",
            "準", "清楚", "不錯", "太", "非常", "超級", "真", "一樣", "出來", "起來",
            "下去", "過去", "回來", "到", "住", "開", "動", "完", "掉", "順", "順暢",
            "自然", "開心", "漂亮", "舒服", "棒", "讚", "穩", "輕鬆",
        ],
        2150,
    )
    add_many(
        [
            "慢慢", "輕輕", "靜靜", "好好", "認真", "仔細", "快速", "順利", "安靜",
            "穩定", "自動", "直接", "不斷", "持續", "逐漸", "明顯", "完全", "徹底",
            "小心", "清楚", "準確", "自然", "穩穩", "輕鬆",
        ],
        ["地"],
        2250,
    )
    add_many(
        ["地"],
        ["走", "說", "看", "寫", "做", "跑", "等", "聽", "想", "工作", "完成", "處理", "更新", "切換", "滑動", "輸入"],
        1750,
    )
    add_many(
        [
            "我", "你", "他", "她", "它", "我們", "你們", "他們", "大家", "台灣", "台北",
            "今天", "昨天", "明天", "現在", "手機", "系統", "鍵盤", "介面", "詞庫",
            "架構", "版本", "效能", "手感", "功能", "設定", "主題", "資料", "檔案",
            "訊息", "問題", "時候", "地方", "東西", "感覺", "想法", "結果", "方式",
            "方法", "原因", "時間", "速度", "順暢度", "這個", "那個", "自己", "別人",
        ],
        ["的"],
        1650,
    )
    add_many(
        ["的"],
        [
            "時候", "地方", "東西", "問題", "方法", "方式", "人", "事", "話", "家",
            "車", "手機", "電腦", "鍵盤", "介面", "系統", "功能", "設定", "資料",
            "感覺", "意思", "樣子", "顏色", "大小", "高度", "位置", "速度", "延遲",
            "體驗", "手感", "詞庫", "候選", "準確率", "順暢度", "版本", "更新", "咖啡",
        ],
        1800,
    )
    add_many(["跑", "走", "寫", "講", "長", "變"], ["的"], -750)
    add_many(["慢慢", "輕輕", "靜靜", "認真", "仔細"], ["的"], -750)

    # 3. 做 vs 作 (ㄗㄨㄛˋ)
    add_many(
        ["做"],
        [
            "事", "人", "飯", "菜", "夢", "功課", "檢查", "測試", "決定", "準備",
            "調整", "優化", "備份", "設計", "記錄", "紀錄", "筆記", "實驗", "研究",
            "比較", "確認", "什麼", "不到", "得到", "完", "好", "對", "錯", "起來",
            "下去", "出來", "過", "到", "生意", "運動", "朋友", "修改", "更新",
        ],
        2150,
    )
    add_many(["要", "想", "去", "來", "會", "能", "可以", "幫", "怎麼", "這樣", "一起", "重", "試"], ["做"], 1450)
    add_many(
        ["作"],
        ["業", "品", "者", "家", "文", "曲", "詞", "畫", "風", "為", "用", "戰", "息", "弊", "廢", "證", "罷", "主"],
        2150,
    )
    add_many(["寫", "交", "改", "看", "查", "做"], ["作業"], 1850)
    add_many(["寫", "看", "新", "好", "這", "代表", "個人"], ["作品"], 1750)
    add_many(["做"], ["業", "品", "者", "家", "文"], -1150)
    add_many(["作"], ["決定", "測試", "優化", "備份", "檢查", "準備", "什麼", "飯", "菜"], -1150)

    # 4. 已 vs 以 (ㄧˇ)
    add_many(["已"], ["經", "故", "久", "滿", "知", "有", "成", "完", "定", "過", "然", "婚", "讀"], 1950)
    add_many(["已經"], ["完成", "好了", "開始", "結束", "到了", "出門", "回家", "更新", "備份", "處理", "收到", "吃飽"], 1750)
    add_many(["以"], ["前", "後", "上", "下", "內", "外", "來", "為", "及", "免", "便", "致", "往", "防", "此"], 1950)
    add_many(["以前"], ["見過", "去過", "用過", "買過", "住過", "說過", "做過", "常常", "就", "都", "也", "很"], 1650)
    add_many(["以後"], ["再說", "再來", "都會", "可以", "應該", "記得", "不要"], 1650)

    # 5. 那 vs 哪 (ㄋㄚˋ / ㄋㄚˇ)
    add_many(["那"], ["個", "些", "邊", "裡", "麼", "樣", "天", "時候", "家", "種", "台", "支", "張", "件", "位", "次", "就"], 1750)
    add_many(["那個"], ["地方", "時候", "東西", "人", "版本", "設定", "介面", "功能", "問題", "超商", "車站"], 1650)
    add_many(["哪"], ["裡", "邊", "個", "些", "種", "天", "時候", "一家", "一位", "一台", "一支", "怕", "有", "會"], 1850)
    add_many(["去", "在", "到", "從", "住", "跑去", "走到"], ["哪裡", "哪邊"], 1950)

    # 6. 應 vs 因 (ㄧㄥ / ㄧㄣ)
    add_many(["應該"], ["可以", "不會", "沒有", "沒問題", "會", "是", "要", "很快", "已經", "不錯", "還好", "夠", "來得及"], 1850)
    add_many(["因為"], ["下雨", "今天", "明天", "現在", "時間", "工作", "系統", "手機", "網路", "塞車", "太忙", "有事", "這樣"], 1850)

    # 7. High-frequency Taiwan sentence transitions
    daily_flows = [
        ("今天", "晚上", 1450),
        ("晚上", "一起", 1450),
        ("一起", "去", 1450),
        ("去", "台北", 1350),
        ("台北", "車站", 1650),
        ("車站", "吃", 1350),
        ("吃", "晚餐", 1650),
        ("但", "順暢度", 1550),
        ("順暢度", "呢", 1850),
        ("明天", "下午", 1450),
        ("下午", "一起", 1350),
        ("去", "超商", 1550),
        ("超商", "買", 1450),
        ("買", "咖啡", 1650),
        ("超商", "載具", 1550),
        ("刷", "載具", 1750),
        ("發票", "載具", 1750),
        ("手機", "螢幕", 1550),
        ("螢幕", "截圖", 1650),
        ("截圖", "備份", 1450),
        ("備份", "到", 1450),
        ("到", "雲端", 1750),
        ("雲端", "備份", 1650),
        ("介面", "優化", 1650),
        ("效能", "優化", 1650),
        ("優化", "後", 1550),
        ("觸控", "很", 1450),
        ("很", "順暢", 1750),
        ("觸控", "順暢", 1550),
        ("觸控", "延遲", 1650),
        ("下班", "去", 1350),
        ("搭", "捷運", 1750),
        ("轉", "高鐵", 1750),
        ("高鐵", "回家", 1650),
        ("刷機", "前", 1650),
        ("記得", "先", 1550),
        ("先", "備份", 1650),
        ("備份", "資料", 1750),
        ("系統", "更新", 1650),
        ("重新", "開機", 1750),
        ("演算法", "優化", 1650),
        ("九宮格", "注音", 1750),
        ("注音", "輸入法", 1750),
    ]
    for p, n, b in daily_flows:
        add(p, n, b)

    # 8. Modern daily motion / verb-object transitions. Real-corpus bonuses
    # for these are weak or missing after the global cap (去->市場 and
    # 下午->搭 absent, 想->去 only 507), so 我想去市場 lost to the rare
    # 4-char name 香取慎吾 and 我下午搭捷運 to 下午大捷運 on unigram mass.
    # Curated values stay on the existing scale (<=2250); no rare-word
    # demotion is applied anywhere.
    add_many(["我", "你", "他", "她", "我們", "你們", "他們"], ["想"], 1750)
    add_many(["想"], ["去"], 2250)
    add_many(["想"], ["買", "吃", "喝", "看", "睡", "回家"], 1950)
    add_many(["去"], ["市場", "菜市場"], 2250)
    add_many(["去"], ["買"], 2150)
    add_many(["去"], ["超市", "夜市", "超商", "車站", "學校", "公司", "醫院"], 1950)
    add_many(["下午"], ["搭"], 2250)
    add_many(["早上", "中午", "晚上", "今天", "明天", "現在"], ["搭"], 1750)
    add_many(["搭"], ["捷運"], 2150)
    add_many(["搭"], ["車", "高鐵", "台鐵", "公車", "計程車"], 1950)
    add_many(["買"], ["水果", "菜"], 2150)
    add_many(["買"], ["東西", "便當", "早餐", "晚餐", "咖啡"], 1850)

    return pairs


def build_curated_bos_eos_priors() -> dict[tuple[str, str], int]:
    """Curated Taiwan sentence-start (BOS '^') and sentence-end (EOS '$') priors.

    Stored inside the same v2 sorted (hash, bonus) table with zero format breakage:
    - BOS resolves homophones at sentence start (e.g. 在/再, 那/哪, 我/喔, 的/得/地).
    - EOS gently lifts natural Taiwan sentence-final particles during final reranking.
    """
    priors: dict[tuple[str, str], int] = {}

    bos_boosts = [
        ("我", 240), ("你", 220), ("他", 200), ("她", 200),
        ("我們", 260), ("你們", 240), ("他們", 240),
        ("這", 200), ("這個", 260), ("這樣", 240), ("那", 220), ("那個", 260), ("哪裡", 240),
        ("今天", 280), ("明天", 280), ("昨天", 260), ("現在", 280), ("剛剛", 260), ("剛才", 260),
        ("其實", 280), ("如果", 280), ("因為", 280), ("所以", 280), ("但是", 280), ("不過", 260),
        ("還是", 240), ("然後", 260), ("而且", 260), ("雖然", 280), ("可是", 260), ("只是", 240),
        ("請問", 320), ("不好意思", 320), ("對不起", 300), ("謝謝", 300), ("麻煩", 260),
        ("記得", 260), ("應該", 260), ("可能", 240), ("感覺", 240), ("好像", 240), ("大家", 260),
        ("最近", 260), ("早上", 240), ("中午", 240), ("下午", 240), ("晚上", 240),
        ("不要", 260), ("不能", 240), ("不會", 240), ("沒有", 260), ("已經", 260), ("可以", 240),
        ("怎麼", 260), ("為什麼", 280), ("什麼", 240),
    ]
    for w, b in bos_boosts:
        priors[("^", w)] = b

    # Sentence-initial penalties for pure grammatical particles that shouldn't beat content words
    bos_penalties = [
        ("的", -320), ("得", -320), ("地", -260), ("了", -300),
        ("嗎", -340), ("呢", -320), ("吧", -300), ("啦", -280),
        ("喔", -220), ("哦", -220), ("嘛", -300), ("而已", -300),
    ]
    for w, b in bos_penalties:
        priors[("^", w)] = b

    eos_boosts = [
        ("了", 260), ("嗎", 320), ("呢", 320), ("吧", 280), ("啊", 260),
        ("啦", 260), ("喔", 260), ("哦", 240), ("耶", 240), ("囉", 260),
        ("嘛", 240), ("而已", 280), ("就好", 260), ("可以", 200), ("不行", 220),
        ("對吧", 260), ("是吧", 260), ("沒錯", 240), ("謝謝", 220),
    ]
    for w, b in eos_boosts:
        priors[(w, "$")] = b

    return priors


def build_curated_skip_bigrams() -> dict[tuple[str, str], int]:
    """Curated Taiwan skip-bigram (prev2 -> next, skipping 1 word) frames.

    Hashed with separator 0x1e (distinct from normal bigram 0x1f) so 3-word
    disambiguation frames coexist cleanly inside the same v2 mmap table.
    """
    skips: dict[tuple[str, str], int] = {}

    def add_many(p2s: list[str], nxts: list[str], bonus: int):
        for p2 in p2s:
            for n in nxts:
                skips[(p2, n)] = bonus

    add_many(["不", "沒", "沒有", "已經", "快", "快要", "太", "真的", "都"], ["了"], 360)
    add_many(["有", "會", "能", "可以", "要", "是", "知道", "記得", "喜歡", "覺得"], ["嗎"], 400)
    add_many(["怎麼", "為什麼", "那", "但", "但是", "可是", "不過", "還"], ["呢"], 380)
    add_many(["先", "等", "晚點", "之後", "改天", "明天", "下次", "不要", "別"], ["再"], 440)
    add_many(["還", "都", "一直", "剛", "剛剛", "現在", "正", "目前"], ["在"], 400)
    add_many(["要", "想", "幫", "去", "來", "一起", "準備"], ["做"], 320)
    add_many(["寫", "交", "改", "看"], ["作業"], 380)
    add_many(["比", "甚至"], ["更"], 360)
    add_many(["越"], ["越"], 420)
    add_many(["只要", "如果", "要是", "一", "本來", "原本"], ["就"], 360)
    add_many(["雖然", "儘管"], ["但", "但是", "可是", "不過"], 400)
    add_many(["因為"], ["所以"], 420)
    add_many(["不是"], ["就是", "而是"], 400)
    add_many(["不但", "不僅", "不只"], ["而且", "還", "也"], 380)
    add_many(["還是", "應該", "大概", "可能", "好"], ["吧"], 320)

    return skips


def fnv1a_64(data: bytes) -> int:
    h = 0xCBF29CE484222325
    for b in data:
        h ^= b
        h = (h * 0x100000001B3) & 0xFFFFFFFFFFFFFFFF
    return h


def hash_bigram(prev_word: str, next_word: str) -> int:
    key = (prev_word + "\x1f" + next_word).encode("utf-8")
    return fnv1a_64(key)


def hash_skip_bigram(prev2_word: str, next_word: str) -> int:
    key = (prev2_word + "\x1e" + next_word).encode("utf-8")
    return fnv1a_64(key)


def parse_syllable_and_tone(raw: str):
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
    syl_tones = defaultdict(int)
    with open(base_path, encoding="utf-8") as f:
        for line in f:
            parts = line.strip().split()
            if len(parts) < 5:
                continue
            toneless, tone = parse_syllable_and_tone(parts[1])
            if not toneless:
                continue
            if len(toneless) == 1 and toneless in "ㄅㄆㄇㄈㄉㄊㄋㄌㄍㄎㄏㄐㄑㄒ":
                continue
            if parts[4] == "big5" or toneless in ("ㄓㄟ", "ㄙㄟ"):
                syl_tones[toneless] |= 1 << (tone - 1)

    syl_tones["ㄓㄟ"] |= 1 << 3
    syl_tones["ㄙㄟ"] |= 1 << 0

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
        self.entries: list[tuple[str, int, int]] = []


def pack_tones(tones: list[int]) -> int:
    packed = 0
    for i, t in enumerate(tones):
        packed |= (t & 0x7) << (3 * i)
    return packed


def format_reading_with_tone(toneless: str, tone: int) -> str:
    if tone == 2:
        return toneless + "ˊ"
    if tone == 3:
        return toneless + "ˇ"
    if tone == 4:
        return toneless + "ˋ"
    if tone == 5:
        return toneless + "˙"
    return toneless


def expand_bu_sandhi_variants(phrase: str, syl_ids: list[int], tones: list[int], bu_sid: int) -> list[list[int]]:
    if len(phrase) < 2 or len(phrase) != len(syl_ids):
        return [tones]
    bu_positions = [
        i for i, (ch, sid, t) in enumerate(zip(phrase, syl_ids, tones))
        if ch == "不" and sid == bu_sid and t in (2, 4)
    ]
    if not bu_positions:
        return [tones]
    bu_positions = bu_positions[:2]
    variants = [list(tones)]
    for pos in bu_positions:
        extra = []
        for v in variants:
            alt = list(v)
            alt[pos] = 4 if v[pos] == 2 else 2
            extra.append(alt)
        variants.extend(extra)
    return variants


def to_d11_code(toneless_list: list[str]) -> str:
    return "".join(SYM_TO_D11.get(ch, "") for s in toneless_list for ch in s)


def load_real_corpus_bigrams(tsv_path, vocab, word_freq, total_freq):
    """chewing_v4 P(next|prev) -> capped-PMI milli-log10 bonus.

    Keeps only pairs whose words both exist in the shipped lexicon.
    PMI uses natural log capped to [0, 4] (same recipe as Zhuyin v1
    scripts/build_bigram.py), converted to milli-log10 for this decoder.
    Returns {(prev, next): (bonus, priority)}.
    """
    cand = defaultdict(list)
    kept_lines = 0
    with open(tsv_path, encoding="utf-8") as fh:
        for line in fh:
            if line.startswith("#"):
                continue
            parts = line.rstrip("\n").split("\t")
            if len(parts) != 3:
                continue
            prev, nxt, prob_s = parts
            if prev not in vocab or nxt not in vocab:
                continue
            try:
                prob = float(prob_s)
            except ValueError:
                continue
            if prob < 1e-5:
                continue
            p_next = max(word_freq.get(nxt, 1), 1) / total_freq
            pmi_ln = math.log(prob / p_next)
            score_ln = min(4.0, max(0.0, pmi_ln))
            if score_ln < 0.3:
                continue
            bonus = int(round(score_ln / math.log(10.0) * 1000.0))
            cand[prev].append((nxt, bonus, score_ln, prob))
            kept_lines += 1
    out = {}
    for prev, lst in cand.items():
        lst.sort(key=lambda x: -(x[2] * math.log1p(x[3] * 1e6)))
        for nxt, bonus, score_ln, prob in lst[:MAX_PER_PREV_REAL]:
            # Global-cap priority must reflect expected use, not just PMI:
            # score-only ranking floods the cap with rare-next collocations
            # of frequent prev words and drops common pairs (想->去, 你->們).
            # Rank by estimated joint count, weighted by PMI strength.
            joint = word_freq.get(prev, 1) * prob
            priority = math.log1p(joint) * (0.5 + score_ln / 2.0)
            out[(prev, nxt)] = (bonus, priority)
    print(
        f"real-corpus bigrams: {kept_lines:,} in-vocab lines -> {len(out):,} pairs "
        f"(per-prev cap {MAX_PER_PREV_REAL})",
        file=sys.stderr,
    )
    return out


BIGRAM_TARBALL_URL = (
    "https://github.com/0c-biggo/0c-ime-data/releases/download/"
    "bigram-20261019/0c-ime-bigram-20261019.tar.xz"
)
BIGRAM_TSV_SHA256 = "67fc25d67d002bb45421ba725d9f815df829adf521e1274f5248fa52916eecec"
BIGRAM_TSV_MEMBER = "0c-ime-bigram-20261019/bigram/chewing-v4.tsv"


def ensure_bigram_tsv(cache_dir: str) -> str:
    """Download (once, cached) and SHA-256-verify chewing-v4.tsv."""
    import tarfile
    import urllib.request

    os.makedirs(cache_dir, exist_ok=True)
    tsv_path = os.path.join(cache_dir, "chewing-v4.tsv")

    def sha256_of(path: str) -> str:
        h = hashlib.sha256()
        with open(path, "rb") as fh:
            for chunk in iter(lambda: fh.read(1 << 20), b""):
                h.update(chunk)
        return h.hexdigest()

    if os.path.isfile(tsv_path) and sha256_of(tsv_path) == BIGRAM_TSV_SHA256:
        return tsv_path
    tar_path = os.path.join(cache_dir, "0c-ime-bigram-20261019.tar.xz")
    print(f"Downloading {BIGRAM_TARBALL_URL} ...", file=sys.stderr)
    urllib.request.urlretrieve(BIGRAM_TARBALL_URL, tar_path)
    with tarfile.open(tar_path, "r:xz") as tar:
        member = tar.extractfile(BIGRAM_TSV_MEMBER)
        if member is None:
            raise FileNotFoundError(f"{BIGRAM_TSV_MEMBER} not in tarball")
        with open(tsv_path, "wb") as out:
            while True:
                chunk = member.read(1 << 20)
                if not chunk:
                    break
                out.write(chunk)
    digest = sha256_of(tsv_path)
    if digest != BIGRAM_TSV_SHA256:
        raise ValueError(f"chewing-v4.tsv SHA-256 mismatch: {digest}")
    return tsv_path


def compile_lexicon(data_dir: str, out_bin: str, rust_syllables_out: str,
                    bigram_tsv: str | None = None,
                    max_total_bigrams: int = DEFAULT_MAX_TOTAL_BIGRAMS):
    base_path = os.path.join(data_dir, "BPMFBase.txt")
    map_path = os.path.join(data_dir, "BPMFMappings.txt")
    occ_path = os.path.join(data_dir, "phrase.occ")

    syllables, syl_tones = build_canonical_syllables(base_path)
    syl_to_id = {s: i for i, s in enumerate(syllables)}
    bu_sid = syl_to_id["ㄅㄨ"]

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

    # Track unigram collision buckets (both exact toneless reading and Daqian11 fuzzy code)
    # so we can prune redundant bigrams where `next_word` already wins uncontested on Unigram alone.
    word_d11: dict[str, str] = {}
    word_tl: dict[str, str] = {}
    d11_top2: dict[str, list[tuple[int, str]]] = defaultdict(list)
    tl_top2: dict[str, list[tuple[int, str]]] = defaultdict(list)

    def register_unigram_bucket(word: str, tl_key: str, d11_key: str, count: int):
        word_d11.setdefault(word, d11_key)
        word_tl.setdefault(word, tl_key)
        for tbl, k in ((d11_top2, d11_key), (tl_top2, tl_key)):
            arr = tbl[k]
            # Keep top 2 distinct words per reading/fuzzy code
            found = False
            for idx, (c_old, w_old) in enumerate(arr):
                if w_old == word:
                    if count > c_old:
                        arr[idx] = (count, word)
                    found = True
                    break
            if not found:
                arr.append((count, word))
            arr.sort(key=lambda x: -x[0])
            if len(arr) > 2:
                del arr[2:]

    char_reading_weight: dict[str, dict[str, float]] = defaultdict(lambda: defaultdict(float))
    corpus_phrases: list[tuple[str, list[str], int]] = []

    with open(map_path, encoding="utf-8") as f:
        for line in f:
            parts = line.strip().split()
            if len(parts) < 2:
                continue
            phrase = parts[0]
            readings = parts[1:]
            if len(phrase) != len(readings):
                continue
            c = occ.get(phrase, 0)
            w = float(max(c, 1))
            tl_list = []
            ok = True
            for ch, r in zip(phrase, readings):
                toneless, tone = parse_syllable_and_tone(r)
                if not toneless or toneless not in syl_to_id:
                    ok = False
                    break
                norm_r = format_reading_with_tone(toneless, tone)
                char_reading_weight[ch][norm_r] += w
                tl_list.append(toneless)
            if ok:
                tl_key = " ".join(tl_list)
                d11_key = to_d11_code(tl_list)
                register_unigram_bucket(phrase, tl_key, d11_key, c)
                corpus_phrases.append((phrase, tl_list, c))

    def heterophone_discount(ch: str, norm_reading: str) -> int:
        if ch in HETEROPHONE_TIERS:
            primary, secondary = HETEROPHONE_TIERS[ch]
            if norm_reading in primary:
                return 0
            if norm_reading in secondary:
                return -600
            return -1750
        dist = char_reading_weight.get(ch)
        if not dist or len(dist) <= 1:
            return 0
        total_w = sum(dist.values())
        if total_w <= 0.0:
            return 0
        share = dist.get(norm_reading, 0.0) / total_w
        if share >= 0.35:
            return 0
        if share >= 0.08:
            return -450
        if share >= 0.01:
            return -1050
        return -1550

    def freq_to_score(count: float, is_single_big5: bool = True, char_len: int = 1) -> int:
        prob = (count + 0.5) / (total_occ + 50000.0)
        val = int(round(math.log10(prob) * 1000.0))
        if not is_single_big5 and char_len == 1:
            val -= 1800
        return max(-30000, min(-100, val))

    entries_map: dict[tuple[tuple[int, ...], int, str], int] = {}

    def insert_entry(syl_ids_t: tuple[int, ...], tones_packed: int, text: str, score: int):
        sc = max(-30000, min(-100, score))
        k = (syl_ids_t, tones_packed, text)
        if k not in entries_map or sc > entries_map[k]:
            entries_map[k] = sc

    # 1. Single characters from BPMFBase.txt with heterophone tiered discount protection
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
            if is_big5:
                register_unigram_bucket(ch, toneless, to_d11_code([toneless]), cnt)
            rank = single_rank[(sid, tone)]
            single_rank[(sid, tone)] = rank + 1
            eff_cnt = float(cnt) if cnt > 0 else max(0.05, 1.5 / (rank + 1.0))
            norm_r = format_reading_with_tone(toneless, tone)
            sc = freq_to_score(eff_cnt, is_single_big5=is_big5, char_len=1) + heterophone_discount(ch, norm_r)
            insert_entry((sid,), pack_tones([tone]), ch, sc)

    # 2. Multi-character phrases from BPMFMappings.txt + 「不」 dual-tone sandhi indexing
    bu_dual_added = 0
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
                syl_tones[toneless] |= 1 << (tone - 1)
            if not ok:
                continue
            cnt = occ.get(phrase, 0)
            if cnt == 0 and len(readings) > 4:
                continue
            eff_cnt = float(cnt) if cnt > 0 else 0.4
            sc = freq_to_score(eff_cnt, is_single_big5=True, char_len=len(readings))
            syl_tuple = tuple(syl_ids)
            tone_variants = expand_bu_sandhi_variants(phrase, syl_ids, tones, bu_sid)
            for idx_v, tv in enumerate(tone_variants):
                if idx_v > 0:
                    bu_dual_added += 1
                insert_entry(syl_tuple, pack_tones(tv), phrase, sc - (40 if idx_v > 0 else 0))

    # 3. Inject & boost modern Taiwan high-frequency terms
    for phrase, reading_str, syn_cnt in TAIWAN_MODERN_PHRASES:
        readings = reading_str.split()
        if len(readings) > MAX_PHRASE_SYLLABLES:
            continue
        syl_ids = []
        tones = []
        tl_list = []
        for r in readings:
            toneless, tone = parse_syllable_and_tone(r)
            assert toneless in syl_to_id, f"Unknown syllable {toneless} in {phrase}"
            syl_ids.append(syl_to_id[toneless])
            tones.append(tone)
            tl_list.append(toneless)
            syl_tones[toneless] |= 1 << (tone - 1)
        register_unigram_bucket(phrase, " ".join(tl_list), to_d11_code(tl_list), syn_cnt)
        sc = freq_to_score(float(syn_cnt), is_single_big5=True, char_len=len(readings))
        syl_tuple = tuple(syl_ids)
        for idx_v, tv in enumerate(expand_bu_sandhi_variants(phrase, syl_ids, tones, bu_sid)):
            insert_entry(syl_tuple, pack_tones(tv), phrase, sc - (30 if idx_v > 0 else 0))

    write_rust_syllable_table(rust_syllables_out, syllables, syl_tones)

    # 4. Large-scale homophone-collision-filtered Taiwan Bigram extraction
    # Extract phrase & character transitions from McBopomofo's 149k Traditional Chinese phrases
    # weighted by real Taiwan corpus counts, keeping ONLY pairs where `next_word` genuinely faces
    # homophone or nine-grid collision competition (pruning uncontested Unigram-dominant pairs).
    raw_bg_counts: dict[tuple[str, str], float] = defaultdict(float)
    prev_totals: dict[str, float] = defaultdict(float)
    next_totals: dict[str, float] = defaultdict(float)

    for phrase, _tl_list, cnt in corpus_phrases:
        L = len(phrase)
        w = float(cnt) if cnt > 0 else 0.75
        if 2 <= L <= 6:
            for split in range(1, L):
                if split <= 3 and (L - split) <= 3:
                    p_str = phrase[:split]
                    n_str = phrase[split:]
                    raw_bg_counts[(p_str, n_str)] += w
                    prev_totals[p_str] += w
                    next_totals[n_str] += w
        if L >= 3:
            sub_w = w * 0.7
            for i in range(L - 1):
                p_str = phrase[i]
                n_str = phrase[i + 1]
                raw_bg_counts[(p_str, n_str)] += sub_w
                prev_totals[p_str] += sub_w
                next_totals[n_str] += sub_w

    def is_unigram_uncontested(word: str) -> bool:
        """True if `word` already dominates its exact reading AND Daqian11 key by >= 10x margin."""
        d11_k = word_d11.get(word)
        tl_k = word_tl.get(word)
        if not d11_k or not tl_k:
            return False
        for tbl, k in ((d11_top2, d11_k), (tl_top2, tl_k)):
            top2 = tbl.get(k)
            if not top2 or top2[0][1] != word:
                return False
            if len(top2) >= 2 and top2[0][0] < top2[1][0] * 10:
                return False
        return True

    total_bg_mass = max(sum(raw_bg_counts.values()), 1.0)
    scored_corpus_bigrams: list[tuple[float, str, str, int]] = []
    pruned_redundant = 0

    for (p_str, n_str), c_pn in raw_bg_counts.items():
        if is_unigram_uncontested(n_str):
            pruned_redundant += 1
            continue
        p_tot = prev_totals.get(p_str, 1.0)
        n_tot = next_totals.get(n_str, 1.0)
        # Positive PMI + conditional probability signal, scaled conservatively into milli-log10 (180..1150)
        # so corpus bigrams reinforce true collocations without overpowering high-freq modern phrases.
        p_cond = c_pn / (p_tot + 4.0)
        pmi = math.log10((c_pn * total_bg_mass) / ((p_tot + 4.0) * (n_tot + 4.0)) + 1e-6)
        if pmi <= 0.15:
            continue
        bonus = int(round(min(1150.0, max(160.0, pmi * 230.0 + math.log10(c_pn + 1.0) * 140.0 + p_cond * 180.0))))
        # Same joint-count priority scale as real-corpus pairs (see
        # load_real_corpus_bigrams) so the merged cap compares fairly.
        priority = math.log1p(c_pn) * (0.5 + bonus / 1000.0)
        scored_corpus_bigrams.append((priority, p_str, n_str, bonus))

    scored_corpus_bigrams.sort(key=lambda x: -x[0])
    kept_corpus = scored_corpus_bigrams[:MAX_CORPUS_BIGRAMS]

    # Merge derived collision bigrams with real-corpus chewing_v4 bigrams
    # (max bonus wins), cap the total by priority, then let curated Taiwan
    # disambiguation bigrams, BOS/EOS priors, and skip-bigrams override.
    merged: dict[tuple[str, str], tuple[int, float]] = {}
    for priority, p_str, n_str, bonus in kept_corpus:
        merged[(p_str, n_str)] = (bonus, priority)
    if bigram_tsv:
        vocab = {text for (_syl, _tones, text) in entries_map}
        word_freq = dict(occ)
        for phrase, _reading, syn_cnt in TAIWAN_MODERN_PHRASES:
            if syn_cnt > word_freq.get(phrase, 0):
                word_freq[phrase] = syn_cnt
        real = load_real_corpus_bigrams(bigram_tsv, vocab, word_freq, total_occ)
        for pair, (bonus, priority) in real.items():
            old = merged.get(pair)
            if old is None or bonus > old[0]:
                merged[pair] = (bonus, max(priority, old[1] if old else 0.0))
    curated = build_curated_taiwan_bigrams()
    bos_eos = build_curated_bos_eos_priors()
    skip_bigrams = build_curated_skip_bigrams()
    if len(merged) > max_total_bigrams:
        ranked = sorted(merged.items(), key=lambda kv: -kv[1][1])
        merged = dict(ranked[:max_total_bigrams])
    bigram_by_hash: dict[int, int] = {}
    for (p_str, n_str), (bonus, _priority) in merged.items():
        bigram_by_hash[hash_bigram(p_str, n_str)] = bonus
    for (p_str, n_str), bonus in curated.items():
        bigram_by_hash[hash_bigram(p_str, n_str)] = bonus
    for (p_str, n_str), bonus in bos_eos.items():
        bigram_by_hash[hash_bigram(p_str, n_str)] = bonus
    for (p2_str, n_str), bonus in skip_bigrams.items():
        bigram_by_hash[hash_skip_bigram(p2_str, n_str)] = bonus
    print(
        f"bigrams merged: {len(merged):,} derived+real (cap {max_total_bigrams:,}) "
        f"+ {len(curated):,} curated + {len(bos_eos):,} BOS/EOS + {len(skip_bigrams):,} skip-bigrams",
        file=sys.stderr,
    )

    sorted_bigrams = sorted(bigram_by_hash.items(), key=lambda x: x[0])
    bigram_records = bytearray()
    for h, bonus in sorted_bigrams:
        bigram_records.extend(struct.pack("<Qi", h, bonus))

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

    # Flatten Trie in BFS order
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

    root_table = [0xFFFFFFFF] * 412
    for sid, child in root.children.items():
        root_table[sid] = node_ids[id(child)]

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

    node_records = bytearray()
    edge_records = bytearray()
    entry_records = bytearray()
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
        node.entries.sort(key=lambda x: (-x[2], x[0]))
        kept = node.entries[:128]
        e_cnt = len(kept)
        for text, tones_packed, score in kept:
            t_off, t_len = intern_str(text)
            entry_records.extend(struct.pack("<IIHh", t_off, tones_packed, t_len, score))
        total_entries += e_cnt

        node_records.extend(struct.pack("<IHHI", c_off, c_cnt, e_cnt, e_off))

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
    off = align8(off + len(string_pool))
    bigrams_off = off
    total_size = align8(off + len(bigram_records))

    header = struct.pack(
        "<8s14I",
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
        bigrams_off,
        len(sorted_bigrams),
        0,
    )
    assert len(header) == header_size

    out = bytearray(total_size)
    out[0:header_size] = header
    out[root_table_off : root_table_off + len(root_table_bytes)] = root_table_bytes
    out[nodes_off : nodes_off + len(node_records)] = node_records
    out[edges_off : edges_off + len(edge_records)] = edge_records
    out[entries_off : entries_off + len(entry_records)] = entry_records
    out[strings_off : strings_off + len(string_pool)] = string_pool
    out[bigrams_off : bigrams_off + len(bigram_records)] = bigram_records

    os.makedirs(os.path.dirname(out_bin), exist_ok=True)
    with open(out_bin, "wb") as f:
        f.write(out)

    print(
        f"Compiled v{VERSION} {out_bin}: {total_size:,} bytes ({total_size/1024/1024:.2f} MiB), "
        f"{len(nodes_list):,} nodes, {total_edges:,} edges, {total_entries:,} entries "
        f"(+{bu_dual_added:,} 不 dual-tone), {len(sorted_bigrams):,} collision bigrams "
        f"(pruned {pruned_redundant:,} unigram-uncontested), {len(string_pool):,} string bytes",
        file=sys.stderr,
    )


def main():
    parser = argparse.ArgumentParser(description="Build ZhuyinV2 static mmap binary lexicon (v2.5)")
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
    parser.add_argument(
        "--bigram-tsv",
        default=None,
        help="Path to chewing-v4.tsv (libchewing-data dict/chewing_v4, CC BY 4.0; "
        "0c-ime-data release bigram-20261019, SHA-256 "
        "67fc25d67d002bb45421ba725d9f815df829adf521e1274f5248fa52916eecec). "
        "Without it, only derived+curated bigrams are compiled.",
    )
    parser.add_argument("--max-total-bigrams", type=int, default=DEFAULT_MAX_TOTAL_BIGRAMS)
    parser.add_argument(
        "--no-bigram",
        action="store_true",
        help="Skip real-corpus bigrams (derived+curated only, offline).",
    )
    args = parser.parse_args()
    data_dir = ensure_mcbopomofo(args.source_dir, args.cache_dir)
    compile_lexicon(
        data_dir,
        os.path.abspath(args.out_bin),
        os.path.abspath(args.out_syllables_rs),
        bigram_tsv=(
            None
            if args.no_bigram
            else os.path.abspath(args.bigram_tsv)
            if args.bigram_tsv
            else ensure_bigram_tsv(args.cache_dir)
        ),
        max_total_bigrams=args.max_total_bigrams,
    )


if __name__ == "__main__":
    main()
