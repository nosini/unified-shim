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
}
