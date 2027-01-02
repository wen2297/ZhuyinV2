package com.zhuyinv2.ime.bridge

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

internal class FakeDecoderBackend : DecoderBackend {
    override var isReady: Boolean = true
    var privateModeEnabled: Boolean = false
    var recordedLeftContext: String = ""
    val forgottenWords = mutableSetOf<String>()
    val lockedSpans = mutableListOf<String>()
    val lockedHeadSyllables = mutableListOf<String>()
    val committedLog = mutableListOf<String>()
    val callLog = mutableListOf<String>()
    var forceStaleSessionId: Long? = null
    var activeTokenCount: Int = 0
    var snapshotDecodeCount: Int = 0
    var mutateOnlyCount: Int = 0
    val spatial41Log = mutableListOf<String>()
    val spatialKeyLog = mutableListOf<String>()
    val requestedTopKs = mutableListOf<Int>()
    var revertCount: Int = 0
    var warmUpCount: Int = 0
    var remainingAfterPartialCommit: DecodeSnapshot? = null

    override fun initFromFd(fd: Int, offset: Long, length: Long, layoutId: Int): Boolean = true
    override fun initFromPath(path: String, layoutId: Int): Boolean = true
    override fun warmUp() {
        warmUpCount++
    }

    override fun getSnapshot(sessionId: Long, topK: Int): DecodeSnapshot {
        requestedTopKs.add(topK)
        val cands = (1..topK.coerceAtMost(24)).map { i ->
            CandidateItem("詞$i", "ㄘˊ", activeTokenCount.coerceAtLeast(1), i == 1)
        }
        return DecodeSnapshot(
            sessionId = sessionId,
            composingReading = "expanded-$topK",
            tokenCount = activeTokenCount,
            candidates = cands,
        )
    }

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

    override fun mutateOnly(op: Int, arg: Int) {
        mutateOnlyCount++
        when (op) {
            0 -> { callLog.add("key:${arg.toChar()}:mutate"); activeTokenCount += 1 }
            1 -> { callLog.add("exact:$arg:mutate"); activeTokenCount += 1 }
            4 -> activeTokenCount = (activeTokenCount - 1).coerceAtLeast(0)
        }
    }

    override fun mutateSpatial41Only(symIds: IntArray, logProbsMilli: IntArray, count: Int) {
        mutateOnlyCount++
        activeTokenCount += 1
        spatial41Log.add("mutate:${symIds.take(count).joinToString(",")}")
    }

    override fun pushSpatial41(
        symIds: IntArray,
        logProbsMilli: IntArray,
        count: Int,
        sessionId: Long,
        topK: Int,
    ): DecodeSnapshot {
        snapshotDecodeCount++
        activeTokenCount += 1
        spatial41Log.add("decode:${symIds.take(count).joinToString(",")}")
        return DecodeSnapshot(
            sessionId = sessionId,
            layoutId = KeyboardLayout.DAQIAN_41.id,
            composingReading = "spatial-$count",
            expectingTone = true,
            tokenCount = activeTokenCount,
        )
    }

    override fun mutateSpatialKeyOnly(keyBytes: IntArray, logProbsMilli: IntArray, count: Int) {
        mutateOnlyCount++
        activeTokenCount += 1
        spatialKeyLog.add("mutate:${keyBytes.take(count).joinToString(",") { it.toChar().toString() }}")
    }

    override fun pushSpatialKey(
        keyBytes: IntArray,
        logProbsMilli: IntArray,
        count: Int,
        sessionId: Long,
        topK: Int,
    ): DecodeSnapshot {
        snapshotDecodeCount++
        activeTokenCount += 1
        spatialKeyLog.add("decode:${keyBytes.take(count).joinToString(",") { it.toChar().toString() }}")
        return DecodeSnapshot(
            sessionId = sessionId,
            layoutId = KeyboardLayout.DAQIAN_11.id,
            composingReading = "spatial-key-$count",
            tokenCount = activeTokenCount,
        )
    }

    override fun revertRecentCommit(): Boolean {
        revertCount++
        return true
    }

