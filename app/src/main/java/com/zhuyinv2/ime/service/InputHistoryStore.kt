package com.zhuyinv2.ime.service

import org.json.JSONArray
import java.io.File

/**
 * User-requested input history: the most recent committed text segments,
 * stored ONLY in the app-private files dir (allowBackup=false, no network).
 *
 * Privacy contract:
 * - Callers must never record from password / no-personalized-learning fields
 *   (the service checks private mode before every record).
 * - Fully visible in the clipboard/history panel and settings, one-tap clear,
 *   can be disabled in settings (default on because the user asked for it).
 * - Capped at [MAX_ENTRIES]; consecutive duplicates collapsed.
 */
class InputHistoryStore(private val file: File) {

    private val entries = ArrayDeque<String>()

    @Synchronized
    fun load() {
        entries.clear()
        runCatching {
            if (file.exists()) {
                val arr = JSONArray(file.readText(Charsets.UTF_8))
                for (i in 0 until arr.length()) {
                    val text = arr.optString(i, "")
                    if (text.isNotBlank()) entries.addLast(text)
                }
                while (entries.size > MAX_ENTRIES) entries.removeFirst()
            }
        }
    }

    /** Newest first, for display. */
    @Synchronized
    fun snapshot(): List<String> = entries.reversed()

    @Synchronized
    fun size(): Int = entries.size

    /** Returns true if an entry was added (caller persists off the hot path). */
    @Synchronized
    fun record(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        if (entries.lastOrNull() == trimmed) return false
        entries.addLast(trimmed.take(MAX_ENTRY_CHARS))
        while (entries.size > MAX_ENTRIES) entries.removeFirst()
        return true
    }

    @Synchronized
    fun clear() {
        entries.clear()
        runCatching { if (file.exists()) file.delete() }
    }

    /** Blocking file write; call on Dispatchers.IO only. */
    @Synchronized
    fun persist() {
        runCatching {
            file.parentFile?.mkdirs()
            val arr = JSONArray()
            entries.forEach { arr.put(it) }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(arr.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(arr.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    companion object {
        const val FILE_NAME = "input_history.json"
        const val MAX_ENTRIES = 100
        const val MAX_ENTRY_CHARS = 200
    }
}
