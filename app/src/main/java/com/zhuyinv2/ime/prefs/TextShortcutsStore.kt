package com.zhuyinv2.ime.prefs

import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

@Immutable
data class TextShortcut(
    val trigger: String,
    val expansion: String,
)

/**
 * Pure-local text replacement / quick-phrase store (iOS Text Replacement / Chaozhuyin style).
 *
 * Examples: `@@` -> email address, `載具` -> `/XXXXXXX`, `地址` -> home address.
 * Stored solely in app-private `filesDir/text_shortcuts.json` (zero network, allowBackup=false).
 */
class TextShortcutsStore(private val file: File) {

    private val lock = Any()
    private val entries = LinkedHashMap<String, String>()

    fun load() {
        val loaded = runCatching {
            if (!file.exists()) return@runCatching emptyList<TextShortcut>()
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val trig = obj.optString("t", "").trim()
                    val exp = obj.optString("e", "")
                    if (trig.isNotEmpty() && exp.isNotEmpty()) {
                        add(TextShortcut(trig, exp))
                    }
                }
            }
        }.getOrDefault(emptyList())

        synchronized(lock) {
            entries.clear()
            for (item in loaded.take(MAX_ENTRIES)) {
                entries[item.trigger] = item.expansion
            }
        }
    }

    fun snapshot(): List<TextShortcut> = synchronized(lock) {
        entries.entries.map { TextShortcut(it.key, it.value) }
    }

    fun upsert(trigger: String, expansion: String): Boolean {
        val t = trigger.trim()
        val e = expansion.trim()
        if (t.isEmpty() || e.isEmpty() || t.length > MAX_TRIGGER_LEN || e.length > MAX_EXPANSION_LEN) {
            return false
        }
        val toSave = synchronized(lock) {
            if (entries.size >= MAX_ENTRIES && !entries.containsKey(t)) {
                return false
            }
            entries[t] = e
            entries.entries.map { TextShortcut(it.key, it.value) }
        }
        persist(toSave)
        return true
    }

    fun remove(trigger: String): Boolean {
        val t = trigger.trim()
        val toSave = synchronized(lock) {
            if (entries.remove(t) == null) return false
            entries.entries.map { TextShortcut(it.key, it.value) }
        }
        persist(toSave)
        return true
    }

    fun lookupExact(trigger: String): String? {
        val t = trigger.trim()
        if (t.isEmpty()) return null
        return synchronized(lock) {
            entries[t] ?: entries.entries.firstOrNull { it.key.equals(t, ignoreCase = true) }?.value
        }
    }

    /**
     * Checks if any suffix of [recentText] (e.g. typed in English panel like `@@` or `tel`)
     * matches a registered shortcut trigger. Returns the longest matching [TextShortcut] or null.
     */
    fun matchSuffix(recentText: String): TextShortcut? {
        if (recentText.isEmpty()) return null
        return synchronized(lock) {
            var best: TextShortcut? = null
            for ((trig, exp) in entries) {
                if (recentText.endsWith(trig, ignoreCase = true)) {
                    if (best == null || trig.length > best.trigger.length) {
                        best = TextShortcut(trig, exp)
                    }
                }
            }
            best
        }
    }

    /**
     * Finds shortcut expansions matching any top candidate texts (e.g. typing 載具 -> `/XXXXXXX`).
     */
    fun matchForCandidates(candidateTexts: List<String>): List<TextShortcut> {
        if (candidateTexts.isEmpty()) return emptyList()
        return synchronized(lock) {
            if (entries.isEmpty()) return@synchronized emptyList()
            val out = ArrayList<TextShortcut>(2)
            val seen = HashSet<String>(4)
            for (text in candidateTexts.take(6)) {
                val exp = entries[text] ?: continue
                if (seen.add(exp)) {
                    out.add(TextShortcut(text, exp))
                    if (out.size >= 2) break
                }
            }
            out
        }
    }

    private fun persist(items: List<TextShortcut>) {
        runCatching {
            file.parentFile?.mkdirs()
            val arr = JSONArray()
            for (item in items) {
                arr.put(JSONObject().put("t", item.trigger).put("e", item.expansion))
            }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(arr.toString(), Charsets.UTF_8)
            tmp.renameTo(file)
        }
    }

    companion object {
        const val FILE_NAME = "text_shortcuts.json"
        const val MAX_ENTRIES = 200
        const val MAX_TRIGGER_LEN = 24
        const val MAX_EXPANSION_LEN = 240
    }
}
