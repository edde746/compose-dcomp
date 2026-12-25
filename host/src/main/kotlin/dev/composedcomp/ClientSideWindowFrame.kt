package dev.composedcomp

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Window resize border/corner edges for interactive OS/compositor resizing (`startWindowResize`).
 */
public enum class WindowResizeEdge {
    Top,
    Bottom,
    Left,
    Right,
    TopLeft,
    TopRight,
    BottomLeft,
    BottomRight,
}

/**
 * Zero-AWT client-side window frame providing a native-feeling title bar (drag-to-move,
 * double-click maximize/restore, right-click compositor window menu, minimize/maximize/close
 * buttons) and 8-direction interactive resize borders.
 *
 * Used automatically when [DirectCompositionConfig.decorated] and
 * [DirectCompositionConfig.autoClientSideDecorations] are `true` on compositors without
 * server-side decorations (such as GNOME/Mutter on Wayland), and also usable directly by
 * applications that want custom window chrome.
 */
@Composable
public fun ClientSideWindowFrame(
    scope: DirectCompositionWindowScope,
    resizable: Boolean,
    onCloseRequest: () -> Unit,
    modifier: Modifier = Modifier,
    showChrome: Boolean = true,
    content: @Composable () -> Unit,
) {
    val windowState = scope.windowState
    val mode = windowState.confirmedPlacementMode
    val drawChrome = showChrome && mode != WindowPlacementMode.Fullscreen
    val isNormal = (mode == WindowPlacementMode.Normal)
    val isMaximized = (mode == WindowPlacementMode.Maximized)

    val useDark = windowState.darkTitleBar
    val barBg = if (useDark) Color(0xFF1E222B) else Color(0xFFF2F3F5)
    val barFg = if (useDark) Color(0xFFE6EAF0) else Color(0xFF1F2329)
    val barMuted = if (useDark) Color(0xFF9EA6B2) else Color(0xFF5A6270)
    val borderCol = if (useDark) Color(0xFF343B48) else Color(0xFFD0D5DD)
    val hoverBg = if (useDark) Color(0x28FFFFFF) else Color(0x18000000)

    // Keep one stable composition slot for `content()` regardless of chrome/fullscreen toggles so
    // remembered state, effects, and native video surfaces are never disposed on transitions.
    Box(
        modifier = modifier
            .fillMaxSize()
            .then(if (drawChrome && isNormal) Modifier.border(1.dp, borderCol) else Modifier)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            if (drawChrome) {
                CsdTitleBar(
                    scope = scope,
                    resizable = resizable,
                    isMaximized = isMaximized,
                    barBg = barBg,
                    titleColor = if (windowState.isFocused) barFg else barMuted,
                    iconColor = if (windowState.isFocused) barFg else barMuted,
                    hoverBg = hoverBg,
                    dividerColor = borderCol,
                    onCloseRequest = onCloseRequest,
                )
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                content()
            }
        }

        // 8-direction invisible resize hit zones around the perimeter when chrome is shown, resizable & unmaximized
        if (drawChrome && resizable && isNormal) {
            val edgeThickness = 6.dp
            val cornerSize = 10.dp

            // Edges
            ResizeZone(
                edge = WindowResizeEdge.Top,
                cursor = Win32PointerIcons.ResizeVertical,
                scope = scope,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .padding(horizontal = cornerSize)
                    .height(edgeThickness),
            )
            ResizeZone(
                edge = WindowResizeEdge.Bottom,
                cursor = Win32PointerIcons.ResizeVertical,
                scope = scope,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(horizontal = cornerSize)
                    .height(edgeThickness),
            )
            ResizeZone(
                edge = WindowResizeEdge.Left,
                cursor = Win32PointerIcons.ResizeHorizontal,
                scope = scope,
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .fillMaxHeight()
                    .padding(vertical = cornerSize)
                    .width(edgeThickness),
            )
            ResizeZone(
                edge = WindowResizeEdge.Right,
                cursor = Win32PointerIcons.ResizeHorizontal,
                scope = scope,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight()
                    .padding(vertical = cornerSize)
                    .width(edgeThickness),
            )

            // Corners
            ResizeZone(
                edge = WindowResizeEdge.TopLeft,
                cursor = Win32PointerIcons.ResizeNwSe,
                scope = scope,
                modifier = Modifier.align(Alignment.TopStart).size(cornerSize),
            )
            ResizeZone(
                edge = WindowResizeEdge.TopRight,
                cursor = Win32PointerIcons.ResizeNeSw,
                scope = scope,
                modifier = Modifier.align(Alignment.TopEnd).size(cornerSize),
            )
            ResizeZone(
                edge = WindowResizeEdge.BottomLeft,
                cursor = Win32PointerIcons.ResizeNeSw,
                scope = scope,
                modifier = Modifier.align(Alignment.BottomStart).size(cornerSize),
            )
            ResizeZone(
                edge = WindowResizeEdge.BottomRight,
                cursor = Win32PointerIcons.ResizeNwSe,
                scope = scope,
                modifier = Modifier.align(Alignment.BottomEnd).size(cornerSize),
            )
        }
    }
}

