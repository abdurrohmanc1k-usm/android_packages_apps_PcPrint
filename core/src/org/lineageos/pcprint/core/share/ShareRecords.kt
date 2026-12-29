package org.lineageos.pcprint.core.share

import org.lineageos.pcprint.core.ipp.MediaNames
import org.lineageos.pcprint.core.ipp.PrinterDescription
import org.lineageos.pcprint.core.ipp.PrinterState

/** One DNS-SD service to announce: [key] tells registrations apart (printer and type). */
data class ShareRecord(
    val key: String,
    val instance: String,
    val type: String,
    val port: Int,
    val txt: Map<String, String>,
    val subtypes: Set<String>,
)

/**
 * The DNS-SD services of a shared printer (Bonjour Printing 1.2, AirPrint, Mopria): _ipp._tcp, and
 * _ipps._tcp when TLS is on, both with the _universal subtype iPhones look for and _print.
 */
object ShareRecords {
    const val IPP = "_ipp._tcp"
    const val IPPS = "_ipps._tcp"
    private val SUBTYPES = setOf("_universal", "_print")

    /** A TXT key and value must stay under 255 bytes together. */
    private const val MAX_VALUE_BYTES = 200

    /** DNS labels are at most 63 bytes. */
    private const val MAX_INSTANCE_BYTES = 63

    /** PaperMax by the longest side of the largest paper, in mils (legal 14 in, tabloid 17 in, C2 25.5 in). */
    private val PAPER_MAX: List<Pair<Int, String>> = listOf(14_010 to "legal-A4", 17_010 to "tabloid-A3", 25_520 to "isoC-A2")
    private const val PAPER_MAX_LARGER = ">isoC-A2"

    fun recordsOf(printer: ShareIdentity, description: PrinterDescription?, ports: ServerPorts, adminUrl: String?): List<ShareRecord> {
        val txt = txtOf(printer, description, adminUrl)
        val instance = truncate(printer.name, MAX_INSTANCE_BYTES)
        val plain = ShareRecord("${printer.id}/$IPP", instance, IPP, ports.plain, txt, SUBTYPES)
        val tls = ports.tls?.let { ShareRecord("${printer.id}/$IPPS", instance, IPPS, it, txt + ("TLS" to "1.2"), SUBTYPES) }
        return listOfNotNull(plain, tls)
    }

    fun txtOf(printer: ShareIdentity, d: PrinterDescription?, adminUrl: String?): Map<String, String> {
        val formats = d?.let(ShareFormats::offered) ?: ShareFormats.ALL
        val urf = d?.let(ShareFormats::urf).orEmpty()
        val model = d?.makeAndModel?.ifBlank { null } ?: printer.model
        val txt = linkedMapOf(
            "txtvers" to "1",
            "qtotal" to "1",
            "rp" to printer.resource.removePrefix("/"),
            "ty" to model,
            "product" to "($model)",
            "note" to d?.location.orEmpty(),
            "pdl" to formats.joinToString(","),
            "URF" to urf.joinToString(",").ifEmpty { "none" },
            "UUID" to printer.uuid,
            "Color" to flag(d?.isColor == true),
            "Duplex" to flag(d?.isDuplex == true),
            "Copies" to "T",
            "Fax" to "F",
            "Scan" to "F",
            "PaperMax" to paperMaxOf(d?.media.orEmpty()),
            "kind" to "document",
            "priority" to "50",
            "air" to "none",
            "printer-state" to "${d?.state?.value ?: PrinterState.STOPPED.value}",
        )
        adminUrl?.let { txt["adminurl"] = it }
        return txt.mapValues { (_, value) -> truncate(value, MAX_VALUE_BYTES) }
    }

    private fun flag(value: Boolean): String = if (value) "T" else "F"

    private fun paperMaxOf(media: List<String>): String {
        val longest = media.mapNotNull(MediaNames::parse).maxOfOrNull { maxOf(it.widthMils, it.heightMils) } ?: return PAPER_MAX.first().second
        return PAPER_MAX.firstOrNull { (limit, _) -> longest <= limit }?.second ?: PAPER_MAX_LARGER
    }

    /** Cuts text to at most [maxBytes] of UTF-8, at a character boundary. */
    fun truncate(text: String, maxBytes: Int): String {
        var end = text.length
        while (end > 0 && text.substring(0, end).toByteArray(Charsets.UTF_8).size > maxBytes) end--
        return text.substring(0, end)
    }
}
