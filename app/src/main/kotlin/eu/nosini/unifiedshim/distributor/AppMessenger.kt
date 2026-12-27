package eu.nosini.unifiedshim.distributor

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import eu.nosini.unifiedshim.common.Logx
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Sends the standard UnifiedPush connector broadcasts to a registered app.
 * Every broadcast is explicitly targeted at the app's package so it is delivered
 * to a manifest-declared receiver and never leaks to other apps.
 */
class AppMessenger(private val context: Context) {

    fun newEndpoint(app: String, token: String, endpoint: String) {
        Logx.i("msg", "NEW_ENDPOINT -> $app token=$token")
        send(app, UnifiedPush.ACTION_NEW_ENDPOINT) {
            putExtra(UnifiedPush.EXTRA_TOKEN, token)
            putExtra(UnifiedPush.EXTRA_ENDPOINT, endpoint)
        }
    }

    fun registrationFailed(app: String, token: String, reason: String) {
        Logx.w("msg", "REGISTRATION_FAILED -> $app token=$token reason=$reason")
        send(app, UnifiedPush.ACTION_REGISTRATION_FAILED) {
            putExtra(UnifiedPush.EXTRA_TOKEN, token)
            putExtra(UnifiedPush.EXTRA_REASON, reason)
        }
    }

    fun unregistered(app: String, token: String) {
        Logx.i("msg", "UNREGISTERED -> $app token=$token")
        send(app, UnifiedPush.ACTION_UNREGISTERED) {
            putExtra(UnifiedPush.EXTRA_TOKEN, token)
        }
    }

    fun message(app: String, token: String, payload: ByteArray, msgId: Long) {
        Logx.i("msg", "MESSAGE -> $app token=$token ${payload.size}B id=$msgId")
        val binding = ForegroundBinding(context.applicationContext)
        try {
            binding.raise(app)
            send(app, UnifiedPush.ACTION_MESSAGE) {
                putExtra(UnifiedPush.EXTRA_TOKEN, token)
                putExtra(UnifiedPush.EXTRA_BYTES_MESSAGE, payload)
                putExtra(UnifiedPush.EXTRA_MESSAGE, String(payload, StandardCharsets.UTF_8))
                putExtra(UnifiedPush.EXTRA_MESSAGE_ID, msgId.toString())
            }
        } finally {
            binding.releaseAfterMessage()
        }
    }

    private inline fun send(app: String, action: String, build: Intent.() -> Unit) {
        val intent = Intent(action).setPackage(app).apply(build)
        context.sendBroadcast(intent)
    }
}

/** Keep dispatch synchronous on the link reader so PUSH_ACK follows the broadcast.
 *  Older connectors may have no service, and a slow bind must not stall delivery. */
private class ForegroundBinding(private val context: Context) : ServiceConnection {
    private val ready = CountDownLatch(1)
    private var bound = false

    override fun onServiceConnected(name: ComponentName, service: IBinder) = ready.countDown()
    override fun onNullBinding(name: ComponentName) = ready.countDown()
    override fun onServiceDisconnected(name: ComponentName) = ready.countDown()
    override fun onBindingDied(name: ComponentName) = ready.countDown()

    fun raise(app: String) {
        val intent = Intent(UnifiedPush.ACTION_RAISE).setPackage(app)
        bound = try {
            context.bindService(intent, this, Context.BIND_AUTO_CREATE)
        } catch (_: RuntimeException) {
            false
        }
        if (bound) ready.await(250, TimeUnit.MILLISECONDS)
    }

    fun releaseAfterMessage() {
        // Android can retain the connection dispatcher even when bindService fails.
        if (bound) Handler(Looper.getMainLooper()).postDelayed({ release() }, 5_000)
        else release()
    }

    private fun release() {
        try {
            context.unbindService(this)
        } catch (_: IllegalArgumentException) {
            // No dispatcher was registered for this connection.
        }
    }
}
