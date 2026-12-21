package dev.composedcomp.internal

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.areAnyPressed
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.scene.ComposeScenePointer

/**
 * The window's pointers as Compose's multi-pointer model expects them: every event carries every
 * pointer that is currently down, unchanged except the one that changed. Compose (its
 * `SyntheticEventSender`) reads a pressed pointer missing from an event as released, so a mouse
 * event carries the active touch contacts, and a touch event carries the mouse while one of its
 * buttons is held. Same for both platforms.
 *
 * The mouse is [PointerId] 0, as in CMP's single-pointer `sendPointerEvent` (a mouse-only event is
 * identical to it); a native touch contact id `n` is `n + 1`, so Wayland's touch id 0 never
 * collides with the mouse.
 */
internal class ScenePointers {
    private val touches = LinkedHashMap<Int, ComposeScenePointer>()
    private var mouse: ComposeScenePointer? = null
    private var mouseButtons = PointerButtons()

    fun sendMouse(
        scene: ComposeScene,
        eventType: PointerEventType,
        position: Offset,
        buttons: PointerButtons,
        keyboardModifiers: PointerKeyboardModifiers,
        timeMillis: Long,
        scrollDelta: Offset = Offset.Zero,
        button: PointerButton? = null,
    ) {
        val pointer = ComposeScenePointer(MousePointerId, position, buttons.areAnyPressed, PointerType.Mouse)
        mouse = pointer
        mouseButtons = buttons
        val pointers = if (touches.isEmpty()) listOf(pointer) else listOf(pointer) + touches.values
        scene.sendPointerEvent(
            eventType = eventType,
            pointers = pointers,
            buttons = buttons,
            keyboardModifiers = keyboardModifiers,
            scrollDelta = scrollDelta,
            timeMillis = timeMillis,
            button = button,
        )
    }

    /** [phase] is the native one: 1 down, 2 move, 3 up, 4 cancel. */
    fun sendTouch(
        scene: ComposeScene,
        rawId: Int,
        phase: Int,
        position: Offset,
        pressure: Float,
        keyboardModifiers: PointerKeyboardModifiers,
        timeMillis: Long,
    ) {
        if (phase == 4) {
            touches.remove(rawId)
            scene.cancelPointerInput()
            return
        }
        touches[rawId] = ComposeScenePointer(
            id = PointerId(rawId.toUInt().toLong() + 1),
            position = position,
            pressed = phase != 3,
            type = PointerType.Touch,
            pressure = pressure,
        )
        val heldMouse = mouse?.takeIf { it.pressed }
        scene.sendPointerEvent(
            eventType = when (phase) {
                1 -> PointerEventType.Press
                3 -> PointerEventType.Release
                else -> PointerEventType.Move
            },
            pointers = if (heldMouse == null) touches.values.toList() else listOf(heldMouse) + touches.values,
            buttons = if (heldMouse == null) PointerButtons() else mouseButtons,
            keyboardModifiers = keyboardModifiers,
            timeMillis = timeMillis,
        )
        if (phase == 3) {
            touches.remove(rawId)
        }
    }

    /** Forgets one touch contact ([rawId]) or all of them (null); the caller cancels the scene's input. */
    fun forgetTouches(rawId: Int? = null) {
        if (rawId == null) touches.clear() else touches.remove(rawId)
    }

    private companion object {
        val MousePointerId = PointerId(0)
    }
}
