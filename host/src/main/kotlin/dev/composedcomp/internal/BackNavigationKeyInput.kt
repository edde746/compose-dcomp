package dev.composedcomp.internal

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.scene.ComposeScene
import androidx.navigationevent.NavigationEventInput

/**
 * Mirrors Compose Multiplatform's desktop `BackNavigationEventInput`: an Escape key-down
 * completes a back navigation event. CMP 1.13 dismisses popups, menus and dialogs
 * (`dismissOnBackPress`) through navigation events, so a host must feed it keys the scene
 * left unconsumed, exactly like the AWT `ComposeSceneMediator` does.
 */
internal class BackNavigationKeyInput : NavigationEventInput() {
    fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
            dispatchOnBackCompleted()
            return true
        }
        return false
    }
}

/** The scene sees the key first; only an unconsumed key reaches back navigation. */
internal fun ComposeScene.sendKeyEvent(event: KeyEvent, backInput: BackNavigationKeyInput): Boolean =
    sendKeyEvent(event) || backInput.onKeyEvent(event)
