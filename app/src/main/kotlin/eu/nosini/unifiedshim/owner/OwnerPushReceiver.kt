package eu.nosini.unifiedshim.owner

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import eu.nosini.unifiedshim.common.Logx
import eu.nosini.unifiedshim.role.Role
import eu.nosini.unifiedshim.role.RoleDetector
import eu.nosini.unifiedshim.distributor.UnifiedPush
import org.unifiedpush.android.connector.MessagingReceiver
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Decode connector messages and commit them in arrival order. Neither a slow
 *  bridge session nor a registration sweep occupies the ingestion worker. */
class OwnerPushReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (RoleDetector.detect(context) != Role.OWNER) return
        val pending = goAsync()
        val finished = AtomicBoolean()
        fun finish() {
            if (finished.compareAndSet(false, true)) pending.finish()
        }
        val deadline = timer.schedule({ finish() }, 8, TimeUnit.SECONDS)
        val executor = if (intent.action == UnifiedPush.ACTION_MESSAGE) messages else control
        val work = Runnable {
            try {
                dispatch(context.applicationContext, intent).whenComplete { _, _ ->
                    deadline.cancel(false)
                    finish()
                }
            } catch (e: Exception) {
                Logx.e("owner", "receiver error", e)
                deadline.cancel(false)
                finish()
            }
        }
        try {
            executor.execute(work)
        } catch (_: RejectedExecutionException) {
            deadline.cancel(false)
            Logx.w("owner", "connector queue full, rejecting broadcast without acknowledgement")
            finish()
        }
    }

    internal fun dispatch(context: Context, intent: Intent): CompletableFuture<Unit> {
        var done = CompletableFuture.completedFuture(Unit)
        if (intent.action == UnifiedPush.ACTION_UNREGISTERED) {
            OwnerConnector.receiveUnregistered(context, intent)?.let { OwnerBridge.onUnregistered(context, it) }
            return done
        }
        // Keep per-broadcast state local. The connector maps its internal token
        // back to the distributor instance before invoking any callback.
        object : MessagingReceiver() {
            override fun onMessage(context: Context, message: ByteArray, instance: String) {
                done = OwnerBridge.deliver(context, instance, message)
            }

            override fun onNewEndpoint(context: Context, endpoint: String, instance: String) {
                OwnerBridge.onEndpoint(context, instance, endpoint)
            }

            override fun onRegistrationFailed(context: Context, instance: String) {
                val reason = when (val value = intent.getStringExtra(UnifiedPush.EXTRA_REASON)) {
                    "NETWORK", "ACTION_REQUIRED", "VAPID_REQUIRED" -> value
                    else -> "INTERNAL_ERROR"
                }
                OwnerBridge.registrationFailed(context, instance, reason)
            }
        }.onReceive(context, intent)
        return done
    }

    private companion object {
        fun workers(count: Int, name: String) = ThreadPoolExecutor(
            count, count, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(256),
            java.util.concurrent.ThreadFactory { Thread(it, name).apply { isDaemon = true } },
        )
        val messages = workers(1, "owner-messages")
        val control = workers(2, "owner-control")
        val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "owner-deadline").apply { isDaemon = true } }
    }
}
