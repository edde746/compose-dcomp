package dev.composedcomp.harness

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A registry value as stored: its `REG_*` type and its data, byte for byte. */
internal class RegistryValue(val type: Int, val data: ByteArray) {
    val isDword: Boolean get() = type == Win32Registry.REG_DWORD && data.size == 4

    /** The REG_DWORD's number; only for [isDword]. */
    val dword: Int get() = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).getInt()

    override fun equals(other: Any?): Boolean = other is RegistryValue && other.type == type && other.data.contentEquals(data)

    override fun hashCode(): Int = 31 * type + data.contentHashCode()

    override fun toString(): String = when {
        isDword -> "REG_DWORD 0x%x".format(dword)
        type == Win32Registry.REG_SZ || type == Win32Registry.REG_EXPAND_SZ ->
            "${typeName(type)} \"${String(data, Charsets.UTF_16LE).trimEnd('\u0000')}\""
        else -> "${typeName(type)} [${data.joinToString(" ") { "%02x".format(it) }}]"
    }

    companion object {
        fun dword(value: Int): RegistryValue =
            RegistryValue(Win32Registry.REG_DWORD, ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array())

        /** [toString]'s inverse for [Win32Registry]'s journal: `<type> <hex data>`. */
        fun parse(line: String): RegistryValue {
            val parts = line.trim().split(' ')
            require(parts.size in 1..2) { "not a registry value: '$line'" }
            val type = requireNotNull(parts[0].toIntOrNull()) { "not a registry value: '$line'" }
            val hex = parts.getOrElse(1) { "" }
            require(hex.length % 2 == 0 && hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) { "not a registry value: '$line'" }
            return RegistryValue(type, ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() })
        }

        private fun typeName(type: Int): String = when (type) {
            Win32Registry.REG_NONE -> "REG_NONE"
            Win32Registry.REG_SZ -> "REG_SZ"
            Win32Registry.REG_EXPAND_SZ -> "REG_EXPAND_SZ"
            Win32Registry.REG_BINARY -> "REG_BINARY"
            Win32Registry.REG_DWORD -> "REG_DWORD"
            Win32Registry.REG_MULTI_SZ -> "REG_MULTI_SZ"
            Win32Registry.REG_QWORD -> "REG_QWORD"
            else -> "type $type"
        }
    }

    /** One line: `<type> <hex data>`. */
    fun serialize(): String = "$type ${data.joinToString("") { "%02x".format(it) }}".trimEnd()
}

/** A registry call that didn't succeed: the Win32 status it returned. */
internal class RegistryException(message: String, val status: Int) : RuntimeException("$message (Win32 error $status)")

/**
 * The current user's registry values, typed: a value is read with its `REG_*` type and raw data, so a value that is
 * there in an unexpected type is told apart from one that isn't there, and any other failure throws. Writes put back a
 * type and data exactly.
 */
internal object Win32Registry {
    const val REG_NONE = 0
    const val REG_SZ = 1
    const val REG_EXPAND_SZ = 2
    const val REG_BINARY = 3
    const val REG_DWORD = 4
    const val REG_MULTI_SZ = 7
    const val REG_QWORD = 11

    private const val HKEY_CURRENT_USER = -0x7FFFFFFFL // (HKEY)(LONG)0x80000001, sign-extended
    private const val KEY_QUERY_VALUE = 0x0001
    private const val KEY_SET_VALUE = 0x0002
    private const val ERROR_SUCCESS = 0
    private const val ERROR_FILE_NOT_FOUND = 2
    private const val ERROR_MORE_DATA = 234

    private val linker = Linker.nativeLinker()
    private val advapi32: SymbolLookup by lazy { SymbolLookup.libraryLookup("advapi32.dll", Arena.global()) }

    private fun downcall(name: String, desc: FunctionDescriptor): Lazy<MethodHandle> =
        lazy { linker.downcallHandle(advapi32.find(name).orElseThrow(), desc) }

