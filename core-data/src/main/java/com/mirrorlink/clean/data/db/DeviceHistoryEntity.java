package com.mirrorlink.clean.data.db;

import androidx.annotation.NonNull;
import androidx.room.Entity;
import androidx.room.PrimaryKey;

@Entity(tableName = "device_history")
public class DeviceHistoryEntity {
    @PrimaryKey
    @NonNull
    public String deviceId;

    public int vidVer;
    public int pidVer;
    @NonNull
    public String firmwareVersion;
    @NonNull
    public String otaVendor;
    @NonNull
    public String appModel;
    @NonNull
    public String transportKind;
    public long lastSeenEpochMs;

    public DeviceHistoryEntity(
            @NonNull String deviceId,
            int vidVer,
            int pidVer,
            @NonNull String firmwareVersion,
            @NonNull String otaVendor,
            @NonNull String appModel,
            @NonNull String transportKind,
            long lastSeenEpochMs) {
        this.deviceId = deviceId;
        this.vidVer = vidVer;
        this.pidVer = pidVer;
        this.firmwareVersion = firmwareVersion;
        this.otaVendor = otaVendor;
        this.appModel = appModel;
        this.transportKind = transportKind;
        this.lastSeenEpochMs = lastSeenEpochMs;
    }
}
