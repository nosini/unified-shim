package eu.nosini.unifiedshim

import android.content.Intent
import eu.nosini.unifiedshim.boot.BootReceiver
import eu.nosini.unifiedshim.common.Config
import eu.nosini.unifiedshim.distributor.DistributorService
import eu.nosini.unifiedshim.distributor.RegisterReceiver
import eu.nosini.unifiedshim.distributor.UnifiedPush
import eu.nosini.unifiedshim.owner.OwnerListenerService
import eu.nosini.unifiedshim.role.Role
import eu.nosini.unifiedshim.ui.MainActivity
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class ProfileRestartTest {
    private val app = RuntimeEnvironment.getApplication()

    @Before fun selectPrivateRole() {
        Config(app).forcedRole = Role.PRIVATE
        App.gateComponentsForRole(app)
    }

    @Test fun openingDistributorStartsListenerWithoutPriorBackgroundFailure() {
        Robolectric.buildActivity(MainActivity::class.java).create().start().use {
            assertEquals(DistributorService::class.java.name, shadowOf(app).nextStartedService?.component?.className)
        }
    }

    @Test fun packageUnsuspensionRestartsDistributor() {
        val intent = Intent(Intent.ACTION_MY_PACKAGE_UNSUSPENDED).setPackage(app.packageName)
        @Suppress("DEPRECATION")
        val receivers = app.packageManager.queryBroadcastReceivers(intent, 0)
        assertEquals(BootReceiver::class.java.name, receivers.single().activityInfo.name)
        BootReceiver().onReceive(app, intent)
        assertEquals(DistributorService::class.java.name, shadowOf(app).nextStartedService?.component?.className)
    }

    @Test fun staleRegisterInOwnerRoleIsIgnored() {
        Config(app).forcedRole = Role.OWNER
        RegisterReceiver().onReceive(app, Intent(UnifiedPush.ACTION_REGISTER)
            .putExtra("application", "test.app").putExtra("token", "stale"))
        assertNull(shadowOf(app).nextStartedService)
        assertNull(eu.nosini.unifiedshim.distributor.EndpointStore(app).byToken("stale"))
    }

    @Test fun changingRoleStopsThePreviousService() {
        App.switchRole(app, Role.OWNER)
        assertEquals(DistributorService::class.java.name, shadowOf(app).nextStoppedService.component?.className)
        App.switchRole(app, Role.PRIVATE)
        assertEquals(OwnerListenerService::class.java.name, shadowOf(app).nextStoppedService.component?.className)
    }

    @Test fun rejectedStartDoesNotEnableAutoProvision() {
        val denied = object : android.content.ContextWrapper(app) {
            override fun startForegroundService(service: Intent): android.content.ComponentName {
                throw SecurityException("restricted")
            }
        }
        assertFalse(OwnerListenerService.setEnabled(denied, true))
        assertFalse(Config(app).ownerListenerEnabled)
    }

    @Test fun failedPromotionDoesNotRestartUninitializedServices() {
        assertEquals(android.app.Service.START_NOT_STICKY, DistributorService().onStartCommand(null, 0, 1))
        assertEquals(android.app.Service.START_NOT_STICKY, OwnerListenerService().onStartCommand(null, 0, 1))
    }

    @Test fun rememberedPortIsNotDisplayedAsListening() {
        Config(app).bridgePort = 28475
        Robolectric.buildActivity(MainActivity::class.java).create().start().use { activity ->
            val root = activity.get().findViewById<android.view.View>(android.R.id.content)
            assertTrue(shadowOf(root).innerText().contains("Bridge port: not bound"))
        }
    }
}
