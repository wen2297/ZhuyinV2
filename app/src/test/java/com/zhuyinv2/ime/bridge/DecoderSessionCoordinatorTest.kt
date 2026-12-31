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

        // Rapid burst of 3 keys: only the final (latest sessionId) snapshot should publish
        var callbackCount = 0
        coordinator.pushFuzzyKey('6') { callbackCount++ }
        coordinator.pushFuzzyKey('8') { callbackCount++ }
        coordinator.pushFuzzyKey('1') { callbackCount++ }

        advanceUntilIdle()

        assertEquals(3, fake.callLog.size)
        assertEquals(1, callbackCount)
        assertEquals("key-1", coordinator.snapshot.value.composingReading)
        assertEquals(3L, coordinator.snapshot.value.sessionId)

        // Verify stale sessionId returned by backend is strictly discarded
        fake.forceStaleSessionId = 1L
        coordinator.pushFuzzyKey('2') { callbackCount++ }
        advanceUntilIdle()
        assertEquals(1, callbackCount)
        assertEquals(3L, coordinator.snapshot.value.sessionId)

        coordinator.close()
    }

    @Test
    fun privateModePropagatesToBackend() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeDecoderBackend()
        val coordinator = DecoderSessionCoordinator(backend = fake, customDispatcher = dispatcher)

        coordinator.setPrivateMode(true)
        advanceUntilIdle()

        assertTrue(coordinator.privateMode.value)
        assertTrue(fake.privateModeEnabled)

        coordinator.close()
    }

    @Test
    fun utf8JsonSnapshotParsing() {
        val json = """
            {
              "sessionId": 99,
              "layout": 0,
              "reading": "ㄧㄡ ㄏㄨㄚˋ",
              "dimmingMask": 137438953471,
              "validTonesMask": 15,
              "activeTone": 4,
              "tokenCount": 6,
              "candidates": [
                {"text":"優化","reading":"ㄧㄡ ㄏㄨㄚˋ","consumed":6,"full":true},
                {"text":"優","reading":"ㄧㄡ","consumed":2,"full":false}
              ]
            }
        """.trimIndent()

        val snap = DecodeSnapshot.fromUtf8Json(json.toByteArray(Charsets.UTF_8))
        assertNotNull(snap)
        assertEquals(99L, snap!!.sessionId)
        assertEquals("ㄧㄡ ㄏㄨㄚˋ", snap.composingReading)
        assertEquals(4, snap.activeTone)
        assertEquals(2, snap.candidates.size)
        assertEquals("優化", snap.candidates[0].text)
        assertTrue(snap.candidates[0].isFullSentence)
        assertFalse(snap.candidates[1].isFullSentence)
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
