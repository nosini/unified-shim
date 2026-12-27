package eu.nosini.unifiedshim.distributor

import eu.nosini.unifiedshim.transport.BridgeLink
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

@RunWith(RobolectricTestRunner::class)
class DistributorControllerTest {
    private val app = RuntimeEnvironment.getApplication()
    private val store = EndpointStore.get(app)
    private var nudges = 0
    private val controller = DistributorController(store, AppMessenger(app)) { nudges++ }
    private val output = ByteArrayOutputStream()
    private val link = BridgeLink(
        DataInputStream(byteArrayOf().inputStream()), DataOutputStream(output), {}, "test",
        controller::onFrame, controller::onOwnerLinkClosed,
    )

    @Test fun registrationChangesDeferOneNudgeWithoutWritingToLiveLink() {
        controller.onOwnerLinkReady(link)
        val snapshotSize = output.size()
        assertTrue(snapshotSize > 0)
        controller.onRegister("first", "test.app")
        controller.onUnregister("first")
        assertEquals(snapshotSize, output.size())
        assertTrue(link.isOpen)
        assertEquals(0, nudges)
        link.close()
        assertEquals(1, nudges)
    }
}
