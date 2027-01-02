package com.zhuyinv2.ime.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import com.zhuyinv2.ime.bridge.Daqian41Layout
import org.junit.Test

/**
 * Regression guard for the "keyboard jumps when composing" bug: sidebar width,
 * composing-bar height and top-strip height must be identical idle vs composing,
 * so key geometry never changes while typing.
 */
class KeyboardLayoutInvariantsTest {

    @Test
    fun `head sidebar width is reserved whether or not syllables are shown`() {
        assertEquals(
            KeyboardLayoutInvariants.headSidebarWidthDp(showHeadSyllables = false),
            KeyboardLayoutInvariants.headSidebarWidthDp(showHeadSyllables = true),
        )
        // 2027-01-01 recording: 40dp squeezed 3-symbol head syllables.
        assertTrue(KeyboardLayoutInvariants.HEAD_SIDEBAR_WIDTH_DP >= 50)
    }

    @Test
    fun `composing bar height is reserved idle and composing`() {
        assertEquals(
            KeyboardLayoutInvariants.composingBarHeightDp(isComposing = false),
            KeyboardLayoutInvariants.composingBarHeightDp(isComposing = true),
            0f,
        )
    }

    @Test
    fun `four symbol keys fit without clipping at 360dp and 400dp`() {
        // Regression: right action column + 50dp sidebar squeezed 4-symbol keys
        // (e.g. ㄓㄗㄢㄦ) so the last symbol was clipped in screenshots.
        for (screen in listOf(360f, 393f, 400f, 412f)) {
            val keyWidth = KeyboardLayoutInvariants.zhuyinKeyWidthDp(screen)
            assertTrue(
                "screen=$screen key=$keyWidth row=${KeyboardLayoutInvariants.symbolRowWidthDp(4)}",
                KeyboardLayoutInvariants.symbolRowWidthDp(4) <= keyWidth,
            )
            assertTrue(KeyboardLayoutInvariants.symbolRowWidthDp(5) <= keyWidth)
            assertTrue(KeyboardLayoutInvariants.symbolRowWidthDp(3) <= keyWidth)
        }
    }

    @Test
    fun `right action column is narrower than a zhuyin key and tone row fits`() {
        // Regression 2027-01-01: right column (86.5dp at 412) was wider than
        // one zhuyin key (83.2dp); main keys must be the bulk of the board.
        for (screen in listOf(360f, 393f, 400f, 412f)) {
            val key = KeyboardLayoutInvariants.zhuyinKeyWidthDp(screen)
            val right = KeyboardLayoutInvariants.rightActionWidthDp(screen)
            assertTrue("screen=$screen key=$key right=$right", right < key)
            assertTrue(
                "screen=$screen tone=${KeyboardLayoutInvariants.toneRowWidthDp()} right=$right",
                KeyboardLayoutInvariants.toneRowWidthDp() <= right,
            )
        }
    }

    @Test
    fun `standard height key proportion is not flat`() {
        // Standard preset 282dp: row ~63.8dp; at 412dp key ~88.8dp, ratio < 1.4
        // (was 256dp grid, ratio 1.45 — user said too short / odd proportion).
        val ratio = KeyboardLayoutInvariants.zhuyinKeyWidthDp(412f) /
            KeyboardLayoutInvariants.rowHeightDp(282f)
        assertTrue("ratio=$ratio", ratio < 1.4f)
    }

    @Test
    fun `space key sits in middle swapped with last extra key`() {
        // User request 2027-01-01: 空白/選字 in the middle, ㄖㄥㄩ trades places.
        assertEquals(
            listOf("extra0", "space", "extra1"),
            KeyboardLayoutInvariants.bottomRowSlots(2),
        )
        assertEquals(listOf("extra0", "space"), KeyboardLayoutInvariants.bottomRowSlots(1))
        assertEquals(listOf("space"), KeyboardLayoutInvariants.bottomRowSlots(0))
    }

    @Test
    fun `41-key gboard-style bottom row slots weights and width budget`() {
        // 2027-01-02 user screenshot: ?123 | ， | 九宮格 | 注音(space) | ㄦ | ⌫ | ↵
        assertEquals(
            listOf("?123", "，", "九宮格", "space", "ㄦ", "backspace", "enter"),
            KeyboardLayoutInvariants.DAQIAN41_BOTTOM_SLOTS,
        )
        assertEquals(10f, KeyboardLayoutInvariants.DAQIAN41_BOTTOM_WEIGHTS.sum(), 0.001f)
        // ㄦ moved out of row 1; every phonetic row is 10 keys, no squeezed row.
        assertTrue(Daqian41Layout.ALL_ROWS.all { it.size == 10 })
        assertEquals('ㄦ', Daqian41Layout.BOTTOM_ER.symbol)
        assertTrue(Daqian41Layout.ALL_ROWS.flatten().none { it.label == "ㄦ" })
        for (screen in listOf(360f, 393f, 412f)) {
            val key = KeyboardLayoutInvariants.daqian41KeyWidthDp(screen)
            // Wider than the old 11-key row 1 (3dp gaps): (screen-8-30)/11.
            assertTrue("screen=$screen key=$key", key > (screen - 38f) / 11f)
            // Bottom space is the widest slot; ㄦ/， still finger-sized.
            val space = KeyboardLayoutInvariants.daqian41BottomKeyWidthDp(screen, 3)
            val er = KeyboardLayoutInvariants.daqian41BottomKeyWidthDp(screen, 4)
            assertTrue(space > key * 2.5f)
            assertTrue("screen=$screen er=$er", er >= 28f)
            // Slots + gaps + padding exactly fill the screen width.
            val total = (0 until 7).sumOf {
                KeyboardLayoutInvariants.daqian41BottomKeyWidthDp(screen, it).toDouble()
            } + 6 * KeyboardLayoutInvariants.DAQIAN41_H_GAP_DP +
                2 * KeyboardLayoutInvariants.DAQIAN41_H_PADDING_DP
            assertEquals(screen.toDouble(), total, 0.01)
        }
    }

    @Test
    fun `top strip height is constant with and without candidates`() {
        assertEquals(
            KeyboardLayoutInvariants.topStripHeightDp(hasCandidates = false),
            KeyboardLayoutInvariants.topStripHeightDp(hasCandidates = true),
        )
    }
}
