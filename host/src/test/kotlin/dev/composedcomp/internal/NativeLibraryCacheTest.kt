package dev.composedcomp.internal

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class NativeLibraryCacheTest {
    @TempDir
    lateinit var cacheDir: Path

    private fun extract(content: String): Path =
        NativeLibraryCache.extract(cacheDir, "linux-x64", "libdcomp_host.so", content.toByteArray())

    @Test
    fun `corrupted cache entry is replaced and no temp file is left behind`() {
        val library = extract("v1")
        Files.writeString(library, "xx")

        assertEquals(library, extract("v1"))
        assertContentEquals("v1".toByteArray(), Files.readAllBytes(library))
        assertEquals(listOf(library), Files.list(library.parent).use { it.toList() })
    }

    @Test
    fun `reusing an old entry protects it from the next cleanup`() {
        val library = extract("v1")
        Files.setLastModifiedTime(library.parent, FileTime.from(Instant.now() - Duration.ofDays(31)))

        extract("v1")
        extract("v2")

        assertContentEquals("v1".toByteArray(), Files.readAllBytes(library))
    }

    @Test
    fun `only versions unused for a month are deleted`() {
        val unused = extract("v1")
        val recent = extract("v2")
        Files.setLastModifiedTime(unused.parent, FileTime.from(Instant.now() - Duration.ofDays(31)))

        val current = extract("v3")

        assertNotEquals(recent, current)
        assertEquals(
            setOf(recent.parent, current.parent),
            Files.list(cacheDir).use { it.toList() }.toSet(),
        )
    }
}
