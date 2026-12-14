package com.mirrorlink.clean

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.lifecycleScope
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.mirrorlink.clean.data.AppSettings
import com.mirrorlink.clean.mirror.MirrorConfig
import com.mirrorlink.clean.mirror.MirrorForegroundService
import com.mirrorlink.clean.mirror.MirrorScreen
import com.mirrorlink.clean.mirror.MirrorTelemetry
import com.mirrorlink.clean.ota.CatalogDeviceEntry
import com.mirrorlink.clean.ota.FirmwareCatalogUiState
import com.mirrorlink.clean.ota.FirmwareDownloadWorker
import com.mirrorlink.clean.ota.FirmwareScreen
import com.mirrorlink.clean.ota.LocalOtaScreen
import com.mirrorlink.clean.sniffer.ExportFormat
import com.mirrorlink.clean.sniffer.SnifferScreen
import com.mirrorlink.clean.transport.AdbSocketTransport
import com.mirrorlink.clean.transport.MockLd36Transport
import com.mirrorlink.clean.transport.RndisTransport
import com.mirrorlink.clean.transport.UsbAccessoryTransport
import com.mirrorlink.clean.ui.DashboardScreen
import com.mirrorlink.clean.ui.SettingsScreen
import com.mirrorlink.clean.ui.theme.MirrorLinkExpressiveTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

enum class TopDestination(val label: String, val icon: ImageVector) {
    DASHBOARD("Dashboard", Icons.Rounded.Dashboard),
    MIRROR("Mirror", Icons.Rounded.Cast),
    FIRMWARE("Firmware", Icons.Rounded.SystemUpdate),
    SNIFFER("Sniffer", Icons.Rounded.BugReport),
    SETTINGS("Settings", Icons.Rounded.Settings),
}

class MainActivity : ComponentActivity() {

    private val appContainer: AppContainer by lazy { (application as MirrorLinkApp).container }
    private val mirrorConfigFlow = MutableStateFlow(MirrorConfig())
    private val telemetryFlow = MutableStateFlow(MirrorTelemetry())
    private val catalogStateFlow = MutableStateFlow(FirmwareCatalogUiState())

