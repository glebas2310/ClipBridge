package dev.clipbridge

import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.nio.file.Files
import java.security.KeyStore
import java.util.concurrent.*
import javax.net.ssl.*
import org.json.JSONObject

/** Runs the production session over two real TLS endpoints. Only Android's SAF and
 * OS clipboard are replaced by a temporary directory and an observable event sink. */
private class TestFiles(val root: File) : SessionFiles, SessionEvents {
    val pending = ConcurrentLinkedQueue<Item>()
    val saved = ConcurrentHashMap.newKeySet<String>()
    val clipboard = ConcurrentLinkedQueue<String>()
    val transfers = ConcurrentHashMap<String, Transfer>()

    override fun next(exclude: Set<String>): Item? = pending.firstOrNull { it.id !in exclude }
    override fun find(id: String) = pending.firstOrNull { it.id == id }
    override fun remove(item: Item) { check(pending.remove(item)) }
    override fun hasReceipt(id: String) = id in saved
    override fun markReceived(id: String) { check(saved.add(id)) }
    override fun partial(id: String) = File(root, "$id.part")
    override fun open(item: Item) = File(root, item.name).inputStream()
    override fun publish(temp: File, item: Item): () -> Unit {
        temp.copyTo(File(root, item.name))
        return { clipboard.add(item.name) }
    }
    override fun transfer(value: Transfer) { transfers[value.id] = value }
    override fun text(plain: String, html: String?) { clipboard.add(plain) }
    override fun error(message: String): Unit = throw AssertionError("Session error: $message")
}

private fun certificate(root: File): Pair<SSLContext, String> {
    val tool = File(System.getProperty("java.home"), "bin/keytool")
    val path = File(root, "temporary.p12")
    val process = ProcessBuilder(tool.absolutePath, "-genkeypair", "-alias", "test", "-keyalg", "RSA",
        "-validity", "1", "-storetype", "PKCS12", "-dname", "CN=localhost", "-keystore",
        path.absolutePath, "-storepass", "test-only").inheritIO().start()
    check(process.waitFor() == 0)
    val store = KeyStore.getInstance("PKCS12")
    path.inputStream().use { store.load(it, "test-only".toCharArray()) }
    val km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
    km.init(store, "test-only".toCharArray())
    val context = SSLContext.getInstance("TLS").apply { init(km.keyManagers, null, null) }
    return context to digest().digest(store.getCertificate("test").encoded).hex()
}

private fun session(
    keys: Pair<SSLContext, String>, files: TestFiles, block: (Session, Wire) -> Unit
) {
    val local = InetAddress.getLoopbackAddress()
    val pool = Executors.newCachedThreadPool()
    val control = Executors.newSingleThreadExecutor()
    val timer = Executors.newScheduledThreadPool(1)
    val listener = keys.first.serverSocketFactory.createServerSocket(0, 1, local)
    try {
        val client = pool.submit<Wire> {
            val socket = CertificatePin(keys.second).context().socketFactory
                .createSocket(local, listener.localPort) as SSLSocket
            socket.startHandshake()
            Wire(socket)
        }
        (listener.accept() as SSLSocket).use { accepted ->
            accepted.tcpNoDelay = true
            accepted.soTimeout = 45_000
            accepted.startHandshake()
            val peer = Wire(accepted)
            val session = Session(client.get(), files, files, control, pool, pool, timer,
                { true }, { false }) { _, _ -> }
            val task = pool.submit {
                try { session.run() } catch (_: IOException) { } finally { session.close() }
            }
            try {
                check(!peer.expectFrame("pause").getBoolean("value"))
                val ping = checkNotNull(peer.receive())
                check(ping.getString("t") == "ping")
                peer.send(packet("pong", "id" to ping.getLong("id")))
                peer.send(packet("clip", "seq" to 1, "text" to "before pause state"))
                peer.send(packet("pause", "value" to false))
                block(session, peer)
            } finally {
                peer.close()
                task.get(5, TimeUnit.SECONDS)
            }
        }
    } finally {
        listener.close()
        listOf(timer, control, pool).forEach { it.shutdownNow() }
    }
}

