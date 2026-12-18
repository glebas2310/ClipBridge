package dev.clipbridge

import org.json.JSONObject
import java.io.*
import java.nio.ByteBuffer
import java.security.*
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Locale
import java.util.concurrent.locks.ReentrantLock
import javax.net.ssl.*
import kotlin.concurrent.withLock

internal const val PORT = 45731
internal const val CHUNK_SIZE = 131072
private const val MAX_FRAME = 4 * 1024 * 1024
internal val HEX_256 = Regex("[a-f0-9]{64}")
internal val HEX_128 = Regex("[a-f0-9]{32}")
private const val HEX = "0123456789abcdef"

internal class LinkFailure(message: String) : IOException(message)
internal fun digest() = MessageDigest.getInstance("SHA-256")
internal fun ByteArray.hex(): String = buildString(size * 2) {
    for (b in this@hex) {
        append(HEX[b.toInt() ushr 4 and 15])
        append(HEX[b.toInt() and 15])
    }
}

internal fun packet(type: String, vararg fields: Pair<String, Any?>) = JSONObject().apply {
    put("t", type)
    for ((key, value) in fields) if (value != null) put(key, value)
}

internal fun JSONObject.transferId(): String = getString("id").also { require(HEX_128.matches(it)) }

/** A fresh TLS context per attempt prevents session resumption from bypassing pin checks. */
internal class CertificatePin(private val expected: String?) : X509TrustManager {
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) {
        throw CertificateException("Not a server")
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
        val leaf = chain.firstOrNull() ?: throw CertificateException()
        leaf.checkValidity()
        if (expected != null && digest().digest(leaf.encoded).hex() != expected)
            throw CertificateException("Certificate pin mismatch")
        // No prior pin is permitted only on a manually initiated connection.
        // The unauthenticated session then carries ONLY the SAS handshake until confirmation.
    }

    fun context() = SSLContext.getInstance("TLS").apply {
        init(null, arrayOf<TrustManager>(this@CertificatePin), null)
    }
}

