package eu.nosini.unifiedshim.transport.loopback

import android.content.Context
import eu.nosini.unifiedshim.common.Logx
import eu.nosini.unifiedshim.transport.Auth
import eu.nosini.unifiedshim.transport.BridgeLink
import eu.nosini.unifiedshim.transport.Listener
import eu.nosini.unifiedshim.transport.protocol.Frame
import eu.nosini.unifiedshim.transport.withIoDeadline
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Private-side listener on TCP loopback.
 *
 * We use 127.0.0.1 rather than an abstract unix socket: SELinux MLS blocks
 * `connectto` on a cross-profile unix socket (the category pair encodes the
 * user), but the kernel network stack doesn't enforce that per-peer check, so
 * loopback TCP crosses the shared netns.
 */
class LoopbackServer(
    private val context: Context,
    // Ports to try, in order, on each bind attempt. All profiles share one loopback
    // netns, so a candidate already held by another profile just fails and we walk to
    // the next — the kernel arbitrates. Evaluated fresh per attempt so the persisted
    // last-bound port can lead the list. A single-element list = fixed-port behavior.
    private val candidates: () -> List<Int>,
    private val onFrame: (Frame, BridgeLink) -> Unit,
    private val onLink: (BridgeLink) -> Unit,
    private val onLinkClosed: (BridgeLink) -> Unit,
    private val onBound: (Int) -> Unit = {},
    private val onUnbound: () -> Unit = {},
    private val listener: Listener = Listener.DISTRIBUTOR,
) {
    private val lock = Any()
    private var acceptThread: Thread? = null
    private var serverSocket: ServerSocket? = null
    // A null link reserves a slot during the handshake. Keep the same slot
    // until close so authenticated but idle peers are bounded too.
    private val peers = mutableMapOf<Socket, BridgeLink?>()

    fun start() = synchronized(lock) {
        if (acceptThread != null) return
        val thread = Thread({ bindAndAccept() }, "bridge-accept").apply { isDaemon = true }
        acceptThread = thread
        thread.start()
    }

    private fun bindAndAccept() {
        var backoff = MIN_REBIND_DELAY
        while (true) {
            val ports = candidates()
            val ss = synchronized(lock) {
                // A restart never revives a previous accept loop.
                if (acceptThread !== Thread.currentThread()) return
                bindFirstFree(ports)?.also {
                    serverSocket = it
                    onBound(it.localPort)
                }
            }
            if (ss == null) {
                Logx.w("server", "no candidate port free, retry in ${backoff}ms")
                try {
                    Thread.sleep(backoff)
                } catch (_: InterruptedException) {
                    return
                }
                backoff = (backoff * 2).coerceAtMost(MAX_REBIND_DELAY)
                continue
            }
            backoff = MIN_REBIND_DELAY
            try {
                acceptLoop(ss)
            } finally {
                synchronized(lock) {
                    runCatching { ss.close() }
                    if (serverSocket === ss) {
                        serverSocket = null
                        onUnbound()
                    }
                }
            }
        }
    }

    /** Bind the first free candidate (bind inside the loop — no pre-probe, no TOCTOU). */
    private fun bindFirstFree(ports: List<Int>): ServerSocket? {
        for (port in ports) {
            try {
                return ServerSocket(port, BACKLOG, InetAddress.getByName("127.0.0.1"))
            } catch (e: Exception) {
                Logx.d("server", "bind 127.0.0.1:$port failed: ${e.message}; next candidate")
            }
        }
        return null
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (!ss.isClosed) {
            val sock = try {
                ss.accept()
            } catch (e: Exception) {
                if (!ss.isClosed) Logx.w("server", "accept failed: ${e.message}")
                return
            }
            synchronized(lock) {
                if (serverSocket !== ss || peers.size >= MAX_CONNECTIONS) {
                    runCatching { sock.close() }
                } else {
                    peers[sock] = null
                    Thread({ setUpConnection(sock) }, "bridge-auth").apply { isDaemon = true; start() }
                }
            }
        }
    }

    private fun setUpConnection(sock: Socket) {
        var handedOff = false
        try {
            sock.tcpNoDelay = true
            val input = DataInputStream(BufferedInputStream(sock.getInputStream()))
            val output = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))
            sock.soTimeout = AUTH_TIMEOUT
            val keys = sock.withIoDeadline(AUTH_TIMEOUT) {
                Auth.serverHandshake(context, listener, sock.localPort, input, output)
            }
            if (keys == null) {
                Logx.w("server", "peer failed auth from ${sock.inetAddress?.hostAddress}")
                return
            }
            // Finite idle timeout + keepalive bound a dead-peer leak (owner process
            // killed without a clean FIN); the owner connects per-push and closes
            // within seconds, so it is never legitimately idle this long.
            sock.keepAlive = true
            sock.soTimeout = IDLE_TIMEOUT_MS
            val link = BridgeLink(keys, input, output, sock, "127.0.0.1:${sock.port}", onFrame) {
                synchronized(lock) { peers.remove(sock) }
                onLinkClosed(it)
            }
            synchronized(lock) {
                if (sock !in peers) return
                peers[sock] = link
                onLink(link)
                link.start()
                handedOff = true
            }
        } catch (e: Exception) {
            if (!sock.isClosed) Logx.w("server", "connection setup failed: ${e.message}")
        } finally {
            if (!handedOff) {
                val link = synchronized(lock) { peers.remove(sock) }
                if (link != null) link.close() else runCatching { sock.close() }
            }
        }
    }

    fun stop() {
        val active = synchronized(lock) {
            acceptThread?.interrupt()
            acceptThread = null
            runCatching { serverSocket?.close() }
            if (serverSocket != null) onUnbound()
            serverSocket = null
            peers.toMap().also { peers.clear() }
        }
        // Closing a link invokes application callbacks. Keep those outside the lock.
        for ((socket, link) in active) {
            if (link != null) link.close() else runCatching { socket.close() }
        }
    }

    companion object {
        private const val MAX_CONNECTIONS = 8
        private const val BACKLOG = 8
        private const val AUTH_TIMEOUT = 5_000
        private const val MIN_REBIND_DELAY = 3_000L
        private const val MAX_REBIND_DELAY = 60_000L
        private const val IDLE_TIMEOUT_MS = 120_000
    }
}
