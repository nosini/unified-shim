package eu.nosini.unifiedshim.owner

import eu.nosini.unifiedshim.common.BridgeStatus
import android.content.Context
import eu.nosini.unifiedshim.common.Config
import eu.nosini.unifiedshim.common.Logx
import eu.nosini.unifiedshim.role.Role
import eu.nosini.unifiedshim.transport.BridgeLink
import eu.nosini.unifiedshim.transport.ClientHello
import eu.nosini.unifiedshim.transport.loopback.LoopbackClient
import eu.nosini.unifiedshim.transport.protocol.Frame
import eu.nosini.unifiedshim.transport.protocol.Protocol
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private val msgIdRng = SecureRandom()
private fun nextMsgId(): Long = msgIdRng.nextLong() and Long.MAX_VALUE

private const val HELLO_TIMEOUT_MS = 3_000L
private const val REGS_TIMEOUT_MS = 1_500L
private const val ACK_TIMEOUT_MS = 5_000L
private const val CONNECT_TIMEOUT_MS = 3_000
private const val SWEEP_CONNECT_TIMEOUT_MS = 750
private const val SWEEP_PRUNE_AFTER = 5

/**
 * Owner-side coordinator. The owner shim is an event-driven UnifiedPush
 * *connector* registered with the ntfy app; it never opens its own ntfy
 * connection. Each entry point opens a short-lived connection to an always-up
 * distributor listener, reconciles the registration snapshot the distributor
 * pushes, and streams back endpoints / pushes.
 *
 * There may be more than one distributor profile (private space + work profile),
 * each on its own loopback port. Every token belongs to exactly one distributor;
 * we learn the mapping from the port whose snapshot the token appears in and
 * route strictly by it. Token-directed calls open a session to the one owning
 * port; if the port is not yet known we reconcile across *all* configured ports,
 * which binds the mapping and flushes.
 *
 * Sessions are serialized per port, so a push to a known port never waits behind
 * a full sweep of the other ports. Sweep requests themselves are coalesced.
 */
object OwnerBridge {

    private val portLocks = ConcurrentHashMap<Int, Any>()
    private val sweepLock = Any()
    private var sweeping = false
    private var pendingSweeps = mutableListOf<SweepRequest>()

    private class SweepRequest(
        val expectedToken: String?,
        val block: (Session) -> Unit,
        val onDone: () -> Unit,
    )

    @Volatile var lastSweep: Map<Int, Boolean> = emptyMap()
        private set

    private val sweepFailures = ConcurrentHashMap<Int, Int>()

    private fun portLock(port: Int): Any = portLocks.getOrPut(port) { Any() }

    private val flushWorkers = Executors.newFixedThreadPool(4) { task ->
        Thread(task, "owner-flush").apply { isDaemon = true }
    }
    private class FlushBatch {
        val tokens = mutableSetOf<String>()
        val done = CompletableFuture<Unit>()
    }
    private val pendingFlushes = mutableMapOf<Int?, FlushBatch>()

    /** Commit before returning. A port has at most one active flush and one
     *  follow-up batch. Null routes unknown tokens through a shared sweep. */
    fun deliver(context: Context, token: String, payload: ByteArray): CompletableFuture<Unit> {
        val store = OwnerStore.get(context)
        if (!store.enqueue(OwnerStore.PendingPush(nextMsgId(), token, payload))) {
            return CompletableFuture.completedFuture(Unit)
        }
        val port = store.portFor(token)
        return synchronized(pendingFlushes) {
            val batch = pendingFlushes.getOrPut(port) {
                flushWorkers.execute { flushBatch(context.applicationContext, port) }
                FlushBatch()
            }
            batch.tokens.add(token)
            batch.done
        }
    }

