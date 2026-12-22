package dev.composedcomp.internal

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodType
import java.nio.file.Files
import java.nio.file.Path
import java.util.Optional
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Checks the FFM bindings against `native/include/dcomp_host.h`, the only definition of the C ABI. */
class DcompAbiTest {

    @Test
    fun `every exported function is bound with the header's signature`() {
        var requested = ""
        // Downcall handles can be linked against any non-null address as long as they are not invoked.
        val native = DcompNative(
            SymbolLookup { name ->
                requested = name
                Optional.of(MemorySegment.ofAddress(1L))
            }
        )
        val bound = downcalls(native).associate { handle ->
            val type = handle.value.type()
            requested to type
        }
        assertEquals(header.functions.mapValues { it.value.type }.toSortedMap(), bound.toSortedMap())
    }

    @Test
    fun `real library exports every symbol of its platform`() {
        val path = System.getProperty("compose.dcomp.native.path")
        assumeTrue(!path.isNullOrBlank(), "set -Dcompose.dcomp.native.path to check a built library")
        val isWindows = System.getProperty("os.name").startsWith("Windows")
        val lookup = SymbolLookup.libraryLookup(Path.of(path), Arena.global())

        val expected = header.functions.filterValues { it.onlyOnWindows == null || it.onlyOnWindows == isWindows }
        assertEquals(emptyList(), expected.keys.filter { lookup.find(it).isEmpty }, "missing exports in $path")
        assertEquals(DcompAbi.ABI_VERSION, DcompNative(lookup).getAbiVersion())
    }

    @Test
    fun `ABI version matches the header`() {
        assertEquals(header.abiVersion, DcompAbi.ABI_VERSION)
    }

    @Test
    fun `struct readers use the header's sizes and offsets`() = Arena.ofConfined().use { arena ->
        val event = FilledStruct(arena, "DcompEvent", DcompStructs.EVENT_SIZE)
        val ev = DcompStructs.readEvent(event.segment)
        event.check(
            "type" to ev.type, "modifiers" to ev.modifiers, "buttons_mask" to ev.buttonsMask,
            "i0" to ev.i0, "i1" to ev.i1, "i2" to ev.i2, "i3" to ev.i3, "flags" to ev.flags,
            "f0" to ev.f0, "f1" to ev.f1, "f2" to ev.f2, "f3" to ev.f3,
            "timestamp_ms" to ev.timestampMs, "reserved" to ev.reserved,
        )

        val placement = FilledStruct(arena, "DcompWindowPlacement", DcompStructs.WINDOW_PLACEMENT_SIZE)
        val p = DcompStructs.readPlacement(placement.segment)
        placement.check("x" to p.x, "y" to p.y, "width" to p.width, "height" to p.height, "mode" to p.mode)

        val d3d = FilledStruct(arena, "DcompD3D12Handles", DcompStructs.D3D12_HANDLES_SIZE)
        val d = DcompStructs.readD3D12Handles(d3d.segment)
        d3d.check(
            "buffer_count" to d.bufferCount, "dxgi_format" to d.dxgiFormat,
            "width_px" to d.widthPx, "height_px" to d.heightPx, "dpi_scale" to d.dpiScale,
            "adapter_ptr" to d.adapterPtr, "device_ptr" to d.devicePtr, "command_queue_ptr" to d.commandQueuePtr,
        )
        assertEquals(listOf("is_warp"), d3d.fieldsThatFlip { DcompStructs.readD3D12Handles(it).isWarp })

        val gl = FilledStruct(arena, "DcompGLHandles", DcompStructs.GL_HANDLES_SIZE)
        val g = DcompStructs.readGLHandles(gl.segment)
        gl.check(
            "width_px" to g.widthPx, "height_px" to g.heightPx, "dpi_scale" to g.dpiScale,
            "fbo_id" to g.fboId, "gl_format" to g.glFormat, "stencil_bits" to g.stencilBits,
            "sample_count" to g.sampleCount, "wl_display_ptr" to g.wlDisplayPtr, "wl_surface_ptr" to g.wlSurfacePtr,
            "egl_context_ptr" to g.eglContextPtr, "get_proc_ctx_ptr" to g.getProcCtxPtr,
            "get_proc_fn_ptr" to g.getProcFnPtr,
        )
        assertEquals(listOf("is_software"), gl.fieldsThatFlip { DcompStructs.readGLHandles(it).isSoftware })
    }

