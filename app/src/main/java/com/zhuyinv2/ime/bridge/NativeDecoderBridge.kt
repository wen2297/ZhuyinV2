package com.zhuyinv2.ime.bridge

/**
 * Abstraction over Layer 3 Rust JNI backend so Layer 2 concurrency & session logic
 * can be verified cleanly in JVM unit tests without loading Android native libraries.
 */
interface DecoderBackend {
    val isReady: Boolean
    fun initFromFd(fd: Int, offset: Long, length: Long, layoutId: Int): Boolean
    fun initFromPath(path: String, layoutId: Int): Boolean
    fun setLayout(layoutId: Int, sessionId: Long, topK: Int): DecodeSnapshot?
    fun setPrivateMode(enabled: Boolean)
    fun setLeftContext(text: String)
    fun pushFuzzyKey(keyByte: Int, sessionId: Long, topK: Int): DecodeSnapshot?
    fun pushExactSymbol(symId: Int, sessionId: Long, topK: Int): DecodeSnapshot?
    fun pushSpatial41(
        symIds: IntArray,
        logProbsMilli: IntArray,
        count: Int,
        sessionId: Long,
        topK: Int,
    ): DecodeSnapshot? {
        if (count <= 0 || symIds.isEmpty()) return null
        return pushExactSymbol(symIds[0], sessionId, topK)
    }
    fun mutateSpatial41Only(symIds: IntArray, logProbsMilli: IntArray, count: Int) {
        if (count > 0 && symIds.isNotEmpty()) {
            mutateOnly(1, symIds[0])
        }
    }
    fun pushSpatialKey(
        keyBytes: IntArray,
        logProbsMilli: IntArray,
        count: Int,
        sessionId: Long,
        topK: Int,
    ): DecodeSnapshot? {
        if (count <= 0 || keyBytes.isEmpty()) return null
        return pushFuzzyKey(keyBytes[0], sessionId, topK)
    }
    fun mutateSpatialKeyOnly(keyBytes: IntArray, logProbsMilli: IntArray, count: Int) {
        if (count > 0 && keyBytes.isNotEmpty()) {
            mutateOnly(0, keyBytes[0])
        }
    }
    fun pushSpatial41Packed(
        idsPacked: Long,
        probsPacked: Long,
        count: Int,
        sessionId: Long,
        topK: Int,
    ): DecodeSnapshot? {
        val n = count.coerceIn(0, 4)
        if (n <= 0) return null
        val ids = IntArray(n) { i -> ((idsPacked ushr (i * 8)) and 0xFFL).toInt() }
        val probs = IntArray(n) { i -> (((probsPacked ushr (i * 16)) and 0xFFFFL).toShort()).toInt() }
        return pushSpatial41(ids, probs, n, sessionId, topK)
    }
    fun mutateSpatial41PackedOnly(idsPacked: Long, probsPacked: Long, count: Int) {
        val n = count.coerceIn(0, 4)
        if (n <= 0) return
        val ids = IntArray(n) { i -> ((idsPacked ushr (i * 8)) and 0xFFL).toInt() }
        val probs = IntArray(n) { i -> (((probsPacked ushr (i * 16)) and 0xFFFFL).toShort()).toInt() }
        mutateSpatial41Only(ids, probs, n)
    }
    fun pushSpatialKeyPacked(
        idsPacked: Long,
        probsPacked: Long,
        count: Int,
        sessionId: Long,
        topK: Int,
    ): DecodeSnapshot? {
        val n = count.coerceIn(0, 4)
        if (n <= 0) return null
        val ids = IntArray(n) { i -> ((idsPacked ushr (i * 8)) and 0xFFL).toInt() }
        val probs = IntArray(n) { i -> (((probsPacked ushr (i * 16)) and 0xFFFFL).toShort()).toInt() }
        return pushSpatialKey(ids, probs, n, sessionId, topK)
    }
    fun mutateSpatialKeyPackedOnly(idsPacked: Long, probsPacked: Long, count: Int) {
        val n = count.coerceIn(0, 4)
        if (n <= 0) return
        val ids = IntArray(n) { i -> ((idsPacked ushr (i * 8)) and 0xFFL).toInt() }
        val probs = IntArray(n) { i -> (((probsPacked ushr (i * 16)) and 0xFFFFL).toShort()).toInt() }
        mutateSpatialKeyOnly(ids, probs, n)
    }
    fun revertRecentCommit(): Boolean = false
    fun cycleTone(sessionId: Long, topK: Int): DecodeSnapshot?
    fun pushTone(tone: Int, sessionId: Long, topK: Int): DecodeSnapshot?
    fun backspace(sessionId: Long, topK: Int): DecodeSnapshot?
    fun commitCandidate(text: String, consumedTokens: Int, sessionId: Long, topK: Int): DecodeSnapshot?
    fun setFocusSpan(startToken: Int, endToken: Int, sessionId: Long, topK: Int): DecodeSnapshot?
    fun lockSpan(
        startToken: Int,
        endToken: Int,
        text: String,
        reading: String,
        sessionId: Long,
        topK: Int,
    ): DecodeSnapshot?
    fun lockHeadSyllable(
        syllableId: Int,
        endToken: Int,
        sessionId: Long,
        topK: Int,
    ): DecodeSnapshot?
    fun forgetCandidate(text: String, sessionId: Long, topK: Int): DecodeSnapshot?
    fun exportPersonalJson(): String?
    fun importPersonalJson(json: String, replace: Boolean): Int
    fun clear(sessionId: Long, topK: Int): DecodeSnapshot?
    fun getSnapshot(sessionId: Long, topK: Int): DecodeSnapshot? = null
    fun warmUp() {}
    fun predictNextWords(prevWord: String, topK: Int): List<String> = emptyList()
    fun close()

