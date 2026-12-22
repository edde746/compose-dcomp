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
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isAltPressed
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.scene.ComposeScenePointer
import dev.composedcomp.shims.Win32RuntimeHooks

/** Translates native pointer and key events into [ComposeScene] input. */
internal class SceneInput(
    private val scene: ComposeScene,
    private val windowInfo: HostWindowInfo,
    private val inputModeManager: InputModeManager,
) {
    private val activeTouches = LinkedHashMap<Int, ComposeScenePointer>()
    private var mouseInside = false
    private var lastMousePosition = Offset.Zero

    fun dispatch(ev: NativeEventData) {
        if (ev.type == DcompAbi.EVENT_POINTER_CANCEL) {
            cancelPointers()
            return
        }
        val modifiers = Win32InputTranslator.toModifiers(ev.modifiers)
        windowInfo.keyboardModifiers = modifiers
        // Compose releases every contact that a pointer event does not list, so mouse input would end the touch gesture.
        if (activeTouches.isNotEmpty() && ev.type in DcompAbi.EVENT_MOUSE_MOVE..DcompAbi.EVENT_MOUSE_WHEEL) {
            if (ev.type == DcompAbi.EVENT_MOUSE_LEAVE) mouseInside = false
            return
        }
        when (ev.type) {
            DcompAbi.EVENT_MOUSE_MOVE -> {
                if (!mouseInside) {
                    mouseInside = true
                    sendMouse(ev, PointerEventType.Enter, modifiers)
                }
                sendMouse(ev, PointerEventType.Move, modifiers)
            }
            DcompAbi.EVENT_MOUSE_LEAVE -> {
                mouseInside = false
                scene.sendPointerEvent(
                    eventType = PointerEventType.Exit,
                    position = lastMousePosition,
                    timeMillis = ev.timestampMs,
                    type = PointerType.Mouse,
                    buttons = PointerButtons(),
                    keyboardModifiers = modifiers,
                )
            }
            DcompAbi.EVENT_MOUSE_BUTTON -> sendMouse(
                ev,
                if (ev.i1 != 0) PointerEventType.Press else PointerEventType.Release,
                modifiers,
                button = Win32InputTranslator.toPointerButton(ev.i0),
            )
            DcompAbi.EVENT_MOUSE_WHEEL -> {
                Win32RuntimeHooks.lastWheelIsPrecise = (ev.flags and DcompAbi.WHEEL_FLAG_PRECISE) != 0
                Win32RuntimeHooks.lastWheelScrollLines = ev.i1
                // Shift turns a vertical wheel into horizontal scrolling, as Windows applications do.
                val swapAxes = modifiers.isShiftPressed && ev.f2 == 0f
                sendMouse(
                    ev,
                    PointerEventType.Scroll,
                    modifiers,
                    scrollDelta = if (swapAxes) Offset(ev.f3, 0f) else Offset(ev.f2, ev.f3),
                )
            }
            DcompAbi.EVENT_CHAR ->
                scene.sendKeyEvent(keyEvent(Key.Unknown, KeyEventType.Unknown, codePoint = ev.i2, modifiers))
            DcompAbi.EVENT_POINTER_TOUCH -> dispatchTouch(ev, modifiers)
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
        return scene.sendKeyEvent(event)
    }

    /** Cancels the gesture in progress. A touch cancel always ends every contact, so none may stay pressed here. */
    fun cancelPointers() {
        activeTouches.clear()
        scene.cancelPointerInput()
    }

    private fun dispatchTouch(ev: NativeEventData, modifiers: PointerKeyboardModifiers) {
        val id = ev.i0
        val phase = ev.i1
        // A finger still down after a cancel keeps moving; Compose would take that for a new press.
        if (phase != TOUCH_DOWN && id !in activeTouches) return
        inputModeManager.requestInputMode(InputMode.Touch)
        activeTouches[id] = ComposeScenePointer(
            id = PointerId(id.toUInt().toLong()),
            position = Offset(ev.f0, ev.f1),
            pressed = phase != TOUCH_UP,
            type = PointerType.Touch,
            pressure = ev.f2,
        )
        // Compose needs every active contact in each event to recognize multi-touch gestures.
        val pointers = activeTouches.values.toList()
        if (phase == TOUCH_UP) activeTouches.remove(id)
        scene.sendPointerEvent(
            eventType = when (phase) {
                TOUCH_DOWN -> PointerEventType.Press
                TOUCH_UP -> PointerEventType.Release
                else -> PointerEventType.Move
            },
            pointers = pointers,
            timeMillis = ev.timestampMs,
            keyboardModifiers = modifiers,
        )
    }

    private fun sendMouse(
        ev: NativeEventData,
        type: PointerEventType,
        modifiers: PointerKeyboardModifiers,
        scrollDelta: Offset = Offset.Zero,
        button: PointerButton? = null,
    ) {
        lastMousePosition = Offset(ev.f0, ev.f1)
        scene.sendPointerEvent(
            eventType = type,
            position = lastMousePosition,
            scrollDelta = scrollDelta,
            timeMillis = ev.timestampMs,
            type = PointerType.Mouse,
            buttons = Win32InputTranslator.toPointerButtons(ev.buttonsMask),
            keyboardModifiers = modifiers,
            button = button,
        )
    }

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
        const val TOUCH_DOWN: Int = 1
        const val TOUCH_UP: Int = 3

        // For events without a native event Compose substitutes modifiers it tracked from earlier key presses. That
        // tracking misses releases while the window is unfocused and takes AltGr for Alt. Compose 1.13.0 reads the
        // event itself only in `isTypedEvent`, which :shims replaces.
        val NATIVE_KEY_EVENT: Any = Any()
    }
}
