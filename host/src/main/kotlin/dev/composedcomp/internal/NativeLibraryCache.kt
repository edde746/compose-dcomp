package dev.composedcomp.internal

import java.io.IOException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant

/** Extracts the packaged native library into a per-user, content-addressed cache directory. */
internal object NativeLibraryCache {
    private val STALE_AFTER: Duration = Duration.ofDays(30)
    private const val MAX_ATTEMPTS = 3

    fun extract(cacheDir: Path, archTag: String, libName: String, bytes: ByteArray): Path {
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }.take(16)
        val dir = cacheDir.resolve("$archTag-$sha")
        val library = dir.resolve(libName)
        // Another process that judged this directory stale just before the touch may still delete it. The touch
        // stops later cleanups, so extracting again settles it.
        repeat(MAX_ATTEMPTS) {
            try {
                createAndTouch(dir)
                extractInto(dir, library, bytes)
                deleteStaleSiblings(dir)
                if (Files.isRegularFile(library)) return library
            } catch (_: NoSuchFileException) {
            }
        }
        throw NoSuchFileException(library.toString(), null, "deleted repeatedly while being extracted")
    }

    private fun createAndTouch(dir: Path) {
        if ("posix" in dir.fileSystem.supportedFileAttributeViews()) {
            Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        } else {
            Files.createDirectories(dir)
        }
        Files.setLastModifiedTime(dir, FileTime.from(Instant.now()))
    }

    private fun extractInto(dir: Path, library: Path, bytes: ByteArray) {
        if (hasContent(library, bytes)) return
        val tmp = Files.createTempFile(dir, "dcomp_host_", ".tmp")
        try {
            Files.write(tmp, bytes)
            Files.move(tmp, library, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: FileSystemException) {
            // Windows refuses to replace a loaded DLL: another process may have extracted and loaded it first.
            if (!hasContent(library, bytes)) throw e
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    private fun hasContent(file: Path, bytes: ByteArray): Boolean =
        Files.isRegularFile(file) && Files.readAllBytes(file).contentEquals(bytes)

    /** Every launch touches its own directory, so old ones belong to versions no installed app still uses. */
    private fun deleteStaleSiblings(current: Path) {
        try {
            val cutoff = FileTime.from(Instant.now() - STALE_AFTER)
            Files.newDirectoryStream(current.parent).use { siblings ->
                for (dir in siblings) {
                    if (Files.isDirectory(dir) && Files.getLastModifiedTime(dir) < cutoff) deleteDirectory(dir)
                }
            }
        } catch (_: IOException) {
            // Cleanup is best effort: a library still loaded by a running process cannot be deleted on Windows.
        }
    }

    private fun deleteDirectory(dir: Path) {
        Files.newDirectoryStream(dir).use { files -> files.forEach(Files::delete) }
        Files.delete(dir)
    }
}
