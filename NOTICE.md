# Third-Party Notices & License Compliance

ZhuyinV2 (九宮格注音 v2) is clean-room developed under the **MIT License**.
It contains **no GPL-3.0 source code** and performs **no static linking against LGPL-2.1 libraries**.

---

## 1. Lexicon Data: McBopomofo (小麥注音)

- **Source**: https://github.com/openvanilla/McBopomofo
- **Files Used**: `Source/Data/BPMFMappings.txt`, `Source/Data/BPMFBase.txt`, `Source/Data/phrase.occ`
- **License**: MIT License

```text
MIT License

Copyright (c) 2011-2026 Mengjuei Hsieh et al.

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

---

## 2. Bigram Data: libchewing-data chewing_v4 (CC BY 4.0)

- **Source**: libchewing-data (新酷音詞庫) `dict/chewing_v4/bigram_p50.arpa`
  (https://codeberg.org/chewing/libchewing-data), distributed as
  `bigram/chewing-v4.tsv` in the 0c-ime-data release `bigram-20261019`
  (https://github.com/0c-biggo/0c-ime-data/releases/tag/bigram-20261019),
  SHA-256 `67fc25d67d002bb45421ba725d9f815df829adf521e1274f5248fa52916eecec`.
- **Attribution**: libchewing Core Team and contributors.
- **License**: Creative Commons Attribution 4.0 International (CC BY 4.0),
  https://creativecommons.org/licenses/by/4.0/
- **Use in this project**: only pairs whose words both exist in the shipped
  lexicon are kept; P(next|prev) is converted to capped-PMI milli-log10
  bonuses and merged into the mmap lexicon by `scripts/build_lexicon.py`
  (`--bigram-tsv`). No libchewing code is used or linked.

---

## 3. Rust Dependencies

- **jni** (`jni-rs/jni-rs`) — Dual-licensed under MIT OR Apache-2.0.
- **libc** (`rust-lang/libc`, if used) — Dual-licensed under MIT OR Apache-2.0.
- **zhuyin-core** — Zero-dependency pure Rust clean-room implementation (MIT License).

---

## 4. Android / Kotlin Dependencies

- **Kotlin Standard Library & kotlinx.coroutines** — Apache License 2.0 (JetBrains s.r.o.).
- **AndroidX Core, Lifecycle, SavedState, Activity Compose, Material3, Jetpack Compose** — Apache License 2.0 (The Android Open Source Project).
- **JUnit 4** — Eclipse Public License 1.0 (test-only dependency, not packaged into release APK).
