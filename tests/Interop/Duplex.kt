package dev.clipbridge

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.*
import kotlin.random.Random

/** The actual Android session and actual Windows server use temporary local files.
 * Block the first two sources at their open boundary, so the test would time out
 * if only one transfer were allowed or if they prevented a clipboard message. */
internal fun duplex(wire: Wire, confirmReceipts: () -> Unit) {
    val dir = Files.createTempDirectory("clipbridge-parallel").toFile()
    val sources = mapOf(
        "один.pdf" to Random(1).nextBytes(CHUNK_SIZE * 7 + 9),
        "二.mp4" to Random(2).nextBytes(CHUNK_SIZE * 3 + 1),
        "computer.dat" to ByteArray(0)
    )
    val queue = ConcurrentLinkedQueue<Item>()
    sources.keys.forEachIndexed { i, name ->
        queue.add(Item((i + 1).toString().repeat(32), name, sources.getValue(name).size.toLong(), "file"))
    }
    val opening = CountDownLatch(2)
    val unblock = CountDownLatch(1)
    val text = CountDownLatch(1)
    val transfers = CountDownLatch(6)
    val received = ConcurrentHashMap.newKeySet<String>()
    val files = object : SessionFiles, SessionEvents {
        override fun next(exclude: Set<String>) = queue.firstOrNull { it.id !in exclude }
        override fun find(id: String) = queue.firstOrNull { it.id == id }
        override fun remove(item: Item) { check(queue.remove(item)) }
        override fun open(item: Item): InputStream {
            opening.countDown()
            check(unblock.await(12, TimeUnit.SECONDS))
            return ByteArrayInputStream(sources.getValue(item.name))
        }
        override fun hasReceipt(id: String) = id in received
        override fun markReceived(id: String) { check(received.add(id)) }
        override fun partial(id: String) = File(dir, "$id.part")
        override fun publish(temp: File, item: Item): () -> Unit {
            check(sources.getValue(item.name).contentEquals(temp.readBytes()))
            return { error("Unexpected clipboard item") }
        }
        override fun transfer(value: Transfer) {
            check(value.error == null)
            if (value.done) transfers.countDown()
        }
        override fun error(message: String) = throw AssertionError(message)
        override fun text(plain: String, html: String?) {
            check(plain == "text during batch" && html == "<b>Я</b>")
            text.countDown()
        }
    }
    val control = Executors.newSingleThreadExecutor()
    val pool = Executors.newCachedThreadPool()
    val timer = Executors.newSingleThreadScheduledExecutor()
    val session = Session(wire, files, files, control, pool, pool, timer, { true }, { false }) { _, _ -> }
    val process = pool.submit {
        try { session.run() } catch (_: IOException) { } finally { session.close() }
    }
    try {
        check(opening.await(10, TimeUnit.SECONDS))
        session.sendText("text during batch", "<b>Я</b>")
        check(text.await(5, TimeUnit.SECONDS))
        unblock.countDown()
        check(transfers.await(15, TimeUnit.SECONDS))
        check(queue.isEmpty() && received.size == 3)
        confirmReceipts()
        check(dir.listFiles()!!.isEmpty())
        println("PASS Android Session + Windows BridgeServer, 2 simultaneous streams, 3 files each way, text during transfer")
    } finally {
        unblock.countDown()
        session.close()
        listOf(control, pool, timer).forEach { it.shutdownNow() }
        runCatching { process.get(5, TimeUnit.SECONDS) }
        dir.deleteRecursively()
    }
}
