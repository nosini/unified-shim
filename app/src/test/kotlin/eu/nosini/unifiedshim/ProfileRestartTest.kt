package eu.nosini.unifiedshim

import android.content.Intent
import eu.nosini.unifiedshim.boot.BootReceiver
import eu.nosini.unifiedshim.common.Config
import eu.nosini.unifiedshim.distributor.DistributorService
import eu.nosini.unifiedshim.role.Role
import eu.nosini.unifiedshim.ui.MainActivity
import org.junit.Assert.assertEquals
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
}