    private var mirrorService: MirrorForegroundService? = null
    private var serviceBound = false
    private var pendingProjection: Pair<Int, Intent>? = null
    private var telemetryJob: Job? = null
    private var hasUserEditedConfig = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val local = (binder as? MirrorForegroundService.LocalBinder)?.service() ?: return
            mirrorService = local
            serviceBound = true
            telemetryJob?.cancel()
            val snap = local.telemetry.value
            telemetryFlow.value = snap
            if (snap.isMirroring) {
                mirrorConfigFlow.value = local.currentConfig()
            }
            telemetryJob = lifecycleScope.launch {
                local.telemetry.collect { telemetryFlow.value = it }
            }
            pendingProjection?.let { (code, data) ->
                pendingProjection = null
                local.startMirroring(appContainer.dongleSession, code, data, mirrorConfigFlow.value)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            telemetryJob?.cancel()
            telemetryJob = null
            mirrorService = null
            serviceBound = false
        }
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERM -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    val acc = intent.usbAccessoryExtra()
                    if (granted && acc != null) {
                        attachAccessory(acc)
                    } else {
                        appContainer.dongleSession.markError("USB Accessory permission denied")
                    }
                }
                UsbManager.ACTION_USB_ACCESSORY_ATTACHED -> {
                    val acc = intent.usbAccessoryExtra()
                    if (acc != null) requestAndAttachAccessory(acc)
                }
                UsbManager.ACTION_USB_ACCESSORY_DETACHED -> {
                    lifecycleScope.launch { appContainer.dongleSession.detach() }
                    mirrorService?.stopMirroring(stopLinkService = true)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERM)
            addAction(UsbManager.ACTION_USB_ACCESSORY_ATTACHED)
            addAction(UsbManager.ACTION_USB_ACCESSORY_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(usbReceiver, filter)
        }

        handleAccessoryIntent(intent)

        lifecycleScope.launch {
            val saved = appContainer.settingsStore.settings.first()
            if (!hasUserEditedConfig && mirrorService?.telemetry?.value?.isMirroring != true) {
                val loaded = MirrorConfig.fromJson(saved.mirrorConfigJson)
                mirrorConfigFlow.value = loaded
                if (loaded.caffeineKeepAwake) {
                    applyCaffeineToService(true)
                }
            }
        }

        lifecycleScope.launch {
            var promotedForCurrentLink = false
            appContainer.dongleSession.snapshot.collect { snap ->
                val isReadyAoa = snap.state == com.mirrorlink.clean.transport.ConnectionState.READY &&
                    snap.transportKind == com.mirrorlink.clean.transport.TransportKind.AOA
                if (isReadyAoa && !promotedForCurrentLink) {
                    promotedForCurrentLink = true
                    runCatching {
                        val svcIntent = Intent(this@MainActivity, MirrorForegroundService::class.java)
                            .setAction(MirrorForegroundService.ACTION_KEEP_LINK)
                        androidx.core.content.ContextCompat.startForegroundService(this@MainActivity, svcIntent)
                        if (!serviceBound) {
                            bindService(svcIntent, serviceConnection, Context.BIND_AUTO_CREATE)
                        }
                    }
                } else if (!isReadyAoa && (snap.state == com.mirrorlink.clean.transport.ConnectionState.WAIT_ATTACH || snap.state == com.mirrorlink.clean.transport.ConnectionState.ERROR)) {
                    promotedForCurrentLink = false
                }
            }
        }

        setContent {
            val settings by appContainer.settingsStore.settings.collectAsState(initial = AppSettings())
            val protocolSpec by appContainer.protocolSpec.collectAsState()
            val sessionSnap by appContainer.dongleSession.snapshot.collectAsState()
            val deviceHistory by appContainer.repositories.deviceHistory.collectAsState()
            val rollbackStore by appContainer.repositories.rollbackStore.collectAsState()
            val auditLog by appContainer.repositories.otaAuditLog.collectAsState()
            val probeMacros by appContainer.repositories.probeMacros.collectAsState()
            val mirrorConfig by mirrorConfigFlow.collectAsState()
            val telemetry by telemetryFlow.collectAsState()
            val caffeineServiceActive by MirrorForegroundService.caffeineFlow.collectAsState()
            val snifferState by appContainer.snifferEngine.state.collectAsState()
            val shellState by appContainer.shellClient.state.collectAsState()
            val catalogState by catalogStateFlow.collectAsState()
            val otaPushState by appContainer.localOtaPusher.state.collectAsState()

            androidx.compose.runtime.LaunchedEffect(mirrorConfig.caffeineKeepAwake, telemetry.caffeineActive, caffeineServiceActive) {
                if (mirrorConfig.caffeineKeepAwake || telemetry.caffeineActive || caffeineServiceActive) {
                    window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }

            MirrorLinkExpressiveTheme(
                themeMode = settings.themeMode,
                expressiveMotion = settings.expressiveMotion,
            ) {
                MirrorLinkRootApp(
                    settings = settings,
                    protocolSpec = protocolSpec,
                    sessionSnap = sessionSnap,
                    deviceHistory = deviceHistory,
                    rollbackStore = rollbackStore,
                    auditLog = auditLog,
                    probeMacros = probeMacros,
                    mirrorConfig = mirrorConfig,
                    telemetry = telemetry,
                    snifferState = snifferState,
                    shellState = shellState,
                    catalogState = catalogState,
                    otaPushState = otaPushState,
                    container = appContainer,
                    onConnect = { connectConfiguredTransport(settings) },
                    onDisconnect = { lifecycleScope.launch { appContainer.dongleSession.detach() } },
                    onQueryDevInfo = { appContainer.dongleSession.queryDeviceInfo() },
                    onExportSniffer = {
                        lifecycleScope.launch {
                            appContainer.snifferEngine.exportToDownloads(this@MainActivity, ExportFormat.JSONL)
                        }
                    },
                    onUpdateMirrorConfig = { next ->
                        hasUserEditedConfig = true
                        val prevCaffeine = mirrorConfigFlow.value.caffeineKeepAwake
                        mirrorConfigFlow.value = next
                        mirrorService?.applyLiveConfig(next)
                        if (prevCaffeine != next.caffeineKeepAwake) {
                            applyCaffeineToService(next.caffeineKeepAwake)
                        }
                        lifecycleScope.launch {
                            appContainer.settingsStore.setMirrorConfigJson(next.toJson())
                        }
                    },
                    onStartProjection = { code, data -> startMirrorService(code, data) },
                    onStopMirror = { mirrorService?.stopMirroring() },
                    onForceKeyframe = { mirrorService?.forceKeyframe() },
                    onRefreshCatalog = { refreshCatalog(settings) },
                    onDownloadEntry = { entry -> enqueueFirmwareDownload(settings, entry) },
                )
            }
        }
    }

    private fun applyCaffeineToService(enabled: Boolean) {
        if (enabled) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        runCatching {
            val cIntent = Intent(this@MainActivity, MirrorForegroundService::class.java)
                .setAction(MirrorForegroundService.ACTION_SET_CAFFEINE)
                .putExtra(MirrorForegroundService.EXTRA_CAFFEINE_ENABLED, enabled)
            androidx.core.content.ContextCompat.startForegroundService(this@MainActivity, cIntent)
        }
    }

    override fun onStart() {
        super.onStart()
        if (!serviceBound) {
            runCatching {
                bindService(Intent(this, MirrorForegroundService::class.java), serviceConnection, 0)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleAccessoryIntent(intent)
    }

    override fun onDestroy() {
        telemetryJob?.cancel()
        telemetryJob = null
        runCatching { unregisterReceiver(usbReceiver) }
        if (serviceBound) {
            runCatching { unbindService(serviceConnection) }
            serviceBound = false
        }
        super.onDestroy()
    }

    private fun handleAccessoryIntent(intent: Intent?) {
        val acc = intent?.usbAccessoryExtra()
        if (acc != null) {
            requestAndAttachAccessory(acc)
        }
    }

    private fun Intent.usbAccessoryExtra(): UsbAccessory? {
        return androidx.core.content.IntentCompat.getParcelableExtra(
            this,
            UsbManager.EXTRA_ACCESSORY,
            UsbAccessory::class.java,
        )
    }

    private fun connectConfiguredTransport(settings: AppSettings) {
        val mode = if (settings.mockModeEnabled) "MOCK" else settings.preferredTransport
        when (mode) {
            "MOCK" -> lifecycleScope.launch {
                appContainer.dongleSession.attach(MockLd36Transport(appContainer.protocolSpec.value))
            }
            "ADB" -> lifecycleScope.launch {
                appContainer.dongleSession.attach(AdbSocketTransport(settings.adbPort))
            }
            "RNDIS" -> lifecycleScope.launch {
                appContainer.dongleSession.attach(RndisTransport(settings.rndisHost, settings.rndisPort))
            }
            else -> {
                val acc = appContainer.usbManager.accessoryList?.firstOrNull()
                if (acc != null) {
                    requestAndAttachAccessory(acc)
                } else {
                    appContainer.dongleSession.markError("No USB Accessory attached (plug LD36 cable or use Mock/ADB/RNDIS)")
                }
            }
        }
    }

    private fun requestAndAttachAccessory(acc: UsbAccessory) {
        if (appContainer.usbManager.hasPermission(acc)) {
            attachAccessory(acc)
        } else {
            appContainer.dongleSession.markPermissionPending("${acc.manufacturer}/${acc.model}")
            val permIntent = Intent(ACTION_USB_PERM).setPackage(packageName)
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(this, 0, permIntent, flags)
            appContainer.usbManager.requestPermission(acc, pi)
        }
    }

    private fun attachAccessory(acc: UsbAccessory) {
        lifecycleScope.launch {
            appContainer.dongleSession.attach(UsbAccessoryTransport(appContainer.usbManager, acc))
        }
    }

    private fun startMirrorService(resultCode: Int, data: Intent) {
        val svcIntent = Intent(this, MirrorForegroundService::class.java)
        androidx.core.content.ContextCompat.startForegroundService(this, svcIntent)
        val bound = mirrorService
        if (bound != null && serviceBound) {
            bound.startMirroring(appContainer.dongleSession, resultCode, data, mirrorConfigFlow.value)
        } else {
            pendingProjection = resultCode to data
            bindService(svcIntent, serviceConnection, Context.BIND_AUTO_CREATE)
        }
    }

    private fun refreshCatalog(settings: AppSettings) {
        lifecycleScope.launch {
            catalogStateFlow.value = catalogStateFlow.value.copy(loading = true, error = null)
            val res = appContainer.otaHttpClient.fetchCatalog(settings)
            res.onSuccess { bundle ->
                catalogStateFlow.value = catalogStateFlow.value.copy(
                    loading = false,
                    devices = bundle.devices,
                    history = bundle.history,
                    error = null,
                )
            }.onFailure { err ->
                catalogStateFlow.value = catalogStateFlow.value.copy(
                    loading = false,
                    error = err.message ?: err.javaClass.simpleName,
                )
            }
        }
    }

    private fun enqueueFirmwareDownload(settings: AppSettings, entry: CatalogDeviceEntry) {
        val url = appContainer.otaHttpClient.resolveFirmwareDownloadUrl(settings, entry.imageUrl)
        val fileName = entry.imageUrl.substringAfterLast('/').ifBlank { "${entry.name}_${entry.latestVersion}.bin" }
        val work = OneTimeWorkRequestBuilder<FirmwareDownloadWorker>()
            .setInputData(
                workDataOf(
                    FirmwareDownloadWorker.KEY_URL to url,
                    FirmwareDownloadWorker.KEY_VID to entry.vid,
                    FirmwareDownloadWorker.KEY_PID to entry.pid,
                    FirmwareDownloadWorker.KEY_MODEL to entry.name,
                    FirmwareDownloadWorker.KEY_VERSION to entry.latestVersion,
                    FirmwareDownloadWorker.KEY_EXPECTED_MD5 to entry.imageFileMd5,
                    FirmwareDownloadWorker.KEY_FILENAME to fileName,
                )
            )
            .build()
        val wm = WorkManager.getInstance(this)
        wm.enqueueUniqueWork("fw_${entry.vid}_${entry.pid}", ExistingWorkPolicy.REPLACE, work)
        lifecycleScope.launch {
            wm.getWorkInfoByIdFlow(work.id).collect { info ->
                if (info == null) return@collect
                when (info.state) {
                    WorkInfo.State.RUNNING -> {
                        val pct = info.progress.getInt(FirmwareDownloadWorker.KEY_PROGRESS_PCT, 0)
                        catalogStateFlow.value = catalogStateFlow.value.copy(
                            activeDownloadProgress = pct / 100f,
                            activeDownloadLabel = "Downloading $fileName ($pct%)",
                        )
                    }
                    WorkInfo.State.SUCCEEDED -> {
                        catalogStateFlow.value = catalogStateFlow.value.copy(
                            activeDownloadProgress = null,
                            activeDownloadLabel = "",
                        )
                        appContainer.repositories.refreshAll()
                    }
                    WorkInfo.State.FAILED, WorkInfo.State.CANCELLED -> {
                        val err = info.outputData.getString(FirmwareDownloadWorker.KEY_ERROR) ?: "Download failed"
                        catalogStateFlow.value = catalogStateFlow.value.copy(
                            activeDownloadProgress = null,
                            activeDownloadLabel = "",
                            error = err,
                        )
                        appContainer.repositories.refreshAll()
                    }
                    else -> Unit
                }
            }
        }
    }

    companion object {
        private const val ACTION_USB_PERM = "com.mirrorlink.clean.USB_PERMISSION"
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MirrorLinkRootApp(
    settings: AppSettings,
    protocolSpec: com.mirrorlink.clean.protocol.ProtocolSpec,
    sessionSnap: com.mirrorlink.clean.transport.SessionSnapshot,
    deviceHistory: List<com.mirrorlink.clean.data.db.DeviceHistoryEntity>,
    rollbackStore: List<com.mirrorlink.clean.data.db.FirmwareRollbackEntity>,
    auditLog: List<com.mirrorlink.clean.data.db.OtaAuditEntity>,
    probeMacros: List<com.mirrorlink.clean.data.db.ProbeMacroEntity>,
    mirrorConfig: MirrorConfig,
    telemetry: MirrorTelemetry,
    snifferState: com.mirrorlink.clean.sniffer.SnifferUiState,
    shellState: com.mirrorlink.clean.sniffer.ShellUiState,
    catalogState: FirmwareCatalogUiState,
    otaPushState: com.mirrorlink.clean.ota.OtaPushState,
    container: AppContainer,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onQueryDevInfo: () -> Unit,
    onExportSniffer: () -> Unit,
    onUpdateMirrorConfig: (MirrorConfig) -> Unit,
    onStartProjection: (Int, Intent) -> Unit,
    onStopMirror: () -> Unit,
    onForceKeyframe: () -> Unit,
    onRefreshCatalog: () -> Unit,
    onDownloadEntry: (CatalogDeviceEntry) -> Unit,
) {
    var activeDest by remember { mutableStateOf(TopDestination.DASHBOARD) }
    var showLocalOta by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    val visibleDestinations = remember(settings.developerModeEnabled) {
        if (settings.developerModeEnabled) {
            TopDestination.entries
        } else {
            TopDestination.entries.filter { it != TopDestination.SNIFFER }
        }
    }

    if (!settings.developerModeEnabled) {
        if (activeDest == TopDestination.SNIFFER) activeDest = TopDestination.DASHBOARD
        showLocalOta = false
    }

    if (showLocalOta && settings.developerModeEnabled) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("Local OTA Pusher (F5)") },
                    navigationIcon = {
                        IconButton(onClick = { showLocalOta = false }) {
                            Icon(Icons.Rounded.ArrowBack, contentDescription = "Back")
                        }
                    },
                )
            },
        ) { pad ->
            LocalOtaScreen(
                settings = settings,
                liveDevice = sessionSnap.deviceInfo,
                rollbackStore = rollbackStore,
                auditLog = auditLog,
                pushState = otaPushState,
                onAcceptBrickWarning = { scope.launch { container.settingsStore.setBrickWarningAccepted(true) } },
                onArmAndServe = { eval, img, bytes, dev, dryRun ->
                    container.localOtaPusher.armAndServe(eval, img, bytes, dev, dryRun)
                },
                onAbort = { container.localOtaPusher.abort() },
                modifier = Modifier.padding(pad),
            )
        }
        return
    }

    NavigationSuiteScaffold(
        navigationSuiteItems = {
            visibleDestinations.forEach { dest ->
                item(
                    selected = activeDest == dest,
                    onClick = { activeDest = dest },
                    icon = { Icon(dest.icon, contentDescription = dest.label) },
                    label = { Text(dest.label) },
                )
            }
        },
    ) {
        val contentModifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(
                WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
            )
        when (activeDest) {
            TopDestination.DASHBOARD -> DashboardScreen(
                snapshot = sessionSnap,
                settings = settings,
                deviceHistory = deviceHistory,
                onConnectClick = onConnect,
                onDisconnectClick = onDisconnect,
                onQueryDevInfoClick = onQueryDevInfo,
                onNavigateMirror = { activeDest = TopDestination.MIRROR },
                onExportCaptureClick = onExportSniffer,
                modifier = contentModifier,
            )
            TopDestination.MIRROR -> MirrorScreen(
                sessionSnapshot = sessionSnap,
                config = mirrorConfig,
                telemetry = telemetry,
                onConfigChange = onUpdateMirrorConfig,
                onStartProjection = onStartProjection,
                onStopMirror = onStopMirror,
                onForceKeyframe = onForceKeyframe,
                modifier = contentModifier,
            )
            TopDestination.FIRMWARE -> FirmwareScreen(
                uiState = catalogState,
                liveDeviceInfo = sessionSnap.deviceInfo,
                rollbackStore = rollbackStore,
                settings = settings,
                onRefreshCatalog = onRefreshCatalog,
                onDownloadEntry = onDownloadEntry,
                modifier = contentModifier,
            )
            TopDestination.SNIFFER -> SnifferScreen(
                uiState = snifferState,
                snifferEngine = container.snifferEngine,
                rawProber = container.rawProber,
                macros = probeMacros,
                shellState = shellState,
                shellClient = container.shellClient,
                onSaveMacro = { name, fourCc, subtype, payload, isHex ->
                    scope.launch { container.repositories.saveMacro(name, fourCc, subtype, payload, isHex) }
                },
                onDeleteMacro = { id ->
                    scope.launch { container.repositories.deleteMacro(id) }
                },
                modifier = contentModifier,
            )
            TopDestination.SETTINGS -> SettingsScreen(
                settings = settings,
                protocolSpec = protocolSpec,
                settingsStore = container.settingsStore,
                onOpenLocalOta = { showLocalOta = true },
                modifier = contentModifier,
            )
        }
    }
}
