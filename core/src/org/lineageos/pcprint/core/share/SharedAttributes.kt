package org.lineageos.pcprint.core.share

import org.lineageos.pcprint.core.ipp.DocumentFormat
import org.lineageos.pcprint.core.ipp.IppAttribute
import org.lineageos.pcprint.core.ipp.IppGroup
import org.lineageos.pcprint.core.ipp.IppOperation
import org.lineageos.pcprint.core.ipp.IppTag
import org.lineageos.pcprint.core.ipp.IppValue
import org.lineageos.pcprint.core.ipp.PrinterDescription
import org.lineageos.pcprint.core.ipp.PrinterState

/**
 * The printer attributes of a shared printer: the printer's own (paper sizes, margins, color, two-sided,
 * quality, supplies, state), with what this server does differently put in their place (URIs, name, UUID,
 * formats, operations, queue). Attributes that point at the printer's own web server are left out.
 */
object SharedAttributes {
    private val OPERATIONS = listOf(
        IppOperation.PRINT_JOB,
        IppOperation.VALIDATE_JOB,
        IppOperation.CREATE_JOB,
        IppOperation.SEND_DOCUMENT,
        IppOperation.CANCEL_JOB,
        IppOperation.GET_JOB_ATTRIBUTES,
        IppOperation.GET_JOBS,
        IppOperation.GET_PRINTER_ATTRIBUTES,
    )

    /** requested-attributes values that mean every attribute. */
    private val GROUP_NAMES = setOf("all", "printer-description", "job-template")

    /**
     * The printer's attributes this server cannot honor: its icons and strings (on its own web server),
     * identify, URI printing, PIN printing, and job options the server does not pass on, so clients do them
     * themselves (page ranges, several pages a sheet, orientation).
     */
    private val DROPPED = setOf(
        "printer-icons", "printer-supply-info-uri", "printer-strings-uri", "printer-strings-languages-supported",
        "printer-current-time", "identify-actions-supported", "identify-actions-default", "reference-uri-schemes-supported",
        "document-password-supported", "job-password-supported", "job-password-encryption-supported", "job-password-length-supported",
        "page-ranges-supported", "number-up-supported", "number-up-default", "orientation-requested-supported",
        "orientation-requested-default", "printer-wifi-ssid", "printer-wifi-state", "multiple-document-handling-supported",
        "job-account-id-supported", "job-accounting-user-id-supported", "device-uri",
    )

    /** URIs of the printer's own servers: a client must not go there behind this computer's back. */
    private val DEVICE_SCHEMES = listOf("http:", "https:", "ipp:", "ipps:")

    /** The language-tagged string types become plain ones: the decoder keeps only the text. */
    private val PLAIN_TAGS: Map<Int, Int> = mapOf(IppTag.TEXT_WITH_LANGUAGE to IppTag.TEXT, IppTag.NAME_WITH_LANGUAGE to IppTag.NAME)

    fun build(target: IppGroup?, printer: ShareIdentity, context: RequestContext, queued: Int): IppGroup {
        val description = target?.let { PrinterDescription.parse(it) }
        val ours = oursOf(description, printer, context, queued)
        val names = ours.map { it.name }.toSet()
        val kept = target?.attributes.orEmpty()
            .filter { it.name !in names && it.name !in DROPPED && !isDeviceUri(it) }
            .map(::normalize)
        return IppGroup(IppTag.PRINTER, kept + ours)
    }

    /** Every attribute for all and the group names, else only the ones asked for. */
    fun select(group: IppGroup, requested: List<String>): IppGroup {
        if (requested.isEmpty() || requested.any { it in GROUP_NAMES }) return group
        val names = requested.toSet()
        return IppGroup(group.tag, group.attributes.filter { it.name in names })
    }

    private fun isDeviceUri(attribute: IppAttribute): Boolean =
        attribute.tag == IppTag.URI && attribute.texts.any { value -> DEVICE_SCHEMES.any { value.startsWith(it, ignoreCase = true) } }

    fun normalize(attribute: IppAttribute): IppAttribute = attribute.copy(
        tag = PLAIN_TAGS[attribute.tag] ?: attribute.tag,
        values = attribute.values.map { value -> (value as? IppValue.Collection)?.let { IppValue.Collection(it.members.map(::normalize)) } ?: value },
    )

