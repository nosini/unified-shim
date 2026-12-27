package eu.nosini.unifiedshim.distributor

import android.content.Context
import android.content.Intent
import android.net.Uri
import eu.nosini.unifiedshim.common.Config
import eu.nosini.unifiedshim.owner.OwnerStore
import eu.nosini.unifiedshim.role.Role
import eu.nosini.unifiedshim.transport.protocol.Protocol
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class StoreRecoveryTest {
    private val app = RuntimeEnvironment.getApplication()

    @Test fun badEntryDoesNotHideLaterRegistrationsOrAuthorizePruning() {
        app.getSharedPreferences("unifiedshim_endpoints", Context.MODE_PRIVATE).edit()
            .putString("regs", """{"a":{"app":"one"},"bad":{},"b":{"app":"two"}}""")
            .putString("deprovision", """["old"]""").commit()
        val store = EndpointStore(app)
        assertEquals(setOf("a", "b"), store.activeTokens().toSet())
        assertEquals(listOf("old"), store.deprovisionTokens())
        store.putPending("c", "three")
        val snapshot = Protocol.parseJson(EndpointStore(app).snapshot())
        assertFalse(snapshot.optBoolean("complete", true))
    }

    @Test fun malformedPortDoesNotSuppressOtherRoutesOrEndpointData() {
        app.getSharedPreferences("unifiedshim_owner", Context.MODE_PRIVATE).edit()
            .putString("ports", """{"a":28472,"bad":"oops","b":28473}""")
            .putString("endpoints", """{"a":"test"}""").commit()
        val store = OwnerStore(app)
        assertEquals("test", store.endpointFor("a"))
        assertNull(store.portFor("bad"))
        assertEquals(28473, store.portFor("b"))
    }

    @Test fun onlyFullUninstallQueuesAllTokensOfTheRemovedPackage() {
        Config(app).forcedRole = Role.PRIVATE
        val store = EndpointStore.get(app)
        store.putPending("a", "removed.app")
        store.putPending("b", "removed.app")
        store.putPending("c", "kept.app")
        val removed = Intent(Intent.ACTION_PACKAGE_FULLY_REMOVED, Uri.parse("package:removed.app"))
        val receiver = PackageRemovedReceiver()
        receiver.onReceive(app, removed.putExtra(Intent.EXTRA_REPLACING, true))
        assertEquals(3, store.all().size)
        receiver.onReceive(app, removed.putExtra(Intent.EXTRA_REPLACING, false))
        val restored = EndpointStore(app)
        assertEquals(listOf("c"), restored.activeTokens())
        assertEquals(setOf("a", "b"), restored.deprovisionTokens().toSet())
    }
}
