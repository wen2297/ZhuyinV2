package com.zhuyinv2.ime.bridge

import androidx.compose.runtime.Immutable
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

object BopomofoSymbols {
    const val ALL_SYMBOLS: String = "ㄅㄆㄇㄈㄉㄊㄋㄌㄍㄎㄏㄐㄑㄒㄓㄔㄕㄖㄗㄘㄙㄧㄨㄩㄚㄛㄜㄝㄞㄟㄠㄡㄢㄣㄤㄥㄦ"
    const val ALL_MASK: Long = (1L shl 37) - 1L

    fun symbolIndex(ch: Char): Int = ALL_SYMBOLS.indexOf(ch)

    fun isSymbolBright(dimmingMask: Long, ch: Char): Boolean {
        val idx = symbolIndex(ch)
        if (idx < 0) return true
        return (dimmingMask and (1L shl idx)) != 0L
    }

    /**
     * Packs legality bits for a single keycap's symbols into an Int so Compose can skip
     * recomposing unaffected keycaps when dimmingMask changes on other keys.
     */
    fun keyDimBits(dimmingMask: Long, symbols: String): Int {
        var bits = 0
        for (i in symbols.indices) {
            if (isSymbolBright(dimmingMask, symbols[i])) {
                bits = bits or (1 shl i)
            }
        }
        return bits
    }
}

@Immutable
data class KeySpec(
    val keyByte: Char,
    val symbols: String,
    val primaryLabel: String = symbols,
)

@Immutable
sealed interface Daqian41Key {
    val label: String

    @Immutable
    data class Bopomofo(
        val symbol: Char,
        val symId: Int = BopomofoSymbols.symbolIndex(symbol),
    ) : Daqian41Key {
        override val label: String = symbol.toString()
    }

    @Immutable
    data class Tone(
        val symbol: Char,
        val toneId: Int,
        /** Extra bottom edge inset + downward-slip rejection to avoid accidental Row 2 hits. */
        val guardDownward: Boolean = true,
    ) : Daqian41Key {
        override val label: String = symbol.toString()
    }
}

/**
 * Standard Taiwan Daqian 41-key full Bopomofo keyboard layout (37 phonetic symbols + 4 tone keys;
 * ㄦ sits in the bottom action row, see [BOTTOM_ER]).
 * Row 1 contains the 4 tone keys (ˇ ˋ ˊ ˙) with downward anti-mis-touch protection.
 */
object Daqian41Layout {
    val ROW_1: List<Daqian41Key> = listOf(
        Daqian41Key.Bopomofo('ㄅ'),
        Daqian41Key.Bopomofo('ㄉ'),
        Daqian41Key.Tone('ˇ', toneId = 3, guardDownward = true),
        Daqian41Key.Tone('ˋ', toneId = 4, guardDownward = true),
        Daqian41Key.Bopomofo('ㄓ'),
        Daqian41Key.Tone('ˊ', toneId = 2, guardDownward = true),
        Daqian41Key.Tone('˙', toneId = 5, guardDownward = true),
        Daqian41Key.Bopomofo('ㄚ'),
        Daqian41Key.Bopomofo('ㄞ'),
        Daqian41Key.Bopomofo('ㄢ'),
    )
    val ROW_2: List<Daqian41Key> = listOf(
        Daqian41Key.Bopomofo('ㄆ'),
        Daqian41Key.Bopomofo('ㄊ'),
        Daqian41Key.Bopomofo('ㄍ'),
        Daqian41Key.Bopomofo('ㄐ'),
        Daqian41Key.Bopomofo('ㄔ'),
        Daqian41Key.Bopomofo('ㄗ'),
        Daqian41Key.Bopomofo('ㄧ'),
        Daqian41Key.Bopomofo('ㄛ'),
        Daqian41Key.Bopomofo('ㄟ'),
        Daqian41Key.Bopomofo('ㄣ'),
    )
    val ROW_3: List<Daqian41Key> = listOf(
        Daqian41Key.Bopomofo('ㄇ'),
        Daqian41Key.Bopomofo('ㄋ'),
        Daqian41Key.Bopomofo('ㄎ'),
        Daqian41Key.Bopomofo('ㄑ'),
        Daqian41Key.Bopomofo('ㄕ'),
        Daqian41Key.Bopomofo('ㄘ'),
        Daqian41Key.Bopomofo('ㄨ'),
        Daqian41Key.Bopomofo('ㄜ'),
        Daqian41Key.Bopomofo('ㄠ'),
        Daqian41Key.Bopomofo('ㄤ'),
    )
    val ROW_4: List<Daqian41Key> = listOf(
        Daqian41Key.Bopomofo('ㄈ'),
        Daqian41Key.Bopomofo('ㄌ'),
        Daqian41Key.Bopomofo('ㄏ'),
        Daqian41Key.Bopomofo('ㄒ'),
        Daqian41Key.Bopomofo('ㄖ'),
        Daqian41Key.Bopomofo('ㄙ'),
        Daqian41Key.Bopomofo('ㄩ'),
        Daqian41Key.Bopomofo('ㄝ'),
        Daqian41Key.Bopomofo('ㄡ'),
        Daqian41Key.Bopomofo('ㄥ'),
    )

