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
    fun pushFuzzyKey(keyByte: Int, sessionId: Long, topK: Int): DecodeSnapshot?
    fun pushExactSymbol(symId: Int, sessionId: Long, topK: Int): DecodeSnapshot?
    fun cycleTone(sessionId: Long, topK: Int): DecodeSnapshot?
    fun pushTone(tone: Int, sessionId: Long, topK: Int): DecodeSnapshot?
    fun backspace(sessionId: Long, topK: Int): DecodeSnapshot?
    fun commitCandidate(text: String, consumedTokens: Int, sessionId: Long, topK: Int): DecodeSnapshot?
    fun clear(sessionId: Long, topK: Int): DecodeSnapshot?
    fun close()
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
    external fun nativePushFuzzyKey(handle: Long, keyByte: Int, sessionId: Long, topK: Int): ByteArray?

    @JvmStatic
    external fun nativePushExactSymbol(handle: Long, symId: Int, sessionId: Long, topK: Int): ByteArray?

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
    external fun nativeClear(handle: Long, sessionId: Long, topK: Int): ByteArray?

    @JvmStatic
    external fun nativeIsLoaded(handle: Long): Boolean
}

class JniDecoderBackend : DecoderBackend {
    private var handle: Long = 0L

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
        return DecodeSnapshot.fromUtf8Json(
            NativeDecoderBridge.nativeSetLayout(handle, layoutId, sessionId, topK)
        )
    }

    override fun setPrivateMode(enabled: Boolean) {
        if (handle != 0L) {
            NativeDecoderBridge.nativeSetPrivateMode(handle, enabled)
        }
    }

    override fun pushFuzzyKey(keyByte: Int, sessionId: Long, topK: Int): DecodeSnapshot? {
        if (handle == 0L) return null
        return DecodeSnapshot.fromUtf8Json(
            NativeDecoderBridge.nativePushFuzzyKey(handle, keyByte, sessionId, topK)
        )
    }

    override fun pushExactSymbol(symId: Int, sessionId: Long, topK: Int): DecodeSnapshot? {
        if (handle == 0L) return null
        return DecodeSnapshot.fromUtf8Json(
            NativeDecoderBridge.nativePushExactSymbol(handle, symId, sessionId, topK)
        )
    }

    override fun cycleTone(sessionId: Long, topK: Int): DecodeSnapshot? {
        if (handle == 0L) return null
        return DecodeSnapshot.fromUtf8Json(
            NativeDecoderBridge.nativeCycleTone(handle, sessionId, topK)
        )
    }

    override fun pushTone(tone: Int, sessionId: Long, topK: Int): DecodeSnapshot? {
        if (handle == 0L) return null
        return DecodeSnapshot.fromUtf8Json(
            NativeDecoderBridge.nativePushTone(handle, tone, sessionId, topK)
        )
    }

    override fun backspace(sessionId: Long, topK: Int): DecodeSnapshot? {
        if (handle == 0L) return null
        return DecodeSnapshot.fromUtf8Json(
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
        return DecodeSnapshot.fromUtf8Json(
            NativeDecoderBridge.nativeCommitCandidate(
                handle,
                text.toByteArray(Charsets.UTF_8),
                consumedTokens,
                sessionId,
                topK,
            )
        )
    }

    override fun clear(sessionId: Long, topK: Int): DecodeSnapshot? {
        if (handle == 0L) return null
        return DecodeSnapshot.fromUtf8Json(
            NativeDecoderBridge.nativeClear(handle, sessionId, topK)
        )
    }

    override fun close() {
        if (handle != 0L) {
            val h = handle
            handle = 0L
            NativeDecoderBridge.nativeDestroy(h)
        }
    }
}
