#!/usr/bin/env python3
"""
Reproducible Layer 4 static lexicon compiler (v2) for ZhuyinV2.

Downloads (or reads from --source-dir) MIT-licensed openvanilla/McBopomofo
data files (`BPMFMappings.txt`, `BPMFBase.txt`, `phrase.occ`), augments them with:
1. Core modern Taiwan high-frequency vocabulary.
2. Data-driven + curated heterophone (破音字) tiered discount protection.
3. Dual-tone (`ㄅㄨˊ` / `ㄅㄨˋ`) sandhi indexing for multi-char phrases containing 「不」.
4. Curated Taiwan homophone collision Bigram table (再/在, 得/的/地, 做/作, 已/以, 那/哪, 應/因, etc.)
   compiled directly into the same zero-copy mmap binary (`zhuyin_v2_lexicon.bin`, version 2).
"""

import argparse
import math
import os
import struct
import subprocess
import sys
from collections import defaultdict

MAGIC = b"ZYV2LEX\0"
VERSION = 2
MAX_PHRASE_SYLLABLES = 8

INITIALS = "ㄅㄆㄇㄈㄉㄊㄋㄌㄍㄎㄏㄐㄑㄒㄓㄔㄕㄖㄗㄘㄙ"
MEDIALS = "ㄧㄨㄩ"
FINALS = "ㄚㄛㄜㄝㄞㄟㄠㄡㄢㄣㄤㄥㄦ"
ALL_SYMBOLS = INITIALS + MEDIALS + FINALS
assert len(ALL_SYMBOLS) == 37

SYM_TO_ID = {ch: i for i, ch in enumerate(ALL_SYMBOLS)}
TONE_CHARS = {"ˊ": 2, "ˇ": 3, "ˋ": 4, "˙": 5}

