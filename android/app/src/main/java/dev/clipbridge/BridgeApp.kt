package dev.clipbridge

import android.app.*
import android.content.*
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import androidx.compose.runtime.*
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.IOException

data class Entry(val text: String, val html: String?, val received: Boolean, val time: Long = System.currentTimeMillis())
data class Share(val text: String?, val html: String?, val files: List<Uri>)

class BridgeApp : Application(), LinkCallbacks {
    private val main = Handler(Looper.getMainLooper())
    val link by lazy { Link(this, this) }
    private val prefs by lazy { getSharedPreferences("display", MODE_PRIVATE) }
    val clipboard by lazy { getSystemService(ClipboardManager::class.java) }
    private val locked get() = getSystemService(KeyguardManager::class.java).isDeviceLocked
    var connection by mutableStateOf(LinkState())
        private set
    var message by mutableStateOf<String?>(null)
    var folder by mutableStateOf<Uri?>(null)
        private set
    var rememberClips by mutableStateOf(false)
        private set
    var automatic by mutableStateOf(true)
        private set
    var service: BridgeService? = null
    val history = mutableStateListOf<Entry>()
    val transfers = mutableStateListOf<Transfer>()
    private var lastTimestamp = -1L
    private var lastLocal: Pair<String, String?>? = null
    private var lastUri: Uri? = null
    private var suppressedAt = 0L
    var focus = false
    var imeSelected = false
    private var lastNotice = ""
    private var lastAllowed = false

    override fun onCreate() {
        super.onCreate()
        folder = prefs.getString("folder", null)?.let(Uri::parse)
        rememberClips = prefs.getBoolean("history", false)
        automatic = prefs.getBoolean("automatic", true)
        clipboard.addPrimaryClipChangedListener {
            if ((focus || imeSelected) && automatic && ready && !locked) sendCurrent(false)
        }
    }

    fun historyEnabled(enabled: Boolean) {
        if (!enabled) history.clear()
        prefs.edit().putBoolean("history", enabled).apply()
        rememberClips = enabled
    }