    /** Advance state without decoding a snapshot (burst coalescing).
     *  op: 0=fuzzy, 1=exact, 2=tone, 3=cycle tone, 4=backspace. */
    fun mutateOnly(op: Int, arg: Int) {
        when (op) {
            0 -> pushFuzzyKey(arg, 0L, 4)
            1 -> pushExactSymbol(arg, 0L, 4)
            2 -> pushTone(arg, 0L, 4)
            3 -> cycleTone(0L, 4)
            4 -> backspace(0L, 4)
        }
    }
}

/**
 * Thin JNI gateway to `libzhuyin_v2_core.so`.
 * All strings cross the FFI boundary as raw UTF-8 ByteArrays (zero ModifiedUTF8).
 */
object NativeDecoderBridge {
    @Volatile
    var libraryLoaded: Boolean = false
        private set

    init {
        libraryLoaded = runCatching {
            System.loadLibrary("zhuyin_v2_core")
            true
        }.getOrDefault(false)
    }

    @JvmStatic
    external fun nativeCreateFromFd(fd: Int, offset: Long, length: Long, layoutId: Int): Long

    @JvmStatic
    external fun nativeCreateFromPath(pathUtf8: ByteArray, layoutId: Int): Long

    @JvmStatic
    external fun nativeDestroy(handle: Long)

    @JvmStatic
    external fun nativeSetLayout(handle: Long, layoutId: Int, sessionId: Long, topK: Int): ByteArray?

    @JvmStatic
    external fun nativeSetPrivateMode(handle: Long, enabled: Boolean)

    @JvmStatic
    external fun nativeSetLeftContext(handle: Long, textUtf8: ByteArray)

    @JvmStatic
    external fun nativePushFuzzyKey(handle: Long, keyByte: Int, sessionId: Long, topK: Int): ByteArray?

    @JvmStatic
    external fun nativePushExactSymbol(handle: Long, symId: Int, sessionId: Long, topK: Int): ByteArray?

    @JvmStatic
    external fun nativePushSpatial41(
        handle: Long,
        symIds: IntArray,
        logProbsMilli: IntArray,
        count: Int,
        sessionId: Long,
        topK: Int,
    ): ByteArray?

    @JvmStatic
    external fun nativeMutateSpatial41Only(
        handle: Long,
        symIds: IntArray,
        logProbsMilli: IntArray,
        count: Int,
    )

    @JvmStatic
    external fun nativePushSpatialKey(
        handle: Long,
        keyBytes: IntArray,
        logProbsMilli: IntArray,
        count: Int,
        sessionId: Long,
        topK: Int,
    ): ByteArray?

    @JvmStatic
    external fun nativeMutateSpatialKeyOnly(
        handle: Long,
        keyBytes: IntArray,
        logProbsMilli: IntArray,
        count: Int,
    )

    @JvmStatic
    external fun nativePushSpatial41Packed(
        handle: Long,
        idsPacked: Long,
        probsPacked: Long,
        count: Int,
        sessionId: Long,
        topK: Int,
    ): ByteArray?

    @JvmStatic
    external fun nativeMutateSpatial41PackedOnly(
        handle: Long,
        idsPacked: Long,
        probsPacked: Long,
        count: Int,
    )

