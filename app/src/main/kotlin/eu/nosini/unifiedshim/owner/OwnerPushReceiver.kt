package eu.nosini.unifiedshim.owner

import android.content.Context
import android.content.Intent
import eu.nosini.unifiedshim.common.Logx
import eu.nosini.unifiedshim.distributor.UnifiedPush
import org.unifiedpush.android.connector.MessagingReceiver

/**
 * Owner-side UnifiedPush connector. Registered with the ntfy app, this is what
 * the ntfy app wakes when a push arrives. The connector maps its internal token
 * back to the *instance* we registered — which is the private side's token — so
 * every callback already carries the right key to forward across the socket.
 *
 * The forwarding work blocks on a localhost round-trip, so we move the connector's
 * dispatch off the main thread with goAsync() while keeping the process alive.
 */
class OwnerPushReceiver : MessagingReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        Thread {
            try {
                val worker = Thread {
                    try {
                        if (intent.action == UnifiedPush.ACTION_UNREGISTERED) {
                            OwnerConnector.receiveUnregistered(context, intent)?.let {
                                OwnerBridge.onUnregistered(context, it)
                            }
                        } else {
                            super.onReceive(context, intent)
                        }
                    } catch (e: Exception) {
                        Logx.e("owner", "receiver error", e)
                    }
                }.apply { isDaemon = true }
                worker.start()
                // A slow sweep must not hold the broadcast token until the system
                // kills us; the push itself is already durably enqueued by deliver().
                worker.join(MAX_WORK_MS)
                if (worker.isAlive) {
                    Logx.w("owner", "connector work still running after ${MAX_WORK_MS}ms; finishing broadcast")
                }
            } catch (e: Exception) {
                Logx.e("owner", "receiver error", e)
            } finally {
                pending.finish()
            }
        }.apply { isDaemon = true }.start()
    }

    override fun onMessage(context: Context, message: ByteArray, instance: String) {
        Logx.i("owner", "ntfy push for instance=$instance ${message.size}B")
        OwnerBridge.deliver(context, token = instance, payload = message)
    }

    override fun onNewEndpoint(context: Context, endpoint: String, instance: String) {
        Logx.i("owner", "ntfy endpoint for instance=$instance")
        OwnerBridge.onEndpoint(context, token = instance, endpoint = endpoint)
    }

    override fun onRegistrationFailed(context: Context, instance: String) {
        Logx.w("owner", "ntfy registration failed for instance=$instance")
        OwnerBridge.registrationFailed(context, token = instance, reason = "INTERNAL_ERROR")
    }

    private companion object {
        const val MAX_WORK_MS = 8_000L
    }
}
