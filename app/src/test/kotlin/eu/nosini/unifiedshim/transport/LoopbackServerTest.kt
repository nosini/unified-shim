package eu.nosini.unifiedshim.transport

import android.content.ContextWrapper
import android.content.pm.Signature
import eu.nosini.unifiedshim.transport.protocol.Frame
import android.content.pm.SigningInfo
import eu.nosini.unifiedshim.transport.loopback.LoopbackClient
import eu.nosini.unifiedshim.transport.loopback.LoopbackServer
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class LoopbackServerTest {
    private val app = RuntimeEnvironment.getApplication()

    @Test fun stopClosesSilentPeersAndAllowsImmediateRebind() {
        Pairing(app).generate()
        var port = 0
        repeat(20) {
            val bound = CompletableFuture<Int>()
            val server = LoopbackServer(app, { listOf(port) }, { _, _ -> }, {}, {}, { bound.complete(it) })
            server.start()
            try {
                port = bound.get(1, TimeUnit.SECONDS)
                Socket("127.0.0.1", port).use { client ->
                    client.soTimeout = 500
                    Thread.sleep(10)
                    server.stop()
                    assertEquals(-1, client.getInputStream().read())
                }
            } finally {
                server.stop()
            }
        }
    }

    @Before fun installSigner() {
        val info = shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName)
        info.signingInfo = SigningInfo().apply {
            shadowOf(this).setSignatures(arrayOf(Signature(byteArrayOf(1, 2, 3))))
        }
    }

    @Test fun matchingPublicSignerAloneCannotEstablishALink() {
        val bound = CompletableFuture<Int>()
        val server = LoopbackServer(app, { listOf(0) }, { _, _ -> }, {}, {}, { bound.complete(it) })
        server.start()
        try {
            val client = LoopbackClient.connectOnce(app, bound.get(3, TimeUnit.SECONDS), { _, _ -> }, {})
            client?.close()
            assertNull(client)
        } finally {
            server.stop()
        }
    }

    @Test fun separateProfilesMustAgreeOnCodeAndListener() {
        val other = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("second-$name", mode)
        }
        val owner = Pairing(app)
        val code = owner.generate()
        val distributor = Pairing(other)
        distributor.generate()
        val bound = CompletableFuture<Int>()
        val received = CompletableFuture<Frame>()
        val server = LoopbackServer(
            app, { listOf(0) }, { frame, _ -> received.complete(frame) }, {}, {},
            { bound.complete(it) }, listener = Listener.NUDGE,
        )
        server.start()
        try {
            val port = bound.get(3, TimeUnit.SECONDS)
            fun connect(listener: Listener) = LoopbackClient.connectOnce(other, port, { _, _ -> }, {}, listener = listener)
            assertNull(connect(Listener.NUDGE))
            assertTrue(distributor.importCode(code.chunked(8).joinToString(" ")))
            assertFalse(distributor.importCode(code.dropLast(1) + if (code.last() == 'A') "B" else "A"))
            assertEquals(code, Pairing(other).code)
            assertNull(connect(Listener.DISTRIBUTOR))
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 2_000
                val wrongPort = if (port == 28472) 28473 else 28472
                assertNull(Auth.clientHandshake(
                    other, Listener.NUDGE, wrongPort,
                    DataInputStream(socket.getInputStream()), DataOutputStream(socket.getOutputStream()),
                ))
            }
            val client = requireNotNull(connect(Listener.NUDGE))
            try {
                client.send(Frame(1, byteArrayOf(42)))
                assertArrayEquals(byteArrayOf(42), received.get(2, TimeUnit.SECONDS).body)
                distributor.generate()
                client.send(Frame(1, byteArrayOf(43)))
                assertFalse(client.isOpen)
            } finally {
                client.close()
            }
        } finally {
            server.stop()
        }
    }

    @Test fun stopClosesEstablishedLink() {
        Pairing(app).generate()
        val bound = CompletableFuture<Int>()
        val connected = CompletableFuture<BridgeLink>()
        val closed = CompletableFuture<Unit>()
        val server = LoopbackServer(app, { listOf(0) }, { _, _ -> }, { connected.complete(it) }, {}, { bound.complete(it) })
        server.start()
        try {
            val client = LoopbackClient.connectOnce(app, bound.get(3, TimeUnit.SECONDS), { _, _ -> }, { closed.complete(Unit) })!!
            try {
                val peer = connected.get(3, TimeUnit.SECONDS)
                server.stop()
                closed.get(1, TimeUnit.SECONDS)
                assertFalse(peer.isOpen)
            } finally {
                client.close()
            }
        } finally {
            server.stop()
        }
    }

    @Test fun silentPeersHaveBoundedConcurrency() {
        Pairing(app).generate()
        val bound = CompletableFuture<Int>()
        val server = LoopbackServer(app, { listOf(0) }, { _, _ -> }, {}, {}, { bound.complete(it) })
        val clients = mutableListOf<Socket>()
        server.start()
        try {
            val port = bound.get(3, TimeUnit.SECONDS)
            repeat(16) {
                clients.add(Socket("127.0.0.1", port))
                Thread.sleep(5)
            }
            clients.last().soTimeout = 500
            assertEquals(-1, clients.last().getInputStream().read())
            assertTrue(Thread.getAllStackTraces().keys.count { it.name == "bridge-auth" } <= 8)
        } finally {
            server.stop()
            clients.forEach { it.close() }
        }
    }
}
