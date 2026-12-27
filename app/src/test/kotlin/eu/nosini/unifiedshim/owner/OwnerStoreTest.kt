package eu.nosini.unifiedshim.owner

import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class OwnerStoreTest {
    private val app = RuntimeEnvironment.getApplication()

    @Test fun busyProfileCannotEvictAnotherProfilesPushes() {
        val store = OwnerStore.get(app)
        store.bindPort("work", 28472, "profile1")
        store.bindPort("private", 28473, "profile2")
        repeat(5) { store.enqueue(OwnerStore.PendingPush(it.toLong(), "work", byteArrayOf(1))) }
        repeat(260) { store.enqueue(OwnerStore.PendingPush(100L + it, "private", byteArrayOf(2))) }
        val pending = store.pendingIds().mapNotNull(store::pendingPush)
        assertEquals(5, pending.count { it.token == "work" })
        assertEquals(256, pending.count { it.token == "private" })
        assertEquals(4L, store.droppedCount())
        assertEquals(104L, pending.first { it.token == "private" }.msgId)
    }

    @Test fun oversizedPayloadNeverEntersTheOutbox() {
        val store = OwnerStore.get(app)
        store.enqueue(OwnerStore.PendingPush(1, "work", ByteArray(65537)))
        assertTrue(store.pendingIds().isEmpty())
        assertEquals(1L, store.droppedCount())
    }

    @Test fun loadsLegacyPendingPushesInOrder() {
        val prefs = app.getSharedPreferences("unifiedshim_owner", Context.MODE_PRIVATE)
        prefs.edit().putString("pending", """[
            {"token":"work","msgId":55,"payload":"AQI="},
            {"token":"work","msgId":12,"payload":"Aw=="}
        ]""").commit()
        val store = OwnerStore.get(app)
        val pending = store.pendingIds().mapNotNull(store::pendingPush)
        assertEquals(listOf(55L, 12L), pending.map { it.msgId })
        assertArrayEquals(byteArrayOf(1, 2), pending.first().payload)
        assertFalse(prefs.contains("pending"))
        store.removePending(55)
        // Simulate process death before the old preference removal hits disk.
        prefs.edit().putString("pending", """[{"token":"work","msgId":55,"payload":"AQI="}]""").commit()
        val reopened = OwnerStore(app)
        assertEquals(listOf(12L), reopened.pendingIds())
    }
}
