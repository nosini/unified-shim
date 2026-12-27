package eu.nosini.unifiedshim.distributor

import android.content.BroadcastReceiver
import eu.nosini.unifiedshim.App
import android.content.Context
import android.content.Intent
import android.os.Build
import eu.nosini.unifiedshim.common.Logx
import eu.nosini.unifiedshim.role.Role
import eu.nosini.unifiedshim.role.RoleDetector

/** Process registration changes and replies before requesting a service
 *  start. A denied start must only postpone the bridge round trip. */
class RegisterReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (RoleDetector.detect(context) != Role.PRIVATE) return
        val action = intent.action
        if (action != UnifiedPush.ACTION_REGISTER && action != UnifiedPush.ACTION_UNREGISTER) return
        val sender = if (Build.VERSION.SDK_INT >= 34) sentFromPackage else null
        val token: String
        val app: String
        val vapid: String?
        try {
            token = intent.getStringExtra(UnifiedPush.EXTRA_TOKEN) ?: return
            app = UnifiedPush.applicationOf(intent, sender) ?: return
            vapid = intent.getStringExtra(UnifiedPush.EXTRA_VAPID)
        } catch (_: RuntimeException) {
            // Unmarshalling extras from an exported receiver can fail.
            return
        }
        val controller = (context.applicationContext as App).distributorController
        if (action == UnifiedPush.ACTION_REGISTER) {
            if (token.toByteArray().size !in 1..100) return
            if (vapid != null && vapid.toByteArray().size > 87) {
                AppMessenger(context).registrationFailed(app, token, "INTERNAL_ERROR")
                return
            }
            if (!controller.onRegister(token, app, vapid)) return
        } else {
            if (!controller.onUnregister(token, app)) return
        }
        if (!DistributorService.running) {
            try {
                DistributorService.ensureStarted(context)
            } catch (e: RuntimeException) {
                Logx.e("recv", "service start deferred until next app open", e)
            }
        }
    }
}

/** Android sends this protected broadcast after a full uninstall, not an update. */
class PackageRemovedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_PACKAGE_FULLY_REMOVED || intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return
        if (RoleDetector.detect(context) != Role.PRIVATE) return
        val pkg = intent.data?.schemeSpecificPart ?: return
        (context.applicationContext as App).distributorController.onApplicationRemoved(pkg)
    }
}