# Modern Taiwan high-frequency vocabulary supplement & boosts (MIT, clean-room).
TAIWAN_MODERN_PHRASES = [
    # Core requested modern Taiwan terms
    ("優化", "ㄧㄡ ㄏㄨㄚˋ", 11000),
    ("介面", "ㄐㄧㄝˋ ㄇㄧㄢˋ", 12000),
    ("觸控", "ㄔㄨˋ ㄎㄨㄥˋ", 9500),
    ("雲端", "ㄩㄣˊ ㄉㄨㄢ", 10500),
    ("備份", "ㄅㄟˋ ㄈㄣˋ", 10000),
    ("載具", "ㄗㄞˋ ㄐㄩˋ", 9800),
    ("載具", "ㄗㄞˇ ㄐㄩˋ", 9800),
    ("超商", "ㄔㄠ ㄕㄤ", 12000),
    ("順暢", "ㄕㄨㄣˋ ㄔㄤˋ", 11500),
    ("順暢度", "ㄕㄨㄣˋ ㄔㄤˋ ㄉㄨˋ", 11000),
    ("呢", "ㄋㄜ˙", 42000),
    ("截圖", "ㄐㄧㄝˊ ㄊㄨˊ", 9600),
    ("刷機", "ㄕㄨㄚ ㄐㄧ", 9200),
    ("演算法", "ㄧㄢˇ ㄙㄨㄢˋ ㄈㄚˇ", 10500),
    # Daily Taiwan conversation & mobile/tech vocabulary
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
    ("台北車站", "ㄊㄞˊ ㄅㄟˇ ㄔㄜ ㄓㄢˋ", 15000),
    ("車站", "ㄔㄜ ㄓㄢˋ", 14000),
    ("晚餐", "ㄨㄢˇ ㄘㄢ", 14000),
    ("吃晚餐", "ㄔ ㄨㄢˇ ㄘㄢ", 12000),
    ("午餐", "ㄨˇ ㄘㄢ", 12000),
    ("早餐", "ㄗㄠˇ ㄘㄢ", 13000),
    ("手機", "ㄕㄡˇ ㄐㄧ", 22000),
    ("鍵盤", "ㄐㄧㄢˋ ㄆㄢˊ", 13000),
    ("輸入法", "ㄕㄨ ㄖㄨˋ ㄈㄚˇ", 12000),
    ("九宮格", "ㄐㄧㄡˇ ㄍㄨㄥ ㄍㄜˊ", 10500),
    ("注音", "ㄓㄨˋ ㄧㄣ", 14000),
    ("延遲", "ㄧㄢˊ ㄔˊ", 10000),
    ("熱區", "ㄖㄜˋ ㄑㄩ", 7500),
    ("螢幕", "ㄧㄥˊ ㄇㄨˋ", 14500),
    ("鏡頭", "ㄐㄧㄥˋ ㄊㄡˊ", 11000),
    ("相機", "ㄒㄧㄤˋ ㄐㄧ", 11500),
    ("電池", "ㄉㄧㄢˋ ㄔˊ", 11500),
    ("充電", "ㄔㄨㄥ ㄉㄧㄢˋ", 11000),
    ("快充", "ㄎㄨㄞˋ ㄔㄨㄥ", 8500),
    ("藍牙", "ㄌㄢˊ ㄧㄚˊ", 9000),
    ("記憶體", "ㄐㄧˋ ㄧˋ ㄊㄧˇ", 10000),
    ("晶片", "ㄐㄧㄥ ㄆㄧㄢˋ", 10000),
    ("效能", "ㄒㄧㄠˋ ㄋㄥˊ", 11000),
    ("架構", "ㄐㄧㄚˋ ㄍㄡˋ", 10500),
    ("資料庫", "ㄗ ㄌㄧㄠˋ ㄎㄨˋ", 10000),
    ("伺服器", "ㄙˋ ㄈㄨˊ ㄑㄧˋ", 10000),
    ("程式碼", "ㄔㄥˊ ㄕˋ ㄇㄚˇ", 9500),
    ("專案", "ㄓㄨㄢ ㄢˋ", 11000),
    ("系統", "ㄒㄧˋ ㄊㄨㄥˇ", 16000),
    ("設定", "ㄕㄜˋ ㄉㄧㄥˋ", 15000),
    ("更新", "ㄍㄥ ㄒㄧㄣ", 14000),
    ("安裝", "ㄢ ㄓㄨㄤ", 12000),
    ("下載", "ㄒㄧㄚˋ ㄗㄞˇ", 13000),
    ("下載", "ㄒㄧㄚˋ ㄗㄞˋ", 13000),
    ("切換", "ㄑㄧㄝ ㄏㄨㄢˋ", 11500),
    ("訊息", "ㄒㄩㄣˋ ㄒㄧˊ", 15000),
    ("行動支付", "ㄒㄧㄥˊ ㄉㄨㄥˋ ㄓ ㄈㄨˋ", 8000),
    ("發票", "ㄈㄚ ㄆㄧㄠˋ", 11000),
    ("捷運", "ㄐㄧㄝˊ ㄩㄣˋ", 16000),
    ("高鐵", "ㄍㄠ ㄊㄧㄝˇ", 15000),
    ("台鐵", "ㄊㄞˊ ㄊㄧㄝˇ", 11000),
    ("外送", "ㄨㄞˋ ㄙㄨㄥˋ", 10500),
    ("便當", "ㄅㄧㄢˋ ㄉㄤ", 12000),
    ("咖啡", "ㄎㄚ ㄈㄟ", 14000),
    ("珍奶", "ㄓㄣ ㄋㄞˇ", 8500),
    ("手搖飲", "ㄕㄡˇ ㄧㄠˊ ㄧㄣˇ", 7500),
    ("早安", "ㄗㄠˇ ㄢ", 14000),
    ("午安", "ㄨˇ ㄢ", 10000),
    ("晚安", "ㄨㄢˇ ㄢ", 14000),
    ("謝謝", "ㄒㄧㄝˋ ㄒㄧㄝ˙", 22000),
    ("謝謝", "ㄒㄧㄝˋ ㄒㄧㄝˋ", 20000),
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
    ("不錯", "ㄅㄨˊ ㄘㄨㄛˋ", 18000),
    ("不要", "ㄅㄨˊ ㄧㄠˋ", 24000),
    ("不是", "ㄅㄨˊ ㄕˋ", 26000),
    ("不會", "ㄅㄨˊ ㄏㄨㄟˋ", 24000),
    ("不用", "ㄅㄨˊ ㄩㄥˋ", 18000),
    ("不過", "ㄅㄨˊ ㄍㄨㄛˋ", 20000),
    ("不對", "ㄅㄨˊ ㄉㄨㄟˋ", 15000),
    ("不能", "ㄅㄨˋ ㄋㄥˊ", 22000),
    ("沒有", "ㄇㄟˊ ㄧㄡˇ", 30000),
    ("沒關係", "ㄇㄟˊ ㄍㄨㄢ ㄒㄧ", 16000),
    ("沒問題", "ㄇㄟˊ ㄨㄣˋ ㄊㄧˊ", 16000),
    ("不知道", "ㄅㄨˋ ㄓ ㄉㄠˋ", 20000),
    ("怎麼辦", "ㄗㄣˇ ㄇㄜ˙ ㄅㄢˋ", 15000),
    ("不好意思", "ㄅㄨˋ ㄏㄠˇ ㄧˋ ㄙ˙", 16000),
    ("不好意思", "ㄅㄨˋ ㄏㄠˇ ㄧˋ ㄙ", 16000),
    ("什麼時候", "ㄕㄜˊ ㄇㄜ˙ ㄕˊ ㄏㄡˋ", 16000),
    ("慢慢", "ㄇㄢˋ ㄇㄢˋ", 14000),
    ("很快", "ㄏㄣˇ ㄎㄨㄞˋ", 16000),
    ("地方", "ㄉㄧˋ ㄈㄤ", 19000),
    ("哪裡", "ㄋㄚˇ ㄌㄧˇ", 19000),
    ("那個", "ㄋㄚˋ ㄍㄜ˙", 22000),
    ("這個", "ㄓㄜˋ ㄍㄜ˙", 26000),
    ("開會", "ㄎㄞ ㄏㄨㄟˋ", 14000),
    ("開機", "ㄎㄞ ㄐㄧ", 11000),
    ("重開機", "ㄔㄨㄥˊ ㄎㄞ ㄐㄧ", 9000),
    ("重新", "ㄔㄨㄥˊ ㄒㄧㄣ", 16000),
    ("測試", "ㄘㄜˋ ㄕˋ", 14000),
    ("部署", "ㄅㄨˋ ㄕㄨˇ", 9000),
    ("發布", "ㄈㄚ ㄅㄨˋ", 10500),
    ("深色", "ㄕㄣ ㄙㄜˋ", 8500),
    ("淺色", "ㄑㄧㄢˇ ㄙㄜˋ", 8500),
    ("主題", "ㄓㄨˇ ㄊㄧˊ", 11500),
    ("隱私", "ㄧㄣˇ ㄙ", 10500),
    ("離線", "ㄌㄧˊ ㄒㄧㄢˋ", 9500),
    ("語音", "ㄩˇ ㄧㄣ", 11000),
    ("通知", "ㄊㄨㄥ ㄓ", 12500),
    ("權限", "ㄑㄩㄢˊ ㄒㄧㄢˋ", 10000),
    ("資料", "ㄗ ㄌㄧㄠˋ", 18000),
    ("檔案", "ㄉㄤˇ ㄢˋ", 15000),
    ("連結", "ㄌㄧㄢˊ ㄐㄧㄝˊ", 12500),
    ("網頁", "ㄨㄤˇ ㄧㄝˋ", 11500),
    ("瀏覽器", "ㄌㄧㄡˊ ㄌㄢˇ ㄑㄧˋ", 9500),
    ("應用程式", "ㄧㄥˋ ㄩㄥˋ ㄔㄥˊ ㄕˋ", 9500),
    ("使用者", "ㄕˇ ㄩㄥˋ ㄓㄜˇ", 12000),
    ("體驗", "ㄊㄧˇ ㄧㄢˋ", 13500),
    ("手感", "ㄕㄡˇ ㄍㄢˇ", 9000),
    ("準確率", "ㄓㄨㄣˇ ㄑㄩㄝˋ ㄌㄩˋ", 9000),
    ("詞庫", "ㄘˊ ㄎㄨˋ", 9500),
    ("選字", "ㄒㄩㄢˇ ㄗˋ", 9000),
    ("候選", "ㄏㄡˋ ㄒㄩㄢˇ", 9500),
    ("單手", "ㄉㄢ ㄕㄡˇ", 9000),
    ("校正", "ㄐㄧㄠˋ ㄓㄥˋ", 9500),
    ("落點", "ㄌㄨㄛˋ ㄉㄧㄢˇ", 8000),
    ("台灣", "ㄊㄞˊ ㄨㄢ", 28000),
    ("臺灣", "ㄊㄞˊ ㄨㄢ", 23000),
    ("台中", "ㄊㄞˊ ㄓㄨㄥ", 18000),
    ("台南", "ㄊㄞˊ ㄋㄢˊ", 17000),
    ("高雄", "ㄍㄠ ㄒㄩㄥˊ", 18000),
    ("新竹", "ㄒㄧㄣ ㄓㄨˊ", 15000),
    ("桃園", "ㄊㄠˊ ㄩㄢˊ", 15000),
    ("新北", "ㄒㄧㄣ ㄅㄟˇ", 15000),
    ("小米", "ㄒㄧㄠˇ ㄇㄧˇ", 11000),
]