private fun Wire.expectFrame(type: String, chunk: ((String, ByteArray, Int) -> Unit)? = null): JSONObject {
    while (true) {
        val frame = receive(chunk) ?: continue
        if (frame.getString("t") == "ping") {
            send(packet("pong", "id" to frame.getLong("id")))
            continue
        }
        check(frame.getString("t") == type) { "Expected $type, got ${frame.getString("t")}" }
        return frame
    }
}

private fun Wire.barrier() {
    send(packet("ping", "id" to 91))
    check(expectFrame("pong").getLong("id") == 91L)
}

private fun Wire.end(id: String, bytes: ByteArray) = send(packet("end", "id" to id,
    "size" to bytes.size, "sha256" to digest().digest(bytes).hex()))

private fun roundTrip(keys: Pair<SSLContext, String>, files: TestFiles) {
    val size = 1_073_741_824L + 733
    val item = Item("3".repeat(32), "large.bin", size, "file")
    val id = item.id.toByteArray()
    val data = kotlin.random.Random(123).nextBytes(CHUNK_SIZE)
    val hash = digest()
    var sent = 0L
    var sha256 = ""
    for (limit in listOf(2_097_152L, size)) {
        session(keys, files) { _, peer ->
            peer.send(item.offer(0))
            check(peer.expectFrame("offset").getLong("offset") == sent)
            while (sent < limit) {
                val count = minOf(limit - sent, data.size.toLong()).toInt()
                peer.chunk(id, data, count)
                hash.update(data, 0, count)
                sent += count
            }
            peer.barrier()
            if (sent == size) {
                sha256 = hash.digest().hex()
                peer.send(packet("end", "id" to item.id, "size" to size, "sha256" to sha256))
                peer.expectFrame("done")
            }
        }
    }
    val upload = item.copy(id = "4".repeat(32))
    files.pending.add(upload)
    session(keys, files) { _, peer ->
        check(peer.expectFrame("offer").transferId() == upload.id)
        peer.send(packet("offset", "id" to upload.id, "offset" to 0L))
        var received = 0L
        val end = peer.expectFrame("end") { key, bytes, count ->
            check(key == upload.id)
            hash.update(bytes, 0, count)
            received += count
        }
        check(received == size && hash.digest().hex() == sha256 && end.getString("sha256") == sha256)
        peer.send(packet("done", "id" to upload.id))
        peer.barrier()
        check(files.next() == null)
    }
    println("PASS Android Session: $size bytes each way, resume after 2 MiB, TLS + disk + SHA-256")
}

