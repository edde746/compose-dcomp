package dev.composedcomp.harness

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import dev.composedcomp.UnsafeNativeHandleApi
import kotlin.math.abs

internal val imeSuite = listOf(
    HarnessTest("IMM32 follows the focused text field", body = ::imm32Lifecycle),
    HarnessTest("composition through the compositor's input method") {
        if (isWindows) skip("Wayland only")
        skip("needs an input method (fcitx5/ibus) in the session; verify by hand")
    },
)

@OptIn(UnsafeNativeHandleApi::class)
private fun imm32Lifecycle() {
    windowsOnly()
    val plain = FocusTarget()
    val secure = FocusTarget()
    val text = FocusTarget()
    val textArea = Target()
    val field = TextFieldState()
    val password = TextFieldState("secret")
    harnessWindow(content = {
        Column(Modifier.fillMaxSize().background(Color.White).padding(start = 40.dp, top = 180.dp)) {
            Box(plain.modifier.focusable().fillMaxWidth().height(20.dp))
            BasicSecureTextField(state = password, modifier = secure.modifier.fillMaxWidth())
            BasicTextField(state = field, modifier = text.modifier.then(textArea.modifier).fillMaxWidth())
        }
    }) {
        awaitShown()
        val hwnd = nativeSurfaceHandle
        plain.focus()
        staysTrue("no IME without a text field") { !Win32.hasImeContext(hwnd) }
        secure.focus()
        staysTrue("no IME in a password field") { !Win32.hasImeContext(hwnd) }

        text.focus()
        eventually("the IME in a text field") { Win32.hasImeContext(hwnd) }
        eventually("the composition window at the text field") {
            val pos = Win32.imeCompositionPos(hwnd)
            pos != null && pos.first >= (40 * windowState.dpiScale).toInt() && abs(pos.second - textArea.y) <= 60
        }

        // Committed text outside a composition, including a surrogate pair, arrives as posted WM_CHARs.
        val committed = "漢\uD840\uDC00"
        committed.forEach { Win32.sendMessage(hwnd, Win32.WM_IME_CHAR, it.code.toLong(), 1L) }
        eventually("committed IME text") { field.text.toString() == committed }

        // An IME may end a composition that never started; that must not touch the selection.
        field.edit { selection = TextRange(0, 1) }
        Win32.sendMessage(hwnd, Win32.WM_IME_COMPOSITION, 0L, 0L)
        Win32.sendMessage(hwnd, Win32.WM_IME_ENDCOMPOSITION, 0L, 0L)
        staysTrue("text and selection") { field.text.toString() == committed && field.selection == TextRange(0, 1) }

        plain.focus()
        eventually("the IME to detach with the field's focus") { !Win32.hasImeContext(hwnd) }
    }
}
