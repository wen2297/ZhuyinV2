package com.zhuyinv2.ime.service

import androidx.compose.runtime.Immutable

@Immutable
data class ClipboardSuggestion(
    val fullText: String,
    val badgeLabel: String,
    val isOtp: Boolean,
)

/**
 * Pure in-memory smart clipboard suggestion tracker (Gboard / Samsung OTP pill style).
 *
 * Shows a one-tap paste capsule in the top toolbar for clipboard entries copied within
 * the last [SUGGESTION_TTL_MS] (2 minutes). Dismissed or pasted items never reappear
 * until the clipboard content changes. Never writes clipboard text to disk.
 */
class ClipboardSuggestionTracker {

    private var lastSeenText: String? = null
    private var lastSeenTimestampMs: Long = 0L
    private var dismissedText: String? = null

    fun evaluate(
        clipText: String?,
        clipTimestampMs: Long,
        nowMs: Long,
    ): ClipboardSuggestion? {
        val cleaned = clipText?.trim().orEmpty()
        if (cleaned.isEmpty() || cleaned.length > MAX_SUGGESTION_CHARS) {
            return null
        }
        if (cleaned == dismissedText) {
            return null
        }
        // Track first observation time when platform clip timestamp is unavailable (0).
        val effectiveTs = when {
            clipTimestampMs > 0L -> clipTimestampMs
            cleaned == lastSeenText -> lastSeenTimestampMs
            else -> nowMs
        }
        if (cleaned != lastSeenText) {
            lastSeenText = cleaned
            lastSeenTimestampMs = effectiveTs
        }
        if (nowMs - effectiveTs > SUGGESTION_TTL_MS) {
            return null
        }
        return formatSuggestion(cleaned)
    }

    fun dismiss(text: String) {
        dismissedText = text.trim()
    }

    companion object {
        const val SUGGESTION_TTL_MS = 120_000L // 2 minutes
        const val MAX_SUGGESTION_CHARS = 256
        private val OTP_REGEX = Regex("^\\d{4,8}$")

        internal fun formatSuggestion(cleaned: String): ClipboardSuggestion {
            val singleLine = cleaned.replace('\n', ' ').replace('\r', ' ').trim()
            val isOtp = OTP_REGEX.matches(singleLine)
            val isUrl = singleLine.startsWith("http://", ignoreCase = true) ||
                singleLine.startsWith("https://", ignoreCase = true)
            val preview = if (singleLine.length > 16) {
                singleLine.take(15) + "…"
            } else {
                singleLine
            }
            val icon = when {
                isOtp -> "🔢"
                isUrl -> "🔗"
                else -> "📋"
            }
            return ClipboardSuggestion(
                fullText = cleaned,
                badgeLabel = "$icon $preview",
                isOtp = isOtp,
            )
        }
    }
}
