package app.spry

/** Numbers and bullets for list labels, shared by the Word readers. */
object ListLabels {
    fun bullet(text: String, font: String?): String {
        if (text.isEmpty()) return "•"
        val ch = text[0]
        if (ch == 'o' && font?.contains("Courier", true) == true) return "◦"
        if (ch.code in 0xF000..0xF0FF || font?.let { it.contains("Symbol", true) || it.contains("Wingdings", true) } == true) {
            return when (ch.code and 0xFF) {
                0xA7 -> "▪"; 0xD8 -> "➢"; 0xFC -> "✓"; 0x76 -> "❖"; 0x6E -> "■"; 0x71 -> "❑"; 0xA8 -> "□"
                0x2D -> "–"; 0x6F -> "◦"
                else -> "•"
            }
        }
        return text
    }

    fun roman(n0: Int): String {
        if (n0 <= 0 || n0 > 3999) return n0.toString()
        val v = intArrayOf(1000, 900, 500, 400, 100, 90, 50, 40, 10, 9, 5, 4, 1)
        val s = arrayOf("M", "CM", "D", "CD", "C", "XC", "L", "XL", "X", "IX", "V", "IV", "I")
        var n = n0
        val sb = StringBuilder()
        for (k in v.indices) while (n >= v[k]) { sb.append(s[k]); n -= v[k] }
        return sb.toString()
    }

    /** Word repeats the letter: a..z, aa..zz, aaa... */
    fun letters(n: Int, alphabet: String): String {
        if (n <= 0) return n.toString()
        val ch = alphabet[(n - 1) % alphabet.length]
        return ch.toString().repeat((n - 1) / alphabet.length + 1)
    }
}
