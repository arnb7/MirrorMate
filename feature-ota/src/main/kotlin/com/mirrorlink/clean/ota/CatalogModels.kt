package com.mirrorlink.clean.ota

import com.mirrorlink.clean.protocol.DeviceInfo
import com.mirrorlink.clean.protocol.ProtocolLoader
import com.mirrorlink.clean.protocol.ProtocolMessageFactory
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

data class CatalogDeviceEntry(
    val name: String,
    val vid: Int,
    val pid: Int,
    val versions: List<String>,
    val latestVersion: String,
    val updateInfo: String,
    val imageUrl: String,
    val patchUrl: String,
    val imageFileMd5: String,
    val patchFileMd5: String,
    val extraFields: JsonObject = JsonObject(emptyMap()),
) {
    fun normalizedVidPid(): String = "$vid:$pid"
    fun hexVidPid(): String = "0x%04X:0x%04X".format(vid, pid)
}

data class CatalogHistoryEntry(
    val vid: Int,
    val pid: Int,
    val version: String,
    val imageUrl: String,
    val patchUrl: String,
    val imageFileMd5: String,
    val patchFileMd5: String,
    val extraFields: JsonObject = JsonObject(emptyMap()),
)

data class MatchedFirmwareView(
    val entry: CatalogDeviceEntry,
    val history: List<CatalogHistoryEntry>,
    val isExactMatch: Boolean,
    val versionDeltaLabel: String,
)

object CatalogParser {
    private val knownDeviceKeys = setOf(
        "name", "vid", "pid", "version", "updateInfo",
        "imageUrl", "patchUrl", "imageFileMd5Value", "patchFileMd5Value",
    )
    private val knownHistoryKeys = setOf(
        "vid", "pid", "ver", "version",
        "imageUrl", "patchUrl", "imageFileMd5Value", "patchFileMd5Value",
    )

    fun parseDevUpdate(rawJson: String): List<CatalogDeviceEntry> {
        val el = ProtocolLoader.json.parseToJsonElement(rawJson)
        val arr: JsonArray = when (el) {
            is JsonArray -> el
            is JsonObject -> el["device"]?.jsonArray
                ?: el.values.firstOrNull { it is JsonArray }?.jsonArray
                ?: JsonArray(emptyList())
            else -> JsonArray(emptyList())
        }
        return arr.mapNotNull { item ->
            val obj = runCatching { item.jsonObject }.getOrNull() ?: return@mapNotNull null
            val vid = parseFlexibleVidPid(obj["vid"]) ?: return@mapNotNull null
            val pid = parseFlexibleVidPid(obj["pid"]) ?: return@mapNotNull null
            val versions = when (val v = obj["version"]) {
                is JsonArray -> v.mapNotNull { runCatching { it.jsonPrimitive.content }.getOrNull() }
                is JsonPrimitive -> listOf(v.content)
                else -> emptyList()
            }
            val extra = JsonObject(obj.filterKeys { it !in knownDeviceKeys })
            CatalogDeviceEntry(
                name = obj.str("name") ?: "UNKNOWN",
                vid = vid,
                pid = pid,
                versions = versions,
                latestVersion = versions.lastOrNull() ?: "",
                updateInfo = obj.str("updateInfo") ?: "",
                imageUrl = obj.str("imageUrl") ?: "",
                patchUrl = obj.str("patchUrl") ?: "",
                imageFileMd5 = obj.str("imageFileMd5Value") ?: "",
                patchFileMd5 = obj.str("patchFileMd5Value") ?: "",
                extraFields = extra,
            )
        }
    }

    fun parseDevHistory(rawJson: String): List<CatalogHistoryEntry> {
        val el = ProtocolLoader.json.parseToJsonElement(rawJson)
        val arr: JsonArray = when (el) {
            is JsonArray -> el
            is JsonObject -> el["historyVer"]?.jsonArray
                ?: el.values.firstOrNull { it is JsonArray }?.jsonArray
                ?: JsonArray(emptyList())
            else -> JsonArray(emptyList())
        }
        return arr.mapNotNull { item ->
            val obj = runCatching { item.jsonObject }.getOrNull() ?: return@mapNotNull null
            val vid = parseFlexibleVidPid(obj["vid"]) ?: return@mapNotNull null
            val pid = parseFlexibleVidPid(obj["pid"]) ?: return@mapNotNull null
            val extra = JsonObject(obj.filterKeys { it !in knownHistoryKeys })
            CatalogHistoryEntry(
                vid = vid,
                pid = pid,
                version = obj.str("ver") ?: obj.str("version") ?: "",
                imageUrl = obj.str("imageUrl") ?: "",
                patchUrl = obj.str("patchUrl") ?: "",
                imageFileMd5 = obj.str("imageFileMd5Value") ?: "",
                patchFileMd5 = obj.str("patchFileMd5Value") ?: "",
                extraFields = extra,
            )
        }
    }

    fun matchCatalog(
        devices: List<CatalogDeviceEntry>,
        history: List<CatalogHistoryEntry>,
        targetVidRaw: String?,
        targetPidRaw: String?,
        liveDeviceInfo: DeviceInfo?,
        showAll: Boolean,
    ): List<MatchedFirmwareView> {
        val manualVid = targetVidRaw?.let { ProtocolMessageFactory.parseFlexibleInt(it) }
        val manualPid = targetPidRaw?.let { ProtocolMessageFactory.parseFlexibleInt(it) }
        val vid = manualVid ?: liveDeviceInfo?.vidVer
        val pid = manualPid ?: liveDeviceInfo?.pidVer
        val liveFw = liveDeviceInfo?.firmwareVersion

        return devices
            .filter { entry ->
                showAll || (vid != null && pid != null && entry.vid == vid && entry.pid == pid)
            }
            .map { entry ->
                val exact = vid != null && pid != null && entry.vid == vid && entry.pid == pid
                val delta = computeVersionDelta(liveFw, entry.latestVersion)
                val hist = history.filter { it.vid == entry.vid && it.pid == entry.pid }
                MatchedFirmwareView(
                    entry = entry,
                    history = hist,
                    isExactMatch = exact,
                    versionDeltaLabel = delta,
                )
            }
    }

    fun computeVersionDelta(liveVersion: String?, catalogVersion: String): String {
        if (catalogVersion.isBlank()) return "No OTA package"
        if (liveVersion.isNullOrBlank() || liveVersion == "unknown") return "Catalog: $catalogVersion"
        if (liveVersion == catalogVersion) return "Up to date ($liveVersion)"
        val cmp = compareDottedVersions(liveVersion, catalogVersion)
        return when {
            cmp < 0 -> "Update available: $liveVersion → $catalogVersion"
            cmp > 0 -> "Installed ($liveVersion) newer than catalog ($catalogVersion)"
            else -> "Different build: $liveVersion vs $catalogVersion"
        }
    }

    private fun compareDottedVersions(a: String, b: String): Int {
        val pa = a.split('.', '#').map { it.toIntOrNull() ?: 0 }
        val pb = b.split('.', '#').map { it.toIntOrNull() ?: 0 }
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    private fun parseFlexibleVidPid(el: kotlinx.serialization.json.JsonElement?): Int? {
        val raw = runCatching { el?.jsonPrimitive?.content }.getOrNull() ?: return null
        return ProtocolMessageFactory.parseFlexibleInt(raw)
    }

    private fun JsonObject.str(key: String): String? =
        this[key]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }
}
