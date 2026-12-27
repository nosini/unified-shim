package eu.nosini.unifiedshim.distributor

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Looper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLog
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
class AppMessengerTest {
    private val events = mutableListOf<String>()
    private val messages = mutableListOf<Intent>()
    private var denied = false
    private val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getApplicationContext(): Context = this

        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
            assertEquals("org.unifiedpush.android.connector.RAISE_TO_FOREGROUND", service.action)
            assertEquals("test.app", service.`package`)
            assertTrue(flags and BIND_AUTO_CREATE != 0)
            events.add("bind")
            if (denied) throw SecurityException()
            conn.onServiceConnected(ComponentName("test.app", "Raise"), Binder())
            return true
        }

        override fun unbindService(conn: ServiceConnection) {
            events.add("unbind")
        }

        override fun sendBroadcast(intent: Intent) {
            events.add("broadcast")
            messages.add(intent)
        }
    }

    @Test fun holdsBindingForFiveSecondsAfterSending() {
        AppMessenger(context).message("test.app", "token", byteArrayOf(1), 1)
        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(Duration.ofMillis(4999))
        assertEquals(listOf("bind", "broadcast"), events)
        main.idleFor(Duration.ofMillis(1))
        assertEquals(listOf("bind", "broadcast", "unbind"), events)
        assertEquals(UnifiedPush.ACTION_MESSAGE, messages.single().action)
    }

    @Test fun bindingDeniedStillSendsOnce() {
        denied = true
        AppMessenger(context).message("test.app", "token", byteArrayOf(1), 1)
        assertEquals(1, messages.size)
    }

    @Test fun binaryPayloadIsSentOnlyOnceInTheParcel() {
        val payload = byteArrayOf(-1, 0, 7)
        AppMessenger(context).message("test.app", "token", payload, 1)
        val message = messages.single()
        assertArrayEquals(payload, message.getByteArrayExtra(UnifiedPush.EXTRA_BYTES_MESSAGE))
        assertFalse(message.hasExtra("message"))
    }

    @Test fun deliveryLogsDoNotExposeTokensOrTargetApps() {
        val token = "unique-registration-token"
        val target = "test.app"
        val messenger = AppMessenger(context)
        messenger.newEndpoint(target, token, "https://example.org/secret")
        messenger.registrationFailed(target, token, "INTERNAL_ERROR")
        messenger.message(target, token, byteArrayOf(1), 2)
        messenger.unregistered(target, token)
        val logs = ShadowLog.getLogsForTag("ushim").joinToString { it.msg }
        assertFalse(logs.contains(token))
        assertFalse(logs.contains(target))
        assertFalse(logs.contains("example.org"))
    }
}
