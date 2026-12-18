package dev.clipbridge

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TransferTest {
    private val app get() = RuntimeEnvironment.getApplication() as BridgeApp
    private fun store(namespace: String) = TransferStore(app, namespace, app)
    private val item = Item("a".repeat(32), "video.mp4", 5_000_000_001L, "file", "content://provider/1")
    private val completed = "b".repeat(32)

    @Test fun queueAndReceiptSurviveReopening() {
        val second = item.copy(id = "c".repeat(32), size = -1L, uri = "content://provider/2")
        store("first").apply {
            add(item)
            add(second)
            markReceived(completed)
        }
        store("first").apply {
            assertEquals(item, next())
            assertTrue(hasReceipt(completed))
            remove(item)
        }
        assertEquals(second, store("first").next())
    }

    @Test fun partialAndQueueArePrivateToPairingAndRemovedOnRevocation() {
        val old = store("old")
        old.add(item)
        old.markReceived(completed)
        val part = old.partial(item.id).apply { writeText("partial") }
        assertEquals(7L, store("old").partial(item.id).length())
        val other = store("other")
        assertFalse(other.partial(item.id).exists())
        assertFalse(other.hasReceipt(completed))
        assertNull(other.next())
        other.partial(item.id).writeText("separate")
        old.forget()
        assertFalse(part.exists())
        assertNull(store("old").next())
        assertFalse(store("old").hasReceipt(completed))
        assertEquals("separate", other.partial(item.id).readText())
    }

    @Test fun cleanupOnlyExpiresInactivePartials() {
        val files = store("cleanup")
        val recent = files.partial(item.id).apply { writeText("fresh") }
        val old = files.partial(completed).apply {
            writeText("abandoned")
            assertTrue(setLastModified(System.currentTimeMillis() - 8L * 24 * 60 * 60 * 1000))
        }
        files.cleanup()
        assertTrue(recent.exists())
        assertFalse(old.exists())
    }

    @Test fun wireOffersCannotSupplyLocalUrisOrRelativePaths() {
        val offer = item.offer(0).put("uri", "content://private/42").put("name", "../folder\\photo.png")
        assertEquals("photo.png", Item.read(offer).name)
        assertNull(Item.read(offer).uri)
        assertThrows(IllegalArgumentException::class.java) { store("test").partial("../escape") }
        assertThrows(IllegalArgumentException::class.java) { Item.read(offer.put("size", -2)) }
    }

    @Test fun onlyLanIpv4CandidatesAreAccepted() {
        listOf("192.168.0.2", "10.0.0.2", "172.31.255.1", "169.254.2.9").forEach {
            assertEquals(it, localAddress(it).hostAddress)
        }
        listOf("127.0.0.1", "localhost", "0.0.0.0", "8.8.8.8", "172.32.0.2", "192.168.0.256").forEach {
            assertThrows(IllegalArgumentException::class.java) { localAddress(it) }
        }
    }
}
