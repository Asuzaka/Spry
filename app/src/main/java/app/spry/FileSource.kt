package app.spry

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.zip.CRC32

enum class Kind { PDF, DOCX, XLSX, PPTX, EPUB, CSV, DOC, XLS, PPT, OTHER }

class UnsupportedFormatException(message: String) : IOException(message)

/**
 * The shared file, opened once: a seekable channel, what kind of document it really is (from its
 * bytes, not the sender's claims), and a content fingerprint for remembering the reading position.
 */
class FileSource private constructor(
    val channel: FileChannel,
    private val resources: List<Closeable>,
    /** "fd" when the sender's file is read in place, "copy" when it had to be copied to cache. */
    val access: String,
    val name: String?,
    val kind: Kind,
    /** The type hint MuPDF uses to pick its handler. */
    val magic: String,
    val fingerprint: String,
    /** The zip directory, for Office Open XML and EPUB files. */
    val zip: ZipReader?,
    /** The compound-file directory, for old .doc, .xls and .ppt files. */
    val cfb: Cfb?,
) : Closeable {

    override fun close() {
        resources.forEach { runCatching { it.close() } }
    }

    companion object {
        fun open(cr: ContentResolver, uri: Uri, intentType: String?, cacheDir: File): FileSource {
            val opened = mutableListOf<Closeable>()
            try {
                val pfd = cr.openFileDescriptor(uri, "r") ?: throw IOException("No file descriptor for $uri")
                opened += pfd
                val channel: FileChannel
                val access: String
                if (isRegularFile(pfd)) {
                    channel = FileInputStream(pfd.fileDescriptor).channel.also { opened += it }
                    access = "fd"
                } else {
                    // A pipe or socket can't be seeked, so copy it to cache once.
                    val copy = File(cacheDir, "incoming.bin")
                    cr.openInputStream(uri)?.use { input -> copy.outputStream().use { input.copyTo(it, 1 shl 16) } }
                        ?: throw IOException("No input stream for $uri")
                    channel = RandomAccessFile(copy, "r").channel.also { opened += it }
                    // The open channel keeps the data readable; no copy of the document stays behind.
                    copy.delete()
                    access = "copy"
                }
                if (channel.size() == 0L) throw IOException("Empty file")

                val type = intentType?.lowercase()?.takeIf { it != "application/octet-stream" && it != "*/*" }
                val head = ByteArray(8)
                val n = channel.read(ByteBuffer.wrap(head), 0)
                fun starts(vararg b: Int) = n >= b.size && b.indices.all { head[it] == b[it].toByte() }
                val known = starts(0x25, 0x50, 0x44, 0x46) || starts(0xD0, 0xCF, 0x11, 0xE0) || starts(0x50, 0x4B, 0x03, 0x04)
                // Asking the sender for the name costs a round trip: only plain text needs it.
                val name = if (known) null else displayName(cr, uri)
                val ext = name?.substringAfterLast('.', "")?.lowercase()?.takeIf { it.isNotEmpty() }

                var zip: ZipReader? = null
                var cfb: Cfb? = null
                val kind = when {
                    starts(0x25, 0x50, 0x44, 0x46) -> Kind.PDF // %PDF
                    starts(0xD0, 0xCF, 0x11, 0xE0) -> { // compound file: .doc/.xls/.ppt
                        val c = Cfb(channel)
                        cfb = c
                        when {
                            // A password-protected .docx/.xlsx/.pptx is wrapped in a compound file.
                            c.has("EncryptionInfo") || c.has("EncryptedPackage") -> throw ProtectedFileException()
                            c.has("Workbook") || c.has("Book") -> Kind.XLS
                            c.has("WordDocument") -> Kind.DOC
                            c.has("PowerPoint Document") -> Kind.PPT
                            else -> throw UnsupportedFormatException("compound file")
                        }
                    }
                    starts(0x50, 0x4B, 0x03, 0x04) -> {
                        zip = runCatching { ZipReader(channel) }.getOrNull()
                        zipKind(zip)
                    }
                    ext == "csv" || ext == "tsv" || type in CSV_TYPES -> Kind.CSV
                    else -> Kind.OTHER
                }
                val magic = when (kind) {
                    Kind.PDF -> "application/pdf"
                    Kind.DOCX -> "docx"
                    Kind.XLSX -> "xlsx"
                    Kind.PPTX -> "pptx"
                    Kind.EPUB -> "epub"
                    else -> ext ?: type ?: "application/pdf"
                }
                return FileSource(channel, opened, access, name, kind, magic, fingerprint(channel), zip, cfb)
            } catch (t: Throwable) {
                opened.forEach { runCatching { it.close() } }
                throw t
            }
        }

        private val CSV_TYPES = setOf(
            "text/csv", "text/comma-separated-values", "text/tab-separated-values", "text/x-csv", "application/csv",
        )

        private fun zipKind(zip: ZipReader?): Kind = when {
            zip == null -> Kind.OTHER
            zip.has("xl/workbook.xml") -> Kind.XLSX
            zip.has("word/document.xml") -> Kind.DOCX
            zip.has("ppt/presentation.xml") -> Kind.PPTX
            zip.has("META-INF/container.xml") -> Kind.EPUB
            else -> Kind.OTHER
        }

        private fun isRegularFile(pfd: ParcelFileDescriptor): Boolean =
            runCatching { OsConstants.S_ISREG(Os.fstat(pfd.fileDescriptor).st_mode) }.getOrDefault(false)

        private fun displayName(cr: ContentResolver, uri: Uri): String? {
            if (uri.scheme == ContentResolver.SCHEME_FILE) return uri.lastPathSegment
            return runCatching {
                cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull()
        }

        /** Size plus checksums of the first and last 64 KB: cheap, and stable across re-sends. */
        private fun fingerprint(ch: FileChannel): String {
            val size = ch.size()
            val chunk = 64 * 1024
            val crc = CRC32()
            fun add(pos: Long) {
                val buf = ByteBuffer.allocate(minOf(chunk.toLong(), size - pos).toInt())
                while (buf.hasRemaining()) if (ch.read(buf, pos + buf.position()) <= 0) break
                crc.update(buf.array(), 0, buf.position())
            }
            add(0)
            if (size > chunk) add(maxOf(chunk.toLong(), size - chunk))
            return "%d-%08x".format(size, crc.value)
        }
    }
}
