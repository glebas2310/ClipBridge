package dev.clipbridge

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import org.json.JSONArray
import java.io.File
import java.io.InputStream
import java.util.UUID

internal fun Item.Companion.query(context: Context, uri: Uri, clipboard: Boolean): Item {
    require(uri.scheme == "content")
    val resolver = context.contentResolver
    val mime = resolver.getType(uri)
    val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
    var name = "file"
    var size = -1L
    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
        null, null, null)?.use {
        if (it.moveToFirst()) {
            val n = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val s = it.getColumnIndex(OpenableColumns.SIZE)
            if (n >= 0 && !it.isNull(n)) name = safeName(it.getString(n))
            if (s >= 0 && !it.isNull(s)) size = it.getLong(s).coerceAtLeast(-1L)
        }
    }
    if ('.' !in name && extension != null) name += ".$extension"
    require(name.length <= 1024)
    val kind = when {
        !clipboard -> "file"
        mime?.startsWith("image/") == true -> "image"
        else -> "clipboard"
    }
    return Item(UUID.randomUUID().toString().replace("-", ""), name, size, kind, uri.toString())
}

/** A new namespace is allocated on each first pairing. No cross-peer resume, even
 * when a revoked peer reconnects with the same certificate and the same file IDs. */
internal class TransferStore(private val context: Context, namespace: String,
    private val callbacks: LinkCallbacks) : SessionFiles {
    private val directory = File(context.noBackupFilesDir, "parts-$namespace")
    private val prefs = context.getSharedPreferences("files-$namespace", Context.MODE_PRIVATE)
    private val queue = ArrayDeque<Item>()
    private val receipts = linkedSetOf<String>()
    private var forgotten = false

    init {
        val saved = JSONArray(prefs.getString("queue", "[]") ?: "[]")
        repeat(saved.length()) { queue.addLast(Item.read(saved.getJSONObject(it), true)) }
        receipts.addAll(prefs.getString("receipts", "")!!.split(',').filter { HEX_128.matches(it) })
    }

    private fun saveQueue() {
        val array = JSONArray()
        queue.forEach { array.put(it.offer(0).put("uri", it.uri.toString())) }
        prefs.edit().putString("queue", array.toString()).apply()
    }

    @Synchronized fun add(item: Item) {
        if (forgotten) return
        queue.addLast(item)
        saveQueue()
    }

    @Synchronized override fun next(exclude: Set<String>) = queue.firstOrNull { it.id !in exclude }
    @Synchronized override fun find(id: String) = queue.firstOrNull { it.id == id }

    @Synchronized override fun remove(item: Item) {
        if (queue.remove(item)) saveQueue()
    }

    @Synchronized override fun hasReceipt(id: String) = receipts.contains(id)

    @Synchronized override fun markReceived(id: String) {
        if (forgotten) return
        receipts.add(id)
        while (receipts.size > 256) receipts.remove(receipts.first())
        check(prefs.edit().putString("receipts", receipts.joinToString(",")).commit())
    }

    override fun partial(id: String): File {
        require(HEX_128.matches(id))
        directory.mkdirs()
        return File(directory, "$id.part")
    }

    /** Runs on the file lane before handling this peer's first offer. */
    fun cleanup() {
        val cutoff = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000
        directory.listFiles()?.forEach {
            if (it.extension == "part" && HEX_128.matches(it.nameWithoutExtension) &&
                it.lastModified() in 1L until cutoff) it.delete()
        }
    }

    override fun open(item: Item): InputStream =
        checkNotNull(context.contentResolver.openInputStream(Uri.parse(checkNotNull(item.uri))))

    override fun publish(temp: File, item: Item): () -> Unit {
        val mime = MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(item.name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"
        val uri = callbacks.commit(temp, item.name, mime, item.kind != "file")
        return { callbacks.clipboardFile(uri, mime) }
    }

    @Synchronized fun forget() {
        forgotten = true
        queue.clear()
        receipts.clear()
        prefs.edit().clear().commit()
        directory.listFiles()?.forEach { it.delete() }
        directory.delete()
    }
}
