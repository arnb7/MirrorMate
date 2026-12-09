package com.mirrorlink.clean.ota

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.mirrorlink.clean.data.MirrorRepositories
import com.mirrorlink.clean.data.SettingsStore
import com.mirrorlink.clean.data.db.FirmwareRollbackEntity
import com.mirrorlink.clean.data.db.MirrorLinkDatabase
import kotlinx.coroutines.flow.first

class FirmwareDownloadWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val url = inputData.getString(KEY_URL) ?: return Result.failure()
        val vid = inputData.getInt(KEY_VID, 0)
        val pid = inputData.getInt(KEY_PID, 0)
        val modelName = inputData.getString(KEY_MODEL) ?: "UNKNOWN"
        val version = inputData.getString(KEY_VERSION) ?: "0.0.0"
        val expectedMd5 = inputData.getString(KEY_EXPECTED_MD5) ?: ""
        val fileName = inputData.getString(KEY_FILENAME) ?: "firmware.bin"

        val settingsStore = SettingsStore(applicationContext)
        val settings = settingsStore.settings.first()
        val http = OtaHttpClient { settings }
        val repo = MirrorRepositories(MirrorLinkDatabase.getInstance(applicationContext))

        return try {
            val outcome = http.downloadAndVerifyToDownloads(
                context = applicationContext,
                url = url,
                version = version,
                fileName = fileName,
                expectedMd5 = expectedMd5,
            ) { downloaded, total ->
                val pct = if (total > 0) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else 0
                setProgressAsync(
                    workDataOf(
                        KEY_PROGRESS_BYTES to downloaded,
                        KEY_TOTAL_BYTES to total,
                        KEY_PROGRESS_PCT to pct,
                    )
                )
            }

            when (outcome) {
                is DownloadOutcome.Verified -> {
                    repo.upsertRollback(
                        FirmwareRollbackEntity(
                            "$vid:$pid:$version",
                            vid,
                            pid,
                            modelName,
                            version,
                            "DOWNLOADED",
                            expectedMd5,
                            outcome.md5Hex,
                            outcome.mediaStoreUri,
                            outcome.fileName,
                            System.currentTimeMillis(),
                        )
                    )
                    Result.success(
                        workDataOf(
                            KEY_STATUS to "DOWNLOADED",
                            KEY_ACTUAL_MD5 to outcome.md5Hex,
                            KEY_URI to outcome.mediaStoreUri,
                        )
                    )
                }
                is DownloadOutcome.QuarantinedMd5Mismatch -> {
                    repo.upsertRollback(
                        FirmwareRollbackEntity(
                            "$vid:$pid:$version",
                            vid,
                            pid,
                            modelName,
                            version,
                            "QUARANTINED",
                            outcome.expectedMd5,
                            outcome.actualMd5,
                            "",
                            outcome.fileName,
                            System.currentTimeMillis(),
                        )
                    )
                    Result.failure(
                        workDataOf(
                            KEY_STATUS to "QUARANTINED",
                            KEY_ERROR to "MD5 mismatch: expected=${outcome.expectedMd5} actual=${outcome.actualMd5}",
                        )
                    )
                }
            }
        } catch (e: Exception) {
            Result.failure(workDataOf(KEY_ERROR to (e.message ?: e.javaClass.simpleName)))
        }
    }

    companion object {
        const val KEY_URL = "url"
        const val KEY_VID = "vid"
        const val KEY_PID = "pid"
        const val KEY_MODEL = "model"
        const val KEY_VERSION = "version"
        const val KEY_EXPECTED_MD5 = "expected_md5"
        const val KEY_FILENAME = "filename"
        const val KEY_PROGRESS_BYTES = "progress_bytes"
        const val KEY_TOTAL_BYTES = "total_bytes"
        const val KEY_PROGRESS_PCT = "progress_pct"
        const val KEY_STATUS = "status"
        const val KEY_ACTUAL_MD5 = "actual_md5"
        const val KEY_URI = "uri"
        const val KEY_ERROR = "error"
    }
}
