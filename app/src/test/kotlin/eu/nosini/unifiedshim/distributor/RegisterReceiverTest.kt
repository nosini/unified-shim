package eu.nosini.unifiedshim.distributor

import android.app.PendingIntent
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import eu.nosini.unifiedshim.common.Config
import eu.nosini.unifiedshim.role.Role
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class RegisterReceiverTest {
    private val app = RuntimeEnvironment.getApplication()
    private val store = EndpointStore.get(app)
    private var starts = 0
    private val denied = object : ContextWrapper(app) {
        override fun startForegroundService(service: Intent): ComponentName {
            starts++
            throw SecurityException("restricted")
        }
    }

    @Before fun selectPrivateRole() {
        Config(app).forcedRole = Role.PRIVATE
    }

    private fun request(action: String) = Intent(action).apply {
        putExtra("token", "abc")
        putExtra("pi", PendingIntent.getBroadcast(app, 0, Intent("dummy"), PendingIntent.FLAG_IMMUTABLE))
    }

    @Test fun rejectedServiceStartStillRepliesToKnownRegistrationsAndUnregisters() {
        store.putPending("abc", app.packageName)
        store.setEndpoint("abc", "https://example.org/push")
        val receiver = RegisterReceiver()
        receiver.onReceive(denied, request(UnifiedPush.ACTION_REGISTER))
        receiver.onReceive(denied, request(UnifiedPush.ACTION_UNREGISTER))
        val replies = shadowOf(app).broadcastIntents.filter { it.getStringExtra("token") == "abc" }
        assertEquals(listOf(UnifiedPush.ACTION_NEW_ENDPOINT, UnifiedPush.ACTION_UNREGISTERED), replies.map { it.action })
        assertEquals(listOf("abc"), store.deprovisionTokens())
    }

    @Test fun sharedIdentityTakesPrecedenceOverIntentExtras() {
        assertEquals("verified.app", UnifiedPush.applicationOf(request(UnifiedPush.ACTION_REGISTER), "verified.app"))
        assertEquals("verified.app", UnifiedPush.applicationOf(Intent(), "verified.app"))
    }

    @Test fun noClaimedPackageOrBareTokenCanChangeRegistrations() {
        val receiver = RegisterReceiver()
        val fake = Intent(UnifiedPush.ACTION_REGISTER).putExtra("token", "abc").putExtra("application", "other.app")
        receiver.onReceive(denied, fake)
        assertNull(store.byToken("abc"))
        store.putPending("abc", "other.app")
        receiver.onReceive(denied, Intent(UnifiedPush.ACTION_UNREGISTER).putExtra("token", "abc"))
        receiver.onReceive(denied, request(UnifiedPush.ACTION_UNREGISTER))
        receiver.onReceive(denied, request("unrelated.action"))
        assertEquals("other.app", store.byToken("abc")?.app)
        assertEquals(0, starts)
    }

    @Test fun collisionIsReportedOnlyToTheSecondPackage() {
        store.putPending("abc", "other.app")
        store.setEndpoint("abc", "https://example.org/secret")
        RegisterReceiver().onReceive(denied, request(UnifiedPush.ACTION_REGISTER))
        val reply = shadowOf(app).broadcastIntents.single { it.getStringExtra("token") == "abc" }
        assertEquals(UnifiedPush.ACTION_REGISTRATION_FAILED, reply.action)
        assertEquals(app.packageName, reply.`package`)
        assertFalse(reply.hasExtra("endpoint"))
        assertEquals("other.app", store.byToken("abc")?.app)
    }

    @Test @org.robolectric.annotation.Config(sdk = [30, 35])
    fun malformedIdentityIsIgnored() {
        val malformed = Intent(UnifiedPush.ACTION_REGISTER).putExtra("pi", Intent("not.a.pending.intent"))
        assertNull(UnifiedPush.applicationOf(malformed))
    }
}
