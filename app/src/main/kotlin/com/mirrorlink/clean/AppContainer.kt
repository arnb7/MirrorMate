package com.mirrorlink.clean

import android.app.Application
import android.content.Context
import android.hardware.usb.UsbManager
import com.mirrorlink.clean.data.AppSettings
import com.mirrorlink.clean.data.MirrorRepositories
import com.mirrorlink.clean.data.SettingsStore
import com.mirrorlink.clean.data.db.MirrorLinkDatabase
import com.mirrorlink.clean.ota.LocalOtaPusher
import com.mirrorlink.clean.ota.OtaHttpClient
import com.mirrorlink.clean.protocol.ProtocolLoader
import com.mirrorlink.clean.protocol.ProtocolSpec
import com.mirrorlink.clean.sniffer.DongleShellClient
import com.mirrorlink.clean.sniffer.RawProber
import com.mirrorlink.clean.sniffer.SnifferEngine
import com.mirrorlink.clean.transport.DongleSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class AppContainer(context: Context) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val settingsStore = SettingsStore(appContext)
    val database: MirrorLinkDatabase = MirrorLinkDatabase.getInstance(appContext)
    val repositories = MirrorRepositories(database)

    @Volatile
    var currentSettings: AppSettings = runBlocking { settingsStore.settings.first() }
        private set

    private val _protocolSpec = MutableStateFlow(
        ProtocolLoader.loadFromAssets(appContext, currentSettings.customProtocolJson)
    )
    val protocolSpec: StateFlow<ProtocolSpec> = _protocolSpec.asStateFlow()

    val usbManager: UsbManager = appContext.getSystemService(Context.USB_SERVICE) as UsbManager

    val dongleSession = DongleSession(
        protocolSpec = _protocolSpec.value,
        autoHandshakeOnFirstPing = true,
    )

    val snifferEngine = SnifferEngine(dongleSession)
    val shellClient = DongleShellClient()
    val otaHttpClient = OtaHttpClient { currentSettings }
    val localOtaPusher = LocalOtaPusher(appContext, dongleSession, repositories)
    val rawProber = RawProber(dongleSession) { localOtaPusher.isArmed() }

    init {
        scope.launch {
            settingsStore.settings.collect { next ->
                currentSettings = next
                snifferEngine.setDecryptViewEnabled(next.snifferDecryptEnabled)
                val reloaded = ProtocolLoader.loadFromAssets(appContext, next.customProtocolJson)
                _protocolSpec.value = reloaded
                dongleSession.updateProtocolSpec(reloaded)
            }
        }
        scope.launch {
            var lastRecordedId: String? = null
            dongleSession.snapshot.collect { snap ->
                val info = snap.deviceInfo
                if (info != null && info.deviceId != lastRecordedId) {
                    lastRecordedId = info.deviceId
                    repositories.recordDeviceSeen(
                        info = info,
                        transportKind = snap.transportKind?.name ?: "UNKNOWN",
                    )
                }
            }
        }
    }
}

class MirrorLinkApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}
