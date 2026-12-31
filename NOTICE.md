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

## 2. Rust Dependencies

- **jni** (`jni-rs/jni-rs`) — Dual-licensed under MIT OR Apache-2.0.
- **libc** (`rust-lang/libc`, if used) — Dual-licensed under MIT OR Apache-2.0.
- **zhuyin-core** — Zero-dependency pure Rust clean-room implementation (MIT License).

---

## 3. Android / Kotlin Dependencies

- **Kotlin Standard Library & kotlinx.coroutines** — Apache License 2.0 (JetBrains s.r.o.).
- **AndroidX Core, Lifecycle, SavedState, Activity Compose, Material3, Jetpack Compose** — Apache License 2.0 (The Android Open Source Project).
- **JUnit 4** — Eclipse Public License 1.0 (test-only dependency, not packaged into release APK).
