package eu.nosini.unifiedshim.transport.loopback

import android.content.Context
import android.content.pm.PackageManager
import eu.nosini.unifiedshim.common.Config
import eu.nosini.unifiedshim.common.Logx
import eu.nosini.unifiedshim.transport.Auth
import eu.nosini.unifiedshim.transport.BridgeLink
import eu.nosini.unifiedshim.transport.Listener
import eu.nosini.unifiedshim.transport.Pairing
import eu.nosini.unifiedshim.transport.protocol.Frame
import eu.nosini.unifiedshim.transport.withIoDeadline
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Owner-side one-shot connect to the private listener over TCP loopback.
 * The owner is event-driven, so it opens a connection, does its business, and
 * closes.
 */
object LoopbackClient {

    fun connectOnce(
        context: Context,
        port: Int,
        onFrame: (Frame, BridgeLink) -> Unit,
        onClosed: (BridgeLink) -> Unit,
        connectTimeoutMs: Int = CONNECT_TIMEOUT,
        listener: Listener = Listener.DISTRIBUTOR,
    ): BridgeLink? {
        if (Pairing(context).code == null) return null
        val sock = Socket()
        return try {
            sock.tcpNoDelay = true
            sock.connect(InetSocketAddress("127.0.0.1", port), connectTimeoutMs)
            val input = DataInputStream(BufferedInputStream(sock.getInputStream()))
            val output = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))
            sock.soTimeout = AUTH_TIMEOUT
            val keys = sock.withIoDeadline(AUTH_TIMEOUT) {
                Auth.clientHandshake(context, listener, port, input, output)
            }
            if (keys == null) {
                Logx.w("client", "auth handshake failed")
                sock.close()
                return null
            }
            sock.soTimeout = 0
            Logx.i("client", "handshake completed with 127.0.0.1:$port")
            BridgeLink(keys, input, output, sock, "127.0.0.1:$port", onFrame, onClosed).also { it.start() }
        } catch (e: Exception) {
            Logx.d("client", "connect failed: ${e.message}")
            // A cross-profile connect on Android 17+ without the grant times out
            // silently — surface the actual cause instead of a bare timeout.
            if (android.os.Build.VERSION.SDK_INT >= 37 &&
                context.checkSelfPermission(Config.PERM_INTERACT_ACROSS_USERS) != PackageManager.PERMISSION_GRANTED
            ) {
                Logx.w("client", "INTERACT_ACROSS_USERS not granted in this profile — Android 17+ blocks cross-profile loopback (see README)")
            }
            runCatching { sock.close() }
            null
        }
    }

    private const val CONNECT_TIMEOUT = 3_000
    private const val AUTH_TIMEOUT = 5_000
}
