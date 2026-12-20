package dev.composedcomp.harness

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * Minimal zero-AWT PNG encoder for saving BGRA8 client captures from the verification harness.
 */
internal object PngWriter {
    fun writeBgraPng(path: Path, bgra: ByteArray, width: Int, height: Int) {
        require(width > 0 && height > 0) { "Invalid image dimensions ${width}x${height}" }
        require(bgra.size >= width * height * 4) { "Buffer too small" }

        val raw = ByteArray(height * (1 + width * 4))
        var dst = 0
        for (y in 0 until height) {
            raw[dst++] = 0 // filter type None
            val rowOff = y * width * 4
            for (x in 0 until width) {
                val p = rowOff + x * 4
                val b = bgra[p]
                val g = bgra[p + 1]
                val r = bgra[p + 2]
                // Desktop BitBlt capture produces opaque RGB; force alpha=255 for clear PNG viewing
                raw[dst++] = r
                raw[dst++] = g
                raw[dst++] = b
                raw[dst++] = 0xFF.toByte()
            }
        }

        val compressed = deflate(raw)

        val out = ByteArrayOutputStream()
        val dos = DataOutputStream(out)
        // PNG signature
        dos.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))

        // IHDR
        val ihdr = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(width)
                writeInt(height)
                writeByte(8) // bit depth
                writeByte(6) // color type RGBA
                writeByte(0) // compression
                writeByte(0) // filter
                writeByte(0) // interlace
            }
        }.toByteArray()
        writeChunk(dos, "IHDR", ihdr)
        writeChunk(dos, "IDAT", compressed)
        writeChunk(dos, "IEND", ByteArray(0))
        dos.flush()

        path.parent?.let { Files.createDirectories(it) }
        Files.write(path, out.toByteArray())
    }

    private fun deflate(data: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_SPEED)
        deflater.setInput(data)
        deflater.finish()
        val bos = ByteArrayOutputStream(data.size / 2)
        val buf = ByteArray(16384)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            if (n > 0) bos.write(buf, 0, n)
        }
        deflater.end()
        return bos.toByteArray()
    }

    private fun writeChunk(dos: DataOutputStream, type: String, payload: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        dos.writeInt(payload.size)
        dos.write(typeBytes)
        dos.write(payload)
        val crc = CRC32()
        crc.update(typeBytes)
        crc.update(payload)
        dos.writeInt(crc.value.toInt())
    }
}