    /** ㄦ lives in the bottom action row (Gboard-style layout concept,
     *  2027-01-02 user screenshot): row 1 drops to 10 keys like rows 2-4,
     *  so every phonetic row is the same width and no row is squeezed. */
    val BOTTOM_ER: Daqian41Key.Bopomofo = Daqian41Key.Bopomofo('ㄦ')

    val ALL_ROWS: List<List<Daqian41Key>> = listOf(ROW_1, ROW_2, ROW_3, ROW_4)
}

enum class KeyboardLayout(
    val id: Int,
    val displayName: String,
    val subtitle: String,
    val gridKeys: List<KeySpec>,
    val extraBottomKeys: List<KeySpec>,
) {
    DAQIAN_11(
        id = 0,
        displayName = "大千交錯 11 鍵",
        subtitle = "預設九宮格・低碰撞交錯分佈（最大同碼桶 6）",
        gridKeys = listOf(
            KeySpec('1', "ㄅㄉㄚ"),
            KeySpec('2', "ㄍㄐㄞ"),
            KeySpec('3', "ㄓㄗㄢㄦ"),
            KeySpec('4', "ㄆㄊㄛ"),
            KeySpec('5', "ㄎㄑㄟ"),
            KeySpec('6', "ㄔㄘㄣㄧ"),
            KeySpec('7', "ㄇㄋㄜ"),
            KeySpec('8', "ㄏㄒㄠㄡ"),
            KeySpec('9', "ㄕㄙㄤㄨ"),
        ),
        extraBottomKeys = listOf(
            KeySpec('0', "ㄈㄌㄝ"),
            KeySpec('v', "ㄖㄥㄩ"),
        ),
    ),
    NOKIA_10(
        id = 1,
        displayName = "傳統 Nokia 10 鍵",
        subtitle = "經典九宮格順序排法（聲母 1–6、介音 7、韻母 8–0）",
        gridKeys = listOf(
            KeySpec('1', "ㄅㄆㄇㄈ"),
            KeySpec('2', "ㄉㄊㄋㄌ"),
            KeySpec('3', "ㄍㄎㄏ"),
            KeySpec('4', "ㄐㄑㄒ"),
            KeySpec('5', "ㄓㄔㄕㄖ"),
            KeySpec('6', "ㄗㄘㄙ"),
            KeySpec('7', "ㄧㄨㄩ"),
            KeySpec('8', "ㄚㄛㄜㄝ"),
            KeySpec('9', "ㄞㄟㄠㄡ"),
        ),
        extraBottomKeys = listOf(
            KeySpec('0', "ㄢㄣㄤㄥㄦ"),
        ),
    ),
    ORTHOGONAL_9(
        id = 2,
        displayName = "嚴格 9 鍵聲韻正交",
        subtitle = "九宮格實驗組・純 3×3 九鍵正交配對（最大同碼桶 6）",
        gridKeys = listOf(
            KeySpec('1', "ㄅㄇㄩㄚ"),
            KeySpec('2', "ㄆㄈㄜㄞ"),
            KeySpec('3', "ㄉㄊㄛㄟ"),
            KeySpec('4', "ㄋㄌㄝㄠ"),
            KeySpec('5', "ㄍㄎㄧㄡ"),
            KeySpec('6', "ㄏㄐㄨㄢ"),
            KeySpec('7', "ㄑㄒㄖㄣ"),
            KeySpec('8', "ㄓㄔㄗㄤ"),
            KeySpec('9', "ㄕㄘㄙㄥㄦ"),
        ),
        extraBottomKeys = emptyList(),
    ),
    HTC_TOUCHPAL_11(
        id = 4,
        displayName = "HTC / 觸寶 11 組",
        subtitle = "第一版預設排列・與大千交錯符號分組相同，可自由切換",
        gridKeys = listOf(
            KeySpec('1', "ㄅㄉㄚ"),
            KeySpec('2', "ㄍㄐㄞ"),
            KeySpec('3', "ㄓㄗㄢㄦ"),
            KeySpec('4', "ㄆㄊㄛ"),
            KeySpec('5', "ㄎㄑㄟ"),
            KeySpec('6', "ㄔㄘㄣㄧ"),
            KeySpec('7', "ㄇㄋㄜ"),
            KeySpec('8', "ㄏㄒㄠㄡ"),
            KeySpec('9', "ㄕㄙㄤㄨ"),
        ),
        extraBottomKeys = listOf(
            KeySpec('0', "ㄈㄌㄝ"),
            KeySpec('v', "ㄖㄥㄩ"),
        ),
    ),
    DAQIAN_41(
        id = 3,
        displayName = "大千 41 鍵（標準全鍵盤）",
        subtitle = "確定性最長切分・支援安全聲母縮寫與亂序補救",
        gridKeys = emptyList(),
        extraBottomKeys = emptyList(),
    );

    val is41Key: Boolean
        get() = this == DAQIAN_41

    val isNineGrid: Boolean
        get() = this != DAQIAN_41

    companion object {
        fun fromId(id: Int): KeyboardLayout = entries.firstOrNull { it.id == id } ?: DAQIAN_11
    }
}

