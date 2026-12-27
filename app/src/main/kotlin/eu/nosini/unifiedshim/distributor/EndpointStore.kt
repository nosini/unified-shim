package eu.nosini.unifiedshim.distributor

import eu.nosini.unifiedshim.common.BridgeStatus
import android.content.Context
import eu.nosini.unifiedshim.App
import eu.nosini.unifiedshim.common.Logx
import eu.nosini.unifiedshim.transport.protocol.Protocol
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persistent registration table for the distributor side.
 *
 * Keyed by the connector's `token` (one per registration; any number of
 * UnifiedPush apps, e.g. jmap-mail, can register concurrently). The endpoint is
 * minted on the owner side by the ntfy app and arrives asynchronously, so a
 * registration sits with `endpoint == null` until then.
 *
 * `deprovision` holds tokens an app has unregistered but whose ntfy-app
 * instance the owner hasn't released yet — kept until the owner confirms
 * (`DEPROVISIONED`), because the owner may be asleep when the unregister happens.
 */
class EndpointStore internal constructor(context: Context) {

    data class Reg(val token: String, val app: String, val endpoint: String?, val vapid: String?) {
        val pending get() = endpoint == null
    }

    private val prefs = context.applicationContext
        .getSharedPreferences("unifiedshim_endpoints", Context.MODE_PRIVATE)

    // Created on the bridge reader thread before the first snapshot leaves this profile.
    private val profileId by lazy {
        prefs.getString("profileId", null) ?: java.util.UUID.randomUUID().toString().also {
            check(prefs.edit().putString("profileId", it).commit())
        }
    }

    // A recovered subset can still deliver pushes, but absence from it is
    // no longer proof that the app unregistered a token.
    private var complete = prefs.getBoolean("complete", true)
    private val byToken = HashMap<String, Reg>()
    private val deprovision = LinkedHashSet<String>()

    init {
        load()
    }

    @Synchronized fun byToken(token: String): Reg? = byToken[token]
    @Synchronized fun snapshot() = Protocol.registrations(
        byToken.keys, deprovision, profileId, complete,
        byToken.values.mapNotNull { reg -> reg.vapid?.let { reg.token to it } }.toMap(),
    )
    @Synchronized fun all(): List<Reg> = byToken.values.toList()
    @Synchronized fun activeTokens(): List<String> = byToken.keys.toList()
    @Synchronized fun deprovisionTokens(): List<String> = deprovision.toList()

    /** Record a new registration awaiting an endpoint. No-op if already present. */
    @Synchronized
    fun putPending(token: String, app: String, vapid: String? = null): Reg {
        return byToken[token] ?: Reg(token, app, endpoint = null, vapid = vapid).also {
            byToken[token] = it
            deprovision.remove(token)
            persist()
        }
    }

    /** A failed registration is retired by the connector. Late failures after
     *  NEW_ENDPOINT must leave the working endpoint intact. */
    @Synchronized
    fun removePending(token: String): Reg? {
        val reg = byToken[token]?.takeIf { it.pending } ?: return null
        byToken.remove(token)
        persist()
        return reg
    }

    /** Bind an endpoint; returns true if it changed (caller should notify the app). */
    @Synchronized
    fun setEndpoint(token: String, endpoint: String): Boolean {
        val reg = byToken[token] ?: return false
        if (reg.endpoint == endpoint) return false
        byToken[token] = reg.copy(endpoint = endpoint)
        persist()
        return true
    }

    /** Upstream (ntfy) released the endpoint for a still-wanted registration:
     *  drop it back to pending so the next reconcile re-registers and mints a
     *  fresh endpoint. Returns true if the token was an active, provisioned reg. */
    @Synchronized
    fun resetToPending(token: String): Boolean {
        val reg = byToken[token] ?: return false
        if (reg.endpoint == null) return false
        byToken[token] = reg.copy(endpoint = null)
        persist()
        return true
    }

    /** App unregistered: drop the reg, remember the token to release upstream. */
    @Synchronized
    fun markDeprovision(token: String, app: String): Reg? {
        if (byToken[token]?.app != app) return null
        val reg = byToken.remove(token) ?: return null
        deprovision.add(token)
        persist()
        return reg
    }

    @Synchronized
    fun removeApplication(app: String): Boolean {
        val tokens = byToken.values.filter { it.app == app }.map { it.token }
        if (tokens.isEmpty()) return false
        tokens.forEach { byToken.remove(it) }
        deprovision.addAll(tokens)
        persist()
        return true
    }

    /** Owner confirmed the ntfy-app instance was released. */
    @Synchronized
    fun confirmDeprovisioned(token: String) {
        if (deprovision.remove(token)) persist()
    }

    private fun persist() {
        BridgeStatus.changed()
        val regs = JSONObject()
        for (reg in byToken.values) {
            regs.put(reg.token, JSONObject().put("app", reg.app).putOpt("endpoint", reg.endpoint)
                .putOpt("vapid", reg.vapid))
        }
        val saved = prefs.edit()
            .putString("regs", regs.toString())
            .putString("deprovision", JSONArray(deprovision.toList()).toString())
            .putBoolean("complete", complete)
            .commit()
        if (!saved) {
            complete = false
            Logx.w("store", "could not save distributor registrations")
        }
    }

    private fun load() {
        val regs = runCatching { JSONObject(prefs.getString("regs", "{}")!!) }.getOrNull()
        if (regs == null) complete = false
        else for (token in regs.keys()) {
            val entry = regs.optJSONObject(token)
            val app = entry?.opt("app") as? String
            if (app.isNullOrBlank() || token.isEmpty()) {
                complete = false
                continue
            }
            val endpoint = (entry.opt("endpoint") as? String)?.takeIf { it.isNotEmpty() }
            byToken[token] = Reg(token, app, endpoint, entry.opt("vapid") as? String)
        }
        val removed = runCatching { JSONArray(prefs.getString("deprovision", "[]")!!) }.getOrNull()
        if (removed == null) complete = false
        else for (i in 0 until removed.length()) {
            val token = removed.opt(i) as? String
            if (token.isNullOrEmpty() || token in byToken) complete = false
            else deprovision.add(token)
        }
        if (!complete) Logx.w("store", "incomplete registration data, automatic pruning disabled")
    }

    companion object {
        fun get(context: Context): EndpointStore = (context.applicationContext as App).endpointStore
    }
}
