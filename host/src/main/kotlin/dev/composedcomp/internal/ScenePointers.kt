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
 *   mouse buttons that go down meanwhile stay dropped through their releases (during or after the
 *   touch), so the scene never sees a press or release it didn't get, and the next press after all
 *   buttons are up reaches the scene;
 * - while a mouse button is held, new touch contacts are dropped, with their moves and ups.
 * Every scene event therefore carries one source only: the mouse through CMP's single-pointer
 * `sendPointerEvent`, the touch contacts together.
 *
 * Hover follows the real mouse across a touch: the first contact ends the mouse's hover (Exit) before
 * it goes down, and when the last contact is up the mouse's hover is restored where it really is now
 * (Enter), unless it left the window or a dropped button is still down (then its next event does).
 *
 * Native touch id `n` is [PointerId] `n + 1`: the mouse is id 0, and Wayland numbers contacts from
 * 0, so a finger never takes over the hovering mouse's pointer id.
 */
internal class ScenePointers {
    private val touches = LinkedHashMap<Int, ComposeScenePointer>()
    /** The scene has the mouse pressed, with [mouseButtons]. */
    private var mouseHeld = false
    private var mouseButtons = PointerButtons()
    /** The mouse has buttons down that the scene never got. */
    private var mouseBlocked = false
    /** Where the real mouse is: inside the window, at [mousePosition]. */
    private var mouseInside = false
    private var mousePosition = Offset.Zero
    /** The scene's last mouse event left it hovering (anything but Exit, with no touch since). */
    private var sceneHovering = false
    /** The latest input's time and modifiers, for what a cancel sends. */
    private var lastTimeMillis = 0L
    private var lastModifiers = PointerKeyboardModifiers()

    /** Returns whether the scene got the event (for a press: whether it owns the gesture). */
    fun sendMouse(
        scene: ComposeScene,
        eventType: PointerEventType,
        position: Offset,
        buttons: PointerButtons,
        keyboardModifiers: PointerKeyboardModifiers,
        timeMillis: Long,
        scrollDelta: Offset = Offset.Zero,
        button: PointerButton? = null,
    ): Boolean {
        lastTimeMillis = timeMillis
        lastModifiers = keyboardModifiers
        val isExit = eventType == PointerEventType.Exit
        mouseInside = !isExit
        if (!isExit) mousePosition = position
        // An Exit carries no button state (the host doesn't track it there): it never releases a dropped button.
        val anyPressed = buttons.areAnyPressed
        if (touches.isNotEmpty()) {
            if (!isExit) mouseBlocked = anyPressed
            return false
        }
        if (mouseBlocked) {
            if (isExit) {
                if (sceneHovering) send(scene, PointerEventType.Exit, position, keyboardModifiers, timeMillis)
                return false
            }
            if (anyPressed) return false
            mouseBlocked = false
            if (eventType == PointerEventType.Release) {
                // The release of a press the scene never got: only bring its hover up to date.
                restoreHover(scene, keyboardModifiers, timeMillis)
                return false
            }
        }
        // A drag that leaves the window keeps its buttons until their real release: an Exit with an empty
        // mask would make Compose release the drag (and a re-entry with the button down press anew).
        val sentButtons = if (isExit && mouseHeld) mouseButtons else buttons
        if (!isExit) {
            mouseHeld = anyPressed
            mouseButtons = buttons
        }
        sceneHovering = !isExit
        scene.sendPointerEvent(
            eventType = eventType,
            position = position,
            scrollDelta = scrollDelta,
            timeMillis = timeMillis,
            type = PointerType.Mouse,
            buttons = sentButtons,
            keyboardModifiers = keyboardModifiers,
            button = button,
        )
        return true
    }

    /**
     * [phase] is the native one: 1 down, 2 move, 3 up, 4 cancel (which cancels everything, as [cancel]).
     * Returns whether the scene got the event (for a down: whether it owns the gesture).
     */
    fun sendTouch(
        scene: ComposeScene,
        rawId: Int,
        phase: Int,
        position: Offset,
        pressure: Float,
        keyboardModifiers: PointerKeyboardModifiers,
        timeMillis: Long,
    ): Boolean {
        lastTimeMillis = timeMillis
        lastModifiers = keyboardModifiers
        when (phase) {
            4 -> {
                cancel(scene)
                return false
            }
            1 -> {
                if (mouseHeld) return false
                if (touches.isEmpty() && sceneHovering) {
                    send(scene, PointerEventType.Exit, mousePosition, keyboardModifiers, timeMillis)
                }
            }
            // A contact the scene never got down (dropped, or forgotten by a cancel) stays dropped.
            else -> if (rawId !in touches) return false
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
        if (phase == 3) {
            touches.remove(rawId)
            if (touches.isEmpty()) restoreHover(scene, keyboardModifiers, timeMillis)
        }
        return true
    }

    /**
     * Cancels the scene's pointer input (focus or capture loss, a touch cancel, a window move or
     * resize) and forgets every pointer with it: the contacts and the held mouse, whose buttons stay
     * dropped until they are up. A cancelled touch hands hover back to the mouse.
     */
    fun cancel(scene: ComposeScene) {
        val touchEnded = touches.isNotEmpty()
        touches.clear()
        if (mouseHeld) mouseBlocked = true
        mouseHeld = false
        mouseButtons = PointerButtons()
        scene.cancelPointerInput()
        if (touchEnded) restoreHover(scene, lastModifiers, lastTimeMillis)
    }

    private fun restoreHover(scene: ComposeScene, keyboardModifiers: PointerKeyboardModifiers, timeMillis: Long) {
        if (!mouseInside || mouseBlocked) return
        send(scene, PointerEventType.Enter, mousePosition, keyboardModifiers, timeMillis)
    }

    private fun send(
        scene: ComposeScene,
        eventType: PointerEventType,
        position: Offset,
        keyboardModifiers: PointerKeyboardModifiers,
        timeMillis: Long,
    ) {
        sceneHovering = eventType != PointerEventType.Exit
        scene.sendPointerEvent(
            eventType = eventType,
            position = position,
            timeMillis = timeMillis,
            type = PointerType.Mouse,
            buttons = PointerButtons(),
            keyboardModifiers = keyboardModifiers,
        )
    }
}