    @JvmStatic
    external fun nativePushSpatialKeyPacked(
        handle: Long,
        idsPacked: Long,
        probsPacked: Long,
        count: Int,
        sessionId: Long,
        topK: Int,
    ): ByteArray?

    @JvmStatic
    external fun nativeMutateSpatialKeyPackedOnly(
        handle: Long,
        idsPacked: Long,
        probsPacked: Long,
        count: Int,
    )

    @JvmStatic
    external fun nativeRevertRecentCommit(handle: Long): Boolean

    @JvmStatic
    external fun nativeCycleTone(handle: Long, sessionId: Long, topK: Int): ByteArray?

    @JvmStatic
    external fun nativePushTone(handle: Long, tone: Int, sessionId: Long, topK: Int): ByteArray?

    @JvmStatic
    external fun nativeBackspace(handle: Long, sessionId: Long, topK: Int): ByteArray?

    @JvmStatic
    external fun nativeCommitCandidate(
        handle: Long,
        textUtf8: ByteArray,
        consumedTokens: Int,
        sessionId: Long,
        topK: Int,
    ): ByteArray?

    @JvmStatic
    external fun nativeSetFocusSpan(
        handle: Long,
        startToken: Int,
        endToken: Int,
        sessionId: Long,
        topK: Int,
    ): ByteArray?

    @JvmStatic
    external fun nativeLockSpan(
        handle: Long,
        startToken: Int,
        endToken: Int,
        textUtf8: ByteArray,
        readingUtf8: ByteArray,
        sessionId: Long,
        topK: Int,
    ): ByteArray?

    @JvmStatic
    external fun nativeLockHeadSyllable(
        handle: Long,
        syllableId: Int,
        endToken: Int,
        sessionId: Long,
        topK: Int,
    ): ByteArray?

    @JvmStatic
    external fun nativeForgetCandidate(
        handle: Long,
        textUtf8: ByteArray,
        sessionId: Long,
        topK: Int,
    ): ByteArray?

    @JvmStatic
    external fun nativeExportPersonalJson(handle: Long): ByteArray?

    @JvmStatic
    external fun nativeImportPersonalJson(handle: Long, jsonUtf8: ByteArray, replace: Boolean): Int

    @JvmStatic
    external fun nativeClear(handle: Long, sessionId: Long, topK: Int): ByteArray?

    @JvmStatic
    external fun nativeMutateOnly(handle: Long, op: Int, arg: Int)

    @JvmStatic
    external fun nativeGetSnapshot(handle: Long, sessionId: Long, topK: Int): ByteArray?

    @JvmStatic
    external fun nativeWarmUp(handle: Long)

    @JvmStatic
    external fun nativePredictNextWords(handle: Long, prevWordUtf8: ByteArray, topK: Int): ByteArray?

    @JvmStatic
    external fun nativeIsLoaded(handle: Long): Boolean
}

class JniDecoderBackend : DecoderBackend {
    private var handle: Long = 0L

    private fun parseSnapshotBytes(bytes: ByteArray?): DecodeSnapshot? {
        if (bytes == null || bytes.isEmpty()) return null
        val t0 = System.nanoTime()
        val snap = DecodeSnapshot.fromWireBytes(bytes)
        LatencyRecorder.recordNs(LatencyRecorder.Stage.JNI_PARSE, t0)
        return snap
    }

    override val isReady: Boolean
        get() = NativeDecoderBridge.libraryLoaded && handle != 0L && NativeDecoderBridge.nativeIsLoaded(handle)

    override fun initFromFd(fd: Int, offset: Long, length: Long, layoutId: Int): Boolean {
        if (!NativeDecoderBridge.libraryLoaded) return false
        close()
        handle = NativeDecoderBridge.nativeCreateFromFd(fd, offset, length, layoutId)
        return handle != 0L
    }

    override fun initFromPath(path: String, layoutId: Int): Boolean {
        if (!NativeDecoderBridge.libraryLoaded) return false
        close()
        handle = NativeDecoderBridge.nativeCreateFromPath(path.toByteArray(Charsets.UTF_8), layoutId)
        return handle != 0L
    }

    override fun setLayout(layoutId: Int, sessionId: Long, topK: Int): DecodeSnapshot? {
        if (handle == 0L) return null
        return parseSnapshotBytes(
            NativeDecoderBridge.nativeSetLayout(handle, layoutId, sessionId, topK)
        )
    }