    private fun oursOf(d: PrinterDescription?, printer: ShareIdentity, context: RequestContext, queued: Int): List<IppAttribute> = buildList {
        val uris = listOfNotNull(context.plainUri(printer), context.tlsUri(printer))
        val formats = d?.let(ShareFormats::offered) ?: ShareFormats.ALL
        add(strings(IppTag.URI, "printer-uri-supported", uris))
        add(strings(IppTag.KEYWORD, "uri-security-supported", listOfNotNull("none", context.tlsUri(printer)?.let { "tls" })))
        add(strings(IppTag.KEYWORD, "uri-authentication-supported", uris.map { "none" }))
        add(strings(IppTag.NAME, "printer-name", listOf(printer.name)))
        add(strings(IppTag.TEXT, "printer-info", listOf(printer.name)))
        add(strings(IppTag.TEXT, "printer-dns-sd-name", listOf(printer.name)))
        add(strings(IppTag.URI, "printer-more-info", listOf(context.webPage())))
        add(strings(IppTag.URI, "printer-uuid", listOf("urn:uuid:${printer.uuid}")))
        add(strings(IppTag.MIME_TYPE, "document-format-supported", formats + ShareFormats.OCTET_STREAM))
        add(strings(IppTag.MIME_TYPE, "document-format-default", listOf(ShareFormats.OCTET_STREAM)))
        add(enums("operations-supported", OPERATIONS))
        add(bool("multiple-document-jobs-supported", false))
        add(integer("multiple-operation-time-out", ShareQueue.INCOMING_TIMEOUT_S))
        add(strings(IppTag.KEYWORD, "compression-supported", listOf("none", "gzip")))
        add(strings(IppTag.KEYWORD, "ipp-versions-supported", listOf("1.1", "2.0")))
        add(strings(IppTag.KEYWORD, "ipp-features-supported", listOf("ipp-everywhere")))
        add(strings(IppTag.KEYWORD, "which-jobs-supported", listOf("completed", "not-completed", "all")))
        add(bool("job-ids-supported", true))
        add(IppAttribute(IppTag.RANGE, "copies-supported", listOf(IppValue.Range(1, ClientTicket.MAX_COPIES))))
        add(strings(IppTag.CHARSET, "charset-configured", listOf("utf-8")))
        add(strings(IppTag.CHARSET, "charset-supported", listOf("utf-8")))
        add(strings(IppTag.LANGUAGE, "natural-language-configured", listOf("en")))
        add(strings(IppTag.LANGUAGE, "generated-natural-language-supported", listOf("en")))
        add(strings(IppTag.KEYWORD, "pdl-override-supported", listOf("attempted")))
        add(integer("queued-job-count", queued))
        add(integer("printer-up-time", context.upTime))
        addAll(stateOf(d, printer))
        d?.let { addAll(rasterOf(it, formats)) }
    }

    /** The printer's state as it reported it; stopped and offline while it does not answer. */
    private fun stateOf(d: PrinterDescription?, printer: ShareIdentity): List<IppAttribute> {
        if (d == null) {
            return listOf(
                enums("printer-state", listOf(PrinterState.STOPPED.value)),
                strings(IppTag.KEYWORD, "printer-state-reasons", listOf("offline-report")),
                bool("printer-is-accepting-jobs", false),
                strings(IppTag.TEXT, "printer-make-and-model", listOf(printer.model)),
            )
        }
        return listOf(
            enums("printer-state", listOf(d.state.value)),
            strings(IppTag.KEYWORD, "printer-state-reasons", d.stateReasons.ifEmpty { listOf(Reasons.NONE) }),
            strings(IppTag.TEXT, "printer-state-message", listOf(d.stateMessage)),
            bool("printer-is-accepting-jobs", d.isAcceptingJobs),
        )
    }

    /** PWG raster and Apple raster attributes, the printer's own or the ones of the rewritten raster. */
    private fun rasterOf(d: PrinterDescription, formats: List<String>): List<IppAttribute> = buildList {
        if (ShareFormats.pwgTypes(d).isNotEmpty() && DocumentFormat.PWG_RASTER.mime in formats) {
            add(IppAttribute(IppTag.RESOLUTION, "pwg-raster-document-resolution-supported", ShareFormats.pwgResolutions(d).map { IppValue.Resolution(it, it, IppValue.Resolution.UNITS_DPI) }))
            add(strings(IppTag.KEYWORD, "pwg-raster-document-type-supported", ShareFormats.pwgTypes(d)))
            add(strings(IppTag.KEYWORD, "pwg-raster-document-sheet-back", listOf(ShareFormats.pwgSheetBack(d))))
        }
        val urf = ShareFormats.urf(d)
        if (urf.isNotEmpty()) add(strings(IppTag.KEYWORD, "urf-supported", urf))
    }

    private fun strings(tag: Int, name: String, values: List<String>) = IppAttribute(tag, name, values.map { IppValue.Text(it) })

    private fun enums(name: String, values: List<Int>) = IppAttribute(IppTag.ENUM, name, values.map { IppValue.Integer(it) })

    private fun integer(name: String, value: Int) = IppAttribute(IppTag.INTEGER, name, listOf(IppValue.Integer(value)))

    private fun bool(name: String, value: Boolean) = IppAttribute(IppTag.BOOLEAN, name, listOf(IppValue.Bool(value)))
}
