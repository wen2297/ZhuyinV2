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
import com.zhuyinv2.ime.ui.ZhuyinKeyboardRoot
import com.zhuyinv2.ime.ui.ZhuyinV2Theme

/**
 * Layer 1 Android InputMethodService hosting Jetpack Compose UI over
 * Layer 2 DecoderSessionCoordinator and Layer 3/4 Rust mmap engine.
 */
class ZhuyinV2InputMethodService : InputMethodService() {

    private val lifecycleOwner = KeyboardViewLifecycleOwner()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val navBarBottomPx = mutableIntStateOf(0)
    private var rootComposeView: ComposeView? = null
    private lateinit var preferences: ImePreferences
    private lateinit var coordinator: DecoderSessionCoordinator

    override fun onCreate() {
        super.onCreate()
        lifecycleOwner.onCreate()
        preferences = ImePreferences(this)
        coordinator = DecoderSessionCoordinator()
        // Non-blocking mmap lexicon load on the dedicated decoder thread.
        coordinator.initializeFromAssets(
            assets = assets,
            initialLayout = preferences.settings.value.layout,
        )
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
                            commitCandidate(candidate)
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
                                commitCandidate(top)
                            } else {
                                SafeInputConnection.commitText(currentInputConnection, " ")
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
                            }
                        },
                        onPunctuation = { punct ->
                            val current = coordinator.snapshot.value
                            val top = current.candidates.firstOrNull()
                            if (current.tokenCount > 0 && top != null) {
                                coordinator.commitCandidate(top) {
                                    mainHandler.post {
                                        SafeInputConnection.commitAndUpdateComposing(
                                            currentInputConnection,
                                            committed = top.text + punct,
                                            remainingComposing = "",
                                        )
                                    }
                                }
                            } else {
                                SafeInputConnection.commitText(currentInputConnection, punct)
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

        val isPrivate = SafeInputConnection.isPrivateEditor(info)
        coordinator.setPrivateMode(isPrivate)
        coordinator.setLayout(preferences.settings.value.layout)
        coordinator.clear()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        SafeInputConnection.finishComposing(currentInputConnection)
        coordinator.clear()
        lifecycleOwner.onFinishInputView()
    }

    override fun onDestroy() {
        rootComposeView?.let { ViewCompat.setOnApplyWindowInsetsListener(it, null) }
        rootComposeView = null
        lifecycleOwner.onDestroy()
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

    private fun syncComposingOnMain(snapshot: DecodeSnapshot) {
        mainHandler.post {
            val preview = snapshot.candidates.firstOrNull()?.text
                ?: snapshot.composingReading
            SafeInputConnection.setComposing(currentInputConnection, preview)
        }
    }

    private fun commitCandidate(candidate: CandidateItem) {
        coordinator.commitCandidate(candidate) { remaining ->
            mainHandler.post {
                val nextPreview = if (remaining.tokenCount > 0) {
                    remaining.candidates.firstOrNull()?.text ?: remaining.composingReading
                } else {
                    ""
                }
                SafeInputConnection.commitAndUpdateComposing(
                    currentInputConnection,
                    committed = candidate.text,
                    remainingComposing = nextPreview,
                )
            }
        }
    }
}
