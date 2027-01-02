package com.zhuyinv2.ime.service

import android.text.InputType
import android.view.inputmethod.EditorInfo
import com.zhuyinv2.ime.prefs.HapticStrength
import com.zhuyinv2.ime.prefs.OneHandedMode
import com.zhuyinv2.ime.prefs.RecentEmojiStore
import com.zhuyinv2.ime.prefs.TextShortcutsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class Phase4UsabilityTest {

    @Test
    fun traditionalToSimplifiedConvertsTaiwanEverydayPhrases() {
        assertTrue(TraditionalToSimplified.mappingSize() >= 800)
        assertEquals(
            "台北车站今天晚上一起去优化输入法介面与键盘流畅度",
            TraditionalToSimplified.convert("台北車站今天晚上一起去優化輸入法介面與鍵盤流暢度", enabled = true),
        )
        assertEquals(
            "台湾银行转帐确认后备份档案",
            TraditionalToSimplified.convert("臺灣銀行轉帳確認後備份檔案", enabled = true),
        )
        // Disabled mode returns identical text untouched
        assertEquals(
            "臺灣銀行轉帳",
            TraditionalToSimplified.convert("臺灣銀行轉帳", enabled = false),
        )
    }

    @Test
    fun smartInputPanelAndEnterActionLabelsMatchAndroidEditorTypes() {
        assertEquals(
            SafeInputConnection.SmartInputPanel.NUMBER,
            SafeInputConnection.detectSmartPanel(InputType.TYPE_CLASS_NUMBER),
        )
        assertEquals(
            SafeInputConnection.SmartInputPanel.NUMBER,
            SafeInputConnection.detectSmartPanel(InputType.TYPE_CLASS_PHONE),
        )
        assertEquals(
            SafeInputConnection.SmartInputPanel.ENGLISH_EMAIL,
            SafeInputConnection.detectSmartPanel(
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            ),
        )
        assertEquals(
            SafeInputConnection.SmartInputPanel.ENGLISH_URI,
            SafeInputConnection.detectSmartPanel(
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            ),
        )
        assertEquals(
            SafeInputConnection.SmartInputPanel.ENGLISH_NORMAL,
            SafeInputConnection.detectSmartPanel(
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            ),
        )
        assertEquals(
            SafeInputConnection.SmartInputPanel.ZHUYIN,
            SafeInputConnection.detectSmartPanel(InputType.TYPE_CLASS_TEXT),
        )

        assertEquals(
            "搜尋",
            SafeInputConnection.resolveEnterActionLabel(InputType.TYPE_CLASS_TEXT, EditorInfo.IME_ACTION_SEARCH),
        )
        assertEquals(
            "傳送",
            SafeInputConnection.resolveEnterActionLabel(InputType.TYPE_CLASS_TEXT, EditorInfo.IME_ACTION_SEND),
        )
        assertEquals(
            "前往",
            SafeInputConnection.resolveEnterActionLabel(InputType.TYPE_CLASS_TEXT, EditorInfo.IME_ACTION_GO),
        )
        assertEquals(
            "完成",
            SafeInputConnection.resolveEnterActionLabel(InputType.TYPE_CLASS_TEXT, EditorInfo.IME_ACTION_DONE),
        )
        assertEquals(
            "下一欄",
            SafeInputConnection.resolveEnterActionLabel(InputType.TYPE_CLASS_TEXT, EditorInfo.IME_ACTION_NEXT),
        )
        // Multi-line fields always stay Enter newline
        assertEquals(
            "↵",
            SafeInputConnection.resolveEnterActionLabel(
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
                EditorInfo.IME_ACTION_SEND,
            ),
        )

        assertTrue(SafeInputConnection.isPairedBracket("「」"))
        assertTrue(SafeInputConnection.isPairedBracket("（）"))
        assertFalse(SafeInputConnection.isPairedBracket("，"))
    }

    @Test
    fun clipboardSuggestionDetectsOtpTtlAndDismissal() {
        val tracker = ClipboardSuggestionTracker()
        val otp = tracker.evaluate("482910", clipTimestampMs = 10_000L, nowMs = 30_000L)
        assertNotNull(otp)
        assertTrue(otp!!.isOtp)
        assertEquals("🔢 482910", otp.badgeLabel)

        // Expired (> 120s) returns null
        assertNull(tracker.evaluate("482910", clipTimestampMs = 10_000L, nowMs = 140_000L))

        // Dismissed item stays hidden until clipboard text changes
        tracker.dismiss("482910")
        assertNull(tracker.evaluate("482910", clipTimestampMs = 20_000L, nowMs = 30_000L))

        // New URL clipboard text shows link icon
        val url = tracker.evaluate("https://example.com/path", clipTimestampMs = 40_000L, nowMs = 50_000L)
        assertNotNull(url)
        assertFalse(url!!.isOtp)
        assertTrue(url.badgeLabel.startsWith("🔗 "))
    }

    @Test
    fun textShortcutsStorePersistsAndMatchesSuffixAndCandidates() {
        val tmp = File.createTempFile("zhuyinv2_shortcuts_", ".json")
        try {
            tmp.delete()
            val store = TextShortcutsStore(tmp)
            assertTrue(store.upsert("@@", "user@example.com"))
            assertTrue(store.upsert("載具", "/AB12345"))

            val reloaded = TextShortcutsStore(tmp).apply { load() }
            assertEquals("user@example.com", reloaded.lookupExact("@@"))
            assertEquals("/AB12345", reloaded.matchForCandidates(listOf("載具", "再聚")).first().expansion)
            assertEquals("user@example.com", reloaded.matchSuffix("hi @@")?.expansion)

            assertTrue(reloaded.remove("@@"))
            assertNull(reloaded.lookupExact("@@"))
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun recentEmojiStoreTracksMruSkipsPrivateAndIncludesTaiwanKaomoji() {
        val tmp = File.createTempFile("zhuyinv2_emojis_", ".json")
        try {
            tmp.delete()
            val store = RecentEmojiStore(tmp)
            store.record("😀", isPrivateMode = false)
            store.record("XD", isPrivateMode = false)
            store.record("😀", isPrivateMode = false)
            store.record("🔒", isPrivateMode = true) // ignored in private mode

            val reloaded = RecentEmojiStore(tmp).apply { load() }
            assertEquals(listOf("😀", "XD"), reloaded.snapshot())
            assertTrue(RecentEmojiStore.TAIWAN_KAOMOJI.contains("(´・ω・`)"))
            assertTrue(RecentEmojiStore.TAIWAN_KAOMOJI.contains("Orz"))
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun oneHandedAndHapticStrengthEnumsRoundTrip() {
        assertEquals(OneHandedMode.RIGHT, OneHandedMode.LEFT.flipped())
        assertEquals(OneHandedMode.LEFT, OneHandedMode.RIGHT.flipped())
        assertEquals(OneHandedMode.RIGHT, OneHandedMode.OFF.flipped())
        assertEquals(HapticStrength.STRONG, HapticStrength.fromId(2))
        assertEquals(HapticStrength.STANDARD, HapticStrength.fromId(99))
    }
}