# Curated primary/secondary readings for common heterophones (破音字分級折價保護).
# Primary readings receive 0 discount; secondary receive -600; unlisted rare readings receive -1750.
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

# Curated Taiwan homophone collision Bigrams (prev_word, next_word, milli-log10 bonus).
# Strictly limited to effective disambiguation & core daily Taiwan collocations (zero redundant noise).
def build_taiwan_collision_bigrams() -> list[tuple[str, str, int]]:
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
        1900,
    )
    add_many(
        [
            "先", "晚點", "明天", "下次", "改天", "之後", "後來", "等等", "有空",
            "回家", "下班", "吃完", "睡醒", "整理", "確認", "不要", "別", "不能",
            "不想", "不會", "還沒", "不用",
        ],
        ["再"],
        1700,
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
        1900,
    )
    add_many(
        ["我", "你", "他", "她", "我們", "你們", "他們", "大家", "人", "住", "放", "留", "停", "坐", "站", "存"],
        ["在"],
        1500,
    )
    # Disfavor inverted homophone collisions explicitly
    add_many(["再"], ["家", "台灣", "台北", "公司", "學校", "哪裡", "這裡", "超商", "車站"], -1200)
    add_many(["在"], ["說", "一次", "見", "聯絡"], -900)

    # 2. 得 vs 的 vs 地 (ㄉㄜ˙)
    add_many(
        ["跑", "走", "說", "講", "寫", "做", "打", "吃", "玩", "睡", "長", "變", "用", "開", "滑", "切", "買", "花", "穿", "唱", "跳", "過", "飛", "聽", "看", "想", "找", "拿"],
        ["得"],
        1900,
    )
    add_many(
        ["得"],
        [
            "很", "很快", "很好", "很多", "好", "快", "慢", "多", "少", "對", "錯",
            "準", "清楚", "不錯", "太", "非常", "超級", "真", "一樣", "出來", "起來",
            "下去", "過去", "回來", "到", "住", "開", "動", "完", "掉", "順", "順暢",
            "自然", "開心", "漂亮", "舒服", "棒", "讚", "穩", "輕鬆",
        ],
        2100,
    )
    add_many(
        [
            "慢慢", "輕輕", "靜靜", "好好", "認真", "仔細", "快速", "順利", "安靜",
            "穩定", "自動", "直接", "不斷", "持續", "逐漸", "明顯", "完全", "徹底",
            "小心", "清楚", "準確", "自然", "穩穩", "輕鬆",
        ],
        ["地"],
        2200,
    )
    add_many(
        ["地"],
        ["走", "說", "看", "寫", "做", "跑", "等", "聽", "想", "工作", "完成", "處理", "更新", "切換", "滑動", "輸入"],
        1700,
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
        1600,
    )
    add_many(
        ["的"],
        [
            "時候", "地方", "東西", "問題", "方法", "方式", "人", "事", "話", "家",
            "車", "手機", "電腦", "鍵盤", "介面", "系統", "功能", "設定", "資料",
            "感覺", "意思", "樣子", "顏色", "大小", "高度", "位置", "速度", "延遲",
            "體驗", "手感", "詞庫", "候選", "準確率", "順暢度", "版本", "更新", "咖啡",
        ],
        1750,
    )
    add_many(["跑", "走", "寫", "講", "長", "變"], ["的"], -700)
    add_many(["慢慢", "輕輕", "靜靜", "認真", "仔細"], ["的"], -700)

    # 3. 做 vs 作 (ㄗㄨㄛˋ)
    add_many(
        ["做"],
        [
            "事", "人", "飯", "菜", "夢", "功課", "檢查", "測試", "決定", "準備",
            "調整", "優化", "備份", "設計", "記錄", "紀錄", "筆記", "實驗", "研究",
            "比較", "確認", "什麼", "不到", "得到", "完", "好", "對", "錯", "起來",
            "下去", "出來", "過", "到", "生意", "運動", "朋友", "修改", "更新",
        ],
        2100,
    )
    add_many(["要", "想", "去", "來", "會", "能", "可以", "幫", "怎麼", "這樣", "一起", "重", "試"], ["做"], 1400)
    add_many(
        ["作"],
        ["業", "品", "者", "家", "文", "曲", "詞", "畫", "風", "為", "用", "戰", "息", "弊", "廢", "證", "罷", "主"],
        2100,
    )
    add_many(["寫", "交", "改", "看", "查", "做"], ["作業"], 1800)
    add_many(["寫", "看", "新", "好", "這", "代表", "個人"], ["作品"], 1700)
    add_many(["做"], ["業", "品", "者", "家", "文"], -1100)
    add_many(["作"], ["決定", "測試", "優化", "備份", "檢查", "準備", "什麼", "飯", "菜"], -1100)

    # 4. 已 vs 以 (ㄧˇ)
    add_many(["已"], ["經", "故", "久", "滿", "知", "有", "成", "完", "定", "過", "然", "婚", "讀"], 1900)
    add_many(["已經"], ["完成", "好了", "開始", "結束", "到了", "出門", "回家", "更新", "備份", "處理", "收到", "吃飽"], 1700)
    add_many(["以"], ["前", "後", "上", "下", "內", "外", "來", "為", "及", "免", "便", "致", "往", "防", "此"], 1900)
    add_many(["以前"], ["見過", "去過", "用過", "買過", "住過", "說過", "做過", "常常", "就", "都", "也", "很"], 1600)
    add_many(["以後"], ["再說", "再來", "都會", "可以", "應該", "記得", "不要"], 1600)

    # 5. 那 vs 哪 (ㄋㄚˋ / ㄋㄚˇ)
    add_many(["那"], ["個", "些", "邊", "裡", "麼", "樣", "天", "時候", "家", "種", "台", "支", "張", "件", "位", "次", "就"], 1700)
    add_many(["那個"], ["地方", "時候", "東西", "人", "版本", "設定", "介面", "功能", "問題", "超商", "車站"], 1600)
    add_many(["哪"], ["裡", "邊", "個", "些", "種", "天", "時候", "一家", "一位", "一台", "一支", "怕", "有", "會"], 1800)
    add_many(["去", "在", "到", "從", "住", "跑去", "走到"], ["哪裡", "哪邊"], 1900)

    # 6. 應 vs 因 (ㄧㄥ / ㄧㄣ)
    add_many(["應該"], ["可以", "不會", "沒有", "沒問題", "會", "是", "要", "很快", "已經", "不錯", "還好", "夠", "來得及"], 1800)
    add_many(["因為"], ["下雨", "今天", "明天", "現在", "時間", "工作", "系統", "手機", "網路", "塞車", "太忙", "有事", "這樣"], 1800)

    # 7. High-frequency Taiwan sentence transitions
    daily_flows = [
        ("今天", "晚上", 1400),
        ("晚上", "一起", 1400),
        ("一起", "去", 1400),
        ("去", "台北", 1300),
        ("台北", "車站", 1600),
        ("車站", "吃", 1300),
        ("吃", "晚餐", 1600),
        ("但", "順暢度", 1500),
        ("順暢度", "呢", 1800),
        ("明天", "下午", 1400),
        ("下午", "一起", 1300),
        ("去", "超商", 1500),
        ("超商", "買", 1400),
        ("買", "咖啡", 1600),
        ("超商", "載具", 1500),
        ("刷", "載具", 1700),
        ("發票", "載具", 1700),
        ("手機", "螢幕", 1500),
        ("螢幕", "截圖", 1600),
        ("截圖", "備份", 1400),
        ("備份", "到", 1400),
        ("到", "雲端", 1700),
        ("雲端", "備份", 1600),
        ("介面", "優化", 1600),
        ("效能", "優化", 1600),
        ("優化", "後", 1500),
        ("觸控", "很", 1400),
        ("很", "順暢", 1700),
        ("觸控", "順暢", 1500),
        ("觸控", "延遲", 1600),
        ("下班", "去", 1300),
        ("搭", "捷運", 1700),
        ("轉", "高鐵", 1700),
        ("高鐵", "回家", 1600),
        ("刷機", "前", 1600),
        ("記得", "先", 1500),
        ("先", "備份", 1600),
        ("備份", "資料", 1700),
        ("系統", "更新", 1600),
        ("重新", "開機", 1700),
        ("演算法", "優化", 1600),
        ("九宮格", "注音", 1700),
        ("注音", "輸入法", 1700),
    ]
    for p, n, b in daily_flows:
        add(p, n, b)

    return [(p, n, b) for (p, n), b in pairs.items()]


