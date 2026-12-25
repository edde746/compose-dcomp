package dev.composedcomp.internal

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.LocalSystemTheme
import androidx.compose.ui.SystemTheme
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.platform.FrameRecomposer
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.composedcomp.ActivationRequest
import dev.composedcomp.ClientSideWindowFrame
import dev.composedcomp.CompositionPlane
import dev.composedcomp.CompositionPlaneLayer
import dev.composedcomp.DirectCompositionCloseReason
import dev.composedcomp.DirectCompositionConfig
import dev.composedcomp.DirectCompositionExceptionHandler
import dev.composedcomp.DirectCompositionWindowScope
import dev.composedcomp.DirectCompositionWindowState
import dev.composedcomp.FrameTelemetry
import dev.composedcomp.NativeCompositionPlane
import dev.composedcomp.UnsafeNativeHandleApi
import dev.composedcomp.WindowBackend
import dev.composedcomp.WindowClientBounds
import dev.composedcomp.WindowIcon
import dev.composedcomp.WindowIconSize
import dev.composedcomp.WindowPlacementMode
import dev.composedcomp.WindowPlacementSnapshot
import dev.composedcomp.WindowResizeEdge
import dev.composedcomp.WindowSizeLimits
import dev.composedcomp.WindowSystemTheme
import dev.composedcomp.shims.Win32RuntimeHooks
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.job
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import sun.misc.Signal
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.locks.LockSupport
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.roundToInt

/**
 * One window from creation to teardown: the native window, its Compose scene and the loop that drives both.
 * Belongs to the thread that constructs it, which becomes the UI thread.
 *
 * Error handling has two classes. Exceptions from application code go to [exceptionHandler] and the window lives on
 * ([guarded]). Failures of the host itself, and an exception that destroyed the composition, end the window
 * ([orFail], [HostTermination]): its native work stops, but the UI thread runs on until the application closes it.
 * Everything that goes wrong before `onReady` returned is thrown by [run] instead.
 */
