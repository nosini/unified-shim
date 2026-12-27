package eu.nosini.unifiedshim.owner

import android.app.BroadcastOptions
import android.app.PendingIntent
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import eu.nosini.unifiedshim.distributor.UnifiedPush as Actions
import android.content.Intent
import eu.nosini.unifiedshim.common.Config
import org.unifiedpush.android.connector.MessagingReceiver
import org.unifiedpush.android.connector.UnifiedPush

/** The connector clears its distributor when the last instance disappears.
 *  Keep the selection independently and serialize connector store changes. */
internal object OwnerConnector {
    @Synchronized
    fun select(context: Context, distributor: String) {
        // The connector indexes replies solely by its internal token. Retire
        // every old mapping before another distributor can reuse those tokens.
        val config = Config(context)
        val old = config.selectedDistributor ?: UnifiedPush.getSavedDistributor(context)
        if (old != distributor) UnifiedPush.forceRemoveDistributor(context)
        // Selecting the same package repairs a cleared or reinstalled ntfy.
        // Keep its tokens for idempotent REGISTER on the next active snapshot.
        OwnerStore.get(context).clearEndpoints()
        config.selectedDistributor = distributor
        UnifiedPush.saveDistributor(context, distributor)
    }

    @Synchronized
    fun selected(context: Context): String? {
        val config = Config(context)
        val saved = UnifiedPush.getSavedDistributor(context)
        val selected = config.selectedDistributor ?: return saved?.also {
            // Migrate an existing installation before removing its last instance.
            config.selectedDistributor = it
        }
        if (saved != selected) {
            if (selected !in UnifiedPush.getDistributors(context)) return null
            UnifiedPush.saveDistributor(context, selected)
        }
        return selected
    }

    @Synchronized
    fun register(context: Context, token: String, vapid: String? = null): Boolean {
        if (selected(context) == null) return false
        UnifiedPush.registerApp(RegistrationContext(context, vapid), token)
        return true
    }

    @Synchronized
    fun unregister(context: Context, token: String) {
        selected(context)
        UnifiedPush.unregisterApp(RegistrationContext(context, null), token)
        selected(context)
    }

    // MessagingReceiver removes the instance *after* invoking onUnregistered.
    // Finish that removal before the bridge can request a fresh registration.
    @Synchronized
    fun receiveUnregistered(context: Context, intent: Intent): String? {
        var released: String? = null
        object : MessagingReceiver() {
            override fun onUnregistered(context: Context, instance: String) {
                selected(context)
                released = instance
            }
        }.onReceive(context, intent)
        if (released != null) selected(context)
        return released
    }
}

/** Connector 2.5 owns token storage and preserves encrypted bytes. Supply the
 *  AND_3 registration fields at its single-argument sendBroadcast call. */
private class RegistrationContext(context: Context, private val vapid: String?) : ContextWrapper(context) {
    override fun sendBroadcast(intent: Intent) {
        if (intent.action != Actions.ACTION_REGISTER && intent.action != Actions.ACTION_UNREGISTER) {
            super.sendBroadcast(intent)
            return
        }
        if (vapid != null) intent.putExtra(Actions.EXTRA_VAPID, vapid)
        val dummy = Intent(Actions.DUMMY_PACKAGE).setPackage(Actions.DUMMY_PACKAGE)
        intent.putExtra(Actions.EXTRA_PI, PendingIntent.getBroadcast(this, 0, dummy, PendingIntent.FLAG_IMMUTABLE))
        if (Build.VERSION.SDK_INT >= 34) {
            val options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true)
            super.sendBroadcast(intent, null, options.toBundle())
        } else {
            super.sendBroadcast(intent)
        }
    }
}
