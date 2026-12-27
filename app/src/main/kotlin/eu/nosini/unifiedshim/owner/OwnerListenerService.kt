package eu.nosini.unifiedshim.owner

import eu.nosini.unifiedshim.common.BridgeStatus
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import eu.nosini.unifiedshim.common.Config
import eu.nosini.unifiedshim.common.Logx
import eu.nosini.unifiedshim.common.Notifications

/**
 * Optional owner-side foreground service (auto-provision). OFF by default — it is
 * the only persistent component in the owner profile, so it exists solely to keep
 * the nudge listener up while the owner app is *closed*, letting a distributor
 * provision the event-driven owner the instant a registration changes.
 *
 * Thin FGS shell around [NudgeListener]: it just holds the listener alive under the
 * "fgs" tag. The owner Activity holds it under "activity" while its screen is open,
 * so both share one listener with no double-bind.
 */
class OwnerListenerService : Service() {

    override fun onCreate() {
        super.onCreate()
        if (!Notifications.promote(this, Notifications.NOTIF_ID_OWNER, "Auto-provision listener active")) {
            startFailed = true
            BridgeStatus.changed()
            return
        }
        startFailed = false
        running = true
        BridgeStatus.changed()
        NudgeListener.acquire(applicationContext, "fgs")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int =
        if (running) START_STICKY else START_NOT_STICKY

    override fun onDestroy() {
        running = false
        BridgeStatus.changed()
        NudgeListener.release("fgs")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        /** Best-effort: whether the listener FGS is currently up in this process. */
        @Volatile var startFailed = false
            private set

        @Volatile var running = false
            private set

        fun setEnabled(context: Context, enable: Boolean): Boolean {
            return try {
                if (enable) ensureStarted(context) else stop(context)
                Config(context).ownerListenerEnabled = enable
                true
            } catch (e: RuntimeException) {
                Logx.e("ownerL", "could not change listener state", e)
                false
            }
        }

        fun ensureStarted(context: Context) {
            checkNotNull(context.startForegroundService(Intent(context, OwnerListenerService::class.java)))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, OwnerListenerService::class.java))
        }
    }
}
