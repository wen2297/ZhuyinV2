package com.zhuyinv2.ime.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LeftContextMirrorTest {

    @Test
    fun zeroIpcInitialSeedAndLocalTypingMaintainShadowWithoutTriggeringResync() {
        val mirror = LeftContextMirror()
        mirror.resetFromInitial("今天晚上我們一起去台北車站", selStart = 12, selEnd = 12)
        // Converged to optimal 6-char window
        assertEquals("一起去台北車站".drop(1), mirror.currentContext())
        assertEquals(6, mirror.currentContext().length)

        // Commit "吃晚餐" locally -> zero Binder IPC
        mirror.onCommitted("吃晚餐", nowMs = 10_000L, isCandidateCommit = true)
        assertEquals("台北車站吃晚餐".drop(1), mirror.currentContext())
        assertEquals(15, mirror.expectedSelectionStart())
        assertEquals(15, mirror.expectedSelectionEnd())

        // Matching onUpdateSelection from the editor does NOT trigger any resync IPC
        assertFalse(
            mirror.shouldResyncOnSelection(
                newSelStart = 15,
                newSelEnd = 15,
                candidatesStart = -1,
                candidatesEnd = -1,
            )
        )

        // Selection updates while actively composing never trigger resync IPC
        assertFalse(
            mirror.shouldResyncOnSelection(
                newSelStart = 18,
                newSelEnd = 18,
                candidatesStart = 15,
                candidatesEnd = 18,
            )
        )
    }

    @Test
    fun unexpectedCursorJumpTriggersSingleAsyncResync() {
        val mirror = LeftContextMirror()
        mirror.resetFromInitial("我在台北", selStart = 4, selEnd = 4)
        mirror.onCommitted("車站", nowMs = 5_000L)
        assertEquals("我在台北車站", mirror.currentContext())
        assertEquals(6, mirror.expectedSelectionStart())

        // User manually taps at position 2 in the editor -> mismatch triggers async resync
        assertTrue(
            mirror.shouldResyncOnSelection(
                newSelStart = 2,
                newSelEnd = 2,
                candidatesStart = -1,
                candidatesEnd = -1,
            )
        )
        mirror.applyAsyncResync("我在", selStart = 2, selEnd = 2)
        assertEquals("我在", mirror.currentContext())

        // Subsequent matching selection does not resync again
        assertFalse(mirror.shouldResyncOnSelection(2, 2, -1, -1))
    }

    @Test
    fun backspaceWithinThreeSecondsSignalsPersonalLexiconRevertOnce() {
        val mirror = LeftContextMirror()
        mirror.resetFromInitial("優化", selStart = 2, selEnd = 2)

        mirror.onCommitted("介面", nowMs = 10_000L, isCandidateCommit = true)
        assertEquals("優化介面", mirror.currentContext())

        // Delete within 1.5s <= 3.0s -> triggers revert ONCE
        assertTrue(mirror.onDeletedBackward(1, nowMs = 11_500L))
        assertEquals("優化介", mirror.currentContext())
        // Second backspace of the same word does NOT double-revert
        assertFalse(mirror.onDeletedBackward(1, nowMs = 11_800L))
        assertEquals("優化", mirror.currentContext())

        // Commit again, then backspace after 3.5s > 3.0s -> must NOT revert
        mirror.onCommitted("系統", nowMs = 20_000L, isCandidateCommit = true)
        assertFalse(mirror.onDeletedBackward(1, nowMs = 23_500L))
        assertEquals("優化系", mirror.currentContext())
    }
}
