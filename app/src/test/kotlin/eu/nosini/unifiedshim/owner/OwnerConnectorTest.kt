package eu.nosini.unifiedshim.owner

import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.Signature
import android.content.pm.SigningInfo
import eu.nosini.unifiedshim.common.Config
import eu.nosini.unifiedshim.distributor.AppMessenger
import eu.nosini.unifiedshim.distributor.DistributorController
import eu.nosini.unifiedshim.distributor.EndpointStore
import eu.nosini.unifiedshim.transport.acceptHello
import eu.nosini.unifiedshim.transport.loopback.LoopbackServer
import eu.nosini.unifiedshim.transport.protocol.Protocol
import eu.nosini.unifiedshim.distributor.UnifiedPush as Actions
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.unifiedpush.android.connector.UnifiedPush
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
class OwnerConnectorTest {
    private val app = RuntimeEnvironment.getApplication()
    private val ntfy = "io.heckel.ntfy"

    @Before fun installDistributor() {
        installDistributor(ntfy)
    }

    private fun installDistributor(ntfy: String) {
        val pm = shadowOf(app.packageManager)
        val receiver = ComponentName(ntfy, "$ntfy.Receiver")
        pm.addReceiverIfNotPresent(receiver).exported = true
        pm.addIntentFilterForReceiver(receiver, IntentFilter(Actions.ACTION_REGISTER).apply {
            addAction("org.unifiedpush.android.distributor.feature.BYTES_MESSAGE")
        })
        assertTrue(ntfy in UnifiedPush.getDistributors(app))
    }

    private fun lastRegistration() = shadowOf(app).broadcastIntents.last {
        it.action == Actions.ACTION_REGISTER
    }

    @Test fun lastLocalUnregisterPreservesExistingChoiceForNextRegistration() {
        UnifiedPush.saveDistributor(app, ntfy)
        UnifiedPush.registerApp(app, "first")
        val first = lastRegistration()
        OwnerConnector.unregister(app, "first")
        assertEquals(ntfy, UnifiedPush.getSavedDistributor(app))
        assertTrue(OwnerConnector.register(app, "second"))
        assertEquals(ntfy, lastRegistration().`package`)
        assertNotEquals(first.getStringExtra("token"), lastRegistration().getStringExtra("token"))
    }

    @Test fun upstreamUnregisterAllowsFreshTokenWithSameDistributor() {
        OwnerConnector.select(app, ntfy)
        OwnerConnector.register(app, "instance")
        val original = lastRegistration().getStringExtra("token")
        val reply = Intent(Actions.ACTION_UNREGISTERED).putExtra("token", original)
        assertEquals("instance", OwnerConnector.receiveUnregistered(app, reply))
        assertEquals(ntfy, UnifiedPush.getSavedDistributor(app))
        OwnerConnector.register(app, "instance")
        assertNotEquals(original, lastRegistration().getStringExtra("token"))
    }

    @Test fun registrationRestoresSelectionAfterConnectorCleanup() {
        OwnerConnector.select(app, ntfy)
        OwnerConnector.register(app, "old")
        UnifiedPush.unregisterApp(app, "old")
        assertNull(UnifiedPush.getSavedDistributor(app))
        assertTrue(OwnerConnector.register(app, "new"))
        assertEquals(ntfy, UnifiedPush.getSavedDistributor(app))
    }

