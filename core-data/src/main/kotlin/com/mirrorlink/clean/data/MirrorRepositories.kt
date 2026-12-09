package com.mirrorlink.clean.data

import com.mirrorlink.clean.data.db.DeviceHistoryEntity
import com.mirrorlink.clean.data.db.FirmwareRollbackEntity
import com.mirrorlink.clean.data.db.MirrorLinkDatabase
import com.mirrorlink.clean.data.db.OtaAuditEntity
import com.mirrorlink.clean.data.db.ProbeMacroEntity
import com.mirrorlink.clean.protocol.DeviceInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MirrorRepositories(private val db: MirrorLinkDatabase) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _deviceHistory = MutableStateFlow<List<DeviceHistoryEntity>>(emptyList())
    val deviceHistory: StateFlow<List<DeviceHistoryEntity>> = _deviceHistory.asStateFlow()

    private val _rollbackStore = MutableStateFlow<List<FirmwareRollbackEntity>>(emptyList())
    val rollbackStore: StateFlow<List<FirmwareRollbackEntity>> = _rollbackStore.asStateFlow()

    private val _otaAuditLog = MutableStateFlow<List<OtaAuditEntity>>(emptyList())
    val otaAuditLog: StateFlow<List<OtaAuditEntity>> = _otaAuditLog.asStateFlow()

    private val _probeMacros = MutableStateFlow<List<ProbeMacroEntity>>(emptyList())
    val probeMacros: StateFlow<List<ProbeMacroEntity>> = _probeMacros.asStateFlow()

    init {
        scope.launch {
            seedDefaultMacrosIfEmpty()
            refreshAll()
        }
    }

    suspend fun refreshAll() = withContext(Dispatchers.IO) {
        _deviceHistory.value = db.deviceHistoryDao().getAllOrdered()
        _rollbackStore.value = db.firmwareRollbackDao().getAllOrdered()
        _otaAuditLog.value = db.otaAuditDao().getRecent()
        _probeMacros.value = db.probeMacroDao().getAll()
    }

    suspend fun recordDeviceSeen(info: DeviceInfo, transportKind: String) = withContext(Dispatchers.IO) {
        db.deviceHistoryDao().upsert(
            DeviceHistoryEntity(
                info.deviceId,
                info.vidVer,
                info.pidVer,
                info.firmwareVersion,
                info.otaVendor,
                info.appModel,
                transportKind,
                System.currentTimeMillis(),
            )
        )
        _deviceHistory.value = db.deviceHistoryDao().getAllOrdered()
    }

    suspend fun upsertRollback(entity: FirmwareRollbackEntity) = withContext(Dispatchers.IO) {
        db.firmwareRollbackDao().upsert(entity)
        _rollbackStore.value = db.firmwareRollbackDao().getAllOrdered()
    }

    suspend fun getVerifiedBackupsForTarget(vid: Int, pid: Int): List<FirmwareRollbackEntity> =
        withContext(Dispatchers.IO) {
            db.firmwareRollbackDao().getVerifiedBackupsForTarget(vid, pid)
        }

    suspend fun logOtaEvent(
        deviceId: String,
        imageName: String,
        imageMd5: String,
        dryRun: Boolean,
        eventType: String,
        detail: String,
    ) = withContext(Dispatchers.IO) {
        db.otaAuditDao().insert(
            OtaAuditEntity(
                System.currentTimeMillis(),
                deviceId,
                imageName,
                imageMd5,
                dryRun,
                eventType,
                detail,
            )
        )
        _otaAuditLog.value = db.otaAuditDao().getRecent()
    }

    suspend fun saveMacro(name: String, fourCc: String, subtype: Int, payload: String, isHex: Boolean) =
        withContext(Dispatchers.IO) {
            db.probeMacroDao().insert(
                ProbeMacroEntity(name, fourCc, subtype, payload, isHex, System.currentTimeMillis())
            )
            _probeMacros.value = db.probeMacroDao().getAll()
        }

    suspend fun deleteMacro(id: Long) = withContext(Dispatchers.IO) {
        db.probeMacroDao().deleteById(id)
        _probeMacros.value = db.probeMacroDao().getAll()
    }

    private fun seedDefaultMacrosIfEmpty() {
        val dao = db.probeMacroDao()
        if (dao.count() > 0) return
        val now = System.currentTimeMillis()
        dao.insert(ProbeMacroEntity("handle_dev_info_req", "APP_", 1, """{"cmd":"get_devinfo"}""", false, now))
        dao.insert(ProbeMacroEntity("handle_fac_get_devinfo_msg", "FACT", 1, """{"cmd":"fac_get_devinfo"}""", false, now + 1))
        dao.insert(ProbeMacroEntity("handle_factory_msg (self-test)", "FACT", 2, """{"cmd":"self_test"}""", false, now + 2))
        dao.insert(ProbeMacroEntity("handle_custom_message (ping)", "CUST", 1, """{"custom":"echo"}""", false, now + 3))
        dao.insert(ProbeMacroEntity("Set 720p60 (res=0)", "APP_", 11, "set resolution:0", false, now + 4))
        dao.insert(ProbeMacroEntity("Set 1080p60 (res=2)", "APP_", 11, "set resolution:2", false, now + 5))
    }
}