    private fun flushBatch(context: Context, port: Int?) {
        val batch = synchronized(pendingFlushes) {
            pendingFlushes.put(port, FlushBatch())!!
        }
        fun complete() {
            synchronized(pendingFlushes) {
                if (pendingFlushes.getValue(port).tokens.isEmpty()) pendingFlushes.remove(port)
                else flushWorkers.execute { flushBatch(context, port) }
            }
            batch.done.complete(Unit)
        }
        try {
            val store = OwnerStore.get(context)
            if (store.pendingIds(batch.tokens).isNotEmpty()) {
                val snapshot = port?.let { runSession(context, it, fullReconcile = false) }
                if (snapshot == null || !snapshot.active.containsAll(batch.tokens)) {
                    // A directed sweep must not prune unrelated registrations.
                    reconcileAllPorts(context, expectedToken = batch.tokens.first(), onDone = ::complete)
                    return
                }
            }
        } catch (e: Exception) {
            Logx.e("owner", "push flush failed", e)
        }
        complete()
    }

    /** A (new) endpoint minted by the ntfy app for one of our instances. */
    fun onEndpoint(context: Context, token: String, endpoint: String) {
        OwnerStore.get(context).putEndpoint(token, endpoint)
        routeToken(context, token) { session -> session.sendEndpoint(token, endpoint) }
    }

    /** The ntfy app released one of our instances. */
    fun onUnregistered(context: Context, token: String) {
        // Resolve the owning port before forget() clears the mapping.
        val port = OwnerStore.get(context).portFor(token)
        OwnerStore.get(context).forget(token)
        // A still-active registration needs a fresh ntfy instance now, even
        // when there is no auto-provision listener. A pending removal gets
        // its acknowledgement from applyReconcile instead.
        val released: (Session) -> Unit = { it.sendDeprovisioned(token) }
        if (port != null) {
            val regs = runSession(context, port, expectedToken = token) { session, _ -> released(session) }
            if (regs != null && (token in regs.active || token in regs.deprovision)) return
        }
        reconcileAllPorts(context, expectedToken = token, block = released)
    }

    /** The ntfy app rejected a registration; relay it to the app via its distributor. */
    fun registrationFailed(context: Context, token: String, reason: String = "INTERNAL_ERROR") {
        routeToken(context, token) { session -> session.sendRegistrationFailed(token, reason) }
    }

    /** Manual sync (owner app opened): reconcile pending registrations. */
    fun reconcile(context: Context, onDone: () -> Unit = {}) {
        reconcileAllPorts(context, onDone = onDone)
    }

    /** Reconcile a single distributor port. Used by the optional auto-provision
     *  listener when a distributor nudges us, so we don't sweep every port. */
    fun reconcilePort(context: Context, port: Int) {
        runSession(context, port)
    }

    // ---- routing ----

    /** Route a token-directed op: session to its owning port if known, else a full
     *  reconcile across all ports (which binds the mapping and flushes). */
    private fun routeToken(context: Context, token: String, block: (Session) -> Unit = {}) {
        val port = OwnerStore.get(context).portFor(token)
        if (port != null) {
            val regs = runSession(
                context, port,
                expectedToken = token,
                fullReconcile = false,
            ) { session, _ -> block(session) }
            if (regs?.active?.contains(token) == true) return
        }
        reconcileAllPorts(context, expectedToken = token, block = block)
    }

    /**
     * Sweep every candidate distributor port sequentially: the learned ports plus the
     * default scan range (announces can be missed — owner app closed, FGS off — so we
     * also scan). Excludes the owner's own listener port so we never dial ourselves.
     * Sweep probes use a short connect timeout; concurrent requests are coalesced.
     */
    private fun reconcileAllPorts(
        context: Context,
        expectedToken: String? = null,
        block: (Session) -> Unit = {},
        onDone: () -> Unit = {},
    ) {
        synchronized(sweepLock) {
            pendingSweeps.add(SweepRequest(expectedToken, block, onDone))
            if (sweeping) return
            sweeping = true
        }
        while (true) {
            val batch = synchronized(sweepLock) {
                // Relinquish the worker in the same critical section as the
                // empty check. The next arrival must either join or take over.
                if (pendingSweeps.isEmpty()) {
                    sweeping = false
                    return
                }
                pendingSweeps.also { pendingSweeps = mutableListOf() }
            }
            try {
                sweepOnce(context, batch)
            } catch (e: Exception) {
                Logx.e("owner", "sweep failed", e)
            }
            for (request in batch) {
                try {
                    request.onDone()
                } catch (e: Exception) {
                    Logx.e("owner", "sweep completion failed", e)
                }
            }
        }
    }

