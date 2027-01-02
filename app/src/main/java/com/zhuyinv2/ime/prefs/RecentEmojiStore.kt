package com.zhuyinv2.ime.prefs

import org.json.JSONArray
import java.io.File

/**
 * Pure-local MRU store for recently used Emojis & Taiwan Kaomoji (Phase 4).
 * Never records in private/password fields.
 */
class RecentEmojiStore(private val file: File) {

    private val lock = Any()
    private val recent = ArrayDeque<String>(MAX_RECENT + 2)

    fun load() {
        val loaded = runCatching {
            if (!file.exists()) return@runCatching emptyList<String>()
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val s = arr.optString(i, "")
                    if (s.isNotEmpty()) add(s)
                }
            }
        }.getOrDefault(emptyList())

        synchronized(lock) {
            recent.clear()
            for (item in loaded.take(MAX_RECENT)) {
                if (!recent.contains(item)) {
                    recent.addLast(item)
                }
            }
        }
    }

    fun record(symbol: String, isPrivateMode: Boolean = false) {
        if (isPrivateMode || symbol.isBlank()) return
        val toSave = synchronized(lock) {
            recent.remove(symbol)
            recent.addFirst(symbol)
            while (recent.size > MAX_RECENT) {
                recent.removeLast()
            }
            recent.toList()
        }
        runCatching {
            file.parentFile?.mkdirs()
            val arr = JSONArray()
            for (s in toSave) arr.put(s)
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(arr.toString(), Charsets.UTF_8)
            tmp.renameTo(file)
        }
    }

    fun snapshot(): List<String> = synchronized(lock) { recent.toList() }

    companion object {
        const val FILE_NAME = "recent_emojis.json"
        const val MAX_RECENT = 24

        /** Curated Taiwan everyday Kaomoji (顏文字). */
        val TAIWAN_KAOMOJI: List<String> = listOf(
            "(´・ω・`)",
            "XD",
            "Orz",
            "QAQ",
            "TAT",
            "ˊ_>ˋ",
            "¯\\_(ツ)_/¯",
            "(つ´ω`)つ",
            "( ˘•ω•˘ )",
            "(*ﾟ▽ﾟ*)",
            "(｡･ω･｡)",
            "(´;ω;`)",
            "ヽ(✿ﾟ▽ﾟ)ノ",
            "(╬ﾟдﾟ)",
            "(*´∀`)~♥",
            "(╯°□°)╯︵ ┻━┻",
            "┬─┬ノ( º _ ºノ)",
            "(￣▽￣)",
            "( •̀ ω •́ )✧",
            "(つД`)ノ",
            "OwO",
            "UwU",
            "m(_ _)m",
            "ヾ(≧▽≦*)o",
        )
    }
}
