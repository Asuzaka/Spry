package app.fastdoc.viewer

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream

/**
 * A minimal XML element tree for small parts such as slides, layouts and themes, where lookups
 * across parts (placeholders, list styles) are easier on a tree than on a stream. Names are local
 * names without prefixes; only `t` elements keep their text.
 */
class XNode(val name: String, private val attrs: Array<String>?) {
    val children = ArrayList<XNode>(4)
    var text: String? = null

    /** An attribute by exact name, else by local name (so "embed" finds "r:embed"). */
    fun attr(n: String): String? {
        val a = attrs ?: return null
        var i = 0
        while (i < a.size) { if (a[i] == n) return a[i + 1]; i += 2 }
        i = 0
        while (i < a.size) {
            val k = a[i]
            if (k.length > n.length && k.endsWith(n) && k[k.length - n.length - 1] == ':') return a[i + 1]
            i += 2
        }
        return null
    }

    /** A prefixed attribute only, such as `r:id` next to a plain `id`. */
    fun prefixed(n: String): String? {
        val a = attrs ?: return null
        var i = 0
        while (i < a.size) {
            val k = a[i]
            if (k.length > n.length && k.endsWith(n) && k[k.length - n.length - 1] == ':') return a[i + 1]
            i += 2
        }
        return null
    }

    fun int(n: String): Int? = attr(n)?.toIntOrNull()
    fun long(n: String): Long? = attr(n)?.toLongOrNull()
    fun float(n: String): Float? = attr(n)?.toFloatOrNull()
    fun bool(n: String): Boolean? = attr(n)?.let { it == "1" || it == "true" || it == "on" }

    fun child(n: String): XNode? {
        for (c in children) if (c.name == n) return c
        return null
    }

    fun path(vararg names: String): XNode? {
        var cur: XNode = this
        for (n in names) cur = cur.child(n) ?: return null
        return cur
    }

    fun all(n: String): List<XNode> = children.filter { it.name == n }

    fun find(n: String): XNode? {
        for (c in children) {
            if (c.name == n) return c
            c.find(n)?.let { return it }
        }
        return null
    }

    companion object {
        fun parse(input: InputStream): XNode {
            val p = Xml.newPullParser()
            p.setInput(input, null)
            val stack = ArrayList<XNode>()
            var root: XNode? = null
            var ev = p.eventType
            while (ev != XmlPullParser.END_DOCUMENT) {
                when (ev) {
                    XmlPullParser.START_TAG -> {
                        val n = p.attributeCount
                        // The parser may resolve namespaces; keep the prefix so `r:id` and `id` stay apart.
                        val a = if (n == 0) null else Array(n * 2) {
                            val i = it / 2
                            if (it % 2 == 1) p.getAttributeValue(i) else {
                                val pre = p.getAttributePrefix(i)
                                if (pre.isNullOrEmpty()) p.getAttributeName(i) else "$pre:${p.getAttributeName(i)}"
                            }
                        }
                        val node = XNode(p.name.substringAfter(':'), a)
                        if (stack.isEmpty()) root = node else stack.last().children += node
                        stack += node
                    }
                    XmlPullParser.END_TAG -> stack.removeAt(stack.size - 1)
                    XmlPullParser.TEXT -> {
                        val top = stack.lastOrNull()
                        if (top != null && (top.name == "t" || top.name == "tableStyleId")) top.text = (top.text ?: "") + p.text
                    }
                }
                ev = p.next()
            }
            return root ?: throw IllegalStateException("empty XML")
        }
    }
}
