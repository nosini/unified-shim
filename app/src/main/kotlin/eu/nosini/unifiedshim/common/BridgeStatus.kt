package eu.nosini.unifiedshim.common

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

/** Batch event bursts while a status screen is visible. Read current state
 *  at display time, including on each new Activity after rotation. */
internal object BridgeStatus {
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val scheduled = AtomicBoolean()
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    fun subscribe(listener: () -> Unit) { listeners.add(listener) }
    fun unsubscribe(listener: () -> Unit) { listeners.remove(listener) }

    fun changed() {
        if (listeners.isEmpty() || !scheduled.compareAndSet(false, true)) return
        main.postDelayed({
            scheduled.set(false)
            listeners.forEach { it() }
        }, 100)
    }
}
