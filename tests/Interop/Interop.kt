package dev.clipbridge

import org.json.JSONObject
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.UUID
import java.net.Socket
import kotlin.random.Random

private fun Wire.next(type: String, other: String? = null): JSONObject {
    while (true) {
        val frame = receive { _, _, _ -> error("Unexpected file frame") }!!
        when (val actual = frame.getString("t")) {
            type, other -> return frame
            "ping" -> send(packet("pong", "id" to frame.getLong("id")))
            else -> error("Expected $type, got $actual")
        }
    }
}

fun main(args: Array<String>) {
    val proc = ProcessBuilder(args[0], args[1]).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    val reader = proc.inputStream.bufferedReader()
    val writer = proc.outputStream.bufferedWriter()
    var port = 0
    fun command(cmd: String, want: String = "ok") {
        writer.write(cmd + "\n")
        writer.flush()
        val got = reader.readLine()
        if (cmd == "restart" || cmd == "serial") {
            port = got.toInt()
            return
        }
        check(got == want) { "$cmd returned $got, expected $want" }
    }
    val key = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    var pin: String? = null
    fun open(expected: String? = pin, serial: Boolean = false): Wire {
        val socket = Socket("127.0.0.1", port)
        socket.tcpNoDelay = true
        val raw = if (serial) serialSocket(socket.getInputStream(), socket.getOutputStream(), socket::close)
            else socket
        return secureChannel(raw, "127.0.0.1", expected).also { it.socket.soTimeout = 20000 }
    }
    fun login(pair: Boolean = false, pending: Boolean = false): Wire {
        val c = open()
        c.authenticate(pair, key, "Interop") { _, code -> reader.readLine() == code }
        pin = c.pin
        c.send(packet("pause", "value" to false))
        check(!c.next("pause").getBoolean("value"))
        if (pending) return c
        c.send(packet("ping", "id" to 1))
        check(c.next("pong").getLong("id") == 1L)
        return c
    }
    try {
        port = reader.readLine().toInt()
        check(runCatching { open("0".repeat(64)).close() }.isFailure)
        check(runCatching { open("0".repeat(64), serial = true).close() }.isFailure)
        open().use { check(runCatching { it.authenticate(false, key, "Unknown") { _, _ -> false } }.exceptionOrNull() is LinkFailure) }
        var rejectedCode = false
        open().use { check(runCatching { it.authenticate(true, key, "Rejected") { _, code ->
            rejectedCode = reader.readLine() == code
            rejectedCode
        }}.isFailure && rejectedCode) }
        command("stats", "0 0 0 0")
        println("PASS wrong TLS pin, unknown client and explicit refusal")
        var c = login(true)
        val order = ClipOrder()
        command("tie")
        c.send(packet("clip", "seq" to order.local(), "text" to "Android"))
        val winner = c.next("clip")
        check(order.receive(winner.getLong("seq")) && winner.getString("text") == "Windows")
        c.send(packet("clip", "seq" to 1, "text" to "duplicate"))
        command("pause")
        check(c.next("pause").getBoolean("value"))
        c.send(packet("clip", "seq" to 2, "text" to "ignored"))
        c.send(packet("ping", "id" to 2))
        c.next("pong")
        command("stats", "0 0 0 1")
        command("resume")
        check(!c.next("pause").getBoolean("value"))
        val times = (1..60).map { i ->
            val sample = "Привет 👋 https://example.org/$i\nabc"
            val start = System.nanoTime()
            c.send(packet("clip", "seq" to order.local(), "text" to sample, "html" to "<b>Я</b>"))
            val clip = c.next("clip")
            check(clip.getString("text") == sample && clip.getString("html") == "<b>Я</b>" && order.receive(clip.getLong("seq")))
            (System.nanoTime() - start) / 1e6
        }.sorted()
        println("PASS SAS, tie, duplicate, pause and 60 TLS text/HTML round trips. ms median=${times[29]} p95=${times[56]} max=${times.last()}")
        c.close()
        command("disconnected")
        command("restart")
        c = login()
        val corrupt = "a".repeat(32)
        c.send(packet("offer", "name" to "bad", "kind" to "file", "size" to 1, "seq" to 0, "id" to corrupt))
        c.next("offset")
        c.chunk(corrupt.toByteArray(), byteArrayOf(42), 1)
        c.send(packet("end", "size" to 1, "id" to corrupt, "sha256" to "0".repeat(64)))
        check(c.next("cancel").getString("id") == corrupt)
        println("PASS trust after server restart, corrupt SHA-256 rejected")
        val id = UUID.randomUUID().toString().replace("-", "")
        val size = if (args[2].toBoolean()) 1073741824L + 321 else 8388608L + 321
        val offer = packet("offer", "name" to "../file.bin", "kind" to "file", "size" to size, "seq" to 0, "id" to id)
        val data = Random(42).nextBytes(CHUNK_SIZE)
        val hash = digest()
        val begin = System.nanoTime()
        fun upload(from: Long, to: Long) {
            var position = from
            while (position < to) {
                val n = minOf(to - position, data.size.toLong()).toInt()
                c.chunk(id.toByteArray(), data, n)
                hash.update(data, 0, n)
                position += n
            }
        }
        c.send(offer)
        check(c.next("offset").getLong("offset") == 0L)
        val boundary = 2097152L
        upload(0, boundary)
        c.send(packet("ping", "id" to 9))
        c.next("pong")
        c.close()
        command("disconnected")
        c = login()
        c.send(offer)
        check(c.next("offset").getLong("offset") == boundary)
        upload(boundary, size)
        val sha = hash.digest().hex()
        c.send(packet("end", "id" to id, "size" to size, "sha256" to sha))
        val one = c.next("offer", "done")
        val two = c.next("offer", "done")
        val back = if (one.getString("t") == "offer") one else two
        check(back.getLong("size") == size && !back.getString("name").contains('/'))
        val returnId = back.transferId()
        val reverseHash = digest()
        var bytes = 0L
        var interrupted = false
        c.send(packet("offset", "id" to returnId, "offset" to 0))
        while (true) {
            val m = c.receive { received, buffer, length ->
                check(received == returnId)
                reverseHash.update(buffer, 0, length)
                bytes += length
            }
            if (!interrupted && bytes >= boundary) {
                interrupted = true
                c.close()
                command("disconnected")
                command("restart")
                c = login(pending = true)
                check(c.next("offer").transferId() == returnId)
                c.send(packet("offset", "id" to returnId, "offset" to bytes))
                continue
            }
            if (m == null) continue
            if (m.getString("t") == "ping") { c.send(packet("pong", "id" to m.getLong("id"))); continue }
            check(m.getString("t") == "end" && bytes == size && m.getString("sha256") == sha && reverseHash.digest().hex() == sha)
            c.send(packet("done", "id" to returnId))
            break
        }
        c.send(offer)
        check(c.next("done").transferId() == id)
        println("PASS $size bytes each way, 2 interrupted streams, SHA-256, duplicate receipt, safe filename. Round trip seconds=${(System.nanoTime()-begin)/1e9}")
        c.close()
        command("disconnected")
        command("stats", "60 1 1 1")
        command("serial")
        val coupled = open(serial = true)
        coupled.authenticate(false, key, "Interop") { _, _ -> false }
        duplex(coupled) { command("batch") }
        println("PASS TLS over Android serial and Windows WinRT adapters (loopback)")
        command("disconnected")
        command("stats", "61 4 4 1")
        command("revoke")
        open().use { check(runCatching { it.authenticate(false, key, "Interop") { _, _ -> false } }.exceptionOrNull() is LinkFailure) }
        command("stats", "61 4 4 0")
        println("PASS revocation")
    } finally {
        runCatching { writer.write("exit\n"); writer.flush() }
        if (!proc.waitFor(8, java.util.concurrent.TimeUnit.SECONDS)) proc.destroyForcibly()
        check(proc.exitValue() == 0)
    }
}
