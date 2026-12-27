package eu.nosini.unifiedshim.owner

import eu.nosini.unifiedshim.common.BridgeStatus
import android.content.Context
import eu.nosini.unifiedshim.App
import eu.nosini.unifiedshim.common.Logx
import eu.nosini.unifiedshim.common.Config
import org.json.JSONObject

/**
 * Owner-side persistence.
 *
 * - `endpoints`: token → endpoint as learned from the ntfy app (`onNewEndpoint`),
 *   so a reconcile can re-send them to the private side without re-registering.
 * - `ports`: token → distributor loopback port, learned from which port's
 *   REGISTRATIONS snapshot the token appeared in. Lets token-directed operations
 *   open a session to the one distributor that owns the token instead of blindly
 *   flushing to every distributor (which would falsely-ack and drop the push).
 * - `pendingPush`: pushes that couldn't be forwarded (private momentarily
 *   unreachable), flushed on the next successful connection. Bounded.
 *
 * The token here is the UnifiedPush *instance* we register with the ntfy app,
 * which is exactly the private side's connector token (see [OwnerBridge]).
 */
class OwnerStore internal constructor(context: Context) {

    class PendingPush(
        val msgId: Long,
        val token: String,
        val payload: ByteArray,
    )

    private val prefs = context.applicationContext
        .getSharedPreferences("unifiedshim_owner", Context.MODE_PRIVATE)

    private val endpoints = HashMap<String, String>()
    private val ports = HashMap<String, Int>()
    private val profiles = HashMap<String, String>()
    private val outbox = PushOutbox(context.applicationContext, prefs, profiles)

    init {
        load()
    }

    @Synchronized fun endpointFor(token: String): String? = endpoints[token]
    @Synchronized fun knownEndpoints(): Map<String, String> = HashMap(endpoints)

    /** Every token we know about (provisioned or bound to a distributor). */
    @Synchronized fun knownTokens(): Set<String> = endpoints.keys + ports.keys

    /** Which distributor port owns this token, if we've seen it in a snapshot. */
    @Synchronized fun portFor(token: String): Int? = ports[token]

    /** Ports are routing hints. Only an identified profile can disown a token. */
    @Synchronized fun tokensFor(profileId: String) = profiles.filterValues { it == profileId }.keys

    @Synchronized fun belongsTo(token: String, profileId: String?) =
        profiles[token]?.let { it == profileId } ?: true

    @Synchronized
    fun bindPort(token: String, port: Int, profileId: String? = null) {
        if (ports[token] == port && profiles[token] == profileId) return
        ports[token] = port
        if (profileId != null && profiles[token] != profileId) {
            outbox.bind(token, profileId)
            profiles[token] = profileId
        }
        persistPorts()
    }

    @Synchronized
    fun putEndpoint(token: String, endpoint: String) {
        if (endpoints[token] != endpoint) {
            endpoints[token] = endpoint
            persistEndpoints()
        }
    }

    /** Drop an endpoint learned from a distributor we are switching away from. */
    @Synchronized
    fun clearEndpoints() {
        if (endpoints.isNotEmpty()) {
            endpoints.clear()
            persistEndpoints()
        }
    }

    @Synchronized
    fun forget(token: String) {
        val endpointsChanged = endpoints.remove(token) != null
        profiles.remove(token)
        val portsChanged = ports.remove(token) != null
        outbox.forget(token)
        BridgeStatus.changed()
        if (endpointsChanged) persistEndpoints()
        if (portsChanged) persistPorts()
    }

    @Synchronized fun enqueue(push: PendingPush) = outbox.enqueue(push).also { BridgeStatus.changed() }
    @Synchronized fun pendingIds(tokens: Set<String>? = null) = outbox.ids(tokens)
    @Synchronized fun pendingPush(id: Long) = outbox.get(id)
    @Synchronized fun removePending(id: Long) = outbox.remove(id).also { BridgeStatus.changed() }
    @Synchronized fun droppedCount() = outbox.droppedCount()

    private fun persistEndpoints() {
        BridgeStatus.changed()
        val eps = JSONObject()
        endpoints.forEach { (k, v) -> eps.put(k, v) }
        prefs.edit().putString("endpoints", eps.toString()).apply()
    }

    private fun persistPorts() {
        val prt = JSONObject()
        ports.forEach { (k, v) -> prt.put(k, v) }
        prefs.edit().putString("ports", prt.toString())
            .putString("profiles", JSONObject(profiles).toString()).apply()
    }

    private fun load() {
        fun read(key: String, accept: (String, Any?) -> Boolean) {
            val entries = runCatching { JSONObject(prefs.getString(key, "{}")!!) }.getOrNull()
            if (entries == null) {
                Logx.w("store", "invalid $key data")
                return
            }
            for (token in entries.keys()) {
                if (token.isEmpty() || !accept(token, entries.opt(token))) {
                    Logx.w("store", "skipping invalid $key entry")
                }
            }
        }
        read("endpoints") { token, value ->
            if (value !is String || value.isBlank()) return@read false
            endpoints[token] = value
            true
        }
        read("ports") { token, value ->
            if (value !is Int || value !in Config.PORT_RANGE) return@read false
            ports[token] = value
            true
        }
        read("profiles") { token, value ->
            if (token !in ports || value !is String || value.isBlank()) return@read false
            profiles[token] = value
            true
        }
    }

    companion object {
        fun get(context: Context): OwnerStore = (context.applicationContext as App).ownerStore
    }
}
