package dev.clipbridge

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import javax.net.ssl.SSLSocket

/** Use exactly the same pinned TLS endpoint for TCP and RFCOMM. */
internal fun secureChannel(raw: Socket, host: String, pin: String?): Wire {
    try {
        val tls = CertificatePin(pin).context().socketFactory.createSocket(raw, host, PORT, true) as SSLSocket
        tls.enabledProtocols = tls.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
        tls.soTimeout = 6500
        tls.startHandshake()
        val wire = Wire(tls) { raw.close() }
        if (pin != null && pin != wire.pin) throw LinkFailure("Отпечаток ПК не совпадает")
        return wire
    } catch (e: Exception) {
        runCatching { raw.close() }
        throw e
    }
}

/**
 * Android's TLS provider expects an actual Socket. Pair two sockets exclusively on
 * loopback, check both endpoints, and close the listener before pumping TLS bytes.
 * There is no listening service or plaintext protocol on the loopback connection.
 */
internal fun serialSocket(input: InputStream, output: OutputStream, disconnect: () -> Unit): Socket {
    val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    val local = Socket(Proxy.NO_PROXY)
    val peer = try {
        ServerSocket(0, 1, loopback).use { server ->
            server.soTimeout = 1500
            local.tcpNoDelay = true
            local.connect(InetSocketAddress(loopback, server.localPort), 1500)
            server.accept().apply {
                if (remoteSocketAddress != local.localSocketAddress || localSocketAddress != local.remoteSocketAddress) {
                    close()
                    throw IOException("Unexpected loopback endpoint")
                }
                tcpNoDelay = true
            }
        }
    } catch (e: Exception) {
        runCatching { local.close() }
        runCatching(disconnect)
        throw e
    }

    val stopped = AtomicBoolean()
    fun pump(from: InputStream, to: OutputStream) = thread(isDaemon = true, name = "ClipBridge-RFCOMM") {
        try {
            from.copyTo(to, 16 * 1024)
        } catch (_: IOException) {
            // The owner of the other end observes the disconnect via EOF.
        } finally {
            if (stopped.compareAndSet(false, true)) {
                runCatching { peer.close() }
                runCatching(disconnect)
            }
        }
    }
    val outgoing = peer.getInputStream()
    val incoming = peer.getOutputStream()
    pump(outgoing, output)
    pump(input, incoming)
    return local
}
