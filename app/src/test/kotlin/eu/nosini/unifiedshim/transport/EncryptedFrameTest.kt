package eu.nosini.unifiedshim.transport

import eu.nosini.unifiedshim.transport.protocol.Frame
import eu.nosini.unifiedshim.transport.protocol.FrameCipher
import eu.nosini.unifiedshim.transport.protocol.Protocol
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class EncryptedFrameTest {
    private val key = ByteArray(32) { it.toByte() }
    private val other = ByteArray(32) { 1 }
    private val writer = FrameCipher(key)

    private fun record(text: String): ByteArray {
        val bytes = ByteArrayOutputStream()
        writer.write(Frame(Protocol.PUSH, text.toByteArray()), DataOutputStream(bytes))
        return bytes.toByteArray()
    }

    private fun received(wire: ByteArray, inbound: ByteArray = key): List<String> {
        val closed = CompletableFuture<Unit>()
        val frames = mutableListOf<String>()
        val link = BridgeLink(
            SessionKeys(inbound, other) { true }, DataInputStream(wire.inputStream()),
            DataOutputStream(ByteArrayOutputStream()), {}, "test",
            { frame, _ -> frames.add(String(frame.body)) }, { closed.complete(Unit) },
        )
        link.start()
        closed.get(2, TimeUnit.SECONDS)
        assertFalse(link.isOpen)
        return frames
    }

    @Test fun onlyAuthenticatedInOrderFramesReachController() {
        val first = record("confidential registration token")
        val second = record("second")
        assertFalse(String(first).contains("confidential registration token"))
        assertEquals(listOf("confidential registration token", "second"), received(first + second))
        assertEquals(listOf("confidential registration token"), received(first + first + second))
        assertTrue(received(second + first).isEmpty())
        assertTrue(received(first, other).isEmpty())
        for (index in listOf(3, 4, first.lastIndex)) {
            val changed = first.clone()
            changed[index] = (changed[index].toInt() xor 1).toByte()
            assertTrue(received(changed + second).isEmpty())
        }
    }
}
