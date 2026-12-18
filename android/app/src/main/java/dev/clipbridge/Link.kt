package dev.clipbridge

import android.content.Context
import android.net.Uri
import android.os.Build
import java.io.IOException
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLHandshakeException

internal data class Destination(val address: String, val bluetooth: Boolean = false)

// Bluetooth is an opt-in transport. Never try a new device just because Wi-Fi failed.
internal fun destinations(
    addresses: List<String>, chosenRadio: String?, savedRadio: String?, auto: Boolean
): List<Destination> {
    if (chosenRadio != null) return listOf(Destination(chosenRadio, true))
    val lan = addresses.distinct().take(if (auto && savedRadio != null) 3 else 4).map { Destination(it) }
    return if (auto && savedRadio != null) lan + Destination(savedRadio, true) else lan
}

/**
 * One active computer. UI methods only mutate local state and start background work.
 * Invalidation happens synchronously: an obsolete socket can never replace a new
 * pairing, deliver queued clipboard text or claim another computer's file queue.
 */
class Link(context: Context, private val callbacks: LinkCallbacks) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("peer", Context.MODE_PRIVATE)
    private val runner = Executors.newSingleThreadScheduledExecutor()
    private val timer = Executors.newSingleThreadScheduledExecutor()
    private val control = Executors.newSingleThreadExecutor()
    private val upload = Executors.newFixedThreadPool(2)
    private val storage = Executors.newSingleThreadExecutor()
    private val selection = Executors.newSingleThreadExecutor()
    private val dialers = Executors.newFixedThreadPool(4)
    private val discovery = Discovery(app, timer, ::discovered, ::routesChanged)

    private var pin = prefs.getString("pin", null)
    private var ip = prefs.getString("ip", "").orEmpty()
    private var savedRadio = prefs.getString("bluetooth", null)
    private var problem: ConnectionProblem? = null
    private var peer = prefs.getString("peer", "").orEmpty()
    private var namespace = prefs.getString("namespace", null)
    @Volatile private var store: TransferStore? = null
    @Volatile private var paused = prefs.getBoolean("paused", false)
    @Volatile private var generation = 0L
    @Volatile private var session: Session? = null
    private var state = LinkState()
    private var started = false
    private var remotePaused = false
    private var candidate: CompletableFuture<Pair<Destination, Route>>? = null
    private var cursor = 0
    private var wire: Wire? = null
    private var pending: ScheduledFuture<*>? = null
    private var comparison: CompletableFuture<Boolean>? = null
    private var retrySeconds = 1L

    @Synchronized fun start() {
        if (started) return
        started = true
        discovery.start()
        idle()
        if (pin != null) schedule()
    }

    @Synchronized fun stop() {
        started = false
        reset()
        discovery.stop()
        idle()
    }

    @Synchronized fun connect(ip: String, pin: String? = null) {
        val address = runCatching { localAddress(ip.trim()).hostAddress }.getOrNull()
        if (address == null || (pin != null && !HEX_256.matches(pin))) {
            callbacks.error("Укажите локальный IPv4-адрес компьютера")
            return
        }
        if (pin != null && this.pin != null && pin != this.pin) {
            callbacks.error("Для смены компьютера сначала отзовите доверие к прежнему ПК")
            return
        }
        if (!started) start()
        reset()
        idle()
        schedule(address = address, expected = this.pin ?: pin, qr = pin != null)
    }

    @Synchronized fun confirm(yes: Boolean) {
        comparison?.complete(yes)
    }

    @Synchronized fun connectBluetooth(address: String) {
        if (!started) start()
        reset()
        idle()
        schedule(radio = address)
    }

    @Synchronized fun retry() {
        if (started && pin != null && !state.online && state.code == null) {
            reset()
            idle()
            schedule()
        }
    }

    @Synchronized fun forget() {
        reset()
        val oldStore = store
        val oldNamespace = namespace
        store = null
        namespace = null
        peer = ""
        ip = ""
        savedRadio = null
        pin = null
        prefs.edit().clear().putBoolean("paused", paused).apply()
        if (oldNamespace != null) storage.execute {
            (oldStore ?: TransferStore(app, oldNamespace, callbacks)).forget()
        }
        runner.execute {
            runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                .deleteEntry(IDENTITY_ALIAS) }
        }
        idle()
    }

    @Synchronized fun pause(paused: Boolean) {
        this.paused = paused
        prefs.edit().putBoolean("paused", paused).apply()
        session?.pause(paused)
        update(state.copy(paused = paused, status = if (state.online) onlineStatus() else state.status))
    }

    fun sendText(plain: String, html: String? = null) {
        session?.sendText(plain, html)
    }

    fun cancelTransfer(id: String) {
        session?.cancel(id)
    }

    fun sendFile(uri: Uri, clipboard: Boolean = false) {
        val current = store
        val source = session
        if (current == null || source?.available() != true) {
            callbacks.error("Сначала подключитесь к компьютеру и возобновите синхронизацию")
            return
        }
        val seq = if (clipboard) source.reserveClipboard() else 0L
        selection.execute {
            try {
                val item = Item.query(app, uri, clipboard)
                if (current !== store) return@execute
                if (clipboard) source.rememberSequence(item.id, seq)
                current.add(item)
                callbacks.transfer(Transfer(item.id, item.name, true, 0, item.size, 0))
                session?.offerNext()
            } catch (_: Exception) {
                callbacks.error("Нет доступа к файлу. Выберите его ещё раз.")
            }
        }
    }

    private fun update(value: LinkState) {
        state = value
        callbacks.state(value)
    }

    private fun onlineStatus() = when {
        paused -> "Пауза"
        remotePaused -> "Пауза на ПК"
        else -> "Подключено"
    }

    private fun idle() = update(LinkState(
        status = when {
            !started -> "Отключено"
            pin == null -> "Нет подключения"
            else -> "Поиск компьютера"
        }, peer = peer, ip = ip, trusted = pin != null, nearby = state.nearby, names = state.names,
        problem = problem, paused = paused
    ))

    @Synchronized private fun discovered(names: Map<String, String>) {
        val found = names.keys.any { it !in state.nearby }
        update(state.copy(nearby = names.keys.toList(), names = names))
        if (found) routesChanged()
    }

    @Synchronized private fun routesChanged() {
        if (started && pin != null && pending?.getDelay(TimeUnit.MILLISECONDS)?.let { it > 0 } == true) {
            pending?.cancel(false)
            schedule()
        }
    }

    private fun reset() {
        generation++
        problem = null
        candidate?.cancel(false)
        comparison?.complete(false)
        pending?.cancel(false)
        candidate = null
        comparison = null
        pending = null
        session = null
        retrySeconds = 1
        cursor = 0
        wire?.let { old -> dialers.execute { runCatching { old.abort() } } }
        wire = null
    }

    private fun schedule(delay: Long = 0, address: String? = null, expected: String? = pin,
                         qr: Boolean = false, radio: String? = null) {
        val token = generation
        pending = runner.schedule({ attempt(token, address, expected, qr, radio) }, delay, TimeUnit.SECONDS)
    }

    /** Only the winner of a pinned handshake race sends a signed identity. */
    private fun race(token: Long, addresses: List<Destination>, expected: String?): Pair<Destination, Route> {
        require(addresses.isNotEmpty())
        val result = CompletableFuture<Pair<Destination, Route>>()
        val primary = AtomicReference<Exception>()
        synchronized(this) {
            check(token == generation)
            candidate = result
        }
        val cancelled = AtomicBoolean(false)
        val left = AtomicInteger(addresses.size)
        addresses.forEachIndexed { index, target ->
            dialers.execute {
                try {
                    if (target.bluetooth && index > 0) Thread.sleep(350)
                    if (cancelled.get()) return@execute
                    val connection = if (target.bluetooth)
                        dialBluetooth(app, target.address, expected, cancelled, timer)
                    else dial(app, discovery, target.address, expected, cancelled)
                    if (!result.complete(target to connection)) connection.wire.close()
                } catch (e: Exception) {
                    if (index == 0) primary.set(e)
                    if (left.decrementAndGet() == 0) result.completeExceptionally(primary.get() ?: e)
                }
            }
        }
        return try {
            result.get()
        } catch (e: ExecutionException) {
            throw (e.cause as? Exception ?: IOException())
        } finally {
            cancelled.set(true)
        }
    }

    private fun compare(token: Long, name: String, code: String): Boolean {
        val choice = CompletableFuture<Boolean>()
        synchronized(this) {
            if (token != generation) return false
            comparison = choice
            update(state.copy(status = "Сверьте код", peer = name, code = code))
        }
        val accepted = choice.get(90, TimeUnit.SECONDS)
        synchronized(this) {
            if (token != generation) return false
            comparison = null
            update(state.copy(status = "Ожидание подтверждения", code = null))
        }
        return accepted
    }

    private fun attempt(token: Long, address: String?, expected: String?, qr: Boolean, radio: String?) {
        var connection: Wire? = null
        var active: Session? = null
        val pair = address != null || radio != null
        var wasOnline = false
        try {
            val targets = synchronized(this) {
                if (token != generation || !started) return
                pending = null
                update(state.copy(status = if (radio == null) "Подключение" else "Подключение по Bluetooth",
                    ip = address ?: ip))
                val addresses = if (radio != null) emptyList() else if (address != null) {
                    // A QR authenticates the certificate even if a different LAN adapter wins.
                    if (qr && expected != null) (listOf(address) + state.nearby).distinct().take(4)
                    else listOf(address)
                } else {
                    check(expected != null)
                    // Always try the last good route. Rotate the remaining slots
                    // so a trusted computer cannot be starved by earlier NSD replies.
                    val others = state.nearby.filter { it != ip }
                    val slots = if (savedRadio == null) 3 else 2
                    val batch = List(minOf(slots, others.size)) { others[(cursor + it) % others.size] }
                    cursor = if (others.size > slots) (cursor + slots) % others.size else 0
                    (listOf(ip) + batch).filter { it.isNotEmpty() }
                }
                destinations(addresses, radio, savedRadio, !pair)
            }
            val (host, route) = race(token, targets, expected)
            val client = route.wire
            connection = client
            synchronized(this) {
                if (token != generation) return
                wire = client
                candidate = null
                problem = null
                update(state.copy(ip = if (host.bluetooth) "" else host.address,
                    transport = route.transport, problem = null))
            }
            client.socket.soTimeout = if (pair) 90_000 else 12_000
            val name = client.authenticate(pair, deviceIdentity(), Build.MODEL) { pc, code ->
                compare(token, pc, code)
            }
            val files: TransferStore
            synchronized(this) {
                if (token != generation) return
                pin = client.pin
                peer = name
                if (host.bluetooth) savedRadio = host.address else ip = host.address
                val directory = namespace ?: UUID.randomUUID().toString()
                namespace = directory
                prefs.edit().putString("pin", pin).putString("peer", peer).putString("ip", ip)
                    .putString("bluetooth", savedRadio)
                    .putString("namespace", directory).apply()
                files = store ?: TransferStore(app, directory, callbacks).also {
                    store = it
                    storage.execute { it.cleanup() }
                }
                update(state.copy(peer = name, trusted = true, code = null,
                    transport = route.transport))
            }
            val link = Session(client, files, callbacks, control, upload, storage, timer,
                current = { generation == token }, localPause = { paused }) { remote, millis ->
                synchronized(this) {
                    if (token == generation) {
                        remotePaused = remote
                        wasOnline = true
                        update(state.copy(status = onlineStatus(), online = true, latency = millis, remotePaused = remote))
                    }
                }
            }
            active = link
            synchronized(this) {
                if (token != generation) return
                session = link
            }
            link.run()
        } catch (e: Exception) {
            synchronized(this) {
                if (token == generation && !wasOnline) {
                    val detail = when (e) {
                        is LinkFailure -> e.message ?: "Сопряжение не удалось"
                        is NetworkIssue -> e.report
                        is SSLHandshakeException -> "Не удалось проверить сертификат ПК"
                        is TimeoutException -> "Время подтверждения истекло"
                        is SecurityException -> "Android запретил доступ. Проверьте разрешения ClipBridge."
                        else -> if (connection != null) "Соединение установлено, но подтверждение не завершено."
                            else "Не удалось открыть соединение. Проверьте доступность компьютера."
                    }
                    problem = ConnectionProblem(detail, e is NetworkIssue)
                }
            }
        } finally {
            runCatching { active?.close() ?: connection?.close() }
            synchronized(this) {
                if (token == generation) {
                    session = null
                    wire = null
                    comparison = null
                    candidate = null
                    idle()
                    if (started && pin != null) {
                        if (wasOnline) retrySeconds = 1
                        schedule(retrySeconds)
                        retrySeconds = (retrySeconds * 2).coerceAtMost(30)
                    }
                }
            }
        }
    }
}
