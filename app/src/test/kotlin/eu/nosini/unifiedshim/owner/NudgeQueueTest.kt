package eu.nosini.unifiedshim.owner

import org.junit.Assert.*
import org.junit.Test

class NudgeQueueTest {
    @Test fun onlyDistributorPortsCanScheduleWorkAndBurstsShareOneFollowUp() {
        val tasks = ArrayDeque<Runnable>()
        val queue = NudgeQueue { tasks.addLast(it) }
        for (port in listOf(12345, 28471, 28480)) assertFalse(queue.submit(port) { fail() })
        assertTrue(tasks.isEmpty())
        var runs = 0
        fun reconcile() {
            if (++runs == 1) repeat(20) { assertTrue(queue.submit(28472, ::reconcile)) }
        }
        repeat(20) { assertTrue(queue.submit(28472, ::reconcile)) }
        assertEquals(1, tasks.size)
        tasks.removeFirst().run()
        assertEquals(1, tasks.size)
        tasks.removeFirst().run()
        assertEquals(2, runs)
        assertTrue(tasks.isEmpty())
    }
}
