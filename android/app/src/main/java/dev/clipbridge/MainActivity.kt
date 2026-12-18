package dev.clipbridge

import android.Manifest
import android.content.*
import android.net.Uri
import android.os.*
import android.text.Html
import android.text.Spanned
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.runtime.*
import androidx.core.content.ContextCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

class MainActivity : ComponentActivity() {
    private val app get() = application as BridgeApp
    private var share by mutableStateOf<Share?>(null)
    private val notifications = registerForActivityResult(RequestPermission()) {}
    private val selectFolder = registerForActivityResult(OpenDocumentTree()) { uri ->
        if (uri != null) app.selectFolder(uri)
    }

    private val files = registerForActivityResult(OpenMultipleDocuments()) { selected ->
        selected.distinct().forEach { uri ->
            if (uri.scheme != "content" || uri.authority == "$packageName.files") return@forEach
            runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            app.link.sendFile(uri, false)
        }
    }

    private val qr = registerForActivityResult(ScanContract()) { result ->
        val source = result.contents ?: return@registerForActivityResult
        val target = pairingTarget(source)
        if (target == null) {
            app.message = "Покажите QR-код из раздела «Устройства» на компьютере"
        } else {
            app.link.connect(target.first, target.second)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        receive(intent)
        if (savedInstanceState == null && Build.VERSION.SDK_INT >= 33 &&
            !getPreferences(MODE_PRIVATE).getBoolean("asked", false)) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("asked", true).apply()
            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent {
            Phone(
                app,
                scan = {
                    qr.launch(ScanOptions()
                        .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                        .setBeepEnabled(false)
                        .setOrientationLocked(false)
                        .setPrompt("Наведите камеру на QR-код в ClipBridge"))
                },
                chooseFolder = { selectFolder.launch(app.folder) },
                pick = { files.launch(arrayOf("*/*")) },
                share = share,
                send = {
                    share?.let { incoming ->
                        incoming.files.forEach { app.link.sendFile(it, false) }
                        incoming.text?.takeIf(String::isNotEmpty)?.let { app.sendText(it, incoming.html) }
                    }
                    clearShare()
                },
                cancel = ::clearShare,
                exit = {
                    stopService(Intent(this, BridgeService::class.java))
                    finish()
                }
            )
        }
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.startForegroundService(this, Intent(this, BridgeService::class.java))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        receive(intent)
    }

    private fun clearShare() {
        share = null
        setIntent(Intent())
    }

    private fun receive(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return
        share = null
        try {
            share = incomingShare(intent, app::granted)
            if (share == null) app.message = "Данные недоступны или помечены как конфиденциальные."
        } catch (_: RuntimeException) {
            app.message = "Содержимое не поддерживается"
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        app.focus = hasFocus
    }

    override fun onStop() {
        app.focus = false
        super.onStop()
    }
}

@Suppress("DEPRECATION")
internal fun incomingShare(intent: Intent, granted: (Uri) -> Boolean): Share? {
    if (BridgeApp.sensitive(intent.clipData?.description) ||
        intent.getBooleanExtra("android.content.extra.IS_SENSITIVE", false)) return null
    val files = linkedSetOf<Uri>()
    when (intent.action) {
        Intent.ACTION_SEND_MULTIPLE ->
            intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { files.addAll(it) }
        Intent.ACTION_SEND -> intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let(files::add)
        else -> return null
    }
    intent.clipData?.let { data ->
        repeat(data.itemCount) { data.getItemAt(it).uri?.let(files::add) }
    }
    // A shared file often includes a caption. Do not replace the desktop clipboard with it.
    if (files.isNotEmpty()) return if (files.all(granted)) Share(null, null, files.toList()) else null
    val first = intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)
    val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT) ?: first?.text
    val html = intent.getStringExtra(Intent.EXTRA_HTML_TEXT) ?: first?.htmlText
        ?: (text as? Spanned)?.let { Html.toHtml(it, Html.TO_HTML_PARAGRAPH_LINES_CONSECUTIVE) }
    val plain = text?.toString()?.takeIf { it.isNotBlank() }
        ?: html?.let { Html.fromHtml(it, Html.FROM_HTML_MODE_COMPACT).toString().trim() }
    return if (plain.isNullOrBlank()) null else Share(plain, html, emptyList())
}

internal fun validIp(ip: String) = runCatching { localAddress(ip) }.isSuccess

internal fun pairingTarget(value: String): Pair<String, String>? {
    val uri = Uri.parse(value)
    if (!uri.isHierarchical || uri.scheme != "clipbridge" || uri.authority != "pair" ||
        uri.getQueryParameter("v") != "1" || uri.getQueryParameter("port") != "45731") return null
    val ip = uri.getQueryParameter("ip") ?: return null
    val pin = uri.getQueryParameter("pin") ?: return null
    return if (validIp(ip) && pin.matches(Regex("[0-9a-f]{64}"))) ip to pin else null
}
