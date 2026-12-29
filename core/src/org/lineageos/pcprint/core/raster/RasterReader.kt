package org.lineageos.pcprint.core.raster

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.nio.ByteBuffer
import org.lineageos.pcprint.core.ipp.DocumentFormat
import org.lineageos.pcprint.core.ipp.Quality
import org.lineageos.pcprint.core.ipp.SheetBack
import org.lineageos.pcprint.core.ipp.Sides

/** A raster this side cannot rewrite: only 8-bit gray and 8-bit sRGB pages are read. */
class UnsupportedRasterException(message: String) : IOException(message)

/** Reads a raster stream page by page; rows come out as 8-bit gray or sRGB, as the page says. */
interface RasterReader {
    /** The page count the stream announces, 0 when it does not say. */
    val pageCount: Int

    /** The next page's header, or null after the last page. */
    fun nextPage(): RasterPage?

    /** The page's next row into [row], bytesPerLine long. */
    fun readRow(row: ByteArray)
}

/**
 * Undoes the run-length compression of PWG raster and Apple raster (see RowCompressor): a line repeat
 * count, then runs. 128 fills the rest of the line with white (Apple raster; harmless for PWG).
 */
class RowDecoder(private val input: InputStream) {
    private var line = ByteArray(0)
    private var bytesPerPixel = 1
    private var repeats = 0

    fun start(bytesPerLine: Int, bytesPerPixel: Int) {
        line = ByteArray(bytesPerLine)
        this.bytesPerPixel = bytesPerPixel
        repeats = 0
    }

    fun next(out: ByteArray) {
        if (repeats == 0) {
            repeats = readByte() + 1
            decodeLine()
        }
        repeats--
        System.arraycopy(line, 0, out, 0, line.size)
    }

    private fun decodeLine() {
        var position = 0
        while (position < line.size) {
            val code = readByte()
            position = when {
                code == FILL -> fillWhite(position)
                code < FILL -> repeatPixel(position, code + 1)
                else -> copyPixels(position, LITERAL_BASE - code)
            }
        }
    }

    private fun fillWhite(position: Int): Int {
        line.fill(WHITE, position, line.size)
        return line.size
    }

    private fun repeatPixel(position: Int, count: Int): Int {
        val end = endOf(position, count)
        readFully(position, bytesPerPixel)
        var at = position + bytesPerPixel
        while (at < end) {
            System.arraycopy(line, position, line, at, bytesPerPixel)
            at += bytesPerPixel
        }
        return end
    }

    private fun copyPixels(position: Int, count: Int): Int {
        val end = endOf(position, count)
        readFully(position, end - position)
        return end
    }

    private fun endOf(position: Int, count: Int): Int {
        val end = position + count * bytesPerPixel
        if (end > line.size) throw IOException("raster row too long")
        return end
    }

    private fun readByte(): Int {
        val b = input.read()
        if (b < 0) throw IOException("raster ends early")
        return b
    }

    private fun readFully(offset: Int, length: Int) {
        var done = 0
        while (done < length) {
            val n = input.read(line, offset + done, length - done)
            if (n < 0) throw IOException("raster ends early")
            done += n
        }
    }

    private companion object {
        const val FILL = 128
        const val LITERAL_BASE = 257
        const val WHITE = 0xff.toByte()
    }
}

/** Fixed parts of a raster stream. */
internal object RasterInput {
    const val MAX_SIDE = 100_000

    fun requireMagic(input: InputStream, magic: ByteArray) {
        val head = ByteArray(magic.size)
        if (!readHeader(input, head) || !head.contentEquals(magic)) throw IOException("not a raster stream")
    }

    /** Fills [header]; false at the end of the stream before its first byte. */
    fun readHeader(input: InputStream, header: ByteArray): Boolean {
        val first = input.read()
        if (first < 0) return false
        header[0] = first.toByte()
        var done = 1
        while (done < header.size) {
            val n = input.read(header, done, header.size - done)
            if (n < 0) throw IOException("raster header ends early")
            done += n
        }
        return true
    }

    fun requireSize(width: Int, height: Int, dpi: Int) {
        if (width !in 1..MAX_SIDE || height !in 1..MAX_SIDE || dpi !in 1..MAX_SIDE) throw IOException("bad raster page size")
    }

