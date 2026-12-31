package com.zhuyinv2.ime.service

import android.text.InputType
import android.view.inputmethod.EditorInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SafeInputConnectionTest {

    @Test
    fun detectsPasswordAndNoPersonalizedLearningAsPrivate() {
        assertTrue(
            SafeInputConnection.isPrivateField(
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
                imeOptions = 0,
            )
        )
        assertTrue(
            SafeInputConnection.isPrivateField(
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
                imeOptions = 0,
            )
        )
        assertTrue(
            SafeInputConnection.isPrivateField(
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
                imeOptions = 0,
            )
        )
        assertTrue(
            SafeInputConnection.isPrivateField(
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
                imeOptions = 0,
            )
        )
        assertTrue(
            SafeInputConnection.isPrivateField(
                inputType = InputType.TYPE_CLASS_TEXT,
                imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING,
            )
        )
    }

    @Test
    fun standardTextFieldIsNotPrivate() {
        assertFalse(
            SafeInputConnection.isPrivateField(
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_NORMAL,
                imeOptions = EditorInfo.IME_ACTION_SEND,
            )
        )
        assertFalse(SafeInputConnection.isPrivateEditor(null))
    }

    @Test
    fun computesBackwardWordChunkCodePoints() {
        assertEquals(5, SafeInputConnection.computeBackwardChunkCodePoints("hello world"))
        assertEquals(4, SafeInputConnection.computeBackwardChunkCodePoints("今天晚上一起去台北"))
        assertEquals(0, SafeInputConnection.computeBackwardChunkCodePoints(""))
    }
}