    @Test
    fun `IME update reader uses the header's offsets and copies UTF-16 verbatim`() = Arena.ofConfined().use { arena ->
        val update = FilledStruct(arena, "DcompImeUpdate", DcompStructs.IME_UPDATE_SIZE)
        val commit = "\uD840\uDC00\u304B"
        val preedit = "ni\uD800"
        update.setText("commit_utf16", "commit_len", commit)
        update.setText("preedit_utf16", "preedit_len", preedit)

        val u = DcompStructs.readImeUpdate(update.segment)
        assertEquals(commit, u.commitText)
        assertEquals(preedit, u.preeditText)
        update.check(
            "flags" to u.flags, "session_id" to u.sessionId,
            "delete_before_u16" to u.deleteBeforeU16, "delete_after_u16" to u.deleteAfterU16,
            "preedit_cursor_start" to u.preeditCursorStart, "preedit_cursor_end" to u.preeditCursorEnd,
        )
    }

    @Test
    fun `struct writers use the header's sizes and offsets`() = Arena.ofConfined().use { arena ->
        val placement = WrittenStruct(
            "DcompWindowPlacement",
            DcompStructs.allocatePlacement(arena, NativePlacement(x = 1, y = 2, width = 3, height = 4, mode = 5)),
        )
        placement.check("x" to 1, "y" to 2, "width" to 3, "height" to 4, "mode" to 5)

        for (flag in listOf("resizable", "decorated", "dark_titlebar", "always_on_top")) {
            val config = WrittenStruct(
                "DcompWindowConfig",
                DcompStructs.allocateWindowConfig(
                    arena, widthDp = 11, heightDp = 12, x = 13, y = 14,
                    resizable = flag == "resizable",
                    decorated = flag == "decorated",
                    darkTitlebar = flag == "dark_titlebar",
                    alwaysOnTop = flag == "always_on_top",
                    title = MemorySegment.ofAddress(15L),
                    initialPlacement = MemorySegment.ofAddress(16L),
                ),
            )
            config.check(
                "width_dp" to 11, "height_dp" to 12, "x" to 13, "y" to 14, flag to 1,
                "title_utf16" to 15L, "initial_placement" to 16L,
            )
        }

        val text = "a\uD840\uDC00"
        val state = WrittenStruct(
            "DcompImeState",
            DcompStructs.allocateImeState(
                arena,
                NativeImeStateData(
                    enabled = true, sessionId = 21L, purpose = 22, hasCursorRect = true,
                    cursorXPx = 23, cursorYPx = 24, cursorWPx = 25, cursorHPx = 26,
                    hasSurrounding = true, surroundingText = text, surroundingCursor = 27, surroundingAnchor = 28,
                ),
            ),
        )
        val textPtr = state.segment.get(ValueLayout.JAVA_LONG, state.struct.offset("surrounding_utf16"))
        assertEquals(text, DcompStructs.readUtf16(MemorySegment.ofAddress(textPtr), text.length))
        state.check(
            "flags" to (DcompAbi.IME_STATE_ENABLED or DcompAbi.IME_STATE_HAS_CURSOR_RECT or DcompAbi.IME_STATE_HAS_SURROUNDING),
            "session_id" to 21L, "purpose" to 22,
            "cursor_x_px" to 23, "cursor_y_px" to 24, "cursor_w_px" to 25, "cursor_h_px" to 26,
            "surrounding_cursor" to 27, "surrounding_anchor" to 28,
            "surrounding_len" to text.length, "surrounding_utf16" to textPtr,
        )
    }

    private fun downcalls(native: DcompNative): Sequence<Lazy<MethodHandle>> =
        DcompNative::class.java.declaredFields.asSequence()
            .filter { it.type == Lazy::class.java }
            .map {
                it.isAccessible = true
                @Suppress("UNCHECKED_CAST")
                it.get(native) as Lazy<MethodHandle>
            }

    /** A struct whose fields hold distinct values written at the header's offsets. */
    private class FilledStruct(private val arena: Arena, name: String, kotlinSize: Long) {
        private val struct = header.structs.getValue(name)
        val segment: MemorySegment = arena.allocate(struct.size, 8L)

        init {
            assertEquals(struct.size, kotlinSize, "size of $name")
            struct.fields.forEachIndexed { i, f -> write(f, 100 + i) }
        }

        private fun write(field: CField, value: Int) = when (field.type) {
            Float::class.java -> segment.set(ValueLayout.JAVA_FLOAT, field.offset, value.toFloat())
            Int::class.java -> segment.set(ValueLayout.JAVA_INT, field.offset, value)
            else -> segment.set(ValueLayout.JAVA_LONG, field.offset, value.toLong())
        }

        fun setText(pointer: String, length: String, text: String) {
            val chars = arena.allocateFrom(ValueLayout.JAVA_CHAR, *text.toCharArray())
            segment.set(ValueLayout.ADDRESS, struct.offset(pointer), chars)
            segment.set(ValueLayout.JAVA_INT, struct.offset(length), text.length)
        }

