package com.zhuyinv2.ime.service

import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.Window
import android.view.inputmethod.EditorInfo
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.zhuyinv2.ime.bridge.CandidateItem
import com.zhuyinv2.ime.bridge.DecodeSnapshot
import com.zhuyinv2.ime.bridge.DecoderSessionCoordinator
import com.zhuyinv2.ime.prefs.ImePreferences
import com.zhuyinv2.ime.prefs.TouchCalibrator
import com.zhuyinv2.ime.ui.ZhuyinKeyboardRoot
import com.zhuyinv2.ime.ui.ZhuyinV2Theme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File

/**
 * Layer 1 Android InputMethodService hosting Jetpack Compose UI over
 * Layer 2 DecoderSessionCoordinator and Layer 3/4 Rust mmap engine.
 *
 * Maintenance I/O (personal lexicon + touch calibration) is strictly isolated
 * to background Dispatchers.IO on startup and `onFinishInputView`, never on keystroke hot paths.
 */
class ZhuyinV2InputMethodService : InputMethodService() {

    private val lifecycleOwner = KeyboardViewLifecycleOwner()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val maintenanceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val navBarBottomPx = mutableIntStateOf(0)
    private val touchCalibrator = TouchCalibrator()

    private var rootComposeView: ComposeView? = null
    private var lastMaintenanceRevision: Long = -1L
    private lateinit var personalLexiconFile: File
    private lateinit var touchCalibrationFile: File
    private lateinit var preferences: ImePreferences
    private lateinit var coordinator: DecoderSessionCoordinator

    override fun onCreate() {
        super.onCreate()
        lifecycleOwner.onCreate()
        preferences = ImePreferences(this)
        personalLexiconFile = File(filesDir, DecoderSessionCoordinator.PERSONAL_LEXICON_FILE_NAME)
        touchCalibrationFile = File(filesDir, TouchCalibrator.CALIBRATION_FILE_NAME)
        lastMaintenanceRevision = preferences.settings.value.maintenanceRevision

        coordinator = DecoderSessionCoordinator()
        // Non-blocking mmap lexicon load + async personal lexicon hydration off main thread.
        coordinator.initializeFromAssets(
            assets = assets,
            initialLayout = preferences.settings.value.layout,
            personalLexiconFile = personalLexiconFile,
        )
        maintenanceScope.launch {
            touchCalibrator.loadFromFile(touchCalibrationFile)
        }
    }

    override fun onConfigureWindow(win: Window, isFullscreen: Boolean, isCandidatesOnly: Boolean) {
        super.onConfigureWindow(win, isFullscreen, isCandidatesOnly)
        configureEdgeToEdgeWindow(win)
    }

    override fun onCreateInputView(): View {
        val imeWindow = window?.window
        configureEdgeToEdgeWindow(imeWindow)
        lifecycleOwner.attachToDecorView(imeWindow?.decorView)

        val composeView = ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)

