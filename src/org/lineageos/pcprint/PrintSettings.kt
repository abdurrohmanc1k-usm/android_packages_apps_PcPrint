package org.lineageos.pcprint

import android.content.Context
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.lineageos.pcprint.core.SaveFolder
import org.lineageos.pcprint.core.SavedPrinter
import org.lineageos.pcprint.core.SavedPrinters
import org.lineageos.pcprint.core.http.CertificatePins
import org.lineageos.pcprint.core.share.ShareDevice
import org.lineageos.pcprint.core.share.ShareDevices

/** What the app keeps between runs: printers added by address and the certificates printers showed. */
class PrintSettings(context: Context) : CertificatePins {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val pins = context.getSharedPreferences("certificates", Context.MODE_PRIVATE)
    private val _saved = MutableStateFlow(SavedPrinters.decode(prefs.getString(KEY_SAVED, "").orEmpty()))
    val saved: StateFlow<List<SavedPrinter>> = _saved

    private val _isWsdEnabled = MutableStateFlow(prefs.getBoolean(KEY_WSD, false))

    /** Whether the app also looks for WS-Scan ("WSD") scanners; off until the person turns it on. */
    val isWsdEnabled: StateFlow<Boolean> = _isWsdEnabled

    fun setWsdEnabled(isEnabled: Boolean) {
        _isWsdEnabled.value = isEnabled
        prefs.edit().putBoolean(KEY_WSD, isEnabled).apply()
    }

    /** The folder the last scans were saved in. */
    var saveFolder: SaveFolder
        get() = SaveFolder.entries.firstOrNull { it.name == prefs.getString(KEY_SAVE_FOLDER, null) } ?: SaveFolder.SCANS
        set(value) = prefs.edit().putString(KEY_SAVE_FOLDER, value.name).apply()

    fun addPrinter(printer: SavedPrinter) = savePrinters(_saved.value.filterNot { it.id == printer.id } + printer)

    fun removePrinter(id: String) = savePrinters(_saved.value.filterNot { it.id == id })

    private fun savePrinters(list: List<SavedPrinter>) {
        _saved.value = list
        prefs.edit().putString(KEY_SAVED, SavedPrinters.encode(list)).apply()
    }

    private val _sharedPrinters = MutableStateFlow(prefs.getStringSet(KEY_SHARED, null).orEmpty().toSet())

    /** The printers the person shares with the network ("Share this printer"); none until they turn one on. */
    val sharedPrinters: StateFlow<Set<String>> = _sharedPrinters

    @Synchronized
    fun setShared(id: String, isShared: Boolean) {
        val others = _sharedPrinters.value - id
        val next = if (isShared) others + id else others
        _sharedPrinters.value = next
        prefs.edit().putStringSet(KEY_SHARED, next).apply()
    }

    private val _shareUuids = MutableStateFlow(decodePairs(prefs.getString(KEY_SHARE_UUIDS, "").orEmpty()))

    /** The printer-uuid each shared printer is announced with, kept so phones know it again after a restart. */
    val shareUuids: StateFlow<Map<String, String>> = _shareUuids

    @Synchronized
    fun shareUuidFor(id: String): String {
        _shareUuids.value[id]?.let { return it }
        val uuid = UUID.randomUUID().toString()
        _shareUuids.value = _shareUuids.value + (id to uuid)
        prefs.edit().putString(KEY_SHARE_UUIDS, encodePairs(_shareUuids.value)).apply()
        return uuid
    }

    private val _isAskingNewDevices = MutableStateFlow(prefs.getBoolean(KEY_SHARE_ASK, true))

    /** Whether the first job of a device that never printed here waits for the person's answer. */
    val isAskingNewDevices: StateFlow<Boolean> = _isAskingNewDevices

    fun setAskingNewDevices(isAsking: Boolean) {
        _isAskingNewDevices.value = isAsking
        prefs.edit().putBoolean(KEY_SHARE_ASK, isAsking).apply()
    }

    private val _shareDevices = MutableStateFlow(ShareDevices.decode(prefs.getString(KEY_SHARE_DEVICES, "").orEmpty()))

    /** Devices the person allowed or blocked. */
    val shareDevices: StateFlow<List<ShareDevice>> = _shareDevices

    @Synchronized
    fun rememberShareDevice(device: ShareDevice) = saveShareDevices(_shareDevices.value.filterNot { it.address == device.address } + device)

    @Synchronized
    fun forgetShareDevice(address: String) = saveShareDevices(_shareDevices.value.filterNot { it.address == address })

    private fun saveShareDevices(devices: List<ShareDevice>) {
        _shareDevices.value = devices
        prefs.edit().putString(KEY_SHARE_DEVICES, ShareDevices.encode(devices)).apply()
    }

    private fun encodePairs(pairs: Map<String, String>): String = pairs.entries.joinToString("\n") { "${it.key}\t${it.value}" }

    private fun decodePairs(text: String): Map<String, String> = text.lines().mapNotNull { line ->
        val value = line.substringAfter('\t', "").ifEmpty { return@mapNotNull null }
        line.substringBefore('\t') to value
    }.toMap()

    /** The loopback port of the USB bridge of each printer that has a queue in the drivers' CUPS. */
    fun usbPorts(): Map<String, Int> = prefs.getString(KEY_USB_PORTS, "").orEmpty().lines().mapNotNull { line ->
        val port = line.substringAfter('\t', "").toIntOrNull() ?: return@mapNotNull null
        line.substringBefore('\t') to port
    }.toMap()

    @Synchronized
    fun portForUsb(key: String): Int {
        val ports = usbPorts()
        ports[key]?.let { return it }
        val port = generateSequence(FIRST_BRIDGE_PORT) { it + 1 }.first { it !in ports.values }
        saveUsbPorts(ports + (key to port))
        return port
    }

    fun forgetUsbPorts() = saveUsbPorts(emptyMap())

    private fun saveUsbPorts(ports: Map<String, Int>) {
        prefs.edit().putString(KEY_USB_PORTS, ports.entries.joinToString("\n") { "${it.key}\t${it.value}" }).apply()
    }

    override fun pinFor(key: String): String? = pins.getString(key, null)

    override fun savePin(key: String, fingerprint: String) {
        pins.edit().putString(key, fingerprint).apply()
    }

    /** After the person accepts a printer's new certificate. */
    fun forgetPin(key: String) {
        pins.edit().remove(key).apply()
    }

    companion object {
        private const val KEY_SAVED = "saved_printers"
        private const val KEY_USB_PORTS = "usb_bridge_ports"
        private const val KEY_WSD = "find_wsd_scanners"
        private const val KEY_SAVE_FOLDER = "scan_save_folder"
        private const val KEY_SHARED = "shared_printers"
        private const val KEY_SHARE_UUIDS = "shared_printer_uuids"
        private const val KEY_SHARE_ASK = "share_ask_new_devices"
        private const val KEY_SHARE_DEVICES = "share_devices"
        private const val FIRST_BRIDGE_PORT = 9101
    }
}
