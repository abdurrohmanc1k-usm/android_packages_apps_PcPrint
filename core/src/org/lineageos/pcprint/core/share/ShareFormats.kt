package org.lineageos.pcprint.core.share

import org.lineageos.pcprint.core.ipp.DocumentFormat
import org.lineageos.pcprint.core.ipp.PrinterDescription

/** How a document a client sent reaches the printer. */
enum class Delivery {
    /** Planned like any PDF the app prints: as is when the printer takes PDF, rendered into its raster otherwise. */
    PDF,

    /** The printer takes the format: sent unchanged. */
    AS_IS,

    /** Apple raster rewritten as PWG raster. */
    TO_PWG,

    /** PWG raster rewritten as Apple raster. */
    TO_URF,
}

/**
 * The formats a shared printer takes from clients. PDF is offered when the printer takes PDF or any
 * raster (this computer renders it); both rasters are offered when the printer takes either, the other
 * one being rewritten row by row. Phones need one of them: iPhones send Apple raster, Android's default
 * print service PDF or PWG raster.
 */
object ShareFormats {
    const val OCTET_STREAM = "application/octet-stream"
    private const val DEFAULT_DPI = 300
    private val PDF = DocumentFormat.PDF.mime
    private val PWG = DocumentFormat.PWG_RASTER.mime
    private val URF = DocumentFormat.URF.mime

    /** Offered while the printer has not answered yet. */
    val ALL: List<String> = listOf(PDF, PWG, URF)

    /** Apple raster when the printer gave no urf-supported: gray at 300 dpi, copies. */
    private val DEFAULT_URF = listOf("V1.4", "CP1", "W8", "RS300")

    /** The raster types that can be rewritten: 8-bit gray and 8-bit sRGB, by their PWG and Apple names. */
    private val PWG_TO_URF_TYPES: Map<String, String> = mapOf("sgray_8" to "W8", "srgb_8" to "SRGB24")
    private val URF_TO_PWG_TYPES: Map<String, String> = PWG_TO_URF_TYPES.entries.associate { (pwg, urf) -> urf to pwg }

    /** Back side transforms, by their PWG and Apple names. */
    private val SHEET_BACK_TO_URF: Map<String, String> = mapOf("normal" to "DM1", "flipped" to "DM2", "rotated" to "DM3", "manual-tumble" to "DM4")
    private val URF_TO_SHEET_BACK: Map<String, String> = SHEET_BACK_TO_URF.entries.associate { (pwg, urf) -> urf to pwg }

    fun takesPdf(d: PrinterDescription): Boolean = PDF in d.formats

    fun takesPwg(d: PrinterDescription): Boolean = PWG in d.formats

    fun takesUrf(d: PrinterDescription): Boolean = URF in d.formats || d.urf.isNotEmpty()

    private fun takesAny(d: PrinterDescription): Boolean = takesPdf(d) || takesPwg(d) || takesUrf(d)

    /** The first rule that matches the document's format and the printer says how it is delivered. */
    private val DELIVERIES: List<Triple<String, (PrinterDescription) -> Boolean, Delivery>> = listOf(
        Triple(PDF, ::takesAny, Delivery.PDF),
        Triple(PWG, ::takesPwg, Delivery.AS_IS),
        Triple(URF, ::takesUrf, Delivery.AS_IS),
        Triple(PWG, ::takesUrf, Delivery.TO_URF),
        Triple(URF, ::takesPwg, Delivery.TO_PWG),
    )

    fun deliveryOf(format: String, d: PrinterDescription): Delivery? =
        DELIVERIES.firstOrNull { (mime, accepts, _) -> mime == format && accepts(d) }?.third

    fun offered(d: PrinterDescription): List<String> {
        val raster = listOfNotNull(PWG.takeIf { pwgTypes(d).isNotEmpty() }, URF.takeIf { urf(d).isNotEmpty() })
        val pdf = PDF.takeIf { takesPdf(d) || raster.isNotEmpty() }
        return listOfNotNull(pdf) + raster
    }

    /** pwg-raster-document-type-supported: the printer's own, or what its Apple raster becomes. */
    fun pwgTypes(d: PrinterDescription): List<String> {
        if (takesPwg(d)) return d.rasterTypes.ifEmpty { listOf("sgray_8") }
        return d.urf.mapNotNull { URF_TO_PWG_TYPES[it] }
    }

    fun pwgResolutions(d: PrinterDescription): List<Int> {
        if (takesPwg(d)) return d.rasterResolutions.map { it.dpi }.distinct().ifEmpty { listOf(DEFAULT_DPI) }
        return urfResolutions(d.urf).ifEmpty { listOf(DEFAULT_DPI) }
    }

    fun pwgSheetBack(d: PrinterDescription): String {
        if (takesPwg(d)) return d.rasterSheetBack ?: "normal"
        return d.urf.firstNotNullOfOrNull { URF_TO_SHEET_BACK[it] } ?: "normal"
    }

    /** urf-supported: the printer's own, or what its PWG raster can take in Apple raster. */
    fun urf(d: PrinterDescription): List<String> {
        if (d.urf.isNotEmpty()) return d.urf
        val types = d.rasterTypes.mapNotNull { PWG_TO_URF_TYPES[it] }
        if (types.isEmpty()) return if (takesUrf(d)) DEFAULT_URF else emptyList()
        val dpis = d.rasterResolutions.map { it.dpi }.distinct().sorted().ifEmpty { listOf(DEFAULT_DPI) }
        return buildList {
            add("V1.4")
            add("CP1")
            addAll(types)
            add("RS" + dpis.joinToString("-"))
            if (d.isDuplex) add(SHEET_BACK_TO_URF[d.rasterSheetBack ?: "normal"] ?: "DM1")
            if (d.qualities.isNotEmpty()) add("PQ" + d.qualities.sorted().joinToString("-"))
        }
    }

    /** "RS300-600" lists the resolutions of Apple raster. */
    private fun urfResolutions(urf: List<String>): List<Int> =
        urf.firstOrNull { it.startsWith("RS") }?.removePrefix("RS")?.split('-')?.mapNotNull { it.toIntOrNull() }.orEmpty()

    /** The format of a document sent as application/octet-stream (or without a format), from its first bytes. */
    fun sniff(head: ByteArray): String? = DocumentFormat.sniff(head)?.mime
}
