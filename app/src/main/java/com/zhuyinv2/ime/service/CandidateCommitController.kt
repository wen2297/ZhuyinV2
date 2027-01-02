package com.zhuyinv2.ime.service

import com.zhuyinv2.ime.bridge.CandidateItem
import com.zhuyinv2.ime.bridge.DecodeSnapshot
import com.zhuyinv2.ime.bridge.DecoderSessionCoordinator

/**
 * Pure, deterministic sink abstraction over [SafeInputConnection] so production IME and
 * JVM unit tests verify the exact same candidate selection & commit chain.
 */
interface EditorCommitSink {
    fun commitText(text: CharSequence): Boolean
    fun setComposing(text: CharSequence): Boolean
    fun commitAndUpdateComposing(committed: CharSequence, remainingComposing: CharSequence): Boolean
    fun finishComposing(): Boolean
    fun onAfterCommit() {}
}

/**
 * Coordinates candidate tap -> segment lock or editor commit -> Rust buffer update.
 *
 * Batch 3 segment locking (分段鎖定＋就地改音):
 * - Tapping a FULL-sentence candidate commits it to the editor immediately
 *   on the main thread (never blocked or dropped by an async JNI round-trip).
 * - Tapping a PARTIAL (segment) candidate locks that segment inside the
 *   composing buffer instead of committing it: the chosen segment is kept
 *   verbatim, the unlocked remainder keeps decoding, and the whole sentence
 *   stays revisable until a full candidate / space / enter commits it.
 * - Tapping a candidate in focus-edit mode locks the focused segment.
 * Nothing is ever auto-committed without an explicit tap/space/enter/
 * punctuation action.
 */