    /** print-quality of a page header: 0 means the default. */
    fun qualityOf(value: Int): Int = value.takeIf { it in Quality.DRAFT..Quality.HIGH } ?: Quality.NORMAL
}

/** PWG raster (PWG 5102.4), 8-bit gray (sgray_8) and sRGB (srgb_8) pages. */
class PwgRasterReader(private val input: InputStream) : RasterReader {
    private val rows = RowDecoder(input)
    private var announced = 0
    override val pageCount: Int get() = announced

    init {
        RasterInput.requireMagic(input, MAGIC)
    }

    override fun nextPage(): RasterPage? {
        val header = ByteArray(PwgRasterWriter.HEADER_SIZE)
        if (!RasterInput.readHeader(input, header)) return null
        val b = ByteBuffer.wrap(header)
        val bitsPerPixel = b.getInt(388)
        val space = b.getInt(400)
        val isColor = bitsPerPixel == 24 && space in RGB_SPACES
        val isGray = bitsPerPixel == 8 && space in GRAY_SPACES
        if (b.getInt(384) != 8 || !(isColor || isGray)) throw UnsupportedRasterException("PWG raster of $bitsPerPixel bits, color space $space")
        val width = b.getInt(372)
        val height = b.getInt(376)
        val dpi = b.getInt(276)
        RasterInput.requireSize(width, height, dpi)
        if (b.getInt(392) != width * bitsPerPixel / 8) throw IOException("bad raster line length")
        announced = b.getInt(452).coerceAtLeast(0)
        val page = RasterPage(
            width = width,
            height = height,
            dpi = dpi,
            isColor = isColor,
            sides = sidesOf(b.getInt(272) != 0, b.getInt(368) != 0),
            quality = RasterInput.qualityOf(b.getInt(484)),
            mediaName = textAt(header, MEDIA_NAME_OFFSET),
        )
        rows.start(page.bytesPerLine, page.bytesPerPixel)
        return page
    }

    override fun readRow(row: ByteArray) = rows.next(row)

    private fun sidesOf(isDuplex: Boolean, isTumble: Boolean): String {
        if (!isDuplex) return Sides.ONE
        return if (isTumble) Sides.SHORT_EDGE else Sides.LONG_EDGE
    }

    private fun textAt(header: ByteArray, offset: Int): String {
        val end = (offset until offset + TEXT_FIELD).firstOrNull { header[it] == 0.toByte() } ?: (offset + TEXT_FIELD)
        return String(header, offset, end - offset, Charsets.US_ASCII)
    }

    private companion object {
        val MAGIC = "RaS2".toByteArray(Charsets.US_ASCII)
        const val MEDIA_NAME_OFFSET = 1732
        const val TEXT_FIELD = 64

        /** cupsColorSpace values: sGray, and sRGB, RGB and Adobe RGB (all sent as sRGB rows). */
        val GRAY_SPACES = setOf(18)
        val RGB_SPACES = setOf(19, 1, 20)
    }
}

/** Apple raster ("UNIRAST"), 8-bit gray and 24-bit sRGB pages. */
class UrfReader(private val input: InputStream) : RasterReader {
    private val rows = RowDecoder(input)
    private var pagesRead = 0
    override val pageCount: Int

    init {
        RasterInput.requireMagic(input, MAGIC)
        val count = ByteArray(4)
        if (!RasterInput.readHeader(input, count)) throw IOException("raster header ends early")
        pageCount = ByteBuffer.wrap(count).int.coerceAtLeast(0)
    }

    override fun nextPage(): RasterPage? {
        if (pageCount > 0 && pagesRead >= pageCount) return null
        val header = ByteArray(PAGE_HEADER)
        if (!RasterInput.readHeader(input, header)) return null
        pagesRead++
        val b = ByteBuffer.wrap(header)
        val bitsPerPixel = header[0].toInt() and 0xff
        val space = header[1].toInt() and 0xff
        val isColor = bitsPerPixel == 24 && space in RGB_SPACES
        val isGray = bitsPerPixel == 8 && space in GRAY_SPACES
        if (!(isColor || isGray)) throw UnsupportedRasterException("Apple raster of $bitsPerPixel bits, color space $space")
        val width = b.getInt(12)
        val height = b.getInt(16)
        val dpi = b.getInt(20)
        RasterInput.requireSize(width, height, dpi)
        val page = RasterPage(
            width = width,
            height = height,
            dpi = dpi,
            isColor = isColor,
            sides = SIDES[header[2].toInt() and 0xff] ?: Sides.ONE,
            quality = RasterInput.qualityOf(header[3].toInt() and 0xff),
            mediaName = "",
        )
        rows.start(page.bytesPerLine, page.bytesPerPixel)
        return page
    }