    private fun sweepOnce(context: Context, batch: List<SweepRequest>) {
        val cfg = Config(context)
        val ownerListenerPort = cfg.ownerListenerPort
        val known = cfg.ownerBridgePorts.filter { it != ownerListenerPort }
        val ports = (known + Config.PORT_SCAN_RANGE).distinct() - ownerListenerPort
        val results = linkedMapOf<Int, Boolean>()
        val prune = batch.any { it.expectedToken == null }
        for (port in ports) {
            val regs = runSession(
                context, port,
                connectTimeoutMs = SWEEP_CONNECT_TIMEOUT_MS,
                prune = prune,
            ) { session, snapshot ->
                for (request in batch) {
                    if (request.expectedToken == null || request.expectedToken in snapshot.active) {
                        request.block(session)
                    }
                }
            }
            results[port] = regs != null
            if (regs != null) {
                sweepFailures.remove(port)
            } else if (port in known) {
                val failures = (sweepFailures[port] ?: 0) + 1
                sweepFailures[port] = failures
                if (failures >= SWEEP_PRUNE_AFTER) {
                    Config.removeOwnerBridgePort(context, port)
                    sweepFailures.remove(port)
                    Logx.i("owner", "pruned unreachable distributor port :$port after $failures sweeps")
                }
            }
        }
        lastSweep = results
        BridgeStatus.changed()
    }

    // ---- session machinery ----