    fun automaticEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("automatic", enabled).apply()
        automatic = enabled
    }

    fun selectFolder(uri: Uri?) {
        try {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            if (uri != null) contentResolver.takePersistableUriPermission(uri, flags)
            folder?.takeIf { it != uri }?.let { runCatching { contentResolver.releasePersistableUriPermission(it, flags) } }
            prefs.edit().putString("folder", uri?.toString()).apply()
            folder = uri
        } catch (_: SecurityException) {
            message = "Нужен доступ к выбранной папке"
        }
    }

    val ready get() = connection.online && !connection.paused && !connection.remotePaused

    override fun state(value: LinkState) {
        main.post {
            if (connection.trusted && !value.trusted) {
                history.clear()
                transfers.clear()
            }
            connection = value
            if (value.status != lastNotice || value.paused != lastAllowed) {
                lastNotice = value.status
                lastAllowed = value.paused
                service?.refresh()
            }
        }
    }

    override fun transfer(value: Transfer) {
        main.post {
            transfers.removeAll { it.id == value.id }
            transfers.add(0, value)
            if (transfers.size > 60) transfers.lastOrNull { it.done || it.error != null }?.let { transfers.remove(it) }
        }
    }

    override fun error(message: String) {
        main.post { this.message = message }
    }

    private fun remember(entry: Entry) {
        if (!rememberClips || entry.text.length > 48_000 || (entry.html?.length ?: 0) > 96_000) return
        history.removeAll { it.text == entry.text }
        history.add(0, entry)
        if (history.size > 30) history.removeAt(30)
    }

    override fun text(plain: String, html: String?) {
        main.post {
            if (!ready) return@post
            val item = Entry(plain, html, true)
            copy(item)
            remember(item)
        }
    }

    fun copy(entry: Entry) {
        val clip = if (entry.html.isNullOrBlank()) ClipData.newPlainText("ClipBridge", entry.text)
            else ClipData.newHtmlText("ClipBridge", entry.text, entry.html)
        put(clip)
    }

    override fun clipboardFile(uri: Uri, mime: String) {
        main.post {
            if (ready) put(ClipData("ClipBridge", arrayOf(mime), ClipData.Item(uri)))
        }
    }

    private fun put(data: ClipData) {
        data.description.extras = PersistableBundle().apply { putBoolean(REMOTE, true) }
        try {
            clipboard.setPrimaryClip(data)
        } catch (_: RuntimeException) {
            message = "Android не разрешил запись в буфер. Проверьте размер данных и доступ."
        }
    }

    fun sendCurrent(explicit: Boolean): String {
        if (locked) return "Разблокируйте телефон"
        if (!ready) return if (connection.paused || connection.remotePaused) "Синхронизация на паузе" else "Нет связи с компьютером"
        return runCatching {
            val desc = clipboard.primaryClipDescription ?: return "Буфер обмена пуст"
            if (desc.extras?.getBoolean(REMOTE, false) == true) return "Эта запись уже доступна на компьютере"
            if (sensitive(desc)) return "Конфиденциальный буфер не отправлен"
            if (!explicit && Build.VERSION.SDK_INT >= 28 && desc.timestamp > 0 && desc.timestamp == lastTimestamp)
                return "Уже отправлено"
            val clip = clipboard.primaryClip ?: return "Буфер обмена недоступен"
            if (sensitive(clip.description)) return "Конфиденциальный буфер не отправлен"
            if (Build.VERSION.SDK_INT >= 28) lastTimestamp = clip.description.timestamp
            val item = clip.getItemAt(0)
            val uri = item.uri
            val local = item.text?.toString().orEmpty() to item.htmlText
            if (!explicit && SystemClock.elapsedRealtime() - suppressedAt < 1_000 &&
                local == lastLocal && lastUri == uri) return "Уже отправлено"
            val files = List(clip.itemCount) { clip.getItemAt(it).uri }.filterNotNull()
            if (files.isNotEmpty()) {
                if (files.any { !granted(it) }) return "Нет доступа к файлу. Выберите его через «Файлы»."
                files.distinct().forEach { link.sendFile(it, true) }
            } else if (local.first.isNotEmpty()) {
                sendText(local.first, local.second)
            } else return "Этот формат не поддерживается"
            lastUri = uri
            lastLocal = local
            suppressedAt = SystemClock.elapsedRealtime()
            main.postDelayed({
                if (SystemClock.elapsedRealtime() - suppressedAt >= 1_000) {
                    lastLocal = null
                    lastUri = null
                }
            }, 1_100)
            "Передано в очередь отправки"
        }.getOrDefault("Не удалось прочитать буфер")
    }

    fun sendText(plain: String, html: String?) {
        if (!ready) return
        link.sendText(plain, html)
        remember(Entry(plain, html, false))
    }

    fun granted(uri: Uri): Boolean {
        if (uri.scheme != "content" || uri.authority == "$packageName.files") return false
        return checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    override fun commit(temp: File, name: String, mime: String, clipboard: Boolean): Uri {
        val tree = folder
        val safe = name.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[\\p{Cntrl}]"), "_").trim(' ', '.').ifBlank { "ClipBridge" }
        val type = mime.takeIf { it.matches(Regex("[a-zA-Z0-9.+_-]+/[a-zA-Z0-9.+_-]+")) }
            ?: "application/octet-stream"
        val result = when {
            tree != null -> {
                val directory = DocumentFile.fromTreeUri(this, tree) ?: throw IOException()
                val file = directory.createFile(type, safe) ?: throw IOException()
                try {
                    copyTo(temp, file.uri)
                    file.uri
                } catch (e: Exception) {
                    runCatching { file.delete() }
                    throw e
                }
            }
            Build.VERSION.SDK_INT >= 29 -> {
                val pending = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, safe)
                    put(MediaStore.MediaColumns.MIME_TYPE, type)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/ClipBridge")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, pending)
                    ?: throw IOException()
                try {
                    copyTo(temp, uri)
                    val publish = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                    if (contentResolver.update(uri, publish, null, null) != 1) throw IOException()
                    uri
                } catch (e: Exception) {
                    runCatching { contentResolver.delete(uri, null, null) }
                    throw e
                }
            }
            else -> {
                val downloads = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: throw IOException()
                val dir = File(downloads, "ClipBridge").apply { mkdirs() }
                val first = File(dir, safe)
                var file = first
                var number = 1
                while (!file.createNewFile()) file = File(dir, "${number++}-$safe")
                try {
                    temp.inputStream().use { input -> file.outputStream().use { input.copyTo(it, 262144) } }
                    FileProvider.getUriForFile(this, "$packageName.files", file)
                } catch (e: Exception) {
                    file.delete()
                    throw e
                }
            }
        }
        main.post { service?.received(result, type, clipboard) }
        return result
    }

    private fun copyTo(temp: File, uri: Uri) {
        val output = contentResolver.openOutputStream(uri, "w") ?: throw IOException()
        output.use { temp.inputStream().use { input -> input.copyTo(it, 262144) } }
    }

    companion object {
        const val REMOTE = "dev.clipbridge.RECEIVED"
        fun sensitive(desc: ClipDescription?): Boolean {
            val extras = desc?.extras ?: return false
            return extras.getBoolean("android.content.extra.IS_SENSITIVE", false) ||
                extras.getBoolean(REMOTE, false)
        }
    }
}