/** Wire format, authenticated pairing and short code. No Android UI dependencies. */
internal class Wire(
    val socket: SSLSocket,
    private val disconnect: () -> Unit = { socket.close() }
) : Closeable {
    private val output = DataOutputStream(BufferedOutputStream(socket.outputStream, 32 * 1024))
    private val input = DataInputStream(BufferedInputStream(socket.inputStream, 32 * 1024))
    private val writer = ReentrantLock(true) // let control messages in between file chunks
    val pin: String by lazy { digest().digest(socket.session.peerCertificates.first().encoded).hex() }

    override fun close() = socket.close()

    // SO_TIMEOUT only bounds reads. The watchdog can interrupt a blocked TLS write
    // by closing the underlying TCP socket without waiting on the TLS writer lock.
    @Volatile private var writingSince = 0L
    fun stalled(): Boolean {
        val started = writingSince
        return started != 0L && System.nanoTime() - started >= 35_000_000_000L
    }
    fun abort() = disconnect()

    private inline fun writeFrame(action: () -> Unit) = writer.withLock {
        writingSince = System.nanoTime()
        try { action() } finally { writingSince = 0L }
    }

    fun send(packet: JSONObject) {
        val bytes = packet.toString().toByteArray()
        if (bytes.size >= MAX_FRAME) throw LinkFailure("Сообщение слишком большое. Отправьте как файл.")
        writeFrame {
            output.writeInt(bytes.size + 1)
            output.writeByte(1)
            output.write(bytes)
            output.flush()
        }
    }

    fun chunk(id: ByteArray, bytes: ByteArray, size: Int) = writeFrame {
        require(id.size == 32 && size in 1..CHUNK_SIZE)
        output.writeInt(33 + size)
        output.writeByte(2)
        output.write(id)
        output.write(bytes, 0, size)
        output.flush()
    }

    private val idBuffer = ByteArray(32)
    private val chunkBuffer by lazy { ByteArray(CHUNK_SIZE) }

    fun receive(binary: ((String, ByteArray, Int) -> Unit)? = null): JSONObject? {
        val length = input.readInt()
        require(length in 2..MAX_FRAME)
        return when (input.readUnsignedByte()) {
            1 -> {
                require(binary != null || length <= 16384)
                val bytes = ByteArray(length - 1)
                input.readFully(bytes)
                JSONObject(String(bytes, Charsets.UTF_8))
            }
            2 -> {
                require(binary != null && length in 34..(33 + CHUNK_SIZE))
                input.readFully(idBuffer)
                input.readFully(chunkBuffer, 0, length - 33)
                binary(String(idBuffer, Charsets.US_ASCII), chunkBuffer, length - 33)
                null
            }
            else -> throw IOException("Unknown frame")
        }
    }

    private fun expect(type: String): JSONObject {
        val value = checkNotNull(receive())
        if (value.getString("t") == "error") throw LinkFailure("Компьютер отклонил подключение")
        require(value.getString("t") == type)
        return value
    }

    fun authenticate(pair: Boolean, keys: KeyPair, name: String, compare: (String, String) -> Boolean): String {
        val challenge = expect("challenge")
        require(challenge.getInt("v") == 1)
        val nonce = challenge.getString("nonce").also { require(HEX_256.matches(it)) }
        val peer = challenge.getString("name").replace(Regex("[\\p{Cc}\\p{Cf}]"), "").take(80)
        val salt = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val commit = digest().digest(salt).hex()
        val key = Base64.getEncoder().encodeToString(keys.public.encoded)
        val sig = Signature.getInstance("SHA256withECDSA").run {
            initSign(keys.private)
            update("CB1|$pin|$nonce|$commit|$key".toByteArray())
            Base64.getEncoder().encodeToString(sign())
        }
        send(packet("hello", "v" to 1, "name" to name.take(80), "key" to key,
            "commit" to commit, "sig" to sig, "pair" to pair))
        val response = expect("identity")
        val serverSalt = response.getString("salt").also { require(HEX_256.matches(it)) }
        if (!pair && !response.getBoolean("known")) throw LinkFailure("Повторите сопряжение с ПК")
        send(packet("reveal", "salt" to salt.hex()))
        if (pair) {
            val code = code("CB1|$pin|$nonce|$key|$serverSalt|${salt.hex()}")
            if (!compare(peer, code)) throw LinkFailure("Сопряжение отменено")
        }
        send(packet("accept"))
        expect("ready")
        return peer
    }

    companion object {
        fun code(transcript: String): String {
            val hash = digest().digest(transcript.toByteArray())
            val unsigned = ByteBuffer.wrap(hash).int.toLong() and 0xffffffffL
            return String.format(Locale.ROOT, "%06d", unsigned % 1_000_000L)
        }
    }
}

/** Resume hashes the skipped prefix too, including on non-seekable content providers. */
internal fun hashPrefix(stream: InputStream, offset: Long, hash: MessageDigest, active: () -> Boolean) {
    val bytes = ByteArray(CHUNK_SIZE)
    var left = offset
    while (left > 0) {
        check(active())
        val count = stream.read(bytes, 0, minOf(left, bytes.size.toLong()).toInt())
        check(count > 0)
        hash.update(bytes, 0, count)
        left -= count
    }
}

/** Windows wins equal sequence numbers. Never apply a finished file over a newer clip. */
internal class ClipOrder {
    private var counter = 0L
    private var remote = false

    @Synchronized fun local(): Long {
        remote = false
        return ++counter
    }

    @Synchronized fun receive(sequence: Long): Boolean {
        require(sequence in 1 until Long.MAX_VALUE)
        if (sequence < counter || (sequence == counter && remote)) return false
        remote = true
        counter = sequence
        return true
    }

    @Synchronized fun current(sequence: Long): Boolean = remote && sequence == counter
}
