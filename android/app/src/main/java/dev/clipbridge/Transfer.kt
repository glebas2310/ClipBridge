package dev.clipbridge

import org.json.JSONObject
import java.io.File
import java.io.InputStream

data class Transfer(
    val id: String,
    val name: String,
    val sending: Boolean,
    val bytes: Long,
    val size: Long,
    val speed: Long,
    val done: Boolean = false,
    val error: String? = null
)

interface SessionEvents {
    fun transfer(value: Transfer)
    fun error(message: String)
    fun text(plain: String, html: String?)
}

internal interface SessionFiles {
    fun next(exclude: Set<String> = emptySet()): Item?
    fun find(id: String): Item?
    fun remove(item: Item)
    fun hasReceipt(id: String): Boolean
    fun markReceived(id: String)
    fun partial(id: String): File
    fun open(item: Item): InputStream

    /** Publish to disk now, return a deferred clipboard action. */
    fun publish(temp: File, item: Item): () -> Unit
}

internal fun safeName(name: String) = name.substringAfterLast('/').substringAfterLast('\\')
    .replace(Regex("[\\p{Cc}\\p{Cf}:*?\"<>|]"), "_")
    .trim(' ', '.').ifBlank { "file" }

internal data class Item(
    val id: String,
    val name: String,
    val size: Long,
    val kind: String,
    val uri: String? = null
) {
    fun offer(seq: Long): JSONObject = packet("offer", "id" to id, "name" to name,
        "size" to size, "kind" to kind, "seq" to seq)

    companion object {
        fun read(data: JSONObject, persisted: Boolean = false) = Item(
            data.transferId(),
            safeName(data.getString("name").also { require(it.length <= 1024) }),
            data.getLong("size").also { require(it >= -1L) },
            data.getString("kind").also { require(it in setOf("file", "clipboard", "image")) },
            if (persisted) data.getString("uri") else null
        )
    }
}

internal class Progress(private val item: Item, private val sending: Boolean, private val app: SessionEvents) {
    private var lastTime = 0L
    private var lastBytes = 0L
    @Volatile var bytes = 0L
        private set

    fun update(count: Long, done: Boolean = false, error: String? = null, force: Boolean = false) {
        bytes = count
        val now = System.nanoTime() / 1_000_000L
        val elapsed = now - lastTime
        if (elapsed < 250 && error == null && !done && !force) return
        val speed = if (lastTime == 0L || done || elapsed <= 0 || error != null || force) 0L
            else (count - lastBytes).coerceAtLeast(0) * 1000 / elapsed
        lastTime = now
        lastBytes = count
        app.transfer(Transfer(item.id, item.name, sending, count, if (done) count else item.size,
            speed, done, error))
    }
}
