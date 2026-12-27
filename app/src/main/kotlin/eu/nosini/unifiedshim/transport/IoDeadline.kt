package eu.nosini.unifiedshim.transport

import java.io.Closeable
import java.net.SocketTimeoutException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private val deadlines = ScheduledThreadPoolExecutor(1) {
    Thread(it, "bridge-deadline").apply { isDaemon = true }
}.apply { removeOnCancelPolicy = true }

/** Socket read timeouts cannot interrupt writes. Close the underlying socket
 *  without acquiring the writer lock or running link callbacks on the timer. */
internal fun <T> Closeable.withIoDeadline(timeoutMs: Int, operation: () -> T): T {
    val active = AtomicBoolean(true)
    val alarm = deadlines.schedule({
        if (active.getAndSet(false)) close()
    }, timeoutMs.toLong(), TimeUnit.MILLISECONDS)
    try {
        val result = operation()
        if (!active.getAndSet(false)) throw SocketTimeoutException("bridge I/O deadline exceeded")
        return result
    } finally {
        active.set(false)
        alarm.cancel(false)
    }
}