class CandidateCommitController(
    private val coordinator: DecoderSessionCoordinator,
    private val sink: EditorCommitSink,
    private val runOnMain: (() -> Unit) -> Unit = { it() },
    /** Gboard-style guess preview (41-key only, wired in service; default raw). */
    private val guessPreviewEnabled: () -> Boolean = { false },
) {
    fun onCandidateSelected(candidate: CandidateItem) {
        if (candidate.text.isEmpty() || candidate.consumedTokens <= 0) return
        val current = coordinator.snapshot.value
        if (current.isFocusEditing) {
            coordinator.lockSpan(
                startToken = current.focusStart,
                endToken = current.focusEnd,
                text = candidate.text,
                reading = candidate.reading,
            ) { updated ->
                runOnMain {
                    sink.setComposing(previewForSnapshot(updated, guessPreviewEnabled()))
                }
            }
            return
        }

        val isFull = candidate.isFullSentence ||
            (candidate.startToken == 0 && candidate.consumedTokens >= current.tokenCount)
        if (!isFull && current.tokenCount > 0) {
            // Segment lock: keep the chosen segment in the composing buffer,
            // unlocked segments keep decoding. No editor commit, no learning
            // yet (learning happens on the final full commit).
            coordinator.lockSpan(
                startToken = candidate.startToken,
                endToken = candidate.startToken + candidate.consumedTokens,
                text = candidate.text,
                reading = candidate.reading,
            ) { updated ->
                runOnMain {
                    sink.setComposing(previewForSnapshot(updated, guessPreviewEnabled()))
                }
            }
            return
        }

        // Commit text synchronously on Main Thread so short taps ALWAYS deliver text immediately,
        // never blocked or dropped by an async JNI round-trip or stale session ID.
        sink.commitText(candidate.text)

        // Advance Rust decoder buffer & personal lexicon on single-thread dispatcher.
        coordinator.commitCandidate(candidate) { remaining ->
            runOnMain {
                if (remaining.tokenCount > 0) {
                    sink.setComposing(previewForSnapshot(remaining, guessPreviewEnabled()))
                } else {
                    sink.finishComposing()
                }
                sink.onAfterCommit()
            }
        }
    }

    /**
     * Punctuation ends the sentence: commit the best full-sentence
     * candidate (locked segments included) plus the symbol. With no full
     * candidate (e.g. mid-retype), commit the joined segment text — the
     * focused segment uses its top focus candidate — plus the symbol.
     */
    fun onCommitPrimaryAndRawSymbol(rawSymbol: String) {
        val current = coordinator.snapshot.value
        if (current.tokenCount <= 0) {
            sink.commitText(rawSymbol)
            sink.onAfterCommit()
            return
        }
        val full = current.candidates.firstOrNull { it.isFullSentence }
        val commitText: String
        val consumeCandidate: CandidateItem
        if (full != null && !current.isFocusEditing) {
            commitText = full.text
            consumeCandidate = full
        } else {
            commitText = joinedSegmentText(current)
            consumeCandidate = CandidateItem(
                text = commitText,
                reading = "",
                consumedTokens = current.tokenCount,
                isFullSentence = true,
            )
        }
        sink.commitAndUpdateComposing(
            committed = commitText + rawSymbol,
            remainingComposing = "",
        )
        coordinator.commitCandidate(consumeCandidate) { remaining ->
            runOnMain {
                if (remaining.tokenCount > 0) {
                    sink.setComposing(previewForSnapshot(remaining, guessPreviewEnabled()))
                } else {
                    sink.finishComposing()
                }
                sink.onAfterCommit()
            }
        }
    }

    /**
     * Enter with a composing buffer but no candidate (e.g. a retyped
     * segment that does not decode yet): commit the composing preview
     * as-is and clear the buffer. Explicit user action only.
     */
    fun onCommitComposingAsIs() {
        val current = coordinator.snapshot.value
        if (current.tokenCount <= 0) return
        val text = previewForSnapshot(current, guessPreviewEnabled())
        if (text.isNotEmpty()) {
            sink.commitText(text)
        }
        coordinator.clear {
            runOnMain {
                sink.finishComposing()
                sink.onAfterCommit()
            }
        }
    }

    companion object {
        /** Joined segment text; focused segment takes its top candidate. */
        fun joinedSegmentText(snapshot: DecodeSnapshot): String {
            if (snapshot.segments.isEmpty()) {
                return snapshot.candidates.firstOrNull()?.text
                    ?: snapshot.composingReading
            }
            val focusTop = if (snapshot.isFocusEditing) {
                snapshot.candidates.firstOrNull()?.text
            } else {
                null
            }
            return snapshot.segments.joinToString(separator = "") { seg ->
                if (focusTop != null &&
                    seg.startToken == snapshot.focusStart &&
                    seg.endToken == snapshot.focusEnd
                ) {
                    focusTop
                } else {
                    seg.text
                }
            }
        }

        /**
         * Editor composing text while the user has NOT selected a candidate.
         *
         * Raw mode (nine-grid default, regression fix 2027-01-01): only the
         * typed Bopomofo reading; locked segments keep chosen text.
         *
         * Guess mode (Gboard-style, 41-key, user request 2027-01-02): the
         * decoder's joined segment guess, underlined by the editor as
         * composing text. It is ONLY a preview: backspace swaps the guess,
         * deleting to empty returns "" (caller truly clears composing,
         * never finishComposing-commits the residue), and only an explicit
         * tap/space/enter/punctuation commits.
         */
        fun previewForSnapshot(snapshot: DecodeSnapshot, guessPreview: Boolean = false): String {
            if (snapshot.tokenCount <= 0 && snapshot.composingReading.isEmpty()) return ""
            if (guessPreview) {
                val guess = joinedSegmentText(snapshot)
                if (guess.isNotEmpty()) return guess
            }
            if (snapshot.segments.any { it.locked }) {
                return snapshot.segments.joinToString(separator = "") { seg ->
                    if (seg.locked) seg.text else seg.reading.replace(" ", "")
                }
            }
            return snapshot.composingReading.ifEmpty {
                snapshot.segments.joinToString(separator = "") { it.reading.replace(" ", "") }
            }
        }
    }
}
