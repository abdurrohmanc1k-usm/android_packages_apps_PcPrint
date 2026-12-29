package org.lineageos.pcprint.core.wsd

import java.io.IOException
import java.util.UUID
import org.lineageos.pcprint.core.escl.Xml
import org.w3c.dom.Element

/** The SOAP 1.2 and WS-Addressing (2004/08) pieces WS-Discovery, WS-Transfer and WS-Scan share. */
object Soap {
    const val ENVELOPE_NS = "http://www.w3.org/2003/05/soap-envelope"
    const val ADDRESSING_NS = "http://schemas.xmlsoap.org/ws/2004/08/addressing"
    const val DISCOVERY_NS = "http://schemas.xmlsoap.org/ws/2005/04/discovery"
    const val DEVPROF_NS = "http://schemas.xmlsoap.org/ws/2006/02/devprof"
    const val MEX_NS = "http://schemas.xmlsoap.org/ws/2004/09/mex"
    const val SCAN_NS = "http://schemas.microsoft.com/windows/2006/08/wdp/scan"
    const val ANONYMOUS = "http://schemas.xmlsoap.org/ws/2004/08/addressing/role/anonymous"
    const val CONTENT_TYPE = "application/soap+xml; charset=utf-8"

    private val PREFIXES = mapOf(
        "soap" to ENVELOPE_NS,
        "wsa" to ADDRESSING_NS,
        "wsd" to DISCOVERY_NS,
        "wsdp" to DEVPROF_NS,
        "wscn" to SCAN_NS,
    )

    fun newMessageId(): String = "urn:uuid:${UUID.randomUUID()}"

    /** An envelope addressed to [to] with [action]; [body] is the inner XML of soap:Body (wscn:, wsd: prefixes bound). */
    fun envelope(to: String, action: String, body: String, messageId: String = newMessageId()): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
        append("<soap:Envelope")
        PREFIXES.forEach { (prefix, ns) -> append(" xmlns:$prefix=\"$ns\"") }
        append("><soap:Header>")
        append("<wsa:To>${escape(to)}</wsa:To>")
        append("<wsa:Action>${escape(action)}</wsa:Action>")
        append("<wsa:MessageID>$messageId</wsa:MessageID>")
        append("<wsa:ReplyTo><wsa:Address>$ANONYMOUS</wsa:Address></wsa:ReplyTo>")
        append("</soap:Header><soap:Body>")
        append(body)
        append("</soap:Body></soap:Envelope>")
    }

    fun escape(text: String): String = buildString {
        text.forEach { c -> append(ESCAPES[c] ?: c.toString()) }
    }

    private val ESCAPES = mapOf('&' to "&amp;", '<' to "&lt;", '>' to "&gt;", '"' to "&quot;", '\'' to "&apos;")

    /** The soap:Body of an answer, or a [SoapFaultException] when the body is a fault. */
    fun bodyOf(xml: ByteArray): Element {
        val root = Xml.parse(xml)
        val body = Xml.find(root, "Body") ?: throw IOException("no SOAP body")
        Xml.find(body, "Fault")?.let { throw SoapFaultException(faultCodeOf(it)) }
        return body
    }

    /** The most specific code of a fault (the innermost Subcode's Value), without its prefix. */
    fun faultCodeOf(fault: Element): String =
        Xml.findAll(fault, "Value").lastOrNull()?.let { Xml.text(it).substringAfter(':') } ?: ""
}

/** A SOAP fault: [code] is the innermost subcode without prefix (ClientErrorNoImagesAvailable, ...). */
class SoapFaultException(val code: String) : IOException("SOAP fault $code")
