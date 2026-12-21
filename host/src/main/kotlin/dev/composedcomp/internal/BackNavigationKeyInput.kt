package dev.composedcomp.internal

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.DefaultArchitectureComponentsOwner
import androidx.compose.ui.scene.ComposeScene
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.enableSavedStateHandles
import androidx.navigationevent.NavigationEventInput

/**
 * Mirrors Compose Multiplatform's desktop `BackNavigationEventInput`: an Escape key-down
 * completes a back navigation event. CMP 1.13 dismisses popups, menus and dialogs
 * (`dismissOnBackPress`) through navigation events, so a host must feed it keys the scene
 * left unconsumed, exactly like the AWT `ComposeSceneMediator` does.
 */
internal class BackNavigationKeyInput : NavigationEventInput() {
    fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.isEscapeDown()) {
            dispatchOnBackCompleted()
            return true
        }
        return false
    }
}

private fun KeyEvent.isEscapeDown() = type == KeyEventType.KeyDown && key == Key.Escape

/**
 * One window's architecture components (lifecycle, view models, saved state, navigation events),
 * as AWT's `ComposeContainer` keeps one per window, with [backInput] registered on its dispatcher.
 * [dispose] destroys it when the window goes: CMP clears the ViewModelStore on DESTROYED.
 */
internal class WindowArchitectureComponents {
    val owner = DefaultArchitectureComponentsOwner(enforceMainThread = false).apply {
        enableSavedStateHandles()
        setLifecycleState(Lifecycle.State.RESUMED)
    }
    val backInput = BackNavigationKeyInput().also { owner.navigationEventDispatcher.addInput(it) }

    fun dispose() {
        owner.navigationEventDispatcher.removeInput(backInput)
        owner.setLifecycleState(Lifecycle.State.DESTROYED)
    }
}

/**
 * The host's key path, both platforms, native and synthetic keys: an Escape key-down that cancels an
 * active IME preedit ([cancelPreedit] returns true) is spent on that; otherwise the scene sees the key
 * first, and only an unconsumed key reaches back navigation.
 */
internal fun ComposeScene.sendKeyEvent(
    event: KeyEvent,
    backInput: BackNavigationKeyInput,
    cancelPreedit: () -> Boolean,
): Boolean {
    if (event.isEscapeDown() && cancelPreedit()) return true
    return sendKeyEvent(event) || backInput.onKeyEvent(event)
}
