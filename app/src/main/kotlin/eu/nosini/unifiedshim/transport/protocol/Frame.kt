package eu.nosini.unifiedshim.transport.protocol

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class Frame(val type: Byte, val body: ByteArray) {
    companion object {
        const val MAX_FRAME = 1 shl 20 // 1 MiB including the type, excluding the tag
    }
}

/** One direction of one session, used by a single reader or under the link's write lock. */
class FrameCipher(key: ByteArray) {
    private val aes = SecretKeySpec(key, "AES")
    private var sequence = 0L

    private fun cipher(mode: Int, length: Int): Cipher {
        check(sequence < Long.MAX_VALUE)
        val nonce = ByteBuffer.allocate(12).putInt(0).putLong(sequence++).array()
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, aes, GCMParameterSpec(128, nonce))
            updateAAD(ByteBuffer.allocate(4).putInt(length).array())
        }
    }

    fun read(input: DataInputStream): Frame {
        val length = input.readInt()
        if (length !in 1..Frame.MAX_FRAME) throw IOException("bad frame length $length")
        val sealed = ByteArray(length + 16).also { input.readFully(it) }
        val plain = cipher(Cipher.DECRYPT_MODE, length).doFinal(sealed)
        return Frame(plain[0], plain.copyOfRange(1, plain.size))
    }

    fun write(frame: Frame, output: DataOutputStream) {
        if (frame.body.size >= Frame.MAX_FRAME) throw IOException("oversized frame body: ${frame.body.size}")
        val length = frame.body.size + 1
        val sealed = cipher(Cipher.ENCRYPT_MODE, length).doFinal(byteArrayOf(frame.type) + frame.body)
        output.writeInt(length)
        output.write(sealed)
        output.flush()
    }
}
