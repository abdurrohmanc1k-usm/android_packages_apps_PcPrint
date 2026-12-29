package org.lineageos.pcprint.share

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import org.lineageos.pcprint.MainActivity
import org.lineageos.pcprint.R
import org.lineageos.pcprint.services

private const val TAG = "PcPrint"

/**
 * Keeps the app running while a printer is shared, with a quiet notification: the server lives in the
 * app's process (PrinterSharing), this service only keeps that process alive. Nothing runs while no
 * printer is shared.
 */
class SharingService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val sharing = services.sharing
        if (!sharing.isWanted) {
            stopSelf()
            return START_NOT_STICKY
        }
        return try {
            startForeground(ShareNotifications.SHARING_ID, ShareNotifications.sharing(this, sharing.sharedNames()), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            START_STICKY
        } catch (e: ForegroundServiceStartNotAllowedException) {
            Log.e(TAG, "Printer sharing could not stay running", e)
            stopSelf()
            START_NOT_STICKY
        }
    }

    companion object {
        fun start(context: Context) {
            runCatching { context.startForegroundService(Intent(context, SharingService::class.java)) }
                .onFailure { Log.e(TAG, "Printer sharing could not start", it) }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, SharingService::class.java))
        }
    }
}

/** The notifications of printer sharing: the quiet one while sharing, and the question for a new device. */
object ShareNotifications {
    const val SHARING_ID = 0x5348
    private const val CHANNEL_SHARING = "printer_sharing"
    private const val CHANNEL_REQUESTS = "print_requests"

    private fun ensureChannels(context: Context): NotificationManager {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL_SHARING, context.getString(R.string.channel_sharing), NotificationManager.IMPORTANCE_MIN))
        manager.createNotificationChannel(NotificationChannel(CHANNEL_REQUESTS, context.getString(R.string.channel_print_requests), NotificationManager.IMPORTANCE_HIGH))
        return manager
    }

    fun sharing(context: Context, names: List<String>): Notification {
        ensureChannels(context)
        val text = names.takeIf { it.isNotEmpty() }?.let { context.getString(R.string.notification_sharing_text, it.joinToString(", ")) }
            ?: context.getString(R.string.notification_sharing_waiting)
        return Notification.Builder(context, CHANNEL_SHARING)
            .setSmallIcon(R.drawable.ic_printer)
            .setContentTitle(context.getString(R.string.notification_sharing_title))
            .setContentText(text)
            .setContentIntent(openApp(context))
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    /** Shows again the notification while sharing, with the printers shared now. */
    fun updateSharing(context: Context, names: List<String>) {
        ensureChannels(context).notify(SHARING_ID, sharing(context, names))
    }

    fun showRequest(context: Context, address: String, label: String, printerName: String) {
        val manager = ensureChannels(context)
        val notification = Notification.Builder(context, CHANNEL_REQUESTS)
            .setSmallIcon(R.drawable.ic_printer)
            .setContentTitle(context.getString(R.string.notification_request_title, label))
            .setContentText(context.getString(R.string.notification_request_text, label, printerName))
            .setContentIntent(openApp(context))
            .setCategory(Notification.CATEGORY_STATUS)
            .setAutoCancel(false)
            .addAction(Notification.Action.Builder(null, context.getString(R.string.action_allow), answerIntent(context, address, label, isAllowed = true)).build())
            .addAction(Notification.Action.Builder(null, context.getString(R.string.action_block), answerIntent(context, address, label, isAllowed = false)).build())
            .build()
        manager.notify(requestIdOf(address), notification)
    }

    fun cancelRequest(context: Context, address: String) {
        context.getSystemService(NotificationManager::class.java).cancel(requestIdOf(address))
    }

    private fun requestIdOf(address: String): Int = REQUEST_ID_BASE + (address.hashCode() and REQUEST_ID_MASK)

    private fun openApp(context: Context): PendingIntent =
        PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)

    private fun answerIntent(context: Context, address: String, label: String, isAllowed: Boolean): PendingIntent {
        val intent = Intent(context, AccessReceiver::class.java)
            .setAction(if (isAllowed) AccessReceiver.ACTION_ALLOW else AccessReceiver.ACTION_BLOCK)
            .putExtra(AccessReceiver.EXTRA_ADDRESS, address)
            .putExtra(AccessReceiver.EXTRA_LABEL, label)
        val code = requestIdOf(address) * 2 + if (isAllowed) 1 else 0
        return PendingIntent.getBroadcast(context, code, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private const val REQUEST_ID_BASE = 0x10000
    private const val REQUEST_ID_MASK = 0xffff
}

/** The person's answer to "Print from this device?", from the notification's buttons. */
class AccessReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val address = intent.getStringExtra(EXTRA_ADDRESS) ?: return
        val label = intent.getStringExtra(EXTRA_LABEL).orEmpty()
        context.services.sharing.access.answer(address, label, isAllowed = intent.action == ACTION_ALLOW)
    }

    companion object {
        const val ACTION_ALLOW = "org.lineageos.pcprint.share.ALLOW"
        const val ACTION_BLOCK = "org.lineageos.pcprint.share.BLOCK"
        const val EXTRA_ADDRESS = "address"
        const val EXTRA_LABEL = "label"
    }
}

/** Shares the printers again after a restart or an update, when the person left sharing on. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action in ACTIONS) context.services.sharing.start()
    }

    private companion object {
        val ACTIONS = setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)
    }
}