    override fun setPrivateMode(enabled: Boolean) {
        if (handle != 0L) {
            NativeDecoderBridge.nativeSetPrivateMode(handle, enabled)
        }
    }

    override fun setLeftContext(text: String) {
        if (handle != 0L) {
            NativeDecoderBridge.nativeSetLeftContext(handle, text.toByteArray(Charsets.UTF_8))
        }
    }

    override fun pushFuzzyKey(keyByte: Int, sessionId: Long, topK: Int): DecodeSnapshot? {
        if (handle == 0L) return null
        return parseSnapshotBytes(
            NativeDecoderBridge.nativePushFuzzyKey(handle, keyByte, sessionId, topK)
        )
    }

    override fun pushExactSymbol(symId: Int, sessionId: Long, topK: Int): DecodeSnapshot? {
        if (handle == 0L) return null
        return parseSnapshotBytes(
            NativeDecoderBridge.nativePushExactSymbol(handle, symId, sessionId, topK)
        )
    }

    override fun pushSpatial41(
        symIds: IntArray,
        logProbsMilli: IntArray,
        count: Int,
        sessionId: Long,
        topK: Int,
    ): DecodeSnapshot? {
        if (handle == 0L || count <= 0) return null
        return parseSnapshotBytes(
            NativeDecoderBridge.nativePushSpatial41(
                handle,
                symIds,
                logProbsMilli,
                count,
                sessionId,
                topK,
            )
        )
    }

    override fun mutateSpatial41Only(symIds: IntArray, logProbsMilli: IntArray, count: Int) {
        if (handle != 0L && count > 0) {
            NativeDecoderBridge.nativeMutateSpatial41Only(handle, symIds, logProbsMilli, count)
        }
    }

    override fun pushSpatialKey(
        keyBytes: IntArray,
        logProbsMilli: IntArray,
        count: Int,
        sessionId: Long,
        topK: Int,
    ): DecodeSnapshot? {
        if (handle == 0L || count <= 0) return null
        return parseSnapshotBytes(
            NativeDecoderBridge.nativePushSpatialKey(
                handle,
                keyBytes,
                logProbsMilli,
                count,
                sessionId,
                topK,
            )
        )
    }

    override fun mutateSpatialKeyOnly(keyBytes: IntArray, logProbsMilli: IntArray, count: Int) {
        if (handle != 0L && count > 0) {
            NativeDecoderBridge.nativeMutateSpatialKeyOnly(handle, keyBytes, logProbsMilli, count)
        }
    }

    override fun pushSpatial41Packed(
        idsPacked: Long,
        probsPacked: Long,
        count: Int,
        sessionId: Long,
        topK: Int,
    ): DecodeSnapshot? {
        if (handle == 0L || count <= 0) return null
        return parseSnapshotBytes(
            NativeDecoderBridge.nativePushSpatial41Packed(
                handle,
                idsPacked,
                probsPacked,
                count,
                sessionId,
                topK,
            )
        )
    }

    override fun mutateSpatial41PackedOnly(idsPacked: Long, probsPacked: Long, count: Int) {
        if (handle != 0L && count > 0) {
            NativeDecoderBridge.nativeMutateSpatial41PackedOnly(handle, idsPacked, probsPacked, count)
        }
    }

    override fun pushSpatialKeyPacked(
        idsPacked: Long,
        probsPacked: Long,
        count: Int,
        sessionId: Long,
        topK: Int,
    ): DecodeSnapshot? {
        if (handle == 0L || count <= 0) return null
        return parseSnapshotBytes(
            NativeDecoderBridge.nativePushSpatialKeyPacked(
                handle,
                idsPacked,
                probsPacked,
                count,
                sessionId,
                topK,
            )
        )
    }

    override fun mutateSpatialKeyPackedOnly(idsPacked: Long, probsPacked: Long, count: Int) {
        if (handle != 0L && count > 0) {
            NativeDecoderBridge.nativeMutateSpatialKeyPackedOnly(handle, idsPacked, probsPacked, count)
        }
    }

    override fun revertRecentCommit(): Boolean {
        if (handle == 0L) return false
        return NativeDecoderBridge.nativeRevertRecentCommit(handle)
    }

    override fun cycleTone(sessionId: Long, topK: Int): DecodeSnapshot? {
        if (handle == 0L) return null
        return parseSnapshotBytes(
            NativeDecoderBridge.nativeCycleTone(handle, sessionId, topK)
        )
    }

