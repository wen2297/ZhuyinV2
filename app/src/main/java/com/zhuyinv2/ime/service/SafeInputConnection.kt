package com.zhuyinv2.ime.service

import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection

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

    /**
     * Detects password fields and IME_FLAG_NO_PERSONALIZED_LEARNING to enforce strict privacy mode
     * (disabling all learning and transient caches).
     */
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

    fun setComposing(ic: InputConnection?, text: CharSequence): Boolean {
        if (ic == null) return false
        ic.beginBatchEdit()
        return try {
            if (text.isEmpty()) {
                ic.finishComposingText()
            } else {
                ic.setComposingText(text, 1)
            }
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

    /**
     * Deletes selected text or one surrounding Unicode code point cleanly inside a batch edit.
     */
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
     * Performs the editor's IME action (Search / Send / Go / Done / Next) or inserts a newline
     * in multi-line text fields.
     */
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