    override fun readRow(row: ByteArray) = rows.next(row)

    private companion object {
        val MAGIC = byteArrayOf(*"UNIRAST".toByteArray(Charsets.US_ASCII), 0)
        const val PAGE_HEADER = 32
        val GRAY_SPACES = setOf(0, 4)
        val RGB_SPACES = setOf(1, 3, 5)
        val SIDES: Map<Int, String> = mapOf(1 to Sides.ONE, 2 to Sides.SHORT_EDGE, 3 to Sides.LONG_EDGE)
    }
}

/**
 * Rewrites PWG raster as Apple raster or the other way, row by row: a shared printer takes both from
 * phones and computers even when the printer itself takes only one.
 */
object RasterTranscoder {
    private const val BUFFER = 256 * 1024

    private val READERS: Map<DocumentFormat, (InputStream) -> RasterReader> = mapOf(
        DocumentFormat.PWG_RASTER to ::PwgRasterReader,
        DocumentFormat.URF to ::UrfReader,
    )
    private val WRITERS: Map<DocumentFormat, (OutputStream, Int) -> RasterWriter> = mapOf(
        DocumentFormat.PWG_RASTER to ::PwgRasterWriter,
        DocumentFormat.URF to ::UrfWriter,
    )

    /**
     * [mediaName] names the paper in PWG headers when the source has no name; [sheetBack] is how the
     * printer wants back sides turned (pwg-raster-document-sheet-back), for the PWG header fields.
     */
    fun transcode(source: File, target: DocumentFormat, mediaName: String, sheetBack: String, out: File, isCancelled: () -> Boolean) {
        val from = formatOf(source)
        val writerOf = WRITERS[target] ?: throw UnsupportedRasterException("cannot write ${target.mime}")
        val pages = countPages(source, from)
        BufferedInputStream(source.inputStream(), BUFFER).use { input ->
            BufferedOutputStream(out.outputStream(), BUFFER).use { output ->
                val reader = READERS.getValue(from)(input)
                val writer = writerOf(output, pages)
                var index = 0
                while (true) {
                    if (isCancelled()) throw InterruptedIOException("cancelled")
                    val page = reader.nextPage() ?: break
                    val transform = SheetBack.transformFor(page.sides, sheetBack, index)
                    writer.startPage(page.copy(mediaName = page.mediaName.ifEmpty { mediaName }, crossFeed = transform.crossFeed, feed = transform.feed))
                    val row = ByteArray(page.bytesPerLine)
                    repeat(page.height) {
                        reader.readRow(row)
                        writer.writeRow(row)
                    }
                    writer.endPage()
                    index++
                }
                writer.close()
            }
        }
    }

    private fun formatOf(source: File): DocumentFormat {
        val head = ByteArray(8)
        val read = source.inputStream().use { it.read(head) }
        val format = DocumentFormat.sniff(head.copyOf(read.coerceAtLeast(0)))
        return format?.takeIf { it in READERS } ?: throw UnsupportedRasterException("not PWG or Apple raster")
    }

    /** Apple raster must say its page count first: the stream's own count, else every page counted. */
    private fun countPages(source: File, from: DocumentFormat): Int = BufferedInputStream(source.inputStream(), BUFFER).use { input ->
        val reader = READERS.getValue(from)(input)
        var page = reader.nextPage() ?: return@use 0
        if (reader.pageCount > 0) return@use reader.pageCount
        var count = 0
        while (true) {
            count++
            val row = ByteArray(page.bytesPerLine)
            repeat(page.height) { reader.readRow(row) }
            page = reader.nextPage() ?: break
        }
        count
    }
}