internal class WindowSession(
    private val native: DcompNative,
    private val isWayland: Boolean,
    private val state: DirectCompositionWindowState,
    private val config: DirectCompositionConfig,
    private val exceptionHandler: DirectCompositionExceptionHandler,
    private val onFramePresented: ((FrameTelemetry) -> Unit)?,
    private val onCloseRequest: (DirectCompositionCloseReason) -> Unit,
    private val onReady: ((DirectCompositionWindowScope) -> Unit)?,
    private val content: @Composable DirectCompositionWindowScope.() -> Unit,
) : WindowBackend {

    private enum class FramePhase { None, Tasks, Recompose, Layout, Draw }

    private class Resize(val width: Int, val height: Int, val scale: Float)

    private class GraphicsListener(val onBeforeRelease: () -> Unit, val onAfterRecreate: () -> Unit)

    var debugLayerActive: Boolean = false
        private set

    /** Reason of the last close request the application received. */
    var closeReason: DirectCompositionCloseReason? = null
        private set

    private val uiThread = Thread.currentThread()

    // Off-thread wakes hold the lock so the window cannot be destroyed underneath them.
    private val windowLock = Any()

    @Volatile
    private var windowOrNull: MemorySegment? = null
    private val window: MemorySegment get() = checkNotNull(windowOrNull) { "Window is closed" }
    private lateinit var surfaces: SkikoD3D12SurfaceHost
    private lateinit var quitOut: MemorySegment
    private lateinit var frameReadyOut: MemorySegment
    private var hwnd = 0L

    /**
     * Native work for the window may run: from its creation until it is lost, failed or torn down. Written on the UI
     * thread only.
     */
    @Volatile
    private var live = false

    /** The application closed the window. */
    @Volatile
    private var closing = false

    // Volatile because effects may fail on background threads.
    @Volatile
    private var starting = true

    @Volatile
    private var startFailure: Throwable? = null

    private val ended: Boolean get() = closing || !live || startFailure != null
    private var lastPlacement: WindowPlacementSnapshot? = null
    private var sessionEnding = false

    /** The display connection is gone. */
    private var lost = false

    /** Frames that DWM may not have taken when the window is hidden. Counted up to [MAX_HIDDEN_WARP_FRAMES]. */
    private var hiddenFrames = 0

    @Volatile
    private var dirtyCompose = true

    @Volatile
    private var dirtyVisuals = true

    private var framePhase = FramePhase.None
    private var sceneDispatchDepth = 0
    private var inResize = false
    private var pendingResize: Resize? = null

    /** Set once content exists; until then mutations stay queued. */
    private var acceptsMutations = false
    private var shown = false
    private var minimized = false
    private var frameWaitStartNanos = 0L

    private var preferWarp = config.preferWarp
    private var consecutiveDeviceLosses = 0
    private var lastRecoveryNanos = 0L
    private var recovering = false

    private val planes = CopyOnWriteArrayList<NativeCompositionPlane>()
    private val graphicsListeners = CopyOnWriteArrayList<GraphicsListener>()
    private val framePresentedListeners = CopyOnWriteArrayList<(FrameTelemetry) -> Unit>()

    private val dispatcher = Win32UiDispatcher(uiThread.threadId(), ::wake)
    private val outOfFrameExecutor = Win32OutOfFrameExecutor(dispatcher, ::report)
    private val windowInfo = HostWindowInfo()
    private val termination = HostTermination(::callHandler, ::stopNativeWork, ::wake)

    private val mutations = UiWindowMutationQueue(
        isOnUiThread = dispatcher::isOnUiThread,
        wakeUiThread = ::wake,
        canRun = { acceptsMutations && isIdle() },
        isClosed = { ended },
        beforeEach = ::applyPendingResize,
        onException = ::fail,
    )

    private val ime = NativeImeController(
        backend = object : NativeImeBackend {
            override val usesSurroundingText: Boolean get() = isWayland

            override fun setImeState(state: NativeImeStateData) {
                if (live) native.setImeState(window, state)
            }

            override fun resetIme(sessionId: Long) {
                if (live) native.resetIme(window, sessionId)
            }
        },
        onCompositionDirty = ::requestFrame,
    )

    private val platformContext = HostPlatformContext(
        windowInfo = windowInfo,
        uriHandler = HostUriHandler(native, isWayland),
        outOfFrameExecutor = outOfFrameExecutor,
        state = state,
        ime = ime,
        setCursor = { id -> if (live) native.setCursor(window, id) },
    )

    private val recomposer = FrameRecomposer(
        dispatcher + CoroutineExceptionHandler { _, t ->
            // The exception that destroyed the composition is reported by failIfCompositionDied.
            if (live && compositionFailure() === t) wake() else report(t)
        },
        ::requestFrame,
    )

    /** Parent of every effect. Compose cancels it when a composition or effect failure stops the recomposer. */
    private val compositionJob: Job = recomposer.compositionContext.effectCoroutineContext.job

    private val scene: ComposeScene = CanvasLayersComposeScene(
        frameRecomposer = recomposer,
        density = Density(1f),
        layoutDirection = LayoutDirection.Ltr,
        size = IntSize(config.widthDp, config.heightDp),
        platformContext = platformContext,
        // What a frame phase invalidates is consumed by the later phases of the same frame.
        invalidateLayout = { if (framePhase != FramePhase.Recompose) requestFrame() },
        invalidateDraw = {
            if (framePhase != FramePhase.Recompose && framePhase != FramePhase.Layout) requestFrame()
        },
    )

    private val input = SceneInput(
        scene,
        windowInfo,
        platformContext.inputModeManager,
        backInput = platformContext.architectureComponents.backInput,
        cancelPreedit = ime::cancelPreedit,
        onGestureAccepted = { isTouch, id ->
            // Only a press the scene got may start a window move, resize or menu. Its handlers may have ended the window.
            if (live) native.setActiveGesture(window, isTouch, id)
        },
    )
    private val scope = Scope()

    /** Runs the window until the application closes it, then tears it down. Throws if the window could not start. */
    fun run() {
        Arena.ofConfined().use { arena ->
            try {
                try {
                    start(arena)
                } catch (t: Throwable) {
                    fail(t)
                }
                startFailure?.let { throw it }
                starting = false
                runUntilClosed()
            } finally {
                tearDown()
            }
        }
    }

    private fun runUntilClosed() {
        try {
            runLoop()
            failIfCompositionDied()
        } catch (t: Throwable) {
            fail(t)
        }
        termination.end(
            lost = lost,
            cancelInput = {
                pendingResize = null
                input.cancelPointers()
            },
            deliver = ::requestClose,
            isClosed = { closing },
            pump = { pumpUiThreadUntil(dispatcher, outOfFrameExecutor, isDone = { closing }, onException = ::report) },
        )
    }

    private fun start(arena: Arena) {
        quitOut = arena.allocate(ValueLayout.JAVA_INT)
        frameReadyOut = arena.allocate(ValueLayout.JAVA_INT)
        Win32RuntimeHooks.isOnUiThread = dispatcher::isOnUiThread
        Win32RuntimeHooks.clipboardGetText = ::getClipboardText
        Win32RuntimeHooks.clipboardHasText = {
            dispatcher.callOnUiThread(false) { live && native.clipboardHasText(window) }
        }
        Win32RuntimeHooks.clipboardSetText = { text ->
            // Compose copies from inside effects, where an exception would destroy the composition.
            if (!setClipboardText(text)) System.err.println("[compose-dcomp] The OS rejected a clipboard write")
        }
        Win32RuntimeHooks.attachUiDispatcher(dispatcher)

        // Attach first: a change made from now on is either seen by the reads below or queued.
        val requests = state.attach(this)
        val placement = state.retainedPlacement()
        val win = native.createWindow(
            widthDp = config.widthDp,
            heightDp = config.heightDp,
            x = config.x,
            y = config.y,
            resizable = config.resizable,
            decorated = config.decorated,
            darkTitlebar = state.darkTitleBar,
            alwaysOnTop = state.alwaysOnTop,
            title = state.title,
            initialPlacement = placement?.toNative(),
        )
        windowOrNull = win
        live = true
        if (config.appId.isNotBlank()) native.setAppId(win, config.appId)
        if (!isWayland) hwnd = native.getHwnd(win)
        debugLayerActive = config.enableDebugLayer && native.isDebugLayerActive(win)

        surfaces = SkikoD3D12SurfaceHost(native, win)
        syncSceneSize(surfaces.widthPx, surfaces.heightPx, surfaces.dpiScale)
        updateAdapterInfo()
        state.telemetry = FrameTelemetry()
        state.systemTheme = systemThemeFromNative(native.getSystemTheme())
        state.shellTheme = systemThemeFromNative(native.getShellTheme())
        state.usesClientSideDecorations = native.getDecorationMode(win) == DcompAbi.DECORATION_CLIENT_SIDE
        refreshOsInputSettings()
        native.setCallbacks(arena, win, ::onNativeEvent)
        native.setImeCallback(arena, win) { update ->
            if (live) orFail { inSceneDispatch { guarded { ime.onNativeImeUpdate(update) } } }
        }

        // The window is still hidden: settle its geometry before the first composition so no frame has another size.
        state.sizeLimits?.let(::applySizeLimits)
        val smallIcon = state.smallIcon
        val bigIcon = state.bigIcon
        if (smallIcon === bigIcon) {
            smallIcon?.let { applyIcon(it, WindowIconSize.Both) }
        } else {
            smallIcon?.let { applyIcon(it, WindowIconSize.Small) }
            bigIcon?.let { applyIcon(it, WindowIconSize.Big) }
        }
        if (placement == null && state.placementMode != WindowPlacementMode.Normal) {
            native.setPlacementMode(win, state.placementMode.toNative())
        }
        requests.clientBounds?.let(::applyClientBounds)
        state.confirmedPlacementMode = placementModeFromNative(native.getPlacement(win).mode)

        inSceneDispatch { scene.setContent { Content() } }
        acceptsMutations = true
        mutations.submit(::applyVisibility)
        requests.activation?.let(::bringToFront)
        failIfCompositionDied()
        startFailure?.let { throw it }
        if (!closing) onReady?.invoke(scope)
        startFailure?.let { throw it }
        state.onStarted()
    }

    @Suppress("DEPRECATION")
    @Composable
    private fun Content() {
        val systemTheme = when (state.systemTheme) {
            WindowSystemTheme.Dark -> SystemTheme.Dark
            WindowSystemTheme.Light -> SystemTheme.Light
            WindowSystemTheme.Unknown -> SystemTheme.Unknown
        }
        CompositionLocalProvider(LocalSystemTheme provides systemTheme) {
            ClientSideWindowFrame(
                scope = scope,
                resizable = config.resizable,
                showChrome = config.decorated && config.autoClientSideDecorations && state.usesClientSideDecorations,
                onCloseRequest = ::requestUserClose,
            ) {
                scope.content()
            }
        }
    }

    // region Loop and frames

    private fun runLoop() {
        while (!ended) {
            if (native.pollEvents(window, quitOut) || ended) break
            runPendingWork()
            if (ended) break
            val canPresent = canPresent()
            when {
                canPresent && needsFrame() ->
                    if (!config.vsync) {
                        renderFrame(syncInterval = 0)
                    } else if (awaitFrameSlot() && canPresent()) {
                        // Checked again because the wait dispatches events on Wayland, and one of them may have
                        // hidden the window. Presenting then would attach a buffer to a surface without a role.
                        renderFrame(syncInterval = 1)
                    }
                canPresent && dirtyVisuals -> commitVisuals()
                else -> {
                    frameWaitStartNanos = 0L
                    // Work from other threads wakes the window, so the cap only bounds an unforeseen lost wakeup.
                    val maxWaitMs = if (mutations.hasPending()) 0L else MAX_IDLE_WAIT_MS
                    waitEvents(maxWaitMs, waitForFrameSlot = false)
                }
            }
        }
    }

    private fun runPendingWork() {
        mutations.flush()
        dispatcher.drainDueTasks(::report)
        outOfFrameExecutor.drain()
        failIfCompositionDied()
    }

    private fun canPresent(): Boolean = live && shown && !minimized && (!isWayland || native.isConfigured(window))

    private fun needsFrame(): Boolean = dirtyCompose || scene.hasPendingMeasureOrLayout || scene.hasPendingDraw

    /** Returns 1 when a frame slot is available. Recovers from a device loss reported while waiting. */
    private fun waitEvents(maxWaitMs: Long, waitForFrameSlot: Boolean): Int {
        val result = native.waitEvents(window, dispatcher.nextTimeoutMillis(maxWaitMs), waitForFrameSlot, frameReadyOut)
        if (result == DcompNative.WAIT_DEVICE_LOST) handleDeviceLost()
        return result
    }

    /** Waits for one slot or event; `false` means go around the loop again. */
    private fun awaitFrameSlot(): Boolean {
        if (frameWaitStartNanos == 0L) frameWaitStartNanos = System.nanoTime()
        if (waitEvents(MAX_FRAME_WAIT_MS, waitForFrameSlot = true) == 1) return true
        // Windows may stop signalling slots (RDP, headless, display off), so draw without one. A Wayland compositor
        // withholds them only from a window nobody sees; a rare frame there keeps animation-driven code moving.
        val fallbackNanos = if (isWayland) 1_000_000_000L else 60_000_000L
        return System.nanoTime() - frameWaitStartNanos >= fallbackNanos
    }

    private fun renderFrame(syncInterval: Int) {
        if (framePhase != FramePhase.None || ended) return
        if (canPresent()) hiddenFrames = 0
        try {
            orFail { drawAndPresent(syncInterval) }
        } finally {
            framePhase = FramePhase.None
            frameWaitStartNanos = 0L
            mutations.flush()
        }
    }

    private fun drawAndPresent(syncInterval: Int) {
        framePhase = FramePhase.Tasks
        dispatcher.drainDueTasks(::report)
        outOfFrameExecutor.drain()
        // Deliver pending state writes now, so this frame consumes them instead of being followed by a duplicate.
        Snapshot.sendApplyNotifications()
        dirtyCompose = false
        // Effects launched by this recomposition stay queued until the loop's next turn, as in Compose's own window: what
        // they focus, scroll or measure may only be composed by the layout below (BoxWithConstraints, lazy lists).
        guarded {
            framePhase = FramePhase.Recompose
            recomposer.performFrame(System.nanoTime())
            framePhase = FramePhase.Layout
            scene.measureAndLayout()
        }
        failIfCompositionDied()
        if (ended) return

        framePhase = FramePhase.Draw
        val index = native.getCurrentBackbufferIndex(window)
        val prepared = native.prepareBackbuffer(window, index)
        if (prepared == DcompAbi.ERR_DEVICE_LOST) return handleDeviceLost()
        checkNative(prepared, "dcomp_window_prepare_backbuffer")

        val surface = surfaces.surfaceForBackbuffer(index)
        val canvas = surface.canvas
        val saveCount = canvas.save()
        guarded {
            // Fully transparent, so underlay planes show through wherever Compose draws nothing.
            canvas.clear(0x00000000)
            scene.draw(canvas.asComposeCanvas())
        }
        canvas.restoreToCount(saveCount)
        if (!live) return
        surface.flushAndSubmit(syncCpu = false)

        // Cleared before the commit, so a requestCommit() that arrives during it is kept.
        dirtyVisuals = false
        val presented = native.presentAndCommit(window, syncInterval)
        if (presented == DcompAbi.ERR_DEVICE_LOST) return handleDeviceLost()
        checkNative(presented, "dcomp_window_present_and_commit")
        consecutiveDeviceLosses = 0

        val now = System.nanoTime()
        val previous = state.telemetry
        val telemetry = previous.copy(
            composePresentCount = previous.composePresentCount + 1,
            lastFrameNanos = now,
            parentCommitCount = previous.parentCommitCount + 1,
            lastCommitNanos = now,
        )
        state.telemetry = telemetry
        guarded { onFramePresented?.invoke(telemetry) }
        notifyCommitted(telemetry)
    }

    /** Commits plane changes without drawing a Compose frame. */
    private fun commitVisuals() {
        dirtyVisuals = false
        val result = native.commitVisuals(window)
        if (result == DcompAbi.ERR_DEVICE_LOST) return handleDeviceLost()
        checkNative(result, "dcomp_window_commit_visuals")
        val telemetry = state.telemetry.copy(
            parentCommitCount = state.telemetry.parentCommitCount + 1,
            lastCommitNanos = System.nanoTime(),
        )
        state.telemetry = telemetry
        notifyCommitted(telemetry)
    }

    private fun notifyCommitted(telemetry: FrameTelemetry) {
        for (listener in framePresentedListeners) guarded { listener(telemetry) }
    }

    private fun requestFrame() {
        dirtyCompose = true
        // The UI thread checks the flag before it sleeps, and the native timer paces frames in modal loops.
        if (!dispatcher.isOnUiThread()) wake()
    }

    private fun wake() {
        synchronized(windowLock) { windowOrNull?.let(native::wakeWindow) }
        // Once the window is lost or failed, the UI thread parks instead of waiting in it.
        LockSupport.unpark(uiThread)
    }

    // endregion

    // region Graphics recovery

    private fun handleDeviceLost() = recreateGraphics(deviceLost = true)

    private fun countDeviceLoss(cause: Throwable?) {
        consecutiveDeviceLosses++
        if (consecutiveDeviceLosses > MAX_DEVICE_LOSSES) {
            throw IllegalStateException("Graphics device lost; $MAX_DEVICE_LOSSES recovery attempts failed", cause)
        }
    }

    private fun recreateGraphics(deviceLost: Boolean = false) {
        // Presenting ends a streak, but a hidden window never presents. Losses this far apart, such as driver
        // updates, say nothing about the adapter.
        if (System.nanoTime() - lastRecoveryNanos > DEVICE_LOSS_STREAK_NANOS) consecutiveDeviceLosses = 0
        if (deviceLost) countDeviceLoss(cause = null)
        // Listeners may resize or show the window, which must not touch the graphics being replaced.
        recovering = true
        try {
            replaceGraphics()
        } finally {
            recovering = false
        }
        lastRecoveryNanos = System.nanoTime()
        mutations.flush()
    }

    private fun replaceGraphics() {
        for (listener in graphicsListeners) guarded { listener.onBeforeRelease() }
        if (!live) return
        while (true) {
            val failure = try {
                // When the adapter keeps failing, render on the CPU.
                val result = surfaces.recreateAfterDeviceLost(preferWarp || consecutiveDeviceLosses >= 2)
                if (result == DcompAbi.OK) break
                IllegalStateException("dcomp_window_recreate_graphics failed: ${DcompAbi.resultName(result)}")
            } catch (t: WindowLostException) {
                throw t
            } catch (t: Throwable) {
                t
            }
            countDeviceLoss(failure)
        }
        debugLayerActive = config.enableDebugLayer && native.isDebugLayerActive(window)
        updateAdapterInfo()
        hiddenFrames = 0
        // Native sizes the new swapchain from the window, which may have changed since the last RESIZED.
        syncSceneSize(surfaces.widthPx, surfaces.heightPx, state.dpiScale)
        dirtyCompose = true
        dirtyVisuals = true
        for (listener in graphicsListeners) guarded { listener.onAfterRecreate() }
    }

    private fun updateAdapterInfo() {
        state.adapterName = native.getAdapterName(window)
        state.isWarpAdapter = surfaces.isWarp
    }

    // endregion

    // region Native events

    /** Returns whether the application consumed a key event. */
    private fun onNativeEvent(ev: NativeEventData): Boolean {
        if (ev.type == DcompAbi.EVENT_SESSION_ENDING) {
            endSession()
            return false
        }
        // The rest of a batch in which the window failed.
        if (!live) return false
        var consumed = false
        orFail {
            when (ev.type) {
                DcompAbi.EVENT_RESIZED -> onResized(ev.i0, ev.i1, ev.f0)
                DcompAbi.EVENT_DPI_CHANGED -> {
                    val latest = pendingResize
                    onResized(latest?.width ?: surfaces.widthPx, latest?.height ?: surfaces.heightPx, ev.f0)
                }
                // Sent by a timer while a Win32 modal loop (window drag, menu) keeps runLoop from running.
                DcompAbi.EVENT_WAKE -> if (isIdle() && !ended) {
                    runPendingWork()
                    if (!closing && canPresent()) {
                        if (needsFrame()) renderFrame(syncInterval = 0) else if (dirtyVisuals) commitVisuals()
                    }
                }
                DcompAbi.EVENT_KEY -> inSceneDispatch { guarded { consumed = input.dispatchKey(ev) } }
                else -> inSceneDispatch { guarded { dispatchEvent(ev) } }
            }
        }
        return consumed
    }

    private fun dispatchEvent(ev: NativeEventData) {
        when (ev.type) {
            DcompAbi.EVENT_CLOSE_REQUESTED -> requestUserClose()
            DcompAbi.EVENT_FOCUS_CHANGED -> {
                val focused = ev.i0 != 0
                windowInfo.isWindowFocused = focused
                windowInfo.keyboardModifiers = Win32InputTranslator.toModifiers(ev.modifiers)
                state.isFocused = focused
                if (!focused) input.cancelPointers()
            }
            DcompAbi.EVENT_STATE_CHANGED -> {
                val mode = placementModeFromNative(ev.i0)
                // Wayland cannot tell whether a window really is minimized, so it never stops drawing for it.
                minimized = !isWayland && mode == WindowPlacementMode.Minimized
                state.onPlacementModeConfirmed(mode)
                if (!minimized) requestFrame()
            }
            DcompAbi.EVENT_THEME_CHANGED -> {
                state.systemTheme = systemThemeFromNative(ev.i0)
                state.shellTheme = systemThemeFromNative(ev.i1)
                refreshOsInputSettings()
            }
            DcompAbi.EVENT_DECORATION_CHANGED ->
                state.usesClientSideDecorations = ev.i0 == DcompAbi.DECORATION_CLIENT_SIDE
            else -> input.dispatch(ev)
        }
    }

    /** No scene dispatch, frame, resize or recovery is on the stack, so the scene and the swapchain may be changed. */
    private fun isIdle(): Boolean =
        framePhase == FramePhase.None && sceneDispatchDepth == 0 && !inResize && !recovering

    /** Defers mutations and resizes requested by [block] until the outermost dispatch has returned. */
    private inline fun <T> inSceneDispatch(block: () -> T): T {
        sceneDispatchDepth++
        try {
            return block()
        } finally {
            sceneDispatchDepth--
            mutations.flush()
        }
    }

    private fun onResized(width: Int, height: Int, scale: Float) {
        // Win32 reports an empty client area for a minimized window.
        if (ended || width <= 0 || height <= 0) return
        pendingResize = Resize(width, height, scale)
        // Applied before returning even from within a mutation: Win32 modal loops need the new frame right now.
        if (isIdle()) applyPendingResize()
        mutations.flush()
    }

    private fun applyPendingResize() {
        while (!ended) {
            val resize = pendingResize ?: return
            pendingResize = null
            inResize = true
            try {
                orFail { resizeTo(resize) }
            } finally {
                inResize = false
            }
        }
    }

    private fun resizeTo(resize: Resize) {
        val sizeChanged = surfaces.widthPx != resize.width || surfaces.heightPx != resize.height
        val scaleChanged = state.dpiScale != resize.scale
        syncSceneSize(resize.width, resize.height, resize.scale)
        if (scaleChanged) {
            refreshOsInputSettings()
            state.sizeLimits?.takeIf { it.inDp }?.let(::applySizeLimits)
        }
        if (!sizeChanged) return

        val result = try {
            surfaces.resize(resize.width, resize.height)
        } catch (_: Throwable) {
            // The backbuffers could not be wrapped again; recreating everything reports the cause if that fails too.
            DcompAbi.ERR_D3D12
        }
        if (result == DcompAbi.ERR_DEVICE_LOST) handleDeviceLost() else if (result != DcompAbi.OK) recreateGraphics()
        // Presenting while hidden or unconfigured would map the window.
        if (!canPresent()) {
            dirtyCompose = true
            return
        }
        state.telemetry = state.telemetry.copy(syncResizeCount = state.telemetry.syncResizeCount + 1)
        renderFrame(syncInterval = 0)
    }

    private fun syncSceneSize(width: Int, height: Int, scale: Float) {
        val size = IntSize(width, height)
        state.sizePx = size
        state.dpiScale = scale
        windowInfo.containerSize = size
        windowInfo.containerDpSize = DpSize((width / scale).dp, (height / scale).dp)
        scene.density = Density(scale)
        scene.size = size
    }

    private fun refreshOsInputSettings() {
        state.doubleClickTimeoutMillis = native.getDoubleClickTimeMs()
        val (width, height) = native.getDoubleClickSizePx(window)
        state.doubleClickSizePx = IntSize(width, height)
    }

    // endregion

    // region WindowBackend: requests from DirectCompositionWindowState, on any thread

    override fun setTitle(title: String) = mutations.submit { native.setTitle(window, title) }

    override fun setPlacementMode(mode: WindowPlacementMode) =
        mutations.submit { native.setPlacementMode(window, mode.toNative()) }

    override fun setAlwaysOnTop(enabled: Boolean) = mutations.submit { native.setAlwaysOnTop(window, enabled) }

    override fun setDarkTitleBar(enabled: Boolean) = mutations.submit { native.setDarkTitlebar(window, enabled) }

    override fun setMinMaxSize(limits: WindowSizeLimits) = mutations.submit { applySizeLimits(limits) }

    override fun setIcon(icon: WindowIcon, size: WindowIconSize) = mutations.submit { applyIcon(icon, size) }

    override fun setClientBounds(bounds: WindowClientBounds) = mutations.submit { applyClientBounds(bounds) }

    override fun restorePlacement(snapshot: WindowPlacementSnapshot) = mutations.submit {
        checkNative(native.setPlacement(window, snapshot.toNative()), "dcomp_window_set_placement")
    }

    override fun capturePlacement(): WindowPlacementSnapshot? {
        if (windowOrNull == null) return null
        requireUiThread("capturePlacement")
        return if (live) readPlacement() else lastPlacement
    }

    private fun readPlacement(): WindowPlacementSnapshot {
        val p = native.getPlacement(window)
        return WindowPlacementSnapshot(p.x, p.y, p.width, p.height, placementModeFromNative(p.mode))
    }

    override fun visibilityChanged() = mutations.submit(::applyVisibility)

    override fun bringToFront(request: ActivationRequest) = mutations.submit {
        applyVisibility()
        val visibility = state.visibility
        if (!ended && visibility.visible && visibility.hideCount == request.hideCount) {
            native.bringToFront(window, request.token)
        }
    }

    override fun close() {
        closing = true
        wake()
    }

    private fun applySizeLimits(limits: WindowSizeLimits) {
        val scale = if (limits.inDp) state.dpiScale else 1f
        fun px(size: Int) = (size * scale).roundToInt()
        native.setMinMaxSize(window, px(limits.minWidth), px(limits.minHeight), px(limits.maxWidth), px(limits.maxHeight))
    }

    private fun applyIcon(icon: WindowIcon, size: WindowIconSize) {
        val nativeSize = when (size) {
            WindowIconSize.Both -> DcompAbi.ICON_SIZE_BOTH
            WindowIconSize.Small -> DcompAbi.ICON_SIZE_SMALL
            WindowIconSize.Big -> DcompAbi.ICON_SIZE_BIG
        }
        val result = native.setIconBgra(window, nativeSize, icon.bgra, icon.width, icon.height)
        checkNative(result, "dcomp_window_set_icon_bgra")
    }

    private fun applyClientBounds(bounds: WindowClientBounds) = checkNative(
        native.setBoundsPx(window, bounds.x, bounds.y, bounds.width, bounds.height),
        "dcomp_window_set_bounds_px",
    )

    /**
     * Brings the native window in line with the latest requested visibility. Requests that were overtaken by newer
     * ones find nothing left to do.
     */
    private fun applyVisibility() {
        val visible = state.visibility.visible
        if (visible == shown) return
        if (!visible) {
            shown = false
            minimized = false
            // The last frames drawn while showing may still be queued.
            hiddenFrames = MAX_HIDDEN_WARP_FRAMES
            native.showWindow(window, false)
        } else if (isWayland) {
            // Mapping takes a configure from the compositor and then a buffer. When the configure is still
            // outstanding, the loop draws the first frame as soon as it arrives.
            shown = true
            dirtyCompose = true
            native.showWindow(window, true)
            if (native.isConfigured(window)) renderFrame(syncInterval = 0)
        } else {
            // DWM may take no frame of the software adapter from a hidden window, and presenting blocks once all
            // buffers wait for it. The loop then draws right after the show instead.
            if (needsFrame() && !(surfaces.isWarp && hiddenFrames >= MAX_HIDDEN_WARP_FRAMES)) {
                hiddenFrames++
                renderFrame(syncInterval = 0)
            }
            // Callbacks of that frame may have hidden or closed the window again; then it must never flash up.
            if (ended || !state.visibility.visible) return
            shown = true
            native.showWindow(window, true)
        }
    }

    // endregion

    // region Close requests, errors and teardown

    private fun requestUserClose() {
        // Requests that were already queued when the application closed the window are moot.
        if (!closing) guarded { requestClose(DirectCompositionCloseReason.User) }
    }

    private fun requestClose(reason: DirectCompositionCloseReason) {
        closeReason = reason
        onCloseRequest(reason)
    }

    /**
     * Windows may end the process as soon as the WM_ENDSESSION callback returns. As AWT does, end the JVM as for SIGTERM
     * (shutdown hooks, or the application's own TERM handler) and stay here, running the window's messages and the UI
     * thread's tasks, until the JVM halts the process.
     */
    private fun endSession() {
        if (sessionEnding) return
        sessionEnding = true
        try {
            Signal.raise(Signal("TERM"))
        } catch (_: IllegalArgumentException) {
            return // This runtime has no TERM (-Xrs), so the session ends the process its own way.
        }
        try {
            while (true) {
                native.pollEvents(window, quitOut)
                dispatcher.drainDueTasks(::report)
                outOfFrameExecutor.drain()
                val waitNanos = dispatcher.nextWaitNanos()
                val waitMs = when {
                    waitNanos < 0L -> -1 // until a message; the dispatcher's wake posts one
                    else -> ((waitNanos + 999_999L) / 1_000_000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                }
                val result = native.waitEvents(window, waitMs, waitForFrameLatency = false, frameReadyOut)
                // A lost device ends every wait at once, and it is not worth replacing any more.
                if (result == DcompNative.WAIT_DEVICE_LOST) LockSupport.parkNanos(LOST_DEVICE_WAIT_NANOS)
            }
        } catch (t: Throwable) {
            // The window's messages broke, but shutdown hooks may still wait for work on this thread.
            report(t)
            pumpUiThreadUntil(dispatcher, outOfFrameExecutor, isDone = { false }, onException = ::report)
        }
    }

    /**
     * Stops native work for the window, however it ends. Comes before anything that may wait for another thread:
     * callers waiting for the UI thread get their fallback here, so the application may join them.
     */
    private fun stopNativeWork() {
        if (live) {
            lastPlacement = runCatching(::readPlacement).getOrNull()
            live = false
        }
        dispatcher.stopCalls()
    }

    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            report(t)
        }
    }

    private inline fun orFail(block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            fail(t)
        }
    }

    /** Reports an application exception. */
    private fun report(t: Throwable) {
        if (starting) fail(t) else callHandler(t)
    }

    private fun callHandler(t: Throwable) {
        try {
            exceptionHandler.onException(t)
        } catch (nested: Throwable) {
            System.err.println("[compose-dcomp] Exception inside exceptionHandler: ${nested.stackTraceToString()}")
        }
    }

    /** Ends the window. While it starts, [run] throws the first failure; any thread may report one then. */
    private fun fail(t: Throwable) {
        if (!starting) {
            when {
                // Not a failure of the host: the application only gets the close request.
                t is WindowLostException -> {
                    lost = true
                    stopNativeWork()
                }
                lost -> callHandler(t)
                else -> termination.fail(t)
            }
            return
        }
        val first = startFailure
        if (first == null) startFailure = t else if (first !== t) first.addSuppressed(t)
    }

    /** A dead recomposer never composes again, so the window would freeze on its last frame. */
    private fun failIfCompositionDied() {
        if (live) compositionFailure()?.let(::fail)
    }

    @OptIn(InternalCoroutinesApi::class)
    private fun compositionFailure(): Throwable? {
        if (compositionJob.isActive) return null
        val cancellation = compositionJob.getCancellationException()
        return cancellation.cause ?: cancellation
    }

    private fun checkNative(result: Int, function: String) {
        check(result == DcompAbi.OK) { "$function failed: ${DcompAbi.resultName(result)}" }
    }

    private fun requireUiThread(api: String) {
        check(dispatcher.isOnUiThread()) { "$api must be called on the UI thread" }
    }

    private fun tearDown() {
        closing = true
        val started = !starting
        starting = false
        stopNativeWork()
        windowOrNull?.let { win -> guarded { native.clearCallbacks(win) } }
        guarded { platformContext.architectureComponents.dispose() }
        // The composition first: its onDispose blocks stop producer threads and release plane content.
        guarded { scene.close() }
        guarded { recomposer.close() }
        guarded { outOfFrameExecutor.dispose() }
        // Detached before the drain, so Dispatchers.Main work it starts waits for the next window.
        Win32RuntimeHooks.detachUiDispatcher()
        guarded { dispatcher.shutdown(::report) }
        for (plane in planes) guarded { plane.close() }
        // A window that failed to start has only default geometry, which must not override the config of a retry.
        state.detach(if (started) lastPlacement else null)

        Win32RuntimeHooks.isOnUiThread = null
        Win32RuntimeHooks.clipboardGetText = null
        Win32RuntimeHooks.clipboardHasText = null
        Win32RuntimeHooks.clipboardSetText = null

        // Skia's references to the backbuffers must go before the native swapchain.
        if (::surfaces.isInitialized) guarded { surfaces.close() }
        windowOrNull?.let { win ->
            synchronized(windowLock) { windowOrNull = null }
            guarded { native.destroyWindow(win) }
        }
    }

    // endregion

    // The clipboard belongs to the UI thread, where the window handles its messages (WM_DESTROYCLIPBOARD).
    private fun getClipboardText(): String? =
        dispatcher.callOnUiThread(null) { if (live) native.clipboardGetText(window) else null }

    private fun setClipboardText(text: String): Boolean =
        dispatcher.callOnUiThread(false) { live && native.clipboardSetText(window, text) == DcompAbi.OK }

    private inner class Scope : DirectCompositionWindowScope {
        override val windowState: DirectCompositionWindowState get() = state

        override fun createPlane(layer: CompositionPlaneLayer, zOrder: Int): CompositionPlane {
            requireUiThread("createPlane")
            check(live) { "Window is closed" }
            val nativeLayer = when (layer) {
                CompositionPlaneLayer.Underlay -> DcompAbi.PLANE_UNDERLAY
                CompositionPlaneLayer.Overlay -> DcompAbi.PLANE_OVERLAY
            }
            val plane = NativeCompositionPlane(
                native = native,
                handle = native.createPlane(window, nativeLayer, zOrder),
                layer = layer,
                isWayland = isWayland,
                isLive = { live },
                dispatcher = dispatcher,
                requireUiThread = { requireUiThread("CompositionPlane") },
                onVisualDirty = { dirtyVisuals = true },
                onClosed = { planes.remove(it) },
            )
            planes.add(plane)
            dirtyVisuals = true
            return plane
        }

        override fun recreateGraphics(preferWarp: Boolean) {
            dispatcher.callOnUiThread(Unit) {
                mutations.submit {
                    this@WindowSession.preferWarp = preferWarp
                    this@WindowSession.recreateGraphics()
                }
            }
        }

        override fun addGraphicsLifecycleListener(
            onBeforeRelease: () -> Unit,
            onAfterRecreate: () -> Unit,
        ): AutoCloseable {
            val listener = GraphicsListener(onBeforeRelease, onAfterRecreate)
            graphicsListeners.add(listener)
            return AutoCloseable { graphicsListeners.remove(listener) }
        }

        override fun getClipboardText(): String? = this@WindowSession.getClipboardText()

        override fun setClipboardText(text: String): Boolean = this@WindowSession.setClipboardText(text)

        override fun getClientRectScreenPx(): IntArray =
            dispatcher.callOnUiThread(null) { if (live) native.getClientRectScreen(window) else null }
                ?: error("Window is closed")

        override fun runOnUiThread(block: () -> Unit) {
            if (dispatcher.isOnUiThread()) block() else dispatcher.dispatch(EmptyCoroutineContext, Runnable(block))
        }

        override fun startWindowMove() = submitGesture { native.beginMove(window) }

        override fun startWindowResize(edge: WindowResizeEdge) = submitGesture {
            native.beginResize(window, edge.toNative())
        }

        override fun showWindowMenu(xPx: Int, yPx: Int) = submitGesture { native.showWindowMenu(window, xPx, yPx) }

        /** The OS takes over the pointer and never sends the release, so Compose must drop its gesture first. */
        private fun submitGesture(begin: () -> Unit) = mutations.submit {
            inSceneDispatch { guarded { input.cancelPointers() } }
            if (!ended) begin()
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            requireUiThread("sendKeyEvent")
            return live && inSceneDispatch { input.sendKey(event) }
        }

        override fun requestCommit() {
            dirtyVisuals = true
            if (!dispatcher.isOnUiThread()) wake()
        }

        override fun addOnFramePresentedListener(listener: (FrameTelemetry) -> Unit): AutoCloseable {
            framePresentedListeners.add(listener)
            return AutoCloseable { framePresentedListeners.remove(listener) }
        }

        @UnsafeNativeHandleApi
        override val nativeDisplayHandle: Long get() = liveHandle { surfaces.nativeDisplayPtr }

        @UnsafeNativeHandleApi
        override val nativeSurfaceHandle: Long get() = liveHandle { if (isWayland) surfaces.nativeSurfacePtr else hwnd }

        @UnsafeNativeHandleApi
        override val d3d12DeviceHandle: Long get() = liveHandle { surfaces.d3d12DevicePtr }

        @UnsafeNativeHandleApi
        override val d3d12CommandQueueHandle: Long get() = liveHandle { surfaces.d3d12CommandQueuePtr }

        private inline fun liveHandle(handle: () -> Long): Long = if (live) handle() else 0L
    }

    private companion object {
        const val MAX_IDLE_WAIT_MS: Long = 60_000L
        const val MAX_FRAME_WAIT_MS: Long = 16L
        const val MAX_DEVICE_LOSSES: Int = 3
        const val DEVICE_LOSS_STREAK_NANOS: Long = 10_000_000_000L
        const val LOST_DEVICE_WAIT_NANOS: Long = 16_000_000L
        const val MAX_HIDDEN_WARP_FRAMES: Int = 2
    }
}