def fnv1a_64(data: bytes) -> int:
    h = 0xCBF29CE484222325
    for b in data:
        h ^= b
        h = (h * 0x100000001B3) & 0xFFFFFFFFFFFFFFFF
    return h


def hash_bigram(prev_word: str, next_word: str) -> int:
    key = (prev_word + "\x1f" + next_word).encode("utf-8")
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
        self.entries: list[tuple[str, int, int]] = []  # (text, tones_packed, score_i16)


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
    """
    For multi-character phrases containing 「不」 with tone 2 (ㄅㄨˊ) or tone 4 (ㄅㄨˋ),
    produce dual-tone variants (both tone 2 and tone 4) so Taiwan users typing either
    canonical tone 4 or sandhi tone 2 match cleanly.
    """
    if len(phrase) < 2 or len(phrase) != len(syl_ids):
        return [tones]
    bu_positions = [
        i for i, (ch, sid, t) in enumerate(zip(phrase, syl_ids, tones))
        if ch == "不" and sid == bu_sid and t in (2, 4)
    ]
    if not bu_positions:
        return [tones]
    # Limit combinatorial expansion to at most 2 「不」 occurrences per phrase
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


def compile_lexicon(data_dir: str, out_bin: str, rust_syllables_out: str):
    base_path = os.path.join(data_dir, "BPMFBase.txt")
    map_path = os.path.join(data_dir, "BPMFMappings.txt")
    occ_path = os.path.join(data_dir, "phrase.occ")

    syllables, syl_tones = build_canonical_syllables(base_path)
    syl_to_id = {s: i for i, s in enumerate(syllables)}
    bu_sid = syl_to_id["ㄅㄨ"]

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

    # First pass over BPMFMappings.txt: collect corpus-backed reading distribution per character
    # for automatic heterophone (破音字) tiered discount protection.
    char_reading_weight: dict[str, dict[str, float]] = defaultdict(lambda: defaultdict(float))
    with open(map_path, encoding="utf-8") as f:
        for line in f:
            parts = line.strip().split()
            if len(parts) < 2:
                continue
            phrase = parts[0]
            readings = parts[1:]
            if len(phrase) != len(readings):
                continue
            w = float(occ.get(phrase, 1))
            for ch, r in zip(phrase, readings):
                toneless, tone = parse_syllable_and_tone(r)
                if toneless:
                    norm_r = format_reading_with_tone(toneless, tone)
                    char_reading_weight[ch][norm_r] += w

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

    # 3. Inject & boost modern Taiwan high-frequency terms (with 「不」 dual-tone support too)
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
        syl_tuple = tuple(syl_ids)
        for idx_v, tv in enumerate(expand_bu_sandhi_variants(phrase, syl_ids, tones, bu_sid)):
            insert_entry(syl_tuple, pack_tones(tv), phrase, sc - (30 if idx_v > 0 else 0))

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

    # Build sorted zero-copy Collision Bigram table (12 bytes each: key_hash: u64, bonus: i32)
    raw_bigrams = build_taiwan_collision_bigrams()
    bigram_by_hash: dict[int, int] = {}
    for prev_w, next_w, bonus in raw_bigrams:
        h = hash_bigram(prev_w, next_w)
        bigram_by_hash[h] = bonus
    sorted_bigrams = sorted(bigram_by_hash.items(), key=lambda x: x[0])
    bigram_records = bytearray()
    for h, bonus in sorted_bigrams:
        bigram_records.extend(struct.pack("<Qi", h, bonus))

    # Header v2 layout (64 bytes, 8-byte aligned sections):
    #   magic[8]
    #   version: u32 (= 2)
    #   syllable_count: u32 (= 412)
    #   root_table_off: u32
    #   nodes_off: u32, nodes_count: u32
    #   edges_off: u32, edges_count: u32
    #   entries_off: u32, entries_count: u32
    #   strings_off: u32, strings_len: u32
    #   bigrams_off: u32, bigrams_count: u32, flags: u32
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
        f"(+{bu_dual_added:,} 不 dual-tone), {len(sorted_bigrams):,} collision bigrams, "
        f"{len(string_pool):,} string bytes",
        file=sys.stderr,
    )


def main():
    parser = argparse.ArgumentParser(description="Build ZhuyinV2 static mmap binary lexicon (v2)")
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
