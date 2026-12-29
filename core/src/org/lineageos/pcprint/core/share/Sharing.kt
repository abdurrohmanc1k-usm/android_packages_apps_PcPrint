package org.lineageos.pcprint.core.share

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket

/**
 * A printer this computer shares: [id] is the last part of its resource (/ipp/print/<id>), [name] the
 * name it is announced with, [uuid] its printer-uuid (kept across restarts), [model] its make and model.
 */
data class ShareIdentity(val id: String, val name: String, val uuid: String, val model: String) {
    val resource: String get() = "$RESOURCE_PREFIX$id"

    companion object {
        const val RESOURCE_PREFIX = "/ipp/print/"

        /** The printer id of a request path: /ipp/print/<id>, or a job under it (/ipp/print/<id>/<job>). */
        fun idOf(path: String): String? {
            if (!path.startsWith(RESOURCE_PREFIX)) return null
            return path.removePrefix(RESOURCE_PREFIX).substringBefore('/').ifEmpty { null }
        }
    }
}

/** The ports the server listens on: plain IPP, and IPP over TLS when it could be set up. */
data class ServerPorts(val plain: Int, val tls: Int?)

/** How a request reached the server: the URIs in the answer use the host the client asked for. */
class RequestContext(
    val host: String,
    val ports: ServerPorts,
    val isTls: Boolean,
    val client: InetAddress,
    val upTime: Int,
) {
    fun plainUri(printer: ShareIdentity): String = "ipp://$host:${ports.plain}${printer.resource}"

    fun tlsUri(printer: ShareIdentity): String? = ports.tls?.let { "ipps://$host:$it${printer.resource}" }

    /** The URI of the printer on the connection the client used. */
    fun printerUri(printer: ShareIdentity): String = tlsUri(printer)?.takeIf { isTls } ?: plainUri(printer)

    fun webPage(): String = "http://$host:${ports.plain}/"
}

object HostHeaders {
    /** The host of a Host header, ready for a URI (IPv6 in brackets); the local address when there is none. */
    fun hostOf(header: String?, local: InetAddress): String {
        val value = header?.trim().orEmpty()
        if (value.startsWith("[") && value.contains(']')) return value.substringBefore(']') + "]"
        return value.substringBefore(':').ifEmpty { literalOf(local) }
    }

    fun literalOf(address: InetAddress): String {
        val text = address.hostAddress.orEmpty()
        if (!text.contains(':')) return text
        return "[${text.replace("%", "%25")}]"
    }
}

/** A device that asked to print, and the person's answer. [address] is its IP address as text. */
data class ShareDevice(val address: String, val label: String, val isAllowed: Boolean)

/** Answered devices, one per line: address, allowed (1 or 0), label; tab separated. */
object ShareDevices {
    fun encode(devices: List<ShareDevice>): String = devices.joinToString("\n") { device ->
        listOf(device.address, if (device.isAllowed) "1" else "0", device.label.replace('\t', ' ').replace('\n', ' ')).joinToString("\t")
    }

    fun decode(text: String): List<ShareDevice> = text.lines().mapNotNull { line ->
        val parts = line.split('\t')
        val address = parts.getOrNull(0)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        ShareDevice(address, parts.getOrNull(2).orEmpty(), parts.getOrNull(1) == "1")
    }
}

/** An address and its prefix length, as an interface of this computer has it. */
data class Subnet(val address: InetAddress, val prefixLength: Int)

/** Only devices on this computer's own networks reach the shared printers. */
object LocalNetworks {
    fun contains(subnets: List<Subnet>, client: InetAddress): Boolean {
        val address = unmapped(client)
        if (address.isLoopbackAddress || address.isLinkLocalAddress) return true
        return subnets.any { isIn(it, address) }
    }

    /** The IP address as text, without an IPv6 zone: the key a device is remembered by. */
    fun keyOf(client: InetAddress): String = unmapped(client).hostAddress.orEmpty().substringBefore('%')

    /** An IPv4 client on a dual-stack socket shows up as ::ffff:a.b.c.d. */
    fun unmapped(address: InetAddress): InetAddress {
        val bytes = address.address
        val isMapped = bytes.size == 16 && (0 until 10).all { bytes[it] == 0.toByte() } && bytes[10] == MAPPED && bytes[11] == MAPPED
        if (!isMapped) return address
        return InetAddress.getByAddress(bytes.copyOfRange(12, 16))
    }

    private fun isIn(subnet: Subnet, address: InetAddress): Boolean {
        val network = unmapped(subnet.address).address
        val bytes = address.address
        if (network.size != bytes.size) return false
        val prefix = subnet.prefixLength.coerceIn(0, bytes.size * 8)
        val whole = prefix / 8
        if ((0 until whole).any { network[it] != bytes[it] }) return false
        val rest = prefix % 8
        if (rest == 0) return true
        val mask = (0xff shl (8 - rest)) and 0xff
        return (network[whole].toInt() and mask) == (bytes[whole].toInt() and mask)
    }

    private const val MAPPED = 0xff.toByte()
}

object ServerSockets {
    private const val BACKLOG = 32

    /** Listens on [preferred], or on any free port when that one is taken. */
    fun bind(preferred: Int, create: () -> ServerSocket): ServerSocket? =
        listOf(preferred, 0).firstNotNullOfOrNull { port -> tryBind(port, create) }

    private fun tryBind(port: Int, create: () -> ServerSocket): ServerSocket? {
        val socket = create()
        return try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(port), BACKLOG)
            socket
        } catch (e: IOException) {
            socket.close()
            null
        }
    }
}
