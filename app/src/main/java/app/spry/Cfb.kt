package app.spry

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Reads streams from a Compound File (the container of old .doc, .xls and .ppt files). Only the
 * top-level streams are listed; embedded objects live in sub-storages and are ignored.
 */
class Cfb(private val ch: FileChannel) {

    private val sectorSize: Int
    private val miniCutoff: Long
    private val fat: IntArray
    private val miniFat: IntArray
    private val rootStart: Int
    private val rootSize: Long
    private val streams = HashMap<String, Pair<Int, Long>>()
    private var miniStream: ByteArray? = null

    init {
        val h = read(0, 512)
        if (h.getLong(0) != SIGNATURE) throw IOException("Not a compound file")
        val shift = h.getShort(0x1E).toInt()
        if (shift != 9 && shift != 12) throw IOException("Bad sector size")
        sectorSize = 1 shl shift
        miniCutoff = h.getInt(0x38).toLong() and 0xFFFFFFFFL
        val nFat = h.getInt(0x2C)
        val firstDir = h.getInt(0x30)
        val firstMiniFat = h.getInt(0x3C)
        val nMiniFat = h.getInt(0x40)
        var difat = h.getInt(0x44)
        val nDifat = h.getInt(0x48)
        if (nFat !in 0..MAX_SECTORS || nMiniFat !in 0..MAX_SECTORS || nDifat !in 0..MAX_SECTORS) throw IOException("Bad header")

        // FAT sector numbers: 109 in the header, the rest in a chain of DIFAT sectors.
        val fatSectors = IntArray(nFat)
        var k = 0
        for (i in 0 until 109) { if (k >= nFat) break; fatSectors[k++] = h.getInt(0x4C + i * 4) }
        var guard = 0
        while (k < nFat && difat >= 0 && guard++ <= nDifat) {
            val b = sector(difat)
            val per = sectorSize / 4 - 1
            for (i in 0 until per) { if (k >= nFat) break; fatSectors[k++] = b.getInt(i * 4) }
            difat = b.getInt(per * 4)
        }
        val per = sectorSize / 4
        fat = IntArray(nFat * per)
        for ((i, s) in fatSectors.withIndex()) {
            val b = sector(s)
            for (j in 0 until per) fat[i * per + j] = b.getInt(j * 4)
        }

        miniFat = if (nMiniFat > 0 && firstMiniFat >= 0) {
            val bytes = chain(firstMiniFat, Long.MAX_VALUE)
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            IntArray(bytes.size / 4) { bb.getInt(it * 4) }
        } else IntArray(0)

        // Directory: walk the root's children (a red-black tree through left/right siblings).
        val dir = ByteBuffer.wrap(chain(firstDir, Long.MAX_VALUE)).order(ByteOrder.LITTLE_ENDIAN)
        val count = dir.capacity() / 128
        rootStart = dir.getInt(0x74)
        rootSize = dir.getLong(0x78).let { if (sectorSize == 512) it and 0xFFFFFFFFL else it }
        val stack = ArrayDeque<Int>()
        dir.getInt(0x4C).takeIf { it in 0 until count }?.let { stack.addLast(it) }
        val seen = HashSet<Int>()
        while (stack.isNotEmpty()) {
            val e = stack.removeLast()
            if (!seen.add(e)) continue
            val o = e * 128
            val nameLen = (dir.getShort(o + 0x40).toInt() / 2 - 1).coerceIn(0, 31)
            val name = String(CharArray(nameLen) { dir.getChar(o + it * 2) })
            val type = dir.get(o + 0x42).toInt()
            val start = dir.getInt(o + 0x74)
            val size = dir.getLong(o + 0x78).let { if (sectorSize == 512) it and 0xFFFFFFFFL else it }
            if (type == 2) streams[name] = start to size
            dir.getInt(o + 0x44).takeIf { it in 0 until count }?.let { stack.addLast(it) }
            dir.getInt(o + 0x48).takeIf { it in 0 until count }?.let { stack.addLast(it) }
        }
    }

    fun has(name: String) = streams.containsKey(name)

    /** The whole stream, or null when there is none by that name. */
    fun stream(name: String): ByteArray? {
        val (start, size) = streams[name] ?: return null
        if (size > MAX_STREAM) throw IOException("Stream too large")
        if (size < miniCutoff) {
            val mini = miniStream ?: chain(rootStart, rootSize).also { miniStream = it }
            val out = ByteArray(size.toInt())
            var s = start
            var pos = 0
            var guard = 0
            while (pos < out.size && s >= 0 && s < miniFat.size + 1 && guard++ < 1_000_000) {
                val off = s * MINI
                val n = minOf(MINI, out.size - pos, mini.size - off)
                if (n <= 0) break
                System.arraycopy(mini, off, out, pos, n)
                pos += n
                s = if (s < miniFat.size) miniFat[s] else -1
            }
            return out
        }
        return chain(start, size)
    }

    /** Follows a FAT chain from [start], reading at most [limit] bytes. */
    private fun chain(start: Int, limit: Long): ByteArray {
        val parts = ArrayList<ByteArray>()
        var total = 0L
        var s = start
        var guard = 0
        while (s >= 0 && s < fat.size.coerceAtLeast(1) && total < limit && guard++ < fat.size + 1) {
            val n = minOf(sectorSize.toLong(), limit - total).toInt()
            val bb = read((s + 1L) * sectorSize, n)
            parts += bb.array()
            total += n
            s = if (s < fat.size) fat[s] else -1
        }
        val out = ByteArray(total.toInt())
        var p = 0
        for (b in parts) { System.arraycopy(b, 0, out, p, b.size); p += b.size }
        return out
    }

    private fun sector(s: Int): ByteBuffer = read((s + 1L) * sectorSize, sectorSize)

    private fun read(pos: Long, n: Int): ByteBuffer {
        val b = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
        while (b.hasRemaining()) if (ch.read(b, pos + b.position()) <= 0) break
        // A truncated file reads as zeros rather than failing outright.
        b.clear()
        return b
    }

    private companion object {
        const val SIGNATURE = -0x1ee54e5e1fee3030L // D0 CF 11 E0 A1 B1 1A E1, little-endian
        const val MINI = 64
        const val MAX_SECTORS = 1 shl 22
        const val MAX_STREAM = 512L shl 20
    }
}
