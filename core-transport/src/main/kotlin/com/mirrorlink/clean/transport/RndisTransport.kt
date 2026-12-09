package com.mirrorlink.clean.transport

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Optional USB RNDIS/tethering transport matching eth_usb.sh android mode
 * (usb0/usb1 subnet 192.168.119.1 discovered in libmirror.so .rodata).
 */
class RndisTransport(
    private val host: String = DEFAULT_RNDIS_HOST,
    private val port: Int = DEFAULT_RNDIS_PORT,
    private val connectTimeoutMs: Int = 5_000,
) : MirrorTransport {

    override val kind: TransportKind = TransportKind.RNDIS
    override val endpointLabel: String = "$host:$port"

    private val openFlag = AtomicBoolean(false)
    override val isOpen: Boolean get() = openFlag.get()

    @Volatile private var socket: Socket? = null
    @Volatile private var input: InputStream? = null
    @Volatile private var output: OutputStream? = null

    override suspend fun open() = withContext(Dispatchers.IO) {
        if (openFlag.get()) return@withContext
        val sock = Socket()
        sock.connect(InetSocketAddress(host, port), connectTimeoutMs)
        sock.tcpNoDelay = true
        socket = sock
        input = sock.getInputStream()
        output = sock.getOutputStream()
        openFlag.set(true)
    }

    override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int = withContext(Dispatchers.IO) {
        val stream = input ?: throw IOException("RNDIS socket not open")
        val n = stream.read(buffer, offset, length)
        if (n < 0) throw IOException("RNDIS socket closed")
        n
    }

    override suspend fun write(bytes: ByteArray) = withContext(Dispatchers.IO) {
        val stream = output ?: throw IOException("RNDIS socket not open")
        stream.write(bytes)
        stream.flush()
    }

    override suspend fun close() = withContext(Dispatchers.IO) {
        openFlag.set(false)
        runCatching { input?.close() }
        runCatching { output?.close() }
        runCatching { socket?.close() }
        input = null
        output = null
        socket = null
    }

    companion object {
        const val DEFAULT_RNDIS_HOST = "192.168.119.1"
        const val DEFAULT_RNDIS_PORT = 55555

        fun discoverUsbNetInterfaces(): List<String> {
            return runCatching {
                Collections.list(NetworkInterface.getNetworkInterfaces())
                    .filter { it.isUp && !it.isLoopback }
                    .filter {
                        val n = it.name.lowercase()
                        n.startsWith("rndis") || n.startsWith("usb") || n.startsWith("eth")
                    }
                    .flatMap { nif ->
                        Collections.list(nif.inetAddresses).map { "${nif.name} -> ${it.hostAddress}" }
                    }
            }.getOrDefault(emptyList())
        }
    }
}
