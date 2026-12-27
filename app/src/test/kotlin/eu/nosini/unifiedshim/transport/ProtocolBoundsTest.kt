package eu.nosini.unifiedshim.transport

import eu.nosini.unifiedshim.transport.protocol.Frame
import eu.nosini.unifiedshim.transport.protocol.FrameCipher
import eu.nosini.unifiedshim.transport.protocol.Protocol
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException

class ProtocolBoundsTest {
    @Test fun tokenLengthIsUnsignedAndCountsUtf8Bytes() {
        val token = "é".repeat(32767) + "a"
        val push = Protocol.parsePush(Protocol.push(2, token, byteArrayOf(1)))
        assertEquals(token, push.token)
        assertArrayEquals(byteArrayOf(1), push.payload)
        assertThrows(IllegalArgumentException::class.java) {
            Protocol.push(2, token + "a", byteArrayOf(1))
        }
    }

    @Test fun truncatedHeadersAndTokensAreProtocolErrors() {
        for (body in listOf(ByteArray(9), ByteArray(10).apply { this[9] = 1 })) {
            assertThrows(IOException::class.java) { Protocol.parsePush(Frame(Protocol.PUSH, body)) }
        }
    }

    @Test fun oversizedFrameWritesNothing() {
        val bytes = ByteArrayOutputStream()
        assertThrows(IOException::class.java) {
            FrameCipher(ByteArray(32)).write(Frame(Protocol.REGISTRATIONS, ByteArray(Frame.MAX_FRAME)), DataOutputStream(bytes))
        }
        assertEquals(0, bytes.size())
    }
}
