package org.lineageos.pcprint.core.share

import kotlin.math.abs
import org.lineageos.pcprint.core.ipp.IppAttribute
import org.lineageos.pcprint.core.ipp.IppGroup
import org.lineageos.pcprint.core.ipp.MediaDimensions
import org.lineageos.pcprint.core.ipp.MediaNames
import org.lineageos.pcprint.core.ipp.PrintOptions
import org.lineageos.pcprint.core.ipp.PrinterDescription
import org.lineageos.pcprint.core.ipp.Sides
import org.lineageos.pcprint.core.ipp.hundredthsOfMmToMils

/**
 * What a client asked for in its job attributes: paper, color, sides, quality and copies become the same
 * PrintOptions the print dialog makes; a few finishing attributes go on to the printer as they came.
 */
data class ClientTicket(
    val media: String?,
    val mediaSize: Pair<Int, Int>?,
    val colorMode: String?,
    val sides: String?,
    val quality: Int?,
    val copies: Int,
    val extras: List<IppAttribute>,
) {
    fun toOptions(description: PrinterDescription): PrintOptions = PrintOptions(
        media = mediaFor(description),
        isColor = description.isColor && (colorMode ?: description.colorModeDefault ?: "color") in COLOR_MODES,
        sides = sides?.takeIf { it in description.sides } ?: Sides.ONE,
        quality = quality,
        copies = copies.coerceIn(1, MAX_COPIES),
    )

    /** The finishing attributes the printer lists as supported in its own attributes. */
    fun extrasFor(target: IppGroup?): List<IppAttribute> = extras.filter { target?.get("${it.name}-supported") != null }

    /** A PWG name as sent, else the printer's size closest to the measures sent, else its default. */
    private fun mediaFor(description: PrinterDescription): String {
        media?.takeIf { MediaNames.parse(it) != null }?.let { return it }
        val fallback = description.mediaDefault ?: description.media.firstOrNull() ?: DEFAULT_MEDIA
        val (width, height) = mediaSize ?: return fallback
        val wanted = hundredthsOfMmToMils(width) to hundredthsOfMmToMils(height)
        return description.media.firstOrNull { name -> isClose(MediaNames.parse(name), wanted) } ?: fallback
    }

    private fun isClose(size: MediaDimensions?, wanted: Pair<Int, Int>): Boolean {
        size ?: return false
        return abs(size.widthMils - wanted.first) <= TOLERANCE_MILS && abs(size.heightMils - wanted.second) <= TOLERANCE_MILS
    }

    companion object {
        const val MAX_COPIES = 99
        private const val DEFAULT_MEDIA = "iso_a4_210x297mm"

        /** About 2 mm: sizes sent in hundredths of a millimeter round differently from the names. */
        private const val TOLERANCE_MILS = 80
        private val COLOR_MODES = setOf("color", "auto")

        /** Attributes passed on unchanged when the printer supports them. */
        private val PASSED_ON = setOf("finishings", "output-bin", "print-content-optimize", "print-rendering-intent")

        fun parse(job: IppGroup?): ClientTicket {
            val mediaCol = job?.get("media-col")?.collections?.firstOrNull()
            val size = mediaCol?.get("media-size")?.collections?.firstOrNull()
            val width = size?.get("x-dimension")?.int
            val height = size?.get("y-dimension")?.int
            return ClientTicket(
                media = job?.get("media")?.text ?: mediaCol?.get("media-size-name")?.text,
                mediaSize = if (width != null && height != null) width to height else null,
                colorMode = job?.get("print-color-mode")?.text,
                sides = job?.get("sides")?.text,
                quality = job?.get("print-quality")?.int,
                copies = job?.get("copies")?.int ?: 1,
                extras = job?.attributes.orEmpty().filter { it.name in PASSED_ON },
            )
        }
    }
}