    override fun pushFuzzyKey(keyByte: Int, sessionId: Long, topK: Int): DecodeSnapshot {
        snapshotDecodeCount++
        requestedTopKs.add(topK)
        val ch = keyByte.toChar()
        callLog.add("key:$ch:sid=$sessionId")
        activeTokenCount += 1
        val returnedSid = forceStaleSessionId ?: sessionId
        return DecodeSnapshot(
            sessionId = returnedSid,
            composingReading = "key-$ch",
            tokenCount = activeTokenCount,
            candidates = listOf(
                CandidateItem("台北車站", "ㄊㄞˊ ㄅㄟˇ ㄔㄜ ㄓㄢˋ", activeTokenCount, true),
                CandidateItem("台", "ㄊㄞˊ", 2.coerceAtMost(activeTokenCount), false),
                CandidateItem("北", "ㄅㄟˇ", 1, false),
            ),
            headSyllables = listOf(
                HeadSyllableOption(syllableId = 10, text = "ㄊㄞ", endToken = 2, selected = false),
                HeadSyllableOption(syllableId = 20, text = "ㄆㄞ", endToken = 2, selected = false),
            ),
        )
    }

    override fun pushExactSymbol(symId: Int, sessionId: Long, topK: Int): DecodeSnapshot {
        callLog.add("exact:$symId:sid=$sessionId")
        activeTokenCount += 1
        return DecodeSnapshot(
            sessionId = sessionId,
            layoutId = KeyboardLayout.DAQIAN_41.id,
            tokenCount = activeTokenCount,
            candidates = listOf(CandidateItem("順", "ㄕㄨㄣˋ", activeTokenCount, true)),
        )
    }

    override fun cycleTone(sessionId: Long, topK: Int): DecodeSnapshot =
        DecodeSnapshot(sessionId = sessionId, activeTone = 2, tokenCount = activeTokenCount.coerceAtLeast(1))

    override fun pushTone(tone: Int, sessionId: Long, topK: Int): DecodeSnapshot =
        DecodeSnapshot(sessionId = sessionId, activeTone = tone, tokenCount = activeTokenCount.coerceAtLeast(1))

    override fun backspace(sessionId: Long, topK: Int): DecodeSnapshot {
        activeTokenCount = (activeTokenCount - 1).coerceAtLeast(0)
        return DecodeSnapshot(sessionId = sessionId, tokenCount = activeTokenCount)
    }

    override fun commitCandidate(
        text: String,
        consumedTokens: Int,
        sessionId: Long,
        topK: Int,
    ): DecodeSnapshot {
        committedLog.add("$text:$consumedTokens")
        callLog.add("commit:$text:$consumedTokens:sid=$sessionId")
        val remaining = (activeTokenCount - consumedTokens).coerceAtLeast(0)
        activeTokenCount = remaining
        val overrideSnap = remainingAfterPartialCommit
        if (remaining > 0 && overrideSnap != null) {
            return overrideSnap.copy(sessionId = sessionId, tokenCount = remaining)
        }
        return if (remaining > 0) {
            DecodeSnapshot(
                sessionId = sessionId,
                composingReading = "rem-$remaining",
                tokenCount = remaining,
                segments = listOf(ComposingSegment("北車站", "ㄅㄟˇ ㄔㄜ ㄓㄢˋ", 0, remaining, false)),
                candidates = listOf(CandidateItem("北車站", "ㄅㄟˇ ㄔㄜ ㄓㄢˋ", remaining, true)),
            )
        } else {
            DecodeSnapshot(sessionId = sessionId, tokenCount = 0)
        }
    }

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

    override fun lockHeadSyllable(
        syllableId: Int,
        endToken: Int,
        sessionId: Long,
        topK: Int,
    ): DecodeSnapshot {
        lockedHeadSyllables.add("$syllableId:$endToken")
        return DecodeSnapshot(
            sessionId = sessionId,
            tokenCount = activeTokenCount.coerceAtLeast(2),
            headSyllables = listOf(
                HeadSyllableOption(syllableId = syllableId, text = "ㄊㄞ", endToken = endToken, selected = syllableId >= 0),
            ),
            candidates = listOf(CandidateItem("台北", "ㄊㄞˊ ㄅㄟˇ", 4, true)),
        )
    }

