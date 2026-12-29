package org.lineageos.pcprint.share

import android.net.ConnectivityManager
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.lineageos.pcprint.PrintServices
import org.lineageos.pcprint.core.Origin
import org.lineageos.pcprint.core.PrinterEntry
import org.lineageos.pcprint.core.ipp.IppGroup
import org.lineageos.pcprint.core.ipp.JobState
import org.lineageos.pcprint.core.share.HostHeaders
import org.lineageos.pcprint.core.share.IppShareServer
import org.lineageos.pcprint.core.share.LocalNetworks
import org.lineageos.pcprint.core.share.Reasons
import org.lineageos.pcprint.core.share.ServerSockets
import org.lineageos.pcprint.core.share.ShareBackend
import org.lineageos.pcprint.core.share.ShareHttpServer
import org.lineageos.pcprint.core.share.ShareIdentity
import org.lineageos.pcprint.core.share.ShareJob
import org.lineageos.pcprint.core.share.ShareQueue
import org.lineageos.pcprint.core.share.ShareRecords
import org.lineageos.pcprint.core.share.Subnet

private const val TAG = "PcPrint"

/** A printer this computer shares, and the entry it prints on. */
data class SharedPrinter(val entry: PrinterEntry, val identity: ShareIdentity)

enum class SharingStatus { OFF, ON, FAILED }

/**
 * Printer sharing: an IPP Everywhere / AirPrint printer on this computer for each printer the person
 * shares, announced by DNS-SD so phones (iPhone AirPrint, Android's default print service, Mopria) and
 * other computers find it. Jobs print through the app's own paths (network, IPP over USB, the drivers'
 * CUPS). The server runs only while at least one shared printer is present; a foreground service keeps
 * the app alive meanwhile.
 */
class PrinterSharing(private val services: PrintServices) : ShareBackend {
    private val app = services.app
    private val settings = services.settings
    private val startedAt = SystemClock.elapsedRealtime()
    private val spool = File(app.cacheDir, "shared")
    private val queue = ShareQueue()
    private val ipp = IppShareServer(this, queue, spool)
    private val http = ShareHttpServer(ipp, this, ::upTime)
    private val advertiser = ShareAdvertiser(app)
    @Volatile private var active: Map<String, SharedPrinter> = emptyMap()
    private val forwarder = ShareForwarder(app, services, queue, ::upTime) { job -> active[job.printerId]?.let { targetAttributes(it.identity) } }
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private val targets = ConcurrentHashMap<String, CachedAttributes>()
    private val lock = Mutex()
    private val isStarted = AtomicBoolean(false)
    val access = ShareAccess(app, settings)

    private var holdsDiscovery = false
    private var isServiceOn = false

    private val _status = MutableStateFlow(SharingStatus.OFF)
    val status: StateFlow<SharingStatus> = _status

    private class CachedAttributes(val group: IppGroup, val at: Long)

    /** Whether the person shares any printer: the foreground service stays only then. */
    val isWanted: Boolean get() = settings.sharedPrinters.value.isNotEmpty()

    fun sharedNames(): List<String> = active.values.map { it.identity.name }

    /** The announced name of a shared printer, as the card shows it. */
    fun nameOf(entry: PrinterEntry): String = nameFor(entry)

    /** Follows the "Share this printer" switches and the printers present; safe to call again. */
    fun start() {
        if (!isStarted.compareAndSet(false, true)) return
        services.scope.launch {
            combine(settings.sharedPrinters, services.printers) { ids, printers -> ids to printers.filter { it.id in ids } }
                .distinctUntilChanged()
                .collectLatest { (ids, entries) -> lock.withLock { applyShares(ids, entries) } }
        }
        services.scope.launch {
            while (true) {
                delay(REFRESH_MS)
                lock.withLock { if (http.isRunning) advertise(active.values.toList()) }
            }
        }
    }

    private suspend fun applyShares(ids: Set<String>, entries: List<PrinterEntry>) {
        holdSources(ids.isNotEmpty())
        keepAlive(ids.isNotEmpty())
        val printers = entries.map { SharedPrinter(it, identityOf(it)) }
        active = printers.associateBy { it.identity.id }
        if (printers.isEmpty()) return stopServing(ids.isNotEmpty())
        if (!startServing()) return
        advertise(printers)
        ShareNotifications.updateSharing(app, sharedNames())
    }

    /** USB printers and the drivers' queues are only listed while something looks for them. */
    private fun holdSources(isWanted: Boolean) {
        if (isWanted == holdsDiscovery) return
        holdsDiscovery = isWanted
        if (isWanted) services.startDiscovery() else services.stopDiscovery()
    }

    private fun keepAlive(isWanted: Boolean) {
        if (isWanted == isServiceOn) return
        isServiceOn = isWanted
        if (isWanted) SharingService.start(app) else SharingService.stop(app)
    }

