package com.zhuyinv2.ime.service

import android.text.InputType
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.core.view.inputmethod.EditorInfoCompat

/**
 * Safe, batch-edited InputConnection wrapper for ZhuyinV2.
 *
 * Guarantees:
 * - Every text commit and composing update is wrapped in `beginBatchEdit` / `endBatchEdit`.
 * - Uses strictly `commitText`, `setComposingText`, and `finishComposingText`
 *   (NEVER simulates Chinese characters via KeyEvent).
 * - Compatible with Chrome, WebView, LINE, and modern Android 15–17 editors.
 */
object SafeInputConnection {

    fun isPrivateEditor(editorInfo: EditorInfo?): Boolean {
        if (editorInfo == null) return false
        return isPrivateField(editorInfo.inputType, editorInfo.imeOptions)
    }

    fun isPrivateField(inputType: Int, imeOptions: Int): Boolean {
        if ((imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0) {
            return true
        }
        val cls = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        return when (cls) {
            InputType.TYPE_CLASS_TEXT -> {
                variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            }
            InputType.TYPE_CLASS_NUMBER -> {
                variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            }
            else -> false
        }
    }

    /**
     * Phase 3A zero-IPC initial left-context read from EditorInfo (no Binder round-trip).
     * Returns null when the editor did not supply initial surrounding text.
     */
    fun readInitialLeftContext(editorInfo: EditorInfo?, maxChars: Int = 6): String? {
        if (editorInfo == null || maxChars <= 0) return null
        return runCatching {
            EditorInfoCompat.getInitialTextBeforeCursor(editorInfo, maxChars, 0)?.toString()
        }.getOrNull()
    }

    /**
     * Fallback / out-of-band resync reader for up to `maxChars` preceding the cursor.
     * Never called on the per-keystroke hot path or in private mode.
     */
    fun readLeftContext(ic: InputConnection?, maxChars: Int = 6): String {
        if (ic == null || maxChars <= 0) return ""
        return runCatching {
            ic.getTextBeforeCursor(maxChars, 0)?.toString().orEmpty()
        }.getOrDefault("")
    }

    fun setComposing(ic: InputConnection?, text: CharSequence): Boolean {
        if (ic == null) return false
        if (text.isEmpty()) return clearComposing(ic)
        ic.beginBatchEdit()
        return try {
            ic.setComposingText(text, 1)
        } finally {
            ic.endBatchEdit()
        }
    }

    /**
     * Removes the composing region WITHOUT committing it.
     *
     * Regression fix (2027-01-01): clearing used to call only
     * `finishComposingText()`, which commits whatever preview text was in
     * the editor -- so deleting every Bopomofo token (or swipe-clearing)
     * left an unselected guessed character behind as real text. Replacing
     * the composing text with empty first, then finishing, deletes it.
     */
    fun clearComposing(ic: InputConnection?): Boolean {
        if (ic == null) return false
        ic.beginBatchEdit()
        return try {
            val replaced = ic.setComposingText("", 1)
            val finished = ic.finishComposingText()
            replaced || finished
        } finally {
            ic.endBatchEdit()
        }
    }

    fun commitText(ic: InputConnection?, text: CharSequence): Boolean {
        if (ic == null || text.isEmpty()) return false
        ic.beginBatchEdit()
        return try {
            ic.commitText(text, 1)
        } finally {
            ic.endBatchEdit()
        }
    }

    fun commitAndUpdateComposing(
        ic: InputConnection?,
        committed: CharSequence,
        remainingComposing: CharSequence,
    ): Boolean {
        if (ic == null) return false
        ic.beginBatchEdit()
        return try {
            if (committed.isNotEmpty()) {
                ic.commitText(committed, 1)
            }
            if (remainingComposing.isNotEmpty()) {
                ic.setComposingText(remainingComposing, 1)
            } else {
                ic.finishComposingText()
            }
        } finally {
            ic.endBatchEdit()
        }
    }

    fun finishComposing(ic: InputConnection?): Boolean {
        if (ic == null) return false
        ic.beginBatchEdit()
        return try {
            ic.finishComposingText()
        } finally {
            ic.endBatchEdit()
        }
    }

    fun deleteBackwardWhenNotComposing(ic: InputConnection?): Boolean {
        if (ic == null) return false
        ic.beginBatchEdit()
        return try {
            val selected = ic.getSelectedText(0)
            if (!selected.isNullOrEmpty()) {
                ic.commitText("", 1)
            } else {
                ic.deleteSurroundingTextInCodePoints(1, 0)
            }
        } finally {
            ic.endBatchEdit()
        }
    }

    /**
     * Deletes a logical chunk/word backward on Backspace left-swipe when idle.
     */
    fun deleteWordBackwardWhenNotComposing(ic: InputConnection?): Boolean {
        if (ic == null) return false
        ic.beginBatchEdit()
        return try {
            val selected = ic.getSelectedText(0)
            if (!selected.isNullOrEmpty()) {
                ic.commitText("", 1)
            } else {
                val before = ic.getTextBeforeCursor(12, 0)?.toString().orEmpty()
                val deleteCount = computeBackwardChunkCodePoints(before)
                if (deleteCount > 0) {
                    ic.deleteSurroundingTextInCodePoints(deleteCount, 0)
                } else {
                    false
                }
            }
        } finally {
            ic.endBatchEdit()
        }
    }

    internal fun computeBackwardChunkCodePoints(before: String): Int {
        if (before.isEmpty()) return 0
        val cps = before.codePoints().toArray()
        var i = cps.size - 1
        // Skip trailing whitespace
        while (i >= 0 && Character.isWhitespace(cps[i])) {
            i--
        }
        if (i < 0) return cps.size
        val last = cps[i]
        val isAsciiWord = last < 128 && (Character.isLetterOrDigit(last) || last == '_'.code)
        return if (isAsciiWord) {
            while (i >= 0 && cps[i] < 128 && (Character.isLetterOrDigit(cps[i]) || cps[i] == '_'.code)) {
                i--
            }
            (cps.size - 1 - i).coerceAtLeast(1)
        } else {
            // For CJK / punctuation, delete up to 2–4 contiguous non-whitespace CJK chars cleanly
            val maxCjkChunk = 4
            var count = 0
            while (i >= 0 && count < maxCjkChunk && !Character.isWhitespace(cps[i]) && cps[i] >= 128) {
                i--
                count++
            }
            (cps.size - 1 - i).coerceAtLeast(1)
        }
    }

    /**
     * Moves editor cursor horizontally by `delta` characters (negative = left, positive = right).
     * Uses DPAD navigation KeyEvents strictly for cursor control (never for Chinese text input).
     */
    fun moveCursor(ic: InputConnection?, delta: Int): Boolean {
        if (ic == null || delta == 0) return false
        val keyCode = if (delta < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
        val steps = kotlin.math.abs(delta).coerceAtMost(8)
        ic.beginBatchEdit()
        return try {
            repeat(steps) {
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            }
            true
        } finally {
            ic.endBatchEdit()
        }
    }

    fun performEnterOrAction(ic: InputConnection?, editorInfo: EditorInfo?): Boolean {
        if (ic == null) return false
        val imeOptions = editorInfo?.imeOptions ?: 0
        val actionId = imeOptions and EditorInfo.IME_MASK_ACTION
        val noEnterAction = (imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
        val isMultiLine = editorInfo != null &&
            (editorInfo.inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0

        if (!noEnterAction && !isMultiLine &&
            actionId != EditorInfo.IME_ACTION_NONE &&
            actionId != EditorInfo.IME_ACTION_UNSPECIFIED
        ) {
            return ic.performEditorAction(actionId)
        }
        return commitText(ic, "\n")
    }
}
