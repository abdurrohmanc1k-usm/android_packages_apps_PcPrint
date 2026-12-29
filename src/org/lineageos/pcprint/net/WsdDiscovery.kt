package org.lineageos.pcprint.net

import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.lineageos.pcprint.core.ScannerEntry
import org.lineageos.pcprint.core.http.CertificatePins
import org.lineageos.pcprint.core.http.SocketTransport
import org.lineageos.pcprint.core.wsd.ProbeMatch
import org.lineageos.pcprint.core.wsd.WsDiscovery

private const val TAG = "PcPrint"

/**
 * Scanners that only speak WS-Scan ("WSD", the protocol of Windows), found with a WS-Discovery probe sent to
 * the multicast group over UDP; devices answer to the sending socket, so no multicast lock is needed. Each
 * device's metadata says whether it hosts a scan service. Runs only while the person has it turned on.
 */
class WsdDiscovery(private val scope: CoroutineScope, private val pins: CertificatePins) {
    private val _scanners = MutableStateFlow<List<ScannerEntry>>(emptyList())
    val scanners: StateFlow<List<ScannerEntry>> = _scanners
    private var job: Job? = null

    /** Probes again from scratch: devices that stopped answering go away. */
    @Synchronized
    fun refresh() {
        job?.cancel()
        job = scope.launch(Dispatchers.IO) {
            val found = runCatching { findScanners() }.onFailure { Log.w(TAG, "WS-Discovery failed", it) }.getOrDefault(emptyList())
            // A probe still waiting on its socket when stop() came must not bring the list back.
            if (isActive) _scanners.value = found
        }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
        _scanners.value = emptyList()
    }

    private fun findScanners(): List<ScannerEntry> =
        collectMatches().distinctBy { it.address }.mapNotNull(::scannerOf).distinctBy { it.id }.sortedBy { it.name.lowercase() }

    /** Sends the probes (twice: UDP may drop one) and reads the answers for a few seconds. */
    private fun collectMatches(): List<ProbeMatch> = DatagramSocket().use { socket ->
        val group = InetAddress.getByName(WsDiscovery.MULTICAST_V4)
        repeat(PROBE_ROUNDS) {
            WsDiscovery.PROBE_TYPES.forEach { type ->
                val bytes = WsDiscovery.probe(type).toByteArray(Charsets.UTF_8)
                socket.send(DatagramPacket(bytes, bytes.size, group, WsDiscovery.PORT))
            }
        }
        val matches = mutableListOf<ProbeMatch>()
        val buffer = ByteArray(MAX_DATAGRAM)
        val deadline = System.currentTimeMillis() + LISTEN_MS
        while (true) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) break
            socket.soTimeout = left.toInt()
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
            } catch (e: SocketTimeoutException) {
                break
            }
            matches += WsDiscovery.parseMatches(packet.data.copyOf(packet.length))
        }
        matches
    }

    private fun scannerOf(match: ProbeMatch): ScannerEntry? {
        val xAddr = WsDiscovery.pickXAddr(match) ?: return null
        val endpoint = WsDiscovery.endpointOf(xAddr) ?: return null
        return runCatching {
            val transport = SocketTransport(endpoint.host, endpoint.port, endpoint.isTls, pins, METADATA_TIMEOUT_MS)
            WsDiscovery.entryOf(match, WsDiscovery.getMetadata(transport, xAddr, match.address))
        }.onFailure { Log.w(TAG, "No metadata from $xAddr", it) }.getOrNull()
    }

    private companion object {
        const val PROBE_ROUNDS = 2
        const val LISTEN_MS = 4_000L
        const val MAX_DATAGRAM = 65_507
        const val METADATA_TIMEOUT_MS = 8_000
    }
}
