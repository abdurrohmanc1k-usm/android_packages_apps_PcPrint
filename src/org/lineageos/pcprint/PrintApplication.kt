package org.lineageos.pcprint

import android.app.Application
import android.content.Context
import android.provider.Settings
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.lineageos.pcprint.core.Endpoint
import org.lineageos.pcprint.core.Origin
import org.lineageos.pcprint.core.PrinterEntry
import org.lineageos.pcprint.core.ScannerEntry
import org.lineageos.pcprint.core.ServiceRecords
import org.lineageos.pcprint.core.escl.EsclClient
import android.hardware.usb.UsbManager
import org.lineageos.pcprint.drivers.CupsDrivers
import org.lineageos.pcprint.drivers.DriversState
import org.lineageos.pcprint.net.NetworkDiscovery
import org.lineageos.pcprint.net.WsdDiscovery
import org.lineageos.pcprint.share.PrinterSharing
import org.lineageos.pcprint.usb.UsbBridge
import org.lineageos.pcprint.usb.UsbIppDevice
import org.lineageos.pcprint.usb.UsbPrinters

class PrintApplication : Application() {
    lateinit var services: PrintServices
        private set

    override fun onCreate() {
        super.onCreate()
        services = PrintServices(this)
    }
}

val Context.services: PrintServices get() = (applicationContext as PrintApplication).services

/**
 * What the app's windows and the print service share: the devices found on the network and on USB,
 * the printers added by address, connections and the last known state of each printer.
 */
class PrintServices(val app: Application) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val settings = PrintSettings(app)
    val network = NetworkDiscovery(app)
    val usb = UsbPrinters(app)
    val connections = Connections(usb, settings, ::userName, ::language)
    val status = PrinterStatusRepository(connections)
    val drivers = CupsDrivers(app, settings::portForUsb, ::userName)
    val usbBridge = UsbBridge(app.getSystemService(UsbManager::class.java), settings::portForUsb)
    val wsd = WsdDiscovery(scope, settings)

    /** USB printers whose eSCL server answered: they scan too. */
    private val usbScanners = MutableStateFlow<Set<String>>(emptySet())
    private val probedUsb = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    val printers: StateFlow<List<PrinterEntry>> = combine(network.records, usb.devices, settings.saved, drivers.queues, settings.shareUuids) { records, devices, saved, queues, shared ->
        // This computer's own shared printers come back from the network: they are not listed twice.
        val own = shared.values.toSet()
        val found = ServiceRecords.printersOf(records.values.toList()).filterNot { it.uuid?.lowercase()?.removePrefix("urn:uuid:") in own }
        val foundKeys = found.flatMap { it.endpoints }.map { it.key }.toSet()
        val added = saved.filterNot { it.endpoint.key in foundKeys }.map { it.toEntry() }
        (devices.map(::usbPrinterOf) + found + added + queues).sortedWith(compareBy({ it.origin != Origin.USB }, { it.name.lowercase() }))
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    val scanners: StateFlow<List<ScannerEntry>> = combine(network.records, usb.devices, usbScanners, wsd.scanners) { records, devices, scanning, wsdFound ->
        val found = ServiceRecords.scannersOf(records.values.toList())
        val usbFound = devices.filter { it.key in scanning }.map(::usbScannerOf)
        (usbFound + found + withoutEsclTwins(wsdFound, found)).sortedWith(compareBy({ it.origin != Origin.USB }, { it.name.lowercase() }))
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** A scanner that speaks both is used over eSCL: same id (UUID) or same address. */
    private fun withoutEsclTwins(wsdFound: List<ScannerEntry>, found: List<ScannerEntry>): List<ScannerEntry> {
        val ids = found.map { it.id }.toSet()
        val hosts = found.flatMap { it.endpoints }.filterIsInstance<Endpoint.Network>().map { it.host }.toSet()
        return wsdFound.filter { entry -> entry.id !in ids && entry.endpoints.filterIsInstance<Endpoint.Network>().none { it.host in hosts } }
    }

    private var users = 0

    /** Printers shared with phones and other computers on the network (off until the person shares one). */
    val sharing = PrinterSharing(this)

    init {
        usb.devices.onEach { devices -> devices.filter { probedUsb.add(it.key) }.forEach(::probeUsbScanner) }.launchIn(scope)
        settings.isWsdEnabled.onEach { refreshWsd() }.launchIn(scope)
        sharing.start()
    }

    /** WS-Scan discovery runs while a window or the print service is open and the person turned it on. */
    @Synchronized
    private fun refreshWsd() {
        if (users > 0 && settings.isWsdEnabled.value) wsd.refresh() else wsd.stop()
    }

    /** The app's windows and the print service each start discovery while they need it. */
    @Synchronized
    fun startDiscovery() {
        users++
        if (users > 1) return
        network.start()
        usb.start()
        refreshDrivers()
        refreshWsd()
    }

    /** Reads the drivers' state and queues, and keeps a USB bridge for every USB printer with a queue. */
    fun refreshDrivers() {
        scope.launch(Dispatchers.IO) {
            drivers.refresh()
            val keys = if (drivers.state.value is DriversState.Ready) settings.usbPorts().keys else emptySet()
            usbBridge.serve(keys)
        }
    }

    @Synchronized
    fun stopDiscovery() {
        users = (users - 1).coerceAtLeast(0)
        if (users > 0) return
        network.stop()
        wsd.stop()
    }

    fun refreshDiscovery() {
        network.restart()
        usb.refresh()
        refreshDrivers()
        refreshWsd()
    }

    private fun usbPrinterOf(device: UsbIppDevice) = PrinterEntry(
        id = "usb:${device.key}",
        name = device.name.ifBlank { device.maker },
        model = listOf(device.maker, device.name).filter { it.isNotBlank() }.joinToString(" "),
        location = "",
        endpoints = listOf(Endpoint.Usb(device.key, "/ipp/print")),
        origin = Origin.USB,
    )

    private fun usbScannerOf(device: UsbIppDevice) = ScannerEntry(
        id = "usbscan:${device.key}",
        name = device.name.ifBlank { device.maker },
        model = listOf(device.maker, device.name).filter { it.isNotBlank() }.joinToString(" "),
        endpoints = listOf(Endpoint.Usb(device.key, "/eSCL")),
        origin = Origin.USB,
    )

    private fun probeUsbScanner(device: UsbIppDevice) {
        scope.launch(Dispatchers.IO) {
            val transport = usb.transportFor(device.key) ?: return@launch
            val hasScanner = runCatching { EsclClient(transport, "/eSCL").capabilities() }.isSuccess
            if (hasScanner) usbScanners.value = usbScanners.value + device.key
        }
    }

    /** The computer's name: printers show it as the owner of each job. */
    fun userName(): String = Settings.Global.getString(app.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() } ?: "LineageOS"

    fun language(): String = Locale.getDefault().toLanguageTag().lowercase()
}
