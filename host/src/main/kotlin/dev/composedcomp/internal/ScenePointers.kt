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
 * The window's pointer input, one source at a time, the same for both platforms. Compose reads a
 * pressed pointer missing from an event as released, so a mouse event while a finger is down would
 * end the touch as a tap. Instead of mixing sources in one event, the source that went down first
 * owns the scene until it is fully up:
 * - while any touch contact is down, mouse events (move, enter/exit, buttons, wheel) are dropped;
 *   a mouse button pressed meanwhile keeps the mouse dropped until all its buttons are up, so the
 *   scene never sees a press it didn't get;
 * - while a mouse button is held, new touch contacts are dropped, with their moves and ups.
 * Every scene event therefore carries one source only: the mouse through CMP's single-pointer
 * `sendPointerEvent`, exactly as before, and the touch contacts together.
 *
 * Native touch id `n` is [PointerId] `n + 1`: the mouse is id 0, and Wayland numbers contacts from
 * 0, so a finger never takes over the hovering mouse's pointer id.
 */
internal class ScenePointers {
    private val touches = LinkedHashMap<Int, ComposeScenePointer>()
    private var mouseHeld = false
    private var mouseBlocked = false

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
        val anyPressed = buttons.areAnyPressed
        if (touches.isNotEmpty()) {
            if (anyPressed) mouseBlocked = true
            return
        }
        if (mouseBlocked) {
            if (anyPressed) return
            mouseBlocked = false
        }
        mouseHeld = anyPressed
        scene.sendPointerEvent(
            eventType = eventType,
            position = position,
            scrollDelta = scrollDelta,
            timeMillis = timeMillis,
            type = PointerType.Mouse,
            buttons = buttons,
            keyboardModifiers = keyboardModifiers,
            button = button,
        )
    }

    /** [phase] is the native one: 1 down, 2 move, 3 up, 4 cancel (which cancels everything, as [cancel]). */
    fun sendTouch(
        scene: ComposeScene,
        rawId: Int,
        phase: Int,
        position: Offset,
        pressure: Float,
        keyboardModifiers: PointerKeyboardModifiers,
        timeMillis: Long,
    ) {
        when (phase) {
            4 -> return cancel(scene)
            1 -> if (mouseHeld) return
            // A contact the scene never got down (dropped, or forgotten by a cancel) stays dropped.
            else -> if (rawId !in touches) return
        }
        touches[rawId] = ComposeScenePointer(
            id = PointerId(rawId.toUInt().toLong() + 1),
            position = position,
            pressed = phase != 3,
            type = PointerType.Touch,
            pressure = pressure,
        )
        scene.sendPointerEvent(
            eventType = when (phase) {
                1 -> PointerEventType.Press
                3 -> PointerEventType.Release
                else -> PointerEventType.Move
            },
            pointers = touches.values.toList(),
            keyboardModifiers = keyboardModifiers,
            timeMillis = timeMillis,
        )
        if (phase == 3) touches.remove(rawId)
    }

    /**
     * Cancels the scene's pointer input (focus or capture loss, a touch cancel) and forgets every
     * pointer with it: the contacts and the held mouse. A held mouse button stays dropped until it is up.
     */
    fun cancel(scene: ComposeScene) {
        touches.clear()
        if (mouseHeld) mouseBlocked = true
        mouseHeld = false
        scene.cancelPointerInput()
    }
}