    private fun installTestSigner() {
        eu.nosini.unifiedshim.transport.Pairing(app).generate()
        val info = shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName)
        info.signingInfo = SigningInfo().apply {
            shadowOf(this).setSignatures(arrayOf(Signature(byteArrayOf(1, 2, 3))))
        }
    }

    @Test fun upstreamReleaseReprovisionsActiveTokenWithoutAutoProvision() {
        installTestSigner()
        val token = "wanted"
        val endpoint = "https://example.org/old"
        OwnerConnector.select(app, ntfy)
        OwnerConnector.register(app, token)
        val old = lastRegistration().getStringExtra("token")
        val reply = Intent(Actions.ACTION_UNREGISTERED).putExtra("token", old)
        assertEquals(token, OwnerConnector.receiveUnregistered(app, reply))

        val store = EndpointStore(app)
        store.putPending(token, "test.app")
        store.setEndpoint(token, endpoint)
        val controller = DistributorController(store, AppMessenger(app))
        val bound = CompletableFuture<Int>()
        val closed = CompletableFuture<Unit>()
        val server = LoopbackServer(
            app, candidates = { listOf(0) },
            onFrame = { frame, link ->
                if (frame.type == Protocol.HELLO && acceptHello(frame, link, "OWNER")) {
                    controller.onOwnerLinkReady(link)
                } else {
                    controller.onFrame(frame, link)
                }
            },
            onLink = {},
            onLinkClosed = {
                controller.onOwnerLinkClosed(it)
                closed.complete(Unit)
            },
            onBound = { bound.complete(it) },
        )
        server.start()
        try {
            val port = bound.get(5, TimeUnit.SECONDS)
            val owner = OwnerStore.get(app)
            owner.bindPort(token, port)
            owner.putEndpoint(token, endpoint)
            OwnerBridge.onUnregistered(app, token)
            closed.get(5, TimeUnit.SECONDS)
            assertTrue(store.byToken(token)!!.pending)
            assertNotEquals(old, lastRegistration().getStringExtra("token"))
            assertEquals(port, owner.portFor(token))
        } finally {
            server.stop()
        }
    }

    @Test fun overlappingSweepsKeepEachFailureAndCompleteAfterTheRequestedPass() {
        installTestSigner()
        val bound = CompletableFuture<Int>()
        val passes = AtomicInteger()
        val completedAt = ConcurrentLinkedQueue<Int>()
        val failures = ConcurrentLinkedQueue<String>()
        val closed = CountDownLatch(3)
        val server = LoopbackServer(
            app, candidates = { listOf(0) },
            onFrame = { frame, link ->
                when (frame.type) {
                    Protocol.HELLO -> {
                        acceptHello(frame, link, "OWNER")
                        if (passes.incrementAndGet() == 1) {
                            // Submit on the other thread before the first snapshot
                            // binds either token to this port.
                            OwnerBridge.registrationFailed(app, "beta")
                            OwnerBridge.reconcile(app) {
                                completedAt.add(passes.get())
                                // A new request at completion must get its own pass.
                                OwnerBridge.reconcile(app) { completedAt.add(passes.get()) }
                            }
                        }
                        link.send(Protocol.registrations(listOf("alpha", "beta"), emptyList()))
                    }
                    Protocol.REGISTRATION_FAILED -> failures.add(Protocol.parseJson(frame).getString("token"))
                }
            },
            onLink = {},
            onLinkClosed = { closed.countDown() },
            onBound = { bound.complete(it) },
        )
        server.start()
        try {
            Config(app).ownerBridgePorts = listOf(bound.get(5, TimeUnit.SECONDS))
            OwnerBridge.registrationFailed(app, "alpha")
            assertTrue(closed.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(2, 3), completedAt.toList())
            assertEquals(listOf("alpha", "beta"), failures.sorted())
        } finally {
            server.stop()
        }
    }

    @Test fun distributorKeepsItsIdAcrossRestarts() {
        val id = Protocol.parseRegistrations(EndpointStore(app).snapshot()).profileId
        assertNotNull(id)
        assertEquals(id, Protocol.parseRegistrations(EndpointStore(app).snapshot()).profileId)
    }

    @Test fun onlyTheSameProfileCanPruneItsMissingTokens() {
        installTestSigner()
        val bound = CompletableFuture<Int>()
        val snapshot = AtomicReference(
            Protocol.registrations(listOf("private"), emptyList()),
        )
        val server = LoopbackServer(
            app, candidates = { listOf(0) },
            onFrame = { frame, link ->
                if (frame.type == Protocol.HELLO && acceptHello(frame, link, "OWNER")) {
                    link.send(snapshot.get())
                }
            },
            onLink = {}, onLinkClosed = {}, onBound = { bound.complete(it) },
        )
        server.start()
        try {
            val port = bound.get(5, TimeUnit.SECONDS)
            val cfg = Config(app)
            val owner = OwnerStore.get(app)
            fun sweep(profile: String?, vararg tokens: String) {
                snapshot.set(Protocol.registrations(tokens.toList(), emptyList(), profile))
                OwnerBridge.reconcile(app)
            }
            cfg.ownerBridgePorts = listOf(port)
            sweep("private-space", "private")
            owner.enqueue(OwnerStore.PendingPush(42, "private", byteArrayOf(1)))
            sweep("work")
            assertEquals(port, owner.portFor("private"))
            assertEquals(42L, owner.pendingIds().single())
            sweep(null)
            assertEquals(port, owner.portFor("private"))
            cfg.ownerBridgePorts = listOf(Config.BRIDGE_PORT, port)
            sweep("private-space")
            assertEquals(true, OwnerBridge.lastSweep[port])
            assertEquals(false, OwnerBridge.lastSweep[Config.BRIDGE_PORT])
            assertNull(owner.portFor("private"))
            assertTrue(owner.pendingIds().isEmpty())
        } finally {
            server.stop()
        }
    }

    @Test fun changingDistributorInvalidatesLateUnregister() {
        val other = "test.other.ntfy"
        installDistributor(other)
        OwnerConnector.select(app, ntfy)
        OwnerConnector.register(app, "app")
        val old = lastRegistration().getStringExtra("token")
        OwnerConnector.select(app, other)
        OwnerConnector.register(app, "app")
        assertEquals(other, lastRegistration().`package`)
        assertNotEquals(old, lastRegistration().getStringExtra("token"))
        val reply = Intent(Actions.ACTION_UNREGISTERED).putExtra("token", old)
        assertNull(OwnerConnector.receiveUnregistered(app, reply))
        assertEquals(other, UnifiedPush.getSavedDistributor(app))
    }

    @Test fun reselectingSameDistributorForcesRecoveryOnNextReconcile() {
        OwnerConnector.select(app, ntfy)
        val store = OwnerStore.get(app)
        store.bindPort("app", 12345)
        OwnerConnector.register(app, "app")
        val original = lastRegistration().getStringExtra("token")
        store.putEndpoint("app", "https://example.org/stale")
        OwnerConnector.select(app, ntfy)
        assertNull(store.endpointFor("app"))
        assertEquals(12345, store.portFor("app"))
        assertTrue(OwnerConnector.register(app, "app"))
        assertEquals(original, lastRegistration().getStringExtra("token"))
    }

    @Test fun burstSharesSessionsAndCommitsEachAckBeforeSendingTheNextPush() {
        installTestSigner()
        val store = OwnerStore.get(app)
        val bound = CompletableFuture<Int>()
        val sessions = AtomicInteger()
        val received = ConcurrentLinkedQueue<Int>()
        val release = CountDownLatch(1)
        val completed = CountDownLatch(50)
        val previousStillQueued = AtomicInteger()
        var last: Long? = null
        val server = LoopbackServer(
            app, candidates = { listOf(0) },
            onFrame = { frame, link ->
                when (frame.type) {
                    Protocol.HELLO -> {
                        sessions.incrementAndGet()
                        acceptHello(frame, link, "OWNER")
                        link.send(Protocol.registrations(listOf("burst"), emptyList()))
                    }
                    Protocol.PUSH -> {
                        val push = Protocol.parsePush(frame)
                        if (last?.let { store.pendingPush(it) } != null) previousStillQueued.incrementAndGet()
                        last = push.msgId
                        received.add(push.payload.single().toInt())
                        release.await(5, TimeUnit.SECONDS)
                        link.send(Protocol.pushAck(push.msgId))
                    }
                }
            },
            onLink = {}, onLinkClosed = {}, onBound = { bound.complete(it) },
        )
        server.start()
        try {
            store.bindPort("burst", bound.get(5, TimeUnit.SECONDS))
            OwnerConnector.select(app, ntfy)
            OwnerConnector.register(app, "burst")
            val token = lastRegistration().getStringExtra("token")
            val receiver = OwnerPushReceiver()
            repeat(50) { index ->
                val message = Intent(Actions.ACTION_MESSAGE)
                    .putExtra("token", token)
                    .putExtra("bytesMessage", byteArrayOf(index.toByte()))
                receiver.dispatch(app, message).thenRun {
                    completed.countDown()
                }
            }
            release.countDown()
            assertTrue(completed.await(10, TimeUnit.SECONDS))
            assertEquals((0..49).toList(), received.toList())
            assertTrue("opened ${sessions.get()} sessions", sessions.get() in 1..2)
            assertEquals(0, previousStillQueued.get())
            assertTrue(store.pendingIds().isEmpty())
        } finally {
            release.countDown()
            server.stop()
        }
    }

    @Test fun repeatedDisconnectsKeepTheSamePushUntilAcknowledged() {
        installTestSigner()
        val store = OwnerStore.get(app)
        val bound = CompletableFuture<Int>()
        val ids = ConcurrentLinkedQueue<Long>()
        val server = LoopbackServer(
            app, candidates = { listOf(0) },
            onFrame = { frame, link ->
                when (frame.type) {
                    Protocol.HELLO -> {
                        acceptHello(frame, link, "OWNER")
                        link.send(Protocol.registrations(listOf("retry"), emptyList()))
                    }
                    Protocol.PUSH -> {
                        val id = Protocol.parsePush(frame).msgId
                        ids.add(id)
                        if (ids.size <= 5) link.close() else link.send(Protocol.pushAck(id))
                    }
                }
            },
            onLink = {}, onLinkClosed = {}, onBound = { bound.complete(it) },
        )
        server.start()
        try {
            val port = bound.get(5, TimeUnit.SECONDS)
            store.bindPort("retry", port)
            OwnerBridge.deliver(app, "retry", byteArrayOf(1)).get(3, TimeUnit.SECONDS)
            repeat(4) { OwnerBridge.reconcilePort(app, port) }
            val id = store.pendingIds().single()
            OwnerBridge.reconcilePort(app, port)
            assertTrue(store.pendingIds().isEmpty())
            assertEquals(List(6) { id }, ids.toList())
        } finally {
            server.stop()
        }
    }

    @Test fun registrationCarriesIdentityAndVapidAndRelaysTheFailureReason() {
        installTestSigner()
        OwnerConnector.select(app, ntfy)
        val key = "A".repeat(87)
        val bound = CompletableFuture<Int>()
        val failed = CompletableFuture<String>()
        val server = LoopbackServer(
            app, candidates = { listOf(0) },
            onFrame = { frame, link ->
                when (frame.type) {
                    Protocol.HELLO -> {
                        acceptHello(frame, link, "OWNER")
                        link.send(EndpointStore(app).snapshot())
                    }
                    Protocol.REGISTRATION_FAILED -> failed.complete(Protocol.parseJson(frame).getString("reason"))
                }
            },
            onLink = {}, onLinkClosed = {}, onBound = { bound.complete(it) },
        )
        server.start()
        try {
            val request = Intent(Actions.ACTION_REGISTER)
                .putExtra("vapid", key).putExtra("token", "app")
                .putExtra("pi", android.app.PendingIntent.getBroadcast(app, 0, Intent("dummy"), android.app.PendingIntent.FLAG_IMMUTABLE))
            Config(app).forcedRole = eu.nosini.unifiedshim.role.Role.PRIVATE
            eu.nosini.unifiedshim.distributor.RegisterReceiver().onReceive(app, request)
            OwnerBridge.reconcilePort(app, bound.get(3, TimeUnit.SECONDS))
            val registration = lastRegistration()
            assertEquals(key, registration.getStringExtra("vapid"))
            assertTrue(registration.hasExtra("pi"))
            val failure = Intent(Actions.ACTION_REGISTRATION_FAILED)
                .putExtra("reason", "ACTION_REQUIRED")
                .putExtra("token", registration.getStringExtra("token"))
            OwnerPushReceiver().dispatch(app, failure)
            assertEquals("ACTION_REQUIRED", failed.get(3, TimeUnit.SECONDS))
        } finally {
            server.stop()
        }
    }
}
