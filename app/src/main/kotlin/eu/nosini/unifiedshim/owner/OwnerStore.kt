package eu.nosini.unifiedshim.owner

import android.content.Context
import android.util.Base64
import eu.nosini.unifiedshim.common.Logx
import org.json.JSONArray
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
class OwnerStore private constructor(context: Context) {

    class PendingPush(
        val msgId: Long,
        val token: String,
        val payload: ByteArray,
        val attempts: Int = 0,
    )

    private val prefs = context.applicationContext
        .getSharedPreferences("unifiedshim_owner", Context.MODE_PRIVATE)

    private val endpoints = HashMap<String, String>()
    private val ports = HashMap<String, Int>()
    private val profiles = HashMap<String, String>()
    private val pending = ArrayDeque<PendingPush>()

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
        if (profileId != null) profiles[token] = profileId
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
        val pendingChanged = pending.removeAll { it.token == token }
        if (endpointsChanged) persistEndpoints()
        if (portsChanged) persistPorts()
        if (pendingChanged) persistPending()
    }

    @Synchronized
    fun enqueue(push: PendingPush) {
        if (pending.size >= MAX_PENDING) pending.removeFirst()
        pending.addLast(push)
        persistPending()
    }

    @Synchronized
    fun peekPending(): List<PendingPush> = pending.toList()

    @Synchronized
    fun removePending(msgId: Long) {
        if (pending.removeAll { it.msgId == msgId }) persistPending()
    }

    /** Apply one flush's removals and attempt-counter updates with a single queue
     *  write, instead of persisting once per push. */
    @Synchronized
    fun finishFlush(removed: Set<Long>, attempts: Map<Long, Int>) {
        var changed = false
        if (removed.isNotEmpty()) {
            changed = pending.removeAll { it.msgId in removed } || changed
        }
        for (i in pending.indices) {
            val p = pending[i]
            val count = attempts[p.msgId] ?: continue
            if (p.attempts != count) {
                pending[i] = PendingPush(p.msgId, p.token, p.payload, count)
                changed = true
            }
        }
        if (changed) persistPending()
    }

    private fun persistEndpoints() {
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

    private fun persistPending() {
        val pp = JSONArray()
        pending.forEach {
            pp.put(
                JSONObject()
                    .put("msgId", it.msgId)
                    .put("token", it.token)
                    .put("payload", Base64.encodeToString(it.payload, Base64.NO_WRAP))
                    .put("attempts", it.attempts),
            )
        }
        prefs.edit().putString("pending", pp.toString()).apply()
    }

    private fun load() {
        try {
            prefs.getString("endpoints", null)?.let { raw ->
                val o = JSONObject(raw)
                for (k in o.keys()) endpoints[k] = o.getString(k)
            }
            prefs.getString("ports", null)?.let { raw ->
                val o = JSONObject(raw)
                for (k in o.keys()) ports[k] = o.getInt(k)
            }
            prefs.getString("profiles", null)?.let { raw ->
                val o = JSONObject(raw)
                for (k in o.keys()) if (k in ports) profiles[k] = o.getString(k)
            }
            prefs.getString("pending", null)?.let { raw ->
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    pending.addLast(
                        PendingPush(
                            o.getLong("msgId"),
                            o.getString("token"),
                            Base64.decode(o.getString("payload"), Base64.NO_WRAP),
                            o.optInt("attempts", 0),
                        ),
                    )
                }
            }
        } catch (e: Exception) {
            Logx.w("store", "corrupt owner prefs, starting empty: ${e.message}")
        }
    }

    companion object {
        private const val MAX_PENDING = 256

        @Volatile private var instance: OwnerStore? = null

        fun get(context: Context): OwnerStore =
            instance ?: synchronized(this) {
                instance ?: OwnerStore(context.applicationContext).also { instance = it }
            }
    }
}
