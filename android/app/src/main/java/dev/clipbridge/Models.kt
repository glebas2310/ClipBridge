package dev.clipbridge

import android.net.Uri
import java.io.File

data class ConnectionProblem(val detail: String, val lan: Boolean = false)

data class LinkState(
    val status: String = "Отключено",
    val peer: String = "",
    val ip: String = "",
    val online: Boolean = false,
    val trusted: Boolean = false,
    val code: String? = null,
    val latency: Long? = null,
    val nearby: List<String> = emptyList(),
    val names: Map<String, String> = emptyMap(),
    val paused: Boolean = false,
    val remotePaused: Boolean = false,
    val problem: ConnectionProblem? = null,
    val transport: String = "Локальная сеть"
)

interface LinkCallbacks : SessionEvents {
    fun state(value: LinkState)
    fun commit(temp: File, name: String, mime: String, clipboard: Boolean): Uri
    fun clipboardFile(uri: Uri, mime: String)
}
