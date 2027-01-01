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
 * Coordinates candidate tap -> immediate InputConnection commit -> Rust buffer advancement.
 *
 * Root cause fix for "無法選字":
 * - Previously, `commitText()` waited behind an async JNI callback that could be silently dropped
 *   when `latestSessionId` advanced.
 * - Now, tapping ANY candidate (1st, 2nd, prefix, or expanded single-char) commits `candidate.text`
 *   to the editor IMMEDIATELY on the main thread, then advances the serialized Rust decoder and
 *   updates remaining composing text (for partial prefix selections) without ever losing the commit.
 */
class CandidateCommitController(
    private val coordinator: DecoderSessionCoordinator,
    private val sink: EditorCommitSink,
    private val runOnMain: (() -> Unit) -> Unit = { it() },
) {
    fun onCandidateSelected(candidate: CandidateItem) {
        if (candidate.text.isEmpty()) return
        val current = coordinator.snapshot.value
        if (current.isFocusEditing) {
            coordinator.lockSpan(
                startToken = current.focusStart,
                endToken = current.focusEnd,
                text = candidate.text,
                reading = candidate.reading,
            ) { updated ->
                runOnMain {
                    sink.setComposing(previewForSnapshot(updated))
                }
            }
            return
        }

        // Commit text synchronously on Main Thread so short taps ALWAYS deliver text immediately,
        // never blocked or dropped by an async JNI round-trip or stale session ID.
        sink.commitText(candidate.text)
        sink.onAfterCommit()

        // Advance Rust decoder buffer & personal lexicon on single-thread dispatcher.
        // If partial prefix was selected, restore remaining composing preview cleanly.
        coordinator.commitCandidate(candidate) { remaining ->
            runOnMain {
                if (remaining.tokenCount > 0) {
                    sink.setComposing(previewForSnapshot(remaining))
                } else {
                    sink.finishComposing()
                }
                sink.onAfterCommit()
            }
        }
    }

    fun onCommitPrimaryAndRawSymbol(rawSymbol: String) {
        val current = coordinator.snapshot.value
        val top = current.candidates.firstOrNull()
        if (current.tokenCount > 0 && top != null) {
            sink.commitAndUpdateComposing(
                committed = top.text + rawSymbol,
                remainingComposing = "",
            )
            sink.onAfterCommit()
            coordinator.commitCandidate(top) { remaining ->
                runOnMain {
                    if (remaining.tokenCount > 0) {
                        sink.setComposing(previewForSnapshot(remaining))
                    } else {
                        sink.finishComposing()
                    }
                    sink.onAfterCommit()
                }
            }
        } else {
            sink.commitText(rawSymbol)
            sink.onAfterCommit()
        }
    }

    companion object {
        /**
         * Editor composing text while the user has NOT selected a candidate.
         *
         * Regression fix (2027-01-01 screen recording): this used to return the
         * decoder's guessed segment text, so backspacing through a composition
         * visibly swapped characters in the editor (選字 -> 許 -> 區) even
         * though the user never selected anything, and clearing the last token
         * left the final guess behind. The editor now shows only the raw
         * Bopomofo reading the user actually typed; guessed characters live
         * in the candidate bar until an explicit tap/space/enter commits them.
         * Segments the user explicitly locked in focus-edit mode keep their
         * chosen text.
         */
        fun previewForSnapshot(snapshot: DecodeSnapshot): String {
            if (snapshot.tokenCount <= 0 && snapshot.composingReading.isEmpty()) return ""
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