@Immutable
data class ComposingSegment(
    val text: String,
    val reading: String,
    val startToken: Int,
    val endToken: Int,
    val locked: Boolean = false,
)

@Immutable
data class CandidateItem(
    val text: String,
    val reading: String,
    val consumedTokens: Int,
    val isFullSentence: Boolean,
    val isCorrection: Boolean = false,
    /** Token index where this candidate's span starts; >0 for segment
     *  candidates after earlier segments were locked (batch 3). */
    val startToken: Int = 0,
)

@Immutable
data class HeadSyllableOption(
    val syllableId: Int,
    val text: String,
    val endToken: Int,
    val selected: Boolean = false,
)

/**
 * Isolated Compose UI state for the top reading bar & candidate strip/grid.
 * Updates here NEVER recompose the keycap grid.
 */
@Immutable
data class CandidateBarState(
    val composingReading: String = "",
    val segments: List<ComposingSegment> = emptyList(),
    val focusStart: Int = -1,
    val focusEnd: Int = -1,
    val candidates: List<CandidateItem> = emptyList(),
    val tokenCount: Int = 0,
) {
    val isComposing: Boolean
        get() = tokenCount > 0 || composingReading.isNotEmpty()

    val isFocusEditing: Boolean
        get() = focusStart >= 0 && focusEnd >= focusStart

    companion object {
        val EMPTY = CandidateBarState()
    }
}

/**
 * Isolated Compose UI state for keycap dimming, tone legality, and Lingxi left syllable sidebar.
 */
@Immutable
data class KeycapVisualState(
    val dimmingMask: Long = BopomofoSymbols.ALL_MASK,
    val validTonesMask: Int = 0x1F,
    val activeTone: Int = 0,
    val hasTokens: Boolean = false,
    val expectingTone: Boolean = false,
    val headSyllables: List<HeadSyllableOption> = emptyList(),
) {
    companion object {
        val EMPTY = KeycapVisualState()
    }
}

