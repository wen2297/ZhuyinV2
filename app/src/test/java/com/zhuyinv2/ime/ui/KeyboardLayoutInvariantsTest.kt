package com.zhuyinv2.ime.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
        assertTrue(KeyboardLayoutInvariants.HEAD_SIDEBAR_WIDTH_DP > 0)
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
    fun `top strip height is constant with and without candidates`() {
        assertEquals(
            KeyboardLayoutInvariants.topStripHeightDp(hasCandidates = false),
            KeyboardLayoutInvariants.topStripHeightDp(hasCandidates = true),
        )
    }
}
