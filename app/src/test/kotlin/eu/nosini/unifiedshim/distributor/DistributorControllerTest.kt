package eu.nosini.unifiedshim.distributor

import eu.nosini.unifiedshim.transport.BridgeLink
import eu.nosini.unifiedshim.transport.SessionKeys
import eu.nosini.unifiedshim.transport.protocol.Protocol
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

@RunWith(RobolectricTestRunner::class)
class DistributorControllerTest {
    private val app = RuntimeEnvironment.getApplication()
    private val store = EndpointStore(app)
    private var nudges = 0
    private val controller = DistributorController(store, AppMessenger(app)) { nudges++ }
    private val output = ByteArrayOutputStream()
    private val peer = SessionKeys(ByteArray(32) { 1 }, ByteArray(32)) { true }
    private val link = BridgeLink(
        SessionKeys(ByteArray(32), ByteArray(32) { 1 }) { true },
        DataInputStream(byteArrayOf().inputStream()), DataOutputStream(output), {}, "test",
        controller::onFrame, controller::onOwnerLinkClosed,
    )

    @Test fun registrationChangesDeferOneNudgeWithoutWritingToLiveLink() {
        controller.onOwnerLinkReady(link)
        val snapshotSize = output.size()
        assertTrue(snapshotSize > 0)
        controller.onRegister("first", "test.app")
        controller.onUnregister("first", "test.app")
        assertEquals(snapshotSize, output.size())
        assertTrue(link.isOpen)
        assertEquals(0, nudges)
        link.close()
        assertEquals(1, nudges)
    }

    @Test fun failureRetiresOnlyPendingTokensAndRepliesOnce() {
        controller.onRegister("pending", "test.app")
        controller.onRegister("live", "test.app")
        store.setEndpoint("live", "https://example.org/push")
        controller.onOwnerLinkReady(link)
        for (token in listOf("pending", "pending", "live", "missing")) {
            controller.onFrame(Protocol.registrationFailed(token, "NETWORK"), link)
        }
        assertNull(store.byToken("pending"))
        assertEquals(listOf("live"), store.activeTokens())
        assertEquals("https://example.org/push", store.byToken("live")?.endpoint)
        assertTrue(store.deprovisionTokens().isEmpty())
        val reply = shadowOf(app).broadcastIntents.single { it.action == UnifiedPush.ACTION_REGISTRATION_FAILED }
        assertEquals("test.app", reply.`package`)
        assertEquals("pending", reply.getStringExtra(UnifiedPush.EXTRA_TOKEN))
        assertEquals("NETWORK", reply.getStringExtra(UnifiedPush.EXTRA_REASON))
    }

    @Test fun oversizedPushIsAcknowledgedWithoutBroadcastAndNextPushStillWorks() {
        controller.onRegister("live", "test.app")
        controller.onFrame(Protocol.push(1, "live", ByteArray(65537)), link)
        controller.onFrame(Protocol.push(2, "live", byteArrayOf(5)), link)
        val messages = shadowOf(app).broadcastIntents.filter { it.action == UnifiedPush.ACTION_MESSAGE }
        assertEquals("2", messages.single().getStringExtra(UnifiedPush.EXTRA_MESSAGE_ID))
        val input = DataInputStream(output.toByteArray().inputStream())
        for (id in 1L..2L) {
            val ack = peer.reader.read(input)
            assertEquals(Protocol.PUSH_ACK, ack.type)
            assertEquals(id, Protocol.parseJson(ack).getLong("msgId"))
        }
    }

    @Test fun concurrentDuplicatesDispatchOnlyOnce() {
        controller.onRegister("live", "test.app")
        val frame = Protocol.push(7, "live", byteArrayOf(1))
        val barrier = java.util.concurrent.CyclicBarrier(4)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        try {
            val workers = List(4) {
                pool.submit {
                    barrier.await(3, java.util.concurrent.TimeUnit.SECONDS)
                    controller.onFrame(frame, link)
                }
            }
            workers.forEach { it.get(5, java.util.concurrent.TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        val messages = shadowOf(app).broadcastIntents.filter { it.action == UnifiedPush.ACTION_MESSAGE }
        assertEquals(1, messages.size)
        val input = DataInputStream(output.toByteArray().inputStream())
        repeat(4) { assertEquals(Protocol.PUSH_ACK, peer.reader.read(input).type) }
    }
}
