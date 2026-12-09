package com.mirrorlink.clean.ota

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import com.mirrorlink.clean.data.AppSettings
import com.mirrorlink.clean.protocol.HexUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetAddress
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class OfflineModeBlockedException(host: String) :
    IOException("Offline-Only Mode blocked external request to '$host' (loopback & RFC1918 remain permitted)")

data class CatalogFetchBundle(
    val devices: List<CatalogDeviceEntry>,
    val history: List<CatalogHistoryEntry>,
    val rawUpdateJson: String,
    val rawHistoryJson: String,
)

sealed interface DownloadOutcome {
    data class Verified(
        val fileName: String,
        val mediaStoreUri: String,
        val md5Hex: String,
        val bytesTotal: Long,
    ) : DownloadOutcome

    data class QuarantinedMd5Mismatch(
        val fileName: String,
        val expectedMd5: String,
        val actualMd5: String,
    ) : DownloadOutcome
}

class OtaHttpClient(private val settingsProvider: () -> AppSettings) {

    private val offlineGuardInterceptor = Interceptor { chain ->
        val req = chain.request()
        val settings = settingsProvider()
        val host = req.url.host
        if (settings.offlineOnlyMode && !isLocalOrLoopbackHost(host)) {
            throw OfflineModeBlockedException(host)
        }
        if (req.url.scheme == "http" && !isLocalOrLoopbackHost(host)) {
            if (!host.equals("app2.mirror.sageres.com", ignoreCase = true) || !settings.allowCleartextSageres) {
                throw IOException("Cleartext HTTP to '$host' is blocked by MirrorLink Clean security policy")
            }
        }
        chain.proceed(req)
    }

    val client: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(offlineGuardInterceptor)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    suspend fun fetchCatalog(settings: AppSettings): Result<CatalogFetchBundle> = withContext(Dispatchers.IO) {
        runCatching {
            val base = settings.catalogBaseUrl.trimEnd('/')
            val updateJson = getText("$base/mirror_oss/mirror.fr/update/dev-update.json")
            val historyJson = getText("$base/mirror_oss/mirror.fr/update/dev-history.json")
            CatalogFetchBundle(
                devices = CatalogParser.parseDevUpdate(updateJson),
                history = CatalogParser.parseDevHistory(historyJson),
                rawUpdateJson = updateJson,
                rawHistoryJson = historyJson,
            )
        }
    }

    fun resolveFirmwareDownloadUrl(settings: AppSettings, imageUrlPath: String): String {
        if (imageUrlPath.startsWith("http://", ignoreCase = true) ||
            imageUrlPath.startsWith("https://", ignoreCase = true)
        ) {
            return imageUrlPath
        }
        val ossBase = settings.ossBaseUrl.trimEnd('/')
        val rel = if (imageUrlPath.startsWith("/")) imageUrlPath else "/$imageUrlPath"
        return "$ossBase$rel"
    }

    /**
     * Resumable download to app staging file -> streaming MD5 verification ->
     * if MD5 mismatches, deletes staged file and returns QuarantinedMd5Mismatch;
     * if MD5 matches (or expectedMd5 is blank), moves to Downloads/MirrorLinkClean/<version>/ via MediaStore.
     */
    suspend fun downloadAndVerifyToDownloads(
        context: Context,
        url: String,
        version: String,
        fileName: String,
        expectedMd5: String,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ): DownloadOutcome = withContext(Dispatchers.IO) {
        val stageDir = File(context.filesDir, "ota_stage/$version").apply { mkdirs() }
        val stagedFile = File(stageDir, fileName)
        val existingBytes = if (stagedFile.exists()) stagedFile.length() else 0L

        val reqBuilder = Request.Builder().url(url)
        if (existingBytes > 0L) {
            reqBuilder.header("Range", "bytes=$existingBytes-")
        }
        client.newCall(reqBuilder.build()).execute().use { resp ->
            if (resp.code == 416 && existingBytes > 0L) {
                // Already complete on disk
            } else if (!resp.isSuccessful) {
                throw IOException("HTTP ${resp.code} downloading $url")
            } else {
                val append = resp.code == 206 && existingBytes > 0L
                val body = resp.body ?: throw IOException("Empty HTTP body")
                val contentLen = body.contentLength()
                val totalLen = if (contentLen > 0L) {
                    if (append) existingBytes + contentLen else contentLen
                } else {
                    -1L
                }
                var downloaded = if (append) existingBytes else 0L
                onProgress(downloaded, totalLen)

                FileOutputStream(stagedFile, append).use { out ->
                    body.byteStream().use { input ->
                        val buf = ByteArray(16384)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            downloaded += n
                            onProgress(downloaded, totalLen)
                        }
                    }
                }
            }
        }

        val actualMd5 = computeMd5Hex(stagedFile)
        val expectedNorm = expectedMd5.trim().lowercase()
        if (expectedNorm.isNotBlank() && actualMd5 != expectedNorm) {
            stagedFile.delete()
            return@withContext DownloadOutcome.QuarantinedMd5Mismatch(
                fileName = fileName,
                expectedMd5 = expectedNorm,
                actualMd5 = actualMd5,
            )
        }

        val uriStr = copyToMediaStoreDownloads(context, stagedFile, version, fileName)
        val size = stagedFile.length()
        stagedFile.delete()
        DownloadOutcome.Verified(
            fileName = fileName,
            mediaStoreUri = uriStr,
            md5Hex = actualMd5,
            bytesTotal = size,
        )
    }

    private fun getText(url: String): String {
        val req = Request.Builder().url(url).build()
        client.newCall(req).execute().use { resp: Response ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} for $url")
            return resp.body?.string() ?: throw IOException("Empty response for $url")
        }
    }

    private fun copyToMediaStoreDownloads(
        context: Context,
        src: File,
        version: String,
        fileName: String,
    ): String {
        val relPath = "${Environment.DIRECTORY_DOWNLOADS}/MirrorLinkClean/${version.ifBlank { "unversioned" }}"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
            put(MediaStore.Downloads.RELATIVE_PATH, relPath)
        }
        val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Unable to create MediaStore.Downloads entry for $fileName")
        context.contentResolver.openOutputStream(uri)?.use { out ->
            FileInputStream(src).use { input ->
                input.copyTo(out, 16384)
            }
        } ?: throw IOException("Unable to open MediaStore output stream")
        return uri.toString()
    }

    companion object {
        fun computeMd5Hex(file: File): String {
            val md = MessageDigest.getInstance("MD5")
            FileInputStream(file).use { fis ->
                val buf = ByteArray(16384)
                while (true) {
                    val n = fis.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return HexUtils.encodeHex(md.digest(), separator = "").lowercase()
        }

        fun isLocalOrLoopbackHost(host: String): Boolean {
            if (host.equals("localhost", ignoreCase = true) || host == "127.0.0.1" || host == "::1") {
                return true
            }
            val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
            return addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress
        }
    }
}
