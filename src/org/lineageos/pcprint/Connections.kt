package org.lineageos.pcprint

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLException
import org.lineageos.pcprint.core.Endpoint
import org.lineageos.pcprint.core.PrinterEntry
import org.lineageos.pcprint.core.ScanProtocol
import org.lineageos.pcprint.core.ScannerEntry
import org.lineageos.pcprint.core.escl.EsclClient
import org.lineageos.pcprint.core.escl.ScanClient
import org.lineageos.pcprint.core.http.CertificateChangedException
import org.lineageos.pcprint.core.http.HttpStatusException
import org.lineageos.pcprint.core.http.HttpTransport
import org.lineageos.pcprint.core.http.SocketTransport
import org.lineageos.pcprint.core.ipp.IppClient
import org.lineageos.pcprint.core.wsd.WsdScanClient
import org.lineageos.pcprint.usb.UsbPrinters

/** The device is not plugged in or cannot be reached by any of its addresses. */
class UnreachableException(cause: Throwable? = null) : IOException("unreachable", cause)

/**
 * Turns endpoints into clients. A device with several endpoints (IPPS and IPP) is tried in order; the
 * one that answered is used first next time. A certificate that changed is never skipped silently.
 */
class Connections(
    private val usb: UsbPrinters,
    private val settings: PrintSettings,
    private val userName: () -> String,
    private val language: () -> String,
) {
    private val working = ConcurrentHashMap<String, Endpoint>()

    fun transportFor(endpoint: Endpoint): HttpTransport? = when (endpoint) {
        is Endpoint.Network -> SocketTransport(endpoint.host, endpoint.port, endpoint.isTls, settings)
        is Endpoint.Usb -> usb.transportFor(endpoint.deviceKey)
    }

    fun ippClientFor(endpoint: Endpoint): IppClient? =
        transportFor(endpoint)?.let { IppClient(it, endpoint.path, userName(), language()) }

    fun <T> withPrinter(entry: PrinterEntry, block: (IppClient) -> T): T =
        tryEndpoints(entry.id, entry.preferredEndpoints) { endpoint -> ippClientFor(endpoint)?.let(block) }

    /** The client of each scan protocol, on a transport to the endpoint's resource. */
    private val scanClients: Map<ScanProtocol, (HttpTransport, Endpoint) -> ScanClient> = mapOf(
        ScanProtocol.ESCL to { transport, endpoint -> EsclClient(transport, endpoint.path) },
        ScanProtocol.WSD to { transport, endpoint -> WsdScanClient(transport, endpoint.path, userName()) },
    )

    fun <T> withScanner(entry: ScannerEntry, block: (ScanClient) -> T): T =
        tryEndpoints(entry.id, entry.preferredEndpoints, hasTlsTwins = entry.protocol == ScanProtocol.ESCL) { endpoint ->
            transportFor(endpoint)?.let { block(scanClients.getValue(entry.protocol)(it, endpoint)) }
        }

    /**
     * The remembered endpoint first, then the others, then the TLS twin of each plain one: printers that
     * only speak TLS answer plain IPP with 426 Upgrade Required. WS-Scan services have no TLS twin.
     */
    private fun <T> tryEndpoints(id: String, endpoints: List<Endpoint>, hasTlsTwins: Boolean = true, attempt: (Endpoint) -> T?): T {
        val plain = endpoints.filterIsInstance<Endpoint.Network>().filter { !it.isTls && hasTlsTwins }
        val twins = plain.map { it.copy(isTls = true) }
        val all = (endpoints + twins).distinct()
        val ordered = listOfNotNull(working[id]?.takeIf { it in all }) + all.filter { it != working[id] }
        var failure: Throwable? = null
        for (endpoint in ordered) {
            try {
                val result = attempt(endpoint) ?: continue
                working[id] = endpoint
                return result
            } catch (e: CertificateChangedException) {
                throw e
            } catch (e: SSLException) {
                if (e.cause is CertificateChangedException) throw e.cause as CertificateChangedException
                failure = e
            } catch (e: HttpStatusException) {
                if (e.status != UPGRADE_REQUIRED) throw e
                failure = e
            } catch (e: IOException) {
                if (!isConnectionProblem(e)) throw e
                failure = e
            }
        }
        throw UnreachableException(failure)
    }

    /** Errors of reaching the device (try another address), not answers of the device. */
    private fun isConnectionProblem(e: IOException): Boolean =
        e is java.net.ConnectException || e is java.net.SocketTimeoutException || e is java.net.NoRouteToHostException ||
            e is java.net.UnknownHostException || e is java.net.SocketException

    private companion object {
        const val UPGRADE_REQUIRED = 426
    }

    /** The person trusts the new certificate of a printer: the next connection pins it. */
    fun trustAgain(key: String) = settings.forgetPin(key)
}
