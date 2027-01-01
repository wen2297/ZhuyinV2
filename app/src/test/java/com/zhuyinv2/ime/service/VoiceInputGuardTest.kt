package com.zhuyinv2.ime.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class VoiceInputGuardTest {

    @Test
    fun passwordFieldAlwaysDisabled() {
        assertEquals(
            VoiceStartDecision.DISABLED_PRIVATE_FIELD,
            VoiceInputGuard.decide(
                isListening = false,
                isPrivateField = true,
                hasRecordPermission = true,
                onDeviceAvailable = true,
            ),
        )
    }

    @Test
    fun noOnDeviceRecognizerMeansDisabledNeverCloud() {
        val decision = VoiceInputGuard.decide(
            isListening = false,
            isPrivateField = false,
            hasRecordPermission = true,
            onDeviceAvailable = false,
        )
        assertEquals(VoiceStartDecision.UNAVAILABLE_ON_DEVICE, decision)
        assertTrue(VoiceInputGuard.messageFor(decision)!!.contains("不使用雲端"))
    }

    @Test
    fun permissionRequiredBeforeStart() {
        assertEquals(
            VoiceStartDecision.NEED_RECORD_PERMISSION,
            VoiceInputGuard.decide(
                isListening = false,
                isPrivateField = false,
                hasRecordPermission = false,
                onDeviceAvailable = true,
            ),
        )
    }

    @Test
    fun tapWhileListeningStops() {
        assertEquals(
            VoiceStartDecision.STOP_LISTENING,
            VoiceInputGuard.decide(
                isListening = true,
                isPrivateField = false,
                hasRecordPermission = true,
                onDeviceAvailable = true,
            ),
        )
        assertNull(VoiceInputGuard.messageFor(VoiceStartDecision.STOP_LISTENING))
    }

    @Test
    fun happyPathStarts() {
        assertEquals(
            VoiceStartDecision.START,
            VoiceInputGuard.decide(
                isListening = false,
                isPrivateField = false,
                hasRecordPermission = true,
                onDeviceAvailable = true,
            ),
        )
    }

    /**
     * Source guard: the voice controller must never reference the cloud
     * recognizer factory, and must keep the offline extras. This fails the
     * build if a future edit adds a cloud fallback.
     */
    @Test
    fun controllerSourceHasNoCloudFallback() {
        val candidates = listOf(
            File("src/main/java/com/zhuyinv2/ime/service/VoiceInputController.kt"),
            File("app/src/main/java/com/zhuyinv2/ime/service/VoiceInputController.kt"),
        )
        val file = candidates.firstOrNull { it.exists() }
        assertNotNull("VoiceInputController.kt not found from ${File(".").absolutePath}", file)
        val src = file!!.readText()
        assertTrue(src.contains("createOnDeviceSpeechRecognizer"))
        assertTrue(src.contains("EXTRA_PREFER_OFFLINE"))
        // The plain factory would allow a network recognizer: forbidden.
        assertTrue(!src.contains("SpeechRecognizer.createSpeechRecognizer"))
    }

    @Test
    fun manifestKeepsZeroInternet() {
        val candidates = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml"),
        )
        val file = candidates.firstOrNull { it.exists() }
        assertNotNull("AndroidManifest.xml not found", file)
        val src = file!!.readText()
        assertTrue(!src.contains("android.permission.INTERNET"))
        assertTrue(!src.contains("ACCESS_NETWORK_STATE"))
        assertTrue(src.contains("android.permission.RECORD_AUDIO"))
        assertTrue(src.contains("allowBackup=\"false\""))
    }
}
