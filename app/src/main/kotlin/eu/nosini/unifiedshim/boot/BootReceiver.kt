package eu.nosini.unifiedshim.boot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import eu.nosini.unifiedshim.common.Logx
import eu.nosini.unifiedshim.role.ServiceLauncher

/** Restart on boot, app update or package unsuspension where Android allows it. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        Logx.i("boot", "received $action")
        when (action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_UNSUSPENDED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> try {
                ServiceLauncher.startForRole(context)
            } catch (e: Exception) {
                Logx.e("boot", "could not start service after $action", e)
            }
            else -> Logx.d("boot", "ignoring $action")
        }
    }
}
