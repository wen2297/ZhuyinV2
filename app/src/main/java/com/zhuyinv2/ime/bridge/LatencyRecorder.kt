package com.zhuyinv2.ime.bridge

/**
 * In-memory latency diagnostics, ported from Zhuyin v1's LatencyRecorder.
 *
 * Privacy contract (same as v1): the API accepts just (stage, microseconds),
 * so typed text, candidates or host-app identity cannot be recorded even by
 * accident. Samples live in fixed ring buffers, are never written to disk,
 * never backed up or uploaded, and vanish when the process restarts.
 * Aggregation (sorting for percentiles) happens only when the user opens
 * the settings page or copies the report — never on the keystroke path.
 */
object LatencyRecorder {

    enum class Stage(val label: String) {
        KEY_DECODE("key_decode"),
        TONE_DECODE("tone_decode"),
        BACKSPACE("backspace"),
        COMMIT("commit"),
        LAYOUT_SWITCH("layout_switch"),
        CLEAR("clear"),
        STARTUP("startup"),
        JNI_PARSE("jni_parse"),
        IC_COMPOSING("ic_composing"),
    }

    private const val CAPACITY = 256

    @Volatile
    var enabled: Boolean = true
        set(value) {
            field = value
            if (!value) clear()
        }

    private val buffers = Array(Stage.entries.size) { LongArray(CAPACITY) }
    private val heads = IntArray(Stage.entries.size)
    private val counts = IntArray(Stage.entries.size)

    /** Record one duration. Cheap: one array write under a short lock. */
    fun record(stage: Stage, durationUs: Long) {
        if (!enabled || durationUs < 0) return
        synchronized(buffers) {
            val i = stage.ordinal
            buffers[i][heads[i]] = durationUs
            heads[i] = (heads[i] + 1) % CAPACITY
            if (counts[i] < CAPACITY) counts[i]++
        }
    }

    fun recordNs(stage: Stage, startedNs: Long) {
        record(stage, (System.nanoTime() - startedNs) / 1_000)
    }

    data class Summary(val n: Int, val p50Us: Long, val p95Us: Long, val maxUs: Long)

    fun summary(stage: Stage): Summary {
        val samples = synchronized(buffers) {
            val i = stage.ordinal
            buffers[i].copyOf(counts[i])
        }
        if (samples.isEmpty()) return Summary(0, 0, 0, 0)
        samples.sort()
        return Summary(
            n = samples.size,
            p50Us = percentile(samples, 50),
            p95Us = percentile(samples, 95),
            maxUs = samples[samples.size - 1],
        )
    }

    /** Nearest-rank percentile over an ascending-sorted array. */
    internal fun percentile(sorted: LongArray, pct: Int): Long {
        require(sorted.isNotEmpty())
        val rank = ((pct / 100.0) * sorted.size).let {
            val ceil = kotlin.math.ceil(it).toInt()
            ceil.coerceIn(1, sorted.size)
        }
        return sorted[rank - 1]
    }

    fun clear() {
        synchronized(buffers) {
            heads.fill(0)
            counts.fill(0)
        }
    }

    /**
     * Plain-text report of numbers only. Stage rows with no samples are
     * shown as n=0 so missing stages are visible instead of silent.
     */
    fun buildReport(): String {
        val sb = StringBuilder()
        sb.append("ZhuyinV2 latency report (ms, durations only, no input content)\n")
        for (stage in Stage.entries) {
            val s = summary(stage)
            sb.append(stage.label)
                .append(" n=").append(s.n)
                .append(" p50=").append(formatMs(s.p50Us))
                .append(" p95=").append(formatMs(s.p95Us))
                .append(" max=").append(formatMs(s.maxUs))
                .append('\n')
        }
        return sb.toString().trimEnd()
    }

    private fun formatMs(us: Long): String =
        String.format(java.util.Locale.US, "%.2f", us / 1000.0)
}
