package eu.nosini.unifiedshim.transport

import android.content.Context
import android.content.pm.PackageManager
import eu.nosini.unifiedshim.transport.protocol.FrameCipher
import eu.nosini.unifiedshim.transport.protocol.Protocol
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** The listener purpose is independent of the port, including for custom nudge targets. */
enum class Listener { DISTRIBUTOR, NUDGE }

class SessionKeys internal constructor(
    inbound: ByteArray, outbound: ByteArray, val isCurrent: () -> Boolean,
) {
    val reader = FrameCipher(inbound)
    val writer = FrameCipher(outbound)
}

/**
 * Both peers contribute a fresh nonce. HKDF-SHA256 binds the secret to the
 * current signer, protocol, listener and TCP destination. Separate expansion
 * labels keep the two public proofs independent of the two traffic keys.
 */
object Auth {
    private val rng = SecureRandom()

    fun serverHandshake(
        context: Context, listener: Listener, port: Int, input: DataInputStream, output: DataOutputStream,
    ): SessionKeys? {
        val pairing = Pairing(context).snapshot() ?: return null
        val client = ByteArray(32).also { input.readFully(it) }
        val server = ByteArray(32).also { rng.nextBytes(it) }
        val keys = Derivation(context, pairing.secret, listener, port, client, server)
        output.write(server)
        output.write(keys.expand("server-proof"))
        output.flush()
        val proof = ByteArray(32).also { input.readFully(it) }
        if (!MessageDigest.isEqual(proof, keys.expand("client-proof"))) return null
        return SessionKeys(keys.expand("client-write"), keys.expand("server-write"), pairing.isCurrent)
    }

    fun clientHandshake(
        context: Context, listener: Listener, port: Int, input: DataInputStream, output: DataOutputStream,
    ): SessionKeys? {
        val pairing = Pairing(context).snapshot() ?: return null
        val client = ByteArray(32).also { rng.nextBytes(it) }
        output.write(client)
        output.flush()
        val server = ByteArray(32).also { input.readFully(it) }
        val keys = Derivation(context, pairing.secret, listener, port, client, server)
        val proof = ByteArray(32).also { input.readFully(it) }
        if (!MessageDigest.isEqual(proof, keys.expand("server-proof"))) return null
        output.write(keys.expand("client-proof"))
        output.flush()
        return SessionKeys(keys.expand("server-write"), keys.expand("client-write"), pairing.isCurrent)
    }

    private class Derivation(
        context: Context, secret: ByteArray, listener: Listener, port: Int, client: ByteArray, server: ByteArray,
    ) {
        private val prk = hmac(client + server, secret)
        private val prefix = "unifiedshim/v${Protocol.VERSION}/$listener/$port/".toByteArray()

        private val signer = context.packageManager.getPackageInfo(
            context.packageName, PackageManager.GET_SIGNING_CERTIFICATES,
        ).signingInfo?.apkContentsSigners?.singleOrNull()?.toByteArray()
            ?: error("expected one current APK signer")
        private val digest = MessageDigest.getInstance("SHA-256").digest(signer)

        // Each output is exactly one HKDF block.
        fun expand(label: String) = hmac(prk, prefix + digest + label.toByteArray() + 1.toByte())

        private fun hmac(key: ByteArray, data: ByteArray) = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(data)
        }
    }
}
