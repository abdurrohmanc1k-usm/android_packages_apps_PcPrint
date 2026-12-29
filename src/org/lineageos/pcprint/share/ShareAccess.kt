package org.lineageos.pcprint.share

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.net.InetAddress
import org.lineageos.pcprint.PrintSettings
import org.lineageos.pcprint.core.ipp.JobState
import org.lineageos.pcprint.core.share.LocalNetworks
import org.lineageos.pcprint.core.share.Reasons
import org.lineageos.pcprint.core.share.ShareDevice
import org.lineageos.pcprint.core.share.ShareJob

/**
 * Who may print on the shared printers. Blocked devices are refused at once. With "Ask before a new device
 * prints" on, the first job of a device the person never answered for waits (pending-held) while a
 * notification asks; the answer is remembered and every job that waited goes on or is canceled.
 */
class ShareAccess(private val context: Context, private val settings: PrintSettings) {
    private val waiting = mutableMapOf<String, MutableList<Waiting>>()
    private val handler = Handler(Looper.getMainLooper())

    private class Waiting(val job: ShareJob, val onAnswer: (Boolean) -> Unit)

    fun isBlocked(client: InetAddress): Boolean {
        val key = LocalNetworks.keyOf(client)
        return settings.shareDevices.value.any { it.address == key && !it.isAllowed }
    }

    private fun isAllowed(key: String): Boolean = settings.shareDevices.value.any { it.address == key && it.isAllowed }

    /** Runs [onAnswer] with true at once for allowed devices, else after the person answers (false on no answer). */
    fun whenAllowed(job: ShareJob, printerName: String, onAnswer: (Boolean) -> Unit) {
        val key = LocalNetworks.keyOf(job.client)
        if (!settings.isAskingNewDevices.value || isAllowed(key)) return onAnswer(true)
        job.update(JobState.PENDING_HELD, listOf(Reasons.HELD), HELD_MESSAGE)
        val isFirst = synchronized(waiting) {
            val list = waiting.getOrPut(key) { mutableListOf() }
            list += Waiting(job, onAnswer)
            list.size == 1
        }
        if (!isFirst) return
        ShareNotifications.showRequest(context, key, labelOf(job, key), printerName)
        handler.postDelayed({ release(key, isAllowed = false) }, key, ANSWER_TIMEOUT_MS)
    }

    /** The person's answer from the notification: remembered for the device, then the waiting jobs go on. */
    fun answer(address: String, label: String, isAllowed: Boolean) {
        settings.rememberShareDevice(ShareDevice(address, label, isAllowed))
        release(address, isAllowed)
    }

    /** Takes a waiting job out (it was canceled); true when it was waiting here. */
    fun drop(job: ShareJob): Boolean = synchronized(waiting) {
        waiting.values.any { list -> list.removeAll { it.job === job } }
    }

    private fun release(key: String, isAllowed: Boolean) {
        handler.removeCallbacksAndMessages(key)
        ShareNotifications.cancelRequest(context, key)
        val jobs = synchronized(waiting) { waiting.remove(key) }.orEmpty()
        jobs.forEach { it.onAnswer(isAllowed) }
    }

    /** The name a client gave (requesting-user-name) and its address, as the notification shows the device. */
    private fun labelOf(job: ShareJob, key: String): String {
        val user = job.user.takeIf { it.isNotBlank() && it != ANONYMOUS }
        return user?.let { "$it ($key)" } ?: key
    }

    private companion object {
        const val ANSWER_TIMEOUT_MS = 10 * 60 * 1000L
        const val ANONYMOUS = "anonymous"
        const val HELD_MESSAGE = "Waiting for permission on the computer"
    }
}
