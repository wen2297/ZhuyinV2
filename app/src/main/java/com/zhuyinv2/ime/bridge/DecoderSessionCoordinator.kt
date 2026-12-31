package com.zhuyinv2.ime.bridge

import android.content.res.AssetManager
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
 * Layer 2 concurrency coordinator (Phase 2.5):
 * - Strictly serializes ALL JNI calls onto a dedicated single-thread CoroutineDispatcher.
 * - Exposes isolated [candidateBarState] and [keycapVisualState] StateFlows so Compose never
 *   recomposes the entire keyboard grid on candidate list updates.
 * - Uses monotonically increasing Session IDs to drop stale decode snapshots while guaranteeing
 *   candidate commit callbacks are NEVER dropped silently.
 * - Performs non-blocking mmap lexicon load and background personal lexicon persistence
 *   (disk I/O runs strictly on Dispatchers.IO off the keystroke hot path).
 */
class DecoderSessionCoordinator(
    private val backend: DecoderBackend = JniDecoderBackend(),
    private val topK: Int = 72,
    customDispatcher: CoroutineDispatcher? = null,
) : Closeable {

    private val ownedDispatcher: ExecutorCoroutineDispatcher? =
        if (customDispatcher == null) {
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "zhuyin-v2-decoder").apply {
                    isDaemon = true
                    priority = Thread.NORM_PRIORITY + 1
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

    /**
     * Non-blocking zero-copy mmap initialization directly from APK's uncompressed AssetFileDescriptor,
     * followed by asynchronous personal lexicon hydration from local app storage if present.
     */
    fun initializeFromAssets(
        assets: AssetManager,
        assetName: String = LEXICON_ASSET_NAME,
        initialLayout: KeyboardLayout = KeyboardLayout.DAQIAN_11,
        personalLexiconFile: File? = null,
    ) {
        scope.launch {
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
        }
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
        scope.launch {
            backend.setPrivateMode(enabled)
        }
    }

    fun setLeftContext(text: String) {
        scope.launch {
            backend.setLeftContext(text)
        }
    }

    fun setLayout(layout: KeyboardLayout, onResult: ((DecodeSnapshot) -> Unit)? = null) {
        val sid = latestSessionId.incrementAndGet()
        scope.launch {
            val t0 = System.nanoTime()
            val snap = backend.setLayout(layout.id, sid, topK)
            publishIfCurrent(sid, snap, t0, LatencyRecorder.Stage.LAYOUT_SWITCH, onResult)
        }
    }

    fun pushFuzzyKey(keyByte: Char, onResult: ((DecodeSnapshot) -> Unit)? = null) {
        val sid = latestSessionId.incrementAndGet()
        scope.launch {
            val t0 = System.nanoTime()
            val snap = backend.pushFuzzyKey(keyByte.code, sid, topK)
            publishIfCurrent(sid, snap, t0, LatencyRecorder.Stage.KEY_DECODE, onResult)
        }
    }

    fun pushExactSymbol(symId: Int, onResult: ((DecodeSnapshot) -> Unit)? = null) {
        val sid = latestSessionId.incrementAndGet()
        scope.launch {
            val t0 = System.nanoTime()
            val snap = backend.pushExactSymbol(symId, sid, topK)
            publishIfCurrent(sid, snap, t0, LatencyRecorder.Stage.KEY_DECODE, onResult)
        }
    }

    fun cycleTone(onResult: ((DecodeSnapshot) -> Unit)? = null) {
        val sid = latestSessionId.incrementAndGet()
        scope.launch {
            val t0 = System.nanoTime()
            val snap = backend.cycleTone(sid, topK)
            publishIfCurrent(sid, snap, t0, LatencyRecorder.Stage.TONE_DECODE, onResult)
        }
    }

    fun pushTone(tone: Int, onResult: ((DecodeSnapshot) -> Unit)? = null) {
        val sid = latestSessionId.incrementAndGet()
        scope.launch {
            val t0 = System.nanoTime()
            val snap = backend.pushTone(tone, sid, topK)
            publishIfCurrent(sid, snap, t0, LatencyRecorder.Stage.TONE_DECODE, onResult)
        }
    }

    fun backspace(onResult: ((DecodeSnapshot) -> Unit)? = null) {
        val sid = latestSessionId.incrementAndGet()
        scope.launch {
            val t0 = System.nanoTime()
            val snap = backend.backspace(sid, topK)
            publishIfCurrent(sid, snap, t0, LatencyRecorder.Stage.BACKSPACE, onResult)
        }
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
        scope.launch {
            val t0 = System.nanoTime()
            val snap = backend.commitCandidate(candidate.text, candidate.consumedTokens, sid, topK)
                ?: DecodeSnapshot.EMPTY.copy(sessionId = sid, layoutId = _snapshot.value.layoutId)
            val elapsedMicros = (System.nanoTime() - t0) / 1000L
            _lastLatencyMicros.value = elapsedMicros
            LatencyRecorder.record(LatencyRecorder.Stage.COMMIT, elapsedMicros)
            if (sid >= latestSessionId.get() && snap.sessionId >= latestSessionId.get()) {
                publishSnapshot(snap)
            }
            onResult?.invoke(snap)
        }
    }

    fun setFocusSpan(
        startToken: Int,
        endToken: Int,
        onResult: ((DecodeSnapshot) -> Unit)? = null,
    ) {
        val sid = latestSessionId.incrementAndGet()
        scope.launch {
            val t0 = System.nanoTime()
            val snap = backend.setFocusSpan(startToken, endToken, sid, topK)
            publishIfCurrent(sid, snap, t0, LatencyRecorder.Stage.KEY_DECODE, onResult)
        }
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
        scope.launch {
            val t0 = System.nanoTime()
            val snap = backend.lockSpan(startToken, endToken, text, reading, sid, topK)
            publishIfCurrent(sid, snap, t0, LatencyRecorder.Stage.KEY_DECODE, onResult)
        }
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
        scope.launch {
            val t0 = System.nanoTime()
            val snap = backend.lockHeadSyllable(syllableId, endToken, sid, topK)
            publishIfCurrent(sid, snap, t0, LatencyRecorder.Stage.KEY_DECODE, onResult)
        }
    }

    fun forgetCandidate(
        text: String,
        onResult: ((DecodeSnapshot) -> Unit)? = null,
    ) {
        if (_privateMode.value) return
        val sid = latestSessionId.incrementAndGet()
        scope.launch {
            val t0 = System.nanoTime()
            val snap = backend.forgetCandidate(text, sid, topK)
            publishIfCurrent(sid, snap, t0, LatencyRecorder.Stage.KEY_DECODE, onResult)
        }
    }

    fun clear(onResult: ((DecodeSnapshot) -> Unit)? = null) {
        val sid = latestSessionId.incrementAndGet()
        scope.launch {
            val t0 = System.nanoTime()
            val snap = backend.clear(sid, topK)
                ?: DecodeSnapshot.EMPTY.copy(sessionId = sid, layoutId = _snapshot.value.layoutId)
            publishIfCurrent(sid, snap, t0, LatencyRecorder.Stage.CLEAR, onResult)
        }
    }

    /**
     * Asynchronously snapshots the in-memory personal lexicon and writes it to local storage
     * strictly on Dispatchers.IO (called on `onFinishInputView`, never on keystroke hot path).
     */
    fun flushPersonalLexiconAsync(targetFile: File) {
        if (_privateMode.value) return
        scope.launch {
            if (!backend.isReady) return@launch
            val json = backend.exportPersonalJson() ?: return@launch
            ioScope.launch {
                runCatching {
                    targetFile.parentFile?.mkdirs()
                    val tmp = File(targetFile.parentFile, "${targetFile.name}.tmp")
                    tmp.writeText(json, Charsets.UTF_8)
                    tmp.renameTo(targetFile)
                }
            }
        }
    }

    /**
     * Reloads personal lexicon from disk (e.g., after SAF import in Settings).
     */
    fun reloadPersonalLexiconAsync(sourceFile: File) {
        ioScope.launch {
            val json = runCatching {
                if (sourceFile.exists()) sourceFile.readText(Charsets.UTF_8) else null
            }.getOrNull() ?: return@launch
            scope.launch {
                if (backend.isReady) {
                    backend.importPersonalJson(json, replace = true)
                }
            }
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
        _snapshot.value = snap
        _candidateBarState.value = snap.toCandidateBarState()
        _keycapVisualState.value = snap.toKeycapVisualState()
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
        val closer = scope.launch {
            backend.close()
        }
        closer.invokeOnCompletion {
            scope.cancel()
            ioScope.cancel()
            ownedDispatcher?.close()
        }
    }

    companion object {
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
