package com.mirrorlink.clean.transport

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Secondary Developer/UAC transport matching eth_usb.sh:
 *   adb forward tcp:55555 tcp:<port_num> -> startAdbSocket
 * Listens on 127.0.0.1:<port> for the dongle's ADB-forwarded connection.
 */
class AdbSocketTransport(
    private val listenPort: Int = 55555,
    private val acceptTimeoutMs: Int = 30_000,
) : MirrorTransport {

    override val kind: TransportKind = TransportKind.ADB
    override val endpointLabel: String = "127.0.0.1:$listenPort"

    private val openFlag = AtomicBoolean(false)
    override val isOpen: Boolean get() = openFlag.get()

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var clientSocket: Socket? = null
    @Volatile private var input: InputStream? = null
    @Volatile private var output: OutputStream? = null

    override suspend fun open() = withContext(Dispatchers.IO) {
        if (openFlag.get()) return@withContext
        val srv = ServerSocket(listenPort, 1, InetAddress.getByName("127.0.0.1")).apply {
            reuseAddress = true
            soTimeout = acceptTimeoutMs
        }
        serverSocket = srv
        val sock = srv.accept().apply {
            tcpNoDelay = true
            soTimeout = 0
        }
        clientSocket = sock
        input = sock.getInputStream()
        output = sock.getOutputStream()
        openFlag.set(true)
    }

    override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int = withContext(Dispatchers.IO) {
        val stream = input ?: throw IOException("ADB socket not open")
        val n = stream.read(buffer, offset, length)
        if (n < 0) throw IOException("ADB socket closed by dongle")
        n
    }

    override suspend fun write(bytes: ByteArray) = withContext(Dispatchers.IO) {
        val stream = output ?: throw IOException("ADB socket not open")
        stream.write(bytes)
        stream.flush()
    }

    override suspend fun close() = withContext(Dispatchers.IO) {
        openFlag.set(false)
        runCatching { input?.close() }
        runCatching { output?.close() }
        runCatching { clientSocket?.close() }
        runCatching { serverSocket?.close() }
        input = null
        output = null
        clientSocket = null
        serverSocket = null
    }
}
