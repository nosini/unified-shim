package eu.nosini.unifiedshim.owner

import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import eu.nosini.unifiedshim.distributor.UnifiedPush as Actions
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.unifiedpush.android.connector.UnifiedPush

@RunWith(RobolectricTestRunner::class)
class OwnerConnectorTest {
    private val app = RuntimeEnvironment.getApplication()
    private val ntfy = "io.heckel.ntfy"

    @Before fun installDistributor() {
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
}
