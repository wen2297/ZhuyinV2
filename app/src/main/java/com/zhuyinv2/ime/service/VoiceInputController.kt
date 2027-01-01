package com.zhuyinv2.ime.service

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat

/**
 * On-device-only voice input (batch 4, ported from V1).
 *
 * Hard rules:
 * - Only ever started by an explicit microphone-button tap; recognition
 *   stops by itself on a final result or error, and the recognizer is
 *   destroyed after every session. No background listening, ever.
 * - Only [SpeechRecognizer.createOnDeviceSpeechRecognizer] (API 31+) with
 *   [RecognizerIntent.EXTRA_PREFER_OFFLINE]. There is NO cloud fallback:
 *   if on-device recognition is unavailable the feature says so and stays
 *   disabled. The app holds zero INTERNET permission, so a network path
 *   does not exist anyway.
 * - No audio is recorded or stored by this app; partial results are shown
 *   transiently and dropped, only the final text is committed.
 * - Password / private editors: voice is disabled outright.
 */
enum class VoiceStartDecision {
    START,
    STOP_LISTENING,
    DISABLED_PRIVATE_FIELD,
    NEED_RECORD_PERMISSION,
    UNAVAILABLE_ON_DEVICE,
}

/** Pure guard logic, unit-tested without Android. */
object VoiceInputGuard {
    fun decide(
        isListening: Boolean,
        isPrivateField: Boolean,
        hasRecordPermission: Boolean,
        onDeviceAvailable: Boolean,
    ): VoiceStartDecision = when {
        isListening -> VoiceStartDecision.STOP_LISTENING
        isPrivateField -> VoiceStartDecision.DISABLED_PRIVATE_FIELD
        !onDeviceAvailable -> VoiceStartDecision.UNAVAILABLE_ON_DEVICE
        !hasRecordPermission -> VoiceStartDecision.NEED_RECORD_PERMISSION
        else -> VoiceStartDecision.START
    }

    fun messageFor(decision: VoiceStartDecision): String? = when (decision) {
        VoiceStartDecision.START,
        VoiceStartDecision.STOP_LISTENING -> null
        VoiceStartDecision.DISABLED_PRIVATE_FIELD -> "密碼欄已停用語音輸入"
        VoiceStartDecision.NEED_RECORD_PERMISSION ->
            "需要麥克風權限：請到 ZhuyinV2 設定開啟「本機語音」授權"
        VoiceStartDecision.UNAVAILABLE_ON_DEVICE ->
            "此裝置無本機語音辨識，語音已停用（不使用雲端）"
    }

    /** Recognizer error -> user-facing, honest, no-cloud-fallback message. */
    fun messageForError(errorCode: Int): String = when (errorCode) {
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
            "需要麥克風權限：請到 ZhuyinV2 設定開啟「本機語音」授權"
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
            "本機語音不支援繁體中文（台灣），語音已停用（不使用雲端）"
        SpeechRecognizer.ERROR_NO_MATCH -> "沒聽清楚，請再試一次"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "沒有聽到聲音，已停止"
        SpeechRecognizer.ERROR_AUDIO -> "麥克風無法使用，已停止"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "語音辨識忙碌中，請稍後再試"
        SpeechRecognizer.ERROR_NETWORK,
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
        SpeechRecognizer.ERROR_SERVER,
        SpeechRecognizer.ERROR_SERVER_DISCONNECTED ->
            "本機語音不可用，語音已停用（不使用雲端）"
        else -> "語音辨識失敗，已停止"
    }
}

sealed interface VoiceUiState {
    data object Idle : VoiceUiState
    data class Listening(val partialText: String = "") : VoiceUiState
    data class Message(val text: String) : VoiceUiState
}

class VoiceInputController(
    private val context: Context,
    private val onStateChange: (VoiceUiState) -> Unit,
    private val onFinalText: (String) -> Unit,
) {
    private var recognizer: SpeechRecognizer? = null

    var isListening: Boolean = false
        private set

    fun hasRecordPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            context, Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED

    fun isOnDeviceAvailable(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }
                .getOrDefault(false)

    /**
     * Microphone-button entry point. The only way recognition ever starts.
     */
    fun onMicTap(isPrivateField: Boolean) {
        when (
            val decision = VoiceInputGuard.decide(
                isListening = isListening,
                isPrivateField = isPrivateField,
                hasRecordPermission = hasRecordPermission(),
                onDeviceAvailable = isOnDeviceAvailable(),
            )
        ) {
            VoiceStartDecision.STOP_LISTENING -> stop()
            VoiceStartDecision.START -> start()
            else -> onStateChange(
                VoiceUiState.Message(VoiceInputGuard.messageFor(decision) ?: "")
            )
        }
    }

    private fun start() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            onStateChange(
                VoiceUiState.Message(
                    VoiceInputGuard.messageFor(VoiceStartDecision.UNAVAILABLE_ON_DEVICE) ?: ""
                )
            )
            return
        }
        stopInternal()
        val rec = runCatching {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        }.getOrNull()
        if (rec == null) {
            onStateChange(
                VoiceUiState.Message(
                    VoiceInputGuard.messageFor(VoiceStartDecision.UNAVAILABLE_ON_DEVICE) ?: ""
                )
            )
            return
        }
        recognizer = rec
        rec.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                isListening = true
                onStateChange(VoiceUiState.Listening())
            }

            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit

            override fun onError(error: Int) {
                // Includes client-initiated cancel; stay silent for that one
                // only if the user already stopped us (isListening false).
                val wasListening = isListening
                stopInternal()
                if (wasListening) {
                    onStateChange(
                        VoiceUiState.Message(VoiceInputGuard.messageForError(error))
                    )
                }
            }

            override fun onResults(results: Bundle?) {
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                stopInternal()
                if (text.isNotEmpty()) {
                    onStateChange(VoiceUiState.Idle)
                    onFinalText(text)
                } else {
                    onStateChange(VoiceUiState.Message("沒聽清楚，請再試一次"))
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (!isListening) return
                val text = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    .orEmpty()
                onStateChange(VoiceUiState.Listening(text))
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-TW")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "zh-TW")
            // Belt and braces: the recognizer is already on-device-only;
            // this additionally forbids any network preference inside it.
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        isListening = true
        onStateChange(VoiceUiState.Listening())
        runCatching { rec.startListening(intent) }.onFailure {
            stopInternal()
            onStateChange(
                VoiceUiState.Message(
                    VoiceInputGuard.messageFor(VoiceStartDecision.UNAVAILABLE_ON_DEVICE) ?: ""
                )
            )
        }
    }

    /** User tap-to-stop, keyboard closing, or private field: mic off now. */
    fun stop() {
        val wasListening = isListening
        stopInternal()
        if (wasListening) onStateChange(VoiceUiState.Idle)
    }

    fun destroy() {
        stopInternal()
    }

    private fun stopInternal() {
        isListening = false
        recognizer?.let { rec ->
            runCatching { rec.cancel() }
            runCatching { rec.destroy() }
        }
        recognizer = null
    }
}