    override fun forgetCandidate(text: String, sessionId: Long, topK: Int): DecodeSnapshot {
        forgottenWords.add(text)
        return DecodeSnapshot(sessionId = sessionId, tokenCount = 1)
    }

    override fun exportPersonalJson(): String =
        "{\"version\":1,\"clock\":2,\"entries\":[],\"excluded\":[]}"

    override fun importPersonalJson(json: String, replace: Boolean): Int = 1

    override fun clear(sessionId: Long, topK: Int): DecodeSnapshot {
        activeTokenCount = 0
        return DecodeSnapshot(sessionId = sessionId, tokenCount = 0)
    }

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
        assertEquals("key-1", coordinator.candidateBarState.value.composingReading)
        assertTrue(coordinator.keycapVisualState.value.hasTokens)

        fake.forceStaleSessionId = 1L
        coordinator.pushFuzzyKey('2') { callbackCount++ }
        advanceUntilIdle()
        assertEquals(1, callbackCount)
        assertEquals(3L, coordinator.snapshot.value.sessionId)

        coordinator.close()
    }

    @Test
    fun burstCoalescesToSingleDecode() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeDecoderBackend()
        val coordinator = DecoderSessionCoordinator(backend = fake, customDispatcher = dispatcher)
        var callbacks = 0
        repeat(5) { coordinator.pushFuzzyKey('2') { callbacks++ } }
        advanceUntilIdle()
        assertEquals(4, fake.mutateOnlyCount)
        assertEquals(1, fake.snapshotDecodeCount)
        assertEquals(1, callbacks)
        assertEquals(5, coordinator.snapshot.value.tokenCount)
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
        assertTrue(coordinator.candidateBarState.value.isFocusEditing)

        coordinator.lockSpan(0, 6, "金天", "ㄐㄧㄣ ㄊㄧㄢ")
        advanceUntilIdle()
        assertFalse(coordinator.snapshot.value.isFocusEditing)
        assertEquals(1, coordinator.snapshot.value.segments.size)
        assertTrue(coordinator.snapshot.value.segments[0].locked)

        coordinator.close()
    }

    @Test
    fun lingxiHeadSyllableLockUpdatesVisualState() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeDecoderBackend()
        val coordinator = DecoderSessionCoordinator(backend = fake, customDispatcher = dispatcher)

        coordinator.pushFuzzyKey('4')
        coordinator.pushFuzzyKey('2')
        advanceUntilIdle()
        assertEquals(2, coordinator.keycapVisualState.value.headSyllables.size)

        coordinator.lockHeadSyllable(10, 2)
        advanceUntilIdle()
        assertEquals(listOf("10:2"), fake.lockedHeadSyllables)
        assertTrue(coordinator.keycapVisualState.value.headSyllables.first().selected)
        assertEquals("台北", coordinator.candidateBarState.value.candidates.first().text)

        coordinator.close()
    }

    @Test
    fun utf8JsonSnapshotParsingWithSegmentsHeadSyllablesAndCorrection() {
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
              "headSyllables": [
                {"sid":312,"text":"ㄊㄞ","end":2,"selected":true},
                {"sid":313,"text":"ㄆㄞ","end":2,"selected":false},
                {"sid":313,"text":"ㄆㄞ","end":2,"selected":false}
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
        assertEquals(2, snap.headSyllables.size)
        assertEquals(312, snap.headSyllables[0].syllableId)
        assertEquals("ㄊㄞ", snap.headSyllables[0].text)
        assertEquals(2, snap.headSyllables[0].endToken)
        assertTrue(snap.headSyllables[0].selected)
        assertEquals(313, snap.headSyllables[1].syllableId)
        assertEquals(2, snap.headSyllables[1].endToken)
        assertEquals(2, snap.candidates.size)
        assertFalse(snap.candidates[0].isCorrection)
        assertTrue(snap.candidates[1].isCorrection)
    }

    @Test
    fun allFourLayoutsCoverAll37BopomofoSymbolsWithoutDuplicates() {
        val expected = BopomofoSymbols.ALL_SYMBOLS.toSet()
        assertEquals(37, expected.size)

        // All 3 nine-grid layouts
        for (layout in KeyboardLayout.entries.filter { it.isNineGrid }) {
            val allChars = (layout.gridKeys + layout.extraBottomKeys)
                .joinToString(separator = "") { it.symbols }
            assertEquals("Layout ${layout.name} total symbol count", 37, allChars.length)
            assertEquals("Layout ${layout.name} unique symbol set", expected, allChars.toSet())
        }

        // Standard 41-key Daqian full keyboard (37 Bopomofo + 4 tone keys);
        // ㄦ sits in the bottom action row since 2027-01-02.
        val all41 = Daqian41Layout.ALL_ROWS.flatten() + Daqian41Layout.BOTTOM_ER
        assertEquals(41, all41.size)
        val bopo41 = all41.filterIsInstance<Daqian41Key.Bopomofo>().map { it.symbol }
        val tones41 = all41.filterIsInstance<Daqian41Key.Tone>()
        assertEquals(37, bopo41.size)
        assertEquals(expected, bopo41.toSet())
        assertEquals(4, tones41.size)
        assertTrue(tones41.all { it.guardDownward })
    }

    @Test
    fun phonologicalDimmingMaskChecksIndividualSymbolsAndPackedBits() {
        val idxI = BopomofoSymbols.symbolIndex('ㄧ')
        val idxYu = BopomofoSymbols.symbolIndex('ㄩ')
        val mask = (1L shl idxI) or (1L shl idxYu)

        assertTrue(BopomofoSymbols.isSymbolBright(mask, 'ㄧ'))
        assertTrue(BopomofoSymbols.isSymbolBright(mask, 'ㄩ'))
        assertFalse(BopomofoSymbols.isSymbolBright(mask, 'ㄨ'))
        assertFalse(BopomofoSymbols.isSymbolBright(mask, 'ㄚ'))

        val bits = BopomofoSymbols.keyDimBits(mask, "ㄧㄨㄩ")
        assertEquals(0b101, bits)
    }

    @Test
    fun phase3aSpatial41BurstCoalescingExpectingToneAndRevertDispatch() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeDecoderBackend()
        val coordinator = DecoderSessionCoordinator(backend = fake, customDispatcher = dispatcher)

        // Two rapid 41-key spatial taps coalesce: first mutates only, second decodes once
        coordinator.pushSpatial41(intArrayOf(33, 32), intArrayOf(0, -180), 2)
        coordinator.pushSpatial41(intArrayOf(28, 32), intArrayOf(0, -160), 2)
        advanceUntilIdle()

        assertEquals(listOf("mutate:33,32", "decode:28,32"), fake.spatial41Log)
        assertTrue(coordinator.keycapVisualState.value.expectingTone)

        // ExpectingTone parses from Rust JSON snapshot
        val json = """{"sessionId":7,"layout":3,"reading":"ㄐㄧㄢ","expectingTone":true,"tokenCount":3}"""
        val parsed = DecodeSnapshot.fromUtf8Json(json.toByteArray(Charsets.UTF_8))
        assertNotNull(parsed)
        assertTrue(parsed!!.expectingTone)
        assertTrue(parsed.toKeycapVisualState().expectingTone)

        // Revert dispatch works in normal mode and is blocked in private mode
        coordinator.revertRecentCommit()
        advanceUntilIdle()
        assertEquals(1, fake.revertCount)

        coordinator.setPrivateMode(true)
        coordinator.revertRecentCommit()
        advanceUntilIdle()
        assertEquals(1, fake.revertCount)

        coordinator.close()
    }

    @Test
    fun nineGridSpatialKeyBurstCoalescingAndSingleChoiceFallback() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeDecoderBackend()
        val coordinator = DecoderSessionCoordinator(backend = fake, customDispatcher = dispatcher)

        // Two rapid nine-grid edge taps coalesce: first mutates only, second decodes once.
        coordinator.pushSpatialKey(intArrayOf('8'.code, '7'.code), intArrayOf(-60, -150), 2)
        coordinator.pushSpatialKey(intArrayOf('6'.code, '5'.code), intArrayOf(-40, -300), 2)
        advanceUntilIdle()
        assertEquals(listOf("mutate:8,7", "decode:6,5"), fake.spatialKeyLog)

        // Single-choice (SUC anchor) degrades to a plain fuzzy key.
        coordinator.pushSpatialKey(intArrayOf('7'.code), intArrayOf(0), 1)
        advanceUntilIdle()
        assertTrue(fake.callLog.any { it.startsWith("key:7:") })
        assertEquals(2, fake.spatialKeyLog.size)

        coordinator.close()
    }

    @Test
    fun phase3bBinaryWireFormatZhb1RoundTripAndLazyTopKExpansion() = runTest {
        // 1. Construct a valid ZHB1 compact little-endian binary payload matching Rust snapshot_to_binary
        val readingBytes = "ㄧㄡ ㄏㄨㄚˋ".toByteArray(Charsets.UTF_8)
        val headTextBytes = "ㄊㄞ".toByteArray(Charsets.UTF_8)
        val segTextBytes = "優化".toByteArray(Charsets.UTF_8)
        val cand1Text = "優化".toByteArray(Charsets.UTF_8)
        val cand2Text = "演算法".toByteArray(Charsets.UTF_8)
        val cand2Read = "ㄧㄢˇ ㄙㄨㄢˋ ㄈㄚˇ".toByteArray(Charsets.UTF_8)

        val buf = java.nio.ByteBuffer.allocate(512).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buf.put('Z'.code.toByte()).put('H'.code.toByte()).put('B'.code.toByte()).put('1'.code.toByte())
        buf.putLong(77L) // sessionId
        buf.put(3.toByte()) // layout = DAQIAN_41
        buf.put(0x1F.toByte()) // validTonesMask
        buf.put(4.toByte()) // activeTone
        buf.put(1.toByte()) // flags: expectingTone = true
        buf.putLong(0x1F_FFFF_FFFFL) // dimmingMask
        buf.putShort(6.toShort()) // tokenCount
        buf.putShort(0.toShort()) // focusStart
        buf.putShort(6.toShort()) // focusEnd

        fun putUtf8(b: ByteArray) {
            buf.putShort(b.size.toShort())
            buf.put(b)
        }
        putUtf8(readingBytes)

        // 2 head syllables (with 1 duplicate to verify dedup)
        buf.putShort(2.toShort())
        repeat(2) {
            buf.putShort(312.toShort()) // sid
            buf.putShort(2.toShort()) // endToken
            buf.put(1.toByte()) // selected = true
            putUtf8(headTextBytes)
        }

        // 1 segment
        buf.putShort(1.toShort())
        buf.putShort(0.toShort())
        buf.putShort(6.toShort())
        buf.put(1.toByte()) // locked = true
        putUtf8(segTextBytes)
        putUtf8(readingBytes)

        // 2 candidates (startToken u16 + consumedTokens u16 + flags u8 + text + reading)
        buf.putShort(2.toShort())
        buf.putShort(0.toShort()) // startToken
        buf.putShort(6.toShort()) // consumed
        buf.put(1.toByte()) // full = true, correction = false
        putUtf8(cand1Text)
        putUtf8(readingBytes)

        buf.putShort(2.toShort()) // startToken (segment candidate after locked prefix)
        buf.putShort(6.toShort()) // consumed
        buf.put(3.toByte()) // full = true, correction = true
        putUtf8(cand2Text)
        putUtf8(cand2Read)

        val wireBytes = ByteArray(buf.position())
        buf.flip()
        buf.get(wireBytes)

        val parsed = DecodeSnapshot.fromWireBytes(wireBytes)
        assertNotNull(parsed)
        assertEquals(77L, parsed!!.sessionId)
        assertEquals(3, parsed.layoutId)
        assertEquals(4, parsed.activeTone)
        assertTrue(parsed.expectingTone)
        assertEquals("ㄧㄡ ㄏㄨㄚˋ", parsed.composingReading)
        assertEquals(6, parsed.tokenCount)
        assertTrue(parsed.isFocusEditing)
        assertEquals(1, parsed.headSyllables.size) // deduplicated!
        assertEquals("ㄊㄞ", parsed.headSyllables[0].text)
        assertTrue(parsed.headSyllables[0].selected)
        assertEquals(1, parsed.segments.size)
        assertEquals("優化", parsed.segments[0].text)
        assertTrue(parsed.segments[0].locked)
        assertEquals(2, parsed.candidates.size)
        assertEquals("優化", parsed.candidates[0].text)
        assertEquals(0, parsed.candidates[0].startToken)
        assertTrue(parsed.candidates[0].isFullSentence)
        assertFalse(parsed.candidates[0].isCorrection)
        assertEquals("演算法", parsed.candidates[1].text)
        assertEquals(2, parsed.candidates[1].startToken)
        assertTrue(parsed.candidates[1].isCorrection)

        // 2. Lazy Top-K expansion: fast keystroke requests topK=12; expandCandidates() requests topK=72
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeDecoderBackend()
        val coordinator = DecoderSessionCoordinator(backend = fake, customDispatcher = dispatcher)

        coordinator.pushFuzzyKey('1')
        advanceUntilIdle()
        assertEquals(listOf(DecoderSessionCoordinator.DEFAULT_FAST_TOP_K), fake.requestedTopKs)

        coordinator.expandCandidates()
        advanceUntilIdle()
        assertEquals(
            listOf(
                DecoderSessionCoordinator.DEFAULT_FAST_TOP_K,
                DecoderSessionCoordinator.EXPANDED_TOP_K,
            ),
            fake.requestedTopKs,
        )
        assertTrue(coordinator.candidateBarState.value.candidates.size > 12)

        coordinator.close()
    }

    @Test
    fun phase4NextWordPredictionPopulatesAfterCommitAndClearsOnNextKey() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = object : DecoderBackend by FakeDecoderBackend() {
            override fun commitCandidate(text: String, consumedTokens: Int, sessionId: Long, topK: Int): DecodeSnapshot =
                DecodeSnapshot(sessionId = sessionId, tokenCount = 0)
            override fun pushFuzzyKey(keyByte: Int, sessionId: Long, topK: Int): DecodeSnapshot =
                DecodeSnapshot(sessionId = sessionId, tokenCount = 1, composingReading = "ㄊ")
            override fun predictNextWords(prevWord: String, topK: Int): List<String> = when (prevWord) {
                "台北" -> listOf("車站", "捷運", "101")
                "車站" -> listOf("附近", "出口")
                else -> emptyList()
            }
        }
        val coordinator = DecoderSessionCoordinator(backend = fake, customDispatcher = dispatcher)

        coordinator.commitCandidate(CandidateItem("台北", "ㄊㄞˊ ㄅㄟˇ", 2, true))
        advanceUntilIdle()
        assertEquals(listOf("車站", "捷運", "101"), coordinator.nextWordPredictions.value)

        // Tapping a predicted next word chains into the next set of predictions
        coordinator.commitNextWordPrediction("車站")
        advanceUntilIdle()
        assertEquals(listOf("附近", "出口"), coordinator.nextWordPredictions.value)

        // Starting a new keystroke automatically clears next-word predictions
        coordinator.pushFuzzyKey('1')
        advanceUntilIdle()
        assertTrue(coordinator.nextWordPredictions.value.isEmpty())

        coordinator.close()
    }

    @Test
    fun publishSkipsEqualBarAndVisualStates() = runTest {
        // Frame-drop guard: republishing an unchanged snapshot (e.g. clear on
        // an already-empty composition) must not swap in new state instances,
        // or Compose collectors wake for a frame with no visual difference.
        val dispatcher = StandardTestDispatcher(testScheduler)
        val coordinator = DecoderSessionCoordinator(
            backend = FakeDecoderBackend(),
            customDispatcher = dispatcher,
        )
        coordinator.clear()
        advanceUntilIdle()
        val barBefore = coordinator.candidateBarState.value
        val visualBefore = coordinator.keycapVisualState.value

        coordinator.clear()
        advanceUntilIdle()
        assertSame(barBefore, coordinator.candidateBarState.value)
        assertSame(visualBefore, coordinator.keycapVisualState.value)

        // A real change still publishes.
        coordinator.pushFuzzyKey('2')
        advanceUntilIdle()
        assertTrue(coordinator.candidateBarState.value !== barBefore)
        coordinator.close()
    }
}
