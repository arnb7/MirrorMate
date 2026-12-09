package com.mirrorlink.clean.sniffer

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

data class ShellUiState(
    val host: String = "192.168.119.1",
    val port: Int = 23,
    val connected: Boolean = false,
    val transcript: String = "Disconnected. Target patched RNDIS (192.168.119.1:23) or ADB-forwarded Telnet.\n",
    val statusNote: String = "Idle",
)

/**
 * Lightweight Telnet NVT + TCP console for patched AM8251 dongles running busybox telnetd
 * (from etc/init.d/rcS or am7x/case/scripts/start_ssh_service.sh).
 */
class DongleShellClient {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(ShellUiState())
    val state: StateFlow<ShellUiState> = _state.asStateFlow()

    @Volatile private var socket: Socket? = null
    @Volatile private var output: OutputStream? = null
    private var readerJob: Job? = null

    fun connect(host: String, port: Int) {
        disconnect()
        _state.update {
            it.copy(
                host = host,
                port = port,
                statusNote = "Connecting to $host:$port...",
            )
        }
        readerJob = scope.launch {
            try {
                val sock = Socket()
                sock.connect(InetSocketAddress(host, port), 4000)
                socket = sock
                val input = sock.getInputStream()
                val out = sock.getOutputStream()
                output = out
                _state.update { it.copy(connected = true, statusNote = "Connected ($host:$port)") }
                appendTranscript("\n[Connected to $host:$port]\n")
                readTelnetLoop(input, out)
            } catch (e: Exception) {
                appendTranscript("\n[Connection error: ${e.message}]\n")
                disconnect()
            }
        }
    }

    private fun readTelnetLoop(input: InputStream, out: OutputStream) {
        val buf = ByteArray(4096)
        val textOut = ByteArrayOutputStream()
        while (scope.isActive && socket?.isClosed == false) {
            val n = input.read(buf)
            if (n < 0) break
            textOut.reset()
            var i = 0
            while (i < n) {
                val b = buf[i].toInt() and 0xFF
                if (b == IAC && i + 2 < n) {
                    val cmd = buf[i + 1].toInt() and 0xFF
                    val opt = buf[i + 2].toInt() and 0xFF
                    when (cmd) {
                        DO -> sendTelnetCommand(out, WONT, opt)
                        WILL -> sendTelnetCommand(out, DONT, opt)
                    }
                    i += 3
                } else {
                    textOut.write(b)
                    i++
                }
            }
            if (textOut.size() > 0) {
                val txt = String(textOut.toByteArray(), Charsets.UTF_8)
                if (txt.startsWith("SSH-2.0")) {
                    appendTranscript(txt + "\n[Note: Dropbear SSH banner detected. Patched start_ssh_service.sh also launches busybox telnetd on port 23 — connect to port 23 for interactive shell.]\n")
                } else {
                    appendTranscript(txt)
                }
            }
        }
        appendTranscript("\n[Session closed]\n")
        disconnect()
    }

    private fun sendTelnetCommand(out: OutputStream, cmd: Int, opt: Int) {
        runCatching {
            out.write(byteArrayOf(IAC.toByte(), cmd.toByte(), opt.toByte()))
            out.flush()
        }
    }

    fun sendCommand(cmd: String) {
        scope.launch {
            withContext(Dispatchers.IO) {
                runCatching {
                    val out = output ?: return@withContext
                    out.write((cmd.trimEnd() + "\n").toByteArray(Charsets.UTF_8))
                    out.flush()
                }
            }
        }
    }

    fun disconnect() {
        readerJob?.cancel()
        readerJob = null
        runCatching { output?.close() }
        runCatching { socket?.close() }
        output = null
        socket = null
        _state.update { it.copy(connected = false, statusNote = "Disconnected") }
    }

    private fun appendTranscript(chunk: String) {
        _state.update { cur ->
            val combined = (cur.transcript + chunk).takeLast(32_000)
            cur.copy(transcript = combined)
        }
    }

    companion object {
        private const val IAC = 255
        private const val WILL = 251
        private const val WONT = 252
        private const val DO = 253
        private const val DONT = 254

        val DIAGNOSTIC_PRESETS = listOf(
            "dmesg | tail" to "dmesg | tail -n 30",
            "firmware.conf" to "cat /usr/bin/res/sage/firmware.conf",
            "ota_config.json" to "cat /tmp/ota_config.json",
            "lsmod" to "lsmod",
            "df /mnt/vram" to "df -h /mnt/vram",
        )
    }
}
