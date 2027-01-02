package com.zhuyinv2.ime.bridge

import android.content.res.AssetManager
import android.os.Process
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Layer 2 concurrency coordinator (Phase 3B):
 * - Strictly serializes ALL JNI calls onto a dedicated single-thread CoroutineDispatcher
 *   boosted with `Process.THREAD_PRIORITY_DISPLAY` so Android CFS schedules decodes on performance cores.
 * - Uses two-stage lazy Top-K (`topK = 12` on the hot keystroke path, on-demand `expandCandidates()`
 *   fetching `72` only when opening the expanded candidate grid or scrolling to the tail).
 * - Exposes isolated [candidateBarState] and [keycapVisualState] StateFlows so Compose never
 *   recomposes the entire keyboard grid on candidate list updates.
 * - Performs non-blocking mmap lexicon load, background hot-page `warmUp()`, and background personal
 *   lexicon persistence strictly off the main thread.
 */
class DecoderSessionCoordinator(
    private val backend: DecoderBackend = JniDecoderBackend(),
    private val topK: Int = DEFAULT_FAST_TOP_K,
    private val expandedTopK: Int = EXPANDED_TOP_K,
    customDispatcher: CoroutineDispatcher? = null,
) : Closeable {

    private val ownedDispatcher: ExecutorCoroutineDispatcher? =
        if (customDispatcher == null) {
            Executors.newSingleThreadExecutor { runnable ->
                Thread({
                    runCatching {
                        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
                    }
                    runnable.run()
                }, "zhuyin-v2-decoder").apply {
                    isDaemon = true
                    priority = Thread.MAX_PRIORITY - 1
                }
            }.asCoroutineDispatcher()
        } else {
            null
        }

    private val decoderDispatcher: CoroutineDispatcher =
        customDispatcher ?: ownedDispatcher!!

    private val scope = CoroutineScope(SupervisorJob() + decoderDispatcher)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val latestSessionId = AtomicLong(0L)

    // Burst coalescing: speculative key ops queue here; the drain loop applies
    // all-but-last as mutate-only (no snapshot decode) and decodes once for the
    // final state. Non-speculative actions share the queue as barriers so
    // ordering vs keystrokes is preserved exactly.
    private sealed interface QueuedOp {
        class Speculative(
            val sid: Long,
            val mutate: () -> Unit,
            val stage: LatencyRecorder.Stage,
            val decode: (Long) -> DecodeSnapshot?,
            val onResult: ((DecodeSnapshot) -> Unit)?,
        ) : QueuedOp
        class Action(val block: suspend () -> Unit) : QueuedOp
    }
    private val opQueue = ArrayDeque<QueuedOp>()
    private var draining = false

    private fun submit(op: QueuedOp) {
        val startDrain = synchronized(opQueue) {
            opQueue.addLast(op)
            if (draining) false else { draining = true; true }
        }
        if (startDrain) {
            scope.launch {
                while (true) {
                    val batch = synchronized(opQueue) {
                        val first = opQueue.removeFirstOrNull()
                        if (first == null) {
                            draining = false
                            null
                        } else if (first is QueuedOp.Speculative) {
                            val group = mutableListOf(first)
                            while ((opQueue.firstOrNull() as? QueuedOp.Speculative) != null) {
                                group.add(opQueue.removeFirst() as QueuedOp.Speculative)
                            }
                            group
                        } else {
                            listOf(first)
                        }
                    } ?: break
                    val first = batch.first()
                    if (first is QueuedOp.Action) {
                        first.block()
                    } else {
                        @Suppress("UNCHECKED_CAST")
                        val group = batch as List<QueuedOp.Speculative>
                        val t0 = System.nanoTime()
                        for (i in 0 until group.size - 1) {
                            group[i].mutate()
                        }
                        val last = group.last()
                        val snap = last.decode(last.sid)
                        publishIfCurrent(last.sid, snap, t0, last.stage, last.onResult)
                    }
                }
            }
        }
    }

    private fun submitSpeculative(
        op: Int,
        arg: Int,
        stage: LatencyRecorder.Stage,
        decode: (Long) -> DecodeSnapshot?,
        onResult: ((DecodeSnapshot) -> Unit)?,
    ) {
        val sid = latestSessionId.incrementAndGet()
        submit(QueuedOp.Speculative(sid, { backend.mutateOnly(op, arg) }, stage, decode, onResult))
    }

    private fun submitCustomSpeculative(
        mutate: () -> Unit,
        stage: LatencyRecorder.Stage,
        decode: (Long) -> DecodeSnapshot?,
        onResult: ((DecodeSnapshot) -> Unit)?,
    ) {
        val sid = latestSessionId.incrementAndGet()
        submit(QueuedOp.Speculative(sid, mutate, stage, decode, onResult))
    }

    private val _isInitialized = MutableStateFlow(false)
    val isInitialized: StateFlow<Boolean> = _isInitialized.asStateFlow()

    private val _snapshot = MutableStateFlow(DecodeSnapshot.EMPTY)
    val snapshot: StateFlow<DecodeSnapshot> = _snapshot.asStateFlow()

    private val _candidateBarState = MutableStateFlow(CandidateBarState.EMPTY)
    val candidateBarState: StateFlow<CandidateBarState> = _candidateBarState.asStateFlow()

    private val _keycapVisualState = MutableStateFlow(KeycapVisualState.EMPTY)
    val keycapVisualState: StateFlow<KeycapVisualState> = _keycapVisualState.asStateFlow()

    private val _lastLatencyMicros = MutableStateFlow(0L)
    val lastLatencyMicros: StateFlow<Long> = _lastLatencyMicros.asStateFlow()

    private val _privateMode = MutableStateFlow(false)
    val privateMode: StateFlow<Boolean> = _privateMode.asStateFlow()

    /** Phase 4: Next-word prediction chips shown in the top strip right after committing a word. */
    private val _nextWordPredictions = MutableStateFlow<List<String>>(emptyList())
    val nextWordPredictions: StateFlow<List<String>> = _nextWordPredictions.asStateFlow()

    /**
     * Non-blocking zero-copy mmap initialization directly from APK's uncompressed AssetFileDescriptor,
     * followed by asynchronous hot-page warm-up & personal lexicon hydration off the main thread.
     */
    fun initializeFromAssets(
        assets: AssetManager,
        assetName: String = LEXICON_ASSET_NAME,
        initialLayout: KeyboardLayout = KeyboardLayout.DAQIAN_11,
        personalLexiconFile: File? = null,
    ) {
        submit(QueuedOp.Action {
            val startupT0 = System.nanoTime()
            val ok = runCatching {
                assets.openFd(assetName).use { afd ->
                    backend.initFromFd(
                        fd = afd.parcelFileDescriptor.fd,
                        offset = afd.startOffset,
                        length = afd.length,
                        layoutId = initialLayout.id,
                    )
                }
            }.getOrDefault(false)
            if (ok) {
                // Pre-fault hot FST/bigram mmap pages off the UI thread so keystroke #1 has zero stutter.
                backend.warmUp()
            }
            if (ok && personalLexiconFile != null) {
                val json = withContext(Dispatchers.IO) {
                    runCatching {
                        if (personalLexiconFile.exists()) {
                            personalLexiconFile.readText(Charsets.UTF_8)
                        } else {
                            null
                        }
                    }.getOrNull()
                }
                if (!json.isNullOrBlank()) {
                    backend.importPersonalJson(json, replace = true)
                }
            }
            if (ok) LatencyRecorder.recordNs(LatencyRecorder.Stage.STARTUP, startupT0)
            _isInitialized.value = ok
        })
    }

    /**
     * Phase 3B lazy candidate expansion: hot keystrokes decode only [topK] (12) candidates for
     * minimal latency/GC. When the user opens the expanded candidate grid (⌄) or scrolls near the
     * end of the single-line strip, call this to fetch the full [expandedTopK] (72) list on demand.
     */
    fun expandCandidates(onResult: ((DecodeSnapshot) -> Unit)? = null) {
        val current = _snapshot.value
        if (current.tokenCount <= 0 || current.candidates.size >= expandedTopK) return
        val sid = latestSessionId.incrementAndGet()
        submit(QueuedOp.Action {
            val t0 = System.nanoTime()
            val snap = backend.getSnapshot(sid, expandedTopK)
            publishIfCurrent(sid, snap, t0, LatencyRecorder.Stage.KEY_DECODE, onResult)
        })
    }

    suspend fun initializeFromPath(
        path: String,
        initialLayout: KeyboardLayout = KeyboardLayout.DAQIAN_11,
    ): Boolean = withContext(decoderDispatcher) {
        val ok = backend.initFromPath(path, initialLayout.id)
        _isInitialized.value = ok
        ok
    }

    fun setPrivateMode(enabled: Boolean) {
        _privateMode.value = enabled
        submit(QueuedOp.Action { backend.setPrivateMode(enabled) })
    }

    fun setLeftContext(text: String) {
        submit(QueuedOp.Action { backend.setLeftContext(text) })
    }

    fun setLayout(layout: KeyboardLayout, onResult: ((DecodeSnapshot) -> Unit)? = null) {
        val sid = latestSessionId.incrementAndGet()
        submit(QueuedOp.Action {
            val t0 = System.nanoTime()
            val snap = backend.setLayout(layout.id, sid, topK)
            publishIfCurrent(sid, snap, t0, LatencyRecorder.Stage.LAYOUT_SWITCH, onResult)
        })
    }

    fun pushFuzzyKey(keyByte: Char, onResult: ((DecodeSnapshot) -> Unit)? = null) {
        submitSpeculative(0, keyByte.code, LatencyRecorder.Stage.KEY_DECODE,
            { sid -> backend.pushFuzzyKey(keyByte.code, sid, topK) }, onResult)
    }

    fun pushExactSymbol(symId: Int, onResult: ((DecodeSnapshot) -> Unit)? = null) {
        submitSpeculative(1, symId, LatencyRecorder.Stage.KEY_DECODE,
            { sid -> backend.pushExactSymbol(symId, sid, topK) }, onResult)
    }

    /**
     * Phase 3A: Push a 41-key non-SUC spatial touch distribution (center + up to 3 physical
     * neighbors with normalized 2D Gaussian log-probabilities in milli-log10) into the Rust
     * weighted syllable lattice. Coalesces cleanly during fast Multi-Touch Rollover bursts.
     */
    fun pushSpatial41(
        symIds: IntArray,
        logProbsMilli: IntArray,
        count: Int,
        onResult: ((DecodeSnapshot) -> Unit)? = null,
    ) {
        if (count <= 0 || symIds.isEmpty()) return
        if (count == 1) {
            pushExactSymbol(symIds[0], onResult)
            return
        }
        val symCopy = symIds.copyOf(count)
        val probCopy = logProbsMilli.copyOf(count)
        submitCustomSpeculative(
            mutate = { backend.mutateSpatial41Only(symCopy, probCopy, count) },
            stage = LatencyRecorder.Stage.KEY_DECODE,
            decode = { sid -> backend.pushSpatial41(symCopy, probCopy, count, sid, topK) },
            onResult = onResult,
        )
    }

    /**
     * Nine-grid edge-touch spatial distribution (primary fuzzy key + up to 3
     * immediate physical neighbor keys with Gaussian log-probabilities) into
     * the Rust joint Spatial x LM lattice. Center/SUC taps never reach here;
     * they stay plain [pushFuzzyKey]. Coalesces during rollover bursts.
     */
    fun pushSpatialKey(
        keyBytes: IntArray,
        logProbsMilli: IntArray,
        count: Int,
        onResult: ((DecodeSnapshot) -> Unit)? = null,
    ) {
        if (count <= 0 || keyBytes.isEmpty()) return
        if (count == 1) {
            pushFuzzyKey(keyBytes[0].toChar(), onResult)
            return
        }
        val keyCopy = keyBytes.copyOf(count)
        val probCopy = logProbsMilli.copyOf(count)
        submitCustomSpeculative(
            mutate = { backend.mutateSpatialKeyOnly(keyCopy, probCopy, count) },
            stage = LatencyRecorder.Stage.KEY_DECODE,
            decode = { sid -> backend.pushSpatialKey(keyCopy, probCopy, count, sid, topK) },
            onResult = onResult,
        )
    }

    /**
     * Phase 5: Zero-allocation bit-packed 41-key spatial touch dispatch (no IntArray copies).
     */
    fun pushSpatial41Packed(
        idsPacked: Long,
        probsPacked: Long,
        count: Int,
        onResult: ((DecodeSnapshot) -> Unit)? = null,
    ) {
        if (count <= 0) return
        if (count == 1) {
            pushExactSymbol((idsPacked and 0xFFL).toInt(), onResult)
            return
        }
        submitCustomSpeculative(
            mutate = { backend.mutateSpatial41PackedOnly(idsPacked, probsPacked, count) },
            stage = LatencyRecorder.Stage.KEY_DECODE,
            decode = { sid -> backend.pushSpatial41Packed(idsPacked, probsPacked, count, sid, topK) },
            onResult = onResult,
        )
    }

    /**
     * Phase 5: Zero-allocation bit-packed nine-grid spatial touch dispatch (no IntArray copies).
     */
    fun pushSpatialKeyPacked(
        idsPacked: Long,
        probsPacked: Long,
        count: Int,
        onResult: ((DecodeSnapshot) -> Unit)? = null,
    ) {
        if (count <= 0) return
        if (count == 1) {
            pushFuzzyKey((idsPacked and 0xFFL).toInt().toChar(), onResult)
            return
        }
        submitCustomSpeculative(
            mutate = { backend.mutateSpatialKeyPackedOnly(idsPacked, probsPacked, count) },
            stage = LatencyRecorder.Stage.KEY_DECODE,
            decode = { sid -> backend.pushSpatialKeyPacked(idsPacked, probsPacked, count, sid, topK) },
            onResult = onResult,
        )
    }

    /**
     * Phase 3A anti-pollution guard: rolls back the most recent personal-lexicon learning
     * transaction if the user backspaced it within 3 seconds of committing.
     */
    fun revertRecentCommit(onResult: ((Boolean) -> Unit)? = null) {
        if (_privateMode.value) return
        submit(QueuedOp.Action {
            val reverted = if (backend.isReady) backend.revertRecentCommit() else false
            onResult?.invoke(reverted)
        })
    }

    fun cycleTone(onResult: ((DecodeSnapshot) -> Unit)? = null) {
        submitSpeculative(3, 0, LatencyRecorder.Stage.TONE_DECODE,
            { sid -> backend.cycleTone(sid, topK) }, onResult)
    }

    fun pushTone(tone: Int, onResult: ((DecodeSnapshot) -> Unit)? = null) {
        submitSpeculative(2, tone, LatencyRecorder.Stage.TONE_DECODE,
            { sid -> backend.pushTone(tone, sid, topK) }, onResult)
    }

    fun backspace(onResult: ((DecodeSnapshot) -> Unit)? = null) {
        submitSpeculative(4, 0, LatencyRecorder.Stage.BACKSPACE,
            { sid -> backend.backspace(sid, topK) }, onResult)
    }

    /**
     * Commits a selected candidate inside the serialized Rust decoder.
     * Unlike speculative keystroke decodes, commit callbacks are NEVER dropped silently
     * when a subsequent event arrives, preventing lost commits or stale composing state.
     */
    fun commitCandidate(
        candidate: CandidateItem,
        onResult: ((DecodeSnapshot) -> Unit)? = null,
    ) {
        val sid = latestSessionId.incrementAndGet()
        submit(QueuedOp.Action {
            val t0 = System.nanoTime()
            val snap = backend.commitCandidate(candidate.text, candidate.consumedTokens, sid, topK)
                ?: DecodeSnapshot.EMPTY.copy(sessionId = sid, layoutId = _snapshot.value.layoutId)
            val elapsedMicros = (System.nanoTime() - t0) / 1000L
            _lastLatencyMicros.value = elapsedMicros
            LatencyRecorder.record(LatencyRecorder.Stage.COMMIT, elapsedMicros)
            if (sid >= latestSessionId.get() && snap.sessionId >= latestSessionId.get()) {
                publishSnapshot(snap)
                if (snap.tokenCount == 0 && !_privateMode.value && candidate.text.isNotBlank()) {
                    _nextWordPredictions.value =
                        backend.predictNextWords(candidate.text, NEXT_WORD_TOP_K)
                }
            }
            onResult?.invoke(snap)
        })
    }

    /**
     * Phase 4: Record a tapped next-word prediction and chain into the next set of follow-up words.
     */
    fun commitNextWordPrediction(word: String) {
        val trimmed = word.trim()
        if (trimmed.isEmpty() || _privateMode.value) {
            _nextWordPredictions.value = emptyList()
            return
        }
        val sid = latestSessionId.incrementAndGet()
        submit(QueuedOp.Action {
            if (backend.isReady) {
                backend.commitCandidate(trimmed, 0, sid, topK)
                _nextWordPredictions.value = backend.predictNextWords(trimmed, NEXT_WORD_TOP_K)
            } else {
                _nextWordPredictions.value = emptyList()
            }
        })
    }

    fun clearNextWordPredictions() {
        if (_nextWordPredictions.value.isNotEmpty()) {
            _nextWordPredictions.value = emptyList()
        }
    }

    fun setFocusSpan(
        startToken: Int,
        endToken: Int,
        onResult: ((DecodeSnapshot) -> Unit)? = null,
    ) {
        val sid = latestSessionId.incrementAndGet()
        val reqK = if (startToken >= 0 && endToken > startToken) expandedTopK else topK
        submit(QueuedOp.Action {
            val t0 = System.nanoTime()
            val snap = backend.setFocusSpan(startToken, endToken, sid, reqK)
            publishIfCurrent(sid, snap, t0, LatencyRecorder.Stage.KEY_DECODE, onResult)
        })
    }

    fun clearFocusSpan(onResult: ((DecodeSnapshot) -> Unit)? = null) {
        setFocusSpan(-1, -1, onResult)
    }

    fun lockSpan(
        startToken: Int,
        endToken: Int,
        text: String,
        reading: String,
        onResult: ((DecodeSnapshot) -> Unit)? = null,
    ) {
        val sid = latestSessionId.incrementAndGet()
        submit(QueuedOp.Action {
            val t0 = System.nanoTime()
            val snap = backend.lockSpan(startToken, endToken, text, reading, sid, topK)
            publishIfCurrent(sid, snap, t0, LatencyRecorder.Stage.KEY_DECODE, onResult)
        })
    }

    /**
     * Lingxi left-sidebar head-syllable lock (pass `syllableId < 0` to clear lock).
     */
    fun lockHeadSyllable(
        syllableId: Int,
        endToken: Int,
        onResult: ((DecodeSnapshot) -> Unit)? = null,
    ) {
        val sid = latestSessionId.incrementAndGet()
        submit(QueuedOp.Action {
            val t0 = System.nanoTime()
            val snap = backend.lockHeadSyllable(syllableId, endToken, sid, topK)
            publishIfCurrent(sid, snap, t0, LatencyRecorder.Stage.KEY_DECODE, onResult)
        })
    }

    fun forgetCandidate(
        text: String,
        onResult: ((DecodeSnapshot) -> Unit)? = null,
    ) {
        if (_privateMode.value) return
        val sid = latestSessionId.incrementAndGet()
        submit(QueuedOp.Action {
            val t0 = System.nanoTime()
            val snap = backend.forgetCandidate(text, sid, topK)
            publishIfCurrent(sid, snap, t0, LatencyRecorder.Stage.KEY_DECODE, onResult)
        })
    }

    fun clear(onResult: ((DecodeSnapshot) -> Unit)? = null) {
        val sid = latestSessionId.incrementAndGet()
        submit(QueuedOp.Action {
            val t0 = System.nanoTime()
            val snap = backend.clear(sid, topK)
                ?: DecodeSnapshot.EMPTY.copy(sessionId = sid, layoutId = _snapshot.value.layoutId)
            publishIfCurrent(sid, snap, t0, LatencyRecorder.Stage.CLEAR, onResult)
        })
    }

    /**
     * Asynchronously snapshots the in-memory personal lexicon and writes it to local storage
     * strictly on Dispatchers.IO (called on `onFinishInputView`, never on keystroke hot path).
     */
    fun flushPersonalLexiconAsync(targetFile: File) {
        if (_privateMode.value) return
        submit(QueuedOp.Action {
            val json = if (backend.isReady) backend.exportPersonalJson() else null
            if (json != null) ioScope.launch {
                runCatching {
                    targetFile.parentFile?.mkdirs()
                    val tmp = File(targetFile.parentFile, "${targetFile.name}.tmp")
                    tmp.writeText(json, Charsets.UTF_8)
                    tmp.renameTo(targetFile)
                }
            }
        })
    }

    /**
     * Reloads personal lexicon from disk (e.g., after SAF import in Settings).
     */
    fun reloadPersonalLexiconAsync(sourceFile: File) {
        ioScope.launch {
            val json = runCatching {
                if (sourceFile.exists()) sourceFile.readText(Charsets.UTF_8) else null
            }.getOrNull() ?: return@launch
            submit(QueuedOp.Action {
                if (backend.isReady) {
                    backend.importPersonalJson(json, replace = true)
                }
            })
        }
    }

    suspend fun exportPersonalJson(): String? = withContext(decoderDispatcher) {
        if (!backend.isReady) return@withContext null
        backend.exportPersonalJson()
    }

    suspend fun importPersonalJson(json: String, replace: Boolean = false): Int =
        withContext(decoderDispatcher) {
            if (!backend.isReady) return@withContext -1
            backend.importPersonalJson(json, replace)
        }

    suspend fun runLatencySelfTest(layout: KeyboardLayout = KeyboardLayout.DAQIAN_11): LatencyBenchmarkResult? =
        withContext(decoderDispatcher) {
            if (!backend.isReady) return@withContext null
            val savedLayout = _snapshot.value.layoutId
            val samples: LongArray
            var top1 = ""
            if (layout.is41Key) {
                val syms = "ㄉㄢㄕㄨㄣㄔㄤㄉㄨㄋㄜ"
                backend.setLayout(KeyboardLayout.DAQIAN_41.id, latestSessionId.incrementAndGet(), topK)
                samples = LongArray(syms.length * 5)
                var idx = 0
                repeat(5) {
                    backend.clear(latestSessionId.incrementAndGet(), topK)
                    for (ch in syms) {
                        val symId = BopomofoSymbols.symbolIndex(ch)
                        val sid = latestSessionId.incrementAndGet()
                        val t0 = System.nanoTime()
                        val snap = backend.pushExactSymbol(symId, sid, topK)
                        samples[idx++] = (System.nanoTime() - t0) / 1000L
                        if (snap != null && snap.candidates.isNotEmpty()) {
                            top1 = snap.candidates[0].text
                        }
                    }
                }
            } else {
                val testKeys = "26646393996565v4215673369363" // 今天晚上一起去台北車站吃晚餐 (Daqian11)
                backend.setLayout(KeyboardLayout.DAQIAN_11.id, latestSessionId.incrementAndGet(), topK)
                samples = LongArray(testKeys.length * 5)
                var idx = 0
                repeat(5) {
                    backend.clear(latestSessionId.incrementAndGet(), topK)
                    for (k in testKeys) {
                        val sid = latestSessionId.incrementAndGet()
                        val t0 = System.nanoTime()
                        val snap = backend.pushFuzzyKey(k.code, sid, topK)
                        samples[idx++] = (System.nanoTime() - t0) / 1000L
                        if (snap != null && snap.candidates.isNotEmpty()) {
                            top1 = snap.candidates[0].text
                        }
                    }
                }
            }
            backend.clear(latestSessionId.incrementAndGet(), topK)
            backend.setLayout(savedLayout, latestSessionId.incrementAndGet(), topK)
            samples.sort()
            val avg = samples.sum() / samples.size.coerceAtLeast(1)
            val p95 = samples[(samples.size * 95) / 100]
            LatencyBenchmarkResult(
                sampleCount = samples.size,
                avgMicros = avg,
                p95Micros = p95,
                decodedText = top1,
            )
        }

    private fun publishSnapshot(snap: DecodeSnapshot) {
        if (snap.tokenCount > 0 && _nextWordPredictions.value.isNotEmpty()) {
            _nextWordPredictions.value = emptyList()
        }
        _snapshot.value = snap
        // Publish only on real change: assigning an equal-but-new state object
        // still allocates and can wake collectors for a frame with no visual
        // difference (perceived micro-jank). StateFlow equality would drop the
        // emission anyway; skipping the assignment keeps instances stable so
        // Compose skipping sees identical params.
        val bar = snap.toCandidateBarState()
        if (bar != _candidateBarState.value) {
            _candidateBarState.value = bar
        }
        val visual = snap.toKeycapVisualState()
        if (visual != _keycapVisualState.value) {
            _keycapVisualState.value = visual
        }
    }

    private fun publishIfCurrent(
        requestedSid: Long,
        snap: DecodeSnapshot?,
        startNano: Long,
        stage: LatencyRecorder.Stage,
        onResult: ((DecodeSnapshot) -> Unit)?,
    ) {
        val elapsedMicros = (System.nanoTime() - startNano) / 1000L
        _lastLatencyMicros.value = elapsedMicros
        LatencyRecorder.record(stage, elapsedMicros)
        if (snap == null) return
        if (snap.sessionId < latestSessionId.get() || requestedSid < latestSessionId.get()) {
            return
        }
        publishSnapshot(snap)
        onResult?.invoke(snap)
    }

    fun currentSessionId(): Long = latestSessionId.get()

    override fun close() {
        submit(QueuedOp.Action {
            backend.close()
            ioScope.cancel()
            ownedDispatcher?.close()
            scope.cancel()
        })
    }

    companion object {
        const val DEFAULT_FAST_TOP_K = 12
        const val EXPANDED_TOP_K = 72
        const val NEXT_WORD_TOP_K = 8
        const val LEXICON_ASSET_NAME = "zhuyin_v2_lexicon.bin"
        const val PERSONAL_LEXICON_FILE_NAME = "personal_lexicon.json"
    }
}

data class LatencyBenchmarkResult(
    val sampleCount: Int,
    val avgMicros: Long,
    val p95Micros: Long,
    val decodedText: String,
)