    /** Open + handshake, apply one snapshot (when [fullReconcile]), flush, and run
     *  [block] when no token was requested or the snapshot contains it.
     *  Returns the snapshot, or null when the port did not connect/handshake/answer. */
    private fun runSession(
        context: Context,
        port: Int,
        expectedToken: String? = null,
        fullReconcile: Boolean = true,
        prune: Boolean = false,
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        block: (Session, Protocol.Registrations) -> Unit = { _, _ -> },
    ): Protocol.Registrations? = synchronized(portLock(port)) {
        val session = openSession(context, port, connectTimeoutMs)
            ?: return@synchronized null
        // Remember successful handshakes as hints for later sweeps.
        Config.addOwnerBridgePort(context, port)
        try {
            val gotSnapshot = session.regsLatch.await(REGS_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            val snapshot = if (gotSnapshot) session.registrations else null
            if (snapshot == null) {
                Logx.w("owner", "no registration snapshot from :$port within ${REGS_TIMEOUT_MS}ms; skipping this session")
                return@synchronized null
            }
            val store = OwnerStore.get(context)
            val profile = snapshot.profileId
            val regs = snapshot.copy(
                active = snapshot.active.filter { store.belongsTo(it, profile) },
                deprovision = snapshot.deprovision.filter { store.belongsTo(it, profile) },
            )
            if (fullReconcile) applyReconcile(context, session, port, regs)
            // Prune under the session lock. Another profile may be offline or
            // listening on this profile's previous port.
            if (prune && regs.complete && profile != null) {
                for (token in store.tokensFor(profile) - regs.active.toSet()) {
                    unregisterToken(context, token)
                }
            }
            // Ground truth for what THIS distributor owns is its snapshot, not the
            // token→port map — so flush only tokens in regs.active.
            flushOutbox(context, session, regs.active.toSet())
            if (expectedToken == null || expectedToken in regs.active) block(session, regs)
            regs
        } finally {
            session.close()
        }
    }

    private fun openSession(context: Context, port: Int, connectTimeoutMs: Int): Session? {
        val session = Session()
        val link = LoopbackClient.connectOnce(
            context, port, session::onFrame, session::onClosed, connectTimeoutMs,
        ) ?: return null
        session.link = link
        if (!session.hello.handshake(link)) {
            Logx.w("owner", "handshake failed on :$port")
            link.close()
            return null
        }
        return session
    }

    /**
     * React to a distributor's snapshot: bind every token in it to this port,
     * register unknown tokens with the ntfy app (their endpoints arrive later via
     * onNewEndpoint), re-send endpoints we already know, release deprovisioned
     * tokens, and flush any queued pushes. The snapshot is naturally port-scoped,
     * so endpoint re-sends and deprovisions here only touch this port's tokens.
     */
    private fun applyReconcile(context: Context, session: Session, port: Int, regs: Protocol.Registrations) {
        val store = OwnerStore.get(context)

        for (token in regs.active) {
            // Bind the token to the port that owns it (covers both already-known and
            // newly registered tokens) so the outbox flush routes it correctly.
            store.bindPort(token, port, regs.profileId)
            val endpoint = store.endpointFor(token)
            if (endpoint != null) {
                session.sendEndpoint(token, endpoint)
            } else if (!OwnerConnector.register(context, token, regs.vapid[token])) {
                Logx.w("owner", "no ntfy distributor selected; cannot provision registration")
            }
        }
        for (token in regs.deprovision) {
            unregisterToken(context, token)
            session.sendDeprovisioned(token)
        }
    }

    private fun unregisterToken(context: Context, token: String) {
        runCatching { OwnerConnector.unregister(context, token) }
        OwnerStore.get(context).forget(token)
    }

    /**
     * Flush only tokens in this snapshot. Commit each acknowledgement before
     * moving on. A broken connection leaves the unacknowledged push queued.
     */
    private fun flushOutbox(context: Context, session: Session, activeTokens: Set<String>) {
        val store = OwnerStore.get(context)
        for (id in store.pendingIds(activeTokens)) {
            if (!session.link.isOpen) break
            val push = store.pendingPush(id) ?: continue
            if (!Protocol.fitsPush(push.token, push.payload)) {
                Logx.w("owner", "dropping oversized push msgId=$id")
                store.removePending(id)
                continue
            }
            if (!session.sendPushAndAwait(id, push.token, push.payload)) break
            store.removePending(id)
        }
    }

    private class Session {
        lateinit var link: BridgeLink
        val hello = ClientHello(Role.OWNER.name, HELLO_TIMEOUT_MS)
        val regsLatch = CountDownLatch(1)
        @Volatile var registrations: Protocol.Registrations? = null
        private val ackLatches = ConcurrentHashMap<Long, CountDownLatch>()

        fun onFrame(frame: Frame, _link: BridgeLink) {
            if (hello.onFrame(frame)) return
            when (frame.type) {
                Protocol.REGISTRATIONS -> {
                    registrations = Protocol.parseRegistrations(frame)
                    regsLatch.countDown()
                }
                Protocol.PUSH_ACK -> {
                    ackLatches.remove(Protocol.parseJson(frame).getLong("msgId"))?.countDown()
                }
                else -> Logx.w("owner", "unexpected frame type=${frame.type}")
            }
        }

        fun onClosed(l: BridgeLink) {
            // Release anyone blocked on a latch so callers fail fast on a drop.
            hello.onClosed()
            regsLatch.countDown()
            ackLatches.values.forEach { it.countDown() }
        }

        fun sendEndpoint(token: String, endpoint: String) = link.send(Protocol.endpoint(token, endpoint))
        fun sendDeprovisioned(token: String) = link.send(Protocol.deprovisioned(token))
        fun sendRegistrationFailed(token: String, reason: String) =
            link.send(Protocol.registrationFailed(token, reason))

        fun sendPushAndAwait(msgId: Long, token: String, payload: ByteArray): Boolean {
            val latch = CountDownLatch(1)
            ackLatches[msgId] = latch
            try {
                // Publish before checking isOpen so a concurrent close either
                // sees this latch or has already made the check fail.
                if (!link.isOpen) return false
                link.send(Protocol.push(msgId, token, payload))
                return latch.await(ACK_TIMEOUT_MS, TimeUnit.MILLISECONDS) && ackLatches[msgId] == null
            } finally {
                ackLatches.remove(msgId)
            }
        }

        fun close() = link.close()
    }
}
