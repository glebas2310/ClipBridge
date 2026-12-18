package dev.clipbridge

import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.Executor
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * One reader and one fair TLS writer. Uploads and slow content providers run off
 * the reader so that copying a large file never queues its contents ahead of text.
 */
internal class Session(
    private val wire: Wire,
    private val store: SessionFiles,
    private val callbacks: SessionEvents,
    private val control: Executor,
    private val upload: Executor,
    private val storage: Executor,
    private val timer: ScheduledExecutorService,
    private val current: () -> Boolean,
    private val localPause: () -> Boolean,
    private val status: (Boolean, Long?) -> Unit
) : Closeable {
    private val order = ClipOrder()
    @Volatile private var closed = false
    @Volatile private var remotePause = true
    @Volatile private var greeted = false
    @Volatile private var latency: Long? = null
    @Volatile private var pingAt = -1L
    private val outgoing = ConcurrentHashMap<String, Outgoing>()
    private val incoming = ConcurrentHashMap<String, Incoming>()
    private val maxStreams = 2
    @Volatile private var streams = 1

    private fun live() = !closed && current()
    fun available() = live() && greeted && !remotePause && !localPause()

    override fun close() {
        closed = true
        runCatching { wire.close() }
        incoming.values.forEach { it.suspendTransfer() }
    }

    private fun post(action: () -> Unit) {
        control.execute {
            if (!live()) return@execute
            try {
                action()
            } catch (e: LinkFailure) {
                callbacks.error(e.message ?: "Ошибка отправки")
            } catch (_: Exception) {
                close()
            }
        }
    }

    private fun ping() {
        pingAt = System.nanoTime() / 1_000_000L
        wire.send(packet("ping", "id" to pingAt))
    }

    fun run() {
        wire.socket.soTimeout = 45_000
        wire.send(packet("pause", "value" to localPause(), "streams" to maxStreams))
        ping()
        val heartbeat = timer.scheduleAtFixedRate({
            if (wire.stalled()) runCatching { wire.abort() } else post { ping() }
        }, 10, 10, TimeUnit.SECONDS)
        try {
            while (live()) {
                val message = wire.receive { id, bytes, count ->
                    if (available()) incoming[id]?.append(bytes, count)
                } ?: continue
                if (!live()) return
                when (message.getString("t")) {
                    "ping" -> wire.send(packet("pong", "id" to message.getLong("id")))
                    "pong" -> {
                        val id = message.getLong("id")
                        if (pingAt == id) {
                            latency = (System.nanoTime() / 1_000_000L - id).coerceAtLeast(0)
                            if (greeted) status(remotePause, latency)
                        }
                    }
                    "pause" -> {
                        streams = message.optInt("streams", 1).coerceIn(1, maxStreams)
                        remotePause = message.getBoolean("value")
                        greeted = true
                        status(remotePause, latency)
                        if (remotePause && busy()) return
                        offerNext()
                    }
                    "error" -> throw LinkFailure("Компьютер завершил сеанс")
                    else -> if (available()) onData(message)
                }
            }
        } finally {
            heartbeat.cancel(false)
        }
    }

    private fun busy() = outgoing.isNotEmpty() || incoming.isNotEmpty()

    fun pause(value: Boolean) = post {
        wire.send(packet("pause", "value" to value, "streams" to maxStreams))
        if (value && busy()) close() else offerNext()
    }

    fun sendText(plain: String, html: String?) {
        if (!available()) return
        val seq = order.local()
        post {
            if (available()) wire.send(packet("clip", "seq" to seq, "text" to plain, "html" to html))
        }
    }

    private val reserved = ConcurrentHashMap<String, Long>()

    fun reserveClipboard(): Long = order.local()
    fun rememberSequence(id: String, seq: Long) { reserved[id] = seq }

    fun cancel(id: String) = post {
        val sending = outgoing[id]
        val receiving = incoming[id]
        when {
            sending != null -> {
                sending.finish("Отменено")
                wire.send(packet("cancel", "id" to id, "message" to "cancelled"))
            }
            receiving != null -> receiving.cancelByUser()
            else -> {
                val queued = store.find(id) ?: return@post
                reserved.remove(id)
                store.remove(queued)
                callbacks.transfer(Transfer(id, queued.name, true, 0, queued.size, 0, error = "Отменено"))
            }
        }
    }

    fun offerNext() = post {
        while (available() && outgoing.size < streams) {
            val item = store.next(outgoing.keys) ?: return@post
            val seq = if (item.kind == "file") 0L else reserved.remove(item.id) ?: order.local()
            outgoing[item.id] = Outgoing(item)
            wire.send(item.offer(seq))
        }
    }

    private fun onData(message: JSONObject) {
        val type = message.getString("t")
        if (type == "clip") {
            val seq = message.getLong("seq")
            synchronized(order) {
                if (order.receive(seq)) callbacks.text(message.getString("text"),
                    if (message.isNull("html")) null else message.getString("html"))
            }
            return
        }
        val id = message.transferId()
        when (type) {
            "offer" -> {
                check(!outgoing.containsKey(id) && !incoming.containsKey(id))
                if (incoming.size >= maxStreams) {
                    wire.send(packet("cancel", "id" to id, "message" to "busy"))
                    return
                }
                val item = Item.read(message)
                val seq = message.getLong("seq")
                if (item.kind != "file") order.receive(seq)
                val next = Incoming(item, seq)
                incoming[id] = next
                // The previous session may still be finishing its final SAF copy.
                storage.execute { next.prepare() }
            }
            "offset" -> outgoing[id]?.start(message.getLong("offset"))
            "end" -> incoming[id]?.finish(
                message.getLong("size"), message.getString("sha256"))
            "done" -> outgoing[id]?.finish(null)
            "cancel" -> {
                outgoing[id]?.finish("ПК отклонил файл")
                incoming[id]?.cancel("Передачу отменил ПК", notify = false)
            }
            else -> throw IOException("Unsupported message")
        }
    }

    private inner class Outgoing(val item: Item) {
        private val progress = Progress(item, true, callbacks)
        private var started = false

        private fun active() = available() && outgoing[item.id] === this

        fun start(offset: Long) {
            check(!started)
            started = true
            upload.execute {
                try {
                    require(offset >= 0 && (item.size == -1L || offset <= item.size))
                    if (!active()) return@execute
                    progress.update(offset, force = true)
                    val id = item.id.toByteArray(Charsets.US_ASCII)
                    val hash = digest()
                    val bytes = ByteArray(CHUNK_SIZE)
                    var count = offset
                    store.open(item).use { source ->
                        hashPrefix(source, offset, hash, ::active)
                        while (active()) {
                            val n = source.read(bytes)
                            if (n == -1) break
                            check(n > 0)
                            count += n
                            require(item.size == -1L || count <= item.size)
                            hash.update(bytes, 0, n)
                            if (!active()) return@execute
                            try {
                                wire.chunk(id, bytes, n)
                            } catch (_: IOException) {
                                close() // Keep this item queued for a fresh offset on reconnect.
                                return@execute
                            }
                            progress.update(count)
                        }
                    }
                    if (!active()) return@execute
                    require(item.size == -1L || count == item.size)
                    post {
                        if (active()) wire.send(packet("end", "id" to item.id,
                            "size" to count, "sha256" to hash.digest().hex()))
                    }
                } catch (_: Exception) {
                    if (active()) {
                        post { wire.send(packet("cancel", "id" to item.id, "message" to "read")) }
                        finish("Файл изменился или доступ к нему утрачен")
                    }
                }
            }
        }

        @Synchronized fun finish(error: String?) {
            if (outgoing[item.id] !== this || !live()) return
            store.remove(item)
            outgoing.remove(item.id, this)
            val actual = if (error == null && item.size >= 0) item.size else progress.bytes
            progress.update(actual, error == null, error)
            offerNext()
        }
    }

    private inner class Incoming(val item: Item, private val seq: Long) {
        private val progress = Progress(item, false, callbacks)
        private val hash = digest()
        private var part: File? = null
        private var output: FileOutputStream? = null
        private var ended = false
        private fun active() = available() && incoming[item.id] === this

        fun prepare() {
            if (!active()) return
            if (store.hasReceipt(item.id)) {
                acknowledge()
                return
            }
            try {
                val file = store.partial(item.id)
                part = file
                val offset = file.length()
                require(item.size == -1L || offset <= item.size)
                progress.update(offset, force = true)
                if (offset > 0) file.inputStream().use { hashPrefix(it, offset, hash, ::active) }
                synchronized(this) {
                    if (!active()) return
                    output = FileOutputStream(file, true)
                }
                post {
                    if (active()) wire.send(packet("offset", "id" to item.id, "offset" to offset))
                }
            } catch (_: Exception) {
                if (active()) cancel("Не удалось подготовить файл")
            }
        }

        @Synchronized fun append(bytes: ByteArray, count: Int) {
            if (!active() || ended) return
            try {
                val total = progress.bytes + count
                require(total >= 0 && (item.size < 0 || total <= item.size))
                checkNotNull(output).write(bytes, 0, count)
                hash.update(bytes, 0, count)
                progress.update(total)
            } catch (_: Exception) {
                cancel("Ошибка записи файла. Проверьте свободное место.")
            }
        }

        @Synchronized fun finish(size: Long, sha256: String) {
            if (ended || !active()) return
            ended = true
            try {
                checkNotNull(output).close()
                output = null
                check(progress.bytes == size && (item.size < 0 || item.size == size))
                check(hash.digest().hex() == sha256)
            } catch (_: Exception) {
                cancel("Размер или SHA-256 файла не совпадает")
                return
            }
            storage.execute {
                if (!active()) return@execute
                try {
                    val file = checkNotNull(part)
                    val applyClipboard = store.publish(file, item)
                    store.markReceived(item.id)
                    file.delete()
                    progress.update(size, done = true)
                    synchronized(order) {
                        if (active() && item.kind != "file" && order.current(seq)) {
                            runCatching { applyClipboard() }
                                .onFailure { callbacks.error("Файл сохранён, но не добавлен в буфер") }
                        }
                    }
                    acknowledge()
                } catch (_: Exception) {
                    if (active()) cancel("Не удалось сохранить файл в выбранной папке")
                }
            }
        }

        private fun acknowledge() = post {
            if (active()) {
                incoming.remove(item.id, this)
                wire.send(packet("done", "id" to item.id))
            }
        }

        @Synchronized fun suspendTransfer() {
            runCatching { output?.close() }
            output = null
        }

        @Synchronized fun cancelByUser() {
            if (ended) callbacks.error("Файл уже сохраняется")
            else cancel("Отменено")
        }

        @Synchronized fun cancel(reason: String, notify: Boolean = true) {
            if (!incoming.remove(item.id, this)) return
            suspendTransfer()
            part?.delete()
            progress.update(progress.bytes, error = reason)
            if (notify) post { wire.send(packet("cancel", "id" to item.id, "message" to "write")) }
        }
    }
}