        fun check(vararg actual: Pair<String, Any>) = assertEquals(
            actual.associate { (name, _) -> name to struct.read(segment, name) },
            actual.toMap(),
        )

        /** Names of the fields whose zeroing changes a boolean property. */
        fun fieldsThatFlip(property: (MemorySegment) -> Boolean): List<String> {
            assertTrue(property(segment))
            return struct.fields.filterIndexed { i, field ->
                write(field, 0)
                val flipped = !property(segment)
                write(field, 100 + i)
                flipped
            }.map { it.name }
        }
    }

    private class WrittenStruct(private val name: String, val segment: MemorySegment) {
        val struct = header.structs.getValue(name)

        /** [expected] lists every non-zero field, so a value written to the wrong offset cannot go unnoticed. */
        fun check(vararg expected: Pair<String, Any>) {
            assertEquals(struct.size, segment.byteSize(), "size of $name")
            val nonZero = struct.fields.associate { it.name to struct.read(segment, it.name) }
                .filterValues { (it as Number).toDouble() != 0.0 }
            assertEquals(mapOf<String, Any>("struct_size" to struct.size.toInt()) + expected, nonZero)
        }
    }

    private class CField(val name: String, val type: Class<*>, val offset: Long)

    private class CStruct(val size: Long, val fields: List<CField>) {
        fun offset(name: String): Long = fields.single { it.name == name }.offset

        fun read(segment: MemorySegment, name: String): Any {
            val field = fields.single { it.name == name }
            return when (field.type) {
                Float::class.java -> segment.get(ValueLayout.JAVA_FLOAT, field.offset)
                Int::class.java -> segment.get(ValueLayout.JAVA_INT, field.offset)
                else -> segment.get(ValueLayout.JAVA_LONG, field.offset)
            }
        }
    }

    private class CFunction(val type: MethodType, val onlyOnWindows: Boolean?)

    private class Header(source: String) {
        private val code = source.replace(Regex("//.*"), "")

        val abiVersion: Int = Regex("""#define DCOMP_HOST_ABI_VERSION (\d+)u""").find(code)!!.groupValues[1].toInt()

        val structs: Map<String, CStruct> =
            Regex("""typedef struct (\w+) \{(.*?)\}""", RegexOption.DOT_MATCHES_ALL).findAll(code).associate { m ->
                var end = 0L
                val fields = m.groupValues[2].split(';').map(String::trim).filter(String::isNotEmpty).map { decl ->
                    val name = decl.substringAfterLast(' ')
                    val type = javaType(decl.removeSuffix(name))
                    val fieldType = if (type == MemorySegment::class.java) Long::class.java else type
                    val size = if (fieldType == Long::class.java) 8L else 4L
                    val offset = alignUp(end, size)
                    end = offset + size
                    CField(name, fieldType, offset)
                }
                m.groupValues[1] to CStruct(alignUp(end, fields.maxOf { if (it.type == Long::class.java) 8L else 4L }), fields)
            }

        val functions: Map<String, CFunction> = buildMap {
            // The include guard-style blocks before the first prototype do not concern exported symbols.
            var onlyOnWindows: Boolean? = null
            val token = Regex("""(?m)^#(ifdef _WIN32|else|endif)|^DCOMP_API\s+(\w+)\s+(\w+)\(([^)]*)\);""")
            for (m in token.findAll(code, code.indexOf("typedef int32_t (*DcompEventCallback)"))) {
                when (m.groupValues[1]) {
                    "ifdef _WIN32" -> onlyOnWindows = true
                    "else" -> onlyOnWindows = false
                    "endif" -> onlyOnWindows = null
                    else -> {
                        val params = m.groupValues[4].split(',').map(String::trim).filter { it.isNotEmpty() && it != "void" }
                        val type = MethodType.methodType(
                            javaType(m.groupValues[2]),
                            params.map { javaType(it.dropLastWhile { c -> c.isLetterOrDigit() || c == '_' }) },
                        )
                        put(m.groupValues[3], CFunction(type, onlyOnWindows))
                    }
                }
            }
        }

        private fun alignUp(value: Long, alignment: Long): Long = (value + alignment - 1) / alignment * alignment

        private fun javaType(cType: String): Class<*> {
            val type = cType.trim()
            return when {
                type.endsWith("*") || type.endsWith("Callback") -> MemorySegment::class.java
                type == "void" -> Void.TYPE
                type == "float" -> Float::class.java
                type == "int32_t" || type == "uint32_t" || type == "DcompResult" -> Int::class.java
                type == "uint64_t" -> Long::class.java
                else -> error("Unmapped C type '$type'")
            }
        }
    }

    private companion object {
        val header: Header by lazy { Header(Files.readString(Path.of("../native/include/dcomp_host.h"))) }
    }
}
