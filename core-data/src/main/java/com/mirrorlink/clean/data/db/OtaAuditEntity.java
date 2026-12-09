package com.mirrorlink.clean.data.db;

import androidx.annotation.NonNull;
import androidx.room.Entity;
import androidx.room.PrimaryKey;

@Entity(tableName = "ota_audit_log")
public class OtaAuditEntity {
    @PrimaryKey(autoGenerate = true)
    public long id;

    public long timestampEpochMs;
    @NonNull
    public String deviceId;
    @NonNull
    public String imageName;
    @NonNull
    public String imageMd5;
    public boolean dryRun;
    @NonNull
    public String eventType; // STARTED | PROGRESS | COMPLETE | ABORTED | ERROR
    @NonNull
    public String detail;

    public OtaAuditEntity(
            long timestampEpochMs,
            @NonNull String deviceId,
            @NonNull String imageName,
            @NonNull String imageMd5,
            boolean dryRun,
            @NonNull String eventType,
            @NonNull String detail) {
        this.timestampEpochMs = timestampEpochMs;
        this.deviceId = deviceId;
        this.imageName = imageName;
        this.imageMd5 = imageMd5;
        this.dryRun = dryRun;
        this.eventType = eventType;
        this.detail = detail;
    }
}