@Immutable
data class DecodeSnapshot(
    val sessionId: Long = 0L,
    val layoutId: Int = KeyboardLayout.DAQIAN_11.id,
    val composingReading: String = "",
    val dimmingMask: Long = BopomofoSymbols.ALL_MASK,
    val validTonesMask: Int = 0x1F,
    val activeTone: Int = 0,
    val expectingTone: Boolean = false,
    val tokenCount: Int = 0,
    val segments: List<ComposingSegment> = emptyList(),
    val focusStart: Int = -1,
    val focusEnd: Int = -1,
    val candidates: List<CandidateItem> = emptyList(),
    val headSyllables: List<HeadSyllableOption> = emptyList(),
) {
    val isFocusEditing: Boolean
        get() = focusStart >= 0 && focusEnd >= focusStart

    fun toCandidateBarState(): CandidateBarState = CandidateBarState(
        composingReading = composingReading,
        segments = segments,
        focusStart = focusStart,
        focusEnd = focusEnd,
        candidates = candidates,
        tokenCount = tokenCount,
    )

    fun toKeycapVisualState(): KeycapVisualState = KeycapVisualState(
        dimmingMask = dimmingMask,
        validTonesMask = validTonesMask,
        activeTone = activeTone,
        hasTokens = tokenCount > 0,
        expectingTone = expectingTone,
        headSyllables = headSyllables,
    )

    companion object {
        val EMPTY = DecodeSnapshot()

        private const val BINARY_MAGIC_0 = 0x5A.toByte() // 'Z'
        private const val BINARY_MAGIC_1 = 0x48.toByte() // 'H'
        private const val BINARY_MAGIC_2 = 0x42.toByte() // 'B'
        private const val BINARY_MAGIC_3 = 0x31.toByte() // '1'

        /**
         * Parses a JNI snapshot wire payload: automatically uses the zero-GC `ZHB1` binary
         * decoder when the 4-byte magic matches, and falls back to UTF-8 JSON for legacy/test payloads.
         */
        fun fromWireBytes(bytes: ByteArray?): DecodeSnapshot? {
            if (bytes == null || bytes.isEmpty()) return null
            if (bytes.size >= 30 &&
                bytes[0] == BINARY_MAGIC_0 &&
                bytes[1] == BINARY_MAGIC_1 &&
                bytes[2] == BINARY_MAGIC_2 &&
                bytes[3] == BINARY_MAGIC_3
            ) {
                return fromBinary(bytes)
            }
            return fromUtf8Json(bytes)
        }

        /**
         * Zero-JSONObject compact little-endian binary parser matching Rust `snapshot_to_binary` (`ZHB1`).
         */
        fun fromBinary(bytes: ByteArray): DecodeSnapshot? = runCatching {
            if (bytes.size < 30 ||
                bytes[0] != BINARY_MAGIC_0 ||
                bytes[1] != BINARY_MAGIC_1 ||
                bytes[2] != BINARY_MAGIC_2 ||
                bytes[3] != BINARY_MAGIC_3
            ) {
                return@runCatching null
            }
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            buf.position(4)

            val sessionId = buf.long
            val layoutId = buf.get().toInt() and 0xFF
            val validTonesMask = buf.get().toInt() and 0xFF
            val activeTone = buf.get().toInt() and 0xFF
            val headerFlags = buf.get().toInt() and 0xFF
            val expectingTone = (headerFlags and 1) != 0
            val dimmingMask = buf.long
            val tokenCount = buf.short.toInt() and 0xFFFF
            val focusStart = buf.short.toInt()
            val focusEnd = buf.short.toInt()

            fun readUtf8(): String {
                val len = buf.short.toInt() and 0xFFFF
                if (len == 0) return ""
                val start = buf.position()
                buf.position(start + len)
                return String(bytes, start, len, Charsets.UTF_8)
            }

            val composingReading = readUtf8()

            val hsCount = buf.short.toInt() and 0xFFFF
            val headList = ArrayList<HeadSyllableOption>(hsCount)
            if (hsCount > 0) {
                val seenHeadKeys = HashSet<Long>(hsCount * 2)
                for (i in 0 until hsCount) {
                    val sid = buf.short.toInt() and 0xFFFF
                    val endTok = buf.short.toInt() and 0xFFFF
                    val selected = buf.get().toInt() != 0
                    val text = readUtf8()
                    val dedupKey = (sid.toLong() shl 32) or (endTok.toLong() and 0xFFFF_FFFFL)
                    if (seenHeadKeys.add(dedupKey)) {
                        headList.add(
                            HeadSyllableOption(
                                syllableId = sid,
                                text = text,
                                endToken = endTok,
                                selected = selected,
                            )
                        )
                    }
                }
            }

            val segCount = buf.short.toInt() and 0xFFFF
            val segments = ArrayList<ComposingSegment>(segCount)
            for (i in 0 until segCount) {
                val startTok = buf.short.toInt() and 0xFFFF
                val endTok = buf.short.toInt() and 0xFFFF
                val locked = buf.get().toInt() != 0
                val text = readUtf8()
                val reading = readUtf8()
                segments.add(
                    ComposingSegment(
                        text = text,
                        reading = reading,
                        startToken = startTok,
                        endToken = endTok,
                        locked = locked,
                    )
                )
            }

            val candCount = buf.short.toInt() and 0xFFFF
            val candidates = ArrayList<CandidateItem>(candCount)
            for (i in 0 until candCount) {
                val startTok = buf.short.toInt() and 0xFFFF
                val consumed = buf.short.toInt() and 0xFFFF
                val flags = buf.get().toInt() and 0xFF
                val text = readUtf8()
                val reading = readUtf8()
                candidates.add(
                    CandidateItem(
                        text = text,
                        reading = reading,
                        consumedTokens = consumed,
                        isFullSentence = (flags and 1) != 0,
                        isCorrection = (flags and 2) != 0,
                        startToken = startTok,
                    )
                )
            }

            DecodeSnapshot(
                sessionId = sessionId,
                layoutId = layoutId,
                composingReading = composingReading,
                dimmingMask = dimmingMask,
                validTonesMask = validTonesMask,
                activeTone = activeTone,
                expectingTone = expectingTone,
                tokenCount = tokenCount,
                segments = segments,
                focusStart = focusStart,
                focusEnd = focusEnd,
                candidates = candidates,
                headSyllables = headList,
            )
        }.getOrNull()

        fun fromUtf8Json(bytes: ByteArray?): DecodeSnapshot? {
            if (bytes == null || bytes.isEmpty()) return null
            return runCatching {
                val json = JSONObject(String(bytes, Charsets.UTF_8))
                val segArr = json.optJSONArray("segments")
                val segments = ArrayList<ComposingSegment>(segArr?.length() ?: 0)
                if (segArr != null) {
                    for (i in 0 until segArr.length()) {
                        val sObj = segArr.getJSONObject(i)
                        segments.add(
                            ComposingSegment(
                                text = sObj.optString("text", ""),
                                reading = sObj.optString("reading", ""),
                                startToken = sObj.optInt("start", 0),
                                endToken = sObj.optInt("end", 0),
                                locked = sObj.optBoolean("locked", false),
                            )
                        )
                    }
                }
                val arr = json.optJSONArray("candidates")
                val list = ArrayList<CandidateItem>(arr?.length() ?: 0)
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val obj = arr.getJSONObject(i)
                        list.add(
                            CandidateItem(
                                text = obj.optString("text", ""),
                                reading = obj.optString("reading", ""),
                                consumedTokens = obj.optInt("consumed", 0),
                                isFullSentence = obj.optBoolean("full", false),
                                isCorrection = obj.optBoolean("correction", false),
                                startToken = obj.optInt("start", 0),
                            )
                        )
                    }
                }
                val headArr = json.optJSONArray("headSyllables")
                val headList = ArrayList<HeadSyllableOption>(headArr?.length() ?: 0)
                if (headArr != null) {
                    val seenHeadKeys = HashSet<Long>(headArr.length())
                    for (i in 0 until headArr.length()) {
                        val hObj = headArr.getJSONObject(i)
                        val sid = when {
                            hObj.has("sid") -> hObj.optInt("sid", 0)
                            else -> hObj.optInt("id", 0)
                        }
                        val endTok = when {
                            hObj.has("end") -> hObj.optInt("end", 1)
                            else -> hObj.optInt("endToken", 1)
                        }
                        val dedupKey = (sid.toLong() shl 32) or (endTok.toLong() and 0xFFFF_FFFFL)
                        if (seenHeadKeys.add(dedupKey)) {
                            headList.add(
                                HeadSyllableOption(
                                    syllableId = sid,
                                    text = hObj.optString("text", ""),
                                    endToken = endTok,
                                    selected = hObj.optBoolean("selected", false),
                                )
                            )
                        }
                    }
                }
                DecodeSnapshot(
                    sessionId = json.optLong("sessionId", 0L),
                    layoutId = json.optInt("layout", 0),
                    composingReading = json.optString("reading", ""),
                    dimmingMask = json.optLong("dimmingMask", BopomofoSymbols.ALL_MASK),
                    validTonesMask = json.optInt("validTonesMask", 0x1F),
                    activeTone = json.optInt("activeTone", 0),
                    expectingTone = json.optBoolean("expectingTone", false),
                    tokenCount = json.optInt("tokenCount", 0),
                    segments = segments,
                    focusStart = json.optInt("focusStart", -1),
                    focusEnd = json.optInt("focusEnd", -1),
                    candidates = list,
                    headSyllables = headList,
                )
            }.getOrNull()
        }
    }
}
