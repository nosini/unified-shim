package eu.nosini.unifiedshim.distributor

import eu.nosini.unifiedshim.common.Logx
import eu.nosini.unifiedshim.transport.BridgeLink
import eu.nosini.unifiedshim.transport.protocol.Frame
import eu.nosini.unifiedshim.transport.protocol.Protocol

/**
 * Distributor-side brain (private space). It is the always-up half: it owns the
 * registration table and waits for the owner shim to connect.
 *
 * When the owner connects it is handed the full registration snapshot
 * (`REGISTRATIONS`); the owner reconciles that against the ntfy app and streams
 * back `ENDPOINT`s and `PUSH`es. Pure logic — socket I/O is a [BridgeLink], app
 * I/O is an [AppMessenger].
 */
class DistributorController(
    private val store: EndpointStore,
    private val messenger: AppMessenger,
    // Best-effort nudge to the optional owner auto-provision listener. Injected so
    // the controller stays pure and the (blocking) round-trip runs off-thread in
    // the caller. Invoked only on registration-state changes — never in response to
    // owner-initiated frames — to avoid a nudge→reconcile→connect feedback loop.
    private val nudgeOwner: () -> Unit = {},
) {
    private var link: BridgeLink? = null

    /** A registration changed while an owner link was open. The owner only applies
     *  the first snapshot of a session, so re-nudge once that link closes. */
    private var nudgeAfterLink = false

    /**
     * Bounded LRU of msgIds we have already dispatched to the app. The owner's
     * outbox is at-least-once, so the same msgId can arrive twice (e.g. an ack
     * that landed after the owner's retry timeout). In-memory only: a re-delivery
     * across process death is acceptable and rare.
     */
    private val delivered = object : LinkedHashMap<Long, Boolean>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<Long, Boolean>): Boolean = size > 1024
    }

    // ---- owner link lifecycle ----

    /** Called after HELLO/HELLO_ACK completes for the owner link. */
    fun onOwnerLinkReady(l: BridgeLink) {
        val previous = synchronized(this) {
            if (!l.isOpen || link === l) return
            val old = link
            link = l
            nudgeAfterLink = false
            old
        }
        previous?.close()
        Logx.i("dist", "owner link ready; sending registration snapshot")
        l.send(store.snapshot())
    }

    fun onOwnerLinkClosed(l: BridgeLink) {
        val nudge = synchronized(this) {
            if (link !== l) return
            link = null
            nudgeAfterLink.also { nudgeAfterLink = false }
        }
        if (nudge) nudgeOwner()
    }

    // RegisterReceiver runs on the main thread. A session consumes only its
    // initial snapshot. Defer changes until close without touching the socket.
    private fun requestReconcile() {
        synchronized(this) {
            if (link != null) {
                nudgeAfterLink = true
                return
            }
        }
        nudgeOwner()
    }

    // ---- from RegisterReceiver ----

    fun onRegister(token: String, app: String, vapid: String? = null): Boolean {
        val reg = store.putPending(token, app, vapid)
        if (reg.app != app) {
            messenger.registrationFailed(app, token, "INTERNAL_ERROR")
            return false
        }
        if (reg.endpoint != null) messenger.newEndpoint(app, token, reg.endpoint)
        else requestReconcile()
        return true
    }

    fun onUnregister(token: String, app: String): Boolean {
        val reg = store.markDeprovision(token, app) ?: return false
        messenger.unregistered(reg.app, token)
        requestReconcile()
        return true
    }

    fun onApplicationRemoved(app: String) {
        if (store.removeApplication(app)) requestReconcile()
    }

    // ---- frames from the owner link ----

    fun onFrame(frame: Frame, l: BridgeLink) {
        when (frame.type) {
            Protocol.ENDPOINT -> handleEndpoint(frame)
            Protocol.DEPROVISIONED -> handleDeprovisioned(Protocol.parseJson(frame).getString("token"))
            Protocol.REGISTRATION_FAILED -> handleRegistrationFailed(frame)
            Protocol.PUSH -> handlePush(frame, l)
            else -> Logx.w("dist", "unexpected frame type=${frame.type}")
        }
    }

    private fun handleRegistrationFailed(frame: Frame) {
        val o = Protocol.parseJson(frame)
        val token = o.getString("token")
        val reg = store.removePending(token) ?: return
        messenger.registrationFailed(reg.app, token, o.optString("reason", "INTERNAL_ERROR"))
    }

    private fun handleDeprovisioned(token: String) {
        // Case (b): ntfy released an instance the registered app still wants -> reset to
        // pending so the next owner reconcile re-registers and a fresh NEW_ENDPOINT
        // reaches the app. Case (a): a genuine unregister confirmation -> clear it.
        if (store.resetToPending(token)) {
            Logx.i("dist", "endpoint released upstream for active token, will re-provision")
        } else {
            store.confirmDeprovisioned(token)
        }
    }

    private fun handleEndpoint(frame: Frame) {
        val o = Protocol.parseJson(frame)
        val token = o.getString("token")
        val endpoint = o.getString("endpoint")
        val reg = store.byToken(token) ?: return // unregistered meanwhile
        if (store.setEndpoint(token, endpoint)) {
            messenger.newEndpoint(reg.app, token, endpoint)
        }
    }

    private fun handlePush(frame: Frame, l: BridgeLink) {
        val push = Protocol.parsePush(frame)
        if (push.payload.size > Protocol.MAX_PAYLOAD_BYTES) {
            Logx.w("dist", "dropping oversized push (${push.payload.size}B)")
            l.send(Protocol.pushAck(push.msgId))
            return
        }
        // A replaced link may still be dispatching. Only acknowledge the
        // duplicate once its original broadcast has returned successfully.
        synchronized(delivered) {
            if (!delivered.containsKey(push.msgId)) {
                val reg = store.byToken(push.token)
                if (reg == null) {
                    Logx.w("dist", "push for unknown token")
                } else {
                    messenger.message(reg.app, reg.token, push.payload, push.msgId)
                    delivered[push.msgId] = true
                }
            }
        }
        l.send(Protocol.pushAck(push.msgId))
    }
}