fun main(args: Array<String>) {
    val root = Files.createTempDirectory("clipbridge-session-").toFile()
    try {
        val keys = certificate(root)
        val files = TestFiles(root)
        val bytes = ByteArray(CHUNK_SIZE + 701) { (it * 13).toByte() }
        val file = Item("b".repeat(32), "../../photo.png", bytes.size.toLong(), "image")
        session(keys, files) { phone, peer ->
            peer.barrier()
            check(files.clipboard.isEmpty())
            phone.sendText("ссылка", "<b>ссылка</b>")
            val clip = peer.expectFrame("clip")
            check(clip.getLong("seq") == 1L && clip.getString("html") == "<b>ссылка</b>")
            repeat(2) { peer.send(packet("clip", "seq" to 1, "text" to "tie")) }
            peer.send(packet("pause", "value" to true))
            peer.send(packet("clip", "seq" to 2, "text" to "paused"))
            peer.barrier()
            check(!phone.available() && files.clipboard.toList() == listOf("tie"))
            phone.sendText("must not send", null)
            peer.send(packet("pause", "value" to false))
            peer.barrier()
            check(phone.available())
            peer.send(file.offer(3))
            check(peer.expectFrame("offset").getLong("offset") == 0L)
            peer.chunk(file.id.toByteArray(), bytes, CHUNK_SIZE)
            peer.barrier()
        }
        check(files.partial(file.id).length() == CHUNK_SIZE.toLong())
        session(keys, files) { _, peer ->
            peer.send(file.offer(1))
            check(peer.expectFrame("offset").getLong("offset") == CHUNK_SIZE.toLong())
            peer.send(packet("clip", "seq" to 2, "text" to "newer"))
            peer.chunk(file.id.toByteArray(), bytes.copyOfRange(CHUNK_SIZE, bytes.size), 701)
            peer.end(file.id, bytes)
            check(peer.expectFrame("done").transferId() == file.id)
            check(File(root, "photo.png").readBytes().contentEquals(bytes))
            check(files.clipboard.toList() == listOf("tie", "newer"))
            peer.send(file.offer(3))
            check(peer.expectFrame("done").transferId() == file.id)

            val bad = Item("a".repeat(32), "bad.bin", -1L, "file")
            peer.send(bad.offer(0))
            peer.expectFrame("offset")
            peer.chunk(bad.id.toByteArray(), byteArrayOf(1), 1)
            peer.end(bad.id, byteArrayOf(0))
            check(peer.expectFrame("cancel").transferId() == bad.id)
            check(!files.partial(bad.id).exists() && !File(root, bad.name).exists())

            val empty = Item("e".repeat(32), "empty", 0L, "clipboard")
            peer.send(empty.offer(4))
            peer.expectFrame("offset")
            peer.end(empty.id, ByteArray(0))
            peer.expectFrame("done")
            check(files.clipboard.last() == "empty")
        }

        val out = Item("d".repeat(32), "photo.png", -1L, "file")
        files.pending.add(out)
        session(keys, files) { _, peer ->
            check(peer.expectFrame("offer").transferId() == out.id)
            var start = 123
            peer.send(packet("offset", "id" to out.id, "offset" to start))
            val end = peer.expectFrame("end") { id, chunk, n ->
                check(id == out.id && chunk.copyOf(n).contentEquals(bytes.copyOfRange(start, start + n)))
                start += n
            }
            check(start == bytes.size && end.getLong("size") == start.toLong())
            check(end.getString("sha256") == digest().digest(bytes).hex())
            peer.send(packet("done", "id" to out.id))
            peer.barrier()
            check(files.next() == null && files.transfers.getValue(out.id).done)
        }
        session(keys, files) { phone, peer ->
            val one = Item("5".repeat(32), "remove.bin", bytes.size.toLong(), "file")
            val two = Item("6".repeat(32), "keep.bin", bytes.size.toLong(), "file")
            peer.send(packet("pause", "value" to false, "streams" to 2))
            peer.send(one.offer(0))
            peer.send(two.offer(0))
            check(setOf(peer.expectFrame("offset").transferId(), peer.expectFrame("offset").transferId()) ==
                setOf(one.id, two.id))
            peer.chunk(one.id.toByteArray(), bytes, 500)
            peer.chunk(two.id.toByteArray(), bytes, CHUNK_SIZE)
            peer.barrier()
            phone.cancel(one.id)
            check(peer.expectFrame("cancel").transferId() == one.id)
            peer.chunk(two.id.toByteArray(), bytes.copyOfRange(CHUNK_SIZE, bytes.size), 701)
            peer.end(two.id, bytes)
            check(peer.expectFrame("done").transferId() == two.id)
            check(!files.partial(one.id).exists() && File(root, two.name).readBytes().contentEquals(bytes))
            files.pending.add(one)
            files.pending.add(two)
            phone.offerNext()
            check(setOf(peer.expectFrame("offer").transferId(), peer.expectFrame("offer").transferId()) ==
                setOf(one.id, two.id))
            phone.cancel(one.id)
            check(peer.expectFrame("cancel").transferId() == one.id)
            peer.send(packet("done", "id" to two.id))
            peer.barrier()
            check(files.next() == null)
            println("PASS parallel inbound and outbound cancellation, other transfer continued")
        }
        println("PASS Android Session: TLS, ping, pause, ties, suppression, resume, SHA-256, deduplication, zero and unknown size")
        if ("--large" in args) roundTrip(keys, files)
    } finally {
        root.deleteRecursively()
    }
}
