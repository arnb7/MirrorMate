package com.mirrorlink.clean.transport

import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure Android USB Accessory transport.
 * Uses only UsbManager.openAccessory(UsbAccessory) -> ParcelFileDescriptor.
 * Never touches UsbDevice host APIs or controlTransfer(51/52/53).
 */
class UsbAccessoryTransport(
    private val usbManager: UsbManager,
    private val accessory: UsbAccessory,
) : MirrorTransport {

    override val kind: TransportKind = TransportKind.AOA
    override val endpointLabel: String = "${accessory.manufacturer}/${accessory.model}"

    private val openFlag = AtomicBoolean(false)
    override val isOpen: Boolean get() = openFlag.get()

    @Volatile private var pfd: ParcelFileDescriptor? = null
    @Volatile private var input: FileInputStream? = null
    @Volatile private var output: FileOutputStream? = null

    override suspend fun open() = withContext(Dispatchers.IO) {
        if (openFlag.get()) return@withContext
        val descriptor = usbManager.openAccessory(accessory)
            ?: throw IOException("UsbManager.openAccessory() returned null for $endpointLabel")
        val fd = descriptor.fileDescriptor
        pfd = descriptor
        input = FileInputStream(fd)
        output = FileOutputStream(fd)
        openFlag.set(true)
    }

    override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int = withContext(Dispatchers.IO) {
        val stream = input ?: throw IOException("AOA stream not open")
        val n = stream.read(buffer, offset, length)
        if (n < 0) throw IOException("AOA stream closed (EOF)")
        n
    }

    override suspend fun write(bytes: ByteArray) = withContext(Dispatchers.IO) {
        val stream = output ?: throw IOException("AOA stream not open")
        stream.write(bytes)
        stream.flush()
    }

    override suspend fun close() = withContext(Dispatchers.IO) {
        openFlag.set(false)
        runCatching { input?.close() }
        runCatching { output?.close() }
        runCatching { pfd?.close() }
        input = null
        output = null
        pfd = null
    }
}
