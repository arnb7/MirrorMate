package com.mirrorlink.clean.data.db;

import androidx.annotation.NonNull;
import androidx.room.Entity;
import androidx.room.PrimaryKey;

@Entity(tableName = "firmware_rollback")
public class FirmwareRollbackEntity {
    @PrimaryKey
    @NonNull
    public String keyId; // vid:pid:version

    public int vidVer;
    public int pidVer;
    @NonNull
    public String modelName;
    @NonNull
    public String version;
    @NonNull
    public String status; // AVAILABLE | DOWNLOADED | QUARANTINED | INSTALLED
    @NonNull
    public String expectedMd5;
    @NonNull
    public String actualMd5;
    @NonNull
    public String localUri;
    @NonNull
    public String fileName;
    public long updatedAtEpochMs;

    public FirmwareRollbackEntity(
            @NonNull String keyId,
            int vidVer,
            int pidVer,
            @NonNull String modelName,
            @NonNull String version,
            @NonNull String status,
            @NonNull String expectedMd5,
            @NonNull String actualMd5,
            @NonNull String localUri,
            @NonNull String fileName,
            long updatedAtEpochMs) {
        this.keyId = keyId;
        this.vidVer = vidVer;
        this.pidVer = pidVer;
        this.modelName = modelName;
        this.version = version;
        this.status = status;
        this.expectedMd5 = expectedMd5;
        this.actualMd5 = actualMd5;
        this.localUri = localUri;
        this.fileName = fileName;
        this.updatedAtEpochMs = updatedAtEpochMs;
    }
}
