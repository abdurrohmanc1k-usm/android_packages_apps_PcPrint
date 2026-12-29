package org.lineageos.pcprint.core.wsd

import java.net.URI
import org.lineageos.pcprint.core.Endpoint
import org.lineageos.pcprint.core.Origin
import org.lineageos.pcprint.core.ScanProtocol
import org.lineageos.pcprint.core.ScannerEntry
import org.lineageos.pcprint.core.escl.Xml
import org.lineageos.pcprint.core.http.HttpBody
import org.lineageos.pcprint.core.http.HttpRequest
import org.lineageos.pcprint.core.http.HttpStatusException
import org.lineageos.pcprint.core.http.HttpTransport

/** A device that answered a WS-Discovery probe: its endpoint reference (urn:uuid:...) and the URLs of its metadata. */
data class ProbeMatch(val address: String, val types: List<String>, val xAddrs: List<String>)

/** What the device's metadata says: its names and the scan services it hosts. */
data class DeviceMetadata(val friendlyName: String, val manufacturer: String, val model: String, val scanServices: List<String>)

/**
 * WS-Discovery (the multicast probe Windows sends to find "WSD" devices) and WS-Transfer Get of the device's
 * metadata, which lists the scan service. The app sends [probe] to 239.255.255.250:3702 over UDP and reads
 * the unicast ProbeMatches that come back.
 */
object WsDiscovery {
    const val MULTICAST_V4 = "239.255.255.250"
    const val PORT = 3702
    private const val DISCOVERY_TO = "urn:schemas-xmlsoap-org:ws:2005:04:discovery"
    private const val PROBE_ACTION = "${Soap.DISCOVERY_NS}/Probe"
    private const val GET_ACTION = "http://schemas.xmlsoap.org/ws/2004/09/transfer/Get"
    private const val SCANNER_SERVICE = "ScannerServiceType"

    /**
     * A probe for devices of [type]. Multifunction printers often answer only as wsdp:Device or as a print
     * device, so the app probes for both and looks for the scan service in the metadata.
     */
    fun probe(type: String): String =
        Soap.envelope(DISCOVERY_TO, PROBE_ACTION, "<wsd:Probe><wsd:Types>$type</wsd:Types></wsd:Probe>")

    val PROBE_TYPES = listOf("wsdp:Device", "wscn:ScanDeviceType")

    fun parseMatches(xml: ByteArray): List<ProbeMatch> {
        val root = runCatching { Xml.parse(xml) }.getOrNull() ?: return emptyList()
        return Xml.findAll(root, "ProbeMatch").mapNotNull { match ->
            val reference = Xml.find(match, "EndpointReference") ?: return@mapNotNull null
            val address = Xml.childText(reference, "Address")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            ProbeMatch(
                address = address,
                types = Xml.childText(match, "Types").orEmpty().split(WHITESPACE).filter { it.isNotBlank() },
                xAddrs = Xml.childText(match, "XAddrs").orEmpty().split(WHITESPACE).filter { it.startsWith("http") },
            )
        }
    }

    /** The metadata URL to use: an IPv4 one first (link-local IPv6 needs a zone the device does not send). */
    fun pickXAddr(match: ProbeMatch): String? = match.xAddrs.firstOrNull { !isIpv6(it) } ?: match.xAddrs.firstOrNull()

    private fun isIpv6(url: String): Boolean = runCatching { URI(url).host }.getOrNull().orEmpty().contains(':')

    fun getMetadata(transport: HttpTransport, xAddr: String, deviceAddress: String): DeviceMetadata {
        val body = Soap.envelope(deviceAddress, GET_ACTION, "").toByteArray(Charsets.UTF_8)
        val response = transport.exchange(HttpRequest("POST", pathOf(xAddr), HttpBody.of(Soap.CONTENT_TYPE, body)))
        if (!response.isSuccess) throw HttpStatusException(response.status)
        return parseMetadata(response.body)
    }

    fun parseMetadata(xml: ByteArray): DeviceMetadata {
        val body = Soap.bodyOf(xml)
        val scanServices = Xml.findAll(body, "Hosted").filter { hosted ->
            Xml.childText(hosted, "Types").orEmpty().split(WHITESPACE).any { it.substringAfter(':') == SCANNER_SERVICE }
        }.mapNotNull { hosted -> Xml.find(hosted, "EndpointReference")?.let { Xml.childText(it, "Address") } }
            .filter { it.startsWith("http") }
        return DeviceMetadata(
            friendlyName = Xml.childText(body, "FriendlyName").orEmpty(),
            manufacturer = Xml.childText(body, "Manufacturer").orEmpty(),
            model = Xml.childText(body, "ModelName").orEmpty(),
            scanServices = scanServices,
        )
    }

    /** The scanner list entry of a device with a scan service; the id matches the eSCL one of the same device. */
    fun entryOf(match: ProbeMatch, metadata: DeviceMetadata): ScannerEntry? {
        val service = metadata.scanServices.firstOrNull { !isIpv6(it) } ?: metadata.scanServices.firstOrNull() ?: return null
        val endpoint = endpointOf(service) ?: return null
        val uuid = match.address.lowercase().removePrefix("urn:uuid:").takeIf { it != match.address.lowercase() }
        val model = listOf(metadata.manufacturer, metadata.model).filter { it.isNotBlank() }.joinToString(" ")
        return ScannerEntry(
            id = uuid?.let { "uuid:$it" } ?: "wsd:${match.address.lowercase()}",
            name = metadata.friendlyName.ifBlank { model.ifBlank { endpoint.host } },
            model = model,
            endpoints = listOf(endpoint),
            origin = Origin.NETWORK,
            uuid = uuid,
            protocol = ScanProtocol.WSD,
        )
    }

    /** http://192.168.1.20:5357/scan to its endpoint; null for what the app cannot reach. */
    fun endpointOf(url: String): Endpoint.Network? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val host = uri.host?.trim('[', ']')?.takeIf { it.isNotBlank() } ?: return null
        val isTls = uri.scheme.equals("https", ignoreCase = true)
        val port = uri.port.takeIf { it > 0 } ?: if (isTls) HTTPS_PORT else HTTP_PORT
        return Endpoint.Network(host, port, uri.rawPath.orEmpty().ifEmpty { "/" }, isTls)
    }

    fun pathOf(url: String): String = runCatching { URI(url).rawPath }.getOrNull()?.ifEmpty { "/" } ?: "/"

    private val WHITESPACE = Regex("\\s+")
    private const val HTTP_PORT = 80
    private const val HTTPS_PORT = 443
}
