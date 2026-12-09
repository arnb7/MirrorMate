package com.mirrorlink.clean.data.db;

import androidx.room.Dao;
import androidx.room.Insert;
import androidx.room.Query;

import java.util.List;

@Dao
public interface OtaAuditDao {
    @Insert
    long insert(OtaAuditEntity entity);

    @Query("SELECT * FROM ota_audit_log ORDER BY timestampEpochMs DESC LIMIT 200")
    List<OtaAuditEntity> getRecent();
}
