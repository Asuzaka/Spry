package app.fastdoc.viewer

import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/**
 * Minimal zip reader over a file channel: reads the central directory once, then streams single
 * entries with positional reads. No copy of the file and no path needed, which matters because
 * shared files often arrive as a bare file descriptor.
 */
class ZipReader(private val ch: FileChannel) {

    private class Entry(val method: Int, val compSize: Long, val localOffset: Long)

    private val entries = HashMap<String, Entry>()
    val names: Set<String> get() = entries.keys

    init {
        val size = ch.size()
        val tailLen = minOf(size, 65_557L).toInt()
        val tail = readAt(size - tailLen, tailLen)
        var eocd = -1
        for (i in tailLen - 22 downTo 0) {
            if (tail.getInt(i) == 0x06054b50) { eocd = i; break }
        }
        if (eocd < 0) throw IOException("Not a zip file")
        val cdSize = tail.getInt(eocd + 12).toLong() and 0xFFFFFFFFL
        val cdOffset = tail.getInt(eocd + 16).toLong() and 0xFFFFFFFFL
        if (cdOffset + cdSize > size) throw IOException("Bad zip directory")
        val cd = readAt(cdOffset, cdSize.toInt())
        var p = 0
        while (p + 46 <= cdSize && cd.getInt(p) == 0x02014b50) {
            val method = cd.getShort(p + 10).toInt() and 0xFFFF
            val compSize = cd.getInt(p + 20).toLong() and 0xFFFFFFFFL
            val nameLen = cd.getShort(p + 28).toInt() and 0xFFFF
            val extraLen = cd.getShort(p + 30).toInt() and 0xFFFF
            val commentLen = cd.getShort(p + 32).toInt() and 0xFFFF
            val local = cd.getInt(p + 42).toLong() and 0xFFFFFFFFL
            val nameBytes = ByteArray(nameLen)
            cd.position(p + 46); cd.get(nameBytes)
            val name = String(nameBytes, Charsets.UTF_8).replace('\\', '/')
            entries[name] = Entry(method, compSize, local)
            entries.putIfAbsent(name.lowercase(), Entry(method, compSize, local))
            p += 46 + nameLen + extraLen + commentLen
        }
    }

    fun has(name: String) = entries.containsKey(name) || entries.containsKey(name.lowercase())

    fun open(name: String): InputStream? {
        val e = entries[name] ?: entries[name.lowercase()] ?: return null
        val header = readAt(e.localOffset, 30)
        if (header.getInt(0) != 0x04034b50) throw IOException("Bad zip entry $name")
        val nameLen = header.getShort(26).toInt() and 0xFFFF
        val extraLen = header.getShort(28).toInt() and 0xFFFF
        val raw = RangeStream(ch, e.localOffset + 30 + nameLen + extraLen, e.compSize)
        return when (e.method) {
            0 -> raw
            8 -> InflaterInputStream(raw, Inflater(true), 64 * 1024)
            else -> throw IOException("Unsupported zip method ${e.method}")
        }
    }

    private fun readAt(pos: Long, len: Int): ByteBuffer {
        val buf = ByteBuffer.allocate(len).order(ByteOrder.LITTLE_ENDIAN)
        var at = pos
        while (buf.hasRemaining()) {
            val n = ch.read(buf, at)
            if (n < 0) throw IOException("Unexpected end of file")
            at += n
        }
        buf.flip()
        return buf
    }

    /** Reads [len] bytes from [start], then one extra zero byte that a raw Inflater needs. */
    private class RangeStream(private val ch: FileChannel, start: Long, len: Long) : InputStream() {
        private var pos = start
        private val end = start + len
        private var dummySent = false

        override fun read(): Int {
            val b = ByteArray(1)
            return if (read(b, 0, 1) <= 0) -1 else b[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (pos >= end) {
                if (dummySent) return -1
                dummySent = true
                b[off] = 0
                return 1
            }
            val n = ch.read(ByteBuffer.wrap(b, off, minOf(len.toLong(), end - pos).toInt()), pos)
            if (n <= 0) return -1
            pos += n
            return n
        }
    }
}
