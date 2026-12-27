package eu.nosini.unifiedshim.owner

import android.content.Context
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
    fun register(context: Context, token: String): Boolean {
        if (selected(context) == null) return false
        UnifiedPush.registerApp(context, token)
        return true
    }

    @Synchronized
    fun unregister(context: Context, token: String) {
        selected(context)
        UnifiedPush.unregisterApp(context, token)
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
