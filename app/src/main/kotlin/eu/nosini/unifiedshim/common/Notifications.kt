package eu.nosini.unifiedshim.common

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.pm.ServiceInfo
import android.os.Build
import android.content.Context
import android.content.Intent
import eu.nosini.unifiedshim.ui.MainActivity

/** Foreground-service notification plumbing, shared by both roles. */
object Notifications {
    const val CHANNEL_ID = "unifiedshim_fgs"
    const val NOTIF_ID = 1

    /** Distinct id for the optional owner-side auto-provision listener FGS, so it
     *  doesn't collide with the distributor FGS notification if both ever coexist. */
    const val NOTIF_ID_OWNER = 2

    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Push bridge",
                NotificationManager.IMPORTANCE_MIN,
            ).apply { description = "Keeps the UnifiedPush bridge running" }
            nm.createNotificationChannel(ch)
        }
    }

    fun promote(service: Service, id: Int, text: String): Boolean {
        return try {
            val notification = build(service, text)
            if (Build.VERSION.SDK_INT >= 34) {
                service.startForeground(id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                service.startForeground(id, notification)
            }
            true
        } catch (e: RuntimeException) {
            Logx.e("service", "foreground promotion failed", e)
            service.stopSelf()
            false
        }
    }

    private fun build(context: Context, text: String): Notification {
        ensureChannel(context)
        val tap = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(context, CHANNEL_ID)
            .setContentTitle("UnifiedShim")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .setContentIntent(tap)
            .build()
    }
}
