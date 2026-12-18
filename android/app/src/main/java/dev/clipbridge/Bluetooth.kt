package dev.clipbridge

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLHandshakeException

private val serviceId = UUID.fromString("666cce1b-4797-4a2c-b8fd-f9271cf612cd")
internal data class PairedDevice(val name: String, val address: String)

internal fun Context.canConnectBluetooth() = Build.VERSION.SDK_INT < 31 ||
    checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

@SuppressLint("MissingPermission")
private fun Context.pairedDevices(): List<BluetoothDevice> {
    if (!canConnectBluetooth()) throw LinkFailure("Разрешите подключение к устройствам поблизости.")
    val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        ?: throw LinkFailure("Bluetooth недоступен на этом устройстве.")
    if (!adapter.isEnabled) throw LinkFailure("Включите Bluetooth на телефоне.")
    return adapter.bondedDevices.filter {
        it.bondState == BluetoothDevice.BOND_BONDED && it.type != BluetoothDevice.DEVICE_TYPE_LE
    }.sortedByDescending { it.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.COMPUTER }
}

@SuppressLint("MissingPermission")
internal fun Context.pairedComputers(): List<PairedDevice> = pairedDevices().map {
    val name = it.name.orEmpty().replace(Regex("[\\p{Cc}\\p{Cf}]"), "").trim().take(80)
    PairedDevice(name.ifBlank { "Устройство" }, it.address)
}

@SuppressLint("MissingPermission")
internal fun dialBluetooth(
    app: Context, address: String, pin: String?, cancelled: AtomicBoolean, timer: ScheduledExecutorService
): Route {
    val computer = app.pairedDevices().firstOrNull { it.address == address }
        ?: throw LinkFailure("Сначала выполните сопряжение с ПК в настройках Bluetooth.")
    val radio = computer.createRfcommSocketToServiceRecord(serviceId)
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
    val connecting = AtomicBoolean(true)
    val watchdog = timer.scheduleWithFixedDelay({
        if ((cancelled.get() || System.nanoTime() >= deadline) && connecting.compareAndSet(true, false))
            runCatching { radio.close() }
    }, 200, 200, TimeUnit.MILLISECONDS)
    try {
        if (cancelled.get()) throw InterruptedException()
        radio.connect()
        if (cancelled.get()) throw InterruptedException()
        val raw = serialSocket(radio.inputStream, radio.outputStream, radio::close)
        val wire = secureChannel(raw, "127.0.0.1", pin)
        if (!connecting.compareAndSet(true, false)) {
            wire.abort()
            throw IOException("RFCOMM timed out")
        }
        return Route(wire, "Bluetooth")
    } catch (e: Exception) {
        runCatching { radio.close() }
        if (e is SSLHandshakeException || e is LinkFailure) throw e
        if (e is IOException)
            throw LinkFailure("Нет связи по Bluetooth. Включите «Принимать по Bluetooth» в ClipBridge на ПК и проверьте сопряжение.")
        throw e
    } finally {
        watchdog.cancel(false)
    }
}
