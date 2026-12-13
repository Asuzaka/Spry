package app.fastdoc.viewer

import com.artifex.mupdf.fitz.DisplayList
import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.Rect
import com.artifex.mupdf.fitz.SeekableInputStream
import com.artifex.mupdf.fitz.SeekableStream
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * A document opened in MuPDF (PDF, and for now DOCX/PPTX/EPUB/text). Every call must come from
 * the single MuPDF worker thread. The [FileSource] stays owned by the caller.
 */
class DocSession private constructor(val doc: Document) : Closeable {

    /** Office, EPUB and text files have no fixed pages: lay them out on A4 before counting pages. */
    fun prepareLayout() {
        if (doc.isReflowable) doc.layout(595f, 842f, 11f)
    }

    fun pageBounds(index: Int): Rect {
        val page = doc.loadPage(index)
        try {
            return page.bounds
        } finally {
            page.destroy()
        }
    }

    /** Parses a page once; the list can then be drawn at any zoom and for any tile. */
    fun displayList(index: Int): Pair<DisplayList, Rect> {
        val page = doc.loadPage(index)
        try {
            return page.toDisplayList() to page.bounds
        } finally {
            page.destroy()
        }
    }

    override fun close() = doc.destroy()

    companion object {
        fun open(src: FileSource): DocSession =
            DocSession(Document.openDocument(ChannelStream(src.channel), src.magic))
    }
}

/** Lets MuPDF read straight from a file channel, so no seekable copy is needed for regular files. */
private class ChannelStream(private val ch: FileChannel) : SeekableInputStream {
    override fun read(buf: ByteArray): Int = ch.read(ByteBuffer.wrap(buf))

    override fun seek(offset: Long, whence: Int): Long {
        val target = when (whence) {
            SeekableStream.SEEK_SET -> offset
            SeekableStream.SEEK_CUR -> ch.position() + offset
            SeekableStream.SEEK_END -> ch.size() + offset
            else -> throw IOException("Bad whence $whence")
        }
        ch.position(target)
        return target
    }

    override fun position(): Long = ch.position()
}
