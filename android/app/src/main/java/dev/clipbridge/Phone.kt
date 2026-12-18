package dev.clipbridge

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import java.text.SimpleDateFormat
import java.util.Locale

private val Night = Color(0xff121418)
private val Panel = Color(0xff1c2025)
private val White = Color(0xfff3f5f8)
private val Soft = Color(0xffabb4bf)
private val Mint = Color(0xff65e6c3)
private val Line = Color(0xff343b43)
private val Warm = Color(0xffffc583)
private val Shape = RoundedCornerShape(18.dp)
private val Palette = darkColorScheme(
    primary = Mint, onPrimary = Night, background = Night, onBackground = White,
    surface = Panel, onSurface = White, surfaceContainerHigh = Panel,
    outline = Line, onSurfaceVariant = Soft, surfaceVariant = Line, error = Color(0xffffa49d)
)
private val Pages = listOf(
    R.drawable.computer to "Устройства", R.drawable.buffer to "Буфер",
    R.drawable.files to "Файлы", R.drawable.settings to "Настройки"
)

@Composable
fun Phone(
    app: BridgeApp,
    scan: () -> Unit,
    chooseFolder: () -> Unit,
    pick: () -> Unit,
    share: Share?,
    send: () -> Unit,
    cancel: () -> Unit,
    exit: () -> Unit
) {
    var page by rememberSaveable { mutableIntStateOf(0) }
    var revoke by rememberSaveable { mutableStateOf(false) }
    val status = app.connection
    val count = app.transfers.count { !it.done && it.error == null }
    val notices = remember { SnackbarHostState() }
    LaunchedEffect(app.message) {
        val text = app.message ?: return@LaunchedEffect
        notices.showSnackbar(text, withDismissAction = true)
        app.message = null
    }
    MaterialTheme(colorScheme = Palette) {
        Scaffold(
            containerColor = Night,
            snackbarHost = { SnackbarHost(notices) },
            topBar = {
                Row(
                    Modifier.fillMaxWidth().statusBarsPadding().padding(start = 12.dp, end = 16.dp).heightIn(min = 64.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Image(painterResource(R.drawable.brand), null, Modifier.size(46.dp))
                    Text("ClipBridge", fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.weight(1f))
                    if (status.trusted) {
                        TextButton(onClick = { app.link.pause(!status.paused) }) {
                            Icon(painterResource(if (status.paused) R.drawable.play else R.drawable.pause), null, Modifier.size(20.dp))
                            Text(if (status.paused) "Продолжить" else "Пауза")
                        }
                    }
                }
            },
            bottomBar = {
                Column {
                    HorizontalDivider(color = Line, thickness = 0.5.dp)
                    NavigationBar(containerColor = Night, tonalElevation = 0.dp) {
                        Pages.forEachIndexed { index, (icon, title) ->
                            NavigationBarItem(
                                selected = page == index,
                                onClick = { page = index },
                                icon = {
                                    BadgedBox(badge = {
                                        if (index == 2 && count > 0) Badge(containerColor = Mint, contentColor = Night) { Text("$count") }
                                    }) { Icon(painterResource(icon), title) }
                                },
                                label = { Text(title, maxLines = 1, fontSize = 11.sp) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = Mint, selectedTextColor = Mint,
                                    unselectedIconColor = Soft, unselectedTextColor = Soft,
                                    indicatorColor = Color(0xff203931)
                                )
                            )
                        }
                    }
                }
            }
        ) { insets ->
            Box(Modifier.fillMaxSize().padding(insets).imePadding(), contentAlignment = Alignment.TopCenter) {
                key(page) {
                    LazyColumn(
                        Modifier.widthIn(max = 580.dp).fillMaxHeight(),
                        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 32.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        item {
                            Text(Pages[page].second, fontSize = 30.sp, fontWeight = FontWeight.SemiBold,
                                letterSpacing = (-0.8).sp)
                            Status(status)
                        }
                        if (share != null && !app.ready) item {
                            Block {
                                Note(if (status.online) "Для отправки возобновите синхронизацию."
                                    else "Подключите компьютер, чтобы подтвердить отправку.")
                                TextButton(cancel) { Text("Отменить отправку") }
                            }
                        }
                        when (page) {
                            0 -> {
                                item { Device(app, scan, { revoke = true }, pick, { page = 2 }) }
                                if (count > 0) item { TextButton(onClick = { page = 2 }) { Text("Передачи в работе · $count") } }
                            }
                            1 -> {
                                item {
                                    Action("Отправить из буфера", R.drawable.send, app.ready) {
                                        app.message = app.sendCurrent(true)
                                    }
                                }
                                item {
                                    Subheading("История") {
                                        if (app.history.isNotEmpty()) TextButton({ app.history.clear() }) { Text("Очистить") }
                                    }
                                }
                                if (!app.rememberClips) item {
                                    Block {
                                        Note("История выключена. Можно хранить до 30 последних текстов в памяти приложения.")
                                        TextButton(onClick = { app.historyEnabled(true) }) { Text("Включить историю") }
                                    }
                                } else if (app.history.isEmpty()) item { Note("Здесь появятся отправленные и полученные тексты.") }
                                items(app.history) { entry ->
                                    Column(Modifier.clip(Shape).fillMaxWidth().background(Panel).clickable {
                                        app.copy(entry)
                                    }.padding(16.dp)) {
                                        val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(entry.time)
                                        Note((if (entry.received) "С компьютера" else "С телефона") + "  ·  $time")
                                        Spacer(Modifier.height(8.dp))
                                        Text(entry.text.take(500), maxLines = 4, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                            2 -> {
                                item {
                                    Action("Выбрать файлы", R.drawable.files, app.ready, pick)
                                    Spacer(Modifier.height(14.dp))
                                    Note("Папка получения · " + folderLabel(app.folder))
                                }
                                item { Subheading("Передачи") }
                                if (app.transfers.isEmpty()) item {
                                    Note("Список пуст. Можно выбрать несколько файлов или отправить их через «Поделиться».")
                                }
                                items(app.transfers, key = { it.id }) { FileProgress(it, app.ready, app.link::cancelTransfer) }
                            }
                            3 -> item { Preferences(app, chooseFolder, { revoke = true }, exit) }
                        }
                    }
                }
            }
        }
        val code = status.code
        when {
            code != null -> AlertDialog(
                onDismissRequest = { app.link.confirm(false) },
                title = { Text("Сверьте код") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
                        Text("Подтвердите подключение, только если на компьютере показан тот же код.")
                        Text(code.chunked(3).joinToString(" "), color = Mint, fontFamily = FontFamily.Monospace,
                            fontSize = 34.sp, fontWeight = FontWeight.Bold)
                        Note(status.ip.ifBlank { status.transport })
                    }
                },
                confirmButton = { Button({ app.link.confirm(true) }) { Text("Совпадает") } },
                dismissButton = { TextButton({ app.link.confirm(false) }) { Text("Отклонить") } }
            )
            revoke -> AlertDialog(
                onDismissRequest = { revoke = false },
                title = { Text("Забыть компьютер?") },
                text = { Text("Соединение закроется, очередь и незавершённые передачи будут удалены. При следующем подключении потребуется сверить код.") },
                confirmButton = { TextButton({ revoke = false; app.link.forget(); page = 0 }) { Text("Забыть", color = Palette.error) } },
                dismissButton = { TextButton({ revoke = false }) { Text("Отмена") } }
            )
            share != null && app.ready -> AlertDialog(
                onDismissRequest = cancel,
                title = { Text("Отправить на " + status.peer.ifBlank { "компьютер" } + "?") },
                text = {
                    if (share.files.isEmpty()) Text(share.text.orEmpty().take(350), maxLines = 5)
                    else Text("Файлов для отправки · " + share.files.size)
                },
                confirmButton = { Button({ send(); page = if (share.files.isEmpty()) 1 else 2 }, enabled = app.ready) { Text("Отправить") } },
                dismissButton = { TextButton(cancel) { Text("Отмена") } }
            )
        }
    }
}

@Composable private fun Status(state: LinkState) {
    Row(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 7.dp), verticalAlignment = Alignment.CenterVertically) {
        val color = when {
            state.paused || state.remotePaused -> Warm
            state.online -> Mint
            else -> Soft
        }
        Box(Modifier.size(8.dp).background(color, CircleShape))
        Spacer(Modifier.width(8.dp))
        val delay = if (state.online) state.latency?.let { "  ·  $it мс" }.orEmpty() else ""
        Note(state.status + delay)
    }
}

@Composable private fun Device(
    app: BridgeApp, scan: () -> Unit, revoke: () -> Unit,
    pick: () -> Unit, files: () -> Unit
) {
    val state = app.connection
    var manual by rememberSaveable { mutableStateOf(false) }
    var ip by rememberSaveable { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (state.trusted) {
            Block {
                Icon(painterResource(R.drawable.computer), null, Modifier.size(34.dp), tint = Mint)
                Text(state.peer.ifBlank { "Компьютер" }, fontSize = 22.sp, fontWeight = FontWeight.Medium)
                if (state.online) Note(listOf(state.transport, state.ip).filter { it.isNotBlank() }.joinToString(" · "))
                else if (state.ip.isNotBlank()) Note(state.ip)
            }
            if (state.online) {
                Action("Отправить из буфера", R.drawable.send, app.ready) {
                    app.message = app.sendCurrent(true)
                }
                OutlinedButton(onClick = { files(); pick() }, enabled = app.ready,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("Выбрать файлы") }
            }
        } else {
            Block {
                Text("Связать с компьютером", fontSize = 21.sp, fontWeight = FontWeight.Medium)
                Note("Откройте ClipBridge на ПК. Подключите оба устройства к одной сети Wi-Fi или к точке доступа телефона.")
                Spacer(Modifier.height(2.dp))
                Action("Сканировать QR-код", R.drawable.scan, true, scan)
            }
        }
        if (!state.online) {
            state.problem?.let { problem ->
                Block {
                    Text("Не удалось подключиться", color = Warm, fontWeight = FontWeight.Medium)
                    Note(problem.detail)
                    if (problem.lan) {
                        Note("Если вы меняли список приложений в VPN, переподключите VPN. Для связи без Wi-Fi используйте Bluetooth.")
                    }
                    if (state.trusted) TextButton({ app.link.retry() }) { Text("Повторить сейчас") }
                }
            }
            BluetoothPicker(app)
            if (state.nearby.isNotEmpty()) {
                Subheading("В локальной сети")
                state.nearby.forEach { address ->
                    Row(
                        Modifier.fillMaxWidth().clip(Shape).background(Panel)
                            .clickable { app.link.connect(address) }.padding(18.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(painterResource(R.drawable.computer), null, tint = Soft)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            val name = state.names[address].orEmpty()
                            if (name.isNotBlank()) Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Note(address)
                        }
                        Text("Связать", color = Mint, fontSize = 14.sp)
                    }
                }
            } else if (!state.trusted) {
                Note("Если поиск не находит компьютер, укажите его адрес вручную.")
            }
            if (!manual) OutlinedButton(onClick = { manual = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                Text("Указать IP-адрес")
            } else {
                OutlinedTextField(
                    value = ip,
                    onValueChange = { value -> ip = value.filter { it.isDigit() || it == '.' }.take(15) },
                    modifier = Modifier.fillMaxWidth(), label = { Text("IP-адрес компьютера") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true, placeholder = { Text("192.168.1.10") }
                )
                Button(onClick = { app.link.connect(ip) }, enabled = validIp(ip),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("Подключить") }
            }
        }
        if (state.trusted && !state.online) TextButton(revoke) { Text("Забыть компьютер", color = Palette.error) }
    }
}

@Composable private fun BluetoothPicker(app: BridgeApp) {
    var devices by remember { mutableStateOf<List<PairedDevice>?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    fun choose() {
        notice = null
        devices = try {
            app.pairedComputers()
        } catch (e: LinkFailure) {
            notice = e.message
            emptyList()
        } catch (_: Exception) {
            notice = "Не удалось открыть список сопряжённых устройств. Проверьте доступ к Bluetooth."
            emptyList()
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) choose() else app.message = "Для Bluetooth нужен доступ к устройствам поблизости."
    }
    OutlinedButton(onClick = {
        if (Build.VERSION.SDK_INT >= 31 && !app.canConnectBluetooth())
            permission.launch(Manifest.permission.BLUETOOTH_CONNECT)
        else choose()
    }, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
        Text("Подключить по Bluetooth")
    }
    devices?.let { paired ->
        AlertDialog(
            onDismissRequest = { devices = null },
            title = { Text("Компьютер по Bluetooth") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Note(notice ?: "В ClipBridge на ПК включите «Принимать по Bluetooth». Затем выберите сопряжённый компьютер.")
                    if (paired.isEmpty() && notice == null) Note("Сначала свяжите телефон с ПК в настройках Bluetooth.")
                    LazyColumn(Modifier.heightIn(max = 240.dp)) {
                        items(paired) { computer ->
                            TextButton({
                                devices = null
                                app.link.connectBluetooth(computer.address)
                            }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                                Text(computer.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton({
                devices = null
                runCatching { app.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    .onFailure { app.message = "Откройте настройки Bluetooth на телефоне." }
            }) { Text("Настройки Bluetooth") } },
            dismissButton = { TextButton({ devices = null }) { Text("Закрыть") } }
        )
    }
}

@Composable private fun FileProgress(value: Transfer, online: Boolean, cancel: (String) -> Unit) {
    Block {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(value.name, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f))
            if (online && !value.done && value.error == null) {
                TextButton({ cancel(value.id) }) { Text("Отмена") }
            }
        }
        val sending = if (value.sending) "На ПК" else "С ПК"
        val known = value.size > 0
        val progress = if (known) (value.bytes.toFloat() / value.size).coerceIn(0f, 1f) else 0f
        val details = when {
            value.error != null -> value.error
            value.done -> "Готово  ·  " + size(value.bytes)
            !online -> "Ожидание связи"
            else -> {
                val percent = if (known) "  ·  ${(100 * progress).toInt()}%" else ""
                val rate = if (value.speed > 0) "  ·  " + size(value.speed) + "/с" else ""
                val left = if (known && value.speed > 0) {
                    val seconds = (value.size - value.bytes).coerceAtLeast(0) / value.speed
                    "  ·  ~" + if (seconds >= 60) "${seconds / 60} мин" else "${seconds.coerceAtLeast(1)} с"
                } else ""
                size(value.bytes) + percent + rate + left
            }
        }
        Text("$sending  ·  $details", fontSize = 13.sp, color = if (value.error != null) Palette.error else Soft)
        if (!value.done && value.error == null) {
            if (known || !online) LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            else LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
}

private fun size(count: Long): String {
    val units = listOf("Б", "КБ", "МБ", "ГБ", "ТБ")
    var value = count.toDouble()
    var index = 0
    while (value >= 1024 && index < units.lastIndex) { index++; value /= 1024 }
    return String.format(Locale.getDefault(), if (index == 0) "%.0f %s" else "%.1f %s", value, units[index])
}

private fun folderLabel(folder: Uri?) = folder?.lastPathSegment?.substringAfter(':')?.ifBlank { "Выбранная папка" }
    ?: if (android.os.Build.VERSION.SDK_INT >= 29) "Download/ClipBridge" else "Загрузки приложения"

@Composable private fun Preferences(app: BridgeApp, chooseFolder: () -> Unit, revoke: () -> Unit, exit: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Block {
            Toggle("Автоотправка", app.automatic, app::automaticEnabled)
            Note("Изменения буфера отправляются, пока ClipBridge в фокусе или выбрана наша клавиатура. Помеченные как конфиденциальные записи пропускаются.")
            HorizontalDivider(color = Line)
            Toggle("История текста", app.rememberClips, app::historyEnabled)
            Note("До 30 записей в оперативной памяти. Отключение сразу очищает список.")
        }
        Block {
            Text("Папка получения", fontWeight = FontWeight.Medium)
            Note(folderLabel(app.folder))
            Row {
                TextButton(chooseFolder) { Text("Изменить") }
                if (app.folder != null) TextButton({ app.selectFolder(null) }) { Text("По умолчанию") }
            }
        }
        Block {
            Text("Быстрая отправка", fontWeight = FontWeight.Medium)
            Note("Используйте меню «Поделиться» или добавьте плитку «На компьютер» в быстрые настройки. Для отправки из уведомления разрешите уведомления ClipBridge.")
            TextButton({
                app.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }) { Text("Настройки уведомлений") }
            HorizontalDivider(color = Line)
            Note("Необязательная клавиатура ClipBridge содержит кнопки отправки, вставки и выбора другой клавиатуры. Для набора текста переключитесь обратно.")
            TextButton({
                app.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }) { Text("Управление клавиатурами") }
        }
        if (app.connection.trusted) TextButton(revoke) { Text("Забыть компьютер", color = Palette.error) }
        OutlinedButton(exit, Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("Остановить службу и выйти") }
    }
}

@Composable private fun Action(text: String, icon: Int, enabled: Boolean, click: () -> Unit) {
    Button(onClick = click, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
        Icon(painterResource(icon), null, Modifier.size(21.dp))
        Spacer(Modifier.width(10.dp))
        Text(text, fontSize = 15.sp)
    }
}

@Composable private fun Block(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(Shape).background(Panel).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
}

@Composable private fun Note(text: String) {
    Text(text, color = Soft, fontSize = 14.sp, lineHeight = 20.sp)
}

@Composable private fun Toggle(label: String, checked: Boolean, toggle: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), fontWeight = FontWeight.Medium)
        Switch(checked = checked, onCheckedChange = toggle)
    }
}

@Composable private fun Subheading(text: String, trailing: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f), fontSize = 19.sp, fontWeight = FontWeight.Medium)
        trailing()
    }
}
