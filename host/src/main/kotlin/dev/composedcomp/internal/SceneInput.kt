package dev.composedcomp.internal

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.input.pointer.isAltPressed
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.scene.ComposeScene
import dev.composedcomp.shims.Win32RuntimeHooks

/** Translates native pointer and key events into [ComposeScene] input. */
internal class SceneInput(
    private val scene: ComposeScene,
    private val windowInfo: HostWindowInfo,
    private val inputModeManager: InputModeManager,
    private val backInput: BackNavigationKeyInput,
    private val cancelPreedit: () -> Boolean,
    /** Called for a press the scene got, with the mouse button or touch id: only that may start a window move. */
    private val onGestureAccepted: (isTouch: Boolean, id: Int) -> Unit,
) {
    private val pointers = ScenePointers(scene)
    private var mouseEntered = false

    fun dispatch(ev: NativeEventData) {
        if (ev.type == DcompAbi.EVENT_POINTER_CANCEL) {
            cancelPointers()
            return
        }
        val modifiers = Win32InputTranslator.toModifiers(ev.modifiers)
        windowInfo.keyboardModifiers = modifiers
        when (ev.type) {
            DcompAbi.EVENT_MOUSE_MOVE -> {
                if (!mouseEntered) {
                    mouseEntered = true
                    sendMouse(ev, PointerEventType.Enter, modifiers)
                }
                sendMouse(ev, PointerEventType.Move, modifiers)
            }
            DcompAbi.EVENT_MOUSE_LEAVE -> {
                mouseEntered = false
                pointers.sendMouse(
                    PointerEventType.Exit, pointers.mousePosition, PointerButtons(), modifiers, ev.timestampMs,
                )
            }
            DcompAbi.EVENT_MOUSE_BUTTON -> {
                val down = ev.i1 != 0
                val accepted = sendMouse(
                    ev,
                    if (down) PointerEventType.Press else PointerEventType.Release,
                    modifiers,
                    button = Win32InputTranslator.toPointerButton(ev.i0),
                )
                if (down && accepted) onGestureAccepted(false, ev.i0)
            }
            DcompAbi.EVENT_MOUSE_WHEEL -> {
                val precise = (ev.flags and DcompAbi.WHEEL_FLAG_PRECISE) != 0
                // Applications read scrollDelta in notches, so a touchpad's pixels become fractions of one. The scroll
                // config of Compose's lists turns them back into the same pixels.
                val notchPx = if (precise) TOUCHPAD_NOTCH_DP * scene.density.density else 1f
                Win32RuntimeHooks.lastWheelIsPrecise = precise
                Win32RuntimeHooks.lastWheelNotchPx = notchPx
                Win32RuntimeHooks.lastWheelScrollLines = ev.i1
                // Shift turns a vertical wheel into horizontal scrolling, as Windows applications do.
                val swapAxes = modifiers.isShiftPressed && ev.f2 == 0f
                val delta = if (swapAxes) Offset(ev.f3, 0f) else Offset(ev.f2, ev.f3)
                sendMouse(
                    ev,
                    PointerEventType.Scroll,
                    modifiers,
                    scrollDelta = delta / notchPx,
                )
            }
            DcompAbi.EVENT_CHAR ->
                scene.sendKeyEvent(keyEvent(Key.Unknown, KeyEventType.Unknown, codePoint = ev.i2, modifiers))
            DcompAbi.EVENT_POINTER_TOUCH -> {
                inputModeManager.requestInputMode(InputMode.Touch)
                val accepted = pointers.sendTouch(
                    ev.i0, ev.i1, Offset(ev.f0, ev.f1), pressure = ev.f2, modifiers, ev.timestampMs,
                )
                if (ev.i1 == ScenePointers.TOUCH_DOWN && accepted) onGestureAccepted(true, ev.i0)
            }
        }
    }

    /** Sends an `EVENT_KEY` and returns whether the application consumed it. */
    fun dispatchKey(ev: NativeEventData): Boolean {
        val modifiers = Win32InputTranslator.toModifiers(ev.modifiers)
        windowInfo.keyboardModifiers = modifiers
        val down = ev.i3 != 0
        return sendKey(
            keyEvent(
                key = Win32InputTranslator.toComposeKey(ev.i0, ev.i2),
                type = if (down) KeyEventType.KeyDown else KeyEventType.KeyUp,
                codePoint = if (down) ev.reserved.toInt() else 0,
                modifiers = modifiers,
            )
        )
    }

    fun sendKey(event: KeyEvent): Boolean {
        inputModeManager.requestInputMode(InputMode.Keyboard)
        return scene.sendKeyEvent(event, backInput, cancelPreedit)
    }

    fun cancelPointers() = pointers.cancel()

    private fun sendMouse(
        ev: NativeEventData,
        type: PointerEventType,
        modifiers: PointerKeyboardModifiers,
        scrollDelta: Offset = Offset.Zero,
        button: PointerButton? = null,
    ): Boolean = pointers.sendMouse(
        type,
        Offset(ev.f0, ev.f1),
        Win32InputTranslator.toPointerButtons(ev.buttonsMask),
        modifiers,
        ev.timestampMs,
        scrollDelta,
        button,
    )

    private fun keyEvent(key: Key, type: KeyEventType, codePoint: Int, modifiers: PointerKeyboardModifiers) = KeyEvent(
        key = key,
        type = type,
        codePoint = codePoint,
        isCtrlPressed = modifiers.isCtrlPressed,
        isMetaPressed = modifiers.isMetaPressed,
        isAltPressed = modifiers.isAltPressed,
        isShiftPressed = modifiers.isShiftPressed,
        nativeEvent = NATIVE_KEY_EVENT,
    )

    private companion object {
        /** What Wayland compositors send for one notch of a wheel. */
        const val TOUCHPAD_NOTCH_DP = 15f

        // For events without a native event Compose substitutes modifiers it tracked from earlier key presses. That
        // tracking misses releases while the window is unfocused and takes AltGr for Alt. Compose 1.13.0 reads the
        // event itself only in `isTypedEvent`, which :shims replaces.
        val NATIVE_KEY_EVENT: Any = Any()
    }
}
