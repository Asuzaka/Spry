package app.spry

import android.graphics.Bitmap
import android.graphics.BitmapFactory

/** Pictures stored as OfficeArt records, the drawing format of old Word and PowerPoint files. */
object OfficeArt {

    private fun u8(b: ByteArray, p: Int) = if (p in b.indices) b[p].toInt() and 0xFF else 0
    private fun u16(b: ByteArray, p: Int) = u8(b, p) or (u8(b, p + 1) shl 8)
    private fun i32(b: ByteArray, p: Int) = u16(b, p) or (u16(b, p + 2) shl 16)

    /**
     * Walks the records from [start] to [end] for the first bitmap picture and returns its bytes
     * with the offset they start at. Metafile pictures (WMF, EMF, PICT) are skipped: Android can't draw them.
     */
    fun findBitmap(d: ByteArray, start: Int, end: Int, depth: Int = 0): Pair<ByteArray, Int>? {
        var p = start
        while (p + 8 <= end && depth < 8) {
            val verInst = u16(d, p)
            val type = u16(d, p + 2)
            val len = i32(d, p + 4)
            val body = p + 8
            if (len < 0 || body + len > d.size) return null
            val inst = verInst ushr 4
            when {
                verInst and 0xF == 0xF -> findBitmap(d, body, body + len, depth + 1)?.let { return it }
                type == 0xF007 -> { // a picture's entry in the store, sometimes with the picture inside
                    val cbName = u8(d, body + 33)
                    findBitmap(d, body + 36 + cbName, body + len, depth + 1)?.let { return it }
                }
                type in 0xF01D..0xF01F || type == 0xF029 || type == 0xF02A -> {
                    val uids = if (inst and 1 != 0) 32 else 16
                    val at = body + uids + 1
                    if (type == 0xF01F) return dibToBmp(d, at, body + len)?.let { it to 0 }
                    return d to at
                }
            }
            p = body + len
        }
        return null
    }

    /** A DIB has no file header; BitmapFactory needs one. */
    private fun dibToBmp(d: ByteArray, at: Int, end: Int): ByteArray? {
        val n = end - at
        if (n <= 40) return null
        val headerSize = i32(d, at)
        val bpp = u16(d, at + 14)
        val colors = i32(d, at + 32).let { if (it == 0 && bpp <= 8) 1 shl bpp else it }
        val out = ByteArray(14 + n)
        out[0] = 'B'.code.toByte(); out[1] = 'M'.code.toByte()
        fun put(p: Int, v: Int) { for (k in 0 until 4) out[p + k] = (v ushr (8 * k)).toByte() }
        put(2, out.size)
        put(10, 14 + headerSize + colors * 4)
        System.arraycopy(d, at, out, 14, n)
        return out
    }

    /** Decodes the image starting at [at], sampled down to about [width] pixels wide. */
    fun decode(d: ByteArray, at: Int, width: Int): Bitmap? {
        val len = d.size - at
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(d, at, len, o)
        if (o.outWidth <= 0) return null
        var sample = 1
        while (o.outWidth / (sample * 2) >= width || o.outWidth.toLong() * o.outHeight / (sample.toLong() * sample) > 4_000_000L) sample *= 2
        return BitmapFactory.decodeByteArray(d, at, len, BitmapFactory.Options().apply { inSampleSize = sample })
    }
}
