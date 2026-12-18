package dev.clipbridge

import android.content.*
import android.app.KeyguardManager
import android.database.Cursor
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.view.WindowManager
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BridgeAppTest {
    private val app get() = RuntimeEnvironment.getApplication() as BridgeApp
    private fun idle() = Shadows.shadowOf(Looper.getMainLooper()).idle()

    @Before fun connected() {
        app.state(LinkState(status = "Подключено", online = true, trusted = true))
        idle()
    }

    @Test fun qrRequiresPrivateAddressAndExactCertificatePin() {
        val pin = "a4".repeat(32)
        val good = "clipbridge://pair?v=1&ip=192.168.43.11&port=45731&pin=$pin"
        assertEquals("192.168.43.11" to pin, pairingTarget(good))
        listOf(
            good.replace("192.168.43.11", "8.8.8.8"), good.replace("45731", "443"),
            good.replace("v=1", "v=2"), good.dropLast(1), "clipbridge:opaque", "https://example.org/"
        ).forEach { assertNull(pairingTarget(it)) }
    }

    @Test fun sensitiveClipNeverEntersHistory() {
        app.historyEnabled(true)
        val data = ClipData.newPlainText("secret", "fixture")
        data.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        app.clipboard.setPrimaryClip(data)
        idle()
        assertTrue(BridgeApp.sensitive(app.clipboard.primaryClipDescription))
        assertTrue(app.sendCurrent(true).contains("Конфиденциальный"))
        assertTrue(app.history.isEmpty())
    }

    @Test fun lockedPhoneAndPausedPeerBlockClipboardReads() {
        val lock = Shadows.shadowOf(app.getSystemService(KeyguardManager::class.java))
        app.historyEnabled(true)
        app.clipboard.setPrimaryClip(ClipData.newPlainText("local", "fixture"))
        lock.setIsDeviceLocked(true)
        assertTrue(app.sendCurrent(true).contains("Разблокируйте"))
        assertTrue(app.history.isEmpty())
        lock.setIsDeviceLocked(false)
        app.state(app.connection.copy(remotePaused = true))
        idle()
        assertTrue(app.sendCurrent(true).contains("паузе"))
        assertTrue(app.history.isEmpty())
        app.state(app.connection.copy(remotePaused = false))
        idle()
        assertTrue(app.ready)
    }

    @Test fun remoteHtmlPreservedWithoutEchoOrImplicitHistory() {
        assertFalse(app.rememberClips)
        app.text("строка", "<b>строка</b>")
        idle()
        val value = checkNotNull(app.clipboard.primaryClip)
        assertEquals("строка", value.getItemAt(0).text.toString())
        assertEquals("<b>строка</b>", value.getItemAt(0).htmlText)
        assertTrue(BridgeApp.sensitive(value.description))
        assertTrue(app.history.isEmpty())
    }

    @Test fun pausePreventsOverwriteAndHistoryIsBounded() {
        app.historyEnabled(true)
        repeat(34) { app.text("item $it", null) }
        idle()
        assertEquals(30, app.history.size)
        app.state(app.connection.copy(paused = true))
        app.text("ignored", null)
        idle()
        assertEquals("item 33", app.clipboard.primaryClip!!.getItemAt(0).text)
        app.historyEnabled(false)
        assertTrue(app.history.isEmpty())
    }

    @Test fun launchProtectsPreviewAndStartsConnectedDeviceService() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val window = controller.get().window
        assertTrue(window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        val service = Shadows.shadowOf(app).nextStartedService
        assertEquals(BridgeService::class.java.name, service?.component?.className)
        controller.pause().stop().destroy()
    }

    @Test fun coldServiceRemainsAvailableWithoutTrustedComputer() {
        val controller = Robolectric.buildService(BridgeService::class.java).create()
        try {
            idle()
            assertSame(controller.get(), app.service)
            assertFalse(app.ready)
            assertFalse(app.connection.trusted)
            assertTrue(Shadows.shadowOf(controller.get()).isLastForegroundNotificationAttached)
        } finally {
            controller.destroy()
        }
        assertNull(app.service)
    }

    @Test fun sharePreservesLinkAndRichTextAndRejectsSensitiveExtras() {
        val address = "https://example.org/path?q=clip&lang=ru"
        val html = "<a href=\"https://example.org/path?q=clip&amp;lang=ru\">Ссылка</a>"
        val link = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, address)
        assertEquals(address, incomingShare(link) { false }?.text)
        val rich = Intent(Intent.ACTION_SEND).setType("text/html")
            .putExtra(Intent.EXTRA_TEXT, "Ссылка").putExtra(Intent.EXTRA_HTML_TEXT, html)
        assertEquals(Share("Ссылка", html, emptyList()), incomingShare(rich) { false })
        rich.removeExtra(Intent.EXTRA_TEXT)
        assertEquals("Ссылка", incomingShare(rich) { false }?.text)
        rich.putExtra(ClipDescription.EXTRA_IS_SENSITIVE, true)
        assertNull(incomingShare(rich) { true })
    }

    @Test fun shareRequiresGrantsForEveryFileAndSuppressesCaptions() {
        val first = Uri.parse("content://photos/1")
        val second = Uri.parse("content://photos/2")
        val files = Intent(Intent.ACTION_SEND_MULTIPLE)
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(first, second, first))
            .putExtra(Intent.EXTRA_TEXT, "caption")
        assertNull(incomingShare(files) { it == first })
        assertEquals(Share(null, null, listOf(first, second)), incomingShare(files) { true })
        listOf(Uri.parse("file:///private"), Uri.parse("content://dev.clipbridge.files/received/1"))
            .forEach { assertFalse(app.granted(it)) }
    }

    @Test fun publishOnlyAfterCopyAndCleanFailedDownloads() {
        val source = File(app.cacheDir, "source").apply { writeBytes(ByteArray(540000) { it.toByte() }) }
        val destination = File(app.cacheDir, "result")
        val provider = Downloads(destination)
        provider.attachInfo(app, android.content.pm.ProviderInfo().apply {
            authority = "media"
            exported = true
        })
        ShadowContentResolver.registerProviderInternal("media", provider)
        app.commit(source, "../../data.bin", "application/octet-stream", false)
        assertEquals("data.bin", provider.request.getAsString(MediaStore.MediaColumns.DISPLAY_NAME))
        assertEquals(1, provider.request.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
        assertArrayEquals(source.readBytes(), destination.readBytes())
        assertTrue(provider.published)
        provider.invalid = true
        assertThrows(java.io.IOException::class.java) {
            app.commit(source, "bad.bin", "application/octet-stream", false)
        }
        assertTrue(provider.removed)
    }

    private class Downloads(val destination: File) : ContentProvider() {
        lateinit var request: ContentValues
        var invalid = false
        var removed = false
        var published = false
        override fun onCreate() = true
        override fun getType(uri: Uri) = "application/octet-stream"
        override fun insert(uri: Uri, values: ContentValues?): Uri {
            request = checkNotNull(values)
            return ContentUris.withAppendedId(uri, 42)
        }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            if (invalid) throw java.io.FileNotFoundException()
            return ParcelFileDescriptor.open(destination, ParcelFileDescriptor.MODE_CREATE or
                ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_TRUNCATE)
        }
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
            published = values?.getAsInteger(MediaStore.MediaColumns.IS_PENDING) == 0 && destination.length() > 0
            return 1
        }
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            removed = true
            return 1
        }
    }
}