            // Single authoritative source for bottom navigation bar + display cutout insets
            // on Android 15–17 / HyperOS 4 Edge-to-Edge IME windows.
            ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
                val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
                val cutoutBottom = insets.getInsets(WindowInsetsCompat.Type.displayCutout()).bottom
                navBarBottomPx.intValue = maxOf(navBottom, cutoutBottom)
                insets
            }
            addOnAttachStateChangeListener(
                object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) {
                        ViewCompat.requestApplyInsets(v)
                    }

                    override fun onViewDetachedFromWindow(v: View) = Unit
                }
            )

            setContent {
                val settings by preferences.settings.collectAsState()
                val snapshot by coordinator.snapshot.collectAsState()
                val isPrivate by coordinator.privateMode.collectAsState()
                val bottomInsetPx by navBarBottomPx

                ZhuyinV2Theme(themeMode = settings.themeMode) {
                    ZhuyinKeyboardRoot(
                        layout = settings.layout,
                        hitboxInsetPercent = settings.hitboxInsetPercent,
                        keyboardHeightDp = settings.keyboardHeight.gridHeightDp,
                        extraBottomMarginDp = settings.extraBottomMarginDp,
                        hapticEnabled = settings.hapticEnabled,
                        touchCalibrator = touchCalibrator,
                        snapshot = snapshot,
                        isPrivateMode = isPrivate,
                        navBarBottomPx = bottomInsetPx,
                        onFuzzyKey = { keyChar ->
                            coordinator.pushFuzzyKey(keyChar) { updated ->
                                syncComposingOnMain(updated)
                            }
                        },
                        onExactSymbol = { symId ->
                            coordinator.pushExactSymbol(symId) { updated ->
                                syncComposingOnMain(updated)
                            }
                        },
                        onCycleTone = {
                            if (coordinator.snapshot.value.tokenCount > 0) {
                                coordinator.cycleTone { updated ->
                                    syncComposingOnMain(updated)
                                }
                            } else {
                                SafeInputConnection.commitText(currentInputConnection, " ")
                            }
                        },
                        onCandidateClick = { candidate ->
                            val cur = coordinator.snapshot.value
                            if (cur.isFocusEditing) {
                                coordinator.lockSpan(
                                    startToken = cur.focusStart,
                                    endToken = cur.focusEnd,
                                    text = candidate.text,
                                    reading = candidate.reading,
                                ) { updated ->
                                    syncComposingOnMain(updated)
                                }
                            } else {
                                commitCandidate(candidate)
                            }
                        },
                        onForgetCandidate = { text ->
                            coordinator.forgetCandidate(text) { updated ->
                                syncComposingOnMain(updated)
                            }
                        },
                        onSegmentTap = { seg ->
                            val cur = coordinator.snapshot.value
                            if (cur.focusStart == seg.startToken && cur.focusEnd == seg.endToken) {
                                coordinator.clearFocusSpan()
                            } else {
                                coordinator.setFocusSpan(seg.startToken, seg.endToken)
                            }
                        },
                        onClearFocusSpan = {
                            coordinator.clearFocusSpan()
                        },
                        onBackspace = {
                            if (coordinator.snapshot.value.tokenCount > 0) {
                                coordinator.backspace { updated ->
                                    syncComposingOnMain(updated)
                                }
                            } else {
                                SafeInputConnection.deleteBackwardWhenNotComposing(
                                    currentInputConnection
                                )
                                refreshLeftContextIfAllowed()
                            }
                        },
                        onBackspaceSwipeClear = {
                            if (coordinator.snapshot.value.tokenCount > 0) {
                                coordinator.clear {
                                    mainHandler.post {
                                        SafeInputConnection.setComposing(currentInputConnection, "")
                                    }
                                }
                            } else {
                                SafeInputConnection.deleteWordBackwardWhenNotComposing(
                                    currentInputConnection
                                )
                                refreshLeftContextIfAllowed()
                            }
                        },
                        onClearComposing = {
                            coordinator.clear {
                                mainHandler.post {
                                    SafeInputConnection.setComposing(currentInputConnection, "")
                                }
                            }
                        },
                        onCommitPrimaryOrSpace = {
                            val current = coordinator.snapshot.value
                            val top = current.candidates.firstOrNull()
                            if (current.tokenCount > 0 && top != null) {
                                if (current.isFocusEditing) {
                                    coordinator.lockSpan(
                                        startToken = current.focusStart,
                                        endToken = current.focusEnd,
                                        text = top.text,
                                        reading = top.reading,
                                    ) { updated ->
                                        syncComposingOnMain(updated)
                                    }
                                } else {
                                    commitCandidate(top)
                                }
                            } else {
                                SafeInputConnection.commitText(currentInputConnection, " ")
                            }
                        },
                        onCursorMove = { delta ->
                            if (coordinator.snapshot.value.tokenCount == 0) {
                                SafeInputConnection.moveCursor(currentInputConnection, delta)
                                refreshLeftContextIfAllowed()
                            }
                        },
                        onEnter = {
                            val current = coordinator.snapshot.value
                            val top = current.candidates.firstOrNull()
                            if (current.tokenCount > 0 && top != null) {
                                commitCandidate(top)
                            } else {
                                SafeInputConnection.performEnterOrAction(
                                    currentInputConnection,
                                    currentInputEditorInfo,
                                )
                                refreshLeftContextIfAllowed()
                            }
                        },
                        onCommitRawSymbol = { rawText ->
                            val current = coordinator.snapshot.value
                            val top = current.candidates.firstOrNull()
                            if (current.tokenCount > 0 && top != null) {
                                coordinator.commitCandidate(top) {
                                    mainHandler.post {
                                        SafeInputConnection.commitAndUpdateComposing(
                                            currentInputConnection,
                                            committed = top.text + rawText,
                                            remainingComposing = "",
                                        )
                                        refreshLeftContextIfAllowed()
                                    }
                                }
                            } else {
                                SafeInputConnection.commitText(currentInputConnection, rawText)
                                refreshLeftContextIfAllowed()
                            }
                        },
                    )
                }
            }
        }
        rootComposeView = composeView
        return composeView
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        val imeWindow = window?.window
        configureEdgeToEdgeWindow(imeWindow)
        lifecycleOwner.attachToDecorView(imeWindow?.decorView)
        lifecycleOwner.onStartInputView()
        rootComposeView?.let { view ->
            ViewCompat.getRootWindowInsets(view)?.let { insets ->
                val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
                val cutoutBottom = insets.getInsets(WindowInsetsCompat.Type.displayCutout()).bottom
                navBarBottomPx.intValue = maxOf(navBottom, cutoutBottom)
            }
            ViewCompat.requestApplyInsets(view)
        }
        preferences.refresh()
        val settings = preferences.settings.value

        // If user imported personal lexicon or reset touch calibration in Settings, reload off main thread.
        if (settings.maintenanceRevision != lastMaintenanceRevision) {
            lastMaintenanceRevision = settings.maintenanceRevision
            coordinator.reloadPersonalLexiconAsync(personalLexiconFile)
            maintenanceScope.launch {
                if (touchCalibrationFile.exists()) {
                    touchCalibrator.loadFromFile(touchCalibrationFile)
                } else {
                    touchCalibrator.reset()
                }
            }
        }

        val isPrivate = SafeInputConnection.isPrivateEditor(info)
        coordinator.setPrivateMode(isPrivate)
        coordinator.setLayout(settings.layout)
        coordinator.clear()

        if (!isPrivate) {
            val left = SafeInputConnection.readLeftContext(currentInputConnection, 62)
            coordinator.setLeftContext(left)
        } else {
            coordinator.setLeftContext("")
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        SafeInputConnection.finishComposing(currentInputConnection)
        coordinator.clear()
        // Flush personal lexicon and spatial calibration strictly off the hot path on Dispatchers.IO.
        if (!coordinator.privateMode.value) {
            coordinator.flushPersonalLexiconAsync(personalLexiconFile)
            maintenanceScope.launch {
                touchCalibrator.flushToFileIfDirty(touchCalibrationFile)
            }
        }
        lifecycleOwner.onFinishInputView()
    }

    override fun onDestroy() {
        rootComposeView?.let { ViewCompat.setOnApplyWindowInsetsListener(it, null) }
        rootComposeView = null
        lifecycleOwner.onDestroy()
        maintenanceScope.cancel()
        if (::preferences.isInitialized) {
            preferences.release()
        }
        if (::coordinator.isInitialized) {
            coordinator.close()
        }
        super.onDestroy()
    }

    private fun configureEdgeToEdgeWindow(win: Window?) {
        win?.let {
            WindowCompat.setDecorFitsSystemWindows(it, false)
        }
    }

    private fun refreshLeftContextIfAllowed() {
        if (!coordinator.privateMode.value) {
            val left = SafeInputConnection.readLeftContext(currentInputConnection, 62)
            coordinator.setLeftContext(left)
        }
    }

    private fun syncComposingOnMain(snapshot: DecodeSnapshot) {
        mainHandler.post {
            val preview = if (snapshot.segments.isNotEmpty()) {
                snapshot.segments.joinToString(separator = "") { it.text }
            } else {
                snapshot.candidates.firstOrNull()?.text ?: snapshot.composingReading
            }
            SafeInputConnection.setComposing(currentInputConnection, preview)
        }
    }

    private fun commitCandidate(candidate: CandidateItem) {
        coordinator.commitCandidate(candidate) { remaining ->
            mainHandler.post {
                val nextPreview = if (remaining.tokenCount > 0) {
                    if (remaining.segments.isNotEmpty()) {
                        remaining.segments.joinToString(separator = "") { it.text }
                    } else {
                        remaining.candidates.firstOrNull()?.text ?: remaining.composingReading
                    }
                } else {
                    ""
                }
                SafeInputConnection.commitAndUpdateComposing(
                    currentInputConnection,
                    committed = candidate.text,
                    remainingComposing = nextPreview,
                )
                refreshLeftContextIfAllowed()
            }
        }
    }
}
