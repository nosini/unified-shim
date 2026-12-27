package eu.nosini.unifiedshim.distributor

import android.app.PendingIntent
import android.content.Intent
import android.os.Build

/** UnifiedPush distributor action + extra constants. */
object UnifiedPush {
    // app -> distributor
    const val ACTION_REGISTER = "org.unifiedpush.android.distributor.REGISTER"
    const val ACTION_UNREGISTER = "org.unifiedpush.android.distributor.UNREGISTER"
    const val ACTION_MESSAGE_ACK = "org.unifiedpush.android.distributor.MESSAGE_ACK"

    // distributor -> app
    const val ACTION_NEW_ENDPOINT = "org.unifiedpush.android.connector.NEW_ENDPOINT"
    const val ACTION_REGISTRATION_FAILED = "org.unifiedpush.android.connector.REGISTRATION_FAILED"
    const val ACTION_UNREGISTERED = "org.unifiedpush.android.connector.UNREGISTERED"
    const val ACTION_RAISE = "org.unifiedpush.android.connector.RAISE_TO_FOREGROUND"
    const val ACTION_MESSAGE = "org.unifiedpush.android.connector.MESSAGE"

    /** Connector 3.x app identity: an immutable PendingIntent created by the app. */
    const val EXTRA_PI = "pi"
    const val EXTRA_TOKEN = "token"
    const val EXTRA_ENDPOINT = "endpoint"
    const val EXTRA_BYTES_MESSAGE = "bytesMessage"
    const val EXTRA_MESSAGE_ID = "id"
    const val EXTRA_VAPID = "vapid"
    const val EXTRA_REASON = "reason"

    /** Dummy target used by the link handshake PendingIntents (sender identity only). */
    const val DUMMY_PACKAGE = "org.unifiedpush.dummy_app"

    /** Prefer Android's shared identity. A plain application extra is caller-controlled. */
    @Suppress("DEPRECATION")
    fun applicationOf(intent: Intent, sender: String? = null): String? {
        if (!sender.isNullOrBlank()) return sender
        val pi = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_PI, PendingIntent::class.java)
        } else {
            intent.getParcelableExtra<android.os.Parcelable>(EXTRA_PI) as? PendingIntent
        } ?: return null
        if (Build.VERSION.SDK_INT >= 31 && !pi.isImmutable) return null
        return pi.creatorPackage?.takeIf { it.isNotBlank() }
    }
}
