package dev.clipbridge

import android.app.*
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.inputmethodservice.InputMethodService
import android.net.Uri
import android.os.*
import android.service.quicksettings.TileService
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.core.app.NotificationCompat

private const val CHANNEL = "connection"
private const val RECEIVED = "files"
private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

class BridgeService : Service() {
    private val app get() = application as BridgeApp
    private val manager get() = getSystemService(NotificationManager::class.java)
    private var count = 100

    override fun onCreate() {
        super.onCreate()
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Соединение", NotificationManager.IMPORTANCE_LOW))
        manager.createNotificationChannel(NotificationChannel(RECEIVED, "Полученные файлы", NotificationManager.IMPORTANCE_DEFAULT))
        startForeground(1, notification())
        app.service = this
        app.link.start()
    }

    private fun notification(): Notification {
        val open = Intent(this, MainActivity::class.java)
        val toggle = Intent(this, BridgeService::class.java).setAction("PAUSE")
        val stop = Intent(this, BridgeService::class.java).setAction("STOP")
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.link)
            .setContentTitle("ClipBridge")
            .setContentText(app.connection.status)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, open, FLAGS))
            .addAction(0, "Из буфера", quickIntent(this))
            .addAction(0, if (app.connection.paused) "Продолжить" else "Пауза",
                PendingIntent.getService(this, 0, toggle, FLAGS))
            .addAction(0, "Выйти", PendingIntent.getService(this, 0, stop, FLAGS))
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "PAUSE" -> app.link.pause(!app.connection.paused)
            "STOP" -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    fun refresh() {
        if (manager.areNotificationsEnabled()) manager.notify(1, notification())
    }

    fun received(uri: Uri, type: String, clipboard: Boolean) {
        if (!manager.areNotificationsEnabled() || clipboard) return
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val notification = NotificationCompat.Builder(this, RECEIVED)
            .setSmallIcon(R.drawable.link)
            .setAutoCancel(true)
            .setContentTitle("Получен файл")
            .setContentText("Нажмите, чтобы открыть")
            .setContentIntent(PendingIntent.getActivity(this, ++count, view, FLAGS))
            .build()
        manager.notify(count, notification)
    }

    override fun onDestroy() {
        app.service = null
        app.link.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?) = null
}

private fun quickIntent(context: Context) =
    PendingIntent.getActivity(context, 1, Intent(context, QuickActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), FLAGS)

class SendTile : TileService() {
    @Suppress("DEPRECATION")
    override fun onClick() {
        super.onClick()
        unlockAndRun {
            if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(quickIntent(this))
            else startActivityAndCollapse(Intent(this, QuickActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

/** Clipboard reads are permitted only after an actual window gains focus. */
class QuickActivity : Activity() {
    private var sent = false
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply {
            text = "Отправка на компьютер…"
            setPadding(48, 48, 48, 48)
            gravity = Gravity.CENTER
        })
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || sent) return
        sent = true
        val app = application as BridgeApp
        Toast.makeText(this, app.sendCurrent(true), Toast.LENGTH_SHORT).show()
        if (!app.ready) startActivity(Intent(this, MainActivity::class.java))
        finish()
    }
}

/**
 * An optional clipboard panel. No keystroke capture, text extraction from editors,
 * accessibility service or attempts to read locked content.
 */
class BridgeKeyboard : InputMethodService() {
    private val app get() = application as BridgeApp
    override fun onBindInput() {
        super.onBindInput()
        app.imeSelected = true
    }

    override fun onUnbindInput() {
        app.imeSelected = false
        super.onUnbindInput()
    }

    override fun onDestroy() {
        app.imeSelected = false
        super.onDestroy()
    }

    override fun onCreateInputView(): View {
        val bar = LinearLayout(this).apply {
            setBackgroundColor(Color.rgb(18, 20, 24))
            gravity = Gravity.CENTER
            setPadding(12, 24, 12, 24)
        }
        fun action(title: String, run: () -> Unit) {
            bar.addView(Button(this).apply {
                isAllCaps = false
                text = title
                textSize = 14f
                setTextColor(Color.rgb(101, 230, 195))
                setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener { run() }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        action("На ПК") {
            Toast.makeText(this, app.sendCurrent(true), Toast.LENGTH_SHORT).show()
        }
        action("Вставить") {
            currentInputConnection?.performContextMenuAction(android.R.id.paste)
        }
        action("Клавиатуры") {
            getSystemService(InputMethodManager::class.java).showInputMethodPicker()
        }
        return bar
    }
}
