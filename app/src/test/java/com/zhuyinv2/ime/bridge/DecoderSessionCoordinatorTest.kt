package com.zhuyinv2.ime.bridge

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeDecoderBackend : DecoderBackend {
    override var isReady: Boolean = true
    var privateModeEnabled: Boolean = false
    var recordedLeftContext: String = ""
    val forgottenWords = mutableSetOf<String>()
    val lockedSpans = mutableListOf<String>()
    val callLog = mutableListOf<String>()
    var forceStaleSessionId: Long? = null

    override fun initFromFd(fd: Int, offset: Long, length: Long, layoutId: Int): Boolean = true
    override fun initFromPath(path: String, layoutId: Int): Boolean = true

    override fun setLayout(layoutId: Int, sessionId: Long, topK: Int): DecodeSnapshot {
        callLog.add("layout:$layoutId")
        return DecodeSnapshot(sessionId = sessionId, layoutId = layoutId)
    }

    override fun setPrivateMode(enabled: Boolean) {
        privateModeEnabled = enabled
        callLog.add("private:$enabled")
    }

    override fun setLeftContext(text: String) {
        recordedLeftContext = text
        callLog.add("ctx:$text")
    }

    override fun pushFuzzyKey(keyByte: Int, sessionId: Long, topK: Int): DecodeSnapshot {
        val ch = keyByte.toChar()
        callLog.add("key:$ch:sid=$sessionId")
        val returnedSid = forceStaleSessionId ?: sessionId
        return DecodeSnapshot(
            sessionId = returnedSid,
            composingReading = "key-$ch",
            tokenCount = 1,
            candidates = listOf(CandidateItem("優化", "ㄧㄡ ㄏㄨㄚˋ", 1, true)),
        )
    }

    override fun pushExactSymbol(symId: Int, sessionId: Long, topK: Int): DecodeSnapshot =
        DecodeSnapshot(sessionId = sessionId, tokenCount = 1)

    override fun cycleTone(sessionId: Long, topK: Int): DecodeSnapshot =
        DecodeSnapshot(sessionId = sessionId, activeTone = 2, tokenCount = 1)

    override fun pushTone(tone: Int, sessionId: Long, topK: Int): DecodeSnapshot =
        DecodeSnapshot(sessionId = sessionId, activeTone = tone, tokenCount = 1)

    override fun backspace(sessionId: Long, topK: Int): DecodeSnapshot =
        DecodeSnapshot(sessionId = sessionId, tokenCount = 0)

    override fun commitCandidate(
        text: String,
        consumedTokens: Int,
        sessionId: Long,
        topK: Int,
    ): DecodeSnapshot = DecodeSnapshot(sessionId = sessionId, tokenCount = 0)

    override fun setFocusSpan(
        startToken: Int,
        endToken: Int,
        sessionId: Long,
        topK: Int,
    ): DecodeSnapshot = DecodeSnapshot(
        sessionId = sessionId,
        focusStart = startToken,
        focusEnd = endToken,
        tokenCount = 6,
    )

    override fun lockSpan(
        startToken: Int,
        endToken: Int,
        text: String,
        reading: String,
        sessionId: Long,
        topK: Int,
    ): DecodeSnapshot {
        lockedSpans.add("$startToken..$endToken:$text")
        return DecodeSnapshot(
            sessionId = sessionId,
            tokenCount = 6,
            segments = listOf(ComposingSegment(text, reading, startToken, endToken, locked = true)),
        )
    }

    override fun forgetCandidate(text: String, sessionId: Long, topK: Int): DecodeSnapshot {
        forgottenWords.add(text)
        return DecodeSnapshot(sessionId = sessionId, tokenCount = 1)
    }

    override fun exportPersonalJson(): String =
        "{\"version\":1,\"clock\":2,\"entries\":[],\"excluded\":[]}"

    override fun importPersonalJson(json: String, replace: Boolean): Int = 1

    override fun clear(sessionId: Long, topK: Int): DecodeSnapshot =
        DecodeSnapshot(sessionId = sessionId, tokenCount = 0)

    override fun close() {
        isReady = false
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class DecoderSessionCoordinatorTest {

    @Test
    fun serializedKeystrokesAndStaleSessionDropped() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeDecoderBackend()
        val coordinator = DecoderSessionCoordinator(backend = fake, customDispatcher = dispatcher)

        var callbackCount = 0
        coordinator.pushFuzzyKey('6') { callbackCount++ }
        coordinator.pushFuzzyKey('8') { callbackCount++ }
        coordinator.pushFuzzyKey('1') { callbackCount++ }

        advanceUntilIdle()

        assertEquals(3, fake.callLog.size)
        assertEquals(1, callbackCount)
        assertEquals("key-1", coordinator.snapshot.value.composingReading)
        assertEquals(3L, coordinator.snapshot.value.sessionId)

        fake.forceStaleSessionId = 1L
        coordinator.pushFuzzyKey('2') { callbackCount++ }
        advanceUntilIdle()
        assertEquals(1, callbackCount)
        assertEquals(3L, coordinator.snapshot.value.sessionId)

        coordinator.close()
    }

    @Test
    fun privateModeBlocksForgetAndPropagates() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeDecoderBackend()
        val coordinator = DecoderSessionCoordinator(backend = fake, customDispatcher = dispatcher)

        coordinator.setPrivateMode(true)
        coordinator.forgetCandidate("優化")
        advanceUntilIdle()

        assertTrue(coordinator.privateMode.value)
        assertTrue(fake.privateModeEnabled)
        assertTrue(fake.forgottenWords.isEmpty())

        coordinator.setPrivateMode(false)
        coordinator.forgetCandidate("優化")
        advanceUntilIdle()
        assertTrue(fake.forgottenWords.contains("優化"))

        coordinator.close()
    }

    @Test
    fun focusSpanLockAndLeftContextFlow() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeDecoderBackend()
        val coordinator = DecoderSessionCoordinator(backend = fake, customDispatcher = dispatcher)

        coordinator.setLeftContext("我們明天")
        coordinator.setFocusSpan(0, 6)
        advanceUntilIdle()
        assertEquals("我們明天", fake.recordedLeftContext)
        assertTrue(coordinator.snapshot.value.isFocusEditing)

        coordinator.lockSpan(0, 6, "金天", "ㄐㄧㄣ ㄊㄧㄢ")
        advanceUntilIdle()
        assertFalse(coordinator.snapshot.value.isFocusEditing)
        assertEquals(1, coordinator.snapshot.value.segments.size)
        assertTrue(coordinator.snapshot.value.segments[0].locked)

        coordinator.close()
    }

    @Test
    fun utf8JsonSnapshotParsingWithSegmentsAndCorrection() {
        val json = """
            {
              "sessionId": 99,
              "layout": 0,
              "reading": "ㄧㄡ ㄏㄨㄚˋ",
              "dimmingMask": 137438953471,
              "validTonesMask": 15,
              "activeTone": 4,
              "tokenCount": 6,
              "focusStart": 0,
              "focusEnd": 6,
              "segments": [
                {"text":"優化","reading":"ㄧㄡ ㄏㄨㄚˋ","start":0,"end":6,"locked":true}
              ],
              "candidates": [
                {"text":"優化","reading":"ㄧㄡ ㄏㄨㄚˋ","consumed":6,"full":true,"correction":false},
                {"text":"演算法","reading":"ㄧㄢˇ ㄙㄨㄢˋ ㄈㄚˇ","consumed":6,"full":true,"correction":true}
              ]
            }
        """.trimIndent()

        val snap = DecodeSnapshot.fromUtf8Json(json.toByteArray(Charsets.UTF_8))
        assertNotNull(snap)
        assertEquals(99L, snap!!.sessionId)
        assertTrue(snap.isFocusEditing)
        assertEquals(1, snap.segments.size)
        assertTrue(snap.segments[0].locked)
        assertEquals(2, snap.candidates.size)
        assertFalse(snap.candidates[0].isCorrection)
        assertTrue(snap.candidates[1].isCorrection)
    }

    @Test
    fun allThreeLayoutsCoverAll37BopomofoSymbolsWithoutDuplicates() {
        val expected = BopomofoSymbols.ALL_SYMBOLS.toSet()
        assertEquals(37, expected.size)

        for (layout in KeyboardLayout.entries) {
            val allChars = (layout.gridKeys + layout.extraBottomKeys)
                .joinToString(separator = "") { it.symbols }
            assertEquals("Layout ${layout.name} total symbol count", 37, allChars.length)
            assertEquals("Layout ${layout.name} unique symbol set", expected, allChars.toSet())
        }
    }

    @Test
    fun phonologicalDimmingMaskChecksIndividualSymbols() {
        val idxI = BopomofoSymbols.symbolIndex('ㄧ')
        val idxYu = BopomofoSymbols.symbolIndex('ㄩ')
        val mask = (1L shl idxI) or (1L shl idxYu)

        assertTrue(BopomofoSymbols.isSymbolBright(mask, 'ㄧ'))
        assertTrue(BopomofoSymbols.isSymbolBright(mask, 'ㄩ'))
        assertFalse(BopomofoSymbols.isSymbolBright(mask, 'ㄨ'))
        assertFalse(BopomofoSymbols.isSymbolBright(mask, 'ㄚ'))
    }
}
