package eu.nosini.unifiedshim.transport

import eu.nosini.unifiedshim.transport.protocol.Frame
import eu.nosini.unifiedshim.transport.protocol.Protocol
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class WriteDeadlineTest {
    @Test fun nonReadingPeerCannotHoldTheWriterIndefinitely() {
        ServerSocket().use { listener ->
            listener.receiveBufferSize = 1024
            listener.bind(InetSocketAddress("127.0.0.1", 0))
            Socket("127.0.0.1", listener.localPort).use { client ->
                client.sendBufferSize = 1024
                listener.accept().use {
                    val link = BridgeLink(
                        SessionKeys(ByteArray(32), ByteArray(32) { 1 }) { true },
                        DataInputStream(client.getInputStream()), DataOutputStream(client.getOutputStream()),
                        client, "test", { _, _ -> }, {},
                    )
                    val frame = Frame(Protocol.PUSH, ByteArray(Frame.MAX_FRAME - 1))
                    val writer = CompletableFuture.runAsync { link.send(frame) }
                    try {
                        writer.get(8, TimeUnit.SECONDS)
                        assertFalse(link.isOpen)
                        assertTrue(client.isClosed)
                    } finally {
                        link.close()
                    }
                }
            }
        }
    }
}
