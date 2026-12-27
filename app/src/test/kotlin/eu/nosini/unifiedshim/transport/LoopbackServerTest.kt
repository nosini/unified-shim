package eu.nosini.unifiedshim.transport

import android.content.pm.Signature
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
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class LoopbackServerTest {
    private val app = RuntimeEnvironment.getApplication()

    @Test fun stopClosesSilentPeersAndAllowsImmediateRebind() {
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

    @Test fun stopClosesEstablishedLink() {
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
