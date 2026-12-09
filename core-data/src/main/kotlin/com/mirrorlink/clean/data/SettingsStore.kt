package com.mirrorlink.clean.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "mirrorlink_settings")

enum class ThemeMode {
    SYSTEM,
    LIGHT,
    DARK,
    AMOLED,
}

data class AppSettings(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val expressiveMotion: Boolean = true,
    val preferredTransport: String = "AOA",
    val adbPort: Int = 55555,
    val rndisHost: String = "192.168.119.1",
    val rndisPort: Int = 55555,
    val offlineOnlyMode: Boolean = false,
    val allowCleartextSageres: Boolean = false,
    val mockModeEnabled: Boolean = false,
    val developerModeEnabled: Boolean = false,
    val brickWarningAccepted: Boolean = false,
    val catalogBaseUrl: String = "https://svc2.onebitplay.com",
    val ossBaseUrl: String = "https://mirror-cn.oss-cn-shenzhen.aliyuncs.com",
    val customProtocolJson: String? = null,
    val snifferDecryptEnabled: Boolean = false,
    val mirrorConfigJson: String? = null,
)

class SettingsStore(private val context: Context) {
    private object Keys {
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val EXPRESSIVE_MOTION = booleanPreferencesKey("expressive_motion")
        val PREFERRED_TRANSPORT = stringPreferencesKey("preferred_transport")
        val ADB_PORT = intPreferencesKey("adb_port")
        val RNDIS_HOST = stringPreferencesKey("rndis_host")
        val RNDIS_PORT = intPreferencesKey("rndis_port")
        val OFFLINE_ONLY = booleanPreferencesKey("offline_only")
        val ALLOW_CLEARTEXT_SAGERES = booleanPreferencesKey("allow_cleartext_sageres")
        val MOCK_MODE = booleanPreferencesKey("mock_mode")
        val DEVELOPER_MODE = booleanPreferencesKey("developer_mode")
        val BRICK_WARNING_ACCEPTED = booleanPreferencesKey("brick_warning_accepted")
        val CATALOG_BASE_URL = stringPreferencesKey("catalog_base_url")
        val OSS_BASE_URL = stringPreferencesKey("oss_base_url")
        val CUSTOM_PROTOCOL_JSON = stringPreferencesKey("custom_protocol_json")
        val SNIFFER_DECRYPT = booleanPreferencesKey("sniffer_decrypt")
        val MIRROR_CONFIG_JSON = stringPreferencesKey("mirror_config_json")
    }

    val settings: Flow<AppSettings> = context.settingsDataStore.data.map { prefs ->
        AppSettings(
            themeMode = prefs[Keys.THEME_MODE]?.let {
                runCatching { ThemeMode.valueOf(it) }.getOrNull()
            } ?: ThemeMode.SYSTEM,
            expressiveMotion = prefs[Keys.EXPRESSIVE_MOTION] ?: true,
            preferredTransport = prefs[Keys.PREFERRED_TRANSPORT] ?: "AOA",
            adbPort = prefs[Keys.ADB_PORT] ?: 55555,
            rndisHost = prefs[Keys.RNDIS_HOST] ?: "192.168.119.1",
            rndisPort = prefs[Keys.RNDIS_PORT] ?: 55555,
            offlineOnlyMode = prefs[Keys.OFFLINE_ONLY] ?: false,
            allowCleartextSageres = prefs[Keys.ALLOW_CLEARTEXT_SAGERES] ?: false,
            mockModeEnabled = prefs[Keys.MOCK_MODE] ?: false,
            developerModeEnabled = prefs[Keys.DEVELOPER_MODE] ?: false,
            brickWarningAccepted = prefs[Keys.BRICK_WARNING_ACCEPTED] ?: false,
            catalogBaseUrl = prefs[Keys.CATALOG_BASE_URL] ?: "https://svc2.onebitplay.com",
            ossBaseUrl = prefs[Keys.OSS_BASE_URL] ?: "https://mirror-cn.oss-cn-shenzhen.aliyuncs.com",
            customProtocolJson = prefs[Keys.CUSTOM_PROTOCOL_JSON],
            snifferDecryptEnabled = prefs[Keys.SNIFFER_DECRYPT] ?: false,
            mirrorConfigJson = prefs[Keys.MIRROR_CONFIG_JSON],
        )
    }

    suspend fun setThemeMode(mode: ThemeMode) = update { it[Keys.THEME_MODE] = mode.name }
    suspend fun setExpressiveMotion(enabled: Boolean) = update { it[Keys.EXPRESSIVE_MOTION] = enabled }
    suspend fun setPreferredTransport(transport: String) = update { it[Keys.PREFERRED_TRANSPORT] = transport }
    suspend fun setAdbPort(port: Int) = update { it[Keys.ADB_PORT] = port }
    suspend fun setRndisEndpoint(host: String, port: Int) = update {
        it[Keys.RNDIS_HOST] = host
        it[Keys.RNDIS_PORT] = port
    }
    suspend fun setOfflineOnlyMode(enabled: Boolean) = update { it[Keys.OFFLINE_ONLY] = enabled }
    suspend fun setAllowCleartextSageres(enabled: Boolean) = update { it[Keys.ALLOW_CLEARTEXT_SAGERES] = enabled }
    suspend fun setMockModeEnabled(enabled: Boolean) = update {
        it[Keys.MOCK_MODE] = enabled
        if (enabled) it[Keys.PREFERRED_TRANSPORT] = "MOCK"
    }
    suspend fun setDeveloperModeEnabled(enabled: Boolean) = update { it[Keys.DEVELOPER_MODE] = enabled }
    suspend fun setBrickWarningAccepted(accepted: Boolean) = update { it[Keys.BRICK_WARNING_ACCEPTED] = accepted }
    suspend fun setCatalogBaseUrl(url: String) = update { it[Keys.CATALOG_BASE_URL] = url.trim().trimEnd('/') }
    suspend fun setOssBaseUrl(url: String) = update { it[Keys.OSS_BASE_URL] = url.trim().trimEnd('/') }
    suspend fun setSnifferDecryptEnabled(enabled: Boolean) = update { it[Keys.SNIFFER_DECRYPT] = enabled }
    suspend fun setMirrorConfigJson(json: String) = update { it[Keys.MIRROR_CONFIG_JSON] = json }

    suspend fun setCustomProtocolJson(json: String?) = update { prefs ->
        if (json.isNullOrBlank()) prefs.remove(Keys.CUSTOM_PROTOCOL_JSON)
        else prefs[Keys.CUSTOM_PROTOCOL_JSON] = json
    }

    private suspend fun update(block: (androidx.datastore.preferences.core.MutablePreferences) -> Unit) {
        context.settingsDataStore.edit(block)
    }
}
