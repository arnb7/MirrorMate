package com.mirrorlink.clean.sniffer

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.mirrorlink.clean.protocol.HexUtils
import com.mirrorlink.clean.protocol.ProtocolLoader
import com.mirrorlink.clean.transport.DongleSession
import com.mirrorlink.clean.transport.SnifferDirection
import com.mirrorlink.clean.transport.SnifferTapEvent
import com.mirrorlink.clean.transport.TransportKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SnifferRecord(
    val id: Long,
    val timestampMs: Long,
    val transport: TransportKind,
    val direction: SnifferDirection,
    val fourCc: String?,
    val subtype: Int?,
    val lengthBytes: Int,
    val hexPreview: String,
    val asciiPreview: String,
    val jsonOverlay: String?,
    val decryptedHex: String?,
    val decryptedAscii: String?,
    val summary: String,
    val isPing: Boolean,
    val bookmarked: Boolean = false,
)

enum class ExportFormat(val ext: String, val mime: String) {
    LOG("log", "text/plain"),
    HEX("hex", "text/plain"),
    JSONL("jsonl", "application/x-ndjson"),
}

data class SnifferUiState(
    val frames: List<SnifferRecord> = emptyList(),
    val dongleLogs: List<SnifferRecord> = emptyList(),
    val totalCapturedCount: Long = 0L,
    val paused: Boolean = false,
    val hidePings: Boolean = true,
    val filterDirection: SnifferDirection? = null,
    val filterVerb: String = "",
    val searchQuery: String = "",
    val decryptViewEnabled: Boolean = false,
    val bookmarkedOnly: Boolean = false,
    val lastExportNote: String = "",
)

/**
 * 50,000-frame ring buffer tapping DongleSession.snifferTap with 5 MB rotating MediaStore/SAF export.
 */
