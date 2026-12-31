package com.zhuyinv2.ime.bridge

import android.content.res.AssetManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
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
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Layer 2 concurrency coordinator:
 * - Strictly serializes ALL JNI calls onto a dedicated single-thread CoroutineDispatcher.
 * - Uses a monotonically increasing Session ID to drop any stale asynchronous decode snapshots.
 * - Performs non-blocking mmap lexicon initialization off the main thread.
 */
class DecoderSessionCoordinator(
    private val backend: DecoderBackend = JniDecoderBackend(),
    private val topK: Int = 24,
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
    private val latestSessionId = AtomicLong(0L)

    private val _isInitialized = MutableStateFlow(false)
    val isInitialized: StateFlow<Boolean> = _isInitialized.asStateFlow()

    private val _snapshot = MutableStateFlow(DecodeSnapshot.EMPTY)
    val snapshot: StateFlow<DecodeSnapshot> = _snapshot.asStateFlow()

    private val _lastLatencyMicros = MutableStateFlow(0L)
    val lastLatencyMicros: StateFlow<Long> = _lastLatencyMicros.asStateFlow()

    private val _privateMode = MutableStateFlow(false)
    val privateMode: StateFlow<Boolean> = _privateMode.asStateFlow()

    /**
     * Non-blocking zero-copy mmap initialization directly from APK's uncompressed AssetFileDescriptor.
     */
    fun initializeFromAssets(
        assets: AssetManager,
        assetName: String = LEXICON_ASSET_NAME,
        initialLayout: KeyboardLayout = KeyboardLayout.DAQIAN_11,
    ) {
        scope.launch {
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

    fun setLayout(layout: KeyboardLayout, onResult: ((DecodeSnapshot) -> Unit)? = null) {
        val sid = latestSessionId.incrementAndGet()
        scope.launch {
            val t0 = System.nanoTime()
            val snap = backend.setLayout(layout.id, sid, topK)
            publishIfCurrent(sid, snap, t0, onResult)
        }
    }

    fun pushFuzzyKey(keyByte: Char, onResult: ((DecodeSnapshot) -> Unit)? = null) {
        val sid = latestSessionId.incrementAndGet()
        scope.launch {
            val t0 = System.nanoTime()
            val snap = backend.pushFuzzyKey(keyByte.code, sid, topK)
            publishIfCurrent(sid, snap, t0, onResult)
        }
    }

    fun pushExactSymbol(symId: Int, onResult: ((DecodeSnapshot) -> Unit)? = null) {
        val sid = latestSessionId.incrementAndGet()
        scope.launch {
            val t0 = System.nanoTime()
            val snap = backend.pushExactSymbol(symId, sid, topK)
            publishIfCurrent(sid, snap, t0, onResult)
        }
    }

    fun cycleTone(onResult: ((DecodeSnapshot) -> Unit)? = null) {
        val sid = latestSessionId.incrementAndGet()
        scope.launch {
            val t0 = System.nanoTime()
            val snap = backend.cycleTone(sid, topK)
            publishIfCurrent(sid, snap, t0, onResult)
        }
    }

    fun pushTone(tone: Int, onResult: ((DecodeSnapshot) -> Unit)? = null) {
        val sid = latestSessionId.incrementAndGet()
        scope.launch {
            val t0 = System.nanoTime()
            val snap = backend.pushTone(tone, sid, topK)
            publishIfCurrent(sid, snap, t0, onResult)
        }
    }

    fun backspace(onResult: ((DecodeSnapshot) -> Unit)? = null) {
        val sid = latestSessionId.incrementAndGet()
        scope.launch {
            val t0 = System.nanoTime()
            val snap = backend.backspace(sid, topK)
            publishIfCurrent(sid, snap, t0, onResult)
        }
    }

    fun commitCandidate(
        candidate: CandidateItem,
        onResult: ((DecodeSnapshot) -> Unit)? = null,
    ) {
        val sid = latestSessionId.incrementAndGet()
        scope.launch {
            val t0 = System.nanoTime()
            val snap = backend.commitCandidate(candidate.text, candidate.consumedTokens, sid, topK)
            publishIfCurrent(sid, snap, t0, onResult)
        }
    }

    fun clear(onResult: ((DecodeSnapshot) -> Unit)? = null) {
        val sid = latestSessionId.incrementAndGet()
        scope.launch {
            val t0 = System.nanoTime()
            val snap = backend.clear(sid, topK) ?: DecodeSnapshot.EMPTY.copy(sessionId = sid)
            publishIfCurrent(sid, snap, t0, onResult)
        }
    }

    /**
     * Runs an on-device latency benchmark through the real Rust JNI engine off the main thread.
     * Returns (avgMicros, p95Micros, top1Text) or null if backend not loaded.
     */
    suspend fun runLatencySelfTest(layout: KeyboardLayout = KeyboardLayout.DAQIAN_11): LatencyBenchmarkResult? =
        withContext(decoderDispatcher) {
            if (!backend.isReady) return@withContext null
            val testKeys = "26646393996565v4215673369363" // 今天晚上一起去台北車站吃晚餐 (Daqian11)
            val savedLayout = _snapshot.value.layoutId
            backend.setLayout(KeyboardLayout.DAQIAN_11.id, latestSessionId.incrementAndGet(), topK)
            val samples = LongArray(testKeys.length * 5)
            var idx = 0
            var top1 = ""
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

    private fun publishIfCurrent(
        requestedSid: Long,
        snap: DecodeSnapshot?,
        startNano: Long,
        onResult: ((DecodeSnapshot) -> Unit)?,
    ) {
        val elapsedMicros = (System.nanoTime() - startNano) / 1000L
        _lastLatencyMicros.value = elapsedMicros
        if (snap == null) return
        // Discard stale results if a newer keystroke has already incremented latestSessionId
        if (snap.sessionId < latestSessionId.get() || requestedSid < latestSessionId.get()) {
            return
        }
        _snapshot.value = snap
        onResult?.invoke(snap)
    }

    fun currentSessionId(): Long = latestSessionId.get()

    override fun close() {
        val closer = scope.launch {
            backend.close()
        }
        closer.invokeOnCompletion {
            scope.cancel()
            ownedDispatcher?.close()
        }
    }

    companion object {
        const val LEXICON_ASSET_NAME = "zhuyin_v2_lexicon.bin"
    }
}

data class LatencyBenchmarkResult(
    val sampleCount: Int,
    val avgMicros: Long,
    val p95Micros: Long,
    val decodedText: String,
)