    private val mhRegOpenKeyExW by downcall(
        "RegOpenKeyExW",
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS),
    )
    private val mhRegQueryValueExW by downcall(
        "RegQueryValueExW",
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
    )
    private val mhRegSetValueExW by downcall(
        "RegSetValueExW",
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT),
    )
    private val mhRegDeleteValueW by downcall(
        "RegDeleteValueW",
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS),
    )
    private val mhRegCloseKey by downcall("RegCloseKey", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG))

    /** HKCU\[subKey]'s value [name]: null when the key holds no such value; throws when the key is missing or unreadable. */
    fun read(subKey: String, name: String): RegistryValue? =
        withKey(subKey, KEY_QUERY_VALUE) { arena, key -> query(arena, key, name, "HKCU\\$subKey\\$name") }

    private fun query(arena: Arena, key: Long, name: String, path: String): RegistryValue? {
        val valueName = arena.allocateFrom(name, Charsets.UTF_16LE)
        val type = arena.allocate(ValueLayout.JAVA_INT)
        val size = arena.allocate(ValueLayout.JAVA_INT)
        while (true) {
            var status = mhRegQueryValueExW.invokeExact(key, valueName, MemorySegment.NULL, type, MemorySegment.NULL, size) as Int
            if (status == ERROR_FILE_NOT_FOUND) return null
            if (status != ERROR_SUCCESS) throw RegistryException("can't read $path's size", status)
            val bytes = size.get(ValueLayout.JAVA_INT, 0L)
            val data = if (bytes > 0) arena.allocate(bytes.toLong()) else MemorySegment.NULL
            status = mhRegQueryValueExW.invokeExact(key, valueName, MemorySegment.NULL, type, data, size) as Int
            when (status) {
                ERROR_SUCCESS -> {
                    val read = size.get(ValueLayout.JAVA_INT, 0L)
                    val stored = if (read > 0) data.asSlice(0L, read.toLong()).toArray(ValueLayout.JAVA_BYTE) else ByteArray(0)
                    return RegistryValue(type.get(ValueLayout.JAVA_INT, 0L), stored)
                }
                ERROR_MORE_DATA -> continue // it grew between the two reads
                ERROR_FILE_NOT_FOUND -> return null // deleted between the two reads
                else -> throw RegistryException("can't read $path", status)
            }
        }
    }

    /** Sets HKCU\[subKey]'s value [name] to [value]: that type and data, or no value for null. Checks it reads back so. */
    fun set(subKey: String, name: String, value: RegistryValue?) {
        withKey(subKey, KEY_SET_VALUE) { arena, key ->
            val valueName = arena.allocateFrom(name, Charsets.UTF_16LE)
            val status = if (value == null) {
                (mhRegDeleteValueW.invokeExact(key, valueName) as Int).takeUnless { it == ERROR_FILE_NOT_FOUND } ?: ERROR_SUCCESS
            } else {
                val data = if (value.data.isEmpty()) MemorySegment.NULL else arena.allocateFrom(ValueLayout.JAVA_BYTE, *value.data)
                mhRegSetValueExW.invokeExact(key, valueName, 0, value.type, data, value.data.size) as Int
            }
            if (status != ERROR_SUCCESS) throw RegistryException("can't set HKCU\\$subKey\\$name to ${value ?: "unset"}", status)
        }
        val now = read(subKey, name)
        check(now == value) { "HKCU\\$subKey\\$name reads ${now ?: "unset"} after setting it to ${value ?: "unset"}" }
    }

    private inline fun <T> withKey(subKey: String, access: Int, block: (Arena, Long) -> T): T = Arena.ofConfined().use { arena ->
        val out = arena.allocate(ValueLayout.JAVA_LONG)
        val status = mhRegOpenKeyExW.invokeExact(HKEY_CURRENT_USER, arena.allocateFrom(subKey, Charsets.UTF_16LE), 0, access, out) as Int
        if (status != ERROR_SUCCESS) throw RegistryException("can't open HKCU\\$subKey", status)
        val key = out.get(ValueLayout.JAVA_LONG, 0L)
        try {
            block(arena, key)
        } finally {
            mhRegCloseKey.invokeExact(key) as Int
        }
    }
}