class SnifferEngine(private val session: DongleSession) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Any()
    private val ring = ArrayDeque<SnifferRecord>(MAX_CAPACITY)
    private val bookmarks = HashSet<Long>()
    private var totalSeen = 0L

    private val _state = MutableStateFlow(SnifferUiState())
    val state: StateFlow<SnifferUiState> = _state.asStateFlow()

    init {
        scope.launch {
            session.snifferTap.events.collect { ev ->
                if (_state.value.paused) return@collect
                val rec = toRecord(ev)
                synchronized(lock) {
                    if (ring.size >= MAX_CAPACITY) {
                        ring.removeFirst()
                    }
                    ring.addLast(rec)
                    totalSeen++
                }
            }
        }
        // Snapshot UI list every 150ms so 2+ MB/s capture never stalls UI or video TX
        scope.launch {
            while (isActive) {
                delay(150L)
                publishFiltered()
            }
        }
    }

    fun setPaused(paused: Boolean) {
        _state.update { it.copy(paused = paused) }
    }

    fun setHidePings(hide: Boolean) {
        _state.update { it.copy(hidePings = hide) }
        publishFiltered()
    }

    fun setFilterDirection(dir: SnifferDirection?) {
        _state.update { it.copy(filterDirection = dir) }
        publishFiltered()
    }

    fun setFilterVerb(verb: String) {
        _state.update { it.copy(filterVerb = verb.trim().uppercase()) }
        publishFiltered()
    }

    fun setSearchQuery(query: String) {
        _state.update { it.copy(searchQuery = query.trim()) }
        publishFiltered()
    }

    fun setDecryptViewEnabled(enabled: Boolean) {
        _state.update { it.copy(decryptViewEnabled = enabled) }
    }

    fun setBookmarkedOnly(only: Boolean) {
        _state.update { it.copy(bookmarkedOnly = only) }
        publishFiltered()
    }

    fun toggleBookmark(id: Long) {
        synchronized(lock) {
            if (!bookmarks.add(id)) bookmarks.remove(id)
            for (i in 0 until ring.size) {
                if (ring[i].id == id) {
                    ring[i] = ring[i].copy(bookmarked = id in bookmarks)
                    break
                }
            }
        }
        publishFiltered()
    }

    fun clear() {
        synchronized(lock) {
            ring.clear()
            bookmarks.clear()
            totalSeen = 0L
        }
        publishFiltered()
    }

    private fun publishFiltered() {
        val cur = _state.value
        val snapshot: List<SnifferRecord>
        val seenCount: Long
        synchronized(lock) {
            snapshot = ring.toList()
            seenCount = totalSeen
        }
        val queryLower = cur.searchQuery.lowercase()
        val filtered = snapshot.asReversed().filter { r ->
            if (cur.hidePings && r.isPing) return@filter false
            if (cur.bookmarkedOnly && !r.bookmarked) return@filter false
            if (cur.filterDirection != null && r.direction != cur.filterDirection) return@filter false
            if (cur.filterVerb.isNotBlank() && (r.fourCc?.contains(cur.filterVerb) != true)) return@filter false
            if (queryLower.isNotBlank()) {
                val hay = "${r.hexPreview} ${r.asciiPreview} ${r.summary} ${r.decryptedAscii ?: ""}".lowercase()
                if (!hay.contains(queryLower)) return@filter false
            }
            true
        }
        val logs = snapshot.asReversed().filter { it.direction == SnifferDirection.DONGLE_LOG }
        _state.update {
            it.copy(
                frames = filtered.take(1500),
                dongleLogs = logs.take(1000),
                totalCapturedCount = seenCount,
            )
        }
    }

    private fun toRecord(ev: SnifferTapEvent): SnifferRecord {
        val previewLen = minOf(ev.rawBytes.size, 256)
        val slice = ev.rawBytes.copyOf(previewLen)
        val ascii = HexUtils.toAscii(slice)
        val payloadAscii = if (ev.rawBytes.size > 16) {
            HexUtils.toAscii(ev.rawBytes.copyOfRange(16, minOf(ev.rawBytes.size, 512)))
        } else {
            ascii
        }
        val jsonOverlay = extractJsonOverlay(ev.decryptedBytes?.let { String(it, Charsets.UTF_8) } ?: payloadAscii)
        return SnifferRecord(
            id = ev.id,
            timestampMs = ev.timestampMs,
            transport = ev.transport,
            direction = ev.direction,
            fourCc = ev.fourCc,
            subtype = ev.subtype,
            lengthBytes = ev.rawBytes.size,
            hexPreview = HexUtils.encodeHex(slice),
            asciiPreview = ascii,
            jsonOverlay = jsonOverlay,
            decryptedHex = ev.decryptedBytes?.let { HexUtils.encodeHex(it.copyOf(minOf(it.size, 256))) },
            decryptedAscii = ev.decryptedBytes?.let { HexUtils.toAscii(it.copyOf(minOf(it.size, 256))) },
            summary = ev.decodedSummary,
            isPing = ev.isPing,
            bookmarked = ev.id in bookmarks,
        )
    }

    private fun extractJsonOverlay(text: String): String? {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val sub = text.substring(start, end + 1)
        return runCatching {
            val el = ProtocolLoader.json.parseToJsonElement(sub)
            ProtocolLoader.json.encodeToString(kotlinx.serialization.json.JsonElement.serializer(), el)
        }.getOrNull()
    }

    /**
     * Exports buffered frames to Downloads/MirrorLinkClean/sniffer/ via MediaStore.Downloads
     * with automatic 5 MB file rotation across numbered parts.
     */
    suspend fun exportToDownloads(context: Context, format: ExportFormat): Result<List<Uri>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val records = synchronized(lock) { ring.toList() }
                val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val writtenLabels = mutableListOf<String>()
                var partIndex = 0
                var currentBytes = 0L
                var currentStream: OutputStream? = null

                fun openNextPart(): OutputStream {
                    currentStream?.close()
                    val name = "ld36_capture_${ts}_part${partIndex.toString().padStart(3, '0')}.${format.ext}"
                    partIndex++
                    currentBytes = 0L
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                        val values = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, name)
                            put(MediaStore.Downloads.MIME_TYPE, format.mime)
                            put(
                                MediaStore.Downloads.RELATIVE_PATH,
                                "${Environment.DIRECTORY_DOWNLOADS}/MirrorMate/sniffer",
                            )
                        }
                        val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                            ?: error("Failed to create MediaStore entry for $name")
                        writtenLabels += uri.toString()
                        return context.contentResolver.openOutputStream(uri)
                            ?: error("Failed to open OutputStream for $uri")
                    } else {
                        val baseDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
                        val outDir = java.io.File(baseDir, "sniffer").apply { mkdirs() }
                        val outFile = java.io.File(outDir, name)
                        writtenLabels += outFile.absolutePath
                        return java.io.FileOutputStream(outFile)
                    }
                }

                currentStream = openNextPart()
                try {
                    for (rec in records) {
                        val lineBytes = formatRecordLine(rec, format).toByteArray(Charsets.UTF_8)
                        if (currentBytes + lineBytes.size > ROTATE_BYTES && currentBytes > 0L) {
                            currentStream = openNextPart()
                        }
                        currentStream!!.write(lineBytes)
                        currentBytes += lineBytes.size
                    }
                    currentStream?.flush()
                } finally {
                    currentStream?.close()
                }

                _state.update {
                    it.copy(lastExportNote = "Exported ${records.size} frames across ${writtenLabels.size} file(s): ${writtenLabels.firstOrNull() ?: ""}")
                }
                emptyList<Uri>()
            }.onFailure { err ->
                _state.update { it.copy(lastExportNote = "Export failed: ${err.message}") }
            }
        }

    suspend fun exportToSafUri(context: Context, uri: Uri, format: ExportFormat): Result<Int> =
        withContext(Dispatchers.IO) {
            runCatching {
                val records = synchronized(lock) { ring.toList() }
                val os = context.contentResolver.openOutputStream(uri)
                    ?: error("Unable to open SAF URI")
                os.use { out ->
                    val buf = ByteArrayOutputStream(8192)
                    for (rec in records) {
                        buf.write(formatRecordLine(rec, format).toByteArray(Charsets.UTF_8))
                        if (buf.size() >= 64 * 1024) {
                            out.write(buf.toByteArray())
                            buf.reset()
                        }
                    }
                    if (buf.size() > 0) out.write(buf.toByteArray())
                }
                _state.update { it.copy(lastExportNote = "Exported ${records.size} frames to selected SAF file") }
                records.size
            }
        }

    private fun formatRecordLine(r: SnifferRecord, format: ExportFormat): String = when (format) {
        ExportFormat.LOG -> "[${r.timestampMs}] [${r.transport.name}/${r.direction.name}] ${r.fourCc ?: "RAW"}(${r.lengthBytes}B) ${r.summary} | ${r.asciiPreview}\n"
        ExportFormat.HEX -> "[${r.timestampMs}] ${r.direction.name} ${r.fourCc ?: "RAW"}: ${r.hexPreview}\n"
        ExportFormat.JSONL -> {
            val safeSummary = r.summary
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "")
            """{"ts":${r.timestampMs},"transport":"${r.transport.name}","dir":"${r.direction.name}","fourCc":"${r.fourCc ?: ""}","len":${r.lengthBytes},"hex":"${r.hexPreview}","summary":"$safeSummary"}""" + "\n"
        }
    }

    companion object {
        const val MAX_CAPACITY = 50_000
        const val ROTATE_BYTES = 5L * 1024L * 1024L
    }
}
