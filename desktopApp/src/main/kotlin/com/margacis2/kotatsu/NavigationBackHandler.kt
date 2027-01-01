package com.margacis2.kotatsu

import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.InterceptPlatformTextInput
import java.awt.event.KeyEvent as AwtKeyEvent

val LocalIsTextInputFocused = compositionLocalOf { false }

/**
 * Tracks whenever any Material/Foundation text input inside [content] owns the active platform
 * text-input session so global shortcuts like Backspace never fire while typing or clearing text.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun TrackTextInputFocusHost(content: @Composable () -> Unit) {
    var activeInputSessions by remember { mutableIntStateOf(0) }
    InterceptPlatformTextInput(
        interceptor = { request, nextHandler ->
            activeInputSessions++
            try {
                nextHandler.startInputMethod(request)
            } finally {
                activeInputSessions = (activeInputSessions - 1).coerceAtLeast(0)
            }
        }
    ) {
        CompositionLocalProvider(LocalIsTextInputFocused provides (activeInputSessions > 0)) {
            content()
        }
    }
}

/**
 * Shared debouncer and held-key guard for Back / Backspace / Alt+Left / Escape navigation so rapid
 * double clicks or held key repeats never pop multiple screens or race AnimatedContent transitions.
 */
class DesktopNavigationBackGuard(
    private val debounceMs: Long = 220L
) {
    private var lastHandledAtMs = 0L
    private val heldKeys = mutableSetOf<Key>()

    fun dispatchClick(action: () -> Unit): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastHandledAtMs < debounceMs) return false
        lastHandledAtMs = now
        action()
        return true
    }

    fun handleKeyEvent(
        event: KeyEvent,
        isTextInputFocused: Boolean,
        onEscape: (() -> Boolean)? = null,
        onBack: () -> Boolean
    ): Boolean {
        if (event.type == KeyEventType.KeyUp) {
            heldKeys.remove(event.key)
            return false
        }
        if (event.type != KeyEventType.KeyDown) return false

        val isBackShortcut = when {
            event.key == Key.Backspace && !event.isCtrlPressed && !event.isAltPressed -> true
            event.key == Key.DirectionLeft && event.isAltPressed && !event.isCtrlPressed -> true
            else -> false
        }
        val isEscape = event.key == Key.Escape && !event.isCtrlPressed && !event.isAltPressed

        if (!isBackShortcut && !isEscape) return false

        // Never intercept Backspace while a text box/search input holds focus (even if currently empty).
        if (event.key == Key.Backspace && isTextInputFocused) {
            return false
        }
        if (event.key == Key.DirectionLeft && event.isAltPressed && isTextInputFocused) {
            return false
        }

        // Prevent AWT key auto-repeat from popping multiple stacked screens on a single key hold.
        val awtRepeat = runCatching {
            val awt = event.nativeKeyEvent as? AwtKeyEvent
            awt != null && !heldKeys.add(event.key)
        }.getOrDefault(!heldKeys.add(event.key))
        if (awtRepeat) return true

        val now = System.currentTimeMillis()
        if (now - lastHandledAtMs < debounceMs) return true

        val handled = if (isEscape) {
            onEscape?.invoke() ?: false
        } else {
            onBack()
        }
        if (handled) {
            lastHandledAtMs = now
        }
        return handled
    }
}
