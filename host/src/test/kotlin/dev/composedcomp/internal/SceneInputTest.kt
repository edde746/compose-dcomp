package dev.composedcomp.internal

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.scene.ComposeScenePointer
import androidx.compose.ui.unit.Density
import androidx.navigationevent.NavigationEventHandler
import androidx.navigationevent.NavigationEventInfo
import dev.composedcomp.shims.Win32RuntimeHooks
import java.lang.reflect.Proxy
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SceneInputTest {
    private val keyEvents = mutableListOf<KeyEvent>()
    private val touchEvents = mutableListOf<List<ComposeScenePointer>>()
    private val scrollDeltas = mutableListOf<Offset>()
    private val gestures = mutableListOf<Pair<Boolean, Int>>()
    private var sceneConsumesKeys = true
    private var composing = false
    private var mouseEvents = 0
    private var cancels = 0

    // A real scene needs Skiko's native library. Compose mangles the names of methods with value class parameters.
    private val scene = Proxy.newProxyInstance(
        ComposeScene::class.java.classLoader,
        arrayOf(ComposeScene::class.java),
    ) { _, method, args ->
        when (method.name.substringBefore('-')) {
            "sendKeyEvent" -> {
                keyEvents.add(KeyEvent(args[0]))
                sceneConsumesKeys
            }
            "sendPointerEvent" -> {
                if (args[1] is List<*>) {
                    @Suppress("UNCHECKED_CAST")
                    touchEvents.add(args[1] as List<ComposeScenePointer>)
                } else {
                    mouseEvents++
                    scrollDeltas.add(unpackOffset(args[2] as Long))
                }
                0
            }
            "getDensity" -> Density(2f)
            "cancelPointerInput" -> {
                cancels++
                null
            }
            else -> error("Unexpected call to ${method.name}")
        }
    } as ComposeScene

    private val windowInfo = HostWindowInfo()
    private val architecture = WindowArchitectureComponents()
    private val input = SceneInput(
        scene,
        windowInfo,
        object : InputModeManager {
            override var inputMode: InputMode = InputMode.Keyboard
            override fun requestInputMode(inputMode: InputMode): Boolean {
                this.inputMode = inputMode
                return true
            }
        },
        backInput = architecture.backInput,
        cancelPreedit = { composing.also { composing = false } },
        onGestureAccepted = { isTouch, id -> gestures += isTouch to id },
    )

    /** Wheel events leave their unit in hooks that other tests' lists read. */
    @AfterTest
    fun resetHooks() {
        Win32RuntimeHooks.lastWheelScrollLines = 3
        Win32RuntimeHooks.lastWheelIsPrecise = false
        Win32RuntimeHooks.lastWheelNotchPx = 1f
    }

    private fun unpackOffset(packed: Long) =
        Offset(Float.fromBits((packed shr 32).toInt()), Float.fromBits(packed.toInt()))

    private fun touch(id: Int, phase: Int) =
        input.dispatch(NativeEventData(DcompAbi.EVENT_POINTER_TOUCH, i0 = id, i1 = phase, f0 = 10f * id, f2 = 1f))

    @Test
    fun `key events carry a native event so Compose trusts their modifiers`() {
        // Alt+Tab away: the Alt release never arrives. The next key has no modifiers and must not become Alt+A.
        input.dispatchKey(NativeEventData(DcompAbi.EVENT_KEY, modifiers = DcompAbi.MOD_ALT, i0 = 0xA4, i2 = 2, i3 = 1))
        input.dispatchKey(NativeEventData(DcompAbi.EVENT_KEY, i0 = 0x41, i2 = 1, i3 = 1, reserved = 'a'.code.toLong()))
        input.dispatch(NativeEventData(DcompAbi.EVENT_CHAR, i2 = 'a'.code))

        assertTrue(keyEvents[0].isAltPressed)
        for (event in keyEvents.drop(1)) {
            assertFalse(event.isAltPressed)
            assertEquals('a'.code, event.utf16CodePoint)
            assertNotNull(event.nativeKeyEvent.javaClass.getMethod("getNativeEvent").invoke(event.nativeKeyEvent))
        }
        assertEquals(Key.A, keyEvents[1].key)
    }

    @Test
    fun `touch events list every contact and a released one only once`() {
        touch(id = 1, phase = 1)
        touch(id = 2, phase = 1)
        touch(id = 1, phase = 3)
        touch(id = 2, phase = 2)

        assertEquals(
            listOf(
                listOf(2L to true),
                listOf(2L to true, 3L to true),
                listOf(2L to false, 3L to true),
                listOf(3L to true),
            ),
            touchEvents.map { event -> event.map { it.id.value to it.pressed } },
        )
    }

    @Test
    fun `a touch cancel ends every contact`() {
        touch(id = 1, phase = 1)
        touch(id = 2, phase = 1)
        input.dispatch(NativeEventData(DcompAbi.EVENT_POINTER_CANCEL))
        touch(id = 3, phase = 1)

        assertEquals(1, cancels)
        assertEquals(listOf(4L), touchEvents.last().map { it.id.value })
    }

    @Test
    fun `a finger still down after a cancel neither presses again nor blocks the mouse`() {
        touch(id = 1, phase = 1)
        input.cancelPointers()
        touch(id = 1, phase = 2)
        input.dispatch(NativeEventData(DcompAbi.EVENT_MOUSE_BUTTON, i1 = 1))
        touch(id = 1, phase = 3)

        assertEquals(1, touchEvents.size)
        assertEquals(1, mouseEvents)
    }

    @Test
    fun `mouse input waits until the last contact is released`() {
        val mouse = listOf(
            NativeEventData(DcompAbi.EVENT_MOUSE_MOVE),
            NativeEventData(DcompAbi.EVENT_MOUSE_BUTTON, i1 = 1),
            NativeEventData(DcompAbi.EVENT_MOUSE_BUTTON),
            NativeEventData(DcompAbi.EVENT_MOUSE_WHEEL, f3 = 1f),
            NativeEventData(DcompAbi.EVENT_MOUSE_LEAVE),
        )
        touch(id = 1, phase = 1)
        touch(id = 2, phase = 1)
        touch(id = 1, phase = 3)
        mouse.forEach(input::dispatch)
        assertEquals(0, mouseEvents)

        touch(id = 2, phase = 3)
        mouse.forEach(input::dispatch)
        // The first move also enters the window.
        assertEquals(mouse.size + 1, mouseEvents)
    }

    @Test
    fun `only presses the scene got are reported as window gestures`() {
        fun button(id: Int, down: Boolean) = input.dispatch(
            NativeEventData(
                DcompAbi.EVENT_MOUSE_BUTTON,
                buttonsMask = if (down) DcompAbi.BTN_PRIMARY else 0,
                i0 = id,
                i1 = if (down) 1 else 0,
            )
        )
        touch(id = 7, phase = 1)
        button(DcompAbi.MOUSE_BUTTON_PRIMARY, down = true)
        button(DcompAbi.MOUSE_BUTTON_PRIMARY, down = false)
        touch(id = 7, phase = 2)
        touch(id = 7, phase = 3)
        assertEquals(listOf(true to 7), gestures, "the click during the touch is dropped")

        button(DcompAbi.MOUSE_BUTTON_PRIMARY, down = true)
        touch(id = 8, phase = 1)
        button(DcompAbi.MOUSE_BUTTON_PRIMARY, down = false)
        assertEquals(listOf(true to 7, false to DcompAbi.MOUSE_BUTTON_PRIMARY), gestures, "the touch is dropped")
    }

    @Test
    fun `Escape is spent on a preedit, else goes to the scene, and only then to back navigation`() {
        var backs = 0
        architecture.owner.navigationEventDispatcher.addHandler(
            object : NavigationEventHandler<NavigationEventInfo>(NavigationEventInfo.None, isBackEnabled = true) {
                override fun onBackCompleted() {
                    backs++
                }
            }
        )
        fun escape() = input.dispatchKey(NativeEventData(DcompAbi.EVENT_KEY, i0 = 0x1B, i2 = 1, i3 = 1))

        composing = true
        assertTrue(escape())
        assertEquals(0 to 0, keyEvents.size to backs)
        assertTrue(escape())
        assertEquals(1 to 0, keyEvents.size to backs)
        sceneConsumesKeys = false
        assertTrue(escape())
        assertEquals(2 to 1, keyEvents.size to backs)
    }

    @Test
    fun `wheel and touchpad events arrive in notches and shift scrolls horizontally`() {
        fun wheel(modifiers: Int, flags: Int, lines: Int, delta: Float) = input.dispatch(
            NativeEventData(DcompAbi.EVENT_MOUSE_WHEEL, modifiers, i1 = lines, flags = flags, f3 = delta)
        )

        wheel(modifiers = 0, flags = 0, lines = 5, delta = 2f)
        assertEquals(Offset(0f, 2f), scrollDeltas.last())
        assertEquals(5, Win32RuntimeHooks.lastWheelScrollLines)
        assertFalse(Win32RuntimeHooks.lastWheelIsPrecise)

        // 15 physical pixels at scale 2 are 7.5 logical ones, half of a notch.
        wheel(modifiers = DcompAbi.MOD_SHIFT, flags = DcompAbi.WHEEL_FLAG_PRECISE, lines = 5, delta = 15f)
        assertEquals(Offset(0.5f, 0f), scrollDeltas.last())
        assertTrue(Win32RuntimeHooks.lastWheelIsPrecise)
        assertEquals(30f, Win32RuntimeHooks.lastWheelNotchPx)
    }

    @Test
    fun `window modifiers follow pointer events`() {
        input.dispatch(NativeEventData(DcompAbi.EVENT_MOUSE_MOVE, modifiers = DcompAbi.MOD_CTRL))
        assertTrue(windowInfo.keyboardModifiers.isCtrlPressed)
        input.dispatch(NativeEventData(DcompAbi.EVENT_MOUSE_MOVE))
        assertFalse(windowInfo.keyboardModifiers.isCtrlPressed)
    }
}
