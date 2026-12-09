package com.mirrorlink.clean.transport

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

enum class TransportKind(val label: String) {
    AOA("USB AOA"),
    ADB("ADB :55555"),
    RNDIS("USB RNDIS"),
    MOCK("Mock LD36"),
}

enum class SnifferDirection {
    TX,
    RX,
    DONGLE_LOG,
}

data class SnifferTapEvent(
    val id: Long,
    val timestampMs: Long,
    val transport: TransportKind,
    val direction: SnifferDirection,
    val rawBytes: ByteArray,
    val fourCc: String?,
    val subtype: Int?,
    val decodedSummary: String,
    val decryptedBytes: ByteArray? = null,
    val isPing: Boolean = false,
) {
    override fun equals(other: Any?): Boolean = other is SnifferTapEvent && id == other.id
    override fun hashCode(): Int = id.hashCode()
}

class SnifferTap {
    private val _events = MutableSharedFlow<SnifferTapEvent>(
        replay = 0,
        extraBufferCapacity = 4096,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<SnifferTapEvent> = _events.asSharedFlow()

    fun tryEmit(event: SnifferTapEvent) {
        _events.tryEmit(event)
    }
}

interface MirrorTransport {
    val kind: TransportKind
    val endpointLabel: String
    val isOpen: Boolean

    @Throws(Exception::class)
    suspend fun open()

    @Throws(Exception::class)
    suspend fun read(buffer: ByteArray, offset: Int = 0, length: Int = buffer.size): Int

    @Throws(Exception::class)
    suspend fun write(bytes: ByteArray)

    suspend fun close()
}