    override fun pushTone(tone: Int, sessionId: Long, topK: Int): DecodeSnapshot? {
        if (handle == 0L) return null
        return parseSnapshotBytes(
            NativeDecoderBridge.nativePushTone(handle, tone, sessionId, topK)
        )
    }

    override fun backspace(sessionId: Long, topK: Int): DecodeSnapshot? {
        if (handle == 0L) return null
        return parseSnapshotBytes(
            NativeDecoderBridge.nativeBackspace(handle, sessionId, topK)
        )
    }

    override fun commitCandidate(
        text: String,
        consumedTokens: Int,
        sessionId: Long,
        topK: Int,
    ): DecodeSnapshot? {
        if (handle == 0L) return null
        return parseSnapshotBytes(
            NativeDecoderBridge.nativeCommitCandidate(
                handle,
                text.toByteArray(Charsets.UTF_8),
                consumedTokens,
                sessionId,
                topK,
            )
        )
    }

    override fun setFocusSpan(
        startToken: Int,
        endToken: Int,
        sessionId: Long,
        topK: Int,
    ): DecodeSnapshot? {
        if (handle == 0L) return null
        return parseSnapshotBytes(
            NativeDecoderBridge.nativeSetFocusSpan(handle, startToken, endToken, sessionId, topK)
        )
    }

    override fun lockSpan(
        startToken: Int,
        endToken: Int,
        text: String,
        reading: String,
        sessionId: Long,
        topK: Int,
    ): DecodeSnapshot? {
        if (handle == 0L) return null
        return parseSnapshotBytes(
            NativeDecoderBridge.nativeLockSpan(
                handle,
                startToken,
                endToken,
                text.toByteArray(Charsets.UTF_8),
                reading.toByteArray(Charsets.UTF_8),
                sessionId,
                topK,
            )
        )
    }

    override fun lockHeadSyllable(
        syllableId: Int,
        endToken: Int,
        sessionId: Long,
        topK: Int,
    ): DecodeSnapshot? {
        if (handle == 0L) return null
        return parseSnapshotBytes(
            NativeDecoderBridge.nativeLockHeadSyllable(
                handle,
                syllableId,
                endToken,
                sessionId,
                topK,
            )
        )
    }

    override fun forgetCandidate(text: String, sessionId: Long, topK: Int): DecodeSnapshot? {
        if (handle == 0L) return null
        return parseSnapshotBytes(
            NativeDecoderBridge.nativeForgetCandidate(
                handle,
                text.toByteArray(Charsets.UTF_8),
                sessionId,
                topK,
            )
        )
    }

    override fun exportPersonalJson(): String? {
        if (handle == 0L) return null
        val bytes = NativeDecoderBridge.nativeExportPersonalJson(handle) ?: return null
        return String(bytes, Charsets.UTF_8)
    }

    override fun importPersonalJson(json: String, replace: Boolean): Int {
        if (handle == 0L) return -1
        return NativeDecoderBridge.nativeImportPersonalJson(
            handle,
            json.toByteArray(Charsets.UTF_8),
            replace,
        )
    }

    override fun clear(sessionId: Long, topK: Int): DecodeSnapshot? {
        if (handle == 0L) return null
        return parseSnapshotBytes(
            NativeDecoderBridge.nativeClear(handle, sessionId, topK)
        )
    }

    override fun getSnapshot(sessionId: Long, topK: Int): DecodeSnapshot? {
        if (handle == 0L) return null
        return parseSnapshotBytes(
            NativeDecoderBridge.nativeGetSnapshot(handle, sessionId, topK)
        )
    }

    override fun warmUp() {
        if (handle != 0L) {
            NativeDecoderBridge.nativeWarmUp(handle)
        }
    }

    override fun predictNextWords(prevWord: String, topK: Int): List<String> {
        if (handle == 0L || prevWord.isBlank() || topK <= 0) return emptyList()
        val bytes = NativeDecoderBridge.nativePredictNextWords(
            handle,
            prevWord.toByteArray(Charsets.UTF_8),
            topK,
        ) ?: return emptyList()
        if (bytes.isEmpty()) return emptyList()
        return String(bytes, Charsets.UTF_8)
            .split('\n')
            .filter { it.isNotEmpty() }
    }

    override fun mutateOnly(op: Int, arg: Int) {
        if (handle != 0L) NativeDecoderBridge.nativeMutateOnly(handle, op, arg)
    }

    override fun close() {
        if (handle != 0L) {
            val h = handle
            handle = 0L
            NativeDecoderBridge.nativeDestroy(h)
        }
    }
}
