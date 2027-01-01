package com.zhuyinv2.ime.service

/**
 * Phase 3A Zero-IPC Left Context Mirror.
 *
 * Maintains a local shadow of the preceding ~6 CJK characters and expected editor selection
 * coordinates so keystrokes, candidate commits, and backspaces NEVER perform synchronous
 * `InputConnection.getTextBeforeCursor()` Binder IPC on the UI thread.
 *
 * Also tracks the 3-second post-commit undo window so backspacing freshly committed text
 * triggers `DecoderSessionCoordinator.revertRecentCommit()` to prevent personal-lexicon pollution.
 */
class LeftContextMirror(
    private val maxContextChars: Int = MAX_CONTEXT_CHARS,
    private val revertWindowMs: Long = REVERT_WINDOW_MS,
) {
    private val buffer = StringBuilder()
    private var expectedSelStart: Int = -1
    private var expectedSelEnd: Int = -1
    private var lastCommitTimeMs: Long = 0L
    private var lastCommitReverted: Boolean = true
    private var hasAuthoritativeSeed: Boolean = false

    fun currentContext(): String = buffer.toString()

    fun expectedSelectionStart(): Int = expectedSelStart

    fun expectedSelectionEnd(): Int = expectedSelEnd

    /**
     * Seeds the mirror at input-session start from zero-IPC `EditorInfoCompat.getInitialTextBeforeCursor`
     * (or a single one-time fallback read when the editor didn't provide initial surrounding text).
     */
    fun resetFromInitial(
        initialBeforeCursor: CharSequence?,
        selStart: Int,
        selEnd: Int,
    ) {
        buffer.setLength(0)
        if (!initialBeforeCursor.isNullOrEmpty()) {
            buffer.append(trimToTailChars(initialBeforeCursor.toString(), maxContextChars))
        }
        expectedSelStart = selStart
        expectedSelEnd = selEnd
        lastCommitTimeMs = 0L
        lastCommitReverted = true
        hasAuthoritativeSeed = initialBeforeCursor != null
    }

    /** Clears mirror state completely (e.g. in private/password fields). */
    fun clear() {
        buffer.setLength(0)
        expectedSelStart = -1
        expectedSelEnd = -1
        lastCommitTimeMs = 0L
        lastCommitReverted = true
        hasAuthoritativeSeed = false
    }

    /**
     * Updates local mirror on committed text (candidate commit, punctuation, raw char, or paste).
     * Zero Binder IPC.
     */
    fun onCommitted(
        text: CharSequence,
        nowMs: Long,
        isCandidateCommit: Boolean = true,
    ) {
        if (text.isEmpty()) return
        val str = text.toString()
        if (expectedSelStart >= 0 && expectedSelEnd >= 0) {
            val base = minOf(expectedSelStart, expectedSelEnd)
            expectedSelStart = base + str.length
            expectedSelEnd = expectedSelStart
        }
        buffer.append(str)
        trimBufferInPlace()
        if (isCandidateCommit) {
            lastCommitTimeMs = nowMs
            lastCommitReverted = false
        }
    }

    /**
     * Updates local mirror when idle backspace deletes characters before the cursor.
     *
     * @return `true` if this backspace occurred within [revertWindowMs] (3 seconds) of the most
     * recent candidate commit and has not yet triggered a revert, signaling the caller to invoke
     * `coordinator.revertRecentCommit()`.
     */
    fun onDeletedBackward(codePoints: Int, nowMs: Long): Boolean {
        val count = codePoints.coerceAtLeast(1)
        var removedUtf16 = 0
        var remaining = count
        while (remaining > 0 && buffer.isNotEmpty()) {
            val lastIdx = buffer.length - 1
            val cpLen = if (lastIdx > 0 && Character.isLowSurrogate(buffer[lastIdx]) &&
                Character.isHighSurrogate(buffer[lastIdx - 1])
            ) {
                2
            } else {
                1
            }
            buffer.delete(buffer.length - cpLen, buffer.length)
            removedUtf16 += cpLen
            remaining--
        }
        if (expectedSelStart >= 0 && expectedSelEnd >= 0) {
            if (expectedSelStart != expectedSelEnd) {
                val base = minOf(expectedSelStart, expectedSelEnd)
                expectedSelStart = base
                expectedSelEnd = base
            } else {
                val step = if (removedUtf16 > 0) removedUtf16 else count
                expectedSelStart = (expectedSelStart - step).coerceAtLeast(0)
                expectedSelEnd = expectedSelStart
            }
        }
        val shouldRevert = !lastCommitReverted &&
            lastCommitTimeMs > 0L &&
            nowMs >= lastCommitTimeMs &&
            (nowMs - lastCommitTimeMs) <= revertWindowMs
        if (shouldRevert) {
            lastCommitReverted = true
        }
        return shouldRevert
    }

    /**
     * Marks cursor moved by `delta` characters via Spacebar cursor drag so the next
     * `onUpdateSelection` knows to resync context cleanly off the critical frame.
     */
    fun onCursorMoved(delta: Int) {
        if (delta == 0) return
        // Cursor left the end of our locally mirrored tail; invalidate expected selection
        // so the subsequent selection update triggers a clean asynchronous resync.
        expectedSelStart = -1
        expectedSelEnd = -1
        lastCommitReverted = true
    }

    /**
     * Called from `InputMethodService.onUpdateSelection`.
     * Returns `true` ONLY when the editor cursor jumped unexpectedly away from our local
     * shadow (user tapped elsewhere, app edited text, or cursor dragged), so normal typing
     * causes ZERO extra Binder IPC calls.
     */
    fun shouldResyncOnSelection(
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int,
    ): Boolean {
        // While actively composing, selection changes inside the composing span are expected.
        if (candidatesStart >= 0 && candidatesEnd > candidatesStart) {
            return false
        }
        if (newSelStart < 0 || newSelEnd < 0) {
            return false
        }
        if (!hasAuthoritativeSeed) {
            expectedSelStart = newSelStart
            expectedSelEnd = newSelEnd
            return true
        }
        if (expectedSelStart == newSelStart && expectedSelEnd == newSelEnd) {
            return false
        }
        expectedSelStart = newSelStart
        expectedSelEnd = newSelEnd
        lastCommitReverted = true
        return true
    }

    /** Applies the result of an out-of-band asynchronous `getTextBeforeCursor` resync. */
    fun applyAsyncResync(
        beforeCursor: CharSequence?,
        selStart: Int,
        selEnd: Int,
    ) {
        buffer.setLength(0)
        if (!beforeCursor.isNullOrEmpty()) {
            buffer.append(trimToTailChars(beforeCursor.toString(), maxContextChars))
        }
        if (selStart >= 0 && selEnd >= 0) {
            expectedSelStart = selStart
            expectedSelEnd = selEnd
        }
        hasAuthoritativeSeed = true
    }

    private fun trimBufferInPlace() {
        val current = buffer.toString()
        val trimmed = trimToTailChars(current, maxContextChars)
        if (trimmed.length != current.length) {
            buffer.setLength(0)
            buffer.append(trimmed)
        }
    }

    companion object {
        /** Optimal adaptive left-context window converged to ~6 CJK characters. */
        const val MAX_CONTEXT_CHARS: Int = 6
        const val REVERT_WINDOW_MS: Long = 3_000L

        internal fun trimToTailChars(text: String, maxCodePoints: Int): String {
            if (text.isEmpty() || maxCodePoints <= 0) return ""
            val cpCount = text.codePointCount(0, text.length)
            if (cpCount <= maxCodePoints) return text
            val startIdx = text.offsetByCodePoints(0, cpCount - maxCodePoints)
            return text.substring(startIdx)
        }
    }
}