    /** Listens on the IPP ports; false (and the FAILED state) when the plain port cannot be opened. */
    private suspend fun startServing(): Boolean = withContext(Dispatchers.IO) {
        if (http.isRunning) return@withContext true
        spool.mkdirs()
        spool.listFiles()?.forEach { it.delete() }
        val plain = ServerSockets.bind(PLAIN_PORT) { ServerSocket() }
        if (plain == null) {
            Log.e(TAG, "Printer sharing cannot listen")
            _status.value = SharingStatus.FAILED
            return@withContext false
        }
        http.start(plain, ServerTls.bind(TLS_PORT, services.userName()))
        _status.value = SharingStatus.ON
        true
    }

    /** No shared printer is present: nothing listens and nothing is announced. */
    private fun stopServing(isWanted: Boolean) {
        advertiser.stop()
        http.stop()
        targets.clear()
        _status.value = SharingStatus.OFF
        if (isWanted) ShareNotifications.updateSharing(app, emptyList())
    }

    private suspend fun advertise(printers: List<SharedPrinter>) {
        val ports = http.ports
        val admin = addressOf()?.let { "http://${HostHeaders.literalOf(it)}:${ports.plain}/" }
        val records = printers.flatMap { printer ->
            ShareRecords.recordsOf(printer.identity, services.status.descriptionFor(printer.entry), ports, admin)
        }
        advertiser.update(records)
    }

    private fun identityOf(entry: PrinterEntry): ShareIdentity {
        val uuid = settings.shareUuidFor(entry.id)
        return ShareIdentity(uuid.replace("-", "").take(ID_LENGTH), nameFor(entry), uuid, entry.model.ifBlank { entry.name })
    }

    /** "Printer @ Computer", the way shared printers are usually named. */
    private fun nameFor(entry: PrinterEntry): String = "${entry.name.ifBlank { entry.model }} @ ${services.userName()}"

    // ShareBackend.

    override fun printerAt(path: String): ShareIdentity? = ShareIdentity.idOf(path)?.let { active[it]?.identity }

    override fun printers(): List<ShareIdentity> = active.values.map { it.identity }

    override fun targetAttributes(printer: ShareIdentity): IppGroup? {
        val shared = active[printer.id] ?: return null
        val now = SystemClock.elapsedRealtime()
        targets[printer.id]?.takeIf { now - it.at < ATTRIBUTES_TTL_MS }?.let { return it.group }
        val group = runCatching { services.connections.withPrinter(shared.entry) { it.getPrinterAttributes() } }
            .onFailure { Log.w(TAG, "Shared printer ${shared.entry.id} did not answer", it) }
            .getOrNull() ?: return null
        targets[printer.id] = CachedAttributes(group, now)
        return group
    }

    override fun isLocal(client: InetAddress): Boolean = LocalNetworks.contains(subnets(), client)

    override fun mayPrint(client: InetAddress): Boolean = isLocal(client) && !access.isBlocked(client)

    override fun submit(job: ShareJob) {
        val printer = active[job.printerId] ?: return queue.finish(job, JobState.ABORTED, Reasons.ABORTED, upTime())
        access.whenAllowed(job, printer.identity.name) { isAllowed ->
            if (isAllowed) forwarder.submit(job, printer.entry) else queue.finish(job, JobState.CANCELED, Reasons.CANCELED_AT_DEVICE, upTime())
        }
    }

    override fun cancel(job: ShareJob) {
        job.isCancelRequested = true
        if (access.drop(job)) return queue.finish(job, JobState.CANCELED, Reasons.CANCELED_BY_USER, upTime())
        forwarder.cancel(job)
    }

    // Network.

    private fun linkAddresses() = connectivity?.allNetworks.orEmpty().asSequence()
        .mapNotNull { connectivity?.getLinkProperties(it) }
        .flatMap { it.linkAddresses.asSequence() }

    private fun subnets(): List<Subnet> = linkAddresses().map { Subnet(it.address, it.prefixLength) }.toList()

    /** An IPv4 address of this computer for the records' web page link. */
    private fun addressOf(): InetAddress? = linkAddresses().map { it.address }.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }

    /** Seconds since sharing started, at least 1 (printer-up-time). */
    private fun upTime(): Int = ((SystemClock.elapsedRealtime() - startedAt) / 1000).toInt() + 1

    companion object {
        /** Printers this computer can share: on its USB, behind its drivers, or reached by its address. */
        val SHAREABLE = setOf(Origin.USB, Origin.DRIVER, Origin.ADDED)

        /** 631 needs root; these are tried first and any free port is used when they are taken. */
        private const val PLAIN_PORT = 8632
        private const val TLS_PORT = 8633
        private const val ID_LENGTH = 12
        private const val ATTRIBUTES_TTL_MS = 10_000L
        private const val REFRESH_MS = 60_000L
    }
}