internal fun WindowPlacementMode.toNative(): Int = when (this) {
    WindowPlacementMode.Normal -> DcompAbi.PLACEMENT_NORMAL
    WindowPlacementMode.Minimized -> DcompAbi.PLACEMENT_MINIMIZED
    WindowPlacementMode.Maximized -> DcompAbi.PLACEMENT_MAXIMIZED
    WindowPlacementMode.Fullscreen -> DcompAbi.PLACEMENT_FULLSCREEN
}

internal fun placementModeFromNative(mode: Int): WindowPlacementMode = when (mode) {
    DcompAbi.PLACEMENT_MINIMIZED -> WindowPlacementMode.Minimized
    DcompAbi.PLACEMENT_MAXIMIZED -> WindowPlacementMode.Maximized
    DcompAbi.PLACEMENT_FULLSCREEN -> WindowPlacementMode.Fullscreen
    else -> WindowPlacementMode.Normal
}

private fun WindowPlacementSnapshot.toNative() = NativePlacement(x, y, width, height, mode.toNative())

private fun systemThemeFromNative(theme: Int): WindowSystemTheme = when (theme) {
    DcompAbi.SYSTEM_THEME_DARK -> WindowSystemTheme.Dark
    DcompAbi.SYSTEM_THEME_LIGHT -> WindowSystemTheme.Light
    else -> WindowSystemTheme.Unknown
}

private fun WindowResizeEdge.toNative(): Int = when (this) {
    WindowResizeEdge.Top -> DcompAbi.RESIZE_EDGE_TOP
    WindowResizeEdge.Bottom -> DcompAbi.RESIZE_EDGE_BOTTOM
    WindowResizeEdge.Left -> DcompAbi.RESIZE_EDGE_LEFT
    WindowResizeEdge.Right -> DcompAbi.RESIZE_EDGE_RIGHT
    WindowResizeEdge.TopLeft -> DcompAbi.RESIZE_EDGE_TOP_LEFT
    WindowResizeEdge.TopRight -> DcompAbi.RESIZE_EDGE_TOP_RIGHT
    WindowResizeEdge.BottomLeft -> DcompAbi.RESIZE_EDGE_BOTTOM_LEFT
    WindowResizeEdge.BottomRight -> DcompAbi.RESIZE_EDGE_BOTTOM_RIGHT
}
