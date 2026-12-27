package eu.nosini.unifiedshim.transport

import android.content.Context
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** One group secret shared by the owner and its trusted distributor profiles. */
class Pairing(context: Context) {
    private val prefs = context.getSharedPreferences("bridge_pairing", Context.MODE_PRIVATE)

    internal class Snapshot(val code: String, val secret: ByteArray, val isCurrent: () -> Boolean)

    internal fun snapshot(): Snapshot? {
        val value = prefs.getString("code", null) ?: return null
        val secret = decode(value) ?: return null
        return Snapshot(value, secret) { value == prefs.getString("code", null) }
    }

    val code: String? get() = snapshot()?.code

    fun generate(): String {
        val secret = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val value = Base64.getUrlEncoder().withoutPadding().encodeToString(secret + checksum(secret))
        save(value)
        return value
    }

    fun importCode(input: String): Boolean {
        val value = input.filterNot { it.isWhitespace() }
        if (decode(value) == null) return false
        save(value)
        return true
    }

    private fun save(value: String) {
        val previous = code
        if (!prefs.edit().putString("code", value).commit()) {
            // commit() updates the in-memory map even if the disk write fails.
            prefs.edit().putString("code", previous).apply()
            error("Cannot save pairing code")
        }
    }

    private fun decode(value: String): ByteArray? {
        // Four checksum bytes catch transcription errors before replacing a working code.
        if (value.length != 48) return null
        val bytes = try {
            Base64.getUrlDecoder().decode(value)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (bytes.size != 36) return null
        val secret = bytes.copyOf(32)
        return secret.takeIf { MessageDigest.isEqual(bytes.copyOfRange(32, 36), checksum(it)) }
    }

    private fun checksum(secret: ByteArray) = MessageDigest.getInstance("SHA-256").digest(secret).copyOf(4)
}
