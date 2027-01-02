package com.zhuyinv2.ime.service

import com.zhuyinv2.ime.bridge.CandidateItem
import com.zhuyinv2.ime.bridge.ComposingSegment
import com.zhuyinv2.ime.bridge.DecodeSnapshot
import com.zhuyinv2.ime.bridge.DecoderSessionCoordinator
import com.zhuyinv2.ime.bridge.FakeDecoderBackend
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private class RecordingEditorSink : EditorCommitSink {
    val committedTexts = mutableListOf<String>()
    val composingUpdates = mutableListOf<String>()
    var finishComposingCount = 0
    var afterCommitCount = 0

    override fun commitText(text: CharSequence): Boolean {
        committedTexts.add(text.toString())
        return true
    }

    override fun setComposing(text: CharSequence): Boolean {
        composingUpdates.add(text.toString())
        return true
    }

    override fun commitAndUpdateComposing(
        committed: CharSequence,
        remainingComposing: CharSequence,
    ): Boolean {
        committedTexts.add(committed.toString())
        composingUpdates.add(remainingComposing.toString())
        return true
    }

    override fun finishComposing(): Boolean {
        finishComposingCount += 1
        return true
    }

    override fun onAfterCommit() {
        afterCommitCount += 1
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class CandidateCommitControllerTest {

    @Test
    fun tappingFirstCandidateCommitsImmediatelyAndClearsComposing() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeDecoderBackend()
        val coordinator = DecoderSessionCoordinator(backend = fake, customDispatcher = dispatcher)
        val sink = RecordingEditorSink()
        val controller = CandidateCommitController(coordinator, sink)

        // Simulate 6 tokens typed ("台北車站")
        repeat(6) { coordinator.pushFuzzyKey('4') }
        advanceUntilIdle()
        val firstCand = coordinator.snapshot.value.candidates[0]
        assertEquals("台北車站", firstCand.text)

        // Short-tap 1st candidate: commitText MUST fire synchronously even before JNI completes!
        controller.onCandidateSelected(firstCand)
        assertEquals(listOf("台北車站"), sink.committedTexts)

        advanceUntilIdle()
        assertEquals(0, coordinator.snapshot.value.tokenCount)
        assertEquals(0, coordinator.candidateBarState.value.tokenCount)
        assertTrue(sink.finishComposingCount >= 1)
        assertEquals(listOf("台北車站:6"), fake.committedLog)

        coordinator.close()
    }

    @Test
    fun tappingSecondPrefixCandidateLocksSegmentWithoutCommitting() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeDecoderBackend()
        val coordinator = DecoderSessionCoordinator(backend = fake, customDispatcher = dispatcher)
        val sink = RecordingEditorSink()
        val controller = CandidateCommitController(coordinator, sink)

        repeat(6) { coordinator.pushFuzzyKey('4') }
        advanceUntilIdle()
        val secondCand = coordinator.snapshot.value.candidates[1]
        assertEquals("台", secondCand.text)
        assertEquals(2, secondCand.consumedTokens)

        // Batch 3: short-tap a partial candidate locks that segment inside
        // the composing buffer; nothing reaches the editor yet and the
        // unlocked remainder keeps decoding.
        controller.onCandidateSelected(secondCand)
        advanceUntilIdle()
        assertTrue(sink.committedTexts.isEmpty())
        assertTrue(fake.committedLog.isEmpty())
        assertEquals(listOf("0..2:台"), fake.lockedSpans)

        coordinator.close()
    }

    @Test
    fun tappingExpandedSingleCharCandidateLocksSegment() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeDecoderBackend()
        val coordinator = DecoderSessionCoordinator(backend = fake, customDispatcher = dispatcher)
        val sink = RecordingEditorSink()
        val controller = CandidateCommitController(coordinator, sink)

        repeat(4) { coordinator.pushFuzzyKey('6') }
        advanceUntilIdle()

        // Single-char candidate tapped inside ExpandedCandidateGrid ("單字" section)
        val expandedSingle = CandidateItem(
            text = "優",
            reading = "ㄧㄡ",
            consumedTokens = 2,
            isFullSentence = false,
        )
        controller.onCandidateSelected(expandedSingle)
        advanceUntilIdle()
        assertTrue(sink.committedTexts.isEmpty())
        assertTrue(fake.committedLog.isEmpty())
        assertEquals(listOf("0..2:優"), fake.lockedSpans)

        coordinator.close()
    }

    @Test
    fun rapidFollowUpKeystrokeNeverDropsCandidateCommit() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeDecoderBackend()
        val coordinator = DecoderSessionCoordinator(backend = fake, customDispatcher = dispatcher)
        val sink = RecordingEditorSink()
        val controller = CandidateCommitController(coordinator, sink)

        repeat(4) { coordinator.pushFuzzyKey('4') }
        advanceUntilIdle()
        val cand = coordinator.snapshot.value.candidates[0]

        // User taps candidate and immediately types next key before async JNI returns
        controller.onCandidateSelected(cand)
        coordinator.pushFuzzyKey('1')
        advanceUntilIdle()

        // Commit MUST have succeeded AND next keystroke decoded cleanly afterwards
        assertEquals(listOf("台北車站"), sink.committedTexts)
        assertEquals(listOf("台北車站:4"), fake.committedLog)
        assertEquals(1, coordinator.snapshot.value.tokenCount)

        coordinator.close()
    }

    @Test
    fun tappingCandidateInFocusEditModeLocksSpanWithoutPrematureCommit() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeDecoderBackend()
        val coordinator = DecoderSessionCoordinator(backend = fake, customDispatcher = dispatcher)
        val sink = RecordingEditorSink()
        val controller = CandidateCommitController(coordinator, sink)

        coordinator.setFocusSpan(0, 2)
        advanceUntilIdle()

        val replacement = CandidateItem(text = "金", reading = "ㄐㄧㄣ", consumedTokens = 2, isFullSentence = false)
        controller.onCandidateSelected(replacement)
        advanceUntilIdle()

        assertTrue(sink.committedTexts.isEmpty())
        assertEquals(listOf("0..2:金"), fake.lockedSpans)
        assertEquals("金", sink.composingUpdates.last())

        coordinator.close()
    }

    @Test
    fun consecutiveFourWordCommitWithLeftContextAndSidebarTransition() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeDecoderBackend()
        val coordinator = DecoderSessionCoordinator(backend = fake, customDispatcher = dispatcher)
        val sink = RecordingEditorSink()
        val controller = CandidateCommitController(coordinator, sink)

        // 1st word: "南" (sidebar appears then disappears on commit)
        coordinator.pushFuzzyKey('7')
        advanceUntilIdle()
        assertTrue(coordinator.keycapVisualState.value.headSyllables.isNotEmpty())
        controller.onCandidateSelected(CandidateItem("南", "ㄋㄢˊ", 1, true))
        coordinator.setLeftContext("南")
        advanceUntilIdle()
        assertTrue(coordinator.keycapVisualState.value.headSyllables.isEmpty())

        // 2nd word: "區" (with 3-byte UTF-8 left context "南")
        coordinator.pushFuzzyKey('5')
        advanceUntilIdle()
        controller.onCandidateSelected(CandidateItem("區", "ㄑㄩ", 1, true))
        coordinator.setLeftContext("南區")
        advanceUntilIdle()

        // 3rd & 4th words: "台", "北"
        coordinator.pushFuzzyKey('4')
        advanceUntilIdle()
        controller.onCandidateSelected(CandidateItem("台", "ㄊㄞˊ", 1, true))
        coordinator.setLeftContext("南區台")
        advanceUntilIdle()

        coordinator.pushFuzzyKey('1')
        advanceUntilIdle()
        controller.onCandidateSelected(CandidateItem("北", "ㄅㄟˇ", 1, true))
        advanceUntilIdle()

        assertEquals(listOf("南", "區", "台", "北"), sink.committedTexts)
        assertEquals(0, coordinator.snapshot.value.tokenCount)
        assertTrue(coordinator.keycapVisualState.value.headSyllables.isEmpty())

        coordinator.close()
    }

    @Test
    fun segmentCandidateAfterLockLocksItsOwnSpan() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeDecoderBackend()
        val coordinator = DecoderSessionCoordinator(backend = fake, customDispatcher = dispatcher)
        val sink = RecordingEditorSink()
        val controller = CandidateCommitController(coordinator, sink)

        repeat(14) { coordinator.pushFuzzyKey('4') }
        advanceUntilIdle()
        assertEquals(14, coordinator.snapshot.value.tokenCount)

        // Segment candidate for the first unlocked segment [8, 14).
        val segCand = CandidateItem(
            text = "晚上",
            reading = "ㄨㄢˇ ㄕㄤˋ",
            consumedTokens = 6,
            isFullSentence = false,
            startToken = 8,
        )
        controller.onCandidateSelected(segCand)
        advanceUntilIdle()
        assertTrue(sink.committedTexts.isEmpty())
        assertEquals(listOf("8..14:晚上"), fake.lockedSpans)

        coordinator.close()
    }

    @Test
    fun punctuationCommitsFullSentencePlusSymbol() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeDecoderBackend()
        val coordinator = DecoderSessionCoordinator(backend = fake, customDispatcher = dispatcher)
        val sink = RecordingEditorSink()
        val controller = CandidateCommitController(coordinator, sink)

        repeat(6) { coordinator.pushFuzzyKey('4') }
        advanceUntilIdle()
        controller.onCommitPrimaryAndRawSymbol("。")
        advanceUntilIdle()
        assertEquals(listOf("台北車站。"), sink.committedTexts)
        assertEquals(listOf("台北車站:6"), fake.committedLog)
        assertEquals(0, coordinator.snapshot.value.tokenCount)

        coordinator.close()
    }

    @Test
    fun joinedSegmentTextUsesFocusTopCandidate() {
        val snap = DecodeSnapshot(
            tokenCount = 14,
            composingReading = "ㄐㄧㄣㄊㄧㄢㄨㄢˇㄕㄤˋ",
            segments = listOf(
                ComposingSegment("今天", "ㄐㄧㄣ ㄊㄧㄢ", 0, 8, locked = true),
                ComposingSegment("晚上", "ㄨㄢˇ ㄕㄤˋ", 8, 14, locked = false),
            ),
            focusStart = 8,
            focusEnd = 14,
            candidates = listOf(
                CandidateItem("明天", "ㄇㄧㄥˊ ㄊㄧㄢ", 6, false, startToken = 8),
            ),
        )
        assertEquals("今天明天", CandidateCommitController.joinedSegmentText(snap))
    }

    @Test
    fun commitComposingAsIsCommitsPreviewAndClears() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeDecoderBackend()
        val coordinator = DecoderSessionCoordinator(backend = fake, customDispatcher = dispatcher)
        val sink = RecordingEditorSink()
        val controller = CandidateCommitController(coordinator, sink)

        coordinator.pushFuzzyKey('4')
        advanceUntilIdle()
        val preview = CandidateCommitController.previewForSnapshot(coordinator.snapshot.value)
        controller.onCommitComposingAsIs()
        advanceUntilIdle()
        assertEquals(listOf(preview), sink.committedTexts)
        assertEquals(0, coordinator.snapshot.value.tokenCount)

        coordinator.close()
    }

    @Test
    fun composingPreviewShowsRawReadingNotGuessedCharacters() {
        // 2027-01-01 recording: backspacing 選字 swapped editor text to
        // 許/區 without any selection. Preview must be the typed reading.
        val snap = DecodeSnapshot(
            tokenCount = 5,
            composingReading = "ㄒㄩㄢˇㄗˋ",
            segments = listOf(ComposingSegment("選字", "ㄒㄩㄢˇ ㄗˋ", 0, 5, locked = false)),
            candidates = listOf(CandidateItem("選字", "ㄒㄩㄢˇ ㄗˋ", 5, true)),
        )
        assertEquals("ㄒㄩㄢˇㄗˋ", CandidateCommitController.previewForSnapshot(snap))
        // After deleting tokens the reading shrinks; no character is swapped in.
        val afterDelete = snap.copy(
            tokenCount = 3,
            composingReading = "ㄒㄩˇ",
            segments = listOf(ComposingSegment("許", "ㄒㄩˇ", 0, 3, locked = false)),
            candidates = listOf(CandidateItem("許", "ㄒㄩˇ", 3, true)),
        )
        assertEquals("ㄒㄩˇ", CandidateCommitController.previewForSnapshot(afterDelete))
        // Fully deleted: empty preview, nothing left to auto-commit.
        assertEquals("", CandidateCommitController.previewForSnapshot(DecodeSnapshot(tokenCount = 0)))
    }

    @Test
    fun composingPreviewKeepsExplicitlyLockedSegmentText() {
        val snap = DecodeSnapshot(
            tokenCount = 6,
            composingReading = "ㄐㄧㄣㄊㄧㄢ",
            segments = listOf(
                ComposingSegment("金", "ㄐㄧㄣ", 0, 3, locked = true),
                ComposingSegment("天", "ㄊㄧㄢ", 3, 6, locked = false),
            ),
        )
        assertEquals("金ㄊㄧㄢ", CandidateCommitController.previewForSnapshot(snap))
    }

    @Test
    fun guessPreviewShowsJoinedGuessAndDeleteToEmptyIsEmpty() {
        // Gboard-style (41-key): editor shows joined segment guess while
        // composing; backspace swaps the guess (preview only, no commit);
        // deleting to empty yields "" so caller truly clears composing and
        // never auto-commits the residue (2027-01-01 bug must not return).
        val snap = DecodeSnapshot(
            tokenCount = 5,
            composingReading = "ㄒㄩㄢˇㄗˋ",
            segments = listOf(ComposingSegment("選字", "ㄒㄩㄢˇ ㄗˋ", 0, 5, locked = false)),
            candidates = listOf(CandidateItem("選字", "ㄒㄩㄢˇ ㄗˋ", 5, true)),
        )
        assertEquals("選字", CandidateCommitController.previewForSnapshot(snap, guessPreview = true))
        // Raw mode unchanged (nine-grid feel locked).
        assertEquals("ㄒㄩㄢˇㄗˋ", CandidateCommitController.previewForSnapshot(snap, guessPreview = false))
        val afterDelete = snap.copy(
            tokenCount = 3,
            composingReading = "ㄒㄩˇ",
            segments = listOf(ComposingSegment("許", "ㄒㄩˇ", 0, 3, locked = false)),
            candidates = listOf(CandidateItem("許", "ㄒㄩˇ", 3, true)),
        )
        assertEquals("許", CandidateCommitController.previewForSnapshot(afterDelete, guessPreview = true))
        assertEquals(
            "",
            CandidateCommitController.previewForSnapshot(
                DecodeSnapshot(tokenCount = 0), guessPreview = true,
            ),
        )
    }

    @Test
    fun guessPreviewKeepsLockedSegmentAndGuessesRest() {
        val snap = DecodeSnapshot(
            tokenCount = 6,
            composingReading = "ㄐㄧㄣㄊㄧㄢ",
            segments = listOf(
                ComposingSegment("金", "ㄐㄧㄣ", 0, 3, locked = true),
                ComposingSegment("天", "ㄊㄧㄢ", 3, 6, locked = false),
            ),
        )
        assertEquals("金天", CandidateCommitController.previewForSnapshot(snap, guessPreview = true))
        assertEquals("金ㄊㄧㄢ", CandidateCommitController.previewForSnapshot(snap, guessPreview = false))
    }
}
