package com.zhuyinv2.ime.bridge

import androidx.compose.runtime.Immutable
import org.json.JSONObject

object BopomofoSymbols {
    const val ALL_SYMBOLS: String = "ㄅㄆㄇㄈㄉㄊㄋㄌㄍㄎㄏㄐㄑㄒㄓㄔㄕㄖㄗㄘㄙㄧㄨㄩㄚㄛㄜㄝㄞㄟㄠㄡㄢㄣㄤㄥㄦ"
    const val ALL_MASK: Long = (1L shl 37) - 1L

    fun symbolIndex(ch: Char): Int = ALL_SYMBOLS.indexOf(ch)

    fun isSymbolBright(dimmingMask: Long, ch: Char): Boolean {
        val idx = symbolIndex(ch)
        if (idx < 0) return true
        return (dimmingMask and (1L shl idx)) != 0L
    }
}

@Immutable
data class KeySpec(
    val keyByte: Char,
    val symbols: String,
    val primaryLabel: String = symbols,
)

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
        subtitle = "預設・低碰撞交錯分佈（最大同碼桶 6）",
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
        subtitle = "經典順序排法（聲母 1–6、介音 7、韻母 8–0）",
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
        subtitle = "實驗組・純 3×3 九鍵正交配對（最大同碼桶 6）",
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
    );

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
)

@Immutable
data class DecodeSnapshot(
    val sessionId: Long = 0L,
    val layoutId: Int = KeyboardLayout.DAQIAN_11.id,
    val composingReading: String = "",
    val dimmingMask: Long = BopomofoSymbols.ALL_MASK,
    val validTonesMask: Int = 0x1F,
    val activeTone: Int = 0,
    val tokenCount: Int = 0,
    val segments: List<ComposingSegment> = emptyList(),
    val focusStart: Int = -1,
    val focusEnd: Int = -1,
    val candidates: List<CandidateItem> = emptyList(),
) {
    val isFocusEditing: Boolean
        get() = focusStart >= 0 && focusEnd > focusStart

    companion object {
        val EMPTY = DecodeSnapshot()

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
                            )
                        )
                    }
                }
                DecodeSnapshot(
                    sessionId = json.optLong("sessionId", 0L),
                    layoutId = json.optInt("layout", 0),
                    composingReading = json.optString("reading", ""),
                    dimmingMask = json.optLong("dimmingMask", BopomofoSymbols.ALL_MASK),
                    validTonesMask = json.optInt("validTonesMask", 0x1F),
                    activeTone = json.optInt("activeTone", 0),
                    tokenCount = json.optInt("tokenCount", 0),
                    segments = segments,
                    focusStart = json.optInt("focusStart", -1),
                    focusEnd = json.optInt("focusEnd", -1),
                    candidates = list,
                )
            }.getOrNull()
        }
    }
}
