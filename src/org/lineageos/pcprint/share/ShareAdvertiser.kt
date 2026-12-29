package org.lineageos.pcprint.share

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import org.lineageos.pcprint.core.share.ShareRecord

private const val TAG = "PcPrint"

/**
 * Announces the shared printers by DNS-SD over mDNS (NsdManager): one registration per record. A record
 * whose TXT, port or name changed is withdrawn and announced again; records no longer wanted go away.
 */
class ShareAdvertiser(context: Context) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val registrations = mutableMapOf<String, Registration>()

    private class Registration(val record: ShareRecord, val listener: NsdManager.RegistrationListener)

    @Synchronized
    fun update(records: List<ShareRecord>) {
        val wanted = records.associateBy { it.key }
        val stale = registrations.filter { (key, registration) -> wanted[key] != registration.record }.keys.toList()
        stale.forEach(::withdraw)
        wanted.values.filter { it.key !in registrations }.forEach(::announce)
    }

    @Synchronized
    fun stop() = registrations.keys.toList().forEach(::withdraw)

    private fun withdraw(key: String) {
        val registration = registrations.remove(key) ?: return
        runCatching { nsd.unregisterService(registration.listener) }
    }

    private fun announce(record: ShareRecord) {
        val info = NsdServiceInfo().apply {
            serviceName = record.instance
            serviceType = record.type
            port = record.port
        }
        record.txt.forEach { (key, value) -> runCatching { info.setAttribute(key, value) }.onFailure { Log.w(TAG, "TXT $key left out", it) } }
        // The _universal subtype is how iPhones find AirPrint printers.
        runCatching { info.subtypes = record.subtypes }.onFailure { Log.w(TAG, "No DNS-SD subtypes", it) }
        val listener = Listener(record.key)
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onSuccess { registrations[record.key] = Registration(record, listener) }
            .onFailure { Log.w(TAG, "Cannot announce ${record.key}", it) }
    }

    private class Listener(private val key: String) : NsdManager.RegistrationListener {
        override fun onServiceRegistered(info: NsdServiceInfo) = Unit

        override fun onRegistrationFailed(info: NsdServiceInfo?, errorCode: Int) {
            Log.w(TAG, "Announcing $key failed: $errorCode")
        }

        override fun onServiceUnregistered(info: NsdServiceInfo?) = Unit

        override fun onUnregistrationFailed(info: NsdServiceInfo?, errorCode: Int) = Unit
    }
}
