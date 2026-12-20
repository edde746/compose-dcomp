package dev.composedcomp.internal

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers

/**
 * Translates Win32 virtual keys, modifier bitmasks, and button bitmasks into Compose types
 * with zero dependency on `java.awt.event.*`.
 */
internal object Win32InputTranslator {

    fun toModifiers(mask: Int): PointerKeyboardModifiers = PointerKeyboardModifiers(
        isCtrlPressed = (mask and DcompAbi.MOD_CTRL) != 0,
        isMetaPressed = (mask and DcompAbi.MOD_META) != 0,
        isAltPressed = (mask and DcompAbi.MOD_ALT) != 0,
        isShiftPressed = (mask and DcompAbi.MOD_SHIFT) != 0,
        isAltGraphPressed = (mask and DcompAbi.MOD_ALT_GRAPH) != 0,
        isCapsLockOn = (mask and DcompAbi.MOD_CAPS_LOCK) != 0,
        isNumLockOn = (mask and DcompAbi.MOD_NUM_LOCK) != 0,
        isScrollLockOn = (mask and DcompAbi.MOD_SCROLL_LOCK) != 0,
    )

    fun toPointerButtons(mask: Int): PointerButtons = PointerButtons(
        isPrimaryPressed = (mask and DcompAbi.BTN_PRIMARY) != 0,
        isSecondaryPressed = (mask and DcompAbi.BTN_SECONDARY) != 0,
        isTertiaryPressed = (mask and DcompAbi.BTN_TERTIARY) != 0,
        isBackPressed = (mask and DcompAbi.BTN_BACK) != 0,
        isForwardPressed = (mask and DcompAbi.BTN_FORWARD) != 0,
    )

    fun toPointerButton(buttonId: Int): PointerButton = when (buttonId) {
        DcompAbi.MOUSE_BUTTON_PRIMARY -> PointerButton.Primary
        DcompAbi.MOUSE_BUTTON_SECONDARY -> PointerButton.Secondary
        DcompAbi.MOUSE_BUTTON_TERTIARY -> PointerButton.Tertiary
        DcompAbi.MOUSE_BUTTON_BACK -> PointerButton.Back
        DcompAbi.MOUSE_BUTTON_FORWARD -> PointerButton.Forward
        else -> PointerButton.Primary
    }

    /**
     * Maps a Win32 `VK_*` code + location (`1=STANDARD, 2=LEFT, 3=RIGHT, 4=NUMPAD`) to a Compose [Key].
     *
     * Unmapped Win32 VK codes explicitly return [Key.Unknown] rather than passing raw Win32 VK values
     * into Compose Desktop's AWT-VK-based `Key(code, loc)` constructor (avoiding collisions such as
     * `VK_F16 (0x7F)` colliding with AWT `VK_DELETE (0x7F)` or `VK_HELP (0x2F)` colliding with `VK_SLASH`).
     */
    fun toComposeKey(vk: Int, location: Int): Key = when (vk) {
        // Letters A..Z (0x41..0x5A) and Digits 0..9 (0x30..0x39) match AWT/Compose Key codes identically
        in 0x30..0x39 -> Key(vk, location)
        in 0x41..0x5A -> Key(vk, location)
        0x08 -> Key.Backspace
        0x09 -> Key.Tab
        0x0D -> if (location == 4) Key.NumPadEnter else Key.Enter
        0x10 -> if (location == 3) Key.ShiftRight else Key.ShiftLeft
        0x11 -> if (location == 3) Key.CtrlRight else Key.CtrlLeft
        0x12 -> if (location == 3) Key.AltRight else Key.AltLeft
        0xA0 -> Key.ShiftLeft
        0xA1 -> Key.ShiftRight
        0xA2 -> Key.CtrlLeft
        0xA3 -> Key.CtrlRight
        0xA4 -> Key.AltLeft
        0xA5 -> Key.AltRight
        0x13 -> Key.Break
        0x14 -> Key.CapsLock
        0x1B -> Key.Escape
        0x20 -> Key.Spacebar
        0x21 -> Key.PageUp
        0x22 -> Key.PageDown
        0x23 -> Key.MoveEnd
        0x24 -> Key.MoveHome
        0x25 -> Key.DirectionLeft
        0x26 -> Key.DirectionUp
        0x27 -> Key.DirectionRight
        0x28 -> Key.DirectionDown
        0x2C -> Key.PrintScreen
        0x2D -> Key.Insert
        0x2E -> Key.Delete
        0x2F -> Key.Help
        0x5B -> Key.MetaLeft
        0x5C -> Key.MetaRight
        0x5D -> Key.Menu
        // Numpad 0..9 & operators
        0x60 -> Key.NumPad0
        0x61 -> Key.NumPad1
        0x62 -> Key.NumPad2
        0x63 -> Key.NumPad3
        0x64 -> Key.NumPad4
        0x65 -> Key.NumPad5
        0x66 -> Key.NumPad6
        0x67 -> Key.NumPad7
        0x68 -> Key.NumPad8
        0x69 -> Key.NumPad9
        0x6A -> Key.NumPadMultiply
        0x6B -> Key.NumPadAdd
        0x6C -> Key.NumPadComma
        0x6D -> Key.NumPadSubtract
        0x6E -> Key.NumPadDot
        0x6F -> Key.NumPadDivide
        // Function keys F1..F24
        0x70 -> Key.F1
        0x71 -> Key.F2
        0x72 -> Key.F3
        0x73 -> Key.F4
        0x74 -> Key.F5
        0x75 -> Key.F6
        0x76 -> Key.F7
        0x77 -> Key.F8
        0x78 -> Key.F9
        0x79 -> Key.F10
        0x7A -> Key.F11
        0x7B -> Key.F12
        // F13..F24: use AWT/JVM VK_F13..VK_F24 codepoints (0xF000..0xF00B) with standard key location (1)
        // matching Compose Desktop's Key(nativeKeyCode, location) encoding so VK_F16 (0x7F) never collides with Key.Delete.
        in 0x7C..0x87 -> Key(0xF000 + (vk - 0x7C), 1)
        0x90 -> Key.NumLock
        0x91 -> Key.ScrollLock
        // Browser & media keys
        0xA6 -> Key.Back
        0xA7 -> Key.Forward
        0xA8 -> Key.Refresh
        0xAD -> Key.VolumeMute
        0xAE -> Key.VolumeDown
        0xAF -> Key.VolumeUp
        0xB0 -> Key.MediaNext
        0xB1 -> Key.MediaPrevious
        0xB2 -> Key.MediaStop
        0xB3 -> Key.MediaPlayPause
        // Extended Linux remote/media keys (non-overlapping synthetic codes)
        0x1001 -> Key.MediaRewind
        0x1002 -> Key.MediaFastForward
        // OEM punctuation
        0xBA -> Key.Semicolon
        0xBB -> Key.Equals
        0xBC -> Key.Comma
        0xBD -> Key.Minus
        0xBE -> Key.Period
        0xBF -> Key.Slash
        0xC0 -> Key.Grave
        0xDB -> Key.LeftBracket
        0xDC -> Key.Backslash
        0xDD -> Key.RightBracket
        0xDE -> Key.Apostrophe
        0xE2 -> Key.Backslash // VK_OEM_102 (ISO <> key)
        else -> Key.Unknown
    }
}