@Composable
private fun ResizeZone(
    edge: WindowResizeEdge,
    cursor: PointerIcon,
    scope: DirectCompositionWindowScope,
    modifier: Modifier,
) {
    Box(
        modifier = modifier
            .pointerHoverIcon(cursor)
            .pointerInput(edge, scope) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        val firstChange = event.changes.firstOrNull()
                        if (event.type == PointerEventType.Press && firstChange != null &&
                            (firstChange.type == PointerType.Touch || event.button == PointerButton.Primary)
                        ) {
                            scope.startWindowResize(edge)
                        }
                    }
                }
            }
    )
}

@Composable
private fun CsdTitleBar(
    scope: DirectCompositionWindowScope,
    resizable: Boolean,
    isMaximized: Boolean,
    barBg: Color,
    titleColor: Color,
    iconColor: Color,
    hoverBg: Color,
    dividerColor: Color,
    onCloseRequest: () -> Unit,
) {
    val windowState = scope.windowState
    var barOriginPx by remember { mutableStateOf(Offset.Zero) }
    var lastPrimaryPressUptimeMs by remember { mutableStateOf(-1L) }
    var lastPrimaryPressPos by remember { mutableStateOf(Offset.Zero) }

    Column(modifier = Modifier.fillMaxWidth().background(barBg)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(36.dp)
                .onGloballyPositioned { barOriginPx = it.positionInWindow() },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Draggable title region: supports mouse & touch drag-move, double-click maximize/restore, right-click window menu
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .pointerInput(scope, resizable) {
                        awaitPointerEventScope {
                            var primaryDown = false
                            var pressPos = Offset.Zero
                            var moveInitiated = false
                            while (true) {
                                val event = awaitPointerEvent()
                                val firstChange = event.changes.firstOrNull()
                                val pos = firstChange?.position ?: Offset.Zero
                                val isTouch = firstChange?.type == PointerType.Touch
                                val eventTimeMs = firstChange?.uptimeMillis ?: 0L
                                when (event.type) {
                                    PointerEventType.Press -> {
                                        if (!isTouch && event.button == PointerButton.Secondary) {
                                            val wx = (barOriginPx.x + pos.x).roundToInt()
                                            val wy = (barOriginPx.y + pos.y).roundToInt()
                                            scope.showWindowMenu(wx, wy)
                                            primaryDown = false
                                            moveInitiated = false
                                        } else if (isTouch || event.button == PointerButton.Primary) {
                                            val dblTimeout = windowState.doubleClickTimeoutMillis
                                            val dblSize = windowState.doubleClickSizePx
                                            val dx = abs(pos.x - lastPrimaryPressPos.x)
                                            val dy = abs(pos.y - lastPrimaryPressPos.y)
                                            val dt = eventTimeMs - lastPrimaryPressUptimeMs
                                            val withinDoubleClick = lastPrimaryPressUptimeMs >= 0L &&
                                                dt in 0L..dblTimeout &&
                                                dx <= dblSize.width.toFloat() &&
                                                dy <= dblSize.height.toFloat()
                                            if (resizable && withinDoubleClick) {
                                                lastPrimaryPressUptimeMs = -1L
                                                primaryDown = false
                                                moveInitiated = false
                                                windowState.placementMode = if (windowState.placementMode == WindowPlacementMode.Maximized) {
                                                    WindowPlacementMode.Normal
                                                } else {
                                                    WindowPlacementMode.Maximized
                                                }
                                            } else {
                                                lastPrimaryPressUptimeMs = eventTimeMs
                                                lastPrimaryPressPos = pos
                                                primaryDown = true
                                                pressPos = pos
                                                moveInitiated = false
                                            }
                                        }
                                    }
                                    PointerEventType.Move -> {
                                        if (primaryDown && !moveInitiated) {
                                            val dx = (pos.x - pressPos.x).toDouble()
                                            val dy = (pos.y - pressPos.y).toDouble()
                                            if (hypot(dx, dy) >= 3.0) {
                                                moveInitiated = true
                                                primaryDown = false
                                                scope.startWindowMove()
                                            }
                                        }
                                    }
                                    PointerEventType.Release, PointerEventType.Exit -> {
                                        primaryDown = false
                                        moveInitiated = false
                                    }
                                }
                            }
                        }
                    }
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                BasicText(
                    text = windowState.title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(
                        color = titleColor,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                )
            }

            // Window control buttons (Minimize / Maximize-Restore / Close)
            Row(
                modifier = Modifier.fillMaxHeight(),
                horizontalArrangement = Arrangement.Start,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TitleBarControlButton(
                    hoverColor = hoverBg,
                    onClick = { windowState.placementMode = WindowPlacementMode.Minimized },
                ) {
                    Canvas(Modifier.size(10.dp)) {
                        drawLine(
                            color = iconColor,
                            start = Offset(0f, size.height * 0.55f),
                            end = Offset(size.width, size.height * 0.55f),
                            strokeWidth = 1.4f * density,
                            cap = StrokeCap.Round,
                        )
                    }
                }
                if (resizable) {
                    TitleBarControlButton(
                        hoverColor = hoverBg,
                        onClick = {
                            windowState.placementMode = if (isMaximized) {
                                WindowPlacementMode.Normal
                            } else {
                                WindowPlacementMode.Maximized
                            }
                        },
                    ) {
                        Canvas(Modifier.size(10.dp)) {
                            val stroke = Stroke(width = 1.3f * density)
                            if (isMaximized) {
                                val off = 2f * density
                                val boxW = size.width - off
                                val boxH = size.height - off
                                drawRect(color = iconColor, topLeft = Offset(0f, off), size = Size(boxW, boxH), style = stroke)
                                drawLine(color = iconColor, start = Offset(off, 0f), end = Offset(size.width, 0f), strokeWidth = 1.3f * density)
                                drawLine(color = iconColor, start = Offset(size.width, 0f), end = Offset(size.width, boxH), strokeWidth = 1.3f * density)
                            } else {
                                drawRect(color = iconColor, topLeft = Offset(0.5f, 0.5f), size = Size(size.width - 1f, size.height - 1f), style = stroke)
                            }
                        }
                    }
                }
                TitleBarControlButton(
                    hoverColor = Color(0xFFE53935),
                    onClick = onCloseRequest,
                ) { isHovered ->
                    val fg = if (isHovered) Color.White else iconColor
                    Canvas(Modifier.size(10.dp)) {
                        val sw = 1.4f * density
                        drawLine(color = fg, start = Offset(0f, 0f), end = Offset(size.width, size.height), strokeWidth = sw, cap = StrokeCap.Round)
                        drawLine(color = fg, start = Offset(size.width, 0f), end = Offset(0f, size.height), strokeWidth = sw, cap = StrokeCap.Round)
                    }
                }
            }
        }
        Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(dividerColor))
    }
}

@Composable
private fun TitleBarControlButton(
    hoverColor: Color,
    onClick: () -> Unit,
    icon: @Composable (isHovered: Boolean) -> Unit,
) {
    var hovered by remember { mutableStateOf(false) }
    Box(
        modifier = Modifier
            .width(44.dp)
            .fillMaxHeight()
            .background(if (hovered) hoverColor else Color.Transparent)
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val ev = awaitPointerEvent()
                        when (ev.type) {
                            PointerEventType.Enter -> hovered = true
                            PointerEventType.Exit -> hovered = false
                        }
                    }
                }
            }
            // As on native title bars: a click must not take keyboard focus out of the application.
            .focusProperties { canFocus = false }
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        icon(hovered)
    }
}
