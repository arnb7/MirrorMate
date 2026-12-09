package com.mirrorlink.clean.protocol

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class ProtocolSpec(
    val schemaVersion: Int = 1,
    val profileName: String,
    val accessory: AccessorySpec,
    val framing: FramingSpec,
    val fourCcOpcodes: Map<String, OpcodeSpec>,
    val cipher: CipherSpec,
    val handshake: HandshakeSpec,
    val controls: ControlsSpec,
    val ota: OtaProtocolSpec,
)

@Serializable
data class AccessorySpec(
    val manufacturer: String,
    val model: String,
    val version: String,
    val uri: String,
    val status: String = "TODO_RE",
)

@Serializable
data class FramingSpec(
    val headerSizeBytes: Int = 16,
    val endianness: String = "BIG_ENDIAN",
    val totalLenFieldIncludesHeader: Boolean = true,
    val keepaliveHex: String = "00000000",
    val keepaliveExpectedIntervalMs: Long = 1000L,
    val keepaliveJitterWarnMs: Long = 350L,
    val keepaliveTimeoutMs: Long = 3500L,
    val status: String = "TODO_RE",
    val notes: String = "",
)

@Serializable
data class OpcodeSpec(
    val hex: String,
    val role: String,
    val status: String = "TODO_RE",
)

@Serializable
data class CipherSpec(
    val algorithm: String = "NONE",
    val keyHex: String = "",
    val ivHex: String = "",
    val applyToOpcodes: List<String> = emptyList(),
    val status: String = "TODO_RE",
    val hypothesis: String = "",
)

@Serializable
data class HandshakeSpec(
    val syncOpcode: String = "SYNC",
    val syncSubtype: Int = 0,
    val syncPayloadHex: String = "030001000100000000",
    val syncPayloadJsonTemplate: String = "",
    val syncStatus: String = "TODO_RE",
    val syncHypothesis: String = "",
    val appSyncType: Int = 1,
    val appSyncPayloadHex: String = "03000000000001000000",
    val devInfoOpcode: String = "APP_",
    val devInfoSubtype: Int = 36,
    val devInfoPayloadTemplate: String = "",
    val devInfoStatus: String = "TODO_RE",
    val devInfoHypothesis: String = "",
    val factoryDevInfoOpcode: String = "FACT",
    val factoryDevInfoSubtype: Int = 1,
    val factoryDevInfoPayloadTemplate: String = "{\"cmd\":\"fac_get_devinfo\"}",
)

@Serializable
data class ControlTemplateSpec(
    val subtype: Int,
    val body: String,
    val encoding: String = "UTF8",
    val status: String = "TODO_RE",
)

@Serializable
data class ControlsSpec(
    val videoInitOpcode: String = "MIRR",
    val videoInitSubFourCc: String = "STAR",
    val videoInitSubtype: Int = 0,
    val videoInitTemplate: String = "",
    val videoDataOpcode: String = "MIRR",
    val videoDataSubFourCc: String = "VDAT",
    val videoDataSubtype: Int = 0,
    val audioInitOpcode: String = "UAC_USB",
    val audioInitSubtype: Int = 0,
    val audioInitTemplate: String = "",
    val audioDataOpcode: String = "UAC_USB",
    val audioDataSubtype: Int = 0,
    val controlOpcode: String = "APP_",
    val resolutionIds: Map<String, Int> = emptyMap(),
    val templates: Map<String, ControlTemplateSpec> = emptyMap(),
)

@Serializable
data class OtaProtocolSpec(
    val otaOpcode: String = "FILE",
    val verbs: Map<String, String> = emptyMap(),
    val otaSubtypes: Map<String, Int> = emptyMap(),
    val status: String = "TODO_RE",
    val hypothesis: String = "",
)

object ProtocolLoader {
    val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    fun parseAndValidate(rawJson: String): Result<ProtocolSpec> = runCatching {
        val spec = json.decodeFromString(ProtocolSpec.serializer(), rawJson)
        require(spec.framing.headerSizeBytes == 16) {
            "headerSizeBytes must be 16 to match libmirror.so message_send framing"
        }
        require(spec.framing.endianness == "BIG_ENDIAN" || spec.framing.endianness == "LITTLE_ENDIAN") {
            "Unsupported endianness: ${spec.framing.endianness}"
        }
        val cleanKeepalive = spec.framing.keepaliveHex.replace(" ", "")
        require(cleanKeepalive.length == 8 && cleanKeepalive.all { it.isHexDigit() }) {
            "keepaliveHex must be 4 bytes (8 hex digits)"
        }
        spec.fourCcOpcodes.forEach { (key, op) ->
            require(key.length == 4) { "FourCC key '$key' must be exactly 4 ASCII characters" }
            val clean = op.hex.replace(" ", "")
            require(clean.length == 8 && clean.all { it.isHexDigit() }) {
                "Opcode '$key' hex '${op.hex}' must be 8 hex digits"
            }
        }
        spec
    }

    fun loadFromAssets(context: Context, overrideJson: String? = null): ProtocolSpec {
        if (!overrideJson.isNullOrBlank()) {
            parseAndValidate(overrideJson).getOrNull()?.let { return it }
        }
        val bundled = context.assets.open("protocol.json").bufferedReader().use { it.readText() }
        return parseAndValidate(bundled).getOrThrow()
    }

    fun toJsonString(spec: ProtocolSpec): String = json.encodeToString(spec)

    private fun Char.isHexDigit(): Boolean =
        this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
}
