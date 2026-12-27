package eu.nosini.unifiedshim.transport.protocol

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

/**
 * Frame types and (de)serialization for the bridge protocol.
 *
 * The owner side is an event-driven UnifiedPush *connector* registered with the
 * ntfy app; it connects to the always-up private listener when it has something
 * to deliver. The exchange is reconciliation-based (not request/response),
 * because the private side cannot wake a sleeping owner:
 *
 *   handshake:               HELLO (owner→priv) / HELLO_ACK (priv→owner)
 *   on connect (priv→owner): REGISTRATIONS — the full set of jmap-mail tokens,
 *                            plus tokens awaiting deprovision.
 *   owner→priv:              ENDPOINT (an endpoint the ntfy app minted),
 *                            DEPROVISIONED (a token released from the ntfy app),
 *                            REGISTRATION_FAILED (the ntfy app rejected a token),
 *                            PUSH (an inbound message, binary).
 *   priv→owner:              PUSH_ACK.
 *
 * Control/handshake bodies are UTF-8 JSON. PUSH is binary to stay byte-exact for
 * RFC 8291 (aes128gcm) Web Push payloads.
 */
object Protocol {
    const val VERSION = 3
    // Leave room for extras and concurrent transactions in the shared Binder buffer.
    const val MAX_PAYLOAD_BYTES = 64 * 1024

    const val HELLO: Byte = 0x01
    const val HELLO_ACK: Byte = 0x02
    const val REGISTRATIONS: Byte = 0x10
    const val ENDPOINT: Byte = 0x11
    const val DEPROVISIONED: Byte = 0x12
    const val REGISTRATION_FAILED: Byte = 0x13
    const val PUSH: Byte = 0x20
    const val PUSH_ACK: Byte = 0x21

    /** Optional auto-provision: distributor→owner, on the owner's listener (not the
     *  distributor listener). Nudges the event-driven owner to reconcile a single
     *  distributor port the moment a registration changes. Body carries the
     *  sender's own bridge port. */
    const val NUDGE: Byte = 0x30

    private fun json(type: Byte, obj: JSONObject) =
        Frame(type, obj.toString().toByteArray(StandardCharsets.UTF_8))

    fun parseJson(frame: Frame): JSONObject =
        JSONObject(String(frame.body, StandardCharsets.UTF_8))

    // ---- handshake ----

    fun hello(role: String, appId: Int, userId: Int) = json(
        HELLO,
        JSONObject().put("version", VERSION).put("role", role).put("appId", appId).put("userId", userId),
    )

    fun helloAck(ok: Boolean, reason: String? = null) = json(
        HELLO_ACK,
        JSONObject().put("version", VERSION).put("ok", ok).putOpt("reason", reason),
    )

    // ---- reconciliation ----

    fun registrations(
        active: Collection<String>,
        deprovision: Collection<String>,
        profileId: String? = null,
        complete: Boolean = true,
        vapid: Map<String, String> = emptyMap(),
    ) = json(
        REGISTRATIONS,
        JSONObject()
            .putOpt("profileId", profileId)
            .put("complete", complete)
            .put("vapid", JSONObject(vapid))
            .put("active", JSONArray(active))
            .put("deprovision", JSONArray(deprovision)),
    )

    data class Registrations(
        val active: List<String>,
        val deprovision: List<String>,
        val profileId: String?,
        val complete: Boolean,
        val vapid: Map<String, String>,
    )

    fun parseRegistrations(frame: Frame): Registrations {
        val o = parseJson(frame)
        return Registrations(
            o.getJSONArray("active").toStringList(),
            o.getJSONArray("deprovision").toStringList(),
            (o.opt("profileId") as? String)?.takeIf { it.isNotBlank() },
            !o.has("complete") || o.opt("complete") == true,
            o.optJSONObject("vapid")?.let { keys ->
                keys.keys().asSequence().associateWith { keys.getString(it) }
                    .filterValues { it.toByteArray().size <= 87 }
            }.orEmpty(),
        )
    }

    fun endpoint(token: String, endpoint: String) =
        json(ENDPOINT, JSONObject().put("token", token).put("endpoint", endpoint))

    fun deprovisioned(token: String) =
        json(DEPROVISIONED, JSONObject().put("token", token))

    fun registrationFailed(token: String, reason: String) =
        json(REGISTRATION_FAILED, JSONObject().put("token", token).put("reason", reason))

    // ---- data (binary) ----

    private const val PUSH_HEADER = 10

    private fun fitsPush(tokenBytes: Int, payloadBytes: Int) =
        tokenBytes <= 0xffff && payloadBytes <= Frame.MAX_FRAME - 1 - PUSH_HEADER - tokenBytes

    fun fitsPush(token: String, payload: ByteArray) =
        fitsPush(token.toByteArray(StandardCharsets.UTF_8).size, payload.size)

    /** PUSH body: [int64 msgId][int16 tokenLen][token utf8][payload...]. */
    fun push(msgId: Long, token: String, payload: ByteArray): Frame {
        val tokenBytes = token.toByteArray(StandardCharsets.UTF_8)
        require(fitsPush(tokenBytes.size, payload.size)) { "oversized PUSH token or payload" }
        val buf = ByteBuffer.allocate(PUSH_HEADER + tokenBytes.size + payload.size)
        buf.putLong(msgId)
        buf.putShort(tokenBytes.size.toShort())
        buf.put(tokenBytes)
        buf.put(payload)
        return Frame(PUSH, buf.array())
    }

    class PushMsg(val msgId: Long, val token: String, val payload: ByteArray)

    fun parsePush(frame: Frame): PushMsg {
        val buf = ByteBuffer.wrap(frame.body)
        if (buf.remaining() < PUSH_HEADER) throw IOException("truncated PUSH header")
        val msgId = buf.long
        val tokenLen = buf.short.toInt() and 0xFFFF
        if (tokenLen > buf.remaining()) throw IOException("truncated PUSH token")
        val tokenBytes = ByteArray(tokenLen).also { buf.get(it) }
        val payload = ByteArray(buf.remaining()).also { buf.get(it) }
        return PushMsg(msgId, String(tokenBytes, StandardCharsets.UTF_8), payload)
    }

    fun pushAck(msgId: Long) = json(PUSH_ACK, JSONObject().put("msgId", msgId))

    // ---- auto-provision nudge ----

    /** [port] is the sender distributor's own bridge port. */
    fun nudge(port: Int) = json(NUDGE, JSONObject().put("port", port))

    private fun JSONArray.toStringList(): List<String> =
        (0 until length()).map { getString(it) }
}
