# 九宮格注音 v2（ZhuyinV2）

獨立開發的新世代 Android 九宮格注音輸入法實驗專案，嚴格採用 **四層解耦架構（Rust 核心 + Kotlin / Jetpack Compose 外殼）**，主打**零聯網、零 Java Heap 靜態詞庫、亞毫秒級聯合解碼**與**靈犀風極簡清爽介面**。

- **Package Name**：`com.zhuyinv2.ime`（與舊版 `com.zhuyin9grid.ime` 完全隔離並存）
- **隱私紅線**：無 `INTERNET` 權限、`android:allowBackup="false"`、偵測密碼欄位或 `IME_FLAG_NO_PERSONALIZED_LEARNING` 自動啟用無痕模式
- **滑動輸入**：九宮格＋41 鍵按住滑過相鄰鍵、放開依序輸入（深入鄰鍵 35% 才啟動，點按／短滑英數／長按選音不受影響；設定可關，41 鍵軌跡線可選）。路徑只存在單次手勢記憶體，不記錄、不上傳
- **本機語音**：工具列 🎙 只在按下時啟動 Android on-device `SpeechRecognizer`（`EXTRA_PREFER_OFFLINE`），辨識完即停、不保存錄音、密碼欄停用；裝置無本機辨識就明講停用，絕不雲端 fallback。`RECORD_AUDIO` 權限需在設定頁按需授權
- **授權**：MIT License（詞庫來自 MIT 授權之 [openvanilla/McBopomofo](https://github.com/openvanilla/McBopomofo)，真語料 bigram 來自 CC BY 4.0 之 libchewing-data chewing_v4，詳見 [`NOTICE.md`](NOTICE.md)）

## 四層架構

1. **Layer 4 — 唯讀靜態主詞庫（`scripts/build_lexicon.py` → `zhuyin_v2_lexicon.bin`）**
   - 由 McBopomofo `BPMFMappings.txt`、`BPMFBase.txt`、`phrase.occ` 與台灣現代高頻詞編譯為零拷貝 `mmap` 二進位 Trie（5.70 MiB，162,158 詞條，412 國語無聲調音節）。
   - Android APK 以 `noCompress += "bin"` 打包，啟動時直接 `mmap` 讀取 `AssetFileDescriptor`，動態支援 4 KB 與 16 KB page size（相容 Xiaomi 17 Ultra）。
2. **Layer 3 — Rust 核心解碼引擎（`rust_core/zhuyin-core` ＋ `rust_core/zhuyin-jni`）**
   - 內建 412 合法無聲調音節音韻約束表與即時聲韻灰化（Phonological Dimming）查詢 API。
   - 支援三種九宮格鍵位：**大千交錯 11 鍵（預設）**、**傳統 Nokia 10 鍵**、**嚴格 9 鍵聲韻正交實驗組**。
   - 記憶化 DAG-DP（Viterbi）單階段聯合切分與選字 ＋ 增量式 Beam Search（每步上限 ≤ 160 節點），混合模糊單點／精確符號碼與側邊聲調硬斷詞錨點。
   - 薄型 JNI（`jni` crate，UTF-8 `ByteArray` 直接轉換、禁用 ModifiedUTF8、全 FFI 邊界 `catch_unwind`）。
3. **Layer 2 — 併發調度橋接層（`com.zhuyinv2.ime.bridge`）**
   - 專屬單執行緒 `CoroutineDispatcher` 序列化所有 JNI 呼叫，搭配單調遞增 Session ID 丟棄過期非同步結果，非阻塞背景初始化。
4. **Layer 1 — Android 殼層與靈犀風清爽 UI（`com.zhuyinv2.ime.service` ＋ `com.zhuyinv2.ime.ui`）**
   - `KeyboardViewLifecycleOwner` 同時實作 `LifecycleOwner` / `ViewModelStoreOwner` / `SavedStateRegistryOwner` 掛載於 IME DecorView。
   - `SafeInputConnection` 全面使用 `beginBatchEdit`/`endBatchEdit` 與 `commitText`/`setComposingText`。
   - 單行主讀音列、細垂直分隔線 `LazyRow` 候選列、100% 視覺大鍵帽 ＋ 可調 0–20% 不可見熱區內縮（預設 5%）＋ 抬指防滑移遲滯、漢字聲調鍵「一/二/三/四/輕」非法聲調自動跳過。

## 本機建置與測試

```bash
# 1. 重建靜態 mmap 詞庫（--bigram-tsv 指向 chewing-v4.tsv，CC BY 4.0，
#    來源與 SHA-256 見 NOTICE.md；不帶此參數只編衍生+curated bigram）
python3 scripts/build_lexicon.py --bigram-tsv /path/to/chewing-v4.tsv

# 2. 執行 Rust 單元測試與延遲基準
cargo test --manifest-path rust_core/Cargo.toml -- --nocapture
cargo test --release --manifest-path rust_core/Cargo.toml test_keystroke_latency_benchmark -- --nocapture

# 3. 編譯 arm64-v8a 原生函式庫
(cd rust_core/zhuyin-jni && cargo ndk -t arm64-v8a -o ../../app/src/main/jniLibs build --release)

# 4. 執行 Android 測試、Lint 與 R8 Release APK 建置
./gradlew testDebugUnitTest lintDebug assembleRelease
```
