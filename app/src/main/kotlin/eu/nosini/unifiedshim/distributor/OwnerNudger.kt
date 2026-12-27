package eu.nosini.unifiedshim.distributor

import android.content.Context
import eu.nosini.unifiedshim.common.Config
import eu.nosini.unifiedshim.common.Logx
import eu.nosini.unifiedshim.role.Role
import eu.nosini.unifiedshim.transport.ClientHello
import eu.nosini.unifiedshim.transport.Listener
import eu.nosini.unifiedshim.transport.loopback.LoopbackClient
import eu.nosini.unifiedshim.transport.protocol.Protocol
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Distributor-side one-shot nudge to the optional owner auto-provision listener.
 *
 * Best-effort by design: a dead/unconfigured/disabled owner listener must be
 * indistinguishable from the manual-mode status quo, so every failure is logged
 * at debug/info and swallowed. Does a blocking loopback round-trip — callers must
 * never invoke this on the main thread.
 */
object OwnerNudger {

    private const val ACK_TIMEOUT_MS = 3_000L

    // Every nudge requests a complete snapshot. One queued follow-up covers
    // all changes while a previous nudge is blocked on the listener.
    private val worker = ThreadPoolExecutor(
        1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(1),
        { task -> Thread(task, "owner-nudge").apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardPolicy(),
    )

    fun schedule(context: Context) {
        val app = context.applicationContext
        worker.execute { if (DistributorService.running) nudge(app) }
    }

    private fun nudge(context: Context) {
        val cfg = Config(context)
        val ownerPort = cfg.ownerNudgePort
        if (ownerPort !in Config.PORT_RANGE) {
            Logx.d("nudge", "owner nudging disabled (port=$ownerPort)")
            return
        }
        val hello = ClientHello(Role.PRIVATE.name, ACK_TIMEOUT_MS)
        val link = LoopbackClient.connectOnce(
            context, ownerPort,
            listener = Listener.NUDGE,
            onFrame = { frame, _ -> hello.onFrame(frame) },
            onClosed = { hello.onClosed() },
        )
        if (link == null) {
            Logx.d("nudge", "owner listener unreachable on :$ownerPort")
            return
        }
        try {
            if (!hello.handshake(link)) {
                Logx.d("nudge", "no HELLO_ACK from owner listener on :$ownerPort")
                return
            }
            link.send(Protocol.nudge(cfg.bridgePort))
            Logx.i("nudge", "nudged owner listener :$ownerPort with bridge port ${cfg.bridgePort}")
        } finally {
            link.close()
        }
    }
}
